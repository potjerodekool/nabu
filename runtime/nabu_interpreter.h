#ifndef NABU_INTERPRETER_H
#define NABU_INTERPRETER_H

#include <stdio.h>
#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Bootstrap method entry (for invokedynamic). */
typedef struct {
    char *bootstrap_name;   /* e.g. "makeConcatWithConstants" */
    int num_static_args;
    char **static_args;     /* resolved static args (strings) */
} nabu_bootstrap_method_t;

typedef struct {
    int count;
    nabu_bootstrap_method_t *methods;
} nabu_bootstrap_methods_t;
typedef struct {
    unsigned char tag;
    char *utf8;
    int name_index;
    int nat_name, nat_desc;
    int ref_class, ref_nat;
    int int_val;
    int64_t long_val;   /* for CP long (tag 5) and double bits (tag 6) */
    int str_index;
    /* A cache of the interpreter for an invoke through this entry (all zero at first). */
    int site_nparams;           /* the number of parameters + 1 (0: not known yet) */
    int site_field;             /* a field reference: the slot index + 1 once the class is known (0: not known yet) */
    signed char site_void;      /* 1 the method returns void, 2 it does not (0: not known yet) */
    signed char site_flags;     /* 1 the names are looked at, 2 the class is a JDK class, 4 it is a final type that is no object of the interpreter */
    void *site_target;          /* the method that the names give (natives made into a method once) */
    const void *site_rt;        /* the class of the receiver that site_rt_target was found for */
    void *site_rt_target;
    char *rname;                /* a class entry: the internal name once resolved through the loader of the class (see nabu_classfile.c) */
} nabu_cp_entry;

typedef struct {
    nabu_cp_entry *entries;
    int count;
    nabu_bootstrap_methods_t *bootstrap_methods;
    const char *owner;   /* the class whose constant pool this is (set where its methods are compiled to machine code) */
    int loader;          /* the class loader of the program that defined the class (see nabu_classfile.c), 0 for the classpath */
} nabu_cp;
typedef struct nabu_interp_method {
    char *class_name;   /* interne naam (pkg/Cls), eigendom */
    char *name;         /* methodenaam, eigendom */
    char *desc;         /* descriptor, eigendom */
    unsigned char *code;
    int code_len;
    int max_locals;
    int max_stack;
    int is_native;
    /* Access flags of the method in the class file (0x0008 = static). */
    int access;
    /* Constant pool of the owning class (for resolving ldc/getstatic at runtime). */
    nabu_cp *const_pool;
    /* Bootstrap methods for invokedynamic (class-level, shared). */
    nabu_bootstrap_methods_t *bootstrap_methods;
    /* The LineNumberTable: pc of the first instruction of a line and the line (for stack traces). */
    int line_n;
    /* @Hidden (jdk.internal.vm.annotation): left out of a stack trace, as the JVM does. */
    int hidden;
    unsigned short *line_pc;
    unsigned short *line_no;
    /* Exception table (for try/catch). */
    int exc_count;
    int *exc_start_pc;
    int *exc_end_pc;
    int *exc_handler_pc;
    int *exc_type_idx;   /* CP index of catch type; 0 = catch all */
    /* Name of the owning class (internal). */
    /* (class_name already present) */
    void *native_fn;
    /* JIT-compiled function pointer (Fase 4). NULL if not compiled. */
    void *compiled_fn;
    /* Whether JIT compilation has been attempted. */
    int jit_attempted;
    int jit_retries;
    /* Call counter for hot method detection. */
    int call_count;
    /* Whether the method is deoptimized (compiled_fn should not be used). */
    int deoptimized;
    /* 0 not known yet, 1 a JDK class (null stays lenient), 2 a class of the program (null is a NullPointerException). */
    int null_mode;
    int clinit_ok;      /* 1 once the class of the method is initialized (or is not initialized at all): no need to ask again */
    /* Per pc: which of the top stack entries are long or double at pop2/dup2 (found on first use). */
    unsigned char *wide_masks;
    /* Registratie in de globale tabel. */
    int id;
    struct nabu_interp_method *next;
    int nparams_p1;     /* the number of parameters + 1 (0: not known yet) */
    signed char void_ret;   /* 1 returns void, 2 not (0: not known yet) */
    int reentrant;      /* a native: 0 unknown, 1 calls back into Java and keeps nothing in C but its own stack (a thread may give up its turn inside), 2 not */
} nabu_interp_method_t;

