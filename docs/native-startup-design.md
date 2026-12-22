# Native start time: where it goes, and what build-time initialization would give

Status: proposal (issue #74). Measured 2026-12-19.

## Summary

- The original goal of under 100 ms was meant for a Spring Boot **hello world**.
  Issue #74 applies it to the petstore (JPA, H2, Tomcat, springdoc). GraalVM does not reach it there either
  (0.2 to 0.5 s in `docs/perf-study`).
- **Build-time class initialization does not get us there.** Class initializers are a small part of the start.
- Only a snapshot of the whole Spring context would, and this proposal advises against it.
- Three smaller changes are expected to take the petstore from about 0.69 s to about 0.45 to 0.5 s.

## Measurements

Windows x86-64, `petstore-pgo.exe` **built 2026-11-27** (PGO; the current sources may differ), process start until the
`Started Main` line, median of 9 runs.

| | ms |
|---|---|
| first output (load, module constructors, GC set-up) | 142 |
| `Started Main` | 691 |
| CPU time at that moment | 672 |
| same, `GC_DONT_GC=1` with a 1 GB initial heap | 599 (first output 109) |
| same, initial heap 512 MB | 688 |
| same, `GC_MARKERS=1` | 686 |

For comparison, the `greet` command line demo prints its help after about 45 ms (process start until exit: 50 ms).

The CPU time equals the wall time: the start is computation on one core, not waiting.

Shares of the running samples (`docs/perf-study/stackprof.py startup`, 10 runs, 621 samples). The profiler could not
unwind from `strcmp` and `qsort` in `ucrtbase`; their callers were recovered with a heuristic (first return address on
the stack), so treat those shares as estimates.

| what | share | note |
|---|---|---|
| garbage collection (GC frames on the stack) | 25% | 4 collections, 15 to 24 ms each (`NABU_GC_STATS=1`) |
| loading and sorting the data symbols (`nabu_data_symbol`) | 17% | for `Class.getDeclaredField` on a static field without reflection data |
| lazy class initializers | 4% | frames named `*.clinit.once` |
| before and outside `main` | 5% | includes the eager module constructors |

The rest is Spring itself: bean creation, AOP advisor matching, `@Transactional` lookup and configuration binding.
Visible runtime costs in it are `ReflectionData.methodList`, `ProxySupport.method`, `Class.getName` and finding a type
by name (`nabu_compiled_type_for`, `nabu_compiled_type_name_at`).

## Build-time initialization

Two different things share this name.

### A. Running class initializers in the builder (GraalVM's image heap)

The builder runs `<clinit>` and writes the resulting objects into the executable as constants.

For Nabu the builder is a JVM whose object layout is not the target's (strings are UTF-8, boxes are values, several JDK
classes are substituted). It would need its own translation of every object into Nabu layouts, a rule for which classes
are safe to initialize early, and collector support for references out of the image.

The gain is at most the lazy initializers (4%) plus part of the 5% outside `main`: some tens of milliseconds.
`docs/perf-study` came to the same conclusion in November ("too little to gain"). **Not proposed.**

### B. A snapshot of the started application (like CRaC)

Run the application up to "context refreshed", save the heap, and restore it at start. This is the only way to remove
the Spring work and so the only way towards 100 ms.

It needs a heap that can be moved (the collector is conservative: pointers cannot be told from numbers), and every
thread, lock, socket, file and native buffer has to be recreated. GraalVM `native-image` does not do this either.
**Not proposed**: months of work, with failures that show up far from their cause.

## Proposal

Each step is measurable and can be merged on its own. Gains are upper bounds from the measurements above, not
additive with certainty.

1. **No symbol table at start (up to about 100 ms).** Emit a table of the static fields (name to address) at build
   time and use it in `Class.getDeclaredField`. Issue #74 says this was tried without a measurable change; that start
   time was read by polling the port every 50 ms, which can hide a gain of this size. Measure again on the
   `Started` line.

   **Done, and it gives about half of the estimate:** 1070 ms before, 1020 ms after (current sources, `-Opt NONE`,
   no PGO, median of 15 runs until `Started Main`; smoke test passes). The profiler share of 17% was too high. With
   an optimized build the share of the remaining start may differ; not measured.
