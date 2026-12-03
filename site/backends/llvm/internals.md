---
layout: page
title: LLVM Backend Internals
---

This page explains how the LLVM backend is built, for people who want to work on it. For using the backend, see the [LLVM backend]({{ site.baseurl }}/backends/llvm/) page.

## Where the code lives

| Location | Content |
|---|---|
| `native-backend/…/backend/native_llvm/` | the backend: IR → LLVM IR → object file → executable |
| `compiler-api/…/backend/nativeimage/` | reading GraalVM reflection metadata (`reflect-config.json`, `reachability-metadata.json`, …) |
| `compiler/…/backend/bytecode/` | compiling JDK bytecode to IR (shared by any backend, used by the LLVM backend) |
| `compiler-api/…/backend/ir/` | the IR, IR generation from source, SSA and the optimizer |
| `runtime/nabu_runtime.c`, `nabu_runtime.h` | the C runtime: object model, exceptions, GC hooks, strings, reflection |
| `runtime/jcl_lite.c` | C implementations of the VM-bound parts of the class library |
| `runtime/gc_boehm.c`, `gc_none.c` | the collectors: `GC_init` settings, statistics, the allocation profile |
| `runtime/nabu_interpreter.c`, `nabu_classfile.c`, `runtime/jit/` | the optional bytecode interpreter and its Cranelift JIT, see [Bytecode interpreter and JIT]({{ site.baseurl }}/backends/llvm/interpreter/) |

The runtime sources are bundled into the plugin jar under `nabu/runtime/` and compiled into every executable at link time.

## Pipeline

`NativeLLVMBackend.compileAll` receives every IR module of the compilation:

