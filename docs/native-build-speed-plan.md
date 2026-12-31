# Making native builds faster: measurements and plan (2026-12-30)

## Measurements

Petstore demo, Windows x64, 16 logical processors, 32 GB, `main` at 508d3d32. One run each, so read differences of a
few percent as noise. The options of `nabu-native.ps1` were used unless stated.

| build | wall | average cores busy | peak memory |
|---|---|---|---|
| Nabu, default (`-O2`) | **936 s** | 1.4 | 9.0 GB |
| Nabu, `--opt NONE` | 157 s | 4.0 | 7.7 GB |
| GraalVM native-image | 166 s | 11.5 | 6.1 GB |

Trials with options that exist today (both executables pass the smoke test):

| trial | wall | peak memory |
|---|---|---|
| `-O2`, `-Xmx6g -Dnabu.llvm.codegenThreads=2` | **580 s** (-38%) | 13.9 GB |
| `--opt NONE`, `-Xmx8g -Dnabu.llvm.emitWorkers=2` | **133 s** (-15%) | 13.3 GB |

Also tried: `emitWorkers=4` ran out of memory (`LLVM ERROR: out of memory`), and `-XX:+UseParallelGC` with the heaps of
the script ran out of Java heap in both builds.

### Where the time goes

| step | `--opt NONE` | `-O2` | threads |
|---|---|---|---|
| closure and lowering of class files | 14 s | 14 s | 1 |
| cross-module IR optimizer | 23 s | 23 s | 1 |
| emitter prelude (index, object model, tables) | 14 s | 14 s | 1 |
| function bodies to LLVM IR | 80 s (includes object code of 9 chunks) | 53 s | 1 (+2 for chunks) |
| verify, split into 2 partitions | - | 26 s | 1 |
| LLVM `default<O2>` | - | 153 s + 167 s | 1 at a time |
| object code | 8 s (last chunk) | **203 s + 206 s** | 1 at a time |

## What is wrong

1. **The optimized build runs on little more than one core.** `nabu-native.ps1` passes
   `-Dnabu.llvm.codegenThreads=1`, so the two partitions are compiled one after the other.
2. **The partition design cannot use more threads.** Every partition parses the bitcode of the whole program (13 s) and
   deletes what it does not own, and takes several GB while it works. That limits it to a few large partitions.
3. **Object code at `-O2` takes about 205 s per partition**, longer than the optimizer itself and some 20 times what the
   unoptimized code of the same program takes. Why is not known.
4. **Everything before LLVM is single threaded** (about 100 s of work), in both kinds of build.
5. **Parallel emission exists but is off** (`emitWorkers`, default 1), and each worker repeats the whole prelude.
6. **Nothing is kept between builds** except the C runtime.

## Plan

### Phase 0: measure all the time (done)

`nabu-native-image --timings` reports the wall time, processor time and peak memory of each step, also as
`<name>.timings.json` next to the executable. The memory is that of the compiler's process, not of the linker.
`measure-native.ps1` of the petstore demo builds with it and measures requests per second. Every later step is accepted
on both numbers.

### Phase 1: use what is there (done)

| petstore `-O2` | wall |
|---|---|
| before | 936 s |
| 2 partitions, side by side (thread count from the memory of the machine) | 542-565 s |
| 4 partitions, the default of the backend on this machine | **418 s** |

- The demo script no longer passes `-Xmx4g`, `codegenThreads=1` or `partitions=2`; the defaults of the backend and the
  JVM are right for this machine.
- Executables of 2 and 4 partitions answer equally fast (three endpoints, two rounds, within the noise) and differ 1% in
  size. Peak memory of the 4-partition build was not measured.
- The split of a partition spent up to 17 s deleting local symbols of other partitions. It keeps them as unused
  declarations now: under 4 s.

**Not done: two emission workers by default.** With the same heap one worker takes 144 s and two 133 s (`--opt NONE`),
for an executable that is 10% larger (314 MB against 286 MB) and some 5 GB more memory. It stays an option. Most of the
gain of the first trial came from the larger heap.