2. **No collections during the start (about 90 ms).** The profile shows collections started from the registration of
   weak references (`nabu_gc_weak_set`, `nabu_gc_ref_track`); a larger initial heap changes nothing.

   **Done:** the trigger is `GC_grow_table` of bdwgc, which does a full collection before it doubles the table of
   disappearing links (the petstore: 5 collections before `Started Main`, 6500 links at that moment). `gc_boehm.c` now
   grows the table to 16384 entries at start, while the heap is empty (under 1 ms on Linux, 128 KiB). Petstore,
   `-Opt NONE`, median of 15 runs: 1010 ms before, 905 ms after; 1 collection is left (the heap of 128 MB is full);
   peak working set unchanged (318 MB).
3. **Cheaper reflection lookups (size unknown).** Give a type direct pointers to its superclass and interfaces instead
   of looking them up by name, and cache `Class.getName`. Profile again after 1 and 2.

   **Done, differently:** those lookups were cached already. A new profile showed that `Class.getMethod` built the whole
   method array of the class at every call (about a fifth of the main thread, mostly from
   `ClassUtils.getMostSpecificMethod`). `ReflectSupport` now keeps the array per class. Petstore, `-Opt NONE`, median of
   15 runs: 908 ms before, 635 ms after.

   The same profile found an unrelated fault: timed waits spun (#162), so the idle petstore used two processor cores.

4. **Class lookups in the C runtime.** Done, after a profile with the names of the runtime's static functions: the table
   of class flags is written sorted by the backend (the runtime sorted it at the first use), `Class.getName` keeps its
   String per class, and the cache of `Class.isAssignableFrom` has 16384 entries instead of 2048. Together with the radix
   sort of the symbol table (#164, 633 to 614 ms): petstore, `-Opt NONE`, median of 15 runs, 610 ms before, 564 ms after.

Target for the petstore: **at most 500 ms**, which is the Windows figure of GraalVM CE in `docs/perf-study`.

**Reached with an optimized build** (2026-12-20, `-Opt DEFAULT`, no PGO, current sources): **405 ms** until
`Started Main`, median of 15 runs, against 564 ms for the same sources with `-Opt NONE`. The smoke test passes. The
build takes about 13 minutes (`-Opt NONE`: about 5); the executable is 175 MB instead of 241 MB. All step figures
above are `-Opt NONE`.

## The Spring Boot hello world (2026-12-22)

Measured with a small demo (`incurbation/hello-demo`, next to the petstore: `spring-boot-starter-webmvc` only, one
`@RestController` that returns `Hello, world`, Spring AOT, `-Opt DEFAULT`, no PGO, Windows, the reflection hints of the
petstore for Tomcat and logging). The executable is 71 MB (the petstore: 175 MB).

- Spring's own line: `Started Main in 0.092 seconds (process running for 0.111)`. Spring's clock is the start of the
  runtime, so **the figure that the 100 ms goal is about is reached** for a hello world.
- From the creation of the process until that line: **201 ms** (median of 15 runs); until the first answer of
  `curl` to `/`: **224 ms**. The 90 ms before the runtime's clock are the start of the process and the load of the
  executable (the loader, the image, the heap of the collector).

On **Linux** (WSL2 on the same machine, Ubuntu, gcc, the same classes and hints, 80 MB executable, `-Opt DEFAULT`
built in 316 s; median of 14 runs after a first one of 291 ms): `Started Main in 0.118 seconds (process running for
0.128)`, and **175 ms** from the start of the process until the first answer of `curl` to `/` (the loop of `curl` is
part of that). So Linux under WSL2 is a little slower than Windows for Spring's own figure (0.118 against 0.092 s, over
100 ms) and a little faster for the whole (175 against 224 ms). macOS is not measured.

So under 100 ms is true for what Spring reports and not for what a user waits for (about 0.2 s). The petstore needs
about 0.4 s (`-Opt DEFAULT`) for the same measure; the difference is JPA, Hibernate, H2 and springdoc, not the runtime.

Building it found a fault of the compiler: `BytecodeReachabilityCompiler.loadSubstituted` could ask for a class that it
was substituting already (through the `super.init` rewrite of a class that calls another class's `init`), and
recursed without end (`StackOverflowError`, 340 frames of `substitute`/`loadSubstituted`/`resolveSuperInit`). A class that
is being substituted is given as it is now. The petstore did not hit this; a hello world with fewer providers did.

## Not verified

- A build of the current sources: all figures come from the executable of 27 November.
- macOS (Linux: measured under WSL2, not on bare metal).
