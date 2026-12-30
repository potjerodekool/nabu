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

### Phase 0: measure all the time (small)

A `--timings` report of `nabu-native-image` (the steps above, with wall time and memory), and a script that builds the
petstore and measures requests per second. Every later step is accepted on both numbers.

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
worker.

### Phase 2: the time of object code at `-O2` (investigated: no single cause)

One partition (123,000 functions, 7 million instructions, 135 MB object file) compiled with clang 22
`-ftime-report` and `-ftime-trace`: no pass and no function stands out. Instruction selection is 40% of the time. The
six largest functions (generated locale and time zone name tables, up to 83,000 instructions) take about 9 of 126 s.
It is the amount of code. What can help:

- more partitions or chunks side by side (phase 3);
- less code: 897,000 call instructions in one partition, `.rdata` 33 MB next to `.text` 26 MB;
- `optnone` for the generated tables, worth a few percent.

### Phase 3: one parallel pipeline for all optimization levels (large)

Replace `PartitionedCodegen` by the chunking that `--opt NONE` already uses: the emission workers produce chunks of
bitcode that hold only their own functions, and a pool of threads runs `default<O2>` and writes the object file of each.

- No bitcode of the whole program, no split step, no parsing of the whole program per thread.
- Memory per thread is a chunk instead of half the program, so 8 threads or more fit.
- Small functions that must inline across chunks are copied into each chunk as `available_externally`, as the
  partitioner does now with 31,000 of them.

Estimate, not measured: the LLVM work of today is about 750 CPU seconds, so 100-130 s on 8 threads, and the whole build
220-280 s. Phase 2 can lower this further.

Risk: less inlining across chunks makes the executable slower. Accept only with requests per second within 5% of today
and peak memory under 12 GB. Keep the old route behind an option until then.

### Phase 4: the front half in parallel (large, modest gain)

Lowering and the per-function passes of the optimizer are independent per method; the emitter prelude is repeated per
worker today and should be shared or made cheaper. An earlier attempt ran two optimizer phases on 8 threads and gained
only 6.5 s, so profile first. Also check whether `--opt NONE` needs the IR optimizer at all (23 s), and which parts are
needed for correctness rather than speed (stack allocation, devirtualization).

### Phase 5: a cache between builds (very large, separate decision)

Precompiled objects for the JDK and unchanged libraries would make a repeat build far shorter than any of the above, but
itable slots, dead-field elimination and devirtualization are decided over the whole program, and two builds of the same
program are not identical today. It would need a stable ABI without those optimizations, so only for development builds.

## Targets

| petstore | before | after phase 1 | after phase 3 |
|---|---|---|---|
| default (`-O2`) | 936 s | 418 s (measured) | 220-280 s (estimate) |
| `--opt NONE` | 157 s | 144 s (measured) | about the same |

GraalVM (166 s) stays ahead of the optimized build after these phases. Coming close needs less code, or phase 4.

## Not measured

Linux and macOS, and programs other than the petstore.
