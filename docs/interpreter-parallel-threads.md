# The interpreter without the lock between threads

Issue #74, follow-up of "threads run one at a time". Status: **phases 1 (inventory) and 2 (threads and monitors) are done; the interpreter still does not run in parallel: the tables of phase 3 are not guarded.**

## Where we are

The threads of the interpreter are real pthreads that take turns under one ticket lock (`nabu_gil_*` in `nabu_runtime.c`). The lock is handed
over where a thread blocks (sleep, wait, park, join, pipes, sockets, `waitFor`) and every 10000 backward branches (`interp_safepoint`). The
compiled runtime already has a mode without that lock (`nabu_parallel`, with a wake-up aimed at one thread: `nabu_waiter_*`, `nabu_keyq_*`);
`nabu_interp_thread_start` switches it off (`jthread_activate`).

`NABU_INTERP_PARALLEL=1` (experiment, default off) leaves it on. The interpreter then **does not work**: a plain run of `ThreadsTest`,
`Threads2Test`, `MonitorsTest` and `ForkJoinTest` hangs or ends in `double free or corruption`. A test with two threads that call methods, take
a monitor and join (`runtime/jtest/ParallelTest.java`) gives the right answer, which makes it a usable probe. For the waits the interpreter
polls (`jt_block`, every 0.2 ms) instead of waiting for `nabu_gil_signal`, which is a no-op without the lock.

## The inventory

`runtime/run-interp-tsan.sh [Test]` builds the interpreter with ThreadSanitizer and runs a test with `NABU_INTERP_PARALLEL=1`. Four tests
(ParallelTest, ThreadsTest, Threads2Test, MonitorsTest) gave about 1400 reports, more than a hundred different pairs of places. They fall in
these groups (file and function; line numbers are of the commit that added this document):

| # | Shared state | Where | Kind | What it needs |
|---|---|---|---|---|
| 1 | The call counters, JIT queue and poll budget of a method | `invoke_plain_run` (`nabu_interpreter.c` ~3520-3640: `calls`, `jit_deferred`, `interp_poll_budget`), `nabu_interp_invoke` | counters, lazily made records | relaxed atomics (a lost count is harmless); a record made once under a lock or with a compare-and-swap |
| 2 | Lazily filled fields of a method (`nparams`, `is_void`, `native`, `default` flags) | `method_nparams`, `method_is_void`, `invoke_param_count`, `invoke_returns_void`, `invoke_is_default_method`, `strict_nulls` | idempotent caches | make the field once with a release store; readers load with acquire |
| 3 | The tables of methods and classes | `nabu_interp_register_method`, `method_index_*`, `class_first_*`, `class_methods_add`, `nabu_interp_find_method`, `nabu_interp_resolve_in_hierarchy` (and its `resolve_cache`), the itable (`itable_lookup`, `itable_insert`), `native_method_for` (`buckets`) | growing hash tables, rebuilt with `realloc` | one lock for writers; readers need a stable table: publish a new table with a release store and never free the old one before the threads are past a safepoint, or take a read lock |
| 4 | Fields of classes | `nabu_interp_register_field_ex`, `field_idx_rebuild`, `nabu_interp_field_index`, `own_field_count*`, `field_key_hash` (`nabu_classfile.c` ~190-280) | the same, rebuilt on every class load | the same |
| 5 | Class loading | `hier_register`, `member_sig_add`, `source_file_add`, `class_signature_put`, `make_class_object`, `strmap_put` (`nabu_classfile.c`) | tables that grow while a class loads | one lock around "load a class" (re-entrant: loading runs `<clinit>`) |
| 6 | Static data and class initialization | `static_slot`, `static_hash_put`, `statics_count`, `ensure_clinit`, `clinit_started_set`, `clinit_done_set`, `clinit_running_*` (`strset_*`) | tables, and the JLS 12.4.2 protocol | a lock for the tables; `<clinit>` needs the real protocol (another thread waits until the class is initialized; deadlock detection is not needed to begin with) |
| 7 | Interned strings | `nabu_interp_intern` (`intern_n`) | table | a lock; interning is rare |
| 8 | Monitors | `jmon_find`, `jmon_acquire`, `jmon_release_if_idle`, `jmon_notify`, `jmon_table`, `jmon_spare`, `nabu_interp_monitor_enter/exit`, `nabu_interp_object_wait` | the table of monitors and the owner and count, built on "nobody else runs" | a lock per monitor (or a hash of locks) plus a condition; the waiters of `wait` and `join` get a waiter (`nabu_waiter_*`), which replaces `jt_block` |
| 9 | Threads | `jthreads` list, `jt_is_done`, `jthread_main`, `jt_wait`, `nabu_interp_thread_getState`, `thread_interrupt`, `park/unpark` | state words read and written by two threads | atomics for the state and the interrupt flag; wake-ups through `nabu_waiter_wake` |
| 10 | `Unsafe` | `native_unsafe_casInt`, `getAndAddInt`, `getAndBitwiseAndInt`, `putInt`, `putRef` | plain loads and stores where the JDK expects atomics and volatile semantics | real compare-and-swap and fences; the JDK's `AtomicInteger`, `ConcurrentHashMap` and queues rely on it |
| 11 | Pending exceptions, native depth, frame pools | `interp_pending_exception`, `interp_native_depth`, `frame_new` | global variables | thread-local (`NABU_TLS_VAR`, as `interp_stack_lo` already is); the continuations save and restore them |
| 12 | Memory | `malloc` of a record that another thread reads (`strcmp` on a name read before the writer finished) | publication | release stores of the pointer |

