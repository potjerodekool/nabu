/*
 * The Boehm-Demers-Weiser collector (bdwgc 8.2.12), built into the runtime as one object file, instead of the libgc of the
 * machine (-Dnabu.gc.vendored=true; gc_boehm.c is the same file for both). The sources are in runtime/bdwgc/, unchanged
 * (see runtime/bdwgc/NOTICE.txt); extra/gc.c includes them all.
 *
 * Why: the collector that is built in has to be one that can be patched (the roots of all threads for a moving nursery, see
 * docs/gc-generational-design.md), and one version of it on every machine. The settings are those of the CMake build of bdwgc
 * plus the ones of the apt/brew/mingw packages: threads, parallel marking, thread-local allocation, interior pointers, unmapping of free blocks,
 * Java style finalization, no use of libatomic_ops (the compiler's own __atomic builtins).
 */
#if defined(NABU_VENDORED_GC)

#define GC_THREADS 1
#define GC_BUILTIN_ATOMIC 1
#define PARALLEL_MARK 1
#define THREAD_LOCAL_ALLOC 1
#define ALL_INTERIOR_POINTERS 1
#define JAVA_FINALIZATION 1
#define GC_ATOMIC_UNCOLLECTABLE 1
#define ENABLE_DISCLAIM 1
#define USE_MMAP 1
#define USE_MUNMAP 1
#define NO_EXECUTE_PERMISSION 1
/* the thread redirections (pthread_create -> GC_pthread_create) are for the code that includes gc.h, not for the collector */
#define GC_NO_THREAD_REDIRECTS 1

#include "bdwgc/extra/gc.c"

#endif
