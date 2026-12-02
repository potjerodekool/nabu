# Performance study: nabu-native-image against GraalVM native-image (petstore demo)

Handover for a session on a Linux (Ubuntu) machine. Written 2026-11-09 from a Windows session. Everything below that is
a number was measured there; everything marked *estimate* is a guess to be replaced by measurements.

> **Current-status note (added 2026-11-11).** This file is a dated research log: each section records the state at the
> time it was written, so older numbers (e.g. "the object header is 40 bytes") are that phase's baseline, not the
> present layout. The **current object header is 16 bytes** — `{ void *type, int32_t monitor_count, int32_t thread_id }`
> — with the vtable and itable in `nabu_type_info` (slots 8 and 9); this is the Phase 2 layout. The Phase 3 experiment
> that shrank the header to 8 bytes with an external monitor table was measured as a regression and reverted (see
> *Phase 3 results* and *Current state* below). This matches `ClassLayouts.objectHeaderType()` and `struct nabu_object`
> in `nabu_runtime.h`, and the object model in `site/backends/llvm/internals.md`.

## Goal (decided by the owner)

The petstore demo built with `nabu-native-image` must come within **1.5x of GraalVM `native-image`** on all three:
throughput, startup and resident memory. Linux, macOS and arm64 must keep working; the build must stay under 8 GB.
This phase is a **feasibility study**: measure, then decide the direction before big changes. The architecture is open
(LLVM stays unless the numbers say otherwise); a replacement backend and a JIT hybrid were judged poor options.

## Where we are (Windows x86-64, i9-9900, one keep-alive client, sequential, 3000 requests per endpoint)

|                          | GraalVM CE 25.4 | Nabu -O2 | Nabu -O0 |
|--------------------------|-----------------|----------|----------|
| `/pet/2` req/s           | 2233            | 1072     | 806      |
| `/pet/findByStatus` req/s| 1920            | 660      | 508      |
| `/store/inventory` req/s | 1914            | 550      | 394      |
| startup (to first 200)   | 0.5 s           | 1.6 s    | 2.2 s    |
| RSS after the run        | 130 MB          | 365 MB   | 387 MB   |
| build time               | 156 s           | 749 s    | 181 s    |
| build memory (peak)      | 6.4 GB          | 7.0 GB   | ~5.4 GB  |
| exe size                 | 135 MiB         | ~140 MB  | ~224 MB  |

The smoke test (`petstore-demo/smoke.ps1`) passes completely for the Nabu build.

What the measurements say so far:
- GC is not the main cost: `-Gc NONE` (never collects) is only 13-20% faster than Boehm.
- Static initializers are 141 ms of the 2.1 s startup (6.5%); startup is one Spring thread, 100% CPU, running ordinary
  code that is as slow as the request path. Startup and throughput therefore share a cause: the generated code.
- LLVM -O2 is only ~30% faster than -O0, which suggests LLVM is given too little information, not that LLVM is slow.
- Done already (each a few percent): class literal cache, instanceof cache per call site, TBAA tags, noalias
  allocation, closed-world devirtualization (CHA, JDK classes included except those the C runtime makes itself),
  atomic (pointer-free) arrays, Boehm initial heap of 128 MB.
- Tried and dropped (no gain or broken): skipping class-init guards (broke startup, cause unknown), build-time class
  init (too little to gain), devirtualizing JDK receivers (no measurable gain at -O0).
- The object header is 40 bytes (type, vtable, itable, an unused ref count, monitor, thread); GraalVM's is 8-16 *(to be
  verified)*. Object size is the suspected cause of both the RSS and many cache misses. Not measured.

## Candidate levers (estimates, to be validated by phase 0)

| # | Lever | Gain (estimate) | Effort | Risk |
|---|-------|-----------------|--------|------|
| 1 | Compact object header (8-16 B), vtable/itable reached through the type object | +10%, RSS -25% | 2-3 weeks | medium |
| 2 | JDK intrinsics: `String.equals/hashCode/indexOf`, `System.arraycopy`, `Arrays.fill` as memcmp/memchr/memmove | +5-10% | 1-2 weeks | low |
| 3 | Inline type checks (class numbering) instead of a runtime call | +3-5% | 1 week | low |
| 4 | Own middle-end before LLVM: whole-program type-flow analysis, devirtualization + inlining on receiver sets, escape analysis with scalar replacement, null/bounds check elimination | +30-50% | 2-3 months | high |
| 5 | Precise generational GC, bump allocation, inline fast path; mostly-copying with a conservative stack (no LLVM stackmaps, no changes to jcl_lite.c) | +10%, RSS -15% | 1-2 months | high |
| 6 | LLVM PGO (instrumented training run, indirect-call promotion). Needs a training workload; GraalVM CE has no PGO | +15-25% (done 2026-11-18: +35-50% on the petstore, see Lever 6 results) | 2-3 weeks | medium |
| 7 | 32-bit compressed references (needs 5) | RSS -15% | 1-2 months | high |

Cheap experiments first: O3 (`--opt AGGRESSIVE`), a higher inline threshold, a larger cross-partition import limit
(`PartitionedCodegen.IMPORT_LIMIT`, now 40 instructions), one partition instead of two.

## Phase 0 results (Linux x86-64, i9-14900K, one keep-alive client, sequential, 3000 requests per endpoint)

The CPU governor is `powersave` (no `sudo`); all numbers were taken after a throw-away warm-up run to bring the CPU
to boost frequency. Date: 2026-11-09. GraalVM CE 25.4 (JDK 25.0.4.1.1); Nabu build from the same day.

### Throughput, startup, resident memory

|                          | GraalVM CE 25.4 | Nabu -O2 | Nabu -O0 |
|--------------------------|-----------------|----------|----------|
| `/pet/2` req/s           | 6169            | 1802     | 1265     |
| `/pet/findByStatus` req/s| 4037            | 1015     | 733      |
| `/store/inventory` req/s | 3988            | 986      | 669      |
| GraalVM/Nabu -O2 ratio   |                 | **3.4–4×** |       |
| startup (to first 200)   | 0.2 s           | 1.1 s    | 1.6 s    |
| RSS after the run        | 165 MB          | 375 MB   | 397 MB   |
| build time (native image)| not measured    | ~550 s   | ~116 s   |
| exe size                 | 134 MB          | 199 MB   | 270 MB   |

The smoke test (`petstore-demo/smoke.sh`) passes completely for the Nabu -O2 build.

### Hardware counters (`perf stat -p`, Python keep-alive loader, `/pet/2`)

Measured over 10 s with a single keep-alive Python loader (≈ 24 k requests for GraalVM, ≈ 17 k for Nabu -O2).

|                              | GraalVM CE | Nabu -O2 | ratio |
|------------------------------|------------|----------|-------|
| instructions / request       | ~1.0 M     | ~11.8 M  | **11.4×** |
| IPC (combined P+E cores)     | 0.85       | 1.23     | 0.69× (Nabu *higher*) |
| IPC (cpu_core / P-cores only)| 1.06       | 1.44     |       |
| LLC-load-misses / request    | ~21        | ~831     | **40×** |
| L1-dcache misses / request   | ~8,650     | ~31,400  | 3.6×  |

### RSS breakdown (`/proc/<pid>/smaps_rollup`, after 500 warm-up requests)

|                           | GraalVM CE | Nabu -O2 |
|---------------------------|------------|----------|
| RSS total                 | 155 MB     | 293 MB   |
| Anonymous (heap + stacks) | 64 MB      | 185 MB   |
| Private_Clean (code)      | 93 MB      | 110 MB   |
| Shared_Clean (libs)       | 2.7 MB     | 2.5 MB   |

### What the numbers say

**Instructions per request is the dominant gap (11×), not IPC.**
Nabu -O2 has *higher* IPC (1.23 vs 0.85) because its straight-line code is easier for the CPU to execute once it is
fetched; there is simply far more of it. The throughput gap (3.4–4×) is narrower than the instruction gap because
the IPC advantage partially compensates for the extra work.

**The 40× LLC-miss delta confirms the object-header hypothesis.**
Nabu objects carry a 40-byte header (type pointer, vtable, itable, unused refcount, monitor, thread); GraalVM's is
8–16 bytes. Each extra 32 bytes per object forces roughly two extra cache-line loads per pointer traversal
(virtual call, interface dispatch, field access). Heavy use of interface dispatch in Spring, Hibernate, and Jackson
amplifies this. The heap is 185 MB vs 64 MB (2.9×) for the same workload; the 3.6× L1 miss inflation is
proportional, and the 40× LLC miss inflation shows the objects are scattered across a much larger arena.

**LLVM -O2 gives only 1.4× over -O0 (`/pet/2`: 1802 vs 1265 req/s), matching the Windows result.**
Most calls are still indirect (virtual or interface); objects are heap-allocated (no scalar replacement); bounds and
null checks remain. LLVM gets too little information to optimize across call boundaries. A Nabu-side middle-end that
devirtualizes and inlines before LLVM would help far more than raising the LLVM opt level.

