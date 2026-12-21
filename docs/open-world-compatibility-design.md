# JVM compatibility of the open-world runtime

Status: proposal (issue #74). Measured 2026-12-20.

## Summary

- "Run arbitrary bytecode like a JVM" has no end. This proposes a bounded goal: **a plugin that is an ordinary Java
  library, long-running, behaves as on the JVM**, in four steps.
- The largest gap is not an API but memory: **the interpreter never frees an object**.
- JNI, JVMTI and agents, the module system and a sandbox for plugin jars stay out, as the issue already says.

## The measurement

23 small programs, each on an area the tests of the interpreter did not aim at, run with `java` (JDK 25) and with the
interpreter alone (`runtime/test_run.c`) on Linux (WSL), with the classes of all JDK modules available. The interpreter
was not tested inside a native executable, nor on Windows or macOS, and the JIT was off.

Same output (10): ciphers, MACs, RSA signatures; `java.util.logging`; serialization; XML parsing and writing; text
formats, time zones, collation; strings with non-ASCII text; annotations and generic signatures; reflection on arrays,
fields, methods and proxies; loading a missing native library; a loop that allocates (the output, not the memory).

## What differs

| Area | What happens | Cause |
|---|---|---|
| `HttpClient`, `HttpURLConnection`, `ServerSocketChannel` with a `Selector` | `UnsatisfiedLinkError: no extnet` | the JDK loads a library of its own that the runtime does not stand in for |
| `Preferences` | `UnsatisfiedLinkError: no prefs` | the same |
| Shutdown hooks; `Thread.setDefaultUncaughtExceptionHandler` | the hook does not run; the handler is not called | not wired up |
| `clone()` of a class that is not `Cloneable` | no `CloneNotSupportedException` | no check |
| `registerMBean` on the platform `MBeanServer` | `NotCompliantMBeanException` for a JDK bean | not looked into |
| `MethodHandle.asSpreader`, `asVarargsCollector`, `SwitchPoint`, call sites | `ArrayIndexOutOfBoundsException` at the first of them | method handles are done by the interpreter itself, for a part of the API |
| A `ClassLoader` of the program with `defineClass` | the class is `java.lang.Object` | classes are not per loader |
| `defineHiddenClass` | `lookupClass()` is null | the same |
| `java.lang.foreign` (`Arena`, downcalls) | `IllegalArgumentException`, unknown method | not implemented |
| `WeakReference`, `PhantomReference`, `WeakHashMap` | never cleared | nothing is collected |
| Memory: 3 million short-lived lists | 1414 MB peak against 79 MB (12.7 s against 0.1 s) | objects come from `calloc` and are never freed |
| 1000 virtual threads | same output, but 22 s, and `cannot create a thread` under a limit of 12 GB of address space | each thread of the program reserves a 32 MB stack; a virtual thread is such a thread |

A probe stops at its first failure, so there can be more behind each of these.

## Proposal

**Step 1. The missing pieces.** The libraries `extnet` and `prefs`, shutdown hooks, the uncaught exception handler,
`CloneNotSupportedException`, the platform MBean server, and the rest of `MethodHandle`. Independent of each other.
Done when those probes give the output of `java`.
Done: `runtime/jtest/MissingPiecesTest.java` and `ModulePiecesTest.java`. The causes were partly other than the table
says: most of `MethodHandle` was there; what was missing were variable arguments, invokers and call sites.

**Step 2. Memory.** The interpreter allocates its objects from the collector of the runtime, and the roots it keeps in
memory of its own (frames, statics, monitors, threads, JIT code) are known to the collector. Then `WeakReference` and
friends follow the collector. Done when the allocation probe stays within a small multiple of the JVM's memory and the
reference probe matches. This is the step with the most risk: a missed root gives a crash far from its cause.

Done: objects and arrays are collected and references follow the collector (the allocation probe went from
1414 MB to 142 MB; `java` uses 79 MB). Strings, `StringBuilder`s and lambdas are collected too (4 million short-lived ones
of each stayed at 142 MB, where they took 269, 597 and 863 MB before): a native that returns a `String` runs in "string
mode", where its allocations come from the collector; the text of a `StringBuilder` is in a slot of the object; the set of
lambdas holds them weakly. Found by forcing a collection every 200 allocations: arrays of references made by reflection and
for stack traces were not scanned.

**Step 3. Class loaders.** A class belongs to the loader that defined it; `defineClass` and hidden classes work. This is
what libraries that generate classes (proxies of frameworks, mocks, expression compilers) need.

Done: a `ClassLoader` object of the program (not the loader of the classpath) gets an id when it defines or is asked for a class. A class it defines gets the internal name `<name>\x01<id>`, so statics, methods and fields are per loader, and `Class.getName` shows the name without the suffix. The class names in the constant pool of such a class are looked at through its loader (`loader.loadClass`, which a loader may override: parent first, then `findClass`). `getClassLoader`, `getParent`, `getName`, `findLoadedClass`, `Class.forName(name, init, loader)`, the context class loader of a thread, the `LinkageError` for a second definition of a name, and `Lookup.defineHiddenClass` with `Class.isHidden` work. Tested by `runtime/jtest/ClassLoaderTest.java`. The parameter, return and field types that reflection reads from descriptors are resolved through the loader of the declaring class too.

**Step 4. Virtual threads as continuations**, as the compiled runtime has them, instead of one native thread each.

Done: with the Boehm collector (and `NABU_CONTINUATIONS` not `0`) `ContinuationSupport.isSupported0` is true, so `Thread.ofVirtual` makes the JDK's own `VirtualThread`, which runs on a `Continuation` that a ForkJoinPool carrier mounts. The interpreter provides the natives of that: `Continuation.enterSpecial` runs the body on a stack of its own (a fiber on Windows, `ucontext` on Linux and macOS, 8 MB, committed as it is used), `doYield` goes back to the carrier, `pin`/`unpin`, `Thread.setCurrentThread` and `currentCarrierThread`. The state that the interpreter keeps per thread (frame chain, depth counters, stack limit, jump buffer) moves with the continuation, a parked stack is a root region for the collector as in `jcl_lite.c`, and a virtual thread that holds a monitor is pinned (the monitors belong to the carrier). `Thread.sleep`, `join`, `isAlive`, `getState` and the interrupt flag follow the JDK's code for a virtual thread. 20000 virtual threads that sleep run in 11 s and 1.3 GB. Without the collector (`gc_none`) a virtual thread is still a thread of its own. Tested by `runtime/jtest21/VirtualThreadsTest.java`; on macOS the thread-local variables are read through a call that the compiler cannot reuse (clang kept the address of the first carrier's variables when a continuation went on another carrier: CI crash in the exception trace); the fibers of Windows run the test too (`runtime/run-interp-win-vthreads.sh`, a CI job, MinGW and the vendored collector; 20000 sleeping virtual threads in 12 s).

Order: 1, 2, 3, 4. Step 1 is many small gains; step 2 is what stands between the interpreter and a program that runs
for more than a short time.

## Not proposed

- **`java.lang.foreign`.** Downcalls need a way to call any C signature at run time (libffi or generated code). Worth it
  only with a plugin that needs it.
- **Objects that cross the border** between compiled and interpreted code as more than handles (#109 keeps the two
  object models apart).
- **Speed.** The interpreter is far slower than the JVM; the JIT is the lever there and has its own open ends.
- JNI, JVMTI and agents, the module system, a sandbox for plugin jars.