Groups 1, 2, 7 and 12 are small. Groups 3 to 6 are the real work (a lock and a way to read without it). Group 8 and 9 decide whether `wait`,
`join`, `park` and the executors work. Group 10 decides whether the JDK's own concurrent classes are right.

Not seen yet, because the four tests stop early or never get there: the JIT (a method is compiled by `libnabu_jit` while another thread
runs it), the collector (Boehm's `GC_pthread_create` is used, but the interpreter keeps pointers in its own structures: the stack roots of
a thread and of a continuation), the blocking natives (`fio_wait_begin` and friends call `nabu_gil_release`, a no-op without the lock),
`Method.invoke`, reflection caches, `ServiceLoader`, and everything in `nabu_classfile.c` with a function-local `static` (a cache).

## Plan

1. **Phase 1 (this document):** the inventory, the switch, the probe and the script.
2. **Phase 2: threads and monitors (done).** Groups 8, 9 and 11: waiters instead of polling, a lock per monitor, atomic thread state, thread-local
   exception state. The test: `ParallelTest`, `MonitorsTest` (plain, then TSan).
3. **Phase 3: the tables.** Groups 1 to 7 and 12, one lock per table group and lock-free reads where the profile says so. The test: the
   whole suite with `NABU_INTERP_PARALLEL=1`, then TSan on the thread tests until it is quiet.
4. **Phase 4: `Unsafe`, the JIT and the collector.** Group 10, a JIT that does not compile a method twice, roots of all threads.
   The test: the Boehm suite and the stress run with the switch on; a parallel benchmark.
5. **Phase 5: default on.** The lock stays behind `NABU_GIL=1`, as in the compiled runtime. The preemption of spinners
   (`interp_safepoint`) stays for the single-lock mode.

Every phase must leave the default (the lock) as it is today: the suites (109 and 8), the Boehm run and the stress run pass with the switch off.

## Phase 2: what was done

With `NABU_INTERP_PARALLEL=1` (default off):

- **One mutex and one condition for the state of threads and monitors** (`jrt_mu`, `jrt_cv`, `jrt_lock`/`jrt_unlock`/`jrt_signal` in
  `nabu_interpreter.c`; the lock is re-entrant through a per-thread depth). It guards the list of threads, the state, interrupt flag and
  permit of a thread, the table of monitors, owners, counts and the waiters of `Object.wait`. Every change that a waiter may wait for
  broadcasts. `jt_wait` (sleep, join, park, monitor entry, `wait`) waits on the condition; with the lock between the threads it is the
  `nabu_gil_wait` it was. One global mutex is simple and correct; a mutex per monitor with a waiter per thread (`nabu_waiter_*`) is the
  refinement for when a profile asks for it.