Seen on the way: two `--opt NONE` builds of the petstore without `SOURCE_DATE_EPOCH` give different bytes, also with one
worker (see phase 3).

### Phase 2: the time of object code at `-O2` (investigated: no single cause)

One partition (123,000 functions, 7 million instructions, 135 MB object file) compiled with clang 22
`-ftime-report` and `-ftime-trace`: no pass and no function stands out. Instruction selection is 40% of the time. The
six largest functions (generated locale and time zone name tables, up to 83,000 instructions) take about 9 of 126 s.
It is the amount of code. What can help:

- more partitions or chunks side by side (phase 3);
- less code: 897,000 call instructions in one partition, `.rdata` 33 MB next to `.text` 26 MB;
- `optnone` for the generated tables, worth a few percent.

Tried for "less code": compiling the 12 functions with more than 3500 IR instructions (the generated tables) with
`optnone` gave 287 s in the partitions against 293-306 s, and about 4% less processor time. That is within the noise of
one run each, so it was not adopted. The largest function has 7600 IR instructions. What one partition refers to most
are the failing branch of null checks (84,000), safepoint polls (58,000) and allocations (36,000).

Null checks, measured on the petstore on Windows:

| failing branch of a null check | build | peak memory | executable |
|---|---|---|---|
| no null checks at all (upper bound, the program crashes) | 399 s became 352 s | 18.3 became 16.9 GB | 190 became 175 MB |
| one call without arguments, to one shared function (not a usable form) | processor time in the partitions 919 became 876 s | about the same | 190 became 178 MB |
| one function per message that throws it (built and measured) | 938 s, no gain | about the same | 190 became **199 MB** |

The last one fails on the numbers: the petstore has about 114,000 different messages, some three null checks each, and a
function with its symbol and unwind data costs more than it saves at its call sites. Getting near the upper bound needs
implicit null checks (let the access fault and turn the fault into the exception), a large change to code generation
and the runtime on every platform.

Front half, profiled on the petstore (`--opt NONE`, single module): most of its time is spread over maps and the
analyses. Two linear searches stood out and are gone: the suffix index of the globals (millions of strings, for 58
lookups that all missed) and the search for the block of an instruction in constant propagation. Two runs each on
Windows: 131 s became 128 s and the peak memory fell by about 0.7 GB; the executable is byte for byte the same.

Safepoint polls, measured on the petstore on Windows (one run each, two code generation threads). Each poll reads
`nabu_safepoint_request` through a `.refptr` on MinGW:

| variant | build | executable | requests per second |
|---|---|---|---|
| as it is | 564 s | 190 MB | 1456 / 1232 / 1067 |
| no polls at all (upper bound, a thread that only computes cannot give its stack) | 542 s | 187 MB | 1643 / 1303 / 1154 |
| the flag read directly (hidden visibility) | 569 s | 189 MB | 1545 / 1236 / 1051 |

Not worth changing for build speed: the upper bound is 4%, and reading the flag directly gives nothing that stands out
from the noise. Allocations were not tried: every `new` needs its call into the collector.

The petstore with `main` on two machines (2026-12-31, default settings, JDK 25, one run each). The machines differ,
so the columns do not compare the platforms:

| step, seconds | Windows 11 x86_64 | macOS arm64 (Mac mini, 32 GB) |
|---|---|---|
| closure and lowering of class files | 20 | 6 |
| IR optimizer | 13 | 5 |
| LLVM IR | 59 | 25 |
| optimize and object code | 287 (4 partitions) | 85 (3 partitions) |
| total | 387 | 125 |
| peak memory | 18.1 GB | 19.4 GB |
| executable | 190 MB | 200 MB |

