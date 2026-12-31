# Cache between native builds: design

Status: **not to be built in this form** (step 1 below, 2026-12-31). Part of #432.

## Goal

A second build of a program after a small change takes much less time than the first. The first build does not change.

## What was measured

The petstore on Windows (2026-12-31), one controller class changed, object files compared byte for byte:

| build | change | identical object files |
|---|---|---|
| `--opt NONE` (chunked) | a string, same length | 7 of 10 |
| `--opt NONE` | the same string, longer | 7 of 10 |
| `-Dnabu.llvm.chunkOptimized=true` | the string, longer | 11 of 14 |

In the optimized build the three chunks that changed took about 350 s of processor time, out of about 1570 s for all
fourteen. The full build took 290 to 293 s, of which closure, lowering and IR optimizer about 30 s.

Those three are the chunk with the class and the last two, among them the module with what is left at the end (data,
type tables and the rest), which in the `--opt NONE` build is 230 MB of the 446 MB of object files and changed every
time.

**Not measured:** a change that adds a method, a class or a dependency. That can move the boundaries between chunks and
renumber types, and then far fewer chunks stay the same. An estimate of 100 s saved on the optimized build is only an
estimate until the first step below has run.

## Step 1: real changes

The petstore, recompiled from a copy of its sources with Maven and Spring AOT, built with
`-Dnabu.llvm.chunkOptimized=true`; 14 object files, each build about 290 s:

| change | identical object files |
|---|---|
| none (recompiled, the control) | 13 of 14 |
| a new method with an endpoint in a controller | 5 of 14 |
| a new controller class | 0 of 14 |
| a patch version of a library (jackson-databind) | 0 of 14 |

With the chunks as they are, a cache would save little or nothing after these changes. Why a new class or library
changes every chunk has not been looked into; moved boundaries and renumbered types are the likely causes, and both
would have to be solved (step 2) before a cache is worth having. One change of each kind was tried.

## Design

- **What is cached:** the object file of a chunk. Closure, lowering, the IR optimizer and the making of LLVM IR still
  run; they need the whole program.
- **Key:** SHA-256 of the chunk's bitcode after the small functions are imported into it, plus the compiler version,
  the LLVM version, the target, the optimization level and the options that change code generation. Hashing the chunk
  before the import would make every chunk depend on every small function of the program.
- **Stable chunks:** chunks are cut by a running instruction count now, so one longer method moves every boundary after
  it. Cut them at package or class boundaries instead, chosen from the names, not the sizes.
- **The rest module:** split the data and tables by package too, or it is made again in every build.
- **Where:** a directory given with `--cache <dir>`; off by default. No directory, no cache.
- **Trust:** a cached object goes into the executable unchecked by the compiler. The cache belongs to one user; the
  release build and the reproducibility checks do not use it.

## Limits

It needs `chunkOptimized`, which makes the executable about 17% larger and uses up to 16 GB. The default optimized build
splits the whole module into partitions, and any change changes all of them.

## Steps

1. Count, without caching anything, the chunks that stay the same after real changes: a method added, a class added, a
   dependency updated. Stop here if few do.
2. Stable chunk boundaries and a split of the rest module; repeat step 1.
3. The cache itself, with a test that a build from the cache gives the same bytes as a build without.