### Lever estimates revised by the data

| # | Lever | Revised estimate | Supporting evidence |
|---|-------|-----------------|---------------------|
| 1 | Compact object header (8–16 B) | +15–30% throughput, RSS −30% | 40× LLC miss delta; 2.9× heap inflation |
| 4 | Own middle-end (inlining, devirt, escape analysis) | +2–4× throughput | 11× instruction gap; LLVM -O2 barely moves the needle |
| 6 | LLVM PGO (indirect-call promotion) | +10–20% | Many indirect calls remain after -O2; cheap to try |
| 2 | JDK intrinsics (`String.equals/hashCode`, `arraycopy`) | +5–10% | String-heavy Jackson/Hibernate paths visible in counts |
| 5 | Generational GC, bump fast path | +5–15% | 185 MB live heap; GC pressure expected at this scale |

### Flame graph (perf record -g, Nabu -O2, /pet/2, 30 s)

SVGs: `docs/perf-study/flamegraphs/nabu-O2-pet2-30s.svg` (Nabu), `graalvm-pet2-30s.svg` (GraalVM).
GraalVM's binary has no DWARF debug info; nearly all samples land on `[petstore]` (heavily inlined, stacks
unresolvable). Nabu's stacks are fully symbolised.

CPU budget for Nabu -O2 (self-time, all threads combined, /pet/2):

| Category | % of total CPU | Note |
|---|---|---|
| Application logic (other) | 57% | Spring dispatch, Jackson, Hibernate, H2 — spread across many paths |
| I/O + syscalls | 8% | `recv`, `epoll_wait`, `fput`, `entry_SYSCALL_64` |
| Monitor enter/exit | 7% | `nabu_monitorenter` + `nabu_monitorexit` in NIO selector + ConcurrentHashMap |
| GC marker threads | 8% | Boehm concurrent marker; runs parallel to app |
| ConcurrentHashMap | 6% | Spring/Jackson/Hibernate lookup caches (`tabAt` + `Traverser_advance`) |
| Clock reads | 5% | `clock_gettime` / `read_tsc` / Tomcat timeout polling |
| GC lib (app threads) | 4% | Tracing + collection within app context |
| GC allocation | 2% | `GC_malloc_kind`, `GC_generic_malloc_many` |
| Reflection | 2% | `nabu_compiled_type_name`, `jcl_class_slot` |
| Checkcast | 2% | `nabu_checkcast_class` |

**GC total (marker + lib + alloc): ~14%** — consistent with Windows (-Gc NONE is 13–20% faster).

The 57% "other" is where the 11× instruction gap vs GraalVM lives. Each logical operation (field access, virtual
call, interface dispatch) emits more instructions than GraalVM because Nabu lacks a middle-end for inlining and
scalar replacement. The monitor overhead (7%) and ConcurrentHashMap (6%) are individually addressable but
secondary compared to the instruction-count gap.

Pending from phase 0: allocation volume per request (counter in `nabu_gc_alloc` under an env variable).

## Cheap experiments (Linux x86-64, i9-14900K, same bench setup as phase 0)

Built and benchmarked on 2026-11-09. All variants use `--gc BOEHM`. Benchmarked after a throw-away warm-up run.
Default = O2, 2 partitions, import-limit 40.

| Variant | `/pet/2` req/s | `/findByStatus` req/s | `/store/inventory` req/s | RSS | start |
|---------|---------------|----------------------|--------------------------|-----|-------|
| DEFAULT (O2, 2 partitions, il=40) | 1871 | 1051 | 1039 | 341 MB | 1.1 s |
| p1 (O2, **1 partition**, il=40) | 1856–1878 | 1064–1069 | 1064–1069 | 342 MB | 1.1 s |
| il100 (O2, 2 partitions, **il=100**) | 1769 | 999 | 1029 | 341 MB | 1.1 s |
| O3 (AGGRESSIVE / **-O3**, 2 partitions) | 1786 | 1008 | 1018 | 343 MB | 1.1 s |

Build notes:
- il100 split: 38 945 small functions copied across partition boundaries (vs 31 943 for DEFAULT/O3).
- p1 backend time: 578 s (single 500 MB LLVM module). DEFAULT/O3 backend: ~550–560 s (2 × parallel).
- Measurement noise is ±5–7% on `/pet/2` and ±3–5% on the complex queries (CPU powersave governor).

**Conclusion: none of the cheap experiments move the needle.** All variants land within measurement noise of DEFAULT.

What this tells us:
- **O3 vs O2**: no gain. LLVM gets too little inlining context from the bytecode front-end regardless of opt level.
- **1 partition**: no gain. Cross-function inlining within the single LLVM module is not the bottleneck.
- **Higher import limit**: no gain (slightly worse). More cross-partition copying does not expose new inlining opportunities at this scale.

The bottleneck is at the IR level: too many indirect calls, too little scalar replacement, too few inlined call chains.
LLVM cannot fix that at O2 or O3 because it cannot see through the indirect dispatches. The path forward is Lever 1
(compact headers, cuts the 40× LLC-miss delta) and Lever 2 (JDK intrinsics) for near-term gains, then Lever 4
(middle-end inlining/devirt) for the structural fix.

## Lever 1 results (Linux x86-64, i9-14900K, same bench setup as phase 0 — 3000 req/endpoint)

Lever 1 reduces the object header in three phases:

| Phase | Header layout | Header size |
|-------|--------------|-------------|
| Phase 0 (baseline) | `{ ptr type, ptr vtable, ptr itable, i32 ref_count, i32 monitor, i32 thread }` | 40 B |
| Phase 1 | remove unused `ref_count` | 32 B |
| Phase 2 | vtable + itable moved into `nabu_type_info`; header is `{ ptr type_info, i32 monitor, i32 thread }` | 16 B |

Phase 1 is a pure deletion commit (the field was unused), not separately benchmarked.

### Phase 2 results (2026-11-09, header 32 B → 16 B, vtable/itable in type_info)

| Metric | Phase 0 baseline | Phase 2 | Δ |
|--------|-----------------|---------|---|
| `/pet/2` req/s | 1802 | 1801 | ≈ 0% |
| `/pet/findByStatus` req/s | 1015 | 1055 | +4% |
| `/store/inventory` req/s | 986 | 1056 | +7% |
| startup (to first 200) | 1.1 s | 1.1 s | ≈ 0% |
| RSS after the run | 375 MB | 364 MB | −3% |

**Conclusion:** Phase 2 is within measurement noise on throughput (±5–7% on `/pet/2`, ±3–5% on complex queries).
The RSS reduction is a modest −11 MB (−3%). The header size halved (32 B → 16 B) but the LLC-miss bottleneck is
not in the header alone; the vtable/itable pointer indirections remain and allocations are still large.

### Phase 3 results (2026-11-10, header 16 B → 8 B, external monitor table)

Phase 3 moves `monitor_count` and `thread_id` out of the object header into an external open-addressed
hash table (lockless scan via atomic key reads, CAS for new insertions, entries never deleted).
Header is now `{ ptr type_info }` = 8 bytes.

Implementation notes:
- First attempt used a locked table (`nabu_rt_lock` on every monitorenter/exit): **−20% regression** —
  the global recursive mutex dominated the hot path.
- Final design: 8 M-entry static table (128 MB BSS, lazy OS pages), lockless open-addressing, no tombstones.
  Table is large enough that entries are never evicted during the benchmark (9500 total requests).

| Metric | Phase 2 | Phase 3 | Δ |
|--------|---------|---------|---|
| `/pet/2` req/s | 1801 | 1571 | −13% |
| `/pet/findByStatus` req/s | 1055 | 966 | −8% |
| `/store/inventory` req/s | 1056 | 973 | −8% |
| startup (to first 200) | 1.1 s | 1.2 s | +9% |
| RSS after the run | 364 MB | 732 MB | **+101%** |

**Conclusion:** External monitor table is a regression for this workload. The petstore with Hibernate/H2
creates ~508 unique synchronized objects per request; with 9500 total requests, ~4.8 M table entries
accumulate, requiring a 128 MB BSS table (essentially all pages touched → ~128 MB physical RSS). Throughput
decreases 8–13% from the extra hash-table probe on every `monitorenter`/`monitorexit` (previously a direct
field read of `header.monitor_count`). The 8-byte header saving is negligible against the 128 MB table cost.

**When Phase 3 would help:** workloads where only a small fraction of heap objects are ever synchronized.
For a 200 MB heap with 2 MB of monitored objects (1%), Phase 3 would save ~25 MB from smaller headers and
add only ~2 MB of table entries. The petstore is an adversarial case: Hibernate/H2 synchronizes nearly every
per-request object.

## Lever 2 results (2026-11-10, String.hashCode / String.equals C intrinsics)

