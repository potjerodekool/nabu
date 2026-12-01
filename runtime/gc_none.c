/*
 * No collector: memory is taken from the C heap and not collected (the programs that run briefly, tests, and a baseline
 * for the others). Compiled with -DNABU_GC_NONE. The compiled code calls nabu_none_alloc and nabu_none_alloc_atomic.
 *
 * Every block is its own malloc block, so nabu_gc_free and nabu_gc_discard can give memory back: the runtime does that for
 * what it knows to be finished (a wrapper of an exception that was handled).
 */
#ifndef NABU_GC_NONE
#error "gc_none.c needs -DNABU_GC_NONE"
#endif

#ifdef _WIN32
#include <windows.h>
#else
#include <pthread.h>
#endif
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "nabu_gc.h"

static void *nabu_none_check(void *p) {
    if (p == NULL) {
        fprintf(stderr, "nabu: out of memory (no garbage collector: nothing is ever freed)\n");
        abort();
    }
    return p;
}

/* What the compiled code calls: zeroed memory, and memory that the code clears itself. */
static volatile size_t nabu_gc_alloc_bytes = 0;
static void nabu_gc_alloc_stats_report(void) {
    if (getenv("NABU_GC_ALLOC_STATS") != NULL) {
        fprintf(stderr, "[nabu/gc] total allocated bytes: %zu\n", nabu_gc_alloc_bytes);
    }
}
__attribute__((constructor)) static void nabu_gc_alloc_stats_init(void) {
    atexit(nabu_gc_alloc_stats_report);
}

/*
 * EXPERIMENT, not a collector: NABU_RING_MB=<n> and NABU_RING_AFTER_MB=<m> make every small allocation after the first m MB
 * come from a ring of n MB that wraps around, so what lives longer than one lap is overwritten (unsafe: it only measures
 * what a perfect nursery could win, with no collector, no page faults and memory that stays in the cache).
 */
static char *nabu_ring = NULL;
static size_t nabu_ring_size = 0;
static size_t nabu_ring_after = 0;
static size_t nabu_ring_off = 0;

static void *nabu_ring_take(size_t n, int zero) {
    n = (n + 15) & ~(size_t) 15;
    size_t off = __atomic_fetch_add(&nabu_ring_off, n, __ATOMIC_RELAXED) % nabu_ring_size;
    if (off + n > nabu_ring_size) off = 0;
    char *p = nabu_ring + off;
    if (zero) memset(p, 0, n);
    return p;
}

/* NABU_RING_TRIGGER=<file>: the ring starts when that file exists (looked at every 4096th allocation). */
static const char *nabu_ring_trigger = NULL;
static volatile int nabu_ring_on = 0;
static size_t nabu_ring_count = 0;

static int nabu_ring_active(size_t n) {
    if (nabu_ring == NULL || n > nabu_ring_size / 64) return 0;
    if (!nabu_ring_on) {
        if (nabu_ring_trigger != NULL) {
            if ((++nabu_ring_count & 4095) != 0) return 0;
            FILE *f = fopen(nabu_ring_trigger, "rb");
            if (f == NULL) return 0;
            fclose(f);
            nabu_ring_on = 1;
        } else if (nabu_gc_alloc_bytes >= nabu_ring_after) {
            nabu_ring_on = 1;
        } else {
            return 0;
        }
    }
    return 1;
}

#define NABU_RING_ACTIVE(n) nabu_ring_active(n)

void *nabu_none_alloc(size_t n) {
    nabu_gc_alloc_bytes += n;
    if (NABU_RING_ACTIVE(n)) return nabu_ring_take(n, 1);
    return nabu_none_check(calloc(1, n));
}
void *nabu_none_alloc_atomic(size_t n) {
    nabu_gc_alloc_bytes += n;
    if (NABU_RING_ACTIVE(n)) return nabu_ring_take(n, 0);
    return nabu_none_check(malloc(n));
}

void *nabu_gc_alloc(size_t n) { return nabu_none_alloc(n); }
void *nabu_gc_alloc_atomic(size_t n) { return nabu_none_alloc_atomic(n); }
void *nabu_gc_alloc_pinned(size_t n) { return nabu_none_alloc(n); }
static int nabu_in_ring(void *p) {
    return nabu_ring != NULL && (char *) p >= nabu_ring && (char *) p < nabu_ring + nabu_ring_size;
}
void *nabu_gc_realloc(void *p, size_t n) {
    if (nabu_in_ring(p)) {
        void *q = nabu_none_check(malloc(n));
        size_t room = (size_t) (nabu_ring + nabu_ring_size - (char *) p);
        memcpy(q, p, n < room ? n : room);
        return q;
    }
    return nabu_none_check(realloc(p, n));
}
void nabu_gc_free(void *p) { if (!nabu_in_ring(p)) free(p); }
void nabu_gc_discard(void *p) { if (!nabu_in_ring(p)) free(p); }

void nabu_gc_init(void) {
    const char *mb = getenv("NABU_RING_MB");
    if (mb != NULL && atoi(mb) > 0) {
        nabu_ring_size = (size_t) atoi(mb) << 20;
        const char *after = getenv("NABU_RING_AFTER_MB");
        nabu_ring_after = after != NULL ? (size_t) atoi(after) << 20 : 0;
        nabu_ring_trigger = getenv("NABU_RING_TRIGGER");
        nabu_ring = (char *) calloc(1, nabu_ring_size);
        if (nabu_ring == NULL) nabu_ring_size = 0;
        else memset(nabu_ring, 1, nabu_ring_size); /* commit the pages now: no page faults when it is used */
    }
}
void nabu_gc_collect(void) { }
void nabu_gc_set_finalizer(void *obj, void (*fn)(void *obj, void *data)) { (void) obj; (void) fn; }
/* Nothing is ever collected: a weak pointer is a plain one. */
int nabu_gc_weak_set(void **slot, void *obj) { (void) slot; (void) obj; return 0; }
void *nabu_gc_weak_get(void **slot) { return *slot; }
void nabu_gc_weak_clear(void **slot) { *slot = NULL; }
void nabu_gc_ref_track(void *ref, void **slot, int soft, int queued) { (void) ref; (void) slot; (void) soft; (void) queued; }
void *nabu_gc_weak_next_cleared(void) { return NULL; }
void nabu_gc_pause(void) { }
void nabu_gc_resume(void) { }

void nabu_gc_threads_enabled(void) { }

#ifdef _WIN32
typedef struct { void *(*start)(void *); void *arg; } nabu_none_thread;

static DWORD WINAPI nabu_none_thread_main(LPVOID parameter) {
    nabu_none_thread t = *(nabu_none_thread *) parameter;
    free(parameter);
    t.start(t.arg);
    return 0;
}

/* CreateThread with a reservation: a big stack costs nothing until it is used (pthread_create commits all of it). */
int nabu_gc_thread_create(void *(*start)(void *), void *arg, size_t stack_size) {
    nabu_none_thread *t = (nabu_none_thread *) malloc(sizeof *t);
    if (t == NULL) return -1;
    t->start = start;
    t->arg = arg;
    HANDLE created = CreateThread(NULL, stack_size, nabu_none_thread_main, t, STACK_SIZE_PARAM_IS_A_RESERVATION, NULL);
    if (created == NULL) { free(t); return -1; }
    CloseHandle(created);
    return 0;
}
#else
int nabu_gc_thread_create(void *(*start)(void *), void *arg, size_t stack_size) {
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, stack_size);
    pthread_t handle;
    const int rc = pthread_create(&handle, &attr, start, arg);
    pthread_attr_destroy(&attr);
    return rc;
}
#endif