/* Een frame tijdens uitvoering. */
typedef struct nabu_interp_frame {
    nabu_interp_method_t *method;
    int pc;
    int op_pc;   /* where the instruction that runs began (pc is past its operands): for the message of a NullPointerException */
    /* Operand stack (void* slots; ints worden als (void*)(intptr_t) opgeslagen). */
    void **stack;
    int stack_top;
    int stack_cap;
    /* Locals. */
    void **locals;
    int locals_cap;
    /* Argumenten (voor de entry-call; bij nested calls worden locals[0..] = args). */
    /* Caller-frame voor return. */
    struct nabu_interp_frame *caller;
    /* Resultaat van de laatste nested call (int of object). */
    void *result;
    int has_result;
    /* Frame of compiled code (jit_invoke): the innermost record of the calls of the method to itself (see jit_rec_t), &pc when there is none. */
    void *jit_rec;
} nabu_interp_frame_t;

/* Initialisatie van de interpreter (registries). */
void nabu_interp_init(void);

/* Registreert een methode in de globale tabel; geeft een id terug. */
int nabu_interp_register_method(nabu_interp_method_t *m);

/* Zoekt een methode op id. */
nabu_interp_method_t *nabu_interp_method_by_id(int id);

/* Zoekt een methode op (class, name, desc). Retourneert NULL als niet gevonden. */
nabu_interp_method_t *nabu_interp_find_method(const char *class_name,
                                              const char *name,
                                              const char *desc);

/* Roept een methode aan. Voor int-returning methoden is het resultaat
 * (void*)(intptr_t)intwaarde; voor void is NULL. */
void *nabu_interp_invoke(nabu_interp_method_t *m, void **args, int nargs);

/* Roept een methode aan op basis van (class, name, desc). */
void *nabu_interp_invoke_by_name(const char *class_name, const char *name,
                                 const char *desc, void **args, int nargs);

/* Laadt een .class bestand: registreert alle methoden in de interpreter.
 * Retourneert 0 bij succes. */
int nabu_classfile_load(const char *path);
int nabu_classfile_load_class(const char *internal_name);
/* String.hashCode of a String of the interpreter (a UTF-8 C string): over its UTF-16 units */
int nabu_classfile_string_hash(const char *s);