1. **IR modules from source.** The frontend generates one module per class, as for the JVM backends.
2. **IR modules from library bytecode.** The backend reports `compilesLibraryBytecode()`, so `NabuCompiler` runs the `BytecodeReachabilityCompiler` first (see below) and adds the modules it produces. The JVM backends return `false` and skip this step.
3. **Reflection metadata.** `NativeImageConfigScanner` reads the GraalVM configuration under `META-INF/native-image/` (the JSON files and the `Args` of `native-image.properties`) from the output directory and from every directory and jar on the classpath into a `ReflectionRegistry`. Before that, `NabuCompiler` uses the same configuration for the closure: `NativeImageResources` selects the resources to embed, `ProxySpecs`/`ProxyClassGenerator` generate the proxy classes, and `ReflectionMethods`/`ReflectionDataGenerator` generate `ReflectionData`: the `Method` objects per registered class and one dispatcher that calls each known method by key for `Method.invoke` (a native program cannot call a method by name). Calls to the VM-bound resource, proxy and method-reflection methods (`Class.getResourceAsStream`, `Proxy.newProxyInstance`, `Class.getMethod`, `Method.invoke`, …) are redirected to the helpers `ResourceSupport`, `ProxySupport` and `ReflectSupport` (`RuntimeCalls`), in source IR and in library bytecode alike; `ResourceBundle.getBundle` is a Java substitution (`BundleSupport`).
4. **LLVM module emission** (`LLVMModuleEmitter.emitAll`), in phases:
   1. function signatures for every module, so calls can be emitted in any order;
   2. ad-hoc declarations for call targets that no module defines;
   3. the object model (`ClassLayouts.registerAll`): struct layouts, type information, vtables and itables, parents before children;
   4. constant tables: string metadata, enum constants, constructors, reflection info (`ReflectionInfoEmitter`);
   5. module constructors (`@llvm.global_ctors`, see [Start-up](#start-up));
   6. function bodies (`FunctionEmitter`, `InstructionEmitter`).
5. **Unresolved symbols.** Every function that is still only declared gets a stub that prints the name and exits with code 127. The names are written to `<name>.unresolved.txt`.
6. **Validation and optimization.** The module is verified and written as `.ll`. It is then optimized with LLVM's pass pipeline at the `--opt` level and compiled to object code, in parallel partitions (see [Parallel code generation](#parallel-code-generation)).
7. **Linking** (`Linker`) with `gcc` or `clang`, compiling `nabu_runtime.c` and `jcl_lite.c` into the executable, plus `-lgc -lpthread` for `--gc=BOEHM`. This step only runs if there is a `main` function.

## Compiling the JDK from bytecode

The backend has no hand-written Java class library. Instead, `BytecodeReachabilityCompiler` compiles the **real bytecode** of everything the program can reach, from the JDK and from the libraries on the classpath:

- It reads class files from the JDK the compiler runs on (or `--bytecode-jdk-home`), and otherwise from the classpath, with ASM's tree API.
- It keeps a **worklist of methods**. It starts from every call in the source modules and from the classes in the GraalVM reflection configuration (their constructors and methods as the configuration lists them), lowers each method to IR (`BytecodeMethodLowering`), and adds the methods that method calls.
- For every class it touches it builds the **shape**: superclass, interfaces, fields and static fields. Static final constants get their `ConstantValue` attribute as initializer (`javac` does not initialize those in `<clinit>`).
- A class's `<clinit>` is only compiled when the class is **initialized** in the sense of JLS 12.4.1: `new`, a static field access, a static call, the initialization of a subclass, or a use from source or reflection. A class that only appears as a type (a field type, a cast, `instanceof`) gets a shape but no initializer. Classes compiled from bytecode also initialize lazily at run time.
- **Virtual calls** are the hard part: a call through `List.iterator()` can end up in any implementation. The compiler records every virtual signature called on a class or interface and lowers the matching override in every **instantiated** subtype (rapid type analysis): a class with a `new` in compiled bytecode, a constructor called from source, or constructors in the reflection configuration. That includes subtypes instantiated later. An implementation inherited from a superclass that does not implement the interface itself (for example `LinkedHashMap$LinkedKeyIterator`, whose `hasNext()` lives in the abstract `LinkedHashIterator`) counts too. A virtual call through a class without instances only gets a body-less declaration, which keeps its vtable slot.
- Some JDK methods cannot work in a native executable and would pull large parts of the JDK into the closure. Their body is **substituted** (compare GraalVM's substitutions): method handles, var handles and the class-file API generate bytecode at run time, and serialization reflects over arbitrary classes, so those methods throw `UnsupportedOperationException`. The exception only appears if the program actually gets there. The substitutions are listed in `BytecodeReachabilityCompiler.UNSUPPORTED` and next to it.
- Substitutions can also be **written in Java**: a class in `compiler/…/bytecode/substitutions/` supplies a body for every JDK method with the same name and descriptor, and `JavaSubstitutions` copies it into the JDK class. `ByteArray` and `ByteArrayLittleEndian` get shift-based bodies instead of their `VarHandle`s, and `Enum.valueOf` searches the enum constants instead of using the `HashMap` that `Class.enumConstantDirectory` builds.
- To find out why a class is in the closure, build with `-Dnabu.reachability.why=<text>` (for example `MAVEN_OPTS=-Dnabu.reachability.why=java/net/URL.<init>`). For each compiled method whose name contains the text, the compiler prints the chain back to a root. With `@<package prefix>` (for example `@sun/security/`) it prints the edges through which the closure enters that package.
- **`invokedynamic`**: lambdas are turned into real classes ahead of time (`LambdaClassSynthesizer`, the equivalent of what `LambdaMetafactory` does at run time; `SourceLambdaLowering` does the same for lambdas and method references in the program's own source), and string concatenation with `StringConcatFactory` is lowered directly.
- Classes that are also compiled from source are skipped, so source always wins.
- Methods that cannot be compiled (`native` methods, signature-polymorphic methods such as `MethodHandle.invoke`, classes that do not exist) stay unresolved and end up in `<name>.unresolved.txt`.

### The role of `jcl_lite.c`

Some things cannot come from bytecode because the JVM itself implements them: `Class` objects, `System.arraycopy`, `Unsafe`, `Object.hashCode`, reflection objects, and so on. `jcl_lite.c` implements those in C and binds each implementation to the IR symbol name of the Java method with a `BIND(…, "java.lang.Class_getName", …)` macro (an `__asm__` label).

The policy is to keep `jcl_lite.c` **minimal and VM-bound**. If the JDK has bytecode for a method, compile the bytecode instead of adding a C version. C replacements tend to drift from the real behavior; for example, a C boxing helper created `Boolean` objects with the vtable of `Object`, so `toString()` printed `java.lang.Boolean@…`.

## Parallel code generation

LLVM optimizes and compiles one module on one thread, and the whole program is one module. `PartitionedCodegen` therefore splits a large module (2,000 functions or more) into partitions that are optimized and compiled at the same time, each in its own LLVM context and thread, into its own object file: `<name>.o`, `<name>.1.o`, `<name>.2.o`, ….

- Every function body belongs to one partition. Functions are assigned in module order, so the methods of a class stay together, in parts with about the same number of instructions. A global variable belongs to the partition of its first user. In every other partition those functions and globals are only declared.
- A private or internal symbol that is used from another partition becomes external (hidden), with a `.xp` suffix so it cannot clash with a symbol of the C runtime. String data (`unnamed_addr` constants) is copied instead.
- Small functions (up to 40 instructions) are also copied into the partitions that call them, as `available_externally`, so calls to them can still be inlined across partitions. Those copies are not compiled.
- The module is written once as bitcode in memory; every partition reads its own copy and drops what it does not own.

The number of partitions is half the number of logical processors (on an 8-core CPU with hyper-threading, 8 partitions were clearly faster than 16), and can be set with `-Dnabu.llvm.partitions=<n>`; `1` compiles the module as a whole. `-Dnabu.llvm.partitionTiming=true` prints the time of each partition.

Optimizing in partitions loses inlining of larger functions across partition boundaries and the whole-program analyses, such as inferring that a function cannot throw.

## Object model

Every object starts with a header that `ClassLayouts.objectHeaderType()` and `struct nabu_object` in `nabu_runtime.h` must agree on:

| Offset | Field | Meaning |
|---|---|---|
| 0 | `type` | pointer to the class's `nabu_type_info` (name, size, superclass, interfaces, fields) |
| 8 | `monitor_count` | `synchronized` |
| 12 | `thread_id` | `synchronized` |

The header is 16 bytes (`{ ptr type, i32 monitor, i32 thread }`). The vtable and itable are *not* in the object; they live in the class's `nabu_type_info` (slots 8 and 9). After the header the backend reserves one more pointer word as a runtime-state slot for library objects (`jcl_lite.c`). Fields follow the header.

- **Fields.** A struct holds the instance fields of the class and of its superclasses, in declaration order, with the parent's fields at the same indices as in the parent's struct (a field is always reached through the layout of its *declaring* class). A field the program never reads is left out of every struct (`FieldReachability`): it only takes room in each instance. The test is conservative and by simple name over the whole compilation — a name that is read anywhere stays in every class that declares it, which also covers the runtime reading a field by name (`String.value`, `File.path`, `Unsafe`). `volatile` and `public` fields, and fields the native-image reflection configuration names, always keep their slot. A read of an eliminated field becomes `undef` and a store a no-op; `-Dnabu.deadFields=false` turns the pass off.
- **vtables** have one slot per virtual method *and overload*. A subclass reuses its parent's slots for overrides and appends new ones. Private methods get no slot and are called directly.
- **itables** are indexed by a global interface-method slot number, so an interface call is a single load from the receiver's itable.
- **Function names** are `<owner>_<method>`, with an overload suffix (`$I32`, `$P5036ee31`, …) derived from the parameter types (`FnKeys`). Constructors are `<owner>_init`, static initializers `<owner>_<clinit>`.
- **Types.** References are `ptr`. `boolean` is `i1`; `byte`, `short` and `char` are `i8`/`i16`. `char` is marked *unsigned* in the IR (`IRType.CHAR`), so it widens with zero extension (JLS 5.1.2) while `short` sign-extends.
- **Strings** use the JDK's own `String` layout (a byte array plus a `coder`, Latin-1 or UTF-16), so compiled JDK code operates on them directly. String literals are emitted as constant `String` objects.

## Layout details

- **One data layout.** The sizes of the object structs and the offsets of their fields are computed with a single LLVM data layout string (`ClassLayouts.DATA_LAYOUT`) that aligns a 64-bit integer to 8 bytes. With the empty layout string a `long` or `double` after an `int` got an offset 4 bytes too low, which showed up as wrong `Unsafe.objectFieldOffset` values and reflection results. `-Dnabu.checkLayout=true` lists the classes that were given too little room.
- **Atomic field updaters.** `AtomicIntegerFieldUpdater`, `AtomicLongFieldUpdater` and `AtomicReferenceFieldUpdater` are classes the JVM generates at run time. `FieldUpdaterRewriter` generates them ahead of time with a `compareAndSet` that uses `Unsafe` on the field offset, so it is atomic. A plain read-compare-write there lets two threads both win, which is what lent one pooled database connection to two threads.
- **Dead fields.** `FieldReachability` leaves out the fields that nothing reads or writes. A field that a function names through `getDeclaredField`, `objectFieldOffset`, a field updater or `findVarHandle` is kept. `-Dnabu.deadFields=false` switches this off.

## The optimizer

Before LLVM sees the program, the IR of the whole closure goes through the optimizer (`Optimizer.optimizeAll` in `compiler-api/…/backend/ir/`, with the passes in `ir/optimize/`): inlining, branch simplification, removal of unreachable blocks, constant folding, copy propagation, value numbering and dead code elimination, and a stack allocation of objects that do not escape (escape analysis). A function with a `try` keeps its handler blocks even though they have no predecessor in the control flow graph. The passes can be switched off one by one with `-Dnabu.opt.<pass>=false`, and `-Dnabu.stackAlloc=false` and `-Dnabu.optimizeClosure=false` switch off the stack allocation and the optimizer of the closure as a whole; that is the way to find out which pass causes a wrong result. On x86, branches are aligned against the JCC erratum of Intel processors for optimized programs of up to 2000 modules, not with `--opt NONE` (a hello world took 205 s in the code generator with the alignment, 2.7 s without; `-Dnabu.alignBranches=true|false` overrides).

## Start-up

Module constructors in `@llvm.global_ctors` run before `main`:

1. `nabu_object_vtable_init` runs first (priority 101). It registers the vtable of `java.lang.Object` and the library itable (the runtime gives its own objects these tables), the vtable slot of `toString()` (for string concatenation with objects), the compiled `valueOf` method of each wrapper class (so the runtime creates real `Integer`/`Boolean` objects when it boxes), and the type table used by `Class.forName`.
2. The others (default priority) run in the order they were added: reflection registrations for the classes in the native-image configuration, `GC_init` (with `--gc=BOEHM`), the bootstrap initializer, and the static initializers. Each static initializer sits behind a `.clinit.once` guard so it runs at most once (JLS 12.4); most are also triggered lazily on first use.

## Exceptions

The backend emits LLVM `invoke`/`landingpad` instructions with the personality function **`nabu_seh_personality`**, and declares that function itself in the emitted IR. The runtime implements it: it reads the LSDA (from `.xdata` on Windows, `.gcc_except_table` on ELF) and installs the landing pad. `nabu_itanium_personality` does the same for the ELF/Itanium variant. Matching an exception against a `catch` type happens in the IR (`nabu_can_catch`), not in the personality.

On Windows x64 SEH, a catch clause that does not match must not use `_Unwind_Resume`: that jumps back into the same landing pad, the personality is not consulted again, and the program loops. `nabu_resume` therefore raises a fresh exception from the landing pad instead, so the search continues in an outer frame. An exception nobody catches prints `Exception in thread "main"` and its stack trace (the compiled `Throwable.printStackTrace()`, registered with `nabu_set_throwable_print_fn`) and exits with code 1. The stack trace is a `long[]` of return addresses that `fillInStackTrace` collects with `_Unwind_Backtrace`; `getStackTrace()` turns them into `StackTraceElement`s through the COFF symbol table of the executable (a substitution of `Throwable`, see `ThrowableSubstitution`). Lines come from DWARF line tables: every function compiled from source gets a `DISubprogram` and debug locations (`DebugLines`), and the runtime reads the `.debug_line` section of its own executable. The directory of each file in the table is the symbol of the function, so a line of an inlined function is still attributed to that function. Functions compiled from bytecode (the JDK) get a subprogram of their own only with full debug info (`--debug`), which is off by default: one subprogram per JDK function is the bulk of the debug info and its build-time memory cost, and the runtime degrades gracefully without it (no line, `Unknown Source`).

MSVC targets are rejected: they use SEH scope tables with `__C_specific_handler` instead of DWARF/LSDA, which would need a different code generation and unwind strategy.

## Garbage collection

See [Choosing a GC strategy]({{ site.baseurl }}/backends/llvm/#choosing-a-gc-strategy) for the user view.

- **BOEHM**: every object, including unknown library classes, goes through `GC_malloc`; the runtime only fills the header (`nabu_init_object`). Fields the backend reads are written explicitly, because the test suite verifies against a GC double that poisons memory instead of zeroing it.
- **NONE**: objects are `alloca`'d in the frame of the function that creates them.

## Tests

- `native-backend` unit tests check the emitted IR and object model without linking.
- Tests named `*E2eIT` compile a small Java program with the LLVM backend, link it, run it and compare the output. They are skipped when no `gcc` is found (`NativeToolchain.assumeGcc`). Use them as the template for a new regression test: they take about 30 seconds each because they compile the JDK closure.

Running one test:

```bash
mvn test -pl native-backend -Dtest=BoxedToStringE2eIT -Dsurefire.failIfNoSpecifiedTests=false
```

Some of them (for example `BoxedToStringE2eIT`) accept `-Dnabu.keepExe=<path>.exe` to keep the executable and its `.ll` for inspection.