- **The pending exception is per thread** (`interp_pending_exception` reads a thread-local variable in this mode, the old global
  otherwise: compiled code stores into the global). The JIT is off in this mode (`jit_load`), because it shares that variable and the
  poll budget.
- `jthread_main`, `Thread.start`, `isAlive`, `getState`, `interrupt`, `isInterrupted`, `interrupted`, `park`/`unpark`, `holdsLock`,
  `notify` and `notifyAll` take the mutex; the end-of-program wait takes a snapshot of the list.

Result: `ParallelTest` and `ThreadsTest` give the output of java without the lock; under ThreadSanitizer the races of groups 8, 9 and 11
are gone (what is left of the first inventory is in groups 1 to 7, 10 and 12). `MonitorsTest` and `Threads2Test` still end in memory
corruption, which is the unguarded tables of phase 3. With the switch off nothing changed: the suites (111 and 8) and the Boehm run pass.

## Phase 3: what was done

Without the lock between the threads (`NABU_INTERP_PARALLEL=1`) the shared tables are now guarded by one re-entrant mutex, the world lock
(`nabu_world_lock/unlock`, a no-op unless the switch is set; the switch is read at process start so that a lock and its unlock agree).

* **Tables behind the lock**: methods (register, by id, find, per class), itable, native method cache, resolve cache and hierarchy resolve,
  statics, interning, closures, tagged boxes, and in the class loader the field index and counts, hierarchy (super, interfaces), source files,
  class objects, method info and class loading (`WORLD_FN*` wrappers in `nabu_interpreter.h`). Records never move or get freed, so a returned
  pointer stays valid.
* **Natives run with the lock** (they touch the class loader and the registries). A native that blocks (`Object.wait`, `Thread.join`,
  `Thread.sleep`, `Unsafe.park`) or calls back into Java (`nabu_interp_invoke`) gives it up (`world_suspend/world_resume`), so Java code and
  waits never run under it. `nabu_gil_release/acquire` call the same hooks.
* **`<clinit>`**: the class is claimed under the lock before the initializer runs, other threads wait until it is done (JLS 12.4.2), the owner goes on.
* **Lazy fields and counters** (`nparams`, void return, null mode, call counts, JIT hints, the preemption budget) are relaxed atomics.

Result: `ThreadsTest`, `Threads2Test` (apart from Unsafe), `MonitorsTest` and `ParallelTest` equal java and are quiet under TSan. What is left
is phase 4: Unsafe atomics against plain field access, the JIT, and the collector roots.

## Phase 4: what was done

* **Fields and statics**: `getfield/putfield/getstatic/putstatic`, reference array loads and stores, the field and static method handles
  and the Unsafe get/put of int, long and reference are acquire loads and release stores (`SLOT_GET/SLOT_SET`), so a volatile field
  is ordered where it matters (arm64) and plain, Unsafe and VarHandle accesses to one location are not a data race.
* **VarHandle** was a load followed by a store: compareAndSet, compareAndExchange, getAndSet, getAndAdd and getAndBitwise are now real atomic
  operations of the size of the element (`vh_rmw`).
* **Lazy per-method data**: `wide_masks` is published whole (compare and exchange), `reentrant` and the call-site target are atomics.
* **JIT**: stays off with `NABU_INTERP_PARALLEL=1` (`jit_load` returns 0); compiled code would need the pending exception and the call
  counters of its host to be per thread, which is left for later.
* **Collector**: the thread tests also equal java with the Boehm build in parallel mode.

Checked: `ThreadsTest`, `Threads2Test`, `MonitorsTest`, `ForkJoinTest`, `ParallelTest` equal java and are quiet under TSan; the same four
equal java with Boehm. Left for phase 5: default on, the lock between threads behind `NABU_GIL=1`, the JIT in parallel mode, a long stress run.

## Phase 5: what was done

Threads now run in parallel by default. `NABU_GIL=1` (or `NABU_INTERP_PARALLEL=0`) brings back the lock between the threads.