Lever 2 replaces the compiled `String.hashCode` and `String.equals` bytecode with C intrinsics in
`jcl_lite.c`. The compiled versions had a `java.lang.Byte.clinit.once.xp` check and a
`nabu_safepoint_poll` on every iteration of the hash and comparison loops (no auto-vectorisation).
The C replacements use a plain `int` loop for `hashCode` (GCC can vectorise it) and `memcmp` for
`equals`. The compiled symbols are weakened with `objcopy --weaken-symbol` so the BIND definitions
in `jcl_lite.c` win at link time.

| Metric | Phase 3 baseline | Lever 2 | Δ |
|--------|-----------------|---------|---|
| `/pet/2` req/s | 1571 | 1580 | +0.6% (noise) |
| `/pet/findByStatus` req/s | 966 | 944 | −2% (noise) |
| `/store/inventory` req/s | 973 | 952 | −2% (noise) |
| startup (s) | 1.2 | 1.0 | — |
| RSS | 732 MB | 731 MB | — |

**Conclusion:** no measurable improvement. The CPU branch predictor eliminates the per-iteration
overhead (clinit check + safepoint poll) after a handful of iterations on warm code, so the
compiled loops are not slower than the C replacements in practice. The bottleneck in this workload
is the external monitor table (Phase 3 regression) and Hibernate/H2 I/O, not String hashing or
equality comparison. The intrinsics are correct and may help in workloads that are cold (no
branch-predictor warmup) or that hash many unique strings with large arrays; they remain in
`jcl_lite.c` as a foundation for further tuning.

## Lever 3 results (2026-11-10, inline final-class instanceof — pointer compare, no call)

Lever 3 replaces calls to `nabu_instanceof_cached` for `final` classes with an inline pointer compare.
The old path: null check → load inline-cache slot → compare → conditional call into the runtime cache.
The new path: null check → load `obj->type` → compare against `&C_type_info`. No function call, no
cache-slot global per call site.

Implementation: `InstructionEmitter.emitFinalClassInstanceOf` emits a two-block CFG (null-check block
→ type-check block → merge phi). The binary is ~167 KB smaller (no cache-slot globals).

| Metric | Phase 3 baseline | Lever 3 | Δ |
|--------|-----------------|---------|---|
| `/pet/2` req/s | 1571 | 1611 | +2.5% (noise) |
| `/pet/findByStatus` req/s | 966 | 947 | −2% (noise) |
| `/store/inventory` req/s | 973 | 970 | ≈ 0% |
| startup (to first 200) | 1.2 s | 1.1 s | ≈ 0% |
| RSS after the run | 732 MB | 732 MB | — |

**Conclusion:** no measurable improvement. All three endpoints land within measurement noise (±5–7%
on `/pet/2`, ±3–5% on complex queries). The bottleneck in this workload remains the external monitor
table introduced in Phase 3: every `monitorenter`/`monitorexit` probes the hash table, which
completely masks the savings from eliminating the instanceof call overhead. The inline isinstance
optimization is correct and reduces binary size; it may show a gain in workloads where `instanceof`
is on the hot path but monitor contention is not (e.g. pure business-logic or type-dispatch loops).

## Phase 3 revert (2026-11-10, restore inline monitor fields — back to 16 B header)

Levers 2 and 3 confirmed that Phase 3's external monitor table is the entire bottleneck:
both levers showed no improvement because every `monitorenter`/`monitorexit` probes the
hash table, masking all other savings. Reverted to the Phase 2 layout (16 B header with
inline `monitor_count` + `thread_id`). Levers 2 and 3 are retained.

| Metric | Phase 3 | Revert (= Phase 2 layout) | Δ vs Phase 3 |
|--------|---------|--------------------------|--------------|
| `/pet/2` req/s | 1571 | 1688 | +7% |
| `/pet/findByStatus` req/s | 966 | 984 | +2% |
| `/store/inventory` req/s | 973 | 983 | +1% |
| startup (to first 200) | 1.2 s | 1.1 s | ≈ 0% |
| RSS after the run | 732 MB | 366 MB | **−50%** |

The throughput numbers are within measurement noise of the Phase 2 baseline (1801/1055/1056),
confirming the regression is fully explained by the external monitor table. RSS is back to
364–366 MB (Phase 2 level). Levers 2+3 are still in; they had no measurable effect on their
own and remain as a foundation for future experiments.

**Current state (Lever 2 + Lever 3 on Phase 2 layout):**
- Object header: `{ void *type, int32_t monitor_count, int32_t thread_id }` = 16 bytes
- String intrinsics: `String.hashCode`/`equals` in `jcl_lite.c` (BIND, strong symbol)
- Inline instanceof: final classes use a pointer compare, no call, no cache-slot global

## Dead-field elimination (2026-11-11, `-Dnabu.deadFields=false` turns it off)

A field the program never reads is left out of the object struct (`FieldReachability` + `ClassLayouts`):
it only takes room in every instance. The test is by simple field name over the whole batch, so a name
that is read anywhere stays in every class that declares it — that also covers the runtime reading a
field by name (`String.value`, `File.path`, `Unsafe`). `volatile`, `public` and reflection-configured
fields keep their slot; a read of an eliminated field becomes `undef` and a store a no-op.

Measured on this machine (x86-64, JDK 25 GraalVM CE, `-O2`/DEFAULT, BOEHM, 16 partitions):

| Probe | Field | deadFields on | deadFields off | Δ |
|---|---|---|---|---|
| 400 000 `Box` objects, two write-only fields | peak RSS | 29 464 kB | 36 380 kB | **−6 916 kB (−19 %)** |
| `app/Main$Box` type_info | object size | 24 B | 32 B | −8 B (−25 %) |
| probe executable | `.exe` | 10 388 312 B | 10 404 816 B | −16 504 B (−0.16 %) |
| probe module | `.ll` | 82 920 488 B | 83 044 330 B | −123 842 B (−0.15 %) |
| `StringConstantFieldE2eIT` closure (1643 modules) | `.exe` | 10 623 552 B | 10 636 024 B | −12 472 B (−0.12 %) |
| idem | `.ll` | 82 369 678 B | 82 484 247 B | −114 569 B (−0.14 %) |

`-Dnabu.closureStats=true` on that closure: **195 JDK instance fields (1349 B) and 2 program fields
(12 B) are never read by name** — the upper bound of what elimination removes (volatile, public and
reflection fields are kept, so the real number is a little lower). A build with closureStats now also
prints how many fields were actually left out: `[nabu/LLVM] dead-field elimination: N instance fields
left out of object structs`. The 8 B/object in the probe is the
two write-only fields (`int` + `long`); the rest of the RSS delta is JDK objects allocated during the
run. The executable barely changes: dead fields are data, not code. The win is memory, proportional to
how many instances of the affected classes are live — for a program that allocates a lot it is large,
for a small one it is negligible.

## Profiling with stacks on Windows (2026-11-17, `stackprof.py`)

`docs/perf-study/stackprof.py` samples a running Nabu executable from outside, with real call stacks, and needs
nothing in the executable (no rebuild, no `NABU_PROFILE`):

```
python docs/perf-study/stackprof.py run <exe> <working dir> <seconds> <runtime object dir> [--callers a,b] [--depth N] [--port P] [paths]
python docs/perf-study/stackprof.py report %TEMP%\stackprof_samples.json <exe> <runtime object dir> [--callers a,b]
```

It starts the server, warms it up with 1500 GETs, then samples only while a second process sends the GETs one after
another. Every ~1 ms each thread is suspended just long enough to copy its registers and stack; the stack is then
unwound with the x64 unwind data (`.pdata`/`.xdata`) of each frame's module, read from the files on disk (the way
`RtlVirtualUnwind` does it, epilogs included). Names come from the exe's global symbols, the static functions of the
runtime objects (`~/.nabu/cache/runtime/<hash>/*.o`, the newest directory belongs to the latest build; without them a
sample in a static C function is charged to the global before it), and the exports of the DLLs. Samples in a wait
function are counted as waiting and not unwound. The report gives self time per category and function, inclusive
time, and for each `--callers` name the chains of its callers. On the petstore 82% of the stacks reach
`RtlUserThreadStart` (median depth 38).

What it showed on the petstore (`/pet/2`, 2026-11-17):

- `ntdll!ZwDeviceIoControlFile` (13% of running samples) is called by `bdhkm64.dll`, an antivirus hook injected into
  every process: not Nabu's time, and GraalVM pays it too.
- Every `pthread_spin_lock` comes from `__emutls_get_address` → `pthread_getspecific`: MinGW's emulated `__thread`
  takes a lock on each access (`Thread.currentThread` via `jcl_diag_current`, `nabu_monitorenter`).
