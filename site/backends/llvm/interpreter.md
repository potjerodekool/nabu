---
layout: page
title: Bytecode interpreter and JIT (experimental)
---

The runtime of the [LLVM backend]({{ site.baseurl }}/backends/llvm/) has an optional **bytecode interpreter**, with an optional **JIT compiler** for hot methods. The interpreter is what makes the [open world mode]({{ site.baseurl }}/backends/llvm/open-world/) possible: it runs classes that were not part of the build. This page describes what the interpreter and the JIT can do, how to run them, and where they stop. It is meant for people who want to use or work on them.

<div class="callout callout-warning" markdown="1">
**Experimental.** The interpreter is not a JVM. It runs a growing part of the JDK, mostly through natives, and fails with `interp: unknown method …` on what it does not know. A native executable only reaches it through the narrow bridge of the [open world page]({{ site.baseurl }}/backends/llvm/open-world/#limitations).
</div>

## Where the code is

| File | Content |
|---|---|
| `runtime/nabu_interpreter.c`, `nabu_interpreter.h` | frames, the opcode loop, invocation, exceptions, closures (lambdas), proxies, the JIT hook |
| `runtime/nabu_classfile.c` | the class file reader (directories and jars, with a zip reader and an inflater of its own), the registry of classes and fields, and the natives (`register_native`) that stand in for the JDK |
| `runtime/jit/` | the JIT: a Rust crate `nabu_jit` (a `cdylib`) that uses [Cranelift](https://cranelift.dev/) |
| `runtime/test_run.c` | a driver that runs `main` of a class file on the interpreter alone: `test_run <file.class> <ClassName>` |
| `runtime/jtest/`, `runtime/run-interp-jdk-tests.sh`, `runtime/run-interp-tests.sh` | the tests (see [Testing](#testing)) |

## How it works

- **One slot per value.** The operand stack and the local variables are arrays of `void *`. An `int` is its value, a `long` or `double` is one slot too (its 64 bits; `float` its 32 bits). JVM local variable numbers are kept (a `long` or `double` takes two numbers), and `pop2` and the `dup2` family look at a per-method analysis of the bytecode to know which entries are wide.
- **Objects** are a 16-byte header (a pointer to the type information, then the monitor words) followed by one 8-byte slot per field, with the fields of a superclass first. **Arrays** are the length (4 bytes), the element size (4 bytes) and the elements. A **`String`** is a plain C string (`char *`): the interpreter does not use the `String` layout of the compiled runtime or of the JDK.
- **Boxes.** An `Integer` (and a `Short`, a `Byte`, and a `Long` in the range of an `int`) is its raw value; a boxed 0 of any number type is a tagged value, so that it is not the null pointer. A `Boolean` and a `Character` are tagged values too. A `Double`, a `Float` and a `Long` beyond the `int` range are objects of the JDK class with their bits in the field `value`.
- **Class objects** are interned: `X.class`, `getClass()` and `Class.forName` give the same object for the same class.
- **Dispatch.** `invokevirtual` and `invokeinterface` look at the class of the receiver and walk up through the superclasses and the interfaces (default methods come last). A native of the interpreter wins over JDK bytecode of the same method. A native that is registered on an interface (`Iterator`, `Comparable`, `CharSequence`) hands the call to the implementation of the receiver when that is an object of the interpreter.
- **Exceptions.** `try`/`catch`/`finally` work, and a `catch` type matches through the class hierarchy. Code of the program throws `NullPointerException` for a null array, field access or receiver, `ArrayIndexOutOfBoundsException` for a bad index and `ArithmeticException` for a division by zero. The JDK classes are lenient: a null array reads as 0 and a store is dropped, because they run without all of their static initialization.
- **`invokedynamic`:** string concatenation, lambdas (`LambdaMetafactory`, including method and constructor references) and the `toString`, `hashCode` and `equals` of records (`ObjectMethods`) are supported. Pattern `switch` (`SwitchBootstraps.typeSwitch`: type patterns, guards, `null`, string, integer and enum constant labels, record patterns) works too. Dynamic constants (`ldc` of a `CONSTANT_Dynamic`) work for `nullConstant`, `primitiveClass`, `getStaticFinal`, `enumConstant` `invoke` of a static method with constant arguments, `explicitCast` (from an int), `fieldVarHandle`, `staticFieldVarHandle` and `arrayVarHandle`, and a dynamic constant may be the argument of another one. The value of a `static final` field with a `ConstantValue` attribute is there from the start.
- **System properties**: `System.getProperty`, `setProperty`, `clearProperty`, `getProperties`, `lineSeparator` and `getenv` work on a `java.util.Properties` that is made on first use, with `line.separator`, `file.separator`, `user.dir`, `user.home`, `os.name`, `file.encoding` and the like (`java.version` says `25`; the values are those of the machine, not of a JDK).
- **Method handles** (`Lookup.findStatic`, `findVirtual`, `findSpecial`, `findConstructor`, `findGetter`/`findSetter` and the static ones, `unreflect*`, `bind`; `invoke`, `invokeExact`, `invokeWithArguments`, `bindTo`, `asType`; `MethodHandles.insertArguments`, `dropArguments`, `filterReturnValue`, `filterArguments`, `constant`, `identity`, `guardWithTest`, `explicitCastArguments`) are done by the interpreter itself, without the JDK's LambdaForms. Arguments are passed as they are: `asType` only changes the type and there is no boxing or widening between the call site and the target.
- **Call sites and invokers**: `MutableCallSite`, `VolatileCallSite` (`setTarget`, `dynamicInvoker`), `SwitchPoint`, `exactInvoker`, `invoker`, `dropReturn`, and `invoke` on a method with variable arguments.
- **The end of the program**: shutdown hooks run also when `main` returns, and `Thread.setDefaultUncaughtExceptionHandler` is used.
- **The JDK's own native libraries** (`net`, `nio`, `extnet`, `prefs`, `management`) count as loaded, so `HttpClient`, `HttpURLConnection` and `Preferences` run (on macOS `Preferences` only reads defaults: it cannot store). With a `java.home` (`NABU_JAVA_HOME` or `JAVA_HOME`) the trust store of that JDK is used. The figures of `MemoryMXBean` are fixed, like those of `Runtime.totalMemory`.
- **`System.setOut` and `setErr`**, and a `PrintStream` of the program, write where they were told to.
- **Memory**: in a native executable, and in a `test_run` built with `gc_boehm.c`, the objects and arrays of the program are collected. `WeakReference`, `SoftReference`, `PhantomReference` and `WeakHashMap` follow the collector; a `ReferenceQueue` gets the cleared references when it is polled. Strings, `StringBuilder`s and lambdas are collected too: a native that returns a `String` allocates from the collector, a `StringBuilder` keeps its text in a slot of the object, and the set that tells lambdas from other objects holds them weakly. Four million short-lived strings, builders, lambdas or boxes stay at the 142 MB the collector starts with. `test_run` built with `gc_none.c` collects nothing.
- **Class loaders**: a class belongs to the loader that defined it. Two `ClassLoader` objects of the program that define one name have two classes, each with its own statics; a class asks for the classes it uses through its own loader (`loadClass`, then `findClass`), so `getClassLoader`, `findLoadedClass`, `Class.forName(name, init, loader)`, a `LinkageError` for a second definition and hidden classes (`Lookup.defineHiddenClass`) behave as on a JVM. Classes of the classpath and of the JDK share the one loader of the classpath.
- **Virtual threads**: with the collector, `Thread.ofVirtual`, `Thread.startVirtualThread` and `Executors.newVirtualThreadPerTaskExecutor` use the JDK's `VirtualThread` on continuations: each runs on a stack of its own (8 MB of address space, committed when used) and parks without holding a thread. Twenty thousand sleeping virtual threads run in about 11 s. A virtual thread that holds a monitor (`synchronized`, `Object.wait`) stays on its carrier. `NABU_CONTINUATIONS=0` turns this off; without the collector a virtual thread is a thread of its own, so a few hundred are the limit.
- **Monitors are real**: `synchronized` blocks and methods (`monitorenter`, `monitorexit`, `ACC_SYNCHRONIZED`) keep an owner and a count per object, are re-entrant, and a thread that meets a monitor of another thread waits for it (state `BLOCKED`), also when the owner sleeps, joins or waits inside. `Object.wait` gives the monitor up while it waits and takes it back, with the same count, before it returns (also when it is interrupted); `notify` wakes one waiter, `notifyAll` all; `Thread.holdsLock` works. A null lock and a `wait` without the monitor are let through instead of throwing. A method with a `synchronized` block is never JIT-compiled. Threads (`Thread.start`, `join`, `sleep`, `isAlive`, `getState`, `interrupt`, `Thread.currentThread()` also on the main thread, `Object.wait` and `notify`, `LockSupport.park` and `unpark`) are real threads that run one at a time under the lock of the runtime, which is handed over only where a thread blocks (sleep, join, wait, park, the end of a thread). `ThreadLocal`, `ReentrantLock` and its conditions, `CountDownLatch`, blocking queues, `FutureTask`, `ThreadPoolExecutor`, `ScheduledThreadPoolExecutor`, `ForkJoinPool` (`RecursiveTask`, `CompletableFuture` async methods, parallel streams, `newWorkStealingPool`) run from the JDK's bytecode on top of that (the worker threads take turns, so a parallel stream gives the right result but no speed-up); a `VarHandle` (`findVarHandle`, `findStaticVarHandle`, `arrayElementVarHandle`) is done by the interpreter itself. The lock of the runtime is handed over only where a thread blocks, so a thread that spins without blocking keeps the others waiting.
- **Instructions not supported:** `jsr` and `ret`.

## The JDK in the interpreter

There are two sources:

1. **Natives.** `nabu_classfile.c` has several hundred of them: `String`, `StringBuilder`, `StringJoiner`, `Math`, `Character`, the wrapper classes, `Arrays`, `System.arraycopy`, `Class` and reflection (`getMethod`, `getDeclaredField`, `invoke`, `newInstance`, …), `Proxy`, `ServiceLoader`, `Unsafe`, `SharedSecrets` and a few more. A native has the name, the class and the descriptor of the method it replaces.
2. **JDK bytecode.** When the directory `$NABU_DEV_DIR/jdkclasses/classes` exists (default `NABU_DEV_DIR` is `/tmp/opencode`), classes the interpreter does not know are read from there: the JDK's own bytecode of `java.base`. The test script builds it with `jimage extract --dir x --include 'regex:/java.base/(java/(lang|util|io|net|nio|security|text|time|math)|jdk/internal/(util|access|math))/.*' $JAVA_HOME/lib/modules`.

**Static initializers of JDK classes** run for `java/util/`, `java/math/`, `java/time/` and `java/lang/` (not `java/lang/reflect/`, which the natives handle: with `NABU_JDK_CLINIT` set to include it, `Proxy` and `Field.get` of a private field stop working, and nothing that works needs it). The environment variable `NABU_JDK_CLINIT` replaces that list: prefixes separated by a colon, a prefix with `-` in front excludes, and an empty value switches the initializers off.

What runs, checked against the output of a real JVM by the tests: `ArrayList`, `LinkedList`, `HashMap` and `HashSet` also with your own classes as keys (with `equals` and `hashCode`), `TreeMap`, `LinkedHashMap`, `EnumMap`, `EnumSet`, `Collections.sort`, `Arrays`, streams and collectors (`map`, `filter`, `collect`, `joining`, `partitioningBy`, `toList`, `reduce`), `Optional`, `String.join`, `String.split`, `String.replaceAll`, `Pattern` and `Matcher` (groups, named groups, flags, `find`, `matches`; the JDK's own bytecode runs them), `BigInteger`, `LocalDate`, `Random`, `Class.forName`, reflection by name (`getMethod`, `getDeclaredField`, `getConstructor`, `invoke`, `Field.getInt`, `Array`, `Class.getModifiers`; also for a class that the program only names, like `Box.class`), `Proxy`, `ServiceLoader` (also from `META-INF/services` in a jar) and enums with constant bodies.

What does not: the JDK code that reads the byte array of a `String` itself (a `String` is a UTF-8 C string here, see the bullet on strings below), `MethodHandle` beyond the list above (`asSpreader`, `asCollector`, `permuteArguments`, `foldArguments`, `catchException`, `loop` combinators, `MethodHandleProxies`), and the many JDK classes nobody has tried. The message `interp: unknown method <class>.<method><descriptor>` names what is missing.

## The JIT

The interpreter counts the calls of each method. A method that has been called 100 times, or that contains a loop (at its first call), is handed to `libnabu_jit`, which turns its bytecode into machine code with Cranelift. What the JIT does not understand stays interpreted.

**What is compiled:** static and instance methods of the program, not JDK classes. Everything with `int`, `long`, `float` and `double` arithmetic, conversions and comparisons; branches and loops; `switch` (`tableswitch` and `lookupswitch`, when nothing else is on the stack); `try`, `catch` and `finally`; arrays of every type with null and bounds checks; fields and statics; `new` and constructors; `instanceof`, `checkcast` and `athrow`; calls of static, special, virtual and interface methods. A virtual or interface call looks at the class of the receiver, with a cache per call site. A recursive call of the method itself goes straight to the machine code. Calls of JDK methods and natives, `invokedynamic` and `getstatic` of JDK fields (such as `System.out`) are done by the interpreter, through a one-instruction method.

**Where it is found:** `nabu_jit_init` is loaded with `dlopen` (`LoadLibrary` on Windows) from the file named by `NABU_JIT_LIB`, or else from `libnabu_jit.so` (`nabu_jit.dll` on Windows) on the library path. The JIT also builds and runs on Windows (tested with MinGW `gcc` and the MSVC build of the Rust library: the JIT tests give the same output as `java`), but the test script of the repository only runs it on POSIX. Build it with `cargo build --release` in `runtime/jit` (Rust, and the crates `cranelift-codegen`, `-frontend`, `-jit`, `-module`, `-native`).

| Variable | Meaning |
|---|---|
| `NABU_JIT=0` | do not use the JIT |
| `NABU_JIT_LIB=<file>` | the JIT library |
| `NABU_JIT_THRESHOLD=<n>` | number of calls before a method is compiled (default 100) |
| `NABU_JIT_TRACE=1` | print each method that is compiled or not, and the opcode that was the reason it was not |

A compiled method is a C function `int64_t f(const int64_t *args)`: one 64-bit value per argument, and the result in the same form.

**What it gains.** Measured on x86-64 under WSL2, one process each, with the JIT and with `NABU_JIT=0`:

| Program | Interpreted | With the JIT |
|---|---|---|
| recursive `fib(27)` | 0.79 s | 0.03 s |
| a loop of 3 million iterations in one method | 2.3 s | 0.03 s |
| a sieve of 2 million numbers and a 300×300 matrix | 4.9 s | 0.04 s |
| a loop with polymorphic virtual calls and fields | 2.75 s | 0.15 s |

These are small programs that spend all their time in compiled methods. Code that mostly calls JDK methods gains little, since those calls go through the interpreter.

## Environment variables

| Variable | Meaning |
|---|---|
| `NABU_CLASSPATH` | directories and jars with the classes to load (`:` or `;`) |
| `NABU_DEV_DIR` | the directory with `jdkclasses/classes` and `services.txt` (default `/tmp/opencode`) |
| `NABU_JDK_CLINIT` | prefixes of the JDK classes whose static initializer runs (see above) |
| `NABU_TRACE_EXC=1` | print the exceptions the interpreter creates, null receivers, array errors and the static initializers it runs |
| `NABU_TRACE_CALLS=1` | print every method that is invoked |
| `NABU_JIT`, `NABU_JIT_LIB`, `NABU_JIT_THRESHOLD`, `NABU_JIT_TRACE` | the JIT, see above |

## Testing

`runtime/run-interp-jdk-tests.sh` builds `test_run` with `gcc`, extracts the JDK classes with `jimage`, compiles the test classes of `runtime/jtest/` with `javac`, and runs them; most tests compare their output with the output of `java`. When `cargo` is on the path it also builds the JIT and compares every program with the JIT on, with the JIT off and with a real JVM. `runtime/run-interp-tests.sh` runs the smaller, older tests. Both are POSIX scripts (Linux, macOS, or WSL on Windows); a JDK must be on the `PATH`.

```
cd runtime
bash run-interp-jdk-tests.sh      # prints PASS or FAIL per test
bash run-interp-tests.sh
```

`OpenWorldInterpreterE2eIT` (module `native-backend`) tests the interpreter inside a native executable.

## Known gaps

- A `String` is a UTF-8 C string, and Java sees UTF-16 units: `length`, `charAt`, indexes, `substring`, `hashCode` (so the iteration order of a `HashMap` is that of the JVM), `compareTo`, case mapping, the index methods of `StringBuilder` and the width of `String.format` work on those units. The char 0 is kept as the two bytes C0 80 and written as a zero byte by `getBytes` and `System.out`; a lone surrogate is kept as three bytes and written as `?`. The JDK code that reads the byte array of a `String` itself does not run: the encodings (`new String(byte[])`, `getBytes`, the UTF-8, ISO-8859-1, US-ASCII, windows-1252, UTF-16 and UTF-32 charsets; malformed bytes become U+FFFD and `Files.readString` throws `MalformedInputException`), `toCharArray`, `chars`, `lines`, `strip`, `split`, `join`, `StringBuilder` and `StringBuffer`, `StringJoiner`, the concatenations of `StringConcatHelper` and `String.format` are natives. Not done: the `capacity()` of a `StringBuilder` (the length plus 16) and the locale of `toUpperCase(Locale)` (always the root locale).
- The JIT does not compile JDK classes, a `switch` with other values on the stack, `multianewarray`, and `jsr`/`ret`.
- Objects and strings cannot cross the border between compiled code and the interpreter in a native executable.
- Threads run one at a time (see above): no parallelism. A thread that spins gives its turn up every 10000 backward branches (`NABU_PREEMPT_BRANCHES`), in the interpreter and in JIT-compiled code, also inside the `toString`, `equals` and `hashCode` that a native calls (a concatenation, `String.valueOf`, a builder, `format`, `Objects.equals`, a hashed key), inside `Method.invoke` and in a `<clinit>`. A loop inside a native method itself (C code) does not give its turn up; the natives that block (sleep, wait, park, join, pipes, sockets, `waitFor`) do.