* **Switch**: `interp_parallel_wanted()`, read once at process start (the world lock must see the same value at lock and unlock).
* **JIT**: single threaded programs keep it. The first thread start deoptimizes every compiled method (compiled code shares one pending
  exception) and from then on nothing is compiled.
* **Natives no longer run under the world lock.** That serialized everything (four threads were twice as slow as with the lock between
  the threads). Only the table accessors take it, and the hot reads do not: `method_by_id` (a never freed array, atomic count), the
  closure table (a read-write lock), field indexes (cached in the constant pool entry), and the class initialization check (a flag on the
  method). Four threads on a map and string workload: 1.4-1.8 s with the lock between the threads, 0.45-0.65 s in parallel; one thread is as fast.
* **Blocking**: every `jt_wait` gives the world lock up before it takes the runtime mutex, so the two never nest the other way round.
* **Bugs found on the way**
  * The exception table was searched with the pc *after* the instruction and an inclusive end, so a call right before a `try` block was
    caught by its handler: an interrupt in `lockInterruptibly` ran the `finally` of `LinkedBlockingQueue.take` and threw `IllegalMonitorStateException`.
    It used the instruction that threw (`op_pc`, end exclusive) now. This was latent with the lock between the threads.
  * `FileInputStream.available()` was 0 for a pipe, so the thread that drains a child's output when the child ends lost it; it asks `FIONREAD` now (POSIX).
* **Checked**: all suites pass in the default (parallel) mode, with the lock (`NABU_GIL=1`) as before, with Boehm and on Windows fibers; the
  thread tests equal java 30 times in a row and are quiet under TSan.

Left: Windows pipes for `available()`, a long stress run (the JIT in parallel mode is done, see below).

## The JIT with threads in parallel

* Compiled code kept its own idea of the pending exception in one place: the check after a method calls itself (every other call reports
  a pending exception through its return value, from the host functions, which use the per thread slot). That check asks the host
  (`pending_fn`) once the threads run in parallel, and reads the global before that, so a program with one thread pays nothing.
* The first thread start no longer deoptimizes everything. A method is compiled by the first thread that finds it hot (`jit_attempted`
  is claimed with an exchange), published with a release store of `compiled_fn`, and `jit_deferred` is per thread.
* `jtest/JitThreadsTest` runs recursion that throws, loops and counters on four threads with the JIT on (the same as java, 30 runs in a row).
  A fib benchmark is as fast as before; four threads of the same work are about as fast as one thread of 1/4 of it.
* TSan reports one race inside the Rust compiler (its own mutex is not seen by TSan); nothing else.

## Stress test

`runtime/run-interp-stress.sh [rounds] [copies]` (after `run-interp-jdk-tests.sh`, which leaves the fixtures) runs the thread tests (`ThreadsTest`,
`Threads2Test`, `MonitorsTest`, `ForkJoinTest`, `ParallelTest`, `JitThreadsTest`, `StreamsTest`, `ApiConcurrencyTest`, `VirtualThreadsTest`,
`ProcessTest`) many times, several copies at once so that the machine is oversubscribed, plain, with the collector and with the JIT
(threshold 5); every output must equal that of java. 20 rounds of 4 copies (80 runs per test and mode, 30 groups) pass.

What it found, all with the JIT on:
* `jit_synth` kept its cache as four loose fields: a reader saw the class and index of one entry and the method of another, and called the
  wrong method (a ForkJoin sum came out short). The entries are immutable records now, published with a release store.
* `jit_hierarchy_ready` read the class initialization sets without the world lock.
* The JIT compiled at exit (`atexit` waits for the other threads, which run hot code), after the Rust thread locals of the main thread were
  destroyed: the library panicked and aborted the process. Nothing is compiled once the exit has begun.

## Windows pipes

The interpreter does not start processes on Windows (`ProcessImpl.create` is an IOException), so the lost child output of the POSIX case cannot
happen there. What was missing is `FileInputStream.available()` on a pipe, which is what standard input is when a program is piped to:
it asks `PeekNamedPipe` now, like `FIONREAD` on POSIX. `PipeAvailableTest` (run by `run-interp-win-vthreads.sh`, piped with `echo`) was `available 0`
before and is `available 11` as in java now. Starting processes on Windows was a feature of its own: see "Processes on Windows".