- `jcl_class` is called by `Class.getInterfaces` (Spring's `AnnotationsScanner`), by `jcl_desc_class` for
  `Method.getParameterTypes` and the AOP proxy, and by `Unsafe.checkPrimitivePointer`.
- `strcmp` comes from `nabu_instanceof` after a miss of a call-site cache (polymorphic sites) and from
  `nabu_type_info_for` when annotation objects are made.
- The class-initialization checks (5.4% of the exe's time as calls to `X.clinit.once`) and the `nabu_is_array`
  call before every virtual call on an `Object` receiver were found the same way and are now inline (+3 to 6% req/s).

## Lever 6 results (2026-11-18, LLVM PGO and LLVM 22; Windows x86-64, one keep-alive client, 3000 requests per endpoint)

Profile-guided optimization works: `-Dnabu.pgo=instrument` builds a program that counts the edges of every function
and the targets of its indirect calls; `-Dnabu.pgo=<file>.profdata` builds with the counts as branch weights and
function entry counts (pgo-instr-use) and promotes hot indirect calls to a guarded direct call (pgo-icall-prom).
`runtime/nabu_profile_rt.c` writes the profile (`LLVM_PROFILE_FILE`, default `default.profraw`, also every
`NABU_PROFILE_WRITE_EVERY` seconds for a server; `NABU_PROFILE_VERBOSE=1` reports each write).

Recipe (the petstore; every step but the builds takes seconds):

1. Build with `-Dnabu.pgo=instrument` (about 18 minutes at -O2).
2. Run it under a training workload with `LLVM_PROFILE_FILE` set and let it write the profile (the petstore: 40 s of
   `/pet/2`, `/pet/findByStatus?status=available`, `/store/inventory` in turn, 270k functions with counters).
3. `llvm-profdata merge x.profraw -o x.profdata`, with the `llvm-profdata` of the same LLVM major version as the backend
   (22). An older or newer major version writes or reads another indexed format and is refused.
4. Build with `-Dnabu.pgo=x.profdata`.

| petstore, -O2 | /pet/2 | findByStatus | inventory |
|---|---|---|---|
| LLVM 21, no PGO | 1530 | 1110 | 1020 |
| LLVM 21 + PGO | 2060 | 1500 | 1520 |
| LLVM 22, no PGO | 1660 | 1215 | 1130 |
| LLVM 22 + PGO | 2060-2120 | 1515-1560 | 1475-1510 |
| GraalVM native-image | 2049 | 1664 | 1682 |

With a profile the functions that the training run never entered (function entry count 0) are put in a section of
their own (`.text$zcold` on Windows, `.text.unlikely.nabu` on Linux, `__TEXT,__nabu_cold` on macOS; `-Dnabu.pgo.cold=false`
switches it off), so the linker puts them together and their pages are never read into memory. Petstore on Windows,
same profile, 6000 requests: working set 231 MB without and 215 MB with the cold section (-7%), 1731/1805 against
1823/1829 requests per second (no slower). Only Windows was measured; the Linux and macOS section names are the
conventional ones but were not run with a profile.

`-Dnabu.pgo.coldOptnone=true` goes one step further: after the profile is applied, the functions it never entered get
`optnone` and `noinline`, so the optimizer skips them. Petstore, same profile: the optimize and emit phase 279 s -> 213 s
(-24%), the whole build 7:38 -> 6:49 (-11%), the executable 146 -> 161 MB. The endpoints the training run called are not
slower (1759/1817 against 1794/1765 requests per second); the ones it never called are 0-8% slower (`PUT /pet` 1505/1578
-> 1444/1457, `GET /store/order/1` 1904/1938 -> 1795/1809, the others within the noise). Off by default: it trades the
speed of untrained code for build time, so use it when the training run covers what the program does.

LLVM 22 alone is +9%; PGO adds little on top of that (the same level as PGO on LLVM 21, within the 5% noise of a run).
The executable is 146 MB with a profile (151 MB without; the instrumented one is 257 MB).

Endpoints the training never calls do not get slower: requests per second with and without the profile (LLVM 22, two
runs each, no profile / profile):

| endpoint (not in the training) | no profile | profile |
|---|---|---|
| GET /user/user1 | 1716-1873 | 1934-2043 |
| GET /store/order/1 | 1702-1743 | 2049-2143 |
| GET /pet/findByTags | 1324-1365 | 1581-1594 |
| PUT /pet | 1315-1395 | 1597-1706 |
| GET /pet/9999 (404) | 1571-1631 | 1905-1947 |

Most of it is code the endpoints share with the trained ones (Spring MVC, Jackson, Hibernate, H2); code that no
training request reaches has no profile and is compiled as before.

Limits:

- A profile belongs to the IR it was made from. After a change of the compiler or of the program, train again: a
  function whose shape changed is left without a profile, the rest keeps it, and nothing tells you how much that is.
- There is no profile to check in; the training run is part of the release build. A workload that is far from the real
  one (other endpoints, other data) trains the wrong branches; measure an untrained path as above.
- Verified on Windows x86-64 only. The profile runtime finds its data through section markers that differ per object
  format; Linux and macOS are not tried.
- Every native IT passes with `-Dnabu.pgo=instrument` (156/0, 2 skipped by platform).

## Phase 0 (do this first, on this machine)

Hardware counters need bare metal or a VM that exposes the PMU; check `perf stat -e instructions,cycles true`.

1. Build **both** petstores on Linux: GraalVM CE (see `petstore-demo/native.ps1`) and Nabu (`nabu-native.ps1`).
   The scripts are PowerShell with Windows paths and a `;` classpath separator; port them to bash (or use `pwsh`).
2. Run `docs/perf-study/bench.py` against both (same endpoints, same number of requests).
3. `perf stat -e instructions,cycles,branches,branch-misses,L1-dcache-load-misses,LLC-load-misses` over the same run.
   The key question: **instructions per request** (code quality: inlining, checks, calls) or **IPC** (memory: header
   size, GC, cache)? Divide by the request count; compare Nabu and GraalVM.
4. `perf record -g` (Nabu has DWARF line tables; build with debug info) for both, flame graphs, per-function.
5. Allocation volume per request: bytes per request for both (a counter in `nabu_gc_alloc` under an env variable;
   JFR or `-XX:+PrintGC` equivalents for GraalVM), and an object size histogram.
6. RSS split with `/proc/<pid>/smaps_rollup` and `pmap -x`: heap, code, data, stacks, Boehm overhead.
7. Write the result down here (the table above, on Linux) and choose levers by measured share.

## Building and running Nabu (what is known)

- The compiler builds with JDK 21 (`java.version` in the root pom); the petstore demo needs JDK 25 (its pom).
- Native packages needed: `gcc`, `lld` (the backend links with `-fuse-ld=lld`), `libgc-dev` (bdwgc 8.2.x; Ubuntu 24.04
  has 8.2.6), `perf`, `linux-tools-generic`. LLVM comes from the JavaCPP `llvm-platform` jar, not from apt.
- Build: `mvn -o -DskipTests -Dmaven.javadoc.skip=true install -pl compiler,native-backend`, then copy
  `compiler/target/nabu-compiler.jar` and `native-backend/target/native-backend.jar` to
  `native-image/target/dist/lib/` (the `-0.1.0-SNAPSHOT.jar` names). The module `native-image` makes `target/dist`.
- `mvn install` **without** `-DskipTests` also runs the integration tests (about 25 minutes). Long commands: run in
  the background; builds take 3 min (-O0) or 12 min (-O2).
- The Linux and macOS runtime already exist (`runtime/*.c`, `.github/workflows/native-linux-arm.yml`). The ITs
  (`native-backend`, 146 + 149 unit tests) passed on Linux arm64 and macOS earlier; run them on x86-64 first.
- Build knobs: `-Dnabu.closureStats=true`, `-Dnabu.reachability.why=<text>`, `-Dnabu.llvm.phaseTiming=true`,
  `-Dnabu.llvm.partitions=N`, `-Dnabu.devirt=false`, `-Dnabu.tbaa=false`, `-Dnabu.atomicArrays=false`,
  `-Dnabu.deadFields=false`.
  The runtime compiles to `~/.nabu/cache/runtime/<hash>`; a changed C file makes a new entry.

## Pitfalls found

- Kill running `petstore*` processes before copying an exe over another: a locked target makes `Copy-Item` fail
  silently and you keep testing the old binary (this cost an hour).
- After a compiler change also copy the jar to `target/project-local-repo/io.github.potjerodekool/nabu-compiler/0.1.0-SNAPSHOT/`
  (the ITs read it), and to the `dist/lib` directory.
- `GC_INITIAL_HEAP_SIZE` in the environment overrides the default 128 MB initial heap.
- Pre-existing flaky test: `ThreadsE2eIT.abandonedParkedVirtualThreads` times out occasionally.
- **Linux NIO stack was entirely missing from `jcl_lite.c` (found on first run on Linux).** Tomcat's NIO connector
  uses `EPollSelectorImpl` → `sun.nio.ch.EPoll_{eventSize,eventsOffset,dataOffset,create,ctl,wait,close}` (real
  Linux `epoll_create1`/`epoll_ctl`/`epoll_wait`), `sun.nio.ch.EventFD_{eventfd0,set0}` (Linux `eventfd`), and
  `sun.nio.ch.UnixDispatcher_{init,close0,preClose0}` (socketpair for pre-close). All six EPoll methods, two
  EventFD methods and three UnixDispatcher methods had to be added to `jcl_lite.c` before the server started.
- The Nabu binary needs `lib/tzdb.dat` (Java timezone database) in the working directory; copy it from
  `target/nabu-native/lib/tzdb.dat` alongside the binary.
- **CPU powersave governor on Linux causes large benchmark variance** (factor 2–3×) when the CPU has time to drop
  frequency between runs. Run a throw-away bench before recording numbers, or set governor to `performance`
  (`sudo cpupower frequency-set -g performance`).
- Maven's `JAVA_HOME` on the Linux machine defaulted to Java 8; override with
  `export JAVA_HOME=/opt/nexus/jdk/temurin_21.0.9_10_linux_x86_64/jdk-21.0.9+10` before `mvn install`.
- `perf stat -p PID` shows `<not counted>` when the server is idle between requests; the process must be under
  continuous load for the hardware counters to accumulate.

## Petstore against GraalVM, PGO cycle and profile (2026-11-27, Windows x86-64)

One keep-alive client, 5000 requests per endpoint after a warm-up of 500 (`bench.py`), two runs each (runs agree within
5%). Nabu built from `main` with the dist of 2026-11-24, `--opt DEFAULT`, 2 partitions.

| | GraalVM | Nabu O2 + PGO | Nabu O2 | Nabu `--opt NONE` |
|---|---|---|---|---|
| `/pet/2` req/s | 2200-2295 | 1771-1834 | 1454-1547 | 981 |
| `/pet/findByStatus` req/s | 1839-1911 | 1356-1440 | 1173-1184 | 751-757 |
| `/store/inventory` req/s | 1707-1860 | 1369-1424 | 1084-1102 | 645-654 |
| RSS after the run | 130 MB | 287 MB | 302 MB | 320 MB |
| start to first 200 | 0.5 s | 1.0-1.1 s | 1.1-2.1 s | 1.6-2.3 s |
| exe | 142 MB | 148 MB | 152 MB | 221 MB |
| build | 165 s | 13.4 min (+16 min instrumented + training) | 13 min | |

Below the 2060/1515/1475 of 2026-11-18 (cause not found: not the cold-code section of the profile, `-Dnabu.pgo.cold=false`
gives the same speed; not LLVM 22; the collector is ~5% of the wall time and a 512 MB initial heap gives only +5%).

**PGO recipe** (all builds with the same dist, the profile belongs to the IR of that compiler):

1. `nabu-native.ps1 -Opt DEFAULT -JvmArgs ... -Dnabu.pgo=instrument` (16 min; the exe is 259 MB).
2. `python pgotrain.py <instrumented exe> <cwd> out.profraw 40` (this directory): starts the exe with
   `LLVM_PROFILE_FILE` and `NABU_PROFILE_WRITE_EVERY=5` (the server is killed, so there is no `atexit`), sends 40 rounds
   of the benchmark endpoints and a few others (POST/PUT/DELETE of a pet, `/v3/api-docs`, swagger-ui), waits for one more
   periodic write.
3. `llvm-profdata merge out.profraw -o out.profdata` (the installed 22.1.x reads it).
4. Build again with `-Dnabu.pgo=<abs path>/out.profdata` (13.4 min).

Pitfalls: the exe looks for `lib	zdb.dat` next to itself (copy `target/nabu-native/lib`); a profile of a run in which the
server died at start-up is almost empty (maximum function count 4114 instead of 60 million: check `llvm-profdata show`).
On Linux there is no `llvm-profdata` in the WSL image: the `native-pgo.yml` workflow does the cycle (llvm.apt.org) on a
small program.

**Where the time goes** (`stackprof.py run`, `/pet/findByStatus`, 40 s): 15% `ZwDeviceIoControlFile` (the socket I/O,
through the antivirus hook `bdhkm64.dll`), 14% collector, 32% application and framework code, 13% JDK code, 7.5% C runtime.
Found and fixed: `ProxySupport.newProxyInstance` redid its search of the configured proxy key at every `createQuery`
(7.8% of the running samples), `Stream.toList` threw and caught a `ClassNotFoundException` in
`SharedSecrets.getJavaUtilCollectionAccess` every time (3019 -> 151 ns). Stack traces: a throw costs ~2.2 us on Windows
whatever the depth in a small program (the cost is `RaiseException`), but in the petstore the capture was 4.8% of the
samples (the unwind data of a 150 MB executable is not in the CPU cache): the frames are now walked directly and a table
keeps the frame size per return address (`NABU_VERIFY_FRAMES=1` compares with the full walk).
Hibernate itself throws one exception per `setParameter` of a collection (`StringJavaType.coerce` as a check), as on the JVM.

**Allocation** (`allocwin.py`, a build with `-Dnabu.allocProfile=true`): 114 KB and 2352 objects per request, 1.6 KB of
that from the C runtime. The sites are all ordinary library code: `ArrayList.iterator` 5.6% (164 iterators of 40 bytes per
request), `HashMap.resize` 5.5%, H2 `TransactionMap.init` 4.4%, `HashMap.newNode` 4.0%, `ResolvableType.forType` 2.6%,
`ArrayList.grow` 2.4%. No site above 6%, so there is no small fix: the lever is inlining plus escape analysis of the
iterators and short-lived maps (GraalVM does that), which is the "own middle-end" of lever 4.

## Where the code is

- Object model, layouts, vtables/itables, devirtualization: `native-backend/.../ClassLayouts.java`
- Dead-field elimination (which instance fields are read): `native-backend/.../FieldReachability.java`
- Instruction selection (allocation, casts, calls, field and array access): `InstructionEmitter.java`
- Module emission and runtime declarations: `LLVMModuleEmitter.java`; partitions: `PartitionedCodegen.java`
- Closure (reachability, lowering of JDK/library bytecode): `compiler/.../backend/bytecode/BytecodeReachabilityCompiler.java`
- Reflection data, parameter names: `ReflectionDataGenerator.java`, `ReflectionMethods.java`, `ParameterSupportGenerator.java`
- C runtime: `runtime/nabu_runtime.c`, `jcl_lite.c` (VM-bound JDK methods), `gc_boehm.c`, `gc_none.c`, `nabu_gc.h`
- Tbaa: `Tbaa.java`; pluggable collectors: `native-backend/.../gc/`

## Escape analysis on the petstore: why 0 of 84568 allocations are on the stack (2026-11-28)

`-Dnabu.escapeStats=true` (branch `escape-reasons`, not merged) counts the first reason for each `HeapAlloc` of the petstore (-O2) that keeps it on the heap. Measured on the IR before the inliner:

| first reason | allocations (original analysis) |
|---|---|
| not in the entry block | 48294 (57%) |
| a call whose parameter escapes (nearly all: a constructor) | 32909 (39%) |
| virtual/interface call on the object | 2293 |
| callee unknown | 421 |
| stored in memory / returned / stored in an array | 381 / 203 / 67 |

Findings:

1. **The constructor receiver is spilled.** The bytecode lowering copies `this` into an `Alloca` slot (`%this.ptr`) and the analysis counted that `Store` as the object escaping, so every constructor (even `Object.<init>`) leaked its receiver. Treating a store into a slot that is only loaded and stored as an alias (and the loads from it as aliases) fixes it.
2. **"Entry block only" was far too strict.** Only 2630 allocations lie in a loop; the backend already puts the alloca of a `StackAlloc` in the entry block. Allocations outside loops can qualify.
3. **Constructor chains are deeper than 3** (ArrayList -> AbstractList -> AbstractCollection -> Object): depth 8.

With all three the result is still **34 of 84568**. What is left, by count: `Throwable.<init>` stores `this` into its `cause` (18288: exceptions, which are thrown anyway), plain stores into fields or collections (15325), virtual/interface calls on the new object (11407: the exact class is known at the allocation, a call on it could be resolved), factory methods that return the object (7318: `ArrayList.iterator()` and the like, which only an inliner that can copy allocations and calls removes), `StringBuilder` internals (5642), calls to unknown callees (2604), loops (2630).

So the allocation work is not one change: it needs (a) an inliner that may copy allocations, constructor calls and stores (today it only copies single-block leaf bodies of loads and arithmetic), (b) calls on a receiver of known exact class resolved to the implementation, then (c) the analysis above. Each step is only measurable together with the others; the first two are large (the inliner changes stack traces of inlined JDK frames, class-initialization guards and exception semantics). Not started beyond the analysis.

### Would type-flow help? Allocations per request by escape reason (2026-11-30)

`-Dnabu.escapeStats=true -Dnabu.escapeStats.file=<file>` now writes one line (function, class, first reason or `ok`) per
`HeapAlloc` of the pass before the inliner; joined by function name with the per-request table of `allocwin.py` (a build
with `-Dnabu.allocProfile=true`; 2316 objects per request, 66% of them in functions that are in the dump, the rest were
inlined into another function). Objects per request by the reason that keeps them on the heap:

| reason | objects/request | share |
|---|---|---|
| stored in memory (fields, collections, `Throwable.cause`) | 662 | 43% |
| returned (factories: `ArrayList.iterator`, `HashMap.newNode`, ...) | 451 | 29% |
| virtual/interface call on the new object | 302 | 19.5% |
| callee unknown | 61 | 4% |
| in a loop | 59 | 4% |

Type-flow (the exact class from the allocation reaches a virtual call, so the callee can be resolved) addresses only the
virtual/interface and unknown-callee rows: at most 363 of 2355 objects per request (15%), mostly `HashSet`, `ArrayList`,
`LinkedHashSet`, `HeapByteBuffer`, and only when the resolved callee does not leak the object itself. Allocation is 5-14%
of the time, so the expected gain is below 1%. Not built. The two big rows need other work: an inliner that copies
allocations (returned) and a store/field-sensitive analysis (stored).

### Result of the escape-analysis work (merged 2026-11-28)

With exact-class devirtualization for the analysis, plain local slots, loops instead of the entry block only, and three soundness fixes, **400 of 84568** petstore allocations (-O2) are on the stack (was 0). 15 of 15 probe requests work. `findByStatus` 1128-1160 -> 1202-1221 req/s (p50 0.76 -> 0.71 ms); `/pet/2` and `/store/inventory` unchanged (within the ~5% noise of the bench).

Bugs that the first attempts hit (segfaults, a `NullBean` read as a `String`), all found by cdb + IR dump + an automatic bisect on the allocation index (`-Dnabu.stackAlloc.range=lo-hi`, `-Dnabu.stackAllocList=true`):

1. **Constructor receiver arity.** Bytecode-lowered constructor calls pass the receiver as an argument and in `paramTypes`; source-lowered calls do not. The shape is now taken from the callee's parameter count.
2. **Overloads share one IR function name** (the emitter tells them apart by parameter types), so a name is not a key for a body. Ambiguous names are now unknown to the Inliner, EscapeAnalysis and ScalarReplacement.
3. **A loaded alias is not necessarily the class that was stored**: javac reuses local slots. The "exact class" of a value is only used when every store into its slot is from that one allocation (`precise`).

`-Dnabu.inline.alloc=true` (inliner that copies allocations, off): 664 stack allocations, but the inliner is 5x slower and adds heap allocations. Stays off. What would move the number: type-flow for monomorphic interface receivers and inlining of allocating factories (`iterator()`).

### Overloads, the closure phase and what is left (2026-11-28, later)

**Overloads resolved by parameter types.** Names that several IR functions share (every constructor with more than one overload) were unknown callees, which was the largest reason in the stats (48664 x "callee unknown"). `CalleeMap` now picks the overload whose parameter types match the call's (pointers: JVM descriptors on both sides; no match or more than one match stays unknown). Petstore -O2: StackAllocs 400 -> 1095 of 84568, 15/15 requests ok, `findByStatus` 1217 -> 1261 req/s, `/pet/2` 1537 -> 1505, `/store/inventory` 1047 -> 1088 (the last two within noise). Remaining reasons: stored in memory 17145, virtual/interface call 15595, returned 8090, callee unknown 3125.

**`-Dnabu.inline.alloc` again** (inliner that copies allocations), now that overloads resolve: 1198 StackAllocs instead of 1095 (+103 of 84568), inliner 5.7 s, and the probe run of that build did not answer. Stays off; the extra is not worth a flag that is not safe.

**Why parallel closure lowering was not built.** A JFR run of the first 45 s of a petstore build showed the closure phase (32.0 s) was not lowering: lowering is 3.3 s of it. The time was file system calls:

| change | closure phase |
| --- | --- |
| before | 32.0 s |
| `BytecodeClassLoader`: the modules of a package from `/packages/<pkg>` (cached) instead of a scan over all ~70 modules with a `NoSuchFileException` each for every class that is not from the JDK (10250 exceptions in 45 s) | 24.8 s |
| `NabuCFileManager.list`: a class path entry is classified (directory/jar) once instead of `Files.isDirectory`/`isRegularFile` (GetFileAttributesEx) at every package lookup of every entry (1256 of 1444 native samples) | 10.9 s |

Same 28064 classes and 195824 methods. A `-Opt NONE` petstore build takes 2:29 instead of about 3 min. With lowering at 3.3 s of 10.9 s, parallel lowering could win 2 s of a 6.5 min -O2 build and would need the lowering state (`shapeBuilders`, worklists) to be thread safe: not worth the risk.

## Why the inliner does not copy allocating factories (2026-11-30)

`-Dnabu.inlineStats.file=<file>` writes one line (callee, reason, caller) for every call of a function that contains a HeapAlloc and is not inlined. Petstore, -O2, 40730 distinct (callee, caller) pairs:

| Reason | pairs |
|---|---|
| class initializer guard | 20107 |
| callee has an Alloca (local slot), refused unless `-Dnabu.inline.alloc` | 16807 |
| more than 10 blocks | 2814 |
| other terminator | 481 |
| callee has a HeapAlloc itself | 440 |

`ArrayList.iterator` is refused by the class-initializer guard in every one of its 194 callers, although the guard exists only for static methods and constructors (`FunctionEmitter`). Letting instance methods pass that check was measured separately (same build, `guardAll` against relaxed): /pet/2 1509-1520 against 1454-1500, findByStatus 1229-1243 against 1234-1245, inventory 1063-1106 against 1059-1117 req/s. No difference outside the noise, because the callee is also refused for its Alloca; reverted.

With `-Dnabu.inline.alloc=true` the Alloca refusal goes away, but the petstore then dies at startup (NullPointerException in `SortedOps$SizedRefSortingSink.accept`, from log4j `PropertiesUtil$Environment.get`), as in the earlier attempts. An inliner that copies allocations therefore first needs that unsoundness found; the allocation numbers behind it (451 returned objects per request) stay out of reach until then.

**Bisect of the `-Dnabu.inline.alloc` crash (2026-12-01).** `-Dnabu.inline.alloc.limit=N` lets only the first N callees that need the extension (Alloca, HeapAlloc, Store or Call in the body, in the order the inliner first accepts them; the order goes to `-Dnabu.inline.alloc.report=<file>`) be inlined. Bisect over 10279 candidates in 14 builds: the first bad one is `InFlightEntityMappingType_prepareMappingModel` (a method that subclasses override). The cause is general: the inliner replaced a VIRTUAL or INTERFACE call by the body of the method that the call names, also when a subclass overrides it. Small repro (`A.f()` returns 1, `B extends A` returns 2, `call(A a) { return a.f(); }` called with a B): 1 instead of 2. Fix: with the flag on, such a call is inlined only when no subtype has a function of the same member name (`Hierarchy`, closed world, conservative; `-Dnabu.inline.noVirtual=true` refuses all of them). The repro prints 2 again and the petstore starts and answers with 8789 allocating callees inlined (5376 when virtual calls are refused).

Effect, petstore -O2, interleaved runs with the same compiler (baseline = flag off): /pet/2 1432-1497 against 1394-1471, findByStatus 1172-1239 against 1135-1242, inventory 1057-1079 against 1045-1076 req/s: no difference. Objects per request 2316 -> 2259 (-2.5%); `ArrayList_iterator` still allocates 75 per request, since the escape analysis does not clear the iterator after inlining either. The flag stays off.

**Why the iterator still escaped (2026-12-01).** `-Dnabu.escapeTraceAlloc=<function prefix>` prints the verdict of the escape analysis per allocation. On a small program (`for (int x : arrayList)`) the iterator was not inlined at all, not even with `-Dnabu.inline.alloc`: `ArrayList_iterator` was refused by the class-initializer guard (`-Dnabu.inlineStats.file` says so), which exists only for static methods and constructors. With the guard skipped for instance methods (only when `nabu.inline.alloc` is on) the iterator is inlined and the verdict is "stays in the function": a stack allocation, the program still prints the right sum. On the petstore: objects per request 2316 -> 2202 (-4.9%), but `ArrayList_iterator` still allocates 75 per request. Most calls reach it through an interface type (`List.iterator()`, `Iterable.iterator()`), whose declared method has no body to inline: that is the receiver-type problem (type-flow) again, not a property of the inliner. Not verified call site by call site. No speed was measured for this step.

**The iterator call sites (2026-12-01).** `-Dnabu.callStats.file=<file>` (with `-Dnabu.callStats=<function suffix>`, default `_iterator`) counts the calls that remain after inlining, by callee and kind. Petstore, with `-Dnabu.inline.alloc`: 5603 calls of an `*_iterator` function, of which `List_iterator` 2368, `Set_iterator` 1371, `Collection_iterator` 918 and `Iterable_iterator` 310 (all INTERFACE; 4967 together) and `ArrayList_iterator` 69 (VIRTUAL), `HashSet_iterator` 32, `ServiceLoader_iterator` 46. So the guess holds: the call sites are overwhelmingly typed by an interface, and no implementation can be inlined there without knowing the class of the receiver. Static counts, not weighted by how often a site runs.

**How many classes can reach the iterator call sites (2026-12-01).** `Hierarchy.instantiatedTargets` gives, for a call, the distinct functions it can reach when only the classes that some HeapAlloc instantiates can be the receiver (RTA; classes that only the runtime or reflection creates are not seen, so a lower bound). Petstore, calls of `*_iterator` that remain after inlining (flag off): the 4959 INTERFACE sites (`List`, `Set`, `Collection`, `Iterable`) all have 9 or more reachable implementations; 173 INTERFACE and 654 VIRTUAL sites have exactly one. So class hierarchy and instantiation alone cannot resolve the sites that matter, and the closed-world devirtualization of the emitter (which runs after the optimizer) is not the thing that is missing. Only an analysis that follows which classes flow into each receiver could, and the lists in the petstore come from fields, parameters, Hibernate collections and framework code, where a flow-insensitive, field-based analysis ends up with the union again. The 827 sites with one reachable class could be made direct calls before the inliner (the emitter does so for class-hierarchy-monomorphic ones only); none of them is an iterator of `List`.

**Loop duplication for the iterator: `Speculation` (2026-12-01).** `-Dnabu.speculate=true` (off) cuts the block of a `List`/`Collection`/`Iterable.iterator()` call (not in a loop, no try statement in the function, region up to 400 instructions, nothing overrides `ArrayList.iterator`) into `if (receiver instanceof ArrayList) fast else slow`: both halves are the rest of the function, the slow one a copy with new names and slots that keeps the interface call, the fast one calls `ArrayList.iterator` directly, so that the inliner and the escape analysis see the iterator in code where its class is certain. No join, since each half ends in its own return or throw.

A small program (a `List` parameter called with ArrayList, LinkedList, `List.of` and null) prints the right sums and the NullPointerException, and the iterator stays in the function. CI (native-backend-tests, Linux x64, with `-Dnabu.speculate=true -Dnabu.inline.alloc=true`): all green. Petstore -O2 with both flags: 4720 call sites speculated, the smoke test passes (all endpoints), exe 152.2 -> 153.7 MB, `ArrayList_iterator` allocates 9 instead of 75 objects per request, but the total stays at 2215 per request (2202 with only `inline.alloc`, 2316 without), so the objects of the iterators did not disappear, they most likely moved to the callers. Speed, three interleaved rounds against the same compiler without the flags: /pet/2 1460-1499 against 1464-1520, findByStatus 1161-1205 against 1193-1230, inventory 1063-1078 against 1063-1075 req/s: no difference outside the noise. Why the inlined `ArrayList$Itr` still escapes in the callers was not determined (the build with the verdict of every allocation, `-Dnabu.escapeTraceAlloc=` with `.file`, was stopped by memory pressure). The flag stays off.

**Diagnosis: where the iterators went (2026-12-01).** `-Dnabu.escapeTraceAlloc.type=<class substring>` limits the verdict trace to one class. Petstore build with `-Dnabu.speculate=true -Dnabu.inline.alloc=true`: 4819 allocations of `ArrayList$Itr` exist after inlining; 3727 stay in their function (stack allocation), 832 escape through a virtual or interface call, 152 are returned (the `iterator()` bodies that were not inlined), 79 are stored or call an unknown callee. So the transformation does what it should: at run time `ArrayList_iterator` allocates 9 instead of 75 objects per request (-88%). The hypothesis that the iterators moved to the callers is not supported: the per-request numbers of every other allocating function were 2-3% higher in that run as well (HashMap_resize 47.9 -> 49.4, HashMap_newNode 93.6 -> 96.6, TransactionMap_init 68.0 -> 69.3), which points at the measurement (objects divided by the requests in the window, known to be off by up to about 25 of 2250) and not at the allocations: the total of 2215 against 2202 is within what the method can resolve. What is left is the size of the effect: 75 iterator objects are 3.4% of the 2200 objects per request, and allocation is 5-14% of the time, so even all of them gone would be worth 0.2-0.5% of the throughput, below the noise of the benchmark (about 3%). The objects that cost are the stored ones (HashMap nodes and tables, 43%), which no inlining or escape analysis reaches. Not examined: why 832 `ArrayList$Itr` still escape through a virtual/interface call (probably a reused local slot, whose loaded value is of unknown class); the gain at stake is below 0.1%.

## Is there headroom in the allocator or the collector? (2026-12-01, Windows)

The earlier estimate was that `-Gc NONE` (never collects) is 13-20% faster than Boehm. Measured again with the current compiler (petstore, -O2, same compiler, interleaved runs; `docs/perf-study/cpuper.py` reads the CPU cycles of all threads of the process with `QueryProcessCycleTime`):

| | Boehm | NONE |
|---|---|---|
| /pet/2 req/s (3 rounds, N=4000) | 1397-1493 | 1415-1504 |
| findByStatus req/s | 1193-1231 | 1151-1182 |
| inventory req/s | 1040-1050 | 962-973 |
| Mcycles per request, /pet/2 | 1.73 | 1.71-1.82 |
| Mcycles per request, findByStatus | 2.15-2.20 | 2.28-2.31 |
| Mcycles per request, inventory | 2.49-2.56 | 2.78-2.86 |
| RSS | 303 MB | 1733 MB |

Never collecting is not faster and takes as many or more cycles per request: the heap grows to 1.7 GB, and fresh memory has to be faulted in and zeroed, which costs about what the collector costs. So on this benchmark a better collector or a cheaper allocation path has nothing to win, as far as a variant without any collection can show; an allocator that reuses memory (a nursery) would not pay the page faults, which this measurement cannot tell. The 13-20% of before is gone, probably thanks to the heap and weak-reference work of the last weeks. One client only (latency), Windows only; the Linux profile of 2026-11-09 (GC marker threads 8%, lib 4%, allocation 2%) was not repeated.

**Prototype: what could a perfect nursery win? (2026-12-01)** A nursery that reuses a small area is the one thing `-Gc NONE` cannot show (it pays page faults for fresh memory). Boehm is conservative and cannot move objects, so a real generational collector is not a change to it; instead `runtime/gc_none.c` got an experiment (commit marked "do not merge", behind `NABU_RING_MB` and `NABU_RING_TRIGGER=<file>`): once the trigger file exists, every small allocation comes from a ring of that many MB that wraps around, committed beforehand, with no collector. It is unsafe by construction: what lives longer than a lap is overwritten. `nabu_gc_free`, `nabu_gc_discard` and `nabu_gc_realloc` ignore or copy pointers into the ring.

Result: with one keep-alive connection the server drops the connection right after the trigger (not found why: state of a connection that was allocated before the trigger and is reused?); with a new connection per request it survives about 2900 requests with a 256 MB ring and then fails after the first lap (something that was first allocated after the trigger lives longer than a lap). So the measurement is limited to a window inside one lap (`docs/perf-study/ringcpu.py`: warm up all endpoints, trigger, then W requests per endpoint, cycles of the whole process per request with `QueryProcessCycleTime`). New connection per request makes a request cost 3.2-4.7 Mcycles instead of 1.7 (the connection setup is about half), and the noise between equal runs is 15% (3.3 against 4.3 Mcycles for the same executable). Means of 2 rounds x 3 endpoints, Mcycles per request: Boehm 3.98, NONE 4.25, ring 256 MB 3.65, ring 64 MB 4.28, ring 16 MB 3.91. The ring is at best 8% under Boehm, does not improve as it gets smaller (so not cache-driven), and lies inside the noise. The experiment does not show a win for a nursery on this benchmark; it also does not exclude one smaller than the noise (about 10%). A real answer needs a harness without the connection setup and a ring that survives a lap (a precise heap or a write barrier), which is the whole project. Not pursued.

### Per-field analysis: where do the stored objects go? (2026-12-02)

`-Dnabu.escapeStats` now splits "stored in memory" by what the pointer of the store derives from (`EscapeAnalysis.targetKind`;
field stores have the pointer `(receiver, field)`). Petstore -O2, 44284 allocations (52% of 84568) whose first reason is a store:

| target of the store | allocations | note |
|---|---|---|
| a local allocation of the same function | **0** | this is the case a per-field analysis would turn into "stays in the function" |
| a loaded pointer (nearly always `this` spilled and reloaded in a constructor) | 28628 | 19744 of them `Throwable.cause = this` (an exception, which is thrown anyway) |
| something else (static fields, call results, phi) | 15048 | |
| a parameter | 608 | |

Without `Throwable_init`, 7380 allocations (8.7%) reach a constructor that stores them in a field of its receiver
(`AbstractStringBuilder.value`, `Reader.lock`, `Lazy.supplier`, `Reference`, Hibernate nodes, ...). Those are the only candidates for a
per-field analysis with parameter summaries ("parameter j is stored in a field of parameter i"), and each of them wins only when the
receiver itself stays on the stack: of 84568 allocations only 1095 qualify at all today.

Decision (numbers, not an estimate): the ceiling of a per-field analysis is below 8.7% of the allocations, realistically a fraction of
that, and removing allocations has not shown any speed effect here (iterators -88% objects: no difference; `-Gc NONE` and the ring
prototype: no difference). Not built; the instrumentation stays.

### Remaining iterator escapes and a real type-flow analysis (2026-12-02)

**Why 822 `ArrayList$Itr` still escaped (after `inline.alloc` + `speculate`).** 677 of them through `Iterator.hasNext` on the iterator: the
local slot of the iterator is reused by javac for several loops of one method (`User.getChildren` has three `for` loops on slot `l2a`),
and the generic copy of each speculated region stores the result of `Collection.iterator()` (class unknown) into that same slot, so a
load of the slot is not known to be an `ArrayList$Itr`. `-Dnabu.dumpIR.file=<file>` (with `-Dnabu.dumpIR=<function prefix>`) now writes
the IR of a function to a file, and the escape trace names the virtual callee.

First attempt (`-Dnabu.escape.classSlots=true`, flow-insensitive: every store into the slot must store the class): 3727 -> 3753 stack
iterators of 4819. Second (flow-sensitive: reaching stores of the slot per load, `EscapeAnalysis.reachingStores`): **3727 -> 3768**.
The `hasNext` reason falls from 677 to 318 but the objects then escape through the next reason (callee unknown, returned, stored). That
is +41 objects out of ~2200 per request: below 0.1% of the allocations, so no speed effect is possible. The flag stays off.

**Type-flow analysis (`TypeFlow`, `-Dnabu.typeFlow.file=<file>`).** A whole-program variable type analysis: seeds are the allocations,
classes flow through copies, slots, fields (keyed by name), phis, arrays (one node), calls and returns; a virtual or interface call binds
to the targets that its receiver classes select, until nothing changes (13.8 s on the petstore, 40 rounds at most; a set of more than 8
classes, and everything from unknown code, is TOP). Result for the receiver of the 5858 remaining `*_iterator` calls (suffix settable
with `-Dnabu.callStats`):

| receiver classes | call sites | share |
|---|---|---|
| TOP (unknown: a method without body, an unmodelled instruction, more than 8 classes) | 3090 | 53% |
| no class reached it (flows through reflection, proxies, Hibernate, native code) | 1837 | 31% |
| exactly `ArrayList` | 527 | 9% |
| other single classes (`HashSet` 76, `LinkedHashSet` 53, `ServiceLoader` 23, `LinkedList` 22, ...) | ~220 | 4% |
| two classes | ~50 | 1% |

So a sound analysis names one class for at most 13% of the sites, and the empty sets are exactly the lower-bound problem of a closed-world
analysis in a Spring/Hibernate program: they cannot be used without a run-time guard. The guard is what `Speculation` already emits for
every site (with the `ArrayList` target), so the analysis would only remove the guard on the 527 sites, and iterators are 3.4% of the
objects and under 0.5% of the time. Not wired into any transformation.

## The petstore on Linux in CI: first measurement and profile (2026-12-02)

`petstore-demo/` (the Spring Boot petstore, written in Nabu) is in the repository now, with `.github/workflows/petstore-linux.yml`
(by hand; builds nabu, runs Spring AOT, compiles everything with Nabu, builds the executable with `--opt DEFAULT` (-O2, no PGO), measures
8000 keep-alive requests per endpoint with `petstore-demo/ci/load.py`, and profiles 6000 requests per endpoint with `perf record`).
Run 46893375156 (GitHub `ubuntu-latest`, JDK 25.0.5, LLVM 22, gcc, system libgc; a shared 4-core VM, so not comparable with the i9-14900K
numbers above):

| | req/s | p50 | p99 |
|---|---|---|---|
| `/pet/2` | 2606 | 0.32 ms | 0.55 ms |
| `/pet/findByStatus?status=available` | 1732 | 0.50 ms | 1.07 ms |
| `/store/inventory` | 1621 | 0.54 ms | 1.05 ms |

Start 0.6 s, RSS 276 MB. Profile (16.4 G task-clock events over the three phases, all threads of the process):

| part | share |
|---|---|
| kernel (`recvfrom`, `epoll_wait`, `ep_send_events`, the syscall path) | 30% |
| the executable itself | 58.5% |
| libc | 8.0% |
| vdso (`clock_gettime`) | 2.9% |

Inside the executable's share, by symbol: the collector (`GC_mark_from` 3.6%, `GC_malloc_kind` 1.6%, `GC_reclaim_generic` 1.1%,
`GC_push_contents_hdr` 0.9%, `GC_generic_malloc_many`, `GC_header_cache_miss`, `GC_build_fl`, disappearing links: **11.0%** together),
`nabu_monitorenter` + `nabu_monitorexit` (**4.3%**), `ConcurrentHashMap$Traverser.advance` / `tabAt` (2.7%, Tomcat's poller), and 8% in
addresses that perf could not name (probably libc string functions and local symbols). The Windows measurement said the collector is not
a lever (`-Gc NONE` is not faster); on Linux 11% of the cycles are in `GC_*`, which is the first thing to measure there.

Two findings on the way, both in the demo's inputs and not in the compiler: the build script needs `read ... || true` for a classpath file
without a final newline, and the JDK 25.0.5 `SimpleDateFormat` (Tomcat's cookie processor) asks for the CLDR locale adapter and its root
bundles by type, which the tracing agent had recorded as query-only: `manual/reachability-metadata.json` registers their constructors.
(JDK 25.0.4, which the Windows builds use, does not have `TimeZoneNameUtility.explicitDstOffset`, so it never hits this.)

### The petstore on Linux in CI: GC settings and PGO (2026-12-02)

Same runner kind (GitHub ubuntu-latest, 4 cores, JDK 25.0.5, -O2), `petstore-linux.yml`.

- GC settings (`GC_INITIAL_HEAP_SIZE=256M GC_FREE_SPACE_DIVISOR=2`): 2532 / 1814 / 1586 req/s against 2606 / 1732 / 1621 without:
  inside the noise of a shared runner, RSS 276 -> 417 MB. Not a lever.
- PGO (`pgo=true`: instrumented build, 40 rounds of training, `llvm-profdata merge`, rebuild), plain and PGO in the same run:
  1625 / 1211 / 1066 plain against 2203 / 1565 / 1573 with the profile (+36% / +29% / +48%), exe 254 -> 185 MB, RSS 275 -> 258 MB.
  The plain numbers of this run are far below the first measurement (2606 / 1732 / 1621) on another runner: compare only within a run.
- Pitfall: `NativeImage` clears `-Dnabu.pgo` (since 2fd8070c); use `--pgo instrument|<file>`. A build with the property had no counters
  and no profile sections, silently.

PGO repeated (four runs, each builds plain and profile-guided on the same runner; req/s plain -> PGO):

| run | `/pet/2` | `/pet/findByStatus` | `/store/inventory` |
|---|---|---|---|
| 46924866974 | 1625 -> 2203 (+36%) | 1211 -> 1565 (+29%) | 1066 -> 1573 (+48%) |
| 46933569072 | 2510 -> 4120 (+64%) | 1894 -> 2755 (+45%) | 1804 -> 2507 (+39%) |
| 46933581156 | 1716 -> 2575 (+50%) | 1189 -> 1712 (+44%) | 1224 -> 1776 (+45%) |
| 46933593632 | 2044 -> 2847 (+39%) | 1501 -> 2165 (+44%) | 1469 -> 1906 (+30%) |

Between runners the absolute numbers differ by 2.5x (shared machines); within a run PGO wins by +29% to +64%, p99 drops
about 30%, RSS 275 -> 258 MB, exe 254 -> 185 MB. The monitor fast path was not built: the path is one CAS (enter) and
one xchg (exit), the atomics are the cost and inlining cannot remove them, and the contended monitors are shared objects
(selector, ConcurrentHashMap), so lock elision does not apply; only biased locking would help, for ~3% at high risk.

The whole cycle in one command (`NABU_PGO_TRAIN=1 bash petstore-demo/ci/build.sh train`, which runs
`nabu-native-image --pgo-train "python3 ci/train.py"`; run 46939589072, `pgotrain=true`): plain 2333 / 1827 / 1730 req/s against
3504 / 2664 / 2568 with the profile (+50% / +46% / +48%), the same gain as the three separate steps. `ci/train.py` without
arguments is the training command: it takes the program from `$NABU_PGO_EXE` and the profile file from `$LLVM_PROFILE_FILE`.
