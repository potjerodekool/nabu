#ifndef _GNU_SOURCE
#define _GNU_SOURCE   /* pthread_getattr_np */
#endif
#ifdef __APPLE__
/* as in nabu_runtime.c: ucontext_t of macOS has room for the machine context only with _XOPEN_SOURCE (continuations of virtual threads) */
#define _XOPEN_SOURCE 600
#define _DARWIN_C_SOURCE
#endif
#include "nabu_interpreter.h"
#include "nabu_runtime.h"
#include "nabu_gc.h"
#include <time.h>

#include <stdio.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>
#include <pthread.h>
#if defined(_WIN32) && defined(_M_X64) || defined(_WIN64)
/* mingw's setjmp records the frame so that longjmp unwinds the frames in between through the SEH tables; the interpreter's exceptions
 * jump out of deeply nested native and interpreter frames and that unwind crashed (RtlpUnwindPrologue) depending on how the compiler laid
 * out invoke_plain. A null frame makes longjmp a plain register restore. */
#undef setjmp
#define setjmp(buf) _setjmp((buf), NULL)
#endif
#ifdef _WIN32
#include <io.h>
#else
#include <unistd.h>
#endif
#ifdef _WIN32
#include <windows.h>
#undef near
#undef far
#define NABU_DLOPEN(p) ((void *)LoadLibraryA(p))
#define NABU_DLSYM(h, n) ((void *)GetProcAddress((HMODULE)(h), (n)))
#else
#include <dlfcn.h>
#include <pthread.h>
#include <sys/resource.h>
#define NABU_DLOPEN(p) dlopen((p), RTLD_NOW | RTLD_LOCAL)
#define NABU_DLSYM(h, n) dlsym((h), (n))
#endif
#include <math.h>
#include "nabu_interp_mem.h"

/* The class of an object of the interpreter. A value that cannot be a heap pointer (an identity boxed int, a tagged box) has none:
 * nabu_compiled_type_name reads the first word of whatever it gets. */
static inline const char *interp_type_name(const void *p) {
    if ((uintptr_t)p == 0x570D007 || (uintptr_t)p == 0x570D008) return "java/io/PrintStream";   /* System.out, System.err */
    /* the heap of a 64-bit process lies above 4 GB (also on Windows, outside a debugger) and below NABU_PTR_LIMIT; an identity boxed int of a million or more is below */
    if ((uintptr_t)p < 0x100000000ull || (uintptr_t)p >= NABU_PTR_LIMIT) return NULL;
    return nabu_compiled_type_name(p);
}

/* System.out and System.err: the sentinels of the process streams until System.setOut/setErr replaces them. */
static void *interp_system_out = (void *)0x570D007, *interp_system_err = (void *)0x570D008;
/* System.in: a BufferedInputStream over a FileInputStream of descriptor 0, made when the program first asks for it (System.initPhase1 does not run here). */
static void *interp_system_in = NULL;
void nabu_interp_set_system_in(void *stream) { __atomic_store_n(&interp_system_in, stream, __ATOMIC_RELEASE); }
static void *interp_get_system_in(void) {
    void *in = __atomic_load_n(&interp_system_in, __ATOMIC_ACQUIRE);
    if (in != NULL) return in;
    nabu_world_lock();
    in = interp_system_in;
    if (in == NULL) {
        nabu_classfile_load_class("java/io/FileInputStream");
        nabu_classfile_load_class("java/io/BufferedInputStream");
        void *fd = nabu_interp_get_static("java/io/FileDescriptor", "in");
        void *fis = nabu_interp_new_object("java/io/FileInputStream");
        void *a1[2] = { fis, fd };
        nabu_interp_invoke_by_name("java/io/FileInputStream", "<init>", "(Ljava/io/FileDescriptor;)V", a1, 2);
        void *bis = nabu_interp_new_object("java/io/BufferedInputStream");
        void *a2[2] = { bis, fis };
        nabu_interp_invoke_by_name("java/io/BufferedInputStream", "<init>", "(Ljava/io/InputStream;)V", a2, 2);
        if (bis != NULL) { in = bis; __atomic_store_n(&interp_system_in, in, __ATOMIC_RELEASE); }
    }
    nabu_world_unlock();
    return in;
}
void nabu_interp_set_system_stream(int err, void *stream) { *(err ? &interp_system_err : &interp_system_out) = stream; }

/* Exception state. */
/* Per thread: a thread runs its own invocations, and only blocking natives hand the global lock over. */
NABU_TLS_VAR(jmp_buf, interp_jmp_buf, {0})
#define interp_jmp_buf NABU_TLS(interp_jmp_buf)
NABU_TLS_VAR(int, interp_jmp_active, 0)
#define interp_jmp_active NABU_TLS(interp_jmp_active)
/* With the lock between the threads (the default) one variable is enough: compiled code stores into its address, a thread hands the lock
 * over only at a blocking native, and an exception is taken (caught, or reported at the end of a thread) before any such point.
 * Without the lock (NABU_INTERP_PARALLEL=1, where the JIT is off) every thread has its own. */
const char *nabu_trace_member(void *obj);
static void *interp_pending_global = NULL;
NABU_TLS_VAR(void *, interp_pending_tls, NULL)
#define interp_pending_exception (*(nabu_parallel ? &NABU_TLS(interp_pending_tls) : &interp_pending_global))

/* The tables of the interpreter (methods, classes, fields, statics, strings, the itable, the caches) are guarded, without the lock between the
 * threads (NABU_INTERP_PARALLEL=1), by one re-entrant mutex: the world lock. A function that reads or writes a table takes it for the time of
 * the access; records that the tables point to never move and are never freed, so a pointer that a function returns stays valid. Never held
 * while a thread waits or runs Java code. With the lock between the threads these are nothing. */
static pthread_mutex_t world_mu = PTHREAD_MUTEX_INITIALIZER;
NABU_TLS_VAR(int, world_depth, 0)
#define world_depth NABU_TLS(world_depth)
/* on from the start of the process (not from the first thread): a lock and an unlock must see the same switch */
static int world_on = 0;
static pthread_rwlock_t closure_rw = PTHREAD_RWLOCK_INITIALIZER;   /* readers (every call of a functional object) do not block each other */
/* Threads run in parallel by default; NABU_GIL=1 (or NABU_INTERP_PARALLEL=0) brings back the lock between the threads. */
static int interp_parallel_wanted(void) {
    const char *g = getenv("NABU_GIL"); if (g != NULL && g[0] == '1') return 0;
    const char *e = getenv("NABU_INTERP_PARALLEL"); if (e != NULL && e[0] == '0') return 0;
    return 1;
}
__attribute__((constructor)) static void world_init(void) { world_on = interp_parallel_wanted(); }
void nabu_world_lock(void) { if (world_on && world_depth++ == 0) pthread_mutex_lock(&world_mu); }
void nabu_world_unlock(void) { if (world_on && --world_depth == 0) pthread_mutex_unlock(&world_mu); }
/* Lazy fields and counters that only ever hold a value that every thread would compute (or a count that may lose a step): relaxed atomics,
 * so that two threads that fill one at the same time are no data race. */
#define RLX_GET(x) __atomic_load_n(&(x), __ATOMIC_RELAXED)
#define RLX_SET(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELAXED)
/* A field or static slot of Java code: acquire on a read and release on a write, so that a field that a program declares volatile (and the
 * Unsafe and VarHandle accesses that race with plain ones) is ordered on the machines that need it (arm64). Cheap on x86. */
#define SLOT_GET(x) __atomic_load_n(&(x), __ATOMIC_ACQUIRE)
#define SLOT_SET(x, v) __atomic_store_n(&(x), (v), __ATOMIC_RELEASE)
/* A thread that blocks (a wait, a callback into Java, a blocking native) gives its hold on the world lock up for the time and takes it back. */
static inline int world_suspend(void) { if (!world_on || world_depth == 0) return 0; int d = world_depth; world_depth = 0; pthread_mutex_unlock(&world_mu); return d; }
static inline void world_resume(int d) { if (d) { pthread_mutex_lock(&world_mu); world_depth = d; } }
NABU_TLS_VAR(int, world_saved, 0)
#define world_saved NABU_TLS(world_saved)
static void world_gil_release(void) { world_saved = world_suspend(); }
static void world_gil_acquire(void) { world_resume(world_saved); world_saved = 0; }
/* Floats and doubles in a slot (the 32 or 64 bits), and the conversions of the JVM (a NaN gives 0, the range saturates). */
static inline void *F2S(float v) { int b; memcpy(&b, &v, sizeof b); return (void *)(intptr_t)b; }
static inline void *D2S(double v) { int64_t b; memcpy(&b, &v, sizeof b); return (void *)(intptr_t)b; }
static inline float S2F(void *s) { int b = (int)(intptr_t)s; float v; memcpy(&v, &b, sizeof v); return v; }
static inline double S2D(void *s) { int64_t b = (int64_t)(intptr_t)s; double v; memcpy(&v, &b, sizeof v); return v; }
static inline int J_D2I(double v) { return v != v ? 0 : v >= 2147483647.0 ? 2147483647 : v <= -2147483648.0 ? (-2147483647 - 1) : (int)v; }
static inline int64_t J_D2L(double v) { return v != v ? 0 : v >= 9223372036854775807.0 ? 9223372036854775807L : v <= -9223372036854775808.0 ? (-9223372036854775807L - 1) : (int64_t)v; }

static void jit_host_throw_arith_i(void);
static void *interp_new_object(const char *cname);
void nabu_interp_throw_msg(const char *class_name, const char *super_class_name, const char *msg);
int interp_instanceof(void *obj, const char *cname);
static int exception_is(void *exc, const char *tname);
/* NABU_TRACE_EXC=1 names the method and the index of an array exception */
static void interp_array_dbg(void *arr, int idx, nabu_interp_method_t *m, int pc) {
    if (getenv("NABU_TRACE_EXC")) fprintf(stderr, "array exception: %s.%s%s pc=%d index=%d length=%d\n", m->class_name, m->name, m->desc, pc, idx, arr ? *(int *)arr : -1);
}
/* A pending exception of the given class with a message (NULL for none), made like any exception of interpreted code. */
static void interp_pending_exc(const char *cls, const char *msg) { nabu_interp_throw_msg(cls, "java/lang/RuntimeException", msg); }
static char *interp_npe_text(void);
static void interp_throw_array_at(int is_null, int idx, int len) {
    char msg[96]; snprintf(msg, sizeof msg, "Index %d out of bounds for length %d", idx, len);
    if (is_null) { char *t = interp_npe_text(); interp_pending_exc("java/lang/NullPointerException", t); free(t); }
    else interp_pending_exc("java/lang/ArrayIndexOutOfBoundsException", msg);
}
static void interp_throw_array(int is_null) { interp_throw_array_at(is_null, 0, 0); }
static void interp_throw_oom(void) { nabu_interp_throw_msg("java/lang/OutOfMemoryError", "java/lang/VirtualMachineError", "Java heap space"); }
/* null and bounds check of an array access: the exception is pending and the instruction is left. A null array stays lenient
 * in JDK classes (reads give 0, stores are dropped): they run without their <clinit> and rely on it. */
#define INTERP_ARRAY_CHECK(arr, idx) if (((arr) == NULL && strict_nulls(m)) || ((arr) != NULL && (unsigned)(idx) >= (unsigned)*(int *)(arr))) { interp_array_dbg((arr), (int)(idx), m, f->pc); interp_throw_array_at((arr) == NULL, (int)(idx), (arr) != NULL ? *(int *)(arr) : 0); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }

/* ---- Known strings set (for safe string concat) ---- */
#define NABU_MAX_STRINGS 65536
static void *nabu_known_strings[NABU_MAX_STRINGS];
static int nabu_known_string_count = 0;

static void nabu_register_string(void *p) {
    if (p && nabu_known_string_count < NABU_MAX_STRINGS) {
        nabu_known_strings[nabu_known_string_count++] = p;
    }
}

static int nabu_is_known_string(void *p) {
    for (int i = 0; i < nabu_known_string_count; i++) {
        if (nabu_known_strings[i] == p) return 1;
    }
    return 0;
}

/* ---- Formal itable cache for interface dispatch ---- */
typedef struct {
    char *recv_type;
    char *iface;
    char *mname;
    char *mdesc;
    nabu_interp_method_t *method;   /* interpreted method (or NULL) */
    void *native_fn;                /* native fn (or NULL) */
    int is_native;
    int valid;
    nabu_interp_method_t *nm;       /* the method made of the native, once */
} nabu_itable_entry_t;

#define NABU_ITABLE_SIZE 4096
static nabu_itable_entry_t nabu_itable[NABU_ITABLE_SIZE];
static int nabu_itable_count = 0;

#define NABU_ITABLE_SLOTS 16384
static short nabu_itable_slot[NABU_ITABLE_SLOTS];   /* index + 1 into nabu_itable, 0 free */
static size_t itable_hash(const char *a, const char *b, const char *c, const char *d) {
    size_t h = 1469598103934665603ull;
    const char *ss[4] = { a, b, c, d };
    for (int k = 0; k < 4; k++) { for (const char *p = ss[k]; p && *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull; h = (h ^ 0x1f) * 1099511628211ull; }
    return h;
}
WORLD_FN_STATIC(nabu_itable_entry_t *, itable_lookup, (const char *recv_type, const char *iface, const char *mname, const char *mdesc), (recv_type, iface, mname, mdesc)) {
    if (!recv_type || !iface || !mname || !mdesc) return NULL;
    size_t k = itable_hash(recv_type, iface, mname, mdesc) & (NABU_ITABLE_SLOTS - 1);
    while (nabu_itable_slot[k] != 0) {
        nabu_itable_entry_t *e = &nabu_itable[nabu_itable_slot[k] - 1];
        if (e->valid && e->recv_type && e->iface && e->mname && e->mdesc && strcmp(e->recv_type, recv_type) == 0 && strcmp(e->iface, iface) == 0
                && strcmp(e->mname, mname) == 0 && strcmp(e->mdesc, mdesc) == 0) return e;
        k = (k + 1) & (NABU_ITABLE_SLOTS - 1);
    }
    return NULL;
}

WORLD_FN_VOID(itable_insert, (const char *recv_type, const char *iface, const char *mname, const char *mdesc, nabu_interp_method_t *method, void *native_fn, int is_native), (recv_type, iface, mname, mdesc, method, native_fn, is_native)) {
    if (nabu_itable_count >= NABU_ITABLE_SIZE) return;
    nabu_itable_entry_t *e = &nabu_itable[nabu_itable_count++];
    e->recv_type = recv_type ? strdup(recv_type) : NULL;
    e->iface = iface ? strdup(iface) : NULL;
    e->mname = mname ? strdup(mname) : NULL;
    e->mdesc = mdesc ? strdup(mdesc) : NULL;
    e->method = method;
    e->native_fn = native_fn;
    e->is_native = is_native;
    e->nm = NULL;
    e->valid = 1;
    if (recv_type && iface && mname && mdesc) {
        size_t k = itable_hash(recv_type, iface, mname, mdesc) & (NABU_ITABLE_SLOTS - 1);
        while (nabu_itable_slot[k] != 0) k = (k + 1) & (NABU_ITABLE_SLOTS - 1);
        nabu_itable_slot[k] = (short)nabu_itable_count;
    }
}

/* ---- Lambda closures ---- */
typedef struct {
    char *impl_class;
    char *impl_name;
    char *impl_desc;
    int captured_count;
    void **captured;
    char *sam_name;
    char *iface;      /* the interface the lambda implements (the return type of its invokedynamic), or NULL */
} nabu_closure_t;

/* The closures are the objects that are no heap object of a class: a set of their addresses (open addressing, grows), so that asking
 * "is this a closure" costs the same for the first and the millionth lambda. The keys are hidden (complemented) pointers in memory
 * that the collector does not scan, and a key is a weak pointer: the collector clears it when its closure is unreachable, so the set
 * does not keep the closures alive. A slot that was used stays marked as used (the probe goes on past it) and is taken again by the
 * next closure that hashes to it. */
static uintptr_t *nabu_closure_tab = NULL;
static unsigned char *nabu_closure_used = NULL;
static size_t nabu_closure_cap = 0, nabu_closure_n = 0;
static inline size_t closure_hash(const void *p) { uintptr_t x = (uintptr_t)p; x ^= x >> 33; x *= 0xff51afd7ed558ccdULL; x ^= x >> 29; return (size_t)x; }
static void closure_insert(uintptr_t *tab, unsigned char *used, size_t cap, void *cl) {
    size_t k = closure_hash(cl) & (cap - 1);
    while (used[k] && tab[k] != 0) k = (k + 1) & (cap - 1);   /* a cleared slot is free again */
    used[k] = 1;
    tab[k] = ~(uintptr_t)cl;
    nabu_gc_weak_set((void **)&tab[k], cl);
}
static void nabu_closure_register_nl(nabu_closure_t *cl);
static void nabu_closure_register(nabu_closure_t *cl) { if (!world_on) { nabu_closure_register_nl(cl); return; } pthread_rwlock_wrlock(&closure_rw); nabu_closure_register_nl(cl); pthread_rwlock_unlock(&closure_rw); }
static void nabu_closure_register_nl(nabu_closure_t *cl) {
    if (nabu_closure_n * 2 >= nabu_closure_cap) {
        /* count the closures that are still there: the table only grows when it is half full of them */
        size_t live = 0;
        for (size_t i = 0; i < nabu_closure_cap; i++) if (nabu_closure_used[i] && nabu_closure_tab[i] != 0) live++;
        nabu_closure_n = live;
    }
    if (nabu_closure_n * 2 >= nabu_closure_cap) {
        size_t nc = nabu_closure_cap ? nabu_closure_cap * 2 : 4096;
        uintptr_t *nt = (uintptr_t *)interp_unscanned_calloc(nc, sizeof(uintptr_t));
        unsigned char *nu = (unsigned char *)interp_unscanned_calloc(nc, 1);
        for (size_t i = 0; i < nabu_closure_cap; i++) {
            uintptr_t v = nabu_closure_tab[i];
            if (!nabu_closure_used[i] || v == 0) continue;
            /* the pointer goes where the collector sees it (the stack) before it is checked that the slot is still set: if a collection
             * cleared the slot in between, the closure is gone and is skipped */
            void *volatile keep = (void *)~v;
            __atomic_thread_fence(__ATOMIC_SEQ_CST);
            if (nabu_closure_tab[i] != v) continue;
            nabu_gc_weak_clear((void **)&nabu_closure_tab[i]);
            closure_insert(nt, nu, nc, keep);
        }
        interp_unscanned_free(nabu_closure_tab); interp_unscanned_free(nabu_closure_used);
        nabu_closure_tab = nt; nabu_closure_used = nu; nabu_closure_cap = nc;
    }
    closure_insert(nabu_closure_tab, nabu_closure_used, nabu_closure_cap, cl);
    nabu_closure_n++;
}
static int nabu_is_closure_nl(void *p);
static int nabu_is_closure(void *p) { if (!world_on) return nabu_is_closure_nl(p); pthread_rwlock_rdlock(&closure_rw); int r = nabu_is_closure_nl(p); pthread_rwlock_unlock(&closure_rw); return r; }
static int nabu_is_closure_nl(void *p) {
    if (p == NULL || nabu_closure_tab == NULL) return 0;
    const uintptr_t key = ~(uintptr_t)p;
    size_t k = closure_hash(p) & (nabu_closure_cap - 1);
    while (nabu_closure_used[k]) { if (nabu_closure_tab[k] == key) return 1; k = (k + 1) & (nabu_closure_cap - 1); }
    return 0;
}

/* The class of a lambda: a synthetic class "<where>$$Lambda" that implements its interface (code asks it for its generic interfaces), or NULL when p is no closure. */
extern void nabu_register_synthetic_class(const char *name, const char *super_name, const char *iface);
const char *nabu_interp_closure_class(void *p) {
    nabu_closure_t *cl = nabu_is_closure(p) ? (nabu_closure_t *)p : NULL;
    if (cl == NULL) return NULL;
    static char names[1][1];
    (void)names;
    if (cl->iface == NULL) return "java/lang/Object";
    char *cn = (char *)malloc(strlen(cl->impl_class ? cl->impl_class : "?") + strlen(cl->iface) + 16);
    sprintf(cn, "%s$$Lambda$%s", cl->impl_class ? cl->impl_class : "?", cl->iface);
    for (char *q = cn + strlen(cl->impl_class ? cl->impl_class : "?"); *q; q++) if (*q == '/') *q = '_';
    nabu_register_synthetic_class(cn, "java/lang/Object", cl->iface);
    const char *r = cn;   /* kept: class names live as long as the program */
    return r;
}
static nabu_closure_t *nabu_as_closure(void *p) {
    if (!nabu_is_closure(p)) return NULL;
    return (nabu_closure_t *)p;
}

/* ---- Method registry ---- */

static nabu_interp_method_t *method_head = NULL;
static nabu_interp_method_t **method_by_id = NULL;
static int method_cap = 0;
static int method_count_val = 0;

#define NABU_INTERP_ID_BASE 0x8000

void nabu_interp_init(void) {
    method_head = NULL;
    method_count_val = 0;
#ifndef _WIN32
    {   /* the main thread runs Java too: its stack may grow further than the usual 8 MB */
        struct rlimit r; const rlim_t want = (rlim_t)64 << 20;
        if (getrlimit(RLIMIT_STACK, &r) == 0 && r.rlim_cur != RLIM_INFINITY && r.rlim_cur < want) {
            r.rlim_cur = r.rlim_max == RLIM_INFINITY || r.rlim_max > want ? want : r.rlim_max;
            setrlimit(RLIMIT_STACK, &r);
        }
    }
#endif
    nabu_jit_init();
}

/* An index of the methods by class, name and descriptor (find_method asked for them by scanning every method that was loaded). A bucket
 * holds the latest registered first, as the list does. A method with a missing name is no part of it: then a scan decides. */
static nabu_interp_method_t **method_index = NULL;
static size_t method_index_cap = 0, method_index_n = 0;
static int method_index_wild = 0;
static size_t method_key_hash(const char *c, const char *n, const char *d) {
    size_t h = 1469598103934665603ull;
    for (const char *p = c; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    h = (h ^ '.') * 1099511628211ull;
    for (const char *p = n; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    h = (h ^ '(') * 1099511628211ull;
    for (const char *p = d; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    return h;
}
static void method_index_put(nabu_interp_method_t *m, nabu_interp_method_t **tab, size_t cap) {
    size_t k = method_key_hash(m->class_name, m->name, m->desc) & (cap - 1);
    while (tab[k] != NULL) k = (k + 1) & (cap - 1);
    tab[k] = m;
}
static void method_index_add(nabu_interp_method_t *m) {
    if (m->class_name == NULL || m->name == NULL || m->desc == NULL) { method_index_wild++; return; }
    if (method_index_n * 2 >= method_index_cap) {
        size_t nc = method_index_cap ? method_index_cap * 2 : 8192; nabu_interp_method_t **nt = (nabu_interp_method_t **)calloc(nc, sizeof *nt);
        /* re-insert oldest first: later duplicates then come after, and lookups scan forward for the latest */
        for (size_t i = 0; i < method_index_cap; i++) if (method_index[i] != NULL) method_index_put(method_index[i], nt, nc);
        free(method_index); method_index = nt; method_index_cap = nc;
    }
    method_index_put(m, method_index, method_index_cap); method_index_n++;
}
/* class name -> the method of it registered last: "is this class loaded" (nabu_classfile_load_class asks for every class a program names,
 * and most answers are no) without a scan over all methods. */
static const char **class_first_key = NULL; static nabu_interp_method_t **class_first_val = NULL; static size_t class_first_cap = 0, class_first_n = 0;
static size_t class_first_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h ^ (h >> 31); }
static void class_first_put(nabu_interp_method_t *m) {
    if (m->class_name == NULL) return;
    if ((class_first_n + 1) * 2 > class_first_cap) {
        size_t nc = class_first_cap ? class_first_cap * 2 : 2048;
        const char **nk = (const char **)calloc(nc, sizeof *nk); nabu_interp_method_t **nv = (nabu_interp_method_t **)calloc(nc, sizeof *nv);
        for (size_t i = 0; i < class_first_cap; i++) if (class_first_key[i] != NULL) {
            size_t j = class_first_hash(class_first_key[i]) & (nc - 1); while (nk[j] != NULL) j = (j + 1) & (nc - 1);
            nk[j] = class_first_key[i]; nv[j] = class_first_val[i];
        }
        free(class_first_key); free(class_first_val); class_first_key = nk; class_first_val = nv; class_first_cap = nc;
    }
    size_t j = class_first_hash(m->class_name) & (class_first_cap - 1);
    while (class_first_key[j] != NULL && strcmp(class_first_key[j], m->class_name) != 0) j = (j + 1) & (class_first_cap - 1);
    if (class_first_key[j] == NULL) { class_first_key[j] = m->class_name; class_first_n++; }
    class_first_val[j] = m;
}
static nabu_interp_method_t *class_first_get(const char *cls) {
    if (class_first_cap == 0) return NULL;
    for (size_t j = class_first_hash(cls) & (class_first_cap - 1); class_first_key[j] != NULL; j = (j + 1) & (class_first_cap - 1))
        if (strcmp(class_first_key[j], cls) == 0) return class_first_val[j];
    return NULL;
}

static void class_methods_add(nabu_interp_method_t *m);
WORLD_FN(int, nabu_interp_register_method, (nabu_interp_method_t *m), (m)) {
    if (m == NULL) return -1;
    m->next = method_head;
    method_head = m;
    method_index_add(m);
    class_first_put(m);
    class_methods_add(m);
    if (method_count_val >= method_cap) {
        int newcap = method_cap == 0 ? 16 : method_cap * 2;
        /* a new array, the old one stays (a reader that has it goes on reading it): method_by_id is read without the world lock */
        nabu_interp_method_t **arr = (nabu_interp_method_t **)malloc(sizeof(nabu_interp_method_t *) * newcap);
        if (arr == NULL) return -1;
        if (method_count_val > 0) memcpy(arr, method_by_id, sizeof(nabu_interp_method_t *) * (size_t)method_count_val);
        __atomic_store_n(&method_by_id, arr, __ATOMIC_RELEASE);
        method_cap = newcap;
    }
    m->id = NABU_INTERP_ID_BASE + method_count_val;
    method_by_id[method_count_val] = m;
    __atomic_store_n(&method_count_val, method_count_val + 1, __ATOMIC_RELEASE);
    return m->id;
}

nabu_interp_method_t *nabu_interp_method_by_id(int id) {   /* without the world lock: asked for at every call */
    if (id < NABU_INTERP_ID_BASE) return NULL;
    int idx = id - NABU_INTERP_ID_BASE;
    int n = __atomic_load_n(&method_count_val, __ATOMIC_ACQUIRE);
    if (idx < 0 || idx >= n) return NULL;
    return __atomic_load_n(&method_by_id, __ATOMIC_ACQUIRE)[idx];
}

int nabu_interp_method_count(void) { return method_count_val; }

WORLD_FN(nabu_interp_method_t *, nabu_interp_find_method, (const char *class_name, const char *name, const char *desc), (class_name, name, desc)) {
    if (class_name != NULL && name != NULL && desc != NULL && method_index_wild == 0) {
        /* the latest registered of those with this key (the list is newest first) */
        nabu_interp_method_t *best = NULL;
        size_t k = method_key_hash(class_name, name, desc) & (method_index_cap ? method_index_cap - 1 : 0);
        if (method_index_cap == 0) return NULL;
        while (method_index[k] != NULL) {
            nabu_interp_method_t *c = method_index[k];
            if (strcmp(c->name, name) == 0 && strcmp(c->class_name, class_name) == 0 && strcmp(c->desc, desc) == 0 && (best == NULL || c->id > best->id)) best = c;
            k = (k + 1) & (method_index_cap - 1);
        }
        return best;
    }
    if (class_name != NULL && name == NULL && desc == NULL) return class_first_get(class_name);   /* is the class loaded */
    for (nabu_interp_method_t *m = method_head; m != NULL; m = m->next) {
        if (class_name != NULL && m->class_name != NULL &&
            strcmp(m->class_name, class_name) != 0) continue;
        if (name != NULL && m->name != NULL && strcmp(m->name, name) != 0) continue;
        if (desc != NULL && m->desc != NULL && strcmp(m->desc, desc) != 0) continue;
        return m;
    }
    return NULL;
}

/* the methods of each class, in registration order (a scan over every method for each class that is loaded or reflected was most of the start) */
typedef struct { const char *key; nabu_interp_method_t **arr; int n, cap; } class_methods_t;
static class_methods_t *cm_tab = NULL; static size_t cm_cap = 0, cm_n = 0;
static void class_methods_add(nabu_interp_method_t *m) {
    if (m->class_name == NULL) return;
    if ((cm_n + 1) * 2 > cm_cap) {
        size_t nc = cm_cap ? cm_cap * 2 : 2048; class_methods_t *nt = (class_methods_t *)calloc(nc, sizeof *nt);
        for (size_t i = 0; i < cm_cap; i++) if (cm_tab[i].key != NULL) {
            size_t j = class_first_hash(cm_tab[i].key) & (nc - 1); while (nt[j].key != NULL) j = (j + 1) & (nc - 1); nt[j] = cm_tab[i];
        }
        free(cm_tab); cm_tab = nt; cm_cap = nc;
    }
    size_t j = class_first_hash(m->class_name) & (cm_cap - 1);
    while (cm_tab[j].key != NULL && strcmp(cm_tab[j].key, m->class_name) != 0) j = (j + 1) & (cm_cap - 1);
    class_methods_t *c = &cm_tab[j];
    if (c->key == NULL) { c->key = m->class_name; cm_n++; }
    if (c->n == c->cap) { c->cap = c->cap ? c->cap * 2 : 8; c->arr = (nabu_interp_method_t **)realloc(c->arr, sizeof(void *) * c->cap); }
    c->arr[c->n++] = m;
}
WORLD_FN(int, nabu_interp_methods_for_class, (const char *class_name, nabu_interp_method_t **out, int max), (class_name, out, max)) {
    if (class_name == NULL) return 0;
    if (cm_cap == 0) return 0;
    for (size_t j = class_first_hash(class_name) & (cm_cap - 1); cm_tab[j].key != NULL; j = (j + 1) & (cm_cap - 1)) {
        if (strcmp(cm_tab[j].key, class_name) != 0) continue;
        class_methods_t *c = &cm_tab[j]; int cnt = 0;
        for (int i = c->n - 1; i >= 0 && cnt < max; i--) {   /* newest first, as the list was */
            if (out) out[cnt] = c->arr[i];
            cnt++;
        }
        return cnt;
    }
    return 0;
}

/* ---- Frame helpers ---- */

static nabu_interp_frame_t *frame_new(nabu_interp_method_t *m) {
    nabu_interp_frame_t *f = (nabu_interp_frame_t *)calloc(1, sizeof(nabu_interp_frame_t));
    if (f == NULL) return NULL;
    f->method = m;
    int locals = m->max_locals > 0 ? m->max_locals : 16;
    int stack = m->max_stack > 0 ? m->max_stack : 16;
    f->locals = (void **)calloc(locals, sizeof(void *));
    f->stack = (void **)malloc(sizeof(void *) * stack);
    f->locals_cap = locals;
    f->stack_cap = stack;
    f->stack_top = 0;
    f->pc = 0;
    f->caller = NULL;
    f->result = NULL;
    f->has_result = 0;
    return f;
}

static void frame_free(nabu_interp_frame_t *f) {
    if (f == NULL) return;
    free(f->locals);
    free(f->stack);
    free(f);
}

static void push(nabu_interp_frame_t *f, void *v) {
    if (f->stack_top >= f->stack_cap) {
        int nc = f->stack_cap * 2;
        void **ns = (void **)realloc(f->stack, sizeof(void *) * nc);
        if (ns == NULL) { fprintf(stderr, "interp: stack overflow\n"); abort(); }
        f->stack = ns;
        f->stack_cap = nc;
    }
    f->stack[f->stack_top++] = v;
}

static void *pop(nabu_interp_frame_t *f) {
    if (f->stack_top <= 0) { fprintf(stderr, "interp: stack underflow in %s.%s%s pc=%d\n", f->method && f->method->class_name ? f->method->class_name : "?", f->method && f->method->name ? f->method->name : "?", f->method && f->method->desc ? f->method->desc : "", f->pc); abort(); }
    return f->stack[--f->stack_top];
}

/* ---- Multi-array allocation helper ---- */
static int elem_size_for(char t) {
    switch (t) {
        case 'Z': case 'B': return 1;
        case 'C': case 'S': return 2;
        case 'I': case 'F': return 4;
        case 'J': case 'D': return 8;
        default: return (int)sizeof(void *);
    }
}

/* ---- Array classes ----
 * An array is [int length][int element size | array type id << 8][elements]; the id names its class (nabu_array_type_name, the
 * same table the compiled runtime uses), so getClass(), instanceof and Arrays.deepToString know int[] from String[]. An array without
 * an id (made by a native that does not know its class) answers as Object[]. */
#define ARRAY_ID_CACHE 256
static struct { char *name; int32_t id; } array_id_cache[ARRAY_ID_CACHE];
static int32_t interp_array_id(const char *desc) {
    unsigned h = 2166136261u;
    for (const char *q = desc; *q; q++) h = (h ^ (unsigned char)*q) * 16777619u;
    h &= ARRAY_ID_CACHE - 1;
    if (array_id_cache[h].name != NULL && strcmp(array_id_cache[h].name, desc) == 0) return array_id_cache[h].id;
    int32_t id = nabu_array_type_id(desc);
    char *copy = strdup(desc);
    if (copy != NULL) { array_id_cache[h].id = id; array_id_cache[h].name = copy; }
    return id;
}
#ifdef NABU_GC_NONE
/* The arrays that carry a type id. The header alone does not tell an array from a String: the bytes behind a short string are what was
 * there before, often the header of an array. Without a collector memory is not reused for something else while an array lives, so
 * the set is exact. (With a collector the header decides, as in the compiled runtime.) */
static const void **tagged_tab; static size_t tagged_cap, tagged_n;
static size_t tagged_hash(const void *p) { return (size_t)((((uintptr_t)p >> 4) * 11400714819323198485ull) >> 16); }
static int tagged_has_nl(const void *p) {
    if (tagged_cap == 0) return 0;
    for (size_t k = tagged_hash(p) & (tagged_cap - 1); tagged_tab[k] != NULL; k = (k + 1) & (tagged_cap - 1)) if (tagged_tab[k] == p) return 1;
    return 0;
}
static int tagged_has(const void *p) { nabu_world_lock(); int r = tagged_has_nl(p); nabu_world_unlock(); return r; }
static void tagged_add_nl(const void *p);
static void tagged_add(const void *p) { nabu_world_lock(); tagged_add_nl(p); nabu_world_unlock(); }
static void tagged_add_nl(const void *p) {
    if (tagged_has_nl(p)) return;
    if ((tagged_n + 1) * 2 > tagged_cap) {
        size_t nc = tagged_cap ? tagged_cap * 2 : 65536; const void **nt = (const void **)calloc(nc, sizeof *nt);
        if (nt == NULL) return;
        for (size_t i = 0; i < tagged_cap; i++) if (tagged_tab[i] != NULL) { size_t k = tagged_hash(tagged_tab[i]) & (nc - 1); while (nt[k] != NULL) k = (k + 1) & (nc - 1); nt[k] = tagged_tab[i]; }
        free((void *)tagged_tab); tagged_tab = nt; tagged_cap = nc;
    }
    size_t k = tagged_hash(p) & (tagged_cap - 1);
    while (tagged_tab[k] != NULL) k = (k + 1) & (tagged_cap - 1);
    tagged_tab[k] = p; tagged_n++;
}
#else
static int tagged_has(const void *p) { (void)p; return 1; }
static void tagged_add(const void *p) { (void)p; }
#endif
/* desc is the JVM descriptor of the array class ("[I", "[Ljava/lang/String;", "[[I"). */
void nabu_interp_tag_array(void *arr, const char *desc) {
    if (arr == NULL || desc == NULL || desc[0] != '[') return;
    int32_t id = interp_array_id(desc);
    ((int32_t *)arr)[1] = (((int32_t *)arr)[1] & 0xff) | (int32_t)((uint32_t)id << 8);
    tagged_add(arr);
}
/* The descriptor of the class of an array that carries a type id, else NULL (also for anything that is no array: the checks are the
 * ones the compiled runtime uses to tell an array from a String or an object). */
const char *nabu_interp_array_desc(const void *p) {
    if ((uintptr_t)p < 0x100000000ull || (uintptr_t)p >= NABU_PTR_LIMIT) return NULL;
    const int32_t *w = (const int32_t *)p;
    int32_t es = w[1] & 0xff;
    if (w[0] < 0 || !(es == 1 || es == 2 || es == 4 || es == 8) || !tagged_has(p)) return NULL;
    /* The first word of an object is the address of its class. With a collector the header alone decides, and the high half of that address
     * (w[1]: its low byte 1, 2, 4 or 8, the low half below 2^31) can look like the element size of an array: on Windows, where the address
     * space of a process starts at a random place, about one run in a hundred made every object of the program an array. A known class is no array. */
    if (nabu_compiled_type_name(p) != NULL) return NULL;
#ifdef NABU_GC_BOEHM
    /* An array is a block of the collector that its length fits in. What else has a header that looks like one (a closure, whose first word
     * is a pointer: its low half is a length of some megabytes, its high half has a low byte of 1, 2, 4 or 8 in one run in sixty on Windows,
     * where the address space starts at a random place) is not: "[Ljava.io.ObjectStreamField; cannot be cast to Supplier" about once in
     * a hundred runs. A pointer that is no block of the collector (an array of the C library) has only the header to go by. */
    {
        void *base = GC_base((void *)p);
        if (base != NULL && (base != p || (size_t)8 + (size_t)(uint32_t)w[0] * (size_t)es > GC_size(base))) return NULL;
    }
#endif
    return nabu_array_type_name((int32_t)((uint32_t)w[1] >> 8));
}
/* "[" + the class name as the constant pool gives it ("java/lang/String" or "[I") */
static void interp_ref_array_desc(const char *cname, char *out, size_t cap) {
    if (cname[0] == '[') snprintf(out, cap, "[%s", cname);
    else snprintf(out, cap, "[L%s;", cname);
}

static void *alloc_multi(const char *desc, int *counts, int n) {
    if (desc == NULL || desc[0] != '[' || n <= 0) return NULL;
    int size = counts[0];
    if (size < 0) size = 0;
    const char *comp = desc + 1;
    void *arr;
    if (comp[0] == '[' || comp[0] == 'L') {
        /* reference array (of arrays or objects) */
        arr = interp_array_alloc(8 + (size_t)size * sizeof(void *), 1);
        if (arr != NULL) {
            *(int *)arr = size; ((int *)arr)[1] = (int)sizeof(void *);
            nabu_interp_tag_array(arr, desc);
            if (n > 1) {
                void **elems = (void **)((char *)arr + 8);
                for (int i = 0; i < size; i++) {
                    elems[i] = alloc_multi(comp, counts + 1, n - 1);
                }
            }
        }
    } else {
        int esize = elem_size_for(comp[0]);
        arr = interp_array_alloc(8 + (size_t)size * esize, 0);
        if (arr != NULL) { *(int *)arr = size; ((int *)arr)[1] = esize; nabu_interp_tag_array(arr, desc); }   /* the element size sits next to the length */
    }
    return arr;
}

/* ---- Param count from descriptor ---- */

static int count_params(const char *desc) {
    if (desc == NULL) return 0;
    const char *p = strchr(desc, '(');
    if (p == NULL) return 0;
    p++;
    int n = 0;
    while (*p != ')' && *p != 0) {
        if (*p == 'L') {
            while (*p != ';' && *p != 0) p++;
            if (*p == ';') p++;
            n++;
        } else if (*p == '[') {
            while (*p == '[') p++;
            if (*p == 'L') { while (*p != ';' && *p != 0) p++; if (*p == ';') p++; }
            else p++;
            n++;
        } else {
            p++;
            n++;
        }
    }
    return n;
}

static inline int method_nparams(nabu_interp_method_t *t) {
    int v = RLX_GET(t->nparams_p1);
    if (v == 0) { v = count_params(t->desc) + 1; RLX_SET(t->nparams_p1, v); }
    return v - 1;
}
static int is_void_return(const char *desc);
static inline int method_is_void(nabu_interp_method_t *t) {
    int v = RLX_GET(t->void_ret);
    if (v == 0) { v = is_void_return(t->desc) ? 1 : 2; RLX_SET(t->void_ret, v); }
    return v == 1;
}
static int is_void_return(const char *desc) {
    if (desc == NULL) return 1;
    const char *p = strchr(desc, ')');
    if (p == NULL) return 1;
    p++;
    return *p == 'V';
}

/* ---- Invocation ---- */

#define NABU_JIT_THRESHOLD_DEFAULT 100
static int jit_threshold(void) {
    static int value = 0;
    if (value == 0) {
        const char *e = getenv("NABU_JIT_THRESHOLD");
        value = (e != NULL && atoi(e) > 0) ? atoi(e) : NABU_JIT_THRESHOLD_DEFAULT;
    }
    return value;
}

/* Deoptimize a method: clear compiled_fn and reset state. */
void nabu_interp_deoptimize(nabu_interp_method_t *m) {
    if (m == NULL) return;
    m->compiled_fn = NULL;
    m->jit_attempted = 0;
    m->call_count = 0;
    m->deoptimized = 1;
}

/* Deoptimize all methods (e.g., on class redefinition). */
/* JIT invoke helper: resolve and invoke a method from JIT-compiled code. */
int nabu_jit_invoke_helper(void *method_ptr, int cp_index, int a0, int a1, int a2, int a3, int nargs) {
    nabu_interp_method_t *m = (nabu_interp_method_t *)method_ptr;
    if (m == NULL || m->const_pool == NULL || cp_index <= 0 || cp_index >= m->const_pool->count) {
        return 0;
    }
    nabu_cp_entry *e = &m->const_pool->entries[cp_index];
    char *cname = NULL, *mname = NULL, *mdesc = NULL;
    if (e->tag == 9 || e->tag == 10 || e->tag == 11) {
        int cls_idx = e->ref_class;
        int nat_idx = e->ref_nat;
        cname = (cls_idx > 0) ? nabu_cp_class_name(m->const_pool, cls_idx) : NULL;
        if (nat_idx > 0) {
            mname = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name);
            mdesc = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_desc);
        }
    }
    if (cname == NULL || mname == NULL || mdesc == NULL) {
        return 0;
    }
    /* Find or create target method. */
    nabu_interp_method_t *target = nabu_interp_find_method(cname, mname, mdesc);
    if (target == NULL) {
        void *nf = nabu_find_native(cname, mname, mdesc);
        if (nf != NULL) {
            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
            nm->class_name = strdup(cname);
            nm->name = strdup(mname);
            nm->desc = strdup(mdesc);
            nm->is_native = 1;
            nm->native_fn = nf;
            nm->max_locals = 8; nm->max_stack = 8;
            nabu_interp_register_method(nm);
            target = nm;
        } else {
            /* Try auto-loading. */
            if (nabu_classfile_load_class(cname) == 0) {
                void *nf2 = nabu_find_native(cname, mname, mdesc);
                if (nf2 != NULL) {
                    nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                    nm->class_name = strdup(cname);
                    nm->name = strdup(mname);
                    nm->desc = strdup(mdesc);
                    nm->is_native = 1;
                    nm->native_fn = nf2;
                    nm->max_locals = 8; nm->max_stack = 8;
                    nabu_interp_register_method(nm);
                    target = nm;
                } else {
                    target = nabu_interp_find_method(cname, mname, mdesc);
                }
            }
        }
    }
    if (target == NULL) {
        return 0;
    }
    /* Build args array. */
    int pcnt = count_params(target->desc);
    int is_static = 1; /* invokestatic */
    int total_args = pcnt + (is_static ? 0 : 1);
    int n = total_args > 0 ? total_args : 1;
    void **args = (void **)calloc(n, sizeof(void *));
    /* For invokestatic, args[0..pcnt-1] are the method args. */
    int vals[4] = { a0, a1, a2, a3 };
    for (int i = 0; i < pcnt && i < 4; i++) {
        args[i] = (void *)(intptr_t)vals[i];
    }
    void *result = nabu_interp_invoke(target, args, total_args);
    free(args);
    return (int)(intptr_t)result;
}

/* Throw an exception from a native: the interpreter raises it when the native returns. */
void nabu_interp_throw(const char *cls, const char *super_cls) { nabu_interp_throw_msg(cls, super_cls, NULL); }   /* room for all the fields of Throwable */

/* ---- Stack traces ----
 * The frames of the bytecode methods that run are chained (caller) per thread. When a Throwable is made the chain is copied into a
 * table keyed by the exception (a direct mapped table of the last ones: a newer exception that falls on the same slot replaces
 * the trace of an older one), and Throwable.getStackTrace / printStackTrace read it back. Native methods (shown as Native Method) and JIT code (no line) have frames too. */
static int class_is_a(const char *cls, const char *target, int depth);
static int exception_is(void *exc, const char *tname);
NABU_TLS_VAR(struct nabu_interp_frame *, interp_cur_frame, NULL)
#define interp_cur_frame NABU_TLS(interp_cur_frame)
#include "nabu_npe.h"
static char *interp_npe_text(void) { return npe_message(interp_cur_frame); }
#define TRACE_DEPTH 1024   /* the frames a trace keeps: MaxJavaStackTraceDepth of the JVM */
#define TRACE_SLOTS 32768
typedef struct { nabu_interp_method_t *m; int pc; } trace_fr_t;
typedef struct { void *exc; int n; trace_fr_t fr[]; } trace_rec_t;
/* A call of a compiled method to itself has no frame of its own: the callee writes its pc into a record in the slot of the call, chained
 * to the record of its caller (up). The frame made by jit_invoke ends the chain: its own pc is that of the outermost call. */
typedef struct jit_rec { int pc; int pad; struct jit_rec *up; } jit_rec_t;
static trace_rec_t *trace_tab[TRACE_SLOTS];
/* 1 when the JDK declares the method native (a frame shown as Native Method): its class file says so. A native that stands in for bytecode is 0. */
static int trace_is_jvm_native(nabu_interp_method_t *m) {
    if (!m->is_native) return 0;
    if ((m->access & 0x0100) != 0) return 1;
    nabu_interp_method_t *d = nabu_interp_find_method(m->class_name, m->name, m->desc);
    return d != NULL && (d->access & 0x0100) != 0;
}
/* An exception has TRACE_WAYS slots to choose from: with one, two exceptions that are alive together (a wrapper and its cause) could hash to
 * the same slot, and the older one lost its trace. */
#define TRACE_WAYS 4
static size_t trace_slot0(void *exc) { return (((uintptr_t)exc >> 4) * 2654435761u) & (TRACE_SLOTS - 1); }
/* the slot that holds the trace of exc, or the one to put a new trace in (an empty one, else the first) */
static size_t trace_slot(void *exc) {
    size_t k0 = trace_slot0(exc), empty = (size_t)-1;
    for (int w = 0; w < TRACE_WAYS; w++) {
        size_t k = (k0 + (size_t)w) & (TRACE_SLOTS - 1);
        if (trace_tab[k] != NULL && trace_tab[k]->exc == exc) return k;
        if (trace_tab[k] == NULL && empty == (size_t)-1) empty = k;
    }
    return empty != (size_t)-1 ? empty : k0;
}
/* The frames of the trace of exc: written to out (when there is one), at most TRACE_DEPTH; the number of them. */
static int trace_collect(void *exc, trace_fr_t *out) {
    int n = 0, skipping = 1;
    for (nabu_interp_frame_t *f = interp_cur_frame; f != NULL && n < TRACE_DEPTH; f = f->caller) {
        /* the constructors of the exception itself are no part of the trace (Throwable.fillInStackTrace skips them) */
        if (f->method != NULL && f->method->name != NULL && f->method->name[0] == '$' && strcmp(f->method->name, "$jit$synth") == 0) continue;   /* the glue of compiled code */
        if (skipping && f->method != NULL && f->method->name != NULL && (strcmp(f->method->name, "fillInStackTrace") == 0
            || (strcmp(f->method->name, "<init>") == 0 && exception_is(exc, f->method->class_name)))) continue;
        if (f->method != NULL && f->method->is_native && !trace_is_jvm_native(f->method)) continue;   /* a native that stands in for bytecode: the JVM shows Java code */
        if (f->method != NULL && f->method->hidden) continue;   /* @Hidden (Thread.runWith, Continuation.enter ...): the JVM leaves it out */
        skipping = 0;
        if (f->jit_rec != NULL)   /* a compiled method that called itself: one frame per call, the innermost first */
            for (jit_rec_t *jr = (jit_rec_t *)f->jit_rec; (void *)jr != (void *)&f->pc && jr != NULL && n < TRACE_DEPTH; jr = jr->up) {
                if (out != NULL) { out[n].m = f->method; out[n].pc = jr->pc; }
                n++;
            }
        if (n >= TRACE_DEPTH) break;
        if (out != NULL) { out[n].m = f->method; out[n].pc = f->pc; }
        n++;
    }
    return n;
}
void nabu_interp_trace_capture(void *exc) {
    if (exc == NULL) return;
    int n = trace_collect(exc, NULL);   /* counted first: a trace has as many frames as there are (the JVM keeps 1024), not a table of the maximum */
    trace_rec_t *r = (trace_rec_t *)malloc(sizeof(trace_rec_t) + (size_t)n * sizeof(trace_fr_t));
    if (r == NULL) return;
    r->exc = exc;
    r->n = trace_collect(exc, r->fr);
    size_t k = trace_slot(exc);
    free(trace_tab[k]); trace_tab[k] = r;
}
static int trace_line(nabu_interp_method_t *m, int pc) {
    if (trace_is_jvm_native(m)) return -2;   /* (Native Method) */
    if (pc < 0 || m->line_n <= 0) return -1;
    int p = pc > 0 ? pc - 1 : 0, best = -1, bpc = -1;
    for (int i = 0; i < m->line_n; i++) if (m->line_pc[i] <= p && m->line_pc[i] >= bpc) { bpc = m->line_pc[i]; best = m->line_no[i]; }
    return best;
}
int nabu_interp_trace_get(void *exc, int idx, const char **cls, const char **method, const char **file, int *line) {
    trace_rec_t *r = exc != NULL ? trace_tab[trace_slot(exc)] : NULL;
    if (r == NULL || r->exc != exc || idx < 0 || idx >= r->n) return 0;
    nabu_interp_method_t *m = r->fr[idx].m;
    *cls = m->class_name; *method = m->name; *file = nabu_interp_source_file(m->class_name); *line = trace_line(m, r->fr[idx].pc);
    return 1;
}

/* StackWalker: the idx-th frame of the running thread as a program sees it (0 is the method that walks). 0 past the end. */
int nabu_interp_stack_at(int idx, const char **cls, const char **method, const char **desc, const char **file, int *line) {
    for (nabu_interp_frame_t *f = interp_cur_frame; f != NULL; f = f->caller) {
        nabu_interp_method_t *m = f->method;
        if (m == NULL || m->name == NULL || m->class_name == NULL || strcmp(m->name, "$jit$synth") == 0) continue;
        if (m->is_native && !trace_is_jvm_native(m)) continue;
        if (strncmp(m->class_name, "java/lang/StackWalker", 21) == 0) continue;
        if (m->hidden) continue;
        if (f->jit_rec != NULL) {   /* the calls of a compiled method to itself, innermost first */
            for (jit_rec_t *jr = (jit_rec_t *)f->jit_rec; (void *)jr != (void *)&f->pc && jr != NULL; jr = jr->up) {
                if (idx-- > 0) continue;
                *cls = m->class_name; *method = m->name; *desc = m->desc; *file = nabu_interp_source_file(m->class_name); *line = trace_line(m, jr->pc);
                return 1;
            }
        }
        if (idx-- > 0) continue;
        *cls = m->class_name; *method = m->name; *desc = m->desc; *file = nabu_interp_source_file(m->class_name); *line = trace_line(m, f->pc);
        return 1;
    }
    return 0;
}

void nabu_interp_throw_msg(const char *cls, const char *super_cls, const char *msg) {
    nabu_classfile_load_class(cls);   /* the layout of the fields (a class thrown by a native may not be loaded yet) */
    int fc = nabu_interp_field_count(cls), tc = nabu_interp_field_count("java/lang/Throwable");
    if (tc > fc) fc = tc;
    void *exc = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 2 ? fc : 2) * sizeof(void *));
    if (exc == NULL) return;
    nabu_init_object_ex(exc, cls, super_cls);
    int fi = nabu_interp_field_index("java/lang/Throwable", "detailMessage");
    if (fi >= 0 && msg != NULL) ((void **)((char *)exc + sizeof(nabu_object)))[fi] = strdup(msg);
    nabu_interp_trace_capture(exc);
    interp_pending_exception = exc;
}

/* Sets a field of the exception that nabu_interp_throw_msg left pending (classes whose getMessage() is made of their own fields). */
void nabu_interp_pending_set_field(const char *cls, const char *field, void *value) {
    int fi = nabu_interp_field_index(cls, field);
    if (fi >= 0 && interp_pending_exception != NULL) ((void **)((char *)interp_pending_exception + sizeof(nabu_object)))[fi] = value;
}

void nabu_interp_throw_object(void *exc) { if (exc != NULL) interp_pending_exception = exc; }

/* Method.invoke: what the invoked method threw is the target of an InvocationTargetException. */
void nabu_interp_wrap_invocation_target(void) {
    void *target = interp_pending_exception;
    if (target == NULL) return;
    interp_pending_exception = NULL;
    nabu_interp_throw_msg("java/lang/reflect/InvocationTargetException", "java/lang/ReflectiveOperationException", NULL);
    nabu_interp_pending_set_field("java/lang/reflect/InvocationTargetException", "target", target);
}

void nabu_interp_deoptimize_all(void) {
    for (nabu_interp_method_t *m = method_head; m != NULL; m = m->next) {
        if (m->compiled_fn != NULL) {
            m->compiled_fn = NULL;
            m->jit_attempted = 0;
            m->call_count = 0;
            m->deoptimized = 1;
        }
    }
}

/* ---- Static fields and class initialization ---- */

typedef struct { char *cls; char *name; void *value; } nabu_static_t;
static nabu_static_t **statics = NULL;
static int statics_count = 0, statics_cap = 0;

/* a hash table over (class, name): every getstatic of a field not yet cached used to scan all the statics of all the classes */
static nabu_static_t **static_hash = NULL;
static size_t static_hash_cap = 0;
static size_t static_hash_of(const char *cls, const char *name) {
    size_t h = 1469598103934665603ULL;
    for (const unsigned char *p = (const unsigned char *)cls; *p; p++) h = (h ^ *p) * 1099511628211ULL;
    h = (h ^ '.') * 1099511628211ULL;
    for (const unsigned char *p = (const unsigned char *)name; *p; p++) h = (h ^ *p) * 1099511628211ULL;
    return h;
}
static void static_hash_put(nabu_static_t *sl) {
    size_t i = static_hash_of(sl->cls, sl->name) & (static_hash_cap - 1);
    while (static_hash[i] != NULL) i = (i + 1) & (static_hash_cap - 1);
    static_hash[i] = sl;
}
WORLD_FN_STATIC(nabu_static_t *, static_slot, (const char *cls, const char *name, int create), (cls, name, create)) {
    if (static_hash_cap > 0) {
        size_t i = static_hash_of(cls, name) & (static_hash_cap - 1);
        while (static_hash[i] != NULL) {
            if (strcmp(static_hash[i]->name, name) == 0 && strcmp(static_hash[i]->cls, cls) == 0) return static_hash[i];
            i = (i + 1) & (static_hash_cap - 1);
        }
    }
    if (!create) return NULL;
    if (statics_count >= statics_cap) {
        int nc = statics_cap == 0 ? 64 : statics_cap * 2;
        nabu_static_t **a = (nabu_static_t **)realloc(statics, sizeof(nabu_static_t *) * nc);
        if (a == NULL) return NULL;
        statics = a; statics_cap = nc;
    }
    nabu_static_t *sl = (nabu_static_t *)calloc(1, sizeof(nabu_static_t));   /* a slot never moves: compiled code holds its address */
    if (sl == NULL) return NULL;
    sl->cls = strdup(cls);
    sl->name = strdup(name);
    statics[statics_count++] = sl;
    if ((size_t)statics_count * 2 > static_hash_cap) {
        size_t nc = static_hash_cap == 0 ? 1024 : static_hash_cap * 2;
        nabu_static_t **nh = (nabu_static_t **)calloc(nc, sizeof(nabu_static_t *));
        if (nh != NULL) {
            free(static_hash); static_hash = nh; static_hash_cap = nc;
            for (int i = 0; i < statics_count; i++) static_hash_put(statics[i]);
        }
    } else static_hash_put(sl);
    return sl;
}

/* The address of the slot of a static field (Unsafe.staticFieldOffset: the base is null, the offset is the address). */
void *nabu_interp_static_address(const char *cls, const char *name) {
    nabu_static_t *sl = static_slot(cls, name, 1);
    return sl != NULL ? (void *)&sl->value : NULL;
}

static void ensure_clinit(const char *cls);
/* The value of a static field after the initialization of its class (an enum constant of an annotation default). */
void *nabu_interp_get_static(const char *cls, const char *name) {
    ensure_clinit(cls);
    nabu_static_t *sl = static_slot(cls, name, 0);
    return sl != NULL ? sl->value : NULL;
}

/* A static field named through a class but declared in a superclass or (a superinterface of) an interface: the slot of the declaring class. */
static nabu_static_t *static_slot_inherited(const char *cls, const char *fname, int depth) {
    if (cls == NULL || depth > 40) return NULL;
    ensure_clinit(cls);
    nabu_static_t *sl = static_slot(cls, fname, 0);
    if (sl != NULL) return sl;
    /* a declared field that nothing wrote yet (its own <clinit> is running) hides one of the same name of a superclass */
    if (nabu_interp_declares_static(cls, fname)) return static_slot(cls, fname, 1);
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic && sl == NULL; i++) sl = static_slot_inherited(ifs[i], fname, depth + 1);
    if (sl == NULL) sl = static_slot_inherited(nabu_class_super_name(cls), fname, depth + 1);
    return sl;
}

/* The class of the program to initialize for a static field that `cls` names: the one that declares it, itself, an interface or a
 * superclass (JLS 12.4.1). `cls` for a class of the JDK, and when no declaration is found. Nothing is initialized here. */
static const char *static_owner(const char *cls, const char *fname, int depth) {
    if (cls == NULL || depth > 40 || strncmp(cls, "java/", 5) == 0) return NULL;
    nabu_classfile_load_class(cls);
    if (nabu_interp_declares_static(cls, fname)) return cls;
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) { const char *o = static_owner(ifs[i], fname, depth + 1); if (o != NULL) return o; }
    return static_owner(nabu_class_super_name(cls), fname, depth + 1);
}

/* The value of a static final field from its ConstantValue attribute (read when the class is loaded). */
void nabu_interp_set_static(const char *cls, const char *name, void *value) {
    nabu_static_t *sl = static_slot(cls, name, 1);
    if (sl != NULL) sl->value = value;
}

/* The JDK classes come with natives and are not initialized here; classes of the program are (JLS 12.4, simplified:
 * on the first call of one of their methods or access of a static field, without superclass or cycle handling). */
static int is_jdk_class(const char *cls) {
    return strncmp(cls, "java/", 5) == 0 || strncmp(cls, "javax/", 6) == 0 || strncmp(cls, "jdk/", 4) == 0
        || strncmp(cls, "sun/", 4) == 0 || strncmp(cls, "NabuReflect", 11) == 0;
}

/* Code of the program throws a NullPointerException for a null array, object or receiver; the JDK classes run without their
 * <clinit> and rely on null reading as 0 and stores being dropped. */
static inline int strict_nulls(nabu_interp_method_t *m) {
    int nm = RLX_GET(m->null_mode);
    if (nm == 0) { nm = (m->class_name != NULL && !is_jdk_class(m->class_name)) ? 2 : 1; RLX_SET(m->null_mode, nm); }
    return nm == 2;
}

/* A null that the program gave to a JDK method that checks its argument (Objects.requireNonNull and the factories that use it,
 * System.arraycopy) is a NullPointerException; the same call from the JDK itself stays lenient (its classes run without their state). */
int nabu_interp_null_from_program(nabu_interp_frame_t *frame) {
    for (nabu_interp_frame_t *f = frame != NULL ? frame->caller : NULL; f != NULL; f = f->caller) {
        if (f->method == NULL) continue;
        const char *c = f->method->class_name;
        if (c != NULL && (strcmp(c, "java/util/Objects") == 0 || strcmp(c, "java/util/Optional") == 0 || strncmp(c, "java/util/ImmutableCollections", 30) == 0
                || strcmp(c, "java/util/List") == 0 || strcmp(c, "java/util/Set") == 0 || strcmp(c, "java/util/Map") == 0)) continue;
        return strict_nulls(f->method);
    }
    return 0;
}


/* JDK classes whose static initializer runs: the prefixes (separated by a colon, "-prefix" excludes) in NABU_JDK_CLINIT, by
 * default the packages that were found to work. The rest of the JDK runs without <clinit>: its statics read as null. */
static int jdk_clinit_allowed(const char *cls) {
    if (strcmp(cls, "java/lang/invoke/SwitchPoint") == 0) return 1;   /* its two constant handles, made by natives */
    const char *list = getenv("NABU_JDK_CLINIT");
    if (list == NULL) list = "java/:javax/:jdk/:sun/:-java/lang/reflect/:-java/lang/invoke/";   /* the default; NABU_JDK_CLINIT= switches it off */
    int allowed = 0;
    while (*list) {
        const char *end = strchr(list, ':');
        size_t n = end ? (size_t)(end - list) : strlen(list);
        int deny = n > 0 && list[0] == '-';
        const char *prefix = deny ? list + 1 : list;
        size_t pn = deny ? n - 1 : n;
        if (pn > 0 && strncmp(cls, prefix, pn) == 0) { if (deny) return 0; allowed = 1; }
        if (!end) break;
        list = end + 1;
    }
    return allowed;
}

/* ---- Preemption ----
 * The threads take turns under the lock of the runtime, which was handed over only where a thread blocks. A thread that spins
 * (a loop that waits for a flag, a long computation) now gives its turn up every NABU_PREEMPT_BRANCHES backward branches, but only
 * where that is safe: another thread is waiting, no exception is pending (it is a global) and no native method of the C stack is
 * running (it may keep state in C variables). A <clinit> may be preempted: the others that need its class wait for it (see ensure_clinit). */
NABU_TLS_VAR(int, interp_native_depth, 0)
#define interp_native_depth NABU_TLS(interp_native_depth)
NABU_TLS_VAR(int, interp_clinit_depth, 0)
#define interp_clinit_depth NABU_TLS(interp_clinit_depth)
static int interp_poll_budget = 10000;   /* shared by the threads: a lossy countdown (relaxed) */
static int interp_poll_every = 0;

static void interp_safepoint(void) {
    int every = RLX_GET(interp_poll_every);
    if (every == 0) {
        const char *e = getenv("NABU_PREEMPT_BRANCHES");
        every = e != NULL && atoi(e) > 0 ? atoi(e) : 10000;
        RLX_SET(interp_poll_every, every);
    }
    RLX_SET(interp_poll_budget, every);
    if (!nabu_threads_active || interp_pending_exception != NULL || interp_native_depth > 0) return;
    if (nabu_gil_contended()) nabu_gil_yield();
}

/* a set of class names: asked for at every call and every static access, so it is a hash and not a scan */
typedef struct { char **tab; size_t cap, n; } nabu_strset_t;
static size_t strset_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h; }
static int strset_has(nabu_strset_t *t, const char *s) {
    if (t->cap == 0) return 0;
    size_t k = strset_hash(s) & (t->cap - 1);
    while (t->tab[k] != NULL) { if (strcmp(t->tab[k], s) == 0) return 1; k = (k + 1) & (t->cap - 1); }
    return 0;
}
static void strset_add(nabu_strset_t *t, const char *s) {
    if (t->n * 2 >= t->cap) {
        size_t nc = t->cap ? t->cap * 2 : 1024; char **nt = (char **)calloc(nc, sizeof(char *));
        for (size_t i = 0; i < t->cap; i++) if (t->tab[i] != NULL) { size_t k = strset_hash(t->tab[i]) & (nc - 1); while (nt[k] != NULL) k = (k + 1) & (nc - 1); nt[k] = t->tab[i]; }
        free(t->tab); t->tab = nt; t->cap = nc;
    }
    size_t k = strset_hash(s) & (t->cap - 1);
    while (t->tab[k] != NULL) { if (strcmp(t->tab[k], s) == 0) return; k = (k + 1) & (t->cap - 1); }
    t->tab[k] = strdup(s); t->n++;
}
static nabu_strset_t clinit_done_set, clinit_never_set, clinit_started_set;
/* the classes whose <clinit> runs now and the thread that runs it: another thread that needs such a class waits (JLS 12.4.2), the thread itself goes on */
#define CLINIT_RUNNING_MAX 256
static struct { char *cls; uintptr_t owner; } clinit_running[CLINIT_RUNNING_MAX];
static uintptr_t interp_thread_token(void) { return (uintptr_t)&interp_clinit_depth; }   /* the address of a thread local: one per thread */
static int clinit_running_n = 0;
static uintptr_t clinit_running_owner(const char *cls) {
    for (int i = 0; i < clinit_running_n; i++) if (strcmp(clinit_running[i].cls, cls) == 0) return clinit_running[i].owner;
    return 0;
}
static void clinit_running_remove(const char *cls) {
    for (int i = 0; i < clinit_running_n; i++) if (strcmp(clinit_running[i].cls, cls) == 0) { free(clinit_running[i].cls); clinit_running[i] = clinit_running[--clinit_running_n]; return; }
}
static int clinit_is_final(const char *cls) {
    nabu_world_lock(); int r = strset_has(&clinit_done_set, cls) || strset_has(&clinit_never_set, cls); nabu_world_unlock(); return r;
}
/* Whether an interface declares an instance method with code: a default method, and as HotSpot counts it, a private one too. */
static int declares_default_method(const char *itf) {
    int n = nabu_interp_methods_for_class(itf, NULL, 1 << 20), found = 0;
    nabu_interp_method_t **ms = n > 0 ? (nabu_interp_method_t **)malloc(sizeof *ms * (size_t)n) : NULL;
    if (ms == NULL) return 0;
    n = nabu_interp_methods_for_class(itf, ms, n);
    for (int i = 0; i < n && !found; i++) found = ms[i]->code != NULL && !(ms[i]->access & 0x0008) && ms[i]->name[0] != '<';
    free(ms);
    return found;
}
/* With a class, the superinterfaces that declare a default method are initialized, each after its own superinterfaces, in the order
 * in which they are named (JLS 12.4.2). */
static void ensure_default_superinterfaces(const char *cls, int depth) {
    int ic = depth > 40 ? 0 : nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) {
        if (is_jdk_class(ifs[i])) continue;
        nabu_classfile_load_class(ifs[i]);
        ensure_default_superinterfaces(ifs[i], depth + 1);
        if (declares_default_method(ifs[i])) ensure_clinit(ifs[i]);
    }
}

static void ensure_clinit(const char *cls) {
    if (cls == NULL) return;
    /* the sets and the list of running initializations are tables: looked at, and the class claimed, with the world lock; the <clinit> runs without it */
    nabu_world_lock();
    if (strset_has(&clinit_done_set, cls) || strset_has(&clinit_never_set, cls)) { nabu_world_unlock(); return; }
    if (clinit_running_n > 0 && nabu_threads_active) {   /* running: the owner goes on, the others wait until it is done */
        uintptr_t owner = clinit_running_owner(cls);
        if (owner != 0) {
            if (owner == interp_thread_token()) { nabu_world_unlock(); return; }
            while (clinit_running_owner(cls) != 0) { nabu_world_unlock(); nabu_gil_yield(); nabu_world_lock(); }
            nabu_world_unlock();
            return;
        }
    } else if (strset_has(&clinit_started_set, cls)) { nabu_world_unlock(); return; }   /* one thread: a clinit that reads its own statics must not loop */
    if (is_jdk_class(cls) && !jdk_clinit_allowed(cls)) { strset_add(&clinit_never_set, cls); nabu_world_unlock(); return; }
    strset_add(&clinit_started_set, cls);
    /* claim the class before anything else runs: another thread that needs it now waits for this one */
    int tracked = nabu_parallel && clinit_running_n < CLINIT_RUNNING_MAX;
    if (tracked) { clinit_running[clinit_running_n].cls = strdup(cls); clinit_running[clinit_running_n].owner = interp_thread_token(); clinit_running_n++; }
    nabu_world_unlock();
    nabu_classfile_load_class(cls);   /* a getstatic can come before any method of the class ran */
    if (!is_jdk_class(cls) && !nabu_class_is_interface(cls)) {   /* its superclass and interfaces with defaults first (JLS 12.4.2) */
        const char *sup = nabu_class_super_name(cls);
        if (sup != NULL && !is_jdk_class(sup)) ensure_clinit(sup);
        ensure_default_superinterfaces(cls, 0);
    }
    nabu_interp_method_t *ci = nabu_interp_find_method(cls, "<clinit>", "()V");
    if (ci != NULL) {
        if (!tracked) {
            nabu_world_lock();
            tracked = clinit_running_n < CLINIT_RUNNING_MAX;
            if (tracked) { clinit_running[clinit_running_n].cls = strdup(cls); clinit_running[clinit_running_n].owner = interp_thread_token(); clinit_running_n++; }
            nabu_world_unlock();
        }
        interp_clinit_depth++; nabu_interp_invoke(ci, NULL, 0); interp_clinit_depth--;
    }
    nabu_world_lock();
    if (tracked) clinit_running_remove(cls);
    strset_add(&clinit_done_set, cls);
    nabu_world_unlock();
    if (getenv("NABU_TRACE_EXC") != NULL) fprintf(stderr, "clinit %s done%s\n", cls, interp_pending_exception != NULL ? " with an exception" : "");
}

/* ---- The method JIT (runtime/jit, libnabu_jit): numeric static methods become machine code ----
 *
 * A method that has been called NABU_JIT_THRESHOLD times and only computes with int, long, float and double (loops,
 * branches, calls of such methods) is handed to libnabu_jit, a Cranelift compiler that is loaded with dlopen when it is
 * there (NABU_JIT_LIB, or the library path). What it does not understand stays interpreted.
 * A compiled method has the type int64_t f(const int64_t *args): one argument per value, an int sign extended, a float as
 * its 32 bits and a double as its 64 bits; the result goes back the same way. */

#if 1   /* JIT: also on Windows */
/* Java recursion is C recursion here (some KB a level): before the C stack of the thread runs out a StackOverflowError is thrown.
 * The room that is left below the floor serves to make and throw it. */
#define NABU_STACK_ROOM ((size_t)512 << 10)
NABU_TLS_VAR(uintptr_t, interp_stack_lo, 0)
#define interp_stack_lo NABU_TLS(interp_stack_lo)
NABU_TLS_VAR(int, interp_overflowing, 0)
#define interp_overflowing NABU_TLS(interp_overflowing)
#if defined(_WIN32)
/* Windows 8: older MinGW headers declare it only with _WIN32_WINNT >= 0x0602 */
WINBASEAPI VOID WINAPI GetCurrentThreadStackLimits(PULONG_PTR, PULONG_PTR);
#endif
static uintptr_t stack_bottom(void) {
#if defined(_WIN32)
    ULONG_PTR lo = 0, hi = 0; GetCurrentThreadStackLimits(&lo, &hi); return (uintptr_t)lo;
#elif defined(__APPLE__)
    pthread_t t = pthread_self(); return (uintptr_t)pthread_get_stackaddr_np(t) - pthread_get_stacksize_np(t);
#else
    pthread_attr_t a; void *lo = NULL; size_t size = 0;
    if (pthread_getattr_np(pthread_self(), &a) != 0) return 0;
    pthread_attr_getstack(&a, &lo, &size); pthread_attr_destroy(&a);
    return (uintptr_t)lo;
#endif
}
static int stack_exhausted(void) {
    char here;
    if (interp_stack_lo == 0) { uintptr_t lo = stack_bottom(); interp_stack_lo = lo != 0 ? lo : 1; }
    /* an address outside the stack of the thread (a fiber) is not measured */
    return interp_stack_lo > 1 && (uintptr_t)&here > interp_stack_lo && (uintptr_t)&here - interp_stack_lo < NABU_STACK_ROOM;
}

/* Non-zero, with a StackOverflowError pending, when the stack is nearly spent. */
static int stack_overflowed(void) {
    if (interp_overflowing || !stack_exhausted()) return 0;
    interp_overflowing = 1;
    nabu_interp_throw_msg("java/lang/StackOverflowError", "java/lang/VirtualMachineError", NULL);
    interp_overflowing = 0;
    return 1;
}

typedef struct {
    int (*cp_int)(void *cp, int idx, int32_t *out);
    int (*cp_long)(void *cp, int idx, int64_t *out);
    int (*cp_float)(void *cp, int idx, float *out);
    int (*cp_double)(void *cp, int idx, double *out);
    int (*resolve_static)(void *cp, int idx, void **method, char *desc, int cap);
    int (*call)(void *method, const int64_t *args, int nargs, int64_t *result);
    void (*throw_arith)(void);
    void **pending;
    int (*resolve_field)(void *cp, int idx, int is_static, int64_t *out, char *kind);
    void (*throw_exc)(int kind, int pc);
    void *(*new_array)(int atype, int count);
    int (*resolve_invoke)(void *cp, int idx, int op, void **method, char *desc, int cap);
    int (*call_virtual)(void *cp, int idx, const int64_t *args, int nargs, int64_t *result);
    int (*call_interface)(void *cp, int idx, const int64_t *args, int nargs, int64_t *result);
    int (*call_synth)(void *cp, int idx, int op, const int64_t *args, int nargs, int64_t *result);
    void *(*new_object)(void *cp, int idx);
    void *(*ldc_ref)(void *cp, int idx);
    void (*throw_obj)(void *obj);
    int (*exc_match)(void *cp, int type_idx);
    void *(*exc_take)(void);
    int (*get_static)(void *cp, int idx, int64_t *result);
    int (*put_static)(void *cp, int idx, int64_t value);
    int (*instance_of)(void *cp, int idx, void *obj);
    int *poll_budget;
    void (*poll)(void);
    void *(*new_multi)(void *cp, int idx, int dims, const int *counts);
    int (*stack_check)(void);
    void *(*pending_fn)(void);   /* the pending exception of the calling thread (threads in parallel); NULL: read `pending` */
    const int *threaded;         /* non-zero once the threads run in parallel: pending_fn is the one to ask */
} nabu_jit_host_t;

static int jit_cp_int(void *cpv, int idx, int32_t *out) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count || cp->entries[idx].tag != 3) return 0;
    *out = cp->entries[idx].int_val;
    return 1;
}
static int jit_cp_float(void *cpv, int idx, float *out) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count || cp->entries[idx].tag != 4) return 0;
    int bits = cp->entries[idx].int_val;
    memcpy(out, &bits, sizeof bits);
    return 1;
}
static int jit_cp_long(void *cpv, int idx, int64_t *out) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count || cp->entries[idx].tag != 5) return 0;
    *out = (int64_t)cp->entries[idx].long_val;
    return 1;
}
static int jit_cp_double(void *cpv, int idx, double *out) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count || cp->entries[idx].tag != 6) return 0;
    int64_t bits = (int64_t)cp->entries[idx].long_val;
    memcpy(out, &bits, sizeof bits);
    return 1;
}

/* The method that an invokestatic names: the interpreter's method and its descriptor. */
static int jit_resolve_static(void *cpv, int idx, void **method, char *desc, int cap) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count) return 0;
    nabu_cp_entry *e = &cp->entries[idx];
    if ((e->tag != 10 && e->tag != 11) || e->ref_nat <= 0 || e->ref_class <= 0) return 0;
    const char *cname = nabu_cp_class_name(cp, e->ref_class);
    const char *mname = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *mdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (cname == NULL || mname == NULL || mdesc == NULL) return 0;
    nabu_interp_method_t *t = nabu_interp_find_method(cname, mname, mdesc);
    if (t == NULL) {
        nabu_classfile_load_class(cname);
        t = nabu_interp_find_method(cname, mname, mdesc);
    }
    if (t == NULL || (int)strlen(mdesc) >= cap) return 0;
    *method = t;
    strcpy(desc, mdesc);
    return 1;
}

/* One value of a descriptor type, between the slot of the interpreter and the 64 bits of the compiled code. */
static int64_t jit_pack(char type, void *slot) {
    switch (type) {
        case 'F': return (int64_t)(uint32_t)(int32_t)(intptr_t)slot;
        case 'J': case 'D': case 'L': case '[': return (int64_t)(intptr_t)slot;
        default: return (int64_t)(int32_t)(intptr_t)slot;
    }
}
static void *jit_unpack(char type, int64_t raw) {
    switch (type) {
        case 'V': return NULL;
        case 'J': case 'D': case 'L': case '[': return (void *)(intptr_t)raw;
        default: return (void *)(intptr_t)(int32_t)(uint32_t)raw;   /* an int, or the 32 bits of a float, sign extended */
    }
}
/* The next type of a descriptor of primitive types: its letter, and p moved behind it; 0 at the end of the parameters. */
static char jit_next_type(const char **p) {
    char c = **p;
    if (c == 0 || c == ')') return 0;
    if (c == 'L') {
        while (**p != 0 && **p != ';') (*p)++;
        if (**p == ';') (*p)++;
        return 'L';
    }
    if (c == '[') {
        while (**p == '[') (*p)++;
        if (**p == 'L') { while (**p != 0 && **p != ';') (*p)++; if (**p == ';') (*p)++; }
        else if (**p != 0) (*p)++;
        return '[';
    }
    (*p)++;
    return c;
}

/* Calls from compiled code: args one per value, the result in *result; non-zero when an exception is pending. */
static int jit_host_call(void *method, const int64_t *args, int nargs, int64_t *result) {
    nabu_interp_method_t *t = (nabu_interp_method_t *)method;
    void *slots[64];
    const char *p = strchr(t->desc, '(');
    p = p != NULL ? p + 1 : t->desc;
    int n = 0;
    if ((t->access & 0x0008) == 0 && nargs > 0) { slots[0] = jit_unpack('L', args[0]); n = 1; }   /* this */
    for (char c; n < nargs && n < 64 && (c = jit_next_type(&p)) != 0; n++) slots[n] = jit_unpack(c, args[n]);
    void *r = nabu_interp_invoke(t, slots, n);
    const char *rd = strchr(t->desc, ')');
    *result = rd != NULL ? jit_pack(rd[1], r) : 0;
    return interp_pending_exception != NULL;
}

static void jit_host_throw_arith(void) { jit_host_throw_arith_i(); }
#endif
static void jit_host_throw_arith_i(void) { interp_pending_exc("java/lang/ArithmeticException", "/ by zero"); }
#if 1   /* JIT: also on Windows */

/* A field named by the constant pool: its descriptor, and the byte offset in the object or the address of the static's slot. */
/* Whether the class, its interfaces and its superclasses are initialized (or have nothing to run): only then is the slot of a static field known. */
static int jit_hierarchy_ready_nl(const char *cls, int depth);
static int jit_hierarchy_ready(const char *cls, int depth) { nabu_world_lock(); int r = jit_hierarchy_ready_nl(cls, depth); nabu_world_unlock(); return r; }
static int jit_hierarchy_ready_nl(const char *cls, int depth) {
    if (cls == NULL || depth > 40 || is_jdk_class(cls)) return 1;
    if (!strset_has(&clinit_done_set, cls) && !strset_has(&clinit_never_set, cls) && !strset_has(&clinit_started_set, cls)) {
        nabu_classfile_load_class(cls);
        if (nabu_interp_find_method(cls, "<clinit>", "()V") != NULL) return 0;
    }
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) if (!jit_hierarchy_ready(ifs[i], depth + 1)) return 0;
    return jit_hierarchy_ready(nabu_class_super_name(cls), depth + 1);
}
NABU_TLS_VAR(int, jit_deferred, 0)   /* set when compiling had to give up only because a class was not initialized yet (this thread's compile) */
#define jit_deferred NABU_TLS(jit_deferred)   /* set when compiling had to give up only because a class was not initialized yet */
static int jit_resolve_field(void *cpv, int idx, int is_static, int64_t *out, char *kind) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count) return 0;
    nabu_cp_entry *e = &cp->entries[idx];
    if (e->tag != 9 || e->ref_nat <= 0 || e->ref_class <= 0) return 0;
    const char *cname = nabu_cp_class_name(cp, e->ref_class);
    const char *fname = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *fdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (cname == NULL || fname == NULL || fdesc == NULL || fdesc[0] == 0) return 0;
    *kind = fdesc[0];
    if (!is_static) {
        int fi = nabu_interp_field_index(cname, fname);
        if (fi < 0) return 0;
        *out = (int64_t)(sizeof(nabu_object) + (size_t)fi * sizeof(void *));
        return 1;
    }
    if (strcmp(fname, "$assertionsDisabled") == 0) {   /* assertions are off */
        static void *assertions_disabled = (void *)1;
        *out = (int64_t)(intptr_t)&assertions_disabled;
        return 1;
    }
    /* the special statics of the getstatic opcode (System.out, Boolean.TRUE, Integer.TYPE) and the JDK's are read by the interpreter */
    if (is_jdk_class(cname)) { *out = -1; return 1; }
    /* the class is not initialized by compiling (the code may never run that getstatic): a class whose <clinit> has not run yet
     * is left to the interpreter for now, and the method is compiled again later (jit_deferred) */
    if (!jit_hierarchy_ready(cname, 0)) { RLX_SET(jit_deferred, 1); return 0; }
    nabu_static_t *sl = static_slot_inherited(cname, fname, 0);   /* the field may be declared in a superclass or an interface */
    if (sl == NULL) return 0;
    *out = (int64_t)(intptr_t)&sl->value;
    return 1;
}

static void jit_host_throw_exc(int kind, int pc) {
    char *msg = NULL;
    if (kind == 1 && pc >= 0 && interp_cur_frame != NULL) { interp_cur_frame->op_pc = pc; msg = interp_npe_text(); }   /* the frame of the compiled method */
    interp_pending_exc(kind == 1 ? "java/lang/NullPointerException" : "java/lang/ArrayIndexOutOfBoundsException", msg);
    free(msg);
}

static void *jit_new_array(int atype, int count) {
    int esize = 1;
    switch (atype) { case 5: case 9: esize = 2; break; case 6: case 10: esize = 4; break; case 7: case 11: case 12: esize = 8; break; default: esize = 1; break; }
    void *arr = interp_array_alloc(8 + (size_t)(count > 0 ? count : 0) * esize, 0);
    if (arr != NULL) {
        *(int *)arr = count; ((int *)arr)[1] = esize;
        static const char *const descs[] = { "[Z", "[C", "[F", "[D", "[B", "[S", "[I", "[J" };   /* newarray types 4..11; 12 (anewarray) is untyped here */
        if (atype >= 4 && atype <= 11) nabu_interp_tag_array(arr, descs[atype - 4]);
    }
    return arr;
}

/* multianewarray from compiled code. */
static void *jit_new_multi(void *cp_v, int idx, int dims, const int *counts) {
    nabu_cp *cp = (nabu_cp *)cp_v;
    char *cname = NULL;
    if (idx & 0x10000) {   /* anewarray of the class at idx: a typed array of references (the JDK asks for its class: toArray, copyOf) */
        int count = counts[0];
        const char *en = nabu_cp_class_name(cp, idx & 0xffff);
        void *arr = interp_array_alloc(8 + (size_t)(count > 0 ? count : 0) * sizeof(void *), 1);
        if (arr != NULL) {
            *(int *)arr = count; ((int *)arr)[1] = (int)sizeof(void *);
            if (en != NULL) { char d[300]; interp_ref_array_desc(en, d, sizeof d); nabu_interp_tag_array(arr, d); }
        }
        return arr;
    }
    if (cp != NULL && idx > 0 && idx < cp->count && cp->entries[idx].tag == 7) cname = nabu_cp_class_name(cp, idx);
    if (cname == NULL) cname = strdup("[[I");
    int *c = (int *)malloc(sizeof(int) * (size_t)(dims > 0 ? dims : 1));
    for (int d = 0; d < dims; d++) c[d] = counts[d];
    void *arr = alloc_multi(cname, c, dims);
    free(c);
    return arr;
}

/* A declaration of the method in the class or above it, abstract or not. */
static nabu_interp_method_t *jit_find_declaration(const char *cls, const char *name, const char *desc, int depth) {
    if (cls == NULL || depth > 40) return NULL;
    nabu_interp_method_t *t = nabu_interp_find_method(cls, name, desc);
    if (t != NULL) return t;
    t = jit_find_declaration(nabu_class_super_name(cls), name, desc, depth + 1);
    if (t != NULL) return t;
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) {
        t = jit_find_declaration(ifs[i], name, desc, depth + 1);
        if (t != NULL) return t;
    }
    return NULL;
}

/* How compiled code calls what an invoke instruction names (the value jit_resolve_invoke returns):
 *  1 invokestatic of a method with bytecode: straight to that method,    2 invokespecial likewise (private, super, a constructor),
 *  3 invokevirtual of a class of the program: the method of the receiver's class,   4 anything else: through the interpreter,
 *  5 java/lang/Object.<init>: nothing to do,   6 invokeinterface of an interface of the program: like 3, and a closure or
 *  proxy goes through the interpreter.
 * The descriptor comes back in `desc`; 0 when the instruction cannot be compiled at all. */
static int jit_resolve_invoke(void *cpv, int idx, int op, void **method, char *desc, int cap) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count) return 0;
    nabu_cp_entry *e = &cp->entries[idx];
    if (op == 0xba) {   /* invokedynamic (string concatenation, lambdas): the interpreter does it */
        if (e->tag != 18 || e->ref_nat <= 0) return 0;
        const char *idesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
        if (idesc == NULL || (int)strlen(idesc) >= cap) return 0;
        strcpy(desc, idesc);
        *method = NULL;
        return 4;
    }
    if ((e->tag != 10 && e->tag != 11) || e->ref_nat <= 0 || e->ref_class <= 0) return 0;
    const char *cname = nabu_cp_class_name(cp, e->ref_class);
    const char *mname = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *mdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (cname == NULL || mname == NULL || mdesc == NULL || (int)strlen(mdesc) >= cap) return 0;
    strcpy(desc, mdesc);
    *method = NULL;
    if (op == 0xb8) {
        void *t = NULL;
        char d2[256];
        if (is_jdk_class(cname) || nabu_find_native(cname, mname, mdesc) != NULL) return 4;   /* the interpreter prefers its natives */
        if (jit_resolve_static(cpv, idx, &t, d2, sizeof d2)) { *method = t; return 1; }
        return 4;
    }
    if (strcmp(mname, "<init>") == 0 && strcmp(cname, "java/lang/Object") == 0) return 5;
    if (is_jdk_class(cname) || cname[0] == '[') return 4;
    nabu_classfile_load_class(cname);
    if (op == 0xb7) {
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(cname, mname, mdesc, 0);
        if (t == NULL || t->is_native || (t->access & 0x0008) != 0) return 4;
        *method = t;
        return 2;
    }
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(cname, mname, mdesc, 0);
    if (t == NULL) t = jit_find_declaration(cname, mname, mdesc, 0);   /* abstract: the receiver decides */
    if (t == NULL || t->is_native || (t->access & 0x0008) != 0 || mname[0] == '<') return 4;
    return op == 0xb9 ? 6 : 3;
}

/* A one-instruction method that makes the interpreter do an invoke: for the calls compiled code does not do itself (JDK
 * methods, natives, closures, proxies). Its parameters are those of the callee, the receiver first. */
typedef struct { const void *cp; int idx; int op; nabu_interp_method_t *m; } jit_synth_t;
static jit_synth_t *jit_synths[512];   /* immutable records, published with a release store: a hit needs no lock */

static nabu_interp_method_t *jit_synth(nabu_cp *cp, int idx, int op, const char *mdesc) {
    unsigned h = (unsigned)(((uintptr_t)cp >> 4) ^ (unsigned)idx * 40503u ^ (unsigned)op) & 511u;
    jit_synth_t *c = __atomic_load_n(&jit_synths[h], __ATOMIC_ACQUIRE);
    if (c != NULL && c->cp == cp && c->idx == idx && c->op == op) return c->m;
    uint8_t code[600];
    int n = 0, slot = 0;
    const char *p = strchr(mdesc, '(');
    p = p != NULL ? p + 1 : mdesc;
    char types[64];
    int nt = 0;
    if (op != 0xb8 && op != 0xba && op != 0xb2 && op != 0xb3) types[nt++] = 'L';
    for (char ch; nt < 60 && (ch = jit_next_type(&p)) != 0; ) types[nt++] = ch;
    for (int i = 0; i < nt; i++) {
        char ch = types[i];
        code[n++] = ch == 'J' ? 0x16 : ch == 'F' ? 0x17 : ch == 'D' ? 0x18 : (ch == 'L' || ch == '[') ? 0x19 : 0x15;
        code[n++] = (uint8_t)slot;
        slot += (ch == 'J' || ch == 'D') ? 2 : 1;
    }
    code[n++] = (uint8_t)op; code[n++] = (uint8_t)(idx >> 8); code[n++] = (uint8_t)idx;
    if (op == 0xb9) { code[n++] = (uint8_t)slot; code[n++] = 0; }
    else if (op == 0xba) { code[n++] = 0; code[n++] = 0; }
    const char *rd = strchr(mdesc, ')');
    char rc = rd != NULL ? rd[1] : 'V';
    code[n++] = rc == 'V' ? 0xb1 : rc == 'J' ? 0xad : rc == 'F' ? 0xae : rc == 'D' ? 0xaf : (rc == 'L' || rc == '[') ? 0xb0 : 0xac;
    nabu_interp_method_t *m = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
    m->class_name = strdup(RLX_GET(cp->owner) != NULL ? RLX_GET(cp->owner) : "jit/Synth");   /* the class of the caller: MethodHandles.lookup() and the like ask for it */
    m->name = strdup("$jit$synth");
    m->desc = strdup(mdesc);
    m->access = (op == 0xb8 || op == 0xba || op == 0xb2 || op == 0xb3) ? 0x0008 : 0;
    m->code = (uint8_t *)memcpy(malloc((size_t)n), code, (size_t)n);
    m->code_len = n;
    m->max_locals = slot + 1;
    m->max_stack = slot + 8;
    m->const_pool = cp;
    m->jit_attempted = 1;
    jit_synth_t *nc = (jit_synth_t *)malloc(sizeof *nc);
    nc->cp = cp; nc->idx = idx; nc->op = op; nc->m = m;
    __atomic_store_n(&jit_synths[h], nc, __ATOMIC_RELEASE);
    return m;
}

static int jit_call_synth(void *cpv, int idx, int op, const int64_t *args, int nargs, int64_t *result) {
    nabu_cp *cp = (nabu_cp *)cpv;
    nabu_cp_entry *e = &cp->entries[idx];
    const char *mdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    nabu_interp_method_t *t = jit_synth(cp, idx, op, mdesc);
    return jit_host_call(t, args, nargs, result);
}

/* A call-site cache for invokevirtual and invokeinterface: (receiver type, call site) to the method of the receiver's class. */
typedef struct { const void *type; const void *cp; int idx; nabu_interp_method_t *target; } jit_vcache_t;
static jit_vcache_t jit_vcache[1024];

static int jit_call_dispatch(void *cpv, int idx, int op, const int64_t *args, int nargs, int64_t *result) {
    nabu_cp *cp = (nabu_cp *)cpv;
    void *recv = nargs > 0 ? (void *)(intptr_t)args[0] : NULL;
    if (recv == NULL) { jit_host_throw_exc(1, -1); return 1; }
    if (op == 0xb9 && (nabu_as_closure(recv) != NULL || nabu_is_proxy(recv)))
        return jit_call_synth(cpv, idx, op, args, nargs, result);
    const void *type = ((const void *const *)recv)[0];
    unsigned h = (unsigned)(((uintptr_t)type >> 4) ^ ((uintptr_t)cp >> 3) ^ (unsigned)idx * 2654435761u) & 1023u;
    jit_vcache_t *c = &jit_vcache[h];
    nabu_interp_method_t *t = (c->type == type && c->cp == cp && c->idx == idx) ? c->target : NULL;
    if (t == NULL) {
        nabu_cp_entry *e = &cp->entries[idx];
        const char *mname = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
        const char *mdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
        const char *rt = interp_type_name(recv);
        if (rt != NULL) t = nabu_interp_resolve_in_hierarchy(rt, mname, mdesc, 0);
        if (t == NULL) return jit_call_synth(cpv, idx, op, args, nargs, result);   /* let the interpreter find out */
        c->type = type; c->cp = cp; c->idx = idx; c->target = t;
    }
    return jit_host_call(t, args, nargs, result);
}
static int jit_call_virtual(void *cpv, int idx, const int64_t *args, int nargs, int64_t *result) {
    return jit_call_dispatch(cpv, idx, 0xb6, args, nargs, result);
}
static int jit_call_interface(void *cpv, int idx, const int64_t *args, int nargs, int64_t *result) {
    return jit_call_dispatch(cpv, idx, 0xb9, args, nargs, result);
}

static void *jit_new_object(void *cpv, int idx) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count || cp->entries[idx].tag != 7) return NULL;
    const char *cn = nabu_cp_class_name(cp, idx);
    ensure_clinit(cn);   /* the interpreter does it at every new */
    return interp_new_object(cn);
}

/* ---- interned Strings: a literal is one object per content ---- */
static const char **intern_tab = NULL; static size_t intern_cap = 0, intern_n = 0;
static size_t intern_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h; }
WORLD_FN(const char *, nabu_interp_intern, (const char *s), (s)) {
    if (s == NULL) return NULL;
    if (intern_n * 2 >= intern_cap) {
        size_t nc = intern_cap ? intern_cap * 2 : 4096; const char **nt = (const char **)calloc(nc, sizeof(char *));
        for (size_t i = 0; i < intern_cap; i++) if (intern_tab[i] != NULL) { size_t k = intern_hash(intern_tab[i]) & (nc - 1); while (nt[k] != NULL) k = (k + 1) & (nc - 1); nt[k] = intern_tab[i]; }
        free(intern_tab); intern_tab = nt; intern_cap = nc;
    }
    size_t k = intern_hash(s) & (intern_cap - 1);
    while (intern_tab[k] != NULL) { if (strcmp(intern_tab[k], s) == 0) return intern_tab[k]; k = (k + 1) & (intern_cap - 1); }
    intern_tab[k] = strdup(s); intern_n++;
    return intern_tab[k];
}
/* Is this the object of a literal (or of intern())? Reading an unknown pointer as a string ends at the first zero byte. */
static int interp_is_interned(const char *p) {
    int found = 0;
    nabu_world_lock();
    if (intern_cap != 0) for (size_t k = intern_hash(p) & (intern_cap - 1); !found && intern_tab[k] != NULL; k = (k + 1) & (intern_cap - 1)) found = intern_tab[k] == p;
    nabu_world_unlock();
    return found;
}
/* The constant of an ldc that is a String or a Class (as the interpreter makes them), NULL for anything else. */
static void *jit_ldc_ref(void *cpv, int idx) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (cp == NULL || idx <= 0 || idx >= cp->count) return NULL;
    nabu_cp_entry *e = &cp->entries[idx];
    if (e->tag == 7) { char *cn = nabu_cp_class_name(cp, idx); return cn ? nabu_class_object_for_name(cn) : NULL; }
    if (e->tag == 8) { char *str = nabu_cp_utf8(cp, e->str_index); return str ? (void *)nabu_interp_intern(str) : NULL; }
    return NULL;
}

static void jit_throw_obj(void *obj) { interp_pending_exception = obj; }

/* getstatic and putstatic of a field the interpreter handles itself, through a one-instruction method (see jit_synth). */
static nabu_interp_method_t *jit_synth_field(nabu_cp *cp, int idx, int op, const char *fdesc) {
    char md[300];
    if (op == 0xb2) snprintf(md, sizeof md, "()%s", fdesc); else snprintf(md, sizeof md, "(%s)V", fdesc);
    return jit_synth(cp, idx, op, md);
}
static int jit_get_static(void *cpv, int idx, int64_t *result) {
    nabu_cp *cp = (nabu_cp *)cpv;
    const char *fd = nabu_cp_utf8(cp, cp->entries[cp->entries[idx].ref_nat].nat_desc);
    nabu_interp_method_t *t = jit_synth_field(cp, idx, 0xb2, fd);
    return jit_host_call(t, NULL, 0, result);
}
static int jit_put_static(void *cpv, int idx, int64_t value) {
    nabu_cp *cp = (nabu_cp *)cpv;
    const char *fd = nabu_cp_utf8(cp, cp->entries[cp->entries[idx].ref_nat].nat_desc);
    nabu_interp_method_t *t = jit_synth_field(cp, idx, 0xb3, fd);
    int64_t unused;
    return jit_host_call(t, &value, 1, &unused);
}
static int jit_instance_of(void *cpv, int idx, void *obj) {
    nabu_cp *cp = (nabu_cp *)cpv;
    return interp_instanceof(obj, nabu_cp_class_name(cp, idx));
}

/* A catch of compiled code: does the pending exception match the catch type, and take it. */
static int jit_exc_match(void *cpv, int type_idx) {
    nabu_cp *cp = (nabu_cp *)cpv;
    if (type_idx == 0) return 1;
    const char *tname = (cp != NULL && type_idx > 0 && type_idx < cp->count) ? nabu_cp_class_name(cp, type_idx) : NULL;
    return tname == NULL || exception_is(interp_pending_exception, tname);
}
static void *jit_exc_take(void) { void *e = interp_pending_exception; interp_pending_exception = NULL; return e; }

static int jit_state = 0;   /* 0 not tried, 1 loaded, -1 not available */
/* Bisecting: NABU_JIT_JDK_ONLY / NABU_JIT_JDK_SKIP are lists (separated by colons) of prefixes of "class.method" (the class with slashes). */
static int jit_list_match(const char *list, const char *key) {
    while (list != NULL && *list) {
        const char *end = strchr(list, ':');
        size_t n = end ? (size_t)(end - list) : strlen(list);
        if (n > 0 && strncmp(key, list, n) == 0) return 1;
        list = end ? end + 1 : NULL;
    }
    return 0;
}
static int jit_jdk_selected(nabu_interp_method_t *m) {
    static const char *only = (const char *)1, *skip = (const char *)1;
    if (only == (const char *)1) { only = getenv("NABU_JIT_JDK_ONLY"); skip = getenv("NABU_JIT_JDK_SKIP"); }
    if (only == NULL && skip == NULL) return 1;
    char key[512];
    snprintf(key, sizeof key, "%s.%s", m->class_name, m->name);
    if (only != NULL && !jit_list_match(only, key)) return 0;
    return skip == NULL || !jit_list_match(skip, key);
}
static void (*jit_set_lenient_fn)(int) = NULL;
/* NABU_JIT_JDK=0 keeps the JDK classes interpreted. */
static int jit_jdk_off(void) {
    static int off = -1;
    if (off < 0) { const char *e = getenv("NABU_JIT_JDK"); off = (e != NULL && e[0] == '0'); }
    return off;
}
static void *(*jit_compile_fn)(const uint8_t *, size_t, const char *, int, int, void *, void *, int, const int *, const int *, const int *, const int *) = NULL;

/* The pending exception of this thread, for compiled code that calls itself. */
static void *jit_pending_fn(void) { return interp_pending_exception; }
static int jit_load(void) {
    if (jit_state != 0) return jit_state > 0;
    jit_state = -1;
    const char *off = getenv("NABU_JIT");
    if (off != NULL && off[0] == '0') return 0;
    void *handle = NULL;
    const char *lib = getenv("NABU_JIT_LIB");
    if (lib != NULL && *lib) handle = NABU_DLOPEN(lib);
    if (handle == NULL) handle = NABU_DLOPEN(
#ifdef _WIN32
        "nabu_jit.dll"
#else
        "libnabu_jit.so"
#endif
        );
    if (handle == NULL) return 0;
    int (*init)(const nabu_jit_host_t *) = (int (*)(const nabu_jit_host_t *))NABU_DLSYM(handle, "nabu_jit_init");
    jit_compile_fn = (void *(*)(const uint8_t *, size_t, const char *, int, int, void *, void *, int, const int *, const int *, const int *, const int *))NABU_DLSYM(handle, "nabu_jit_compile");
    if (init == NULL || jit_compile_fn == NULL) return 0;
    jit_set_lenient_fn = (void (*)(int))NABU_DLSYM(handle, "nabu_jit_set_lenient");
    static nabu_jit_host_t host = { jit_cp_int, jit_cp_long, jit_cp_float, jit_cp_double, jit_resolve_static,
                                    jit_host_call, jit_host_throw_arith, &interp_pending_global,
                                    jit_resolve_field, jit_host_throw_exc, jit_new_array,
                                    jit_resolve_invoke, jit_call_virtual, jit_call_interface, jit_call_synth,
                                    jit_new_object, jit_ldc_ref, jit_throw_obj, jit_exc_match, jit_exc_take,
                                    jit_get_static, jit_put_static, jit_instance_of, &interp_poll_budget, interp_safepoint, jit_new_multi, stack_overflowed, NULL, NULL };
    if (interp_parallel_wanted()) { host.pending_fn = jit_pending_fn; host.threaded = (const int *)&nabu_parallel; }   /* every thread has its own pending exception */
    if (init(&host) != 0) return 0;
    jit_state = 1;
    return 1;
}
#endif

/* The compiler holds a lock while it works, and asks the interpreter for fields and constants meanwhile: that can run a <clinit>, whose
 * hot methods would ask for a compilation too, and wait for that lock for ever. Methods that get hot meanwhile are tried later. */
NABU_TLS_VAR(int, interp_jit_compiling, 0)
#define interp_jit_compiling NABU_TLS(interp_jit_compiling)

/* Compiles a method to machine code, or NULL when there is no JIT or it does not understand the method. */
/* set when the process is exiting (atexit): the compiler is a Rust library whose thread locals of the main thread are gone by then */
static volatile int interp_exiting = 0;
void *nabu_jit_try_compile(nabu_interp_method_t *m) {
    if (m == NULL || m->code == NULL || m->code_len == 0 || m->is_native) return NULL;
    if (memchr(m->code, 0xc2, (size_t)m->code_len) != NULL) return NULL;   /* a synchronized block: the monitors are the interpreter's */
    /* new String(...): the interpreter swaps the placeholder object for the string that the constructor made, on its stack and in its
     * locals; compiled code cannot. A byte 0xbb that is an operand only costs the compilation of a method that could have been compiled. */
    if (m->const_pool != NULL) {
        for (int pc = 0; pc + 2 < m->code_len; pc++) {
            if (m->code[pc] != 0xbb) continue;
            int ci = (m->code[pc + 1] << 8) | m->code[pc + 2];
            if (ci > 0 && ci < m->const_pool->count && m->const_pool->entries[ci].tag == 7) {
                const char *cn = nabu_cp_class_name(m->const_pool, ci);
                if (cn != NULL && strcmp(cn, "java/lang/String") == 0) return NULL;
            }
        }
    }
#if 1   /* JIT: also on Windows */
    if (interp_exiting || !jit_load() || m->desc == NULL || m->class_name == NULL) return NULL;
    int jdk = is_jdk_class(m->class_name);
    if (m->const_pool != NULL && RLX_GET(m->const_pool->owner) != m->class_name) RLX_SET(m->const_pool->owner, m->class_name);
    if (jdk && (jit_jdk_off() || jit_set_lenient_fn == NULL)) return NULL;
    if (!jit_jdk_selected(m)) return NULL;   /* bisecting */
    if (jit_set_lenient_fn != NULL) jit_set_lenient_fn(jdk);   /* the JDK relies on the interpreter's lenient nulls: compiled code gets them too */
    interp_jit_compiling++;
    void *code = jit_compile_fn(m->code, (size_t)m->code_len, m->desc, (m->access & 0x0008) != 0, m->max_locals, m->const_pool, m,
                                  m->exc_count, m->exc_start_pc, m->exc_end_pc, m->exc_handler_pc, m->exc_type_idx);
    interp_jit_compiling--;
    if (getenv("NABU_JIT_TRACE") != NULL) fprintf(stderr, "jit: %s.%s%s %s\n", m->class_name, m->name, m->desc, code != NULL ? "compiled" : "not compiled");
    return code;
#else
    return NULL;
#endif
}

#if 1   /* JIT: also on Windows */
/* A call of a compiled method from the interpreter. */
static void *jit_invoke(nabu_interp_method_t *m, void **args, int nargs) {
    int64_t buf[68];
    const char *p = strchr(m->desc, '(');
    p = p != NULL ? p + 1 : m->desc;
    int n = 0;
    if ((m->access & 0x0008) == 0 && nargs > 0) { buf[n] = jit_pack('L', args != NULL ? args[0] : NULL); n++; }   /* this */
    for (char c; n < nargs && n < 64 && (c = jit_next_type(&p)) != 0; n++) buf[n] = jit_pack(c, args != NULL ? args[n] : NULL);
    nabu_interp_frame_t jf; memset(&jf, 0, sizeof jf);   /* the compiled code stores the pc of the instruction that may throw or call into jf.pc (after the arguments): the line of the trace */
    jf.jit_rec = &jf.pc;   /* no call of the method to itself yet */
    buf[n < 64 ? n : 64] = (int64_t)(intptr_t)&jf.pc;
    buf[(n < 64 ? n : 64) + 1] = (int64_t)(intptr_t)&jf.jit_rec;
    jf.method = m; jf.pc = -1; jf.caller = interp_cur_frame; interp_cur_frame = &jf;
    int64_t raw = ((int64_t (*)(const int64_t *))m->compiled_fn)(buf);
    interp_cur_frame = jf.caller;
    const char *rd = strchr(m->desc, ')');
    return jit_unpack(rd != NULL ? rd[1] : 'V', raw);
}
#endif

/* The Class object of a primitive type, for getstatic Integer.TYPE and its siblings (int.class). */
const char *primitive_of_wrapper(const char *cls) {
    if (strcmp(cls, "java/lang/Integer") == 0) return "int";
    if (strcmp(cls, "java/lang/Long") == 0) return "long";
    if (strcmp(cls, "java/lang/Boolean") == 0) return "boolean";
    if (strcmp(cls, "java/lang/Byte") == 0) return "byte";
    if (strcmp(cls, "java/lang/Short") == 0) return "short";
    if (strcmp(cls, "java/lang/Character") == 0) return "char";
    if (strcmp(cls, "java/lang/Float") == 0) return "float";
    if (strcmp(cls, "java/lang/Double") == 0) return "double";
    if (strcmp(cls, "java/lang/Void") == 0) return "void";
    return NULL;
}

/* Call the implementation method of a lambda or method reference with the arguments of its functional method. */
static nabu_interp_method_t *native_method_for(const char *cls, const char *name, const char *desc);
/* Whether the invoke at a constant pool index names a default method of the interface (Function.andThen, Comparator.thenComparing):
 * a lambda is not called for it, the default method runs with the lambda as `this`. */
static int invoke_is_default_method(nabu_cp *cp, int idx) {
    if (cp == NULL || idx <= 0 || idx >= cp->count) return 0;
    nabu_cp_entry *e = &cp->entries[idx];
    if ((e->tag != 10 && e->tag != 11) || e->ref_class <= 0 || e->ref_nat <= 0) return 0;
    const char *cn = nabu_cp_class_name(cp, e->ref_class);
    const char *mn = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *md = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (cn == NULL || mn == NULL || md == NULL || cn[0] == '[') return 0;
    if (strcmp(mn, "equals") == 0 || strcmp(mn, "hashCode") == 0 || strcmp(mn, "toString") == 0 || strcmp(mn, "getClass") == 0) return 0;
    nabu_classfile_load_class(cn);
    nabu_interp_method_t *t = nabu_interp_find_method(cn, mn, md);
    if (t == NULL) t = nabu_interp_resolve_in_hierarchy(cn, mn, md, 0);   /* a default of a super-interface (It extends Iterable: spliterator()) */
    return t != NULL && t->code != NULL && !t->is_native && !(t->access & 0x0008);
}

/* equals, hashCode, toString and getClass of a closure are those of the object, not a call of the lambda's one method. */
static int invoke_is_object_method(nabu_cp *cp, int idx) {
    if (cp == NULL || idx <= 0 || idx >= cp->count) return 0;
    nabu_cp_entry *e = &cp->entries[idx];
    if ((e->tag != 10 && e->tag != 11) || e->ref_nat <= 0) return 0;
    const char *mn = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *md = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (mn == NULL || md == NULL) return 0;
    return (strcmp(mn, "equals") == 0 && strcmp(md, "(Ljava/lang/Object;)Z") == 0) || (strcmp(mn, "hashCode") == 0 && strcmp(md, "()I") == 0)
        || (strcmp(mn, "toString") == 0 && strcmp(md, "()Ljava/lang/String;") == 0) || (strcmp(mn, "getClass") == 0 && strcmp(md, "()Ljava/lang/Class;") == 0);
}

static void *mh_run(void *h, void **args, int n);
static int mh_take(void *h, int avail);
/* A method reference hands a boxed number that is an object to a primitive parameter (Math::max as a BinaryOperator): its value. */
static void unbox_for_primitive_params(const char *desc, void **args, int n) {
    const char *p = desc != NULL ? strchr(desc, '(') : NULL;
    if (p == NULL) return;
    p++;
    for (int i = 0; *p != 0 && *p != ')' && i < n; i++) {
        if (*p == 'L' || *p == '[') {
            while (*p == '[') p++;
            if (*p == 'L') while (*p != 0 && *p != ';') p++;
        } else {
            char k; int64_t bits;
            if ((uintptr_t)args[i] >= 0x100000000ull && (uintptr_t)args[i] < NABU_PTR_LIMIT && nabu_interp_heap_box(args[i], &k, &bits)) args[i] = (void *)(intptr_t)bits;
        }
        if (*p != 0) p++;
    }
}
static void *call_closure(nabu_closure_t *cl, void **sam_args, int sam_params) {
    if (cl->impl_class != NULL && strcmp(cl->impl_class, "$MH") == 0) {   /* MethodHandleProxies: an interface instance that runs a method handle */
        return mh_run(cl->captured[0], sam_args, mh_take(cl->captured[0], sam_params));
    }
    int total = cl->captured_count + sam_params;
    void **args = (void **)malloc(sizeof(void *) * (total > 0 ? total : 1));
    /* Detect instance method ref. */
    int is_instance = (count_params(cl->impl_desc) + 1 == (cl->captured_count + sam_params)) && (cl->captured_count + sam_params > 0);
    if (is_instance) {
        void *receiver;
        int pi = 0;
        void **params = (void **)malloc(sizeof(void *) * (cl->captured_count + sam_params));
        if (cl->captured_count > 0) {
            receiver = cl->captured[0];
            for (int i = 1; i < cl->captured_count; i++) params[pi++] = cl->captured[i];
            for (int i = 0; i < sam_params; i++) params[pi++] = sam_args[i];
        } else {
            receiver = (sam_params > 0) ? sam_args[0] : NULL;
            for (int i = 1; i < sam_params; i++) params[pi++] = sam_args[i];
        }
        args[0] = receiver;
        for (int i = 0; i < pi; i++) args[i + 1] = params[i];
        free(params);
    } else {
        for (int i = 0; i < cl->captured_count; i++) args[i] = cl->captured[i];
        for (int i = 0; i < sam_params; i++) args[cl->captured_count + i] = sam_args[i];
    }
    unbox_for_primitive_params(cl->impl_desc, args + (is_instance ? 1 : 0), total - (is_instance ? 1 : 0));
    if (strcmp(cl->impl_name, "<init>") == 0) {   /* a constructor reference: a new object, then its <init> */
        void *obj = interp_new_object(cl->impl_class);
        void **a2 = (void **)malloc(sizeof(void *) * (size_t)(total + 1));
        a2[0] = obj;
        for (int i = 0; i < total; i++) a2[i + 1] = args[i];
        nabu_interp_method_t *init = nabu_interp_find_method(cl->impl_class, "<init>", cl->impl_desc);
        if (init == NULL) {
            void *nfi = nabu_find_native(cl->impl_class, "<init>", cl->impl_desc);
            if (nfi != NULL) {
                init = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                init->class_name = strdup(cl->impl_class); init->name = strdup("<init>"); init->desc = strdup(cl->impl_desc);
                init->is_native = 1; init->native_fn = nfi; init->max_locals = 8; init->max_stack = 8;
            }
        }
        if (init != NULL) nabu_interp_invoke(init, a2, total + 1);
        free(a2); free(args);
        return obj;
    }
    nabu_interp_method_t *target = native_method_for(cl->impl_class, cl->impl_name, cl->impl_desc);   /* a native comes before the JDK's bytecode (Integer::valueOf must not build the Integer cache) */
    if (target == NULL) target = nabu_interp_find_method(cl->impl_class, cl->impl_name, cl->impl_desc);
    if (is_instance && args[0] != NULL && target != NULL && (target->code != NULL || target->is_native) && !(target->access & 0x000A)
            && !nabu_is_proxy(args[0]) && nabu_as_closure(args[0]) == NULL) {
        /* a method reference is a virtual call: the receiver's class can override the method (PropertyDescriptor::getReadMethod on a GenericTypeAwarePropertyDescriptor) */
        const char *rt0 = interp_type_name(args[0]);
        if (rt0 != NULL && strcmp(rt0, cl->impl_class) != 0 && (!is_jdk_class(rt0) || nabu_class_is_interface(cl->impl_class))) {   /* Type::getTypeName on a Class */
            nabu_interp_method_t *t3 = nabu_interp_resolve_in_hierarchy(rt0, cl->impl_name, cl->impl_desc, 0);
            if (t3 != NULL) target = t3;
        }
    }
    if (is_instance && args[0] != NULL && (target == NULL || (target->code == NULL && !target->is_native))) {
        if (nabu_is_proxy(args[0])) {   /* EntityManagerFactory::getMetamodel on a Proxy: the call goes to its InvocationHandler */
            void *handler = nabu_proxy_handler(args[0]);
            void *methodObj = nabu_reflect_method_object(cl->impl_class, cl->impl_name, cl->impl_desc);
            int na = total - 1;
            void *argsArr = interp_array_alloc(8 + (size_t)(na > 0 ? na : 1) * sizeof(void *), 1);
            *(int *)argsArr = na;
            for (int i = 0; i < na; i++) ((void **)((char *)argsArr + 8))[i] = args[i + 1];
            const char *idesc = "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;";
            void *hr = NULL;
            nabu_closure_t *hcl = nabu_as_closure(handler);
            void *hargs[4] = { handler, args[0], methodObj, argsArr };
            if (hcl != NULL) hr = call_closure(hcl, hargs + 1, 3);
            else {
                const char *hcls = handler != NULL ? interp_type_name(handler) : NULL;
                nabu_interp_method_t *hm = hcls != NULL ? nabu_interp_resolve_in_hierarchy(hcls, "invoke", idesc, 0) : NULL;
                if (hm != NULL) hr = nabu_interp_invoke(hm, hargs, 4);
            }
            free(args);
            return hr;
        }
        nabu_closure_t *rcl = nabu_as_closure(args[0]);
        if (rcl != NULL) {   /* this::accept where this is a lambda: the abstract method of the interface runs the lambda */
            void *r2 = call_closure(rcl, args + 1, total - 1);
            free(args);
            return r2;
        }
        const char *rt = interp_type_name(args[0]);   /* an interface method: the receiver's class decides */
        if (rt != NULL) { nabu_interp_method_t *t2 = nabu_interp_resolve_in_hierarchy(rt, cl->impl_name, cl->impl_desc, 0); if (t2 != NULL) target = t2; }
    }
    if (target == NULL) {
        void *nf = nabu_find_native(cl->impl_class, cl->impl_name, cl->impl_desc);
        if (nf != NULL) {
            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
            nm->class_name = strdup(cl->impl_class);
            nm->name = strdup(cl->impl_name);
            nm->desc = strdup(cl->impl_desc);
            nm->is_native = 1;
            nm->native_fn = nf;
            nm->max_locals = 8; nm->max_stack = 8;
            target = nm;
        }
    }
        if (target == NULL) {   /* a JDK class that is not loaded yet, or a method of a superclass */
            nabu_classfile_load_class(cl->impl_class);
            target = nabu_interp_resolve_in_hierarchy(cl->impl_class, cl->impl_name, cl->impl_desc, 0);
        }
    void *r = NULL;
    if (target != NULL) {
        r = nabu_interp_invoke(target, args, total);
    } else {
        fprintf(stderr, "interp: closure impl not found %s.%s%s\n", cl->impl_class, cl->impl_name, cl->impl_desc);
    }
    free(args);
    return r;
}

/* run() of a Runnable object or lambda (the action of a Cleaner). */
void nabu_interp_run_runnable(void *r) {
    if (r == NULL) return;
    nabu_closure_t *cl = nabu_as_closure(r);
    if (cl != NULL) { call_closure(cl, NULL, 0); return; }
    const char *rt = interp_type_name(r);
    nabu_interp_method_t *m = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, "run", "()V", 0) : NULL;
    if (m != NULL) { void *a[1] = { r }; nabu_interp_invoke(m, a, 1); }
}

/* The arguments of a call into the local variables of the frame. A long or double parameter takes two local variable slots
 * in the numbering of the bytecode (lload_0, then iload_2 for the next parameter); the arguments themselves come one per
 * value, the receiver first. */
static void place_args(nabu_interp_frame_t *f, nabu_interp_method_t *m, void **args, int nargs) {
    if (args == NULL) return;
    const char *p = m->desc != NULL ? strchr(m->desc, '(') : NULL;
    if (p == NULL) {
        for (int i = 0; i < nargs && i < f->locals_cap; i++) f->locals[i] = args[i];
        return;
    }
    p++;
    int slot = 0, ai = 0;
    if ((m->access & 0x0008) == 0 && nargs > 0) {
        if (slot < f->locals_cap) f->locals[slot] = args[0];
        slot++;
        ai++;
    }
    while (*p != 0 && *p != ')' && ai < nargs) {
        const int wide = *p == 'J' || *p == 'D';
        if (*p == 'L') {
            while (*p != 0 && *p != ';') p++;
            if (*p == ';') p++;
        } else if (*p == '[') {
            while (*p == '[') p++;
            if (*p == 'L') { while (*p != 0 && *p != ';') p++; if (*p == ';') p++; }
            else if (*p != 0) p++;
        } else {
            p++;
        }
        if (slot < f->locals_cap) f->locals[slot] = args[ai];
        slot += wide ? 2 : 1;
        ai++;
    }
}

/* A method with a branch backwards (a loop) is compiled at its first call: it may be called once and run for a long time. */
static int has_loop(nabu_interp_method_t *m) {
    if (m->code == NULL) return 0;
    for (int i = 0; i + 2 < (int)m->code_len; i++) {
        unsigned char op = m->code[i];
        if (((op >= 0x99 && op <= 0xa7) || op == 0xc6 || op == 0xc7) && m->code[i + 1] >= 0x80) return 1;
    }
    return 0;
}

/* ---- Text of values, as Java prints them ---- */

/* The shortest decimal digits that read back as the same double (float when is_float): digits without a point, and the
 * decimal exponent of the first digit. */
static int shortest_digits(double v, int is_float, char *digits, int *exp10) {
    char buf[64];
    int prec;
    for (prec = 1; prec <= 17; prec++) {
        snprintf(buf, sizeof buf, "%.*e", prec - 1, v);
        if (is_float ? (strtof(buf, NULL) == (float)v) : (strtod(buf, NULL) == v)) break;
    }
    if (prec > 17) prec = 17;
    if (prec == 1) {   /* the JDK renders at least two digits: the two nearest, where they give v back (MIN_VALUE is 4.9E-324) */
        snprintf(buf, sizeof buf, "%.1e", v);
        if (is_float ? (strtof(buf, NULL) == (float)v) : (strtod(buf, NULL) == v)) prec = 2;
    }
    snprintf(buf, sizeof buf, "%.*e", prec - 1, v);
    char *e = strchr(buf, 'e');
    *exp10 = e != NULL ? atoi(e + 1) : 0;
    int n = 0;
    for (char *p = buf; p != e && *p; p++) if (*p >= '0' && *p <= '9') digits[n++] = *p;
    while (n > 1 && digits[n - 1] == '0') n--;
    digits[n] = 0;
    return n;
}

/* Double.toString / Float.toString: 2.5, 5.0, 1.0E10, 1.234E-5, NaN, Infinity. Returns a malloc'd string. */
static char *java_fp_to_string(double v, int is_float) {
    char out[64];
    if (v != v) return strdup("NaN");
    if (v == 1.0 / 0.0) return strdup("Infinity");
    if (v == -1.0 / 0.0) return strdup("-Infinity");
    if (v == 0.0) return strdup(signbit(v) ? "-0.0" : "0.0");
    char digits[32];
    int e10;
    int nd = shortest_digits(fabs(v), is_float, digits, &e10);
    char *o = out;
    if (v < 0) *o++ = '-';
    if (e10 >= -3 && e10 < 7) {
        if (e10 >= 0) {
            for (int i = 0; i <= e10; i++) *o++ = i < nd ? digits[i] : '0';
            *o++ = '.';
            if (nd > e10 + 1) for (int i = e10 + 1; i < nd; i++) *o++ = digits[i];
            else *o++ = '0';
        } else {
            *o++ = '0'; *o++ = '.';
            for (int i = 0; i < -e10 - 1; i++) *o++ = '0';
            for (int i = 0; i < nd; i++) *o++ = digits[i];
        }
        *o = 0;
    } else {
        *o++ = digits[0]; *o++ = '.';
        if (nd > 1) for (int i = 1; i < nd; i++) *o++ = digits[i];
        else *o++ = '0';
        snprintf(o, 16, "E%d", e10);
    }
    return strdup(out);
}

char *nabu_interp_double_to_string(double v) { return java_fp_to_string(v, 0); }
char *nabu_interp_float_to_string(float v) { return java_fp_to_string((double)v, 1); }

/* String.valueOf(Object) for the objects of the interpreter: null, boxes, an object with a toString() (found from its class
 * upwards), a String (a char *). Returns a malloc'd string, never NULL. */
/* The toString, equals and hashCode of an object of the program, called by a native (a concatenation, String.valueOf, a builder, format,
 * Objects.equals): the Java code may give its turn up. The native keeps what it has on its own stack, so another thread can run in between. */
static void *invoke_callback(nabu_interp_method_t *t, void **args, int nargs) {
    int saved = interp_native_depth;
    interp_native_depth = 0;
    void *r = nabu_interp_invoke(t, args, nargs);
    interp_native_depth = saved;
    return r;
}
char *nabu_interp_object_to_string(void *av) {
    if (av == NULL) return strdup("null");
    if (nabu_box_kind(av)) { char bb[8]; return strdup(nabu_box_text(av, bb)); }
    if ((uintptr_t)av < 0x100000000ull || (uintptr_t)av >= NABU_PTR_LIMIT) {   /* a boxed number is its value */
        char num[32];
        int64_t lv = (int64_t)(intptr_t)av;
        if (lv >= -2147483648L && lv <= 2147483647L) snprintf(num, sizeof num, "%d", (int)lv); else snprintf(num, sizeof num, "%lld", lv);
        return strdup(num);
    }
    {   /* an array: its class and identity */
        const char *ad = nabu_interp_array_desc(av);
        if (ad != NULL) {
            char buf[256];
            snprintf(buf, sizeof buf, "%s@%x", ad, (unsigned)(((uintptr_t)av >> 4) & 0xffffff));
            for (char *q = buf; *q && *q != '@'; q++) if (*q == '/') *q = '.';
            return strdup(buf);
        }
    }
    if (nabu_as_closure(av) == NULL) {
        char *sb = nabu_interp_sb_text(av);
        if (sb != NULL) return strdup(sb);   /* a StringBuilder of the natives */
        char *num = nabu_interp_number_text(av);
        if (num != NULL) return num;
        const char *rt = interp_type_name(av);
        if (rt != NULL) {
            nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, "toString", "()Ljava/lang/String;", 0);
            if (t != NULL && (t->code != NULL || (t->is_native && strcmp(t->class_name, "java/lang/Object") != 0))) {
                void *args[1] = { av };
                void *r = invoke_callback(t, args, 1);
                if (r != NULL && (uintptr_t)r >= (1 << 20)) return strdup((const char *)r);
            }
            char buf[256];
            snprintf(buf, sizeof buf, "%s@%x", rt, (unsigned)(((uintptr_t)av >> 4) & 0xffffff));
            for (char *q = buf; *q && *q != '@'; q++) if (*q == '/') *q = '.';
            return strdup(buf);
        }
        /* a pointer in the heap range that is no object, box or closure is a String (a char *), also one that starts with a
         * control character such as "\n" or a tab: a number never looks like this, those are raw or heap boxes (above) */
        return strdup((const char *)av);
    }
    char tmp[32];
    snprintf(tmp, sizeof tmp, "%d", (int)(intptr_t)av);
    return strdup(tmp);
}

void *nabu_interp_new_object(const char *cname) { return interp_new_object(cname); }
void nabu_interp_ensure_clinit(const char *cls) { ensure_clinit(cls); }

/* hashCode() of any value of the interpreter: a String (a char *), a box, an object with its own hashCode(), else its address. */
/* a.equals(b) for an object of the interpreter whose class has its own equals(); -1 when it has none (identity then). */
int nabu_interp_call_equals(void *a, void *b) {
    if (a == NULL || (uintptr_t)a < 0x100000000ull || (uintptr_t)a >= NABU_PTR_LIMIT) return -1;
    const char *rt = interp_type_name(a);
    if (rt == NULL) return -1;
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, "equals", "(Ljava/lang/Object;)Z", 0);
    if (t == NULL || strcmp(t->class_name, "java/lang/Object") == 0 || !(t->code != NULL || t->is_native)) return -1;   /* Object.equals is the native we come from: no recursion */
    /* the equals() of a class that calls super.equals() reaches Object.equals (this native) again for the same pair: identity then */
    static __thread void *active_a, *active_b;
    if (active_a == a && active_b == b) return -1;
    void *sa = active_a, *sb = active_b; active_a = a; active_b = b;
    void *x[2] = { a, b };
    int r = ((int)(intptr_t)invoke_callback(t, x, 2)) != 0;
    active_a = sa; active_b = sb;
    return r;
}

int nabu_interp_hash_code(void *v) {
    if (v == NULL) return 0;
    if (nabu_box_kind(v) == 3) return 0;
    if (nabu_box_kind(v) == 2) return (int)((uintptr_t)v & 0xffff);
    if (nabu_box_kind(v) >= 4) return (int)(intptr_t)nabu_unbox(v);   /* a Byte or Short hashes as its value */
    if (nabu_box_kind(v)) { char bb[8]; const char *t = nabu_box_text(v, bb); return strcmp(t, "true") == 0 ? 1231 : strcmp(t, "false") == 0 ? 1237 : (int)(intptr_t)v; }
    if ((uintptr_t)v < 0x100000000ull || (uintptr_t)v >= NABU_PTR_LIMIT) return (int)(intptr_t)v;   /* an identity boxed int */
    { char k; int64_t b; if (nabu_interp_heap_box(v, &k, &b)) return k == 'F' || k == 'I' ? (int)b : (int)(b ^ ((uint64_t)b >> 32)); }
    if (nabu_interp_array_desc(v) != NULL) return (int)(((uintptr_t)v >> 4) & 0x7fffffff);   /* an array: its identity */
    const char *rt = interp_type_name(v);
    if (rt != NULL) {
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, "hashCode", "()I", 0);
        if (t != NULL && (t->code != NULL || (t->is_native && strcmp(t->class_name, "java/lang/Object") != 0))) { void *a[1] = { v }; return (int)(intptr_t)invoke_callback(t, a, 1); }
        return (int)(((uintptr_t)v >> 4) & 0x7fffffff);
    }
    return nabu_classfile_string_hash((const char *)v);   /* a String: over its UTF-16 units */
}

/* Whether a class is the named one, a subclass of it or implements it. */
static int class_is_a(const char *cls, const char *target, int depth) {
    if (cls == NULL || depth > 40) return 0;
    if (strcmp(cls, target) == 0) return 1;
    if (class_is_a(nabu_class_super_name(cls), target, depth + 1)) return 1;
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) if (class_is_a(ifs[i], target, depth + 1)) return 1;
    return 0;
}

int nabu_interp_class_is_a(const char *cls, const char *target) { return class_is_a(cls, target, 0); }

/* Whether an exception is an instance of a catch type: the registered type chain, then the class hierarchy. */
static int exception_is(void *exc, const char *tname) {
    if (exc == NULL || tname == NULL) return 0;
    for (nabu_type_info *cur = ((nabu_object *)exc)->type; cur != NULL; cur = cur->super_type)
        if (cur->name && strcmp(cur->name, tname) == 0) return 1;
    const char *rt = interp_type_name(exc);
    return rt != NULL && class_is_a(rt, tname, 0);
}

/* instanceof for the objects of the interpreter, its closures and its Strings (a char *). */
/* Is an array of class `from` ("[Ljava/lang/String;") an instance of the array class `to` ("[Ljava/lang/Object;")? */
static int array_desc_assignable(const char *from, const char *to) {
    if (strcmp(from, to) == 0) return 1;
    if (from[0] != '[' || to[0] != '[') return 0;
    from++; to++;
    if (*to == '[') return *from == '[' ? array_desc_assignable(from, to) : 0;
    if (*to != 'L' || (*from != 'L' && *from != '[')) return 0;
    char tn[256]; snprintf(tn, sizeof tn, "%s", to + 1); char *semi = strchr(tn, ';'); if (semi) *semi = 0;
    if (strcmp(tn, "java/lang/Object") == 0) return 1;
    if (*from == '[') return 0;
    char fn[256]; snprintf(fn, sizeof fn, "%s", from + 1); semi = strchr(fn, ';'); if (semi) *semi = 0;
    return class_is_a(fn, tn, 0);
}

static void interp_throw_negsize(int n) { char m[24]; snprintf(m, sizeof m, "%d", n); nabu_interp_throw_msg("java/lang/NegativeArraySizeException", "java/lang/RuntimeException", m); }
static int interp_is_box_class(const char *c) {
    return strncmp(c, "java/lang/", 10) == 0 && (strcmp(c + 10, "Integer") == 0 || strcmp(c + 10, "Long") == 0 || strcmp(c + 10, "Double") == 0 || strcmp(c + 10, "Float") == 0
        || strcmp(c + 10, "Short") == 0 || strcmp(c + 10, "Byte") == 0 || strcmp(c + 10, "Boolean") == 0 || strcmp(c + 10, "Character") == 0 || strcmp(c + 10, "Number") == 0);
}
static int interp_cast_check(void) { static int on = -1; if (on < 0) on = getenv("NABU_NO_CAST_CHECK") == NULL; return on; }
/* The class of a value for checkcast, or NULL when it cannot be told for sure (null, arrays, lambdas, proxies, a raw number that could be a Short or Byte). */
static const char *interp_cast_source(void *obj) {
    { const char *ad = nabu_interp_array_desc(obj); if (ad != NULL) return ad; }
    if (nabu_is_proxy(obj) || nabu_as_closure(obj) != NULL) return NULL;
    const char *rt = interp_type_name(obj);
    if (rt != NULL) return strcmp(rt, "java/io/PrintStream") == 0 ? NULL : rt;
    switch (nabu_box_kind(obj)) { case 1: return "java/lang/Boolean"; case 2: return "java/lang/Character"; case 4: return "java/lang/Byte"; case 5: return "java/lang/Short"; case 3: return "java/lang/Integer"; default: break; }
    if (nabu_is_known_string(obj)) return "java/lang/String";
    return NULL;
}
/* The class of a value that is no object of the interpreter, once it is known to be no tagged box: a raw number is an Integer and any
 * other pointer without a type is a plain C string. NULL for the rest. An array without a type id looks like a string too, so this is
 * only for asking about classes that neither is an instance of. */
static int interp_is_interned(const char *p);
static const char *interp_unboxed_class(void *obj) {
    uintptr_t u = (uintptr_t)obj;
    if (u < 0x100000000ull || u >= 0xffffffff80000000ull) return "java/lang/Integer";
    if (u < NABU_PTR_LIMIT && !nabu_is_proxy(obj) && nabu_as_closure(obj) == NULL && nabu_interp_array_desc(obj) == NULL && interp_type_name(obj) == NULL) return "java/lang/String";
    return NULL;
}
/* Is a String or an Integer, whose classes need not be loaded, an instance of `to`? */
static int interp_unboxed_fits(const char *from, const char *to) {
    if (strcmp(to, from) == 0 || strcmp(to, "java/lang/Object") == 0 || strcmp(to, "java/lang/Comparable") == 0 || strcmp(to, "java/io/Serializable") == 0
            || strcmp(to, "java/lang/constant/Constable") == 0 || strcmp(to, "java/lang/constant/ConstantDesc") == 0) return 1;
    return strcmp(from, "java/lang/String") == 0 ? strcmp(to, "java/lang/CharSequence") == 0 : strcmp(to, "java/lang/Number") == 0;
}
static const char *interp_cce_module(const char *c, char *buf, size_t n) {
    int jdk = c[0] == '[' || strncmp(c, "java/", 5) == 0 || strncmp(c, "javax/", 6) == 0 || strncmp(c, "jdk/", 4) == 0 || strncmp(c, "sun/", 4) == 0;
    snprintf(buf, n, "%s", jdk ? "module java.base of loader 'bootstrap'" : "unnamed module of loader 'app'");
    return buf;
}
static void interp_throw_cce(const char *from, const char *to) {
    char a[300], b[300], ma[80], mb[80], msg[1000];
    snprintf(a, sizeof a, "%s", from); snprintf(b, sizeof b, "%s", to);
    for (char *q = a; *q; q++) if (*q == '/') *q = '.';
    for (char *q = b; *q; q++) if (*q == '/') *q = '.';
    interp_cce_module(from, ma, sizeof ma); interp_cce_module(to, mb, sizeof mb);
    if (strcmp(ma, mb) == 0) snprintf(msg, sizeof msg, "class %s cannot be cast to class %s (%s and %s are in %s)", a, b, a, b, ma);
    else snprintf(msg, sizeof msg, "class %s cannot be cast to class %s (%s is in %s; %s is in %s)", a, b, a, ma, b, mb);
    nabu_interp_throw_msg("java/lang/ClassCastException", "java/lang/RuntimeException", msg);
}

int interp_instanceof(void *obj, const char *cname) {
    if (obj == NULL || cname == NULL) return 0;
    if (strcmp(cname, "java/lang/Object") == 0) return 1;
    {   /* an array: only the array classes it fits, Cloneable and Serializable */
        const char *ad = nabu_interp_array_desc(obj);
        if (ad != NULL) return cname[0] == '[' ? array_desc_assignable(ad, cname) : (strcmp(cname, "java/lang/Cloneable") == 0 || strcmp(cname, "java/io/Serializable") == 0);
    }
    if (nabu_is_proxy(obj)) return nabu_proxy_instanceof(obj, cname);   /* a Proxy: the interfaces it was made for */
    {   /* a lambda is an instance of its functional interface (and of what that extends), not of every other class: ObjectUtils.unwrapOptional asks it for Optional */
        nabu_closure_t *cl = nabu_as_closure(obj);
        if (cl != NULL) return cl->iface == NULL || strcmp(cname, "java/io/Serializable") == 0 || class_is_a(cl->iface, cname, 0);
    }
    const char *rt = interp_type_name(obj);
    if (rt != NULL) return class_is_a(rt, cname, 0);
    {   /* a tagged Boolean, Character, Byte or Short */
        int bk = nabu_box_kind(obj);
        const char *bt = bk == 1 ? "java/lang/Boolean" : bk == 2 ? "java/lang/Character" : bk == 3 ? "java/lang/Integer" : bk == 4 ? "java/lang/Byte" : bk == 5 ? "java/lang/Short" : NULL;   /* kind 3: the tagged zero, an Integer */
        if (bk == 3) return class_is_a("java/lang/Integer", cname, 0);   /* the zero of an Integer */
        if (bt != NULL) return class_is_a(bt, cname, 0);
    }
    {   /* a raw boxed number (an Integer, or a Short or Byte that was not boxed by valueOf): counts as an Integer */
        uintptr_t u = (uintptr_t)obj;
        if (u < 0x100000000ull || u >= 0xffffffff80000000ull)
            return strcmp(cname, "java/lang/Integer") == 0 || strcmp(cname, "java/lang/Number") == 0
                    || strcmp(cname, "java/lang/Comparable") == 0 || strcmp(cname, "java/io/Serializable") == 0;
    }
    if (nabu_is_known_string(obj) || (uintptr_t)obj > 0x10000) {
        /* a String of the interpreter is a plain char *: only its own types */
        return strcmp(cname, "java/lang/String") == 0 || strcmp(cname, "java/lang/CharSequence") == 0 || strcmp(cname, "java/lang/Comparable") == 0;
    }
    return 0;
}

/* aastore into an array of a class: a value that is not an instance of the component class is an ArrayStoreException (pending after the
 * call returns 1). Only values whose class is known are checked: a raw boxed number could be an Integer, Long, Short or Byte, and
 * a C string is told from other pointers only by the checks of instanceof. */
static int interp_array_store_bad(void *arr, void *val, int program) {
    const char *ad = nabu_interp_array_desc(arr);
    if (ad == NULL || ad[1] != 'L') return 0;
    char cn[256]; snprintf(cn, sizeof cn, "%s", ad + 2);
    char *semi = strchr(cn, ';'); if (semi) *semi = 0;
    if (strcmp(cn, "java/lang/Object") == 0) return 0;
    const char *vt = NULL;
    int bk = nabu_box_kind(val);
    const char *ad_val = program && bk == 0 ? nabu_interp_array_desc(val) : NULL;
    const char *plain = program && bk == 0 && ad_val == NULL ? interp_unboxed_class(val) : program && bk == 3 ? "java/lang/Integer" : NULL;
    if (ad_val != NULL) {
        if (interp_instanceof(val, cn)) return 0;
        vt = ad_val;
    } else if (plain != NULL) {
        if (interp_unboxed_fits(plain, cn)) return 0;
        vt = plain;
    } else if (bk == 1) vt = "java/lang/Boolean";
    else if (bk == 2) vt = "java/lang/Character";
    else if (bk == 4) vt = "java/lang/Byte";
    else if (bk == 5) vt = "java/lang/Short";
    else if (bk == 3 || ((uintptr_t)val < 0x100000000ull)) vt = (strncmp(cn, "java/", 5) == 0 && strcmp(cn, "java/lang/String") != 0) ? NULL : "java/lang/Integer";   /* a raw number: only a class that is no box can tell */
    else vt = interp_type_name(val);
    if (vt == NULL || nabu_as_closure(val) != NULL) return 0;
    if (ad_val == NULL && plain == NULL && class_is_a(vt, cn, 0)) return 0;
    void *exc = nabu_interp_new_object("java/lang/ArrayStoreException");
    if (exc == NULL) return 0;
    int fi = nabu_interp_field_index("java/lang/Throwable", "detailMessage");
    if (fi >= 0) {
        char *msg = strdup(vt); for (char *q = msg; *q; q++) if (*q == '/') *q = '.';
        ((void **)((char *)exc + sizeof(nabu_object)))[fi] = msg;
    }
    interp_pending_exception = exc;
    return 1;
}

/* ---- Which stack entries are long or double ----
 * The interpreter stack has one slot per value, so pop2, dup_x2, dup2, dup2_x1 and dup2_x2 must know whether the values on top are
 * of the wide kind (long, double). That is a property of the bytecode, found once per method by following every path and keeping
 * only the kind of each entry: for these instructions the mask has bit i set when entry i from the top is wide. */

#define WIDE_MAX_STACK 256

static int desc_return_wide(const char *desc) {
    const char *r = desc != NULL ? strchr(desc, ')') : NULL;
    return r != NULL && (r[1] == 'J' || r[1] == 'D');
}
static int desc_return_void(const char *desc) {
    const char *r = desc != NULL ? strchr(desc, ')') : NULL;
    return r != NULL && r[1] == 'V';
}

/* The effect of one instruction on the kinds of the stack (1 normal, 2 wide); returns the length of the instruction, or 0 when
 * it is not known. next[] gets the successors (up to 2 + switch targets are handled by the caller through `*jumps`). */
#define WIDE_SUCC_DROP 0x40000000   /* a successor whose stack lacks the top entry (the code after a jsr) */
static int wide_effect(nabu_interp_method_t *m, int pc, unsigned char *st, int *sp, int *succ, int *nsucc, unsigned char *masks) {
    const unsigned char *c = m->code;
    int op = c[pc];
    int len = 1;
    *nsucc = 0;
#define PUSH1() do { st[(*sp)++] = 1; } while (0)
#define PUSH2() do { st[(*sp)++] = 2; } while (0)
#define POP(n) do { *sp -= (n); if (*sp < 0) return 0; } while (0)
    int top = *sp;
    switch (op) {
        case 0x00: break;
        case 0x01: case 0x02: case 0x03: case 0x04: case 0x05: case 0x06: case 0x07: case 0x08: PUSH1(); break;
        case 0x09: case 0x0a: PUSH2(); break;
        case 0x0b: case 0x0c: case 0x0d: PUSH1(); break;
        case 0x0e: case 0x0f: PUSH2(); break;
        case 0x10: len = 2; PUSH1(); break;
        case 0x11: len = 3; PUSH1(); break;
        case 0x12: len = 2; PUSH1(); break;
        case 0x13: len = 3; PUSH1(); break;
        case 0x14: len = 3; PUSH2(); break;
        case 0x15: case 0x17: case 0x19: len = 2; PUSH1(); break;
        case 0x16: case 0x18: len = 2; PUSH2(); break;
        case 0x1a: case 0x1b: case 0x1c: case 0x1d: PUSH1(); break;
        case 0x1e: case 0x1f: case 0x20: case 0x21: PUSH2(); break;
        case 0x22: case 0x23: case 0x24: case 0x25: PUSH1(); break;
        case 0x26: case 0x27: case 0x28: case 0x29: PUSH2(); break;
        case 0x2a: case 0x2b: case 0x2c: case 0x2d: PUSH1(); break;
        case 0x2e: case 0x30: case 0x32: case 0x33: case 0x34: case 0x35: POP(2); PUSH1(); break;
        case 0x2f: case 0x31: POP(2); PUSH2(); break;
        case 0x36: case 0x37: case 0x38: case 0x39: case 0x3a: len = 2; POP(1); break;
        case 0x3b: case 0x3c: case 0x3d: case 0x3e: case 0x3f: case 0x40: case 0x41: case 0x42: case 0x43: case 0x44: case 0x45: case 0x46:
        case 0x47: case 0x48: case 0x49: case 0x4a: case 0x4b: case 0x4c: case 0x4d: case 0x4e: POP(1); break;   /* istore_0 .. astore_3 */
        case 0x4f: case 0x50: case 0x51: case 0x52: case 0x53: case 0x54: case 0x55: case 0x56: POP(3); break;
        case 0x57: POP(1); break;
        case 0x58: case 0x5a: case 0x5b: case 0x5c: case 0x5d: case 0x5e: {
            /* the kinds of the top entries, for the interpreter */
            unsigned char mk = 0;
            for (int i = 0; i < 4 && i < top; i++) if (st[top - 1 - i] == 2) mk |= (unsigned char)(1u << i);
            masks[pc] = mk;
            int v1w = top > 0 && st[top - 1] == 2, v2w = top > 1 && st[top - 2] == 2, v3w = top > 2 && st[top - 3] == 2;
            unsigned char a = top > 0 ? st[top - 1] : 1, b = top > 1 ? st[top - 2] : 1, cc = top > 2 ? st[top - 3] : 1, d = top > 3 ? st[top - 4] : 1;
            if (op == 0x58) { if (v1w) POP(1); else POP(2); }
            else if (op == 0x5a) { POP(2); st[(*sp)++] = a; st[(*sp)++] = b; st[(*sp)++] = a; }
            else if (op == 0x5b) {   /* dup_x2 */
                if (v2w) { POP(2); st[(*sp)++] = a; st[(*sp)++] = b; st[(*sp)++] = a; }
                else { POP(3); st[(*sp)++] = a; st[(*sp)++] = cc; st[(*sp)++] = b; st[(*sp)++] = a; }
            } else if (op == 0x5c) {   /* dup2 */
                if (v1w) { st[(*sp)++] = a; } else { st[(*sp)++] = b; st[(*sp)++] = a; }
            } else if (op == 0x5d) {   /* dup2_x1 */
                if (v1w) { POP(2); st[(*sp)++] = a; st[(*sp)++] = b; st[(*sp)++] = a; }
                else { POP(3); st[(*sp)++] = b; st[(*sp)++] = a; st[(*sp)++] = cc; st[(*sp)++] = b; st[(*sp)++] = a; }
            } else {   /* dup2_x2 */
                if (v1w && v2w) { POP(2); st[(*sp)++] = a; st[(*sp)++] = b; st[(*sp)++] = a; }
                else if (v1w && !v2w) { POP(3); st[(*sp)++] = a; st[(*sp)++] = cc; st[(*sp)++] = b; st[(*sp)++] = a; }
                else if (!v1w && v3w) { POP(3); st[(*sp)++] = b; st[(*sp)++] = a; st[(*sp)++] = cc; st[(*sp)++] = b; st[(*sp)++] = a; }
                else { POP(4); st[(*sp)++] = b; st[(*sp)++] = a; st[(*sp)++] = d; st[(*sp)++] = cc; st[(*sp)++] = b; st[(*sp)++] = a; }
            }
            break;
        }
        case 0x59: if (top < 1) return 0; st[(*sp)++] = st[top - 1]; break;
        case 0x5f: if (top < 2) return 0; { unsigned char t = st[top - 1]; st[top - 1] = st[top - 2]; st[top - 2] = t; } break;
        case 0x84: len = 3; break;
        case 0x85: POP(1); PUSH2(); break;
        case 0x86: POP(1); PUSH1(); break;
        case 0x87: POP(1); PUSH2(); break;
        case 0x88: case 0x89: POP(1); PUSH1(); break;
        case 0x8a: POP(1); PUSH2(); break;
        case 0x8b: POP(1); PUSH1(); break;
        case 0x8c: case 0x8d: POP(1); PUSH2(); break;
        case 0x8e: POP(1); PUSH1(); break;
        case 0x8f: POP(1); PUSH2(); break;
        case 0x90: case 0x91: case 0x92: case 0x93: POP(1); PUSH1(); break;
        case 0x94: case 0x95: case 0x96: case 0x97: case 0x98: POP(2); PUSH1(); break;
        case 0x74: case 0x76: case 0x75: case 0x77: break;   /* neg keeps the kind */
        default:
            if (op >= 0x60 && op <= 0x73) { int kind = (op - 0x60) & 3; POP(2); if (kind == 1 || kind == 3) PUSH2(); else PUSH1(); }   /* i l f d */
            else if (op >= 0x78 && op <= 0x7d) { POP(2); if ((op - 0x78) & 1) PUSH2(); else PUSH1(); }                             /* shifts: i l */
            else if (op >= 0x7e && op <= 0x83) { POP(2); if ((op - 0x7e) & 1) PUSH2(); else PUSH1(); }                             /* and or xor */
            else if ((op >= 0x99 && op <= 0x9e) || op == 0xc6 || op == 0xc7) {
                len = 3; POP(1);
                succ[(*nsucc)++] = pc + (int16_t)((c[pc + 1] << 8) | c[pc + 2]);
                succ[(*nsucc)++] = pc + 3;
                return len;
            } else if ((op >= 0x9f && op <= 0xa6)) {
                len = 3; POP(2);
                succ[(*nsucc)++] = pc + (int16_t)((c[pc + 1] << 8) | c[pc + 2]);
                succ[(*nsucc)++] = pc + 3;
                return len;
            } else if (op == 0xa7) {
                succ[(*nsucc)++] = pc + (int16_t)((c[pc + 1] << 8) | c[pc + 2]);
                return 3;
            } else if (op == 0xa8 || op == 0xc9) {   /* jsr, jsr_w: the subroutine starts with the return address on the stack; the code after the call has the stack as before it */
                int wide_jsr = op == 0xc9;
                int off = wide_jsr ? (int32_t)(((uint32_t)c[pc + 1] << 24) | ((uint32_t)c[pc + 2] << 16) | ((uint32_t)c[pc + 3] << 8) | c[pc + 4]) : (int16_t)((c[pc + 1] << 8) | c[pc + 2]);
                len = wide_jsr ? 5 : 3;
                PUSH1();
                succ[(*nsucc)++] = pc + off;
                succ[(*nsucc)++] = (pc + len) | WIDE_SUCC_DROP;
                return len;
            } else if (op == 0xa9) {   /* ret: goes where its jsr came from (explored from the jsr) */
                return 0;
            } else if (op == 0xc8) {
                succ[(*nsucc)++] = pc + (int32_t)(((uint32_t)c[pc + 1] << 24) | ((uint32_t)c[pc + 2] << 16) | ((uint32_t)c[pc + 3] << 8) | c[pc + 4]);
                return 5;
            } else if (op == 0xaa || op == 0xab) {
                POP(1);
                int p = pc + 1;
                while (p % 4 != 0) p++;
#define RD4(q) ((int32_t)(((uint32_t)c[q] << 24) | ((uint32_t)c[(q) + 1] << 16) | ((uint32_t)c[(q) + 2] << 8) | c[(q) + 3]))
                int def = RD4(p); p += 4;
                succ[(*nsucc)++] = pc + def;
                if (op == 0xaa) {
                    int lo = RD4(p), hi = RD4(p + 4); p += 8;
                    for (int i = 0; i <= hi - lo && *nsucc < 60; i++, p += 4) succ[(*nsucc)++] = pc + RD4(p);
                } else {
                    int np = RD4(p); p += 4;
                    for (int i = 0; i < np && *nsucc < 60; i++, p += 8) succ[(*nsucc)++] = pc + RD4(p + 4);
                }
                return p - pc;
            } else if (op >= 0xac && op <= 0xb1) {
                return op == 0xb1 ? 1 : 1;   /* a return: no successor */
            } else if (op == 0xb2 || op == 0xb3 || op == 0xb4 || op == 0xb5) {
                len = 3;
                int idx = (c[pc + 1] << 8) | c[pc + 2];
                int w = 0;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count && m->const_pool->entries[idx].ref_nat > 0) {
                    const char *fd = nabu_cp_utf8(m->const_pool, m->const_pool->entries[m->const_pool->entries[idx].ref_nat].nat_desc);
                    w = fd != NULL && (fd[0] == 'J' || fd[0] == 'D');
                }
                if (op == 0xb2) { if (w) PUSH2(); else PUSH1(); }
                else if (op == 0xb3) POP(1);
                else if (op == 0xb4) { POP(1); if (w) PUSH2(); else PUSH1(); }
                else POP(2);
            } else if (op >= 0xb6 && op <= 0xba) {
                len = (op == 0xb9 || op == 0xba) ? 5 : 3;
                int idx = (c[pc + 1] << 8) | c[pc + 2];
                const char *md = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count && m->const_pool->entries[idx].ref_nat > 0)
                    md = nabu_cp_utf8(m->const_pool, m->const_pool->entries[m->const_pool->entries[idx].ref_nat].nat_desc);
                if (md == NULL) return 0;
                POP(count_params(md) + (op == 0xb8 || op == 0xba ? 0 : 1));
                if (!desc_return_void(md)) { if (desc_return_wide(md)) PUSH2(); else PUSH1(); }
            } else if (op == 0xbb) { len = 3; PUSH1(); }
            else if (op == 0xbc) { len = 2; POP(1); PUSH1(); }
            else if (op == 0xbd) { len = 3; POP(1); PUSH1(); }
            else if (op == 0xbe) { POP(1); PUSH1(); }
            else if (op == 0xbf) { return 1; }
            else if (op == 0xc0) { len = 3; }
            else if (op == 0xc1) { len = 3; POP(1); PUSH1(); }
            else if (op == 0xc2 || op == 0xc3) { POP(1); }
            else if (op == 0xc4) {
                int wop = c[pc + 1];
                len = wop == 0x84 ? 6 : 4;
                if (wop == 0x16 || wop == 0x18) PUSH2();
                else if (wop >= 0x15 && wop <= 0x19) PUSH1();
                else if (wop >= 0x36 && wop <= 0x3a) POP(1);
            } else if (op == 0xc5) { len = 4; POP(c[pc + 3]); PUSH1(); }
            else return 0;
    }
    succ[(*nsucc)++] = pc + len;
    return len;
#undef PUSH1
#undef PUSH2
#undef POP
}

/* The kinds of the top stack entries at each pop2/dup instruction of a method: masks[pc]. Computed once; NULL-free (zeros) when the
 * analysis does not understand the method, in which case the instructions behave as for ints. */
static unsigned char *wide_masks_compute(nabu_interp_method_t *m);
static unsigned char *wide_masks_of(nabu_interp_method_t *m) {   /* filled in completely before it is published (two threads may both compute it) */
    unsigned char *r = __atomic_load_n(&m->wide_masks, __ATOMIC_ACQUIRE);
    if (r != NULL) return r;
    r = wide_masks_compute(m);
    unsigned char *none = NULL;
    if (!__atomic_compare_exchange_n(&m->wide_masks, &none, r, 0, __ATOMIC_RELEASE, __ATOMIC_ACQUIRE)) { free(r); return none; }
    return r;
}
static unsigned char *wide_masks_compute(nabu_interp_method_t *m) {
    int n = m->code_len;
    unsigned char *masks = (unsigned char *)calloc((size_t)(n > 0 ? n : 1), 1);
    if (m->code == NULL || n <= 0) return masks;
    unsigned char *seen = (unsigned char *)calloc((size_t)n, 1);
    int *work = (int *)malloc(sizeof(int) * (size_t)(n + 64));
    int wn = 0;
    /* the stack at each instruction is kept as a small array per pc that is reached: n * 64 bytes at most */
    typedef struct { unsigned char depth; unsigned char k[63]; } wstate_t;
    wstate_t *states = (wstate_t *)calloc((size_t)n, sizeof(wstate_t));
    unsigned char *has = seen;
    work[wn++] = 0;
    has[0] = 1;
    states[0].depth = 0;
    for (int e = 0; e < m->exc_count; e++) {   /* handlers start with the exception on the stack */
        int h = m->exc_handler_pc[e];
        if (h >= 0 && h < n && !has[h]) { has[h] = 1; states[h].depth = 1; states[h].k[0] = 1; work[wn++] = h; }
    }
    int guard = 0;
    while (wn > 0 && guard++ < 200000) {
        int pc = work[--wn];
        unsigned char cur[WIDE_MAX_STACK];
        int sp = states[pc].depth;
        memcpy(cur, states[pc].k, (size_t)sp);
        int succ[64], ns = 0;
        int len = wide_effect(m, pc, cur, &sp, succ, &ns, masks);
        if (len == 0 || sp > 62) continue;
        for (int i = 0; i < ns; i++) {
            int t = succ[i];
            int dsp = sp;
            if (t & WIDE_SUCC_DROP) { t &= ~WIDE_SUCC_DROP; dsp = sp > 0 ? sp - 1 : 0; }
            if (t < 0 || t >= n) continue;
            if (!has[t]) {
                has[t] = 1;
                states[t].depth = (unsigned char)dsp;
                memcpy(states[t].k, cur, (size_t)dsp);
                if (wn < n + 60) work[wn++] = t;
            }
        }
    }
    free(states); free(seen); free(work);
    return masks;
}

/* How deep the receiver of an invoke lies under the top of the stack: the number of parameters. The scan for a lambda or proxy
 * receiver looks there only (an argument that is a lambda must not be taken for the receiver); -1 when the instruction does not say. */
static int invoke_param_count(nabu_interp_method_t *m, int idx) {
    if (m->const_pool == NULL || idx <= 0 || idx >= m->const_pool->count) return -1;
    nabu_cp_entry *e = &m->const_pool->entries[idx];
    int sn = RLX_GET(e->site_nparams);
    if (sn > 0) return sn - 1;
    if (e->ref_nat <= 0) return -1;
    const char *d = nabu_cp_utf8(m->const_pool, m->const_pool->entries[e->ref_nat].nat_desc);
    if (d == NULL) return -1;
    int n = count_params(d);
    RLX_SET(e->site_nparams, n + 1);
    return n;
}
static int invoke_returns_void(nabu_interp_method_t *m, int idx) {
    if (m->const_pool == NULL || idx <= 0 || idx >= m->const_pool->count) return 0;
    nabu_cp_entry *e = &m->const_pool->entries[idx];
    int sv = RLX_GET(e->site_void);
    if (sv) return sv == 1;
    if (e->ref_nat <= 0) return 0;
    const char *d = nabu_cp_utf8(m->const_pool, m->const_pool->entries[e->ref_nat].nat_desc);
    if (d == NULL) return 0;
    sv = is_void_return(d) ? 1 : 2; RLX_SET(e->site_void, sv);
    return sv == 1;
}
static void *mh_convert(void *v, char from, char to);
/* The return type of the call site (a descriptor character, '[' as 'L'): 0 when unknown. */
static char invoke_return_kind(nabu_interp_method_t *m, int idx) {
    if (m->const_pool == NULL || idx <= 0 || idx >= m->const_pool->count) return 0;
    nabu_cp_entry *e = &m->const_pool->entries[idx];
    if (e->ref_nat <= 0) return 0;
    const char *d = nabu_cp_utf8(m->const_pool, m->const_pool->entries[e->ref_nat].nat_desc);
    const char *r = d != NULL ? strrchr(d, ')') : NULL;
    return r != NULL ? (r[1] == '[' ? 'L' : r[1]) : 0;
}
/* A closure that implements a method returning a reference by an implementation returning a primitive (List::size as a Function):
 * the result is boxed, a 0 as the tagged zero (a raw 0 would be null). */
static void *closure_box_result(nabu_closure_t *cl, void *r, char site_ret) {
    if (cl->impl_desc == NULL || site_ret == 0) return r;
    const char *rp = strrchr(cl->impl_desc, ')');
    if (site_ret != 'L') {   /* the other way: an Integer that is an object as the primitive the caller asks for */
        int32_t v;
        if (site_ret != 'V' && rp != NULL && rp[1] == 'L' && nabu_interp_heap_int(r, &v)) return mh_convert((void *)(intptr_t)v, 'I', site_ret);
        return r;
    }
    if (rp == NULL || rp[1] == 'L' || rp[1] == '[' || rp[1] == 'V') return r;
    return mh_convert(r, rp[1], 'L');
}

/* ---- VarHandle ----
 * A VarHandle is an object of java/lang/invoke/VarHandle with an entry in a table: an instance field (a slot of the object), a
 * static field (its static slot) or the elements of an array. A call on it (invokevirtual of a signature-polymorphic method) is
 * done here, on the stack of the frame. The threads run one at a time, so a compare-and-set needs no atomic instruction. */
const char *interp_lookup_caller = NULL;   /* set where MethodHandles.lookup() is called: the class that asked */
typedef struct { void *obj; int kind; int fi; nabu_static_t *slot; int vsize; int big; int vsigned; } vh_t;   /* kind: 0 instance field, 1 static field, 2 array, 3 byte array view (vsize bytes, big or little endian) */
static vh_t *vhandles = NULL; static int vh_count = 0, vh_cap = 0;

void *nabu_interp_varhandle_new(int kind, const char *cls, const char *name) {
    char cn[256]; snprintf(cn, sizeof cn, "%s", cls != NULL ? cls : "");
    for (char *q = cn; *q; q++) if (*q == '.') *q = '/';
    vh_t v; memset(&v, 0, sizeof v);
    v.kind = kind; v.fi = -1;
    if (kind == 3) {   /* cls: the descriptor of the view array ("[I"), name: "big" or "little" */
        char c = cn[0] == '[' ? cn[1] : 'I';
        v.vsize = (c == 'S' || c == 'C') ? 2 : (c == 'J' || c == 'D') ? 8 : 4;
        v.vsigned = c != 'C'; v.big = name != NULL && strcmp(name, "big") == 0;
    }
    if (kind == 0) {
        v.fi = nabu_interp_field_index(cn, name);
        if (v.fi < 0) { nabu_classfile_load_class(cn); v.fi = nabu_interp_field_index(cn, name); }   /* the class may not be loaded yet */
        if (v.fi < 0) { fprintf(stderr, "interp: VarHandle: no field %s.%s\n", cn, name); return NULL; }
    }
    else if (kind == 1) { ensure_clinit(cn); v.slot = static_slot(cn, name, 1); if (v.slot == NULL) return NULL; }
    v.obj = interp_new_object("java/lang/invoke/VarHandle");
    if (v.obj == NULL) return NULL;
    if (vh_count >= vh_cap) { vh_cap = vh_cap ? vh_cap * 2 : 32; vhandles = (vh_t *)realloc(vhandles, sizeof(vh_t) * (size_t)vh_cap); }
    vhandles[vh_count++] = v;
    return v.obj;
}

static vh_t *vh_find(void *obj) {
    for (int i = 0; i < vh_count; i++) if (vhandles[i].obj == obj) return &vhandles[i];
    return NULL;
}

/* The accesses of a VarHandle: atomic, of the size of the element (an int, short or byte is read sign extended). */
static void *vh_load(void *addr, int sz) {
    switch (sz) {
        case 4: return (void *)(intptr_t)(int)__atomic_load_n((int *)addr, __ATOMIC_ACQUIRE);
        case 2: return (void *)(intptr_t)(short)__atomic_load_n((short *)addr, __ATOMIC_ACQUIRE);
        case 1: return (void *)(intptr_t)(signed char)__atomic_load_n((signed char *)addr, __ATOMIC_ACQUIRE);
        default: return __atomic_load_n((void **)addr, __ATOMIC_ACQUIRE);
    }
}
static void vh_store(void *addr, int sz, void *v) {
    switch (sz) {
        case 4: __atomic_store_n((int *)addr, (int)(intptr_t)v, __ATOMIC_RELEASE); break;
        case 2: __atomic_store_n((short *)addr, (short)(intptr_t)v, __ATOMIC_RELEASE); break;
        case 1: __atomic_store_n((signed char *)addr, (signed char)(intptr_t)v, __ATOMIC_RELEASE); break;
        default: __atomic_store_n((void **)addr, v, __ATOMIC_RELEASE);
    }
}
static int vh_cas(void *addr, int sz, void *expect, void *update) {   /* expect is the raw value that was read */
    switch (sz) {
        case 4: { int e = (int)(intptr_t)expect; return __atomic_compare_exchange_n((int *)addr, &e, (int)(intptr_t)update, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST); }
        case 2: { short e = (short)(intptr_t)expect; return __atomic_compare_exchange_n((short *)addr, &e, (short)(intptr_t)update, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST); }
        case 1: { signed char e = (signed char)(intptr_t)expect; return __atomic_compare_exchange_n((signed char *)addr, &e, (signed char)(intptr_t)update, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST); }
        default: { void *e = expect; return __atomic_compare_exchange_n((void **)addr, &e, update, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST); }
    }
}
/* op: 1 compare and exchange (x expected, y new), 2 set, 3 add, 4 or, 5 and, 6 xor; returns the value that was there. */
static void *vh_rmw(void *addr, int sz, int wide, int op, void *x, void *y) {
    for (;;) {
        void *cur = vh_load(addr, sz), *nv;
        switch (op) {
            case 1: if (!(cur == x || (!wide && (int)(intptr_t)cur == (int)(intptr_t)x))) return cur; nv = y; break;
            case 2: nv = x; break;
            case 3: nv = wide ? (void *)((intptr_t)cur + (intptr_t)x) : (void *)(intptr_t)(int)((int)(intptr_t)cur + (int)(intptr_t)x); break;
            case 4: nv = (void *)((intptr_t)cur | (intptr_t)x); break;
            case 5: nv = (void *)((intptr_t)cur & (intptr_t)x); break;
            default: nv = (void *)((intptr_t)cur ^ (intptr_t)x); break;
        }
        if (vh_cas(addr, sz, cur, nv)) return cur;
    }
}
/* A call of a VarHandle method; the arguments are on the stack of `f`. `nparams` and `returns_void` come from the call site's descriptor. */
static void varhandle_call(nabu_interp_frame_t *f, const char *name, int nparams, int returns_void) {
    void *a[8]; int n = nparams < 8 ? nparams : 8;
    for (int i = nparams - 1; i >= 0; i--) { void *v = pop(f); if (i < 8) a[i] = v; }
    void *self = pop(f);
    vh_t *h = vh_find(self);
    void *result = NULL; int pushes = !returns_void;
    if (strncmp(name, "withInvoke", 10) == 0) { if (pushes) push(f, self); return; }   /* the same handle: the behaviour (exact or not) is not checked */
    if (h == NULL) { fprintf(stderr, "interp: VarHandle.%s on an unknown handle\n", name); if (pushes) push(f, NULL); return; }
    void **slot = NULL; int esize = 8; char *elem = NULL;
    int coord = 0;   /* the number of coordinate arguments */
    if (h->kind == 0) { if (n < 1 || a[0] == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); if (pushes) push(f, NULL); return; } slot = &((void **)((char *)a[0] + sizeof(nabu_object)))[h->fi]; coord = 1; }
    else if (h->kind == 1) { slot = &h->slot->value; coord = 0; }
    else if (h->kind == 3) {   /* a view of a byte[] as int, long, short or char: (byte[] array, int byteIndex [, value]) */
        void *arr = n > 0 ? a[0] : NULL; int idx = n > 1 ? (int)(intptr_t)a[1] : 0;
        if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); if (pushes) push(f, NULL); return; }
        if (idx < 0 || idx > *(int *)arr - h->vsize) { nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); if (pushes) push(f, NULL); return; }
        unsigned char *p = (unsigned char *)arr + 8 + idx;
        if (strncmp(name, "get", 3) == 0 || strncmp(name, "set", 3) == 0 || strcmp(name, "setVolatile") == 0) {
            if (name[0] == 'g') {
                uint64_t u = 0;
                for (int k = 0; k < h->vsize; k++) u = (u << 8) | p[h->big ? k : h->vsize - 1 - k];
                int64_t r = h->vsize == 8 ? (int64_t)u : h->vsize == 4 ? (int64_t)(int32_t)u : h->vsigned ? (int64_t)(int16_t)u : (int64_t)u;
                if (pushes) push(f, (void *)(intptr_t)r);
            } else {
                uint64_t u = n > 2 ? (uint64_t)(intptr_t)a[2] : 0;
                for (int k = 0; k < h->vsize; k++) p[h->big ? h->vsize - 1 - k : k] = (unsigned char)(u >> (8 * k));
                if (pushes) push(f, NULL);
            }
            return;
        }
        fprintf(stderr, "interp: unsupported byte array view VarHandle method %s\n", name);
        if (pushes) push(f, NULL);
        return;
    }
    else {
        void *arr = n > 0 ? a[0] : NULL; int idx = n > 1 ? (int)(intptr_t)a[1] : 0;
        if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); if (pushes) push(f, NULL); return; }
        if (idx < 0 || idx >= *(int *)arr) { nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException"); if (pushes) push(f, NULL); return; }
        esize = *(int *)((char *)arr + 4) & 0xff;   /* the upper bits are the array class */
        elem = (char *)arr + 8 + (size_t)idx * (size_t)esize; coord = 2;
    }
    /* every access is an atomic one of the size of the element, so that the handle and Unsafe (or a plain access) can race on one location */
    void *addr = elem == NULL ? (void *)slot : (void *)elem; int sz = elem == NULL ? 8 : esize;
    void *x = coord < n ? a[coord] : NULL, *y = coord + 1 < n ? a[coord + 1] : NULL;
    int wide = (elem == NULL) || esize == 8;
    if (strncmp(name, "get", 3) == 0 && (name[3] == 0 || strcmp(name, "getVolatile") == 0 || strcmp(name, "getOpaque") == 0 || strcmp(name, "getAcquire") == 0)) {
        result = vh_load(addr, sz);
    } else if (strncmp(name, "set", 3) == 0) {
        vh_store(addr, sz, x);
    } else if (strncmp(name, "compareAndSet", 13) == 0 || strncmp(name, "weakCompareAndSet", 17) == 0) {
        void *cur = vh_rmw(addr, sz, wide, 1, x, y);
        int same = (cur == x) || (!wide && (int)(intptr_t)cur == (int)(intptr_t)x);
        result = (void *)(intptr_t)same;
    } else if (strncmp(name, "compareAndExchange", 18) == 0) {
        result = vh_rmw(addr, sz, wide, 1, x, y);
    } else if (strncmp(name, "getAndSet", 9) == 0) {
        result = vh_rmw(addr, sz, wide, 2, x, NULL);
    } else if (strncmp(name, "getAndAdd", 9) == 0) {
        result = vh_rmw(addr, sz, wide, 3, x, NULL);
    } else if (strncmp(name, "getAndBitwise", 13) == 0) {
        result = vh_rmw(addr, sz, wide, strstr(name, "Or") != NULL ? 4 : strstr(name, "And") != NULL ? 5 : 6, x, NULL);
    } else {
        fprintf(stderr, "interp: unsupported VarHandle method %s\n", name);
    }
    if (pushes) push(f, result);
}

/* ---- MethodHandle ----
 * The JDK's method handles run on LambdaForms, which the interpreter does not have. A MethodHandle here is an object of
 * java/lang/invoke/MethodHandle with an entry in a table that says what a call does: a static or virtual method, a constructor,
 * a field, or a handle made from another one (bound receiver, inserted arguments, a filter, a constant). invoke and invokeExact
 * are done at the invokevirtual, on the stack, like the VarHandle methods. Arguments are passed as they are (no boxing or
 * widening between the call site and the target: an int is an Integer here, and asType only changes the type). */
enum { MH_STATIC = 0, MH_VIRTUAL, MH_CONSTRUCTOR, MH_GETTER, MH_SETTER, MH_STATIC_GETTER, MH_STATIC_SETTER, MH_BOUND, MH_INSERT, MH_DROP,
       MH_FILTER_RETURN, MH_FILTER_ARGS, MH_CONSTANT, MH_IDENTITY, MH_GUARD, MH_SAME,
       MH_PERMUTE, MH_FOLD, MH_COLLECT_ARGS, MH_CATCH, MH_SPREAD, MH_COLLECT_ARRAY, MH_AS_TYPE, MH_ARRAY_GET, MH_ARRAY_SET, MH_ARRAY_LEN, MH_THROW, MH_LOOP, MH_INVOKER, MH_CALLSITE, MH_TRY_FINALLY, MH_TABLE_SWITCH, MH_CONCAT };
typedef struct mh_s { void *obj; int kind; char *cls; char *name; char *desc; int fi; nabu_static_t *slot;
                      void *inner; void *inner2; void *inner3; int pos; void **vals; int nvals; int aux; char *sdesc; char *tdesc; } mh_t;
static mh_t **mhandles = NULL; static int mh_count = 0, mh_cap = 0;

static mh_t *mh_find(void *obj) {
    if (obj == NULL) return NULL;
    for (int i = mh_count - 1; i >= 0; i--) if (mhandles[i]->obj == obj) return mhandles[i];
    return NULL;
}


int nabu_interp_mh_direct(void *h, int *kind, const char **cls, const char **name, const char **desc) {
    mh_t *e = mh_find(h);
    if (e == NULL || e->kind < MH_STATIC || e->kind > MH_STATIC_SETTER || e->cls == NULL) return 0;
    *kind = e->kind; *cls = e->cls; *name = e->name; *desc = e->desc;
    return 1;
}

/* A MethodType made from the old one: name and descriptor of the MethodType method, with its arguments. */
static void *mt_derive(void *mt, const char *name, const char *desc, void **extra, int nextra) {
    if (mt == NULL) return NULL;
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy("java/lang/invoke/MethodType", name, desc, 0);
    if (t == NULL) return NULL;
    void *a[6]; a[0] = mt; for (int i = 0; i < nextra && i < 5; i++) a[1 + i] = extra[i];
    void *r = nabu_interp_invoke(t, a, 1 + nextra);
    if (interp_pending_exception != NULL) { interp_pending_exception = NULL; return NULL; }
    return r;
}
static void *mh_type_of(void *h) {
    int fi = nabu_interp_field_index("java/lang/invoke/MethodHandle", "type");
    return (h != NULL && fi >= 0) ? ((void **)((char *)h + sizeof(nabu_object)))[fi] : NULL;
}

void *nabu_interp_mh_new(int kind, const char *cls, const char *name, const char *desc, void *mtype) {
    mh_t *e = (mh_t *)calloc(1, sizeof *e);
    e->kind = kind; e->fi = -1;
    if (cls != NULL) { e->cls = strdup(cls); for (char *q = e->cls; *q; q++) if (*q == '.') *q = '/'; }
    if (name != NULL) e->name = strdup(name);
    if (desc != NULL) e->desc = strdup(desc);
    if (cls != NULL) nabu_classfile_load_class(e->cls);
    if (kind == MH_GETTER || kind == MH_SETTER) {
        e->fi = nabu_interp_field_index(e->cls, name);
        if (e->fi < 0) { fprintf(stderr, "interp: MethodHandle: no field %s.%s\n", e->cls, name); free(e); return NULL; }
    } else if (kind == MH_STATIC_GETTER || kind == MH_STATIC_SETTER) {
        ensure_clinit(e->cls); e->slot = static_slot(e->cls, name, 1);
    }
    e->obj = interp_new_object("java/lang/invoke/MethodHandle");
    if (e->obj == NULL) { free(e); return NULL; }
    int fi = nabu_interp_field_index("java/lang/invoke/MethodHandle", "type");
    if (fi >= 0) ((void **)((char *)e->obj + sizeof(nabu_object)))[fi] = mtype;
    if (mh_count >= mh_cap) { mh_cap = mh_cap ? mh_cap * 2 : 64; mhandles = (mh_t **)realloc(mhandles, sizeof(mh_t *) * (size_t)mh_cap); }
    mhandles[mh_count++] = e;
    return e->obj;
}

/* A handle made from other handles; `mtype` is its type (null when it could not be worked out). */
void *nabu_interp_mh_derive(int kind, void *inner, void *inner2, int pos, void **vals, int nvals, void *mtype) {
    void *h = nabu_interp_mh_new(kind, NULL, NULL, NULL, mtype);
    mh_t *e = mh_find(h);
    if (e == NULL) return NULL;
    e->inner = inner; e->inner2 = inner2; e->pos = pos; e->nvals = nvals;
    if (nvals > 0 && vals != NULL) { e->vals = (void **)malloc(sizeof(void *) * (size_t)nvals); memcpy(e->vals, vals, sizeof(void *) * (size_t)nvals); }
    return h;
}
/* A handle of the combinators that need more than derive gives: the exception class (cls), a count or element kind (aux), and the
 * descriptors of the two types an asType converts between. */
void *nabu_interp_mh_make(int kind, const char *cls, void *inner, void *inner2, int pos, int aux, int flag, void **vals, int nvals, void *mtype,
                          const char *sdesc, const char *tdesc) {
    void *h = nabu_interp_mh_new(kind, cls, NULL, NULL, mtype);
    mh_t *e = mh_find(h);
    if (e == NULL) return NULL;
    e->inner = inner; e->inner2 = inner2; e->pos = pos; e->aux = aux; e->nvals = nvals; e->fi = flag;
    if (nvals > 0 && vals != NULL) { e->vals = (void **)malloc(sizeof(void *) * (size_t)nvals); memcpy(e->vals, vals, sizeof(void *) * (size_t)nvals); }
    if (sdesc != NULL) e->sdesc = strdup(sdesc);
    if (tdesc != NULL) e->tdesc = strdup(tdesc);
    return h;
}
void nabu_interp_mh_set_start(void *h, void *start) { mh_t *e = mh_find(h); if (e != NULL) { e->vals = (void **)malloc(sizeof(void *)); e->vals[0] = start; e->nvals = 1; } }
void nabu_interp_mh_set_third(void *h, void *third) { mh_t *e = mh_find(h); if (e != NULL) e->inner3 = third; }
void *nabu_interp_mh_type(void *h) { return mh_type_of(h); }
void *nabu_interp_mt_derive(void *mt, const char *name, const char *desc, void **extra, int nextra) { return mt_derive(mt, name, desc, extra, nextra); }

static void *call_functional(void *obj, const char *name, const char *desc, void **args, int n);

/* An interface instance (a closure) whose single method runs the method handle. */
void *nabu_interp_mh_closure(void *mh) {
    nabu_closure_t *cl = (nabu_closure_t *)interp_object_alloc(sizeof(nabu_closure_t));
    cl->impl_class = interp_string_dup("$MH"); cl->impl_name = interp_string_dup("run"); cl->impl_desc = interp_string_dup("()V");
    cl->captured_count = 1; cl->captured = (void **)interp_array_alloc(sizeof(void *), 1); cl->captured[0] = mh;
    cl->sam_name = interp_string_dup("apply");
    nabu_closure_register(cl);
    return cl;
}

/* The kind of a value in a descriptor: 'L' for a reference ('[' too), else the letter of the primitive. */
static char mh_kind(char c) { return c == '[' ? 'L' : c; }
/* A value of the primitive `from` as the primitive or reference `to` (boxing, unboxing and widening of asType and invoke). */
static void *mh_convert(void *v, char from, char to) {
    from = mh_kind(from); to = mh_kind(to);
    if (to == 'V') return NULL;
    if (from == to) return v;
    if (from == 'L' && to == 'L') return v;
    if (to == 'L') {   /* boxing */
        switch (from) {
        case 'Z': return nabu_box_bool(v != NULL);
        case 'C': return nabu_box_char((int)(intptr_t)v);
        case 'F': { int b = (int)(intptr_t)v; float fv; memcpy(&fv, &b, sizeof fv); return nabu_interp_box_float(fv); }
        case 'D': { int64_t b = (int64_t)(intptr_t)v; double dv; memcpy(&dv, &b, sizeof dv); return nabu_interp_box_double(dv); }
        case 'J': return nabu_interp_box_long((int64_t)(intptr_t)v);
        case 'I': return nabu_interp_box_int((int32_t)(intptr_t)v);
        default: return v == NULL ? nabu_box_zero(0) : v;
        }
    }
    /* the value as an integer, a float or a double, whatever it is now */
    int64_t iv = 0; double dv = 0; int is_f = 0;
    if (from == 'L') {
        char k; int64_t bits;
        if (nabu_interp_heap_box(v, &k, &bits)) {
            if (k == 'D') { memcpy(&dv, &bits, sizeof dv); is_f = 1; }
            else if (k == 'F') { int b = (int)bits; float fv; memcpy(&fv, &b, sizeof fv); dv = fv; is_f = 1; }
            else iv = bits;
        } else iv = (int64_t)(intptr_t)nabu_unbox(v);
    } else if (from == 'F') { int b = (int)(intptr_t)v; float fv; memcpy(&fv, &b, sizeof fv); dv = fv; is_f = 1; }
    else if (from == 'D') { int64_t b = (int64_t)(intptr_t)v; memcpy(&dv, &b, sizeof dv); is_f = 1; }
    else iv = (int64_t)(intptr_t)v;
    if (is_f) iv = (int64_t)dv; else dv = (double)iv;
    switch (to) {
    case 'F': { float fv = (float)dv; int b; memcpy(&b, &fv, sizeof b); return (void *)(intptr_t)b; }
    case 'D': { int64_t b; memcpy(&b, &dv, sizeof b); return (void *)(intptr_t)b; }
    case 'Z': return (void *)(intptr_t)(iv != 0);
    case 'B': return (void *)(intptr_t)(int8_t)iv;
    case 'S': return (void *)(intptr_t)(int16_t)iv;
    case 'C': return (void *)(intptr_t)(uint16_t)iv;
    case 'J': return (void *)(intptr_t)iv;
    default: return (void *)(intptr_t)(int32_t)iv;
    }
}
/* The next parameter of a descriptor, as its kind; advances p. */
static char mh_next_param(const char **p) {
    char c = **p;
    if (c == '[') { while (**p == '[') (*p)++; if (**p == 'L') { while (**p && **p != ';') (*p)++; } if (**p) (*p)++; return 'L'; }
    if (c == 'L') { while (**p && **p != ';') (*p)++; if (**p) (*p)++; return 'L'; }
    (*p)++; return c;
}

static void *mh_run(void *h, void **args, int n);
/* The number of arguments a handle takes out of `avail` (the loop passes its handles a prefix of its variables and arguments). */
static int mh_take(void *h, int avail) {
    void *ty = mh_type_of(h);
    if (ty == NULL) return avail;
    int pc = (int)(intptr_t)mt_derive(ty, "parameterCount", "()I", NULL, 0);
    return pc < avail ? pc : avail;
}
/* Runs `inner` (a handle of type `tdesc`) as if it had type `sdesc`: every argument and the result are converted. */
static void *mh_run_converted(void *inner, const char *sdesc, const char *tdesc, void **args, int n) {
    const char *sp = strchr(sdesc, '('), *tp = strchr(tdesc, '(');
    if (sp == NULL || tp == NULL) return mh_run(inner, args, n);
    sp++; tp++;
    { const char *a = sp, *b = tp; int ca = 0, cb = 0;   /* a handle whose type has another number of parameters is run as it is */
      while (*a && *a != ')') { mh_next_param(&a); ca++; }
      while (*b && *b != ')') { mh_next_param(&b); cb++; }
      if (ca != cb || ca != n) return mh_run(inner, args, n); }
    void **all = (void **)malloc(sizeof(void *) * (size_t)(n > 0 ? n : 1));
    for (int i = 0; i < n; i++) {
        char sc = *sp != ')' ? mh_next_param(&sp) : 'L', tc = *tp != ')' ? mh_next_param(&tp) : 'L';
        all[i] = mh_convert(args[i], sc, tc);
    }
    void *r = mh_run(inner, all, n);
    free(all);
    const char *sr = strchr(sdesc, ')'), *tr = strchr(tdesc, ')');
    if (interp_pending_exception != NULL || sr == NULL || tr == NULL) return r;
    return mh_convert(r, tr[1], sr[1]);
}

/* The elements of an array of the interpreter: the count and the n-th, as a value of the kind of the array (comp: its component letter). */
static void *mh_array_get(void *arr, int i, char comp) {
    char *b = (char *)arr + 8;
    switch (comp) {
    case 'B': return (void *)(intptr_t)((int8_t *)b)[i];
    case 'Z': return (void *)(intptr_t)((uint8_t *)b)[i];
    case 'S': return (void *)(intptr_t)((int16_t *)b)[i];
    case 'C': return (void *)(intptr_t)((uint16_t *)b)[i];
    case 'I': case 'F': return (void *)(intptr_t)((int32_t *)b)[i];
    default: return ((void **)b)[i];
    }
}
static void mh_array_set(void *arr, int i, char comp, void *v) {
    char *b = (char *)arr + 8;
    switch (comp) {
    case 'B': case 'Z': ((int8_t *)b)[i] = (int8_t)(intptr_t)v; break;
    case 'S': case 'C': ((int16_t *)b)[i] = (int16_t)(intptr_t)v; break;
    case 'I': case 'F': ((int32_t *)b)[i] = (int32_t)(intptr_t)v; break;
    default: ((void **)b)[i] = v;
    }
}
static int mh_comp_size(char comp) { return (comp == 'B' || comp == 'Z') ? 1 : (comp == 'S' || comp == 'C') ? 2 : (comp == 'I' || comp == 'F') ? 4 : 8; }

/* The text of a string concatenation: `recipe` has \1 for the next argument and \2 for the next constant; `mdesc` gives the types of the
 * arguments (raw values: a float or double is its bits, a char a code). Used by invokedynamic and by StringConcatFactory called directly. */
static char *interp_concat(const char *recipe, const char *mdesc, void **args, int pcnt, void **consts, int ncons) {
    size_t cap = 64, len = 0;
    char *res = (char *)interp_string_alloc(cap);
    res[0] = 0;
    int argi = 0, coni = 0;
    for (const char *rp = recipe; *rp; ) {
        if ((unsigned char)*rp == 1 || (unsigned char)*rp == 2) {
            char tmp[256]; char *dyn = NULL;
            if ((unsigned char)*rp == 2) {
                dyn = coni < ncons && consts[coni] != NULL ? nabu_interp_object_to_string(consts[coni]) : NULL;
                if (dyn == NULL) snprintf(tmp, sizeof tmp, "null");
                coni++;
            } else if (argi < pcnt) {
                char t = 0;
                if (mdesc != NULL) {
                    const char *q = strchr(mdesc, '(');
                    if (q) {
                        q++;
                        for (int idx2 = 0; idx2 < argi && *q != ')'; idx2++) {
                            if (*q == 'L') { while (*q != ';' && *q) q++; if (*q == ';') q++; }
                            else if (*q == '[') { while (*q == '[') q++; if (*q == 'L') { while (*q != ';') q++; q++; } else q++; }
                            else q++;
                        }
                        t = *q;
                    }
                }
                void *av = args[argi];
                if (t == 'F') { int bits = (int)(intptr_t)av; float fv; memcpy(&fv, &bits, sizeof(fv)); dyn = nabu_interp_float_to_string(fv); }
                else if (t == 'D') { int64_t bits = (int64_t)(intptr_t)av; double dv; memcpy(&dv, &bits, sizeof(dv)); dyn = nabu_interp_double_to_string(dv); }
                else if (t == 'L' || t == '[') dyn = nabu_interp_object_to_string(av);
                else if (t == 'Z') snprintf(tmp, sizeof(tmp), "%s", ((int)(intptr_t)av) ? "true" : "false");
                else if (t == 'C') nabu_char_text((unsigned)(intptr_t)av, tmp);
                else if (t == 'J') snprintf(tmp, sizeof(tmp), "%lld", (long long)(int64_t)(intptr_t)av);
                else snprintf(tmp, sizeof(tmp), "%d", (int)(intptr_t)av);
                argi++;
            } else { snprintf(tmp, sizeof(tmp), "null"); argi++; }
            const char *piece = dyn != NULL ? dyn : tmp;
            size_t sl = strlen(piece);
            while (len + sl + 1 > cap) { cap *= 2; res = (char *)realloc(res, cap); }
            memcpy(res + len, piece, sl); len += sl; res[len] = 0;
            free(dyn);
            rp++;
        } else {
            while (len + 2 > cap) { cap *= 2; res = (char *)realloc(res, cap); }
            res[len++] = *rp; res[len] = 0; rp++;
        }
    }
    return res;
}

/* Runs a handle on `n` arguments; the result of the target (NULL for void). */
static void *mh_run(void *h, void **args, int n) {
    mh_t *e = mh_find(h);
    if (e == NULL) { fprintf(stderr, "interp: invoke on an unknown MethodHandle\n"); return NULL; }
    switch (e->kind) {
    case MH_STATIC: {
        nabu_classfile_load_class(e->cls);
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(e->cls, e->name, e->desc, 0);
        if (t == NULL) { fprintf(stderr, "interp: MethodHandle: method not found %s.%s%s\n", e->cls, e->name, e->desc); return NULL; }
        return nabu_interp_invoke(t, args, n);
    }
    case MH_VIRTUAL: {
        void *recv = n > 0 ? args[0] : NULL;
        if (recv == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return NULL; }
        nabu_interp_method_t *t = NULL;
        const char *rt = interp_type_name(recv);
        if (rt != NULL) t = nabu_interp_resolve_in_hierarchy(rt, e->name, e->desc, 0);
        if (t == NULL && nabu_as_closure(recv) != NULL) return call_functional(recv, e->name, e->desc, args + 1, n - 1);
        if (t == NULL) { nabu_classfile_load_class(e->cls); t = nabu_interp_resolve_in_hierarchy(e->cls, e->name, e->desc, 0); }
        if (t == NULL) { fprintf(stderr, "interp: MethodHandle: method not found %s.%s%s\n", e->cls, e->name, e->desc); return NULL; }
        return nabu_interp_invoke(t, args, n);
    }
    case MH_CONSTRUCTOR: {
        void *obj = interp_new_object(e->cls);
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(e->cls, "<init>", e->desc, 0);
        if (t == NULL) { fprintf(stderr, "interp: MethodHandle: constructor not found %s%s\n", e->cls, e->desc); return NULL; }
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 1));
        all[0] = obj; for (int i = 0; i < n; i++) all[i + 1] = args[i];
        void *r = nabu_interp_invoke(t, all, n + 1);
        free(all);
        if (strcmp(e->cls, "java/lang/String") == 0) return r;   /* the constructors of String are natives that return the string */
        return obj;
    }
    case MH_GETTER: return (n > 0 && args[0] != NULL) ? SLOT_GET(((void **)((char *)args[0] + sizeof(nabu_object)))[e->fi]) : NULL;
    case MH_SETTER: if (n > 1 && args[0] != NULL) SLOT_SET(((void **)((char *)args[0] + sizeof(nabu_object)))[e->fi], args[1]); return NULL;
    case MH_STATIC_GETTER: return e->slot != NULL ? SLOT_GET(e->slot->value) : NULL;
    case MH_STATIC_SETTER: if (e->slot != NULL && n > 0) SLOT_SET(e->slot->value, args[0]); return NULL;
    case MH_BOUND: {
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 1));
        all[0] = e->vals[0]; for (int i = 0; i < n; i++) all[i + 1] = args[i];
        void *r = mh_run(e->inner, all, n + 1);
        free(all); return r;
    }
    case MH_INSERT: {
        int tot = n + e->nvals;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(tot > 0 ? tot : 1));
        int w = 0;
        for (int i = 0; i < e->pos && i < n; i++) all[w++] = args[i];
        for (int i = 0; i < e->nvals; i++) all[w++] = e->vals[i];
        for (int i = e->pos; i < n; i++) all[w++] = args[i];
        void *r = mh_run(e->inner, all, tot);
        free(all); return r;
    }
    case MH_DROP: {   /* dropArguments(h, pos, types...): nvals arguments at pos are ignored */
        int tot = n - e->nvals; if (tot < 0) tot = 0;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(tot > 0 ? tot : 1));
        int w = 0;
        for (int i = 0; i < n; i++) if (i < e->pos || i >= e->pos + e->nvals) all[w++] = args[i];
        void *r = mh_run(e->inner, all, w);
        free(all); return r;
    }
    case MH_FILTER_RETURN: {
        void *r = mh_run(e->inner, args, n);
        if (interp_pending_exception != NULL) return NULL;
        void *a[1] = { r };
        mh_t *f = mh_find(e->inner2);
        return mh_run(e->inner2, a, f != NULL ? 1 : 0);
    }
    case MH_FILTER_ARGS: {   /* filterArguments(h, pos, filters...): filters are in vals (null: no filter) */
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n > 0 ? n : 1));
        for (int i = 0; i < n; i++) {
            int fidx = i - e->pos;
            void *flt = (fidx >= 0 && fidx < e->nvals) ? e->vals[fidx] : NULL;
            if (flt != NULL) { void *a[1] = { args[i] }; all[i] = mh_run(flt, a, 1); if (interp_pending_exception != NULL) { free(all); return NULL; } }
            else all[i] = args[i];
        }
        void *r = mh_run(e->inner, all, n);
        free(all); return r;
    }
    case MH_CONSTANT: return e->vals != NULL ? e->vals[0] : NULL;
    case MH_CONCAT: return (void *)interp_concat(e->sdesc, e->tdesc, args, n, e->vals, e->nvals);   /* StringConcatFactory: recipe, descriptor and constants */
    case MH_IDENTITY: return n > 0 ? args[0] : NULL;
    case MH_GUARD: {   /* guardWithTest(test, target, fallback) */
        void *t = mh_run(e->inner, args, n);   /* the test may take fewer arguments than the target */
        if (interp_pending_exception != NULL) return NULL;
        return (((intptr_t)t & 0xffffffff) != 0 && t != nabu_box_bool(0)) ? mh_run(e->inner2, args, n) : mh_run(e->inner3, args, n);
    }
    case MH_SAME: return mh_run(e->inner, args, n);
    case MH_AS_TYPE: return e->sdesc != NULL && e->tdesc != NULL ? mh_run_converted(e->inner, e->sdesc, e->tdesc, args, n) : mh_run(e->inner, args, n);
    case MH_PERMUTE: {   /* permuteArguments: argument i of the target is argument vals[i] of this handle */
        void **all = (void **)malloc(sizeof(void *) * (size_t)(e->nvals > 0 ? e->nvals : 1));
        for (int i = 0; i < e->nvals; i++) { int k = (int)(intptr_t)e->vals[i]; all[i] = (k >= 0 && k < n) ? args[k] : NULL; }
        void *r = mh_run(e->inner, all, e->nvals);
        free(all); return r;
    }
    case MH_FOLD: case MH_COLLECT_ARGS: {   /* the combiner (inner2) takes aux arguments from pos; its result, unless void (fi = 1), goes to the target at pos */
        void *r = mh_run(e->inner2, args + e->pos, e->aux);
        if (interp_pending_exception != NULL) return NULL;
        int drop = e->kind == MH_COLLECT_ARGS ? e->aux : 0;   /* collectArguments replaces its arguments, foldArguments keeps them */
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 2));
        int w = 0;
        for (int i = 0; i < e->pos && i < n; i++) all[w++] = args[i];
        if (!e->fi) all[w++] = r;
        for (int i = e->pos + drop; i < n; i++) all[w++] = args[i];
        void *res = mh_run(e->inner, all, w);
        free(all); return res;
    }
    case MH_CATCH: {   /* catchException(target, exceptionType (cls), handler): the handler takes the exception and (aux - 1) arguments */
        void *r = mh_run(e->inner, args, n);
        if (interp_pending_exception == NULL || !exception_is(interp_pending_exception, e->cls)) return r;
        void *exc = interp_pending_exception; interp_pending_exception = NULL;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 1));
        all[0] = exc; for (int i = 0; i < n; i++) all[i + 1] = args[i];
        void *res = mh_run(e->inner2, all, e->aux < n + 1 ? e->aux : n + 1);
        free(all); return res;
    }
    case MH_SPREAD: {   /* asSpreader(pos, arrayType, count): the array at pos holds `aux` arguments */
        void *arr = e->pos < n ? args[e->pos] : NULL;
        char comp = (char)e->nvals;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + e->aux + 1));
        int w = 0;
        for (int i = 0; i < e->pos && i < n; i++) all[w++] = args[i];
        for (int i = 0; i < e->aux; i++) all[w++] = arr != NULL ? mh_array_get(arr, i, comp) : NULL;
        for (int i = e->pos + 1; i < n; i++) all[w++] = args[i];
        void *res = mh_run(e->inner, all, w);
        free(all); return res;
    }
    case MH_COLLECT_ARRAY: {   /* asCollector(pos, arrayType, count): `aux` arguments from pos go into an array */
        char comp = (char)e->nvals;
        int esz = mh_comp_size(comp);
        void *arr = interp_array_alloc(8 + (size_t)e->aux * (size_t)esz, 1);
        ((int *)arr)[0] = e->aux; ((int *)arr)[1] = esz;
        for (int i = 0; i < e->aux; i++) mh_array_set(arr, i, comp, e->pos + i < n ? args[e->pos + i] : NULL);
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 1));
        int w = 0;
        for (int i = 0; i < e->pos && i < n; i++) all[w++] = args[i];
        all[w++] = arr;
        for (int i = e->pos + e->aux; i < n; i++) all[w++] = args[i];
        void *res = mh_run(e->inner, all, w);
        free(all); return res;
    }
    case MH_ARRAY_GET: return (n > 1 && args[0] != NULL) ? mh_array_get(args[0], (int)(intptr_t)args[1], (char)e->aux) : NULL;
    case MH_ARRAY_SET: if (n > 2 && args[0] != NULL) mh_array_set(args[0], (int)(intptr_t)args[1], (char)e->aux, args[2]); return NULL;
    case MH_ARRAY_LEN: return (n > 0 && args[0] != NULL) ? (void *)(intptr_t)*(int *)args[0] : NULL;
    case MH_LOOP: if (e->aux == 4) {   /* the general loop: vals holds 5 entries per clause (init, step, pred, fini, variable index or -1); pos is the number of variables */
        int nv = e->pos, nc = e->nvals / 5;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(nv + n + 1));
        for (int k = 0; k <= nv; k++) all[k] = NULL;
        for (int c = 0; c < nc; c++) {
            void *init = e->vals[c * 5]; int vi = (int)(intptr_t)e->vals[c * 5 + 4];
            if (init == NULL) continue;
            void *r = mh_run(init, args, mh_take(init, n));
            if (interp_pending_exception != NULL) { free(all); return NULL; }
            if (vi >= 0) all[vi] = r;
        }
        for (;;) for (int c = 0; c < nc; c++) {
            void *step = e->vals[c * 5 + 1], *pred = e->vals[c * 5 + 2], *fini = e->vals[c * 5 + 3]; int vi = (int)(intptr_t)e->vals[c * 5 + 4];
            for (int k = 0; k < n; k++) all[nv + k] = args[k];
            if (step != NULL) {
                void *r = mh_run(step, all, mh_take(step, nv + n));
                if (interp_pending_exception != NULL) { free(all); return NULL; }
                if (vi >= 0) all[vi] = r;
            }
            if (pred != NULL) {
                void *t = mh_run(pred, all, mh_take(pred, nv + n));
                if (interp_pending_exception != NULL) { free(all); return NULL; }
                if (((intptr_t)t & 0xffffffff) == 0 || t == nabu_box_bool(0)) {
                    void *res = fini != NULL ? mh_run(fini, all, mh_take(fini, nv + n)) : NULL;
                    free(all); return res;
                }
            }
        }
    } else {   /* aux: 0 countedLoop, 1 whileLoop, 2 doWhileLoop, 3 iteratedLoop. inner: init (or none), inner2: iterations / predicate / iterator, inner3: body. fi: the body has no value (void) */
        int has_v = !e->fi;
        void *v = NULL;
        void *it = NULL; int64_t count = 0;
        int64_t first = 0;
        if (e->aux == 0 && e->nvals > 0) { void *c = mh_run(e->vals[0], args, mh_take(e->vals[0], n)); if (interp_pending_exception != NULL) return NULL; first = (int32_t)(intptr_t)c; }
        if (e->aux == 0) { void *c = mh_run(e->inner2, args, n); if (interp_pending_exception != NULL) return NULL; count = (int32_t)(intptr_t)c; }
        if (e->aux == 3) {
            if (e->inner2 != NULL) it = mh_run(e->inner2, args, n);
            else if (n > 0 && args[0] != NULL) it = call_functional(args[0], "iterator", "()Ljava/util/Iterator;", NULL, 0);
            if (interp_pending_exception != NULL) return NULL;
        }
        if (e->inner != NULL) { v = mh_run(e->inner, args, n); if (interp_pending_exception != NULL) return NULL; }
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 3));
        void *result = v;
        for (int64_t i = first; ; i++) {
            if (e->aux == 0 && i >= count) break;
            void *elem = NULL;
            if (e->aux == 3) {
                void *more = call_functional(it, "hasNext", "()Z", NULL, 0);
                if (interp_pending_exception != NULL) { free(all); return NULL; }
                if (((intptr_t)more & 0xffffffff) == 0 || more == nabu_box_bool(0)) break;
                elem = call_functional(it, "next", "()Ljava/lang/Object;", NULL, 0);
                if (interp_pending_exception != NULL) { free(all); return NULL; }
            }
            if (e->aux == 1) {   /* the predicate runs before the body */
                int w = 0; if (has_v) all[w++] = v; for (int k = 0; k < n; k++) all[w++] = args[k];
                void *t = mh_run(e->inner2, all, w);
                if (interp_pending_exception != NULL) { free(all); return NULL; }
                if (((intptr_t)t & 0xffffffff) == 0 || t == nabu_box_bool(0)) break;
            }
            int w = 0;
            if (has_v) all[w++] = v;
            if (e->aux == 0) all[w++] = (void *)(intptr_t)i;
            if (e->aux == 3) all[w++] = elem;
            for (int k = 0; k < n; k++) all[w++] = args[k];
            void *r = mh_run(e->inner3, all, w);
            if (interp_pending_exception != NULL) { free(all); return NULL; }
            if (has_v) { v = r; result = r; }
            if (e->aux == 2) {   /* the predicate runs after the body */
                int w2 = 0; if (has_v) all[w2++] = v; for (int k = 0; k < n; k++) all[w2++] = args[k];
                void *t = mh_run(e->inner2, all, w2);
                if (interp_pending_exception != NULL) { free(all); return NULL; }
                if (((intptr_t)t & 0xffffffff) == 0 || t == nabu_box_bool(0)) break;
            }
        }
        free(all);
        return has_v ? result : NULL;
    }
    case MH_TRY_FINALLY: {   /* tryFinally(target, cleanup): cleanup takes the exception (or null), the result unless void (fi = 1), and the first arguments (aux parameters in all) */
        void *r = mh_run(e->inner, args, n);
        void *exc = interp_pending_exception; interp_pending_exception = NULL;
        int lead = e->fi ? 1 : 2, take = e->aux - lead;
        if (take < 0) take = 0;
        if (take > n) take = n;
        void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 3));
        int w = 0;
        all[w++] = exc;
        if (!e->fi) all[w++] = exc != NULL ? NULL : r;
        for (int i = 0; i < take; i++) all[w++] = args[i];
        void *res = mh_run(e->inner2, all, w);
        free(all);
        if (interp_pending_exception != NULL) return NULL;   /* the cleanup threw: its exception wins */
        if (exc != NULL) { interp_pending_exception = exc; return NULL; }
        return e->fi ? NULL : res;
    }
    case MH_TABLE_SWITCH: {   
        int sel = n > 0 ? (int)(intptr_t)args[0] : -1;
        void *t = (sel >= 0 && sel < e->nvals) ? e->vals[sel] : e->inner;
        return mh_run(t, args, n);
    }
    case MH_THROW: if (n > 0) { interp_pending_exception = args[0]; } return NULL;
    case MH_INVOKER: return n > 0 ? mh_run(args[0], args + 1, n - 1) : NULL;   /* exactInvoker, invoker: the first argument is the handle */
    case MH_CALLSITE: {   /* dynamicInvoker: whatever the target of the call site is now */
        int fi = nabu_interp_field_index("java/lang/invoke/CallSite", "target");
        return fi >= 0 ? mh_run(((void **)((char *)e->vals[0] + sizeof(nabu_object)))[fi], args, n) : NULL;
    }
    }
    return NULL;
}

/* A handle on a method with variable arguments (its last parameter in `hd`): invoke collects the trailing arguments into the
 * array, unless the call site passes an array of that kind itself. Returns 0 when this is not such a call. */
static int mh_invoke_varargs(void *self, const char *site, const char *hd, void **args, int n, void **result) {
    mh_t *e = mh_find(self);
    if (e == NULL || (e->kind != MH_STATIC && e->kind != MH_VIRTUAL && e->kind != MH_CONSTRUCTOR)) return 0;
    nabu_classfile_load_class(e->cls);
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(e->cls, e->kind == MH_CONSTRUCTOR ? "<init>" : e->name, e->desc, 0);
    if (t == NULL || !(t->access & 0x0080)) return 0;
    const char *hp = strchr(hd, '('), *sp = strchr(site, '(');
    if (hp == NULL || sp == NULL) return 0;
    hp++; sp++;
    char hk[32], sk[32]; const char *hs[32], *ss[32]; int np = 0, ns = 0;
    while (*hp && *hp != ')' && np < 32) { hs[np] = hp; hk[np++] = mh_next_param(&hp); }
    while (*sp && *sp != ')' && ns < 32) { ss[ns] = sp; sk[ns++] = mh_next_param(&sp); }
    if (np == 0 || hs[np - 1][0] != '[' || ns != n || n < np - 1 || (n == np && ss[n - 1][0] == '[')) return 0;
    int fixed = np - 1, count = n - fixed;
    char comp = hs[fixed][1], ck = comp == '[' ? 'L' : comp;
    void *arr = interp_array_alloc(8 + (size_t)(count > 0 ? count : 1) * 8, 1);
    ((int *)arr)[0] = count; ((int *)arr)[1] = mh_comp_size(ck);
    for (int i = 0; i < count; i++) mh_array_set(arr, i, ck, mh_convert(args[fixed + i], sk[fixed + i], ck));
    void *all[33];
    for (int i = 0; i < fixed; i++) all[i] = mh_convert(args[i], sk[i], hk[i]);
    all[fixed] = arr;
    void *r = mh_run(self, all, np);
    const char *sr = strchr(site, ')'), *hr = strchr(hd, ')');
    *result = interp_pending_exception != NULL || sr == NULL || hr == NULL ? r : mh_convert(r, hr[1], sr[1]);
    return 1;
}

/* A call of invoke / invokeExact: the arguments are on the stack of `f`. */
static void methodhandle_call(nabu_interp_frame_t *f, int nparams, int returns_void, const char *site_desc) {
    void *a[16]; int n = nparams < 16 ? nparams : 16;
    for (int i = nparams - 1; i >= 0; i--) { void *v = pop(f); if (i < 16) a[i] = v; }
    void *self = pop(f);
    void *r;
    char hd[512]; hd[0] = 0;
    if (site_desc != NULL && mh_find(self) != NULL && mh_type_of(self) != NULL) nabu_mt_descriptor(mh_type_of(self), hd, sizeof hd);
    /* invoke (not invokeExact) adapts the arguments to the type of the handle: boxing, unboxing and widening */
    if (hd[0] != 0 && strcmp(hd, site_desc) != 0 && mh_invoke_varargs(self, site_desc, hd, a, n, &r)) { }
    else if (hd[0] != 0 && strcmp(hd, site_desc) != 0) r = mh_run_converted(self, site_desc, hd, a, n);
    else r = mh_run(self, a, n);
    if (!returns_void) push(f, r);
}

/* MethodHandle.invokeWithArguments(Object...) / (List) */
void nabu_interp_mh_invokeWithArguments(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *h = nargs > 0 ? args[0] : NULL, *arr = nargs > 1 ? args[1] : NULL;
    void *tmp[1];
    if (arr != NULL && interp_type_name(arr) != NULL) {   /* a List: its elements */
        nabu_interp_method_t *ta = nabu_interp_resolve_in_hierarchy(interp_type_name(arr), "toArray", "()[Ljava/lang/Object;", 0);
        if (ta != NULL) { tmp[0] = arr; arr = nabu_interp_invoke(ta, tmp, 1); }
    }
    int n = arr != NULL ? *(int *)arr : 0;
    void **el = arr != NULL ? (void **)((char *)arr + 8) : NULL;
    frame->result = mh_run(h, el, n); frame->has_result = 1;
}

static int recv_depth_lo(nabu_interp_method_t *m, int idx) { int n = invoke_param_count(m, idx); return n >= 0 ? n : 0; }
static int recv_depth_hi(nabu_interp_method_t *m, int idx) { int n = invoke_param_count(m, idx); return n >= 0 ? n + 1 : 8; }

/* ---- Boxed numbers ----
 * An Integer (and a Short, Byte) is its raw value, a 0 a tagged box (nabu_box_zero).
 * A Double, a Float and a Long are objects of the JDK class with the bits in their `value` slot: their raw bits would look
 * like heap pointers or like another number (and a Long must not be an Integer). */
void *nabu_interp_box_heap(const char *cls, int64_t bits) {
    void *o = interp_new_object(cls);
    if (o == NULL) return NULL;
    int fi = nabu_interp_field_index(cls, "value");
    ((int64_t *)((char *)o + sizeof(nabu_object)))[fi >= 0 ? fi : 0] = bits;
    return o;
}
void *nabu_interp_box_double(double v) { int64_t b; memcpy(&b, &v, sizeof b); return nabu_interp_box_heap("java/lang/Double", b); }
void *nabu_interp_box_float(float v) { int32_t b; memcpy(&b, &v, sizeof b); return nabu_interp_box_heap("java/lang/Float", (int64_t)b); }
uint64_t nabu_interp_box_serial(void) {
    static uint32_t n;
    return (uint64_t)(__atomic_add_fetch(&n, 1, __ATOMIC_RELAXED) & 0xffffu) << 32;
}
/* An Integer inside the cache of the JVM (-128..127) is its value, so that == is true as it is there; outside it is an object. */
void *nabu_interp_box_int(int32_t v) {
    if (v >= -128 && v <= 127) return v == 0 ? nabu_box_zero(0) : (void *)(intptr_t)v;
    return nabu_interp_box_heap("java/lang/Integer", v);
}
int nabu_interp_heap_int(void *p, int32_t *v) {
    char k; int64_t bits;
    if ((uintptr_t)p < 0x100000000ull || (uintptr_t)p >= NABU_PTR_LIMIT || !nabu_interp_heap_box(p, &k, &bits) || k != 'I') return 0;
    *v = (int32_t)bits;
    return 1;
}
void *nabu_interp_box_long(int64_t v) {   /* a Long is always an object of its class: not an Integer (instanceof, getClass), and -128..127 are cached as Long.valueOf does */
    static void *cache[256];
    if (v >= -128 && v <= 127) {
        void **c = &cache[v + 128];
        if (*c == NULL) *c = nabu_interp_box_heap("java/lang/Long", v);
        return *c;
    }
    return nabu_interp_box_heap("java/lang/Long", v);
}
/* A boxed number that is an object: its kind ('D', 'F', 'J' or 'I') and bits; 0 when v is not one. */
int nabu_interp_heap_box(void *v, char *kind, int64_t *bits) {
    const char *rt = interp_type_name(v);
    if (rt == NULL || strncmp(rt, "java/lang/", 10) != 0) return 0;
    char k = strcmp(rt, "java/lang/Double") == 0 ? 'D' : strcmp(rt, "java/lang/Float") == 0 ? 'F' : strcmp(rt, "java/lang/Long") == 0 ? 'J' : strcmp(rt, "java/lang/Integer") == 0 ? 'I' : 0;
    if (k == 0) return 0;
    int fi = nabu_interp_field_index(rt, "value");
    *kind = k;
    *bits = ((int64_t *)((char *)v + sizeof(nabu_object)))[fi >= 0 ? fi : 0];
    return 1;
}
/* The text of a boxed number object, malloc'd; NULL when v is none. */
char *nabu_interp_number_text(void *v) {
    char k; int64_t bits;
    if (!nabu_interp_heap_box(v, &k, &bits)) return NULL;
    if (k == 'D') { double d; memcpy(&d, &bits, sizeof d); return nabu_interp_double_to_string(d); }
    if (k == 'F') { int32_t b = (int32_t)bits; float f; memcpy(&f, &b, sizeof f); return nabu_interp_float_to_string(f); }
    char t[32]; snprintf(t, sizeof t, "%lld", (int64_t)bits); return strdup(t);
}

/* A new object of a class: the class is loaded first so that the number of fields is right. */
static void *interp_new_object(const char *cname) {
    if (cname != NULL) nabu_classfile_load_class(cname);
    int fc = cname ? nabu_interp_field_count(cname) : 0;
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj != NULL && cname != NULL) {
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(cname, "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        int ic = nabu_get_interface_count(cname);
        if (ic > 0 && ti != NULL) RLX_SET(ti->interface_count, ic);
    }
    return obj;
}

/* A method of a class, its superclasses or (default methods) its interfaces: the first one that has code or is native. */
/* The class of an exception that nobody caught (NULL when there is none); the exception stays pending. */
/* An exception that nobody caught: its class (internal name) in cls and its message in msg (empty without one); the exception is
 * cleared. Returns 0 when there is none. */
int nabu_interp_take_exception(char *cls, int ccap, char *msg, int mcap) {
    void *exc = interp_pending_exception;
    if (exc == NULL) return 0;
    interp_pending_exception = NULL;
    const char *tn = interp_type_name(exc);
    snprintf(cls, (size_t)ccap, "%s", tn != NULL ? tn : "java/lang/Throwable");
    msg[0] = 0;
    int fi = nabu_interp_field_index("java/lang/Throwable", "detailMessage");
    if (fi >= 0 && fi < nabu_interp_field_count(cls)) {
        const char *m = (const char *)((void **)((char *)exc + sizeof(nabu_object)))[fi];
        if ((uintptr_t)m >= 0x100000000ull && (uintptr_t)m < NABU_PTR_LIMIT) snprintf(msg, (size_t)mcap, "%s", m);
    }
    return 1;
}
/* The class of an exception that nobody caught (NULL when there is none); the exception stays pending. */
const char *nabu_interp_uncaught_exception(void) {
    return interp_pending_exception != NULL ? interp_type_name(interp_pending_exception) : NULL;
}

/* The message of the uncaught exception (NULL when it has none), and of its cause chain when `cause_depth` > 0. */
const char *nabu_interp_uncaught_message(void) {
    void *ex = interp_pending_exception;
    if (ex == NULL) return NULL;
    static char text[4096];
    text[0] = 0;
    interp_pending_exception = NULL;
    for (int depth = 0; ex != NULL && depth < 6; depth++) {
        const char *tn = interp_type_name(ex);
        nabu_interp_method_t *gm = tn != NULL ? nabu_interp_resolve_in_hierarchy(tn, "getMessage", "()Ljava/lang/String;", 0) : NULL;
        nabu_interp_method_t *gc = tn != NULL ? nabu_interp_resolve_in_hierarchy(tn, "getCause", "()Ljava/lang/Throwable;", 0) : NULL;
        void *a[1] = { ex };
        const char *msg = gm != NULL ? (const char *)nabu_interp_invoke(gm, a, 1) : NULL;
        size_t used = strlen(text);
        snprintf(text + used, sizeof text - used, "%s%s%s%s", depth > 0 ? "\n  caused by " : "", depth > 0 && tn ? tn : "", depth > 0 && msg ? ": " : "", msg ? msg : "");
        void *cause = gc != NULL ? nabu_interp_invoke(gc, a, 1) : NULL;
        if (cause == ex) break;
        ex = cause;
    }
    return text;
}

/* The interpreter prefers a native to the bytecode of the same method: a method object for it, made once. */
WORLD_FN_STATIC(nabu_interp_method_t *, native_method_for, (const char *cls, const char *name, const char *desc), (cls, name, desc)) {
    typedef struct nm_entry { char *key; nabu_interp_method_t *m; struct nm_entry *next; } nm_entry;
    static nm_entry *buckets[256];
    char key[700];
    snprintf(key, sizeof key, "%s.%s%s", cls, name, desc);
    unsigned h = 5381;
    for (const char *p = key; *p; p++) h = h * 33 + (unsigned char)*p;
    for (nm_entry *e = buckets[h & 255]; e != NULL; e = e->next) if (strcmp(e->key, key) == 0) return e->m;
    void *nf = nabu_find_native(cls, name, desc);
    nabu_interp_method_t *m = NULL;
    if (nf != NULL) {
        m = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
        m->class_name = strdup(cls); m->name = strdup(name); m->desc = strdup(desc);
        m->is_native = 1; m->native_fn = nf; m->max_locals = 8; m->max_stack = 8;
    }
    nm_entry *e = (nm_entry *)malloc(sizeof(nm_entry));
    e->key = strdup(key); e->m = m; e->next = buckets[h & 255]; buckets[h & 255] = e;
    return m;
}

/* A dynamic constant (ldc of a CONSTANT_Dynamic): the bootstraps of java.lang.invoke.ConstantBootstraps that a class file can name.
 * Computed once. The value is in the form of the slot (a long or double fills the 64 bits). */
static void *condy_value(nabu_cp *cp, int idx);

/* A static argument of a bootstrap as a value: an int, a class, a string, or a dynamic constant that is computed now. */
static void *condy_static_arg(nabu_cp *cp, nabu_bootstrap_method_t *bm, int k) {
    const char *sa = k < bm->num_static_args ? bm->static_args[k] : NULL;
    if (sa == NULL) return NULL;
    if (strncmp(sa, "INT:", 4) == 0) return (void *)(intptr_t)atoi(sa + 4);
    if (strncmp(sa, "CL:", 3) == 0) return nabu_class_object_for_name(sa + 3);
    if (strncmp(sa, "FLOAT:", 6) == 0) return (void *)(intptr_t)atoi(sa + 6);
    if (strncmp(sa, "LONG:", 5) == 0) return (void *)(intptr_t)strtoll(sa + 5, NULL, 10);
    if (strncmp(sa, "DOUBLE:", 7) == 0) return (void *)(intptr_t)strtoll(sa + 7, NULL, 10);
    if (strncmp(sa, "DY:", 3) == 0) return condy_value(cp, atoi(sa + 3));
    return strdup(sa);
}

static void *condy_value(nabu_cp *cp, int idx) {
    typedef struct { nabu_cp *cp; int idx; void *val; } condy_cache_t;
    static condy_cache_t cache[256]; static int cached = 0;
    for (int i = 0; i < cached; i++) if (cache[i].cp == cp && cache[i].idx == idx) return cache[i].val;
    nabu_cp_entry *e = &cp->entries[idx];
    nabu_bootstrap_methods_t *bsm = cp->bootstrap_methods;
    nabu_bootstrap_method_t *bm = (bsm != NULL && e->ref_class >= 0 && e->ref_class < bsm->count) ? &bsm->methods[e->ref_class] : NULL;
    char *name = e->ref_nat > 0 ? nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name) : NULL;
    char *desc = e->ref_nat > 0 ? nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc) : NULL;
    const char *bn = bm != NULL && bm->bootstrap_name != NULL ? bm->bootstrap_name : "";
    void *val = NULL;
    char type_cls[256]; type_cls[0] = 0;   /* the class of a field or enum type: "Lpkg/Name;" gives "pkg/Name" */
    if (desc != NULL && desc[0] == 'L') { snprintf(type_cls, sizeof type_cls, "%s", desc + 1); char *semi = strchr(type_cls, ';'); if (semi) *semi = 0; }
    if (strcmp(bn, "java/lang/invoke/ConstantBootstraps.nullConstant") == 0) {
        val = NULL;
    } else if (strcmp(bn, "java/lang/invoke/ConstantBootstraps.primitiveClass") == 0 && name != NULL) {
        const char *pn = name[0] == 'I' ? "int" : name[0] == 'J' ? "long" : name[0] == 'Z' ? "boolean" : name[0] == 'B' ? "byte" : name[0] == 'S' ? "short"
                       : name[0] == 'C' ? "char" : name[0] == 'F' ? "float" : name[0] == 'D' ? "double" : "void";
        val = nabu_class_object_for_name(pn);
    } else if ((strcmp(bn, "java/lang/invoke/ConstantBootstraps.getStaticFinal") == 0 || strcmp(bn, "java/lang/invoke/ConstantBootstraps.enumConstant") == 0) && name != NULL) {
        /* the declaring class is the first static argument; without one the class of the constant's own type */
        const char *owner = (bm->num_static_args > 0 && bm->static_args[0] != NULL && strncmp(bm->static_args[0], "CL:", 3) == 0) ? bm->static_args[0] + 3 : type_cls;
        if (owner[0]) { ensure_clinit(owner); nabu_static_t *sl = static_slot(owner, name, 0); val = sl != NULL ? sl->value : NULL; }
    } else if (strcmp(bn, "java/lang/invoke/ConstantBootstraps.invoke") == 0 && bm->num_static_args > 0 && bm->static_args[0] != NULL
               && strncmp(bm->static_args[0], "MH:", 3) == 0) {
        /* a static method with constant arguments: "MH:cls/nameDESC", then ints, strings and classes */
        char mh[1024]; snprintf(mh, sizeof mh, "%s", bm->static_args[0] + 3);
        char *paren = strchr(mh, '(');
        char *slash = NULL; if (paren) for (char *q = mh; q < paren; q++) if (*q == '/') slash = q;
        if (paren != NULL && slash != NULL) {
            char cls[256], mname[128];
            snprintf(cls, sizeof cls, "%.*s", (int)(slash - mh), mh);
            snprintf(mname, sizeof mname, "%.*s", (int)(paren - slash - 1), slash + 1);
            void *a[16]; int na = 0;
            for (int k = 1; k < bm->num_static_args && na < 16; k++) a[na++] = condy_static_arg(cp, bm, k);
            nabu_classfile_load_class(cls);
            nabu_interp_method_t *target = nabu_interp_resolve_in_hierarchy(cls, mname, paren, 0);   /* a native comes before the JDK's bytecode */
            if (target != NULL) val = nabu_interp_invoke(target, a, na);
            else fprintf(stderr, "interp: dynamic constant: method not found %s.%s%s\n", cls, mname, paren);
        }
    } else if (strcmp(bn, "java/lang/invoke/ConstantBootstraps.explicitCast") == 0 && bm->num_static_args > 0 && desc != NULL) {
        /* (byte) 300, (long) 5, (double) 3: the value of the argument converted to the type of the constant */
        val = condy_static_arg(cp, bm, 0);
        int64_t iv = (int64_t)(intptr_t)val;
        const char *sa = bm->static_args[0];   /* "INT:", "LONG:", "FLOAT:", "DOUBLE:" ... when the argument is not an int */
        if (sa != NULL && (strncmp(sa, "FLOAT:", 6) == 0 || strncmp(sa, "DOUBLE:", 7) == 0)) {
            double dv0;
            if (sa[0] == 'F') { int b = (int)iv; float fv; memcpy(&fv, &b, sizeof fv); dv0 = fv; }
            else { memcpy(&dv0, &iv, sizeof dv0); }
            if (desc[0] == 'D') { int64_t b; memcpy(&b, &dv0, sizeof b); val = (void *)(intptr_t)b; goto explicit_done; }
            if (desc[0] == 'F') { float fv = (float)dv0; int b; memcpy(&b, &fv, sizeof b); val = (void *)(intptr_t)b; goto explicit_done; }
            iv = (int64_t)dv0; val = (void *)(intptr_t)iv;
        }
        switch (desc[0]) {
        case 'B': val = (void *)(intptr_t)(int8_t)iv; break;
        case 'S': val = (void *)(intptr_t)(int16_t)iv; break;
        case 'C': val = (void *)(intptr_t)(uint16_t)iv; break;
        case 'Z': val = (void *)(intptr_t)(iv & 1); break;
        case 'I': val = (void *)(intptr_t)(int32_t)iv; break;
        case 'J': val = (void *)(intptr_t)iv; break;
        case 'F': { float fv = (float)(int32_t)iv; int32_t b; memcpy(&b, &fv, sizeof b); val = (void *)(intptr_t)b; break; }
        case 'D': { double dv = (double)iv; int64_t b; memcpy(&b, &dv, sizeof b); val = (void *)(intptr_t)b; break; }
        default: break;   /* a reference stays as it is */
        }
        explicit_done:;
    } else if ((strcmp(bn, "java/lang/invoke/ConstantBootstraps.fieldVarHandle") == 0 || strcmp(bn, "java/lang/invoke/ConstantBootstraps.staticFieldVarHandle") == 0)
               && name != NULL && bm->num_static_args > 0 && bm->static_args[0] != NULL && strncmp(bm->static_args[0], "CL:", 3) == 0) {
        val = nabu_interp_varhandle_new(strstr(bn, "staticField") != NULL ? 1 : 0, bm->static_args[0] + 3, name);
    } else if (strcmp(bn, "java/lang/invoke/ConstantBootstraps.arrayVarHandle") == 0) {
        val = nabu_interp_varhandle_new(2, "", "");
    } else {
        fprintf(stderr, "interp: unsupported dynamic constant %s %s%s\n", bn, name ? name : "?", desc ? desc : "");
    }
    if (cached < 256) { cache[cached].cp = cp; cache[cached].idx = idx; cache[cached].val = val; cached++; }
    return val;
}

/* The ObjectMethods bootstrap of a record: toString ("Point[x=1, y=2]"), hashCode (31 * h + the hash of each component) and
 * equals (the same class and equal components). The getters are the static arguments from the third on ("FH:class\tname\tdesc"). */
static int record_field_eq(char kind, void *a, void *b) {
    if (kind == 'L' || kind == '[') {
        if (a == b) return 1;
        if (a == NULL || b == NULL) return 0;
        return nabu_interp_hash_code(a) == nabu_interp_hash_code(b) && strcmp(nabu_interp_object_to_string(a), nabu_interp_object_to_string(b)) == 0;
    }
    return a == b;
}

/* SwitchBootstraps.typeSwitch: the index of the first label from `restart` on that the target matches (-1 for null, the number
 * of labels when none). A label is a class ("CL:name"), an Integer ("INT:n") or a String; a null label is an enum constant. */
static int type_switch_index(void *target, int restart, nabu_bootstrap_method_t *bm) {
    if (target == NULL) return -1;
    if (restart < 0) restart = 0;
    for (int i = restart; i < bm->num_static_args; i++) {
        const char *l = bm->static_args[i];
        if (l == NULL) continue;
        int ident_int = (uintptr_t)target < 0x100000000ull;   /* an identity boxed int has no object behind it */
        if (strncmp(l, "CL:", 3) == 0) {
            if (ident_int ? (strcmp(l + 3, "java/lang/Integer") == 0 || strcmp(l + 3, "java/lang/Number") == 0 || strcmp(l + 3, "java/lang/Comparable") == 0 || strcmp(l + 3, "java/lang/Object") == 0)
                          : interp_instanceof(target, l + 3)) return i;
        }
        else if (strncmp(l, "EN:", 3) == 0) {
            const char *tab = strchr(l, '\t');
            if (tab != NULL && !ident_int) {
                char cls[256]; size_t cl = (size_t)(tab - (l + 3)); if (cl >= sizeof cls) cl = sizeof cls - 1;
                memcpy(cls, l + 3, cl); cls[cl] = 0;
                const char *rt = interp_type_name(target);
                if (rt != NULL && class_is_a(rt, cls, 0)) {
                    nabu_interp_method_t *nm = nabu_interp_resolve_in_hierarchy(rt, "name", "()Ljava/lang/String;", 0);
                    if (nm != NULL) {
                        void *a[1] = { target };
                        const char *en = (const char *)nabu_interp_invoke(nm, a, 1);
                        if (en != NULL && strcmp(en, tab + 1) == 0) return i;
                    }
                }
            }
        }
        else if (strncmp(l, "INT:", 4) == 0) {
            if (ident_int || interp_instanceof(target, "java/lang/Integer")) {
                char *t = nabu_interp_object_to_string(target); int eq = strcmp(t, l + 4) == 0; free(t);
                if (eq) return i;
            }
        } else if (!ident_int && interp_instanceof(target, "java/lang/String") && strcmp((const char *)target, l) == 0) return i;
    }
    return bm->num_static_args;
}

static void *record_object_method(const char *cls, nabu_bootstrap_method_t *bm, const char *mname, const char *mdesc, nabu_interp_frame_t *f) {
    int pcnt = count_params(mdesc);
    void *args[2] = { NULL, NULL };
    for (int i = pcnt - 1; i >= 0; i--) { void *v = pop(f); if (i < 2) args[i] = v; }
    void *self = args[0];
    int nfields = bm->num_static_args - 2;
    int is_to_string = strcmp(mname, "toString") == 0, is_hash = strcmp(mname, "hashCode") == 0;
    char *text = NULL; size_t tlen = 0, tcap = 0;
    int h = 0, same = 1;
    if (is_to_string) {
        const char *simple = strrchr(cls, '/'); simple = simple ? simple + 1 : cls;
        const char *dollar = strrchr(simple, '$'); if (dollar) { simple = dollar + 1; while (*simple >= '0' && *simple <= '9') simple++; }
        tcap = 64 + strlen(simple); text = (char *)malloc(tcap); snprintf(text, tcap, "%s[", simple); tlen = strlen(text);
    }
    if (!is_to_string && !is_hash) {
        /* a String, a boxed value and an array have no type name here: none of them is a record */
        const char *mine = self != NULL ? interp_type_name(self) : NULL, *other = args[1] != NULL ? interp_type_name(args[1]) : NULL;
        same = mine != NULL && other != NULL && strcmp(mine, other) == 0;
    }
    for (int k = 0; k < nfields && self != NULL && same; k++) {
        const char *a = bm->static_args[k + 2];
        if (a == NULL || strncmp(a, "FH:", 3) != 0) continue;
        char *copy = strdup(a + 3), *fname = strchr(copy, '\t'); char *fdesc = NULL;
        if (fname) { *fname++ = 0; fdesc = strchr(fname, '\t'); if (fdesc) *fdesc++ = 0; }
        int fi = fname ? nabu_interp_field_index(copy, fname) : -1;
        void *v = fi >= 0 ? ((void **)((char *)self + sizeof(nabu_object)))[fi] : NULL;
        void *w = (fi >= 0 && args[1] != NULL && !is_to_string && !is_hash) ? ((void **)((char *)args[1] + sizeof(nabu_object)))[fi] : NULL;
        char kind = fdesc ? fdesc[0] : 'L';
        if (is_to_string) {
            char tmp[64]; const char *piece; char *owned = NULL;
            if (kind == 'Z') piece = ((int)(intptr_t)v) ? "true" : "false";
            else if (kind == 'C') { nabu_char_text((unsigned)(intptr_t)v, tmp); piece = tmp; }
            else if (kind == 'D') { double d; memcpy(&d, &v, sizeof d); owned = nabu_interp_double_to_string(d); piece = owned; }
            else if (kind == 'F') { float fl; int bits = (int)(intptr_t)v; memcpy(&fl, &bits, sizeof fl); owned = nabu_interp_float_to_string(fl); piece = owned; }
            else if (kind == 'J') { snprintf(tmp, sizeof tmp, "%lld", (long long)(intptr_t)v); piece = tmp; }
            else if (kind == 'I' || kind == 'S' || kind == 'B') { snprintf(tmp, sizeof tmp, "%d", (int)(intptr_t)v); piece = tmp; }
            else { owned = nabu_interp_object_to_string(v); piece = owned; }
            size_t need = tlen + strlen(fname) + strlen(piece) + 8;
            if (need > tcap) { tcap = need * 2; text = (char *)realloc(text, tcap); }
            snprintf(text + tlen, tcap - tlen, "%s%s=%s", k > 0 ? ", " : "", fname, piece);
            tlen += strlen(text + tlen);   /* what was written (the buffer was sized for it above) */
            free(owned);
        } else if (is_hash) {
            int64_t bits = (int64_t)(intptr_t)v;
            int fh = (kind == 'L' || kind == '[') ? nabu_interp_hash_code(v) : (kind == 'J' || kind == 'D') ? (int)(bits ^ (int64_t)((uint64_t)bits >> 32)) : kind == 'Z' ? ((int)bits ? 1231 : 1237) : (int)bits;   /* as Long, Double and Boolean hash */
            h = 31 * h + fh;
        } else if (!record_field_eq(kind, v, w)) same = 0;
        free(copy);
    }
    if (is_to_string) {
        if (tlen + 2 > tcap) text = (char *)realloc(text, tlen + 2);
        text[tlen] = ']'; text[tlen + 1] = 0;
        return text;
    }
    if (is_hash) return (void *)(intptr_t)h;
    return (void *)(intptr_t)(same ? 1 : 0);
}

static nabu_interp_method_t *resolve_in_hierarchy_uncached(const char *cls, const char *name, const char *desc, int depth);
/* The answer for a (class, name, descriptor) as long as no method was registered since (a class load can add a more specific one). The walk
 * over superclasses and interfaces costs a hash probe and string compares per level, and invokevirtual asks it for every call it cannot cache. */
typedef struct { char *cls, *name, *desc; int epoch; nabu_interp_method_t *res; } resolve_cache_t;
#define RESOLVE_CACHE_SIZE 65536
static resolve_cache_t *resolve_cache = NULL;
WORLD_FN(nabu_interp_method_t *, nabu_interp_resolve_in_hierarchy, (const char *cls, const char *name, const char *desc, int depth), (cls, name, desc, depth)) {
    if (cls == NULL || name == NULL || desc == NULL || depth != 0) return resolve_in_hierarchy_uncached(cls, name, desc, depth);
    if (resolve_cache == NULL) resolve_cache = (resolve_cache_t *)calloc(RESOLVE_CACHE_SIZE, sizeof(resolve_cache_t));
    size_t h = method_key_hash(cls, name, desc); h ^= h >> 29;
    resolve_cache_t *e = &resolve_cache[h & (RESOLVE_CACHE_SIZE - 1)];
    int epoch = method_count_val;
    if (e->cls != NULL && e->epoch == epoch && strcmp(e->name, name) == 0 && strcmp(e->cls, cls) == 0 && strcmp(e->desc, desc) == 0) return e->res;
    nabu_interp_method_t *r = resolve_in_hierarchy_uncached(cls, name, desc, 0);
    if (epoch == method_count_val) {   /* nothing was loaded while resolving */
        free(e->cls); free(e->name); free(e->desc);
        e->cls = strdup(cls); e->name = strdup(name); e->desc = strdup(desc); e->epoch = epoch; e->res = r;
    }
    return r;
}

static nabu_interp_method_t *resolve_in_hierarchy_uncached(const char *cls, const char *name, const char *desc, int depth) {
    if (cls == NULL || depth > 40) return NULL;
    nabu_interp_method_t *nat = native_method_for(cls, name, desc);
    if (nat != NULL) return nat;
    nabu_interp_method_t *t = nabu_interp_find_method(cls, name, desc);
    if (t != NULL && (t->code != NULL || t->is_native)) return t;
    nabu_interp_method_t *sup = nabu_interp_resolve_in_hierarchy(nabu_class_super_name(cls), name, desc, depth + 1);
    int ic = nabu_get_interface_count(cls);
    char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    /* the default method of the most specific interface wins (B extends A, both with m(): B.m, whatever the order of the interfaces) */
    nabu_interp_method_t *best = NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) {
        nabu_interp_method_t *c = nabu_interp_resolve_in_hierarchy(ifs[i], name, desc, depth + 1);
        if (c == NULL) continue;
        if (best == NULL || (c->class_name != NULL && best->class_name != NULL && strcmp(c->class_name, best->class_name) != 0 && nabu_interp_class_is_a(c->class_name, best->class_name))) best = c;
    }
    /* what the superclass gives can be a default method of an interface that an interface of this class overrides (BasicValuedModelPart.getJdbcTypeCount over ValuedModelPart's) */
    if (sup != NULL && best != NULL && sup->class_name != NULL && best->class_name != NULL && strcmp(sup->class_name, best->class_name) != 0
            && nabu_interp_class_is_a(best->class_name, sup->class_name)) return best;
    if (sup != NULL) return sup;
    return best;
}

/* invokevirtual picks the method of the receiver's class (an override), invokespecial and an unfound method walk up from
 * the class that the instruction names (super.m(), an inherited method). Only for classes of the program: the JDK's
 * receivers can be anything, an identity boxed int as well. */
static nabu_interp_method_t *resolve_invoke_target(nabu_interp_frame_t *f, nabu_cp *cp, int idx, int op, nabu_interp_method_t *cur) {
    nabu_cp_entry *e = &cp->entries[idx];
    if ((e->tag != 10 && e->tag != 11) || e->ref_class <= 0 || e->ref_nat <= 0) return cur;
    const char *cname = nabu_cp_class_name(cp, e->ref_class);
    const char *mname = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_name);
    const char *mdesc = nabu_cp_utf8(cp, cp->entries[e->ref_nat].nat_desc);
    if (cname == NULL || mname == NULL || mdesc == NULL) return cur;
    int jdk = is_jdk_class(cname);
    /* the final types whose values are not objects of the interpreter (an int, a char *, a tagged box); a receiver of a type that
     * can be anything (Object, Number, ...) is looked at when it is an object */
    int plain = strcmp(cname, "java/lang/String") == 0 || strcmp(cname, "java/lang/Integer") == 0 || strcmp(cname, "java/lang/Long") == 0
        || strcmp(cname, "java/lang/Short") == 0 || strcmp(cname, "java/lang/Byte") == 0 || strcmp(cname, "java/lang/Character") == 0
        || strcmp(cname, "java/lang/Boolean") == 0 || strcmp(cname, "java/lang/Float") == 0 || strcmp(cname, "java/lang/Double") == 0;
    if (jdk && plain) return cur;
    if (op == 0xb6) {
        int pc = count_params(mdesc);
        if (f->stack_top > pc) {
            void *recv = f->stack[f->stack_top - 1 - pc];
            /* a JDK receiver is only looked at when it can be a heap pointer */
            const char *rt = (recv != NULL && (!jdk || (uintptr_t)recv == 0x570D007 || (uintptr_t)recv == 0x570D008 || ((uintptr_t)recv >= 0x100000000ull && (uintptr_t)recv < NABU_PTR_LIMIT)))
                ? interp_type_name(recv) : NULL;
            if (rt != NULL && (cur == NULL || cur->class_name == NULL || strcmp(rt, cur->class_name) != 0)) {
                nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, mname, mdesc, 0);
                if (t != NULL) return t;
            }
        }
    }
    if (cur == NULL || (cur->code == NULL && !cur->is_native)) {
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(cname, mname, mdesc, 0);
        if (t != NULL) return t;
    }
    return cur;
}

static void *invoke_plain(nabu_interp_method_t *m, void **args, int nargs);

/* A synchronized method holds the monitor of `this` (of the class for a static one) while it runs. */
/* "String mode" (see nabu_interp_mem.h): while a native that returns a String runs, its allocations are collected memory. Whatever
 * runs inside it (a call back into Java) starts in the normal mode again. */
#ifdef NABU_GC_BOEHM
/* The mode is read by every allocation, so it cannot be a NABU_TLS_VAR on Windows (that allocates its block with calloc, which asks for the
 * mode): there the value itself sits in the slot. */
#ifdef _WIN32
static DWORD str_mode_idx = TLS_OUT_OF_INDEXES;
__attribute__((constructor(101))) static void str_mode_init(void) { if (str_mode_idx == TLS_OUT_OF_INDEXES) str_mode_idx = TlsAlloc(); }
static inline int str_mode_get(void) { return (int)(intptr_t)nabu_tls_slot_get(str_mode_idx); }
static inline void str_mode_set(int v) { TlsSetValue(str_mode_idx, (void *)(intptr_t)v); }
#else
static __thread int str_mode_val;
#ifdef __APPLE__
static __attribute__((noinline)) int *str_mode_ptr(void) { __asm__ volatile(""); return &str_mode_val; }   /* see NABU_TLS_VAR in nabu_gc.h */
static inline int str_mode_get(void) { return *str_mode_ptr(); }
static inline void str_mode_set(int v) { *str_mode_ptr() = v; }
#else
static inline int str_mode_get(void) { return str_mode_val; }
static inline void str_mode_set(int v) { str_mode_val = v; }
#endif
#endif
int nabu_interp_str_mode(void) { return str_mode_get(); }
#define SET_STR_MODE(v) str_mode_set(v)
#else
#define SET_STR_MODE(v) ((void)0)
#endif
static int returns_string(const nabu_interp_method_t *m) {
    size_t l = m->desc != NULL ? strlen(m->desc) : 0;
    return l >= 19 && memcmp(m->desc + l - 19, ")Ljava/lang/String;", 19) == 0;
}
static void *invoke_plain_run(nabu_interp_method_t *m, void **args, int nargs);
static void *invoke_plain(nabu_interp_method_t *m, void **args, int nargs) {
#ifdef NABU_GC_BOEHM
    int saved = str_mode_get();
    str_mode_set(0);
    void *r = invoke_plain_run(m, args, nargs);
    str_mode_set(saved);
    return r;
#else
    return invoke_plain_run(m, args, nargs);
#endif
}

static void *nabu_interp_invoke_held(nabu_interp_method_t *m, void **args, int nargs);
void *nabu_interp_invoke(nabu_interp_method_t *m, void **args, int nargs) {
    int sv = world_suspend();   /* Java code runs without the world lock (a native that calls back holds it) */
    void *r = nabu_interp_invoke_held(m, args, nargs);
    world_resume(sv);
    return r;
}
static void *nabu_interp_invoke_held(nabu_interp_method_t *m, void **args, int nargs) {
    if (m != NULL && (m->access & 0x0020) && !m->is_native && m->code != NULL) {
        void *lock = (m->access & 0x0008) ? nabu_class_object_for_name(m->class_name) : (nargs > 0 ? args[0] : NULL);
        if (lock != NULL) {
            nabu_interp_monitor_enter(lock);
            void *r = invoke_plain(m, args, nargs);
            nabu_interp_monitor_exit(lock);
            return r;
        }
    }
    return invoke_plain(m, args, nargs);
}

static void *invoke_plain_run(nabu_interp_method_t *m, void **args, int nargs) {
    if (m == NULL) return NULL;
    if (stack_overflowed()) return NULL;
    { static int trace_calls = -1; if (trace_calls < 0) trace_calls = getenv("NABU_TRACE_CALLS") != NULL;
      static const char *trace_only = (const char *)1;   /* NABU_TRACE_ONLY=prefix: only the calls of the classes that start with it */
      if (trace_only == (const char *)1) trace_only = getenv("NABU_TRACE_ONLY");
      if (trace_calls && (trace_only == NULL || (m->class_name != NULL && strncmp(m->class_name, trace_only, strlen(trace_only)) == 0))) { fprintf(stderr, "call %s.%s%s", m->class_name ? m->class_name : "?", m->name ? m->name : "?", m->desc ? m->desc : "");
          if (trace_calls == 1 && getenv("NABU_TRACE_ARGS") != NULL) { fprintf(stderr, " ["); for (int ai = 0; ai < nargs && ai < 4; ai++) { const char *tn = args[ai] != NULL && (uintptr_t)args[ai] > 0x100000000ull && (uintptr_t)args[ai] < NABU_PTR_LIMIT ? interp_type_name(args[ai]) : NULL; { const char *mem = tn != NULL ? nabu_trace_member(args[ai]) : NULL; fprintf(stderr, "%s%p%s%s%s%s", ai ? "," : "", args[ai], tn ? ":" : "", tn ? tn : "", mem ? "=" : "", mem ? mem : ""); } } fprintf(stderr, "]"); }
          fprintf(stderr, "\n"); } }
    if (!RLX_GET(m->clinit_ok) && m->class_name != NULL && m->name != NULL && strcmp(m->name, "<clinit>") != 0) {
        ensure_clinit(m->class_name);
        if (clinit_is_final(m->class_name)) RLX_SET(m->clinit_ok, 1);   /* a class that is initialized (or never is) stays so */
    }
    /* If JIT-compiled and not deoptimized, call the compiled function directly. */
#if 1   /* JIT: also on Windows */
    if (__atomic_load_n(&m->compiled_fn, __ATOMIC_ACQUIRE) != NULL && !RLX_GET(m->deoptimized)) return jit_invoke(m, args, nargs);
#endif
    /* Hot method detection: increment call counter. */
    int cc = RLX_GET(m->call_count) + 1; RLX_SET(m->call_count, cc);
    if ((cc >= jit_threshold() || (cc == 1 && has_loop(m))) && !RLX_GET(m->jit_attempted) && m->code != NULL && m->code_len > 0
        && interp_jit_compiling == 0) {
        if (__atomic_exchange_n(&m->jit_attempted, 1, __ATOMIC_ACQ_REL)) goto jit_done;   /* another thread is on it */
        /* Attempt JIT compilation for any bytecode. The Cranelift JIT will
         * return NULL if it cannot handle the bytecode. */
        RLX_SET(jit_deferred, 0);
        void *compiled = nabu_jit_try_compile(m);
        if (compiled == NULL && RLX_GET(jit_deferred) && m->jit_retries < 8) { m->jit_retries++; RLX_SET(m->jit_attempted, 0); RLX_SET(m->call_count, 0); }   /* a class it names is not initialized yet: later */
        if (compiled != NULL) {
            __atomic_store_n(&m->compiled_fn, compiled, __ATOMIC_RELEASE);
#if 1   /* JIT: also on Windows */
            return jit_invoke(m, args, nargs);   /* this call too */
#endif
        }
    }
    jit_done:;
    /* The natives of PrintStream are those of System.out and System.err; a stream the program made writes where it was told to */
    if (m->is_native && nargs > 0 && (uintptr_t)args[0] >= 0x100000000ull && (uintptr_t)args[0] < NABU_PTR_LIMIT && strcmp(m->class_name, "java/io/PrintStream") == 0) {
        nabu_interp_method_t *own = nabu_interp_find_method(m->class_name, m->name, m->desc);
        if (own != NULL && own != m && own->code != NULL) return nabu_interp_invoke(own, args, nargs);
    }
    if (m->is_native) {
        nabu_interp_frame_t *f = frame_new(m);
        f->caller = interp_cur_frame; interp_cur_frame = f;   /* a native is a frame of the trace too (Native Method) */
        if (m->native_fn != NULL) {
            typedef void (*native_fn_t)(nabu_interp_frame_t *, void **, int);
            int reent = RLX_GET(m->reentrant);
            if (reent == 0) { reent = nabu_native_is_reentrant(m->class_name, m->name) ? 1 : 2; RLX_SET(m->reentrant, reent); }
            int counts = reent != 1;   /* a native that only calls Java (reflection) is no reason to hold the turn */
            if (counts) interp_native_depth++;
            SET_STR_MODE(returns_string(m));
            if (nargs > 0 && (uintptr_t)args[0] == 0x570D008) {
                /* System.err: the PrintStream natives write to stdout, so for the call fd 1 is the standard error */
                fflush(stdout);
#ifdef _WIN32
                int saved = _dup(1); _dup2(2, 1);
#else
                int saved = dup(1); dup2(2, 1);
#endif
                ((native_fn_t)m->native_fn)(f, args, nargs);
                fflush(stdout);
#ifdef _WIN32
                _dup2(saved, 1); _close(saved);
#else
                dup2(saved, 1); close(saved);
#endif
            } else
            ((native_fn_t)m->native_fn)(f, args, nargs);
            SET_STR_MODE(0);
            if (counts) interp_native_depth--;
        }
        void *r = f->has_result ? f->result : NULL;
        interp_cur_frame = f->caller;
        frame_free(f);
        return r;
    }
    nabu_interp_frame_t *f = frame_new(m);
    place_args(f, m, args, nargs);
    f->caller = interp_cur_frame; interp_cur_frame = f;
    void *result = NULL;
    int running = 1;
    int prev_active = interp_jmp_active;
    jmp_buf prev_jmp;
    if (interp_jmp_active) {
        memcpy(prev_jmp, interp_jmp_buf, sizeof(jmp_buf));
    }
    interp_jmp_active = 1;
    int prev_pc = -1;
    while (running && f->pc < m->code_len) {
        if (setjmp(interp_jmp_buf) != 0) {
            void *exc = interp_pending_exception;
            interp_pending_exception = NULL;
            int found = 0;
            if (getenv("NABU_TRACE_EXC") != NULL && exc != NULL && ((nabu_object *)exc)->type != NULL) fprintf(stderr, "unwinding %s through %s.%s pc=%d\n", ((nabu_type_info *)((nabu_object *)exc)->type)->name, m->class_name, m->name, f->pc);
            for (int h = 0; h < m->exc_count; h++) {
                if (f->op_pc >= m->exc_start_pc[h] && f->op_pc < m->exc_end_pc[h]) {   /* the instruction that threw (not the one after it: a call right before a try block is not in it) */
                    int type_idx = m->exc_type_idx[h];
                    int match = 0;
                    if (type_idx == 0) {
                        match = 1;
                    } else {
                        char *tname = NULL;
                        if (m->const_pool != NULL && type_idx < m->const_pool->count) {
                            tname = nabu_cp_class_name(m->const_pool, type_idx);
                        }
                        if (tname == NULL) match = 1;
                        else if (exc != NULL) {
                            nabu_type_info *cur = ((nabu_object *)exc)->type;
                            while (cur != NULL) {
                                if (cur->name && strcmp(cur->name, tname) == 0) { match = 1; break; }
                                cur = cur->super_type;
                            }
                            if (!match) match = exception_is(exc, tname);   /* a user exception's superclasses are in the class hierarchy */
                        }
                    }
                    if (match) {
                        f->pc = m->exc_handler_pc[h];
                        push(f, exc);
                        found = 1;
                        break;
                    }
                }
            }
            if (!found) {
                interp_pending_exception = exc;
                running = 0;
            }
            continue;
        }
        if (f->pc <= prev_pc && (RLX_SET(interp_poll_budget, RLX_GET(interp_poll_budget) - 1), RLX_GET(interp_poll_budget)) <= 0) interp_safepoint();   /* a backward branch: a place to give the turn up */
        prev_pc = f->pc;
        f->op_pc = f->pc;
        unsigned char op = m->code[f->pc++];


        switch (op) {
            case 0x00: break;
            case 0x01: push(f, NULL); break;
            case 0x02: push(f, (void *)(intptr_t)-1); break;
            case 0x03: push(f, (void *)(intptr_t)0); break;
            case 0x04: push(f, (void *)(intptr_t)1); break;
            case 0x05: push(f, (void *)(intptr_t)2); break;
            case 0x06: push(f, (void *)(intptr_t)3); break;
            case 0x07: push(f, (void *)(intptr_t)4); break;
            case 0x08: push(f, (void *)(intptr_t)5); break;
            case 0x09: push(f, (void *)(intptr_t)0L); break;
            case 0x0a: push(f, (void *)(intptr_t)1L); break;
            case 0x0b: { float v = 0.0f; int bits; memcpy(&bits, &v, sizeof(bits)); push(f, (void *)(intptr_t)bits); break; }
            case 0x0c: { float v = 1.0f; int bits; memcpy(&bits, &v, sizeof(bits)); push(f, (void *)(intptr_t)bits); break; }
            case 0x0d: { float v = 2.0f; int bits; memcpy(&bits, &v, sizeof(bits)); push(f, (void *)(intptr_t)bits); break; }
            case 0x0e: { double v = 0.0; int64_t bits; memcpy(&bits, &v, sizeof(bits)); push(f, (void *)(intptr_t)bits); break; }
            case 0x0f: { double v = 1.0; int64_t bits; memcpy(&bits, &v, sizeof(bits)); push(f, (void *)(intptr_t)bits); break; }
            case 0x10: { int8_t v = (int8_t)m->code[f->pc++]; push(f, (void *)(intptr_t)v); break; }
            case 0x11: { int16_t v = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2; push(f, (void *)(intptr_t)v); break; }
            case 0x12: {
                int idx = m->code[f->pc++];
                void *val = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 3) val = (void *)(intptr_t)e->int_val;
                    else if (e->tag == 4) val = (void *)(intptr_t)e->int_val; /* float bits */
                    else if (e->tag == 5) val = (void *)(intptr_t)e->long_val; /* long */
                    else if (e->tag == 6) val = (void *)(intptr_t)e->long_val; /* double bits */
                    else if (e->tag == 7) { char *cn = nabu_cp_class_name(m->const_pool, idx); val = cn ? nabu_class_object_for_name(cn) : NULL; } /* handle (char*) */
                    else if (e->tag == 8) { char *s = nabu_cp_utf8(m->const_pool, e->str_index); val = s ? (void *)nabu_interp_intern(s) : NULL; }
                    else if (e->tag == 17) val = condy_value(m->const_pool, idx);
                }
                push(f, val);
                break;
            }
            case 0x13: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *val = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 3) val = (void *)(intptr_t)e->int_val;
                    else if (e->tag == 4) val = (void *)(intptr_t)e->int_val;
                    else if (e->tag == 5) val = (void *)(intptr_t)e->long_val;
                    else if (e->tag == 6) val = (void *)(intptr_t)e->long_val;
                    else if (e->tag == 7) { char *cn = nabu_cp_class_name(m->const_pool, idx); val = cn ? nabu_class_object_for_name(cn) : NULL; }
                    else if (e->tag == 8) { char *s = nabu_cp_utf8(m->const_pool, e->str_index); val = s ? (void *)nabu_interp_intern(s) : NULL; }
                    else if (e->tag == 17) val = condy_value(m->const_pool, idx);
                }
                push(f, val);
                break;
            }
            case 0x14: { /* ldc2_w */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *val = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 5) val = (void *)(intptr_t)e->long_val;
                    else if (e->tag == 6) val = (void *)(intptr_t)e->long_val;
                    else if (e->tag == 17) val = condy_value(m->const_pool, idx);
                }
                push(f, val);
                break;
            }
            case 0x15: { int idx = m->code[f->pc++]; push(f, f->locals[idx]); break; }
            case 0x19: { int idx = m->code[f->pc++]; push(f, f->locals[idx]); break; }
            case 0x1a: push(f, f->locals[0]); break;
            case 0x1b: push(f, f->locals[1]); break;
            case 0x1c: push(f, f->locals[2]); break;
            case 0x1d: push(f, f->locals[3]); break;
            case 0x2a: push(f, f->locals[0]); break;
            case 0x2b: push(f, f->locals[1]); break;
            case 0x2c: push(f, f->locals[2]); break;
            case 0x2d: push(f, f->locals[3]); break;
            /* long/float/double locals load */
            case 0x16: { int idx = m->code[f->pc++]; push(f, f->locals[idx]); break; }
            case 0x1e: push(f, f->locals[0]); break;
            case 0x1f: push(f, f->locals[1]); break;
            case 0x20: push(f, f->locals[2]); break;
            case 0x21: push(f, f->locals[3]); break;
            case 0x17: { int idx = m->code[f->pc++]; push(f, f->locals[idx]); break; }
            case 0x22: push(f, f->locals[0]); break;
            case 0x23: push(f, f->locals[1]); break;
            case 0x24: push(f, f->locals[2]); break;
            case 0x25: push(f, f->locals[3]); break;
            case 0x18: { int idx = m->code[f->pc++]; push(f, f->locals[idx]); break; }
            case 0x26: push(f, f->locals[0]); break;
            case 0x27: push(f, f->locals[1]); break;
            case 0x28: push(f, f->locals[2]); break;
            case 0x29: push(f, f->locals[3]); break;
            case 0x36: { int idx = m->code[f->pc++]; f->locals[idx] = pop(f); break; }
            case 0x3a: { int idx = m->code[f->pc++]; f->locals[idx] = pop(f); break; }
            case 0x3b: f->locals[0] = pop(f); break;
            case 0x3c: f->locals[1] = pop(f); break;
            case 0x3d: f->locals[2] = pop(f); break;
            case 0x3e: f->locals[3] = pop(f); break;
            case 0x2e: { /* iaload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                int v = 0;
                if (arr != NULL) v = *(int *)((char *)arr + 8 + idx * 4);
                push(f, (void *)(intptr_t)v);
                break;
            }
            case 0x32: { /* aaload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                void *v = NULL;
                if (arr != NULL) v = SLOT_GET(((void **)((char *)arr + 8))[idx]);
                push(f, v);
                break;
            }
            case 0x33: { /* baload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                int v = 0;
                if (arr != NULL) v = (signed char)*((char *)arr + 8 + idx);
                push(f, (void *)(intptr_t)v);
                break;
            }
            case 0x34: { /* caload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                int v = 0;
                if (arr != NULL) v = *(unsigned short *)((char *)arr + 8 + idx * 2);
                push(f, (void *)(intptr_t)v);
                break;
            }
            case 0x35: { /* saload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                int v = 0;
                if (arr != NULL) v = *(short *)((char *)arr + 8 + idx * 2);
                push(f, (void *)(intptr_t)v);
                break;
            }
            case 0x2f: { /* laload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                int64_t v = 0;
                if (arr != NULL) v = *(int64_t *)((char *)arr + 8 + (size_t)idx * 8);
                push(f, (void *)(intptr_t)v);
                break;
            }
            case 0x30: { /* faload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                float v = 0.0f;
                if (arr != NULL) v = *(float *)((char *)arr + 8 + (size_t)idx * 4);
                int bits; memcpy(&bits, &v, sizeof(bits));
                push(f, (void *)(intptr_t)bits);
                break;
            }
            case 0x31: { /* daload */
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                double v = 0.0;
                if (arr != NULL) v = *(double *)((char *)arr + 8 + (size_t)idx * 8);
                int64_t bits; memcpy(&bits, &v, sizeof(bits));
                push(f, (void *)(intptr_t)bits);
                break;
            }
            case 0x4b: f->locals[0] = pop(f); break;
            case 0x4c: f->locals[1] = pop(f); break;
            case 0x4d: f->locals[2] = pop(f); break;
            case 0x4e: f->locals[3] = pop(f); break;
            /* long/float/double stores */
            case 0x37: { int idx = m->code[f->pc++]; f->locals[idx] = pop(f); break; }
            case 0x3f: f->locals[0] = pop(f); break;
            case 0x40: f->locals[1] = pop(f); break;
            case 0x41: f->locals[2] = pop(f); break;
            case 0x42: f->locals[3] = pop(f); break;
            case 0x38: { int idx = m->code[f->pc++]; f->locals[idx] = pop(f); break; }
            case 0x43: f->locals[0] = pop(f); break;
            case 0x44: f->locals[1] = pop(f); break;
            case 0x45: f->locals[2] = pop(f); break;
            case 0x46: f->locals[3] = pop(f); break;
            case 0x39: { int idx = m->code[f->pc++]; f->locals[idx] = pop(f); break; }
            case 0x47: f->locals[0] = pop(f); break;
            case 0x48: f->locals[1] = pop(f); break;
            case 0x49: f->locals[2] = pop(f); break;
            case 0x4a: f->locals[3] = pop(f); break;
            case 0x4f: { /* iastore */
                int val = (int)(intptr_t)pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(int *)((char *)arr + 8 + idx * 4) = val;
                break;
            }
            case 0x53: { /* aastore */
                void *val = pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL && val != NULL && interp_array_store_bad(arr, val, strict_nulls(m))) {
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                    running = 0; break;
                }
                if (arr != NULL) SLOT_SET(((void **)((char *)arr + 8))[idx], val);
                break;
            }
            case 0x54: { /* bastore */
                int val = (int)(intptr_t)pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *((char *)arr + 8 + idx) = (char)val;
                break;
            }
            case 0x55: { /* castore */
                int val = (int)(intptr_t)pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(unsigned short *)((char *)arr + 8 + idx * 2) = (unsigned short)val;
                break;
            }
            case 0x56: { /* sastore */
                int val = (int)(intptr_t)pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(short *)((char *)arr + 8 + idx * 2) = (short)val;
                break;
            }
            case 0x50: { /* lastore */
                int64_t val = (int64_t)(intptr_t)pop(f);
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(int64_t *)((char *)arr + 8 + (size_t)idx * 8) = val;
                break;
            }
            case 0x51: { /* fastore */
                int bits = (int)(intptr_t)pop(f);
                float val; memcpy(&val, &bits, sizeof(val));
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(float *)((char *)arr + 8 + (size_t)idx * 4) = val;
                break;
            }
            case 0x52: { /* dastore */
                int64_t bits = (int64_t)(intptr_t)pop(f);
                double val; memcpy(&val, &bits, sizeof(val));
                int idx = (int)(intptr_t)pop(f);
                void *arr = pop(f);
                INTERP_ARRAY_CHECK(arr, idx)
                if (arr != NULL) *(double *)((char *)arr + 8 + (size_t)idx * 8) = val;
                break;
            }
            case 0x57: pop(f); break;
            case 0x58: {   /* pop2: one long or double, or two others */
                if (wide_masks_of(m)[f->pc - 1] & 1) pop(f); else { pop(f); pop(f); }
                break;
            }
            case 0x59: { void *v = f->stack[f->stack_top-1]; push(f, v); break; }
            case 0x5a: { /* dup_x1: ..., a, b → ..., b, a, b */
                void *v1 = pop(f); void *v2 = pop(f);
                push(f, v1); push(f, v2); push(f, v1);
                break;
            }
            case 0x5b: { /* dup_x2: ..., a, b, c → ..., c, a, b, c (b a long: ..., b, c → c, b, c) */
                unsigned char mk = wide_masks_of(m)[f->pc - 1];
                void *v1 = pop(f); void *v2 = pop(f);
                if (mk & 2) { push(f, v1); push(f, v2); push(f, v1); }
                else { void *v3 = pop(f); push(f, v1); push(f, v3); push(f, v2); push(f, v1); }
                break;
            }
            case 0x5c: { /* dup2: a long or double, or the two values on top */
                unsigned char mk = wide_masks_of(m)[f->pc - 1];
                void *v1 = pop(f);
                if (mk & 1) { push(f, v1); push(f, v1); }
                else { void *v2 = pop(f); push(f, v2); push(f, v1); push(f, v2); push(f, v1); }
                break;
            }
            case 0x5d: { /* dup2_x1 */
                unsigned char mk = wide_masks_of(m)[f->pc - 1];
                void *v1 = pop(f); void *v2 = pop(f);
                if (mk & 1) { push(f, v1); push(f, v2); push(f, v1); }
                else { void *v3 = pop(f); push(f, v2); push(f, v1); push(f, v3); push(f, v2); push(f, v1); }
                break;
            }
            case 0x5e: { /* dup2_x2 */
                unsigned char mk = wide_masks_of(m)[f->pc - 1];
                void *v1 = pop(f); void *v2 = pop(f);
                if ((mk & 1) && (mk & 2)) { push(f, v1); push(f, v2); push(f, v1); }
                else if (mk & 1) { void *v3 = pop(f); push(f, v1); push(f, v3); push(f, v2); push(f, v1); }
                else {
                    void *v3 = pop(f);
                    if (mk & 4) { push(f, v2); push(f, v1); push(f, v3); push(f, v2); push(f, v1); }
                    else { void *v4 = pop(f); push(f, v2); push(f, v1); push(f, v4); push(f, v3); push(f, v2); push(f, v1); }
                }
                break;
            }
            case 0x5f: { /* swap: ..., a, b → ..., b, a */
                void *v1 = pop(f); void *v2 = pop(f);
                push(f, v1); push(f, v2);
                break;
            }
            case 0x60: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a+b)); break; }
            case 0x64: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a-b)); break; }
            case 0x68: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a*b)); break; }
            case 0x6c: {
                int b = (int)(intptr_t)pop(f);
                int a = (int)(intptr_t)pop(f);
                if (b == 0) {
                    jit_host_throw_arith_i();
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                    running = 0; break;
                }
                push(f, (void *)(intptr_t)(b == -1 ? (int)(0u - (unsigned)a) : a / b)); break;
            }
            case 0x70: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f);
                if (b == 0) { jit_host_throw_arith_i(); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                push(f,(void*)(intptr_t)(b==-1?0:a%b)); break; }
            case 0x74: { int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(-a)); break; }
            /* long/float/double arithmetic */
            case 0x61: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a+b)); break; }
            case 0x62: { int bb=(int)(intptr_t)pop(f); int aa=(int)(intptr_t)pop(f); float fb,fa; memcpy(&fb,&bb,sizeof(fb)); memcpy(&fa,&aa,sizeof(fa)); float r=fa+fb; int rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x63: { int64_t bb=(int64_t)(intptr_t)pop(f); int64_t aa=(int64_t)(intptr_t)pop(f); double db,da; memcpy(&db,&bb,sizeof(db)); memcpy(&da,&aa,sizeof(da)); double r=da+db; int64_t rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x65: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a-b)); break; }
            case 0x66: { int bb=(int)(intptr_t)pop(f); int aa=(int)(intptr_t)pop(f); float fb,fa; memcpy(&fb,&bb,sizeof(fb)); memcpy(&fa,&aa,sizeof(fa)); float r=fa-fb; int rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x67: { int64_t bb=(int64_t)(intptr_t)pop(f); int64_t aa=(int64_t)(intptr_t)pop(f); double db,da; memcpy(&db,&bb,sizeof(db)); memcpy(&da,&aa,sizeof(da)); double r=da-db; int64_t rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x69: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a*b)); break; }
            case 0x6a: { int bb=(int)(intptr_t)pop(f); int aa=(int)(intptr_t)pop(f); float fb,fa; memcpy(&fb,&bb,sizeof(fb)); memcpy(&fa,&aa,sizeof(fa)); float r=fa*fb; int rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x6b: { int64_t bb=(int64_t)(intptr_t)pop(f); int64_t aa=(int64_t)(intptr_t)pop(f); double db,da; memcpy(&db,&bb,sizeof(db)); memcpy(&da,&aa,sizeof(da)); double r=da*db; int64_t rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x6d: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); if (b == 0) { interp_pending_exc("java/lang/ArithmeticException", "/ by zero"); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; } push(f,(void*)(intptr_t)(b==-1?(int64_t)(0ull-(uint64_t)a):a/b)); break; }
            case 0x6e: { float b=S2F(pop(f)); float a=S2F(pop(f)); push(f,F2S(a/b)); break; }
            case 0x6f: { double b=S2D(pop(f)); double a=S2D(pop(f)); push(f,D2S(a/b)); break; }
            case 0x71: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); if (b == 0) { interp_pending_exc("java/lang/ArithmeticException", "/ by zero"); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; } push(f,(void*)(intptr_t)(b==-1?0:a%b)); break; }
            case 0x72: { float b=S2F(pop(f)); float a=S2F(pop(f)); push(f,F2S(fmodf(a,b))); break; }
            case 0x73: { double b=S2D(pop(f)); double a=S2D(pop(f)); push(f,D2S(fmod(a,b))); break; }
            case 0x75: { int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(-a)); break; }
            case 0x76: { int a=(int)(intptr_t)pop(f); float fa; memcpy(&fa,&a,sizeof(fa)); float r=-fa; int rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x77: { int64_t a=(int64_t)(intptr_t)pop(f); double da; memcpy(&da,&a,sizeof(da)); double r=-da; int64_t rb; memcpy(&rb,&r,sizeof(rb)); push(f,(void*)(intptr_t)rb); break; }
            case 0x78: { int sh=(int)(intptr_t)pop(f); int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(int)((unsigned int)v<<(sh&31))); break; }
            case 0x7a: { int sh=(int)(intptr_t)pop(f); int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(v>>(sh&31))); break; }
            case 0x80: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a|b)); break; }
            case 0x79: { int s=(int)(intptr_t)pop(f); int64_t v=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(int64_t)((uint64_t)v<<(s&63))); break; }
            case 0x7b: { int s=(int)(intptr_t)pop(f); int64_t v=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(v>>(s&63))); break; }
            case 0x7c: { int s=(int)(intptr_t)pop(f); int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)((int)((unsigned int)v>>(s&31)))); break; }
            case 0x7d: { int s=(int)(intptr_t)pop(f); int64_t v=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)((uint64_t)v>>(s&63))); break; }
            case 0x7e: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a&b)); break; }
            case 0x7f: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a&b)); break; }
            case 0x81: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a|b)); break; }
            case 0x82: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a^b)); break; }
            case 0x83: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(a^b)); break; }
            /* comparisons */
            case 0x94: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); int r = (a>b)?1:((a<b)?-1:0); push(f,(void*)(intptr_t)r); break; }
            case 0x95: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); float fb,fa; memcpy(&fb,&b,sizeof(fb)); memcpy(&fa,&a,sizeof(fa)); int r; if (fa>fb) r=1; else if (fa<fb) r=-1; else if (fa==fb) r=0; else r=-1; push(f,(void*)(intptr_t)r); break; }
            case 0x96: { int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f); float fb,fa; memcpy(&fb,&b,sizeof(fb)); memcpy(&fa,&a,sizeof(fa)); int r; if (fa>fb) r=1; else if (fa<fb) r=-1; else if (fa==fb) r=0; else r=1; push(f,(void*)(intptr_t)r); break; }
            case 0x97: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); double db,da; memcpy(&db,&b,sizeof(db)); memcpy(&da,&a,sizeof(da)); int r; if (da>db) r=1; else if (da<db) r=-1; else if (da==db) r=0; else r=-1; push(f,(void*)(intptr_t)r); break; }
            case 0x98: { int64_t b=(int64_t)(intptr_t)pop(f); int64_t a=(int64_t)(intptr_t)pop(f); double db,da; memcpy(&db,&b,sizeof(db)); memcpy(&da,&a,sizeof(da)); int r; if (da>db) r=1; else if (da<db) r=-1; else if (da==db) r=0; else r=1; push(f,(void*)(intptr_t)r); break; }
            /* conversions */
            case 0x85: { int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(int64_t)v); break; }
            case 0x86: { int v=(int)(intptr_t)pop(f); push(f,F2S((float)v)); break; }
            case 0x87: { int v=(int)(intptr_t)pop(f); push(f,D2S((double)v)); break; }
            case 0x88: { int64_t v=(int64_t)(intptr_t)pop(f); push(f,(void*)(intptr_t)(int)v); break; }
            case 0x89: { int64_t v=(int64_t)(intptr_t)pop(f); push(f,F2S((float)v)); break; }
            case 0x8a: { int64_t v=(int64_t)(intptr_t)pop(f); push(f,D2S((double)v)); break; }
            case 0x8b: { float v=S2F(pop(f)); push(f,(void*)(intptr_t)J_D2I((double)v)); break; }
            case 0x8c: { float v=S2F(pop(f)); push(f,(void*)(intptr_t)J_D2L((double)v)); break; }
            case 0x8d: { float v=S2F(pop(f)); push(f,D2S((double)v)); break; }
            case 0x8e: { double v=S2D(pop(f)); push(f,(void*)(intptr_t)J_D2I(v)); break; }
            case 0x8f: { double v=S2D(pop(f)); push(f,(void*)(intptr_t)J_D2L(v)); break; }
            case 0x90: { double v=S2D(pop(f)); push(f,F2S((float)v)); break; }
            case 0x84: { int idx=m->code[f->pc++]; int8_t inc=(int8_t)m->code[f->pc++]; f->locals[idx]=(void*)(intptr_t)((int)(intptr_t)f->locals[idx]+inc); break; }
            case 0x91: { int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(signed char)v); break; }
            case 0x92: { int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(unsigned short)v); break; }
            case 0x93: { int v=(int)(intptr_t)pop(f); push(f,(void*)(intptr_t)(short)v); break; }
            case 0x99: case 0x9a: case 0x9b: case 0x9c: case 0x9d: case 0x9e: {
                int16_t off = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2;
                int v = (int)(intptr_t)pop(f);
                if (op==0x99 && v==0) f->pc += off-3;
                if (op==0x9a && v!=0) f->pc += off-3;
                if (op==0x9b && v<0) f->pc += off-3;
                if (op==0x9c && v>=0) f->pc += off-3;
                if (op==0x9d && v>0) f->pc += off-3;
                if (op==0x9e && v<=0) f->pc += off-3;
                break;
            }
            case 0x9f: case 0xa0: case 0xa1: case 0xa2: case 0xa3: case 0xa4: {
                int16_t off = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2;
                int b=(int)(intptr_t)pop(f); int a=(int)(intptr_t)pop(f);
                int br=0;
                if (op==0x9f && a==b) br=1;
                if (op==0xa0 && a!=b) br=1;
                if (op==0xa1 && a<b) br=1;
                if (op==0xa2 && a>=b) br=1;
                if (op==0xa3 && a>b) br=1;
                if (op==0xa4 && a<=b) br=1;
                if (br) f->pc += off-3;
                break;
            }
            case 0xa5: case 0xa6: { /* if_acmpeq / if_acmpne */
                int16_t off = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2;
                void *b = pop(f);
                void *a = pop(f);
                int br = (op == 0xa5) ? (a == b) : (a != b);
                if (br) f->pc += off-3;
                break;
            }
            case 0xc6: case 0xc7: { /* ifnull / ifnonnull */
                int16_t off = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2;
                void *v = pop(f);
                int br = (op == 0xc6) ? (v == NULL) : (v != NULL);
                if (br) f->pc += off-3;
                break;
            }
            case 0xa7: { int16_t off=(int16_t)((m->code[f->pc]<<8)|m->code[f->pc+1]); f->pc+=2; f->pc += off-3; break; }
            case 0xa8: { int16_t off=(int16_t)((m->code[f->pc]<<8)|m->code[f->pc+1]); f->pc+=2; push(f, (void *)(intptr_t)f->pc); f->pc += off-3; break; }   /* jsr: the return address is the pc after the instruction */
            case 0xa9: { int ridx = m->code[f->pc]; f->pc = (int)(intptr_t)f->locals[ridx]; break; }   /* ret */
            case 0xc9: { int32_t off = (int32_t)(((uint32_t)m->code[f->pc] << 24) | ((uint32_t)m->code[f->pc+1] << 16) | ((uint32_t)m->code[f->pc+2] << 8) | m->code[f->pc+3]); f->pc += 4; push(f, (void *)(intptr_t)f->pc); f->pc += off - 5; break; }   /* jsr_w */
            case 0xaa: { /* tableswitch */
                int ts_base = f->pc - 1; /* address of tableswitch opcode */
                /* padding to 4-byte boundary relative to method start */
                while (f->pc % 4 != 0) f->pc++;
                /* read default, low, high */
                int default_off = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                int low = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                int high = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                int idx = (int)(intptr_t)pop(f);
                int jump;
                if (idx < low || idx > high) jump = default_off;
                else {
                    int off_idx = idx - low;
                    /* skip to the offset entry */
                    int entry_pc = f->pc + off_idx * 4;
                    jump = (int)((m->code[entry_pc]<<24)|(m->code[entry_pc+1]<<16)|(m->code[entry_pc+2]<<8)|m->code[entry_pc+3]);
                    f->pc += (high - low + 1) * 4;
                }
                f->pc = ts_base + jump;
                break;
            }
            case 0xab: { /* lookupswitch */
                int ts_base = f->pc - 1;
                while (f->pc % 4 != 0) f->pc++;
                int default_off = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                int npairs = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                int key = (int)(intptr_t)pop(f);
                int jump = default_off;
                for (int i = 0; i < npairs; i++) {
                    int k = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                    int off = (int)((m->code[f->pc]<<24)|(m->code[f->pc+1]<<16)|(m->code[f->pc+2]<<8)|m->code[f->pc+3]); f->pc += 4;
                    if (k == key) { jump = off; break; }
                }
                f->pc = ts_base + jump;
                break;
            }
            case 0xac: case 0xad: case 0xae: case 0xaf: case 0xb0: { result = pop(f); running=0; break; }
            case 0xb1: { running=0; break; }
            case 0xb2: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *val = NULL; int resolved = 0;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 9) {
                        char *cname = nabu_cp_class_name(m->const_pool, e->ref_class);
                        int nat = e->ref_nat;
                        char *fname = (nat > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat].nat_name) : NULL;
                        if (fname && strcmp(fname, "$assertionsDisabled") == 0) {
                            val = (void *)(intptr_t)1; resolved = 1;   /* assertions are off, as in a JVM without -ea */
                        } else if (cname && fname && strcmp(cname, "java/lang/System") == 0 && strcmp(fname, "out") == 0) {
                            val = interp_system_out; resolved = 1;
                        } else if (cname && fname && strcmp(cname, "java/lang/System") == 0 && strcmp(fname, "err") == 0) {
                            val = interp_system_err; resolved = 1;
                        } else if (cname && fname && strcmp(cname, "java/lang/System") == 0 && strcmp(fname, "in") == 0) {
                            val = interp_get_system_in(); resolved = 1;
                        } else if (cname && fname && strcmp(cname, "java/lang/Boolean") == 0 && (strcmp(fname, "TRUE") == 0 || strcmp(fname, "FALSE") == 0)) {
                            val = nabu_box_bool(fname[0] == 'T'); resolved = 1;
                        } else if (cname && fname && strcmp(fname, "TYPE") == 0 && primitive_of_wrapper(cname) != NULL) {
                            val = nabu_class_object_for_name(primitive_of_wrapper(cname)); resolved = 1;
                        } else if (cname && fname) {
                            const char *owner = is_jdk_class(cname) ? NULL : static_owner(cname, fname, 0);
                            if (owner != NULL) cname = (char *)owner;
                            ensure_clinit(cname);
                            nabu_static_t *sl = static_slot(cname, fname, 0);
                            /* a static field of a superclass or interface, named through a subclass (SHA2.padding is DigestBase's) */
                            if (sl == NULL && !nabu_interp_declares_static(cname, fname)) sl = static_slot_inherited(cname, fname, 0);
                            val = sl != NULL ? SLOT_GET(sl->value) : NULL; resolved = 1;
                        }
                    }
                }
                if (!resolved) val = (void *)(intptr_t)0;
                push(f, val);
                break;
            }
            case 0xb3: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *val = pop(f);
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 9) {
                        char *cname = nabu_cp_class_name(m->const_pool, e->ref_class);
                        int nat = e->ref_nat;
                        char *fname = (nat > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat].nat_name) : NULL;
                        if (cname && fname) {
                            const char *owner = is_jdk_class(cname) ? NULL : static_owner(cname, fname, 0);
                            if (owner != NULL) cname = (char *)owner;
                            if (strcmp(m->name, "<clinit>") != 0 || strcmp(m->class_name, cname) != 0) ensure_clinit(cname);
                            nabu_static_t *sl = static_slot(cname, fname, 0);
                            if (sl == NULL && !nabu_interp_declares_static(cname, fname))   /* not one the class hides (CharJdbcType.INSTANCE hides VarcharJdbcType.INSTANCE) */
                                for (const char *sup = nabu_class_super_name(cname); sup != NULL && sl == NULL; sup = nabu_class_super_name(sup)) sl = static_slot(sup, fname, 0);
                            if (sl == NULL) sl = static_slot(cname, fname, 1);
                            if (sl != NULL) SLOT_SET(sl->value, val);
                        }
                    }
                }
                break;
            }
            case 0xb4: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *obj = pop(f);
                void *val = NULL;
                if (obj == NULL && strict_nulls(m)) { interp_array_dbg(NULL, -1, m, f->pc); interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                if (obj != NULL && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 9) {
                        char *cname = nabu_cp_class_name(m->const_pool, e->ref_class);
                        int nat = e->ref_nat;
                        char *fname = (nat > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat].nat_name) : NULL;
                        if (cname && fname) {
                            int fi = RLX_GET(e->site_field) - 1;
                            if (fi < 0) { fi = nabu_interp_field_index(cname, fname); if (fi >= 0) RLX_SET(e->site_field, fi + 1); }
                            if (fi >= 0) val = SLOT_GET(((void **)((char *)obj + sizeof(nabu_object)))[fi]);
                        }
                    }
                }
                push(f, val);
                break;
            }
            case 0xb5: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *val = pop(f);
                void *obj = pop(f);
                if (obj == NULL && strict_nulls(m)) { interp_array_dbg(NULL, -1, m, f->pc); interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                if (obj != NULL && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 9) {
                        char *cname = nabu_cp_class_name(m->const_pool, e->ref_class);
                        int nat = e->ref_nat;
                        char *fname = (nat > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat].nat_name) : NULL;
                        if (cname && fname) {
                            int fi = RLX_GET(e->site_field) - 1;
                            if (fi < 0) { fi = nabu_interp_field_index(cname, fname); if (fi >= 0) RLX_SET(e->site_field, fi + 1); }
                            if (fi >= 0) SLOT_SET(((void **)((char *)obj + sizeof(nabu_object)))[fi], val);
                        }
                    }
                }
                break;
            }
            case 0xb6: case 0xb7: case 0xb8: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                char *proxy_method_name = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *pe = &m->const_pool->entries[idx];
                    if (pe->tag == 9 || pe->tag == 10 || pe->tag == 11) {
                        int nat_idx = pe->ref_nat;
                        if (nat_idx > 0) proxy_method_name = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name);
                    }
                }
                int is_static_early = (op == 0xb8);
                if (op == 0xb8 && proxy_method_name != NULL && strcmp(proxy_method_name, "lookup") == 0 && m->const_pool != NULL && m->class_name != NULL) {
                    nabu_cp_entry *le = &m->const_pool->entries[idx];
                    char *lcls = le->tag != 0 ? nabu_cp_class_name(m->const_pool, le->ref_class) : NULL;
                    if (lcls != NULL && strcmp(lcls, "java/lang/invoke/MethodHandles") == 0) interp_lookup_caller = m->class_name;   /* the class of a Lookup */
                }
                if (op == 0xb6 && proxy_method_name != NULL && m->const_pool != NULL) {   /* VarHandle: signature-polymorphic, done here */
                    nabu_cp_entry *ve = &m->const_pool->entries[idx];
                    char *vcls = ve->tag != 0 ? nabu_cp_class_name(m->const_pool, ve->ref_class) : NULL;
                    if (vcls != NULL && strcmp(vcls, "java/lang/invoke/MethodHandle") == 0 && (strcmp(proxy_method_name, "invoke") == 0 || strcmp(proxy_method_name, "invokeExact") == 0)) {
                        int np = invoke_param_count(m, idx);
                        const char *site = strcmp(proxy_method_name, "invoke") == 0 ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[ve->ref_nat].nat_desc) : NULL;
                        methodhandle_call(f, np < 0 ? 0 : np, invoke_returns_void(m, idx), site);
                        if (interp_pending_exception != NULL) { if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; }
                        break;
                    }
                    if (vcls != NULL && strcmp(vcls, "java/lang/invoke/VarHandle") == 0) {
                        int np = invoke_param_count(m, idx);
                        varhandle_call(f, proxy_method_name, np < 0 ? 0 : np, invoke_returns_void(m, idx));
                        if (interp_pending_exception != NULL && interp_jmp_active) longjmp(interp_jmp_buf, 1);
                        break;
                    }
                }
                /* Lambda closure dispatch: scan top slots for a closure receiver. */
                if (!is_static_early && f->stack_top > 0) {
                    nabu_closure_t *cl = NULL;
                    int sam_params = 0;
                    for (int k = recv_depth_lo(m, idx); k < recv_depth_hi(m, idx) && k < f->stack_top; k++) {
                        nabu_closure_t *cc = nabu_as_closure(f->stack[f->stack_top - 1 - k]);
                        if (cc != NULL) { cl = cc; sam_params = k; break; }
                    }
                    if (cl != NULL && (invoke_is_default_method(m->const_pool, idx) || invoke_is_object_method(m->const_pool, idx))) cl = NULL;
                    if (cl != NULL) {
                        if (sam_params < 0) sam_params = 0;
                        void **sam_args = (void **)malloc(sizeof(void *) * (sam_params > 0 ? sam_params : 1));
                        for (int i = sam_params - 1; i >= 0; i--) sam_args[i] = pop(f);
                        pop(f); /* receiver (closure) */
                        void *r = closure_box_result(cl, call_closure(cl, sam_args, sam_params), invoke_return_kind(m, idx));
                        free(sam_args);
                        if (interp_pending_exception != NULL) {
                            if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                        }
                        if (!invoke_returns_void(m, idx)) push(f, r);   /* the call site decides: a constructor reference returns the object, list::add as a Consumer returns nothing */
                        break;
                    }
                }
                /* Proxy dispatch (0xb6 path) */
                if (!is_static_early && f->stack_top > 0) {
                    void *proxy_recv = NULL;
                    int proxy_sam = 0;
                    for (int k = recv_depth_lo(m, idx); k < recv_depth_hi(m, idx) && k < f->stack_top; k++) {
                        if (nabu_is_proxy(f->stack[f->stack_top - 1 - k]) && !(proxy_method_name != NULL && strcmp(proxy_method_name, "getClass") == 0)) { proxy_recv = f->stack[f->stack_top - 1 - k]; proxy_sam = k; break; }
                    }
                    if (proxy_recv != NULL) {
                        void *handler = nabu_proxy_handler(proxy_recv);
                        void **sam_args = (void **)malloc(sizeof(void *) * (proxy_sam > 0 ? proxy_sam : 1));
                        for (int i = proxy_sam - 1; i >= 0; i--) sam_args[i] = pop(f);
                        pop(f); /* proxy receiver */
                        char *mn = proxy_method_name ? proxy_method_name : "greet";
                        int64_t a0 = (proxy_sam > 0) ? (int64_t)(intptr_t)sam_args[0] : 0;
                        int64_t a1 = (proxy_sam > 1) ? (int64_t)(intptr_t)sam_args[1] : 0;
                        const char *hcls = handler ? interp_type_name(handler) : NULL;
                        if (hcls == NULL) hcls = "java/lang/Object";
                        char *desc = "(Ljava/lang/String;JJ)Ljava/lang/String;";
                        nabu_interp_method_t *hm = nabu_interp_find_method(hcls, "invokeMethod", desc);
                        void *r = NULL;
                        if (hm != NULL) {
                            void *cargs[4] = { handler, (void *)strdup(mn), (void *)(intptr_t)a0, (void *)(intptr_t)a1 };
                            r = nabu_interp_invoke(hm, cargs, 4);
                        } else {
                            void *nf = nabu_find_native(hcls, "invokeMethod", desc);
                            if (nf != NULL) {
                                nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                nm->class_name = strdup(hcls);
                                nm->name = strdup("invokeMethod");
                                nm->desc = strdup(desc);
                                nm->is_native = 1;
                                nm->native_fn = nf;
                                nm->max_locals = 8; nm->max_stack = 8;
                                void *cargs[4] = { handler, (void *)strdup(mn), (void *)(intptr_t)a0, (void *)(intptr_t)a1 };
                                r = nabu_interp_invoke(nm, cargs, 4);
                            }
                        }
                        free(sam_args);
                        push(f, r);
                        break;
                    }
                }
                /* String-concat invokedynamic is handled in 0xba; here normal invoke. */
                nabu_interp_method_t *target = nabu_interp_method_by_id(idx);
                nabu_cp_entry *site_e = (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) ? &m->const_pool->entries[idx] : NULL;
                if (target == NULL && site_e != NULL) target = (nabu_interp_method_t *)SLOT_GET(site_e->site_target);   /* what the names gave the last time */
                int site_cached = target != NULL;

                if (target == NULL && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 10 || e->tag == 11 || e->tag == 9) {
                        int _ci = e->ref_class; int _ni = e->ref_nat;
                        char *_cn = (_ci>0)?nabu_cp_class_name(m->const_pool,_ci):NULL;
                        char *_mn = (_ni>0)?nabu_cp_utf8(m->const_pool, m->const_pool->entries[_ni].nat_name):NULL;
                        char *_md = (_ni>0)?nabu_cp_utf8(m->const_pool, m->const_pool->entries[_ni].nat_desc):NULL;


                        int cls_idx = e->ref_class;
                        int nat_idx = e->ref_nat;
                        char *cname = (cls_idx > 0) ? nabu_cp_class_name(m->const_pool, cls_idx) : NULL;
                        char *mname = NULL, *mdesc = NULL;
                        if (nat_idx > 0) {
                            mname = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name);
                            mdesc = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_desc);
                        }





                        void *nf = (cname && mname && mdesc) ? nabu_find_native(cname, mname, mdesc) : NULL;
                        if (nf != NULL) {
                            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                            nm->class_name = cname ? strdup(cname) : strdup("?");
                            nm->name = mname ? strdup(mname) : strdup("?");
                            nm->desc = mdesc ? strdup(mdesc) : strdup("?");
                            nm->is_native = 1;
                            nm->native_fn = nf;
                            nm->max_locals = 8; nm->max_stack = 8;
                            target = nm;
                        } else if (cname && mname && mdesc) {
                            target = nabu_interp_find_method(cname, mname, mdesc);
                        }
                        /* Auto-load: if not found, try loading the class from classpath. */
                        if (target == NULL && cname != NULL && mname != NULL && mdesc != NULL) {

                            if (nabu_classfile_load_class(cname) == 0) {
                                void *nf2 = nabu_find_native(cname, mname, mdesc);
                                if (nf2 != NULL) {
                                    nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                    nm->class_name = strdup(cname);
                                    nm->name = strdup(mname);
                                    nm->desc = strdup(mdesc);
                                    nm->is_native = 1;
                                    nm->native_fn = nf2;
                                    nm->max_locals = 8; nm->max_stack = 8;
                                    target = nm;
                                } else {
                                    target = nabu_interp_find_method(cname, mname, mdesc);
                                }
                            }
                        }
                    }
                }
                if (!site_cached && site_e != NULL && target != NULL && (site_e->tag == 10 || site_e->tag == 11)) SLOT_SET(site_e->site_target, target);
                if ((op == 0xb6 || op == 0xb7) && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    target = resolve_invoke_target(f, m->const_pool, idx, op, target);
                }
                if (target == NULL && op == 0xb8 && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    /* a static method that the named class inherits (ArrayList.subListRangeCheck is AbstractList's) */
                    nabu_cp_entry *se = &m->const_pool->entries[idx];
                    if ((se->tag == 10 || se->tag == 11) && se->ref_class > 0 && se->ref_nat > 0) {
                        char *sc = nabu_cp_class_name(m->const_pool, se->ref_class);
                        char *sn = nabu_cp_utf8(m->const_pool, m->const_pool->entries[se->ref_nat].nat_name);
                        char *sd = nabu_cp_utf8(m->const_pool, m->const_pool->entries[se->ref_nat].nat_desc);
                        if (sc != NULL && sn != NULL && sd != NULL) target = nabu_interp_resolve_in_hierarchy(sc, sn, sd, 0);
                    }
                }
                if (target == NULL && op == 0xb6 && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    /* clone() of an array: a copy of the length and the elements */
                    nabu_cp_entry *ce = &m->const_pool->entries[idx];
                    const char *cn = (ce->tag == 10 && ce->ref_class > 0) ? nabu_cp_class_name(m->const_pool, ce->ref_class) : NULL;
                    const char *mn = (ce->ref_nat > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[ce->ref_nat].nat_name) : NULL;
                    if (cn != NULL && cn[0] == '[' && mn != NULL && strcmp(mn, "clone") == 0) {
                        void *arr = pop(f);
                        int esize = 8;
                        switch (cn[1]) { case 'B': case 'Z': esize = 1; break; case 'S': case 'C': esize = 2; break; case 'I': case 'F': esize = 4; break; default: esize = 8; }
                        void *copy = NULL;
                        if (arr != NULL) {
                            size_t bytes = 8 + (size_t)*(int *)arr * (size_t)esize;
                            copy = calloc(1, bytes);
                            memcpy(copy, arr, bytes);
                            { const char *ad = nabu_interp_array_desc(arr); if (ad != NULL) nabu_interp_tag_array(copy, ad); }
                        } else if (strict_nulls(m)) { interp_array_dbg(NULL, -1, m, f->pc); interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                        push(f, copy);
                        break;
                    }
                }
                if (target == NULL) {
                    {
                        const char *dc = "?", *dn = "?", *dd = "?";
                        if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                            nabu_cp_entry *de = &m->const_pool->entries[idx];
                            if ((de->tag == 10 || de->tag == 11 || de->tag == 9) && de->ref_class > 0 && de->ref_nat > 0) {
                                char *c1 = nabu_cp_class_name(m->const_pool, de->ref_class);
                                char *n1 = nabu_cp_utf8(m->const_pool, m->const_pool->entries[de->ref_nat].nat_name);
                                char *d1 = nabu_cp_utf8(m->const_pool, m->const_pool->entries[de->ref_nat].nat_desc);
                                if (c1) dc = c1;
                                if (n1) dn = n1;
                                if (d1) dd = d1;
                            }
                        }
                        fprintf(stderr, "interp: unknown method %s.%s%s (cp %d) called from %s.%s%s\n", dc, dn, dd, idx,
                                m->class_name ? m->class_name : "?", m->name ? m->name : "?", m->desc ? m->desc : "");
                    }
                    /* Maintain stack balance. */
                    char *mdesc2 = NULL;
                    int pcnt2 = 0;
                    int is_static2 = (op == 0xb8);
                    if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                        nabu_cp_entry *e2 = &m->const_pool->entries[idx];
                        if (e2->tag == 10 || e2->tag == 11 || e2->tag == 9) {
                            int nat_idx2 = e2->ref_nat;
                            if (nat_idx2 > 0) mdesc2 = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx2].nat_desc);
                        }
                    }
                    if (mdesc2 != NULL) pcnt2 = count_params(mdesc2);
                    for (int i = 0; i < pcnt2; i++) pop(f);
                    if (!is_static2 && f->stack_top > 0) pop(f);
                    break;
                }
                int pcnt = method_nparams(target);
                int is_static = (op == 0xb8);
                int nargs = pcnt + (is_static ? 0 : 1);
                void *argbuf[24];
                void **args = nargs <= 24 ? argbuf : (void **)malloc(sizeof(void *) * (nargs > 0 ? nargs : 1));
                for (int i = pcnt - 1; i >= 0; i--) {
                    args[is_static ? i : i + 1] = pop(f);
                }
                if (!is_static) args[0] = pop(f);
                if (!is_static && args[0] == NULL && strict_nulls(m) && strcmp(target->name, "<init>") != 0) {
                    if (args != argbuf) free(args);
                    if (getenv("NABU_TRACE_EXC")) fprintf(stderr, "null receiver of %s.%s%s in %s.%s pc=%d\n", target->class_name, target->name, target->desc, m->class_name, m->name, f->pc);
                    interp_throw_array(1);
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                    running = 0; break;
                }
                void *r = nabu_interp_invoke(target, args, nargs);
                if (op == 0xb7 && r != NULL && args[0] != NULL && target->is_native && strcmp(target->name, "<init>") == 0
                        && strcmp(target->class_name, "java/lang/String") == 0) {
                    /* new String(...): a String is a C string, so the string the native made takes the place of the placeholder object */
                    for (int k = 0; k < f->stack_top; k++) if (f->stack[k] == args[0]) f->stack[k] = r;
                    for (int k = 0; k < f->locals_cap; k++) if (f->locals[k] == args[0]) f->locals[k] = r;
                    nabu_register_string(r);
                    r = NULL;
                }
                if (args != argbuf) free(args);
                if (interp_pending_exception != NULL) {
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                }
                if (!method_is_void(target)) {
                    push(f, r);
                }
                break;
            }
            case 0xb9: { /* invokeinterface */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 4;
                /* Extract method name from CP for proxy dispatch. */
                char *iface_name = NULL;
                char *method_name = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 9 || e->tag == 10 || e->tag == 11) {
                        int cls_idx = e->ref_class;
                        int nat_idx = e->ref_nat;
                        if (cls_idx > 0) iface_name = nabu_cp_class_name(m->const_pool, cls_idx);
                        if (nat_idx > 0) method_name = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name);
                    }
                }
                /* a null receiver in code of the program is a NullPointerException (JDK code stays lenient, see strict_nulls) */
                if (strict_nulls(m) && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *ne = &m->const_pool->entries[idx];
                    const char *nd = (ne->tag == 9 || ne->tag == 10 || ne->tag == 11) && ne->ref_nat > 0 ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[ne->ref_nat].nat_desc) : NULL;
                    int at = nd != NULL ? f->stack_top - 1 - count_params(nd) : -1;
                    if (at >= 0 && f->stack[at] == NULL) { interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                }
                /* Lambda closure dispatch: scan top slots. */
                if (f->stack_top > 0) {
                    nabu_closure_t *cl = NULL;
                    int sam_params = 0;
                    for (int k = recv_depth_lo(m, idx); k < recv_depth_hi(m, idx) && k < f->stack_top; k++) {
                        nabu_closure_t *cc = nabu_as_closure(f->stack[f->stack_top - 1 - k]);
                        if (cc != NULL) { cl = cc; sam_params = k; break; }
                    }
                    if (cl != NULL && (invoke_is_default_method(m->const_pool, idx) || invoke_is_object_method(m->const_pool, idx))) cl = NULL;
                    if (cl != NULL) {
                        int impl_pcnt = count_params(cl->impl_desc);
                        if (sam_params < 0) sam_params = 0;
                        void **sam_args = (void **)malloc(sizeof(void *) * (sam_params > 0 ? sam_params : 1));
                        for (int i = sam_params - 1; i >= 0; i--) sam_args[i] = pop(f);
                        pop(f); /* receiver */
                        void *r = closure_box_result(cl, call_closure(cl, sam_args, sam_params), invoke_return_kind(m, idx));
                        free(sam_args);
                        if (interp_pending_exception != NULL) { if (interp_jmp_active) longjmp(interp_jmp_buf, 1); }
                        if (!invoke_returns_void(m, idx)) push(f, r);   /* the call site decides: a constructor reference returns the object, list::add as a Consumer returns nothing */
                        break;
                    }
                }
                /* Proxy dispatch */
                if (f->stack_top > 0) {
                    char *proxy_method_name = NULL;
                    if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                        nabu_cp_entry *pe = &m->const_pool->entries[idx];
                        if ((pe->tag == 9 || pe->tag == 10 || pe->tag == 11) && pe->ref_nat > 0)
                            proxy_method_name = nabu_cp_utf8(m->const_pool, m->const_pool->entries[pe->ref_nat].nat_name);
                    }
                    void *proxy_recv = NULL;
                    int proxy_sam = 0;
                    for (int k = recv_depth_lo(m, idx); k < recv_depth_hi(m, idx) && k < f->stack_top; k++) {
                        if (nabu_is_proxy(f->stack[f->stack_top - 1 - k]) && !(proxy_method_name != NULL && strcmp(proxy_method_name, "getClass") == 0)) { proxy_recv = f->stack[f->stack_top - 1 - k]; proxy_sam = k; break; }
                    }
                     if (proxy_recv != NULL) {
                         void *handler = nabu_proxy_handler(proxy_recv);
                         void **sam_args = (void **)malloc(sizeof(void *) * (proxy_sam > 0 ? proxy_sam : 1));
                         for (int i = proxy_sam - 1; i >= 0; i--) sam_args[i] = pop(f);
                         pop(f); /* proxy receiver */
                         char *mn = method_name ? method_name : "invoke";
                         const char *hcls = handler ? interp_type_name(handler) : NULL;
                         if (hcls == NULL) hcls = "java/lang/Object";
                         /* The Method object of the invoked interface method (its parameter types too), as the JDK's Proxy gives it. */
                         void *real_method = NULL;
                         if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                             nabu_cp_entry *pe2 = &m->const_pool->entries[idx];
                             if ((pe2->tag == 10 || pe2->tag == 11) && pe2->ref_nat > 0 && pe2->ref_class > 0)
                                 real_method = nabu_reflect_method_object(nabu_cp_class_name(m->const_pool, pe2->ref_class), mn,
                                                                         nabu_cp_utf8(m->const_pool, m->const_pool->entries[pe2->ref_nat].nat_desc));
                         }
                         /* Create a Method object for the invoked method. */
                         nabu_classfile_load_class("java/lang/reflect/Method");
                         int mfc = nabu_interp_field_count("java/lang/reflect/Method");
                         void *methodObj = real_method != NULL ? real_method : interp_object_alloc(sizeof(nabu_object) + (size_t)(mfc > 0 ? mfc : 1) * sizeof(void *));
                         if (methodObj != NULL && real_method == NULL) {
                             nabu_type_info *mti = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/Method", "java/lang/Object", 0, NULL, NULL);
                             ((nabu_object *)methodObj)->type = mti;
                             int fi_name = nabu_interp_field_index("java/lang/reflect/Method", "name");
                             if (fi_name >= 0) {
                                 void **mfields = (void **)((char *)methodObj + sizeof(nabu_object));
                                 mfields[fi_name] = (void *)strdup(mn);
                             }
                             nabu_register_method_info(methodObj, iface_name ? iface_name : "java/lang/Object", mn, "()Ljava/lang/Object;");
                         }
                         /* the primitives of the call are boxed for the handler (a long 0 is no null), its result is unboxed by the return type */
                         const char *pdesc = NULL;
                         if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                             nabu_cp_entry *pe3 = &m->const_pool->entries[idx];
                             if ((pe3->tag == 10 || pe3->tag == 11) && pe3->ref_nat > 0) pdesc = nabu_cp_utf8(m->const_pool, m->const_pool->entries[pe3->ref_nat].nat_desc);
                         }
                         if (pdesc != NULL) {
                             const char *pq = strchr(pdesc, '('); pq = pq ? pq + 1 : pdesc;
                             for (int i = 0; i < proxy_sam && *pq && *pq != ')'; i++) {
                                 char pc = *pq;
                                 if (pc != 'L' && pc != '[') sam_args[i] = mh_convert(sam_args[i], pc, 'L');
                                 while (*pq == '[') pq++;
                                 if (*pq == 'L') while (*pq && *pq != ';') pq++;
                                 if (*pq) pq++;
                             }
                         }
                         /* Create Object[] args array. */
                         void *argsArr = interp_array_alloc(8 + (size_t)(proxy_sam > 0 ? proxy_sam : 1) * sizeof(void *), 1);
                         if (argsArr != NULL) *(int *)argsArr = proxy_sam;
                         void **argElems = (void **)((char *)argsArr + 8);
                         for (int i = 0; i < proxy_sam; i++) argElems[i] = sam_args[i];
                         /* Try handler.invoke(proxy, method, args) -- JDK protocol. */
                         char *invokeDesc = "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;";
                         nabu_interp_method_t *hm = nabu_interp_find_method(hcls, "invoke", invokeDesc);
                         void *r = NULL;
                         int invoked = 0;
                         nabu_closure_t *hcl = nabu_as_closure(handler);
                         if (hcl != NULL) {
                             /* a lambda as InvocationHandler */
                             void *hargs[3] = { proxy_recv, methodObj, argsArr };
                             r = call_closure(hcl, hargs, 3);
                             invoked = 1;
                         } else if (hm != NULL) {
                             void *cargs[4] = { handler, proxy_recv, methodObj, argsArr };
                             r = nabu_interp_invoke(hm, cargs, 4);
                             invoked = 1;
                         } else {
                             void *nf = nabu_find_native(hcls, "invoke", invokeDesc);
                             if (nf != NULL) {
                                 nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                 nm->class_name = strdup(hcls);
                                 nm->name = strdup("invoke");
                                 nm->desc = strdup(invokeDesc);
                                 nm->is_native = 1;
                                 nm->native_fn = nf;
                                 nm->max_locals = 8; nm->max_stack = 8;
                                 void *cargs[4] = { handler, proxy_recv, methodObj, argsArr };
                                 r = nabu_interp_invoke(nm, cargs, 4);
                                 invoked = 1;
                             }
                         }
                         if (!invoked) {
                             /* Fall back to invokeMethod shim. */
                             char *desc = "(Ljava/lang/String;JJ)J";
                             nabu_interp_method_t *hm2 = nabu_interp_find_method(hcls, "invokeMethod", desc);
                             int64_t a0 = (proxy_sam > 0) ? (int64_t)(intptr_t)sam_args[0] : 0;
                             int64_t a1 = (proxy_sam > 1) ? (int64_t)(intptr_t)sam_args[1] : 0;
                             if (hm2 != NULL) {
                                 void *cargs[4] = { handler, (void *)strdup(mn), (void *)(intptr_t)a0, (void *)(intptr_t)a1 };
                                 r = nabu_interp_invoke(hm2, cargs, 4);
                             } else {
                                 void *nf2 = nabu_find_native(hcls, "invokeMethod", desc);
                                 if (nf2 != NULL) {
                                     nabu_interp_method_t *nm2 = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                     nm2->class_name = strdup(hcls);
                                     nm2->name = strdup("invokeMethod");
                                     nm2->desc = strdup(desc);
                                     nm2->is_native = 1;
                                     nm2->native_fn = nf2;
                                     nm2->max_locals = 8; nm2->max_stack = 8;
                                     void *cargs[4] = { handler, (void *)strdup(mn), (void *)(intptr_t)a0, (void *)(intptr_t)a1 };
                                     r = nabu_interp_invoke(nm2, cargs, 4);
                                 } else {
                                     fprintf(stderr, "proxy: no invoke/invokeMethod on %s\n", hcls);
                                 }
                             }
                         }
                         free(sam_args);
                         if (pdesc != NULL) {
                             const char *rp = strchr(pdesc, ')');
                             if (rp != NULL && rp[1] != 'L' && rp[1] != '[' && rp[1] != 'V' && invoked) r = mh_convert(r, 'L', rp[1]);
                         }
                         push(f, r);
                         break;
                     }
                }
                char *recv_type_for_cache = NULL;
                nabu_interp_method_t *target = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 11 || e->tag == 10 || e->tag == 9) {
                        int cls_idx = e->ref_class;
                        int nat_idx = e->ref_nat;
                        char *cname = (cls_idx > 0) ? nabu_cp_class_name(m->const_pool, cls_idx) : NULL;
                        char *mname = NULL, *mdesc = NULL;
                        if (nat_idx > 0) {
                            mname = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name);
                            mdesc = nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_desc);
                        }




                        /* Formal itable cache lookup. */
                        if (cname && mname && mdesc) {
                            int _pcnt = invoke_param_count(m, idx);
                            if (f->stack_top >= _pcnt + 1) {
                                void *recv = f->stack[f->stack_top - _pcnt - 1];
                                recv_type_for_cache = (char *)interp_type_name(recv);
                            }
                        }
                        nabu_itable_entry_t *cached = (recv_type_for_cache && cname && mname && mdesc)
                            ? itable_lookup(recv_type_for_cache, cname, mname, mdesc) : NULL;
                        if (cached != NULL && cached->valid) {
                            /* Use cached result. */
                            if (cached->is_native && cached->native_fn != NULL) {
                                if (cached->nm == NULL) {
                                    nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                    nm->class_name = strdup(cached->recv_type ? cached->recv_type : (cname ? cname : "?"));
                                    nm->name = strdup(cached->mname ? cached->mname : (mname ? mname : "?"));
                                    nm->desc = strdup(cached->mdesc ? cached->mdesc : (mdesc ? mdesc : "?"));
                                    nm->is_native = 1;
                                    nm->native_fn = cached->native_fn;
                                    nm->max_locals = 8; nm->max_stack = 8;
                                    cached->nm = nm;
                                }
                                target = cached->nm;
                            } else if (cached->method != NULL) {
                                target = cached->method;
                            }
                        }
                        if (target == NULL) {
                        /* Interface dispatch: try receiver's actual type + superclasses. */
                        const char *recv_type = NULL;
                        nabu_type_info *recv_ti = NULL;
                        if (cname && mname && mdesc) {
                            int _pcnt = count_params(mdesc);
                            if (f->stack_top >= _pcnt + 1) {
                                void *recv = f->stack[f->stack_top - _pcnt - 1];
                                recv_type = interp_type_name(recv);
                                if (recv != NULL) {
                                    /* get type info */
                                    nabu_object *o = (nabu_object *)recv;
                                    /* check if it's a nabu_object (has type at offset 0) */
                                    /* We'll try nabu_compiled_type_name already validated; get super via type_info if available */
                                    /* For interpreted objects, type is at offset 0 */
                                }
                            }
                        }
                        /* Build type chain: recv_type + superclasses. */
                        char *chain[8];
                        int chain_count = 0;
                        if (recv_type != NULL) {
                            /* Walk super_type chain via nabu_type_info. */
                            /* Get type info from receiver: first 8 bytes is type pointer for nabu_object. */
                            void *recv = NULL;
                            if (cname && mname && mdesc) {
                                int _pcnt = count_params(mdesc);
                                if (f->stack_top >= _pcnt + 1) recv = f->stack[f->stack_top - _pcnt - 1];
                            }
                            if (recv != NULL) {
                                nabu_type_info *ti = (nabu_type_info *)(((void **)recv)[0]);
                                /* Validate: ti->name should match recv_type */
                                while (ti != NULL && chain_count < 8) {
                                    if (ti->name != NULL) {
                                        int dup = 0;
                                        for (int d = 0; d < chain_count; d++) if (strcmp(chain[d], ti->name) == 0) { dup = 1; break; }
                                        if (!dup) chain[chain_count++] = (char *)ti->name;
                                    }
                                    ti = ti->super_type;
                                }
                            }
                        }
                        if (chain_count == 0 && recv_type != NULL) {
                            chain[chain_count++] = (char *)recv_type;
                        }
                        /* Add interface cname as fallback. */
                        if (cname != NULL) {
                            int dup = 0;
                            for (int d = 0; d < chain_count; d++) if (strcmp(chain[d], cname) == 0) { dup = 1; break; }
                            if (!dup && chain_count < 8) chain[chain_count++] = cname;
                        }
                        if (getenv("NABU_TRACE_IFACE") != NULL && mname != NULL && strstr(mname, getenv("NABU_TRACE_IFACE")) != NULL) {
                            fprintf(stderr, "invokeinterface %s.%s%s recv=%s chain:", cname, mname, mdesc, recv_type ? recv_type : "?");
                            for (int t = 0; t < chain_count; t++) fprintf(stderr, " %s(%s)", chain[t], nabu_find_native(chain[t], mname, mdesc) ? "native" : "-");
                            fprintf(stderr, "\n");
                        }
                        /* Try native find across chain. */
                        void *nf = NULL;
                        char *found_cls = NULL;
                        for (int t = 0; t < chain_count && nf == NULL; t++) {
                            nf = (chain[t] && mname && mdesc) ? nabu_find_native(chain[t], mname, mdesc) : NULL;
                            if (nf != NULL) found_cls = chain[t];
                        }
                        if (nf != NULL && found_cls != NULL && strcmp(found_cls, "java/lang/Object") == 0 && recv_type != NULL && cname && mname && mdesc) {
                            /* the native of Object is the last resort: a class between the receiver and Object that has the method wins (List.toString() of an UnmodifiableList) */
                            nabu_interp_method_t *near = nabu_interp_resolve_in_hierarchy(recv_type, mname, mdesc, 0);
                            if (near != NULL && near->class_name != NULL && strcmp(near->class_name, "java/lang/Object") != 0) { nf = NULL; found_cls = NULL; }
                        }
                        if (nf != NULL) {
                            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                            nm->class_name = strdup(found_cls ? found_cls : (cname ? cname : "?"));
                            nm->name = mname ? strdup(mname) : strdup("?");
                            nm->desc = mdesc ? strdup(mdesc) : strdup("?");
                            nm->is_native = 1;
                            nm->native_fn = nf;
                            nm->max_locals = 8; nm->max_stack = 8;
                            target = nm;
                        } else if (cname && mname && mdesc) {
                            /* the receiver's class and its superclasses first: an interface's default method comes last */
                            if (recv_type != NULL) target = nabu_interp_resolve_in_hierarchy(recv_type, mname, mdesc, 0);
                            for (int t = 0; t < chain_count && target == NULL; t++) {
                                target = nabu_interp_find_method(chain[t], mname, mdesc);
                                if (target != NULL && target->code == NULL && !target->is_native) target = NULL;   /* abstract */
                            }
                            if (target == NULL) target = nabu_interp_find_method(cname, mname, mdesc);
                            if (target != NULL && target->code == NULL && !target->is_native) target = NULL;
                            if (target == NULL) target = nabu_interp_resolve_in_hierarchy(cname, mname, mdesc, 0);   /* a default of a super-interface of the named one */
                        }
                        /* Insert into itable cache if resolved. */
                        if (target != NULL && recv_type_for_cache != NULL && cname && mname && mdesc) {
                            int is_native = target->is_native;
                            void *nf = is_native ? target->native_fn : NULL;
                            nabu_interp_method_t *meth = is_native ? NULL : target;
                            itable_insert(recv_type_for_cache, cname, mname, mdesc, meth, nf, is_native);
                        }
                        }  /* end itable-miss chain search */
                        /* Auto-load class if method not found. */
                        if (target == NULL && cname != NULL && mname != NULL && mdesc != NULL) {

                            if (nabu_classfile_load_class(cname) == 0) {
                                void *nf2 = nabu_find_native(cname, mname, mdesc);
                                if (nf2 != NULL) {
                                    nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                                    nm->class_name = strdup(cname);
                                    nm->name = strdup(mname);
                                    nm->desc = strdup(mdesc);
                                    nm->is_native = 1;
                                    nm->native_fn = nf2;
                                    nm->max_locals = 8; nm->max_stack = 8;
                                    target = nm;
                                } else {
                                    target = nabu_interp_find_method(cname, mname, mdesc);
                                }
                            }
                        }
                    }  /* end if (e->tag...) */
                }  /* end if (m->const_pool...) */
                if (target == NULL && m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    /* An interface type has the methods of Object (getClass, hashCode, ...). */
                    nabu_cp_entry *oe = &m->const_pool->entries[idx];
                    if (oe->ref_nat > 0) {
                        char *on = nabu_cp_utf8(m->const_pool, m->const_pool->entries[oe->ref_nat].nat_name);
                        char *od = nabu_cp_utf8(m->const_pool, m->const_pool->entries[oe->ref_nat].nat_desc);
                        void *onf = (on && od) ? nabu_find_native("java/lang/Object", on, od) : NULL;
                        if (onf != NULL) {
                            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                            nm->class_name = strdup("java/lang/Object");
                            nm->name = strdup(on);
                            nm->desc = strdup(od);
                            nm->is_native = 1;
                            nm->native_fn = onf;
                            nm->max_locals = 8; nm->max_stack = 8;
                            target = nm;
                        }
                    }
                }
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count && iface_name != NULL && strcmp(iface_name, "java/nio/file/Path") == 0) {
                    /* a receiver without a class is a String: a java.nio.file.Path is one (the methods of Path are natives of String) */
                    nabu_cp_entry *se = &m->const_pool->entries[idx];
                    if (se->ref_nat > 0) {
                        char *sn = nabu_cp_utf8(m->const_pool, m->const_pool->entries[se->ref_nat].nat_name);
                        char *sd = nabu_cp_utf8(m->const_pool, m->const_pool->entries[se->ref_nat].nat_desc);
                        int sp = sd ? count_params(sd) : 0;
                        void *srv = (sd != NULL && f->stack_top > sp) ? f->stack[f->stack_top - sp - 1] : NULL;
                        void *snf = (sn && sd && srv != NULL && interp_type_name(srv) == NULL && (uintptr_t)srv >= 0x100000000ull) ? nabu_find_native("java/lang/String", sn, sd) : NULL;
                        if (snf != NULL) {
                            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                            nm->class_name = strdup("java/lang/String"); nm->name = strdup(sn); nm->desc = strdup(sd);
                            nm->is_native = 1; nm->native_fn = snf; nm->max_locals = 8; nm->max_stack = 8;
                            target = nm;   /* (the interface's own method is abstract) */
                        }
                    }
                }
                if (target == NULL) {
                    fprintf(stderr, "interp: unknown interface method idx %d\n", idx);
                    break;
                }
                int pcnt = method_nparams(target);
                int nargs = pcnt + 1;
                void *argbuf[24];
                void **args = nargs <= 24 ? argbuf : (void **)malloc(sizeof(void *) * (nargs > 0 ? nargs : 1));
                for (int i = pcnt - 1; i >= 0; i--) args[i+1] = pop(f);
                args[0] = pop(f);
                void *r = nabu_interp_invoke(target, args, nargs);
                if (args != argbuf) free(args);
                if (interp_pending_exception != NULL) {
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                }
                if (!method_is_void(target)) push(f, r);
                break;
            }
            case 0xba: { /* invokedynamic */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 4;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 18) {
                        int bs_idx = e->ref_class;
                        int nat_idx = e->ref_nat;
                        nabu_bootstrap_methods_t *bsm = m->const_pool->bootstrap_methods;
                        nabu_bootstrap_method_t *bm = (bsm != NULL && bs_idx < bsm->count) ? &bsm->methods[bs_idx] : NULL;
                        char *mname = (nat_idx > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_name) : NULL;
                        char *mdesc = (nat_idx > 0) ? nabu_cp_utf8(m->const_pool, m->const_pool->entries[nat_idx].nat_desc) : NULL;
                        if (bm != NULL && bm->bootstrap_name != NULL && strcmp(bm->bootstrap_name, "java/lang/runtime/ObjectMethods.bootstrap") == 0
                                && mname != NULL && mdesc != NULL) {
                            /* a record's toString, hashCode and equals */
                            /* the record is the first static argument of the bootstrap; a compiled method calls this through a synthesized one */
                            const char *rec = (bm->num_static_args > 0 && bm->static_args[0] != NULL && strncmp(bm->static_args[0], "CL:", 3) == 0) ? bm->static_args[0] + 3 : m->class_name;
                            void *res = record_object_method(rec, bm, mname, mdesc, f);
                            push(f, res);
                            break;
                        }
                        if (bm != NULL && bm->bootstrap_name != NULL && strcmp(bm->bootstrap_name, "java/lang/runtime/SwitchBootstraps.typeSwitch") == 0) {
                            int restart = (int)(intptr_t)pop(f);
                            void *target = pop(f);
                            push(f, (void *)(intptr_t)type_switch_index(target, restart, bm));
                            break;
                        }
                        /* Lambda? A static arg contains "MH:" (method handle). */
                        int is_lambda = 0;
                        if (bm != NULL) {
                            for (int k = 0; k < bm->num_static_args; k++) {
                                if (bm->static_args[k] != NULL && strstr(bm->static_args[k], "MH:") != NULL) { is_lambda = 1; break; }
                            }
                        }
                        /* String concat? Recipe contains \\u0001 placeholder. */
                        int is_concat = (!is_lambda && bm != NULL && bm->num_static_args > 0 && bm->static_args[0] != NULL &&
                                         strchr(bm->static_args[0], 1) != NULL);
                        if (is_concat) {
                            int pcnt = (mdesc != NULL) ? count_params(mdesc) : 0;
                            void **args = (void **)malloc(sizeof(void *) * (pcnt > 0 ? pcnt : 1));
                            for (int i = pcnt - 1; i >= 0; i--) args[i] = pop(f);
                            char *res = interp_concat(bm->static_args[0], mdesc, args, pcnt, (void **)(bm->static_args + 1), bm->num_static_args - 1);
                            free(args);
                            push(f, (void *)res);
                        } else {
                            /* Detect lambda: a static arg contains "MH:" (method handle). */
                            int is_lambda = 0;
                            char *mh_str = NULL;
                            char *mt_str = NULL;
                            if (bm != NULL) {
                                for (int k = 0; k < bm->num_static_args; k++) {
                                    if (bm->static_args[k] != NULL && strstr(bm->static_args[k], "MH:") != NULL) {
                                        is_lambda = 1;
                                        mh_str = bm->static_args[k];
                                    }
                                    if (bm->static_args[k] != NULL && strstr(bm->static_args[k], "MT:") != NULL) {
                                        mt_str = bm->static_args[k];
                                    }
                                }
                            }
                            int pcnt = (mdesc != NULL) ? count_params(mdesc) : 0;
                            if (is_lambda && mh_str != NULL) {
                                /* Pop captured args. */
                                void **captured = (void **)interp_array_alloc(sizeof(void *) * (pcnt > 0 ? pcnt : 1), 1);
                                for (int i = pcnt - 1; i >= 0; i--) captured[i] = pop(f);
                                /* Parse impl method from "MH:cls/name desc". */
                                char *p = mh_str + 3; /* skip "MH:" */
                                char *slash = strchr(p, '/');
                                char *space = slash ? strchr(slash, ' ') : NULL; /* actually desc follows name without space? format cls/name desc? we stored "MH:cls/name desc"? Let's parse: stored as "MH:%s/%s%s" => MH:cls/name desc (no space between name and desc). Actually format "MH:%s/%s%s" => cls/name + desc (desc starts with '('). */
                                char impl_class[256], impl_name[128], impl_desc[2048];
                                memset(impl_class, 0, sizeof(impl_class));
                                memset(impl_name, 0, sizeof(impl_name));
                                memset(impl_desc, 0, sizeof(impl_desc));
                                /* p points after "MH:". Find the '(' of the descriptor. */
                                char *paren = strchr(p, '(');
                                if (paren != NULL) {
                                    /* last '/' before paren separates class and method name */
                                    char *lastslash = NULL;
                                    for (char *q = p; q < paren; q++) if (*q == '/') lastslash = q;
                                    if (lastslash != NULL) {
                                        size_t clen = lastslash - p;
                                        if (clen >= sizeof(impl_class)) clen = sizeof(impl_class)-1;
                                        memcpy(impl_class, p, clen);
                                        impl_class[clen] = 0;
                                        size_t nlen = paren - (lastslash + 1);
                                        if (nlen >= sizeof(impl_name)) nlen = sizeof(impl_name)-1;
                                        memcpy(impl_name, lastslash + 1, nlen);
                                        impl_name[nlen] = 0;
                                    } else {
                                        /* no slash: whole thing is method name? unlikely */
                                        strncpy(impl_name, p, sizeof(impl_name)-1);
                                    }
                                    strncpy(impl_desc, paren, sizeof(impl_desc)-1);
                                } else {
                                    /* no descriptor; treat whole as class/name */
                                    char *ls = strrchr(p, '/');
                                    if (ls != NULL) {
                                        size_t clen = ls - p;
                                        if (clen >= sizeof(impl_class)) clen = sizeof(impl_class)-1;
                                        memcpy(impl_class, p, clen);
                                        impl_class[clen] = 0;
                                        strncpy(impl_name, ls + 1, sizeof(impl_name)-1);
                                    } else {
                                        strncpy(impl_name, p, sizeof(impl_name)-1);
                                    }
                                }
                                /* sam name from invokedynamic name */
                                /* mname may be null? use the id name? We have mname? In invokedynamic, mname computed. Use a fallback. */
                                /* captured_count = pcnt */
                                nabu_closure_t *cl = (nabu_closure_t *)interp_object_alloc(sizeof(nabu_closure_t));
                                cl->impl_class = interp_string_dup(impl_class[0] ? impl_class : "?");
                                cl->impl_name = interp_string_dup(impl_name[0] ? impl_name : "?");
                                cl->impl_desc = interp_string_dup(impl_desc[0] ? impl_desc : (mdesc ? mdesc : "?"));
                                cl->captured_count = pcnt;
                                cl->captured = captured;
                                cl->sam_name = interp_string_dup(mname != NULL ? mname : "apply");
                                if (mdesc != NULL) {   /* "(captured)Lpkg/Iface;" */
                                    const char *rp = strchr(mdesc, ')');
                                    if (rp != NULL && rp[1] == 'L') { cl->iface = interp_string_dup(rp + 2); size_t il = strlen(cl->iface); if (il > 0 && cl->iface[il - 1] == ';') cl->iface[il - 1] = 0; }
                                }
                                /* register */
                                nabu_closure_register(cl);
                                push(f, (void *)cl);
                            } else {
                                /* Unknown invokedynamic: pop args, push null. */
                                for (int i = 0; i < pcnt; i++) pop(f);
                                push(f, NULL);
                            }
                        }
                    }
                }
                break;
            }
            case 0xbb: { /* new */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                char *cname = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 7) cname = nabu_cp_class_name(m->const_pool, idx);
                }
                if (cname != NULL && getenv("NABU_TRACE_EXC") != NULL && (strstr(cname, "Exception") != NULL || strstr(cname, "Error") != NULL))
                    fprintf(stderr, "new %s in %s.%s%s pc=%d\n", cname, m->class_name, m->name, m->desc, f->pc);
                if (cname != NULL && cname[0] != '[' && strncmp(cname, "java/", 5) != 0 && strncmp(cname, "javax/", 6) != 0 && strncmp(cname, "jdk/", 4) != 0 && strncmp(cname, "sun/", 4) != 0
                        && nabu_classfile_load_class(cname) != 0 && nabu_interp_find_method(cname, NULL, NULL) == NULL) {
                    /* a class of a library that is not on the class path: code probes for optional classes (Hibernate and Oracle's OsonModule) */
                    nabu_interp_throw_msg("java/lang/NoClassDefFoundError", "java/lang/LinkageError", cname);
                    if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                    running = 0; break;
                }
                push(f, interp_new_object(cname));
                break;
            }
            case 0xbc: {
                int type = m->code[f->pc++];
                int count = (int)(intptr_t)pop(f);
                if (count < 0) { interp_throw_negsize(count); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                int esize = 1;
                switch (type) { case 4: case 8: esize=1; break; case 5: case 9: esize=2; break; case 6: case 10: esize=4; break; case 7: case 11: esize=8; break; default: esize=1; break; }
                void *arr = count > INT_MAX - 2 ? NULL /* the limit of the JVM */ : interp_array_alloc(8 + (size_t)count * esize, 0);
                if (arr == NULL) { interp_throw_oom(); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                {
                    *(int *)arr = count; ((int *)arr)[1] = esize;
                    static const char *const descs[] = { "[Z", "[C", "[F", "[D", "[B", "[S", "[I", "[J" };
                    if (type >= 4 && type <= 11) nabu_interp_tag_array(arr, descs[type - 4]);
                }
                push(f, arr);
                break;
            }
            case 0xbd: {
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                int count = (int)(intptr_t)pop(f);
                if (count < 0) { interp_throw_negsize(count); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                void *arr = count > INT_MAX - 2 ? NULL /* the limit of the JVM */ : interp_array_alloc(8 + (size_t)count * sizeof(void *), 1);
                if (arr == NULL) { interp_throw_oom(); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                {
                    *(int *)arr = count; ((int *)arr)[1] = (int)sizeof(void *);
                    const char *cn = (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) ? nabu_cp_class_name(m->const_pool, idx) : NULL;
                    if (cn != NULL) { char d[300]; interp_ref_array_desc(cn, d, sizeof d); nabu_interp_tag_array(arr, d); }
                }
                push(f, arr);
                break;
            }
            case 0xbe: { void *arr=pop(f); int len=0; if (arr == NULL && strict_nulls(m)) { interp_array_dbg(NULL, -1, m, f->pc); interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; } if(arr!=NULL) len=*(int*)arr; push(f,(void*)(intptr_t)len); break; }
            case 0xbf: {
                void *exc = pop(f);
                if (exc == NULL && strict_nulls(m)) { interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }   /* throw null */
                interp_pending_exception = exc;
                if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                running = 0; break;
            }
            case 0xc0: {   /* checkcast: a value whose class is known and is not the one asked for is a ClassCastException; the others (null, arrays, lambdas, proxies, sentinels) pass */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *obj = pop(f); push(f, obj);
                if (obj != NULL && interp_cast_check()) {
                    const char *cname = (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) ? nabu_cp_class_name(m->const_pool, idx) : NULL;
                    const char *vt = cname != NULL && cname[0] != '[' ? interp_cast_source(obj) : NULL;
                    if (cname != NULL && cname[0] == '[' && strict_nulls(m)) {   /* a cast to an array: of a value whose class is certain */
                        const char *from = interp_cast_source(obj);
                        if (from == NULL && ((uintptr_t)obj < 0x100000000ull || (uintptr_t)obj >= 0xffffffff80000000ull)) from = "java/lang/Integer";
                        if (from == NULL && (uintptr_t)obj < NABU_PTR_LIMIT && !nabu_is_proxy(obj) && nabu_as_closure(obj) == NULL && interp_is_interned((const char *)obj)) from = "java/lang/String";
                        if (from != NULL && !interp_instanceof(obj, cname)) { interp_throw_cce(from, cname); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                    }
                    if (vt == NULL && cname != NULL && cname[0] != '[' && strict_nulls(m) && !is_jdk_class(cname) && nabu_box_kind(obj) == 0) vt = interp_unboxed_class(obj);
                    if (vt == NULL && cname != NULL && cname[0] != '[' && ((uintptr_t)obj < 0x100000000ull || (uintptr_t)obj >= 0xffffffff80000000ull) && strcmp(cname, "java/lang/String") == 0) vt = "java/lang/Integer";   /* a raw number cast to String */
                    if (vt == NULL && cname != NULL && strict_nulls(m) && interp_is_box_class(cname) && (uintptr_t)obj >= 0x100000000ull && (uintptr_t)obj < NABU_PTR_LIMIT /* not a negative raw number */ && !nabu_is_proxy(obj) && nabu_as_closure(obj) == NULL
                            && interp_type_name(obj) == NULL && nabu_box_kind(obj) == 0) vt = "java/lang/String";   /* a plain C string */
                    if (vt != NULL && vt[0] == '[' && !interp_instanceof(obj, cname)) { interp_throw_cce(vt, cname); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                    if (vt != NULL && vt[0] != '[' && strcmp(vt, "java/lang/String") == 0 && (strcmp(cname, "java/lang/CharSequence") == 0 || strcmp(cname, "java/lang/Comparable") == 0 || strcmp(cname, "java/io/Serializable") == 0
                            || strcmp(cname, "java/lang/constant/Constable") == 0 || strcmp(cname, "java/lang/constant/ConstantDesc") == 0)) vt = NULL;
                    if (vt != NULL && vt[0] != '[' && !class_is_a(vt, cname, 0) && nabu_classfile_load_class(cname) == 0) {
                        interp_throw_cce(vt, cname);
                        if (interp_jmp_active) longjmp(interp_jmp_buf, 1);
                        running = 0; break;
                    }
                }
                break;
            }
            case 0xc2: case 0xc3: {   /* monitorenter / monitorexit */
                void *mo = pop(f);
                if (op == 0xc2 && mo == NULL && strict_nulls(m)) { interp_throw_array(1); if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; break; }
                if (op == 0xc2) { if (!nabu_interp_monitor_enter(mo)) { if (interp_jmp_active) longjmp(interp_jmp_buf, 1); running = 0; } }
                else nabu_interp_monitor_exit(mo);
                break;
            }
            case 0xc8: { int32_t off = (int32_t)(((uint32_t)m->code[f->pc] << 24) | ((uint32_t)m->code[f->pc+1] << 16) | ((uint32_t)m->code[f->pc+2] << 8) | m->code[f->pc+3]); f->pc += off - 1; break; }   /* goto_w */
            case 0xc4: { /* wide */
                int wop = m->code[f->pc++];
                int widx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                if (wop == 0x84) { int16_t inc = (int16_t)((m->code[f->pc] << 8) | m->code[f->pc+1]); f->pc += 2; f->locals[widx] = (void *)(intptr_t)((int)(intptr_t)f->locals[widx] + inc); }
                else if (wop >= 0x15 && wop <= 0x19) push(f, f->locals[widx]);
                else if (wop >= 0x36 && wop <= 0x3a) f->locals[widx] = pop(f);
                else if (wop == 0xa9) f->pc = (int)(intptr_t)f->locals[widx];   /* wide ret */
                else { fprintf(stderr, "interp: unsupported wide opcode 0x%x\n", wop); running = 0; }
                break;
            }
            case 0xc1: { /* instanceof */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                void *obj = pop(f);
                const char *cname = (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) ? nabu_cp_class_name(m->const_pool, idx) : NULL;
                int io = interp_instanceof(obj, cname);
                { static const char *dbg = (const char *)1; if (dbg == (const char *)1) dbg = getenv("NABU_TRACE_INSTANCEOF");
                  if (dbg != NULL && !io && obj != NULL && cname != NULL && strstr(cname, dbg) != NULL) {
                      const char *tn = interp_type_name(obj);
                      fprintf(stderr, "instanceof false: %p type=%s of %s in %s.%s; is_a=%d\n", obj, tn ? tn : "?", cname, m->class_name, m->name, tn ? class_is_a(tn, cname, 0) : -1); } }
                push(f, (void *)(intptr_t)io);
                break;
            }
            case 0xc5: { /* multianewarray */
                int idx = (m->code[f->pc] << 8) | m->code[f->pc+1]; f->pc += 2;
                int dims = m->code[f->pc++];
                char *cname = NULL;
                if (m->const_pool != NULL && idx > 0 && idx < m->const_pool->count) {
                    nabu_cp_entry *e = &m->const_pool->entries[idx];
                    if (e->tag == 7) cname = nabu_cp_class_name(m->const_pool, idx);
                }
                if (cname == NULL) cname = strdup("[[I");
                int *counts = (int *)malloc(sizeof(int) * (dims > 0 ? dims : 1));
                for (int d = dims - 1; d >= 0; d--) counts[d] = (int)(intptr_t)pop(f);
                void *arr = alloc_multi(cname, counts, dims);
                free(counts);
                push(f, arr);
                break;
            }
            default: {
                fprintf(stderr, "interp: unsupported opcode 0x%02x at pc=%d\n", op, f->pc-1);
                abort();
            }
        }
    }
    interp_jmp_active = prev_active;
    interp_cur_frame = f->caller;
    if (prev_active) memcpy(interp_jmp_buf, prev_jmp, sizeof(jmp_buf));
    frame_free(f);
    return result;
}

/* The class whose main() the program was started with (what a StackWalker finds at the bottom of the stack). */
char nabu_main_class[300];
const char *nabu_interp_main_class(void) { return nabu_main_class[0] ? nabu_main_class : NULL; }

void *nabu_interp_invoke_by_name(const char *class_name, const char *name,
                                 const char *desc, void **args, int nargs) {
    nabu_interp_method_t *m = nabu_interp_find_method(class_name, name, desc);
    if (m == NULL) {
        fprintf(stderr, "interp: method not found %s.%s%s\n",
                class_name ? class_name : "?", name ? name : "?", desc ? desc : "");
        return NULL;
    }
    if (strcmp(name, "main") == 0 && nabu_main_class[0] == 0) snprintf(nabu_main_class, sizeof nabu_main_class, "%s", class_name);
    return nabu_interp_invoke(m, args, nargs);
}

/* ---- Threads ----
 * Thread.start makes a real thread (nabu_gc_thread_create) that runs the thread's run() in the interpreter. All of them run under
 * the global lock of the runtime (nabu_gil_*), which is handed over only where a thread blocks: sleep, join, wait, park and the end
 * of a thread. Between those points a thread runs alone, so the shared tables of the interpreter need no lock, and `synchronized`
 * needs none either (a synchronized block that blocks inside is not exclusive). The state of an invocation (the jump buffer) is
 * per thread; the pending exception stays global (compiled code stores into that address) and is taken before any hand-over.
 * Every thread has a record: the interrupt flag, the permit of park/unpark and what it is doing (for Thread.getState). */
enum { JT_NEW = 0, JT_RUNNABLE, JT_TIMED_WAITING, JT_WAITING, JT_TERMINATED, JT_BLOCKED };
typedef struct jthread { void *obj; int state; int interrupted; int permit; struct jthread *next; int held; void *cur; void *svcache; } jthread;   /* held: the monitors it holds; cur: the virtual thread mounted on it */
static jthread *jthreads = NULL;
/* Without the lock between the threads (NABU_INTERP_PARALLEL=1) the state of threads and monitors (records, owners, counts, waiters, the
 * permit and interrupt flags) is guarded by one mutex, and every wait is a wait on one condition: whatever changes that a waiter may be
 * waiting for broadcasts it. With the lock between the threads these functions do nothing and nabu_gil_signal wakes the waiters. */
static pthread_mutex_t jrt_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t jrt_cv = PTHREAD_COND_INITIALIZER;
NABU_TLS_VAR(int, jrt_depth, 0)
#define jrt_depth NABU_TLS(jrt_depth)
static inline void jrt_lock(void) { if (nabu_parallel && jrt_depth++ == 0) pthread_mutex_lock(&jrt_mu); }
static inline void jrt_unlock(void) { if (nabu_parallel && --jrt_depth == 0) pthread_mutex_unlock(&jrt_mu); }
static inline void jrt_signal(void) { if (nabu_parallel) pthread_cond_broadcast(&jrt_cv); else nabu_gil_signal(); }
static jthread jt_main_rec;            /* the main thread: its Thread object is made when it is first asked for */
NABU_TLS_VAR(jthread *, jt_current, NULL)
#define jt_current NABU_TLS(jt_current)

static jthread *jthread_find(void *obj) {
    jrt_lock();
    jthread *t = jthreads;
    while (t != NULL && t->obj != obj) t = t->next;
    jrt_unlock();
    return t;
}

static void jt_set_field(void *obj, const char *cls, const char *name, void *val) {
    int fi = nabu_interp_field_index(cls, name);
    if (fi >= 0) ((void **)((char *)obj + sizeof(nabu_object)))[fi] = val;
}

/* The Thread object of the main thread: a bare object with a name, an id and a FieldHolder with the normal priority (the JDK's
 * constructor cannot make it: it asks for the current thread). */
static jthread *jt_self(void) {
    if (jt_current != NULL) return jt_current;
    if (jt_main_rec.obj == NULL) {
        void *t = interp_new_object("java/lang/Thread");
        void *holder = interp_new_object("java/lang/Thread$FieldHolder");
        jt_set_field(holder, "java/lang/Thread$FieldHolder", "priority", (void *)(intptr_t)5);
        jt_set_field(t, "java/lang/Thread", "holder", holder);
        jt_set_field(t, "java/lang/Thread", "name", strdup("main"));
        jt_set_field(t, "java/lang/Thread", "tid", (void *)(intptr_t)1);
        jt_main_rec.obj = t;
        jt_main_rec.state = JT_RUNNABLE;
        jt_main_rec.next = jthreads;
        jthreads = &jt_main_rec;
    }
    return &jt_main_rec;
}

/* The Thread object that runs this code. */
void *nabu_interp_current_thread(void) { jthread *t = jt_self(); return t->cur != NULL ? t->cur : t->obj; }

/* The thread that runs this code, without making its Thread object (monitors need only an identity). */
static jthread *jt_id(void) { return jt_current != NULL ? jt_current : &jt_main_rec; }

/* An InterruptedException when the thread was interrupted; the flag is cleared. */
/* Reads and clears the interrupt flag. */
static int jt_take_interrupt(jthread *t) {
    jrt_lock();
    int was = t->interrupted;
    t->interrupted = 0;
    jrt_unlock();
    return was;
}
static int jt_check_interrupt(jthread *t) {
    if (!jt_take_interrupt(t)) return 0;
    nabu_interp_throw("java/lang/InterruptedException", "java/lang/Exception");
    return 1;
}
static void jt_throw_interrupted(void) { nabu_interp_throw("java/lang/InterruptedException", "java/lang/Exception"); }

/* Waits (the lock is given up) until `done(arg)` is true, the thread is interrupted (when `interruptible`) or the time passed (ms,
 * negative: for ever). Returns 1 when the condition held, 0 on a timeout and -1 when interrupted (the flag is cleared; no exception). */
/* A wait for the event of another thread (nabu_gil_signal). Without the lock between the threads: the condition of the runtime state, with
 * the mutex held, at most `wait_ms` (a negative number: for ever, in slices so that a missed wake-up costs a few milliseconds). */
static void jt_block(int64_t wait_ms) {
    if (!nabu_parallel) { nabu_gil_wait(wait_ms); return; }
    int64_t slice = wait_ms < 0 || wait_ms > 50 ? 50 : (wait_ms == 0 ? 1 : wait_ms);
    struct timespec dl; clock_gettime(CLOCK_REALTIME, &dl);
    dl.tv_sec += (time_t)(slice / 1000); dl.tv_nsec += (long)(slice % 1000) * 1000000L;
    if (dl.tv_nsec >= 1000000000L) { dl.tv_sec++; dl.tv_nsec -= 1000000000L; }
    pthread_cond_timedwait(&jrt_cv, &jrt_mu, &dl);
}
static int jt_wait_inner(jthread *self, int state, int (*done)(void *), void *arg, int64_t ms, int interruptible);
/* a wait never holds the world lock (a native that blocks runs with it): given up before the runtime mutex is taken, so the two never nest the other way round */
static int jt_wait(jthread *self, int state, int (*done)(void *), void *arg, int64_t ms, int interruptible) {
    int sv = world_suspend();
    int r = jt_wait_inner(self, state, done, arg, ms, interruptible);
    world_resume(sv);
    return r;
}
static int jt_wait_inner(jthread *self, int state, int (*done)(void *), void *arg, int64_t ms, int interruptible) {
    struct timespec end; clock_gettime(CLOCK_REALTIME, &end);
    if (ms > 0) { end.tv_sec += (time_t)(ms / 1000); end.tv_nsec += (int64_t)(ms % 1000) * 1000000L; if (end.tv_nsec >= 1000000000L) { end.tv_sec++; end.tv_nsec -= 1000000000L; } }
    int result = 0;
    jrt_lock();
    self->state = state;
    for (;;) {
        if (done != NULL && done(arg)) { result = 1; break; }
        if (interruptible && self->interrupted) { self->interrupted = 0; result = -1; break; }   /* the caller throws: another thread must not see a pending exception while this one waits again */
        int64_t wait = -1;
        if (ms >= 0) {
            struct timespec now; clock_gettime(CLOCK_REALTIME, &now);
            wait = (int64_t)(end.tv_sec - now.tv_sec) * 1000 + (end.tv_nsec - now.tv_nsec) / 1000000L;
            if (wait <= 0) { result = 0; break; }
        }
        if (!nabu_threads_active) {   /* alone: only time passes */
            if (wait < 0) break;
            struct timespec ts = { (time_t)(wait / 1000), (int64_t)(wait % 1000) * 1000000L };
#ifdef _WIN32
            Sleep((DWORD)wait);
#else
            nanosleep(&ts, NULL);
#endif
        } else jt_block(wait);
    }
    self->state = JT_RUNNABLE;
    jrt_unlock();
    return result;
}

/* A functional-interface object (a lambda or an object of the program): the method of that name with these arguments. */
static void *call_functional(void *obj, const char *name, const char *desc, void **args, int n) {
    nabu_closure_t *cl = nabu_as_closure(obj);
    if (cl != NULL) return call_closure(cl, args, n);
    const char *rt = interp_type_name(obj);
    nabu_interp_method_t *m = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, name, desc, 0) : NULL;
    if (m == NULL) return NULL;
    void **all = (void **)malloc(sizeof(void *) * (size_t)(n + 1));
    all[0] = obj;
    for (int i = 0; i < n; i++) all[i + 1] = args[i];
    void *r = nabu_interp_invoke(m, all, n + 1);
    free(all);
    return r;
}

void *nabu_interp_call_functional(void *obj, const char *name, const char *desc, void **args, int n) { return call_functional(obj, name, desc, args, n); }

/* The handler of the thread, else the one of all threads (Thread.setDefaultUncaughtExceptionHandler), else NULL. */
static void *jthread_handler(void *thread) {
    int fi = nabu_interp_field_index("java/lang/Thread", "uncaughtExceptionHandler");
    void *handler = fi >= 0 && thread != NULL ? ((void **)((char *)thread + sizeof(nabu_object)))[fi] : NULL;
    if (handler != NULL) return handler;
    void **all = (void **)nabu_interp_static_address("java/lang/Thread", "defaultUncaughtExceptionHandler");
    return all != NULL ? *all : NULL;
}

static void jthread_uncaught(void *thread, void *exc) {
    void *handler = jthread_handler(thread);
    if (handler != NULL) {
        void *a[2] = { thread, exc };
        call_functional(handler, "uncaughtException", "(Ljava/lang/Thread;Ljava/lang/Throwable;)V", a, 2);
        interp_pending_exception = NULL;
        return;
    }
    nabu_interp_method_t *gn = nabu_interp_resolve_in_hierarchy("java/lang/Thread", "getName", "()Ljava/lang/String;", 0);
    void *ga[1] = { thread };
    const char *name = gn != NULL ? (const char *)nabu_interp_invoke(gn, ga, 1) : NULL;
    interp_pending_exception = NULL;
    char *text = nabu_interp_object_to_string(exc);
    fprintf(stderr, "Exception in thread \"%s\" %s\n", name != NULL ? name : "?", text);
    free(text);
}

static void *jthread_main(void *arg) {
    jthread *t = (jthread *)arg;
    nabu_gil_acquire();
    jt_current = t;
    jrt_lock(); t->state = JT_RUNNABLE; jrt_unlock();
    const char *rt = interp_type_name(t->obj);
    nabu_interp_method_t *run = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, "run", "()V", 0) : NULL;
    if (run != NULL) {
        void *a[1] = { t->obj };
        nabu_interp_invoke(run, a, 1);
        if (interp_pending_exception != NULL) { void *exc = interp_pending_exception; interp_pending_exception = NULL; jthread_uncaught(t->obj, exc); }
    }
    jrt_lock();
    t->state = JT_TERMINATED;
    jrt_signal();
    jrt_unlock();
    nabu_gil_release();
    return NULL;
}

/* At the end of the program the non-daemon threads that still run are waited for. */
static void jthread_await_all(void) {
    interp_exiting = 1;
    for (;;) {
        int pending = 0;
        jrt_lock();
        int nt = 0; for (jthread *t = jthreads; t != NULL; t = t->next) nt++;
        jthread **snap = (jthread **)malloc(sizeof(jthread *) * (size_t)(nt + 1)); nt = 0;
        for (jthread *t = jthreads; t != NULL; t = t->next) if (t != &jt_main_rec && t->state != JT_TERMINATED) snap[nt++] = t;
        jrt_unlock();
        for (int ti = 0; ti < nt; ti++) {
            jthread *t = snap[ti];
            nabu_interp_method_t *dm = nabu_interp_resolve_in_hierarchy("java/lang/Thread", "isDaemon", "()Z", 0);
            void *da[1] = { t->obj };
            if (dm == NULL || (int)(intptr_t)nabu_interp_invoke(dm, da, 1) == 0) pending = 1;
        }
        free(snap);
        if (!pending) return;
        jrt_lock(); jt_block(-1); jrt_unlock();
    }
}

/* The same, asked for by the program's main before it returns: the atexit handler would run Java code on a thread whose thread locals
 * are gone already (the JIT library's panics then abort the process). */
void nabu_interp_await_threads(void) { if (nabu_threads_active) jthread_await_all(); }

/* The threads that run, main among them (ThreadMXBean.getThreadCount). */
int nabu_interp_live_threads(void) {
    int n = 1;
    jrt_lock();
    for (jthread *t = jthreads; t != NULL; t = t->next) if (t != &jt_main_rec && t->state != JT_TERMINATED) n++;
    jrt_unlock();
    return n;
}

/* The exception main did not catch goes to a handler of the program, when it set one: 1 then. */
int nabu_interp_handle_uncaught(void) {
    if (interp_pending_exception == NULL) return 0;
    void *exc = interp_pending_exception; interp_pending_exception = NULL;
    void *thread = jt_self()->obj;
    if (jthread_handler(thread) == NULL) { interp_pending_exception = exc; return 0; }
    jthread_uncaught(thread, exc);
    return 1;
}

/* The end of the program without System.exit: the shutdown hooks run, as they do when the JVM goes down. */
void nabu_interp_run_shutdown_hooks(void) {
    if (nabu_interp_find_method("java/lang/ApplicationShutdownHooks", "runHooks", "()V") == NULL) return;   /* no hook was ever added */
    nabu_interp_invoke_by_name("java/lang/Shutdown", "shutdown", "()V", NULL, 0);
}

/* The first thread start: from here on the threads take turns under the lock. */
static void jthread_activate(void) {
    if (nabu_threads_active) return;
    /* Phase 5 of docs/interpreter-parallel-threads.md: no lock between the threads unless NABU_GIL=1. */
    { nabu_parallel = interp_parallel_wanted(); nabu_spin_hints = !nabu_parallel;
      if (nabu_parallel) { nabu_gil_hook_release = world_gil_release; nabu_gil_hook_acquire = world_gil_acquire; } }
    nabu_threads_active = 1;
    nabu_gc_threads_enabled();
    nabu_gil_acquire();
    atexit(jthread_await_all);
}

void nabu_interp_thread_start(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *obj = nargs > 0 ? args[0] : NULL;
    if (obj == NULL) return;
    jthread *had = jthread_find(obj);
    if (had != NULL) { nabu_interp_throw("java/lang/IllegalThreadStateException", "java/lang/IllegalArgumentException"); return; }
    jt_self();
    jthread_activate();
    jthread *t = (jthread *)calloc(1, sizeof *t);
    t->obj = obj;
    t->state = JT_RUNNABLE;
    jrt_lock();
    t->next = jthreads;
    jthreads = t;
    jrt_unlock();
    if (nabu_gc_thread_create(jthread_main, t, (size_t)32 << 20) != 0) { jrt_lock(); t->state = JT_TERMINATED; jrt_signal(); jrt_unlock(); fprintf(stderr, "interp: cannot create a thread\n"); }
}

static int jt_is_done(void *arg) { return ((jthread *)arg)->state == JT_TERMINATED; }

/* A virtual thread of the JDK (not a bound one: that has a thread of its own and a record). Its methods run in the JDK's bytecode. */
static int jt_is_virtual(void *obj) { return obj != NULL && interp_instanceof(obj, "java/lang/VirtualThread"); }
static void *jt_call_virtual(void *obj, const char *name, const char *desc, void *arg, int nargs) {
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy("java/lang/VirtualThread", name, desc, 0);
    if (m == NULL) return NULL;
    void *a[2] = { obj, arg };
    return nabu_interp_invoke(m, a, nargs + 1);
}

static void nabu_interp_thread_join_held(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_join(nabu_interp_frame_t *frame, void **args, int nargs) {
    int sv = world_suspend();
    nabu_interp_thread_join_held(frame, args, nargs);
    world_resume(sv);
}
static void nabu_interp_thread_join_held(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    jthread *t = nargs > 0 ? jthread_find(args[0]) : NULL;
    int64_t ms = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;   /* join(long millis): 0 is for ever */
    if (t == NULL && jt_is_virtual(nargs > 0 ? args[0] : NULL)) {
        if ((int)(intptr_t)jt_call_virtual(args[0], "alive", "()Z", NULL, 0)) jt_call_virtual(args[0], "joinNanos", "(J)Z", (void *)(intptr_t)(ms * 1000000), 1);
        return;
    }
    if (t == NULL || t == &jt_main_rec) return;
    jthread *self = jt_self();
    if (jt_check_interrupt(self)) return;
    if (jt_wait(self, ms > 0 ? JT_TIMED_WAITING : JT_WAITING, jt_is_done, t, ms > 0 ? ms : -1, 1) == -1) jt_throw_interrupted();
}

static void nabu_interp_thread_sleep_held(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_sleep(nabu_interp_frame_t *frame, void **args, int nargs) {
    int sv = world_suspend();
    nabu_interp_thread_sleep_held(frame, args, nargs);
    world_resume(sv);
}
static void nabu_interp_thread_sleep_held(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int64_t ms = nargs > 0 ? (int64_t)(intptr_t)args[0] : 0;
    jthread *self = jt_self();
    if (jt_take_interrupt(self)) { nabu_interp_throw_msg("java/lang/InterruptedException", "java/lang/Exception", "sleep interrupted"); return; }
    if (ms <= 0) return;
    if (jt_wait(self, JT_TIMED_WAITING, NULL, NULL, ms, 1) == -1) nabu_interp_throw_msg("java/lang/InterruptedException", "java/lang/Exception", "sleep interrupted");
}

/* Thread.sleep0(nanos) / sleepNanos0(nanos): the JDK's Thread.sleep runs a virtual thread's sleep itself */
void nabu_interp_thread_sleepNanos(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a[1] = { (void *)(intptr_t)(nargs > 0 ? ((int64_t)(intptr_t)args[0] + 999999) / 1000000 : 0) };
    nabu_interp_thread_sleep(frame, a, 1);
}

void nabu_interp_thread_isAlive(nabu_interp_frame_t *frame, void **args, int nargs) {
    jthread *t = nargs > 0 ? jthread_find(args[0]) : NULL;
    if (t == NULL && jt_is_virtual(nargs > 0 ? args[0] : NULL)) { frame->result = jt_call_virtual(args[0], "alive", "()Z", NULL, 0); frame->has_result = 1; return; }
    jrt_lock();
    frame->result = (void *)(intptr_t)(t != NULL && t->state != JT_TERMINATED);
    jrt_unlock();
    frame->has_result = 1;
}

/* Thread.getState: NEW before start, TERMINATED after the end, RUNNABLE, TIMED_WAITING (sleep, a timed join or wait) or WAITING. */
void nabu_interp_thread_getState(nabu_interp_frame_t *frame, void **args, int nargs) {
    jthread *t = nargs > 0 ? jthread_find(args[0]) : NULL;
    if (t == NULL && jt_is_virtual(nargs > 0 ? args[0] : NULL)) { frame->result = jt_call_virtual(args[0], "threadState", "()Ljava/lang/Thread$State;", NULL, 0); frame->has_result = 1; return; }
    jrt_lock(); int st = t == NULL ? -1 : t->state; jrt_unlock();
    const char *name = t == NULL ? "NEW" : st == JT_TERMINATED ? "TERMINATED" : st == JT_TIMED_WAITING ? "TIMED_WAITING" : st == JT_WAITING ? "WAITING" : st == JT_BLOCKED ? "BLOCKED" : "RUNNABLE";
    ensure_clinit("java/lang/Thread$State");
    nabu_static_t *sl = static_slot("java/lang/Thread$State", name, 0);
    frame->result = sl != NULL ? sl->value : NULL;
    frame->has_result = 1;
}

/* Thread.interrupt: the flag, and a thread that sleeps, joins, waits or parks wakes up. */
void nabu_interp_thread_interrupt(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *obj = nargs > 0 ? args[0] : NULL;
    jthread *t = obj == jt_self()->obj ? jt_self() : jthread_find(obj);
    if (t == NULL) return;
    jrt_lock();
    t->interrupted = 1;
    jrt_signal();
    jrt_unlock();
}

void nabu_interp_thread_isInterrupted(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = nargs > 0 ? args[0] : NULL;
    jthread *t = obj == jt_self()->obj ? jt_self() : jthread_find(obj);
    int clear = nargs > 1 && (int)(intptr_t)args[1] != 0;   /* isInterrupted(boolean ClearInterrupted) */
    if (t == NULL && jt_is_virtual(obj)) {   /* a virtual thread keeps the flag in its object */
        int fi = nabu_interp_field_index("java/lang/Thread", "interrupted");
        void **slot = fi >= 0 ? &((void **)((char *)obj + sizeof(nabu_object)))[fi] : NULL;
        int was = slot != NULL && ((intptr_t)*slot & 0xff) != 0;
        if (slot != NULL && clear) *slot = NULL;
        frame->result = (void *)(intptr_t)was; frame->has_result = 1; return;
    }
    jrt_lock();
    int was = t != NULL && t->interrupted;
    if (t != NULL && clear) t->interrupted = 0;
    jrt_unlock();
    frame->result = (void *)(intptr_t)was; frame->has_result = 1;
}

/* Thread.interrupted(): the flag of the current thread, which is cleared. */
void nabu_interp_thread_interrupted(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    jthread *self = jt_self();
    if (self->cur != NULL) {   /* a virtual thread is mounted: its own flag */
        void *a[1] = { self->cur };
        frame->result = call_functional(self->cur, "getAndClearInterrupt", "()Z", a, 0); frame->has_result = 1; return;
    }
    jrt_lock();
    int was = self->interrupted;
    self->interrupted = 0;
    jrt_unlock();
    frame->result = (void *)(intptr_t)was; frame->has_result = 1;
}

/* Unsafe.park(boolean isAbsolute, long time) and Unsafe.unpark(Object thread): LockSupport. One permit per thread. */
static int jt_has_permit(void *arg) { return ((jthread *)arg)->permit; }
static void nabu_interp_unsafe_park_held(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_unsafe_park(nabu_interp_frame_t *frame, void **args, int nargs) {
    int sv = world_suspend();
    nabu_interp_unsafe_park_held(frame, args, nargs);
    world_resume(sv);
}
static void nabu_interp_unsafe_park_held(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int absolute = nargs > 1 && (int)(intptr_t)args[1] != 0;
    int64_t time = nargs > 2 ? (int64_t)(intptr_t)args[2] : 0;
    jthread *self = jt_self();
    int64_t ms = -1;
    if (absolute) { struct timespec now; clock_gettime(CLOCK_REALTIME, &now); ms = time - ((int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000L); if (ms <= 0) return; }
    else if (time > 0) { ms = (time + 999999) / 1000000; }   /* nanoseconds */
    else if (time < 0) return;
    jrt_lock();
    if (self->permit) { self->permit = 0; jrt_unlock(); return; }
    if (self->interrupted) { jrt_unlock(); return; }   /* park returns at once; the flag stays for the caller */
    int r = jt_wait(self, ms >= 0 ? JT_TIMED_WAITING : JT_WAITING, jt_has_permit, self, ms, 1);
    if (r == -1) self->interrupted = 1;   /* an interrupt ends the park without an exception and stays set */
    self->permit = 0;
    jrt_unlock();
}
void nabu_interp_unsafe_unpark(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *obj = nargs > 1 ? args[1] : NULL;
    jthread *t = obj == jt_self()->obj ? jt_self() : (obj != NULL ? jthread_find(obj) : NULL);
    if (t == NULL) return;
    jrt_lock();
    t->permit = 1;
    jrt_signal();
    jrt_unlock();
}

/* ThreadIdentifiers.next(): thread ids; 1 is the main thread. */
void nabu_interp_thread_next_id(nabu_interp_frame_t *frame, void **args, int nargs) {
    static int64_t next_id = 2;
    (void)args; (void)nargs;
    frame->result = (void *)(intptr_t)__atomic_fetch_add(&next_id, 1, __ATOMIC_RELAXED);
    frame->has_result = 1;
}

/* Thread.genThreadName(): "Thread-0", "Thread-1" ... for a thread without a name. */
void nabu_interp_thread_gen_name(nabu_interp_frame_t *frame, void **args, int nargs) {
    static int n = 0;
    char buf[32];
    (void)args; (void)nargs;
    snprintf(buf, sizeof buf, "Thread-%d", __atomic_fetch_add(&n, 1, __ATOMIC_RELAXED));
    frame->result = strdup(buf);
    frame->has_result = 1;
}

/* ---- Monitors ----
 * `synchronized` (monitorenter/monitorexit and synchronized methods) is a real, re-entrant monitor: an owner thread and a count per
 * object. A thread that meets a monitor of another thread waits (the lock of the runtime is given up) until it is free. Object.wait
 * releases the monitor for the time it waits and takes it back, with the old count, before it returns; notify wakes the first
 * waiter and notifyAll all of them. Entries live in a hash table while they are held, waited on or waited for. */
typedef struct jwaiter { jthread *t; int notified; struct jwaiter *next; } jwaiter;
typedef struct jmon { void *obj; jthread *owner; int count; int blocked; jwaiter *waiters; struct jmon *next; } jmon;
#define JMON_BUCKETS 2048
static jmon *jmon_table[JMON_BUCKETS];
static jmon *jmon_spare = NULL;

static unsigned jmon_hash(void *obj) { uintptr_t x = (uintptr_t)obj; x ^= x >> 17; x *= 0x9E3779B97F4A7C15ull; return (unsigned)(x >> 40) % JMON_BUCKETS; }

static jmon *jmon_find(void *obj, int create) {
    unsigned h = jmon_hash(obj);
    for (jmon *m = jmon_table[h]; m != NULL; m = m->next) if (m->obj == obj) return m;
    if (!create) return NULL;
    jmon *m = jmon_spare;
    if (m != NULL) jmon_spare = m->next; else m = (jmon *)malloc(sizeof *m);
    memset(m, 0, sizeof *m);
    m->obj = obj; m->next = jmon_table[h]; jmon_table[h] = m;
    return m;
}

/* An entry that nobody holds, waits for or waits on is dropped. */
static void jmon_release_if_idle(jmon *m) {
    if (m->count > 0 || m->blocked > 0 || m->waiters != NULL) return;
    unsigned h = jmon_hash(m->obj);
    for (jmon **pp = &jmon_table[h]; *pp != NULL; pp = &(*pp)->next) if (*pp == m) { *pp = m->next; break; }
    m->next = jmon_spare; jmon_spare = m;
}

static int jmon_is_free(void *arg) { return ((jmon *)arg)->owner == NULL; }

/* Waits for the monitor (not interruptible) and takes it with `count`. */
static void jmon_acquire(jmon *m, jthread *self, int count) {
    if (m->owner != NULL && m->owner != self) {
        m->blocked++;
        jt_wait(self, JT_BLOCKED, jmon_is_free, m, -1, 0);
        m->blocked--;
    }
    m->owner = self; m->count = count; self->held++;
}

/* monitorenter. A null is let through (the statics of JDK classes without <clinit> read as null where Java has an object). */
int nabu_interp_monitor_enter(void *obj) {
    if (obj == NULL) return 1;
    jthread *self = jt_id();
    jrt_lock();
    jmon *m = jmon_find(obj, 1);
    if (m->owner == self) m->count++;
    else jmon_acquire(m, self, 1);
    jrt_unlock();
    return 1;
}

void nabu_interp_monitor_exit(void *obj) {
    if (obj == NULL) return;
    jrt_lock();
    jmon *m = jmon_find(obj, 0);
    if (m == NULL || m->owner != jt_id()) { jrt_unlock(); return; }   /* not ours: a program that is wrong in Java throws; here it is let go */
    if (--m->count > 0) { jrt_unlock(); return; }
    m->owner->held--;
    m->owner = NULL;
    if (m->blocked > 0 && nabu_threads_active) jrt_signal();
    jmon_release_if_idle(m);
    jrt_unlock();
}

/* Thread.holdsLock */
void nabu_interp_thread_holdsLock(nabu_interp_frame_t *frame, void **args, int nargs) {
    jrt_lock();
    jmon *m = nargs > 0 && args[0] != NULL ? jmon_find(args[0], 0) : NULL;
    int holds = m != NULL && m->owner == jt_id() && m->count > 0;
    jrt_unlock();
    frame->result = (void *)(intptr_t)holds; frame->has_result = 1;
}

static int jt_notified(void *arg) { return ((jwaiter *)arg)->notified; }

static int jmon_check_owner(void *obj);
static void nabu_interp_object_wait_held(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_object_wait(nabu_interp_frame_t *frame, void **args, int nargs) {
    int sv = world_suspend();
    nabu_interp_object_wait_held(frame, args, nargs);
    world_resume(sv);
}
static void nabu_interp_object_wait_held(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *obj = nargs > 0 ? args[0] : NULL;
    int64_t ms = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;   /* 0: for ever */
    if (obj == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    if (!jmon_check_owner(obj)) return;
    jthread *self = jt_id();
    if (jt_take_interrupt(self)) { jt_throw_interrupted(); return; }
    if (!nabu_threads_active && ms <= 0) return;   /* nobody could notify */
    jrt_lock();
    jmon *m = jmon_find(obj, 1);
    int saved = m->owner == self ? m->count : 0;
    if (saved) { self->held--; m->owner = NULL; m->count = 0; if (nabu_threads_active) jrt_signal(); }
    jwaiter w = { self, 0, NULL };
    { jwaiter **pp = &m->waiters; while (*pp != NULL) pp = &(*pp)->next; *pp = &w; }   /* in order of arrival */
    int r = jt_wait(self, ms > 0 ? JT_TIMED_WAITING : JT_WAITING, jt_notified, &w, ms > 0 ? ms : -1, 1);
    for (jwaiter **pp = &m->waiters; *pp != NULL; pp = &(*pp)->next) if (*pp == &w) { *pp = w.next; break; }
    if (saved) jmon_acquire(m, self, saved);
    else jmon_release_if_idle(m);
    jrt_unlock();
    if (r == -1) jt_throw_interrupted();
}

static void jmon_notify(void *obj, int all) {
    jrt_lock();
    jmon *m = obj != NULL ? jmon_find(obj, 0) : NULL;
    if (m == NULL) { jrt_unlock(); return; }
    for (jwaiter *w = m->waiters; w != NULL; w = w->next) {
        if (w->notified) continue;
        w->notified = 1;
        if (!all) break;
    }
    if (nabu_threads_active) jrt_signal();
    jrt_unlock();
}
/* notify and wait without the monitor: IllegalMonitorStateException (a null is let through, as monitorenter does) */
static int jmon_check_owner(void *obj) {
    if (obj == NULL) return 1;
    jrt_lock();
    jmon *m = jmon_find(obj, 0);
    int mine = m != NULL && m->owner == jt_id();
    jrt_unlock();
    if (mine) return 1;
    nabu_interp_throw_msg("java/lang/IllegalMonitorStateException", "java/lang/RuntimeException", "current thread is not owner");
    return 0;
}
void nabu_interp_object_notify(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; void *o = nargs > 0 ? args[0] : NULL; if (jmon_check_owner(o)) jmon_notify(o, 0); }
void nabu_interp_object_notifyAll(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; void *o = nargs > 0 ? args[0] : NULL; if (jmon_check_owner(o)) jmon_notify(o, 1); }

/* ForkJoinPool.managedBlock(ManagedBlocker): for a thread that is no ForkJoinWorkerThread this is just: block until the blocker is released
 * (the pool itself is not used). The blockers of the locks (AQS conditions) and queues call this. */
void nabu_interp_managed_block(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *b = nargs > 0 ? args[0] : NULL;
    if (b == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    for (;;) {
        void *a[1] = { b };
        void *rel = call_functional(b, "isReleasable", "()Z", a, 0);
        if (interp_pending_exception != NULL || (int)(intptr_t)rel != 0) return;
        void *blocked = call_functional(b, "block", "()Z", a, 0);
        if (interp_pending_exception != NULL || (int)(intptr_t)blocked != 0) return;
    }
}

/* ---- Virtual threads: continuations ----
 * A virtual thread of the JDK (java.lang.VirtualThread) runs on a Continuation that a carrier thread (a thread of a ForkJoinPool)
 * mounts: Continuation.run -> enterSpecial runs the body on a stack of its own (a fiber on Windows, ucontext elsewhere), and a yield
 * (Continuation.doYield, called when the virtual thread parks or sleeps) goes back to the carrier. A parked continuation can be run
 * again by any carrier. As in the compiled runtime (jcl_lite.c) the collector scans a parked stack as a region, and a running fiber
 * is the stack of its thread. The state that the interpreter keeps per thread (the frame chain for stack traces, the depth counters,
 * the stack limit and the jump buffer of the invocation) goes with the continuation. Only with the Boehm collector. */
#if NABU_GC_CONTINUATIONS && (defined(_WIN32) || ((defined(__linux__) || defined(__APPLE__)) && (defined(__x86_64__) || defined(__aarch64__))))
#define IC_ON 1
#else
#define IC_ON 0
#endif

int nabu_interp_continuations(void) {
#if IC_ON
    const char *flag = getenv("NABU_CONTINUATIONS");
    return flag == NULL || flag[0] != '0';
#else
    return 0;
#endif
}

#if IC_ON
#include <pthread.h>
#include <sched.h>
#ifndef _WIN32
#include <ucontext.h>
#include <sys/mman.h>
#ifndef MAP_STACK
#define MAP_STACK 0
#endif
#ifndef MAP_NORESERVE
#define MAP_NORESERVE 0
#endif
#endif
#define IC_STACK ((size_t)8 << 20)

typedef struct ic_region { void *volatile sp; void *hi; struct ic_region *next_free; int owned; } ic_region;
typedef struct ic_state {
    struct nabu_interp_frame *frame; int native_depth, clinit_depth; uintptr_t stack_lo; int overflowing; int jmp_active; jmp_buf jb;
} ic_state;
typedef struct ic_cont {
#ifdef _WIN32
    LPVOID fiber;
    LPVOID back;
#else
    ucontext_t uc;
    ucontext_t *back;
    void *stack_map;
    size_t stack_map_size;
#endif
    ic_region *region;      /* the stack of this fiber while it is parked */
    void *obj;              /* the Continuation */
    void *failure;          /* a Throwable that ended the body */
    void *hi;               /* the base of the fiber stack */
    int state;              /* 0 new, 1 running, 2 suspended, 3 done, 5 yielding */
    int pins;
    int held_base;          /* the monitors that the carrier held when this continuation was run: more than that pins it */
    ic_state mine, outer;   /* the state of the fiber while it is parked, of the carrier while the fiber runs */
} ic_cont;

#ifdef _WIN32
#define IC_SWITCH_BEGIN() ((void)0)
#define IC_SWITCH_END() ((void)0)
#else
#define IC_SWITCH_BEGIN() nabu_gc_pause()
#define IC_SWITCH_END() nabu_gc_resume()
#endif

static ic_region *volatile *volatile ic_regions = NULL;
static volatile long ic_region_count = 0;
static long ic_region_cap = 0;
static ic_region *ic_region_free = NULL;
static pthread_mutex_t ic_region_lock = PTHREAD_MUTEX_INITIALIZER;
static volatile int ic_roots_hooked = 0;

static void ic_push_regions(void (*scan)(void *lo, void *hi)) {
    ic_region *volatile *table = ic_regions;
    const long n = ic_region_count;
    for (long i = 0; i < n; i++) {
        ic_region *r = table[i];
        void *sp = r->sp;
        if (sp != NULL && !r->owned && r->hi != NULL && sp < r->hi) scan(sp, r->hi);
    }
}
static ic_region *ic_region_new(void *hi) {
    pthread_mutex_lock(&ic_region_lock);
    if (!ic_roots_hooked) { nabu_gc_add_root_scanner(ic_push_regions); ic_roots_hooked = 1; }
    ic_region *r = ic_region_free;
    if (r != NULL) { ic_region_free = r->next_free; r->hi = hi; }
    else {
        r = (ic_region *)calloc(1, sizeof *r);
        r->hi = hi;
        if (ic_region_count == ic_region_cap) {   /* a bigger table is published whole; the old one stays for a collection that reads it */
            long cap = ic_region_cap == 0 ? 256 : ic_region_cap * 2;
            ic_region **bigger = (ic_region **)calloc((size_t)cap, sizeof(ic_region *));
            for (long i = 0; i < ic_region_count; i++) bigger[i] = ic_regions[i];
            ic_region_cap = cap;
            __atomic_store_n(&ic_regions, (ic_region *volatile *)bigger, __ATOMIC_RELEASE);
        }
        ic_regions[ic_region_count] = r;
        __atomic_add_fetch(&ic_region_count, 1, __ATOMIC_RELEASE);
    }
    pthread_mutex_unlock(&ic_region_lock);
    return r;
}
static void ic_region_release(ic_region *r) {
    r->sp = NULL; r->hi = NULL; r->owned = 0;
    pthread_mutex_lock(&ic_region_lock);
    r->next_free = ic_region_free; ic_region_free = r;
    pthread_mutex_unlock(&ic_region_lock);
}

#if defined(__x86_64__)
#define IC_CURRENT_SP() ({ void *sp_; __asm__ volatile("movq %%rsp, %0" : "=r"(sp_)); sp_; })
#else
#define IC_CURRENT_SP() ({ void *sp_; __asm__ volatile("mov %0, sp" : "=r"(sp_)); sp_; })
#endif
#ifdef _WIN32
static void *ic_stack_hi(void) { void *base; __asm__ volatile("movq %%gs:0x8, %0" : "=r"(base)); return base; }
#endif

NABU_TLS_VAR(void *, ic_gc_thread, NULL)
#define ic_gc_thread NABU_TLS(ic_gc_thread)
NABU_TLS_VAR(ic_region *, ic_carrier_region, NULL)
#define ic_carrier_region NABU_TLS(ic_carrier_region)
NABU_TLS_VAR(ic_cont *, ic_running, NULL)
#define ic_running NABU_TLS(ic_running)

static __attribute__((noinline)) void ic_save(ic_state *st) {
    st->frame = interp_cur_frame; st->native_depth = interp_native_depth; st->clinit_depth = interp_clinit_depth;
    st->stack_lo = interp_stack_lo; st->overflowing = interp_overflowing; st->jmp_active = interp_jmp_active;
    memcpy(st->jb, interp_jmp_buf, sizeof(jmp_buf));
}
static __attribute__((noinline)) void ic_load(const ic_state *st) {
    interp_cur_frame = st->frame; interp_native_depth = st->native_depth; interp_clinit_depth = st->clinit_depth;
    interp_stack_lo = st->stack_lo; interp_overflowing = st->overflowing; interp_jmp_active = st->jmp_active;
    memcpy(interp_jmp_buf, st->jb, sizeof(jmp_buf));
}

static void ic_main_body(ic_cont *k) {
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy("jdk/internal/vm/Continuation", "enter", "(Ljdk/internal/vm/Continuation;Z)V", 0);
    if (m != NULL) { void *a[2] = { k->obj, (void *)(intptr_t)0 }; nabu_interp_invoke(m, a, 2); }
    if (interp_pending_exception != NULL) { k->failure = interp_pending_exception; interp_pending_exception = NULL; }
}

#ifdef _WIN32
static void WINAPI ic_fiber_main(LPVOID param) {
    ic_cont *k = (ic_cont *)param;
    k->hi = ic_stack_hi();
#else
static void ic_fiber_main(unsigned int lo, unsigned int hi) {
    ic_cont *k = (ic_cont *)(((uintptr_t)hi << 32) | (uintptr_t)lo);
    k->hi = (char *)k->stack_map + k->stack_map_size;
#endif
    k->region->hi = k->hi;
    nabu_gc_set_stack_base(ic_gc_thread, k->hi);
    IC_SWITCH_END();
    ic_main_body(k);
    k->state = 3;
    k->region->sp = NULL;
    ic_load(&k->outer);
    IC_SWITCH_BEGIN();
#ifdef _WIN32
    SwitchToFiber(k->back);
#else
    setcontext(k->back);
#endif
}

static void ic_claim(ic_cont *k) {
    for (;;) {
        int expected = k->state == 0 ? 0 : 2;
        if (__atomic_compare_exchange_n(&k->state, &expected, 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) return;
        sched_yield();
    }
}

/* Runs the continuation until it yields or ends. Noinline: the registers are spilled into this frame, which is then parked as a region. */
static __attribute__((noinline)) void ic_switch_in(ic_cont *k) {
    __builtin_unwind_init();
    if (ic_gc_thread == NULL) ic_gc_thread = nabu_gc_thread_handle();
#ifdef _WIN32
    if (!IsThreadAFiber()) ConvertThreadToFiber(NULL);
#endif
    ic_cont *outer = ic_running;
    const void *prev_hi = nabu_gc_stack_base();
    ic_region *mine = outer != NULL ? outer->region : ic_carrier_region;
    if (mine == NULL) mine = ic_carrier_region = ic_region_new((void *)prev_hi);
    mine->hi = (void *)prev_hi;
    mine->sp = IC_CURRENT_SP();
#ifdef _WIN32
    k->back = GetCurrentFiber();
#else
    ucontext_t back_context;
    k->back = &back_context;
#endif
    k->held_base = jt_id()->held;
    k->region->sp = NULL;
    ic_save(&k->outer);
    ic_load(&k->mine);
    IC_SWITCH_BEGIN();
    if (k->hi != NULL) nabu_gc_set_stack_base(ic_gc_thread, k->hi);
    ic_running = k;
#ifdef _WIN32
    SwitchToFiber(k->fiber);
#else
    swapcontext(&back_context, &k->uc);
#endif
    /* back on the stack of this thread (yield or end) */
    if (__atomic_load_n(&k->state, __ATOMIC_ACQUIRE) == 5) __atomic_store_n(&k->state, 2, __ATOMIC_RELEASE);
    ic_running = outer;
    nabu_gc_set_stack_base(ic_gc_thread, (void *)prev_hi);
    IC_SWITCH_END();
    mine->sp = NULL;
}

/* Leaves the running continuation; returns when it is run again, possibly by another thread. */
static __attribute__((noinline)) void ic_switch_out(ic_cont *k) {
    __builtin_unwind_init();
    __atomic_store_n(&k->state, 5, __ATOMIC_RELEASE);
    k->region->sp = IC_CURRENT_SP();
    ic_save(&k->mine);
    ic_load(&k->outer);
    IC_SWITCH_BEGIN();
#ifdef _WIN32
    SwitchToFiber(k->back);
#else
    swapcontext(&k->uc, k->back);
#endif
    IC_SWITCH_END();
}

static void ic_cont_trace(void *obj, void (*mark)(void *candidate)) {
    ic_cont *k = (ic_cont *)obj;
    uintptr_t *w = (uintptr_t *)obj;
    for (uintptr_t *end = w + sizeof(ic_cont) / sizeof(uintptr_t); w < end; w++) mark((void *)*w);
    ic_region *r = k->region;
    if (r != NULL && r->sp != NULL && r->hi != NULL) {
        uintptr_t *hi = (uintptr_t *)r->hi;
        for (w = (uintptr_t *)(((uintptr_t)r->sp + 7) & ~(uintptr_t)7); w < hi; w++) mark((void *)*w);
    }
}

static long ic_stack_count = 0, ic_stack_limit = 0;
static int ic_stack_reserve(void) {
#ifdef _WIN32
    return 1;
#else
    if (ic_stack_limit == 0) {
        long maps = 65530;
#ifndef __APPLE__
        FILE *f = fopen("/proc/sys/vm/max_map_count", "r");
        if (f != NULL) { long v = 0; if (fscanf(f, "%ld", &v) == 1 && v > 0) maps = v; fclose(f); }
#endif
        const long room = maps - (maps / 16 > 2048 ? maps / 16 : 2048);
        ic_stack_limit = room > 2 ? room / 2 : 1;
    }
    if (__atomic_add_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST) > ic_stack_limit) {
        __atomic_sub_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST);
        for (int cycle = 0; cycle < 4; cycle++) {   /* abandoned parked stacks wait for a collection */
            nabu_gc_collect();
            if (__atomic_add_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST) <= ic_stack_limit) return 1;
            __atomic_sub_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST);
        }
        return 0;
    }
    return 1;
#endif
}

static void ic_dispose(ic_cont *k) {
    ic_region *r = k->region;
    if (r == NULL) return;
    __atomic_store_n(&r->sp, NULL, __ATOMIC_SEQ_CST);
    __atomic_store_n(&k->region, NULL, __ATOMIC_SEQ_CST);
#ifdef _WIN32
    DeleteFiber(k->fiber);
#else
    munmap(k->stack_map, k->stack_map_size);
    __atomic_sub_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST);
#endif
    ic_region_release(r);
}
static void ic_finalize(void *k, void *data) { (void)data; ic_dispose((ic_cont *)k); }

static void **ic_slot(void *c) {
    int fi = nabu_interp_field_index("jdk/internal/vm/Continuation", "tail");
    return fi >= 0 ? &((void **)((char *)c + sizeof(nabu_object)))[fi] : NULL;
}

/* Continuation.enterSpecial(Continuation c, boolean isContinue, boolean isVirtualThread) */
void nabu_interp_cont_enterSpecial(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame; (void)nargs;
    void *c = args[0];
    int isContinue = ((intptr_t)args[1] & 0xff) != 0;
    void **slot = ic_slot(c);
    if (slot == NULL) return;
    ic_cont *k;
    if (isContinue) {
        k = (ic_cont *)*slot;
    } else {
        k = (ic_cont *)nabu_gc_alloc_traced(sizeof(ic_cont), ic_cont_trace);
        memset(k, 0, sizeof *k);
        k->obj = c;
        k->region = ic_region_new(NULL);
        k->region->owned = 1;
#ifdef _WIN32
        k->fiber = CreateFiberEx(16 * 1024, IC_STACK, 0, ic_fiber_main, k);
        const int created = k->fiber != NULL;
        k->mine.stack_lo = 0;   /* taken from the fiber when it starts */
#else
        const size_t page = (size_t)sysconf(_SC_PAGESIZE);
        k->stack_map_size = IC_STACK;
        int created = ic_stack_reserve();
        if (created) {
            k->stack_map = mmap(NULL, k->stack_map_size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_STACK, -1, 0);
            created = k->stack_map != MAP_FAILED;
            if (created && mprotect(k->stack_map, page, PROT_NONE) != 0) { munmap(k->stack_map, k->stack_map_size); created = 0; }
            if (!created) __atomic_sub_fetch(&ic_stack_count, 1, __ATOMIC_SEQ_CST);
        }
        if (created) {
            k->hi = (char *)k->stack_map + k->stack_map_size;
            getcontext(&k->uc);
#ifdef __APPLE__
            k->uc.uc_stack.ss_sp = (char *)k->stack_map + k->stack_map_size - 2 * page;
            k->uc.uc_stack.ss_size = 2 * page;
#else
            k->uc.uc_stack.ss_sp = (char *)k->stack_map + page;
            k->uc.uc_stack.ss_size = k->stack_map_size - page;
#endif
            k->uc.uc_link = NULL;
            makecontext(&k->uc, (void (*)(void))ic_fiber_main, 2, (unsigned int)((uintptr_t)k & 0xffffffffu), (unsigned int)((uintptr_t)k >> 32));
            k->mine.stack_lo = (uintptr_t)k->stack_map + page;
        }
#endif
        if (!created) {
            ic_region_release(k->region); k->region = NULL;
            nabu_gc_free(k);
            nabu_interp_throw_msg("java/lang/OutOfMemoryError", "java/lang/VirtualMachineError", "Cannot create a stack for a continuation");
            return;
        }
        *slot = k;
        nabu_gc_set_finalizer(k, ic_finalize);
    }
    ic_claim(k);
    ic_switch_in(k);
    if (k->state == 3) {
        void *failure = k->failure;
        *slot = NULL;
        nabu_gc_set_finalizer(k, NULL);
        ic_dispose(k);
        nabu_gc_free(k);
        if (failure != NULL) nabu_interp_throw_object(failure);
    }
}

/* Continuation.doYield(): 0 when it went and came back, else why it cannot (2 critical section, 3 native frame, 4 monitor) */
void nabu_interp_cont_doYield(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    ic_cont *k = ic_running;
    frame->has_result = 1;
    if (k == NULL) { frame->result = (void *)(intptr_t)3; return; }
    if (k->pins > 0) { frame->result = (void *)(intptr_t)2; return; }
    if (jt_id()->held > k->held_base) { frame->result = (void *)(intptr_t)4; return; }
    ic_switch_out(k);
    frame->result = (void *)(intptr_t)0;
}
void nabu_interp_cont_pin(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; if (ic_running != NULL) ic_running->pins++; }
void nabu_interp_cont_unpin(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; if (ic_running != NULL && ic_running->pins > 0) ic_running->pins--; }
void nabu_interp_cont_isPinned0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    ic_cont *k = ic_running;
    frame->result = (void *)(intptr_t)(k == NULL ? 3 : k->pins > 0 ? 2 : jt_id()->held > k->held_base ? 4 : 0);
    frame->has_result = 1;
}
#else
void nabu_interp_cont_enterSpecial(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; }
void nabu_interp_cont_doYield(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)3; frame->has_result = 1; }
void nabu_interp_cont_pin(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; }
void nabu_interp_cont_unpin(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; }
void nabu_interp_cont_isPinned0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)3; frame->has_result = 1; }
#endif

/* Thread.setCurrentThread(Thread) of the carrier: the virtual thread that is mounted on it (or the carrier itself again) */
void nabu_interp_thread_setCurrentThread(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    jthread *t = jt_self();
    void *v = nargs > 1 ? args[1] : NULL;
    t->cur = v == t->obj ? NULL : v;
}
void nabu_interp_thread_scopedValueCache(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = jt_self()->svcache; frame->has_result = 1; }
void nabu_interp_thread_setScopedValueCache(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; jt_self()->svcache = nargs > 0 ? args[0] : NULL; }
void nabu_interp_thread_yield0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame; (void)args; (void)nargs;
    if (nabu_threads_active) { nabu_gil_release(); sched_yield(); nabu_gil_acquire(); }
}
/* the virtual thread that waits for a monitor that others hold (JDK 24+): nothing unblocks it here, the thread blocks for good */
void nabu_interp_vthread_takeToUnblock(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    jt_wait(jt_self(), JT_WAITING, NULL, NULL, -1, 0);
    frame->result = NULL; frame->has_result = 1;
}

void nabu_interp_thread_currentThread(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    jthread *t = jt_self();
    frame->result = t->cur != NULL ? t->cur : t->obj;   /* a virtual thread that is mounted on this carrier */
    frame->has_result = 1;
}
void nabu_interp_thread_currentCarrierThread(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = jt_self()->obj;
    frame->has_result = 1;
}