## System.in

`System.initPhase1` does not run in the interpreter, so `System.in` was null (a program that read standard input got a NullPointerException).
`getstatic System.in` now makes, on first use and under the world lock, a `BufferedInputStream` over a `FileInputStream` of `FileDescriptor.in`
(as the JDK does), and `System.setIn` (`setIn0`) replaces it. `SystemInTest` (BufferedReader, Scanner, setIn; input piped in) equals java, plain, with the JIT and with Boehm.

## MethodHandles.Lookup.revealDirect and MethodHandleInfo.reflectAs

A method handle of the interpreter is a table entry, not a MemberName, so the JDK's `revealDirect` threw "not a direct method handle". It is a native now:
for a handle of a method, a constructor or a field it makes an object of `nabu/MethodHandleInfoImpl` (reference kind, declaring class, name and
MethodType; invokeInterface for a virtual handle of an interface) whose `reflectAs` finds the Method, Constructor or Field of the declaring class
(the code of `Class.getDeclaredMethod` and its siblings), with `getModifiers`, `isVarArgs` and `toString` as in java. Other handles (bound, filtered,
constants) are not direct: IllegalArgumentException as in java. `RevealDirectTest` equals java.

## StringBuilder.capacity()

The natives of StringBuilder keep the text as a C string, so `capacity()` was only `length + 16`. The object has a second extra slot now with the capacity
as java counts it: 16 for `new StringBuilder()`, the given number, or `length + 16` for a String or CharSequence; it grows to the needed length or
to twice the old capacity plus 2 (`ensureCapacity`, every change of the text), `trimToSize` sets it to the length, `append(double)` and `append(float)`
reserve 24 and 15 characters first (JDK 25). `SbCapacityTest` equals java (no double or float in it, older JDKs reserve differently).

## Long natives

With the lock of the threads (`NABU_GIL=1`) a native holds it until it returns; the parallel threads (the default) have no such lock to hold, so
they do not have this. Measured with `Arrays.sort(int[8M])` in a thread while main sleeps in steps of 20 ms: 18 ticks in parallel mode, 1 tick
with `NABU_GIL=1` (main stood still for the whole sort). `Arrays.sort(int[])` is a native, and it was a bubble sort, so a big array was not a
matter of a second but of hours: it is `qsort` now, and a sort of 65536 elements or more gives up the lock while it runs
(`nabu_gil_release` and `nabu_gil_acquire`, as a sleep does): 18 ticks in both modes. `NativeSortTest` runs in both modes and equals java.
The other natives that loop are short (strings, `arraycopy`, regex steps); a native that needs a yield uses the same pair.

## Processes on Windows

`ProcessBuilder` and `Runtime.exec` work on Windows now: the natives of the JDK's own `ProcessImpl` (`create` with `CreateProcessW` and pipes, wait with and
without a timeout while the other threads run, exit code, terminate, process id, close) and of `ProcessHandleImpl` (by process id), and
`ProcessEnvironment.environmentBlock`. The JDK gives the streams of the child a `FileDescriptor` with a handle only; `fio_fd` makes a C library
descriptor of it on first use (`_open_osfhandle`), so the file natives read and write the pipes. `WinProcessTest` (echo, exit code, stdin through `findstr`,
environment, `redirectErrorStream`, stderr, `waitFor` with a timeout, `destroy`, pids, the message for a program that is not there) equals java
and runs in `run-interp-win-vthreads.sh`, so in the windows-fibers job. The rest was done afterwards: `openForAtomicAppend` (`Redirect.appendTo`), `parent()`, `children()` and `descendants()` of `ProcessHandle` (a snapshot with
Toolhelp; a parent that started later than the child is not one, as an id can be used again), and the handle of every descriptor the file natives open
(`Redirect.to(file)` hands that handle to the child; it was an empty file before).

## The bytes of a String