/* Interface registry (defined in nabu_classfile.c). */
void nabu_register_interfaces(const char *class_name, char **ifaces, int count);
const char *nabu_class_super_name(const char *class_name);
const char *nabu_interp_uncaught_exception(void);
/* Waits for the non-daemon threads that still run (call it before main returns). */
void nabu_interp_await_threads(void);
int nabu_interp_handle_uncaught(void);
void nabu_interp_run_shutdown_hooks(void);
void nabu_interp_set_system_stream(int err, void *stream);
int nabu_interp_live_threads(void);
const char *primitive_of_wrapper(const char *cls);
const char *nabu_interp_main_class(void);
const char *nabu_interp_closure_class(void *p);   /* the synthetic class of a lambda, NULL for anything else */   /* the class main() started with, or NULL */
const char *nabu_interp_uncaught_message(void);   /* getMessage() of it, or NULL */
void nabu_interp_set_static(const char *cls, const char *name, void *value);
/* Threads of the interpreter: natives of java.lang.Thread (nabu_interpreter.c). */
void nabu_interp_thread_start(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_join(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_sleep(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_isAlive(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_currentThread(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_currentCarrierThread(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_setCurrentThread(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_scopedValueCache(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_setScopedValueCache(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_yield0(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_sleepNanos(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_vthread_takeToUnblock(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_cont_enterSpecial(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_cont_doYield(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_cont_pin(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_cont_unpin(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_cont_isPinned0(nabu_interp_frame_t *frame, void **args, int nargs);
int nabu_interp_continuations(void);   /* 1 when virtual threads run on continuations (Boehm collector) */
void nabu_interp_thread_getState(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_interrupt(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_isInterrupted(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_interrupted(nabu_interp_frame_t *frame, void **args, int nargs);
extern const char *interp_lookup_caller;
void nabu_interp_managed_block(nabu_interp_frame_t *frame, void **args, int nargs);
void *nabu_interp_static_address(const char *cls, const char *name);
void *nabu_interp_get_static(const char *cls, const char *name);
int nabu_interp_monitor_enter(void *obj);
void nabu_interp_monitor_exit(void *obj);
void nabu_interp_object_notifyAll(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_holdsLock(nabu_interp_frame_t *frame, void **args, int nargs);
int nabu_interp_call_equals(void *a, void *b);
/* Array classes: the type id in the element size word (see nabu_interpreter.c). */
void nabu_interp_tag_array(void *arr, const char *desc);
int nabu_interp_take_exception(char *cls, int ccap, char *msg, int mcap);
const char *nabu_interp_array_desc(const void *p);
int nabu_interp_class_is_a(const char *cls, const char *target);
int interp_instanceof(void *obj, const char *cname);   /* the instanceof of the interpreter */
void *nabu_interp_mh_closure(void *mh);
void *nabu_interp_call_functional(void *obj, const char *name, const char *desc, void **args, int n);
void *nabu_interp_mh_make(int kind, const char *cls, void *inner, void *inner2, int pos, int aux, int flag, void **vals, int nvals, void *mtype,
                          const char *sdesc, const char *tdesc);
void nabu_mt_descriptor(void *mt, char *buf, size_t cap);
/* What a direct handle (a method, a constructor or a field) refers to, for revealDirect: kind 0 static, 1 virtual, 2 constructor, 3 getter,
 * 4 setter, 5 static getter, 6 static setter; 0 when the handle is not direct. */
int nabu_interp_mh_direct(void *h, int *kind, const char **cls, const char **name, const char **desc);
void *nabu_interp_mh_new(int kind, const char *cls, const char *name, const char *desc, void *mtype);
void *nabu_interp_mh_derive(int kind, void *inner, void *inner2, int pos, void **vals, int nvals, void *mtype);
void nabu_interp_mh_set_third(void *h, void *third);
void nabu_interp_mh_set_start(void *h, void *start);
void *nabu_interp_mh_type(void *h);
void *nabu_interp_mt_derive(void *mt, const char *name, const char *desc, void **extra, int nextra);
void nabu_interp_mh_invokeWithArguments(nabu_interp_frame_t *frame, void **args, int nargs);
void *nabu_interp_varhandle_new(int kind, const char *cls, const char *name);
void nabu_interp_unsafe_park(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_unsafe_unpark(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_next_id(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_thread_gen_name(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_object_wait(nabu_interp_frame_t *frame, void **args, int nargs);
void nabu_interp_object_notify(nabu_interp_frame_t *frame, void **args, int nargs);
char *nabu_interp_double_to_string(double v);
char *nabu_interp_float_to_string(float v);
char *nabu_interp_object_to_string(void *obj);
void *nabu_interp_new_object(const char *class_name);
void nabu_interp_ensure_clinit(const char *class_name);
void nabu_interp_set_system_in(void *stream);   /* System.setIn */
/* The re-entrant lock of the tables of the interpreter and the class loader (only taken without the lock between the threads). */
void nabu_world_lock(void);
void nabu_world_unlock(void);
/* Whole-function wrappers: `WORLD_FN(ret, name, (params), (args))` before a definition `ret name(params) {...}` makes `name` take the lock
 * around `name_nl`, which is the definition. */
#define WORLD_FN(T, name, params, args) \
    static T name##_nl params; \
    T name params { nabu_world_lock(); T r_ = name##_nl args; nabu_world_unlock(); return r_; } \
    static T name##_nl params
#define WORLD_FN_STATIC(T, name, params, args) \
    static T name##_nl params; \
    static T name params { nabu_world_lock(); T r_ = name##_nl args; nabu_world_unlock(); return r_; } \
    static T name##_nl params
#define WORLD_FN_VOID_STATIC(name, params, args) \
    static void name##_nl params; \
    static void name params { nabu_world_lock(); name##_nl args; nabu_world_unlock(); } \
    static void name##_nl params
#define WORLD_FN_VOID(name, params, args) \
    static void name##_nl params; \
    void name params { nabu_world_lock(); name##_nl args; nabu_world_unlock(); } \
    static void name##_nl params

int nabu_interp_hash_code(void *value);
void *nabu_interp_box_double(double v);
void *nabu_interp_box_float(float v);
void *nabu_interp_box_long(int64_t v);
void *nabu_interp_box_int(int32_t v);
int nabu_interp_heap_int(void *p, int32_t *v);   /* the value of an Integer that is an object; 0 when p is none */
void *nabu_reflect_method_object(const char *cls, const char *name, const char *desc);   /* the Method object of a method (a Proxy hands it to its handler) */
int nabu_interp_heap_box(void *v, char *kind, int64_t *bits);
char *nabu_interp_number_text(void *v);
char *nabu_interp_sb_text(void *obj);
nabu_interp_method_t *nabu_interp_resolve_in_hierarchy(const char *cls, const char *name, const char *desc, int depth);
int nabu_get_interface_count(const char *class_name);
char **nabu_get_interfaces(const char *class_name);

/* Itable insert (defined in nabu_interpreter.c). */
void itable_insert(const char *recv_type, const char *iface, const char *mname, const char *mdesc,
                   nabu_interp_method_t *method, void *native_fn, int is_native);

/* Method info registration (defined in nabu_classfile.c). */
void nabu_register_method_info(void *obj, const char *cls, const char *name, const char *desc);

/* Field tracking for interpreted objects. */
int nabu_interp_field_index(const char *class_name, const char *field_name);
/** Whether the class itself declares a static field of the name (a subclass may hide the static field of its superclass: CharJdbcType.INSTANCE). */
int nabu_interp_declares_static(const char *class_name, const char *field_name);
int nabu_interp_field_count(const char *class_name);
int nabu_interp_method_count(void);
void nabu_interp_register_field(const char *class_name, const char *field_name, int index);
/* Same, with the field descriptor and access flags (for reflection). */
/* A value below this can be a heap pointer, one at or above it cannot: user addresses have at most 48 bits. Linux on aarch64
 * maps memory just below 2^48, so a limit of 2^47 took every String of such a process for a boxed number. */
#define NABU_PTR_LIMIT 0x1000000000000ull
/* A boxed Integer, Long, Short, Byte, Float or Double is its raw value in the interpreter. A boxed Boolean or Character
 * carries a tag in the upper 16 bits (not a canonical address, so never a pointer), which lets println(Object) and string
 * concatenation print "true" or 'x' instead of 1 or 120. */
#define NABU_BOX_BOOL 0x5A5A000000000000ULL
#define NABU_BOX_CHAR 0x5A5B000000000000ULL
/* A boxed number whose value is 0 (Integer 0, Long 0L, Double 0.0 ...): its raw value would be the null pointer. The low bits
 * say which: 0 integral, 1 double, 2 float. */
#define NABU_BOX_ZERO 0x5A5C000000000000ULL
/* A boxed Byte or Short: the value (two's complement, 32 bits) under a tag, so that %x and getClass() know the width. */
#define NABU_BOX_BYTE 0x5A5D000000000000ULL
#define NABU_BOX_SHORT 0x5A5E000000000000ULL
static inline void *nabu_box_byte(int v) { return (void *)(uintptr_t)(NABU_BOX_BYTE | (unsigned)(int8_t)v); }
/* A Short outside -128..127 and a Character above 127 are not cached by the JVM: each boxing gives another one, so that == is false.
 * Such a box has a number of its own in the bits 32..47; the value stays where it is. */
uint64_t nabu_interp_box_serial(void);
static inline void *nabu_box_short(int v) {
    int16_t s = (int16_t)v;
    return (void *)(uintptr_t)(NABU_BOX_SHORT | (unsigned)s | (s >= -128 && s <= 127 ? 0 : nabu_interp_box_serial()));
}
static inline void *nabu_box_zero(int kind) { return (void *)(uintptr_t)(NABU_BOX_ZERO | (unsigned)kind); }
static inline void *nabu_box_bool(int v) { return (void *)(uintptr_t)(NABU_BOX_BOOL | (v ? 1u : 0u)); }
static inline void *nabu_box_char(int v) {
    unsigned c = (unsigned)(v & 0xffff);
    return (void *)(uintptr_t)(NABU_BOX_CHAR | c | (c <= 127 ? 0 : nabu_interp_box_serial()));
}
static inline int nabu_box_kind(void *p) {   /* 1 Boolean, 2 Character, 3 zero, 4 Byte, 5 Short, 0 not a tagged box */
    uintptr_t t = (uintptr_t)p >> 48;
    return t == 0x5A5A ? 1 : t == 0x5A5B ? 2 : t == 0x5A5C ? 3 : t == 0x5A5D ? 4 : t == 0x5A5E ? 5 : 0;
}
/* Whether two tagged boxes are of the same class and value (equals, whatever their identity). */
static inline int nabu_box_same(void *a, void *b) {
    return nabu_box_kind(a) != 0 && nabu_box_kind(a) == nabu_box_kind(b) && (uint32_t)(uintptr_t)a == (uint32_t)(uintptr_t)b;
}
/* The raw value of a possibly boxed primitive. */
static inline void *nabu_unbox(void *p) { int k = nabu_box_kind(p); int32_t v; if (k == 0 && nabu_interp_heap_int(p, &v)) return (void *)(intptr_t)v; return k == 3 ? NULL : k >= 4 ? (void *)(intptr_t)(int)(uint32_t)((uintptr_t)p & 0xffffffffu) : k ? (void *)(uintptr_t)((uintptr_t)p & 0xffffffffu) : p; }
/* A char (one UTF-16 unit) as UTF-8 text; buf holds at least 4 bytes. */
static inline const char *nabu_char_text(unsigned c, char *buf) {
    c &= 0xffff;
    if (c < 0x80) { buf[0] = (char)c; buf[1] = 0; }
    else if (c < 0x800) { buf[0] = (char)(0xC0 | (c >> 6)); buf[1] = (char)(0x80 | (c & 0x3F)); buf[2] = 0; }
    else { buf[0] = (char)(0xE0 | (c >> 12)); buf[1] = (char)(0x80 | ((c >> 6) & 0x3F)); buf[2] = (char)(0x80 | (c & 0x3F)); buf[3] = 0; }
    return buf;
}
/* The text of a tagged box ("true", "x"), or NULL when p is not one; buf holds at least 8 bytes. */
static inline const char *nabu_box_text(void *p, char *buf) {
    int k = nabu_box_kind(p);
    if (k == 1) return ((uintptr_t)p & 1) ? "true" : "false";
    if (k == 2) return nabu_char_text((unsigned)((uintptr_t)p & 0xffff), buf);
    if (k == 3) return ((uintptr_t)p & 3) ? "0.0" : "0";
    if (k >= 4) { snprintf(buf, 8, "%d", (int)(uint32_t)((uintptr_t)p & 0xffffffffu)); return buf; }
    return NULL;
}

/* The Class object for a class or primitive name (implemented by the class file loader). */
void *nabu_class_object_for_name(const char *name);
void nabu_interp_throw_object(void *exc);
void nabu_interp_wrap_invocation_target(void);
int nabu_class_is_interface(const char *cls);
void nabu_interp_run_runnable(void *runnable);
/* Stack traces: the frames of the running thread are recorded when a Throwable is made (nabu_interp_trace_capture), asked with ..._get. */
void nabu_interp_trace_capture(void *exc);
int nabu_interp_stack_at(int idx, const char **cls, const char **method, const char **desc, const char **file, int *line);
int nabu_interp_trace_get(void *exc, int idx, const char **cls, const char **method, const char **file, int *line);   /* 0 when idx is past the end */
const char *nabu_interp_source_file(const char *class_name);
void nabu_interp_pending_set_field(const char *cls, const char *field, void *value);
/* Throw an exception of the given class (and its superclass) when the current native returns. */
void nabu_interp_throw(const char *class_name, const char *super_class_name);
/* Whether the frame of a native was called (through the argument checking helpers of java.util) by code of the program. */
int nabu_interp_null_from_program(nabu_interp_frame_t *frame);
/* The same with a message (the Throwable field detailMessage). */
/* The one String of this content (a literal, String.intern): == works on literals like in Java. Never freed. */
const char *nabu_interp_intern(const char *s);
void nabu_interp_throw_msg(const char *class_name, const char *super_class_name, const char *message);
void nabu_interp_register_field_ex(const char *class_name, const char *field_name, int index, const char *desc, int access);

/* Constant pool helpers (implemented in nabu_classfile.c). */
char *nabu_cp_utf8(nabu_cp *cp, int idx);
char *nabu_cp_class_name(nabu_cp *cp, int idx);

int nabu_native_is_reentrant(const char *cls, const char *name);
void *nabu_find_native(const char *cls, const char *name, const char *desc);

/* Proxy helpers (defined in nabu_classfile.c). */
int nabu_is_proxy(void *p);
int nabu_proxy_instanceof(void *p, const char *cname);
void *nabu_proxy_handler(void *p);

int nabu_interp_methods_for_class(const char *class_name,
                                 nabu_interp_method_t **out, int max);

/* Deoptimize a JIT-compiled method (Fase 4). */
void nabu_interp_deoptimize(nabu_interp_method_t *m);

/* Deoptimize all JIT-compiled methods (Fase 4). */
void nabu_interp_deoptimize_all(void);

/* Try to JIT-compile a method via Cranelift (passes const_pool + method ptr). */
void *nabu_jit_try_compile(nabu_interp_method_t *m);

/* JIT invoke helper: resolve and invoke a method from JIT-compiled code. */
int nabu_jit_invoke_helper(void *method_ptr, int cp_index, int a0, int a1, int a2, int a3, int nargs);

#ifdef __cplusplus
}
#endif

#endif /* NABU_INTERPRETER_H */