On Linux x86-64 (GitHub's `ubuntu-latest`, 4 processors and 16 GB, the `Petstore` workflow) the same build took
944 s, of which 808 s for optimizing and object code: the workflow asks for 2 partitions and a 10 GB heap, and the
compiler, which picks the number by the memory of the machine, ran only **one partition at a time**. The executable is 222 MB. A build in WSL on the Windows machine brought WSL down.
Built with JDK 27 the petstore does not start on macOS
(`jdk.internal.misc.Unsafe_knownObjectFieldOffset0` has no implementation).

Implicit null checks with LLVM (`-enable-implicit-null-checks` and `!make.implicit`), tried on the petstore: not
usable as it is. LLVM removes the compare and branch only; the failing branch with its message stays, so the upper bound
of removing the checks is out of reach this way. On Windows code generation crashed twice (access violation in LLVM;
there is no fault map section for COFF). On macOS the link failed (`pointer not aligned in '__LLVM_FaultMaps'`), and code
generation was not faster (89 s against 85 s). Linux was not tried. Getting near the upper bound needs a mechanism of our
own: no failing branch at all, a table from the faulting address to the message, and a signal or exception handler per
platform.

Allocations, measured on the petstore on Windows (one run). The executable has about 146,000 calls of `GC_malloc`, each
about 23 bytes of code with the size, the call and the store of the type information. One function per class
(`nabu_alloc$Class`, so that a site is a single call) was built and passed the smoke test, and was not adopted: `.text`
shrank by 0.2 MB only, the executable **grew** by 1.9 MB (23,785 functions with their symbols), and the processor time of
code generation (901 s against 953 s) is within the spread between runs. The extra functions also made the compiler run
three partitions at a time instead of four, which made the build slower (551 s against 387 s).

### Phase 3: optimized chunks (built, off by default)

`-Dnabu.llvm.chunkOptimized=true` generates an optimized build in chunks, the way `--opt NONE` already does: each
chunk runs `default<O2>` and writes its object file on a thread of its own. There is no bitcode of the whole program,
no split step and no parsing of the whole program per thread. Functions of at most 24 IR instructions are compiled
first and copied into the chunks that call them as `available_externally`, so calls to them can still be inlined. It is
not used with PGO.

| petstore `-O2`, Windows, one run each | 4 partitions (default) | optimized chunks |
|---|---|---|
| build | 409-418 s | **316-320 s** |
| peak memory | 18.5 GB | 15.8-16.6 GB |
| executable | 199 MB | 232 MB (+17%) |
| requests per second (3 endpoints) | | within a few percent, within the noise |

What it took to get the speed back: without imports the executable was 6-10% slower (268 s); with a limit of 8 or 16
instructions some endpoints stayed up to 10% slower.

It misses the targets set for it: 220-280 s and peak memory under 12 GB. The number of threads is limited by the memory
of the machine (`ChunkedCodegen.optimizingThreads`). The old route stays the default.

Found while testing it: the chunked route, also without optimization, gave different bytes in every build. The set of
blocks that already had a branch was never emptied, and a new block at the address of a deleted one looked like the
target of a jump back, so safepoint polls appeared at random places. This explains the difference between two
`--opt NONE` builds noted above.

### Phase 4: the front half in parallel (partly done)

The first pass of the optimizer (type consistency and phi elimination) and its passes per function change one function
at a time, so they now run side by side (`-Dnabu.opt.parallel=false` for one after the other). Petstore on Windows:
2.3 s became 0.7 s, and 8.8 s became 2 s. Two builds give the same bytes, and the same as a build with the passes one
after the other.

What is left is mostly the closure and lowering (about 20 s), the emission of LLVM IR (60 s), and in the optimizer
stack allocation and interprocedural nullness (7 s together), which depend on the order of the functions. Garbage
collection is not where the time goes: 7.6 s of pauses in a 147 s build with `--opt NONE`.

### Phase 5: a cache between builds (very large, separate decision)

Precompiled objects for the JDK and unchanged libraries would make a repeat build far shorter than any of the above, but
itable slots, dead-field elimination and devirtualization are decided over the whole program, and two builds of the same
program are not identical today. It would need a stable ABI without those optimizations, so only for development builds.

## Targets

| petstore | before | after phase 1 | phase 3 (optional) |
|---|---|---|---|
| default (`-O2`) | 936 s | 418 s | 316 s |
| `--opt NONE` | 157 s | 144 s | unchanged |

GraalVM (166 s) stays ahead of the optimized build. Coming close needs less code, or phase 4.

## Not measured

Build times and memory on Linux and macOS, and programs other than the petstore.