A String of the interpreter is a UTF-8 C string, not the JDK's `byte[] value` plus `coder`, so the JDK code that reads those directly could not work. Measured with
two probes of about 130 API calls (join, format, parse, charsets, regex, builders, time, files, locale, zip names ...): all equal java's output, the
JDK's own String helpers are natives here. What did fail, and is fixed:
* `StringConcatFactory.makeConcatWithConstants` and `makeConcat` called directly (the JDK builds them from LambdaForms and `StringConcatHelper`, which read the bytes): "invoke on an unknown MethodHandle" and a crash. They are natives that make a `ConstantCallSite` whose handle (`MH_CONCAT`) has the recipe (`\1` argument, `\2` constant), the descriptor and the constants; `invokedynamic` string concatenation uses the same function now (it ignored `\2`).
* `setAccessible(true)` on `String.value`, `coder` or `hash` was allowed and reading them crashed. There is no module system here, but the non-public members of `String` are denied as java denies them: `InaccessibleObjectException` (the text of the message differs only in the module id).
* `String.class.getConstructor(byte[].class, Charset.class).newInstance(...)` made a garbage object: the JDK's bytecode constructor ran on the placeholder; the native constructor runs and its string is the result.
`StringApiTest` and `StringBytesTest` equal java. `sun.misc.Unsafe` (module `jdk.unsupported`, now in the fixtures) is in "sun.misc.Unsafe" below.

## sun.misc.Unsafe

The idiom `Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")`, `setAccessible(true)`, `get(null)` works: `sun.misc.Unsafe` is the JDK's class from `jdk.unsupported`, which
calls the internal `Unsafe` that has natives here. `SunMiscUnsafeTest` (field offsets, get/put of int, long and objects, compare-and-swap, `getAndAddInt`, volatile access,
static fields, array offsets and scale, `allocateMemory` and its siblings, `allocateInstance`, fences) equals java; the fixtures extract `jdk.unsupported` now. One
native was missing: `Unsafe.throwException` (the sneaky throw) did nothing.

## Collection stress and Windows coverage of sun.misc.Unsafe

* `NABU_GC_STRESS=<n>` (gc_boehm.c) makes the Boehm build run a full collection at every n-th allocation of the interpreter and the runtime; `run-interp-stress.sh` has the mode `gcs` for it (`STRESS_MODES=gcs`, `STRESS_GC_EVERY`, default 20; not in the default modes, it is slow). The interpreter allocates few collected objects, so n is small. All ten thread tests pass with a collection at every 10th allocation (2 rounds x 2 copies); at every 2nd allocation ApiConcurrencyTest is too slow for the 300 s timeout (empty output, not a wrong one).
* `run-interp-win-vthreads.sh` extracts `jdk.unsupported` and runs `SunMiscUnsafeTest` on Windows (equal to java).

## The JIT on Windows

The JIT already worked on Windows (`nabu_jit.dll` builds with cargo on the MSVC target and is loaded with `LoadLibrary`; `multianewarray`, `switch` and the JDK classes are compiled like on Linux): `JitBench` runs 4.5 times faster with it. What was missing was a test: the tests were POSIX only. `run-interp-win-vthreads.sh` builds the dll and runs the eleven `Jit*Test` programs against java (threshold 5), and checks that methods really get compiled (`NABU_JIT_TRACE`); the CI job sets `NABU_WIN_JIT=1`, so a missing cargo fails there. A wider run (97 tests with the threshold at 2, compared with java) gave no difference caused by the JIT, except one that is not about Windows: frames of compiled methods have no line numbers in a stack trace (`OpenPointsTest` prints `c(OpenPointsTest.java)`). The tests that differ from java without the JIT on Windows (26) are about the fixtures and the platform, not the JIT.

## Line numbers in the stack trace of compiled methods

