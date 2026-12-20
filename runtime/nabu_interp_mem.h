/*
 * The memory of the interpreter when a collector runs (-DNABU_GC_BOEHM). Include after all other headers, in the .c files
 * of the interpreter only.
 *
 * Objects and arrays of the program come from interp_object_alloc and interp_array_alloc: collected memory. Everything
 * else of the interpreter (frames, statics, tables, threads) may refer to them, and the collector does not look into
 * the memory of malloc: so malloc and its family give memory that is scanned and not collected. A table that must not
 * keep its objects alive uses interp_unscanned_calloc.
 */
#ifndef NABU_INTERP_MEM_H
#define NABU_INTERP_MEM_H

#include <stdlib.h>
#include <string.h>
#include "nabu_gc.h"

static inline void *interp_unscanned_calloc(size_t n, size_t size) { return calloc(n, size); }
static inline void interp_unscanned_free(void *p) { free(p); }

#ifdef NABU_GC_BOEHM
#include <gc.h>

static inline void *interp_object_alloc(size_t n) { return nabu_gc_alloc(n); }
/* the number of collections so far */
static inline unsigned long interp_gc_count(void) { return (unsigned long)GC_get_gc_no(); }
/* refs: the elements are references; else the collector has nothing to find in them */
static inline void *interp_array_alloc(size_t n, int refs) {
    if (refs) return nabu_gc_alloc(n);
    void *p = nabu_gc_alloc_atomic(n);
    if (p != NULL) memset(p, 0, n);
    return p;
}
static inline void *interp_malloc(size_t n) { return nabu_gc_alloc_pinned(n); }
static inline void *interp_calloc(size_t n, size_t size) { return size != 0 && n > (size_t)-1 / size ? NULL : nabu_gc_alloc_pinned(n * size); }
/* memory of the C library (getline, realpath and the like) goes back to the C library */
static inline void interp_free(void *p) { if (p == NULL) return; if (GC_base(p) != NULL) GC_free(p); else free(p); }
static inline void *interp_realloc(void *p, size_t n) {
    if (p == NULL) return nabu_gc_alloc_pinned(n);
    return GC_base(p) != NULL ? GC_realloc(p, n) : realloc(p, n);
}
static inline char *interp_strndup(const char *s, size_t max) {
    size_t n = 0;
    while (n < max && s[n] != 0) n++;
    char *c = (char *)nabu_gc_alloc_pinned(n + 1);
    if (c != NULL) memcpy(c, s, n);
    return c;
}
#undef strdup
#undef strndup
#define malloc(n) interp_malloc(n)
#define calloc(n, size) interp_calloc((n), (size))
#define realloc(p, n) interp_realloc((p), (n))
#define free(p) interp_free(p)
#define strdup(s) interp_strndup((s), (size_t)-1)
#define strndup(s, n) interp_strndup((s), (n))
#else
static inline void *interp_object_alloc(size_t n) { return calloc(1, n); }
static inline void *interp_array_alloc(size_t n, int refs) { (void)refs; return calloc(1, n); }
static inline unsigned long interp_gc_count(void) { return 0; }
#endif
#endif