A frame of a compiled method had no line (`c(OpenPointsTest.java)`). The compiled code now gets, after its arguments in the buffer that `jit_invoke` passes, the address of the `pc` of the frame that `jit_invoke` made, and stores the pc (+1, as the interpreter has it) of every instruction that may call, throw or run a class initializer (`ldc`, array access, integer division, `getstatic` to `instanceof`, `multianewarray`) before it: one 4-byte store, `JitBench` did not get slower. The trace reads the line from the LineNumberTable as for interpreted frames (`JitLinesTest`: ArrayIndexOutOfBounds, Arithmetic, NullPointer, an explicit throw and a chain of calls equal java, interpreted, JIT, Linux and Windows). A method that calls itself (recursion in compiled code) is handled in "Recursion in compiled traces" below.

## The Windows flake: an object that looked like an array

`VirtualThreadsTest` (and once `OpenPointsTest`) failed on Windows about one run in a hundred with a ClassCastException such as "[Ljava.lang.StackTraceElement; cannot be cast to ...Thread". It was not the collector and not the fibers: 300 plain threads started in a row (`ManyThreadsTest`) fail the same, and with `gc_none` (which has an exact set of arrays) never. With a collector `nabu_interp_array_desc` tells an array from an object by the header alone: `w[0] >= 0` and the low byte of `w[1]` one of 1, 2, 4, 8. The first word of an object is the address of its class, so `w[1]` is the high half of that address. On Windows the address space of a process starts at a random place; when the low byte of that half was 1, 2, 4 or 8 (and bit 31 of the low half was clear) every object of the program was an "array" of that element size, with the type id from the rest of `w[1]`: `ts.getClass()` gave an array class. Linux addresses (0x5555...) never hit it. Now a first word that is a known class (`nabu_compiled_type_name`) is no array. 1000 runs of `ManyThreadsTest` pass (one in a hundred failed before); the Windows job runs it 80 times.

## Recursion in compiled traces

A compiled method that calls itself goes straight to the machine code and has no frame of the interpreter per level, so its trace had one frame. Now the caller makes a record `{pc, up}` in the stack slot of the call, points the callee's pc pointer at it and the `jit_rec` field of the frame of `jit_invoke` (the innermost record, `&pc` when there is none) at it, and puts it back after the call, whether the callee returned or threw: three stores before the call and one after. The trace follows the chain from the innermost record to the one of the frame (`trace_rec`, `nabu_interp_stack_at`): one frame per call, as java, up to the frames that a trace keeps (1024, see "The depth of a trace"). `JitLinesTest` compares six frames of a recursion with java; `JitBench` (fib) did not get slower.

## The depth of a trace

A trace kept at most 128 frames (a fixed table in every record); the JVM keeps 1024 (`MaxJavaStackTraceDepth`). `TRACE_DEPTH` is 1024 now, and the record has as many frames as the stack has (the stack is walked twice, first to count): an exception that is made in a shallow stack costs what it did. `DeepTraceTest` (recursion of 1500 and 5000 levels, and a StackOverflowError, in a thread because the main thread of Windows has a small stack) equals java, interpreted and compiled.

### Hidden frames

The JVM leaves the methods with `@jdk.internal.vm.annotation.Hidden` out of a trace and out of a StackWalker: `Thread.runWith` (so a thread ends in `Thread.run`), the continuation of a virtual thread (`VirtualThread$VThreadContinuation$1.run`, `Continuation.enter0`, `enter`). The class loader reads the annotation (`annot_has_type`) into `method->hidden`, and `trace_collect` and `nabu_interp_stack_at` skip those frames; `ThreadTraceTest` compares a platform thread and a virtual one with java. What stays different: a frame of the JDK prints as `java.base/java.lang.Thread.run` in java, with its module (the runtime has the classes of java.base in one directory, no modules), and without a continuation (a runtime without Boehm) a virtual thread is a `BoundVirtualThread`.

## Windows: what differs from java

`runtime/run-interp-win-vthreads.sh` compares the interpreter with java on Windows. Of 118 test programs 90 gave the same output (92 now, with the sockets below), and the others that differ are no bugs of the runtime but the host or things the runtime does not have (checked by running java with `-Duser.language=en -Duser.country=US -Dstdout.encoding=UTF-8`, which makes 15 of them equal, and 24 more once `jdk.localedata` is in the fixtures: 109 of 118 are then equal, the 9 left are programs that are no tests of their own or need a jar, a resource or standard input):

- the default locale and the encoding of standard output: java follows the host (Dutch, and the Windows code page when the output is a pipe), the runtime is en_US and UTF-8 always (`user.language` and the other properties of `nabu_classfile.c`);
- the data of other locales (French, German months and number formats) is in `jdk.localedata`, a module of the JDK that the fixtures must have extracted next to `java.base` (the Linux script did, the Windows one does now: `LocaleTest` equals java with `-Duser.language=en -Duser.country=US`); the runtime needs nothing else for it;
- programs that are no tests of their own (`Helper`, `JarService`), that need a jar or a resource (`JarLoadTest`, `ModulePiecesTest`, `SpringSupportTest`), standard input (`SystemInTest`, `PipeAvailableTest`), a benchmark (`JitJdkBench`), and the line of the warning of `sun.misc.Unsafe` that has the code source in java (`SunMiscUnsafeTest`).

Three differences were bugs and are fixed: `Deflater` found no zlib (it loads `zlib1.dll` or `libz.dll` now, as Linux loads `libz.so.1`; a Windows without one still throws), the main thread of a Windows program has the 1 MB stack of its file (`-Wl,--stack,67108864` in the link of the test program and of the programs of `Linker`; the interpreter raises the limit of a Linux process itself), and a short string could be taken for an array (below).

### A short string over the memory of an array

Strings are C strings without a header. With a collector `nabu_interp_array_desc` tells an array from anything else by its header: a length, and an element size in the low byte of the next word. A string of three characters or fewer fills only the first word of an allocation that the collector gave back without clearing it, and the next word was still the header of the array that lived there before: `":" + line` printed as `[Ljava.io.ObjectStreamField;@...`, about once in a hundred runs under load on Windows (`ThreadTraceTest`, `JitClinitCatchTest`). `interp_text_alloc` (`nabu_interp_mem.h`) clears the first 8 bytes of every string; 500 runs of `ThreadTraceTest` at 16 at a time gave the output of java every time.

### Sockets on Windows

`nabu_net.h` has the natives of `sun.nio.ch.Net`, `IOUtil` and `SocketDispatcher` for Winsock too (the JDK keeps a SOCKET as an int in `FileDescriptor.fd`, as here): `socket`, `bind`, `accept`, `recv` and `send` as on Linux, with `WSAGetLastError` for `errno`, `ioctlsocket` for `fcntl` and `FIONREAD`, and `closesocket` (`SocketDispatcher.close0`). `WSAPoll` stands in for `poll`: the events the JDK asks for (`Net.pollinValue` ... the numbers of Linux) are translated to `POLLRDNORM` and `POLLWRNORM` and back. The selector of the JDK on Windows is `WEPollSelectorImpl` (also the poller of virtual threads), on `sun.nio.ch.WEPoll`: `create` is a set of sockets with their events, `ctl` changes it and `wait` is a `WSAPoll` over it; a registration with `EPOLLONESHOT` is off after it was reported, until a `MOD`. The older `WindowsSelectorImpl` (`poll0`, the wakeup socket) is there too. The wakeup of a selector is a byte on one end of a pipe of two TCP sockets that Java makes (`PipeImpl`). `NetSelectorTest` (an echo server on a selector, a read that times out, an accept that a close ends, a wakeup) equals java on Windows and Linux. IPv4 only, as on Linux; Unix domain sockets are not there.

### A closure is no array

A second source of the arrays that were none: with a collector `nabu_interp_array_desc` told an array by its header alone, and the first word of a closure (a lambda) is a pointer, whose low half reads as a length and whose high half has a low byte of 1, 2, 4 or 8 in about one run in sixty on Windows (where the address space starts at a random place): `ClassCastException: class [Ljava.io.ObjectStreamField; cannot be cast to class java.util.function.Supplier`, whole runs, 3 in 240 of `NetSelectorTest` (the type id is the rest of the address). An array is a block of the collector that its length fits in now (`GC_base` and `GC_size`); 480 runs at 24 at a time were all equal to java. A pointer that is no block of the collector keeps the check of the header alone.
