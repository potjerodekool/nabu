#ifdef _WIN32
#include <malloc.h>
#else
#include <alloca.h>
#endif
#include "nabu_locale.h"
#include "nabu_unicode.h"
#include "nabu_inflater.h"
#include "nabu_deflater.h"
#include "nabu_interpreter.h"
#include "nabu_runtime.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include <math.h>
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <direct.h>
#ifndef strtok_r
#define strtok_r(s, d, p) strtok_s((s), (d), (p))
#endif
#else
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#endif
#include <math.h>
#include "nabu_interp_mem.h"

/* ---- Constant pool entry (defined in nabu_interpreter.h) ---- */

/* Developer fixtures (jdkclasses, jtest, services.txt): $NABU_DEV_DIR, default /tmp/opencode. */
static const char *nabu_dev_dir(void) {
    const char *d = getenv("NABU_DEV_DIR");
    return (d && *d) ? d : "/tmp/opencode";
}

/* Path below the developer directory, in a static buffer (single-threaded interpreter paths). */
static const char *nabu_dev_path(const char *rel) {
    static char buf[1024];
    snprintf(buf, sizeof(buf), "%s/%s", nabu_dev_dir(), rel);
    return buf;
}

static unsigned int rd_u2(const unsigned char *p) { return (p[0] << 8) | p[1]; }
static unsigned int rd_u4(const unsigned char *p) { return (p[0]<<24)|(p[1]<<16)|(p[2]<<8)|p[3]; }

char *nabu_cp_utf8(nabu_cp *cp, int idx) {
    if (idx <= 0 || idx >= cp->count) return NULL;
    if (cp->entries[idx].tag != 1) return NULL;
    return cp->entries[idx].utf8;
}

static const char *loader_resolve(int loader, const char *raw);
static int pending_define_k = 0;   /* the loader that defines the class that nabu_classfile_load_bytes reads now */
static void loader_define_register(int k, const char *raw);
static void *system_loader_handle(void);
static int loader_id(void *obj);
static void *loader_object_of_class(const char *internal);
static char *display_class_name(const char *internal);
static void loader_define_class_native(nabu_interp_frame_t *frame, void **args, int nargs);
static void loader_load_class(nabu_interp_frame_t *frame, void **args, int nargs);
static int loader_for_name(nabu_interp_frame_t *frame, void **args, int nargs);
/* The name of a class entry. A class that a ClassLoader object of the program defined has its names resolved through that loader: the
 * class it asks for may be one that this loader (or its parent) knows under another internal name (see "Class loaders of the program"). */
char *nabu_cp_class_name(nabu_cp *cp, int idx) {
    if (idx <= 0 || idx >= cp->count) return NULL;
    if (cp->entries[idx].tag != 7) return NULL;
    if (cp->entries[idx].rname != NULL) return cp->entries[idx].rname;
    char *raw = nabu_cp_utf8(cp, cp->entries[idx].name_index);
    if (cp->loader == 0 || raw == NULL) return raw;
    char *r = (char *)loader_resolve(cp->loader, raw);
    cp->entries[idx].rname = r;
    return r;
}

static void cp_free(nabu_cp *cp) {
    if (cp == NULL) return;
    for (int i = 0; i < cp->count; i++) {
        free(cp->entries[i].utf8);
    }
    free(cp->entries);
    free(cp);
}

/* ---- Native method support ---- */

/* Native function signature: void fn(frame, args[], nargs). Sets frame->result/has_result. */
typedef void (*nabu_native_fn)(nabu_interp_frame_t *frame, void **args, int nargs);

typedef struct {
    char *class_name;
    char *name;
    char *desc;
    nabu_native_fn fn;
} nabu_native_entry;

static nabu_native_entry *natives = NULL;
static int native_count = 0;
static int native_cap = 0;

static void register_native(const char *cls, const char *name, const char *desc, nabu_native_fn fn) {
    if (native_count >= native_cap) {
        int nc = native_cap == 0 ? 16 : native_cap * 2;
        nabu_native_entry *a = (nabu_native_entry *)realloc(natives, sizeof(nabu_native_entry) * nc);
        if (a == NULL) return;
        natives = a;
        native_cap = nc;
    }
    natives[native_count].class_name = strdup(cls);
    natives[native_count].name = strdup(name);
    natives[native_count].desc = strdup(desc);
    natives[native_count].fn = fn;
    native_count++;
}

/* natives that call Java and keep no state in C outside their own stack: another thread may run while they wait for the call */
int nabu_native_is_reentrant(const char *cls, const char *name) {
    if (cls == NULL || name == NULL) return 0;
    return (strcmp(cls, "java/lang/reflect/Method") == 0 && strcmp(name, "invoke") == 0)
        || (strcmp(cls, "java/lang/reflect/Constructor") == 0 && strcmp(name, "newInstance") == 0)
        || (strcmp(cls, "NabuReflect") == 0 && strcmp(name, "newInstance") == 0);
}

/* The natives by class, name and descriptor in a hash (rebuilt when natives were added); the first registered wins, as in a scan. */
static int *native_idx = NULL;
static size_t native_idx_cap = 0;
static int native_idx_count = -1;
static size_t native_key_hash(const char *c, const char *n, const char *d) {
    size_t h = 1469598103934665603ull;
    for (; *c; c++) h = (h ^ (unsigned char)*c) * 1099511628211ull;
    h = (h ^ '.') * 1099511628211ull;
    for (; *n; n++) h = (h ^ (unsigned char)*n) * 1099511628211ull;
    h = (h ^ '(') * 1099511628211ull;
    for (; *d; d++) h = (h ^ (unsigned char)*d) * 1099511628211ull;
    return h;
}
static void native_idx_rebuild(void) {
    size_t cap = 2048; while (cap < (size_t)native_count * 2 + 16) cap *= 2;
    free(native_idx); native_idx = (int *)malloc(cap * sizeof(int)); native_idx_cap = cap;
    for (size_t i = 0; i < cap; i++) native_idx[i] = -1;
    for (int i = 0; i < native_count; i++) {
        size_t k = native_key_hash(natives[i].class_name, natives[i].name, natives[i].desc) & (cap - 1);
        int dup = 0;
        while (native_idx[k] >= 0) {
            int j = native_idx[k];
            if (strcmp(natives[j].class_name, natives[i].class_name) == 0 && strcmp(natives[j].name, natives[i].name) == 0 && strcmp(natives[j].desc, natives[i].desc) == 0) { dup = 1; break; }
            k = (k + 1) & (cap - 1);
        }
        if (!dup) native_idx[k] = i;
    }
    native_idx_count = native_count;
}
void *nabu_find_native(const char *cls, const char *name, const char *desc) {
    if (native_idx_count != native_count) native_idx_rebuild();
    size_t k = native_key_hash(cls, name, desc) & (native_idx_cap - 1);
    while (native_idx[k] >= 0) {
        int i = native_idx[k];
        if (strcmp(natives[i].class_name, cls) == 0 && strcmp(natives[i].name, name) == 0 && strcmp(natives[i].desc, desc) == 0) return natives[i].fn;
        k = (k + 1) & (native_idx_cap - 1);
    }
    return NULL;
}

/* Field registry. */
typedef struct {
    char *class_name;
    char *name;
    int index;
    char *desc;
    int access;
} nabu_interp_field_t;

static nabu_interp_field_t *fields = NULL;
static int field_count_g = 0;
static int field_cap = 0;

typedef struct { const char *key; int own; int snap; } own_fc_t;
static own_fc_t *own_fc = NULL; static size_t own_fc_cap = 0, own_fc_n = 0;
static size_t own_fc_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h ^ (h >> 31); }
static void own_fc_invalidate(const char *cls);
WORLD_FN_VOID(nabu_interp_register_field_ex, (const char *cls, const char *name, int index, const char *desc, int access), (cls, name, index, desc, access)) {
    own_fc_invalidate(cls);
    if (field_count_g >= field_cap) {
        int nc = field_cap == 0 ? 16 : field_cap * 2;
        nabu_interp_field_t *a = (nabu_interp_field_t *)realloc(fields, sizeof(nabu_interp_field_t) * nc);
        if (a == NULL) return;
        fields = a;
        field_cap = nc;
    }
    fields[field_count_g].class_name = strdup(cls);
    fields[field_count_g].name = strdup(name);
    fields[field_count_g].index = index;
    fields[field_count_g].desc = desc ? strdup(desc) : NULL;
    fields[field_count_g].access = access;
    field_count_g++;
}

void nabu_interp_register_field(const char *cls, const char *name, int index) {
    nabu_interp_register_field_ex(cls, name, index, NULL, 1);
}

/* A field of the class or, when it is not declared there, of a superclass (a subclass names the field through its own type). */
static int *field_idx = NULL;   /* the fields by class and name, the first registered wins (rebuilt when fields were added) */
static size_t field_idx_cap = 0;
static int field_idx_count = -1;
static size_t field_key_hash(const char *c, const char *n) {
    size_t h = 1469598103934665603ull;
    for (; *c; c++) h = (h ^ (unsigned char)*c) * 1099511628211ull;
    h = (h ^ '.') * 1099511628211ull;
    for (; *n; n++) h = (h ^ (unsigned char)*n) * 1099511628211ull;
    return h;
}
static void field_idx_rebuild(void) {
    size_t cap = 4096; while (cap < (size_t)field_count_g * 2 + 16) cap *= 2;
    free(field_idx); field_idx = (int *)malloc(cap * sizeof(int)); field_idx_cap = cap;
    for (size_t i = 0; i < cap; i++) field_idx[i] = -1;
    for (int i = 0; i < field_count_g; i++) {
        size_t k = field_key_hash(fields[i].class_name, fields[i].name) & (cap - 1);
        int dup = 0;
        while (field_idx[k] >= 0) {
            int j = field_idx[k];
            if (strcmp(fields[j].class_name, fields[i].class_name) == 0 && strcmp(fields[j].name, fields[i].name) == 0) { dup = 1; break; }
            k = (k + 1) & (cap - 1);
        }
        if (!dup) field_idx[k] = i;
    }
    field_idx_count = field_count_g;
}
WORLD_FN(int, nabu_interp_field_index, (const char *class_name, const char *field_name), (class_name, field_name)) {
    if (field_idx_count != field_count_g) field_idx_rebuild();
    for (int depth = 0; class_name != NULL && depth < 64; depth++) {
        size_t k = field_key_hash(class_name, field_name) & (field_idx_cap - 1);
        while (field_idx[k] >= 0) {
            int i = field_idx[k];
            if (strcmp(fields[i].class_name, class_name) == 0 && strcmp(fields[i].name, field_name) == 0) return fields[i].index;
            k = (k + 1) & (field_idx_cap - 1);
        }
        class_name = nabu_class_super_name(class_name);
    }
    return -1;
}

/* The fields that the class declares itself. */
static int own_field_count_scan(const char *class_name);
static void own_fc_invalidate(const char *cls) {
    if (own_fc_cap == 0) return;
    for (size_t j = own_fc_hash(cls) & (own_fc_cap - 1); own_fc[j].key != NULL; j = (j + 1) & (own_fc_cap - 1))
        if (strcmp(own_fc[j].key, cls) == 0) { own_fc[j].snap = -1; return; }
}
/* cached for as long as no field was registered (every object that is created asked for it, with a scan over all fields of all classes) */
static int own_field_count(const char *class_name) {
    if (own_fc_cap != 0) {
        for (size_t j = own_fc_hash(class_name) & (own_fc_cap - 1); own_fc[j].key != NULL; j = (j + 1) & (own_fc_cap - 1))
            if (strcmp(own_fc[j].key, class_name) == 0) {
                if (own_fc[j].snap >= 0) return own_fc[j].own;
                own_fc[j].own = own_field_count_scan(class_name); own_fc[j].snap = 1; return own_fc[j].own;
            }
    }
    int v = own_field_count_scan(class_name);
    if ((own_fc_n + 1) * 2 > own_fc_cap) {
        size_t nc = own_fc_cap ? own_fc_cap * 2 : 4096; own_fc_t *nt = (own_fc_t *)calloc(nc, sizeof *nt);
        for (size_t i = 0; i < own_fc_cap; i++) if (own_fc[i].key != NULL) { size_t j = own_fc_hash(own_fc[i].key) & (nc - 1); while (nt[j].key != NULL) j = (j + 1) & (nc - 1); nt[j] = own_fc[i]; }
        free(own_fc); own_fc = nt; own_fc_cap = nc;
    }
    size_t j = own_fc_hash(class_name) & (own_fc_cap - 1); while (own_fc[j].key != NULL) j = (j + 1) & (own_fc_cap - 1);
    own_fc[j].key = strdup(class_name); own_fc[j].own = v; own_fc[j].snap = 1; own_fc_n++;
    return v;
}
static int own_field_count_scan(const char *class_name) {
    int maxidx = -1;
    for (int i = 0; i < field_count_g; i++) {
        if (strcmp(fields[i].class_name, class_name) == 0) {
            if (fields[i].index > maxidx) maxidx = fields[i].index;
        }
    }
    return maxidx + 1;
}

/* The slots of an object of the class: its own fields come after those of its superclasses. */
static int field_count_plain(const char *class_name) {
    for (int depth = 0; class_name != NULL && depth < 64; depth++) {
        int own = own_field_count(class_name);
        if (own > 0) return own;
        class_name = nabu_class_super_name(class_name);
    }
    return 0;
}
WORLD_FN(int, nabu_interp_field_count, (const char *class_name), (class_name)) {
    int n = field_count_plain(class_name);
    /* A StringBuilder or StringBuffer has one more slot than its fields: the buffer of the natives (see sb_slot). It is in the object,
     * so it goes with it when the collector frees the builder. */
    if (class_name != NULL && class_name[10] == 'S' && (strcmp(class_name, "java/lang/StringBuilder") == 0 || strcmp(class_name, "java/lang/StringBuffer") == 0)) return n + 2;
    return n;
}

static void native_println_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    int v = (int)(intptr_t)(args != NULL ? args[idx] : NULL);
    printf("%d\n", v);
    frame->has_result = 0;
}

/* A String of the interpreter written as the bytes of a JVM: the char 0 (C0 80 here) is a zero byte and a lone surrogate (three bytes
 * ED A0..BF xx) is '?'. Returns the number of bytes; out has room for strlen(s) (the text only gets shorter). */
static size_t str_to_utf8(const char *s, unsigned char *out) {
    const unsigned char *p = (const unsigned char *)s; size_t w = 0;
    while (*p) {
        if (p[0] == 0xC0 && p[1] == 0x80) { out[w++] = 0; p += 2; }
        else if (p[0] == 0xED && p[1] >= 0xA0 && p[1] <= 0xBF && (p[2] & 0xC0) == 0x80) { out[w++] = '?'; p += 3; }
        else out[w++] = *p++;
    }
    return w;
}
static void out_text(FILE *f, const char *s) {
    const unsigned char *p = (const unsigned char *)s;
    while (*p && *p != 0xC0 && *p != 0xED) p++;
    if (!*p) { fputs(s, f); return; }
    unsigned char *t = (unsigned char *)malloc(strlen(s) + 1);
    size_t n = str_to_utf8(s, t);
    fwrite(t, 1, n, f);
    free(t);
}
static void native_println_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    const char *s = (const char *)(args != NULL ? args[idx] : NULL);
    out_text(stdout, s == NULL ? "null" : s);
    fputc('\n', stdout);
    frame->has_result = 0;
}

static void native_println_obj(nabu_interp_frame_t *frame, void **args, int nargs) {
    int idx = (nargs > 1) ? 1 : 0;
    void *v = args != NULL ? args[idx] : NULL;
    char *text = nabu_interp_object_to_string(v);
    out_text(stdout, text);
    fputc('\n', stdout);
    free(text);
    frame->has_result = 0;
}

static void native_print_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    int v = (int)(intptr_t)(args != NULL ? args[idx] : NULL);
    printf("%d", v);
    frame->has_result = 0;
}

/* System.out as an OutputStream (new PrintWriter(System.out), a StreamEncoder writing to it): write(byte[],int,int), write(int), flush(). */
static void native_stdout_write_bytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *arr = nargs > 1 ? args[1] : NULL; int off = nargs > 2 ? (int)(intptr_t)args[2] : 0, n = nargs > 3 ? (int)(intptr_t)args[3] : 0;
    if (arr != NULL && off >= 0 && n >= 0 && off + n <= *(int *)arr) fwrite((char *)arr + 8 + off, 1, (size_t)n, stdout);
    frame->has_result = 0;
}
static void native_stdout_write_byte(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs > 1) fputc((int)(intptr_t)args[1] & 0xff, stdout);
    frame->has_result = 0;
}
static void native_stdout_charset(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    nabu_classfile_load_class("java/nio/charset/Charset");
    frame->result = nabu_interp_invoke_by_name("java/nio/charset/Charset", "defaultCharset", "()Ljava/nio/charset/Charset;", NULL, 0);
    frame->has_result = 1;
}
static void native_stdout_flush(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; fflush(stdout); frame->has_result = 0; }

static void native_print_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    const char *s = (const char *)(args != NULL ? args[idx] : NULL);
    out_text(stdout, s == NULL ? "null" : s);
    frame->has_result = 0;
}

static void native_println_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    int v = (int)(intptr_t)(args != NULL ? args[idx] : NULL);
    printf("%c\n", (char)v);
    frame->has_result = 0;
}

static void native_println_long(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    int64_t v = (int64_t)(intptr_t)(args != NULL ? args[idx] : NULL);
    printf("%lld\n", v);
    frame->has_result = 0;
}

static void native_println_float(nabu_interp_frame_t *frame, void **args, int nargs) {
    int idx = (nargs > 1) ? 1 : 0;
    int bits = (int)(intptr_t)(args != NULL ? args[idx] : NULL);
    float v; memcpy(&v, &bits, sizeof(v));
    char *text = nabu_interp_float_to_string(v);
    printf("%s\n", text);
    free(text);
    frame->has_result = 0;
}

static void native_println_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    int idx = (nargs > 1) ? 1 : 0;
    int64_t bits = (int64_t)(intptr_t)(args != NULL ? args[idx] : NULL);
    double v; memcpy(&v, &bits, sizeof(v));
    char *text = nabu_interp_double_to_string(v);
    printf("%s\n", text);
    free(text);
    frame->has_result = 0;
}

static void native_println_boolean(nabu_interp_frame_t *frame, void **args, int nargs) {
    int idx = (nargs > 1) ? 1 : 0;
    puts(((int)(intptr_t)(args != NULL ? args[idx] : NULL)) != 0 ? "true" : "false");
    frame->has_result = 0;
}

static void native_println_byte(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    int idx = (nargs > 1) ? 1 : 0;
    int v = (int)(intptr_t)(args != NULL ? args[idx] : NULL);
    printf("%d\n", v);
    frame->has_result = 0;
}

static char *name_to_path(const char *name);

/* Helper: create a real java.lang.Class object with name field set. */
/* One Class object per class name, so that == and the identity of getClass() and X.class hold. Without the JDK's Class.class
 * a class is its name (a char *), interned the same way. */
typedef struct { char *name; void *obj; } class_cache_t;
static class_cache_t *class_cache = NULL;
static int class_cache_count = 0, class_cache_cap = 0;

static int *class_cache_idx = NULL;   /* the class objects by name in a hash (index + 1, grows with the cache) */
static size_t class_cache_idx_cap = 0;
static size_t class_name_hash(const char *k) { size_t h = 1469598103934665603ull; for (; *k; k++) h = (h ^ (unsigned char)*k) * 1099511628211ull; return h; }
static void *make_class_object(const char *name_in) {
    if (name_in == NULL) return NULL;
    /* one Class object per class: the same name whether it came as "a.b.C" (loadClass, forName) or as "a/b/C" (descriptors, ldc) */
    char name_buf[600];
    snprintf(name_buf, sizeof name_buf, "%s", name_in);
    for (char *q = name_buf; *q; q++) if (*q == '.') *q = '/';
    const char *name = name_buf;
    if (class_cache_idx_cap != 0) {
        size_t k = class_name_hash(name) & (class_cache_idx_cap - 1);
        while (class_cache_idx[k] != 0) { int i = class_cache_idx[k] - 1; if (strcmp(class_cache[i].name, name) == 0) return class_cache[i].obj; k = (k + 1) & (class_cache_idx_cap - 1); }
    }
    nabu_classfile_load(nabu_dev_path("jdkclasses/classes/java/lang/Class.class"));
    int fc = nabu_interp_field_count("java/lang/Class");
    int fi_name = nabu_interp_field_index("java/lang/Class", "name");
    void *obj;
    if (fi_name < 0) {
        obj = strdup(name);
    } else {
        obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj == NULL) return NULL;
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type("java/lang/Class", "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        void **fields = (void **)((char *)obj + sizeof(nabu_object));
        fields[fi_name] = (void *)strdup(name);
    }
    if (class_cache_count >= class_cache_cap) {
        class_cache_cap = class_cache_cap ? class_cache_cap * 2 : 64;
        class_cache = (class_cache_t *)realloc(class_cache, sizeof(class_cache_t) * (size_t)class_cache_cap);
    }
    class_cache[class_cache_count].name = strdup(name);
    class_cache[class_cache_count].obj = obj;
    class_cache_count++;
    if ((size_t)class_cache_count * 2 >= class_cache_idx_cap) {
        size_t nc = class_cache_idx_cap ? class_cache_idx_cap * 2 : 1024;
        int *ni = (int *)calloc(nc, sizeof(int));
        for (int i = 0; i < class_cache_count; i++) { size_t k = class_name_hash(class_cache[i].name) & (nc - 1); while (ni[k] != 0) k = (k + 1) & (nc - 1); ni[k] = i + 1; }
        free(class_cache_idx); class_cache_idx = ni; class_cache_idx_cap = nc;
    } else {
        size_t k = class_name_hash(name) & (class_cache_idx_cap - 1);
        while (class_cache_idx[k] != 0) k = (k + 1) & (class_cache_idx_cap - 1);
        class_cache_idx[k] = class_cache_count;
    }
    if (name[0] == '[' && fi_name >= 0) {   /* JDK code reads these fields of an array class (Class.descriptorString, getModifiers) */
        static const char *const prims[8] = { "boolean", "byte", "char", "short", "int", "long", "float", "double" };
        const char *p = strchr("ZBCSIJFD", name[1]);
        char comp[600]; snprintf(comp, sizeof comp, "%s", p != NULL && name[1] != 0 && name[2] == 0 ? prims[p - "ZBCSIJFD"] : name + 1);
        size_t l = strlen(comp); if (comp[0] == 'L' && l > 2 && comp[l - 1] == ';') { comp[l - 1] = 0; memmove(comp, comp + 1, l - 1); }
        int fi_comp = nabu_interp_field_index("java/lang/Class", "componentType"), fi_mod = nabu_interp_field_index("java/lang/Class", "modifiers");
        void **fields = (void **)((char *)obj + sizeof(nabu_object));
        if (fi_mod >= 0) fields[fi_mod] = (void *)(intptr_t)0x0411;   /* public abstract final */
        if (fi_comp >= 0) fields[fi_comp] = make_class_object(comp);
    }
    return obj;
}

WORLD_FN(void *, nabu_class_object_for_name, (const char *name), (name)) { return make_class_object(name); }

/* Helper: extract class name from a Class handle (real object or char*). */
static const char *class_handle_name(void *obj) {
    if (obj == NULL) return NULL;
    const char *tn = nabu_compiled_type_name(obj);
    if (tn && strcmp(tn, "java/lang/Class") == 0) {
        int fi = nabu_interp_field_index("java/lang/Class", "name");
        if (fi >= 0) {
            void **fields = (void **)((char *)obj + sizeof(nabu_object));
            const char *name = (const char *)fields[fi];
            if (name) return name;
        }
    }
    return (const char *)obj;
}

/* The generic signatures of the loaded classes, by class name (open addressing). */
static char **class_sig_key = NULL, **class_sig_val = NULL;
static size_t class_sig_cap = 0, class_sig_n = 0;
static size_t class_sig_hash(const char *k) { size_t h = 1469598103934665603ull; for (; *k; k++) h = (h ^ (unsigned char)*k) * 1099511628211ull; return h; }
static void class_signature_put(const char *cls, const char *sig) {
    if (class_sig_n * 2 >= class_sig_cap) {
        size_t nc = class_sig_cap ? class_sig_cap * 2 : 1024;
        char **nk = (char **)calloc(nc, sizeof(char *)), **nv = (char **)calloc(nc, sizeof(char *));
        for (size_t i = 0; i < class_sig_cap; i++) if (class_sig_key[i]) { size_t k = class_sig_hash(class_sig_key[i]) & (nc - 1); while (nk[k]) k = (k + 1) & (nc - 1); nk[k] = class_sig_key[i]; nv[k] = class_sig_val[i]; }
        free(class_sig_key); free(class_sig_val); class_sig_key = nk; class_sig_val = nv; class_sig_cap = nc;
    }
    size_t k = class_sig_hash(cls) & (class_sig_cap - 1);
    while (class_sig_key[k]) { if (strcmp(class_sig_key[k], cls) == 0) return; k = (k + 1) & (class_sig_cap - 1); }
    class_sig_key[k] = strdup(cls); class_sig_val[k] = strdup(sig); class_sig_n++;
}
static const char *class_signature_get(const char *cls) {
    if (class_sig_cap == 0) return NULL;
    size_t k = class_sig_hash(cls) & (class_sig_cap - 1);
    while (class_sig_key[k]) { if (strcmp(class_sig_key[k], cls) == 0) return class_sig_val[k]; k = (k + 1) & (class_sig_cap - 1); }
    return NULL;
}
static void native_class_getGenericSignature0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    char internal[256]; internal[0] = 0;
    if (cn != NULL) { snprintf(internal, sizeof internal, "%s", cn); for (char *q = internal; *q; q++) if (*q == '.') *q = '/'; }
    if (internal[0] && class_signature_get(internal) == NULL) nabu_classfile_load_class(internal);   /* a class that no code has run yet */
    const char *sg = internal[0] ? class_signature_get(internal) : NULL;
    frame->result = sg != NULL ? (void *)strdup(sg) : NULL; frame->has_result = 1;
}
static void native_class_forName0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *name = (const char *)(args != NULL ? args[0] : NULL);
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    if (nargs > 2 && args[2] != NULL && loader_for_name(frame, args, nargs)) return;
    /* Class.forName loads the class (from a directory or a jar of NABU_CLASSPATH); one that cannot be found still gets its
     * Class object, as the natives of the JDK classes have no class file. */
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    int found = nabu_classfile_load_class(internal) == 0;
    if (!found && internal[0] != '[' && strncmp(internal, "java/", 5) != 0 && strncmp(internal, "javax/", 6) != 0 && strncmp(internal, "jdk/", 4) != 0
            && strncmp(internal, "sun/", 4) != 0 && nabu_interp_find_method(internal, NULL, NULL) == NULL) {
        /* a class of a library or of the program that is not there: code asks for optional classes to see whether they exist (log4j, Spring) */
        nabu_interp_throw_msg("java/lang/ClassNotFoundException", "java/lang/ReflectiveOperationException", name);
        frame->result = NULL; frame->has_result = 1; return;
    }
    if (nargs > 1 && args[1] != NULL) nabu_interp_ensure_clinit(internal);   /* forName(name, true, loader) runs the static initializer */
    frame->result = make_class_object(internal);
    frame->has_result = 1;
}

/* Class.forName(Module, name): null when there is no such class (the resource bundles of jdk.localedata are loaded so) */
static void native_class_forNameModule(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *name = (const char *)(nargs > 1 ? args[1] : NULL);
    frame->result = NULL; frame->has_result = 1;
    if (name == NULL) return;
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    if (nabu_classfile_load_class(internal) == 0) frame->result = make_class_object(internal);
}

/* Class.newInstance(): the class's no-argument constructor */
static void native_class_newInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = class_handle_name(nargs > 0 ? args[0] : NULL);
    frame->result = NULL; frame->has_result = 1;
    if (cn == NULL) return;
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", cn);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    nabu_classfile_load_class(internal);
    nabu_interp_method_t *m = nabu_interp_find_method(internal, "<init>", "()V");
    if (m == NULL) { nabu_interp_throw_msg("java/lang/InstantiationException", "java/lang/ReflectiveOperationException", cn); return; }
    nabu_interp_ensure_clinit(internal);
    void *obj = nabu_interp_new_object(internal);
    if (obj != NULL) { void *a[1] = { obj }; nabu_interp_invoke(m, a, 1); }
    frame->result = obj;
}

static void native_class_getName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *handle = class_handle_name(args != NULL ? args[0] : NULL);
    if (handle == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char *r = display_class_name(handle);
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_class_toString(nabu_interp_frame_t *frame, void **args, int nargs);   /* below, it needs the class table */

static void native_class_getSimpleName(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getName(frame, args, nargs);
    /* strip package */
    if (frame->result != NULL && ((char *)frame->result)[0] == '[') {   /* an array: "[I" is int[], "[[Ljava.lang.String;" String[][] */
        char *s = (char *)frame->result;
        int dims = 0; while (s[dims] == '[') dims++;
        const char *e = s + dims;
        char el[256];
        const char *prim = *e == 'I' ? "int" : *e == 'J' ? "long" : *e == 'Z' ? "boolean" : *e == 'B' ? "byte" : *e == 'S' ? "short"
                         : *e == 'C' ? "char" : *e == 'F' ? "float" : *e == 'D' ? "double" : NULL;
        if (prim != NULL) snprintf(el, sizeof el, "%s", prim);
        else {
            snprintf(el, sizeof el, "%s", *e == 'L' ? e + 1 : e);
            char *semi = strchr(el, ';'); if (semi) *semi = 0;
            char *dot = strrchr(el, '.'); if (dot) memmove(el, dot + 1, strlen(dot + 1) + 1);
            char *dollar = strrchr(el, '$'); if (dollar) memmove(el, dollar + 1, strlen(dollar + 1) + 1);
        }
        char *out = (char *)malloc(strlen(el) + (size_t)dims * 2 + 1);
        strcpy(out, el);
        for (int i = 0; i < dims; i++) strcat(out, "[]");
        free(s);
        frame->result = out;
    } else if (frame->result != NULL) {
        char *s = (char *)frame->result;
        char *dot = strrchr(s, '.');
        char *base = strdup(dot ? dot + 1 : s);
        char *dollar = strrchr(base, '$');   /* a nested class: the name after the last $; an anonymous class has none */
        if (dollar) {
            char *rest = dollar + 1;
            while (*rest >= '0' && *rest <= '9') rest++;   /* a local class is Outer$1Name, an anonymous one Outer$1 */
            char *name = strdup(rest);
            free(base);
            base = name;
        }
        free(s);
        frame->result = base;
    }
}

int nabu_is_proxy(void *p);
int nabu_proxy_instanceof(void *p, const char *cname);
const char *nabu_proxy_class_name(void *p);
static int proxy_class_info(const char *cname, char ***names, int *n);

static void native_object_getClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    const char *ad = obj ? nabu_interp_array_desc(obj) : NULL;   /* an array: its own class */
    if (ad != NULL) { frame->result = make_class_object(ad); frame->has_result = 1; return; }
    {   /* a boxed number or character is a raw or tagged value, not a pointer */
        int bk = nabu_box_kind(obj);
        const char *bn = bk == 1 ? "java/lang/Boolean" : bk == 2 ? "java/lang/Character" : bk == 4 ? "java/lang/Byte" : bk == 5 ? "java/lang/Short"
                       : bk == 3 ? (((uintptr_t)obj & 3) == 1 ? "java/lang/Double" : ((uintptr_t)obj & 3) == 2 ? "java/lang/Float" : "java/lang/Integer")
                       : (((uintptr_t)obj != 0 && (uintptr_t)obj < 0x100000000ull) || (uintptr_t)obj >= 0xffffffff80000000ull) ? "java/lang/Integer" : NULL;   /* a negative int or long is sign extended */
        if (bn != NULL) { frame->result = make_class_object(bn); frame->has_result = 1; return; }
    }
    const char *tn = obj ? nabu_compiled_type_name(obj) : NULL;
    if (tn != NULL && strcmp(tn, "java/lang/Object") == 0) tn = NULL;
    if (tn == NULL && obj != NULL) tn = nabu_interp_closure_class(obj);   /* a lambda */
    if (tn == NULL && obj != NULL && !nabu_is_proxy(obj) && interp_instanceof(obj, "java/lang/String")) tn = "java/lang/String";   /* a plain char * */
    if (obj != NULL && nabu_is_proxy(obj)) tn = nabu_proxy_class_name(obj);
    if (tn == NULL) tn = "java/lang/Object";
    frame->result = make_class_object(tn);
    frame->has_result = 1;
}

static void native_integer_toHexString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int v = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    char buf[64];
    snprintf(buf, sizeof(buf), "%x", (unsigned int)v);
    frame->result = (void *)strdup(buf);
    frame->has_result = 1;
}

/* Integer/Long toBinaryString, toOctalString, toHexString, toUnsignedString: the digits of the unsigned value (shift 1, 3, 4 bits; 0: decimal). */
static void unsigned_digits(nabu_interp_frame_t *frame, unsigned long long v, int shift) {
    char buf[80]; int i = 79; buf[i] = 0;
    if (v == 0) buf[--i] = '0';
    while (v != 0) {
        if (shift == 0) { buf[--i] = (char)('0' + v % 10); v /= 10; }
        else { buf[--i] = "0123456789abcdef"[v & ((1u << shift) - 1)]; v >>= shift; }
    }
    frame->result = (void *)strdup(buf + i); frame->has_result = 1;
}
static void native_int_toBinaryString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint32_t)(int)(intptr_t)a[0], 1); }
static void native_int_toOctalString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint32_t)(int)(intptr_t)a[0], 3); }
static void native_int_toUnsignedString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint32_t)(int)(intptr_t)a[0], 0); }
static void native_long_toBinaryString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint64_t)(intptr_t)a[0], 1); }
static void native_long_toOctalString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint64_t)(intptr_t)a[0], 3); }
static void native_long_toHexString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint64_t)(intptr_t)a[0], 4); }
static void native_long_toUnsignedString(nabu_interp_frame_t *f, void **a, int n) { (void)n; unsigned_digits(f, (uint64_t)(intptr_t)a[0], 0); }

/* Object.clone of an object of the interpreter: a shallow copy of its fields. */
static void native_object_clone(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = args != NULL ? args[0] : NULL;
    const char *tn = obj != NULL ? nabu_compiled_type_name(obj) : NULL;
    if (tn == NULL) { frame->result = obj; frame->has_result = 1; return; }
    if (tn[0] != '[' && !interp_instanceof(obj, "java/lang/Cloneable")) {
        char *name = strdup(tn);
        for (char *p = name; *p; p++) if (*p == '/') *p = '.';
        nabu_interp_throw_msg("java/lang/CloneNotSupportedException", "java/lang/Exception", name);
        frame->has_result = 0; return;
    }
    void *c = nabu_interp_new_object(tn);
    int fc = nabu_interp_field_count(tn);
    if (c != NULL && fc > 0) memcpy((char *)c + sizeof(nabu_object), (char *)obj + sizeof(nabu_object), (size_t)fc * sizeof(void *));
    frame->result = c; frame->has_result = 1;
}

static void native_class_getName0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *handle = class_handle_name(args != NULL ? args[0] : NULL);
    if (handle == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char *r = display_class_name(handle);
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_reflection_getCallerClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    /* java.lang.Object as the caller (no security). It must be a real Class object: bytecode reads its fields (Class.module). */
    frame->result = nabu_class_object_for_name("java/lang/Object");
    frame->has_result = 1;
}

static void native_null_return(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = NULL;
    frame->has_result = 1;
}

static void native_identity(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = (args != NULL && nargs > 0) ? args[0] : NULL;
    frame->has_result = 1;
}

static void native_requireNonNull(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_identity(frame, args, nargs);
    if (frame->result == NULL && nabu_interp_null_from_program(frame)) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); frame->has_result = 0; }
}

static void native_zero_long(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = (void *)(intptr_t)0;
    frame->has_result = 1;
}

/* ---- Side tables of the reflection objects (Method, Constructor, Field) ----
 * object address -> what it stands for; open addressing, grows without a limit (Spring reflects over thousands of members). */
typedef struct { void **keys; void **vals; size_t cap, n; } pmap_t;
static void *pmap_get(const pmap_t *m, void *k) {
    if (m->cap == 0 || k == NULL) return NULL;
    for (size_t i = (((uintptr_t)k >> 4) * 0x9E3779B97F4A7C15ull >> 20) & (m->cap - 1);; i = (i + 1) & (m->cap - 1)) {
        if (m->keys[i] == k) return m->vals[i];
        if (m->keys[i] == NULL) return NULL;
    }
}
static void pmap_put(pmap_t *m, void *k, void *v) {
    if (k == NULL) return;
    if ((m->n + 1) * 2 > m->cap) {
        size_t nc = m->cap ? m->cap * 2 : 1024;
        void **nk = (void **)calloc(nc, sizeof(void *)), **nv = (void **)calloc(nc, sizeof(void *));
        for (size_t i = 0; i < m->cap; i++) if (m->keys[i] != NULL) {
            size_t j = (((uintptr_t)m->keys[i] >> 4) * 0x9E3779B97F4A7C15ull >> 20) & (nc - 1);
            while (nk[j] != NULL) j = (j + 1) & (nc - 1);
            nk[j] = m->keys[i]; nv[j] = m->vals[i];
        }
        free(m->keys); free(m->vals); m->keys = nk; m->vals = nv; m->cap = nc;
    }
    size_t j = (((uintptr_t)k >> 4) * 0x9E3779B97F4A7C15ull >> 20) & (m->cap - 1);
    while (m->keys[j] != NULL && m->keys[j] != k) j = (j + 1) & (m->cap - 1);
    if (m->keys[j] == NULL) m->n++;
    m->keys[j] = k; m->vals[j] = v;
}

/* ---- Method side table (for Method.invoke) ---- */
typedef struct { void *obj; char *cls; char *name; char *desc; } nabu_method_info_t;
static pmap_t nabu_method_map;

WORLD_FN_VOID(nabu_register_method_info, (void *obj, const char *cls, const char *name, const char *desc), (obj, cls, name, desc)) {
    nabu_method_info_t *e = (nabu_method_info_t *)calloc(1, sizeof *e);
    e->obj = obj; e->cls = strdup(cls); e->name = strdup(name); e->desc = strdup(desc);
    pmap_put(&nabu_method_map, obj, e);
}

/* ---- Constructor side table ---- */
typedef struct { void *obj; char *cls; char *desc; char *init_cls; } nabu_constructor_info_t;   /* init_cls: of a serialization constructor */
static pmap_t nabu_ctor_map;

static void nabu_register_ctor_info(void *obj, const char *cls, const char *desc) {
    nabu_constructor_info_t *e = (nabu_constructor_info_t *)calloc(1, sizeof *e);
    e->obj = obj; e->cls = strdup(cls); e->desc = strdup(desc);
    pmap_put(&nabu_ctor_map, obj, e);
}

/* ---- Field side table ---- */
typedef struct { void *obj; char *cls; char *name; int index; } nabu_field_info_t;
static pmap_t nabu_field_map;

/* ---- Class hierarchy (superclass and interfaces), for getMethod/getField ---- */
typedef struct { char *name; char *super_name; char **ifaces; int iface_count; int access; } nabu_hier_t;
static nabu_hier_t **hier = NULL;   /* pointers: a registration while a caller holds an entry must not move it */
static int hier_count = 0, hier_cap = 0;
static nabu_hier_t **hier_idx = NULL; static size_t hier_idx_cap = 0;
static size_t name_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h ^ (h >> 29); }

static void hier_register(const char *name, const char *super_name, char **ifaces, int iface_count) {
    if (hier_count >= hier_cap) {
        int nc = hier_cap == 0 ? 64 : hier_cap * 2;
        nabu_hier_t **a = (nabu_hier_t **)realloc(hier, sizeof(nabu_hier_t *) * nc);
        if (a == NULL) return;
        hier = a; hier_cap = nc;
    }
    nabu_hier_t *e = (nabu_hier_t *)calloc(1, sizeof(nabu_hier_t));
    if (e == NULL) return;
    e->name = strdup(name);
    e->super_name = super_name ? strdup(super_name) : NULL;
    e->iface_count = iface_count;
    e->ifaces = (char **)calloc(iface_count > 0 ? iface_count : 1, sizeof(char *));
    for (int i = 0; i < iface_count; i++) e->ifaces[i] = (ifaces && ifaces[i]) ? strdup(ifaces[i]) : NULL;
    hier[hier_count++] = e;
    if ((size_t)hier_count * 2 > hier_idx_cap) {   /* the index: open addressing on the name, grows */
        size_t nc = hier_idx_cap ? hier_idx_cap * 2 : 1024;
        nabu_hier_t **ni = (nabu_hier_t **)calloc(nc, sizeof(nabu_hier_t *));
        for (int k = 0; k < hier_count; k++) { size_t j = name_hash(hier[k]->name) & (nc - 1); while (ni[j] != NULL) j = (j + 1) & (nc - 1); ni[j] = hier[k]; }
        free(hier_idx); hier_idx = ni; hier_idx_cap = nc;
    } else {
        size_t j = name_hash(e->name) & (hier_idx_cap - 1); while (hier_idx[j] != NULL) j = (j + 1) & (hier_idx_cap - 1); hier_idx[j] = e;
    }
}

static nabu_hier_t *hier_find(const char *name);
void nabu_register_interfaces(const char *class_name, char **ifaces, int count);
/* A class that exists only in the registries (a lambda's): its super class and one interface. */
WORLD_FN_VOID(nabu_register_synthetic_class, (const char *name, const char *super_name, const char *iface), (name, super_name, iface)) {
    if (hier_find(name) != NULL) return;
    char **ifs = (char **)malloc(sizeof(char *));
    ifs[0] = strdup(iface);
    hier_register(name, super_name, ifs, 1);
    char **ifs2 = (char **)malloc(sizeof(char *));
    ifs2[0] = strdup(iface);
    nabu_register_interfaces(name, ifs2, 1);
}
static nabu_hier_t *hier_find(const char *name) {
    if (hier_idx_cap == 0) return NULL;
    for (size_t i = name_hash(name) & (hier_idx_cap - 1);; i = (i + 1) & (hier_idx_cap - 1)) {
        if (hier_idx[i] == NULL) return NULL;
        if (strcmp(hier_idx[i]->name, name) == 0) return hier_idx[i];
    }
}

static void nabu_register_field_info(void *obj, const char *cls, const char *name, int index) {
    nabu_field_info_t *e = (nabu_field_info_t *)calloc(1, sizeof *e);
    e->obj = obj; e->cls = strdup(cls); e->name = strdup(name); e->index = index;
    pmap_put(&nabu_field_map, obj, e);
}

static nabu_field_info_t *nabu_lookup_field_info(void *obj) { return (nabu_field_info_t *)pmap_get(&nabu_field_map, obj); }
/* NABU_TRACE_ARGS: the member that a Field or Method object stands for ("cls.name"), or NULL */
const char *nabu_trace_member(void *obj) {
    static char buf[300];
    nabu_field_info_t *fi = nabu_lookup_field_info(obj);
    if (fi != NULL) { snprintf(buf, sizeof buf, "%s.%s", fi->cls, fi->name); return buf; }
    nabu_method_info_t *mi = (nabu_method_info_t *)pmap_get(&nabu_method_map, obj);
    if (mi != NULL) { snprintf(buf, sizeof buf, "%s.%s%s", mi->cls, mi->name, mi->desc); return buf; }
    return NULL;
}
static nabu_constructor_info_t *nabu_lookup_ctor_info(void *obj) { return (nabu_constructor_info_t *)pmap_get(&nabu_ctor_map, obj); }
static nabu_method_info_t *nabu_lookup_method_info(void *obj) { return (nabu_method_info_t *)pmap_get(&nabu_method_map, obj); }

/* ---- Reflection: descriptors to Class objects ---- */

static int mangled_id(const char *internal);
/* The class whose member the descriptor is of, while its types are made: a class that a loader of the program defined means the classes
 * in its descriptors through that loader (see "Class loaders of the program"). */
static const char *desc_ctx_cls = NULL;
/* The Class object of the type at *pp in a descriptor; advances *pp past it. Arrays are named as Class.getName does. */
static void *desc_to_class(const char **pp) {
    const char *p = *pp;
    char buf[300];
    const char *prim = NULL;
    switch (*p) {
        case 'I': prim = "int"; break;
        case 'J': prim = "long"; break;
        case 'Z': prim = "boolean"; break;
        case 'B': prim = "byte"; break;
        case 'S': prim = "short"; break;
        case 'C': prim = "char"; break;
        case 'F': prim = "float"; break;
        case 'D': prim = "double"; break;
        case 'V': prim = "void"; break;
        default: break;
    }
    if (prim != NULL) { *pp = p + 1; return make_class_object(prim); }
    const char *start = p;
    while (*p == '[') p++;
    if (*p == 'L') { while (*p != ';' && *p != 0) p++; if (*p == ';') p++; } else if (*p) p++;
    size_t n = (size_t)(p - start);
    if (n >= sizeof(buf)) n = sizeof(buf) - 1;
    if (*start == '[') {
        memcpy(buf, start, n); buf[n] = 0;
    } else {
        /* Lpkg/Name; -> pkg.Name */
        memcpy(buf, start + 1, n - 2); buf[n - 2] = 0;
    }
    const int lid = desc_ctx_cls != NULL ? mangled_id(desc_ctx_cls) : 0;
    if (lid > 0) { *pp = p; return make_class_object(loader_resolve(lid, buf)); }
    for (char *q = buf; *q; q++) if (*q == '/') *q = '.';
    *pp = p;
    return make_class_object(buf);
}

static void *new_object_array(int n) {
    void *arr = interp_array_alloc(8 + (size_t)(n > 0 ? n : 1) * sizeof(void *), 1);
    if (arr != NULL) *(int *)arr = n;
    return arr;
}

/* Class[] of the parameter types of a method descriptor. */
static void *desc_param_classes(const char *desc) {
    int n = 0;
    const char *p = desc ? strchr(desc, '(') : NULL;
    if (p == NULL) return new_object_array(0);
    p++;
    const char *q = p;
    while (*q != ')' && *q != 0) { while (*q == '[') q++; if (*q == 'L') { while (*q != ';' && *q) q++; } if (*q) q++; n++; }
    void *arr = new_object_array(n);
    void **elems = (void **)((char *)arr + 8);
    for (int i = 0; i < n; i++) elems[i] = desc_to_class(&p);
    return arr;
}

static void *desc_return_class(const char *desc) {
    const char *p = desc ? strchr(desc, ')') : NULL;
    if (p == NULL) return NULL;
    p++;
    return desc_to_class(&p);
}

/* Fill the type fields of a Method or Constructor object that the JDK classes read (getParameterTypes, ...). */
/* ---- Generic signatures of methods, constructors and fields (the Signature attribute) ----
 * Method.getGenericParameterTypes, Field.getGenericType and so on parse it with the JDK's own sun.reflect.generics code; Spring resolves
 * ObjectProvider<JdbcConnectionDetails> and the like from it. Keyed by class, name and descriptor. */
typedef struct { char *key; char *sig; } member_sig_t;
static member_sig_t *member_sigs = NULL; static size_t member_sigs_cap = 0, member_sigs_n = 0;
static size_t member_sig_hash(const char *k) { size_t h = 1469598103934665603ull; for (; *k; k++) h = (h ^ (unsigned char)*k) * 1099511628211ull; return h; }
static char *member_sig_key(const char *cls, const char *name, const char *desc) {
    size_t n = strlen(cls) + strlen(name) + strlen(desc) + 3; char *k = (char *)malloc(n);
    snprintf(k, n, "%s.%s.%s", cls, name, desc); return k;
}
/* the SourceFile attribute of a class, for stack traces */
typedef struct { char *cls; char *file; } src_entry_t;
static src_entry_t *src_tab = NULL; static size_t src_cap = 0, src_n = 0;
static size_t src_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h; }
static void source_file_add(const char *cls, const char *file) {
    if (src_n * 2 >= src_cap) {
        size_t nc = src_cap ? src_cap * 2 : 4096; src_entry_t *nt = (src_entry_t *)calloc(nc, sizeof *nt);
        for (size_t i = 0; i < src_cap; i++) if (src_tab[i].cls != NULL) { size_t k = src_hash(src_tab[i].cls) & (nc - 1); while (nt[k].cls != NULL) k = (k + 1) & (nc - 1); nt[k] = src_tab[i]; }
        free(src_tab); src_tab = nt; src_cap = nc;
    }
    size_t k = src_hash(cls) & (src_cap - 1);
    while (src_tab[k].cls != NULL) { if (strcmp(src_tab[k].cls, cls) == 0) return; k = (k + 1) & (src_cap - 1); }
    src_tab[k].cls = strdup(cls); src_tab[k].file = strdup(file); src_n++;
}
WORLD_FN(const char *, nabu_interp_source_file, (const char *cls), (cls)) {
    if (src_cap == 0 || cls == NULL) return NULL;
    size_t k = src_hash(cls) & (src_cap - 1);
    while (src_tab[k].cls != NULL) { if (strcmp(src_tab[k].cls, cls) == 0) return src_tab[k].file; k = (k + 1) & (src_cap - 1); }
    return NULL;
}
static void member_sig_add(const char *cls, const char *name, const char *desc, const char *sig) {
    if (cls == NULL || name == NULL || desc == NULL || sig == NULL) return;
    if ((member_sigs_n + 1) * 2 > member_sigs_cap) {
        size_t nc = member_sigs_cap ? member_sigs_cap * 2 : 4096; member_sig_t *nt = (member_sig_t *)calloc(nc, sizeof *nt);
        for (size_t i = 0; i < member_sigs_cap; i++) if (member_sigs[i].key) { size_t k = member_sig_hash(member_sigs[i].key) & (nc - 1); while (nt[k].key) k = (k + 1) & (nc - 1); nt[k] = member_sigs[i]; }
        free(member_sigs); member_sigs = nt; member_sigs_cap = nc;
    }
    char *key = member_sig_key(cls, name, desc);
    size_t k = member_sig_hash(key) & (member_sigs_cap - 1);
    while (member_sigs[k].key) { if (strcmp(member_sigs[k].key, key) == 0) { free(key); return; } k = (k + 1) & (member_sigs_cap - 1); }
    member_sigs[k].key = key; member_sigs[k].sig = strdup(sig); member_sigs_n++;
}
static const char *member_sig_get(const char *cls, const char *name, const char *desc) {
    if (member_sigs_cap == 0 || cls == NULL || name == NULL || desc == NULL) return NULL;
    char *key = member_sig_key(cls, name, desc);
    size_t k = member_sig_hash(key) & (member_sigs_cap - 1); const char *r = NULL;
    while (member_sigs[k].key) { if (strcmp(member_sigs[k].key, key) == 0) { r = member_sigs[k].sig; break; } k = (k + 1) & (member_sigs_cap - 1); }
    free(key); return r;
}
/* the "signature" field of a Method, Constructor or Field object */
static void set_member_signature(void **flds, const char *rcls, const char *cls, const char *name, const char *desc) {
    int fi = nabu_interp_field_index(rcls, "signature");
    const char *sg = fi >= 0 ? member_sig_get(cls, name, desc) : NULL;
    if (sg != NULL) flds[fi] = (void *)strdup(sg);
}

/* ---- java.util.zip.CRC32 and Adler32 (static natives of the JDK, zlib's checksums) ---- */
static uint32_t crc32_table[256]; static int crc32_ready = 0;
static uint32_t crc32_run(uint32_t crc, const unsigned char *p, size_t n) {
    if (!crc32_ready) { for (uint32_t i = 0; i < 256; i++) { uint32_t c = i; for (int k = 0; k < 8; k++) c = (c & 1) ? 0xEDB88320u ^ (c >> 1) : c >> 1; crc32_table[i] = c; } crc32_ready = 1; }
    crc = ~crc;
    for (size_t i = 0; i < n; i++) crc = crc32_table[(crc ^ p[i]) & 0xff] ^ (crc >> 8);
    return ~crc;
}
static void native_crc32_update(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static (II)I: crc, byte */
    unsigned char b = nargs > 1 ? (unsigned char)(intptr_t)args[1] : 0;
    frame->result = (void *)(intptr_t)(int32_t)crc32_run(nargs > 0 ? (uint32_t)(intptr_t)args[0] : 0, &b, 1); frame->has_result = 1;
}
static void native_crc32_updateBytes0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static (I[BII)I: crc, bytes, off, len */
    frame->has_result = 1; frame->result = nargs > 0 ? args[0] : 0;
    if (nargs < 4 || args[1] == NULL) return;
    frame->result = (void *)(intptr_t)(int32_t)crc32_run((uint32_t)(intptr_t)args[0], (const unsigned char *)args[1] + 8 + (int32_t)(intptr_t)args[2], (size_t)(int32_t)(intptr_t)args[3]);
}
static void native_crc32_updateByteBuffer0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static (IJII)I: crc, address, off, len */
    frame->has_result = 1; frame->result = nargs > 0 ? args[0] : 0;
    if (nargs < 4) return;
    frame->result = (void *)(intptr_t)(int32_t)crc32_run((uint32_t)(intptr_t)args[0], (const unsigned char *)args[1] + (int32_t)(intptr_t)args[2], (size_t)(int32_t)(intptr_t)args[3]);
}
static uint32_t adler32_run(uint32_t adler, const unsigned char *p, size_t n) {
    uint32_t a = adler & 0xffff, b = (adler >> 16) & 0xffff;
    for (size_t i = 0; i < n; i++) { a = (a + p[i]) % 65521u; b = (b + a) % 65521u; }
    return (b << 16) | a;
}
static void native_adler32_update(nabu_interp_frame_t *frame, void **args, int nargs) {
    unsigned char b = nargs > 1 ? (unsigned char)(intptr_t)args[1] : 0;
    frame->result = (void *)(intptr_t)(int32_t)adler32_run(nargs > 0 ? (uint32_t)(intptr_t)args[0] : 1, &b, 1); frame->has_result = 1;
}
static void native_adler32_updateBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = nargs > 0 ? args[0] : (void *)1;
    if (nargs < 4 || args[1] == NULL) return;
    frame->result = (void *)(intptr_t)(int32_t)adler32_run((uint32_t)(intptr_t)args[0], (const unsigned char *)args[1] + 8 + (int32_t)(intptr_t)args[2], (size_t)(int32_t)(intptr_t)args[3]);
}
static void native_adler32_updateByteBuffer(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = nargs > 0 ? args[0] : (void *)1;
    if (nargs < 4) return;
    frame->result = (void *)(intptr_t)(int32_t)adler32_run((uint32_t)(intptr_t)args[0], (const unsigned char *)args[1] + (int32_t)(intptr_t)args[2], (size_t)(int32_t)(intptr_t)args[3]);
}

/* ---- java.util.zip.Inflater (the JDK uses zlib; the state machine is nabu_inflater.h, the one of the compiled runtime) ---- */
static void native_inflater_init(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static (Z)J */
    frame->result = (void *)(intptr_t)jcl_inf_init(nargs > 0 ? (int32_t)(intptr_t)args[0] : 0); frame->has_result = 1;
}
static void native_inflater_reset(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 0 && args[0] != NULL) jcl_inf_reset((int64_t)(intptr_t)args[0]); frame->has_result = 0; }
static void native_inflater_end(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 0) jcl_inf_end((int64_t)(intptr_t)args[0]); frame->has_result = 0; }
static void native_inflater_getAdler(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = (void *)(intptr_t)(nargs > 0 && args[0] != NULL ? (int32_t)((jcl_inflater *)args[0])->adler : 1); frame->has_result = 1;
}
/* inflateBytesBytes(long addr, byte[] in, int inOff, int inLen, byte[] out, int outOff, int outLen): this is args[0] */
static void native_inflater_bytesBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = 0;
    if (nargs < 8 || args[1] == NULL || args[2] == NULL || args[5] == NULL) return;
    const char *err = NULL;
    int64_t r = jcl_inf_call((int64_t)(intptr_t)args[1], (const unsigned char *)args[2] + 8 + (int32_t)(intptr_t)args[3], (int32_t)(intptr_t)args[4],
                             (unsigned char *)args[5] + 8 + (int32_t)(intptr_t)args[6], (int32_t)(intptr_t)args[7], &err);
    if (err != NULL) { nabu_interp_throw_msg("java/util/zip/DataFormatException", "java/lang/Exception", err); return; }
    frame->result = (void *)(intptr_t)r;
}

/* ---- java.util.zip.Deflater (nabu_deflater.h) ---- */
#define DEF_INT(i) ((int32_t)(intptr_t)args[i])
#define DEF_BYTES(a, off) ((unsigned char *)args[a] + 8 + DEF_INT(off))
static void native_deflater_init(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static (IIZ)J */
    frame->has_result = 1;
    frame->result = nargs > 2 ? (void *)nabu_deflate_init(DEF_INT(0), DEF_INT(1), DEF_INT(2)) : NULL;
    if (frame->result == NULL) nabu_interp_throw_msg("java/lang/InternalError", "java/lang/Error", "Deflater: no zlib on this system");
}
static void native_deflater_reset(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 0 && args[0] != NULL) nabu_z.reset((nabu_zstream *)args[0]); frame->has_result = 0; }
static void native_deflater_end(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 0 && args[0] != NULL) { nabu_z.end((nabu_zstream *)args[0]); free(args[0]); } frame->has_result = 0; }
static void native_deflater_getAdler(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = (void *)(intptr_t)(nargs > 0 && args[0] != NULL ? (int32_t)((nabu_zstream *)args[0])->adler : 1); frame->has_result = 1;
}
static void deflater_dictionary(void **args, const unsigned char *dict, int len) {
    if (nabu_z.set_dictionary((nabu_zstream *)args[0], dict, (unsigned)len) != 0) nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", NULL);
}
static void native_deflater_setDictionary(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (J[BII)V */
    frame->has_result = 0; if (nargs > 3 && args[0] != NULL && args[1] != NULL) deflater_dictionary(args, DEF_BYTES(1, 2), DEF_INT(3));
}
static void native_deflater_setDictionaryBuffer(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (JJI)V */
    frame->has_result = 0; if (nargs > 2 && args[0] != NULL && args[1] != NULL) deflater_dictionary(args, (const unsigned char *)args[1], DEF_INT(2));
}
static void deflater_run(nabu_interp_frame_t *frame, void *zs, const unsigned char *in, int in_len, unsigned char *out, int out_len, int flush, int params) {
    int64_t r = zs != NULL ? nabu_deflate_call((nabu_zstream *)zs, in, in_len, out, out_len, flush, params) : -1;
    if (r == -1) { nabu_interp_throw_msg("java/lang/InternalError", "java/lang/Error", "deflate failed"); return; }
    frame->result = (void *)(intptr_t)r;
}
/* the four natives: input and output are each an array with offset and length, or an address with length; this is args[0], the state args[1] */
static void native_deflater_bytesBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = 0;
    if (nargs > 9 && args[2] != NULL && args[5] != NULL) deflater_run(frame, args[1], DEF_BYTES(2, 3), DEF_INT(4), DEF_BYTES(5, 6), DEF_INT(7), DEF_INT(8), DEF_INT(9));
}
static void native_deflater_bytesBuffer(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = 0;
    if (nargs > 8 && args[2] != NULL) deflater_run(frame, args[1], DEF_BYTES(2, 3), DEF_INT(4), (unsigned char *)args[5], DEF_INT(6), DEF_INT(7), DEF_INT(8));
}
static void native_deflater_bufferBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = 0;
    if (nargs > 8 && args[4] != NULL) deflater_run(frame, args[1], (const unsigned char *)args[2], DEF_INT(3), DEF_BYTES(4, 5), DEF_INT(6), DEF_INT(7), DEF_INT(8));
}
static void native_deflater_bufferBuffer(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = 0;
    if (nargs > 7) deflater_run(frame, args[1], (const unsigned char *)args[2], DEF_INT(3), (unsigned char *)args[4], DEF_INT(5), DEF_INT(6), DEF_INT(7));
}

static void native_lookup_class_accessible(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)1; frame->has_result = 1; }
/* Class.getDeclaringClass0 and getEnclosingMethod0 (InnerClasses / EnclosingMethod attributes): Class.getEnclosingClass, and with it
 * the type variables an inner class takes from its outer class (ClassScope.computeEnclosingScope). */
static const char *internal_class_arg(void **args, int nargs, char *buf, size_t n) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    if (cn == NULL) return NULL;
    snprintf(buf, n, "%s", cn); for (char *q = buf; *q; q++) if (*q == '.') *q = '/';
    return buf;
}
static void native_class_getDeclaringClass0(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    if (c != NULL && member_sig_get(c, "$decl", "") == NULL) nabu_classfile_load_class(c);
    const char *d = c != NULL ? member_sig_get(c, "$decl", "") : NULL;
    frame->result = d != NULL ? make_class_object(d) : NULL; frame->has_result = 1;
}
/* the simple name of a nested class as javac names it (Outer$Member, Outer$1Local, Outer$1); null for an anonymous one */
static void native_class_getSimpleBinaryName0(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    const char *d = c != NULL ? strrchr(c, '$') : NULL;
    if (d != NULL) { d++; while (*d >= '0' && *d <= '9') d++; }
    frame->result = d != NULL && *d != 0 ? strdup(d) : NULL; frame->has_result = 1;
}
WORLD_FN(int, nabu_class_is_interface, (const char *cls), (cls)) {
    nabu_hier_t *h = hier_find(cls);
    if (h == NULL) { nabu_classfile_load_class(cls); h = hier_find(cls); }
    return h != NULL && (h->access & 0x0200) != 0;
}

static void native_class_getPermittedSubclasses0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* NULL: not sealed */
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    frame->result = NULL; frame->has_result = 1;
    if (c == NULL) return;
    if (member_sig_get(c, "$permitted", "") == NULL) nabu_classfile_load_class(c);
    const char *nm = member_sig_get(c, "$permitted", "");
    if (nm == NULL) return;
    int cnt = 0; for (const char *q = nm; *q; q++) if (*q == ';') cnt++;
    void *arr = new_object_array(cnt); void **el = (void **)((char *)arr + 8);
    const char *q = nm;
    for (int i = 0; i < cnt; i++) {
        const char *e = strchr(q, ';');
        char one[300]; size_t l = (size_t)(e - q); if (l >= sizeof one) l = sizeof one - 1; memcpy(one, q, l); one[l] = 0;
        el[i] = make_class_object(one); q = e + 1;
    }
    nabu_interp_tag_array(arr, "[Ljava/lang/Class;");
    frame->result = arr;
}
static void native_class_getNestMembers(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    char host[300]; if (c != NULL) snprintf(host, sizeof host, "%s", c);
    for (int depth = 0; c != NULL && depth < 16; depth++) {   /* the nest host: the outermost declaring class */
        if (member_sig_get(host, "$decl", "") == NULL && member_sig_get(host, "$nest", "") == NULL) nabu_classfile_load_class(host);
        const char *d = member_sig_get(host, "$decl", "");
        if (d == NULL) break;
        snprintf(host, sizeof host, "%s", d);
    }
    if (c != NULL && member_sig_get(host, "$nest", "") == NULL) nabu_classfile_load_class(host);
    const char *nm = c != NULL ? member_sig_get(host, "$nest", "") : NULL;
    int cnt = 1; for (const char *q = nm != NULL ? nm : ""; *q; q++) if (*q == ';') cnt++;
    void *arr = new_object_array(cnt); void **el = (void **)((char *)arr + 8);
    el[0] = c != NULL ? make_class_object(host) : NULL;
    int i = 1; const char *q = nm != NULL ? nm : "";
    while (*q && i < cnt) {
        const char *e = strchr(q, ';'); if (e == NULL) break;
        char one[300]; size_t l = (size_t)(e - q); if (l >= sizeof one) l = sizeof one - 1; memcpy(one, q, l); one[l] = 0;
        el[i++] = make_class_object(one); q = e + 1;
    }
    nabu_interp_tag_array(arr, "[Ljava/lang/Class;");
    frame->result = arr; frame->has_result = 1;
}
/* Method/Constructor/Field.equals: the same member of the same class (a Proxy hands its handler another Method object than getMethods: a HashMap keyed by Method must still find it) */
static void native_member_equals(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a = nargs > 0 ? args[0] : NULL, *b = nargs > 1 ? args[1] : NULL; int eq = 0;
    if (a == b) eq = 1;
    else if (a != NULL && b != NULL) {
        nabu_method_info_t *ma = nabu_lookup_method_info(a), *mb = nabu_lookup_method_info(b);
        nabu_constructor_info_t *ca = nabu_lookup_ctor_info(a), *cb = nabu_lookup_ctor_info(b);
        nabu_field_info_t *fa = nabu_lookup_field_info(a), *fb = nabu_lookup_field_info(b);
        if (ma && mb) eq = strcmp(ma->cls, mb->cls) == 0 && strcmp(ma->name, mb->name) == 0 && strcmp(ma->desc, mb->desc) == 0;
        else if (ca && cb) eq = strcmp(ca->cls, cb->cls) == 0 && strcmp(ca->desc, cb->desc) == 0;
        else if (fa && fb) eq = strcmp(fa->cls, fb->cls) == 0 && strcmp(fa->name, fb->name) == 0;
    }
    frame->result = (void *)(intptr_t)eq; frame->has_result = 1;
}
/* type annotations (RuntimeVisibleTypeAnnotations) are not kept: the members have none */
static void native_no_bytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (getenv("NABU_TRACE_RECV") != NULL && nargs > 0 && args[0] != NULL) {
        nabu_constructor_info_t *ci = nabu_lookup_ctor_info(args[0]); nabu_method_info_t *mi = nabu_lookup_method_info(args[0]);
        fprintf(stderr, "type-annotation bytes of %s\n", ci != NULL ? ci->cls : mi != NULL ? mi->cls : "?");
    }
    frame->result = NULL; frame->has_result = 1;
}
static void native_class_getEnclosingMethod0(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    if (c != NULL && member_sig_get(c, "$enclcls", "") == NULL) nabu_classfile_load_class(c);
    const char *ec = c != NULL ? member_sig_get(c, "$enclcls", "") : NULL;
    if (ec == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    const char *en = member_sig_get(c, "$enclname", ""), *ed = member_sig_get(c, "$encldesc", "");
    void *arr = new_object_array(3); void **el = (void **)((char *)arr + 8);
    el[0] = make_class_object(ec); el[1] = en != NULL ? (void *)strdup(en) : NULL; el[2] = ed != NULL ? (void *)strdup(ed) : NULL;
    frame->result = arr; frame->has_result = 1;
}

/* Method.getExceptionTypes: the Exceptions attribute, kept ';' separated under "$exc:name". */
static void set_exception_types(void **flds, const char *rcls, const char *cls, const char *name, const char *desc) {
    int fi = nabu_interp_field_index(rcls, "exceptionTypes");
    char key[300]; snprintf(key, sizeof key, "$exc:%s", name);
    const char *nm = fi >= 0 ? member_sig_get(cls, key, desc) : NULL;
    if (nm == NULL) return;
    int cnt = 0; for (const char *q = nm; *q; q++) if (*q == ';') cnt++;
    void *arr = new_object_array(cnt); void **el = (void **)((char *)arr + 8);
    const char *q = nm;
    for (int i = 0; i < cnt; i++) {
        const char *e = strchr(q, ';');
        char one[300]; size_t l = (size_t)(e - q); if (l >= sizeof one) l = sizeof one - 1; memcpy(one, q, l); one[l] = 0;
        el[i] = make_class_object(one); q = e + 1;
    }
    nabu_interp_tag_array(arr, "[Ljava/lang/Class;");
    flds[fi] = arr;
}

static void fill_executable(void **flds, const char *cls, const char *desc, int access, int is_method) {
    int fi_params = nabu_interp_field_index(cls, "parameterTypes");
    int fi_exc = nabu_interp_field_index(cls, "exceptionTypes");
    int fi_mod = nabu_interp_field_index(cls, "modifiers");
    if (fi_params >= 0) flds[fi_params] = desc_param_classes(desc);
    if (fi_exc >= 0) flds[fi_exc] = new_object_array(0);
    if (fi_mod >= 0) flds[fi_mod] = (void *)(intptr_t)(access & 0xffff);
    if (is_method) {
        int fi_ret = nabu_interp_field_index(cls, "returnType");
        if (fi_ret >= 0) flds[fi_ret] = desc_return_class(desc);
    }
}

static void reflect_ensure_loaded(void *clsObj);
static void native_class_getDeclaredMethods(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    reflect_ensure_loaded(args != NULL ? args[0] : NULL);
    const char *clsname = class_handle_name(args != NULL ? args[0] : NULL);
    if (clsname == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", clsname);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    /* ensure Method.class loaded for field indices */
    { static int jdk_loaded_2; if (!jdk_loaded_2) { jdk_loaded_2 = 1; nabu_classfile_load(nabu_dev_path("jdkclasses/classes/java/lang/reflect/Method.class")); } }   /* once: every call re-parsed the class and leaked it */
    /* collect methods */
    /* count */
    int cnt = nabu_interp_methods_for_class(internal, NULL, 10000);
    /* allocate array: 8 + cnt * sizeof(void*) */
    void *arr = interp_array_alloc(8 + (size_t)(cnt > 0 ? cnt : 1) * sizeof(void *), 1);
    if (arr != NULL) *(int *)arr = cnt;
    void **elems = (void **)((char *)arr + 8);
    int i = 0;
    /* field indices */
    int fi_clazz = nabu_interp_field_index("java/lang/reflect/Method", "clazz");
    int fi_name = nabu_interp_field_index("java/lang/reflect/Method", "name");
    int fi_modifiers = nabu_interp_field_index("java/lang/reflect/Method", "modifiers");
    int fi_slot = nabu_interp_field_index("java/lang/reflect/Method", "slot");
    int fc = nabu_interp_field_count("java/lang/reflect/Method");
    /* collect */
    nabu_interp_method_t **ms = (nabu_interp_method_t **)malloc(sizeof(nabu_interp_method_t *) * (cnt > 0 ? cnt : 1));
    nabu_interp_methods_for_class(internal, ms, cnt > 0 ? cnt : 1);
    for (int mi = 0; mi < cnt && i < cnt; mi++) {
        nabu_interp_method_t *m = ms[mi];
        if (m == NULL) continue;
        if (strcmp(m->name, "<init>") == 0 || strcmp(m->name, "<clinit>") == 0) continue;
        /* allocate Method object */
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj == NULL) continue;
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/Method", "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        void **fields = (void **)((char *)obj + sizeof(nabu_object));
        if (fi_clazz >= 0) fields[fi_clazz] = make_class_object(clsname); /* Class object */
        if (fi_name >= 0) fields[fi_name] = (void *)strdup(m->name);
        if (fi_slot >= 0) fields[fi_slot] = (void *)(intptr_t)0;
        desc_ctx_cls = m->class_name;
        fill_executable(fields, "java/lang/reflect/Method", m->desc, m->access, 1);
        desc_ctx_cls = NULL;
        set_member_signature(fields, "java/lang/reflect/Method", m->class_name, m->name, m->desc);
        set_exception_types(fields, "java/lang/reflect/Method", m->class_name, m->name, m->desc);
        (void)fi_modifiers;
        nabu_register_method_info(obj, m->class_name, m->name, m->desc);
        elems[i++] = obj;
    }
    if (arr != NULL) *(int *)arr = i; /* constructors and the class initializer are not methods */
    frame->result = arr;
    frame->has_result = 1;
}

static void native_class_getDeclaredConstructors(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_class_getDeclaredFields(nabu_interp_frame_t *frame, void **args, int nargs);

/* ---- Reflection by name: getDeclaredMethod/Constructor/Field and the public variants ---- */

/* Class names are equal whether a '/' or a '.' separates the packages (ldc gives one form, a descriptor the other). */
static int class_names_equal(const char *a, const char *b) {
    for (; *a && *b; a++, b++) {
        char x = *a == '/' ? '.' : *a, y = *b == '/' ? '.' : *b;
        if (x != y) return 0;
    }
    return *a == *b;
}

static int param_types_match(void *exe, const char *exe_cls, void *wantArr) {
    int fi = nabu_interp_field_index(exe_cls, "parameterTypes");
    int want_n = wantArr != NULL ? *(int *)wantArr : 0;
    void **want = wantArr != NULL ? (void **)((char *)wantArr + 8) : NULL;
    void *have = NULL;
    if (fi >= 0) have = ((void **)((char *)exe + sizeof(nabu_object)))[fi];
    int have_n = have != NULL ? *(int *)have : 0;
    if (have_n != want_n) return 0;
    void **hv = have != NULL ? (void **)((char *)have + 8) : NULL;
    for (int i = 0; i < want_n; i++) {
        const char *a = class_handle_name(hv[i]);
        const char *b = class_handle_name(want[i]);
        if (a == NULL || b == NULL || !class_names_equal(a, b)) return 0;
    }
    return 1;
}

/* Class.getEnclosingMethod / getEnclosingConstructor: the Method or Constructor of the enclosing class with the name and descriptor of the
 * EnclosingMethod attribute, matched by those and not by the parameter Class objects (null when there is none). */
static void enclosing_member(nabu_interp_frame_t *frame, void **args, int nargs, int ctor) {
    frame->result = NULL; frame->has_result = 1;
    char b[300]; const char *c = internal_class_arg(args, nargs, b, sizeof b);
    if (c == NULL) return;
    if (member_sig_get(c, "$enclcls", "") == NULL) nabu_classfile_load_class(c);
    const char *ec = member_sig_get(c, "$enclcls", ""), *en = member_sig_get(c, "$enclname", ""), *ed = member_sig_get(c, "$encldesc", "");
    if (ec == NULL || en == NULL || ed == NULL || (strcmp(en, "<init>") == 0) != ctor || strcmp(en, "<clinit>") == 0) return;
    nabu_interp_frame_t tmp; memset(&tmp, 0, sizeof tmp);
    void *targs[1] = { make_class_object(ec) };
    if (ctor) native_class_getDeclaredConstructors(&tmp, targs, 1); else native_class_getDeclaredMethods(&tmp, targs, 1);
    void *arr = tmp.result;
    int n = arr != NULL ? *(int *)arr : 0;
    void **el = arr != NULL ? (void **)((char *)arr + 8) : NULL;
    for (int i = 0; i < n; i++) {
        const char *name = ctor ? "<init>" : NULL, *desc = NULL;
        if (ctor) { nabu_constructor_info_t *ci = nabu_lookup_ctor_info(el[i]); if (ci) desc = ci->desc; }
        else { nabu_method_info_t *mi = nabu_lookup_method_info(el[i]); if (mi) { name = mi->name; desc = mi->desc; } }
        if (name != NULL && desc != NULL && strcmp(name, en) == 0 && strcmp(desc, ed) == 0) { frame->result = el[i]; return; }
    }
}
static void native_class_getEnclosingMethod(nabu_interp_frame_t *frame, void **args, int nargs) { enclosing_member(frame, args, nargs, 0); }
static void native_class_getEnclosingConstructor(nabu_interp_frame_t *frame, void **args, int nargs) { enclosing_member(frame, args, nargs, 1); }

/* The Method object (the one getDeclaredMethods gives) of a class, or of a superclass or interface it inherits it from, by name and descriptor: what
 * a Proxy hands its InvocationHandler. Cached, as every call through a proxy asks. */
typedef struct { char *key; void *obj; } method_obj_cache_t;
static method_obj_cache_t *method_obj_cache = NULL; static size_t method_obj_cache_cap = 0, method_obj_cache_n = 0;
static void *method_object_in(const char *cls, const char *name, const char *desc, int depth) {
    if (cls == NULL || depth > 40) return NULL;
    nabu_classfile_load_class(cls);
    nabu_interp_frame_t tmp; memset(&tmp, 0, sizeof tmp);
    void *targs[1] = { make_class_object(cls) };
    native_class_getDeclaredMethods(&tmp, targs, 1);
    void *arr = tmp.result; int n = arr != NULL ? *(int *)arr : 0; void **el = arr != NULL ? (void **)((char *)arr + 8) : NULL;
    for (int i = 0; i < n; i++) {
        nabu_method_info_t *mi = nabu_lookup_method_info(el[i]);
        if (mi != NULL && strcmp(mi->name, name) == 0 && strcmp(mi->desc, desc) == 0) return el[i];
    }
    int ic = nabu_get_interface_count(cls); char **ifs = ic > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < ic; i++) { void *r = method_object_in(ifs[i], name, desc, depth + 1); if (r != NULL) return r; }
    return method_object_in(nabu_class_super_name(cls), name, desc, depth + 1);
}
void *nabu_reflect_method_object(const char *cls, const char *name, const char *desc) {
    if (cls == NULL || name == NULL || desc == NULL) return NULL;
    char *key = member_sig_key(cls, name, desc);
    if (method_obj_cache_cap != 0) {
        size_t k = member_sig_hash(key) & (method_obj_cache_cap - 1);
        while (method_obj_cache[k].key) { if (strcmp(method_obj_cache[k].key, key) == 0) { void *o = method_obj_cache[k].obj; free(key); return o; } k = (k + 1) & (method_obj_cache_cap - 1); }
    }
    void *o = method_object_in(cls, name, desc, 0);
    if (o == NULL) { free(key); return NULL; }
    if ((method_obj_cache_n + 1) * 2 > method_obj_cache_cap) {
        size_t nc = method_obj_cache_cap ? method_obj_cache_cap * 2 : 256; method_obj_cache_t *nt = (method_obj_cache_t *)calloc(nc, sizeof *nt);
        for (size_t i = 0; i < method_obj_cache_cap; i++) if (method_obj_cache[i].key) { size_t k = member_sig_hash(method_obj_cache[i].key) & (nc - 1); while (nt[k].key) k = (k + 1) & (nc - 1); nt[k] = method_obj_cache[i]; }
        free(method_obj_cache); method_obj_cache = nt; method_obj_cache_cap = nc;
    }
    size_t k = member_sig_hash(key) & (method_obj_cache_cap - 1);
    while (method_obj_cache[k].key) k = (k + 1) & (method_obj_cache_cap - 1);
    method_obj_cache[k].key = key; method_obj_cache[k].obj = o; method_obj_cache_n++;
    return o;
}

/* The Method, Constructor or Field of a class by name and parameter types, or NULL. kind: 0 method, 1 constructor,
 * 2 field. public_only: the getMethod/getConstructor/getField variants. */
static void *reflect_find(void *clsObj, int kind, const char *name, void *types, int public_only) {
    nabu_interp_frame_t tmp;
    memset(&tmp, 0, sizeof(tmp));
    void *targs[1] = { clsObj };
    if (kind == 0) native_class_getDeclaredMethods(&tmp, targs, 1);
    else if (kind == 1) native_class_getDeclaredConstructors(&tmp, targs, 1);
    else native_class_getDeclaredFields(&tmp, targs, 1);
    void *arr = tmp.result;
    int n = arr != NULL ? *(int *)arr : 0;
    void **elems = arr != NULL ? (void **)((char *)arr + 8) : NULL;
    const char *exe_cls = kind == 0 ? "java/lang/reflect/Method" : kind == 1 ? "java/lang/reflect/Constructor" : "java/lang/reflect/Field";
    int fi_name = nabu_interp_field_index(exe_cls, "name");
    int fi_mod = nabu_interp_field_index(exe_cls, "modifiers");
    for (int i = 0; i < n; i++) {
        void *e = elems[i];
        void **flds = (void **)((char *)e + sizeof(nabu_object));
        if (kind != 1) {
            const char *en = fi_name >= 0 ? (const char *)flds[fi_name] : NULL;
            if (name == NULL || en == NULL || strcmp(en, name) != 0) continue;
        }
        if (kind != 2 && !param_types_match(e, exe_cls, types)) continue;
        if (public_only && fi_mod >= 0 && !(((int)(intptr_t)flds[fi_mod]) & 0x0001)) continue;
        return e;
    }
    return NULL;
}

/* getMethod and getField also see what a class inherits: its superclasses first, then the interfaces. */
static void *reflect_find_inherited(const char *internal, int kind, const char *name, void *types, int depth) {
    if (internal == NULL || depth > 32) return NULL;
    nabu_classfile_load_class(internal);
    nabu_hier_t *h = hier_find(internal);
    if (h == NULL) return NULL;
    char dotted[256];
    if (h->super_name != NULL) {
        snprintf(dotted, sizeof(dotted), "%s", h->super_name);
        for (char *q = dotted; *q; q++) if (*q == '/') *q = '.';
        void *r = reflect_find(make_class_object(dotted), kind, name, types, 1);
        if (r == NULL) r = reflect_find_inherited(h->super_name, kind, name, types, depth + 1);
        if (r != NULL) return r;
    }
    for (int i = 0; i < h->iface_count; i++) {
        if (h->ifaces[i] == NULL) continue;
        snprintf(dotted, sizeof(dotted), "%s", h->ifaces[i]);
        for (char *q = dotted; *q; q++) if (*q == '/') *q = '.';
        void *r = reflect_find(make_class_object(dotted), kind, name, types, 1);
        if (r == NULL) r = reflect_find_inherited(h->ifaces[i], kind, name, types, depth + 1);
        if (r != NULL) return r;
    }
    return NULL;
}

/* A class that the program only names (Box.class) is not loaded yet: its methods, fields and constructors are found by name. */
static void reflect_ensure_loaded(void *clsObj) {
    const char *cn = class_handle_name(clsObj);
    if (cn == NULL || cn[0] == '[') return;
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", cn);
    for (char *q = internal; *q; q++) if (*q == '.') *q = '/';
    nabu_classfile_load_class(internal);
}

static void reflect_lookup(nabu_interp_frame_t *frame, void **args, int nargs, int kind, int public_only) {
    void *clsObj = args != NULL ? args[0] : NULL;
    reflect_ensure_loaded(clsObj);
    const char *name = (kind != 1 && nargs > 1) ? (const char *)args[1] : NULL;
    void *types = NULL;
    if (kind == 0) types = nargs > 2 ? args[2] : NULL;
    else if (kind == 1) types = nargs > 1 ? args[1] : NULL;
    void *e = reflect_find(clsObj, kind, name, types, public_only);
    if (e == NULL && public_only && kind != 1) {
        const char *cn = class_handle_name(clsObj);
        if (cn != NULL) {
            char internal[256];
            snprintf(internal, sizeof(internal), "%s", cn);
            for (char *q = internal; *q; q++) if (*q == '.') *q = '/';
            e = reflect_find_inherited(internal, kind, name, types, 0);
        }
    }
    if (e != NULL) {
        frame->result = e;
        frame->has_result = 1;
        return;
    }
    {   /* the message of the JVM: the field name, or Class.name(parameter types) */
        char msg[600]; const char *cn = class_handle_name(clsObj);
        if (kind == 2) snprintf(msg, sizeof msg, "%s", name != NULL ? name : "");
        else {
            int n = types != NULL ? *(int *)types : 0; size_t o = (size_t)snprintf(msg, sizeof msg, "%s.%s(", cn != NULL ? cn : "?", kind == 1 ? "<init>" : (name != NULL ? name : "?"));
            void **el = types != NULL ? (void **)((char *)types + 8) : NULL;
            for (int i = 0; i < n && o < sizeof msg - 80; i++) { const char *pn = class_handle_name(el[i]); o += (size_t)snprintf(msg + o, sizeof msg - o, "%s%s", i ? ", " : "", pn != NULL ? pn : "?"); }
            snprintf(msg + o, sizeof msg - o, ")");
            for (char *q = msg; *q; q++) if (*q == '/') *q = '.';
        }
        nabu_interp_throw_msg(kind == 2 ? "java/lang/NoSuchFieldException" : "java/lang/NoSuchMethodException", "java/lang/ReflectiveOperationException", msg);
    }
    frame->result = NULL;
    frame->has_result = 1;
}

static void native_class_getDeclaredMethod(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 0, 0); }
static void native_class_getMethod(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 0, 1); }
static void native_class_getDeclaredConstructor(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 1, 0); }
static void native_class_getConstructor(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 1, 1); }
static void native_class_getDeclaredField(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 2, 0); }
static void native_class_getField(nabu_interp_frame_t *f, void **a, int n) { reflect_lookup(f, a, n, 2, 1); }

/* Boxing by descriptor character: a boolean or char becomes a tagged box, the other primitives stay raw (see
 * nabu_interpreter.h); unboxing strips the tag from a primitive parameter. */
static void *box_by_desc(char d, void *raw) {
    if (d == 'Z') return nabu_box_bool(raw != NULL);
    if (d == 'C') return nabu_box_char((int)(intptr_t)raw);
    if (d == 'F') { int bits = (int)(intptr_t)raw; float fl; memcpy(&fl, &bits, sizeof fl); return nabu_interp_box_float(fl); }
    if (d == 'D') { int64_t bits = (int64_t)(intptr_t)raw; double dv; memcpy(&dv, &bits, sizeof dv); return nabu_interp_box_double(dv); }
    if (d == 'J') return nabu_interp_box_long((int64_t)(intptr_t)raw);
    if (d == 'I') return nabu_interp_box_int((int32_t)(intptr_t)raw);
    if (d == 'S' || d == 'B') return raw == NULL ? nabu_box_zero(0) : raw;   /* 0 is the null pointer: a tagged zero */
    return raw;
}

static int widen_ok(char from, char to);
static void field_illegal(nabu_interp_frame_t *frame);
static int prim_as_number(char kind, void *v, int64_t *iv, double *dv);
static void *number_as_prim(char to, int is_f, int64_t iv, double dv);
static void *unbox_by_desc(char d, void *v) {
    if (d == 'F' || d == 'D' || d == 'J') {   /* a boxed number is widened into the field (Integer into a long or double field, Float into a double) */
        char k; int64_t bits;
        if (nabu_interp_heap_box(v, &k, &bits)) {
            if (k == d) return (void *)(intptr_t)bits;
            int64_t iv = 0; double dv = 0; int is_f = prim_as_number(k, (void *)(intptr_t)bits, &iv, &dv);
            return number_as_prim(d, is_f, iv, dv);
        }
        if (d != 'J' && nabu_box_kind(v) != 1 && nabu_box_kind(v) != 2) { int64_t iv = (int64_t)(int32_t)(intptr_t)nabu_unbox(v); return number_as_prim(d, 0, iv, 0); }
    }
    return (d == 'L' || d == '[' || d == 0) ? v : nabu_unbox(v);
}

/* The descriptor character of parameter i (0-based) of a method descriptor: a primitive letter, 'L' or '['. */
static char desc_param_char(const char *desc, int i) {
    const char *p = desc ? strchr(desc, '(') : NULL;
    if (p == NULL) return 0;
    p++;
    for (int k = 0; *p && *p != ')'; k++) {
        char c = *p;
        if (k == i) return c;
        while (*p == '[') p++;
        if (*p == 'L') { while (*p && *p != ';') p++; }
        if (*p) p++;
    }
    return 0;
}

static char desc_return_char(const char *desc) {
    const char *p = desc ? strchr(desc, ')') : NULL;
    return p ? p[1] : 0;
}

static void native_method_invoke(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *methodObj = (args != NULL) ? args[0] : NULL;
    void *target = (nargs > 1) ? args[1] : NULL;
    /* args[2] is Object[] */
    void **argArray = (nargs > 2 && args[2] != NULL) ? (void **)((char *)args[2] + 8) : NULL;
    int argc = (nargs > 2 && args[2] != NULL) ? *(int *)args[2] : 0;
    nabu_method_info_t *info = nabu_lookup_method_info(methodObj);
    if (info == NULL) {
        fprintf(stderr, "method.invoke: unknown method object %p\n", methodObj);
        frame->result = NULL; frame->has_result = 1; return;
    }

    /* count params from desc */
    int pcnt = 0;
    const char *p = strchr(info->desc, '(');
    if (p) {
        p++;
        while (*p != ')') {
            if (*p == 'L') { while (*p != ';') p++; p++; }
            else if (*p == '[') { while (*p == '[') p++; if (*p == 'L') { while (*p != ';') p++; p++; } else p++; }
            else p++;
            pcnt++;
        }
    }
    /* build args: if instance method (not static), prepend target */
    /* We don't know static vs instance; assume instance if target != NULL and method not static. Use target always as first arg if target != NULL and pcnt matches. */
    /* Determine if desc has 'this' already? desc is the method desc (params only, no this). For instance, add 'this'. */
    /* Heuristic: if target != NULL, treat as instance method: total = pcnt + 1 */
    nabu_interp_method_t *callee = nabu_interp_find_method(info->cls, info->name, info->desc);
    int isInstance = callee != NULL ? !(callee->access & 0x0008) : (target != NULL);
    int total = isInstance ? pcnt + 1 : pcnt;
    void **cargs = (void **)malloc(sizeof(void *) * (total > 0 ? total : 1));
    int idx = 0;
    if (isInstance) cargs[idx++] = target;
    for (int i = 0; i < pcnt && i < argc; i++) {
        cargs[idx++] = argArray ? unbox_by_desc(desc_param_char(info->desc, i), argArray[i]) : NULL;
    }
    /* for remaining params not in array, pass 0/null */
    while (idx < total) cargs[idx++] = NULL;
    /* find method */
    nabu_interp_method_t *m = nabu_interp_find_method(info->cls, info->name, info->desc);
    if (isInstance && target != NULL && m != NULL && !nabu_is_proxy(target) && !(m->access & 0x0002) && strcmp(info->name, "<init>") != 0) {
        /* a virtual call: the class of the target decides (Executable.getAnnotatedReceiverType invoked on a Constructor is the override of Constructor) */
        const char *rt = (uintptr_t)target >= 0x100000000ull && (uintptr_t)target < NABU_PTR_LIMIT ? nabu_compiled_type_name(target) : NULL;
        if (rt != NULL && strcmp(rt, info->cls) != 0) {
            nabu_interp_method_t *vm = nabu_interp_resolve_in_hierarchy(rt, info->name, info->desc, 0);
            if (vm != NULL && (vm->code != NULL || vm->is_native)) m = vm;
        }
    }
    if (m != NULL && !m->is_native && m->class_name != NULL) {
        /* a native registered for the method wins over the JDK's bytecode (Lookup.defineClass, ...): the same rule as for a direct call */
        static pmap_t native_for_bytecode;   /* method -> its native (made once), or the method itself when it has none */
        nabu_interp_method_t *cached = (nabu_interp_method_t *)pmap_get(&native_for_bytecode, m);
        if (cached == NULL) {
            void *nf0 = nabu_find_native(m->class_name, m->name, m->desc);
            cached = m;
            if (nf0 != NULL) {
                nabu_interp_method_t *nm0 = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                nm0->class_name = strdup(m->class_name); nm0->name = strdup(m->name); nm0->desc = strdup(m->desc);
                nm0->is_native = 1; nm0->native_fn = nf0; nm0->max_locals = 8; nm0->max_stack = 8;
                cached = nm0;
            }
            pmap_put(&native_for_bytecode, m, cached);
        }
        m = cached;
    }
    void *r = NULL;
    if (target != NULL && isInstance && nabu_is_proxy(target) && (m == NULL || (m->code == NULL && !m->is_native))) {
        /* Method.invoke on a Proxy: its InvocationHandler answers (annotations are Proxies) */
        void *handler = nabu_proxy_handler(target);
        const char *hcls = handler != NULL ? nabu_compiled_type_name(handler) : NULL;
        const char *idesc = "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;";
        nabu_interp_method_t *hm = hcls != NULL ? nabu_interp_find_method(hcls, "invoke", idesc) : NULL;
        void *hargs[4] = { handler, target, methodObj, args != NULL && nargs > 2 ? args[2] : NULL };
        void *hr = NULL;
        if (hm != NULL) hr = nabu_interp_invoke(hm, hargs, 4);
        else {
            void *nf = hcls != NULL ? nabu_find_native(hcls, "invoke", idesc) : NULL;
            if (nf != NULL) {
                nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                nm->class_name = strdup(hcls); nm->name = strdup("invoke"); nm->desc = strdup(idesc); nm->is_native = 1; nm->native_fn = nf; nm->max_locals = 8; nm->max_stack = 8;
                hr = nabu_interp_invoke(nm, hargs, 4);
            }
        }
        free(cargs);
        frame->result = hr; frame->has_result = 1; return;
    }
    if (m != NULL) {
        r = nabu_interp_invoke(m, cargs, total);
    } else {
        void *nf = nabu_find_native(info->cls, info->name, info->desc);
        if (nf != NULL) {
            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
            nm->class_name = strdup(info->cls);
            nm->name = strdup(info->name);
            nm->desc = strdup(info->desc);
            nm->is_native = 1;
            nm->native_fn = nf;
            nm->max_locals = 8; nm->max_stack = 8;
            r = nabu_interp_invoke(nm, cargs, total);
        } else {
            fprintf(stderr, "method.invoke: not found %s.%s%s\n", info->cls, info->name, info->desc);
        }
    }
    free(cargs);
    nabu_interp_wrap_invocation_target();
    frame->result = box_by_desc(desc_return_char(info->desc), r);
    frame->has_result = 1;
}

static void native_class_getDeclaredConstructors(nabu_interp_frame_t *frame, void **args, int nargs) {
    reflect_ensure_loaded(args != NULL ? args[0] : NULL);
    (void)nargs;
    const char *clsname = class_handle_name(args != NULL ? args[0] : NULL);
    if (clsname == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", clsname);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    { static int jdk_loaded_3; if (!jdk_loaded_3) { jdk_loaded_3 = 1; nabu_classfile_load(nabu_dev_path("jdkclasses/classes/java/lang/reflect/Constructor.class")); } }   /* once: every call re-parsed the class and leaked it */
    /* collect <init> methods */
    int cnt = 0;
    nabu_interp_method_t **all = NULL;
    int total_methods = nabu_interp_methods_for_class(internal, NULL, 10000);
    if (total_methods > 0) {
        all = (nabu_interp_method_t **)malloc(sizeof(nabu_interp_method_t *) * total_methods);
        nabu_interp_methods_for_class(internal, all, total_methods);
    }
    for (int i = 0; i < total_methods; i++) {
        if (all[i] && all[i]->name && strcmp(all[i]->name, "<init>") == 0) cnt++;
    }
    void *arr = interp_array_alloc(8 + (size_t)(cnt > 0 ? cnt : 1) * sizeof(void *), 1);
    if (arr != NULL) *(int *)arr = cnt;
    void **elems = (void **)((char *)arr + 8);
    int fi_clazz = nabu_interp_field_index("java/lang/reflect/Constructor", "clazz");
    int fc = nabu_interp_field_count("java/lang/reflect/Constructor");
    int idx = 0;
    for (int i = 0; i < total_methods && idx < cnt; i++) {
        nabu_interp_method_t *m = all[i];
        if (m == NULL || m->name == NULL || strcmp(m->name, "<init>") != 0) continue;
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj == NULL) continue;
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/Constructor", "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        void **fields = (void **)((char *)obj + sizeof(nabu_object));
        if (fi_clazz >= 0) fields[fi_clazz] = make_class_object(clsname);
        desc_ctx_cls = m->class_name;
        fill_executable(fields, "java/lang/reflect/Constructor", m->desc, m->access, 0);
        desc_ctx_cls = NULL;
        set_member_signature(fields, "java/lang/reflect/Constructor", m->class_name, m->name, m->desc);
        set_exception_types(fields, "java/lang/reflect/Constructor", m->class_name, m->name, m->desc);
        nabu_register_ctor_info(obj, m->class_name, m->desc);
        elems[idx++] = obj;
    }
    if (all) free(all);
    frame->result = arr;
    frame->has_result = 1;
}

static void native_constructor_newInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *ctorObj = (args != NULL) ? args[0] : NULL;
    void **argArray = (nargs > 1 && args[1] != NULL) ? (void **)((char *)args[1] + 8) : NULL;
    int argc = (nargs > 1 && args[1] != NULL) ? *(int *)args[1] : 0;
    nabu_constructor_info_t *info = nabu_lookup_ctor_info(ctorObj);
    if (info == NULL) {
        fprintf(stderr, "constructor.newInstance: unknown ctor %p\n", ctorObj);
        frame->result = NULL; frame->has_result = 1; return;
    }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", info->cls);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    /* create instance */
    int fc = nabu_interp_field_count(internal);
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj != NULL) {
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        /* invoke <init> */
        nabu_interp_method_t *m = nabu_interp_find_method(info->init_cls != NULL ? info->init_cls : internal, "<init>", info->desc);
        if (strcmp(internal, "java/lang/String") == 0) { nabu_interp_method_t *sm = nabu_interp_resolve_in_hierarchy(internal, "<init>", info->desc, 0); if (sm != NULL) m = sm; }   /* the native constructor, not the JDK's bytecode */
        if (m != NULL) {
            void **cargs = (void **)malloc(sizeof(void *) * (argc + 1));
            cargs[0] = obj;
            for (int i = 0; i < argc; i++) cargs[i + 1] = argArray ? unbox_by_desc(desc_param_char(info->desc, i), argArray[i]) : NULL;
            void *made = nabu_interp_invoke(m, cargs, argc + 1);
            free(cargs);
            /* a String is a C string here: its constructors make the text, they do not fill the object */
            if (strcmp(internal, "java/lang/String") == 0 && made != NULL) obj = made;
            nabu_interp_wrap_invocation_target();
        }
    }
    frame->result = obj;
    frame->has_result = 1;
}

/* ---- Serialization ---- */
static int class_implements(const char *cls, const char *iface, int depth) {
    if (cls == NULL || depth > 40) return 0;
    if (strcmp(cls, iface) == 0) return 1;
    int n = nabu_get_interface_count(cls);
    if (n == 0 && nabu_class_super_name(cls) == NULL) { nabu_classfile_load_class(cls); n = nabu_get_interface_count(cls); }
    char **ifs = n > 0 ? nabu_get_interfaces(cls) : NULL;
    for (int i = 0; ifs != NULL && i < n; i++) if (class_implements(ifs[i], iface, depth + 1)) return 1;
    return class_implements(nabu_class_super_name(cls), iface, depth + 1);
}
/* ReflectionFactory.newConstructorForSerialization: makes the object and runs the no-argument constructor of the first superclass that
 * is not Serializable (the VM does this with a generated accessor). */
static void native_serialization_constructor(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = NULL; frame->has_result = 1;
    char b[300]; const char *cls = nargs > 1 ? internal_class_arg(args + 1, 1, b, sizeof b) : NULL;
    if (cls == NULL) return;
    const char *sup = cls;
    while (sup != NULL && class_implements(sup, "java/io/Serializable", 0)) sup = nabu_class_super_name(sup);
    if (sup == NULL) return;
    nabu_interp_method_t *m = nabu_interp_find_method(sup, "<init>", "()V");
    if (strcmp(sup, "java/lang/Object") != 0 && (m == NULL || (m->access & 0x0002) != 0)) return;
    int fc = nabu_interp_field_count("java/lang/reflect/Constructor");
    int fi_clazz = nabu_interp_field_index("java/lang/reflect/Constructor", "clazz");
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj == NULL) return;
    ((nabu_object *)obj)->type = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/Constructor", "java/lang/Object", 0, NULL, NULL);
    void **fields = (void **)((char *)obj + sizeof(nabu_object));
    if (fi_clazz >= 0) fields[fi_clazz] = make_class_object(cls);
    fill_executable(fields, "java/lang/reflect/Constructor", "()V", 0x0001, 0);
    nabu_register_ctor_info(obj, cls, "()V");
    nabu_lookup_ctor_info(obj)->init_cls = strdup(sup);
    frame->result = obj;
}
/* The boxes that are raw values cannot be filled in field by field: the object that was read is replaced by the value
 * (ObjectStreamClass's readResolve). */
static int is_raw_box_class(const char *cls) {
    return cls != NULL && (strcmp(cls, "java/lang/Integer") == 0 || strcmp(cls, "java/lang/Short") == 0 || strcmp(cls, "java/lang/Byte") == 0
        || strcmp(cls, "java/lang/Boolean") == 0 || strcmp(cls, "java/lang/Character") == 0);
}
static void *osc_field(void *osc, const char *name) {
    int fi = nabu_interp_field_index("java/io/ObjectStreamClass", name);
    return osc != NULL && fi >= 0 ? ((void **)((char *)osc + sizeof(nabu_object)))[fi] : NULL;
}
static const char *osc_class(void *osc, char *buf, size_t n) {
    void *a[1] = { osc_field(osc, "cl") };
    return a[0] != NULL ? internal_class_arg(a, 1, buf, n) : NULL;
}
static void native_osc_hasReadResolveMethod(nabu_interp_frame_t *frame, void **args, int nargs) {
    char b[300];
    frame->result = (void *)(intptr_t)(nargs > 0 && (is_raw_box_class(osc_class(args[0], b, sizeof b)) || osc_field(args[0], "readResolveMethod") != NULL));
    frame->has_result = 1;
}
static void native_osc_invokeReadResolve(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 1 ? args[1] : NULL; frame->has_result = 1;
    if (nargs < 2 || args[1] == NULL) return;
    char b[300]; const char *cls = osc_class(args[0], b, sizeof b);
    if (is_raw_box_class(cls)) {
        int fi = nabu_interp_field_index(cls, "value");
        int v = (int)(intptr_t)((void **)((char *)args[1] + sizeof(nabu_object)))[fi >= 0 ? fi : 0];
        frame->result = strcmp(cls, "java/lang/Boolean") == 0 ? nabu_box_bool(v) : strcmp(cls, "java/lang/Character") == 0 ? nabu_box_char(v)
            : strcmp(cls, "java/lang/Byte") == 0 ? nabu_box_byte(v) : strcmp(cls, "java/lang/Short") == 0 ? nabu_box_short(v)
            : nabu_interp_box_int(v);
        return;
    }
    nabu_method_info_t *mi = nabu_lookup_method_info(osc_field(args[0], "readResolveMethod"));
    nabu_interp_method_t *m = mi != NULL ? nabu_interp_find_method(mi->cls, mi->name, mi->desc) : NULL;
    if (m != NULL) { void *a[1] = { args[1] }; frame->result = nabu_interp_invoke(m, a, 1); }
}

/* ---- StringBuilder buffer ---- */
/* The natives of StringBuilder keep the text as a C string in the extra slot of the object (and the capacity in the one after it) (see nabu_interp_field_count), a
 * collected string that the next change replaces. */
/* the slot of a StringBuilder or StringBuffer, NULL for any other value (a string, a number, another object) */
static void **sb_slot(void *obj) {
    static const char *builder_name, *buffer_name;
    static int builder_idx = -1, buffer_idx = -1;
    if (obj == NULL || (uintptr_t)obj < 0x100000000ull || (uintptr_t)obj >= NABU_PTR_LIMIT) return NULL;
    const char *tn = nabu_compiled_type_name(obj);
    if (tn == NULL) return NULL;
    if (tn == builder_name) return &((void **)((char *)obj + sizeof(nabu_object)))[builder_idx];
    if (tn == buffer_name) return &((void **)((char *)obj + sizeof(nabu_object)))[buffer_idx];
    if (strcmp(tn, "java/lang/StringBuilder") == 0) { builder_idx = field_count_plain(tn); builder_name = tn; return sb_slot(obj); }
    if (strcmp(tn, "java/lang/StringBuffer") == 0) { buffer_idx = field_count_plain(tn); buffer_name = tn; return sb_slot(obj); }
    return NULL;
}
static char *sb_get(void *obj) {
    void **slot = sb_slot(obj);
    return slot != NULL ? (char *)*slot : NULL;
}
static int u8_ascii(const char *s);
static int u16_count(const char *s);
/* The capacity of a builder as java counts it, in the slot after the buffer (0: not set yet, the default 16). It grows as in the JDK:
 * to the new length or to twice the old one plus 2, whichever is more. */
static int sb_cap_of(void **slot) { intptr_t c = (intptr_t)slot[1]; return c > 0 ? (int)c : 16; }
static void sb_grow_to(void **slot, int need) {
    int cap = sb_cap_of(slot);
    if (need > cap) { long n = (long)cap * 2 + 2; if (n < need) n = need; if (n > 2147483647L) n = 2147483647L; slot[1] = (void *)(intptr_t)n; }
    else if (slot[1] == NULL) slot[1] = (void *)(intptr_t)cap;
}
static void sb_set_capacity(void *obj, int cap) { void **slot = sb_slot(obj); if (slot != NULL) slot[1] = (void *)(intptr_t)(cap < 0 ? 0 : cap); }
static void sb_set(void *obj, const char *s) {
    void **slot = sb_slot(obj);
    if (slot != NULL) {
        const char *t = s ? s : "";
        *slot = interp_string_dup(t);
        sb_grow_to(slot, u8_ascii(t) ? (int)strlen(t) : u16_count(t));
    }
}

static void native_sb_init(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    if (obj) sb_set(obj, "");
    frame->has_result = 0;
}

static void native_sb_init_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    const char *s = (nargs > 1 && args[1]) ? (const char *)args[1] : "";
    if (obj) { sb_set_capacity(obj, 0); sb_set(obj, s); sb_set_capacity(obj, (u8_ascii(s) ? (int)strlen(s) : u16_count(s)) + 16); }
    frame->has_result = 0;
}

static void native_sb_append_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    const char *s = (nargs > 1 && args[1]) ? (const char *)args[1] : "null";
    char *cur = sb_get(obj);
    if (cur == NULL) { sb_set(obj, s); cur = sb_get(obj); }
    else {
        size_t len = strlen(cur) + strlen(s) + 1;
        char *nb = (char *)malloc(len);
        snprintf(nb, len, "%s%s", cur, s);
        sb_set(obj, nb);
        free(nb);
    }
    frame->result = obj;
    frame->has_result = 1;
}

static void native_sb_append_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    int v = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    char tmp[64]; snprintf(tmp, sizeof(tmp), "%d", v);
    /* reuse append_str logic */
    void *a[2] = { obj, (void *)tmp };
    native_sb_append_str(frame, a, 2);
}

static void native_sb_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    char *cur = sb_get(obj);
    frame->result = (void *)strdup(cur ? cur : "");
    frame->has_result = 1;
}

static void native_object_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    if (obj == NULL) { frame->result = (void *)strdup("null"); frame->has_result = 1; return; }
    if (nabu_box_kind(obj)) { char bb[8]; frame->result = (void *)strdup(nabu_box_text(obj, bb)); frame->has_result = 1; return; }
    { char *num = nabu_interp_number_text(obj); if (num != NULL) { frame->result = (void *)num; frame->has_result = 1; return; } }   /* a Long, Float or Double object */
    /* If it's a small integer, return its string representation. */
    if ((uintptr_t)obj < (1 << 20)) {
        char buf[64];
        snprintf(buf, sizeof(buf), "%d", (int)(intptr_t)obj);
        frame->result = (void *)strdup(buf);
        frame->has_result = 1;
        return;
    }
    if ((uintptr_t)obj == 0x570D007 || (uintptr_t)obj == 0x570D008) { frame->result = (void *)strdup((uintptr_t)obj == 0x570D007 ? "true" : "false"); frame->has_result = 1; return; }
    if ((uintptr_t)obj < 0x100000000ull || (uintptr_t)obj >= NABU_PTR_LIMIT) {   /* not a pointer: a raw number */
        char buf[64]; snprintf(buf, sizeof(buf), "%lld", (long long)(intptr_t)obj);
        frame->result = (void *)strdup(buf); frame->has_result = 1; return;
    }
    {   /* an array or an object: Name@hash, the hash its hashCode() */
        const char *tn = nabu_interp_array_desc(obj);
        if (tn == NULL) tn = nabu_compiled_type_name(obj);
        if (tn != NULL) {
            char buf[512]; snprintf(buf, sizeof buf, "%s@%x", tn, (unsigned)nabu_interp_hash_code(obj));
            for (char *q = buf; *q; q++) if (*q == '/') *q = '.';
            frame->result = (void *)strdup(buf); frame->has_result = 1; return;
        }
    }
    /* If it's a string (char*), return it. */
    const char *s = (const char *)obj;
    int printable = 1;
    for (int i = 0; i < 8 && s[i]; i++) if ((unsigned char)s[i] < 32) { printable = 0; break; }
    if (printable && s[0]) { frame->result = (void *)strdup(s); frame->has_result = 1; return; }
    char *cn = (char *)nabu_compiled_type_name(obj);
    char buf[256];
    snprintf(buf, sizeof(buf), "%s@%p", cn ? cn : "Object", obj);
    frame->result = (void *)strdup(buf);
    frame->has_result = 1;
}

/* Objects.toString(o): the toString() of the object's own class (Object.toString must not do this: super.toString() would loop). */
static void native_objects_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = (void *)nabu_interp_object_to_string(args != NULL ? args[0] : NULL);
    frame->has_result = 1;
}

static void native_string_valueOf_obj(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = (void *)nabu_interp_object_to_string(args != NULL ? args[0] : NULL);
    frame->has_result = 1;
}

static void native_integer_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int v = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    /* args[0] might be the int itself (static method) */
    char buf[64]; snprintf(buf, sizeof(buf), "%d", v);
    frame->result = (void *)strdup(buf);
    frame->has_result = 1;
}

static void native_identity_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = (args != NULL) ? args[0] : NULL;
    frame->has_result = 1;
}

static void native_box_bool(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = nabu_box_bool(args != NULL && (int)(intptr_t)args[0] != 0);
    frame->has_result = 1;
}

static void native_box_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = nabu_box_char(args != NULL ? (int)(intptr_t)args[0] : 0);
    frame->has_result = 1;
}

static void native_unbox(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = nabu_unbox(args != NULL ? args[0] : NULL);
    frame->has_result = 1;
}

static void native_identity_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = (args != NULL) ? args[0] : NULL;
    frame->has_result = 1;
}

/* ---- Jar files: the entries of a zip file (stored or deflated), read without a library ---- */

/* An inflater in the manner of puff.c (Mark Adler): small, no tables to build ahead. */
typedef struct {
    const unsigned char *in; size_t in_len, in_pos;
    unsigned char *out; size_t out_len, out_pos;
    unsigned bit_buf; int bit_cnt;
    int failed;
} nabu_infl;

typedef struct { short count[16]; short symbol[288]; } nabu_huff;

static int infl_bits(nabu_infl *s, int need) {
    int64_t val = s->bit_buf;
    while (s->bit_cnt < need) {
        if (s->in_pos >= s->in_len) { s->failed = 1; return 0; }
        val |= (int64_t)s->in[s->in_pos++] << s->bit_cnt;
        s->bit_cnt += 8;
    }
    s->bit_buf = (unsigned)(val >> need);
    s->bit_cnt -= need;
    return (int)(val & ((1L << need) - 1));
}

static int infl_construct(nabu_huff *h, const short *length, int n) {
    short offs[16];
    for (int len = 0; len <= 15; len++) h->count[len] = 0;
    for (int symbol = 0; symbol < n; symbol++) h->count[length[symbol]]++;
    if (h->count[0] == n) return 0;
    int left = 1;
    for (int len = 1; len <= 15; len++) {
        left <<= 1;
        left -= h->count[len];
        if (left < 0) return left;
    }
    offs[1] = 0;
    for (int len = 1; len < 15; len++) offs[len + 1] = (short)(offs[len] + h->count[len]);
    for (int symbol = 0; symbol < n; symbol++) {
        if (length[symbol] != 0) h->symbol[offs[length[symbol]]++] = (short)symbol;
    }
    return left;
}

static int infl_decode(nabu_infl *s, const nabu_huff *h) {
    int code = 0, first = 0, index = 0;
    for (int len = 1; len <= 15; len++) {
        code |= infl_bits(s, 1);
        if (s->failed) return -1;
        int count = h->count[len];
        if (code - count < first) return h->symbol[index + (code - first)];
        index += count;
        first += count;
        first <<= 1;
        code <<= 1;
    }
    return -1;
}

static int infl_codes(nabu_infl *s, const nabu_huff *lencode, const nabu_huff *distcode) {
    static const short lens[29] = {3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
                                   131, 163, 195, 227, 258};
    static const short lext[29] = {0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0};
    static const short dists[30] = {1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025,
                                    1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
    static const short dext[30] = {0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13};
    int symbol;
    do {
        symbol = infl_decode(s, lencode);
        if (symbol < 0 || s->failed) return -1;
        if (symbol < 256) {
            if (s->out_pos >= s->out_len) return -1;
            s->out[s->out_pos++] = (unsigned char)symbol;
        } else if (symbol > 256) {
            symbol -= 257;
            if (symbol >= 29) return -1;
            int len = lens[symbol] + infl_bits(s, lext[symbol]);
            symbol = infl_decode(s, distcode);
            if (symbol < 0 || symbol >= 30 || s->failed) return -1;
            size_t dist = (size_t)(dists[symbol] + infl_bits(s, dext[symbol]));
            if (dist > s->out_pos || s->out_pos + (size_t)len > s->out_len) return -1;
            while (len--) { s->out[s->out_pos] = s->out[s->out_pos - dist]; s->out_pos++; }
        }
    } while (symbol != 256);
    return 0;
}

/* Raw deflate data in, exactly out_len bytes out; 0 when it went well. */
static int nabu_inflate(const unsigned char *in, size_t in_len, unsigned char *out, size_t out_len) {
    nabu_infl s;
    memset(&s, 0, sizeof s);
    s.in = in; s.in_len = in_len; s.out = out; s.out_len = out_len;
    int last;
    do {
        last = infl_bits(&s, 1);
        int type = infl_bits(&s, 2);
        if (s.failed) return -1;
        if (type == 0) {
            s.bit_buf = 0; s.bit_cnt = 0;
            if (s.in_pos + 4 > s.in_len) return -1;
            unsigned len = s.in[s.in_pos] | (unsigned)s.in[s.in_pos + 1] << 8;
            s.in_pos += 4;
            if (s.in_pos + len > s.in_len || s.out_pos + len > s.out_len) return -1;
            memcpy(s.out + s.out_pos, s.in + s.in_pos, len);
            s.in_pos += len; s.out_pos += len;
        } else if (type == 1 || type == 2) {
            static nabu_huff lencode, distcode;
            nabu_huff lc, dc;
            short lengths[320];
            if (type == 1) {
                int sym = 0;
                for (; sym < 144; sym++) lengths[sym] = 8;
                for (; sym < 256; sym++) lengths[sym] = 9;
                for (; sym < 280; sym++) lengths[sym] = 7;
                for (; sym < 288; sym++) lengths[sym] = 8;
                infl_construct(&lc, lengths, 288);
                for (sym = 0; sym < 30; sym++) lengths[sym] = 5;
                infl_construct(&dc, lengths, 30);
            } else {
                static const short order[19] = {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};
                int nlen = infl_bits(&s, 5) + 257, ndist = infl_bits(&s, 5) + 1, ncode = infl_bits(&s, 4) + 4;
                if (s.failed || nlen > 286 || ndist > 30) return -1;
                int index;
                for (index = 0; index < ncode; index++) lengths[order[index]] = (short)infl_bits(&s, 3);
                for (; index < 19; index++) lengths[order[index]] = 0;
                if (infl_construct(&lc, lengths, 19) != 0) return -1;
                index = 0;
                while (index < nlen + ndist) {
                    int symbol = infl_decode(&s, &lc);
                    if (symbol < 0 || s.failed) return -1;
                    if (symbol < 16) {
                        lengths[index++] = (short)symbol;
                    } else {
                        int len = 0, rep;
                        if (symbol == 16) {
                            if (index == 0) return -1;
                            len = lengths[index - 1];
                            rep = 3 + infl_bits(&s, 2);
                        } else if (symbol == 17) {
                            rep = 3 + infl_bits(&s, 3);
                        } else {
                            rep = 11 + infl_bits(&s, 7);
                        }
                        if (index + rep > nlen + ndist) return -1;
                        while (rep--) lengths[index++] = (short)len;
                    }
                }
                if (lengths[256] == 0) return -1;
                infl_construct(&lc, lengths, nlen);
                infl_construct(&dc, lengths + nlen, ndist);
            }
            (void)lencode; (void)distcode;
            if (infl_codes(&s, &lc, &dc) != 0) return -1;
        } else {
            return -1;
        }
    } while (!last);
    return s.out_pos == s.out_len ? 0 : -1;
}

typedef struct { char *name; unsigned method; unsigned csize, usize, offset; } nabu_zip_entry;
typedef struct { char *path; nabu_zip_entry *entries; int count; int ok; int *index; size_t index_cap; } nabu_zip;   /* index: the entries by name in a hash (entry + 1) */
#define NABU_ZIP_CACHE 1024
static nabu_zip nabu_zip_cache[NABU_ZIP_CACHE];
static int nabu_zip_cached = 0;

static unsigned zip_u16(const unsigned char *p) { return p[0] | (unsigned)p[1] << 8; }
static unsigned zip_u32(const unsigned char *p) { return zip_u16(p) | (unsigned)zip_u16(p + 2) << 16; }

/* The central directory of a jar (read once), or NULL when it is no zip file. */
static nabu_zip *zip_open(const char *path) {
    for (int i = 0; i < nabu_zip_cached; i++) {
        if (strcmp(nabu_zip_cache[i].path, path) == 0) return nabu_zip_cache[i].ok ? &nabu_zip_cache[i] : NULL;
    }
    if (nabu_zip_cached >= NABU_ZIP_CACHE) return NULL;
    nabu_zip *z = &nabu_zip_cache[nabu_zip_cached++];
    memset(z, 0, sizeof *z);
    z->path = strdup(path);
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    fseek(f, 0, SEEK_END);
    int64_t size = ftell(f);
    int64_t tail = size < 65557 ? size : 65557;
    unsigned char *buf = (unsigned char *)malloc((size_t)tail);
    fseek(f, size - tail, SEEK_SET);
    if (buf == NULL || fread(buf, 1, (size_t)tail, f) != (size_t)tail) { fclose(f); free(buf); return NULL; }
    int64_t eocd = -1;
    for (int64_t i = tail - 22; i >= 0; i--) {
        if (buf[i] == 'P' && buf[i + 1] == 'K' && buf[i + 2] == 5 && buf[i + 3] == 6) { eocd = i; break; }
    }
    if (eocd < 0) { fclose(f); free(buf); return NULL; }
    int count = (int)zip_u16(buf + eocd + 10);
    unsigned cd_size = zip_u32(buf + eocd + 12), cd_offset = zip_u32(buf + eocd + 16);
    free(buf);
    unsigned char *cd = (unsigned char *)malloc(cd_size);
    fseek(f, (int64_t)cd_offset, SEEK_SET);
    if (cd == NULL || fread(cd, 1, cd_size, f) != cd_size) { fclose(f); free(cd); return NULL; }
    fclose(f);
    z->entries = (nabu_zip_entry *)calloc((size_t)(count > 0 ? count : 1), sizeof(nabu_zip_entry));
    size_t at = 0;
    for (int i = 0; i < count && at + 46 <= cd_size; i++) {
        if (zip_u32(cd + at) != 0x02014b50u) break;
        unsigned name_len = zip_u16(cd + at + 28), extra_len = zip_u16(cd + at + 30), comment_len = zip_u16(cd + at + 32);
        nabu_zip_entry *e = &z->entries[z->count++];
        e->method = zip_u16(cd + at + 10);
        e->csize = zip_u32(cd + at + 20);
        e->usize = zip_u32(cd + at + 24);
        e->offset = zip_u32(cd + at + 42);
        e->name = (char *)malloc(name_len + 1);
        memcpy(e->name, cd + at + 46, name_len);
        e->name[name_len] = 0;
        at += 46 + name_len + extra_len + comment_len;
    }
    free(cd);
    z->index_cap = 16; while (z->index_cap < (size_t)z->count * 2) z->index_cap *= 2;
    z->index = (int *)calloc(z->index_cap, sizeof(int));
    for (int i = 0; i < z->count; i++) {
        size_t h = 1469598103934665603ull;
        for (const char *q = z->entries[i].name; *q; q++) h = (h ^ (unsigned char)*q) * 1099511628211ull;
        size_t k = h & (z->index_cap - 1);
        while (z->index[k] != 0) k = (k + 1) & (z->index_cap - 1);
        z->index[k] = i + 1;
    }
    z->ok = 1;
    return z;
}

/* The bytes of an entry of a jar (a NUL is added behind them, for text), or NULL; *len is their number. */
static unsigned char *zip_read(const char *jar, const char *entry, size_t *len) {
    nabu_zip *z = zip_open(jar);
    if (z == NULL) return NULL;
    size_t hh = 1469598103934665603ull;
    for (const char *q = entry; *q; q++) hh = (hh ^ (unsigned char)*q) * 1099511628211ull;
    for (size_t k = hh & (z->index_cap - 1); z->index[k] != 0; k = (k + 1) & (z->index_cap - 1)) {
        nabu_zip_entry *e = &z->entries[z->index[k] - 1];
        if (strcmp(e->name, entry) != 0) continue;
        FILE *f = fopen(jar, "rb");
        if (f == NULL) return NULL;
        unsigned char local[30];
        fseek(f, (int64_t)e->offset, SEEK_SET);
        if (fread(local, 1, 30, f) != 30 || zip_u32(local) != 0x04034b50u) { fclose(f); return NULL; }
        fseek(f, (int64_t)(e->offset + 30 + zip_u16(local + 26) + zip_u16(local + 28)), SEEK_SET);
        unsigned char *packed = (unsigned char *)malloc(e->csize > 0 ? e->csize : 1);
        unsigned char *out = (unsigned char *)malloc((size_t)e->usize + 1);
        int ok = packed != NULL && out != NULL && fread(packed, 1, e->csize, f) == e->csize;
        fclose(f);
        if (ok && e->method == 0 && e->csize == e->usize) memcpy(out, packed, e->usize);
        else if (ok && e->method == 8) ok = nabu_inflate(packed, e->csize, out, e->usize) == 0;
        else ok = 0;
        free(packed);
        if (!ok) { free(out); return NULL; }
        out[e->usize] = 0;
        if (len != NULL) *len = e->usize;
        return out;
    }
    return NULL;
}

/* Whether a classpath entry is a jar (a file, not a directory). */
static int is_jar_path(const char *path) {
    size_t n = strlen(path);
    return n > 4 && (strcmp(path + n - 4, ".jar") == 0 || strcmp(path + n - 4, ".zip") == 0);
}

#ifdef _WIN32
#define NABU_CP_SEP ";"
#else
#define NABU_CP_SEP ":"
#endif

/* The providers of a service: "iface=impl" lines of $NABU_DEV_DIR/services.txt, and the META-INF/services/<iface> files
 * in the directories of NABU_CLASSPATH. impls holds up to 64 names of 256 characters. */
static int collect_service_impls(const char *iface, char impls[64][256]) {
    int cnt = 0;
    if (iface == NULL) return 0;
    /* the locale data of the module jdk.localedata (other languages than English), when its classes are there */
    static const char *const locale_data[][2] = {
        {"sun/util/locale/provider/LocaleDataMetaInfo", "sun/util/resources/cldr/provider/CLDRLocaleDataMetaInfo"},
        {"sun/util/locale/provider/LocaleDataMetaInfo", "sun/util/resources/provider/NonBaseLocaleDataMetaInfo"},
        {"sun/util/resources/LocaleData$CommonResourceBundleProvider", "sun/util/resources/provider/LocaleDataProvider"} };
    for (int i = 0; i < 3; i++)
        if (strcmp(iface, locale_data[i][0]) == 0 && nabu_classfile_load_class(locale_data[i][1]) == 0) snprintf(impls[cnt++], 256, "%s", locale_data[i][1]);
    FILE *f = fopen(nabu_dev_path("services.txt"), "r");
    if (f) {
        char line[512];
        while (fgets(line, sizeof(line), f) && cnt < 64) {
            char *nl = strchr(line, '\n'); if (nl) *nl = 0;
            char *eq = strchr(line, '=');
            if (!eq) continue;
            *eq = 0;
            if (strcmp(line, iface) == 0) {
                snprintf(impls[cnt], 256, "%s", eq + 1);
                cnt++;
            }
        }
        fclose(f);
    }
    const char *cp = getenv("NABU_CLASSPATH");
    if (cp != NULL && *cp) {
        char dotted[256];
        snprintf(dotted, sizeof(dotted), "%s", iface);
        for (char *q = dotted; *q; q++) if (*q == '/') *q = '.';
        char *copy = strdup(cp);
        char *save = NULL;
        for (char *dir = strtok_r(copy, NABU_CP_SEP, &save); dir != NULL && cnt < 64; dir = strtok_r(NULL, NABU_CP_SEP, &save)) {
            char path[1024];
            unsigned char *text = NULL;
            if (is_jar_path(dir)) {
                /* a jar: the service file is an entry of it */
                snprintf(path, sizeof(path), "META-INF/services/%s", dotted);
                text = zip_read(dir, path, NULL);
            } else {
                snprintf(path, sizeof(path), "%s/META-INF/services/%s", dir, dotted);
                FILE *sf = fopen(path, "rb");
                if (sf != NULL) {
                    fseek(sf, 0, SEEK_END);
                    int64_t size = ftell(sf);
                    fseek(sf, 0, SEEK_SET);
                    text = (unsigned char *)malloc((size_t)size + 1);
                    if (text != NULL) {
                        size_t got = fread(text, 1, (size_t)size, sf);
                        text[got] = 0;
                    }
                    fclose(sf);
                }
            }
            if (text == NULL) continue;
            /* one provider per line; '#' starts a comment */
            char *line_save = NULL;
            for (char *line = strtok_r((char *)text, "\n", &line_save); line != NULL && cnt < 64;
                 line = strtok_r(NULL, "\n", &line_save)) {
                char *hash = strchr(line, '#'); if (hash) *hash = 0;
                char *b = line;
                while (*b == ' ' || *b == '\t') b++;
                size_t n = strlen(b);
                while (n > 0 && (b[n - 1] == '\r' || b[n - 1] == ' ' || b[n - 1] == '\t')) b[--n] = 0;
                if (n == 0 || n >= 256) continue;
                int dup = 0;
                for (int i = 0; i < cnt; i++) if (strcmp(impls[i], b) == 0) dup = 1;
                if (!dup) { snprintf(impls[cnt], 256, "%s", b); cnt++; }
            }
            free(text);
        }
        free(copy);
    }
    return cnt;
}

static void native_reflect_loadServices(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *iface = (const char *)(args != NULL ? args[0] : NULL);
    char impls[64][256];
    memset(impls, 0, sizeof(impls));
    int cnt = collect_service_impls(iface, impls);

    void *arr = interp_array_alloc(8 + (size_t)(cnt > 0 ? cnt : 1) * sizeof(void *), 1);
    if (arr != NULL) *(int *)arr = cnt;
    void **elems = (void **)((char *)arr + 8);
    for (int i = 0; i < cnt; i++) {
        /* load class */
        char internal[256];
        snprintf(internal, sizeof(internal), "%s", impls[i]);
        for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
        /* ensure class loaded */
        char *path = name_to_path(impls[i]);
        nabu_classfile_load(path);
        free(path);
        /* create instance via default ctor */
        int fc = nabu_interp_field_count(internal);
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj != NULL) {
            nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
            ((nabu_object *)obj)->type = ti;
            nabu_interp_method_t *m = nabu_interp_find_method(internal, "<init>", "()V");
            if (m != NULL) {
                void *a[1] = { obj };
                nabu_interp_invoke(m, a, 1);
            }
        }
        elems[i] = obj;
    }
    frame->result = arr;
    frame->has_result = 1;
}

WORLD_FN_VOID_STATIC(native_class_getDeclaredFields, (nabu_interp_frame_t *frame, void **args, int nargs), (frame, args, nargs)) {
    reflect_ensure_loaded(args != NULL ? args[0] : NULL);
    (void)nargs;
    const char *clsname = class_handle_name(args != NULL ? args[0] : NULL);
    if (clsname == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", clsname);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    { static int jdk_loaded_4; if (!jdk_loaded_4) { jdk_loaded_4 = 1; nabu_classfile_load(nabu_dev_path("jdkclasses/classes/java/lang/reflect/Field.class")); } }   /* once: every call re-parsed the class and leaked it */
    /* count fields for this class */
    int cnt = 0;
    for (int i = 0; i < field_count_g; i++) {
        if (strcmp(fields[i].class_name, internal) == 0) cnt++;
    }

    void *arr = interp_array_alloc(8 + (size_t)(cnt > 0 ? cnt : 1) * sizeof(void *), 1);
    if (arr != NULL) *(int *)arr = cnt;
    void **elems = (void **)((char *)arr + 8);
    int fi_clazz = nabu_interp_field_index("java/lang/reflect/Field", "clazz");
    int fi_name = nabu_interp_field_index("java/lang/reflect/Field", "name");
    int fi_modifiers = nabu_interp_field_index("java/lang/reflect/Field", "modifiers");
    int fi_type = nabu_interp_field_index("java/lang/reflect/Field", "type");
    int fc = nabu_interp_field_count("java/lang/reflect/Field");
    int idx = 0;
    /* iterate unique field names */
    /* We need to collect unique field names for this class */
    /* Simple: iterate field registry, for each field of this class, create Field object */
    /* But field registry may have duplicates? It shouldn't. */
    for (int i = 0; i < field_count_g && idx < cnt; i++) {
        if (strcmp(fields[i].class_name, internal) != 0) continue;
        /* check duplicate name */
        int dup = 0;
        for (int j = 0; j < i; j++) {
            if (strcmp(fields[j].class_name, internal) == 0 && strcmp(fields[j].name, fields[i].name) == 0) { dup = 1; break; }
        }
        if (dup) continue;
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj == NULL) continue;
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/Field", "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        void **flds = (void **)((char *)obj + sizeof(nabu_object));
        if (fi_clazz >= 0) flds[fi_clazz] = make_class_object(clsname);
        if (fi_name >= 0) flds[fi_name] = (void *)strdup(fields[i].name);
        if (fi_modifiers >= 0) flds[fi_modifiers] = (void *)(intptr_t)(fields[i].access & 0xffff);
        if (fi_type >= 0 && fields[i].desc != NULL) { const char *dp = fields[i].desc; desc_ctx_cls = internal; flds[fi_type] = desc_to_class(&dp); desc_ctx_cls = NULL; }
        if (fields[i].desc != NULL) set_member_signature(flds, "java/lang/reflect/Field", internal, fields[i].name, fields[i].desc);
        nabu_register_field_info(obj, internal, fields[i].name, fields[i].index);
        elems[idx++] = obj;
    }
    /* fix count */
    if (arr != NULL) *(int *)arr = idx;
    frame->result = arr;
    frame->has_result = 1;
}

/* The first character of the descriptor of a field (a primitive letter, 'L' or '['), 0 when unknown. */
WORLD_FN_STATIC(char, field_desc_char, (const char *cls, const char *name), (cls, name)) {
    for (int i = 0; i < field_count_g; i++) {
        if (strcmp(fields[i].class_name, cls) == 0 && strcmp(fields[i].name, name) == 0)
            return fields[i].desc != NULL ? fields[i].desc[0] : 0;
    }
    return 0;
}

WORLD_FN(int, nabu_interp_declares_static, (const char *cls, const char *name), (cls, name)) {
    for (int i = 0; i < field_count_g; i++)
        if ((fields[i].access & 0x0008) && strcmp(fields[i].class_name, cls) == 0 && strcmp(fields[i].name, name) == 0) return 1;
    return 0;
}
/* The slot of a field: in the object for an instance field, the static slot of the class for a static one (target is then ignored). */
WORLD_FN_STATIC(void **, field_slot, (nabu_field_info_t *info, void *target), (info, target)) {
    for (int i = 0; i < field_count_g; i++) {
        if (strcmp(fields[i].class_name, info->cls) == 0 && strcmp(fields[i].name, info->name) == 0) {
            if (fields[i].access & 0x0008) {
                nabu_interp_ensure_clinit(info->cls);
                return (void **)nabu_interp_static_address(info->cls, info->name);
            }
            break;
        }
    }
    if (target == NULL || info->index < 0) return NULL;
    return &((void **)((char *)target + sizeof(nabu_object)))[info->index];
}

static void native_field_get(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *fieldObj = (args != NULL) ? args[0] : NULL;
    void *target = (nargs > 1) ? args[1] : NULL;
    nabu_field_info_t *info = nabu_lookup_field_info(fieldObj);
    if (info == NULL) {
        fprintf(stderr, "field.get: unknown field %p\n", fieldObj);
        frame->result = NULL; frame->has_result = 1; return;
    }
    void *val = NULL;
    void **slot = field_slot(info, target);
    if (slot != NULL) val = *slot;
    /* Integer.TYPE and its like come from a native of their static initializer, which getstatic answers itself */
    if (val == NULL && strcmp(info->name, "TYPE") == 0 && primitive_of_wrapper(info->cls) != NULL) val = nabu_class_object_for_name(primitive_of_wrapper(info->cls));
    frame->result = box_by_desc(field_desc_char(info->cls, info->name), val);
    frame->has_result = 1;
}

/* Field.getInt, getLong, getBoolean, getDouble ... and the setters: the slot of the field as it is (primitives are raw in a slot). */
static void native_field_getRaw(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *fieldObj = (args != NULL) ? args[0] : NULL;
    void *target = (nargs > 1) ? args[1] : NULL;
    nabu_field_info_t *info = nabu_lookup_field_info(fieldObj);
    void *val = NULL;
    void **slot = info != NULL ? field_slot(info, target) : NULL;
    if (slot != NULL) val = *slot;
    frame->result = val; frame->has_result = 1;
}
/* Field.getLong, getInt, getFloat, getDouble widen the value of a narrower field (getLong of an int field, getDouble of a float ...). */
/* Reflection: Field.getX widens (a byte field can be read with getLong) and Field.setX widens the value (setInt on a long or double field);
 * anything that would narrow, or a Boolean mixed with a number, or a reference field, is an IllegalArgumentException. */
static int widen_ok(char from, char to) {
    if (from == 0) return 0;
    switch (to) {
        case 'Z': return from == 'Z';
        case 'B': return from == 'B';
        case 'S': return from == 'B' || from == 'S';
        case 'C': return from == 'C';
        case 'I': return strchr("BSCI", from) != NULL;
        case 'J': return strchr("BSCIJ", from) != NULL;
        case 'F': return strchr("BSCIJF", from) != NULL;
        case 'D': return strchr("BSCIJFD", from) != NULL;
    }
    return 0;
}
static void field_illegal(nabu_interp_frame_t *frame) { nabu_interp_throw("java/lang/IllegalArgumentException", "java/lang/RuntimeException"); frame->has_result = 0; }
/* a primitive as a number: an integer in *iv, or a floating point value in *dv (returns 1 for floating point) */
static int prim_as_number(char kind, void *v, int64_t *iv, double *dv) {
    if (kind == 'F') { int b = (int)(intptr_t)v; float fv; memcpy(&fv, &b, sizeof fv); *dv = fv; return 1; }
    if (kind == 'D') { int64_t b = (int64_t)(intptr_t)v; memcpy(dv, &b, sizeof *dv); return 1; }
    *iv = kind == 'J' ? (int64_t)(intptr_t)v : (int64_t)(int32_t)(intptr_t)v;
    return 0;
}
static void *number_as_prim(char to, int is_f, int64_t iv, double dv) {
    if (!is_f) dv = (double)iv;
    if (to == 'J') return (void *)(intptr_t)(is_f ? (int64_t)dv : iv);
    if (to == 'F') { float fv = (float)dv; int b; memcpy(&b, &fv, sizeof b); return (void *)(intptr_t)b; }
    if (to == 'D') { int64_t b; memcpy(&b, &dv, sizeof b); return (void *)(intptr_t)b; }
    return (void *)(intptr_t)(int32_t)(is_f ? (int64_t)dv : iv);
}
static void field_get_widened(nabu_interp_frame_t *frame, void **args, int nargs, char to) {
    native_field_getRaw(frame, args, nargs);
    nabu_field_info_t *info = nabu_lookup_field_info(args != NULL ? args[0] : NULL);
    char from = info != NULL ? field_desc_char(info->cls, info->name) : to;
    if (from == to) return;
    if (!widen_ok(from, to)) { field_illegal(frame); return; }
    int64_t iv = 0; double dv = 0;
    int is_f = prim_as_number(from, frame->result, &iv, &dv);
    frame->result = number_as_prim(to, is_f, iv, dv);
}
static void field_set_widened(nabu_interp_frame_t *frame, void **args, int nargs, char from) {
    void *fieldObj = args != NULL ? args[0] : NULL, *target = nargs > 1 ? args[1] : NULL;
    nabu_field_info_t *info = nabu_lookup_field_info(fieldObj);
    char to = info != NULL ? field_desc_char(info->cls, info->name) : from;
    void **slot = info != NULL ? field_slot(info, target) : NULL;
    if (!widen_ok(from, to)) { field_illegal(frame); return; }
    void *v = nargs > 2 ? args[2] : NULL;
    if (from != to) { int64_t iv = 0; double dv = 0; int is_f = prim_as_number(from, v, &iv, &dv); v = number_as_prim(to, is_f, iv, dv); }
    if (slot != NULL) *slot = v;
    frame->has_result = 0;
}
#define FIELD_GETTER(name, ch) static void native_field_get##name##W(nabu_interp_frame_t *f, void **a, int n) { field_get_widened(f, a, n, ch); }
FIELD_GETTER(Boolean, 'Z') FIELD_GETTER(Byte, 'B') FIELD_GETTER(Short, 'S') FIELD_GETTER(Char, 'C')
#define FIELD_SETTER(name, ch) static void native_field_set##name##W(nabu_interp_frame_t *f, void **a, int n) { field_set_widened(f, a, n, ch); }
FIELD_SETTER(Boolean, 'Z') FIELD_SETTER(Byte, 'B') FIELD_SETTER(Short, 'S') FIELD_SETTER(Char, 'C') FIELD_SETTER(Int, 'I') FIELD_SETTER(Long, 'J') FIELD_SETTER(Float, 'F') FIELD_SETTER(Double, 'D')
static void native_field_getLongW(nabu_interp_frame_t *f, void **a, int n) { field_get_widened(f, a, n, 'J'); }
static void native_field_getIntW(nabu_interp_frame_t *f, void **a, int n) { field_get_widened(f, a, n, 'I'); }
static void native_field_getFloatW(nabu_interp_frame_t *f, void **a, int n) { field_get_widened(f, a, n, 'F'); }
static void native_field_getDoubleW(nabu_interp_frame_t *f, void **a, int n) { field_get_widened(f, a, n, 'D'); }
static void native_field_setRaw(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *fieldObj = (args != NULL) ? args[0] : NULL;
    void *target = (nargs > 1) ? args[1] : NULL;
    nabu_field_info_t *info = nabu_lookup_field_info(fieldObj);
    void **slot = info != NULL ? field_slot(info, target) : NULL;
    if (slot != NULL) *slot = nargs > 2 ? args[2] : NULL;
}

static void native_field_set(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *fieldObj = (args != NULL) ? args[0] : NULL;
    void *target = (nargs > 1) ? args[1] : NULL;
    void *value = (nargs > 2) ? args[2] : NULL;
    nabu_field_info_t *info = nabu_lookup_field_info(fieldObj);
    if (info == NULL) {
        fprintf(stderr, "field.set: unknown field %p\n", fieldObj);
        frame->has_result = 0; return;
    }
    void **slot = field_slot(info, target);
    char dc = field_desc_char(info->cls, info->name);
    if (dc != 0 && strchr("ZBSCIJFD", dc) != NULL) {   /* a primitive field: null and a box that would narrow are illegal */
        char k; int64_t bits;
        if (value == NULL || (nabu_interp_heap_box(value, &k, &bits) && !widen_ok(k, dc))) { field_illegal(frame); return; }
    }
    if (slot != NULL) *slot = unbox_by_desc(dc, value);
    frame->has_result = 0;
}

/* ---- Proxy side table ----
 * A proxy is a heap object of the type of its first interface; the side table (open addressing on the object address, grows) keeps
 * its handler and the names of all its interfaces, which instanceof and Class.isInstance ask. */
typedef struct { void *obj; void *handler; char **ifaces; int nifaces; const char *cname; } proxy_entry_t;
/* one proxy class (jdk.proxy1.$ProxyN) for each list of interfaces */
typedef struct { char *name; char **ifaces; int n; } proxy_class_t;
static proxy_class_t *proxy_classes = NULL;
static int proxy_class_count = 0;
static const char *proxy_class_of(char **ifaces, int n) {
    for (int i = 0; i < proxy_class_count; i++) {
        if (proxy_classes[i].n != n) continue;
        int same = 1;
        for (int k = 0; k < n && same; k++) if (strcmp(proxy_classes[i].ifaces[k], ifaces[k]) != 0) same = 0;
        if (same) return proxy_classes[i].name;
    }
    proxy_classes = (proxy_class_t *)realloc(proxy_classes, sizeof(proxy_class_t) * (size_t)(proxy_class_count + 1));
    proxy_class_t *c = &proxy_classes[proxy_class_count];
    char nm[64]; snprintf(nm, sizeof nm, "jdk/proxy1/$Proxy%d", proxy_class_count);
    c->name = strdup(nm); c->n = n; c->ifaces = (char **)malloc(sizeof(char *) * (size_t)(n > 0 ? n : 1));
    for (int k = 0; k < n; k++) c->ifaces[k] = strdup(ifaces[k]);
    proxy_class_count++;
    return c->name;
}
static int proxy_class_info(const char *cname, char ***names, int *n) {
    for (int i = 0; cname != NULL && i < proxy_class_count; i++) if (strcmp(proxy_classes[i].name, cname) == 0) { *names = proxy_classes[i].ifaces; *n = proxy_classes[i].n; return 1; }
    return 0;
}
static proxy_entry_t *proxy_tab = NULL;
static size_t proxy_cap = 0, proxy_n = 0;

static size_t proxy_slot(void *p, size_t cap) { return (((uintptr_t)p >> 4) * 0x9E3779B97F4A7C15ull >> 20) & (cap - 1); }
static proxy_entry_t *proxy_find(void *p) {
    if (proxy_cap == 0 || p == NULL) return NULL;
    for (size_t i = proxy_slot(p, proxy_cap);; i = (i + 1) & (proxy_cap - 1)) {
        if (proxy_tab[i].obj == p) return &proxy_tab[i];
        if (proxy_tab[i].obj == NULL) return NULL;
    }
}
static void proxy_register(void *obj, void *handler, char **ifaces, int nifaces) {
    if ((proxy_n + 1) * 2 > proxy_cap) {
        size_t ncap = proxy_cap ? proxy_cap * 2 : 256;
        proxy_entry_t *nt = (proxy_entry_t *)calloc(ncap, sizeof(proxy_entry_t));
        for (size_t i = 0; i < proxy_cap; i++) if (proxy_tab[i].obj != NULL) {
            size_t j = proxy_slot(proxy_tab[i].obj, ncap);
            while (nt[j].obj != NULL) j = (j + 1) & (ncap - 1);
            nt[j] = proxy_tab[i];
        }
        free(proxy_tab); proxy_tab = nt; proxy_cap = ncap;
    }
    size_t j = proxy_slot(obj, proxy_cap);
    while (proxy_tab[j].obj != NULL) j = (j + 1) & (proxy_cap - 1);
    proxy_tab[j].obj = obj; proxy_tab[j].handler = handler; proxy_tab[j].ifaces = ifaces; proxy_tab[j].nifaces = nifaces; proxy_tab[j].cname = proxy_class_of(ifaces, nifaces);
    proxy_n++;
}

int nabu_is_proxy(void *p) { return proxy_find(p) != NULL; }
const char *nabu_proxy_class_name(void *p) { proxy_entry_t *e = proxy_find(p); return e != NULL ? e->cname : "jdk/proxy1/$Proxy0"; }
void *nabu_proxy_handler(void *p) { proxy_entry_t *e = proxy_find(p); return e != NULL ? e->handler : NULL; }
/* Is the proxy p an instance of the class cname: one of its interfaces (or what they extend), or java/lang/reflect/Proxy. */
int nabu_proxy_instanceof(void *p, const char *cname) {
    proxy_entry_t *e = proxy_find(p);
    if (e == NULL || cname == NULL) return 0;
    if (strcmp(cname, "java/lang/reflect/Proxy") == 0) return 1;
    if (e->cname != NULL && strcmp(cname, e->cname) == 0) return 1;   /* its own proxy class */
    for (int i = 0; i < e->nifaces; i++) { if (strcmp(e->ifaces[i], cname) == 0) return 1; nabu_classfile_load_class(e->ifaces[i]); if (nabu_interp_class_is_a(e->ifaces[i], cname)) return 1; }
    return 0;
}

static void native_reflect_newProxy(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *iface = (const char *)(args != NULL ? args[0] : NULL);
    void *handler = (nargs > 1) ? args[1] : NULL;
    /* create a proxy object: allocate with type info for the iface */
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", iface ? iface : "java/lang/Object");
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    int fc = 0;
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj != NULL) {
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        char **names = (char **)malloc(sizeof(char *));
        names[0] = strdup(internal);
        proxy_register(obj, handler, names, 1);
    }
    frame->result = obj;
    frame->has_result = 1;
}

static void native_reflect_isProxy(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    frame->result = (void *)(intptr_t)(nabu_is_proxy(obj) ? 1 : 0);
    frame->has_result = 1;
}

static void native_reflect_isProxyClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    /* A proxy object reports a class named $Proxy<n> (see native_object_getClass). */
    const char *name = class_handle_name(args != NULL ? args[0] : NULL);
    frame->result = (void *)(intptr_t)((name != NULL && strstr(name, "$Proxy") != NULL) ? 1 : 0);
    frame->has_result = 1;
}

static void native_reflect_getInvocationHandler(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    void *h = nabu_proxy_handler(obj);
    frame->result = h;
    frame->has_result = 1;
}

/* ---- Non-ASCII text ----
 * A String of the interpreter is a UTF-8 C string; Java sees UTF-16: length, indexes and chars count 16-bit units (a character above
 * U+FFFF is two units: a surrogate pair). An ASCII string, nearly always, keeps the plain byte code; any other string is converted
 * to its units first (u16_from), the operation runs on those, and a result is encoded again (u8_from). A lone surrogate is kept as
 * its own three bytes. Bytes that are no UTF-8 are read as Latin-1. */
static int u8_ascii(const char *s) { for (; *s; s++) if ((signed char)*s < 0) return 0; return 1; }
static int u8_decode(const unsigned char *p, int *cp) {
    int c = p[0];
    if (c < 0x80) { *cp = c; return 1; }
    if (c == 0xC0 && p[1] == 0x80) { *cp = 0; return 2; }   /* modified UTF-8: the char 0 (a C string cannot hold a zero byte) */
    if (c >= 0xC2 && c < 0xE0 && (p[1] & 0xC0) == 0x80) { *cp = ((c & 0x1F) << 6) | (p[1] & 0x3F); return 2; }
    if (c >= 0xE0 && c < 0xF0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80) { *cp = ((c & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F); return 3; }
    if (c >= 0xF0 && c < 0xF5 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80 && (p[3] & 0xC0) == 0x80) {
        *cp = ((c & 0x07) << 18) | ((p[1] & 0x3F) << 12) | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F); return 4;
    }
    *cp = c; return 1;
}
static int u8_put(int cp, char *out) {   /* the UTF-8 bytes of a code point (a surrogate gets its three bytes); returns their number */
    if (cp == 0) { out[0] = (char)0xC0; out[1] = (char)0x80; return 2; }
    if (cp < 0x80) { out[0] = (char)cp; return 1; }
    if (cp < 0x800) { out[0] = (char)(0xC0 | (cp >> 6)); out[1] = (char)(0x80 | (cp & 0x3F)); return 2; }
    if (cp < 0x10000) { out[0] = (char)(0xE0 | (cp >> 12)); out[1] = (char)(0x80 | ((cp >> 6) & 0x3F)); out[2] = (char)(0x80 | (cp & 0x3F)); return 3; }
    out[0] = (char)(0xF0 | (cp >> 18)); out[1] = (char)(0x80 | ((cp >> 12) & 0x3F)); out[2] = (char)(0x80 | ((cp >> 6) & 0x3F)); out[3] = (char)(0x80 | (cp & 0x3F)); return 4;
}
static int u16_count(const char *s) {   /* the length of the string in units */
    int n = 0, cp;
    for (const unsigned char *p = (const unsigned char *)s; *p; ) { p += u8_decode(p, &cp); n += cp > 0xFFFF ? 2 : 1; }
    return n;
}
/* byte offset of the unit index `unit` (the length of the string for the unit count; -1 beyond it), and the unit index of a byte offset */
static int u8_off(const char *s, int unit) {
    int n = 0, cp; const unsigned char *p = (const unsigned char *)s;
    while (*p) { if (n >= unit) return (int)(p - (const unsigned char *)s); p += u8_decode(p, &cp); n += cp > 0xFFFF ? 2 : 1; }
    return n >= unit ? (int)(p - (const unsigned char *)s) : -1;
}
static int u8_idx(const char *s, int off) {
    int n = 0, cp; const unsigned char *p = (const unsigned char *)s;
    while (*p && p - (const unsigned char *)s < off) { p += u8_decode(p, &cp); n += cp > 0xFFFF ? 2 : 1; }
    return n;
}
/* Modified UTF-8 (class files, and chars appended one at a time) writes a character above U+FFFF as two three-byte surrogates: make it one
 * four-byte sequence, in place (the text only gets shorter). */
static void u8_fix_cesu(char *s) {
    unsigned char *r = (unsigned char *)s, *w = r;
    while (*r) {
        if (r[0] == 0xED && r[1] >= 0xA0 && r[1] <= 0xAF && (r[2] & 0xC0) == 0x80 && r[3] == 0xED && r[4] >= 0xB0 && r[4] <= 0xBF && (r[5] & 0xC0) == 0x80) {
            int hi = 0xD000 | ((r[1] & 0x3F) << 6) | (r[2] & 0x3F), lo = 0xD000 | ((r[4] & 0x3F) << 6) | (r[5] & 0x3F);
            int cp = 0x10000 + ((hi - 0xD800) << 10) + (lo - 0xDC00);
            w[0] = (unsigned char)(0xF0 | (cp >> 18)); w[1] = (unsigned char)(0x80 | ((cp >> 12) & 0x3F)); w[2] = (unsigned char)(0x80 | ((cp >> 6) & 0x3F)); w[3] = (unsigned char)(0x80 | (cp & 0x3F));
            w += 4; r += 6;
        } else *w++ = *r++;
    }
    *w = 0;
}
static uint16_t *u16_from(const char *s, int *n_out) {
    int n = u16_count(s), w = 0, cp;
    uint16_t *u = (uint16_t *)malloc(sizeof(uint16_t) * (size_t)(n + 1));
    for (const unsigned char *p = (const unsigned char *)s; *p; ) {
        p += u8_decode(p, &cp);
        if (cp > 0xFFFF) { cp -= 0x10000; u[w++] = (uint16_t)(0xD800 + (cp >> 10)); u[w++] = (uint16_t)(0xDC00 + (cp & 0x3FF)); }
        else u[w++] = (uint16_t)cp;
    }
    if (n_out) *n_out = n;
    return u;
}
static char *u8_from(const uint16_t *u, int from, int to) {   /* the units [from, to) as a new UTF-8 string */
    if (from < 0) from = 0;
    char *r = (char *)malloc((size_t)(to > from ? to - from : 0) * 3 + 1);
    int w = 0;
    for (int i = from; i < to; i++) {
        int c = u[i];
        if (c >= 0xD800 && c < 0xDC00 && i + 1 < to && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) { c = 0x10000 + ((c - 0xD800) << 10) + (u[i + 1] - 0xDC00); i++; }
        w += u8_put(c, r + w);
    }
    r[w] = 0;
    return r;
}
/* simple case mapping and classes of the common scripts (Latin, Greek, Cyrillic; CJK, Hebrew and Arabic only as letters) */
static int cp_lower(int c) { int r; NU_MAP(nu_to_lower, c, r); return r; }
static int cp_upper(int c) { int r; NU_MAP(nu_to_upper, c, r); return r; }
static int cp_is_letter(int c) { return NU_IN(nu_letter, c); }
static int cp_is_upper(int c) { return NU_IN(nu_upper, c); }
static int cp_is_lower(int c) { return NU_IN(nu_lower, c); }
static int cp_is_digit(int c) { return NU_IN(nu_digit, c); }
static int cp_is_space(int c) { return NU_IN(nu_white, c); }
/* a result: the string, or a number */
#define U8_RET_STR(frame, v) do { (frame)->result = (void *)(v); (frame)->has_result = 1; } while (0)
#define U8_RET_INT(frame, v) do { (frame)->result = (void *)(intptr_t)(v); (frame)->has_result = 1; } while (0)
static int u16_index_of(const uint16_t *u, int n, const uint16_t *t, int tn, int from) {
    if (from < 0) from = 0;
    for (int i = from; i + tn <= n; i++) if (memcmp(u + i, t, sizeof(uint16_t) * (size_t)tn) == 0) return i;
    return -1;
}
static int u16_last_index_of(const uint16_t *u, int n, const uint16_t *t, int tn, int from) {
    if (from > n - tn) from = n - tn;
    for (int i = from; i >= 0; i--) if (memcmp(u + i, t, sizeof(uint16_t) * (size_t)tn) == 0) return i;
    return -1;
}
/* a code point as units (1 or 2) */
static int cp_units(int cp, uint16_t *t) {
    if (cp > 0xFFFF && cp <= 0x10FFFF) { cp -= 0x10000; t[0] = (uint16_t)(0xD800 + (cp >> 10)); t[1] = (uint16_t)(0xDC00 + (cp & 0x3FF)); return 2; }
    t[0] = (uint16_t)cp; return 1;
}

static void native_string_indexOf_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL && nargs > 0 && args[0] != NULL) ? (const char *)args[0] : "";
    int ch = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    if (!u8_ascii(s)) { int n; uint16_t *u = u16_from(s, &n); uint16_t t[2]; int r = u16_index_of(u, n, t, cp_units(ch, t), 0); free(u); U8_RET_INT(frame, r); return; }
    const char *p = (ch > 0 && ch < 0x80) ? strchr(s, (char)ch) : NULL;   /* a C string has no NUL char: strchr would find the terminator */
    U8_RET_INT(frame, p ? (int)(p - s) : -1);
}

static void native_string_indexOf_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL && nargs > 0 && args[0] != NULL) ? (const char *)args[0] : "";
    const char *sub = (nargs > 1 && args[1] != NULL) ? (const char *)args[1] : "";
    if (!u8_ascii(s)) { int n, tn; uint16_t *u = u16_from(s, &n), *t = u16_from(sub, &tn); int r = u16_index_of(u, n, t, tn, 0); free(u); free(t); U8_RET_INT(frame, r); return; }
    const char *p = strstr(s, sub);
    U8_RET_INT(frame, p ? (int)(p - s) : -1);
}

/* The index exceptions of the JDK (Preconditions.outOfBounds): "Index 5 out of bounds for length 3", "Range [5, 3) out of bounds for length 3". */
static int sioobe_index(nabu_interp_frame_t *frame, const char *cls, int i, int n) {
    char m[96]; snprintf(m, sizeof m, "Index %d out of bounds for length %d", i, n);
    nabu_interp_throw_msg(cls, "java/lang/IndexOutOfBoundsException", m); frame->has_result = 0; return 1;
}
static int sioobe_range(nabu_interp_frame_t *frame, int from, int to, int n) {
    char m[112]; snprintf(m, sizeof m, "Range [%d, %d) out of bounds for length %d", from, to, n);
    nabu_interp_throw_msg("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", m); frame->has_result = 0; return 1;
}
static int ulen_of(const char *s) { return s == NULL ? 0 : u8_ascii(s) ? (int)strlen(s) : u16_count(s); }
static void native_string_substring(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    int start = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    if (!s) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    if (nargs > 2) { int e = (int)(intptr_t)args[2], n = ulen_of(s); if (start < 0 || e > n || start > e) { sioobe_range(frame, start, e, n); return; } }
    if (start == 0 && (nargs <= 2 || (int)(intptr_t)args[2] == (u8_ascii(s) ? (int)strlen(s) : u16_count(s)))) { frame->result = (void *)s; frame->has_result = 1; return; }   /* the whole string: this, as in Java */
    if (!u8_ascii(s)) {
        int n; uint16_t *u = u16_from(s, &n);
        int end = (nargs > 2) ? (int)(intptr_t)args[2] : n;
        if (start < 0) start = 0; if (end > n) end = n; if (start > end) start = end;
        char *r = u8_from(u, start, end); free(u); U8_RET_STR(frame, r); return;
    }
    int end = (nargs > 2) ? (int)(intptr_t)args[2] : (int)strlen(s);
    int len = (int)strlen(s);
    if (start < 0) start = 0;
    if (end > len) end = len;
    if (start > end) start = end;
    char *r = (char *)malloc(end - start + 1);
    memcpy(r, s + start, end - start);
    r[end - start] = 0;
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_string_concat(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *a = (args != NULL) ? (const char *)args[0] : NULL;
    const char *b = (nargs > 1) ? (const char *)args[1] : NULL;
    size_t la = a ? strlen(a) : 0;
    size_t lb = b ? strlen(b) : 0;
    char *r = (char *)malloc(la + lb + 1);
    if (a) memcpy(r, a, la);
    if (b) memcpy(r + la, b, lb);
    r[la + lb] = 0;
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_string_startsWith(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    const char *prefix = (nargs > 1) ? (const char *)args[1] : NULL;
    int r = 0;
    if (s && prefix) {
        size_t lp = strlen(prefix);
        if (strlen(s) >= lp && strncmp(s, prefix, lp) == 0) r = 1;
    }
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_string_endsWith(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    const char *suffix = (nargs > 1) ? (const char *)args[1] : NULL;
    int r = 0;
    if (s && suffix) {
        size_t ls = strlen(s), lf = strlen(suffix);
        if (ls >= lf && strcmp(s + ls - lf, suffix) == 0) r = 1;
    }
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_math_abs_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int v = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    frame->result = (void *)(intptr_t)(v < 0 ? -v : v);
    frame->has_result = 1;
}

static void native_math_abs_long(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t v = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    frame->result = (void *)(intptr_t)(v < 0 ? -v : v);
    frame->has_result = 1;
}

static void native_math_min(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int a = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    int b = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    frame->result = (void *)(intptr_t)(a < b ? a : b);
    frame->has_result = 1;
}

static void native_math_max(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int a = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    int b = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    frame->result = (void *)(intptr_t)(a > b ? a : b);
    frame->has_result = 1;
}

static void native_string_trim(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    if (!s) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    /* trim() removes every char up to U+0020, the char 0 (C0 80 here) included */
    const char *start = s;
    for (;;) {
        if ((unsigned char)*start != 0 && (unsigned char)*start <= ' ') start++;
        else if ((unsigned char)start[0] == 0xC0 && (unsigned char)start[1] == 0x80) start += 2;
        else break;
    }
    const char *end = s + strlen(s);
    for (;;) {
        if (end > start && (unsigned char)end[-1] <= ' ') end--;
        else if (end - start >= 2 && (unsigned char)end[-2] == 0xC0 && (unsigned char)end[-1] == 0x80) end -= 2;
        else break;
    }
    size_t len = end - start;
    char *r = (char *)malloc(len + 1);
    memcpy(r, start, len);
    r[len] = 0;
    frame->result = (void *)r;
    frame->has_result = 1;
}

/* Turkish and Azeri (the Locale argument of toUpperCase and toLowerCase): i becomes the dotted capital, I the dotless small letter. */
static int locale_is_turkic(void *loc) {
    if (loc == NULL) return 0;
    void *a[1] = { loc };
    const char *lang = (const char *)nabu_interp_invoke_by_name("java/util/Locale", "getLanguage", "()Ljava/lang/String;", a, 1);
    return lang != NULL && (strcmp(lang, "tr") == 0 || strcmp(lang, "az") == 0);
}
static char *turkic_case(const char *s, int upper) {
    char *r = (char *)malloc(strlen(s) * 9 + 1); int w = 0, cp;
    for (const unsigned char *p = (const unsigned char *)s; *p; ) {
        p += u8_decode(p, &cp);
        if (upper) {
            if (cp == 'i') { w += u8_put(0x130, r + w); continue; }
            int lo = 0, hi = (int)(sizeof nu_upper_special / sizeof nu_upper_special[0]) - 1, at = -1;
            while (lo <= hi) { int mid = (lo + hi) / 2; if (cp < nu_upper_special[mid].cp) hi = mid - 1; else if (cp > nu_upper_special[mid].cp) lo = mid + 1; else { at = mid; break; } }
            if (at >= 0) { for (int k = 0; k < 3 && nu_upper_special[at].up[k] != 0; k++) w += u8_put(nu_upper_special[at].up[k], r + w); continue; }
            w += u8_put(cp_upper(cp), r + w);
        } else {
            if (cp == 'I') {
                int nx = 0; if (p[0] == 0xCC && p[1] == 0x87) { p += 2; nx = 1; }   /* I and a combining dot above: i */
                w += u8_put(nx ? 'i' : 0x131, r + w); continue;
            }
            if (cp == 0x130) { w += u8_put('i', r + w); continue; }
            w += u8_put(cp_lower(cp), r + w);
        }
    }
    r[w] = 0;
    return r;
}
static void native_string_toUpperCase(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    if (!s) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    if (nargs > 1 && locale_is_turkic(args[1])) { frame->result = turkic_case(s, 1); frame->has_result = 1; return; }
    if (!u8_ascii(s)) {
        int n, cp; uint16_t *u = u16_from(s, &n); char *r = (char *)malloc((size_t)n * 9 + 1); int w = 0;
        for (const unsigned char *p = (const unsigned char *)s; *p; ) {
            p += u8_decode(p, &cp);
            {   /* one character that becomes more: sharp s, the ligatures, some Greek */
                int lo = 0, hi = (int)(sizeof nu_upper_special / sizeof nu_upper_special[0]) - 1, at = -1;
                while (lo <= hi) { int mid = (lo + hi) / 2; if (cp < nu_upper_special[mid].cp) hi = mid - 1; else if (cp > nu_upper_special[mid].cp) lo = mid + 1; else { at = mid; break; } }
                if (at >= 0) { for (int k = 0; k < 3 && nu_upper_special[at].up[k] != 0; k++) w += u8_put(nu_upper_special[at].up[k], r + w); continue; }
            }
            w += u8_put(cp_upper(cp), r + w);
        }
        r[w] = 0; free(u); frame->result = (void *)r; frame->has_result = 1; return;
    }
    char *r = strdup(s);
    for (char *p = r; *p; p++) if (*p >= 'a' && *p <= 'z') *p -= 32;
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_string_toLowerCase(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    if (!s) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    if (nargs > 1 && locale_is_turkic(args[1])) { frame->result = turkic_case(s, 0); frame->has_result = 1; return; }
    if (!u8_ascii(s)) {
        int n, cp; uint16_t *u = u16_from(s, &n); char *r = (char *)malloc((size_t)n * 6 + 1); int w = 0;
        int prev = 0;   /* the code point before, for the final sigma */
        for (const unsigned char *p = (const unsigned char *)s; *p; ) {
            p += u8_decode(p, &cp);
            if (cp == 0x130) { w += u8_put('i', r + w); w += u8_put(0x307, r + w); prev = cp; continue; }   /* dotted capital I: i and a combining dot above */
            if (cp == 0x3A3) {   /* capital sigma ends a word as the final sigma: after a letter and before none */
                int nx = 0; if (*p) u8_decode(p, &nx);
                int after_letter = prev != 0 && (cp_lower(prev) != prev || cp_upper(prev) != prev);
                int before_letter = nx != 0 && (cp_lower(nx) != nx || cp_upper(nx) != nx);
                w += u8_put(after_letter && !before_letter ? 0x3C2 : 0x3C3, r + w); prev = cp; continue;
            }
            w += u8_put(cp_lower(cp), r + w); prev = cp;
        }
        r[w] = 0; free(u); frame->result = (void *)r; frame->has_result = 1; return;
    }
    char *r = strdup(s);
    for (char *p = r; *p; p++) if (*p >= 'A' && *p <= 'Z') *p += 32;
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_string_replace(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    int oldc = (nargs > 1) ? (int)(intptr_t)args[1] & 0xffff : 0;
    int newc = (nargs > 2) ? (int)(intptr_t)args[2] & 0xffff : 0;
    if (!s) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    if (!u8_ascii(s) || oldc >= 0x80 || newc >= 0x80) {
        int n; uint16_t *u = u16_from(s, &n);
        for (int i = 0; i < n; i++) if (u[i] == oldc) u[i] = (uint16_t)newc;
        char *r = u8_from(u, 0, n); free(u); U8_RET_STR(frame, r); return;
    }
    char *r = strdup(s);
    for (char *p = r; *p; p++) if (*p == (char)oldc) *p = (char)newc;
    frame->result = (void *)r;
    frame->has_result = 1;
}

static void native_system_arraycopy(nabu_interp_frame_t *frame, void **args, int nargs) {
    /* args: src, srcPos, dest, destPos, length. The element size is next to the length of the array (0 means a pointer). */
    void *src = (args != NULL) ? args[0] : NULL;
    int srcPos = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    void *dest = (nargs > 2) ? args[2] : NULL;
    int destPos = (nargs > 3) ? (int)(intptr_t)args[3] : 0;
    int length = (nargs > 4) ? (int)(intptr_t)args[4] : 0;
    if ((src == NULL || dest == NULL) && nabu_interp_null_from_program(frame)) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    if (src != NULL && dest != NULL) {   /* the checks and messages of System.arraycopy (a null stays lenient: JDK classes run without their state) */
        const char *sd = nabu_interp_array_desc(src), *dd = nabu_interp_array_desc(dest);
        const char *kinds = "ZCFDBSIJ"; const char *names[] = { "boolean", "char", "float", "double", "byte", "short", "int", "long" };
        char sn[40], dn[40], m[160];
        for (int w = 0; w < 2; w++) {
            const char *d = w ? dd : sd; char *o = w ? dn : sn; void *a = w ? dest : src;
            const char *k = (d != NULL && d[0] == '[' && d[1] != 0 && d[2] == 0) ? strchr(kinds, d[1]) : NULL;
            snprintf(o, 40, "%s[%d]", k != NULL ? names[k - kinds] : "object array", *(int *)a);
        }
        if (sd != NULL && dd != NULL && sd[0] == '[' && dd[0] == '[' && ((sd[1] != 'L' && sd[1] != '[') || (dd[1] != 'L' && dd[1] != '[')) && strcmp(sd, dd) != 0) {
            char a1[40], b1[40]; const char *k1 = strchr(kinds, sd[1]), *k2 = strchr(kinds, dd[1]);
            snprintf(a1, sizeof a1, "%s[]", sd[1] == 'L' || sd[1] == '[' ? "object array" : (k1 != NULL ? names[k1 - kinds] : "?"));
            snprintf(b1, sizeof b1, "%s[]", dd[1] == 'L' || dd[1] == '[' ? "object array" : (k2 != NULL ? names[k2 - kinds] : "?"));
            snprintf(m, sizeof m, "arraycopy: type mismatch: can not copy %s into %s", a1, b1);
            nabu_interp_throw_msg("java/lang/ArrayStoreException", "java/lang/RuntimeException", m); frame->has_result = 0; return;
        }
        const char *bad = NULL;
        if (srcPos < 0) { snprintf(m, sizeof m, "arraycopy: source index %d out of bounds for %s", srcPos, sn); bad = m; }
        else if (destPos < 0) { snprintf(m, sizeof m, "arraycopy: destination index %d out of bounds for %s", destPos, dn); bad = m; }
        else if (length < 0) { snprintf(m, sizeof m, "arraycopy: length %d is negative", length); bad = m; }
        else if ((int64_t)srcPos + length > *(int *)src) { snprintf(m, sizeof m, "arraycopy: last source index %lld out of bounds for %s", (long long)srcPos + length, sn); bad = m; }
        else if ((int64_t)destPos + length > *(int *)dest) { snprintf(m, sizeof m, "arraycopy: last destination index %lld out of bounds for %s", (long long)destPos + length, dn); bad = m; }
        if (bad != NULL) { nabu_interp_throw_msg("java/lang/ArrayIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", bad); frame->has_result = 0; return; }
    }
    if (src && dest && length > 0) {
        int esize = ((int *)src)[1] & 0xff;   /* the upper bits are the array class */
        if (esize <= 0) esize = (((int *)dest)[1] & 0xff) > 0 ? (((int *)dest)[1] & 0xff) : (int)sizeof(void *);
        if (srcPos < 0 || destPos < 0 || srcPos + length > *(int *)src || destPos + length > *(int *)dest) {
            nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException");
        } else {
            memmove((char *)dest + 8 + (size_t)destPos * esize, (char *)src + 8 + (size_t)srcPos * esize, (size_t)length * esize);
        }
    }
    frame->has_result = 0;
}

static void native_require_nonnull(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1 || args[0] == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    frame->result = args[0]; frame->has_result = 1;
}
static void native_object_hashCode(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = (void *)(intptr_t)nabu_interp_hash_code(nargs > 0 ? args[0] : NULL);
    frame->has_result = 1;
}

static int numbers_equal(void *a, void *b);
static void native_object_equals(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a = (args != NULL) ? args[0] : NULL;
    void *b = (nargs > 1) ? args[1] : NULL;
    int r = (a == b) ? 1 : 0;
    if (!r && a && b && nabu_interp_array_desc(a) == NULL) {   /* an array equals only itself */
        int de = nabu_interp_call_equals(a, b);   /* an object with its own equals() decides */
        if (de >= 0) r = de;
        else if (numbers_equal(a, b)) r = 1;
        else if ((uintptr_t)a >= 0x100000000ull && (uintptr_t)a < NABU_PTR_LIMIT && (uintptr_t)b >= 0x100000000ull && (uintptr_t)b < NABU_PTR_LIMIT
                 && nabu_compiled_type_name(a) == NULL && nabu_compiled_type_name(b) == NULL) {
            r = strcmp((const char *)a, (const char *)b) == 0;   /* two Strings */
        }
    }
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_system_currentTimeMillis(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef _WIN32
    FILETIME ft; GetSystemTimeAsFileTime(&ft);
    long long t = (((long long)ft.dwHighDateTime << 32) | ft.dwLowDateTime) / 10000LL - 11644473600000LL;
    frame->result = (void *)(intptr_t)t;
#else
    struct timeval tv;
    gettimeofday(&tv, NULL);
    frame->result = (void *)(intptr_t)(tv.tv_sec * 1000LL + tv.tv_usec / 1000);
#endif
    frame->has_result = 1;
}

static void native_system_nanoTime(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef _WIN32
    LARGE_INTEGER freq, now; QueryPerformanceFrequency(&freq); QueryPerformanceCounter(&now);
    frame->result = (void *)(intptr_t)((now.QuadPart / freq.QuadPart) * 1000000000LL + (now.QuadPart % freq.QuadPart) * 1000000000LL / freq.QuadPart);
#else
    struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
    frame->result = (void *)(intptr_t)((int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec);
#endif
    frame->has_result = 1;
}

static void native_system_identityHashCode(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    uintptr_t u = (uintptr_t)obj;   /* for an object what Object.hashCode gives */
    frame->result = (void *)(intptr_t)(u >= 0x100000000ull && u < NABU_PTR_LIMIT ? (int)((u >> 4) & 0x7fffffff) : (int)(intptr_t)obj);
    frame->has_result = 1;
}

static void native_long_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t v = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    char buf[64];
    snprintf(buf, sizeof(buf), "%lld", v);
    frame->result = (void *)strdup(buf);
    frame->has_result = 1;
}

/* Long.toString(long, radix): the JDK's version builds a Latin-1 byte[] for a String of its own */
static void native_long_toString_radix(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t v = (nargs > 0 && args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    int radix = (nargs > 1 && args != NULL) ? (int)(intptr_t)args[1] : 10;
    if (radix < 2 || radix > 36) radix = 10;
    char buf[80]; int pos = 79; buf[pos] = 0;
    int neg = v < 0;
    uint64_t u = neg ? (uint64_t)0 - (uint64_t)v : (uint64_t)v;
    if (u == 0) buf[--pos] = '0';
    while (u != 0) { int d = (int)(u % (uint64_t)radix); buf[--pos] = (char)(d < 10 ? '0' + d : 'a' + d - 10); u /= (uint64_t)radix; }
    if (neg) buf[--pos] = '-';
    frame->result = (void *)strdup(buf + pos);
    frame->has_result = 1;
}

static void __attribute__((unused)) native_long_parseLong(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    int64_t v = s ? atol(s) : 0;
    frame->result = (void *)(intptr_t)v;
    frame->has_result = 1;
}

static void native_double_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    /* args[0] may be double bits */
    int64_t bits = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    double v; memcpy(&v, &bits, sizeof(v));
    frame->result = (void *)nabu_interp_double_to_string(v);
    frame->has_result = 1;
}

static void native_sb_ensureCapacity(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **slot = args != NULL ? sb_slot(args[0]) : NULL;
    if (slot != NULL && nargs > 1) sb_grow_to(slot, (int)(intptr_t)args[1]);
    frame->has_result = 0;
}

static void native_sb_capacity(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    void **slot = sb_slot(obj);
    int cap = slot != NULL ? sb_cap_of(slot) : 16;
    frame->result = (void *)(intptr_t)cap;
    frame->has_result = 1;
}

static void native_sb_reverse(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *obj = (args != NULL) ? args[0] : NULL;
    char *cur = sb_get(obj);
    if (cur && u8_ascii(cur)) {
        int len = (int)strlen(cur);
        for (int i = 0; i < len / 2; i++) { char t = cur[i]; cur[i] = cur[len - 1 - i]; cur[len - 1 - i] = t; }
    } else if (cur) {   /* by character: a surrogate pair stays in order */
        int len = (int)strlen(cur), cp, w = len; char *t = (char *)malloc((size_t)len + 1); t[len] = 0;
        for (const unsigned char *p = (const unsigned char *)cur; *p; ) { int k = u8_decode(p, &cp); w -= k; memcpy(t + w, p, (size_t)k); p += k; }
        memcpy(cur, t, (size_t)len + 1); free(t);
    }
    frame->result = obj;
    frame->has_result = 1;
}

static void native_string_isEmpty(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    int r = (s == NULL || s[0] == 0) ? 1 : 0;
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_bootloader_loadClassOrNull(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *name = (args != NULL) ? (const char *)args[0] : NULL;
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    /* Convert dotted to internal */
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    /* Try to load */
    if (nabu_classfile_load_class(internal) == 0) {
        frame->result = make_class_object(name);
    } else {
        frame->result = NULL;
    }
    frame->has_result = 1;
}

static void native_bootloader_loadClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    /* args: (Module, String) → use args[1] as name */
    const char *name = (nargs > 1 && args[1] != NULL) ? (const char *)args[1] : NULL;
    if (name == NULL && args != NULL && args[0] != NULL) name = (const char *)args[0];
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    if (nabu_classfile_load_class(internal) == 0) {
        frame->result = make_class_object(name);
    } else {
        frame->result = NULL;
    }
    frame->has_result = 1;
}

static void native_true(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = (void *)(intptr_t)1;
    frame->has_result = 1;
}

static int nabu_classfile_load_bytes(unsigned char *buf, int64_t sz, const char *origin);
/* ClassLoader.defineClass(name, bytes, off, len[, pd]): a class made at run time (ByteBuddy, Proxy generators) is loaded from the bytes */
static void native_classloader_defineClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = NULL;
    if (nargs > 0 && loader_id(args[0]) > 0) { loader_define_class_native(frame, args, nargs); return; }
    const char *name = nargs > 1 ? (const char *)args[1] : NULL;
    void *arr = nargs > 2 ? args[2] : NULL;
    int off = nargs > 3 ? (int)(intptr_t)args[3] : 0, len = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    if (arr == NULL || len <= 0 || off < 0 || off + len > *(int *)arr) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", name); return; }
    unsigned char *copy = (unsigned char *)malloc((size_t)len);
    memcpy(copy, (char *)arr + 8 + off, (size_t)len);
    if (nabu_classfile_load_bytes(copy, len, "defineClass") != 0) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", name); return; }
    frame->result = make_class_object(name != NULL ? name : "java/lang/Object");
}
/* the name (internal form) of the class in a class file; 0 when the bytes are no class file */
static int classfile_this_name(const unsigned char *b, int len, char *out, size_t n) {
    if (len < 10 || b[0] != 0xCA || b[1] != 0xFE) return 0;
    int cnt = (b[8] << 8) | b[9], pos = 10;
    int *off = (int *)calloc((size_t)cnt + 1, sizeof(int));
    if (off == NULL) return 0;
    for (int i = 1; i < cnt && pos < len; i++) {
        off[i] = pos; int tag = b[pos];
        switch (tag) {
            case 1: pos += 3 + ((b[pos + 1] << 8) | b[pos + 2]); break;
            case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: pos += 5; break;
            case 5: case 6: pos += 9; i++; break;
            case 15: pos += 4; break;
            default: pos += 3; break;
        }
    }
    int ok = 0;
    if (pos + 6 <= len) {
        int ti = (b[pos + 2] << 8) | b[pos + 3];
        if (ti > 0 && ti < cnt && off[ti] > 0) {
            int ni = (b[off[ti] + 1] << 8) | b[off[ti] + 2];
            if (ni > 0 && ni < cnt && off[ni] > 0) {
                int l = (b[off[ni] + 1] << 8) | b[off[ni] + 2];
                if ((size_t)l < n) { memcpy(out, b + off[ni] + 3, (size_t)l); out[l] = 0; ok = 1; }
            }
        }
    }
    free(off);
    return ok;
}
/* MethodHandles.Lookup.defineClass(byte[]): the class goes into the program like a ClassLoader.defineClass */
/* Lookup.ensureInitialized(Class): runs the static initializer (SharedSecrets.ensureClassInitialized: FileDescriptor registers its access object there). */
static void native_lookup_ensureInitialized(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 1 && args[1] != NULL ? class_handle_name(args[1]) : NULL;
    if (cn != NULL) { char *c = strdup(cn); for (char *q = c; *q; q++) if (*q == '.') *q = '/'; nabu_interp_ensure_clinit(c); free(c); }
    frame->result = nargs > 1 ? args[1] : NULL; frame->has_result = 1;
}
static void native_lookup_defineClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = NULL;
    void *arr = nargs > 1 ? args[1] : NULL; char name[300];
    if (arr == NULL || *(int *)arr <= 0 || !classfile_this_name((unsigned char *)arr + 8, *(int *)arr, name, sizeof name)) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", NULL); return; }
    int len = *(int *)arr; unsigned char *copy = (unsigned char *)malloc((size_t)len); memcpy(copy, (char *)arr + 8, (size_t)len);
    if (nabu_classfile_load_bytes(copy, len, "Lookup.defineClass") != 0) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", name); return; }
    frame->result = make_class_object(name);
}
static void native_classloader_loadClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs > 1 && args != NULL && args[0] != NULL && loader_id(args[0]) > 0) {   /* loadClass(String) calls loadClass(String, boolean), which a loader may override */
        void *a[2] = { args[1], (void *)(intptr_t)0 };
        frame->result = nabu_interp_call_functional(args[0], "loadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", a, 2);
        frame->has_result = 1; return;
    }
    const char *name = NULL;
    if (nargs > 1 && args != NULL && args[1] != NULL) name = (const char *)args[1];
    else if (args != NULL && args[0] != NULL) name = (const char *)args[0];
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    if (nabu_classfile_load_class(internal) == 0 || nabu_classfile_load_class(name) == 0) {
        frame->result = make_class_object(name);
    } else {
        if (internal[0] != '[' && strncmp(internal, "java/", 5) != 0 && strncmp(internal, "javax/", 6) != 0 && strncmp(internal, "jdk/", 4) != 0
                && strncmp(internal, "sun/", 4) != 0 && nabu_interp_find_method(internal, NULL, NULL) == NULL) {
            /* a class of a library or of the program that is not there: code probes for optional classes (Hibernate: Oracle's OsonFactory) */
            nabu_interp_throw_msg("java/lang/ClassNotFoundException", "java/lang/ReflectiveOperationException", name);
            frame->result = NULL; frame->has_result = 1; return;
        }
        /* maybe already loaded; return handle anyway */
        frame->result = make_class_object(name);
    }
    frame->has_result = 1;
}

static void native_integer_toString_radix(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int v = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    int radix = (nargs > 1) ? (int)(intptr_t)args[1] : 10;
    if (radix < 2 || radix > 36) radix = 10;
    char buf[64];
    int i = 0, neg = 0;
    unsigned int uv = (unsigned int)v;
    if (v < 0) { neg = 1; uv = 0u - (unsigned int)v; }   /* Integer.toString(-35, 36) is "-z" */
    if (uv == 0) buf[i++] = '0';
    while (uv > 0) {
        int d = uv % radix;
        buf[i++] = (d < 10) ? '0' + d : 'a' + d - 10;
        uv /= radix;
    }
    if (neg) buf[i++] = '-';
    buf[i] = 0;
    /* reverse */
    for (int a = 0, b = i - 1; a < b; a++, b--) { char t = buf[a]; buf[a] = buf[b]; buf[b] = t; }
    frame->result = (void *)strdup(buf);
    frame->has_result = 1;
}

/* The value of a format argument: an identity boxed int, a boxed long, double or float (objects), a String or null. */
static int fmt_number(void *v, int64_t *i, double *d) {
    char k; int64_t bits;
    if (v == NULL) return 0;
    if (nabu_interp_heap_box(v, &k, &bits)) {
        if (k == 'D') { memcpy(d, &bits, sizeof *d); *i = (int64_t)*d; return 'D'; }
        if (k == 'F') { int32_t b = (int32_t)bits; float fl; memcpy(&fl, &b, sizeof fl); *d = fl; *i = (int64_t)fl; return 'D'; }
        *i = bits; *d = (double)bits; return k == 'I' ? 'I' : 'J';
    }
    { int64_t sv = (int64_t)(intptr_t)v; if (sv >= -2147483648LL && sv < 0x100000000LL) { *i = sv; *d = (double)sv; return 'I'; } }   /* negative ints are sign extended */
    return 0;
}

/* %.Nf as Java does it: the shortest digits that identify the double, rounded HALF_UP to N places (C rounds the exact binary value,
 * so 2.25 gives 2.2 and 1.005 gives 1.00 there, 2.3 and 1.01 in Java). */
static void fmt_fixed_half_up(double v, int prec, char *out, size_t cap) {
    if (v != v || v - v != 0) { snprintf(out, cap, v != v ? "NaN" : (v < 0 ? "-Infinity" : "Infinity")); return; }
    int neg = signbit(v) != 0;
    if (neg) v = -v;
    char e[64]; int p;
    for (p = 0; p < 17; p++) { snprintf(e, sizeof e, "%.*e", p, v); if (strtod(e, NULL) == v) break; }
    char digits[32]; int nd = 0;
    for (const char *q = e; *q && *q != 'e'; q++) if (*q >= '0' && *q <= '9') digits[nd++] = *q;
    int point = atoi(strchr(e, 'e') + 1) + 1;   /* the decimal point sits after this many digits */
    if (v == 0) { nd = 1; digits[0] = '0'; point = 1; }
    char ip[400], fp[400]; int il = 0, fl = 0;
    if (point > 0) { for (int i = 0; i < point && il < 380; i++) ip[il++] = i < nd ? digits[i] : '0'; for (int i = point; i < nd && fl < 380; i++) fp[fl++] = digits[i]; }
    else { ip[il++] = '0'; for (int i = point; i < 0 && fl < 380; i++) fp[fl++] = '0'; for (int i = 0; i < nd && fl < 380; i++) fp[fl++] = digits[i]; }
    int up = fl > prec && fp[prec] >= '5';
    if (prec > 380) prec = 380;
    while (fl < prec) fp[fl++] = '0';
    fl = prec;
    if (up) {
        int i = fl - 1;
        for (; i >= 0; i--) { if (fp[i] == '9') fp[i] = '0'; else { fp[i]++; break; } }
        if (i < 0) {
            int j = il - 1;
            for (; j >= 0; j--) { if (ip[j] == '9') ip[j] = '0'; else { ip[j]++; break; } }
            if (j < 0) { memmove(ip + 1, ip, (size_t)il); ip[0] = '1'; il++; }
        }
    }
    ip[il] = 0; fp[fl] = 0;
    snprintf(out, cap, "%s%s%s%s", neg ? "-" : "", ip, fl > 0 ? "." : "", fp);
}

/* Digits with a comma between the groups of three (the ',' flag). */
static void fmt_group(char *digits, char *out, size_t cap) {
    const char *sign = digits[0] == '-' ? "-" : "";
    const char *d = digits[0] == '-' ? digits + 1 : digits;
    size_t n = strlen(d), o = 0;
    for (const char *q = sign; *q && o + 1 < cap; q++) out[o++] = *q;
    for (size_t k = 0; k < n && o + 2 < cap; k++) { if (k > 0 && (n - k) % 3 == 0) out[o++] = ','; out[o++] = d[k]; }
    out[o] = 0;
}

/* ---- String.format: a port of java.util.Formatter's rules for the conversions b h s c d o x e f g a(no) % n ----
 * %[index$][flags][width][.precision]conversion, flags - # + space 0 , ( <, argument index forms n$ and <, and the exceptions
 * MissingFormatArgument, IllegalFormatConversion and UnknownFormatConversion. Floating point values are formatted from the shortest digits
 * that identify the double (as Double.toString does), rounded HALF_UP, like the JDK. */
typedef struct { char *p; size_t len, cap; } fb_t;
static void fb_add(fb_t *b, const char *s, size_t n) {
    if (b->len + n + 1 > b->cap) { b->cap = (b->len + n + 1) * 2; b->p = (char *)realloc(b->p, b->cap); }
    memcpy(b->p + b->len, s, n); b->len += n; b->p[b->len] = 0;
}
static void fb_str(fb_t *b, const char *s) { fb_add(b, s, strlen(s)); }
typedef struct { int kind; int64_t i; double d; char *text; const char *cls; } farg_t;   /* kind: 0 null, I int, J long, D double/float, B BigInteger, M BigDecimal, C char, Z boolean, S other */
static void fmt_classify(void *v, farg_t *a) {
    memset(a, 0, sizeof *a);
    if (v == NULL) return;
    int bk = nabu_box_kind(v);
    if (bk == 1) { a->kind = 'Z'; a->i = ((uintptr_t)v & 1) != 0; a->cls = "java/lang/Boolean"; return; }
    if (bk == 2) { a->kind = 'C'; a->i = (int64_t)((uintptr_t)v & 0xffff); a->cls = "java/lang/Character"; return; }
    if (bk >= 4) { a->kind = 'I'; a->i = (int64_t)(intptr_t)nabu_unbox(v); a->cls = bk == 4 ? "java/lang/Byte" : "java/lang/Short"; return; }
    if (bk == 3) {
        int t = (int)((uintptr_t)v & 3);
        if (t == 1 || t == 2) { a->kind = 'D'; a->d = 0.0; a->cls = t == 1 ? "java/lang/Double" : "java/lang/Float"; }
        else { a->kind = 'I'; a->i = 0; a->cls = "java/lang/Integer"; }
        return;
    }
    char k; int64_t bits;
    if (nabu_interp_heap_box(v, &k, &bits)) {
        if (k == 'D') { a->kind = 'D'; memcpy(&a->d, &bits, sizeof a->d); a->cls = "java/lang/Double"; }
        else if (k == 'F') { int32_t b = (int32_t)bits; float fl; memcpy(&fl, &b, sizeof fl); a->kind = 'D'; a->d = fl; a->cls = "java/lang/Float"; }
        else if (k == 'I') { a->kind = 'I'; a->i = bits; a->cls = "java/lang/Integer"; }
        else { a->kind = 'J'; a->i = bits; a->cls = "java/lang/Long"; }
        return;
    }
    { int64_t sv = (int64_t)(intptr_t)v; if (sv >= -2147483648LL && sv < 0x100000000LL) { a->kind = 'I'; a->i = sv; a->cls = "java/lang/Integer"; return; } }
    const char *tn = nabu_compiled_type_name(v);
    if (tn != NULL && strcmp(tn, "java/math/BigInteger") == 0) { a->kind = 'B'; a->cls = tn; return; }
    if (tn != NULL && strcmp(tn, "java/math/BigDecimal") == 0) { a->kind = 'M'; a->cls = tn; return; }
    a->kind = 'S'; a->cls = tn != NULL ? tn : "java/lang/String";
}
static void fmt_throw(const char *cls, const char *super, const char *msg) {
    nabu_classfile_load_class(cls);
    nabu_interp_throw_msg(cls, super, msg);
}
static void fmt_illegal_conv(int conv, const char *cls) {
    char m[300]; snprintf(m, sizeof m, "%c != %s", conv, cls); for (char *q = m; *q; q++) if (*q == '/') *q = '.';
    fmt_throw("java/util/IllegalFormatConversionException", "java/util/IllegalFormatException", m);
    nabu_interp_pending_set_field("java/util/IllegalFormatConversionException", "c", (void *)(intptr_t)conv);   /* its getMessage() is made of c and arg */
    nabu_interp_pending_set_field("java/util/IllegalFormatConversionException", "arg", nabu_class_object_for_name(cls));
}
/* the decimal digits of a number: digits without leading zeros, and where the point sits (value = 0.DIGITS * 10^point) */
typedef struct { char dig[420]; int nd; int point; int neg; int special; /* 1 NaN, 2 Infinity */ } fdig_t;
static void fd_from_double(double v, fdig_t *f) {
    memset(f, 0, sizeof *f);
    if (v != v) { f->special = 1; return; }
    f->neg = signbit(v) != 0;
    if (v - v != 0) { f->special = 2; return; }
    if (f->neg) v = -v;
    if (v == 0) { f->nd = 0; f->point = 1; return; }
    char e[64]; int p;
    for (p = 0; p < 17; p++) { snprintf(e, sizeof e, "%.*e", p, v); if (strtod(e, NULL) == v) break; }
    for (const char *q = e; *q && *q != 'e'; q++) if (*q >= '0' && *q <= '9' && f->nd < 30) f->dig[f->nd++] = *q;
    f->point = atoi(strchr(e, 'e') + 1) + 1;
    while (f->nd > 1 && f->dig[f->nd - 1] == '0') f->nd--;
}
static void fd_from_plain(const char *s, fdig_t *f) {   /* "-123.4500" */
    memset(f, 0, sizeof *f);
    if (*s == '-') { f->neg = 1; s++; }
    int seen_point = 0, ip = 0, lead = 1;
    for (; *s; s++) {
        if (*s == '.') { seen_point = 1; continue; }
        if (*s < '0' || *s > '9') continue;
        if (!seen_point) ip++;
        if (lead && *s == '0') { if (seen_point) f->point--; else ip--; continue; }
        lead = 0;
        if (f->nd < 410) f->dig[f->nd++] = *s;
    }
    f->point += ip;
    if (f->nd == 0) f->point = 1;
    while (f->nd > 1 && f->dig[f->nd - 1] == '0') f->nd--;
}
/* keep `n` digits, rounding HALF_UP (n may be 0 or negative: the value rounds to zero or to one unit) */
static void fd_round(fdig_t *f, int n) {
    if (f->nd <= n) return;
    if (n < 0) { f->nd = 0; return; }
    int up = f->dig[n] >= '5';
    f->nd = n;
    if (up) {
        int i = n - 1;
        for (; i >= 0; i--) { if (f->dig[i] == '9') f->dig[i] = '0'; else { f->dig[i]++; break; } }
        if (i < 0) { memmove(f->dig + 1, f->dig, (size_t)f->nd); f->dig[0] = '1'; f->nd++; f->point++; }
    }
    while (f->nd > 1 && f->dig[f->nd - 1] == '0') f->nd--;
    if (f->nd == 1 && f->dig[0] == '0') f->nd = 0;
}
static char fd_at(const fdig_t *f, int i) { return i >= 0 && i < f->nd ? f->dig[i] : '0'; }
static void fd_fixed(fdig_t *f, int prec, fb_t *out, int group) {   /* integer part, '.', prec digits */
    fd_round(f, f->point + prec);
    char ip[420]; int il = 0;
    if (f->nd == 0 || f->point <= 0) ip[il++] = '0';
    else for (int i = 0; i < f->point && il < 410; i++) ip[il++] = fd_at(f, i);
    ip[il] = 0;
    if (group) { char g[640]; fmt_group(ip, g, sizeof g); fb_str(out, g); } else fb_add(out, ip, (size_t)il);
    if (prec > 0) {
        fb_add(out, ".", 1);
        for (int k = 0; k < prec; k++) { char c = f->nd == 0 ? '0' : fd_at(f, f->point + k); fb_add(out, &c, 1); }
    }
}
static void fd_sci(fdig_t *f, int prec, fb_t *out) {   /* d.ddd e+XX */
    if (f->nd == 0) { fb_add(out, "0", 1); if (prec > 0) { fb_add(out, ".", 1); for (int k = 0; k < prec; k++) fb_add(out, "0", 1); } fb_str(out, "e+00"); return; }
    fd_round(f, prec + 1);
    char c = fd_at(f, 0); fb_add(out, &c, 1);
    if (prec > 0) { fb_add(out, ".", 1); for (int k = 1; k <= prec; k++) { c = fd_at(f, k); fb_add(out, &c, 1); } }
    int e = f->point - 1; char eb[16]; snprintf(eb, sizeof eb, "e%c%02d", e < 0 ? '-' : '+', e < 0 ? -e : e); fb_str(out, eb);
}
enum { FF_LEFT = 1, FF_ALT = 2, FF_PLUS = 4, FF_SPACE = 8, FF_ZERO = 16, FF_GROUP = 32, FF_PAREN = 64 };
static void fmt_upper(char *s) { for (char *q = s; *q; q++) *q = (char)toupper((unsigned char)*q); }
/* a number: sign, prefix, digits, padded to the width as the flags say */
static void fmt_emit_num(fb_t *out, const char *body, int neg, const char *prefix, int flags, int width, int upper, int allow_zero) {
    const char *sign = neg ? ((flags & FF_PAREN) ? "(" : "-") : (flags & FF_PLUS) ? "+" : (flags & FF_SPACE) ? " " : "";
    const char *suffix = neg && (flags & FF_PAREN) ? ")" : "";
    size_t total = strlen(sign) + strlen(prefix) + strlen(body) + strlen(suffix);
    size_t pad = (width > 0 && (size_t)width > total) ? (size_t)width - total : 0;
    fb_t t = {0};
    fb_add(&t, "", 0);
    if (flags & FF_LEFT) { fb_str(&t, sign); fb_str(&t, prefix); fb_str(&t, body); fb_str(&t, suffix); for (size_t k = 0; k < pad; k++) fb_add(&t, " ", 1); }
    else if ((flags & FF_ZERO) && allow_zero) { fb_str(&t, sign); fb_str(&t, prefix); for (size_t k = 0; k < pad; k++) fb_add(&t, "0", 1); fb_str(&t, body); fb_str(&t, suffix); }
    else { for (size_t k = 0; k < pad; k++) fb_add(&t, " ", 1); fb_str(&t, sign); fb_str(&t, prefix); fb_str(&t, body); fb_str(&t, suffix); }
    if (upper) fmt_upper(t.p);
    fb_str(out, t.p); free(t.p);
}
/* a text: cut to the precision, padded to the width */
static void fmt_emit_text(fb_t *out, const char *text, int flags, int width, int prec, int upper) {
    char *own = strdup(text);
    if (prec >= 0) {
        if (!u8_ascii(own)) { int pn; uint16_t *pu = u16_from(own, &pn); if (prec < pn) { char *cut = u8_from(pu, 0, prec); free(own); own = cut; } free(pu); }
        else if ((size_t)prec < strlen(own)) own[prec] = 0;
    }
    if (upper) {
        if (u8_ascii(own)) fmt_upper(own);
        else {   /* as String.toUpperCase: the sharp s is "SS" */
            int pn; uint16_t *pu = u16_from(own, &pn); uint16_t *up = (uint16_t *)malloc(sizeof(uint16_t) * (size_t)(2 * pn + 1)); int un = 0;
            for (int k = 0; k < pn; k++) { if (pu[k] == 0xDF) { up[un++] = 'S'; up[un++] = 'S'; } else up[un++] = (uint16_t)cp_upper(pu[k]); }
            free(own); own = u8_from(up, 0, un); free(pu); free(up);
        }
    }
    size_t pw = u8_ascii(own) ? strlen(own) : (size_t)u16_count(own);
    size_t pad = (width > 0 && (size_t)width > pw) ? (size_t)width - pw : 0;
    if (!(flags & FF_LEFT)) for (size_t k = 0; k < pad; k++) fb_add(out, " ", 1);
    fb_str(out, own);
    if (flags & FF_LEFT) for (size_t k = 0; k < pad; k++) fb_add(out, " ", 1);
    free(own);
}
static int fmt_hash(void *v, farg_t *a) {
    switch (a->kind) {
        case 'I': return (int32_t)a->i;
        case 'J': return (int32_t)(a->i ^ (int64_t)((uint64_t)a->i >> 32));
        case 'Z': return a->i ? 1231 : 1237;
        case 'C': return (int32_t)a->i;
        case 'D': { uint64_t b; memcpy(&b, &a->d, 8); return (int32_t)(b ^ (b >> 32)); }
    }
    const char *tn = nabu_compiled_type_name(v);
    if (tn == NULL) { int n; uint16_t *u = u16_from((const char *)v, &n); int32_t h = 0; for (int k = 0; k < n; k++) h = 31 * h + u[k]; free(u); return h; }
    void *ca[1] = { v };
    return (int)(intptr_t)nabu_interp_invoke_by_name(tn, "hashCode", "()I", ca, 1);
}
static int format_in_fallback = 0;   /* the Formatter of the JDK does not call this native again for its own work */
static __thread void *format_locale; static __thread int format_locale_given;   /* of the format call that takes a Locale */
/* The JDK's Formatter, as bytecode; done stays 0 when it is not there. */
static void *format_with_jdk(void *loc, const char *fmt, void *arr, int *done) {
    nabu_classfile_load_class("java/util/Formatter");
    nabu_interp_method_t *fi = nabu_interp_resolve_in_hierarchy("java/util/Formatter", "<init>", "()V", 0);
    nabu_interp_method_t *ff = nabu_interp_find_method("java/util/Formatter", "format", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/util/Formatter;");   /* the bytecode, not the native of this file */
    nabu_interp_method_t *ft = nabu_interp_resolve_in_hierarchy("java/util/Formatter", "toString", "()Ljava/lang/String;", 0);
    void *fo = fi != NULL ? nabu_interp_new_object("java/util/Formatter") : NULL;
    if (fo == NULL || ff == NULL || ff->code == NULL || ft == NULL) return NULL;
    *done = 1;
    format_in_fallback = 1;
    void *ia[1] = { fo }; nabu_interp_invoke(fi, ia, 1);
    void *fa[4] = { fo, loc, (void *)fmt, arr }; void *fr = nabu_interp_invoke(ff, fa, 4);
    void *res = NULL;
    if (fr != NULL) { void *ta[1] = { fo }; res = nabu_interp_invoke(ft, ta, 1); }   /* NULL: an exception of the Formatter is pending */
    format_in_fallback = 0;
    return res != NULL ? (void *)strdup((const char *)res) : NULL;
}
static void *system_properties(void);
static void *props_call(const char *name, const char *desc, void *a0, void *a1);
/* Locale.getDefault(FORMAT). While the program has not touched Locale that is the locale of the system; NULL for English, which
 * is what the formatting here writes by itself. */
static void *default_format_locale(void) {
    void **slot = (void **)nabu_interp_static_address("java/util/Locale", "defaultFormatLocale");
    if (slot != NULL && *slot != NULL) return *slot;
    static void *of_system; static int asked;
    if (!asked) {
        asked = 1;
        system_properties();
        const char *language = (const char *)props_call("getProperty", "(Ljava/lang/String;)Ljava/lang/String;", (void *)strdup("user.language.format"), NULL);
        const char *country = (const char *)props_call("getProperty", "(Ljava/lang/String;)Ljava/lang/String;", (void *)strdup("user.country.format"), NULL);
        if (language != NULL && strcmp(language, "en") != 0) {
            nabu_classfile_load_class("java/util/Locale");
            void *a[2] = { (void *)strdup(language), (void *)strdup(country != NULL ? country : "") };
            of_system = nabu_interp_invoke_by_name("java/util/Locale", "of", "(Ljava/lang/String;Ljava/lang/String;)Ljava/util/Locale;", a, 2);
        }
    }
    return of_system;
}
/* Whether numbers of this locale are written otherwise than in English. */
static int format_needs_locale(void *loc) {
    static void *last; static int last_needs;
    if (loc == NULL) return 0;
    if (loc == last) return last_needs;
    void *a[1] = { loc };
    const char *lang = (const char *)nabu_interp_invoke_by_name("java/util/Locale", "getLanguage", "()Ljava/lang/String;", a, 1);
    last = loc; last_needs = lang != NULL && lang[0] != 0 && strcmp(lang, "en") != 0;
    return last_needs;
}
static void *format_core(const char *fmt, void *arr) {
    int explicit = format_locale_given; void *locale = format_locale;
    format_locale_given = 0; format_locale = NULL;
    if (!format_in_fallback && fmt != NULL) {
        void *loc = explicit ? locale : default_format_locale();
        if (format_needs_locale(loc)) { int done = 0; void *res = format_with_jdk(loc, fmt, arr, &done); if (done) return res; }
    }
    void **fargs = NULL; int fargc = 0;
    if (arr != NULL) { fargs = (void **)((char *)arr + 8); fargc = *(int *)arr; }
    fb_t out = {0}; fb_add(&out, "", 0);
    int ordinary = 0, last = -1;
    for (const char *p = fmt; *p; ) {
        if (*p != '%') { fb_add(&out, p, 1); p++; continue; }
        const char *sp = p + 1;
        int index = 0, flags = 0, width = 0, prec = -1, prev = 0;
        { const char *q = sp; int n = 0; while (*q >= '0' && *q <= '9') n = n * 10 + (*q++ - '0'); if (*q == '$' && q > sp) { index = n; sp = q + 1; } }
        for (;; sp++) {
            if (*sp == '-') flags |= FF_LEFT; else if (*sp == '#') flags |= FF_ALT; else if (*sp == '+') flags |= FF_PLUS; else if (*sp == ' ') flags |= FF_SPACE;
            else if (*sp == '0') flags |= FF_ZERO; else if (*sp == ',') flags |= FF_GROUP; else if (*sp == '(') flags |= FF_PAREN; else if (*sp == '<') prev = 1; else break;
        }
        while (*sp >= '0' && *sp <= '9') width = width * 10 + (*sp++ - '0');
        if (*sp == '.') { sp++; prec = 0; while (*sp >= '0' && *sp <= '9') prec = prec * 10 + (*sp++ - '0'); }
        int conv = (unsigned char)*sp;
        char specText[80];
        { size_t sl = (size_t)(sp - p) + (conv ? 1 : 0); if (sl >= sizeof specText) sl = sizeof specText - 1; memcpy(specText, p, sl); specText[sl] = 0; }
        if (conv != 0 && strchr("tTaA", conv) && !format_in_fallback) {   /* date and time conversions and %a: the JDK's own Formatter, as bytecode */
            int done = 0; void *res = format_with_jdk(explicit ? locale : default_format_locale(), fmt, arr, &done);
            if (done) { free(out.p); return res; }
        }
        if (conv == 0 || !strchr("bBhHsScCdoxXeEfgG%n", conv)) {
            char m[40]; snprintf(m, sizeof m, "Conversion = '%c'", conv ? conv : '%');
            fmt_throw("java/util/UnknownFormatConversionException", "java/util/IllegalFormatException", m);
            { char cs[8]; snprintf(cs, sizeof cs, "%c", conv ? conv : '%'); nabu_interp_pending_set_field("java/util/UnknownFormatConversionException", "s", strdup(cs)); }
            free(out.p); return NULL;
        }
        p = sp + 1;
        if (conv == 'n') {
#ifdef _WIN32
            fb_add(&out, "\r\n", 2);
#else
            fb_add(&out, "\n", 1);
#endif
            continue; }
        if (conv == '%') { fmt_emit_text(&out, "%", flags, width, -1, 0); continue; }
        int ai = prev ? last : index > 0 ? index - 1 : ordinary++;
        if (ai < 0 || ai >= fargc) {
            char m[120]; snprintf(m, sizeof m, "Format specifier '%s'", specText);
            fmt_throw("java/util/MissingFormatArgumentException", "java/util/IllegalFormatException", m);
            nabu_interp_pending_set_field("java/util/MissingFormatArgumentException", "s", strdup(specText));
            free(out.p); return NULL;
        }
        last = ai;
        void *v = fargs[ai]; farg_t a; fmt_classify(v, &a);
        int upper = conv >= 'A' && conv <= 'Z';
        int lc = tolower(conv);
        if (lc == 'b') fmt_emit_text(&out, a.kind == 0 ? "false" : a.kind == 'Z' ? (a.i ? "true" : "false") : "true", flags, width, prec, upper);
        else if (lc == 'h') { if (a.kind == 0) fmt_emit_text(&out, "null", flags, width, prec, upper); else { char h[16]; snprintf(h, sizeof h, "%x", (unsigned)fmt_hash(v, &a)); fmt_emit_text(&out, h, flags, width, prec, upper); } }
        else if (lc == 's') {
            if (a.kind == 0) fmt_emit_text(&out, "null", flags, width, prec, upper);
            else { char *t = nabu_interp_object_to_string(v); fmt_emit_text(&out, t != NULL ? t : "null", flags, width, prec, upper); free(t); }
        } else if (lc == 'c') {
            if (a.kind == 0) fmt_emit_text(&out, "null", flags, width, prec, upper);
            else if (a.kind == 'C' || a.kind == 'I') { char cb[8]; int w = u8_put((int)a.i, cb); cb[w] = 0; fmt_emit_text(&out, cb, flags, width, -1, upper); }
            else { fmt_illegal_conv(conv, a.cls); free(out.p); return NULL; }
        } else if (lc == 'd') {
            if (a.kind == 0) { fmt_emit_text(&out, "null", flags, width, -1, 0); continue; }
            char num[512]; int neg = 0;
            if (a.kind == 'I' || a.kind == 'J') { neg = a.i < 0; unsigned long long m = neg ? 0ULL - (unsigned long long)a.i : (unsigned long long)a.i; snprintf(num, sizeof num, "%llu", m); }
            else if (a.kind == 'B') { char *t = nabu_interp_object_to_string(v); const char *d = t != NULL ? t : "0"; neg = *d == '-'; snprintf(num, sizeof num, "%s", neg ? d + 1 : d); free(t); }
            else { fmt_illegal_conv(conv, a.cls); free(out.p); return NULL; }
            char g[700]; if (flags & FF_GROUP) { fmt_group(num, g, sizeof g); } else snprintf(g, sizeof g, "%s", num);
            fmt_emit_num(&out, g, neg, "", flags, width, 0, 1);
        } else if (lc == 'x' || lc == 'o') {
            if (a.kind == 0) { fmt_emit_text(&out, "null", flags, width, -1, 0); continue; }
            char num[600]; int neg = 0;
            if (a.kind == 'I') { unsigned uv = (unsigned)(uint32_t)a.i; if (strcmp(a.cls, "java/lang/Byte") == 0) uv &= 0xffu; else if (strcmp(a.cls, "java/lang/Short") == 0) uv &= 0xffffu; snprintf(num, sizeof num, lc == 'x' ? "%x" : "%o", uv); }
            else if (a.kind == 'J') snprintf(num, sizeof num, lc == 'x' ? "%llx" : "%llo", (unsigned long long)a.i);
            else if (a.kind == 'B') { void *ca[2] = { v, (void *)(intptr_t)(lc == 'x' ? 16 : 8) }; char *t = (char *)nabu_interp_invoke_by_name("java/math/BigInteger", "toString", "(I)Ljava/lang/String;", ca, 2); const char *d = t != NULL ? t : "0"; neg = *d == '-'; snprintf(num, sizeof num, "%s", neg ? d + 1 : d); }
            else { fmt_illegal_conv(conv, a.cls); free(out.p); return NULL; }
            fmt_emit_num(&out, num, neg, (flags & FF_ALT) ? (lc == 'x' ? "0x" : "0") : "", flags, width, upper, 1);
        } else {   /* e f g */
            if (a.kind == 0) { fmt_emit_text(&out, "null", flags, width, -1, 0); continue; }
            fdig_t f;
            if (a.kind == 'D') fd_from_double(a.d, &f);
            else if (a.kind == 'M') { void *ca[1] = { v }; char *t = (char *)nabu_interp_invoke_by_name("java/math/BigDecimal", "toPlainString", "()Ljava/lang/String;", ca, 1); fd_from_plain(t != NULL ? t : "0", &f); }
            else { fmt_illegal_conv(conv, a.cls); free(out.p); return NULL; }
            if (f.special) { fmt_emit_num(&out, f.special == 1 ? "NaN" : "Infinity", f.special == 2 && f.neg, "", flags, width, upper, 0); continue; }
            fb_t body = {0}; fb_add(&body, "", 0);
            if (lc == 'f') fd_fixed(&f, prec < 0 ? 6 : prec, &body, (flags & FF_GROUP) != 0);
            else if (lc == 'e') fd_sci(&f, prec < 0 ? 6 : prec, &body);
            else {
                int pr = prec < 0 ? 6 : prec == 0 ? 1 : prec;
                if (f.nd == 0) fd_fixed(&f, pr - 1, &body, (flags & FF_GROUP) != 0);
                else {
                    fd_round(&f, pr);
                    int e = f.point - 1;
                    if (e < -4 || e >= pr) fd_sci(&f, pr - 1, &body); else fd_fixed(&f, pr - f.point, &body, (flags & FF_GROUP) != 0);
                }
            }
            fmt_emit_num(&out, body.p, f.neg, "", flags, width, upper, 1);
            free(body.p);
        }
    }
    return out.p;
}
static void native_string_format(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *fmt = (args != NULL && nargs > 0) ? (const char *)args[0] : NULL;
    if (fmt == NULL) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    frame->result = format_core(fmt, nargs > 1 ? args[1] : NULL); frame->has_result = 1;
}
static void native_string_format_l(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (Locale, String, Object[]) */
    const char *fmt = (args != NULL && nargs > 1) ? (const char *)args[1] : NULL;
    if (fmt == NULL) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    format_locale = args[0]; format_locale_given = 1;
    frame->result = format_core(fmt, nargs > 2 ? args[2] : NULL); frame->has_result = 1;
}

/* Double/Float bit conversions: a double is carried as its raw bits and a float as its raw int bits, so most are the identity. */
static void native_bits_identity(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = nargs > 0 ? args[0] : NULL; frame->has_result = 1; }
static void native_double_toLongBits(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t b = nargs > 0 ? (int64_t)(intptr_t)args[0] : 0; double d; memcpy(&d, &b, sizeof d);
    if (d != d) b = 0x7ff8000000000000LL;
    frame->result = (void *)(intptr_t)b; frame->has_result = 1;
}
static void native_float_toIntBits(nabu_interp_frame_t *frame, void **args, int nargs) {
    int b = nargs > 0 ? (int)(intptr_t)args[0] : 0; float f; memcpy(&f, &b, sizeof f);
    if (f != f) b = 0x7fc00000;
    frame->result = (void *)(intptr_t)b; frame->has_result = 1;
}
/* ---- Resources: Class.getResourceAsStream / ClassLoader.getResourceAsStream ----
 * Read from the directories and jars of NABU_CLASSPATH, then from the class files of the JDK (NABU_DEV_DIR/jdkclasses/classes, where
 * currency.data and the other resources of java.base are). The stream is a ByteArrayInputStream of the bytes, so the JDK classes must be
 * loadable; where they are not (an executable without them), the answer is null as before. */
static void *str_new_array(int n, int esize);
static void register_trace_natives(void);
static unsigned char *resource_file(const char *path, size_t *len) {
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
    if (sz < 0) { fclose(f); return NULL; }
    unsigned char *b = (unsigned char *)malloc((size_t)sz + 1);
    size_t n = fread(b, 1, (size_t)sz, f);
    fclose(f);
    *len = n;
    return b;
}
static unsigned char *resource_bytes(const char *name, size_t *len) {
    const char *cp = getenv("NABU_CLASSPATH");
    if (cp != NULL && *cp) {
        char *copy = strdup(cp), *save = NULL;
        for (char *dir = strtok_r(copy, NABU_CP_SEP, &save); dir != NULL; dir = strtok_r(NULL, NABU_CP_SEP, &save)) {
            unsigned char *b;
            if (is_jar_path(dir)) b = zip_read(dir, name, len);
            else { char path[1200]; snprintf(path, sizeof path, "%s/%s", dir, name); b = resource_file(path, len); }
            if (b != NULL) { free(copy); return b; }
        }
        free(copy);
    }
    char path[1200];
    snprintf(path, sizeof path, "%s/jdkclasses/classes/%s", nabu_dev_dir(), name);
    return resource_file(path, len);
}
static void *resource_stream(const char *name) {
    size_t n = 0;
    unsigned char *b = resource_bytes(name, &n);
    if (b == NULL) return NULL;
    if (nabu_classfile_load_class("java/io/ByteArrayInputStream") != 0) { free(b); return NULL; }
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/io/ByteArrayInputStream", "<init>", "([B)V", 0);
    void *o = nabu_interp_new_object("java/io/ByteArrayInputStream");
    if (init == NULL || o == NULL) { free(b); return NULL; }
    void *arr = str_new_array((int)n, 1);
    memcpy((char *)arr + 8, b, n);
    free(b);
    void *ia[2] = { o, arr };
    nabu_interp_invoke(init, ia, 2);
    return o;
}
static void native_class_getResourceAsStream(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    const char *nm = nargs > 1 && args[1] != NULL ? (const char *)args[1] : NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nm == NULL) return;
    char full[1100];
    if (nm[0] == '/') snprintf(full, sizeof full, "%s", nm + 1);
    else {
        char pkg[600]; pkg[0] = 0;
        if (cn != NULL) { snprintf(pkg, sizeof pkg, "%s", cn); char *sl = strrchr(pkg, '/'); if (sl != NULL) sl[1] = 0; else pkg[0] = 0; for (char *q = pkg; *q; q++) if (*q == '.') *q = '/'; }
        snprintf(full, sizeof full, "%s%s", pkg, nm);
    }
    frame->result = resource_stream(full);
}
static void native_loader_getResourceAsStream(nabu_interp_frame_t *frame, void **args, int nargs) {   /* instance: (this, name) */
    const char *nm = nargs > 1 && args[1] != NULL ? (const char *)args[1] : NULL;
    frame->has_result = 1; frame->result = nm != NULL ? resource_stream(nm[0] == '/' ? nm + 1 : nm) : NULL;
}
static void native_loader_getSystemResourceAsStream(nabu_interp_frame_t *frame, void **args, int nargs) {   /* static: (name) */
    const char *nm = nargs > 0 && args[0] != NULL ? (const char *)args[0] : NULL;
    frame->has_result = 1; frame->result = nm != NULL ? resource_stream(nm[0] == '/' ? nm + 1 : nm) : NULL;
}
/* ---- java.lang.management: the platform MXBeans that a program asks for without needing the real VM numbers ---- */
static void native_noop_void(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 0; }
static void native_mgmt_version(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)nabu_interp_intern("4.0"); frame->has_result = 1; }
static void native_mgmt_zero(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }
static void native_mgmt_no_args(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = str_new_array(0, 8); nabu_interp_tag_array(frame->result, "[Ljava/lang/String;"); frame->has_result = 1; }
/* ModuleLayer.boot(): the JDK has the layer of the boot modules in System.bootLayer; the interpreter has no module system, so it is the empty layer. */
static void native_modulelayer_boot(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = nabu_interp_get_static("java/lang/ModuleLayer", "EMPTY_LAYER"); frame->has_result = 1;
}
/* ---- Class.getPackage ----
 * A Package per package name, made once with no module (the JDK way needs the class loader and the module system). */
typedef struct { char *name; void *pkg; } package_cache_t;
static package_cache_t *package_cache = NULL; static size_t package_cache_n = 0, package_cache_cap = 0;
static void native_class_getPackage(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    frame->has_result = 1; frame->result = NULL;
    if (cn == NULL || cn[0] == '[' ) return;
    char pkg[300]; snprintf(pkg, sizeof pkg, "%s", cn);
    char *sl = strrchr(pkg, '/'); if (sl == NULL) { char *dt = strrchr(pkg, '.'); if (dt != NULL) sl = dt; }
    if (sl == NULL) { pkg[0] = 0; } else *sl = 0;
    for (char *q = pkg; *q; q++) if (*q == '/') *q = '.';
    if (pkg[0] == 0 && (strcmp(cn, "int") == 0 || strcmp(cn, "long") == 0 || strcmp(cn, "boolean") == 0 || strcmp(cn, "double") == 0 || strcmp(cn, "float") == 0
            || strcmp(cn, "short") == 0 || strcmp(cn, "byte") == 0 || strcmp(cn, "char") == 0 || strcmp(cn, "void") == 0)) return;   /* a primitive has none */
    for (size_t i = 0; i < package_cache_n; i++) if (strcmp(package_cache[i].name, pkg) == 0) { frame->result = package_cache[i].pkg; return; }
    if (nabu_classfile_load_class("java/lang/Package") != 0) return;
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/lang/Package", "<init>", "(Ljava/lang/String;Ljava/lang/Module;)V", 0);
    void *o = nabu_interp_new_object("java/lang/Package");
    if (init == NULL || o == NULL) return;
    void *ia[3] = { o, (void *)nabu_interp_intern(pkg), NULL };
    nabu_interp_invoke(init, ia, 3);
    if (package_cache_n >= package_cache_cap) { package_cache_cap = package_cache_cap ? package_cache_cap * 2 : 64; package_cache = (package_cache_t *)realloc(package_cache, package_cache_cap * sizeof *package_cache); }
    package_cache[package_cache_n].name = strdup(pkg); package_cache[package_cache_n].pkg = o; package_cache_n++;
    frame->result = o;
}
/* ---- ResourceBundle.getBundle ----
 * The JDK implementation wants the module of the caller (weak references, ServiceLoader); here a bundle is the class of that name
 * (a ListResourceBundle) or the file <name>.properties on the class path (a PropertyResourceBundle), found once. The locale is not
 * looked at: the base bundle of the name. */
typedef struct { char *name; void *bundle; } bundle_cache_t;
static bundle_cache_t *bundle_cache = NULL; static size_t bundle_cache_n = 0, bundle_cache_cap = 0;
static void native_resourcebundle_getBundle(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *nm = nargs > 0 ? (const char *)args[0] : NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nm == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    for (size_t i = 0; i < bundle_cache_n; i++) if (strcmp(bundle_cache[i].name, nm) == 0) { frame->result = bundle_cache[i].bundle; return; }
    char path[1100]; snprintf(path, sizeof path, "%s", nm);
    for (char *q = path; *q; q++) if (*q == '.') *q = '/';
    void *bundle = NULL;
    if (nabu_classfile_load_class(path) == 0) {
        nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy(path, "<init>", "()V", 0);
        void *o = nabu_interp_new_object(path);
        if (init != NULL && o != NULL) { void *ia[1] = { o }; nabu_interp_invoke(init, ia, 1); bundle = o; }
    }
    if (bundle == NULL) {
        char file[1120]; snprintf(file, sizeof file, "%s.properties", path);
        void *is = resource_stream(file);
        if (is != NULL && nabu_classfile_load_class("java/util/PropertyResourceBundle") == 0) {
            nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/util/PropertyResourceBundle", "<init>", "(Ljava/io/InputStream;)V", 0);
            void *o = nabu_interp_new_object("java/util/PropertyResourceBundle");
            if (init != NULL && o != NULL) { void *ia[2] = { o, is }; nabu_interp_invoke(init, ia, 2); bundle = o; }
        }
    }
    if (bundle == NULL) {
        char msg[1200]; snprintf(msg, sizeof msg, "Can't find bundle for base name %s, locale en", nm);
        nabu_interp_throw_msg("java/util/MissingResourceException", "java/lang/RuntimeException", msg);
        return;
    }
    {   /* what ResourceBundle.getBundle sets: the name and the locale (the base bundle is Locale.ROOT) */
        int fl = nabu_interp_field_index("java/util/ResourceBundle", "locale"), fn = nabu_interp_field_index("java/util/ResourceBundle", "name");
        if (fl >= 0) ((void **)((char *)bundle + sizeof(nabu_object)))[fl] = nabu_interp_get_static("java/util/Locale", "ROOT");
        if (fn >= 0) ((void **)((char *)bundle + sizeof(nabu_object)))[fn] = (void *)nabu_interp_intern(nm);
    }
    if (bundle_cache_n >= bundle_cache_cap) { bundle_cache_cap = bundle_cache_cap ? bundle_cache_cap * 2 : 64; bundle_cache = (bundle_cache_t *)realloc(bundle_cache, bundle_cache_cap * sizeof *bundle_cache); }
    bundle_cache[bundle_cache_n].name = strdup(nm); bundle_cache[bundle_cache_n].bundle = bundle; bundle_cache_n++;
    frame->result = bundle;
}
/* ClassLoader.getResources / getResource: the URLs of the resource in the entries of NABU_CLASSPATH. A resource in a directory is a file: URL; one in a
 * jar is copied once to a directory in the temporary directory and is a file: URL too (the zip support of the JDK is not run by the interpreter). */
#ifdef _WIN32
#include <direct.h>
#define RES_MKDIR(p) _mkdir(p)
#else
#include <sys/stat.h>
#define RES_MKDIR(p) mkdir((p), 0777)
#endif
static void res_mkdirs(char *path) {
    for (char *q = path + 1; *q; q++) if (*q == '/' || *q == '\\') { char c = *q; *q = 0; RES_MKDIR(path); *q = c; }
}
static void *res_url(const char *file_path) {
    char text[1500];
    const char *fp = file_path;
    if (fp[0] != '/' && fp[0] != '\\') snprintf(text, sizeof text, "file:/%s", fp); else snprintf(text, sizeof text, "file:%s", fp);
    for (char *q = text; *q; q++) if (*q == '\\') *q = '/';
    if (nabu_classfile_load_class("java/net/URL") != 0) return NULL;
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/net/URL", "<init>", "(Ljava/lang/String;)V", 0);
    void *o = nabu_interp_new_object("java/net/URL");
    if (init == NULL || o == NULL) return NULL;
    void *ia[2] = { o, strdup(text) };
    nabu_interp_invoke(init, ia, 2);
    return o;
}
/* the URLs of every place that has the resource, as a java.util.ArrayList (NULL when no list can be made) */
static void *resource_urls(const char *name, int first_only) {
    nabu_classfile_load_class("java/util/ArrayList");
    nabu_interp_method_t *ainit = nabu_interp_resolve_in_hierarchy("java/util/ArrayList", "<init>", "()V", 0);
    nabu_interp_method_t *aadd = nabu_interp_resolve_in_hierarchy("java/util/ArrayList", "add", "(Ljava/lang/Object;)Z", 0);
    void *list = nabu_interp_new_object("java/util/ArrayList");
    if (ainit == NULL || aadd == NULL || list == NULL) return NULL;
    void *ia[1] = { list };
    nabu_interp_invoke(ainit, ia, 1);
    const char *cp = getenv("NABU_CLASSPATH");
    char *copy = (cp != NULL && *cp) ? strdup(cp) : NULL, *save = NULL;
    const char *tmp = getenv("TMPDIR"); if (tmp == NULL) tmp = getenv("TEMP"); if (tmp == NULL) tmp = "/tmp";
    int k = 0;
    for (char *dir = copy ? strtok_r(copy, NABU_CP_SEP, &save) : NULL; dir != NULL; dir = strtok_r(NULL, NABU_CP_SEP, &save), k++) {
        char path[1500]; void *url = NULL;
        if (is_jar_path(dir)) {
            size_t n = 0; unsigned char *b = zip_read(dir, name, &n);
            if (b == NULL) continue;
            const char *base = strrchr(dir, '/'); const char *base2 = strrchr(dir, '\\'); if (base2 > base) base = base2; base = base ? base + 1 : dir;
            snprintf(path, sizeof path, "%s/nabu-resources/%d-%s/%s", tmp, k, base, name);
            res_mkdirs(path);
            FILE *f = fopen(path, "wb");
            if (f != NULL) { fwrite(b, 1, n, f); fclose(f); url = res_url(path); }
            free(b);
        } else {
            snprintf(path, sizeof path, "%s/%s", dir, name);
            FILE *f = fopen(path, "rb");
            if (f == NULL) continue;
            fclose(f);
            url = res_url(path);
        }
        if (url != NULL) { void *aa[2] = { list, url }; nabu_interp_invoke(aadd, aa, 2); if (first_only) break; }
    }
    free(copy);
    return list;
}
static void native_loader_getResources(nabu_interp_frame_t *frame, void **args, int nargs) {   /* instance: (this, name) */
    const char *nm = nargs > 1 && args[1] != NULL ? (const char *)args[1] : NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nm == NULL) return;
    void *list = resource_urls(nm[0] == '/' ? nm + 1 : nm, 0);
    if (list == NULL) return;
    nabu_interp_method_t *en = nabu_interp_resolve_in_hierarchy("java/util/Collections", "enumeration", "(Ljava/util/Collection;)Ljava/util/Enumeration;", 0);
    if (en == NULL) return;
    void *ea[1] = { list };
    frame->result = nabu_interp_invoke(en, ea, 1);
}
static void native_loader_getResource(nabu_interp_frame_t *frame, void **args, int nargs) {   /* instance: (this, name) */
    const char *nm = nargs > 1 && args[1] != NULL ? (const char *)args[1] : NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nm == NULL) return;
    void *list = resource_urls(nm[0] == '/' ? nm + 1 : nm, 1);
    nabu_interp_method_t *get = list != NULL ? nabu_interp_resolve_in_hierarchy("java/util/ArrayList", "isEmpty", "()Z", 0) : NULL;
    nabu_interp_method_t *at = list != NULL ? nabu_interp_resolve_in_hierarchy("java/util/ArrayList", "get", "(I)Ljava/lang/Object;", 0) : NULL;
    if (get == NULL || at == NULL) return;
    void *ea[2] = { list, NULL };
    if ((int)(intptr_t)nabu_interp_invoke(get, ea, 1) != 0) return;
    ea[1] = (void *)(intptr_t)0;
    frame->result = nabu_interp_invoke(at, ea, 2);
}
static void native_cl_handle(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_continuations_supported(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)nabu_interp_continuations(); frame->has_result = 1; }
/* Class.getClassLoader: the classes of the JDK have none (the bootstrap loader), all other classes the one loader of the classpath. */
static void native_class_getClassLoader(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    if (cn != NULL) { void *lo = loader_object_of_class(cn); if (lo != NULL) { frame->result = lo; frame->has_result = 1; return; } }
    int jdk = cn == NULL || strncmp(cn, "java/", 5) == 0 || strncmp(cn, "javax/", 6) == 0 || strncmp(cn, "jdk/", 4) == 0 || strncmp(cn, "sun/", 4) == 0 || cn[0] == '[';
    if (jdk) { frame->result = NULL; frame->has_result = 1; return; }
    native_cl_handle(frame, args, nargs);
}
/* Class.getInterfaces: the interfaces that the class declares (the interface registry has them for the classes that were loaded). */
static void native_class_getInterfaces(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    char internal[256];
    internal[0] = 0;
    if (cn != NULL) { snprintf(internal, sizeof internal, "%s", cn); for (char *q = internal; *q; q++) if (*q == '.') *q = '/'; nabu_classfile_load_class(internal); }
    int cnt = internal[0] ? nabu_get_interface_count(internal) : 0;
    char **names = cnt > 0 ? nabu_get_interfaces(internal) : NULL;
    if (internal[0] && strstr(internal, "$Proxy") != NULL) { char **pn; int pc; if (proxy_class_info(internal, &pn, &pc)) { names = pn; cnt = pc; } }
    void *arr = interp_array_alloc(8 + (size_t)(cnt > 0 ? cnt : 1) * sizeof(void *), 1);
    *(int *)arr = names != NULL ? cnt : 0;
    for (int i = 0; names != NULL && i < cnt; i++) { nabu_classfile_load_class(names[i]); ((void **)((char *)arr + 8))[i] = make_class_object(names[i]); }
    frame->result = arr; frame->has_result = 1;
}
/* StackWalker: the frames are those of the running bytecode (nabu_interp_stack_at). A StackFrame is an object with five slots:
 * class name, method name, file, line, descriptor. */
static void *nio_new(const char *cls, const char *desc, void **extra, int n);
#define SF_CLASS "java/lang/StackWalker$StackFrame"
static void *stack_frame_array(void) {
    const char *c, *m, *d, *f; int l, n = 0;
    while (nabu_interp_stack_at(n, &c, &m, &d, &f, &l)) n++;
    void *arr = str_new_array(n, (int)sizeof(void *));
    nabu_classfile_load_class(SF_CLASS);
    for (int i = 0; i < n; i++) {
        nabu_interp_stack_at(i, &c, &m, &d, &f, &l);
        void *o = interp_object_alloc(sizeof(nabu_object) + 5 * sizeof(void *));
        nabu_init_object_ex(o, SF_CLASS, "java/lang/Object");
        void **slot = (void **)((char *)o + sizeof(nabu_object));
        slot[0] = strdup(c); slot[1] = strdup(m); slot[2] = f != NULL ? strdup(f) : NULL; slot[3] = (void *)(intptr_t)l; slot[4] = strdup(d);
        ((void **)((char *)arr + 8))[i] = o;
    }
    return arr;
}
#define SF_SLOT(args, i) (((void **)((char *)(args)[0] + sizeof(nabu_object)))[i])
static char *sf_dotted(const char *internal) { char *d = strdup(internal); for (char *q = d; *q; q++) if (*q == '/') *q = '.'; return d; }
static void native_sf_className(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = sf_dotted(SF_SLOT(args, 0)); frame->has_result = 1; }
static void native_sf_methodName(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = SF_SLOT(args, 1); frame->has_result = 1; }
static void native_sf_fileName(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = SF_SLOT(args, 2); frame->has_result = 1; }
static void native_sf_lineNumber(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = SF_SLOT(args, 3); frame->has_result = 1; }
static void native_sf_descriptor(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = SF_SLOT(args, 4); frame->has_result = 1; }
static void native_sf_isNative(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = (void *)(intptr_t)((int)(intptr_t)SF_SLOT(args, 3) == -2); frame->has_result = 1; }
static void native_sf_declaringClass(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = make_class_object(SF_SLOT(args, 0)); frame->has_result = 1; }
static void native_sf_toElement(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *a[4] = { sf_dotted(SF_SLOT(args, 0)), SF_SLOT(args, 1), SF_SLOT(args, 2), SF_SLOT(args, 3) };
    frame->result = nio_new("java/lang/StackTraceElement", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V", a, 4); frame->has_result = 1;
}
static void native_sf_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_sf_toElement(frame, args, nargs);
    frame->result = (void *)nabu_interp_object_to_string(frame->result);
}
static void native_stackwalker_walk(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 2 || args[1] == NULL) return;
    void *a[1] = { stack_frame_array() };
    nabu_classfile_load_class("java/util/Arrays");
    void *st = nabu_interp_invoke_by_name("java/util/Arrays", "stream", "([Ljava/lang/Object;)Ljava/util/stream/Stream;", a, 1);
    void *fa[1] = { st };
    frame->result = nabu_interp_call_functional(args[1], "apply", "(Ljava/lang/Object;)Ljava/lang/Object;", fa, 1);
}
static void native_stackwalker_forEach(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 0;
    if (nargs < 2 || args[1] == NULL) return;
    void *arr = stack_frame_array();
    for (int i = 0; i < *(int *)arr; i++) {
        void *fa[1] = { ((void **)((char *)arr + 8))[i] };
        nabu_interp_call_functional(args[1], "accept", "(Ljava/lang/Object;)V", fa, 1);
    }
}
/* the class of the method that called the one that asks */
static void native_stackwalker_getCallerClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    const char *c, *m, *d, *f; int l;
    frame->result = nabu_interp_stack_at(1, &c, &m, &d, &f, &l) ? make_class_object(c) : NULL; frame->has_result = 1;
}
/* SpringApplication.deduceMainApplicationClass walks the stack for the frame of main(): the interpreter knows that class. */
static void native_spring_deduceMain(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    const char *mc = nabu_interp_main_class();
    frame->result = mc != NULL ? make_class_object(mc) : NULL; frame->has_result = 1;
}
static void native_math_sqrt(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t bits = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    double v; memcpy(&v, &bits, sizeof(v));
    double r = sqrt(v);
    int64_t rb; memcpy(&rb, &r, sizeof(rb));
    frame->result = (void *)(intptr_t)rb;
    frame->has_result = 1;
}

static void native_math_pow(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t b1 = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    int64_t b2 = (nargs > 1) ? (int64_t)(intptr_t)args[1] : 0;
    double a, b; memcpy(&a, &b1, sizeof(a)); memcpy(&b, &b2, sizeof(b));
    double r = pow(a, b);
    int64_t rb; memcpy(&rb, &r, sizeof(rb));
    frame->result = (void *)(intptr_t)rb;
    frame->has_result = 1;
}

/* ---- ServiceLoader shim side table ---- */
typedef struct {
    void *handle;
    int count;
    int idx;
    void **providers;
} nabu_sl_state_t;
/* The handle of a loader is an object of java.util.ServiceLoader (so that a call through Iterable finds its iterator()); a state is found by that pointer (a hash set: Hibernate and Spring load hundreds). */
static pmap_t nabu_sl_map;

static nabu_sl_state_t *sl_find(void *h) {
    return h != NULL ? (nabu_sl_state_t *)pmap_get(&nabu_sl_map, h) : NULL;
}

static nabu_sl_state_t *sl_create(void) {
    nabu_sl_state_t *s = (nabu_sl_state_t *)calloc(1, sizeof(*s));
    s->handle = nabu_interp_new_object("java/util/ServiceLoader");
    pmap_put(&nabu_sl_map, s->handle, s);
    return s;
}

/* Helper: load services (same logic as NabuReflect.loadServices) */
static void sl_load_providers(nabu_sl_state_t *s, const char *iface) {
    char impls[64][256];
    memset(impls, 0, sizeof(impls));
    int cnt = collect_service_impls(iface, impls);

    s->count = cnt;
    s->providers = (void **)calloc(cnt > 0 ? cnt : 1, sizeof(void *));
    for (int i = 0; i < cnt; i++) {
        char internal[256];
        snprintf(internal, sizeof(internal), "%s", impls[i]);
        for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
        nabu_classfile_load_class(internal);
        int fc = nabu_interp_field_count(internal);
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
        if (obj) {
            nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
            ((nabu_object *)obj)->type = ti;
            nabu_interp_method_t *m = nabu_interp_find_method(internal, "<init>", "()V");
            if (m) { void *a[1] = { obj }; nabu_interp_invoke(m, a, 1); }
        }
        s->providers[i] = obj;
    }

    s->idx = 0;
}

static void native_sl_load(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *iface = class_handle_name(args != NULL ? args[0] : NULL);
    if (iface == NULL && args != NULL && args[0] != NULL) iface = (const char *)args[0];
    nabu_sl_state_t *s = sl_create();
    if (s) sl_load_providers(s, iface);
    frame->result = s ? s->handle : NULL;
    frame->has_result = 1;
}

static void native_sl_load2(nabu_interp_frame_t *frame, void **args, int nargs) {
    /* (Class, ClassLoader) → use args[0] */
    native_sl_load(frame, args, nargs);
}

static void native_sl_loadModule(nabu_interp_frame_t *frame, void **args, int nargs) {
    /* (ModuleLayer, Class) → use args[1] as service class */
    if (nargs > 1 && args != NULL) {
        void *tmp[1] = { args[1] };
        native_sl_load(frame, tmp, 1);
    } else {
        native_sl_load(frame, args, nargs);
    }
}

static void native_sl_iterator(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;

    /* return the same handle (state) */
    frame->result = (args != NULL) ? args[0] : NULL;
    frame->has_result = 1;
}

/* ServiceLoader.stream(): the Provider objects (type(), get()) of the providers of the loader, as Proxies of ServiceLoader.Provider whose handler
 * knows the instance. */
static void native_provider_invoke(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (handler, proxy, Method, Object[]) */
    frame->has_result = 1; frame->result = NULL;
    void *inst = nargs > 0 && args[0] != NULL ? ((void **)((char *)args[0] + sizeof(nabu_object)))[0] : NULL;
    int fi = nargs > 2 && args[2] != NULL ? nabu_interp_field_index("java/lang/reflect/Method", "name") : -1;
    const char *mn = fi >= 0 ? (const char *)((void **)((char *)args[2] + sizeof(nabu_object)))[fi] : NULL;
    if (mn == NULL) return;
    if (strcmp(mn, "get") == 0) frame->result = inst;
    else if (strcmp(mn, "type") == 0) { const char *tn = inst != NULL ? nabu_compiled_type_name(inst) : NULL; frame->result = tn != NULL ? make_class_object(tn) : NULL; }
    else if (strcmp(mn, "hashCode") == 0) frame->result = (void *)(intptr_t)(int)(((uintptr_t)inst >> 4) & 0x7fffffff);
    else if (strcmp(mn, "equals") == 0) frame->result = (void *)(intptr_t)(nargs > 3 && args[3] != NULL && *(int *)args[3] > 0 && ((void **)((char *)args[3] + 8))[0] == args[1]);
}
static void native_sl_stream(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_sl_state_t *s = sl_find(nargs > 0 ? args[0] : NULL);
    int n = s != NULL ? s->count : 0;
    void *arr = new_object_array(n); void **el = (void **)((char *)arr + 8);
    nabu_type_info *hti = (nabu_type_info *)nabu_register_interpreted_type("NabuServiceProviderHandler", "java/lang/Object", 0, NULL, NULL);
    for (int i = 0; i < n; i++) {
        void *h = interp_object_alloc(sizeof(nabu_object) + sizeof(void *)); ((nabu_object *)h)->type = hti; ((void **)((char *)h + sizeof(nabu_object)))[0] = s->providers[i];
        void *px = interp_object_alloc(sizeof(nabu_object) + sizeof(void *));
        ((nabu_object *)px)->type = (nabu_type_info *)nabu_register_interpreted_type("java/util/ServiceLoader$Provider", "java/lang/Object", 0, NULL, NULL);
        char **names = (char **)malloc(sizeof(char *)); names[0] = strdup("java/util/ServiceLoader$Provider");
        proxy_register(px, h, names, 1);
        el[i] = px;
    }
    void *a[1] = { arr };
    frame->result = nabu_interp_invoke_by_name("java/util/Arrays", "stream", "([Ljava/lang/Object;)Ljava/util/stream/Stream;", a, 1); frame->has_result = 1;
}

/* Iterator.hasNext/next are natives for the iterator of a ServiceLoader; any other iterator runs its own method. */
static int sl_delegate(nabu_interp_frame_t *frame, void **args, int nargs, const char *name, const char *desc) {
    void *h = (args != NULL && nargs > 0) ? args[0] : NULL;
    if (h == NULL || sl_find(h) != NULL) return 0;
    const char *rt = ((uintptr_t)h >= 0x100000000ull && (uintptr_t)h < NABU_PTR_LIMIT) ? nabu_compiled_type_name(h) : NULL;
    nabu_interp_method_t *t = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, name, desc, 0) : NULL;
    if (t == NULL || t->code == NULL) return 0;
    frame->result = nabu_interp_invoke(t, args, nargs);
    frame->has_result = 1;
    return 1;
}

static void native_sl_hasNext(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (sl_delegate(frame, args, nargs, "hasNext", "()Z")) return;
    void *h = (args != NULL) ? args[0] : NULL;
    nabu_sl_state_t *s = sl_find(h);
    int r = (s && s->idx < s->count) ? 1 : 0;
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_sl_next(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (sl_delegate(frame, args, nargs, "next", "()Ljava/lang/Object;")) return;
    void *h = (args != NULL) ? args[0] : NULL;
    nabu_sl_state_t *s = sl_find(h);
    if (s && s->idx < s->count) {
        frame->result = s->providers[s->idx++];
    } else {
        frame->result = NULL;
    }
    frame->has_result = 1;
}

static void sb_insert_text(nabu_interp_frame_t *frame, void *obj, int idx, const char *s);
static void native_sb_insert(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    int idx = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    const char *s = (nargs > 2 && args[2]) ? (const char *)args[2] : "null";
    char *cur = sb_get(obj);
    if (cur == NULL) { sb_set(obj, s); frame->result = obj; frame->has_result = 1; return; }
    sb_insert_text(frame, obj, idx, s);
}

/* The text with the units [st, en) replaced by r, for text with non-ASCII characters: the edit runs on UTF-16 units, so a surrogate pair can be cut in the middle. */
static char *u8_splice(const char *cur, int st, int en, const char *r) {
    int n, rn; uint16_t *u = u16_from(cur, &n), *ru = u16_from(r, &rn);
    uint16_t *w = (uint16_t *)malloc(sizeof(uint16_t) * (size_t)(n - (en - st) + rn + 1));
    int m = 0;
    for (int i = 0; i < st; i++) w[m++] = u[i];
    for (int i = 0; i < rn; i++) w[m++] = ru[i];
    for (int i = en; i < n; i++) w[m++] = u[i];
    char *out = u8_from(w, 0, m);
    free(u); free(ru); free(w);
    return out;
}
static void native_sb_delete(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    int start = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    int end = (nargs > 2) ? (int)(intptr_t)args[2] : 0;
    char *cur = sb_get(obj);
    if (cur == NULL) { frame->result = obj; frame->has_result = 1; return; }
    int ulen = u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur);
    if (end > ulen) end = ulen;
    if (start < 0 || start > end) { sioobe_range(frame, start, end, ulen); return; }
    if (!u8_ascii(cur)) { char *nb = u8_splice(cur, start, end, ""); sb_set(obj, nb); free(nb); frame->result = obj; frame->has_result = 1; return; }
    start = u8_off(cur, start); end = u8_off(cur, end);
    int len = (int)strlen(cur);
    char *nb = (char *)malloc(len - (end - start) + 1);
    memcpy(nb, cur, start);
    memcpy(nb + start, cur + end, len - end + 1);
    sb_set(obj, nb);
    free(nb);
    frame->result = obj;
    frame->has_result = 1;
}

static void *loader_find_loaded(void *loader, const char *name);
static void native_classloader_findLoadedClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    /* A loader of the program knows the classes it defined; for the loader of the classpath: null (auto-load handles it). */
    frame->result = nargs > 1 && args[0] != NULL && args[1] != NULL ? loader_find_loaded(args[0], (const char *)args[1]) : NULL;
    frame->has_result = 1;
}

static void native_classloader_findClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs > 1 && args != NULL && args[0] != NULL && args[1] != NULL && loader_id(args[0]) > 0) {   /* ClassLoader.findClass of a subclass that did not override it */
        nabu_interp_throw_msg("java/lang/ClassNotFoundException", "java/lang/ReflectiveOperationException", (const char *)args[1]);
        frame->result = NULL; frame->has_result = 1; return;
    }
    const char *name = NULL;
    if (nargs > 1 && args != NULL && args[1] != NULL) name = (const char *)args[1];
    else if (args != NULL && args[0] != NULL) name = (const char *)args[0];
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    if (nabu_classfile_load_class(internal) == 0 || nabu_classfile_load_class(name) == 0) {
        frame->result = make_class_object(name);
    } else {
        frame->result = NULL;
    }
    frame->has_result = 1;
}

static char *system_loader_obj = NULL;   /* one object: code compares loaders */
static void *system_loader_handle(void) {
    if (system_loader_obj == NULL) system_loader_obj = strdup("system");
    return system_loader_obj;
}
static void native_cl_handle(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->result = system_loader_handle();
    frame->has_result = 1;
}

static void native_arrays_toString_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int *arr = (args != NULL && args[0] != NULL) ? (int *)((char *)args[0] + 8) : NULL;
    int len = (args != NULL && args[0] != NULL) ? *(int *)args[0] : 0;
    if (arr == NULL || len <= 0) { frame->result = (void *)strdup("[]"); frame->has_result = 1; return; }
    size_t cap = 64 + (size_t)len * 8;
    char *buf = (char *)malloc(cap);
    size_t pos = 0;
    buf[pos++] = '[';
    for (int i = 0; i < len; i++) {
        if (i > 0) { buf[pos++] = ','; buf[pos++] = ' '; }
        char tmp[32]; snprintf(tmp, sizeof(tmp), "%d", arr[i]);
        size_t tl = strlen(tmp);
        memcpy(buf + pos, tmp, tl); pos += tl;
    }
    buf[pos++] = ']'; buf[pos] = 0;
    frame->result = (void *)buf;
    frame->has_result = 1;
}

static void native_arrays_toString_obj(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void **arr = (args != NULL && args[0] != NULL) ? (void **)((char *)args[0] + 8) : NULL;
    int len = (args != NULL && args[0] != NULL) ? *(int *)args[0] : 0;
    if (arr == NULL || len <= 0) { frame->result = (void *)strdup("[]"); frame->has_result = 1; return; }
    size_t cap = 64 + (size_t)len * 16;
    char *buf = (char *)malloc(cap);
    size_t pos = 0;
    buf[pos++] = '[';
    for (int i = 0; i < len; i++) {
        if (i > 0) { buf[pos++] = ','; buf[pos++] = ' '; }
        char *own = arr[i] == NULL ? NULL : nabu_interp_object_to_string(arr[i]);   /* String.valueOf of the element: a Class, a box, an object with its own toString() */
        const char *tmp = own != NULL ? own : "null";
        size_t tl = strlen(tmp);
        while (pos + tl + 4 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
        memcpy(buf + pos, tmp, tl); pos += tl;
        free(own);
    }
    buf[pos++] = ']'; buf[pos] = 0;
    frame->result = (void *)buf;
    frame->has_result = 1;
}

static void native_proxy_newProxyInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    /* args: (ClassLoader, Class[], InvocationHandler) */
    void **ifaces = (nargs > 1 && args[1] != NULL) ? (void **)((char *)args[1] + 8) : NULL;
    int ifcount = (nargs > 1 && args[1] != NULL) ? *(int *)args[1] : 0;
    void *handler = (nargs > 2) ? args[2] : NULL;
    const char *iface = "java/lang/Object";
    if (ifcount > 0 && ifaces && ifaces[0]) {
        const char *n = class_handle_name(ifaces[0]);
        if (n) iface = n;
    }
    /* create proxy object */
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", iface);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    int fc = 0;
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj != NULL) {
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        char **names = (char **)malloc((size_t)(ifcount > 0 ? ifcount : 1) * sizeof(char *));
        int nn = 0;
        for (int k = 0; k < ifcount; k++) {
            const char *n = ifaces[k] != NULL ? class_handle_name(ifaces[k]) : NULL;
            if (n == NULL) continue;
            names[nn] = strdup(n);
            for (char *q = names[nn]; *q; q++) if (*q == '.') *q = '/';
            nn++;
        }
        if (nn == 0) names[nn++] = strdup(internal);
        proxy_register(obj, handler, names, nn);
    }
    frame->result = obj;
    frame->has_result = 1;
}

static void native_identity_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    /* args[0] may be double bits or a pointer */
    frame->result = (args != NULL) ? args[0] : NULL;
    frame->has_result = 1;
}

static void native_objects_checkIndex(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int index = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    int length = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    if (index < 0 || index >= length) {
        char msg[96]; snprintf(msg, sizeof msg, "Index %d out of bounds for length %d", index, length);
        nabu_interp_throw_msg("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException", msg);
        frame->result = (void *)(intptr_t)-1;
    } else {
        frame->result = (void *)(intptr_t)index;
    }
    frame->has_result = 1;
}

static void native_string_join(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *delim = (args != NULL) ? (const char *)args[0] : "";
    void **arr = (nargs > 1 && args[1] != NULL) ? (void **)((char *)args[1] + 8) : NULL;
    int len = (nargs > 1 && args[1] != NULL) ? *(int *)args[1] : 0;
    if (delim == NULL) delim = "";
    size_t cap = 256, pos = 0;
    char *buf = (char *)malloc(cap);
    buf[0] = 0;
    for (int i = 0; i < len; i++) {
        if (i > 0) {
            size_t dl = strlen(delim);
            while (pos + dl + 1 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
            memcpy(buf + pos, delim, dl); pos += dl; buf[pos] = 0;
        }
        char *text = nabu_interp_object_to_string(arr ? arr[i] : NULL);   /* a String, another CharSequence, or "null" */
        size_t tl = strlen(text);
        while (pos + tl + 1 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
        memcpy(buf + pos, text, tl); pos += tl; buf[pos] = 0;
        free(text);
    }
    frame->result = (void *)buf;
    frame->has_result = 1;
}

static void native_double_parseDouble(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    double v = 0.0;
    if (s != NULL) {   /* Java's grammar: optional space around, sign, digits with a point and an exponent, NaN, Infinity, hex floats and d/f suffixes */
        const char *b = s; while (*b == ' ' || *b == '\t' || *b == '\n') b++;
        char *end = NULL; v = strtod(b, &end);
        int ok = end != b && b[0] != 0;
        if (ok && (b[0] == 'n' || b[0] == 'i' || strstr(b, "inf") != NULL || strstr(b, "nan") != NULL) && strncmp(b, "NaN", 3) != 0 && strncmp(b, "Infinity", 8) != 0 && strncmp(b, "+Infinity", 9) != 0 && strncmp(b, "-Infinity", 9) != 0 && strncmp(b, "+NaN", 4) != 0 && strncmp(b, "-NaN", 4) != 0) ok = 0;
        if (ok && (*end == 'd' || *end == 'D' || *end == 'f' || *end == 'F')) end++;
        while (ok && (*end == ' ' || *end == '\t' || *end == '\n')) end++;
        if (ok && *end != 0) ok = 0;
        if (!ok) {
            char m[300]; snprintf(m, sizeof m, *b == 0 ? "empty String" : "For input string: \"%s\"", s);
            nabu_interp_throw_msg("java/lang/NumberFormatException", "java/lang/IllegalArgumentException", m); frame->has_result = 0; return;
        }
    } else { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    int64_t bits; memcpy(&bits, &v, sizeof(bits));
    frame->result = (void *)(intptr_t)bits;
    frame->has_result = 1;
}

static void native_boolean_parseBoolean(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    int r = (s && (strcmp(s, "true") == 0)) ? 1 : 0;
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_arrays_copyOf_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int *src = (args != NULL && args[0] != NULL) ? (int *)((char *)args[0] + 8) : NULL;
    int srcLen = (args != NULL && args[0] != NULL) ? *(int *)args[0] : 0;
    int newLen = (nargs > 1) ? (int)(intptr_t)args[1] : srcLen;
    if (newLen < 0) newLen = 0;
    void *arr = interp_array_alloc(8 + (size_t)newLen * sizeof(int), 1);
    if (arr != NULL) {
        *(int *)arr = newLen; ((int *)arr)[1] = 4;
        nabu_interp_tag_array(arr, "[I");
        if (src && newLen > 0) {
            int *dst = (int *)((char *)arr + 8);
            int copyLen = (srcLen < newLen) ? srcLen : newLen;
            memcpy(dst, src, (size_t)copyLen * sizeof(int));
        }
    }
    frame->result = arr;
    frame->has_result = 1;
}

static void native_arrays_copyOf_obj(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void **src = (args != NULL && args[0] != NULL) ? (void **)((char *)args[0] + 8) : NULL;
    int srcLen = (args != NULL && args[0] != NULL) ? *(int *)args[0] : 0;
    int newLen = (nargs > 1) ? (int)(intptr_t)args[1] : srcLen;
    if (newLen < 0) newLen = 0;
    void *arr = interp_array_alloc(8 + (size_t)newLen * sizeof(void *), 1);
    if (arr != NULL) {
        *(int *)arr = newLen; ((int *)arr)[1] = (int)sizeof(void *);
        {   /* the class of the copy: newType when it is given, else the one of the original */
            const char *tn = nargs > 2 && args[2] != NULL ? class_handle_name(args[2]) : (args != NULL ? nabu_interp_array_desc(args[0]) : NULL);
            if (tn != NULL) { char d[300]; snprintf(d, sizeof d, "%s", tn); for (char *q = d; *q; q++) if (*q == '.') *q = '/'; nabu_interp_tag_array(arr, d); }
        }
        void **dst = (void **)((char *)arr + 8);
        if (src && newLen > 0) {
            int copyLen = (srcLen < newLen) ? srcLen : newLen;
            memcpy(dst, src, (size_t)copyLen * sizeof(void *));
        }
    }
    frame->result = arr;
    frame->has_result = 1;
}

static void native_math_round_float(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int bits = (args != NULL) ? (int)(intptr_t)args[0] : 0;
    float v; memcpy(&v, &bits, sizeof(v));
    frame->result = (void *)(intptr_t)(int)(v != v ? 0 : v >= 2147483647.0f ? 2147483647 : v <= -2147483648.0f ? (-2147483647 - 1) : (int)floorf(v + 0.5f));
    frame->has_result = 1;
}

static void native_math_round_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t bits = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    double v; memcpy(&v, &bits, sizeof(v));
    long long r = v != v ? 0 : v >= 9.2233720368547758e18 ? INT64_MAX : v <= -9.2233720368547758e18 ? INT64_MIN : (long long)floor(v + 0.5);
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

static void native_math_floor(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t bits = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    double v; memcpy(&v, &bits, sizeof(v));
    double r = floor(v);
    int64_t rb; memcpy(&rb, &r, sizeof(rb));
    frame->result = (void *)(intptr_t)rb;
    frame->has_result = 1;
}

static void native_math_ceil(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int64_t bits = (args != NULL) ? (int64_t)(intptr_t)args[0] : 0;
    double v; memcpy(&v, &bits, sizeof(v));
    double r = ceil(v);
    int64_t rb; memcpy(&rb, &r, sizeof(rb));
    frame->result = (void *)(intptr_t)rb;
    frame->has_result = 1;
}

static int sort_int_cmp(const void *a, const void *b) { int x = *(const int *)a, y = *(const int *)b; return x < y ? -1 : x > y; }
static void native_arrays_sort_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    if (args != NULL && args[0] != NULL) {
        int *arr = (int *)((char *)args[0] + 8);
        int len = *(int *)args[0];
        /* a long sort does not hold the lock of the threads (NABU_GIL=1) while it runs: the others go on, as they do for a sleep */
        int big = len >= 65536;
        if (big) nabu_gil_release();
        qsort(arr, (size_t)(len > 0 ? len : 0), sizeof(int), sort_int_cmp);   /* was a bubble sort: a million ints took hours */
        if (big) nabu_gil_acquire();
    }
    frame->has_result = 0;
}

static void native_string_replace_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    const char *old = (nargs > 1) ? (const char *)args[1] : NULL;
    const char *nw = (nargs > 2) ? (const char *)args[2] : NULL;
    if (s == NULL) { frame->result = (void *)strdup(""); frame->has_result = 1; return; }
    if (old == NULL || old[0] == 0) { frame->result = (void *)strdup(s); frame->has_result = 1; return; }
    size_t cap = 256, len = 0;
    char *buf = (char *)malloc(cap);
    buf[0] = 0;
    size_t oldlen = strlen(old);
    size_t nwlen = nw ? strlen(nw) : 0;
    const char *p = s;
    while (*p) {
        if (strncmp(p, old, oldlen) == 0) {
            while (len + nwlen + 1 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
            if (nw) memcpy(buf + len, nw, nwlen);
            len += nwlen; buf[len] = 0;
            p += oldlen;
        } else {
            while (len + 2 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
            buf[len++] = *p++; buf[len] = 0;
        }
    }
    frame->result = (void *)buf;
    frame->has_result = 1;
}

static void native_noop(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    frame->has_result = 0;
}

/* ---- Minimal reflection shim (NabuReflect) ---- */

static char *name_to_path(const char *name) {
    char tmp[256];
    snprintf(tmp, sizeof(tmp), "%s", name ? name : "");
    for (char *p = tmp; *p; p++) if (*p == '.') *p = '/';
    char buf[512];
    snprintf(buf, sizeof(buf), "%s/jtest2/%s.class", nabu_dev_dir(), tmp);
    FILE *f = fopen(buf, "rb");
    if (f) { fclose(f); return strdup(buf); }
    snprintf(buf, sizeof(buf), "%s/jtest/%s.class", nabu_dev_dir(), tmp);
    f = fopen(buf, "rb");
    if (f) { fclose(f); return strdup(buf); }
    snprintf(buf, sizeof(buf), "%s/jtest2/%s.class", nabu_dev_dir(), tmp);
    return strdup(buf);
}

static void native_reflect_forName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *name = (const char *)(args != NULL ? args[0] : NULL);
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char *path = name_to_path(name);
    if (nabu_classfile_load(path) != 0) {
        fprintf(stderr, "reflect: cannot load %s\n", path);
    }
    free(path);
    frame->result = make_class_object(name);
    frame->has_result = 1;
}

static void native_reflect_getName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *handle = class_handle_name(args != NULL ? args[0] : NULL);
    if (handle == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char *r = display_class_name(handle);
    frame->result = (void *)r;
    frame->has_result = 1;
}

static int count_params_desc(const char *desc) {
    /* reuse logic: count between ( and ) */
    if (desc == NULL) return 0;
    const char *p = strchr(desc, '(');
    if (p == NULL) return 0;
    p++;
    int n = 0;
    while (*p != ')' && *p != 0) {
        if (*p == 'L') { while (*p != ';' && *p != 0) p++; if (*p == ';') p++; n++; }
        else if (*p == '[') { while (*p == '[') p++; if (*p == 'L') { while (*p != ';' && *p != 0) p++; if (*p == ';') p++; } else p++; n++; }
        else { p++; n++; }
    }
    return n;
}

static void native_reflect_call(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *cls = (const char *)(args != NULL ? args[0] : NULL);
    const char *method = (args != NULL && nargs > 1) ? (const char *)args[1] : NULL;
    const char *desc = (args != NULL && nargs > 2) ? (const char *)args[2] : NULL;
    int64_t a0 = (args != NULL && nargs > 3) ? (int64_t)(intptr_t)args[3] : 0;
    int64_t a1 = (args != NULL && nargs > 4) ? (int64_t)(intptr_t)args[4] : 0;
    if (cls == NULL || method == NULL || desc == NULL) {
        frame->result = (void *)(intptr_t)0; frame->has_result = 1; return;
    }
    int pcnt = count_params_desc(desc);
    void **cargs = (void **)malloc(sizeof(void *) * (pcnt > 0 ? pcnt : 1));
    int64_t vals[2] = { a0, a1 };
    for (int i = 0; i < pcnt && i < 2; i++) {
        char t = 0;
        /* find i-th param type */
        const char *p = strchr(desc, '(');
        if (p) {
            p++;
            int idx = 0;
            while (idx < i && *p != ')') {
                if (*p == 'L') { while (*p != ';') p++; p++; }
                else if (*p == '[') { while (*p == '[') p++; if (*p == 'L') { while (*p != ';') p++; p++; } else p++; }
                else p++;
                idx++;
            }
            t = *p;
        }
        if (t == 'J' || t == 'D') cargs[i] = (void *)(intptr_t)vals[i];
        else if (t == 'F') { int bits; float fv = (float)vals[i]; memcpy(&bits, &fv, sizeof(bits)); cargs[i] = (void *)(intptr_t)bits; }
        else if (t == 'L' || t == '[') cargs[i] = (void *)(intptr_t)vals[i];
        else cargs[i] = (void *)(intptr_t)(int)vals[i];
    }
    /* find method */
    nabu_interp_method_t *target = nabu_interp_find_method(cls, method, desc);
    void *r = NULL;
    if (target != NULL) {
        r = nabu_interp_invoke(target, cargs, pcnt);
    } else {
        void *nf = nabu_find_native(cls, method, desc);
        if (nf != NULL) {
            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
            nm->class_name = strdup(cls);
            nm->name = strdup(method);
            nm->desc = strdup(desc);
            nm->is_native = 1;
            nm->native_fn = nf;
            nm->max_locals = 8; nm->max_stack = 8;
            r = nabu_interp_invoke(nm, cargs, pcnt);
        } else {
            fprintf(stderr, "reflect: method not found %s.%s%s\n", cls, method, desc);
        }
    }
    free(cargs);
    /* Return as long: if void return 0, else (long)(intptr_t)r */
    if (desc != NULL) {
        const char *rp = strchr(desc, ')');
        if (rp && rp[1] == 'V') r = (void *)(intptr_t)0;
    }
    frame->result = (void *)(intptr_t)(int64_t)(intptr_t)r;
    frame->has_result = 1;
}

static void native_reflect_newInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *name = (const char *)(args != NULL ? args[0] : NULL);
    if (name == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    char internal[256];
    snprintf(internal, sizeof(internal), "%s", name);
    for (char *p = internal; *p; p++) if (*p == '.') *p = '/';
    /* load class */
    char *path = name_to_path(name);
    nabu_classfile_load(path);
    free(path);
    int fc = nabu_interp_field_count(internal);
    void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)(fc > 0 ? fc : 1) * sizeof(void *));
    if (obj != NULL) {
        nabu_type_info *ti = (nabu_type_info *)nabu_register_interpreted_type(internal, "java/lang/Object", 0, NULL, NULL);
        ((nabu_object *)obj)->type = ti;
        /* invoke <init>()V */
        nabu_interp_method_t *m = nabu_interp_find_method(internal, "<init>", "()V");

        if (m != NULL) {
            void *a[1] = { obj };
            nabu_interp_invoke(m, a, 1);
        }
    }
    frame->result = obj;
    frame->has_result = 1;
}

static void native_reflect_callInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *target = (args != NULL) ? args[0] : NULL;
    const char *method = (args != NULL && nargs > 1) ? (const char *)args[1] : NULL;
    const char *desc = (args != NULL && nargs > 2) ? (const char *)args[2] : NULL;
    int64_t a0 = (args != NULL && nargs > 3) ? (int64_t)(intptr_t)args[3] : 0;
    int64_t a1 = (args != NULL && nargs > 4) ? (int64_t)(intptr_t)args[4] : 0;
    if (target == NULL || method == NULL || desc == NULL) {
        frame->result = (void *)(intptr_t)0; frame->has_result = 1; return;
    }
    const char *cname = nabu_compiled_type_name(target);
    if (cname == NULL) cname = "java/lang/Object";
    /* cname is internal (slashes) already */
    int pcnt = count_params_desc(desc); /* params excluding this */
    int total = pcnt + 1; /* includes this */
    void **cargs = (void **)malloc(sizeof(void *) * (total > 0 ? total : 1));
    cargs[0] = target;
    int64_t vals[2] = { a0, a1 };
    for (int i = 1; i <= pcnt && (i - 1) < 2; i++) {
        char t = 0;
        const char *p = strchr(desc, '(');
        if (p) {
            p++;
            int idx = 0;
            while (idx < (i - 1) && *p != ')') {
                if (*p == 'L') { while (*p != ';') p++; p++; }
                else if (*p == '[') { while (*p == '[') p++; if (*p == 'L') { while (*p != ';') p++; p++; } else p++; }
                else p++;
                idx++;
            }
            t = *p;
        }
        int vi = i - 1;
        if (t == 'J' || t == 'D') cargs[i] = (void *)(intptr_t)vals[vi];
        else if (t == 'F') { int bits; float fv = (float)vals[vi]; memcpy(&bits, &fv, sizeof(bits)); cargs[i] = (void *)(intptr_t)bits; }
        else if (t == 'L' || t == '[') cargs[i] = (void *)(intptr_t)vals[vi];
        else cargs[i] = (void *)(intptr_t)(int)vals[vi];
    }
    nabu_interp_method_t *m = nabu_interp_find_method(cname, method, desc);
    void *r = NULL;
    if (m != NULL) {
        r = nabu_interp_invoke(m, cargs, total);
    } else {
        void *nf = nabu_find_native(cname, method, desc);
        if (nf != NULL) {
            nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
            nm->class_name = strdup(cname);
            nm->name = strdup(method);
            nm->desc = strdup(desc);
            nm->is_native = 1;
            nm->native_fn = nf;
            nm->max_locals = 8; nm->max_stack = 8;
            r = nabu_interp_invoke(nm, cargs, total);
        } else {
            fprintf(stderr, "reflect: method not found %s.%s%s\n", cname, method, desc);
        }
    }
    free(cargs);
    if (desc != NULL) {
        const char *rp = strchr(desc, ')');
        if (rp && rp[1] == 'V') r = (void *)(intptr_t)0;
    }
    frame->result = (void *)(intptr_t)(int64_t)(intptr_t)r;
    frame->has_result = 1;
}

static void native_string_length(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (const char *)(args != NULL ? args[0] : NULL);
    int len = s ? (u8_ascii(s) ? (int)strlen(s) : u16_count(s)) : 0;
    frame->result = (void *)(intptr_t)len;
    frame->has_result = 1;
}

static void native_string_charAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (const char *)(args != NULL ? args[0] : NULL);
    int idx = (args != NULL && nargs > 1) ? (int)(intptr_t)args[1] : 0;
    int v = 0;
    if (s && (idx < 0 || idx >= ulen_of(s))) { sioobe_index(frame, "java/lang/StringIndexOutOfBoundsException", idx, ulen_of(s)); return; }
    if (s && idx >= 0) {
        if (u8_ascii(s)) { if (idx < (int)strlen(s)) v = (unsigned char)s[idx]; }
        else { int n; uint16_t *u = u16_from(s, &n); if (idx < n) v = u[idx]; free(u); }
    }
    frame->result = (void *)(intptr_t)v;
    frame->has_result = 1;
}

/* String.codePointAt: strings are C strings here (one byte per char), so a code point is the byte. */
static void native_string_codePointAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = (const char *)(args != NULL ? args[0] : NULL);
    if (s != NULL && !u8_ascii(s)) {
        int idx = nargs > 1 ? (int)(intptr_t)args[1] : 0, n; uint16_t *u = u16_from(s, &n); int v = 0;
        if (idx < 0 || idx >= n) { free(u); sioobe_index(frame, "java/lang/StringIndexOutOfBoundsException", idx, n); return; }
        if (idx >= 0 && idx < n) { v = u[idx]; if (v >= 0xD800 && v < 0xDC00 && idx + 1 < n && u[idx + 1] >= 0xDC00 && u[idx + 1] < 0xE000) v = 0x10000 + ((v - 0xD800) << 10) + (u[idx + 1] - 0xDC00); }
        free(u); U8_RET_INT(frame, v); return;
    }
    native_string_charAt(frame, args, nargs);
}

static void native_string_equals(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *a = (const char *)(args != NULL ? args[0] : NULL);
    const char *b = (args != NULL && nargs > 1) ? (const char *)args[1] : NULL;
    int r = 0;
    if (a == b) r = 1;
    else if (a != NULL && b != NULL && strcmp(a, b) == 0) r = 1;
    frame->result = (void *)(intptr_t)r;
    frame->has_result = 1;
}

/* String.hashCode: over the UTF-16 units, as in the JDK (HashMap iterates in the order of these hashes) */
int nabu_classfile_string_hash(const char *s) {
    uint32_t h = 0;
    if (s == NULL) return 0;
    if (u8_ascii(s)) { for (const char *p = s; *p; p++) h = 31 * h + (unsigned char)*p; }
    else { int n; uint16_t *u = u16_from(s, &n); for (int i = 0; i < n; i++) h = 31 * h + u[i]; free(u); }
    return (int)h;
}
static void native_string_hashCode(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *s = (args != NULL) ? (const char *)args[0] : NULL;
    frame->result = (void *)(intptr_t)nabu_classfile_string_hash(s);
    frame->has_result = 1;
}

/* ---- StringBuilder.append of the other types, Character, Math on doubles and more String methods ---- */

/* appends a text that the caller keeps (a buffer on the stack) */
static void sb_append_copy(nabu_interp_frame_t *frame, void *obj, const char *text) {
    void *a[2] = { obj, (void *)text };
    native_sb_append_str(frame, a, 2);
}
/* appends a text that was allocated for it and frees it */
static void sb_append_text(nabu_interp_frame_t *frame, void *obj, char *text) {
    sb_append_copy(frame, obj, text);
    free(text);
}

static void native_sb_append_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    unsigned c = (nargs > 1) ? (unsigned)(intptr_t)args[1] & 0xffff : 0;
    char tmp[8];
    if (c == 0) { tmp[0] = (char)0xC0; tmp[1] = (char)0x80; tmp[2] = 0; }   /* modified UTF-8 */
    else if (c < 0x80) { tmp[0] = (char)c; tmp[1] = 0; }
    else if (c < 0x800) { tmp[0] = (char)(0xC0 | (c >> 6)); tmp[1] = (char)(0x80 | (c & 0x3F)); tmp[2] = 0; }
    else { tmp[0] = (char)(0xE0 | (c >> 12)); tmp[1] = (char)(0x80 | ((c >> 6) & 0x3F)); tmp[2] = (char)(0x80 | (c & 0x3F)); tmp[3] = 0; }
    sb_append_copy(frame, obj, tmp);
    if (c >= 0xDC00 && c < 0xE000) { char *cur = sb_get(obj); if (cur != NULL) { u8_fix_cesu(cur); } }   /* a low surrogate after a high one: one character */
}

static void native_sb_append_long(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    int64_t v = (nargs > 1) ? (int64_t)(intptr_t)args[1] : 0;
    char tmp[32]; snprintf(tmp, sizeof tmp, "%lld", v);
    sb_append_copy(frame, obj, tmp);
}

static void native_sb_append_bool(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    int v = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    sb_append_copy(frame, obj, v ? "true" : "false");
}

/* append(double) and append(float) reserve the longest text the JDK's conversion can make (24 and 15 characters) before they write */
static void sb_reserve(void *obj, int extra) {
    void **slot = sb_slot(obj); char *cur = sb_get(obj);
    if (slot != NULL) sb_grow_to(slot, (cur != NULL ? ulen_of(cur) : 0) + extra);
}
static void native_sb_append_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    sb_reserve(obj, 24);
    int64_t bits = (nargs > 1) ? (int64_t)(intptr_t)args[1] : 0;
    double v; memcpy(&v, &bits, sizeof v);
    sb_append_text(frame, obj, nabu_interp_double_to_string(v));
}

static void native_sb_append_float(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    sb_reserve(obj, 15);
    int bits = (nargs > 1) ? (int)(intptr_t)args[1] : 0;
    float v; memcpy(&v, &bits, sizeof v);
    sb_append_text(frame, obj, nabu_interp_float_to_string(v));
}

static void native_sb_append_obj(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    sb_append_text(frame, obj, nabu_interp_object_to_string(nargs > 1 ? args[1] : NULL));
}

/* StringBuilder.append(CharSequence, start, end): the text of the sequence between the two indexes. */
static void native_sb_append_seq_range(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = (args != NULL) ? args[0] : NULL;
    const char *text = nabu_interp_object_to_string(nargs > 1 ? args[1] : NULL);
    int len = text ? ulen_of(text) : 0;   /* start and end count UTF-16 units */
    int start = nargs > 2 ? (int)(intptr_t)args[2] : 0;
    int end = nargs > 3 ? (int)(intptr_t)args[3] : len;
    if (start < 0 || start > end || end > len) {
        char msg[96]; snprintf(msg, sizeof msg, "Range [%d, %d) out of bounds for length %d", start, end, len);
        free((char *)text);
        nabu_interp_throw_msg("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException", msg); frame->has_result = 0; return;
    }
    int bs = text ? u8_off(text, start) : 0, be = text ? u8_off(text, end) : 0;
    char *part = (char *)malloc((size_t)(be - bs) + 1);
    memcpy(part, text ? text + bs : "", (size_t)(be - bs));
    part[be - bs] = 0;
    sb_append_text(frame, obj, part);   /* frees part */
    free((char *)text);
}

/* The text of a StringBuilder (NULL when the pointer is none). */
char *nabu_interp_sb_text(void *obj) { return sb_get(obj); }

#define NATIVE_RET_INT(frame, v) do { (frame)->result = (void *)(intptr_t)(v); (frame)->has_result = 1; } while (0)

static void native_char_isDigit(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_is_digit(c)); }
static void native_char_isLetter(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_is_letter(c)); }
static void native_char_isLetterOrDigit(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, (cp_is_letter(c) || cp_is_digit(c))); }
static void native_char_isUpperCase(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_is_upper(c)); }
static void native_char_isLowerCase(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_is_lower(c)); }
static void native_char_isWhitespace(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_is_space(c)); }
static void native_char_toUpperCase(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_upper(c)); }
static void native_char_toLowerCase(nabu_interp_frame_t *frame, void **args, int nargs) { int c = nargs > 0 ? (int)(intptr_t)args[0] : 0; NATIVE_RET_INT(frame, cp_lower(c)); }

static void native_char_digit(nabu_interp_frame_t *frame, void **args, int nargs) {
    int c = nargs > 0 ? (int)(intptr_t)args[0] : 0, radix = nargs > 1 ? (int)(intptr_t)args[1] : 10, d = -1;
    if (c >= '0' && c <= '9') d = c - '0'; else if (c >= 'a' && c <= 'z') d = c - 'a' + 10; else if (c >= 'A' && c <= 'Z') d = c - 'A' + 10;
    NATIVE_RET_INT(frame, (d >= 0 && d < radix && radix >= 2 && radix <= 36) ? d : -1);
}
static void native_char_forDigit(nabu_interp_frame_t *frame, void **args, int nargs) {
    int d = nargs > 0 ? (int)(intptr_t)args[0] : 0, radix = nargs > 1 ? (int)(intptr_t)args[1] : 10;
    NATIVE_RET_INT(frame, (d >= 0 && d < radix && radix >= 2 && radix <= 36) ? (d < 10 ? '0' + d : 'a' + d - 10) : 0);
}

static double arg_double(void **args, int i, int nargs) { int64_t bits = (i < nargs) ? (int64_t)(intptr_t)args[i] : 0; double v; memcpy(&v, &bits, sizeof v); return v; }
static float arg_float(void **args, int i, int nargs) { int bits = (i < nargs) ? (int)(intptr_t)args[i] : 0; float v; memcpy(&v, &bits, sizeof v); return v; }
static void ret_double(nabu_interp_frame_t *frame, double v) { int64_t bits; memcpy(&bits, &v, sizeof bits); frame->result = (void *)(intptr_t)bits; frame->has_result = 1; }
static void ret_float(nabu_interp_frame_t *frame, float v) { int bits; memcpy(&bits, &v, sizeof bits); frame->result = (void *)(intptr_t)bits; frame->has_result = 1; }

static void native_math_abs_d(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, fabs(arg_double(args, 0, nargs))); }
static void native_math_abs_f(nabu_interp_frame_t *frame, void **args, int nargs) { ret_float(frame, fabsf(arg_float(args, 0, nargs))); }
static void native_math_max_d(nabu_interp_frame_t *frame, void **args, int nargs) { double a = arg_double(args, 0, nargs), b = arg_double(args, 1, nargs); ret_double(frame, (a != a || b != b) ? a + b : (a > b ? a : b)); }
static void native_math_min_d(nabu_interp_frame_t *frame, void **args, int nargs) { double a = arg_double(args, 0, nargs), b = arg_double(args, 1, nargs); ret_double(frame, (a != a || b != b) ? a + b : (a < b ? a : b)); }
static void native_math_max_f(nabu_interp_frame_t *frame, void **args, int nargs) { float a = arg_float(args, 0, nargs), b = arg_float(args, 1, nargs); ret_float(frame, (a != a || b != b) ? a + b : (a > b ? a : b)); }
static void native_math_min_f(nabu_interp_frame_t *frame, void **args, int nargs) { float a = arg_float(args, 0, nargs), b = arg_float(args, 1, nargs); ret_float(frame, (a != a || b != b) ? a + b : (a < b ? a : b)); }
static void native_math_max_l(nabu_interp_frame_t *frame, void **args, int nargs) { int64_t a = nargs > 0 ? (int64_t)(intptr_t)args[0] : 0, b = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0; frame->result = (void *)(intptr_t)(a > b ? a : b); frame->has_result = 1; }
static void native_math_min_l(nabu_interp_frame_t *frame, void **args, int nargs) { int64_t a = nargs > 0 ? (int64_t)(intptr_t)args[0] : 0, b = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0; frame->result = (void *)(intptr_t)(a < b ? a : b); frame->has_result = 1; }
static void native_math_sin(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, sin(arg_double(args, 0, nargs))); }
static void native_math_cos(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, cos(arg_double(args, 0, nargs))); }
static void native_math_tan(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, tan(arg_double(args, 0, nargs))); }
static void native_math_exp(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, exp(arg_double(args, 0, nargs))); }
static void native_math_log(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, log(arg_double(args, 0, nargs))); }
static void native_math_log10(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, log10(arg_double(args, 0, nargs))); }
static void native_math_atan2(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, atan2(arg_double(args, 0, nargs), arg_double(args, 1, nargs))); }
static void native_math_hypot(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, hypot(arg_double(args, 0, nargs), arg_double(args, 1, nargs))); }

static const char *arg_cstr(void **args, int i, int nargs) { return (i < nargs && args[i] != NULL) ? (const char *)args[i] : ""; }

static void native_string_contains(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *needle = nabu_interp_object_to_string(nargs > 1 ? args[1] : NULL);
    NATIVE_RET_INT(frame, strstr(arg_cstr(args, 0, nargs), needle) != NULL);
    free(needle);
}
static void native_string_lastIndexOf_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = arg_cstr(args, 0, nargs);
    int ch = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (!u8_ascii(s)) { int n; uint16_t *u = u16_from(s, &n); uint16_t t[2]; int r = u16_last_index_of(u, n, t, cp_units(ch, t), n); free(u); NATIVE_RET_INT(frame, r); return; }
    const char *p = (ch >= 0 && ch < 0x80) ? strrchr(s, ch) : NULL;
    NATIVE_RET_INT(frame, p != NULL ? (int)(p - s) : -1);
}
static void native_string_lastIndexOf_str(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = arg_cstr(args, 0, nargs), *t = arg_cstr(args, 1, nargs);
    if (!u8_ascii(s)) { int n, tn; uint16_t *u = u16_from(s, &n), *tu = u16_from(t, &tn); int r = u16_last_index_of(u, n, tu, tn, n); free(u); free(tu); NATIVE_RET_INT(frame, r); return; }
    int best = -1;
    size_t tl = strlen(t);
    for (const char *p = s; (p = strstr(p, t)) != NULL; p++) { best = (int)(p - s); if (tl == 0 && !*p) break; }
    NATIVE_RET_INT(frame, best);
}
static void native_string_compareTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    const unsigned char *a = (const unsigned char *)arg_cstr(args, 0, nargs), *b = (const unsigned char *)arg_cstr(args, 1, nargs);
    if (!u8_ascii((const char *)a) || !u8_ascii((const char *)b)) {
        int na, nb; uint16_t *ua = u16_from((const char *)a, &na), *ub = u16_from((const char *)b, &nb);
        int n = na < nb ? na : nb, r = na - nb;
        for (int i = 0; i < n; i++) if (ua[i] != ub[i]) { r = (int)ua[i] - (int)ub[i]; break; }
        free(ua); free(ub); NATIVE_RET_INT(frame, r); return;
    }
    while (*a && *a == *b) { a++; b++; }
    NATIVE_RET_INT(frame, (int)*a - (int)*b);
}
static void native_string_equalsIgnoreCase(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = arg_cstr(args, 0, nargs), *b = arg_cstr(args, 1, nargs);
    int eq = nargs > 1 && args[1] != NULL;
    if (eq && (!u8_ascii(a) || !u8_ascii(b))) {
        int na, nb; uint16_t *ua = u16_from(a, &na), *ub = u16_from(b, &nb);
        eq = na == nb; for (int i = 0; eq && i < na; i++) if (cp_lower(cp_upper(ua[i])) != cp_lower(cp_upper(ub[i]))) eq = 0;
        free(ua); free(ub); NATIVE_RET_INT(frame, eq); return;
    }
    for (; eq && (*a || *b); a++, b++) if (tolower((unsigned char)*a) != tolower((unsigned char)*b)) eq = 0;
    NATIVE_RET_INT(frame, eq);
}
static void native_string_repeat(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = arg_cstr(args, 0, nargs);
    int n = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (n < 0) { char m[48]; snprintf(m, sizeof m, "count is negative: %d", n); nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", m); frame->has_result = 0; return; }
    size_t sl = strlen(s);
    char *r = (char *)malloc(sl * (size_t)(n > 0 ? n : 0) + 1);
    r[0] = 0;
    for (int i = 0; i < n; i++) memcpy(r + sl * (size_t)i, s, sl + 1);
    frame->result = r; frame->has_result = 1;
}
static void native_string_substring_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = arg_cstr(args, 0, nargs);
    int from = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (from == 0 && args != NULL && args[0] != NULL) { frame->result = args[0]; frame->has_result = 1; return; }
    if (from < 0 || from > ulen_of(s)) { sioobe_range(frame, from, ulen_of(s), ulen_of(s)); return; }
    if (!u8_ascii(s)) { int n; uint16_t *u = u16_from(s, &n); char *r = from >= 0 && from <= n ? u8_from(u, from, n) : strdup(""); free(u); U8_RET_STR(frame, r); return; }
    int len = (int)strlen(s);
    frame->result = strdup(from >= 0 && from <= len ? s + from : "");
    frame->has_result = 1;
}
/* String.split for a literal separator ("," or a single escaped character), "\\s+" and "\s*,\s*" are not handled: the JDK's regex is not run here. */
/* Whether a split pattern needs the regular expression engine (the cases of the code below are the simple ones). */
static int split_needs_regex(const char *re) {
    if (!re[0]) return 1;   /* split("") cuts between the characters */
    if (strcmp(re, "\\s+") == 0 || strcmp(re, "\\s") == 0 || strcmp(re, " +") == 0) return 0;
    if (re[0] == '\\' && re[1] && !re[2] && !isalnum((unsigned char)re[1])) return 0;   /* an escaped metacharacter; "\\d" is a class */
    return strpbrk(re, "[](){}.*+?^$|\\") != NULL;
}

static void native_string_split(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = arg_cstr(args, 0, nargs);
    const char *re = arg_cstr(args, 1, nargs);
    if (split_needs_regex(re)) {
        void *compile_args[1] = { (void *)re };
        nabu_classfile_load_class("java/util/regex/Pattern");
        void *pattern = nabu_interp_invoke_by_name("java/util/regex/Pattern", "compile",
                "(Ljava/lang/String;)Ljava/util/regex/Pattern;", compile_args, 1);
        if (pattern != NULL) {
            void *split_args[2] = { pattern, (void *)s };
            frame->result = nabu_interp_invoke_by_name("java/util/regex/Pattern", "split",
                    "(Ljava/lang/CharSequence;)[Ljava/lang/String;", split_args, 2);
            frame->has_result = 1;
            return;
        }
    }
    char sep[8] = {0};
    int ws = 0;
    if (strcmp(re, "\\s+") == 0 || strcmp(re, "\\s") == 0 || strcmp(re, " +") == 0) ws = 1;
    else if (re[0] == '\\' && re[1] && !re[2] && !isalnum((unsigned char)re[1])) { sep[0] = re[1]; }
    else { snprintf(sep, sizeof sep, "%s", re); }
    size_t seplen = strlen(sep);
    char **parts = NULL; int n = 0, cap = 0;
    const char *p = s;
    for (;;) {
        const char *q;
        size_t skip;
        if (ws) { q = p; while (*q && !isspace((unsigned char)*q)) q++; if (!*q) q = NULL; skip = 1; if (q && (strcmp(re, "\\s+") == 0 || strcmp(re, " +") == 0)) { const char *r = q; while (isspace((unsigned char)*r)) r++; skip = (size_t)(r - q); } }
        else { q = seplen > 0 ? strstr(p, sep) : NULL; skip = seplen; }
        size_t len = q ? (size_t)(q - p) : strlen(p);
        if (n >= cap) { cap = cap ? cap * 2 : 8; parts = (char **)realloc(parts, sizeof(char *) * (size_t)cap); }
        parts[n] = (char *)malloc(len + 1); memcpy(parts[n], p, len); parts[n][len] = 0; n++;
        if (!q) break;
        p = q + skip;
    }
    while (n > 1 && parts[n - 1][0] == 0) n--;   /* trailing empty strings go */
    if (n == 1 && parts[0][0] == 0 && s[0] != 0) n = 0;
    void *arr = interp_array_alloc(8 + (size_t)(n > 0 ? n : 1) * sizeof(void *), 1);
    *(int *)arr = n; ((int *)arr)[1] = (int)sizeof(void *);
    for (int i = 0; i < n; i++) ((void **)((char *)arr + 8))[i] = parts[i];
    free(parts);
    nabu_interp_tag_array(arr, "[Ljava/lang/String;");   /* without it the array is no instance of Object[] */
    frame->result = arr; frame->has_result = 1;
}
static void native_string_chars(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_string_codePoints(nabu_interp_frame_t *frame, void **args, int nargs);
/* StringBuilder.chars() / StringBuffer.chars(): the stream of the String that it holds (its text is not in a byte array) */
static void native_sb_chars(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *cur = sb_get(nargs > 0 ? args[0] : NULL);
    void *a[1] = { cur != NULL ? (void *)cur : (void *)"" };
    native_string_chars(frame, a, 1);
}
static void native_sb_codePoints(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *cur = sb_get(nargs > 0 ? args[0] : NULL);
    void *a[1] = { cur != NULL ? (void *)cur : (void *)"" };
    native_string_codePoints(frame, a, 1);
}

static void native_sb_length(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *cur = sb_get(nargs > 0 ? args[0] : NULL);
    NATIVE_RET_INT(frame, cur ? (u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur)) : 0);
}
static void native_sb_charAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *cur = sb_get(nargs > 0 ? args[0] : NULL);
    int i = nargs > 1 ? (int)(intptr_t)args[1] : 0, v = 0;
    if (cur && (i < 0 || i >= ulen_of(cur))) { sioobe_index(frame, "java/lang/StringIndexOutOfBoundsException", i, ulen_of(cur)); return; }
    if (cur && i >= 0) {
        if (u8_ascii(cur)) { if (i < (int)strlen(cur)) v = (unsigned char)cur[i]; }
        else { int n; uint16_t *u = u16_from(cur, &n); if (i < n) v = u[i]; free(u); }
    }
    NATIVE_RET_INT(frame, v);
}
static void native_sb_setLength(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = nargs > 0 ? args[0] : NULL;
    char *cur = sb_get(obj);
    int n = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    int len = cur ? (u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur)) : 0;
    int boff = cur ? u8_off(cur, n < len ? n : len) : 0;   /* bytes that stay */
    char *t = (char *)malloc((size_t)(n > len ? n : len) * 3 + 1);
    if (cur) memcpy(t, cur, (size_t)boff);
    int w = boff;
    for (int i = len; i < n; i++) w += u8_put(0, t + w);   /* the char 0 is C0 80: a C string has no zero byte */
    t[w] = 0;
    sb_set(obj, t);
    free(t);
    frame->has_result = 0;
}
static void native_sb_deleteCharAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = nargs > 0 ? args[0] : NULL;
    char *cur = sb_get(obj);
    int i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (cur && (i < 0 || i >= ulen_of(cur))) { sioobe_index(frame, "java/lang/StringIndexOutOfBoundsException", i, ulen_of(cur)); return; }
    if (cur && i >= 0 && !u8_ascii(cur)) { char *nb = u8_splice(cur, i, i + 1, ""); sb_set(obj, nb); free(nb); }
    else if (cur && i >= 0) {
        int off = u8_ascii(cur) ? (i < (int)strlen(cur) ? i : -1) : u8_off(cur, i);
        if (off >= 0 && cur[off]) { int cp, k = u8_decode((const unsigned char *)cur + off, &cp); char *t = strdup(cur); memmove(t + off, t + off + k, strlen(t + off + k) + 1); sb_set(obj, t); free(t); }
    }
    frame->result = obj; frame->has_result = 1;
}

/* ---- jdk.internal.misc.Unsafe, CDS and friends over the objects of the interpreter ----
 * An object is its header followed by one 8-byte slot per field; an array is its length (8 bytes) followed by the elements.
 * A field offset is therefore the byte offset in the object, and arrayBaseOffset is 8. */

/* A boxed Integer, Short, Byte, Boolean or Character that is its raw value, not an object: its "value" field is the value itself. */
static int raw_box(const void *p) { return p != NULL && (nabu_box_kind((void *)p) != 0 || (uintptr_t)p + 0x80000000u < 0x100000000ull); }
#define UNSAFE_ADDR(args, nargs) ((char *)((nargs > 1) ? args[1] : NULL) + ((nargs > 2) ? (int64_t)(intptr_t)args[2] : 0))

static int numbers_equal(void *a, void *b);
static void native_unsafe_getUnsafe(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    static void *theUnsafe = NULL;
    if (theUnsafe == NULL) theUnsafe = nabu_interp_new_object("jdk/internal/misc/Unsafe");
    frame->result = theUnsafe; frame->has_result = 1;
}

static void native_unsafe_objectFieldOffset(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 1) ? class_handle_name(args[1]) : NULL;
    const char *name = (nargs > 2 && args[2] != NULL) ? (const char *)args[2] : NULL;
    int fi = (cls != NULL && name != NULL) ? nabu_interp_field_index(cls, name) : -1;
    if (fi < 0 && cls != NULL && name != NULL) { nabu_classfile_load_class(cls); fi = nabu_interp_field_index(cls, name); }   /* the layout of a class that is not loaded yet */
    if (fi < 0 && getenv("NABU_TRACE_UNSAFE") != NULL) fprintf(stderr, "unsafe: no field %s.%s\n", cls ? cls : "?", name ? name : "?");
    frame->result = (void *)(intptr_t)(fi >= 0 ? (int64_t)(sizeof(nabu_object) + (size_t)fi * sizeof(void *)) : -1L);
    frame->has_result = 1;
}

static void native_unsafe_objectFieldOffsetField(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_field_info_t *fi = (nargs > 1) ? nabu_lookup_field_info(args[1]) : NULL;
    int idx = fi != NULL ? nabu_interp_field_index(fi->cls, fi->name) : -1;
    frame->result = (void *)(intptr_t)(idx >= 0 ? (int64_t)(sizeof(nabu_object) + (size_t)idx * sizeof(void *)) : -1L);
    frame->has_result = 1;
}

static void native_unsafe_staticFieldOffset(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_field_info_t *fi = (nargs > 1) ? nabu_lookup_field_info(args[1]) : NULL;
    frame->result = fi != NULL ? nabu_interp_static_address(fi->cls, fi->name) : NULL; frame->has_result = 1;
}
static void native_unsafe_staticFieldBase(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }

static void native_unsafe_arrayBaseOffset(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 8); }

static void native_unsafe_arrayIndexScale(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 1) ? class_handle_name(args[1]) : NULL;
    int scale = 8;
    if (cls != NULL && cls[0] == '[') {
        switch (cls[1]) { case 'B': case 'Z': scale = 1; break; case 'S': case 'C': scale = 2; break; case 'I': case 'F': scale = 4; break; default: scale = 8; }
    }
    NATIVE_RET_INT(frame, scale);
}

static void native_unsafe_arrayBaseOffsetL(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)8; frame->has_result = 1; }
static void native_unsafe_arrayIndexScaleL(nabu_interp_frame_t *frame, void **args, int nargs) { native_unsafe_arrayIndexScale(frame, args, nargs); }
static void native_unsafe_getInt(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 1 && raw_box(args[1])) { NATIVE_RET_INT(frame, (int32_t)(intptr_t)nabu_unbox(args[1])); return; } NATIVE_RET_INT(frame, __atomic_load_n((int32_t *)UNSAFE_ADDR(args, nargs), __ATOMIC_ACQUIRE)); }
static void native_unsafe_putInt(nabu_interp_frame_t *frame, void **args, int nargs) { __atomic_store_n((int32_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int32_t)(intptr_t)args[3] : 0, __ATOMIC_RELEASE); frame->has_result = 0; }
static void native_unsafe_getLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__atomic_load_n((int64_t *)UNSAFE_ADDR(args, nargs), __ATOMIC_ACQUIRE); frame->has_result = 1; }
static void native_unsafe_putLong(nabu_interp_frame_t *frame, void **args, int nargs) { __atomic_store_n((int64_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int64_t)(intptr_t)args[3] : 0, __ATOMIC_RELEASE); frame->has_result = 0; }
static void native_unsafe_getRef(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = __atomic_load_n((void **)UNSAFE_ADDR(args, nargs), __ATOMIC_ACQUIRE); frame->has_result = 1; }
static void native_unsafe_putRef(nabu_interp_frame_t *frame, void **args, int nargs) { __atomic_store_n((void **)UNSAFE_ADDR(args, nargs), (nargs > 3) ? args[3] : NULL, __ATOMIC_RELEASE); frame->has_result = 0; }
static void native_unsafe_getByte(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 1 && raw_box(args[1])) { NATIVE_RET_INT(frame, (int32_t)(intptr_t)nabu_unbox(args[1])); return; } NATIVE_RET_INT(frame, *(int8_t *)UNSAFE_ADDR(args, nargs)); }
static void native_unsafe_getShort(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 1 && raw_box(args[1])) { NATIVE_RET_INT(frame, (int32_t)(intptr_t)nabu_unbox(args[1])); return; } int16_t v; memcpy(&v, UNSAFE_ADDR(args, nargs), 2); NATIVE_RET_INT(frame, v); }
static void native_unsafe_getChar(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 1 && raw_box(args[1])) { NATIVE_RET_INT(frame, (int32_t)(intptr_t)nabu_unbox(args[1])); return; } uint16_t v; memcpy(&v, UNSAFE_ADDR(args, nargs), 2); NATIVE_RET_INT(frame, v); }
/* Whether the base of an Unsafe access is an object (not an array, not memory outside the heap): its fields are whole slots. */
static int field_of_object(void **args, int nargs) {
    return nargs > 1 && args[1] != NULL && !raw_box(args[1]) && nabu_interp_array_desc(args[1]) == NULL && nabu_compiled_type_name(args[1]) != NULL;
}
static void native_unsafe_putShort(nabu_interp_frame_t *frame, void **args, int nargs) { int16_t v = (nargs > 3) ? (int16_t)(intptr_t)args[3] : 0; if (field_of_object(args, nargs)) *(int64_t *)UNSAFE_ADDR(args, nargs) = v; else memcpy(UNSAFE_ADDR(args, nargs), &v, 2); frame->has_result = 0; }
static void native_unsafe_putChar(nabu_interp_frame_t *frame, void **args, int nargs) { uint16_t v = (nargs > 3) ? (uint16_t)(intptr_t)args[3] : 0; if (field_of_object(args, nargs)) *(int64_t *)UNSAFE_ADDR(args, nargs) = v; else memcpy(UNSAFE_ADDR(args, nargs), &v, 2); frame->has_result = 0; }
static void native_unsafe_putByte(nabu_interp_frame_t *frame, void **args, int nargs) { int8_t v = (nargs > 3) ? (int8_t)(intptr_t)args[3] : 0; if (field_of_object(args, nargs)) *(int64_t *)UNSAFE_ADDR(args, nargs) = v; else *(int8_t *)UNSAFE_ADDR(args, nargs) = v; frame->has_result = 0; }

static void native_unsafe_copyMemory(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, src, srcOff, dst, dstOff, bytes) */
    frame->has_result = 0;
    if (nargs < 6) return;
    memmove((char *)args[3] + (int64_t)(intptr_t)args[4], (char *)args[1] + (int64_t)(intptr_t)args[2], (size_t)(intptr_t)args[5]);
}
/* The bulk get/put of a view buffer in the other byte order (ICU data for Normalizer is big-endian): each element reversed. */
static void native_unsafe_copySwapMemory(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, src, srcOff, dst, dstOff, bytes, elemSize) */
    frame->has_result = 0;
    if (nargs < 7) return;
    const unsigned char *from = (const unsigned char *)args[1] + (int64_t)(intptr_t)args[2];
    unsigned char *to = (unsigned char *)args[3] + (int64_t)(intptr_t)args[4];
    size_t bytes = (size_t)(intptr_t)args[5], size = (size_t)(intptr_t)args[6];
    if (size != 2 && size != 4 && size != 8) return;
    for (size_t at = 0; at + size <= bytes; at += size) {
        unsigned char e[8];
        for (size_t k = 0; k < size; k++) e[k] = from[at + size - 1 - k];
        memcpy(to + at, e, size);
    }
}
/* UnsafeConstants.ADDRESS_SIZE0 is injected by the VM and is 0 in the interpreter, so alignToHeapWordSize (and allocateMemory) saw size 0. */
static void native_unsafe_alignToHeapWordSize(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t b = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;
    frame->result = (void *)(intptr_t)(b >= 0 ? ((b + 7) & ~(int64_t)7) : b); frame->has_result = 1;
}
static void native_unsafe_allocateMemory0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, bytes) */
    size_t n = nargs > 1 ? (size_t)(intptr_t)args[1] : 0;
    frame->result = calloc(1, n ? n : 1); frame->has_result = 1;
}
static void native_unsafe_reallocateMemory0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, address, bytes) */
    frame->result = nargs > 2 ? realloc(args[1], (size_t)(intptr_t)args[2] ? (size_t)(intptr_t)args[2] : 1) : NULL; frame->has_result = 1;
}
static void native_unsafe_freeMemory0(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs > 1) free(args[1]); frame->has_result = 0; }
static void native_unsafe_copyMemoryChecks(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->has_result = 0; }
static void native_unsafe_setMemory(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, obj, off, bytes, value) */
    frame->has_result = 0;
    if (nargs < 5) return;
    memset((char *)args[1] + (int64_t)(intptr_t)args[2], (int)(intptr_t)args[4] & 0xff, (size_t)(intptr_t)args[3]);
}

static void native_unsafe_casInt(nabu_interp_frame_t *frame, void **args, int nargs) {
    int32_t *p = (int32_t *)UNSAFE_ADDR(args, nargs);
    int32_t expect = (nargs > 3) ? (int32_t)(intptr_t)args[3] : 0, update = (nargs > 4) ? (int32_t)(intptr_t)args[4] : 0;
    NATIVE_RET_INT(frame, __sync_bool_compare_and_swap(p, expect, update));
}
static void native_unsafe_casLong(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t *p = (int64_t *)UNSAFE_ADDR(args, nargs);
    int64_t expect = (nargs > 3) ? (int64_t)(intptr_t)args[3] : 0, update = (nargs > 4) ? (int64_t)(intptr_t)args[4] : 0;
    NATIVE_RET_INT(frame, __sync_bool_compare_and_swap(p, expect, update));
}
static void native_unsafe_casRef(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **p = (void **)UNSAFE_ADDR(args, nargs);
    void *expect = (nargs > 3) ? args[3] : NULL, *update = (nargs > 4) ? args[4] : NULL;
    NATIVE_RET_INT(frame, __sync_bool_compare_and_swap(p, expect, update));
}
static void native_unsafe_witnessInt(nabu_interp_frame_t *frame, void **args, int nargs) {   /* compareAndExchangeInt */
    int32_t *p = (int32_t *)UNSAFE_ADDR(args, nargs);
    int32_t expect = (nargs > 3) ? (int32_t)(intptr_t)args[3] : 0, update = (nargs > 4) ? (int32_t)(intptr_t)args[4] : 0;
    NATIVE_RET_INT(frame, __sync_val_compare_and_swap(p, expect, update));
}
static void native_unsafe_witnessLong(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t *p = (int64_t *)UNSAFE_ADDR(args, nargs);
    int64_t expect = (nargs > 3) ? (int64_t)(intptr_t)args[3] : 0, update = (nargs > 4) ? (int64_t)(intptr_t)args[4] : 0;
    frame->result = (void *)(intptr_t)__sync_val_compare_and_swap(p, expect, update); frame->has_result = 1;
}
static void native_unsafe_witnessRef(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **p = (void **)UNSAFE_ADDR(args, nargs);
    void *expect = (nargs > 3) ? args[3] : NULL, *update = (nargs > 4) ? args[4] : NULL;
    frame->result = __sync_val_compare_and_swap(p, expect, update); frame->has_result = 1;
}
static void native_unsafe_getAndAddInt(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, __sync_fetch_and_add((int32_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int32_t)(intptr_t)args[3] : 0)); }
static void native_unsafe_getAndAddLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__sync_fetch_and_add((int64_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int64_t)(intptr_t)args[3] : 0); frame->has_result = 1; }
static void native_unsafe_getAndSetInt(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, __sync_lock_test_and_set((int32_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int32_t)(intptr_t)args[3] : 0)); }
static void native_unsafe_getAndSetLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__sync_lock_test_and_set((int64_t *)UNSAFE_ADDR(args, nargs), (nargs > 3) ? (int64_t)(intptr_t)args[3] : 0); frame->has_result = 1; }
static void native_unsafe_getAndSetRef(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = __sync_lock_test_and_set((void **)UNSAFE_ADDR(args, nargs), (nargs > 3) ? args[3] : NULL); frame->has_result = 1; }

static void native_unsafe_getAndBitwiseAndInt(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, __sync_fetch_and_and((int32_t *)UNSAFE_ADDR(args, nargs), (int32_t)(intptr_t)args[3])); }
static void native_unsafe_getAndBitwiseOrInt(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, __sync_fetch_and_or((int32_t *)UNSAFE_ADDR(args, nargs), (int32_t)(intptr_t)args[3])); }
static void native_unsafe_getAndBitwiseXorInt(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, __sync_fetch_and_xor((int32_t *)UNSAFE_ADDR(args, nargs), (int32_t)(intptr_t)args[3])); }
static void native_unsafe_getAndBitwiseAndLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__sync_fetch_and_and((int64_t *)UNSAFE_ADDR(args, nargs), (int64_t)(intptr_t)args[3]); frame->has_result = 1; }
static void native_unsafe_getAndBitwiseOrLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__sync_fetch_and_or((int64_t *)UNSAFE_ADDR(args, nargs), (int64_t)(intptr_t)args[3]); frame->has_result = 1; }
static void native_unsafe_getAndBitwiseXorLong(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)__sync_fetch_and_xor((int64_t *)UNSAFE_ADDR(args, nargs), (int64_t)(intptr_t)args[3]); frame->has_result = 1; }
/* Thread.yield and Thread.onSpinWait: the other threads get their turn. */
static void native_thread_yield(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; (void)args; (void)nargs; if (nabu_threads_active) nabu_gil_yield(); }
static void native_thread_start_of(nabu_interp_frame_t *frame, void **args, int nargs) { (void)frame; if (nargs > 1) { void *a[1] = { args[1] }; nabu_interp_thread_start(frame, a, 1); } }
static void native_container_create(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = nabu_interp_new_object("jdk/internal/vm/SharedThreadContainer"); frame->has_result = 1; }

/* java.lang.ref. The referent field of a Reference is a weak pointer of the collector when the collector can make one
 * (without a collector, or for a referent that is not an object of its own, it stays a plain field). There is no reference
 * handler thread: a ReferenceQueue gets the references whose referent was collected when it is polled. */
static void **reference_field(void *ref, const char *name) {
    int fi = ref != NULL ? nabu_interp_field_index("java/lang/ref/Reference", name) : -1;
    return fi >= 0 ? &((void **)((char *)ref + sizeof(nabu_object)))[fi] : NULL;
}
static void *reference_referent(void *ref) {
    void **slot = reference_field(ref, "referent");
    return slot != NULL ? nabu_gc_weak_get(slot) : NULL;
}
/* The references with a queue whose referent is weak. The entries do not keep the reference alive. */
typedef struct queued_ref { void *ref; struct queued_ref *next; } queued_ref_t;
static queued_ref_t *queued_refs;
static unsigned long queued_refs_gc;
static void queued_ref_add(void *ref) {
    queued_ref_t *e = (queued_ref_t *)interp_unscanned_calloc(1, sizeof *e);
    if (e == NULL) return;
    if (!nabu_gc_weak_set(&e->ref, ref)) { interp_unscanned_free(e); return; }
    e->next = queued_refs;
    queued_refs = e;
}
static void queued_ref_remove(void *ref) {
    for (queued_ref_t **p = &queued_refs; *p != NULL; p = &(*p)->next) {
        if (nabu_gc_weak_get(&(*p)->ref) == ref) {
            queued_ref_t *e = *p; *p = e->next;
            nabu_gc_weak_clear(&e->ref); interp_unscanned_free(e);
            return;
        }
    }
}
/* After a collection: the references that lost their referent go to their queue. */
static void reference_enqueue_cleared(void) {
    unsigned long gc = interp_gc_count();
    if (queued_refs == NULL || gc == queued_refs_gc) return;
    queued_refs_gc = gc;
    void *ready[64];
    int n;
    do {
        n = 0;
        for (queued_ref_t **p = &queued_refs; *p != NULL && n < 64; ) {
            queued_ref_t *e = *p;
            void *ref = nabu_gc_weak_get(&e->ref);
            if (ref != NULL && reference_referent(ref) != NULL) { p = &e->next; continue; }
            if (ref != NULL) ready[n++] = ref;
            *p = e->next;
            nabu_gc_weak_clear(&e->ref); interp_unscanned_free(e);
        }
        for (int i = 0; i < n; i++) {
            void **queue = reference_field(ready[i], "queue");
            nabu_interp_method_t *m = nabu_interp_find_method("java/lang/ref/ReferenceQueue", "enqueue", "(Ljava/lang/ref/Reference;)Z");
            if (queue == NULL || *queue == NULL || m == NULL) continue;
            void *a[2] = { *queue, ready[i] };
            nabu_interp_invoke(m, a, 2);
        }
    } while (n == 64);
}
static void native_reference_init(nabu_interp_frame_t *frame, void **args, int nargs) {   /* this, referent, queue */
    frame->has_result = 0;
    void *ref = nargs > 0 ? args[0] : NULL, *referent = nargs > 1 ? args[1] : NULL, *queue = nargs > 2 ? args[2] : NULL;
    void **slot = reference_field(ref, "referent"), **qslot = reference_field(ref, "queue");
    if (slot == NULL) return;
    void *no_queue = NULL;
    if (queue == NULL) {
        void **nq = (void **)nabu_interp_static_address("java/lang/ref/ReferenceQueue", "NULL_QUEUE");
        no_queue = nq != NULL ? *nq : NULL;
    }
    if (qslot != NULL) *qslot = queue != NULL ? queue : no_queue;
    *slot = referent;
    if (!nabu_gc_weak_set(slot, referent)) return;
    if (interp_instanceof(ref, "java/lang/ref/SoftReference")) nabu_gc_ref_track(ref, slot, 1, 0);
    if (queue != NULL) queued_ref_add(ref);
}
static void native_reference_refersTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    NATIVE_RET_INT(frame, reference_referent(nargs > 0 ? args[0] : NULL) == (nargs > 1 ? args[1] : NULL));
}
static void native_reference_get0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* Reference.get() and get0() */
    frame->result = reference_referent(nargs > 0 ? args[0] : NULL);
    frame->has_result = 1;
}
static void native_reference_clear0(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **slot = nargs > 0 ? reference_field(args[0], "referent") : NULL;
    if (slot != NULL) { queued_ref_remove(args[0]); nabu_gc_weak_clear(slot); }
    frame->has_result = 0;
}
static void *reference_poll(void *queue) {
    reference_enqueue_cleared();
    nabu_interp_method_t *m = nabu_interp_find_method("java/lang/ref/ReferenceQueue", "poll", "()Ljava/lang/ref/Reference;");   /* the bytecode */
    void *a[1] = { queue };
    return m != NULL && m->code != NULL ? nabu_interp_invoke(m, a, 1) : NULL;
}
static void native_referenceQueue_poll(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 0 ? reference_poll(args[0]) : NULL;
    frame->has_result = 1;
}
/* remove() and remove(timeout): looks every 10 ms */
static void native_referenceQueue_remove(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t timeout = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0, waited = 0;
    frame->result = NULL;
    frame->has_result = 1;
    if (nargs == 0) return;
    for (;;) {
        frame->result = reference_poll(args[0]);
        if (frame->result != NULL || (timeout > 0 && waited >= timeout) || nabu_interp_uncaught_exception() != NULL) return;
        void *pause[1] = { (void *)(intptr_t)10 };
        nabu_interp_thread_sleep(frame, pause, 1);
        frame->has_result = 1;
        if (nabu_interp_uncaught_exception() != NULL) return;
        waited += 10;
    }
}
static void native_runtime_gc(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; nabu_gc_collect(); frame->has_result = 0; }

static void native_null(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }
/* ---- MethodHandle natives ----
 * Lookup.find* and unreflect* make handles that the interpreter runs itself (see nabu_interpreter.c). */
enum { K_STATIC = 0, K_VIRTUAL, K_CONSTRUCTOR, K_GETTER, K_SETTER, K_STATIC_GETTER, K_STATIC_SETTER, K_BOUND, K_INSERT, K_DROP,
       K_FILTER_RETURN, K_FILTER_ARGS, K_CONSTANT, K_IDENTITY, K_GUARD, K_SAME,
       K_PERMUTE, K_FOLD, K_COLLECT_ARGS, K_CATCH, K_SPREAD, K_COLLECT_ARRAY, K_AS_TYPE, K_ARRAY_GET, K_ARRAY_SET, K_ARRAY_LEN, K_THROW, K_LOOP, K_INVOKER, K_CALLSITE, K_TRY_FINALLY, K_TABLE_SWITCH, K_CONCAT };

static void append_type_desc(char *buf, size_t cap, const char *name) {
    size_t l = strlen(buf);
    const char *p = "I";
    if (name == NULL) name = "java/lang/Object";
    if (strcmp(name, "int") == 0) p = "I"; else if (strcmp(name, "long") == 0) p = "J"; else if (strcmp(name, "boolean") == 0) p = "Z";
    else if (strcmp(name, "byte") == 0) p = "B"; else if (strcmp(name, "short") == 0) p = "S"; else if (strcmp(name, "char") == 0) p = "C";
    else if (strcmp(name, "float") == 0) p = "F"; else if (strcmp(name, "double") == 0) p = "D"; else if (strcmp(name, "void") == 0) p = "V";
    else {
        char tmp[300];
        if (name[0] == '[') snprintf(tmp, sizeof tmp, "%s", name); else snprintf(tmp, sizeof tmp, "L%s;", name);
        for (char *q = tmp; *q; q++) if (*q == '.') *q = '/';
        if (l + strlen(tmp) < cap) strcat(buf, tmp);
        return;
    }
    if (l + 1 < cap) { buf[l] = p[0]; buf[l + 1] = 0; }
}

/* The descriptor "(params)ret" of a MethodType (its rtype and ptypes). */
static void mt_descriptor(void *mt, char *buf, size_t cap);
void nabu_mt_descriptor(void *mt, char *buf, size_t cap) { mt_descriptor(mt, buf, cap); }
static void mt_descriptor(void *mt, char *buf, size_t cap) {
    buf[0] = 0;
    int fr = nabu_interp_field_index("java/lang/invoke/MethodType", "rtype"), fp = nabu_interp_field_index("java/lang/invoke/MethodType", "ptypes");
    void *rt = (mt != NULL && fr >= 0) ? ((void **)((char *)mt + sizeof(nabu_object)))[fr] : NULL;
    void *pa = (mt != NULL && fp >= 0) ? ((void **)((char *)mt + sizeof(nabu_object)))[fp] : NULL;
    strcat(buf, "(");
    int n = pa != NULL ? *(int *)pa : 0;
    for (int i = 0; i < n; i++) append_type_desc(buf, cap, class_handle_name(((void **)((char *)pa + 8))[i]));
    strcat(buf, ")");
    append_type_desc(buf, cap, class_handle_name(rt));
}

/* MethodType.methodType(...) of up to two parameters, from Class objects. */
static void *class_array_of(void **cls, int n);
static void *mt_make(void *r, void **p, int np) {
    nabu_classfile_load_class("java/lang/invoke/MethodType");   /* a program may ask for a handle before it names a MethodType */
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy("java/lang/invoke/MethodType", "methodType", "(Ljava/lang/Class;[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", 0);
    if (t == NULL) return NULL;
    void *a[2] = { r, class_array_of(p, np) };
    void *res = nabu_interp_invoke(t, a, 2);
    if (nabu_interp_uncaught_exception() != NULL) return NULL;
    return res;
}

/* The Class object of one descriptor type at *p ("I", "Ljava/lang/String;", "[I"); advances *p. */
static void *class_of_desc(const char **p) {
    const char *d = *p; char name[300];
    switch (*d) {
    case 'I': (*p)++; return nabu_class_object_for_name("int");
    case 'J': (*p)++; return nabu_class_object_for_name("long");
    case 'Z': (*p)++; return nabu_class_object_for_name("boolean");
    case 'B': (*p)++; return nabu_class_object_for_name("byte");
    case 'S': (*p)++; return nabu_class_object_for_name("short");
    case 'C': (*p)++; return nabu_class_object_for_name("char");
    case 'F': (*p)++; return nabu_class_object_for_name("float");
    case 'D': (*p)++; return nabu_class_object_for_name("double");
    case 'V': (*p)++; return nabu_class_object_for_name("void");
    case 'L': { const char *e = strchr(d, ';'); size_t n = e ? (size_t)(e - d - 1) : 0; if (n >= sizeof name) n = sizeof name - 1; memcpy(name, d + 1, n); name[n] = 0; *p = e ? e + 1 : d + 1; return nabu_class_object_for_name(name); }
    case '[': { const char *q = d; while (*q == '[') q++; if (*q == 'L') { const char *e = strchr(q, ';'); q = e ? e + 1 : q + 1; } else q++; size_t n = (size_t)(q - d); if (n >= sizeof name) n = sizeof name - 1; memcpy(name, d, n); name[n] = 0; *p = q; return nabu_class_object_for_name(name); }
    }
    (*p)++; return NULL;
}

/* A MethodType from a method descriptor, through MethodType.methodType(Class, Class[]). */
static void *mt_from_desc(const char *desc) {
    if (desc == NULL || desc[0] != '(') return NULL;
    nabu_classfile_load_class("java/lang/invoke/MethodType");
    const char *p = desc + 1; void *cls[32]; int n = 0;
    while (*p && *p != ')' && n < 32) cls[n++] = class_of_desc(&p);
    if (*p == ')') p++;
    void *rt = class_of_desc(&p);
    void *arr = interp_array_alloc(8 + sizeof(void *) * (size_t)(n > 0 ? n : 1), 1);
    ((int *)arr)[0] = n; ((int *)arr)[1] = 8;
    for (int i = 0; i < n; i++) ((void **)((char *)arr + 8))[i] = cls[i];
    nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy("java/lang/invoke/MethodType", "methodType", "(Ljava/lang/Class;[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", 0);
    if (t == NULL) return NULL;
    void *a[2] = { rt, arr };
    void *r = nabu_interp_invoke(t, a, 2);
    return nabu_interp_uncaught_exception() != NULL ? NULL : r;
}

static void mh_result(nabu_interp_frame_t *frame, void *h) { frame->result = h; frame->has_result = 1; }

/* args: this, Class refc, String name, MethodType type */
static void native_lookup_findStatic(nabu_interp_frame_t *frame, void **args, int nargs) {
    char d[512]; if (nargs < 4) { mh_result(frame, NULL); return; }
    mt_descriptor(args[3], d, sizeof d);
    mh_result(frame, nabu_interp_mh_new(K_STATIC, class_handle_name(args[1]), (const char *)args[2], d, args[3]));
}
static void native_lookup_findVirtual(nabu_interp_frame_t *frame, void **args, int nargs) {
    char d[512]; if (nargs < 4) { mh_result(frame, NULL); return; }
    mt_descriptor(args[3], d, sizeof d);
    /* the type of the handle has the receiver in front: insertParameterTypes(0, refc) */
    void *carr = calloc(1, 16); ((int *)carr)[0] = 1; ((int *)carr)[1] = 8; ((void **)((char *)carr + 8))[0] = args[1];
    void *ex[2] = { (void *)(intptr_t)0, carr };
    void *ty = nabu_interp_mt_derive(args[3], "insertParameterTypes", "(I[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", ex, 2);
    mh_result(frame, nabu_interp_mh_new(K_VIRTUAL, class_handle_name(args[1]), (const char *)args[2], d, ty));
}
static void native_lookup_findSpecial(nabu_interp_frame_t *frame, void **args, int nargs) {
    char d[512]; if (nargs < 5) { mh_result(frame, NULL); return; }
    mt_descriptor(args[3], d, sizeof d);
    mh_result(frame, nabu_interp_mh_new(K_STATIC, class_handle_name(args[1]), (const char *)args[2], d, args[3]));
}
static void native_lookup_findConstructor(nabu_interp_frame_t *frame, void **args, int nargs) {
    char d[512]; if (nargs < 3) { mh_result(frame, NULL); return; }
    mt_descriptor(args[2], d, sizeof d);
    mh_result(frame, nabu_interp_mh_new(K_CONSTRUCTOR, class_handle_name(args[1]), "<init>", d, args[2]));
}
static void field_handle(nabu_interp_frame_t *frame, void **args, int nargs, int kind) {   /* this, Class refc, String name, Class type */
    if (nargs < 4) { mh_result(frame, NULL); return; }
    void *v = nabu_class_object_for_name("void"), *p[2];
    void *mt;
    if (kind == K_GETTER) { p[0] = args[1]; mt = mt_make(args[3], p, 1); }
    else if (kind == K_SETTER) { p[0] = args[1]; p[1] = args[3]; mt = mt_make(v, p, 2); }
    else if (kind == K_STATIC_GETTER) mt = mt_make(args[3], p, 0);
    else { p[0] = args[3]; mt = mt_make(v, p, 1); }
    mh_result(frame, nabu_interp_mh_new(kind, class_handle_name(args[1]), (const char *)args[2], "", mt));
}
static void native_lookup_findGetter(nabu_interp_frame_t *frame, void **args, int nargs) { field_handle(frame, args, nargs, K_GETTER); }
static void native_lookup_findSetter(nabu_interp_frame_t *frame, void **args, int nargs) { field_handle(frame, args, nargs, K_SETTER); }
static void native_lookup_findStaticGetter(nabu_interp_frame_t *frame, void **args, int nargs) { field_handle(frame, args, nargs, K_STATIC_GETTER); }
static void native_lookup_findStaticSetter(nabu_interp_frame_t *frame, void **args, int nargs) { field_handle(frame, args, nargs, K_STATIC_SETTER); }

/* ---- Lookup.revealDirect and MethodHandleInfo.reflectAs ----
 * The info is an object of an own class (nabu/MethodHandleInfoImpl) with natives: slots kind (a JVMS reference kind), the declaring Class,
 * the name and the MethodType; reflectAs finds the Method, Constructor or Field of the declaring class by name and parameter types. */
static const int mhi_ref_kind[7] = { 6, 5, 8, 1, 3, 2, 4 };   /* invokeStatic, invokeVirtual, newInvokeSpecial, getField, putField, getStatic, putStatic */
static void *mhi_params(const char *desc) {   /* the parameter types of a method descriptor as a Class[] */
    const char *p = desc + 1; void *cls[64]; int n = 0;
    while (*p && *p != ')' && n < 64) cls[n++] = class_of_desc(&p);
    void *arr = new_object_array(n); nabu_interp_tag_array(arr, "[Ljava/lang/Class;");
    for (int i = 0; i < n; i++) ((void **)((char *)arr + 8))[i] = cls[i];
    return arr;
}
static void *reflect_field_type(void *fld) { void *a[1] = { fld }; return nabu_interp_invoke_by_name("java/lang/reflect/Field", "getType", "()Ljava/lang/Class;", a, 1); }
static void *mhi_lookup(int kind, void **a, int n);
static void native_lookup_revealDirect(nabu_interp_frame_t *frame, void **args, int nargs) {
    static nabu_type_info *ti = NULL;
    int kind = 0; const char *cls = NULL, *name = NULL, *desc = NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 2 || !nabu_interp_mh_direct(args[1], &kind, &cls, &name, &desc)) {
        nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", "not a direct method handle");
        return;
    }
    if (ti == NULL) {
        nabu_register_synthetic_class("nabu/MethodHandleInfoImpl", "java/lang/Object", "java/lang/invoke/MethodHandleInfo");
        ti = (nabu_type_info *)nabu_register_interpreted_type("nabu/MethodHandleInfoImpl", "java/lang/Object", 0, NULL, NULL);
    }
    void *dc = nabu_class_object_for_name(cls), *mt = NULL;
    if (kind <= 2) mt = mt_from_desc(desc);
    else {   /* a field: the type of the field */
        void *fargs[2] = { dc, (void *)name };
        void *fld = mhi_lookup(2, fargs, 2);
        if (nabu_interp_uncaught_exception() != NULL || fld == NULL) return;
        void *ft = reflect_field_type(fld), *p[1] = { ft };
        mt = (kind == 3 || kind == 5) ? mt_make(ft, p, 0) : mt_make(nabu_class_object_for_name("void"), p, 1);
    }
    void *o = interp_object_alloc(sizeof(nabu_object) + 4 * sizeof(void *)); ((nabu_object *)o)->type = ti;
    void **f = (void **)((char *)o + sizeof(nabu_object));
    int rk = mhi_ref_kind[kind];
    if (kind == 1 && nabu_class_is_interface(cls)) rk = 9;
    f[0] = (void *)(intptr_t)rk; f[1] = dc; f[2] = (void *)name; f[3] = mt;
    frame->result = o;
}
#define MHI(o) ((void **)((char *)(o) + sizeof(nabu_object)))
static void native_mhi_kind(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = MHI(args[0])[0]; frame->has_result = 1; }
static void native_mhi_class(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = MHI(args[0])[1]; frame->has_result = 1; }
static void native_mhi_name(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int rk = (int)(intptr_t)MHI(args[0])[0];
    frame->result = rk == 8 ? (void *)"<init>" : MHI(args[0])[2]; frame->has_result = 1;
}
static void native_mhi_type(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = MHI(args[0])[3]; frame->has_result = 1; }
/* the Method, Constructor or Field the info stands for (reflect_lookup is what Class.getDeclaredMethod and its siblings are) */
static void *mhi_lookup(int kind, void **a, int n) {
    nabu_interp_frame_t fr; memset(&fr, 0, sizeof fr);
    reflect_lookup(&fr, a, n, kind, 0);
    return fr.has_result ? fr.result : NULL;
}
static void *mhi_member(void *info) {
    int rk = (int)(intptr_t)MHI(info)[0]; void *dc = MHI(info)[1], *name = MHI(info)[2], *mt = MHI(info)[3];
    if (rk >= 1 && rk <= 4) { void *a[2] = { dc, name }; return mhi_lookup(2, a, 2); }
    char d[512]; mt_descriptor(mt, d, sizeof d);
    void *pa = mhi_params(d);
    if (rk == 8) { void *a[2] = { dc, pa }; return mhi_lookup(1, a, 2); }
    void *a[3] = { dc, name, pa };
    return mhi_lookup(0, a, 3);
}
static void native_mhi_reflectAs(nabu_interp_frame_t *frame, void **args, int nargs) {   /* this, Class expected, Lookup */
    (void)nargs; frame->has_result = 1; frame->result = mhi_member(args[0]);
}
static void native_mhi_modifiers(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int rk = (int)(intptr_t)MHI(args[0])[0];
    void *m = mhi_member(args[0]); frame->has_result = 1; frame->result = NULL;
    if (m == NULL) return;
    void *a[1] = { m };
    frame->result = nabu_interp_invoke_by_name(rk == 8 ? "java/lang/reflect/Constructor" : rk <= 4 ? "java/lang/reflect/Field" : "java/lang/reflect/Method", "getModifiers", "()I", a, 1);
}
static void native_mhi_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; void *o = args[0];
    void *a[4] = { MHI(o)[0], MHI(o)[1], MHI(o)[2], MHI(o)[3] };
    if ((int)(intptr_t)MHI(o)[0] == 8) a[2] = (void *)"<init>";
    frame->has_result = 1;
    frame->result = nabu_interp_invoke_by_name("java/lang/invoke/MethodHandleInfo", "toString", "(ILjava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/String;", a, 4);
}

/* Lookup.unreflect(Method) and unreflectConstructor(Constructor): the side table of the reflection objects has class, name and descriptor. */
static void native_lookup_unreflect(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_method_info_t *mi = nargs > 1 ? nabu_lookup_method_info(args[1]) : NULL;
    nabu_method_info_t cmi;   /* a Constructor (unreflectConstructor) is in the side table of the constructors */
    nabu_constructor_info_t *ci = mi == NULL && nargs > 1 ? nabu_lookup_ctor_info(args[1]) : NULL;
    if (ci != NULL) { cmi.obj = ci->obj; cmi.cls = ci->cls; cmi.name = "<init>"; cmi.desc = ci->desc; mi = &cmi; }
    if (mi == NULL) { if (getenv("NABU_TRACE_MH")) fprintf(stderr, "unreflect: no method info for %s\n", nargs > 1 && args[1] != NULL ? nabu_compiled_type_name(args[1]) : "null"); mh_result(frame, NULL); return; }
    nabu_interp_method_t *m = nabu_interp_find_method(mi->cls, mi->name, mi->desc);
    int is_static = m != NULL && (m->access & 0x0008);
    int ctor = strcmp(mi->name, "<init>") == 0;
    void *mt = mt_from_desc(mi->desc);
    if (mt != NULL && !is_static && !ctor) {   /* a virtual method takes its receiver first */
        void *carr = calloc(1, 16); ((int *)carr)[0] = 1; ((int *)carr)[1] = 8; ((void **)((char *)carr + 8))[0] = nabu_class_object_for_name(mi->cls);
        void *ex[2] = { (void *)(intptr_t)0, carr };
        void *t2 = nabu_interp_mt_derive(mt, "insertParameterTypes", "(I[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", ex, 2);
        if (t2 != NULL) mt = t2;
    }
    mh_result(frame, nabu_interp_mh_new(ctor ? K_CONSTRUCTOR : is_static ? K_STATIC : K_VIRTUAL, mi->cls, mi->name, mi->desc, mt));
}
static void native_lookup_unreflectGetter(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_field_info_t *fi = nargs > 1 ? nabu_lookup_field_info(args[1]) : NULL;
    if (fi == NULL) { mh_result(frame, NULL); return; }
    mh_result(frame, nabu_interp_mh_new(K_GETTER, fi->cls, fi->name, "", NULL));
}
static void native_lookup_unreflectSetter(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_field_info_t *fi = nargs > 1 ? nabu_lookup_field_info(args[1]) : NULL;
    if (fi == NULL) { mh_result(frame, NULL); return; }
    mh_result(frame, nabu_interp_mh_new(K_SETTER, fi->cls, fi->name, "", NULL));
}
static void native_lookup_bind(nabu_interp_frame_t *frame, void **args, int nargs) {   /* this, Object receiver, String name, MethodType */
    char d[512]; if (nargs < 4) { mh_result(frame, NULL); return; }
    mt_descriptor(args[3], d, sizeof d);
    const char *rt = args[1] != NULL ? nabu_compiled_type_name(args[1]) : NULL;
    void *h = nabu_interp_mh_new(K_VIRTUAL, rt != NULL ? rt : "java/lang/Object", (const char *)args[2], d, args[3]);
    mh_result(frame, nabu_interp_mh_derive(K_BOUND, h, NULL, 0, &args[1], 1, args[3]));
}

/* MethodHandle.bindTo(x), asType(type), asVarargsCollector / withVarargs (the handle itself) */
static void native_mh_bindTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2) { mh_result(frame, NULL); return; }
    void *ex[2] = { (void *)(intptr_t)0, (void *)(intptr_t)1 };
    void *ty = nabu_interp_mt_derive(nabu_interp_mh_type(args[0]), "dropParameterTypes", "(II)Ljava/lang/invoke/MethodType;", ex, 2);
    mh_result(frame, nabu_interp_mh_derive(K_BOUND, args[0], NULL, 0, &args[1], 1, ty));
}
/* asType and explicitCastArguments: the handle with another type; arguments and result are converted (boxing, unboxing, widening). */
static void native_mh_asType(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2) { mh_result(frame, NULL); return; }
    char sd[512], td[512];
    mt_descriptor(args[1], sd, sizeof sd); mt_descriptor(nabu_interp_mh_type(args[0]), td, sizeof td);
    mh_result(frame, nabu_interp_mh_make(K_AS_TYPE, NULL, args[0], NULL, 0, 0, 0, NULL, 0, args[1], sd, td));
}

/* helpers of the combinators below */
static int mt_params(void *mt) { return (int)(intptr_t)nabu_interp_mt_derive(mt, "parameterCount", "()I", NULL, 0); }
static int mt_is_void(void *mt) {
    void *rt = nabu_interp_mt_derive(mt, "returnType", "()Ljava/lang/Class;", NULL, 0);
    const char *n = class_handle_name(rt);
    return n != NULL && strcmp(n, "void") == 0;
}
static void *class_array_of(void **cls, int n) {
    void *a = interp_array_alloc(8 + (size_t)(n > 0 ? n : 1) * 8, 1);
    ((int *)a)[0] = n; ((int *)a)[1] = 8;
    for (int i = 0; i < n; i++) ((void **)((char *)a + 8))[i] = cls[i];
    return a;
}
static void *mt_drop(void *mt, int from, int to) {
    void *ex[2] = { (void *)(intptr_t)from, (void *)(intptr_t)to };
    return nabu_interp_mt_derive(mt, "dropParameterTypes", "(II)Ljava/lang/invoke/MethodType;", ex, 2);
}
static void *mt_insert(void *mt, int at, void *class_array) {
    void *ex[2] = { (void *)(intptr_t)at, class_array };
    return nabu_interp_mt_derive(mt, "insertParameterTypes", "(I[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", ex, 2);
}
/* The letter of the component of an array class ("[I" gives 'I', an array of references 'L') and its class. */
static char array_comp_char(void *arrayClass) {
    const char *n = class_handle_name(arrayClass);
    return (n != NULL && n[0] == '[') ? ((n[1] == 'L' || n[1] == '[') ? 'L' : n[1]) : 'L';
}
static void *array_comp_class(void *arrayClass) {
    const char *n = class_handle_name(arrayClass);
    char tmp[300];
    if (n == NULL || n[0] != '[') return nabu_class_object_for_name("java/lang/Object");
    snprintf(tmp, sizeof tmp, "%s", n + 1);
    for (char *q = tmp; *q; q++) if (*q == '.') *q = '/';
    const char *p = tmp;
    return desc_to_class(&p);
}
static void native_mh_self(nabu_interp_frame_t *frame, void **args, int nargs) { mh_result(frame, nargs > 0 ? args[0] : NULL); }

/* MethodHandles statics */
static void native_mhs_insertArguments(nabu_interp_frame_t *frame, void **args, int nargs) {   /* MethodHandle target, int pos, Object... values */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    int pos = (int)(intptr_t)args[1], n = args[2] != NULL ? *(int *)args[2] : 0;
    void *ex[2] = { (void *)(intptr_t)pos, (void *)(intptr_t)(pos + n) };
    void *ty = nabu_interp_mt_derive(nabu_interp_mh_type(args[0]), "dropParameterTypes", "(II)Ljava/lang/invoke/MethodType;", ex, 2);
    mh_result(frame, nabu_interp_mh_derive(K_INSERT, args[0], NULL, pos, n > 0 ? (void **)((char *)args[2] + 8) : NULL, n, ty));
}
static void native_mhs_dropArguments(nabu_interp_frame_t *frame, void **args, int nargs) {   /* MethodHandle target, int pos, Class... types */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    int pos = (int)(intptr_t)args[1], n = args[2] != NULL ? *(int *)args[2] : 0;
    void *ex[2] = { (void *)(intptr_t)pos, args[2] };
    void *ty = nabu_interp_mt_derive(nabu_interp_mh_type(args[0]), "insertParameterTypes", "(I[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", ex, 2);
    mh_result(frame, nabu_interp_mh_derive(K_DROP, args[0], NULL, pos, NULL, n, ty));
}
static void native_mhs_filterReturnValue(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2) { mh_result(frame, NULL); return; }
    void *rt = nabu_interp_mt_derive(nabu_interp_mh_type(args[1]), "returnType", "()Ljava/lang/Class;", NULL, 0);
    void *ty = nabu_interp_mt_derive(nabu_interp_mh_type(args[0]), "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", &rt, 1);
    mh_result(frame, nabu_interp_mh_derive(K_FILTER_RETURN, args[0], args[1], 0, NULL, 0, ty));
}
static void native_mhs_filterArguments(nabu_interp_frame_t *frame, void **args, int nargs) {   /* target, int pos, MethodHandle... filters */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    int n = args[2] != NULL ? *(int *)args[2] : 0;
    void **flt = n > 0 ? (void **)((char *)args[2] + 8) : NULL;
    void *ty = nabu_interp_mh_type(args[0]);
    for (int i = 0; i < n && ty != NULL; i++) {   /* the parameter a filter takes replaces the one of the target */
        if (flt[i] == NULL) continue;
        void *ft = nabu_interp_mh_type(flt[i]);
        void *pi[1] = { (void *)(intptr_t)0 };
        void *pt = ft != NULL ? nabu_interp_mt_derive(ft, "parameterType", "(I)Ljava/lang/Class;", pi, 1) : NULL;
        if (pt == NULL) continue;
        void *ex[2] = { (void *)(intptr_t)((int)(intptr_t)args[1] + i), pt };
        void *t2 = nabu_interp_mt_derive(ty, "changeParameterType", "(ILjava/lang/Class;)Ljava/lang/invoke/MethodType;", ex, 2);
        if (t2 != NULL) ty = t2;
    }
    mh_result(frame, nabu_interp_mh_derive(K_FILTER_ARGS, args[0], NULL, (int)(intptr_t)args[1], flt, n, ty));
}
static void native_mhs_constant(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2) { mh_result(frame, NULL); return; }
    void *ty = mt_make(args[0], NULL, 0);
    mh_result(frame, nabu_interp_mh_derive(K_CONSTANT, NULL, NULL, 0, &args[1], 1, ty));
}
static void native_mhs_identity(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    void *p[1] = { args[0] };
    mh_result(frame, nabu_interp_mh_derive(K_IDENTITY, NULL, NULL, 0, NULL, 0, mt_make(args[0], p, 1)));
}
static void native_mhs_guardWithTest(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 3) { mh_result(frame, NULL); return; }
    void *h = nabu_interp_mh_derive(K_GUARD, args[0], args[1], 0, NULL, 0, nabu_interp_mh_type(args[1]));
    nabu_interp_mh_set_third(h, args[2]);
    mh_result(frame, h);
}
static void native_mhs_explicitCast(nabu_interp_frame_t *frame, void **args, int nargs) { native_mh_asType(frame, args, nargs); }

static void native_mhs_permuteArguments(nabu_interp_frame_t *frame, void **args, int nargs) {   /* target, MethodType newType, int... reorder */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    int n = args[2] != NULL ? *(int *)args[2] : 0;
    void *vals[32]; if (n > 32) n = 32;
    for (int i = 0; i < n; i++) vals[i] = (void *)(intptr_t)((int *)((char *)args[2] + 8))[i];
    mh_result(frame, nabu_interp_mh_make(K_PERMUTE, NULL, args[0], NULL, 0, 0, 0, vals, n, args[1], NULL, NULL));
}
static void fold_or_collect(nabu_interp_frame_t *frame, void *target, int pos, void *combiner, int kind) {
    void *tt = nabu_interp_mh_type(target), *ct = nabu_interp_mh_type(combiner);
    int cv = mt_is_void(ct), k = mt_params(ct);
    void *ty = tt;
    if (kind == K_FOLD) { if (!cv) ty = mt_drop(tt, pos, pos + 1); }
    else {
        if (!cv) ty = mt_drop(tt, pos, pos + 1);
        void *pa = nabu_interp_mt_derive(ct, "parameterArray", "()[Ljava/lang/Class;", NULL, 0);
        if (pa != NULL && ty != NULL) ty = mt_insert(ty, pos, pa);
    }
    mh_result(frame, nabu_interp_mh_make(kind, NULL, target, combiner, pos, k, cv, NULL, 0, ty, NULL, NULL));
}
static void native_mhs_foldArguments(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs == 2) fold_or_collect(frame, args[0], 0, args[1], K_FOLD);
    else if (nargs >= 3) fold_or_collect(frame, args[0], (int)(intptr_t)args[1], args[2], K_FOLD);
    else mh_result(frame, NULL);
}
static void native_mhs_collectArguments(nabu_interp_frame_t *frame, void **args, int nargs) {   /* target, int pos, filter */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    fold_or_collect(frame, args[0], (int)(intptr_t)args[1], args[2], K_COLLECT_ARGS);
}
static void native_mhs_catchException(nabu_interp_frame_t *frame, void **args, int nargs) {   /* target, Class exception, handler */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    const char *ex = class_handle_name(args[1]);
    char cn[256]; snprintf(cn, sizeof cn, "%s", ex != NULL ? ex : "java/lang/Throwable");
    for (char *q = cn; *q; q++) if (*q == '.') *q = '/';
    mh_result(frame, nabu_interp_mh_make(K_CATCH, cn, args[0], args[2], 0, mt_params(nabu_interp_mh_type(args[2])), 0, NULL, 0, nabu_interp_mh_type(args[0]), NULL, NULL));
}
/* asSpreader(Class arrayType, int count) and asSpreader(int pos, Class arrayType, int count) */
static void spreader(nabu_interp_frame_t *frame, void *h, int pos, void *arrayClass, int count) {
    void *tt = nabu_interp_mh_type(h);
    if (pos < 0) pos = mt_params(tt) - count;
    void *ty = mt_drop(tt, pos, pos + count);
    void *one[1] = { arrayClass };
    if (ty != NULL) ty = mt_insert(ty, pos, class_array_of(one, 1));
    mh_result(frame, nabu_interp_mh_make(K_SPREAD, NULL, h, NULL, pos, count, 0, NULL, (int)array_comp_char(arrayClass), ty, NULL, NULL));
}
static void native_mh_asSpreader(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs == 3) spreader(frame, args[0], -1, args[1], (int)(intptr_t)args[2]);
    else if (nargs >= 4) spreader(frame, args[0], (int)(intptr_t)args[1], args[2], (int)(intptr_t)args[3]);
    else mh_result(frame, NULL);
}
static void collector(nabu_interp_frame_t *frame, void *h, int pos, void *arrayClass, int count) {
    void *tt = nabu_interp_mh_type(h);
    if (pos < 0) pos = mt_params(tt) - 1;
    void *ty = mt_drop(tt, pos, pos + 1);
    void *comp = array_comp_class(arrayClass), *many[64]; int c = count < 64 ? count : 64;
    for (int i = 0; i < c; i++) many[i] = comp;
    if (ty != NULL) ty = mt_insert(ty, pos, class_array_of(many, c));
    mh_result(frame, nabu_interp_mh_make(K_COLLECT_ARRAY, NULL, h, NULL, pos, count, 0, NULL, (int)array_comp_char(arrayClass), ty, NULL, NULL));
}
static void native_mh_asCollector(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs == 3) collector(frame, args[0], -1, args[1], (int)(intptr_t)args[2]);
    else if (nargs >= 4) collector(frame, args[0], (int)(intptr_t)args[1], args[2], (int)(intptr_t)args[3]);
    else mh_result(frame, NULL);
}
/* exactInvoker(type) and invoker(type): a handle that takes the handle to call in front of its arguments */
static void native_mhs_invoker(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    void *one[1] = { nabu_class_object_for_name("java/lang/invoke/MethodHandle") };
    mh_result(frame, nabu_interp_mh_make(K_INVOKER, NULL, NULL, NULL, 0, 0, 0, NULL, 0, mt_insert(args[0], 0, class_array_of(one, 1)), NULL, NULL));
}
/* AccessibleObject.checkCanSetAccessible(caller, declaringClass, throwExceptionIfDenied): there is no module system here (so every
 * setAccessible is allowed), except for the non-public members of String: its object is not the JDK's (the text is a C string, there are no
 * `value`, `coder` or `hash` fields), so reading them would crash. Denied as java denies them: InaccessibleObjectException. */
static void native_check_can_set_accessible(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = (void *)(intptr_t)1;
    if (nargs < 4 || args[2] == NULL) return;
    const char *dc = class_handle_name(args[2]);
    if (dc == NULL || (strcmp(dc, "java.lang.String") != 0 && strcmp(dc, "java/lang/String") != 0)) return;
    const char *tn = nabu_compiled_type_name(args[0]);
    void *a[1] = { args[0] };
    int mods = tn != NULL ? (int)(intptr_t)nabu_interp_invoke_by_name(tn, "getModifiers", "()I", a, 1) : 0;
    if (mods & 1) return;   /* public */
    if (!((int)(intptr_t)args[3] & 1)) { frame->result = NULL; return; }
    char *what = nabu_interp_object_to_string(args[0]), msg[700];
    snprintf(msg, sizeof msg, "Unable to make %s accessible: module java.base does not \"opens java.lang\" to unnamed module @%x", what != NULL ? what : "member", (unsigned)(uintptr_t)args[0] >> 4);
    free(what);
    nabu_interp_throw_msg("java/lang/reflect/InaccessibleObjectException", "java/lang/RuntimeException", msg);
    frame->result = NULL;
}
/* StringConcatFactory.makeConcatWithConstants(Lookup, String name, MethodType, String recipe, Object... constants) and makeConcat(Lookup, String, MethodType):
 * a ConstantCallSite whose target is a handle that makes the text (the JDK's own is built from LambdaForms and the helpers that read the bytes of a String). */
static void mh_throw_npe(nabu_interp_frame_t *frame);
static void *concat_site(void *mtype, const char *recipe, void **consts, int ncons) {
    char d[600]; mt_descriptor(mtype, d, sizeof d);
    void *h = nabu_interp_mh_make(K_CONCAT, NULL, NULL, NULL, 0, 0, 0, consts, ncons, mtype, recipe, d);
    nabu_classfile_load_class("java/lang/invoke/ConstantCallSite");
    void *site = nabu_interp_new_object("java/lang/invoke/ConstantCallSite");
    void *a[2] = { site, h };
    nabu_interp_invoke_by_name("java/lang/invoke/ConstantCallSite", "<init>", "(Ljava/lang/invoke/MethodHandle;)V", a, 2);
    return site;
}
static void native_concat_withConstants(nabu_interp_frame_t *frame, void **args, int nargs) {   /* Lookup, name, MethodType, recipe, constants[] */
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 5 || args[2] == NULL || args[3] == NULL) { mh_throw_npe(frame); return; }
    int nc = args[4] != NULL ? *(int *)args[4] : 0;
    frame->result = concat_site(args[2], (const char *)args[3], nc > 0 ? (void **)((char *)args[4] + 8) : NULL, nc);
}
static void native_concat_make(nabu_interp_frame_t *frame, void **args, int nargs) {   /* Lookup, name, MethodType */
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 3 || args[2] == NULL) { mh_throw_npe(frame); return; }
    char d[600]; mt_descriptor(args[2], d, sizeof d);
    char recipe[80]; int n = 0;
    for (const char *p = d + 1; *p && *p != ')' && n < 78; n++) { if (*p == 'L') { while (*p && *p != ';') p++; if (*p) p++; } else if (*p == '[') { while (*p == '[') p++; if (*p == 'L') { while (*p && *p != ';') p++; } if (*p) p++; } else p++; recipe[n] = 1; }
    recipe[n] = 0;
    frame->result = concat_site(args[2], recipe, NULL, 0);
}
/* MutableCallSite and VolatileCallSite: the target is a field; dynamicInvoker reads it at every call */
static void **callsite_target(void *site) {
    int fi = site != NULL ? nabu_interp_field_index("java/lang/invoke/CallSite", "target") : -1;
    return fi >= 0 ? &((void **)((char *)site + sizeof(nabu_object)))[fi] : NULL;
}
static void native_callsite_dynamicInvoker(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **target = nargs > 0 ? callsite_target(args[0]) : NULL;
    if (target == NULL) { mh_result(frame, NULL); return; }
    mh_result(frame, nabu_interp_mh_make(K_CALLSITE, NULL, NULL, NULL, 0, 0, 0, args, 1, nabu_interp_mh_type(*target), NULL, NULL));
}
static void native_callsite_setTarget(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **target = nargs > 1 ? callsite_target(args[0]) : NULL;
    if (target != NULL) *target = args[1];
    frame->has_result = 0;
}

/* dropReturn: the handle seen as one that returns void (asType drops the result) */
static void native_mhs_dropReturn(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    if (mt_is_void(nabu_interp_mh_type(args[0]))) { mh_result(frame, args[0]); return; }
    void *v = nabu_class_object_for_name("void");
    void *a[2] = { args[0], nabu_interp_mt_derive(nabu_interp_mh_type(args[0]), "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", &v, 1) };
    native_mh_asType(frame, a, 2);
}

static void native_mhs_arrayElementGetter(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    void *p[2] = { args[0], nabu_class_object_for_name("int") };
    mh_result(frame, nabu_interp_mh_make(K_ARRAY_GET, NULL, NULL, NULL, 0, (int)array_comp_char(args[0]), 0, NULL, 0, mt_make(array_comp_class(args[0]), p, 2), NULL, NULL));
}
static void native_mhs_arrayElementSetter(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    void *p[2] = { args[0], nabu_class_object_for_name("int") }, *comp[1] = { array_comp_class(args[0]) };
    void *ty = mt_make(nabu_class_object_for_name("void"), p, 2);
    if (ty != NULL) ty = nabu_interp_mt_derive(ty, "appendParameterTypes", "([Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", (void *[]){ class_array_of(comp, 1) }, 1);
    mh_result(frame, nabu_interp_mh_make(K_ARRAY_SET, NULL, NULL, NULL, 0, (int)array_comp_char(args[0]), 0, NULL, 0, ty, NULL, NULL));
}
static void native_mhs_arrayLength(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    void *p[1] = { args[0] };
    mh_result(frame, nabu_interp_mh_make(K_ARRAY_LEN, NULL, NULL, NULL, 0, 0, 0, NULL, 0, mt_make(nabu_class_object_for_name("int"), p, 1), NULL, NULL));
}
static void native_class_isAssignableFrom(nabu_interp_frame_t *frame, void **args, int nargs);
static int cls_assignable(void *to, void *from) {
    nabu_interp_frame_t f; memset(&f, 0, sizeof f);
    void *a[2] = { to, from };
    native_class_isAssignableFrom(&f, a, 2);
    return (int)(intptr_t)f.result;
}
/* The checks of the loop combinators, with the messages of the JDK (MethodHandles.whileLoopChecks and its companions). */
static void *mt_rtype(void *mt) {
    int fr = nabu_interp_field_index("java/lang/invoke/MethodType", "rtype");
    return (mt != NULL && fr >= 0) ? ((void **)((char *)mt + sizeof(nabu_object)))[fr] : NULL;
}
static int mt_ptype_count(void *mt) {
    int fp = nabu_interp_field_index("java/lang/invoke/MethodType", "ptypes");
    void *pa = (mt != NULL && fp >= 0) ? ((void **)((char *)mt + sizeof(nabu_object)))[fp] : NULL;
    return pa != NULL ? *(int *)pa : 0;
}
static void *mt_ptype(void *mt, int i) {
    int fp = nabu_interp_field_index("java/lang/invoke/MethodType", "ptypes");
    void *pa = ((void **)((char *)mt + sizeof(nabu_object)))[fp];
    return ((void **)((char *)pa + 8))[i];
}
/* MethodType.effectivelyIdenticalParameters(skip, list): the parameters after skip are a prefix of the list (of n classes). */
static int mt_eff_identical(void *mt, int skip, void **list, int n) {
    int len = mt_ptype_count(mt);
    if (skip > len || len - skip > n) return 0;
    for (int i = skip; i < len; i++) if (mt_ptype(mt, i) != list[i - skip]) return 0;
    return 1;
}
static void *mt_from_list(void *r, void **list, int n) {
    nabu_classfile_load_class("java/lang/invoke/MethodType");
    void *ty = mt_make(r, NULL, 0);
    if (n > 0 && ty != NULL) ty = nabu_interp_mt_derive(ty, "appendParameterTypes", "([Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", (void *[]){ class_array_of(list, n) }, 1);
    return ty;
}
static void mh_throw_iae(nabu_interp_frame_t *frame, char *msg) {
    nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", msg);
    frame->has_result = 0;
}
static void mh_throw_npe(nabu_interp_frame_t *frame) {
    nabu_interp_throw_msg("java/lang/NullPointerException", "java/lang/RuntimeException", NULL);
    frame->has_result = 0;
}
/* "<what> must match: <t1> != <t2>" */
static void mh_mismatch(nabu_interp_frame_t *frame, const char *what, void *t1, void *t2) {
    char *a = nabu_interp_object_to_string(t1), *b = nabu_interp_object_to_string(t2);
    size_t n = strlen(what) + strlen(a) + strlen(b) + 32;
    char *m = (char *)malloc(n);
    snprintf(m, n, "%s must match: %s != %s", what, a, b);
    free(a); free(b);
    mh_throw_iae(frame, m);
}
static void *mt_param_list(void *mt, int from, void ***out, int *nout) {
    int len = mt_ptype_count(mt), n = len > from ? len - from : 0;
    void **l = (void **)malloc(sizeof(void *) * (size_t)(n > 0 ? n : 1));
    for (int i = 0; i < n; i++) l[i] = mt_ptype(mt, from + i);
    *out = l; *nout = n;
    return mt;
}
/* The checks of the body shared by while, counted and iterated loops: the loop variable V comes first when the body returns a value.
   Gives the external parameter list (after V and, for counted and iterated loops, the counter or element) in ext/next. Returns 0 after a throw. */
static int loop_body_check(nabu_interp_frame_t *frame, void *bt, int extra, void *extra_cls, void ***ext, int *next, int *vsize_out) {
    void *rt = mt_rtype(bt);
    int vsize = mt_is_void(bt) ? 0 : 1, n = mt_ptype_count(bt);
    *vsize_out = vsize;
    if (vsize != 0 && (n == 0 || mt_ptype(bt, 0) != rt)) {
        void *ra[1] = { rt };
        mh_mismatch(frame, "body function", bt, mt_insert(bt, 0, class_array_of(ra, 1)));
        return 0;
    }
    if (extra && n <= vsize) {
        void *oa[1] = { extra_cls != NULL ? extra_cls : nabu_class_object_for_name("java/lang/Object") };
        mh_mismatch(frame, "body function", bt, mt_insert(bt, vsize, class_array_of(oa, 1)));
        return 0;
    }
    if (extra && extra_cls != NULL && mt_ptype(bt, vsize) != extra_cls) {
        void *oa[1] = { extra_cls };
        mh_mismatch(frame, "body function", bt, mt_insert(bt, vsize, class_array_of(oa, 1)));
        return 0;
    }
    mt_param_list(bt, vsize + (extra ? 1 : 0), ext, next);
    return 1;
}
static int init_check(nabu_interp_frame_t *frame, void *init, void *rt, void **ext, int next) {
    if (init == NULL) return 1;
    void *it = nabu_interp_mh_type(init);
    if (mt_rtype(it) != rt || !mt_eff_identical(it, 0, ext, next)) {
        mh_mismatch(frame, "loop initializer", it, mt_from_list(rt, ext, next));
        return 0;
    }
    return 1;
}
static int while_loop_check(nabu_interp_frame_t *frame, void *init, void *pred, void *body) {
    if (pred == NULL || body == NULL) { mh_throw_npe(frame); return 0; }
    void *bt = nabu_interp_mh_type(body), *rt = mt_rtype(bt), **ext = NULL, **inner = NULL; int next = 0, ninner = 0, vs = 0;
    if (!loop_body_check(frame, bt, 0, NULL, &ext, &next, &vs)) return 0;
    mt_param_list(bt, 0, &inner, &ninner);
    void *pt = nabu_interp_mh_type(pred);
    int ok = 1;
    if (mt_rtype(pt) != nabu_class_object_for_name("boolean") || !mt_eff_identical(pt, 0, inner, ninner)) {
        mh_mismatch(frame, "loop predicate", pt, mt_from_list(nabu_class_object_for_name("boolean"), inner, ninner)); ok = 0;
    }
    if (ok) ok = init_check(frame, init, rt, ext, next);
    free(ext); free(inner);
    return ok;
}
static int counted_loop_check(nabu_interp_frame_t *frame, void *start, void *end, void *init, void *body) {
    if (end == NULL || body == NULL || (start == NULL && 0)) { mh_throw_npe(frame); return 0; }
    void *intc = nabu_class_object_for_name("int"), *et = nabu_interp_mh_type(end), *st = start != NULL ? nabu_interp_mh_type(start) : et;
    if (mt_rtype(st) != intc) {
        mh_mismatch(frame, "start function", st, nabu_interp_mt_derive(st, "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", (void *[]){ intc }, 1));
        return 0;
    }
    if (mt_rtype(et) != intc) {
        mh_mismatch(frame, "end function", et, nabu_interp_mt_derive(et, "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", (void *[]){ intc }, 1));
        return 0;
    }
    void *bt = nabu_interp_mh_type(body), *rt = mt_rtype(bt), **ext = NULL; int next = 0, vs = 0;
    if (!loop_body_check(frame, bt, 1, intc, &ext, &next, &vs)) return 0;
    int ok = 1;
    void **outer = ext; int nouter = next;
    if (nouter == 0) mt_param_list(et, 0, &outer, &nouter);
    if (!mt_eff_identical(st, 0, outer, nouter)) { mh_mismatch(frame, "start parameter types", st, mt_from_list(intc, outer, nouter)); ok = 0; }
    if (ok && et != st && !mt_eff_identical(et, 0, outer, nouter)) { mh_mismatch(frame, "end parameter types", et, mt_from_list(intc, outer, nouter)); ok = 0; }
    if (ok) ok = init_check(frame, init, rt, outer, nouter);
    if (outer != ext) free(outer);
    free(ext);
    return ok;
}
static int iterated_loop_check(nabu_interp_frame_t *frame, void *iterator, void *init, void *body) {
    if (body == NULL) { mh_throw_npe(frame); return 0; }
    void *bt = nabu_interp_mh_type(body), *rt = mt_rtype(bt), **ext = NULL; int next = 0, vs = 0;
    if (!loop_body_check(frame, bt, 1, NULL, &ext, &next, &vs)) return 0;
    int ok = 1;
    void **outer = ext; int nouter = next;
    void *iterable = nabu_class_object_for_name("java/lang/Iterable");
    if (iterator != NULL) {
        void *itt = nabu_interp_mh_type(iterator);
        if (nouter == 0) mt_param_list(itt, 0, &outer, &nouter);
        void *ir = mt_rtype(itt); const char *irn = class_handle_name(ir);
        void *iterc = nabu_class_object_for_name("java/util/Iterator");
        void *a[1] = { iterc };
        int isit = irn != NULL && ir != NULL && cls_assignable(iterc, ir);
        (void)a;
        if (!isit) { mh_throw_iae(frame, strdup("iteratedLoop first argument must have Iterator return type")); ok = 0; }
        else if (!mt_eff_identical(itt, 0, outer, nouter)) { mh_mismatch(frame, "iterator parameters", itt, mt_from_list(ir, outer, nouter)); ok = 0; }
    } else if (nouter == 0) {
        /* the external parameter list is the Iterable alone */
        if (outer != ext) free(outer);
        outer = (void **)malloc(sizeof(void *)); outer[0] = iterable; nouter = 1;
    } else {
        void *first = outer[0];
        int isab = cls_assignable(iterable, first);
        if (!isab) {
            const char *fn = class_handle_name(first); char *s = nabu_interp_object_to_string(first); (void)fn;
            size_t n = strlen(s) + 64; char *m = (char *)malloc(n);
            snprintf(m, n, "inferred first loop argument must inherit from Iterable: %s", s); free(s);
            mh_throw_iae(frame, m); ok = 0;
        }
    }
    if (ok) ok = init_check(frame, init, rt, outer, nouter);
    if (outer != ext) free(outer);
    free(ext);
    return ok;
}

/* The loop combinators: the type is the one of the body without the loop variable (and the counter or element). */
static void loop_handle(nabu_interp_frame_t *frame, int variant, void *init, void *pred, void *body) {
    void *bt = nabu_interp_mh_type(body);
    int is_void = mt_is_void(bt);
    int drop = (is_void ? 0 : 1) + (variant == 0 || variant == 3 ? 1 : 0);
    void *ty = drop > 0 ? mt_drop(bt, 0, drop) : bt;
    if (variant == 3 && init == NULL && pred == NULL) { /* the first parameter is the Iterable: it is among the remaining ones */ }
    mh_result(frame, nabu_interp_mh_make(K_LOOP, NULL, init, pred, 0, variant, is_void, NULL, 0, ty, NULL, NULL));
    nabu_interp_mh_set_third(frame->result, body);
}
static void native_mhs_countedLoop(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (iterations, init, body) */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    if (!counted_loop_check(frame, NULL, args[0], args[1], args[2])) return;
    loop_handle(frame, 0, args[1], args[0], args[2]);
}
static void native_mhs_countedLoop4(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (start, end, init, body) */
    if (nargs < 4 || args[0] == NULL) { mh_throw_npe(frame); return; }
    if (!counted_loop_check(frame, args[0], args[1], args[2], args[3])) return;
    loop_handle(frame, 0, args[2], args[1], args[3]);
    nabu_interp_mh_set_start(frame->result, args[0]);
}
static void native_mhs_whileLoop(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (init, pred, body) */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    if (!while_loop_check(frame, args[0], args[1], args[2])) return;
    loop_handle(frame, 1, args[0], args[1], args[2]);
}
static void native_mhs_doWhileLoop(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (init, body, pred) */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    if (!while_loop_check(frame, args[0], args[2], args[1])) return;
    loop_handle(frame, 2, args[0], args[2], args[1]);
}
static void native_mhs_iteratedLoop(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (iterator, init, body) */
    if (nargs < 3) { mh_result(frame, NULL); return; }
    if (!iterated_loop_check(frame, args[0], args[1], args[2])) return;
    loop_handle(frame, 3, args[1], args[0], args[2]);
}
/* loop(clauses...): the checks loopChecks0, 1a, 1b, 1cd and 2 of the JDK. Returns 0 after a throw. */
typedef struct { char *p; size_t len, cap; } lc_buf;
static void lc_add(lc_buf *b, const char *t) {
    size_t n = strlen(t);
    if (b->len + n + 1 > b->cap) { b->cap = (b->len + n + 1) * 2; b->p = (char *)realloc(b->p, b->cap); }
    memcpy(b->p + b->len, t, n + 1); b->len += n;
}
static void lc_obj(lc_buf *b, void *o) { if (o == NULL) lc_add(b, "null"); else { char *t = nabu_interp_object_to_string(o); lc_add(b, t); free(t); } }
static void lc_handles(lc_buf *b, void **hs, int n) {
    lc_add(b, "[");
    for (int i = 0; i < n; i++) { if (i) lc_add(b, ", "); lc_obj(b, hs[i]); }
    lc_add(b, "]");
}
static void lc_classes(lc_buf *b, void **cs, int n) { lc_handles(b, cs, n); }
static int loop_clause_checks(nabu_interp_frame_t *frame, void *clauses) {
    int nc = clauses != NULL ? ((int *)clauses)[0] : 0;
    void **cl = clauses != NULL ? (void **)((char *)clauses + 8) : NULL;
    if (nc == 0) { mh_throw_iae(frame, strdup("null or no clauses passed")); return 0; }
    for (int c = 0; c < nc; c++) if (cl[c] == NULL) { mh_throw_iae(frame, strdup("null clauses are not allowed")); return 0; }
    for (int c = 0; c < nc; c++) if (((int *)cl[c])[0] > 4) { mh_throw_iae(frame, strdup("All loop clauses must be represented as MethodHandle arrays with at most 4 elements.")); return 0; }
    /* the clauses with some handle, as init, step, pred and fini lists */
    void **L[4]; for (int k = 0; k < 4; k++) L[k] = (void **)calloc((size_t)nc, sizeof(void *));
    int n = 0;
    for (int c = 0; c < nc; c++) {
        void **h = (void **)((char *)cl[c] + 8); int len = ((int *)cl[c])[0], any = 0;
        for (int k = 0; k < len; k++) if (h[k] != NULL) any = 1;
        if (!any) continue;
        for (int k = 0; k < 4; k++) L[k][n] = k < len ? h[k] : NULL;
        n++;
    }
    int ok = 1, nprefix = 0;
    void **prefix = (void **)calloc((size_t)(n > 0 ? n : 1), sizeof(void *));
    void *voidc = nabu_class_object_for_name("void");
    for (int i = 0; i < n && ok; i++) {
        void *in = L[0][i], *st = L[1][i], *v = NULL;
        if (in != NULL && st != NULL) {
            void *a = mt_rtype(nabu_interp_mh_type(in)), *b = mt_rtype(nabu_interp_mh_type(st));
            if (a != b) {
                char what[64]; snprintf(what, sizeof what, "clause %d: init and step return types", i);
                mh_mismatch(frame, what, a, b); ok = 0; break;
            }
            v = a;
        } else if (in != NULL || st != NULL) v = mt_rtype(nabu_interp_mh_type(in != NULL ? in : st));
        if (v != NULL && v != voidc) prefix[nprefix++] = v;
    }
    void **suffix = NULL; int nsuffix = 0;
    if (ok) {
        /* the common suffix: the longest parameter list of step, pred and fini beyond the loop variables, or the longest of init */
        int best1 = -1, best1n = 0, best2 = -1, best2n = 0;
        for (int k = 1; k < 4; k++) for (int i = 0; i < n; i++) if (L[k][i] != NULL) {
            int pc = mt_ptype_count(nabu_interp_mh_type(L[k][i]));
            if (pc > nprefix && pc - nprefix > best1n) { best1 = k * 1000 + i; best1n = pc - nprefix; }
        }
        for (int i = 0; i < n; i++) if (L[0][i] != NULL) {
            int pc = mt_ptype_count(nabu_interp_mh_type(L[0][i]));
            if (pc > best2n) { best2 = i; best2n = pc; }
        }
        if (best1n >= best2n && best1 >= 0) mt_param_list(nabu_interp_mh_type(L[best1 / 1000][best1 % 1000]), nprefix, &suffix, &nsuffix);
        else if (best2 >= 0 && best2n > best1n) mt_param_list(nabu_interp_mh_type(L[0][best2]), 0, &suffix, &nsuffix);
        else { suffix = (void **)malloc(sizeof(void *)); nsuffix = 0; }
        for (int i = 0; i < n && ok; i++) if (L[0][i] != NULL && !mt_eff_identical(nabu_interp_mh_type(L[0][i]), 0, suffix, nsuffix)) {
            lc_buf b = {0}; lc_add(&b, "found non-effectively identical init parameter type lists: "); lc_handles(&b, L[0], n);
            lc_add(&b, " (common suffix: "); lc_classes(&b, suffix, nsuffix); lc_add(&b, ")");
            mh_throw_iae(frame, b.p); ok = 0;
        }
    }
    if (ok) {
        void *rt = voidc;
        for (int i = 0; i < n; i++) if (L[3][i] != NULL) { rt = mt_rtype(nabu_interp_mh_type(L[3][i])); break; }
        for (int i = 0; i < n && ok; i++) if (L[3][i] != NULL && mt_rtype(nabu_interp_mh_type(L[3][i])) != rt) {
            lc_buf b = {0}; lc_add(&b, "found non-identical finalizer return types: "); lc_handles(&b, L[3], n);
            lc_add(&b, " (return type: "); lc_obj(&b, rt); lc_add(&b, ")");
            mh_throw_iae(frame, b.p); ok = 0;
        }
        void *boolc = nabu_class_object_for_name("boolean");
        int npred = 0; for (int i = 0; i < n; i++) if (L[2][i] != NULL) npred++;
        for (int i = 0; i < n && ok && npred > 0; i++) if (L[2][i] != NULL && mt_rtype(nabu_interp_mh_type(L[2][i])) != boolc) {
            lc_buf b = {0}; lc_add(&b, "predicates must have boolean return type: "); lc_handles(&b, L[2], n);
            mh_throw_iae(frame, b.p); ok = 0;
        }
        if (ok && npred > 0) {
            int tot = nprefix + nsuffix;
            void **seq = (void **)malloc(sizeof(void *) * (size_t)(tot > 0 ? tot : 1));
            for (int i = 0; i < nprefix; i++) seq[i] = prefix[i];
            for (int i = 0; i < nsuffix; i++) seq[nprefix + i] = suffix[i];
            for (int k = 1; k < 4 && ok; k++) for (int i = 0; i < n && ok; i++) if (L[k][i] != NULL && !mt_eff_identical(nabu_interp_mh_type(L[k][i]), 0, seq, tot)) {
                lc_buf b = {0}; lc_add(&b, "found non-effectively identical parameter type lists:\nstep: "); lc_handles(&b, L[1], n);
                lc_add(&b, "\npred: "); lc_handles(&b, L[2], n); lc_add(&b, "\nfini: "); lc_handles(&b, L[3], n);
                lc_add(&b, " (common parameter sequence: "); lc_classes(&b, seq, tot); lc_add(&b, ")");
                mh_throw_iae(frame, b.p); ok = 0;
            }
            free(seq);
        }
    }
    for (int k = 0; k < 4; k++) free(L[k]);
    free(prefix); free(suffix);
    return ok;
}
static int mh_types_equal(void *a, void *b) {
    if (a == b) return 1;
    int n = mt_ptype_count(a);
    if (n != mt_ptype_count(b) || mt_rtype(a) != mt_rtype(b)) return 0;
    for (int i = 0; i < n; i++) if (mt_ptype(a, i) != mt_ptype(b, i)) return 0;
    return 1;
}
/* tryFinally(target, cleanup) */
static void native_mhs_tryFinally(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2 || args[0] == NULL || args[1] == NULL) { mh_throw_npe(frame); return; }
    void *tt = nabu_interp_mh_type(args[0]), *ct = nabu_interp_mh_type(args[1]);
    int isv = mt_is_void(tt);
    void *thr = nabu_class_object_for_name("java/lang/Throwable"), *rt = mt_rtype(tt);
    if (mt_rtype(ct) != rt) { mh_mismatch(frame, "target and return types", mt_rtype(ct), rt); return; }
    if (mt_ptype_count(ct) < 1 || !cls_assignable(thr, mt_ptype(ct, 0))) { mh_mismatch(frame, "cleanup first argument and Throwable", ct, thr); return; }
    if (!isv && (mt_ptype_count(ct) < 2 || mt_ptype(ct, 1) != rt)) { mh_mismatch(frame, "cleanup second argument and target return type", ct, rt); return; }
    int lead = isv ? 1 : 2;
    void **tp = NULL; int ntp = 0; mt_param_list(tt, 0, &tp, &ntp);
    int okp = mt_eff_identical(ct, lead, tp, ntp);
    free(tp);
    if (!okp) { mh_mismatch(frame, "cleanup parameters after (Throwable,result) and target parameter list prefix", ct, tt); return; }
    mh_result(frame, nabu_interp_mh_make(K_TRY_FINALLY, NULL, args[0], args[1], 0, mt_ptype_count(ct), isv, NULL, 0, tt, NULL, NULL));
}
/* tableSwitch(fallback, targets...): all of them have the type (int A...)R; the first argument selects and is passed on */
static void native_mhs_tableSwitch(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 2 || args[0] == NULL || args[1] == NULL) { mh_throw_npe(frame); return; }
    int n = *(int *)args[1];
    void **cs = (void **)((char *)args[1] + 8);
    lc_buf b = {0}; lc_handles(&b, cs, n);
    void *ft = nabu_interp_mh_type(args[0]), *ic = nabu_class_object_for_name("int");
    char *msg = NULL;
    if (n == 0) { msg = (char *)malloc(b.len + 32); snprintf(msg, b.len + 32, "Not enough cases: %s", b.p); }
    else if (mt_ptype_count(ft) < 1 || mt_ptype(ft, 0) != ic) { msg = (char *)malloc(b.len + 64); snprintf(msg, b.len + 64, "Case actions must have int as leading parameter: %s", b.p); }
    else for (int i = 0; i < n; i++) {
        if (cs[i] == NULL) { free(b.p); mh_throw_npe(frame); return; }
        if (nabu_interp_mh_type(cs[i]) != ft && !mh_types_equal(nabu_interp_mh_type(cs[i]), ft)) { msg = (char *)malloc(b.len + 64); snprintf(msg, b.len + 64, "Case actions must have the same type: %s", b.p); break; }
    }
    free(b.p);
    if (msg != NULL) { mh_throw_iae(frame, msg); return; }
    mh_result(frame, nabu_interp_mh_make(K_TABLE_SWITCH, NULL, args[0], NULL, 0, 0, 0, cs, n, ft, NULL, NULL));
}
/* loop(MethodHandle[]... clauses): each clause is {init, step, pred, fini}, some of them null. */
static void native_mhs_loop(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    if (!loop_clause_checks(frame, args[0])) return;
    int nc = ((int *)args[0])[0];
    void **cl = (void **)((char *)args[0] + 8);
    void **vals = (void **)calloc((size_t)(nc > 0 ? nc : 1) * 5, sizeof(void *));
    int nv = 0, preds = 0; void *retty = NULL;
    for (int c = 0; c < nc; c++) {
        void **h = cl[c] != NULL ? (void **)((char *)cl[c] + 8) : NULL;
        int len = cl[c] != NULL ? ((int *)cl[c])[0] : 0;
        for (int k = 0; k < 4; k++) vals[c * 5 + k] = (h != NULL && k < len) ? h[k] : NULL;
        void *init = vals[c * 5], *step = vals[c * 5 + 1], *fini = vals[c * 5 + 3];
        void *vty = init != NULL ? nabu_interp_mh_type(init) : step != NULL ? nabu_interp_mh_type(step) : NULL;
        int is_var = vty != NULL && !mt_is_void(vty);
        vals[c * 5 + 4] = (void *)(intptr_t)(is_var ? nv++ : -1);
        if (vals[c * 5 + 2] != NULL) preds++;
        if (fini != NULL && retty == NULL) retty = nabu_interp_mh_type(fini);
    }
    if (preds == 0) {
        char m[600] = "no predicate found: [";
        for (int c = 0; c < nc && strlen(m) < sizeof m - 16; c++) strcat(m, c ? ", null" : "null");
        strcat(m, "]");
        free(vals);
        nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", strdup(m));
        frame->has_result = 0; return;
    }
    /* the parameters of the loop: those of the longest init, or of the longest step, pred or fini after the loop variables */
    void *ty = NULL; int ext = 0;
    for (int c = 0; c < nc; c++) for (int k = 0; k < 4; k++) {
        void *x = vals[c * 5 + k]; if (x == NULL) continue;
        void *t = nabu_interp_mh_type(x); int skip = k == 0 ? 0 : nv, pc = mt_params(t) - skip;
        if (pc > ext) { ext = pc; ty = skip > 0 ? mt_drop(t, 0, skip) : t; }
    }
    if (ty == NULL) ty = mt_make(nabu_class_object_for_name("void"), NULL, 0);
    if (retty != NULL) { void *rt = nabu_interp_mt_derive(retty, "returnType", "()Ljava/lang/Class;", NULL, 0); ty = nabu_interp_mt_derive(ty, "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", &rt, 1); }
    else ty = nabu_interp_mt_derive(ty, "changeReturnType", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", (void *[]){ nabu_class_object_for_name("void") }, 1);
    mh_result(frame, nabu_interp_mh_make(K_LOOP, NULL, NULL, NULL, nv, 4, 0, vals, nc * 5, ty, NULL, NULL));
    free(vals);
}
/* The instances asInterfaceInstance made, for isWrapperInstance and its two companions. */
typedef struct mhp_wrapper { void *instance, *type, *target; struct mhp_wrapper *next; } mhp_wrapper;
static mhp_wrapper *mhp_wrappers;
static mhp_wrapper *mhp_find(void *instance) {
    for (mhp_wrapper *w = mhp_wrappers; w != NULL; w = w->next) if (w->instance == instance) return w;
    return NULL;
}
static void native_mhp_asInterfaceInstance(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (Class intf, MethodHandle target) */
    void *instance = nargs > 1 ? nabu_interp_mh_closure(args[1]) : NULL;
    if (instance != NULL && mhp_find(instance) == NULL) {
        mhp_wrapper *w = (mhp_wrapper *)malloc(sizeof *w);
        w->instance = instance; w->type = args[0]; w->target = args[1]; w->next = mhp_wrappers; mhp_wrappers = w;
    }
    mh_result(frame, instance);
}
static void native_mhp_isWrapperInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    NATIVE_RET_INT(frame, nargs > 0 && args[0] != NULL && mhp_find(args[0]) != NULL);
}
static void mhp_get(nabu_interp_frame_t *frame, void **args, int nargs, int want_target) {
    mhp_wrapper *w = nargs > 0 && args[0] != NULL ? mhp_find(args[0]) : NULL;
    if (w == NULL) { nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", "not a wrapper instance"); frame->has_result = 0; return; }
    mh_result(frame, want_target ? w->target : w->type);
}
static void native_mhp_wrapperInstanceTarget(nabu_interp_frame_t *frame, void **args, int nargs) { mhp_get(frame, args, nargs, 1); }
static void native_mhp_wrapperInstanceType(nabu_interp_frame_t *frame, void **args, int nargs) { mhp_get(frame, args, nargs, 0); }
static void native_mhs_throwException(nabu_interp_frame_t *frame, void **args, int nargs) {   /* Class returnType, Class exceptionType */
    if (nargs < 2) { mh_result(frame, NULL); return; }
    void *p[1] = { args[1] };
    mh_result(frame, nabu_interp_mh_make(K_THROW, NULL, NULL, NULL, 0, 0, 0, NULL, 0, mt_make(args[0], p, 1), NULL, NULL));
}
static void native_mhs_zero(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    mh_result(frame, nabu_interp_mh_derive(K_CONSTANT, NULL, NULL, 0, NULL, 0, mt_make(args[0], NULL, 0)));
}
static void native_mhs_empty(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 1) { mh_result(frame, NULL); return; }
    mh_result(frame, nabu_interp_mh_derive(K_CONSTANT, NULL, NULL, 0, NULL, 0, args[0]));
}

/* VarHandles: MethodHandles.lookup() gives a bare Lookup; the find methods make handles that the interpreter runs itself. */
static void *new_lookup(const char *cls) {
    void *lk = nabu_interp_new_object("java/lang/invoke/MethodHandles$Lookup");
    int fi = nabu_interp_field_index("java/lang/invoke/MethodHandles$Lookup", "lookupClass");
    if (lk != NULL && fi >= 0 && cls != NULL) ((void **)((char *)lk + sizeof(nabu_object)))[fi] = nabu_class_object_for_name(cls);
    int fm = nabu_interp_field_index("java/lang/invoke/MethodHandles$Lookup", "allowedModes");
    if (lk != NULL && fm >= 0) ((void **)((char *)lk + sizeof(nabu_object)))[fm] = (void *)(intptr_t)(0x1 | 0x2 | 0x4 | 0x8 | 0x10 | 0x40);   /* a Lookup of the program has full privilege */
    return lk;
}
static const char *lookup_class_name(void *lk) {
    int fi = nabu_interp_field_index("java/lang/invoke/MethodHandles$Lookup", "lookupClass");
    return lk != NULL && fi >= 0 ? class_handle_name(((void **)((char *)lk + sizeof(nabu_object)))[fi]) : NULL;
}
static void native_mh_lookup(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = new_lookup(interp_lookup_caller); frame->has_result = 1; }
/* MhUtil.findVarHandle(Lookup, String name, Class type) and findVarHandle(Lookup, Class refc, String name, Class type) (and static) */
static void native_mhutil_findVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 2 ? nabu_interp_varhandle_new(0, lookup_class_name(args[0]), (const char *)args[1]) : NULL; frame->has_result = 1;
}
static void native_mhutil_findVarHandle4(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 3 ? nabu_interp_varhandle_new(0, class_handle_name(args[1]), (const char *)args[2]) : NULL; frame->has_result = 1;
}
static void native_mhutil_findStaticVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 3 ? nabu_interp_varhandle_new(1, class_handle_name(args[1]), (const char *)args[2]) : NULL; frame->has_result = 1;
}

/* ---- Class loaders of the program ----
 * A class belongs to the loader that defined it. A ClassLoader object of the program (not the loader of the classpath, which is one object for
 * all classes of the classpath and of the JDK) gets an id the first time that it defines a class or is asked for one. A class that it defines
 * gets the internal name "<name>\x01<id>" (the registry of classes, statics, methods and fields go by that name, so two loaders have two
 * classes of one name, each with its own statics). The class names in the constant pool of such a class are looked at through the loader:
 * loader.loadClass(name) gives the class (and so the internal name) that this class means. Class.getName shows the name without the suffix.
 * A hidden class (Lookup.defineHiddenClass) is the same with a loader of its own that delegates to the loader of the lookup class. */
typedef struct { char *raw; char *res; } nmap_t;
typedef struct { nmap_t *a; int n, cap; } nlist_t;
typedef struct { void *obj; int hidden; nlist_t own, cache; } ploader_t;
static ploader_t *ploaders = NULL;
static int ploader_n = 0, ploader_cap = 0;

static int ploader_new(void *obj, int hidden) {
    if (ploader_n == ploader_cap) {
        int nc = ploader_cap ? ploader_cap * 2 : 16;
        ploader_t *np = (ploader_t *)calloc((size_t)nc, sizeof(ploader_t));
        if (ploaders != NULL) memcpy(np, ploaders, (size_t)ploader_n * sizeof(ploader_t));
        ploaders = np; ploader_cap = nc;
    }
    ploaders[ploader_n].obj = obj; ploaders[ploader_n].hidden = hidden;
    return ++ploader_n;
}
static const char *nlist_get(nlist_t *l, const char *raw) {
    for (int i = 0; i < l->n; i++) if (strcmp(l->a[i].raw, raw) == 0) return l->a[i].res;
    return NULL;
}
static void nlist_put(nlist_t *l, const char *raw, const char *res) {
    if (l->n == l->cap) {
        int nc = l->cap ? l->cap * 2 : 8;
        nmap_t *na = (nmap_t *)calloc((size_t)nc, sizeof(nmap_t));
        if (l->a != NULL) memcpy(na, l->a, (size_t)l->n * sizeof(nmap_t));
        l->a = na; l->cap = nc;
    }
    l->a[l->n].raw = strdup(raw); l->a[l->n].res = strdup(res); l->n++;
}
static void *pl_field(void *obj, const char *cls, const char *f) {
    int fi = nabu_interp_field_index(cls, f);
    return obj != NULL && fi >= 0 ? ((void **)((char *)obj + sizeof(nabu_object)))[fi] : NULL;
}
/* the id of a loader of the program (0: the loader of the classpath) */
static int loader_id(void *obj) {
    if (obj == NULL || obj == system_loader_handle()) return 0;
    for (int i = 0; i < ploader_n; i++) if (ploaders[i].obj == obj && !ploaders[i].hidden) return i + 1;
    const char *tn = nabu_compiled_type_name(obj);
    if (tn == NULL || !interp_instanceof(obj, "java/lang/ClassLoader")) return 0;
    return ploader_new(obj, 0);
}
static int mangled_id(const char *internal) {
    const char *m = internal != NULL ? strchr(internal, '\x01') : NULL;
    int id = m != NULL ? atoi(m + 1) : 0;
    return id > 0 && id <= ploader_n ? id : 0;
}
static void loader_define_register(int k, const char *raw) {
    char res[600];
    snprintf(res, sizeof res, "%s\x01%d", raw, k);
    nlist_put(&ploaders[k - 1].own, raw, res);
}
static const char *loader_resolve(int k, const char *raw) {
    ploader_t *L = &ploaders[k - 1];
    const char *r = nlist_get(&L->own, raw);
    if (r != NULL) return r;
    r = nlist_get(&L->cache, raw);
    if (r != NULL) return r;
    char out[700];
    snprintf(out, sizeof out, "%s", raw);
    if (raw[0] == '[') {   /* an array: the class of its elements */
        const char *e = raw; while (*e == '[') e++;
        if (*e == 'L') {
            char el[600]; snprintf(el, sizeof el, "%s", e + 1); size_t l = strlen(el); if (l > 0 && el[l - 1] == ';') el[l - 1] = 0;
            const char *re = loader_resolve(k, el);
            snprintf(out, sizeof out, "%.*sL%s;", (int)(e - raw), raw, re);
        }
    } else if (L->obj != NULL) {
        char dotted[600]; snprintf(dotted, sizeof dotted, "%s", raw);
        for (char *q = dotted; *q; q++) if (*q == '/') *q = '.';
        void *a[1] = { strdup(dotted) };
        void *cls = nabu_interp_call_functional(L->obj, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", a, 1);
        char ec[200], em[200];
        nabu_interp_take_exception(ec, sizeof ec, em, sizeof em);   /* not found: the class of the classpath of that name, if there is one */
        const char *cn = cls != NULL ? class_handle_name(cls) : NULL;
        if (cn != NULL) snprintf(out, sizeof out, "%s", cn);
    }
    nlist_put(&L->cache, raw, out);
    return nlist_get(&L->cache, raw);
}
static char *display_class_name(const char *internal) {   /* the name as Class.getName shows it: dots, without the suffix of a class of a loader of the program */
    char *r = strdup(internal);
    char *m = strchr(r, '\x01');
    for (char *q = r; *q && q != m; q++) if (*q == '/') *q = '.';
    if (m != NULL) {
        int id = mangled_id(internal);
        *m = 0;
        if (id > 0 && ploaders[id - 1].hidden) {
            char *h = (char *)malloc(strlen(r) + 32);
            sprintf(h, "%s/0x%016llx", r, (unsigned long long)id * 0x1000ull + 0x800000000ull);
            free(r); r = h;
        }
    }
    return r;
}
static void *loader_object_of_class(const char *internal) {
    int id = mangled_id(internal);
    return id > 0 ? ploaders[id - 1].obj : NULL;
}
static void *loader_find_loaded(void *loader, const char *name) {
    int k = loader_id(loader);
    if (k == 0 || name == NULL) return NULL;
    char internal[600]; snprintf(internal, sizeof internal, "%s", name);
    for (char *q = internal; *q; q++) if (*q == '.') *q = '/';
    const char *r = nlist_get(&ploaders[k - 1].own, internal);
    return r != NULL ? make_class_object(r) : NULL;
}
static int is_jdk_name(const char *n) {
    return strncmp(n, "java/", 5) == 0 || strncmp(n, "javax/", 6) == 0 || strncmp(n, "jdk/", 4) == 0 || strncmp(n, "sun/", 4) == 0;
}
/* ClassLoader.loadClass(name, resolve) of a loader of the program: the classes it defined, then the parent, then findClass */
static void loader_load_class(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = NULL;
    int k = loader_id(args[0]);
    const char *name = (const char *)args[1];
    if (name == NULL) { nabu_interp_throw_msg("java/lang/NullPointerException", "java/lang/RuntimeException", NULL); return; }
    char internal[600]; snprintf(internal, sizeof internal, "%s", name);
    for (char *q = internal; *q; q++) if (*q == '.') *q = '/';
    const char *own = nlist_get(&ploaders[k - 1].own, internal);
    if (own != NULL) { frame->result = make_class_object(own); return; }
    void *parent = pl_field(args[0], "java/lang/ClassLoader", "parent");
    if (parent == NULL) {   /* the bootstrap loader: the classes of the JDK */
        if (is_jdk_name(internal) && nabu_classfile_load_class(internal) == 0) { frame->result = make_class_object(internal); return; }
    } else if (parent == system_loader_handle()) {
        if (internal[0] != '[' && nabu_classfile_load_class(internal) == 0 && nabu_interp_find_method(internal, NULL, NULL) != NULL) { frame->result = make_class_object(internal); return; }
        if (is_jdk_name(internal)) { frame->result = make_class_object(internal); return; }
    } else {
        void *a[2] = { (void *)name, (void *)(intptr_t)0 };
        void *r = nabu_interp_call_functional(parent, "loadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", a, 2);
        char ec[200], em[200];
        int failed = nabu_interp_take_exception(ec, sizeof ec, em, sizeof em);
        if (r != NULL && !failed) { frame->result = r; return; }
    }
    void *a[1] = { (void *)name };
    frame->result = nabu_interp_call_functional(args[0], "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", a, 1);
}
static void native_classloader_loadClass2(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs > 1 && args != NULL && args[0] != NULL && loader_id(args[0]) > 0) { loader_load_class(frame, args, nargs); return; }
    native_classloader_loadClass(frame, args, nargs);
}
/* ClassLoader.defineClass of a loader of the program */
static void loader_define_class_native(nabu_interp_frame_t *frame, void **args, int nargs) {
    int k = loader_id(args[0]);
    const char *given = nargs > 1 ? (const char *)args[1] : NULL;
    void *arr = nargs > 2 ? args[2] : NULL;
    int off = nargs > 3 ? (int)(intptr_t)args[3] : 0, len = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    if (arr == NULL || len <= 0 || off < 0 || off + len > *(int *)arr) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", given); return; }
    char raw[300];
    if (!classfile_this_name((unsigned char *)arr + 8 + off, len, raw, sizeof raw)) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", given); return; }
    if (nlist_get(&ploaders[k - 1].own, raw) != NULL) {
        char msg[400]; snprintf(msg, sizeof msg, "loader attempted duplicate class definition for name: \"%s\"", raw);
        nabu_interp_throw_msg("java/lang/LinkageError", "java/lang/Error", msg); return;
    }
    unsigned char *copy = (unsigned char *)malloc((size_t)len);
    memcpy(copy, (char *)arr + 8 + off, (size_t)len);
    pending_define_k = k;
    int rc = nabu_classfile_load_bytes(copy, len, "defineClass");
    pending_define_k = 0;
    if (rc != 0) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", given); return; }
    frame->result = make_class_object(nlist_get(&ploaders[k - 1].own, raw));
}
/* Class.forName(name, initialize, loader) with a loader of the program: the loader gives the class */
static int loader_for_name(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    if (loader_id(args[2]) == 0) return 0;
    void *a[1] = { args[0] };
    void *cls = nabu_interp_call_functional(args[2], "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", a, 1);
    if (cls != NULL && args[1] != NULL) { const char *cn = class_handle_name(cls); if (cn != NULL) nabu_interp_ensure_clinit(cn); }
    frame->result = cls; frame->has_result = 1;
    return 1;
}
static void native_cl_getParent(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = args[0] == system_loader_handle() ? NULL : pl_field(args[0], "java/lang/ClassLoader", "parent");
    frame->has_result = 1;
}
static void native_cl_getName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    frame->result = args[0] == system_loader_handle() ? (void *)"app" : pl_field(args[0], "java/lang/ClassLoader", "name");
    frame->has_result = 1;
}
static void native_thread_getContextClassLoader(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *v = nargs > 0 ? pl_field(args[0], "java/lang/Thread", "contextClassLoader") : NULL;
    frame->result = v != NULL && loader_id(v) > 0 ? v : system_loader_handle();
    frame->has_result = 1;
}
static void native_class_isHidden(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int id = mangled_id(class_handle_name(args[0]));
    frame->result = (void *)(intptr_t)(id > 0 && ploaders[id - 1].hidden);
    frame->has_result = 1;
}
/* Lookup.defineHiddenClass(bytes, initialize, options...): a class of its own, in the loader of the lookup class, that no name finds */
static void native_lookup_defineHiddenClass(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 1; frame->result = NULL;
    void *arr = nargs > 1 ? args[1] : NULL;
    char raw[300];
    if (arr == NULL || *(int *)arr <= 0 || !classfile_this_name((unsigned char *)arr + 8, *(int *)arr, raw, sizeof raw)) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", NULL); return; }
    const char *lc = lookup_class_name(args[0]);
    int k = ploader_new(lc != NULL ? loader_object_of_class(lc) : NULL, 1);
    int len = *(int *)arr;
    unsigned char *copy = (unsigned char *)malloc((size_t)len); memcpy(copy, (char *)arr + 8, (size_t)len);
    pending_define_k = k;
    int rc = nabu_classfile_load_bytes(copy, len, "defineHiddenClass");
    pending_define_k = 0;
    if (rc != 0) { nabu_interp_throw_msg("java/lang/ClassFormatError", "java/lang/LinkageError", raw); return; }
    const char *res = nlist_get(&ploaders[k - 1].own, raw);
    if (nargs > 2 && ((intptr_t)args[2] & 0xff) != 0) nabu_interp_ensure_clinit(res);
    frame->result = new_lookup(res);
}

static void native_mh_privateLookupIn(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = new_lookup(nargs > 0 ? class_handle_name(args[0]) : NULL); frame->has_result = 1; }
static void native_lookup_findVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (this, Class recv, String name, Class type) */
    frame->result = nargs > 3 ? nabu_interp_varhandle_new(0, class_handle_name(args[1]), (const char *)args[2]) : NULL; frame->has_result = 1;
}
static void native_lookup_findStaticVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 3 ? nabu_interp_varhandle_new(1, class_handle_name(args[1]), (const char *)args[2]) : NULL; frame->has_result = 1;
}
static void native_mh_byteArrayViewVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (Class viewArrayClass, ByteOrder) */
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    char *ord = nargs > 1 ? nabu_interp_object_to_string(args[1]) : NULL;
    frame->result = nabu_interp_varhandle_new(3, cn != NULL ? cn : "[I", ord != NULL && strstr(ord, "BIG") != NULL ? "big" : "little"); frame->has_result = 1;
    free(ord);
}
static void native_mh_arrayElementVarHandle(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = nabu_interp_varhandle_new(2, "", ""); frame->has_result = 1; }
/* The shared Cleaner: nothing is ever collected out from under an object, so a registered action never runs. */
static void native_availableProcessors(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef _WIN32
    SYSTEM_INFO si; GetSystemInfo(&si); int n = (int)si.dwNumberOfProcessors;
#else
    int n = (int)sysconf(_SC_NPROCESSORS_ONLN);
#endif
    frame->result = (void *)(intptr_t)(n > 0 ? n : 1); frame->has_result = 1;
}
/* The sizes the compiled runtime answers too (jcl_lite.c). */
static void native_runtime_freeMemory(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)(64 * 1024 * 1024); frame->has_result = 1; }
static void native_runtime_totalMemory(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)(256 * 1024 * 1024); frame->has_result = 1; }
/* MemoryMXBean: the same fixed figures as Runtime.totalMemory and freeMemory (the interpreter does not measure its heap) */
static void native_memoryImpl_getMemoryUsage0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1;
    if (nabu_classfile_load_class("java/lang/management/MemoryUsage") != 0) return;
    void *usage = nabu_interp_new_object("java/lang/management/MemoryUsage");
    void *a[5] = { usage, (void *)0, (void *)(intptr_t)(192 * 1024 * 1024), (void *)(intptr_t)(256 * 1024 * 1024), (void *)(intptr_t)(256 * 1024 * 1024) };
    nabu_interp_invoke_by_name("java/lang/management/MemoryUsage", "<init>", "(JJJJ)V", a, 5);
    frame->result = usage;
}
static void native_live_thread_count(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)nabu_interp_live_threads(); frame->has_result = 1; }
static void native_cleaner(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = nabu_interp_new_object("java/lang/ref/Cleaner"); frame->has_result = 1; }
/* Cleaner.register keeps the action for an explicit clean() (Timer.cancel wakes its thread that way); nothing runs on collection. */
typedef struct cleanable { void *obj, *action; struct cleanable *next; } cleanable_t;
static cleanable_t *cleanables;
static void native_cleaner_register(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *obj = nabu_interp_new_object("java/lang/ref/Cleaner$Cleanable");
    if (obj != NULL && nargs > 2) {
        cleanable_t *c = (cleanable_t *)malloc(sizeof *c);
        c->obj = obj; c->action = args[2]; c->next = cleanables; cleanables = c;
    }
    frame->result = obj; frame->has_result = 1;
}
static void native_cleanable_clean(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    for (cleanable_t **p = &cleanables; nargs > 0 && *p != NULL; p = &(*p)->next) {
        if ((*p)->obj != args[0]) continue;
        cleanable_t *c = *p; void *action = c->action;
        *p = c->next; free(c);   /* an action runs once */
        nabu_interp_run_runnable(action);
        return;
    }
}
/* SharedSecrets.getJavaLangAccess(): the JDK sets it in System.initPhase1, which does not run here; do what that does, once. */
static void native_getJavaLangAccess(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    nabu_classfile_load_class("jdk/internal/access/SharedSecrets");   /* a <clinit> that asks for it first: the static is not there yet */
    nabu_classfile_load_class("java/lang/System");
    void **slot = (void **)nabu_interp_static_address("jdk/internal/access/SharedSecrets", "javaLangAccess");
    if (slot != NULL && *slot == NULL) {
        nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy("java/lang/System", "setJavaLangAccess", "()V", 0);
        if (m != NULL) nabu_interp_invoke(m, NULL, 0);
    }
    frame->result = slot != NULL ? *slot : NULL; frame->has_result = 1;
}
/* ---- System properties ----
 * System.initPhase1 does not run here, so the JDK's own table does not exist. The properties are a java.util.Properties made on
 * first use with what a program expects to find; System.getProperty, setProperty, clearProperty and getProperties use it. */
static void *sysprops = NULL;

static void *props_call(const char *name, const char *desc, void *a0, void *a1) {
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy("java/util/Properties", name, desc, 0);
    if (m == NULL || sysprops == NULL) return NULL;
    void *args[3] = { sysprops, a0, a1 };
    return nabu_interp_invoke(m, args, 1 + (a0 != NULL) + (a1 != NULL));
}

/* The JDK whose files (lib/tzdb.dat, conf) the program reads as java.home: NABU_JAVA_HOME, else JAVA_HOME, else the JDK of the
 * java on the PATH. NULL when there is none. */
static const char *nabu_java_home(void) {
    static char found[1024]; static int searched;
    if (getenv("NABU_JAVA_HOME") != NULL) return getenv("NABU_JAVA_HOME");
    if (searched) return found[0] ? found : NULL;
    searched = 1;
    char probe[1100];
    const char *jh = getenv("JAVA_HOME");
    if (jh != NULL) { snprintf(probe, sizeof probe, "%s/lib/tzdb.dat", jh); if (access(probe, F_OK) == 0) { snprintf(found, sizeof found, "%s", jh); return found; } }
    const char *path = getenv("PATH");
#ifdef _WIN32
    const char sep = ';', *exe = "java.exe";
#else
    const char sep = ':', *exe = "java";
#endif
    while (path != NULL && *path) {
        const char *end = strchr(path, sep); size_t len = end != NULL ? (size_t)(end - path) : strlen(path);
        snprintf(probe, sizeof probe, "%.*s/%s", (int)len, path, exe);
        path = end != NULL ? end + 1 : NULL;
        if (len == 0 || access(probe, F_OK) != 0) continue;
        char real[1100];
#ifdef _WIN32
        snprintf(real, sizeof real, "%s", probe);
#else
        char *r = realpath(probe, NULL); snprintf(real, sizeof real, "%s", r != NULL ? r : probe); free(r);   /* /usr/bin/java is a link */
#endif
        for (int up = 0; up < 2; up++) {   /* off with "java" and "bin" */
            char *q = real + strlen(real); while (q > real && q[-1] != '/' && q[-1] != '\\') q--;
            if (q > real) q[-1] = 0; else real[0] = 0;
        }
        snprintf(probe, sizeof probe, "%s/lib/tzdb.dat", real);
        if (real[0] && access(probe, F_OK) == 0) { snprintf(found, sizeof found, "%s", real); return found; }
        break;   /* the first java on the PATH decides */
    }
    return NULL;
}

static void *system_properties(void) {
    if (sysprops != NULL) return sysprops;
    nabu_classfile_load_class("java/util/Properties");
    void *p = nabu_interp_new_object("java/util/Properties");
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/util/Properties", "<init>", "()V", 0);
    if (p == NULL || init == NULL) return NULL;
    void *ia[1] = { p };
    nabu_interp_invoke(init, ia, 1);
    sysprops = p;
    char cwd[1024]; cwd[0] = 0;
    if (getcwd(cwd, sizeof cwd) == NULL) snprintf(cwd, sizeof cwd, "%s", ".");
    const char *home = getenv("HOME");
    if (home == NULL) home = getenv("USERPROFILE");
    const char *user = getenv("USER");
    if (user == NULL) user = getenv("USERNAME");
#ifdef _WIN32
    const char *osn = "Windows 11", *fsep = "\\", *psep = ";", *lsep = "\r\n", *tmp = "C:\\Windows\\Temp";
#elif defined(__APPLE__)
    const char *osn = "Mac OS X", *fsep = "/", *psep = ":", *lsep = "\n", *tmp = "/tmp";
#else
    const char *osn = "Linux", *fsep = "/", *psep = ":", *lsep = "\n", *tmp = "/tmp";
#endif
    nabu_locale_t display, format;
    nabu_system_locale(&display, &format);
    const char *kv[][2] = {
        {"line.separator", lsep}, {"file.separator", fsep}, {"path.separator", psep},
        {"java.version", "25"}, {"java.specification.version", "25"}, {"java.vendor", "Nabu"}, {"java.vm.name", "Nabu interpreter"},
        {"java.home", nabu_java_home() != NULL ? nabu_java_home() : home != NULL ? home : cwd}, {"java.io.tmpdir", tmp}, {"java.library.path", ""}, {"sun.boot.library.path", ""},
        {"os.name", osn}, {"os.version", "1.0"}, {"java.class.path", getenv("NABU_CLASSPATH") != NULL ? getenv("NABU_CLASSPATH") : ""}, {"java.class.version", "69.0"}, {"java.vm.version", "25"}, {"java.vm.vendor", "Nabu"}, {"java.runtime.version", "25"},
#if defined(__aarch64__) || defined(_M_ARM64)
        {"os.arch", "aarch64"},
#else
        {"os.arch", "amd64"},
#endif
        {"user.dir", cwd}, {"user.home", home != NULL ? home : cwd}, {"user.name", user != NULL ? user : "user"},
        {"user.language", display.language}, {"user.country", display.country}, {"user.script", display.script}, {"user.variant", ""},
        {"user.language.display", display.language}, {"user.country.display", display.country},
        {"user.language.format", format.language}, {"user.country.format", format.country},
        {"file.encoding", "UTF-8"}, {"native.encoding", "UTF-8"}, {"sun.jnu.encoding", "UTF-8"}, {"stdout.encoding", "UTF-8"}, {"stderr.encoding", "UTF-8"}, {"stdin.encoding", "UTF-8"},
    };
    for (size_t i = 0; i < sizeof kv / sizeof kv[0]; i++) props_call("setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", strdup(kv[i][0]), strdup(kv[i][1]));
    /* NABU_SYSPROPS="key=value|key2=value2": what -Dkey=value gives a JVM (a program that runs in the interpreter has no command line for it) */
    const char *extra = getenv("NABU_SYSPROPS");
    if (extra != NULL && *extra) {
        char *copy = strdup(extra), *save = NULL;
        for (char *item = strtok_r(copy, "|", &save); item != NULL; item = strtok_r(NULL, "|", &save)) {
            char *eq = strchr(item, '=');
            if (eq == NULL) continue;
            *eq = 0;
            props_call("setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", strdup(item), strdup(eq + 1));
            /* -Duser.language sets the language of numbers and dates too */
            if (strcmp(item, "user.language") == 0 || strcmp(item, "user.country") == 0) {
                char also[32];
                snprintf(also, sizeof also, "%s.format", item);
                props_call("setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", strdup(also), strdup(eq + 1));
                snprintf(also, sizeof also, "%s.display", item);
                props_call("setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", strdup(also), strdup(eq + 1));
            }
        }
        free(copy);
    }
    return sysprops;
}

static void native_system_getProperties(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = system_properties(); frame->has_result = 1; }
static void native_system_getProperty(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *k = nargs > 0 ? (const char *)args[0] : NULL;
    system_properties();
    void *r = k != NULL ? props_call("getProperty", "(Ljava/lang/String;)Ljava/lang/String;", args[0], NULL) : NULL;
    if (r == NULL && nargs > 1) r = args[1];
    frame->result = r; frame->has_result = 1;
}
/* jdk.internal.util.StaticProperty: its fields are read from the system properties when its <clinit> runs, which is off for jdk/ classes. */
#define STATIC_PROP(fn, key) static void fn(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; \
    system_properties(); frame->result = props_call("getProperty", "(Ljava/lang/String;)Ljava/lang/String;", (void *)strdup(key), NULL); frame->has_result = 1; }
STATIC_PROP(native_sp_userLanguage, "user.language") STATIC_PROP(native_sp_userScript, "user.script") STATIC_PROP(native_sp_userCountry, "user.country")
STATIC_PROP(native_sp_userVariant, "user.variant") STATIC_PROP(native_sp_javaHome, "java.home") STATIC_PROP(native_sp_userHome, "user.home")
STATIC_PROP(native_sp_userDir, "user.dir") STATIC_PROP(native_sp_userName, "user.name") STATIC_PROP(native_sp_nativeEncoding, "native.encoding")
STATIC_PROP(native_sp_fileEncoding, "file.encoding") STATIC_PROP(native_sp_jnuEncoding, "sun.jnu.encoding") STATIC_PROP(native_sp_tmpdir, "java.io.tmpdir")
STATIC_PROP(native_sp_osName, "os.name") STATIC_PROP(native_sp_osArch, "os.arch") STATIC_PROP(native_sp_osVersion, "os.version")
STATIC_PROP(native_sp_javaLibraryPath, "java.library.path") STATIC_PROP(native_sp_bootLibraryPath, "sun.boot.library.path")
STATIC_PROP(native_sp_userLanguageDisplay, "user.language.display") STATIC_PROP(native_sp_userCountryDisplay, "user.country.display")
STATIC_PROP(native_sp_userLanguageFormat, "user.language.format") STATIC_PROP(native_sp_userCountryFormat, "user.country.format")

/* NativeLibraries.findBuiltinLib: the JDK's own libraries count as built in (their natives are in this runtime, or are
 * not there at all), so System.loadLibrary of one does not look for a file */
static void native_system_setOut0(nabu_interp_frame_t *frame, void **args, int nargs) { nabu_interp_set_system_stream(0, nargs > 0 ? args[0] : NULL); frame->has_result = 0; }
static void native_system_setIn0(nabu_interp_frame_t *frame, void **args, int nargs) { nabu_interp_set_system_in(nargs > 0 ? args[0] : NULL); frame->has_result = 0; }
static void native_system_setErr0(nabu_interp_frame_t *frame, void **args, int nargs) { nabu_interp_set_system_stream(1, nargs > 0 ? args[0] : NULL); frame->has_result = 0; }

/* System.out and System.err have no object: close() and checkError() of them (a StreamHandler closes its stream at the end) */
static void native_std_close(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; fflush(stdout); frame->has_result = 0; }
static void native_std_checkError(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }
/* FileSystemPreferences: the lock of the preference files, granted without locking ([file, errno]) */
static void native_prefs_lockFile0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    int *a = (int *)calloc(1, 8 + 2 * sizeof(int));
    a[0] = 2; a[1] = 4; a[2] = 1; a[3] = 0;
    frame->result = a; frame->has_result = 1;
}
static void native_prefs_unlockFile0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }

static void native_find_builtin_lib(nabu_interp_frame_t *frame, void **args, int nargs) {
    static const char *const names[] = {"extnet", "management", "management_ext", "net", "nio", "prefs", "verify", "zip", NULL};
    const char *file = nargs > 0 ? (const char *)args[0] : NULL;
    frame->result = NULL;
    frame->has_result = 1;
    if (file == NULL) return;
    if (strncmp(file, "lib", 3) == 0) file += 3;
    size_t len = strcspn(file, ".");
    for (int i = 0; names[i] != NULL; i++) {
        if (strlen(names[i]) == len && strncmp(names[i], file, len) == 0) { frame->result = args[0]; return; }
    }
}

static void native_system_mapLibraryName(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *nm = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    char *r = (char *)malloc(strlen(nm) + 16);
#ifdef _WIN32
    sprintf(r, "%s.dll", nm);
#elif defined(__APPLE__)
    sprintf(r, "lib%s.dylib", nm);
#else
    sprintf(r, "lib%s.so", nm);
#endif
    frame->result = r; frame->has_result = 1;
}
/* Security.SecPropLoader.loadMaster: the java.security file of java.home (conf/security) when there is one, else the default providers. The JDK
 * reads it through sun.nio.fs, which needs native file system calls. */
static void sec_set(void *props, const char *k, const char *v) {
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy("java/util/Properties", "setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", 0);
    if (m == NULL) return;
    void *a[3] = { props, strdup(k), strdup(v) };
    nabu_interp_invoke(m, a, 3);
}
static void native_secproploader_loadMaster(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; frame->has_result = 0;
    void **slot = (void **)nabu_interp_static_address("java/security/Security", "props");
    void *props = slot != NULL ? *slot : NULL;
    if (props == NULL) return;
    int loaded = 0;
    const char *jh = getenv("NABU_JAVA_HOME");
    if (jh != NULL) {
        char path[1100]; snprintf(path, sizeof path, "%s/conf/security/java.security", jh);
        FILE *fp = fopen(path, "r");
        if (fp != NULL) {
            char line[4096], acc[8192]; acc[0] = 0;
            while (fgets(line, sizeof line, fp) != NULL) {
                size_t n = strlen(line); while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
                char *p = line; while (*p == ' ' || *p == '\t') p++;
                if (acc[0] == 0 && (*p == '#' || *p == 0)) continue;
                int cont = n > 0 && line[n - 1] == '\\';
                if (cont) line[n - 1] = 0;
                strncat(acc, acc[0] ? p : line, sizeof acc - strlen(acc) - 1);
                if (cont) continue;
                char *eq = strchr(acc, '='); 
                if (eq != NULL) { *eq = 0; char *k = acc, *v = eq + 1; char *ke = k + strlen(k); while (ke > k && (ke[-1] == ' ' || ke[-1] == '\t')) *--ke = 0; while (*v == ' ' || *v == '\t') v++; sec_set(props, k, v); }
                acc[0] = 0;
            }
            fclose(fp); loaded = 1;
        }
    }
    if (!loaded) {
        sec_set(props, "security.provider.1", "SUN"); sec_set(props, "security.provider.2", "SunRsaSign");
        sec_set(props, "security.provider.3", "SunEC"); sec_set(props, "security.provider.4", "SunJSSE");
        sec_set(props, "security.provider.5", "SunJCE");
        sec_set(props, "securerandom.source", "file:/dev/random"); sec_set(props, "keystore.type", "pkcs12");
        sec_set(props, "keystore.type.compat", "true");   /* a cacerts in the old JKS format still loads */
    }
}
/* x.isAssignableFrom(y) for array classes: descriptors "[Ljava/lang/Object;" (array covariance: Parameter[] is an Object[]). */
static int array_assignable(const char *x, const char *y) {
    if (x[0] == '[' && y[0] == '[') return array_assignable(x + 1, y + 1);   /* component types */
    if (x[0] == '[') return 0;
    if (y[0] == '[') return strcmp(x, "Ljava/lang/Object;") == 0 || strcmp(x, "Ljava/lang/Cloneable;") == 0 || strcmp(x, "Ljava/io/Serializable;") == 0;
    if (x[0] != 'L' || y[0] != 'L') return strcmp(x, y) == 0;   /* a primitive component */
    char xn[300], yn[300]; snprintf(xn, sizeof xn, "%s", x + 1); snprintf(yn, sizeof yn, "%s", y + 1);
    size_t xl = strlen(xn), yl = strlen(yn); if (xl > 0 && xn[xl - 1] == ';') xn[xl - 1] = 0; if (yl > 0 && yn[yl - 1] == ';') yn[yl - 1] = 0;
    if (strcmp(xn, yn) == 0 || strcmp(xn, "java/lang/Object") == 0) return 1;
    nabu_classfile_load_class(yn);
    return nabu_interp_class_is_a(yn, xn);
}
static void native_class_isAssignableFrom(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = nargs > 0 ? class_handle_name(args[0]) : NULL, *b = nargs > 1 ? class_handle_name(args[1]) : NULL;
    int r = 0;
    if (a != NULL && b != NULL) {
        char x[300], y[300]; snprintf(x, sizeof x, "%s", a); snprintf(y, sizeof y, "%s", b);
        for (char *q = x; *q; q++) if (*q == '.') *q = '/';
        for (char *q = y; *q; q++) if (*q == '.') *q = '/';
        int prim = strchr(y, '/') == NULL && y[0] != '[' && (strcmp(y, "int") == 0 || strcmp(y, "long") == 0 || strcmp(y, "double") == 0 || strcmp(y, "float") == 0 || strcmp(y, "boolean") == 0 || strcmp(y, "char") == 0 || strcmp(y, "short") == 0 || strcmp(y, "byte") == 0 || strcmp(y, "void") == 0);
        char **pin; int pcn;
        if (strcmp(x, y) == 0) r = 1;
        else if (strstr(y, "$Proxy") != NULL && proxy_class_info(y, &pin, &pcn)) {   /* a proxy class: its interfaces */
            if (strcmp(x, "java/lang/reflect/Proxy") == 0 || strcmp(x, "java/lang/Object") == 0) r = 1;
            for (int k = 0; k < pcn && !r; k++) { nabu_classfile_load_class(pin[k]); if (strcmp(pin[k], x) == 0 || nabu_interp_class_is_a(pin[k], x)) r = 1; }
        }
        else if (x[0] == '[' || y[0] == '[') {
            char xd[310]; if (x[0] == '[') snprintf(xd, sizeof xd, "%s", x); else snprintf(xd, sizeof xd, "L%s;", x);
            r = array_assignable(xd, y);
        }
        else if (!prim && strcmp(x, "java/lang/Object") == 0) r = 1;
        else if (!prim && y[0] != '[') { nabu_classfile_load_class(y); r = nabu_interp_class_is_a(y, x); }
    }
    frame->result = (void *)(intptr_t)r; frame->has_result = 1;
}
/* Modules: every class is in one unnamed module that exports and opens everything (Spring's ClassUtils asks Module.isExported) */
static void native_class_getModule(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    static void *unnamed = NULL;
    if (unnamed == NULL) { nabu_classfile_load_class("java/lang/Module"); unnamed = nabu_interp_new_object("java/lang/Module"); }
    frame->result = unnamed; frame->has_result = 1;
}
static void native_module_true(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)1; frame->has_result = 1; }
static void native_module_false(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)0; frame->has_result = 1; }
static void native_module_null(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }
static void native_class_isInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = nargs > 0 ? class_handle_name(args[0]) : NULL;
    int r = 0;
    if (cn != NULL && nargs > 1 && args[1] != NULL) { char x[300]; snprintf(x, sizeof x, "%s", cn); for (char *q = x; *q; q++) if (*q == '.') *q = '/'; r = interp_instanceof(args[1], x); }
    frame->result = (void *)(intptr_t)r; frame->has_result = 1;
}
/* getDeclaredXxx0(publicOnly): the same arrays as getDeclaredXxx(), without the members that are not public when publicOnly is true. */
static void keep_public_members(nabu_interp_frame_t *frame, const char *kind_class) {
    void *arr = frame->result;
    if (arr == NULL) return;
    int fi_mod = nabu_interp_field_index(kind_class, "modifiers");
    if (fi_mod < 0) return;
    int n = *(int *)arr, kept = 0;
    void **el = (void **)((char *)arr + 8);
    for (int i = 0; i < n; i++) {
        void **fields = (void **)((char *)el[i] + sizeof(nabu_object));
        if (((int)(intptr_t)fields[fi_mod] & 1) != 0) el[kept++] = el[i];
    }
    *(int *)arr = kept;
}
static void native_class_getDeclaredConstructors0(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getDeclaredConstructors(frame, args, nargs);
    if (nargs > 1 && args[1] != NULL) keep_public_members(frame, "java/lang/reflect/Constructor");
}
static void native_class_getDeclaredMethods0(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getDeclaredMethods(frame, args, nargs);
    if (nargs > 1 && args[1] != NULL) keep_public_members(frame, "java/lang/reflect/Method");
}
static void native_class_getDeclaredFields0(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getDeclaredFields(frame, args, nargs);
    if (nargs > 1 && args[1] != NULL) keep_public_members(frame, "java/lang/reflect/Field");
}
/* Class.copyConstructors / copyMethods / copyFields copy the cached members through ReflectAccess, which needs the <clinit> of AccessibleObject; the members of the natives are handed out as they are. */
static void native_class_copyMembers(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nargs > 0 ? args[nargs - 1] : NULL; frame->has_result = 1;   /* (static or not) the array is the last argument */
}
static void native_system_setProperty(nabu_interp_frame_t *frame, void **args, int nargs) {
    system_properties();
    frame->result = nargs > 1 ? props_call("setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", args[0], args[1]) : NULL; frame->has_result = 1;
}
static void native_system_clearProperty(nabu_interp_frame_t *frame, void **args, int nargs) {
    system_properties();
    frame->result = nargs > 0 ? props_call("remove", "(Ljava/lang/Object;)Ljava/lang/Object;", args[0], NULL) : NULL; frame->has_result = 1;
}
static void native_system_lineSeparator(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef _WIN32
    frame->result = (void *)strdup("\r\n");
#else
    frame->result = (void *)strdup("\n");
#endif
    frame->has_result = 1;
}
static void native_system_getenv(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *k = nargs > 0 ? (const char *)args[0] : NULL;
    const char *v = k != NULL ? getenv(k) : NULL;
    frame->result = v != NULL ? (void *)strdup(v) : NULL; frame->has_result = 1;
}
#ifdef _WIN32
#define environ _environ
#else
extern char **environ;
#endif
/* System.getenv(): an unmodifiable map of the environment */
static void native_system_getenv_all(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    void *map = nabu_interp_new_object("java/util/HashMap");
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/util/HashMap", "<init>", "()V", 0);
    nabu_interp_method_t *put = nabu_interp_resolve_in_hierarchy("java/util/HashMap", "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", 0);
    frame->has_result = 1; frame->result = map;
    if (map == NULL || init == NULL || put == NULL) return;
    void *self[1] = { map };
    nabu_interp_invoke(init, self, 1);
    for (char **e = environ; e != NULL && *e != NULL; e++) {
        const char *eq = strchr(*e + 1, '=');   /* Windows has entries like "=C:=..." */
        if (eq == NULL || **e == '=') continue;
        size_t len = (size_t)(eq - *e);
        char *k = (char *)malloc(len + 1); memcpy(k, *e, len); k[len] = 0;
        void *kv[3] = { map, k, strdup(eq + 1) };
        nabu_interp_invoke(put, kv, 3);
    }
    void *a[1] = { map };
    nabu_classfile_load_class("java/util/Collections");
    frame->result = nabu_interp_invoke_by_name("java/util/Collections", "unmodifiableMap", "(Ljava/util/Map;)Ljava/util/Map;", a, 1);
}

/* Unsafe.throwException(Throwable): throws any exception without declaring it (the sneaky throw) */
static void native_unsafe_throwException(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->has_result = 0;
    if (nargs > 1 && args[1] != NULL) nabu_interp_throw_object(args[1]);
    else nabu_interp_throw_msg("java/lang/NullPointerException", "java/lang/RuntimeException", NULL);
}
static void native_nothing(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->has_result = 0; }
static void native_zero(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 0); }
static void native_one(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 1); }
static void native_ten(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 10); }
static void native_eight(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 8); }
static void native_pageSize(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; NATIVE_RET_INT(frame, 4096); }
static void native_unsafe_allocateInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 1) ? class_handle_name(args[1]) : NULL;
    frame->result = nabu_interp_new_object(cls); frame->has_result = 1;
}

/* ArraysSupport.hashCode(Object[], from, length, initialValue): 31 * h + hashCode(element) */
static void native_arrayssupport_hashCode(nabu_interp_frame_t *frame, void **args, int nargs) {
    void **a = (nargs > 0 && args[0] != NULL) ? (void **)((char *)args[0] + 8) : NULL;
    int from = nargs > 1 ? (int)(intptr_t)args[1] : 0, len = nargs > 2 ? (int)(intptr_t)args[2] : 0, h = nargs > 3 ? (int)(intptr_t)args[3] : 1;
    for (int i = 0; a != NULL && i < len; i++) h = 31 * h + nabu_interp_hash_code(a[from + i]);
    NATIVE_RET_INT(frame, h);
}

/* String.join(prefix, suffix, delimiter, elements, size): what StringJoiner uses through JavaLangAccess. */
static void native_string_join5(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *prefix = nargs > 0 && args[0] ? (const char *)args[0] : "", *suffix = nargs > 1 && args[1] ? (const char *)args[1] : "";
    const char *delim = nargs > 2 && args[2] ? (const char *)args[2] : "";
    void **elems = nargs > 3 && args[3] ? (void **)((char *)args[3] + 8) : NULL;
    int n = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    size_t len = strlen(prefix) + strlen(suffix) + 1;
    for (int i = 0; i < n; i++) len += (i ? strlen(delim) : 0) + (elems && elems[i] ? strlen((const char *)elems[i]) : 4);
    char *r = (char *)malloc(len), *w = r;
    w += sprintf(w, "%s", prefix);
    for (int i = 0; i < n; i++) { if (i) w += sprintf(w, "%s", delim); w += sprintf(w, "%s", elems && elems[i] ? (const char *)elems[i] : "null"); }
    sprintf(w, "%s", suffix);
    frame->result = r; frame->has_result = 1;
}
static void native_class_getSuperclass(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 0) ? class_handle_name(args[0]) : NULL;
    const char *sup = NULL;
    if (cls != NULL && cls[0] != '[') {
        nabu_classfile_load_class(cls); sup = nabu_class_super_name(cls);
        nabu_hier_t *hh = hier_find(cls);
        if (hh != NULL && (hh->access & 0x0200) != 0) sup = NULL;   /* an interface has no superclass (its class file names Object) */
    }
    frame->result = sup != NULL ? make_class_object(sup) : NULL;
    frame->has_result = 1;
}

/* Class.isRecord0 (the superclass is checked by the Java code, but the JDK asks the VM too) and Class.getRecordComponents0: a record's components are
 * its instance fields in the order of the class file; the accessor is the method of that name without parameters. */
static void native_class_isRecord0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 0) ? class_handle_name(args[0]) : NULL;
    const char *sup = cls != NULL && cls[0] != '[' ? nabu_class_super_name(cls) : NULL;
    frame->result = (void *)(intptr_t)(sup != NULL && strcmp(sup, "java/lang/Record") == 0); frame->has_result = 1;
}
static void native_class_getRecordComponents0(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = NULL; frame->has_result = 1;
    if (nargs < 1 || args[0] == NULL) return;
    nabu_interp_frame_t t1, t2; memset(&t1, 0, sizeof t1); memset(&t2, 0, sizeof t2);
    void *targs[1] = { args[0] };
    native_class_getDeclaredFields(&t1, targs, 1);
    native_class_getDeclaredMethods(&t2, targs, 1);
    void *fa = t1.result, *ma = t2.result;
    int fn = fa != NULL ? *(int *)fa : 0, mn = ma != NULL ? *(int *)ma : 0;
    void **fe = fa != NULL ? (void **)((char *)fa + 8) : NULL, **me = ma != NULL ? (void **)((char *)ma + 8) : NULL;
    { static int loaded; if (!loaded) { loaded = 1; nabu_classfile_load(nabu_dev_path("jdkclasses/classes/java/lang/reflect/RecordComponent.class")); } }
    int rc = nabu_interp_field_count("java/lang/reflect/RecordComponent");
    int r_clazz = nabu_interp_field_index("java/lang/reflect/RecordComponent", "clazz"), r_name = nabu_interp_field_index("java/lang/reflect/RecordComponent", "name"),
        r_type = nabu_interp_field_index("java/lang/reflect/RecordComponent", "type"), r_acc = nabu_interp_field_index("java/lang/reflect/RecordComponent", "accessor"),
        r_sig = nabu_interp_field_index("java/lang/reflect/RecordComponent", "signature");
    int f_name = nabu_interp_field_index("java/lang/reflect/Field", "name"), f_mod = nabu_interp_field_index("java/lang/reflect/Field", "modifiers"),
        f_type = nabu_interp_field_index("java/lang/reflect/Field", "type"), f_sig = nabu_interp_field_index("java/lang/reflect/Field", "signature"),
        m_name = nabu_interp_field_index("java/lang/reflect/Method", "name"), m_par = nabu_interp_field_index("java/lang/reflect/Method", "parameterTypes");
    if (f_name < 0 || f_mod < 0 || rc <= 0) return;
    void *arr = interp_array_alloc(8 + (size_t)(fn > 0 ? fn : 1) * sizeof(void *), 1);
    if (arr == NULL) return;
    void **el = (void **)((char *)arr + 8); int n = 0;
    for (int i = 0; i < fn; i++) {
        void **ff = (void **)((char *)fe[i] + sizeof(nabu_object));
        if (((int)(intptr_t)ff[f_mod] & 0x0008) != 0) continue;   /* static */
        void *obj = interp_object_alloc(sizeof(nabu_object) + (size_t)rc * sizeof(void *));
        if (obj == NULL) continue;
        ((nabu_object *)obj)->type = (nabu_type_info *)nabu_register_interpreted_type("java/lang/reflect/RecordComponent", "java/lang/Object", 0, NULL, NULL);
        void **rf = (void **)((char *)obj + sizeof(nabu_object));
        if (r_clazz >= 0) rf[r_clazz] = args[0];
        if (r_name >= 0) rf[r_name] = ff[f_name];
        if (r_type >= 0 && f_type >= 0) rf[r_type] = ff[f_type];
        if (r_sig >= 0 && f_sig >= 0) rf[r_sig] = ff[f_sig];
        if (r_acc >= 0 && m_name >= 0) for (int j = 0; j < mn; j++) {
            void **mf = (void **)((char *)me[j] + sizeof(nabu_object));
            void *pa = m_par >= 0 ? mf[m_par] : NULL;
            if (mf[m_name] != NULL && ff[f_name] != NULL && strcmp((const char *)mf[m_name], (const char *)ff[f_name]) == 0 && (pa == NULL || *(int *)pa == 0)) { rf[r_acc] = me[j]; break; }
        }
        el[n++] = obj;
    }
    *(int *)arr = n;
    frame->result = arr;
}

/* Class.getEnumConstantsShared(): values() of the enum, NULL for a class that is not one. */
static void native_class_getEnumConstantsShared(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 0) ? class_handle_name(args[0]) : NULL;
    frame->result = NULL; frame->has_result = 1;
    if (cls == NULL) return;
    char desc[300];
    snprintf(desc, sizeof desc, "()[L%s;", cls);
    nabu_classfile_load_class(cls);
    nabu_interp_method_t *t = nabu_interp_find_method(cls, "values", desc);
    if (t != NULL) frame->result = nabu_interp_invoke(t, NULL, 0);
    else if (getenv("NABU_TRACE_EXC")) fprintf(stderr, "no values() for %s\n", cls);
}
/* A field of an interpreted object by name (the value of its slot). */
static void *obj_field(void *obj, const char *cls, const char *name) {
    int fi = nabu_interp_field_index(cls, name);
    return (obj != NULL && fi >= 0) ? ((void **)((char *)obj + sizeof(nabu_object)))[fi] : NULL;
}

/* StringJoiner.toString(): the JDK builds it with StringConcatHelper over byte arrays, which the interpreter does not have. */
static void native_stringjoiner_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *j = nargs > 0 ? args[0] : NULL;
    const char *prefix = (const char *)obj_field(j, "java/util/StringJoiner", "prefix");
    const char *suffix = (const char *)obj_field(j, "java/util/StringJoiner", "suffix");
    const char *delim = (const char *)obj_field(j, "java/util/StringJoiner", "delimiter");
    const char *empty = (const char *)obj_field(j, "java/util/StringJoiner", "emptyValue");
    void *elts = obj_field(j, "java/util/StringJoiner", "elts");
    int size = (int)(intptr_t)obj_field(j, "java/util/StringJoiner", "size");
    if (prefix == NULL) prefix = ""; if (suffix == NULL) suffix = ""; if (delim == NULL) delim = "";
    if (size == 0 && empty != NULL) { frame->result = strdup(empty); frame->has_result = 1; return; }
    void **e = elts != NULL ? (void **)((char *)elts + 8) : NULL;
    size_t cap = strlen(prefix) + strlen(suffix) + 1;
    for (int i = 0; i < size; i++) cap += strlen(e && e[i] ? (const char *)e[i] : "null") + strlen(delim);
    char *r = (char *)malloc(cap);
    strcpy(r, prefix);
    for (int i = 0; i < size; i++) { if (i > 0) strcat(r, delim); strcat(r, e && e[i] ? (const char *)e[i] : "null"); }
    strcat(r, suffix);
    frame->result = r; frame->has_result = 1;
}
static void native_stringjoiner_length(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_stringjoiner_toString(frame, args, nargs);
    NATIVE_RET_INT(frame, (int)strlen((const char *)frame->result));
}

/* CharSequence.toString/length/charAt: a String is a plain char *, anything else is an object that has these methods. */
static int charseq_delegate(nabu_interp_frame_t *frame, void **args, int nargs, const char *name, const char *desc) {
    void *h = nargs > 0 ? args[0] : NULL;
    if (h == NULL || (uintptr_t)h < 0x100000000ull || (uintptr_t)h >= NABU_PTR_LIMIT) return 0;
    const char *sbt = nabu_interp_sb_text(h);
    if (sbt != NULL) return 0;   /* a StringBuilder of the natives: its text is its value */
    const char *rt = nabu_compiled_type_name(h);
    nabu_interp_method_t *t = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, name, desc, 0) : NULL;
    if (t == NULL || (t->code == NULL && !t->is_native) || strcmp(t->class_name, "java/lang/CharSequence") == 0) return 0;
    frame->result = nabu_interp_invoke(t, args, nargs); frame->has_result = 1;
    return 1;
}
static const char *charseq_text(void *h) { const char *t = nabu_interp_sb_text(h); return t != NULL ? t : (h != NULL ? (const char *)h : ""); }
static void native_charseq_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (charseq_delegate(frame, args, nargs, "toString", "()Ljava/lang/String;")) return;
    frame->result = strdup(charseq_text(nargs > 0 ? args[0] : NULL)); frame->has_result = 1;
}
static void native_charseq_length(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (charseq_delegate(frame, args, nargs, "length", "()I")) return;
    const char *t = charseq_text(nargs > 0 ? args[0] : NULL);
    NATIVE_RET_INT(frame, u8_ascii(t) ? (int)strlen(t) : u16_count(t));
}
static void native_charseq_subSequence(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (charseq_delegate(frame, args, nargs, "subSequence", "(II)Ljava/lang/CharSequence;")) return;
    const char *t = charseq_text(nargs > 0 ? args[0] : NULL);
    int n; uint16_t *u = u16_from(t, &n);
    int start = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    int end = nargs > 2 ? (int)(intptr_t)args[2] : n;
    if (start < 0) start = 0;
    if (end > n) end = n;
    if (start > end) start = end;
    frame->result = u8_from(u, start, end); frame->has_result = 1;
    free(u);
}
static void native_charseq_charAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (charseq_delegate(frame, args, nargs, "charAt", "(I)C")) return;
    const char *t = charseq_text(nargs > 0 ? args[0] : NULL);
    int i = nargs > 1 ? (int)(intptr_t)args[1] : 0, v = 0;
    if (i >= 0) {
        if (u8_ascii(t)) { if (i < (int)strlen(t)) v = (unsigned char)t[i]; }
        else { int n; uint16_t *u = u16_from(t, &n); if (i < n) v = u[i]; free(u); }
    }
    NATIVE_RET_INT(frame, v);
}

/* A method of an object of the interpreter, found from its class upwards (iterator(), hasNext(), next() ...). */
static void *call_method_of(void *obj, const char *name, const char *desc) {
    const char *rt = (obj != NULL && (uintptr_t)obj >= 0x100000000ull && (uintptr_t)obj < NABU_PTR_LIMIT) ? nabu_compiled_type_name(obj) : NULL;
    nabu_interp_method_t *t = rt != NULL ? nabu_interp_resolve_in_hierarchy(rt, name, desc, 0) : NULL;
    if (t == NULL) return NULL;
    void *a[1] = { obj };
    return nabu_interp_invoke(t, a, 1);
}

/* String.join(CharSequence delimiter, Iterable elements) */
static void native_string_join_iterable(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *delim = nabu_interp_object_to_string(nargs > 0 ? args[0] : NULL);
    void *it = call_method_of(nargs > 1 ? args[1] : NULL, "iterator", "()Ljava/util/Iterator;");
    size_t cap = 64, len = 0;
    char *r = (char *)malloc(cap);
    r[0] = 0;
    int first = 1;
    while (it != NULL && ((intptr_t)call_method_of(it, "hasNext", "()Z") & 1)) {
        char *e = nabu_interp_object_to_string(call_method_of(it, "next", "()Ljava/lang/Object;"));
        size_t need = len + strlen(delim) + strlen(e) + 1;
        if (need > cap) { while (need > cap) cap *= 2; r = (char *)realloc(r, cap); }
        if (!first) { strcpy(r + len, delim); len += strlen(delim); }
        strcpy(r + len, e); len += strlen(e);
        first = 0;
        free(e);
    }
    free(delim);
    frame->result = r; frame->has_result = 1;
}

/* JavaLangAccess.join(prefix, suffix, delimiter, elements, size) for StringJoiner */
static void native_jla_join(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *prefix = arg_cstr(args, 1, nargs), *suffix = arg_cstr(args, 2, nargs), *delim = arg_cstr(args, 3, nargs);
    void **elems = (nargs > 4 && args[4] != NULL) ? (void **)((char *)args[4] + 8) : NULL;
    int size = nargs > 5 ? (int)(intptr_t)args[5] : 0;
    size_t cap = strlen(prefix) + strlen(suffix) + 1;
    for (int i = 0; i < size; i++) cap += strlen(elems && elems[i] ? (const char *)elems[i] : "null") + strlen(delim);
    char *r = (char *)malloc(cap);
    strcpy(r, prefix);
    for (int i = 0; i < size; i++) { if (i > 0) strcat(r, delim); strcat(r, elems && elems[i] ? (const char *)elems[i] : "null"); }
    strcat(r, suffix);
    frame->result = r; frame->has_result = 1;
}
static void native_jla_getEnumConstantsShared(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cls = (nargs > 1) ? class_handle_name(args[1]) : NULL;
    frame->result = NULL; frame->has_result = 1;
    if (cls == NULL) return;
    char desc[300];
    snprintf(desc, sizeof desc, "()[L%s;", cls);
    nabu_classfile_load_class(cls);
    nabu_interp_method_t *t = nabu_interp_find_method(cls, "values", desc);
    if (t != NULL) frame->result = nabu_interp_invoke(t, NULL, 0);
    if (getenv("NABU_TRACE_EXC")) fprintf(stderr, "enum constants of %s: %s\n", cls, frame->result ? "found" : "none");
}

/* Comparable.compareTo(Object) for what the interpreter has no class for: Strings (a char *), boxed numbers (the value itself),
 * tagged Boolean and Character boxes. An object with its own compareTo runs that method. */
static int plain_value(void *v) { return (uintptr_t)v < 0x100000000ull || (uintptr_t)v >= NABU_PTR_LIMIT; }

static int compare_numbers(void *a, void *b, int *result);
static void native_comparable_compareTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a = nargs > 0 ? args[0] : NULL, *b = nargs > 1 ? args[1] : NULL;
    { int r; if (a != NULL && compare_numbers(a, b, &r)) { NATIVE_RET_INT(frame, r); return; } }
    if (a != NULL && !plain_value(a) && !nabu_box_kind(a)) {
        const char *rt = nabu_compiled_type_name(a);
        if (rt != NULL) {
            nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, "compareTo", "(Ljava/lang/Object;)I", 0);
            if (t == NULL || t->code == NULL) {
                /* javac makes a bridge method for compareTo(T); without it the class has the typed one only */
                char d[300];
                snprintf(d, sizeof d, "(L%s;)I", rt);
                t = nabu_interp_resolve_in_hierarchy(rt, "compareTo", d, 0);
            }
            if (t != NULL && t->code != NULL) { frame->result = nabu_interp_invoke(t, args, nargs); frame->has_result = 1; return; }
        }
        if (!nabu_box_kind(a) && b != NULL && !plain_value(b)) { NATIVE_RET_INT(frame, strcmp((const char *)a, (const char *)b)); return; }   /* Strings */
    }
    if ((nabu_box_kind(a) == 1 || nabu_box_kind(a) == 2) && nabu_box_kind(a) == nabu_box_kind(b)) {   /* two Characters or two Booleans: as their compareTo */
        NATIVE_RET_INT(frame, (int)(uint32_t)(uintptr_t)a - (int)(uint32_t)(uintptr_t)b);
        return;
    }
    char ba[8], bb[8];
    if ((nabu_box_kind(a) && nabu_box_kind(a) < 4) || (nabu_box_kind(b) && nabu_box_kind(b) < 4)) { const char *x = nabu_box_kind(a) ? nabu_box_text(a, ba) : "", *y = nabu_box_kind(b) ? nabu_box_text(b, bb) : ""; NATIVE_RET_INT(frame, strcmp(x, y)); return; }
    int64_t x = (int64_t)(intptr_t)nabu_unbox(a), y = (int64_t)(intptr_t)nabu_unbox(b);
    NATIVE_RET_INT(frame, x < y ? -1 : (x > y ? 1 : 0));
}

static void native_integer_compare(nabu_interp_frame_t *frame, void **args, int nargs) {
    int x = nargs > 0 ? (int)(intptr_t)args[0] : 0, y = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    NATIVE_RET_INT(frame, x < y ? -1 : (x > y ? 1 : 0));
}
static void native_long_compare(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t x = nargs > 0 ? (int64_t)(intptr_t)args[0] : 0, y = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;
    NATIVE_RET_INT(frame, x < y ? -1 : (x > y ? 1 : 0));
}

/* Boxing of numbers: the value itself, except 0, which is a tagged box so that it is not the null pointer. */
/* ---- The rest of StringBuilder / StringBuffer on the side table (the JDK bytecode would see another state) ---- */
static void sb_put_char(char *out, int *w, unsigned c) {
    if (c < 0x80) out[(*w)++] = (char)c;
    else if (c < 0x800) { out[(*w)++] = (char)(0xC0 | (c >> 6)); out[(*w)++] = (char)(0x80 | (c & 0x3F)); }
    else if (c < 0x10000) { out[(*w)++] = (char)(0xE0 | (c >> 12)); out[(*w)++] = (char)(0x80 | ((c >> 6) & 0x3F)); out[(*w)++] = (char)(0x80 | (c & 0x3F)); }
    else { out[(*w)++] = (char)(0xF0 | (c >> 18)); out[(*w)++] = (char)(0x80 | ((c >> 12) & 0x3F)); out[(*w)++] = (char)(0x80 | ((c >> 6) & 0x3F)); out[(*w)++] = (char)(0x80 | (c & 0x3F)); }
}
static const char *sb_text(void *obj) { char *c = sb_get(obj); return c != NULL ? c : ""; }
static void sb_result(nabu_interp_frame_t *frame, void *obj) { frame->result = obj; frame->has_result = 1; }
static void native_sb_init_int(nabu_interp_frame_t *frame, void **args, int nargs) { if (args != NULL && args[0] != NULL) { sb_set(args[0], ""); sb_set_capacity(args[0], nargs > 1 ? (int)(intptr_t)args[1] : 16); } frame->has_result = 0; }
static void native_sb_init_seq(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (args != NULL && args[0] != NULL) {
        const char *t = nargs > 1 && args[1] != NULL ? nabu_interp_object_to_string(args[1]) : "";
        sb_set(args[0], t); sb_set_capacity(args[0], (u8_ascii(t) ? (int)strlen(t) : u16_count(t)) + 16);
    }
    frame->has_result = 0;
}
static void native_sb_append_chars(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (char[]) and (char[], offset, len) */
    void *obj = args[0], *arr = nargs > 1 ? args[1] : NULL;
    int len = arr != NULL ? *(int *)arr : 0, off = 0, n = len;
    if (nargs > 3) { off = (int)(intptr_t)args[2]; n = (int)(intptr_t)args[3]; }
    if (off < 0 || n < 0 || off + n > len) { nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    char *out = (char *)malloc((size_t)n * 3 + 1); int w = 0;
    for (int i = 0; i < n; i++) sb_put_char(out, &w, ((uint16_t *)((char *)arr + 8))[off + i]);
    out[w] = 0;
    u8_fix_cesu(out);
    sb_append_text(frame, obj, out);
}
static void native_sb_append_codepoint(nabu_interp_frame_t *frame, void **args, int nargs) {
    char tmp[8]; int w = u8_put(nargs > 1 ? (int)(intptr_t)args[1] : 0, tmp); tmp[w] = 0;
    sb_append_copy(frame, args[0], tmp);
}
/* StringBuilder.repeat(int codePoint, int count) and repeat(CharSequence, int count) (Java 21) */
static void sb_repeat_text(nabu_interp_frame_t *frame, void *sb, const char *t, int count) {
    size_t n = strlen(t);
    if (count < 0) { nabu_interp_throw("java/lang/IllegalArgumentException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    char *r = (char *)malloc(n * (size_t)count + 1);
    for (int k = 0; k < count; k++) memcpy(r + n * (size_t)k, t, n);
    r[n * (size_t)count] = 0;
    sb_append_text(frame, sb, r);
    frame->result = sb; frame->has_result = 1;
}
static void native_sb_repeat_cp(nabu_interp_frame_t *frame, void **args, int nargs) {
    char tmp[8]; int w = u8_put(nargs > 1 ? (int)(intptr_t)args[1] : 0, tmp); tmp[w] = 0;
    sb_repeat_text(frame, args[0], tmp, nargs > 2 ? (int)(intptr_t)args[2] : 0);
}
static void native_sb_repeat_seq(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *t = nabu_interp_object_to_string(nargs > 1 ? args[1] : NULL);
    sb_repeat_text(frame, args[0], t != NULL ? t : "null", nargs > 2 ? (int)(intptr_t)args[2] : 0);
    free(t);
}
static void native_sb_setCharAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *cur = sb_get(args[0]); int idx = nargs > 1 ? (int)(intptr_t)args[1] : 0; unsigned c = nargs > 2 ? (unsigned)(intptr_t)args[2] & 0xffff : 0;
    int ulen = cur != NULL ? (u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur)) : 0;
    if (idx < 0 || idx >= ulen) { sioobe_index(frame, "java/lang/StringIndexOutOfBoundsException", idx, ulen); return; }
    if (!u8_ascii(cur)) { char one[8]; int ow = 0; sb_put_char(one, &ow, c); one[ow] = 0; char *r = u8_splice(cur, idx, idx + 1, one); sb_set(args[0], r); free(r); frame->has_result = 0; return; }
    int off = u8_off(cur, idx), cp, k = u8_decode((const unsigned char *)cur + off, &cp), len = (int)strlen(cur);
    char *nb = (char *)malloc((size_t)len + 4); int w = off;
    memcpy(nb, cur, (size_t)off); sb_put_char(nb, &w, c);
    memcpy(nb + w, cur + off + k, (size_t)(len - off - k)); w += len - off - k; nb[w] = 0;
    sb_set(args[0], nb); free(nb);
    frame->has_result = 0;
}
static void native_sb_replace(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (start, end, String) */
    const char *cur = sb_text(args[0]); int len = u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur);
    int st = nargs > 1 ? (int)(intptr_t)args[1] : 0, en = nargs > 2 ? (int)(intptr_t)args[2] : 0;
    const char *r = nargs > 3 && args[3] != NULL ? (const char *)args[3] : "";
    if (en > len) en = len;
    if (st < 0 || st > len || st > en) { sioobe_range(frame, st, en, len); return; }
    if (!u8_ascii(cur)) { char *nb = u8_splice(cur, st, en, r); sb_set(args[0], nb); free(nb); sb_result(frame, args[0]); return; }
    st = u8_off(cur, st); en = u8_off(cur, en);
    char *nb = (char *)malloc(strlen(cur) + strlen(r) + 1);
    memcpy(nb, cur, (size_t)st); strcpy(nb + st, r); strcat(nb, cur + en);
    sb_set(args[0], nb); free(nb);
    sb_result(frame, args[0]);
}
static void native_sb_substring(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (start) and (start, end) */
    const char *cur = sb_text(args[0]); int len = u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur);
    int st = nargs > 1 ? (int)(intptr_t)args[1] : 0, en = nargs > 2 ? (int)(intptr_t)args[2] : len;
    if (st < 0 || en > len || st > en) { sioobe_range(frame, st, en, len); return; }
    st = u8_off(cur, st); en = u8_off(cur, en);
    char *r = (char *)malloc((size_t)(en - st) + 1); memcpy(r, cur + st, (size_t)(en - st)); r[en - st] = 0;
    frame->result = r; frame->has_result = 1;
}
static void native_sb_indexOf2(nabu_interp_frame_t *frame, void **args, int nargs) {   /* indexOf(String, from) */
    const char *cur = sb_text(args[0]); int len = (int)strlen(cur);
    const char *t = nargs > 1 && args[1] != NULL ? (const char *)args[1] : ""; int from = nargs > 2 ? (int)(intptr_t)args[2] : 0;
    if (from < 0) from = 0;
    int boff = u8_off(cur, from); if (boff < 0) boff = len + 1;
    const char *f = boff <= len ? strstr(cur + boff, t) : NULL;
    frame->result = (void *)(intptr_t)(f != NULL ? u8_idx(cur, (int)(f - cur)) : -1); frame->has_result = 1;
}
static void native_sb_lastIndexOf(nabu_interp_frame_t *frame, void **args, int nargs) {   /* lastIndexOf(String) and (String, from) */
    const char *cur = sb_text(args[0]); int n, tn;
    const char *t = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    uint16_t *u = u16_from(cur, &n), *tu = u16_from(t, &tn);
    int from = nargs > 2 ? (int)(intptr_t)args[2] : n;
    int r = u16_last_index_of(u, n, tu, tn, from);
    free(u); free(tu);
    frame->result = (void *)(intptr_t)r; frame->has_result = 1;
}
static void sb_insert_text(nabu_interp_frame_t *frame, void *obj, int idx, const char *s) {
    const char *cur = sb_text(obj); int ulen = u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur);
    if (idx < 0 || idx > ulen) { sioobe_range(frame, idx, ulen, ulen); return; }
    if (!u8_ascii(cur)) { char *r = u8_splice(cur, idx, idx, s); sb_set(obj, r); free(r); sb_result(frame, obj); return; }
    idx = u8_off(cur, idx);
    char *nb = (char *)malloc(strlen(cur) + strlen(s) + 1);
    memcpy(nb, cur, (size_t)idx); strcpy(nb + idx, s); strcat(nb, cur + idx);
    sb_set(obj, nb); free(nb);
    sb_result(frame, obj);
}
static void native_sb_insert_char(nabu_interp_frame_t *frame, void **args, int nargs) {
    char tmp[8]; int w = 0; sb_put_char(tmp, &w, nargs > 2 ? (unsigned)(intptr_t)args[2] & 0xffff : 0); tmp[w] = 0;
    sb_insert_text(frame, args[0], (int)(intptr_t)args[1], tmp);
}
static void native_sb_insert_int(nabu_interp_frame_t *frame, void **args, int nargs) { char t[32]; snprintf(t, sizeof t, "%d", nargs > 2 ? (int)(intptr_t)args[2] : 0); sb_insert_text(frame, args[0], (int)(intptr_t)args[1], t); }
static void native_sb_insert_long(nabu_interp_frame_t *frame, void **args, int nargs) { char t[32]; snprintf(t, sizeof t, "%lld", nargs > 2 ? (long long)(intptr_t)args[2] : 0LL); sb_insert_text(frame, args[0], (int)(intptr_t)args[1], t); }
static void native_sb_insert_bool(nabu_interp_frame_t *frame, void **args, int nargs) { sb_insert_text(frame, args[0], (int)(intptr_t)args[1], nargs > 2 && ((intptr_t)args[2] & 0xffffffff) != 0 ? "true" : "false"); }
static void native_sb_insert_obj(nabu_interp_frame_t *frame, void **args, int nargs) { sb_insert_text(frame, args[0], (int)(intptr_t)args[1], nabu_interp_object_to_string(nargs > 2 ? args[2] : NULL)); }
static char *str_from_chars(void *arr, int from, int count);
static void native_sb_insert_chars(nabu_interp_frame_t *frame, void **args, int nargs) {   /* insert(int, char[]) */
    char *t = str_from_chars(nargs > 2 ? args[2] : NULL, 0, -1);
    sb_insert_text(frame, args[0], (int)(intptr_t)args[1], t); free(t);
}
static void native_sb_insert_chars_range(nabu_interp_frame_t *frame, void **args, int nargs) {   /* insert(int, char[], offset, len) */
    void *arr = nargs > 2 ? args[2] : NULL; int off = nargs > 3 ? (int)(intptr_t)args[3] : 0, len = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    if (arr == NULL || off < 0 || len < 0 || off + len > *(int *)arr) { nabu_interp_throw_msg("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", "offset/len out of range"); frame->has_result = 0; return; }
    char *t = str_from_chars(arr, off, len);
    sb_insert_text(frame, args[0], (int)(intptr_t)args[1], t); free(t);
}
static void native_sb_insert_seq_range(nabu_interp_frame_t *frame, void **args, int nargs) {   /* insert(int, CharSequence, start, end) */
    char *all = nabu_interp_object_to_string(nargs > 2 ? args[2] : NULL);
    int start = nargs > 3 ? (int)(intptr_t)args[3] : 0, end = nargs > 4 ? (int)(intptr_t)args[4] : 0, n; uint16_t *u = u16_from(all, &n);
    if (start < 0 || start > end || end > n) { free(u); free(all); nabu_interp_throw_msg("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException", "start/end out of range"); frame->has_result = 0; return; }
    char *t = u8_from(u, start, end); free(u); free(all);
    sb_insert_text(frame, args[0], (int)(intptr_t)args[1], t); free(t);
}
/* codePointCount, codePointBefore and offsetByCodePoints of a builder: those of its text as a String */
static void sb_as_string(nabu_interp_frame_t *frame, void **args, int nargs, void (*fn)(nabu_interp_frame_t *, void **, int)) {
    void *a[4]; if (nargs > 4) nargs = 4;
    for (int i = 0; i < nargs; i++) a[i] = args[i];
    a[0] = (void *)sb_text(args[0]);
    fn(frame, a, nargs);
}
static void native_string_codePointBefore(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_string_codePointCount(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_string_offsetByCodePoints(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_sb_codePointBefore(nabu_interp_frame_t *frame, void **args, int nargs) { sb_as_string(frame, args, nargs, native_string_codePointBefore); }
static void native_sb_codePointCount(nabu_interp_frame_t *frame, void **args, int nargs) { sb_as_string(frame, args, nargs, native_string_codePointCount); }
static void native_sb_offsetByCodePoints(nabu_interp_frame_t *frame, void **args, int nargs) { sb_as_string(frame, args, nargs, native_string_offsetByCodePoints); }
static void native_sb_isEmpty(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = (void *)(intptr_t)(sb_text(args[0])[0] == 0); frame->has_result = 1; }
static void native_sb_compareTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = sb_text(args[0]), *b = nargs > 1 && args[1] != NULL ? sb_text(args[1]) : "";
    if (!u8_ascii(a) || !u8_ascii(b)) {   /* over the UTF-16 units, as the JDK does */
        int la, lb; uint16_t *ua = u16_from(a, &la), *ub = u16_from(b, &lb);
        int n = la < lb ? la : lb, d = la - lb;
        for (int i = 0; i < n; i++) if (ua[i] != ub[i]) { d = (int)ua[i] - (int)ub[i]; break; }
        free(ua); free(ub);
        frame->result = (void *)(intptr_t)d; frame->has_result = 1; return;
    }
    while (*a && *a == *b) { a++; b++; }
    int d = (unsigned char)*a - (unsigned char)*b;
    if (*a == 0 || *b == 0) d = (int)strlen(sb_text(args[0])) - (int)strlen(nargs > 1 && args[1] != NULL ? sb_text(args[1]) : "");
    frame->result = (void *)(intptr_t)d; frame->has_result = 1;
}
static void native_sb_codePointAt(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cur = sb_text(args[0]); int i = nargs > 1 ? (int)(intptr_t)args[1] : 0, n;
    uint16_t *u = u16_from(cur, &n);
    if (i < 0 || i >= n) { free(u); nabu_interp_throw("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"); frame->has_result = 0; return; }
    int v = u[i];
    if (v >= 0xD800 && v < 0xDC00 && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) v = 0x10000 + ((v - 0xD800) << 10) + (u[i + 1] - 0xDC00);
    free(u); frame->result = (void *)(intptr_t)v; frame->has_result = 1;
}
static void native_sb_getChars(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (srcBegin, srcEnd, char[] dst, dstBegin) */
    const char *cur = sb_text(args[0]); int n, sb = (int)(intptr_t)args[1], se = (int)(intptr_t)args[2], db = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    uint16_t *u = u16_from(cur, &n);
    void *dst = nargs > 3 ? args[3] : NULL;
    if (dst == NULL || sb < 0 || se > n || sb > se || db < 0 || db + (se - sb) > *(int *)dst) { free(u); nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    for (int i = sb; i < se; i++) ((uint16_t *)((char *)dst + 8))[db + i - sb] = u[i];
    free(u);
    frame->has_result = 0;
}
static void native_sb_trimToSize(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; char *cur = args != NULL ? sb_get(args[0]) : NULL;
    if (cur != NULL) sb_set_capacity(args[0], u8_ascii(cur) ? (int)strlen(cur) : u16_count(cur));
    frame->has_result = 0;
}
static void native_sb_subSequence(nabu_interp_frame_t *frame, void **args, int nargs) { native_sb_substring(frame, args, nargs); }

/* The methods of StringBuilder that the side table serves, registered for StringBuilder and StringBuffer alike. */
static void register_sb_natives(const char *cls) {
    char self[64], d[256];
    snprintf(self, sizeof self, "L%s;", cls);
#define SBREG(name, fmt, fn) do { snprintf(d, sizeof d, fmt, self, self); register_native(cls, name, d, fn); } while (0)
    register_native(cls, "<init>", "(I)V", native_sb_init_int);
    register_native(cls, "<init>", "(Ljava/lang/CharSequence;)V", native_sb_init_seq);
    SBREG("append", "([C)%s", native_sb_append_chars);
    SBREG("append", "([CII)%s", native_sb_append_chars);
    SBREG("appendCodePoint", "(I)%s", native_sb_append_codepoint);
    SBREG("repeat", "(II)%s", native_sb_repeat_cp);
    SBREG("repeat", "(Ljava/lang/CharSequence;I)%s", native_sb_repeat_seq);
    register_native(cls, "setCharAt", "(IC)V", native_sb_setCharAt);
    SBREG("replace", "(IILjava/lang/String;)%s", native_sb_replace);
    register_native(cls, "substring", "(I)Ljava/lang/String;", native_sb_substring);
    register_native(cls, "substring", "(II)Ljava/lang/String;", native_sb_substring);
    register_native(cls, "subSequence", "(II)Ljava/lang/CharSequence;", native_sb_subSequence);
    register_native(cls, "indexOf", "(Ljava/lang/String;I)I", native_sb_indexOf2);
    register_native(cls, "lastIndexOf", "(Ljava/lang/String;)I", native_sb_lastIndexOf);
    register_native(cls, "lastIndexOf", "(Ljava/lang/String;I)I", native_sb_lastIndexOf);
    SBREG("insert", "(IC)%s", native_sb_insert_char);
    SBREG("insert", "(II)%s", native_sb_insert_int);
    SBREG("insert", "(IJ)%s", native_sb_insert_long);
    SBREG("insert", "(IZ)%s", native_sb_insert_bool);
    SBREG("insert", "(ILjava/lang/Object;)%s", native_sb_insert_obj);
    SBREG("insert", "(ILjava/lang/CharSequence;)%s", native_sb_insert_obj);
    SBREG("insert", "(I[C)%s", native_sb_insert_chars);
    SBREG("insert", "(I[CII)%s", native_sb_insert_chars_range);
    SBREG("insert", "(ILjava/lang/CharSequence;II)%s", native_sb_insert_seq_range);
    register_native(cls, "codePointBefore", "(I)I", native_sb_codePointBefore);
    register_native(cls, "codePointCount", "(II)I", native_sb_codePointCount);
    register_native(cls, "offsetByCodePoints", "(II)I", native_sb_offsetByCodePoints);
    register_native(cls, "isEmpty", "()Z", native_sb_isEmpty);
    snprintf(d, sizeof d, "(%s)I", self); register_native(cls, "compareTo", d, native_sb_compareTo);
    register_native(cls, "compareTo", "(Ljava/lang/Object;)I", native_sb_compareTo);
    register_native(cls, "codePointAt", "(I)I", native_sb_codePointAt);
    register_native(cls, "getChars", "(II[CI)V", native_sb_getChars);
    register_native(cls, "trimToSize", "()V", native_sb_trimToSize);
#undef SBREG
}

/* Formatter.format, PrintWriter.printf/format, PrintStream.printf/format and String.formatted: the text of String.format, given to the sink.
 * (The JDK's Formatter parses with regular expression machinery that does not run here.) */
static void *format_text(void *fmt, void *arr) {
    nabu_interp_frame_t tmp; memset(&tmp, 0, sizeof tmp);
    void *a[2] = { fmt, arr };
    native_string_format(&tmp, a, 2);
    return tmp.result;
}
static void format_into(nabu_interp_frame_t *frame, void **args, int nargs, int locale, int kind) {   /* kind 0: Formatter, 1: a Writer/PrintStream */
    void *self = args[0];
    void *fmt = nargs > 1 + locale ? args[1 + locale] : NULL, *arr = nargs > 2 + locale ? args[2 + locale] : NULL;
    if (locale && nargs > 1) { format_locale = args[1]; format_locale_given = 1; }
    else if (kind == 0 && self != NULL) {   /* new Formatter(locale).format(..) */
        int li = nabu_interp_field_index("java/util/Formatter", "l");
        if (li >= 0) { format_locale = ((void **)((char *)self + sizeof(nabu_object)))[li]; format_locale_given = format_locale != NULL; }
    }
    void *text = format_text(fmt, arr);
    const char *tn = nabu_compiled_type_name(self);
    if (kind == 0) {
        int fi = nabu_interp_field_index("java/util/Formatter", "a");
        void *sink = (fi >= 0 && self != NULL) ? ((void **)((char *)self + sizeof(nabu_object)))[fi] : NULL;
        const char *sn = sink != NULL ? nabu_compiled_type_name(sink) : NULL;
        nabu_interp_method_t *m = sn != NULL ? nabu_interp_resolve_in_hierarchy(sn, "append", "(Ljava/lang/CharSequence;)Ljava/lang/Appendable;", 0) : NULL;
        if (m == NULL && sn != NULL) m = nabu_interp_resolve_in_hierarchy(sn, "append", "(Ljava/lang/CharSequence;)Ljava/lang/StringBuilder;", 0);
        if (m != NULL) { void *ca[2] = { sink, text }; nabu_interp_invoke(m, ca, 2); }
    } else if (tn != NULL) {
        nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy(tn, "print", "(Ljava/lang/String;)V", 0);
        if (m != NULL) { void *ca[2] = { self, text }; nabu_interp_invoke(m, ca, 2); }
    }
    frame->result = self; frame->has_result = 1;
}
static void native_formatter_format(nabu_interp_frame_t *f, void **a, int n) { format_into(f, a, n, 0, 0); }
static void native_formatter_format_l(nabu_interp_frame_t *f, void **a, int n) { format_into(f, a, n, 1, 0); }
static void native_writer_printf(nabu_interp_frame_t *f, void **a, int n) { format_into(f, a, n, 0, 1); }
static void native_writer_printf_l(nabu_interp_frame_t *f, void **a, int n) { format_into(f, a, n, 1, 1); }
/* System.out.printf / format: System.out is a sentinel, not an object: the text goes to the standard output. */
static void stream_printf(nabu_interp_frame_t *f, void **a, int n, int locale) {
    if ((uintptr_t)a[0] != 0x570D007 && (uintptr_t)a[0] != 0x570D008) { format_into(f, a, n, locale, 1); return; }
    if (locale && n > 1) { format_locale = a[1]; format_locale_given = 1; }
    void *text = format_text(n > 1 + locale ? a[1 + locale] : NULL, n > 2 + locale ? a[2 + locale] : NULL);
    out_text(stdout, text != NULL ? (const char *)text : "null");
    f->result = a[0]; f->has_result = 1;
}
/* System.out.print of the other types (print(String) and print(int) are above). */
static void *print_arg(void **a, int n) { return a != NULL ? a[n > 1 ? 1 : 0] : NULL; }
static void native_println_nothing(nabu_interp_frame_t *f, void **a, int n) { (void)a; (void)n; fputc('\n', stdout); f->has_result = 0; }
static void native_print_obj(nabu_interp_frame_t *f, void **a, int n) { char *t = nabu_interp_object_to_string(print_arg(a, n)); out_text(stdout, t); free(t); f->has_result = 0; }
static void native_print_char(nabu_interp_frame_t *f, void **a, int n) { char b[8]; int k = u8_put((int)(intptr_t)print_arg(a, n) & 0xffff, b); fwrite(b, 1, (size_t)k, stdout); f->has_result = 0; }
static void native_print_long(nabu_interp_frame_t *f, void **a, int n) { printf("%lld", (long long)(int64_t)(intptr_t)print_arg(a, n)); f->has_result = 0; }
static void native_print_bool(nabu_interp_frame_t *f, void **a, int n) { fputs(((int)(intptr_t)print_arg(a, n)) != 0 ? "true" : "false", stdout); f->has_result = 0; }
static void native_print_float(nabu_interp_frame_t *f, void **a, int n) { int b = (int)(intptr_t)print_arg(a, n); float v; memcpy(&v, &b, sizeof v); char *t = nabu_interp_float_to_string(v); fputs(t, stdout); free(t); f->has_result = 0; }
static void native_print_double(nabu_interp_frame_t *f, void **a, int n) { int64_t b = (int64_t)(intptr_t)print_arg(a, n); double v; memcpy(&v, &b, sizeof v); char *t = nabu_interp_double_to_string(v); fputs(t, stdout); free(t); f->has_result = 0; }
static void native_stream_printf(nabu_interp_frame_t *f, void **a, int n) { stream_printf(f, a, n, 0); }
static void native_stream_printf_l(nabu_interp_frame_t *f, void **a, int n) { stream_printf(f, a, n, 1); }
static void native_string_formatted(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = format_text(args[0], nargs > 1 ? args[1] : NULL); frame->has_result = 1;
}

static void native_box_int(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *v = (nargs > 0) ? args[0] : NULL;
    frame->result = nabu_interp_box_int((int32_t)(intptr_t)nabu_unbox(v)); frame->has_result = 1;
}
static void native_box_byte(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = nabu_box_byte(nargs > 0 ? (int)(intptr_t)nabu_unbox(args[0]) : 0); frame->has_result = 1; }
static void native_box_short(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = nabu_box_short(nargs > 0 ? (int)(intptr_t)nabu_unbox(args[0]) : 0); frame->has_result = 1; }
static void native_box_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    int64_t bits = (nargs > 0) ? (int64_t)(intptr_t)args[0] : 0;
    double d; memcpy(&d, &bits, sizeof d);
    frame->result = nabu_interp_box_double(d); frame->has_result = 1;
}
static void native_box_float(nabu_interp_frame_t *frame, void **args, int nargs) {
    int bits = (nargs > 0) ? (int)(intptr_t)args[0] : 0;
    float f; memcpy(&f, &bits, sizeof f);
    frame->result = nabu_interp_box_float(f); frame->has_result = 1;
}
static void native_box_long(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = nabu_interp_box_long(nargs > 0 ? (int64_t)(intptr_t)args[0] : 0); frame->has_result = 1;
}
/* xxxValue() of a boxed number, converted to the type asked for: the box holds an int (I), long (J), float (F) or double (D). */
static void unbox_convert(nabu_interp_frame_t *frame, void **args, int nargs, char from, char to) {
    void *arg = nargs > 0 ? args[0] : NULL;
    void *raw = nabu_unbox(arg);
    { char k; int64_t bits; if (nabu_interp_heap_box(arg, &k, &bits)) { from = k; raw = (void *)(intptr_t)bits; } }
    double d = 0; int64_t l = 0;
    if (from == 'I') { l = (int64_t)(int)(intptr_t)raw; d = (double)l; }
    else if (from == 'J') { l = (int64_t)(intptr_t)raw; d = (double)l; }
    else if (from == 'F') { int b = (int)(intptr_t)raw; float f; memcpy(&f, &b, sizeof f); d = f; l = (int64_t)f; }
    else { int64_t b = (int64_t)(intptr_t)raw; memcpy(&d, &b, sizeof d); l = (int64_t)d; }
    if (to == 'I') frame->result = (void *)(intptr_t)(int)l;
    else if (to == 'J') frame->result = (void *)(intptr_t)l;
    else if (to == 'F') { float f = (float)d; int b; memcpy(&b, &f, sizeof b); frame->result = (void *)(intptr_t)b; }
    else { int64_t b; memcpy(&b, &d, sizeof b); frame->result = (void *)(intptr_t)b; }
    frame->has_result = 1;
}
#define UNBOX_NATIVE(name, from, to) static void name(nabu_interp_frame_t *frame, void **args, int nargs) { unbox_convert(frame, args, nargs, from, to); }
/* Number.intValue() and the others on a receiver of static type Number: a real object (BigDecimal, AtomicInteger, a user class) is asked
 * its own method; a boxed value (raw or tagged) is converted. */
static void number_xvalue(nabu_interp_frame_t *frame, void **args, int nargs, const char *name, const char *desc, char to) {
    void *r = nargs > 0 ? args[0] : NULL;
    char k; int64_t bits;
    const char *rt = (r != NULL && !plain_value(r) && !nabu_box_kind(r)) ? nabu_compiled_type_name(r) : NULL;
    if (rt != NULL && !nabu_interp_heap_box(r, &k, &bits)) {
        nabu_interp_method_t *t = nabu_interp_resolve_in_hierarchy(rt, name, desc, 0);
        if (t != NULL && (t->code != NULL || (t->is_native && strcmp(t->class_name, "java/lang/Number") != 0))) { frame->result = nabu_interp_invoke(t, args, nargs); frame->has_result = 1; return; }
    }
    unbox_convert(frame, args, nargs, 'I', to);
}
static void native_number_intValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "intValue", "()I", 'I'); }
static void native_number_longValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "longValue", "()J", 'J'); }
static void native_number_floatValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "floatValue", "()F", 'F'); }
static void native_number_byteValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "byteValue", "()B", 'I'); if (frame->has_result) frame->result = (void *)(intptr_t)(int8_t)(intptr_t)frame->result; }
static void native_number_shortValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "shortValue", "()S", 'I'); if (frame->has_result) frame->result = (void *)(intptr_t)(int16_t)(intptr_t)frame->result; }
static void native_number_doubleValue(nabu_interp_frame_t *frame, void **args, int nargs) { number_xvalue(frame, args, nargs, "doubleValue", "()D", 'D'); }
UNBOX_NATIVE(native_int_to_int, 'I', 'I')
static void native_int_to_byte(nabu_interp_frame_t *frame, void **args, int nargs) { unbox_convert(frame, args, nargs, 'I', 'I'); frame->result = (void *)(intptr_t)(int8_t)(intptr_t)frame->result; }
static void native_int_to_short(nabu_interp_frame_t *frame, void **args, int nargs) { unbox_convert(frame, args, nargs, 'I', 'I'); frame->result = (void *)(intptr_t)(int16_t)(intptr_t)frame->result; }
UNBOX_NATIVE(native_int_to_long, 'I', 'J')
UNBOX_NATIVE(native_int_to_float, 'I', 'F')
UNBOX_NATIVE(native_int_to_double, 'I', 'D')
UNBOX_NATIVE(native_long_to_int, 'J', 'I')
UNBOX_NATIVE(native_long_to_long, 'J', 'J')
UNBOX_NATIVE(native_long_to_float, 'J', 'F')
UNBOX_NATIVE(native_long_to_double, 'J', 'D')
UNBOX_NATIVE(native_double_to_int, 'D', 'I')
UNBOX_NATIVE(native_double_to_long, 'D', 'J')
UNBOX_NATIVE(native_double_to_float, 'D', 'F')
UNBOX_NATIVE(native_double_to_double, 'D', 'D')
UNBOX_NATIVE(native_float_to_int, 'F', 'I')
UNBOX_NATIVE(native_float_to_long, 'F', 'J')
UNBOX_NATIVE(native_float_to_float, 'F', 'F')
UNBOX_NATIVE(native_float_to_double, 'F', 'D')

static void native_int_sum(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, (int)((nargs > 0 ? (int)(intptr_t)args[0] : 0) + (nargs > 1 ? (int)(intptr_t)args[1] : 0))); }
static void native_int_max(nabu_interp_frame_t *frame, void **args, int nargs) { int a = nargs > 0 ? (int)(intptr_t)args[0] : 0, b = nargs > 1 ? (int)(intptr_t)args[1] : 0; NATIVE_RET_INT(frame, a > b ? a : b); }
static void native_int_min(nabu_interp_frame_t *frame, void **args, int nargs) { int a = nargs > 0 ? (int)(intptr_t)args[0] : 0, b = nargs > 1 ? (int)(intptr_t)args[1] : 0; NATIVE_RET_INT(frame, a < b ? a : b); }
static void native_long_sum(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)((nargs > 0 ? (int64_t)(intptr_t)args[0] : 0) + (nargs > 1 ? (int64_t)(intptr_t)args[1] : 0)); frame->has_result = 1; }
static void native_double_sum(nabu_interp_frame_t *frame, void **args, int nargs) { ret_double(frame, arg_double(args, 0, nargs) + arg_double(args, 1, nargs)); }
/* ---- equals, hashCode, toString and compareTo of boxed values ---- */

/* The number a boxed value stands for: its kind ('I' integral, 'J', 'D', 'F') and bits; 0 when it is none. */
static int number_of(void *v, char *kind, int64_t *bits) {
    if (v == NULL) return 0;
    if (nabu_interp_heap_box(v, kind, bits)) return 1;
    int k = nabu_box_kind(v);
    if (k == 3) { *kind = 'I'; *bits = 0; return 1; }
    if (k >= 4) { *kind = 'I'; *bits = (int64_t)(intptr_t)nabu_unbox(v); return 1; }
    if (k) return 0;
    if (plain_value(v)) { *kind = 'I'; *bits = (int64_t)(intptr_t)v; return 1; }
    return 0;
}

static int numbers_equal(void *a, void *b) {
    char ka, kb; int64_t ba, bb;
    if (nabu_box_same(a, b)) return 1;   /* Characters and Booleans too, which are no numbers */
    if (!number_of(a, &ka, &ba) || !number_of(b, &kb, &bb)) return 0;
    int fa = ka == 'D' || ka == 'F', fb = kb == 'D' || kb == 'F';
    return fa == fb && (!fa || ka == kb) && (fa || (ka == 'J') == (kb == 'J')) && ba == bb;   /* a Long equals only a Long, an Integer only an Integer */
}

/* Byte.compareTo and Short.compareTo are the difference of the values */
static void native_short_compareTo(nabu_interp_frame_t *frame, void **args, int nargs) {
    int x = nargs > 0 ? (int)(intptr_t)nabu_unbox(args[0]) : 0, y = nargs > 1 ? (int)(intptr_t)nabu_unbox(args[1]) : 0;
    NATIVE_RET_INT(frame, x - y);
}
static void native_number_equals(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a = nargs > 0 ? args[0] : NULL, *b = nargs > 1 ? args[1] : NULL;
    NATIVE_RET_INT(frame, a == b || numbers_equal(a, b));
}
static void native_number_hashCode(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, nabu_interp_hash_code(nargs > 0 ? args[0] : NULL)); }
static void native_number_toString(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = nabu_interp_object_to_string(nargs > 0 ? args[0] : NULL); frame->has_result = 1; }
static void native_tagged_equals(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, nargs > 1 && (args[0] == args[1] || nabu_box_same(args[0], args[1]))); }
static void native_tagged_hashCode(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, nabu_interp_hash_code(nargs > 0 ? args[0] : NULL)); }

/* Comparison of two boxed numbers (Double.compare semantics for the floating point kinds). */
static int compare_numbers(void *a, void *b, int *result) {
    char ka, kb; int64_t ba, bb;
    if (!number_of(a, &ka, &ba) || !number_of(b, &kb, &bb)) return 0;
    if (ka == 'D' || ka == 'F' || kb == 'D' || kb == 'F') {
        double x, y;
        if (ka == 'D') memcpy(&x, &ba, sizeof x); else if (ka == 'F') { int32_t t = (int32_t)ba; float f; memcpy(&f, &t, sizeof f); x = f; } else x = (double)ba;
        if (kb == 'D') memcpy(&y, &bb, sizeof y); else if (kb == 'F') { int32_t t = (int32_t)bb; float f; memcpy(&f, &t, sizeof f); y = f; } else y = (double)bb;
        *result = x < y ? -1 : (x > y ? 1 : (x == y ? 0 : (x != x ? (y != y ? 0 : 1) : -1)));
    } else *result = ba < bb ? -1 : (ba > bb ? 1 : 0);
    return 1;
}
static void native_double_compare(nabu_interp_frame_t *frame, void **args, int nargs) {
    double x = arg_double(args, 0, nargs), y = arg_double(args, 1, nargs);
    int r;
    if (x < y) r = -1; else if (x > y) r = 1;
    else {   /* equal, or a NaN: -0.0 is below 0.0, NaN is above everything */
        int64_t bx, by; if (x != x) x = NAN; if (y != y) y = NAN;
        memcpy(&bx, &x, sizeof bx); memcpy(&by, &y, sizeof by);
        r = bx == by ? 0 : (bx < by ? -1 : 1);
    }
    NATIVE_RET_INT(frame, r);
}

static void native_string_lastChars(nabu_interp_frame_t *frame, void **args, int nargs) {   /* isBlank */
    const char *s = arg_cstr(args, 0, nargs);
    int blank = 1;
    const unsigned char *p = (const unsigned char *)s;
    while (*p) { int cp; int k = u8_decode(p, &cp); if (!cp_is_space(cp)) { blank = 0; break; } p += k; }
    NATIVE_RET_INT(frame, blank);
}


/* ---- Strings and arrays: a String is a C string (a byte per char), a char[] has a 2 byte element, a byte[] one ---- */
static void *str_new_array(int n, int esize) {
    void *arr = interp_array_alloc(8 + (size_t)(n > 0 ? n : 0) * (size_t)esize + 1, esize >= 8);   /* 8 bytes: references (or long, double) */
    *(int *)arr = n; ((int *)arr)[1] = esize;
    nabu_interp_tag_array(arr, esize == 1 ? "[B" : esize == 2 ? "[C" : esize == 4 ? "[I" : "[Ljava/lang/String;");   /* its callers: bytes, chars, int codes, lines */
    return arr;
}
static char *str_from_chars(void *arr, int from, int count) {   /* a char[] of UTF-16 units, as UTF-8 */
    int len = arr != NULL ? *(int *)arr : 0;
    if (from < 0) from = 0;
    if (count < 0 || from + count > len) count = len - from;
    if (count < 0) count = 0;
    return u8_from((const uint16_t *)((char *)arr + 8), from, from + count);
}
/* The charset of a getBytes/new String call: a name (String) or a Charset object. 0 UTF-8 (also the default and any other name), 1 ISO-8859-1, 2 US-ASCII. */
static int charset_kind(void *cs) {
    if (cs == NULL) return 0;
    const char *n = NULL;
    const char *tn = nabu_compiled_type_name(cs);
    if (tn == NULL) n = (const char *)cs;   /* a String */
    else { void *a[1] = { cs }; n = (const char *)nabu_interp_invoke_by_name("java/nio/charset/Charset", "name", "()Ljava/lang/String;", a, 1); }
    if (n == NULL) return 0;
    char u[32]; size_t i = 0; for (; n[i] && i < sizeof u - 1; i++) u[i] = (char)toupper((unsigned char)n[i]); u[i] = 0;
    if (!strcmp(u, "ISO-8859-1") || !strcmp(u, "ISO8859_1") || !strcmp(u, "LATIN1") || !strcmp(u, "ISO_8859_1") || !strcmp(u, "L1")) return 1;
    if (!strcmp(u, "US-ASCII") || !strcmp(u, "ASCII")) return 2;
    if (!strcmp(u, "WINDOWS-1252") || !strcmp(u, "CP1252")) return 9;
    if (!strcmp(u, "UTF-16") || !strcmp(u, "UTF16")) return 3;
    if (!strcmp(u, "UTF-16BE") || !strcmp(u, "UNICODEBIGUNMARKED")) return 4;
    if (!strcmp(u, "UTF-16LE") || !strcmp(u, "UNICODELITTLEUNMARKED")) return 5;
    if (!strcmp(u, "UTF-32") || !strcmp(u, "UTF32") || !strcmp(u, "UTF_32")) return 6;
    if (!strcmp(u, "UTF-32BE") || !strcmp(u, "UTF_32BE")) return 7;
    if (!strcmp(u, "UTF-32LE") || !strcmp(u, "UTF_32LE")) return 8;
    return 0;
}
/* windows-1252: 0x80..0x9F are the characters of this table (0 for the undefined ones), the rest is Latin-1 */
static const unsigned short cp1252_hi[32] = { 0x20AC, 0, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021, 0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0, 0x017D, 0,
                                              0, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014, 0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0, 0x017E, 0x0178 };
static int cp1252_char(int b) { if (b >= 0x80 && b < 0xA0) return cp1252_hi[b - 0x80] != 0 ? cp1252_hi[b - 0x80] : 0xFFFD; return b; }
static int cp1252_byte(int c) {   /* the byte of a char, or -1 */
    if (c < 0x80 || (c >= 0xA0 && c < 0x100)) return c;
    for (int i = 0; i < 32; i++) if (cp1252_hi[i] == c && c != 0) return 0x80 + i;
    return -1;
}
static int str_decode_malformed;   /* set by str_from_bytes_cs when it had to put U+FFFD for bytes (the NoRepl variants throw then) */
static char *str_from_bytes_cs(void *arr, int from, int count, int kind) {
    str_decode_malformed = 0;
    int len = arr != NULL ? *(int *)arr : 0;
    if (from < 0) from = 0;
    if (count < 0 || from + count > len) count = len - from;
    if (count < 0) count = 0;
    const unsigned char *b = (const unsigned char *)arr + 8 + from;
    if (kind >= 6 && kind <= 8) {   /* UTF-32: a code point per four bytes; "UTF-32" takes the order from a byte order mark (big endian without one) */
        int le = kind == 8, start = 0;
        if (kind == 6 && count >= 4) { if (!b[0] && !b[1] && b[2] == 0xFE && b[3] == 0xFF) start = 4; else if (b[0] == 0xFF && b[1] == 0xFE && !b[2] && !b[3]) { start = 4; le = 1; } }
        char *t = (char *)malloc((size_t)count + 8);
        int w = 0, i = start;
        for (; i + 4 <= count; i += 4) {
            uint32_t v = le ? (uint32_t)b[i] | (uint32_t)b[i + 1] << 8 | (uint32_t)b[i + 2] << 16 | (uint32_t)b[i + 3] << 24
                            : (uint32_t)b[i] << 24 | (uint32_t)b[i + 1] << 16 | (uint32_t)b[i + 2] << 8 | (uint32_t)b[i + 3];
            w += u8_put(v <= 0x10FFFF && (v < 0xD800 || v > 0xDFFF) ? (int)v : 0xFFFD, t + w);
        }
        if (i < count) w += u8_put(0xFFFD, t + w);
        t[w] = 0;
        return t;
    }
    if (kind >= 3 && kind <= 5) {   /* UTF-16: the units, with a byte order mark deciding the order of "UTF-16" (big endian without one) */
        int le = kind == 5, start = 0;
        if (kind == 3 && count >= 2) { if (b[0] == 0xFE && b[1] == 0xFF) start = 2; else if (b[0] == 0xFF && b[1] == 0xFE) { start = 2; le = 1; } }
        int n = (count - start) / 2;
        uint16_t *u = (uint16_t *)malloc(sizeof(uint16_t) * (size_t)(n > 0 ? n : 1));
        for (int i = 0; i < n; i++) u[i] = le ? (uint16_t)(b[start + 2 * i] | (b[start + 2 * i + 1] << 8)) : (uint16_t)((b[start + 2 * i] << 8) | b[start + 2 * i + 1]);
        char *t = u8_from(u, 0, n);
        free(u);
        return t;
    }
    char *r = (char *)malloc((size_t)count * 3 + 1);
    int w = 0;
    if (kind == 0) {   /* UTF-8: a malformed sequence is one U+FFFD (as the JDK does), the char 0 is two bytes (a C string has no zero byte) */
        for (int i = 0; i < count; ) {
            int c = b[i];
            if (c == 0) { w += u8_put(0, r + w); i++; continue; }
            if (c < 0x80) { r[w++] = (char)c; i++; continue; }
            int need = 0, lo = 0x80, hi = 0xBF, cp = 0;
            if (c >= 0xC2 && c <= 0xDF) { need = 1; cp = c & 0x1F; }
            else if (c >= 0xE0 && c <= 0xEF) { need = 2; cp = c & 0x0F; if (c == 0xE0) lo = 0xA0; else if (c == 0xED) hi = 0x9F; }
            else if (c >= 0xF0 && c <= 0xF4) { need = 3; cp = c & 0x07; if (c == 0xF0) lo = 0x90; else if (c == 0xF4) hi = 0x8F; }
            else { w += u8_put(0xFFFD, r + w); i++; str_decode_malformed = 1; continue; }
            int j = 1;
            for (; j <= need; j++) {
                if (i + j >= count) break;
                int d = b[i + j];
                if (d < (j == 1 ? lo : 0x80) || d > (j == 1 ? hi : 0xBF)) break;
                cp = (cp << 6) | (d & 0x3F);
            }
            if (j > need) { w += u8_put(cp, r + w); i += need + 1; }
            else { w += u8_put(0xFFFD, r + w); i += j; str_decode_malformed = 1; }
        }
        r[w] = 0;
        return r;
    }
    for (int i = 0; i < count; i++) {
        if (kind == 1) w += u8_put(b[i], r + w);
        else if (kind == 9) w += u8_put(cp1252_char(b[i]), r + w);
        else { w += u8_put(b[i] < 0x80 ? b[i] : 0xFFFD, r + w); if (b[i] >= 0x80) str_decode_malformed = 1; }
    }
    r[w] = 0;
    return r;
}
static char *str_from_bytes(void *arr, int from, int count) { return str_from_bytes_cs(arr, from, count, 0); }
#define STR_RESULT(frame, p) do { (frame)->result = (void *)(p); (frame)->has_result = 1; } while (0)
/* new String(...): the natives return the new string; the invokespecial of the interpreter puts it where the placeholder object was. */
static void native_string_init_empty(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; STR_RESULT(frame, strdup("")); }
static void native_string_init_str(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, strdup(nargs > 1 && args[1] != NULL ? (const char *)args[1] : "")); }
static void native_string_init_chars(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_from_chars(nargs > 1 ? args[1] : NULL, 0, -1)); }
static void native_string_init_chars_range(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_from_chars(nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : -1)); }
static void native_string_init_bytes(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_from_bytes_cs(nargs > 1 ? args[1] : NULL, 0, -1, nargs > 2 ? charset_kind(args[2]) : 0)); }
static void native_string_init_bytes_range(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_from_bytes_cs(nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : -1, nargs > 4 ? charset_kind(args[4]) : 0)); }
/* The JDK-internal static factories (DataInputStream.readUTF, ...): a String here is a UTF-8 C string, not a byte[] plus coder. */
/* The NoRepl variants do not replace malformed bytes: Files.readString throws a MalformedInputException, the zip names an IllegalArgumentException. */
static void native_string_newNoRepl(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *r = str_from_bytes_cs(nargs > 0 ? args[0] : NULL, 0, -1, nargs > 1 ? charset_kind(args[1]) : 0);
    if (str_decode_malformed) { free(r); nabu_interp_throw_msg("java/nio/charset/MalformedInputException", "java/io/IOException", "Input length = 1"); frame->has_result = 0; return; }
    STR_RESULT(frame, r);
}
static void native_string_newUTF8NoRepl(nabu_interp_frame_t *frame, void **args, int nargs) {
    char *r = str_from_bytes_cs(nargs > 0 ? args[0] : NULL, nargs > 1 ? (int)(intptr_t)args[1] : 0, nargs > 2 ? (int)(intptr_t)args[2] : -1, 0);
    if (str_decode_malformed) { free(r); nabu_interp_throw_msg("java/lang/IllegalArgumentException", "java/lang/RuntimeException", "malformed input"); frame->has_result = 0; return; }
    STR_RESULT(frame, r);
}
/* The deprecated String(byte[] ascii, int hibyte, int offset, int count) and String(byte[] ascii, int hibyte): used by Base64.encodeToString */
static void native_string_init_hibyte4(nabu_interp_frame_t *frame, void **args, int nargs) {
    int hi = nargs > 2 ? ((int)(intptr_t)args[2] & 0xff) : 0;
    STR_RESULT(frame, str_from_bytes_cs(nargs > 1 ? args[1] : NULL, nargs > 3 ? (int)(intptr_t)args[3] : 0, nargs > 4 ? (int)(intptr_t)args[4] : -1, hi == 0 ? 1 : 1));
}
static void native_string_init_hibyte2(nabu_interp_frame_t *frame, void **args, int nargs) {
    STR_RESULT(frame, str_from_bytes_cs(nargs > 1 ? args[1] : NULL, 0, -1, 1));
}
/* The internal representation the JDK classes read (String.value(), coder(), isLatin1()): a byte[] of Latin-1 when every char fits,
 * else UTF-16 in little endian. A String here is a UTF-8 C string, so the array is made on demand. */
static int str_is_latin1(const char *s) {
    if (u8_ascii(s)) return 1;
    int n; uint16_t *u = u16_from(s, &n); int r = 1;
    for (int i = 0; i < n; i++) if (u[i] > 0xff) { r = 0; break; }
    free(u); return r;
}
static void native_string_isLatin1(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, nargs > 0 && args[0] != NULL ? str_is_latin1((const char *)args[0]) : 1); }
static void native_string_coder(nabu_interp_frame_t *frame, void **args, int nargs) { NATIVE_RET_INT(frame, nargs > 0 && args[0] != NULL ? !str_is_latin1((const char *)args[0]) : 0); }
static void native_string_value(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int n; uint16_t *u = u16_from(s, &n); int lat = 1;
    for (int i = 0; i < n; i++) if (u[i] > 0xff) { lat = 0; break; }
    void *arr = str_new_array(lat ? n : 2 * n, 1);
    if (lat) { for (int i = 0; i < n; i++) ((unsigned char *)arr + 8)[i] = (unsigned char)u[i]; }
    else { for (int i = 0; i < n; i++) { ((unsigned char *)arr + 8)[2 * i] = (unsigned char)(u[i] & 0xff); ((unsigned char *)arr + 8)[2 * i + 1] = (unsigned char)(u[i] >> 8); } }
    free(u);
    STR_RESULT(frame, arr);
}
/* StringCoding.countNonZeroAscii(String): the number of leading chars that are 1..127 */
static void native_stringcoding_countNonZeroAscii(nabu_interp_frame_t *frame, void **args, int nargs) {
    const unsigned char *p = nargs > 0 && args[0] != NULL ? (const unsigned char *)args[0] : (const unsigned char *)"";
    int n = 0; while (p[n] != 0 && p[n] < 0x80) n++;
    NATIVE_RET_INT(frame, n);
}
/* new String(int[] codePoints, int offset, int count) */
static void native_string_init_codepoints(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *arr = nargs > 1 ? args[1] : NULL;
    int len = arr != NULL ? *(int *)arr : 0, off = nargs > 2 ? (int)(intptr_t)args[2] : 0, cnt = nargs > 3 ? (int)(intptr_t)args[3] : len;
    if (off < 0 || cnt < 0 || off + cnt > len) { nabu_interp_throw_msg("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", "offset/count out of range"); frame->has_result = 0; return; }
    char *r = (char *)malloc((size_t)cnt * 4 + 1); int w = 0;
    for (int i = 0; i < cnt; i++) w += u8_put(((int *)((char *)arr + 8))[off + i], r + w);
    r[w] = 0;
    STR_RESULT(frame, r);
}
static void native_string_valueOf_chars(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_from_chars(nargs > 0 ? args[0] : NULL, 0, -1)); }
static void native_string_toCharArray(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    if (!u8_ascii(s)) {
        int n; uint16_t *u = u16_from(s, &n); void *arr = str_new_array(n, 2);
        memcpy((char *)arr + 8, u, sizeof(uint16_t) * (size_t)n); free(u); STR_RESULT(frame, arr); return;
    }
    int n = (int)strlen(s);
    void *arr = str_new_array(n, 2);
    for (int i = 0; i < n; i++) ((unsigned short *)((char *)arr + 8))[i] = (unsigned char)s[i];
    STR_RESULT(frame, arr);
}
/* String.getBytes(int srcBegin, int srcEnd, byte[] dst, int dstBegin) (deprecated): the low 8 bits of each char */
static void native_string_getBytes_range(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int b = nargs > 1 ? (int)(intptr_t)args[1] : 0, e = nargs > 2 ? (int)(intptr_t)args[2] : 0, db = nargs > 4 ? (int)(intptr_t)args[4] : 0;
    void *dst = nargs > 3 ? args[3] : NULL;
    int n; uint16_t *u = u16_from(s, &n);
    frame->has_result = 0;
    if (b < 0 || b > e || e > n) { free(u); nabu_interp_throw_msg("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", "begin out of range"); return; }
    if (dst == NULL || db < 0 || db + (e - b) > *(int *)dst) { free(u); nabu_interp_throw_msg("java/lang/ArrayIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException", "dstBegin out of range"); return; }
    for (int i = b; i < e; i++) ((signed char *)((char *)dst + 8))[db + i - b] = (signed char)(u[i] & 0xff);
    free(u);
}
static void native_string_indexOf_char_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int ch = nargs > 1 ? (int)(intptr_t)args[1] : 0, from = nargs > 2 ? (int)(intptr_t)args[2] : 0, r = -1;
    if (from < 0) from = 0;
    if (!u8_ascii(s)) { int n; uint16_t *u = u16_from(s, &n); uint16_t t[2]; r = u16_index_of(u, n, t, cp_units(ch, t), from); free(u); STR_RESULT(frame, (void *)(intptr_t)r); return; }
    int n = (int)strlen(s);
    for (int i = from; i < n && ch >= 0 && ch < 128; i++) if ((unsigned char)s[i] == ch) { r = i; break; }
    STR_RESULT(frame, (void *)(intptr_t)r);
}
static void native_string_indexOf_str_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    const char *t = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    int from = nargs > 2 ? (int)(intptr_t)args[2] : 0;
    if (from < 0) from = 0;
    if (!u8_ascii(s)) { int n, tn; uint16_t *u = u16_from(s, &n), *tu = u16_from(t, &tn); int r = u16_index_of(u, n, tu, tn, from); free(u); free(tu); STR_RESULT(frame, (void *)(intptr_t)r); return; }
    int n = (int)strlen(s);
    const char *f = from <= n ? strstr(s + from, t) : NULL;
    STR_RESULT(frame, (void *)(intptr_t)(f != NULL ? (int)(f - s) : -1));
}
static void native_string_lastIndexOf_char_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int ch = nargs > 1 ? (int)(intptr_t)args[1] : 0, from = nargs > 2 ? (int)(intptr_t)args[2] : 0, r = -1;
    if (!u8_ascii(s)) { int n; uint16_t *u = u16_from(s, &n); uint16_t t[2]; r = u16_last_index_of(u, n, t, cp_units(ch, t), from); free(u); STR_RESULT(frame, (void *)(intptr_t)r); return; }
    int n = (int)strlen(s);
    if (from >= n) from = n - 1;
    for (int i = from; i >= 0; i--) if ((unsigned char)s[i] == ch) { r = i; break; }
    STR_RESULT(frame, (void *)(intptr_t)r);
}
static void native_string_lastIndexOf_str_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    const char *t = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    int from = nargs > 2 ? (int)(intptr_t)args[2] : 0, r = -1;
    if (!u8_ascii(s) || !u8_ascii(t)) { int n, tn; uint16_t *u = u16_from(s, &n), *tu = u16_from(t, &tn); r = u16_last_index_of(u, n, tu, tn, from); free(u); free(tu); STR_RESULT(frame, (void *)(intptr_t)r); return; }
    int n = (int)strlen(s), tl = (int)strlen(t);
    if (from > n - tl) from = n - tl;
    for (int i = from; i >= 0; i--) if (strncmp(s + i, t, (size_t)tl) == 0) { r = i; break; }
    STR_RESULT(frame, (void *)(intptr_t)r);
}
static void native_string_startsWith_from(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    const char *t = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    int from = nargs > 2 ? (int)(intptr_t)args[2] : 0, n = (int)strlen(s);
    if (!u8_ascii(s)) {   /* the offset counts UTF-16 units */
        int un; uint16_t *u = u16_from(s, &un); int tn; uint16_t *tu = u16_from(t, &tn);
        int ok = from >= 0 && from <= un - tn + 0 && memcmp(u + from, tu, sizeof(uint16_t) * (size_t)tn) == 0;
        if (from < 0 || from > un) ok = 0;
        free(u); free(tu);
        STR_RESULT(frame, (void *)(intptr_t)ok); return;
    }
    STR_RESULT(frame, (void *)(intptr_t)(from >= 0 && from <= n && strncmp(s + from, t, strlen(t)) == 0));
}
static void native_string_getChars(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (srcBegin, srcEnd, char[] dst, dstBegin) */
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int n, sb = (int)(intptr_t)args[1], se = (int)(intptr_t)args[2], db = (int)(intptr_t)args[4];
    uint16_t *u = u16_from(s, &n);
    void *dst = args[3];
    if (sb < 0 || sb > se || se > n) { free(u); nabu_interp_throw("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"); frame->has_result = 0; return; }
    if (dst == NULL || db < 0 || db + (se - sb) > *(int *)dst) { free(u); nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"); frame->has_result = 0; return; }
    for (int i = sb; i < se; i++) ((unsigned short *)((char *)dst + 8))[db + i - sb] = u[i];
    free(u);
    frame->has_result = 0;
}
static void native_string_getBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int kind = nargs > 1 ? charset_kind(args[1]) : 0;
    if (kind == 0) {
        unsigned char *t = (unsigned char *)malloc(strlen(s) + 1);
        int n = (int)str_to_utf8(s, t);
        void *arr = str_new_array(n, 1);
        memcpy((char *)arr + 8, t, (size_t)n);
        free(t);
        STR_RESULT(frame, arr); return;
    }
    int n; uint16_t *u = u16_from(s, &n);
    if (kind == 9) {   /* windows-1252 */
        void *arr = str_new_array(n, 1);
        for (int i = 0; i < n; i++) { int b = cp1252_byte(u[i]); ((unsigned char *)arr + 8)[i] = (unsigned char)(b < 0 ? '?' : b); }
        free(u);
        STR_RESULT(frame, arr); return;
    }
    if (kind >= 6 && kind <= 8) {
        unsigned char *t = (unsigned char *)malloc((size_t)n * 4 + 1);
        int w = 0, le = kind == 8;
        for (int i = 0; i < n; i++) {
            uint32_t v = u[i];
            if (v >= 0xD800 && v < 0xDC00 && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) { v = 0x10000 + ((v - 0xD800) << 10) + (u[i + 1] - 0xDC00); i++; }
            else if (v >= 0xD800 && v < 0xE000) v = 0xFFFD;
            for (int k = 0; k < 4; k++) t[w++] = (unsigned char)(v >> (le ? 8 * k : 24 - 8 * k));
        }
        void *a32 = str_new_array(w, 1);
        memcpy((char *)a32 + 8, t, (size_t)w);
        free(t); free(u);
        STR_RESULT(frame, a32); return;
    }
    if (kind >= 3 && kind <= 5) {
        int bom = kind == 3, le = kind == 5;
        void *a16 = str_new_array(2 * n + (bom ? 2 : 0), 1);
        unsigned char *o = (unsigned char *)a16 + 8;
        if (bom) { *o++ = 0xFE; *o++ = 0xFF; }
        for (int i = 0; i < n; i++) {
            unsigned v = u[i];
            if (v >= 0xD800 && v < 0xDC00 && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) {   /* a pair: both units as they are */
                o[2 * i] = (unsigned char)(le ? v & 0xff : v >> 8); o[2 * i + 1] = (unsigned char)(le ? v >> 8 : v & 0xff); i++; v = u[i];
                o[2 * i] = (unsigned char)(le ? v & 0xff : v >> 8); o[2 * i + 1] = (unsigned char)(le ? v >> 8 : v & 0xff); continue;
            }
            if (v >= 0xD800 && v < 0xE000) v = 0xFFFD;   /* a lone surrogate */
            o[2 * i] = (unsigned char)(le ? v & 0xff : v >> 8); o[2 * i + 1] = (unsigned char)(le ? v >> 8 : v & 0xff);
        }
        free(u);
        STR_RESULT(frame, a16); return;
    }
    void *arr = str_new_array(n, 1);
    for (int i = 0; i < n; i++) ((unsigned char *)arr + 8)[i] = u[i] < (kind == 1 ? 0x100 : 0x80) ? (unsigned char)u[i] : '?';
    free(u);
    STR_RESULT(frame, arr);
}
/* strip() uses Character.isWhitespace, also for non-ASCII spaces: the code points are read from the UTF-8 at both ends. */
static char *str_strip(const char *s, int lead, int trail) {
    const unsigned char *b = (const unsigned char *)s, *e = b + strlen(s);
    while (lead && b < e) { int cp; int n = u8_decode(b, &cp); if (!cp_is_space(cp)) break; b += n; }
    while (trail && e > b) {
        const unsigned char *p = e - 1;
        while (p > b && (*p & 0xC0) == 0x80) p--;
        int cp; u8_decode(p, &cp);
        if (!cp_is_space(cp)) break;
        e = p;
    }
    char *r = (char *)malloc((size_t)(e - b) + 1); memcpy(r, b, (size_t)(e - b)); r[e - b] = 0;
    return r;
}
static void native_string_strip(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_strip(nargs > 0 && args[0] != NULL ? (const char *)args[0] : "", 1, 1)); }
static void native_string_stripLeading(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_strip(nargs > 0 && args[0] != NULL ? (const char *)args[0] : "", 1, 0)); }
static void native_string_stripTrailing(nabu_interp_frame_t *frame, void **args, int nargs) { STR_RESULT(frame, str_strip(nargs > 0 && args[0] != NULL ? (const char *)args[0] : "", 0, 1)); }
/* Code points of the interpreter's strings: its chars are bytes (see toCharArray). */
static void native_string_codePointBefore(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : ""; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0, n;
    uint16_t *u = u16_from(s, &n);
    if (i < 1 || i > n) { free(u); nabu_interp_throw("java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"); frame->has_result = 0; return; }
    int v = u[i - 1];
    if (v >= 0xDC00 && v < 0xE000 && i >= 2 && u[i - 2] >= 0xD800 && u[i - 2] < 0xDC00) v = 0x10000 + ((u[i - 2] - 0xD800) << 10) + (v - 0xDC00);
    free(u); STR_RESULT(frame, (void *)(intptr_t)v);
}
static void native_string_codePointCount(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : ""; int b = nargs > 1 ? (int)(intptr_t)args[1] : 0, e = nargs > 2 ? (int)(intptr_t)args[2] : 0, n;
    uint16_t *u = u16_from(s, &n);
    if (b < 0 || b > e || e > n) { free(u); nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    int c = 0;
    for (int i = b; i < e; i++) { c++; if (u[i] >= 0xD800 && u[i] < 0xDC00 && i + 1 < e && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) i++; }
    free(u); STR_RESULT(frame, (void *)(intptr_t)c);
}
static void native_string_offsetByCodePoints(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : ""; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0, o = nargs > 2 ? (int)(intptr_t)args[2] : 0, n;
    uint16_t *u = u16_from(s, &n);
    if (i < 0 || i > n) { free(u); nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    int x = i;
    for (; o > 0 && x < n; o--) { if (u[x] >= 0xD800 && u[x] < 0xDC00 && x + 1 < n && u[x + 1] >= 0xDC00 && u[x + 1] < 0xE000) x++; x++; }
    for (; o < 0 && x > 0; o++) { x--; if (u[x] >= 0xDC00 && u[x] < 0xE000 && x > 0 && u[x - 1] >= 0xD800 && u[x - 1] < 0xDC00) x--; }
    free(u);
    if (o != 0) { nabu_interp_throw("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"); frame->has_result = 0; return; }
    STR_RESULT(frame, (void *)(intptr_t)x);
}
static void native_string_compareToIgnoreCase(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "", *b = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    int la, lb; uint16_t *ua = u16_from(a, &la), *ub = u16_from(b, &lb);
    int n = la < lb ? la : lb;
    for (int i = 0; i < n; i++) {
        int x = cp_lower(cp_upper(ua[i])), y = cp_lower(cp_upper(ub[i]));
        if (x != y) { free(ua); free(ub); STR_RESULT(frame, (void *)(intptr_t)(x - y)); return; }
    }
    free(ua); free(ub);
    STR_RESULT(frame, (void *)(intptr_t)(la - lb));
}
/* JavaLangAccess.concat(prefix, value, suffix) (the JDK appends to byte arrays; a String here is a C string) */
static void native_jla_concat(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *pre = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "null";
    char *mid = nargs > 2 && args[2] != NULL ? nabu_interp_object_to_string(args[2]) : NULL;
    const char *suf = nargs > 3 && args[3] != NULL ? (const char *)args[3] : "null";
    const char *m = mid != NULL ? mid : "null";
    size_t n = strlen(pre) + strlen(m) + strlen(suf) + 1; char *r = (char *)malloc(n);
    snprintf(r, n, "%s%s%s", pre, m, suf);
    frame->result = (void *)nabu_interp_intern(r); free(r); frame->has_result = 1;
}
/* StringConcatHelper, static: the same concatenations for the JDK code that calls it directly (Class.descriptorString) */
static void native_sch_concat(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (prefix, value, suffix) */
    void *a[4] = { NULL, nargs > 0 ? args[0] : NULL, nargs > 1 ? args[1] : NULL, nargs > 2 ? args[2] : NULL };
    native_jla_concat(frame, a, 4);
}
static void native_sch_simpleConcat(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (first, second) */
    void *a[4] = { NULL, nargs > 0 ? args[0] : NULL, nargs > 1 ? args[1] : NULL, (void *)"" };
    if (a[1] != NULL) a[1] = (void *)nabu_interp_object_to_string(a[1]);
    native_jla_concat(frame, a, 4);
}
/* String.CASE_INSENSITIVE_ORDER: compare(this, a, b) */
static void native_string_cic_compare(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs < 3) { STR_RESULT(frame, (void *)(intptr_t)0); return; }
    native_string_compareToIgnoreCase(frame, args + 1, 2);
}
static void native_string_contentEquals(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    const char *b = nargs > 1 ? nabu_interp_object_to_string(args[1]) : "";
    STR_RESULT(frame, (void *)(intptr_t)(strcmp(a, b) == 0));
}
static void native_string_regionMatches(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (toffset, other, ooffset, len) and (ignoreCase, toffset, other, ooffset, len) */
    const char *a = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int ic = nargs > 5 ? ((intptr_t)args[1] & 0xffffffff) != 0 : 0, k = nargs > 5 ? 2 : 1;
    int to = (int)(intptr_t)args[k]; const char *b = args[k + 1] != NULL ? (const char *)args[k + 1] : ""; int oo = (int)(intptr_t)args[k + 2], len = (int)(intptr_t)args[k + 3];
    if (!u8_ascii(a) || !u8_ascii(b)) {   /* offsets and length count UTF-16 units */
        int la, lb; uint16_t *ua = u16_from(a, &la), *ub = u16_from(b, &lb); int ok2 = 1;
        if (oo < 0 || to < 0 || to > la - len || oo > lb - len) ok2 = 0;
        for (int i = 0; ok2 && i < len; i++) {
            int x = ua[to + i], y = ub[oo + i];
            if (ic) { x = cp_lower(cp_upper(x)); y = cp_lower(cp_upper(y)); }
            if (x != y) ok2 = 0;
        }
        free(ua); free(ub);
        STR_RESULT(frame, (void *)(intptr_t)ok2); return;
    }
    int la = (int)strlen(a), lb = (int)strlen(b), ok = 1;
    if (oo < 0 || to < 0 || to > la - len || oo > lb - len) ok = 0;
    for (int i = 0; ok && i < len; i++) {
        int x = (unsigned char)a[to + i], y = (unsigned char)b[oo + i];
        if (ic) { x = tolower(x); y = tolower(y); }
        if (x != y) ok = 0;
    }
    STR_RESULT(frame, (void *)(intptr_t)ok);
}
static void native_string_intern(nabu_interp_frame_t *frame, void **args, int nargs) {
    STR_RESULT(frame, (void *)nabu_interp_intern(nargs > 0 && args[0] != NULL ? (const char *)args[0] : ""));
}
static void native_string_indent(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : ""; int n = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    size_t cap = strlen(s) * 2 + 16 + (size_t)(n > 0 ? n : 0) * (strlen(s) + 1); char *out = (char *)malloc(cap); size_t w = 0;
    const char *p = s;
    while (*p) {
        const char *q = p; while (*q && *q != '\n' && *q != '\r') q++;
        const char *ls = p; size_t ll = (size_t)(q - p);
        if (n > 0) { for (int i = 0; i < n; i++) out[w++] = ' '; }
        else { int rm = -n; while (rm > 0 && ll > 0 && isspace((unsigned char)*ls)) { ls++; ll--; rm--; } }
        memcpy(out + w, ls, ll); w += ll; out[w++] = '\n';
        if (*q == '\r' && q[1] == '\n') q++;
        p = *q ? q + 1 : q;
    }
    out[w] = 0;
    STR_RESULT(frame, out);
}
static void native_string_stripIndent(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int min = -1; const char *p = s;
    int last_nl = s[0] != 0 && s[strlen(s) - 1] == '\n';
    while (*p) {   /* the smallest indentation of the lines that are not blank, and of a last line that is blank */
        const char *q = p; while (*q && *q != '\n') q++;
        int ind = 0; const char *r = p; while (r < q && isspace((unsigned char)*r)) { ind++; r++; }
        if (r < q || (*q == 0 && !last_nl) ) { if (min < 0 || ind < min) min = ind; }
        p = *q ? q + 1 : q;
    }
    if (last_nl && (min < 0 || 0 < min)) min = 0;
    if (min < 0) min = 0;
    size_t cap = strlen(s) + 2; char *out = (char *)malloc(cap); size_t w = 0; p = s;
    while (*p) {
        const char *q = p; while (*q && *q != '\n') q++;
        const char *ls = p; size_t ll = (size_t)(q - p); int sk = min;
        while (sk > 0 && ll > 0 && isspace((unsigned char)*ls)) { ls++; ll--; sk--; }
        while (ll > 0 && isspace((unsigned char)ls[ll - 1])) ll--;
        memcpy(out + w, ls, ll); w += ll;
        if (*q == '\n') out[w++] = '\n';
        p = *q ? q + 1 : q;
    }
    out[w] = 0;
    STR_RESULT(frame, out);
}
static void native_string_translateEscapes(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    char *out = (char *)malloc(strlen(s) + 1); size_t w = 0;
    for (const char *p = s; *p; p++) {
        if (*p != '\\' || !p[1]) { out[w++] = *p; continue; }
        p++;
        switch (*p) {
        case 'n': out[w++] = '\n'; break; case 't': out[w++] = '\t'; break; case 'r': out[w++] = '\r'; break; case 'b': out[w++] = '\b'; break;
        case 'f': out[w++] = '\f'; break; case 's': out[w++] = ' '; break; case '0': out[w++] = 0; break;
        case '\n': break;
        default: out[w++] = *p;
        }
    }
    out[w] = 0;
    STR_RESULT(frame, out);
}
static void native_string_transform(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a[1] = { args[0] };
    STR_RESULT(frame, nargs > 1 ? nabu_interp_call_functional(args[1], "apply", "(Ljava/lang/Object;)Ljava/lang/Object;", a, 1) : NULL);
}
/* BigDecimal.toString: the digits of intCompact (or of intVal when it is inflated), laid out as the JDK does (scientific notation when the
 * exponent is below -6 or the scale is negative). The JDK's own code writes bytes with Unsafe into a String's array, which a plain C string does not have. */
static void native_bigdecimal_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *self = nargs > 0 ? args[0] : NULL;
    int fc = nabu_interp_field_index("java/math/BigDecimal", "intCompact"), fv = nabu_interp_field_index("java/math/BigDecimal", "intVal"), fs = nabu_interp_field_index("java/math/BigDecimal", "scale");
    void **slots = (void **)((char *)self + sizeof(nabu_object));
    int64_t compact = (int64_t)(intptr_t)slots[fc]; int scale = (int)(intptr_t)slots[fs];
    char digits[512]; const char *dg;
    if (compact != INT64_MIN) { snprintf(digits, sizeof digits, "%lld", (long long)compact); dg = digits; }
    else {
        void *big = slots[fv]; char *t = NULL;
        nabu_interp_method_t *m = big != NULL ? nabu_interp_resolve_in_hierarchy(nabu_compiled_type_name(big), "toString", "()Ljava/lang/String;", 0) : NULL;
        if (m != NULL) { void *a[1] = { big }; t = (char *)nabu_interp_invoke(m, a, 1); }
        dg = t != NULL ? t : "0";
    }
    int neg = dg[0] == '-'; const char *coeff = dg + neg; int cl = (int)strlen(coeff);
    char *out = (char *)malloc((size_t)cl + 64); int w = 0;
    if (neg) out[w++] = '-';
    int64_t adjusted = -(int64_t)scale + (cl - 1);
    if (scale == 0) { memcpy(out + w, coeff, (size_t)cl); w += cl; }
    else if (scale > 0 && adjusted >= -6) {
        int pad = scale - cl;
        if (pad >= 0) { out[w++] = '0'; out[w++] = '.'; for (int i = 0; i < pad; i++) out[w++] = '0'; memcpy(out + w, coeff, (size_t)cl); w += cl; }
        else { memcpy(out + w, coeff, (size_t)(-pad)); w += -pad; out[w++] = '.'; memcpy(out + w, coeff - pad, (size_t)scale); w += scale; }
    } else {
        out[w++] = coeff[0];
        if (cl > 1) { out[w++] = '.'; memcpy(out + w, coeff + 1, (size_t)(cl - 1)); w += cl - 1; }
        if (adjusted != 0) { out[w++] = 'E'; if (adjusted > 0) out[w++] = '+'; w += snprintf(out + w, 24, "%lld", adjusted); }
    }
    out[w] = 0;
    frame->result = out; frame->has_result = 1;
}
/* BigDecimal.valueOf(double): new BigDecimal(Double.toString(v)); the JDK 25 code goes through FormattedFPDecimal and byte arrays of Strings. */
static void native_bigdecimal_valueOf_double(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    void *a[1] = { args[0] };
    void *str = nabu_interp_invoke_by_name("java/lang/Double", "toString", "(D)Ljava/lang/String;", a, 1);
    void *obj = nabu_interp_new_object("java/math/BigDecimal");
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy("java/math/BigDecimal", "<init>", "(Ljava/lang/String;)V", 0);
    if (obj != NULL && init != NULL) { void *ia[2] = { obj, str }; nabu_interp_invoke(init, ia, 2); }
    frame->result = obj; frame->has_result = 1;
}
/* chars(): an IntStream of the string's chars, built with Arrays.stream(int[]) */
static void native_string_chars(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int n = (int)strlen(s);
    void *arr;
    if (!u8_ascii(s)) {
        uint16_t *u = u16_from(s, &n); arr = str_new_array(n, 4);
        for (int i = 0; i < n; i++) ((int *)((char *)arr + 8))[i] = u[i];
        free(u);
    } else {
        arr = str_new_array(n, 4);
        for (int i = 0; i < n; i++) ((int *)((char *)arr + 8))[i] = (unsigned char)s[i];
    }
    void *a[1] = { arr };
    nabu_classfile_load_class("java/util/Arrays");
    STR_RESULT(frame, nabu_interp_invoke_by_name("java/util/Arrays", "stream", "([I)Ljava/util/stream/IntStream;", a, 1));
}
/* codePoints(): a surrogate pair is one element */
static void native_string_codePoints(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int n = (int)strlen(s), ascii = u8_ascii(s), count = 0;
    uint16_t *u = ascii ? NULL : u16_from(s, &n);
    int *cps = (int *)malloc(sizeof(int) * (size_t)(n > 0 ? n : 1));
    for (int i = 0; i < n; i++) {
        int c = ascii ? (unsigned char)s[i] : u[i];
        if (!ascii && c >= 0xD800 && c < 0xDC00 && i + 1 < n && u[i + 1] >= 0xDC00 && u[i + 1] < 0xE000) c = 0x10000 + ((c - 0xD800) << 10) + (u[++i] - 0xDC00);
        cps[count++] = c;
    }
    void *arr = str_new_array(count, 4);
    memcpy((char *)arr + 8, cps, sizeof(int) * (size_t)count);
    free(cps); free(u);
    void *a[1] = { arr };
    nabu_classfile_load_class("java/util/Arrays");
    STR_RESULT(frame, nabu_interp_invoke_by_name("java/util/Arrays", "stream", "([I)Ljava/util/stream/IntStream;", a, 1));
}
/* lines(): a Stream of the lines (separated by \n, \r or \r\n), built with Arrays.stream(Object[]) */
static void native_string_lines(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *s = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    int cap = 8, n = 0; char **parts = (char **)malloc(sizeof(char *) * (size_t)cap);
    const char *p = s;
    while (*p) {
        const char *q = p; while (*q && *q != '\n' && *q != '\r') q++;
        if (n >= cap) { cap *= 2; parts = (char **)realloc(parts, sizeof(char *) * (size_t)cap); }
        parts[n] = (char *)malloc((size_t)(q - p) + 1); memcpy(parts[n], p, (size_t)(q - p)); parts[n][q - p] = 0; n++;
        if (*q == '\r' && q[1] == '\n') q++;
        p = *q ? q + 1 : q;
    }
    void *arr = str_new_array(n, 8);
    for (int i = 0; i < n; i++) ((void **)((char *)arr + 8))[i] = parts[i];
    free(parts);
    void *a[1] = { arr };
    nabu_classfile_load_class("java/util/Arrays");
    STR_RESULT(frame, nabu_interp_invoke_by_name("java/util/Arrays", "stream", "([Ljava/lang/Object;)Ljava/util/stream/Stream;", a, 1));
}
static void native_sb_indexOf(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *t = nargs > 0 ? sb_get(args[0]) : NULL;
    const char *needle = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    const char *at = t != NULL ? strstr(t, needle) : NULL;
    NATIVE_RET_INT(frame, at != NULL ? u8_idx(t, (int)(at - t)) : -1);
}


/* ---- java.lang.reflect.Array: an array is its length (4 bytes), its element size (4 bytes) and the elements ---- */
static int array_esize_for(const char *comp) {
    if (comp == NULL) return 8;
    if (!strcmp(comp, "int") || !strcmp(comp, "float")) return 4;
    if (!strcmp(comp, "byte") || !strcmp(comp, "boolean")) return 1;
    if (!strcmp(comp, "short") || !strcmp(comp, "char")) return 2;
    return 8;
}
static void native_class_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getName(frame, args, nargs);
    char *nm = (char *)frame->result;
    if (nm == NULL) return;
    static const char *const prims[] = { "int", "long", "boolean", "byte", "short", "char", "float", "double", "void" };
    for (int i = 0; i < 9; i++) if (strcmp(nm, prims[i]) == 0) return;   /* int.class prints as int */
    char internal[300]; snprintf(internal, sizeof internal, "%s", nm); for (char *q = internal; *q; q++) if (*q == '.') *q = '/';
    nabu_hier_t *h = internal[0] != '[' ? hier_find(internal) : NULL;
    char *r = (char *)malloc(strlen(nm) + 12);
    sprintf(r, "%s%s", h != NULL && (h->access & 0x200) ? "interface " : "class ", nm);
    frame->result = r;
}
static void native_string_valueOf_char(nabu_interp_frame_t *frame, void **args, int nargs) {   /* String.valueOf(char), Character.toString(char) */
    char tmp[8]; int w = 0; sb_put_char(tmp, &w, nargs > 0 ? (unsigned)(intptr_t)args[0] & 0xffff : 0); tmp[w] = 0;
    frame->result = strdup(tmp); frame->has_result = 1;
}
static void native_string_valueOf_codepoint(nabu_interp_frame_t *frame, void **args, int nargs) {   /* Character.toString(int) */
    char tmp[8]; int cp = nargs > 0 ? (int)(intptr_t)args[0] : 0; int w = u8_put(cp, tmp); tmp[w] = 0;
    frame->result = strdup(tmp); frame->has_result = 1;
}
static void native_class_isPrimitive(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = class_handle_name(nargs > 0 ? args[0] : NULL);
    NATIVE_RET_INT(frame, cn != NULL && strchr(cn, '/') == NULL && strchr(cn, '.') == NULL && cn[0] != '['
        && (strcmp(cn, "int") == 0 || strcmp(cn, "long") == 0 || strcmp(cn, "boolean") == 0 || strcmp(cn, "double") == 0 || strcmp(cn, "float") == 0
            || strcmp(cn, "short") == 0 || strcmp(cn, "byte") == 0 || strcmp(cn, "char") == 0 || strcmp(cn, "void") == 0));
}
static void native_class_isArray(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = class_handle_name(nargs > 0 ? args[0] : NULL);
    NATIVE_RET_INT(frame, cn != NULL && cn[0] == '[');
}
/* "[I" has the component int, "[[I" int[], "[Ljava/lang/String;" String */
static void native_class_getComponentType(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = class_handle_name(nargs > 0 ? args[0] : NULL);
    frame->has_result = 1; frame->result = NULL;
    if (cn == NULL || cn[0] != '[') return;
    char comp[300];
    switch (cn[1]) {
        case 'I': snprintf(comp, sizeof comp, "int"); break;     case 'J': snprintf(comp, sizeof comp, "long"); break;
        case 'Z': snprintf(comp, sizeof comp, "boolean"); break; case 'B': snprintf(comp, sizeof comp, "byte"); break;
        case 'S': snprintf(comp, sizeof comp, "short"); break;   case 'C': snprintf(comp, sizeof comp, "char"); break;
        case 'F': snprintf(comp, sizeof comp, "float"); break;   case 'D': snprintf(comp, sizeof comp, "double"); break;
        case 'L': snprintf(comp, sizeof comp, "%s", cn + 2); { char *semi = strchr(comp, ';'); if (semi) *semi = 0; } break;
        default: snprintf(comp, sizeof comp, "%s", cn + 1); break;
    }
    for (char *q = comp; *q; q++) if (*q == '.') *q = '/';
    frame->result = make_class_object(comp);
}
static void native_current_pid(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
#ifdef _WIN32
    frame->result = (void *)(intptr_t)GetCurrentProcessId();
#else
    frame->result = (void *)(intptr_t)getpid();
#endif
    frame->has_result = 1;
}
/* java.beans.Introspector.decapitalize (java.desktop is not part of the interpreter's JDK classes) */
static void native_decapitalize(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *n = (args != NULL && args[0] != NULL) ? (const char *)args[0] : NULL;
    if (n == NULL || n[0] == 0) { frame->result = (void *)n; frame->has_result = 1; return; }
    char *r = strdup(n);
    if (!(r[1] != 0 && r[0] >= 'A' && r[0] <= 'Z' && r[1] >= 'A' && r[1] <= 'Z') && r[0] >= 'A' && r[0] <= 'Z') r[0] = (char)(r[0] + 32);
    frame->result = r; frame->has_result = 1;
}
static void native_class_getModifiers(nabu_interp_frame_t *frame, void **args, int nargs);
static void native_class_isInterface(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getModifiers(frame, args, nargs);
    frame->result = (void *)(intptr_t)((((int)(intptr_t)frame->result) & 0x200) != 0);
    frame->has_result = 1;
}
static void native_class_getModifiers(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *cn = class_handle_name(nargs > 0 ? args[0] : NULL);
    char internal[256]; internal[0] = 0;
    if (cn != NULL) { snprintf(internal, sizeof internal, "%s", cn); for (char *q = internal; *q; q++) if (*q == '.') *q = '/'; }
    nabu_hier_t *h = internal[0] ? hier_find(internal) : NULL;
    if (h == NULL && internal[0] && internal[0] != '[') { nabu_classfile_load_class(internal); h = hier_find(internal); }
    if (internal[0] == '[') { NATIVE_RET_INT(frame, 0x0411); return; }   /* public abstract final */
    NATIVE_RET_INT(frame, h != NULL ? (h->access & 0x761F) : 0);   /* public private protected static final interface abstract, and synthetic annotation enum (Class.isEnum, isAnnotation) */
}
/* The descriptor of the array class with this component ("int" gives "[I", "java.lang.String" gives "[Ljava/lang/String;"). */
static const char *array_desc_of_component(const char *comp) {
    static __thread char buf[300];
    if (comp == NULL) return "[Ljava/lang/Object;";
    static const struct { const char *n; const char *d; } prim[] = { {"int","[I"},{"long","[J"},{"boolean","[Z"},{"byte","[B"},{"short","[S"},{"char","[C"},{"float","[F"},{"double","[D"} };
    for (int i = 0; i < 8; i++) if (strcmp(comp, prim[i].n) == 0) return prim[i].d;
    if (comp[0] == '[') snprintf(buf, sizeof buf, "[%s", comp); else snprintf(buf, sizeof buf, "[L%s;", comp);
    for (char *q = buf; *q; q++) if (*q == '.') *q = '/';
    return buf;
}
static void native_array_newInstance(nabu_interp_frame_t *frame, void **args, int nargs) {
    int n = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    int esize = array_esize_for(class_handle_name(nargs > 0 ? args[0] : NULL));
    void *arr = interp_array_alloc(8 + (size_t)(n > 0 ? n : 0) * (size_t)esize + 1, esize >= 8);   /* 8 bytes: references (or long, double) */
    *(int *)arr = n; ((int *)arr)[1] = esize;
    nabu_interp_tag_array(arr, array_desc_of_component(class_handle_name(nargs > 0 ? args[0] : NULL)));
    frame->result = arr; frame->has_result = 1;
}
static void native_array_getLength(nabu_interp_frame_t *frame, void **args, int nargs) {
    NATIVE_RET_INT(frame, nargs > 0 && args[0] != NULL ? *(int *)args[0] : 0);
}
static int array_read(void *arr, int i) {
    int esize = ((int *)arr)[1] & 0xff; char *e = (char *)arr + 8;
    return esize == 1 ? ((signed char *)e)[i] : esize == 2 ? ((short *)e)[i] : esize == 4 ? ((int *)e)[i] : (int)((int64_t *)e)[i];
}
static void array_write(void *arr, int i, int v) {
    int esize = ((int *)arr)[1] & 0xff; char *e = (char *)arr + 8;
    if (esize == 1) ((char *)e)[i] = (char)v; else if (esize == 2) ((short *)e)[i] = (short)v; else if (esize == 4) ((int *)e)[i] = v; else ((int64_t *)e)[i] = v;
}
static void native_array_getInt(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *arr = nargs > 0 ? args[0] : NULL; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    if (i < 0 || i >= *(int *)arr) { nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException"); return; }
    NATIVE_RET_INT(frame, array_read(arr, i));
}
static void native_array_setInt(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *arr = nargs > 0 ? args[0] : NULL; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    if (i < 0 || i >= *(int *)arr) { nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException"); return; }
    array_write(arr, i, nargs > 2 ? (int)(intptr_t)args[2] : 0);
}
static void native_array_get(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *arr = nargs > 0 ? args[0] : NULL; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    if (i < 0 || i >= *(int *)arr) { nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException"); return; }
    const char *ad = nabu_interp_array_desc(arr);
    char ek = ad != NULL && ad[0] == '[' ? ad[1] : 0;
    char *el = (char *)arr + 8;
    switch (ek) {   /* a primitive element comes back boxed: Array.get(new boolean[1], 0) is a Boolean, whose getClass() Spring asks */
        case 'Z': frame->result = nabu_box_bool(((signed char *)el)[i] != 0); break;
        case 'B': frame->result = nabu_box_byte(((signed char *)el)[i]); break;
        case 'C': frame->result = nabu_box_char(((unsigned short *)el)[i]); break;
        case 'S': frame->result = nabu_box_short(((short *)el)[i]); break;
        case 'I': frame->result = nabu_interp_box_int(((int *)el)[i]); break;
        case 'J': frame->result = nabu_interp_box_long(((int64_t *)el)[i]); break;
        case 'F': frame->result = nabu_interp_box_float(((float *)el)[i]); break;
        case 'D': frame->result = nabu_interp_box_double(((double *)el)[i]); break;
        default: frame->result = (((int *)arr)[1] & 0xff) == 8 ? ((void **)el)[i] : (void *)(intptr_t)array_read(arr, i);
    }
    frame->has_result = 1;
}
static void native_array_set(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame;
    void *arr = nargs > 0 ? args[0] : NULL; int i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (arr == NULL) { nabu_interp_throw("java/lang/NullPointerException", "java/lang/RuntimeException"); return; }
    if (i < 0 || i >= *(int *)arr) { nabu_interp_throw("java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException"); return; }
    void *v = nargs > 2 ? args[2] : NULL;
    if ((((int *)arr)[1] & 0xff) == 8) ((void **)((char *)arr + 8))[i] = v; else array_write(arr, i, (int)(intptr_t)nabu_unbox(v));
}

/* ---- Runtime annotations (Class/Method/Field/Constructor.getAnnotation, getAnnotations, getParameterAnnotations) ----
 * The RuntimeVisibleAnnotations attributes are kept as bytes when a class is loaded and decoded on the ask: an annotation is a Proxy of its
 * interface whose handler (NabuAnnotationHandler) knows the element values; an element that is not given has the default of the annotation. */
typedef struct { nabu_cp *cp; unsigned char *bytes; unsigned len; } annot_rec_t;
typedef struct { char **keys; void **vals; size_t cap, n; } strmap_t;
static strmap_t annot_recs, annot_cache;
static void strmap_put(strmap_t *m, const char *key, void *val) {
    if ((m->n + 1) * 2 > m->cap) {
        size_t nc = m->cap ? m->cap * 2 : 4096; char **nk = (char **)calloc(nc, sizeof(char *)); void **nv = (void **)calloc(nc, sizeof(void *));
        for (size_t i = 0; i < m->cap; i++) if (m->keys[i]) { size_t k = name_hash(m->keys[i]) & (nc - 1); while (nk[k]) k = (k + 1) & (nc - 1); nk[k] = m->keys[i]; nv[k] = m->vals[i]; }
        free(m->keys); free(m->vals); m->keys = nk; m->vals = nv; m->cap = nc;
    }
    size_t k = name_hash(key) & (m->cap - 1);
    while (m->keys[k]) { if (strcmp(m->keys[k], key) == 0) { m->vals[k] = val; return; } k = (k + 1) & (m->cap - 1); }
    m->keys[k] = strdup(key); m->vals[k] = val; m->n++;
}
static void *strmap_get(const strmap_t *m, const char *key) {
    if (m->cap == 0) return NULL;
    for (size_t k = name_hash(key) & (m->cap - 1); m->keys[k]; k = (k + 1) & (m->cap - 1)) if (strcmp(m->keys[k], key) == 0) return m->vals[k];
    return NULL;
}
static void annot_store(const char *cls, const char *kind, const char *name, const char *desc, nabu_cp *cp, const unsigned char *bytes, unsigned len) {
    if (cls == NULL || name == NULL || desc == NULL) return;
    char key[1200]; snprintf(key, sizeof key, "%s|%s|%s|%s", cls, kind, name, desc);
    annot_rec_t *r = (annot_rec_t *)calloc(1, sizeof *r); r->cp = cp; r->bytes = (unsigned char *)malloc(len); memcpy(r->bytes, bytes, len); r->len = len;
    strmap_put(&annot_recs, key, r);
}
static annot_rec_t *annot_find(const char *cls, const char *kind, const char *name, const char *desc) {
    char key[1200]; snprintf(key, sizeof key, "%s|%s|%s|%s", cls, kind, name, desc);
    return (annot_rec_t *)strmap_get(&annot_recs, key);
}

/* ---- Annotation defaults (Method.getDefaultValue) ----
 * The AnnotationDefault attribute of an annotation method, kept as its bytes when the class is loaded, and decoded on the ask. */
typedef struct { char *cls; char *name; char *desc; nabu_cp *cp; unsigned char *bytes; unsigned len; } annot_default_t;
static annot_default_t **annot_defaults = NULL; static size_t annot_defaults_n = 0, annot_defaults_cap = 0;
static void annot_default_add(const char *cls, const char *name, const char *desc, nabu_cp *cp, const unsigned char *bytes, unsigned len) {
    if (annot_defaults_n >= annot_defaults_cap) { annot_defaults_cap = annot_defaults_cap ? annot_defaults_cap * 2 : 256; annot_defaults = (annot_default_t **)realloc(annot_defaults, annot_defaults_cap * sizeof *annot_defaults); }
    annot_default_t *e = (annot_default_t *)calloc(1, sizeof *e);
    e->cls = strdup(cls); e->name = strdup(name); e->desc = strdup(desc); e->cp = cp; e->bytes = (unsigned char *)malloc(len); memcpy(e->bytes, bytes, len); e->len = len;
    annot_defaults[annot_defaults_n++] = e;
}
static void *annot_make_instance(nabu_cp *cp, const unsigned char **pp);
static const unsigned char *annot_skip_value(const unsigned char *p);
static const unsigned char *annot_skip_annotation(const unsigned char *p) {
    int n = (int)rd_u2(p + 2); p += 4;
    for (int i = 0; i < n; i++) p = annot_skip_value(p + 2);
    return p;
}
static const unsigned char *annot_skip_value(const unsigned char *p) {
    switch (*p) {
        case 'e': return p + 5;
        case '@': return annot_skip_annotation(p + 1);
        case '[': { int n = (int)rd_u2(p + 1); p += 3; for (int i = 0; i < n; i++) p = annot_skip_value(p); return p; }
        default: return p + 3;
    }
}
/* Whether a RuntimeVisibleAnnotations attribute has the annotation of the given type descriptor (jdk.internal.vm.annotation.Hidden: the JVM leaves the method out of a stack trace). */
static int annot_has_type(nabu_cp *cp, const unsigned char *p, const char *desc) {
    int n = (int)rd_u2(p); p += 2;
    for (int i = 0; i < n; i++) {
        char *t = nabu_cp_utf8(cp, rd_u2(p));
        if (t != NULL && strcmp(t, desc) == 0) return 1;
        p = annot_skip_annotation(p);
    }
    return 0;
}
/* The Java value of an element_value; ret is the descriptor of what it is (the return type of the annotation method), for arrays. */
static void *annot_decode_value(nabu_cp *cp, const unsigned char **pp, const char *ret) {
    const unsigned char *p = *pp;
    int tag = *p; void *v = NULL;
    switch (tag) {
        case 'B': case 'C': case 'S': case 'Z': case 'I': case 'J': case 'F': case 'D': {
            int ci = (int)rd_u2(p + 1); *pp = p + 3;
            if (ci <= 0 || ci >= cp->count) return NULL;
            nabu_cp_entry *ce = &cp->entries[ci];
            switch (tag) {
                case 'B': return nabu_box_byte(ce->int_val);
                case 'C': return nabu_box_char(ce->int_val);
                case 'S': return nabu_box_short(ce->int_val);
                case 'Z': return nabu_box_bool(ce->int_val);
                case 'I': return nabu_interp_box_int(ce->int_val);
                case 'J': return nabu_interp_box_long(ce->long_val);
                case 'F': { float f; uint32_t b = (uint32_t)ce->int_val; memcpy(&f, &b, 4); return nabu_interp_box_float(f); }
                default: { double d; int64_t b = ce->long_val; memcpy(&d, &b, 8); return nabu_interp_box_double(d); }
            }
        }
        case 's': { char *u = nabu_cp_utf8(cp, (int)rd_u2(p + 1)); *pp = p + 3; return u != NULL ? (void *)nabu_interp_intern(u) : NULL; }
        case 'e': {
            char *td = nabu_cp_utf8(cp, (int)rd_u2(p + 1)), *cn = nabu_cp_utf8(cp, (int)rd_u2(p + 3));
            *pp = p + 5;
            if (td == NULL || cn == NULL || td[0] != 'L') return NULL;
            char cls[300]; snprintf(cls, sizeof cls, "%s", td + 1); char *sc = strchr(cls, ';'); if (sc) *sc = 0;
            return nabu_interp_get_static(cls, cn);
        }
        case 'c': { char *d = nabu_cp_utf8(cp, (int)rd_u2(p + 1)); *pp = p + 3; if (d == NULL) return NULL; const char *q = d; return desc_to_class(&q); }
        case '@': { const unsigned char *q = p + 1; void *an = annot_make_instance(cp, &q); *pp = q; return an; }
        case '[': {
            int n = (int)rd_u2(p + 1); p += 3;
            const char *comp = ret != NULL && ret[0] == '[' ? ret + 1 : "Ljava/lang/Object;";
            char cname[300];
            switch (comp[0]) {
                case 'I': snprintf(cname, sizeof cname, "int"); break; case 'J': snprintf(cname, sizeof cname, "long"); break;
                case 'Z': snprintf(cname, sizeof cname, "boolean"); break; case 'B': snprintf(cname, sizeof cname, "byte"); break;
                case 'S': snprintf(cname, sizeof cname, "short"); break; case 'C': snprintf(cname, sizeof cname, "char"); break;
                case 'F': snprintf(cname, sizeof cname, "float"); break; case 'D': snprintf(cname, sizeof cname, "double"); break;
                case 'L': { snprintf(cname, sizeof cname, "%s", comp + 1); char *sc = strchr(cname, ';'); if (sc) *sc = 0; break; }
                default: snprintf(cname, sizeof cname, "%s", comp);
            }
            int esize = array_esize_for(cname);
            void *arr = interp_array_alloc(8 + (size_t)(n > 0 ? n : 0) * (size_t)esize + 1, esize >= 8);   /* 8 bytes: references (or long, double) */
            *(int *)arr = n; ((int *)arr)[1] = esize;
            nabu_interp_tag_array(arr, array_desc_of_component(cname));
            for (int i = 0; i < n; i++) {
                void *ev = annot_decode_value(cp, &p, comp);
                if (esize == 8) ((void **)((char *)arr + 8))[i] = ev; else array_write(arr, i, (int)(intptr_t)nabu_unbox(ev));
            }
            *pp = p; return arr;
        }
    }
    (void)v;
    return NULL;
}
static void native_method_getDefaultValue(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = NULL; frame->has_result = 1;
    nabu_method_info_t *mi = nargs > 0 ? nabu_lookup_method_info(args[0]) : NULL;
    if (mi == NULL) return;
    for (size_t i = 0; i < annot_defaults_n; i++) {
        annot_default_t *e = annot_defaults[i];
        if (strcmp(e->cls, mi->cls) == 0 && strcmp(e->name, mi->name) == 0 && strcmp(e->desc, mi->desc) == 0) {
            const unsigned char *p = e->bytes; const char *rd = strchr(e->desc, ')');
            frame->result = annot_decode_value(e->cp, &p, rd != NULL ? rd + 1 : NULL);
            return;
        }
    }
}

static const char *annot_ret_desc(const char *iface, const char *name) {
    nabu_classfile_load_class(iface);
    nabu_interp_method_t *m = nabu_interp_find_method(iface, name, NULL);
    const char *rd = m != NULL && m->desc != NULL ? strchr(m->desc, ')') : NULL;
    return rd != NULL ? rd + 1 : NULL;
}
/* fields of a NabuAnnotationHandler: 0 interface name, 1 count, 2 names (char **), 3 values (void **) */
static void *annot_make_instance(nabu_cp *cp, const unsigned char **pp) {
    const unsigned char *p = *pp;
    char *td = nabu_cp_utf8(cp, (int)rd_u2(p)); int n = (int)rd_u2(p + 2); p += 4;
    char iface[300]; iface[0] = 0;
    if (td != NULL && td[0] == 'L') { snprintf(iface, sizeof iface, "%s", td + 1); char *sc = strchr(iface, ';'); if (sc) *sc = 0; }
    char **names = (char **)calloc((size_t)(n > 0 ? n : 1), sizeof(char *)); void **vals = (void **)calloc((size_t)(n > 0 ? n : 1), sizeof(void *));
    for (int i = 0; i < n; i++) {
        names[i] = nabu_cp_utf8(cp, (int)rd_u2(p)); p += 2;
        vals[i] = annot_decode_value(cp, &p, names[i] != NULL && iface[0] ? annot_ret_desc(iface, names[i]) : NULL);
    }
    *pp = p;
    if (!iface[0]) return NULL;
    if (nabu_classfile_load_class(iface) != 0) return NULL;   /* an annotation class that is not there (javax.annotation.processing.Generated, SOURCE retention) is not seen at run time, as on the JVM */
    nabu_type_info *hti = (nabu_type_info *)nabu_register_interpreted_type("NabuAnnotationHandler", "java/lang/Object", 0, NULL, NULL);
    void *h = interp_object_alloc(sizeof(nabu_object) + 4 * sizeof(void *)); ((nabu_object *)h)->type = hti;
    void **hf = (void **)((char *)h + sizeof(nabu_object));
    hf[0] = strdup(iface); hf[1] = (void *)(intptr_t)n; hf[2] = names; hf[3] = vals;
    void *px = interp_object_alloc(sizeof(nabu_object) + sizeof(void *));
    ((nabu_object *)px)->type = (nabu_type_info *)nabu_register_interpreted_type(iface, "java/lang/Object", 0, NULL, NULL);
    char **inames = (char **)malloc(sizeof(char *)); inames[0] = strdup(iface);
    proxy_register(px, h, inames, 1);
    return px;
}
static void native_annotation_invoke(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (handler, proxy, Method, Object[]) */
    frame->has_result = 1; frame->result = NULL;
    void **hf = nargs > 0 && args[0] != NULL ? (void **)((char *)args[0] + sizeof(nabu_object)) : NULL;
    int fi = nargs > 2 && args[2] != NULL ? nabu_interp_field_index("java/lang/reflect/Method", "name") : -1;
    const char *mn = fi >= 0 ? (const char *)((void **)((char *)args[2] + sizeof(nabu_object)))[fi] : NULL;
    if (hf == NULL || mn == NULL) return;
    const char *iface = (const char *)hf[0]; int n = (int)(intptr_t)hf[1]; char **names = (char **)hf[2]; void **vals = (void **)hf[3];
    if (strcmp(mn, "annotationType") == 0) { frame->result = make_class_object(iface); return; }
    if (strcmp(mn, "hashCode") == 0) { frame->result = (void *)(intptr_t)(int)(((uintptr_t)args[1] >> 4) & 0x7fffffff); return; }
    if (strcmp(mn, "equals") == 0) { frame->result = (void *)(intptr_t)(nargs > 3 && args[3] != NULL && *(int *)args[3] > 0 && ((void **)((char *)args[3] + 8))[0] == args[1]); return; }
    if (strcmp(mn, "toString") == 0) {
        char buf[2048]; size_t l = (size_t)snprintf(buf, sizeof buf, "@");
        for (const char *c = iface; *c && l < sizeof buf - 2; c++) buf[l++] = *c == '/' ? '.' : *c;
        buf[l++] = '('; buf[l] = 0;
        for (int i = 0; i < n && l < sizeof buf - 64; i++) {
            char *t = vals[i] != NULL ? nabu_interp_object_to_string(vals[i]) : NULL;
            l += (size_t)snprintf(buf + l, sizeof buf - l, "%s%s=%s", i ? ", " : "", names[i], t != NULL ? t : "null");
        }
        if (l < sizeof buf - 1) { buf[l++] = ')'; buf[l] = 0; }
        frame->result = (void *)nabu_interp_intern(buf); return;
    }
    for (int i = 0; i < n; i++) if (names[i] != NULL && strcmp(names[i], mn) == 0) { frame->result = vals[i]; return; }
    for (size_t i = 0; i < annot_defaults_n; i++) {   /* not given: the default of the annotation element */
        annot_default_t *e = annot_defaults[i];
        if (strcmp(e->cls, iface) == 0 && strcmp(e->name, mn) == 0) {
            const unsigned char *q = e->bytes; const char *rd = strchr(e->desc, ')');
            frame->result = annot_decode_value(e->cp, &q, rd != NULL ? rd + 1 : NULL);
            return;
        }
    }
}
/* the annotations of a record, as Annotation[] (kept: the same instances every time) */
static void *annot_array_of(nabu_cp *cp, const unsigned char *bytes, unsigned len) {
    (void)len;
    int n = (int)rd_u2(bytes); const unsigned char *p = bytes + 2;
    void *arr = new_object_array(n); void **el = (void **)((char *)arr + 8); int k = 0;
    for (int i = 0; i < n; i++) { void *a = annot_make_instance(cp, &p); if (a != NULL) el[k++] = a; }
    *(int *)arr = k;
    nabu_interp_tag_array(arr, "[Ljava/lang/annotation/Annotation;");
    return arr;
}
static void *annot_copy_array(void *arr) {
    int n = arr != NULL ? *(int *)arr : 0;
    void *c = new_object_array(n); if (n > 0) memcpy((char *)c + 8, (char *)arr + 8, (size_t)n * sizeof(void *));
    nabu_interp_tag_array(c, "[Ljava/lang/annotation/Annotation;");
    return c;
}
static void *annot_declared(const char *cls, const char *kind, const char *name, const char *desc) {
    char key[1200]; snprintf(key, sizeof key, "%s|%s|%s|%s", cls, kind, name, desc);
    void *hit = strmap_get(&annot_cache, key);
    if (hit != NULL) return hit;
    annot_rec_t *r = annot_find(cls, kind, name, desc);
    void *arr = r != NULL ? annot_array_of(r->cp, r->bytes, r->len) : annot_array_of(NULL, (const unsigned char *)"\0\0", 2);
    strmap_put(&annot_cache, key, arr);
    return arr;
}
static const char *annot_internal(void *classObj, char *buf, size_t cap) {
    const char *cn = classObj != NULL ? class_handle_name(classObj) : NULL;
    if (cn == NULL) return NULL;
    snprintf(buf, cap, "%s", cn); for (char *q = buf; *q; q++) if (*q == '.') *q = '/';
    return buf;
}
static int annot_is_inherited(const char *atype) {
    nabu_classfile_load_class(atype);
    annot_rec_t *r = annot_find(atype, "@", "", "");
    if (r == NULL) return 0;
    int n = (int)rd_u2(r->bytes); const unsigned char *p = r->bytes + 2;
    for (int i = 0; i < n; i++) { char *td = nabu_cp_utf8(r->cp, (int)rd_u2(p)); if (td != NULL && strcmp(td, "Ljava/lang/annotation/Inherited;") == 0) return 1; p = annot_skip_annotation(p); }
    return 0;
}
static const char *annot_type_name(void *anno, char *buf, size_t cap) {   /* the interface of an annotation proxy */
    void *h = anno != NULL ? nabu_proxy_handler(anno) : NULL;
    const char *ht = h != NULL ? nabu_compiled_type_name(h) : NULL;
    if (ht == NULL || strcmp(ht, "NabuAnnotationHandler") != 0) return NULL;
    void **hf = (void **)((char *)h + sizeof(nabu_object));
    snprintf(buf, cap, "%s", (const char *)hf[0]); return buf;
}
static void native_class_getDeclaredAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) {
    char cn[300]; const char *c = nargs > 0 ? annot_internal(args[0], cn, sizeof cn) : NULL;
    if (c != NULL && c[0] != '[') nabu_classfile_load_class(c);
    frame->result = annot_copy_array(c != NULL && c[0] != '[' ? annot_declared(c, "@", "", "") : NULL); frame->has_result = 1;
}
static void native_class_getAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) {
    char cn[300]; const char *c = nargs > 0 ? annot_internal(args[0], cn, sizeof cn) : NULL;
    void *out[256]; int k = 0;
    for (int depth = 0; c != NULL && c[0] != '[' && depth < 64 && k < 256; depth++) {
        nabu_classfile_load_class(c);
        void *d = annot_declared(c, "@", "", ""); int dn = *(int *)d;
        for (int i = 0; i < dn && k < 256; i++) {
            void *a = ((void **)((char *)d + 8))[i]; char tn[300]; const char *at = annot_type_name(a, tn, sizeof tn);
            if (at == NULL) continue;
            if (depth > 0 && !annot_is_inherited(at)) continue;
            int dup = 0; for (int j = 0; j < k; j++) { char t2[300]; const char *a2 = annot_type_name(out[j], t2, sizeof t2); if (a2 != NULL && strcmp(a2, at) == 0) dup = 1; }
            if (!dup) out[k++] = a;
        }
        const char *sup = nabu_class_super_name(c); if (sup == NULL) break;
        hier_find(c); static char sbuf[8][300]; snprintf(sbuf[depth & 7], 300, "%s", sup); c = sbuf[depth & 7];
    }
    void *arr = new_object_array(k); if (k > 0) memcpy((char *)arr + 8, out, (size_t)k * sizeof(void *));
    nabu_interp_tag_array(arr, "[Ljava/lang/annotation/Annotation;");
    frame->result = arr; frame->has_result = 1;
}
static void *annot_find_in(void *arr, void *typeClass) {
    char tn[300]; const char *want = typeClass != NULL ? annot_internal(typeClass, tn, sizeof tn) : NULL;
    if (want == NULL || arr == NULL) return NULL;
    for (int i = 0; i < *(int *)arr; i++) { void *a = ((void **)((char *)arr + 8))[i]; char t2[300]; const char *at = annot_type_name(a, t2, sizeof t2); if (at != NULL && strcmp(at, want) == 0) return a; }
    return NULL;
}
static void native_class_getAnnotation(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getAnnotations(frame, args, nargs);
    frame->result = annot_find_in(frame->result, nargs > 1 ? args[1] : NULL);
}
static void native_class_getDeclaredAnnotation(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getDeclaredAnnotations(frame, args, nargs);
    frame->result = annot_find_in(frame->result, nargs > 1 ? args[1] : NULL);
}
static void native_class_isAnnotationPresent(nabu_interp_frame_t *frame, void **args, int nargs) {
    native_class_getAnnotation(frame, args, nargs);
    frame->result = (void *)(intptr_t)(frame->result != NULL);
}
/* members: kind "m" (Method, Constructor: name and descriptor) or "f" (Field) */
static int annot_member_of(void *obj, int what, char *cls, char *kind, char *name, char *desc) {
    if (obj == NULL) return 0;
    if (what == 0) { nabu_method_info_t *mi = nabu_lookup_method_info(obj); if (mi == NULL) return 0; snprintf(cls, 300, "%s", mi->cls); strcpy(kind, "m"); snprintf(name, 300, "%s", mi->name); snprintf(desc, 400, "%s", mi->desc); return 1; }
    if (what == 1) { nabu_constructor_info_t *ci = nabu_lookup_ctor_info(obj); if (ci == NULL) return 0; snprintf(cls, 300, "%s", ci->cls); strcpy(kind, "m"); strcpy(name, "<init>"); snprintf(desc, 400, "%s", ci->desc); return 1; }
    nabu_field_info_t *fi = nabu_lookup_field_info(obj); if (fi == NULL) return 0;
    snprintf(cls, 300, "%s", fi->cls); strcpy(kind, "f"); snprintf(name, 300, "%s", fi->name); desc[0] = 0; return 1;
}
#define ANNOT_MEMBER_NATIVES(SUFFIX, WHAT) \
static void native_##SUFFIX##_getDeclaredAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) { \
    char cls[300], kind[4], name[300], desc[400]; \
    frame->result = annot_copy_array(nargs > 0 && annot_member_of(args[0], WHAT, cls, kind, name, desc) ? annot_declared(cls, kind, name, desc) : NULL); frame->has_result = 1; } \
static void native_##SUFFIX##_getAnnotation(nabu_interp_frame_t *frame, void **args, int nargs) { \
    native_##SUFFIX##_getDeclaredAnnotations(frame, args, nargs); frame->result = annot_find_in(frame->result, nargs > 1 ? args[1] : NULL); } \
static void native_##SUFFIX##_isAnnotationPresent(nabu_interp_frame_t *frame, void **args, int nargs) { \
    native_##SUFFIX##_getAnnotation(frame, args, nargs); frame->result = (void *)(intptr_t)(frame->result != NULL); }
ANNOT_MEMBER_NATIVES(method, 0)
ANNOT_MEMBER_NATIVES(ctor, 1)
ANNOT_MEMBER_NATIVES(field, 2)
/* Annotation[][] of the parameters of a Method or Constructor */
static void annot_param_annotations(nabu_interp_frame_t *frame, void **args, int nargs, int what) {
    char cls[300], kind[4], name[300], desc[400];
    int np = 0; const char *q = NULL;
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 1 || !annot_member_of(args[0], what, cls, kind, name, desc)) return;
    q = strchr(desc, '(');
    if (q != NULL) { q++; while (*q != ')' && *q) { while (*q == '[') q++; if (*q == 'L') while (*q != ';' && *q) q++; if (*q) q++; np++; } }
    void *outer = new_object_array(np); nabu_interp_tag_array(outer, "[[Ljava/lang/annotation/Annotation;");
    annot_rec_t *r = annot_find(cls, "p", name, desc);
    const unsigned char *p = r != NULL ? r->bytes : NULL; int have = p != NULL ? p[0] : 0; if (p != NULL) p++;
    for (int i = 0; i < np; i++) {
        void *inner;
        if (r != NULL && i < have) { int na = (int)rd_u2(p); void *arr = new_object_array(na); int k = 0; p += 2; for (int j = 0; j < na; j++) { void *a = annot_make_instance(r->cp, &p); if (a != NULL) ((void **)((char *)arr + 8))[k++] = a; } *(int *)arr = k; inner = arr; }
        else inner = new_object_array(0);
        nabu_interp_tag_array(inner, "[Ljava/lang/annotation/Annotation;");
        ((void **)((char *)outer + 8))[i] = inner;
    }
    frame->result = outer;
}
/* ---- Type annotations: AnnotatedType of a parameter, a return type and a field (JSpecify's @Nullable is a type annotation: Spring's Nullness) ----
 * Only the annotations on the type itself (an empty type path) are kept; the AnnotatedType is an object of an own class with natives. */
static void *annot_type_object(void *annots, void *typeClass) {
    static nabu_type_info *ti = NULL;
    if (ti == NULL) {
        nabu_register_synthetic_class("nabu/AnnotatedTypeImpl", "java/lang/Object", "java/lang/reflect/AnnotatedType");
        ti = (nabu_type_info *)nabu_register_interpreted_type("nabu/AnnotatedTypeImpl", "java/lang/Object", 0, NULL, NULL);
    }
    void *o = interp_object_alloc(sizeof(nabu_object) + 2 * sizeof(void *)); ((nabu_object *)o)->type = ti;
    void **f = (void **)((char *)o + sizeof(nabu_object)); f[0] = annots; f[1] = typeClass;
    return o;
}
/* the annotations of the type annotation record `r` that sit on the target (0x16 parameter `index`, 0x14 return, 0x13 field) */
WORLD_FN_STATIC(void *, annot_type_annotations, (annot_rec_t *r, int target, int index), (r, target, index)) {
    int cap = 4, cnt = 0; void **tmp = (void **)malloc(sizeof(void *) * (size_t)cap);
    if (r != NULL) {
        const unsigned char *p = r->bytes; int n = (int)rd_u2(p); p += 2;
        for (int i = 0; i < n; i++) {
            int tt = p[0]; p++; int ti_idx = -1;
            if (tt == 0x00 || tt == 0x01 || tt == 0x16) { ti_idx = p[0]; p += 1; }
            else if (tt == 0x10 || tt == 0x17) p += 2;
            else if (tt == 0x11 || tt == 0x12) p += 2;
            else if (tt == 0x13 || tt == 0x14 || tt == 0x15) { }
            else break;   /* a target that a member does not carry */
            int pl = p[0]; p += 1 + 2 * pl;
            void *a = annot_make_instance(r->cp, &p);
            if (tt == target && pl == 0 && (target != 0x16 || ti_idx == index) && a != NULL) {
                if (cnt == cap) { cap *= 2; tmp = (void **)realloc(tmp, sizeof(void *) * (size_t)cap); }
                tmp[cnt++] = a;
            }
        }
    }
    void *arr = new_object_array(cnt); if (cnt > 0) memcpy((char *)arr + 8, tmp, sizeof(void *) * (size_t)cnt); free(tmp);
    nabu_interp_tag_array(arr, "[Ljava/lang/annotation/Annotation;");
    return arr;
}
static void native_at_getType(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = ((void **)((char *)args[0] + sizeof(nabu_object)))[1]; frame->has_result = 1; }
static void native_at_getAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = annot_copy_array(((void **)((char *)args[0] + sizeof(nabu_object)))[0]); frame->has_result = 1; }
static void native_at_getAnnotation(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = annot_find_in(((void **)((char *)args[0] + sizeof(nabu_object)))[0], nargs > 1 ? args[1] : NULL); frame->has_result = 1; }
static void native_at_isAnnotationPresent(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = (void *)(intptr_t)(annot_find_in(((void **)((char *)args[0] + sizeof(nabu_object)))[0], nargs > 1 ? args[1] : NULL) != NULL); frame->has_result = 1; }
static void native_at_null(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = NULL; frame->has_result = 1; }
static void native_at_noAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; void *arr = new_object_array(0); nabu_interp_tag_array(arr, "[Ljava/lang/annotation/Annotation;"); frame->result = arr; frame->has_result = 1; }
static void annot_member_types(nabu_interp_frame_t *frame, void **args, int nargs, int what, int which) {   /* which: 0 parameters, 1 return type, 2 field */
    char cls[300], kind[4], name[300], desc[400];
    frame->has_result = 1; frame->result = NULL;
    if (nargs < 1 || !annot_member_of(args[0], what, cls, kind, name, desc)) return;
    if (which == 2) {
        annot_rec_t *r = annot_find(cls, "ft", name, "");
        const char *fd = NULL;
        for (int i = 0; i < field_count_g; i++) if (strcmp(fields[i].class_name, cls) == 0 && strcmp(fields[i].name, name) == 0) { fd = fields[i].desc; break; }
        void *tc = fd != NULL ? desc_to_class(&fd) : NULL;
        frame->result = annot_type_object(annot_type_annotations(r, 0x13, 0), tc); return;
    }
    annot_rec_t *r = annot_find(cls, "t", name, desc);
    const char *q = strchr(desc, '('); if (q == NULL) return; q++;
    if (which == 1) { const char *rp = strchr(desc, ')'); rp++; frame->result = annot_type_object(annot_type_annotations(r, 0x14, 0), desc_to_class(&rp)); return; }
    int np = 0; for (const char *t = q; *t != ')' && *t; ) { while (*t == '[') t++; if (*t == 'L') while (*t != ';' && *t) t++; if (*t) t++; np++; }
    void *outer = new_object_array(np); nabu_interp_tag_array(outer, "[Ljava/lang/reflect/AnnotatedType;");
    for (int i = 0; i < np; i++) ((void **)((char *)outer + 8))[i] = annot_type_object(annot_type_annotations(r, 0x16, i), desc_to_class(&q));
    frame->result = outer;
}
static void native_method_getAnnotatedParameterTypes(nabu_interp_frame_t *frame, void **args, int nargs) { annot_member_types(frame, args, nargs, 0, 0); }
static void native_method_getAnnotatedReturnType(nabu_interp_frame_t *frame, void **args, int nargs) { annot_member_types(frame, args, nargs, 0, 1); }
static void native_ctor_getAnnotatedParameterTypes(nabu_interp_frame_t *frame, void **args, int nargs) { annot_member_types(frame, args, nargs, 1, 0); }
static void native_field_getAnnotatedType(nabu_interp_frame_t *frame, void **args, int nargs) { annot_member_types(frame, args, nargs, 2, 2); }
static void native_method_getParameterAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) { annot_param_annotations(frame, args, nargs, 0); }
static void native_ctor_getParameterAnnotations(nabu_interp_frame_t *frame, void **args, int nargs) { annot_param_annotations(frame, args, nargs, 1); }

#include "nabu_fileio.h"
#include "nabu_nio.h"
#include "nabu_net.h"
#include "nabu_process.h"
#include "nabu_unixfs.h"
static void register_builtins(void) {
    static int done = 0;
    if (done) return;
    done = 1;
    /* Object constructor is a no-op in the interpreter. */
    register_native("java/lang/Object", "<init>", "()V", native_noop);
    register_native("java/lang/String", "length", "()I", native_string_length);
    register_native("java/lang/String", "charAt", "(I)C", native_string_charAt);
    register_native("java/lang/String", "codePointAt", "(I)I", native_string_codePointAt);
    register_native("java/lang/String", "equals", "(Ljava/lang/Object;)Z", native_string_equals);
    register_native("java/lang/String", "hashCode", "()I", native_string_hashCode);
    register_native("java/lang/String", "toString", "()Ljava/lang/String;", native_identity_str);
    register_native("java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", native_string_valueOf_obj);
    register_native("java/lang/String", "valueOf", "(I)Ljava/lang/String;", native_integer_toString);
    /* StringBuilder */
    register_native("java/lang/Character", "isDigit", "(C)Z", native_char_isDigit);
    register_native("java/lang/Character", "isLetter", "(C)Z", native_char_isLetter);
    register_native("java/lang/Character", "isLetterOrDigit", "(C)Z", native_char_isLetterOrDigit);
    register_native("java/lang/Character", "isUpperCase", "(C)Z", native_char_isUpperCase);
    register_native("java/lang/Character", "isLowerCase", "(C)Z", native_char_isLowerCase);
    register_native("java/lang/Character", "isWhitespace", "(C)Z", native_char_isWhitespace);
    register_native("java/lang/Character", "toUpperCase", "(C)C", native_char_toUpperCase);
    register_native("java/lang/Character", "toLowerCase", "(C)C", native_char_toLowerCase);
    register_native("java/lang/Character", "digit", "(CI)I", native_char_digit);
    register_native("java/lang/Character", "digit", "(II)I", native_char_digit);
    register_native("java/lang/Character", "forDigit", "(II)C", native_char_forDigit);
    register_native("java/lang/Character", "isDigit", "(I)Z", native_char_isDigit);
    register_native("java/lang/Character", "isLetter", "(I)Z", native_char_isLetter);
    register_native("java/lang/Character", "isLetterOrDigit", "(I)Z", native_char_isLetterOrDigit);
    register_native("java/lang/Character", "isWhitespace", "(I)Z", native_char_isWhitespace);
    register_native("java/lang/Character", "isUpperCase", "(I)Z", native_char_isUpperCase);
    register_native("java/lang/Character", "isLowerCase", "(I)Z", native_char_isLowerCase);
    register_native("java/lang/Character", "toUpperCase", "(I)I", native_char_toUpperCase);
    register_native("java/lang/Character", "toLowerCase", "(I)I", native_char_toLowerCase);
    register_native("java/lang/Math", "abs", "(D)D", native_math_abs_d);
    register_native("java/lang/Math", "abs", "(F)F", native_math_abs_f);
    register_native("java/lang/Math", "max", "(DD)D", native_math_max_d);
    register_native("java/lang/Math", "min", "(DD)D", native_math_min_d);
    register_native("java/lang/Math", "max", "(FF)F", native_math_max_f);
    register_native("java/lang/Math", "min", "(FF)F", native_math_min_f);
    register_native("java/lang/Math", "max", "(JJ)J", native_math_max_l);
    register_native("java/lang/Math", "min", "(JJ)J", native_math_min_l);
    register_native("java/lang/Math", "sin", "(D)D", native_math_sin);
    register_native("java/lang/Math", "cos", "(D)D", native_math_cos);
    register_native("java/lang/Math", "tan", "(D)D", native_math_tan);
    register_native("java/lang/Math", "exp", "(D)D", native_math_exp);
    register_native("java/lang/Math", "log", "(D)D", native_math_log);
    register_native("java/lang/Math", "log10", "(D)D", native_math_log10);
    register_native("java/lang/Math", "atan2", "(DD)D", native_math_atan2);
    register_native("java/lang/Math", "hypot", "(DD)D", native_math_hypot);
    register_native("java/lang/String", "contains", "(Ljava/lang/CharSequence;)Z", native_string_contains);
    register_native("java/lang/String", "lastIndexOf", "(I)I", native_string_lastIndexOf_char);
    register_native("java/lang/String", "lastIndexOf", "(Ljava/lang/String;)I", native_string_lastIndexOf_str);
    register_native("java/lang/String", "compareTo", "(Ljava/lang/String;)I", native_string_compareTo);
    register_native("java/lang/String", "equalsIgnoreCase", "(Ljava/lang/String;)Z", native_string_equalsIgnoreCase);
    register_native("java/lang/String", "repeat", "(I)Ljava/lang/String;", native_string_repeat);
    register_native("java/lang/String", "substring", "(I)Ljava/lang/String;", native_string_substring_from);
    register_native("java/lang/String", "isBlank", "()Z", native_string_lastChars);
    register_native("jdk/internal/misc/Unsafe", "getUnsafe", "()Ljdk/internal/misc/Unsafe;", native_unsafe_getUnsafe);
    register_native("jdk/internal/misc/Unsafe", "objectFieldOffset", "(Ljava/lang/Class;Ljava/lang/String;)J", native_unsafe_objectFieldOffset);
    register_native("jdk/internal/misc/Unsafe", "staticFieldOffset", "(Ljava/lang/reflect/Field;)J", native_unsafe_staticFieldOffset);
    register_native("jdk/internal/misc/Unsafe", "staticFieldBase", "(Ljava/lang/reflect/Field;)Ljava/lang/Object;", native_unsafe_staticFieldBase);
    register_native("jdk/internal/misc/Unsafe", "objectFieldOffset", "(Ljava/lang/reflect/Field;)J", native_unsafe_objectFieldOffsetField);
    register_native("jdk/internal/misc/Unsafe", "copyMemory", "(Ljava/lang/Object;JLjava/lang/Object;JJ)V", native_unsafe_copyMemory);
    register_native("jdk/internal/misc/Unsafe", "alignToHeapWordSize", "(J)J", native_unsafe_alignToHeapWordSize);
    register_native("jdk/internal/misc/Unsafe", "allocateMemory0", "(J)J", native_unsafe_allocateMemory0);
    register_native("jdk/internal/misc/Unsafe", "reallocateMemory0", "(JJ)J", native_unsafe_reallocateMemory0);
    register_native("jdk/internal/misc/Unsafe", "freeMemory0", "(J)V", native_unsafe_freeMemory0);
    register_native("jdk/internal/misc/Unsafe", "copyMemoryChecks", "(Ljava/lang/Object;JLjava/lang/Object;JJ)V", native_unsafe_copyMemoryChecks);
    register_native("jdk/internal/misc/Unsafe", "setMemory", "(Ljava/lang/Object;JJB)V", native_unsafe_setMemory);
    register_native("jdk/internal/misc/Unsafe", "copySwapMemory0", "(Ljava/lang/Object;JLjava/lang/Object;JJJ)V", native_unsafe_copySwapMemory);
    register_native("jdk/internal/misc/Unsafe", "arrayBaseOffset", "(Ljava/lang/Class;)I", native_unsafe_arrayBaseOffset);
    register_native("jdk/internal/misc/Unsafe", "arrayBaseOffset", "(Ljava/lang/Class;)J", native_unsafe_arrayBaseOffsetL);
    register_native("jdk/internal/misc/Unsafe", "arrayIndexScale", "(Ljava/lang/Class;)J", native_unsafe_arrayIndexScaleL);
    register_native("jdk/internal/misc/Unsafe", "arrayIndexScale", "(Ljava/lang/Class;)I", native_unsafe_arrayIndexScale);
    register_native("jdk/internal/misc/Unsafe", "getInt", "(Ljava/lang/Object;J)I", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "getBoolean", "(Ljava/lang/Object;J)Z", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "putBoolean", "(Ljava/lang/Object;JZ)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "getFloat", "(Ljava/lang/Object;J)F", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "putFloat", "(Ljava/lang/Object;JF)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "getDouble", "(Ljava/lang/Object;J)D", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "putDouble", "(Ljava/lang/Object;JD)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "getBooleanVolatile", "(Ljava/lang/Object;J)Z", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "putBooleanVolatile", "(Ljava/lang/Object;JZ)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "getFloatVolatile", "(Ljava/lang/Object;J)F", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "putFloatVolatile", "(Ljava/lang/Object;JF)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "getDoubleVolatile", "(Ljava/lang/Object;J)D", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "putDoubleVolatile", "(Ljava/lang/Object;JD)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "getLong", "(Ljava/lang/Object;J)J", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "getReference", "(Ljava/lang/Object;J)Ljava/lang/Object;", native_unsafe_getRef);
    register_native("jdk/internal/misc/Unsafe", "getByte", "(Ljava/lang/Object;J)B", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "getShort", "(Ljava/lang/Object;J)S", native_unsafe_getShort);
    register_native("jdk/internal/misc/Unsafe", "getChar", "(Ljava/lang/Object;J)C", native_unsafe_getChar);
    register_native("jdk/internal/misc/Unsafe", "getShortVolatile", "(Ljava/lang/Object;J)S", native_unsafe_getShort);
    register_native("jdk/internal/misc/Unsafe", "getCharVolatile", "(Ljava/lang/Object;J)C", native_unsafe_getChar);
    register_native("jdk/internal/misc/Unsafe", "getShortAcquire", "(Ljava/lang/Object;J)S", native_unsafe_getShort);
    register_native("jdk/internal/misc/Unsafe", "getCharAcquire", "(Ljava/lang/Object;J)C", native_unsafe_getChar);
    register_native("jdk/internal/misc/Unsafe", "getShortOpaque", "(Ljava/lang/Object;J)S", native_unsafe_getShort);
    register_native("jdk/internal/misc/Unsafe", "getCharOpaque", "(Ljava/lang/Object;J)C", native_unsafe_getChar);
    register_native("jdk/internal/misc/Unsafe", "putShort", "(Ljava/lang/Object;JS)V", native_unsafe_putShort);
    register_native("jdk/internal/misc/Unsafe", "putChar", "(Ljava/lang/Object;JC)V", native_unsafe_putChar);
    register_native("jdk/internal/misc/Unsafe", "putShortVolatile", "(Ljava/lang/Object;JS)V", native_unsafe_putShort);
    register_native("jdk/internal/misc/Unsafe", "putCharVolatile", "(Ljava/lang/Object;JC)V", native_unsafe_putChar);
    register_native("jdk/internal/misc/Unsafe", "putShortRelease", "(Ljava/lang/Object;JS)V", native_unsafe_putShort);
    register_native("jdk/internal/misc/Unsafe", "putCharRelease", "(Ljava/lang/Object;JC)V", native_unsafe_putChar);
    register_native("jdk/internal/misc/Unsafe", "putShortOpaque", "(Ljava/lang/Object;JS)V", native_unsafe_putShort);
    register_native("jdk/internal/misc/Unsafe", "putCharOpaque", "(Ljava/lang/Object;JC)V", native_unsafe_putChar);
    register_native("jdk/internal/misc/Unsafe", "getIntVolatile", "(Ljava/lang/Object;J)I", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "getLongVolatile", "(Ljava/lang/Object;J)J", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "getReferenceVolatile", "(Ljava/lang/Object;J)Ljava/lang/Object;", native_unsafe_getRef);
    register_native("jdk/internal/misc/Unsafe", "getByteVolatile", "(Ljava/lang/Object;J)B", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "getIntAcquire", "(Ljava/lang/Object;J)I", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "getLongAcquire", "(Ljava/lang/Object;J)J", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "getReferenceAcquire", "(Ljava/lang/Object;J)Ljava/lang/Object;", native_unsafe_getRef);
    register_native("jdk/internal/misc/Unsafe", "getByteAcquire", "(Ljava/lang/Object;J)B", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "getIntOpaque", "(Ljava/lang/Object;J)I", native_unsafe_getInt);
    register_native("jdk/internal/misc/Unsafe", "getLongOpaque", "(Ljava/lang/Object;J)J", native_unsafe_getLong);
    register_native("jdk/internal/misc/Unsafe", "getReferenceOpaque", "(Ljava/lang/Object;J)Ljava/lang/Object;", native_unsafe_getRef);
    register_native("jdk/internal/misc/Unsafe", "getByteOpaque", "(Ljava/lang/Object;J)B", native_unsafe_getByte);
    register_native("jdk/internal/misc/Unsafe", "putInt", "(Ljava/lang/Object;JI)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "putLong", "(Ljava/lang/Object;JJ)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "putReference", "(Ljava/lang/Object;JLjava/lang/Object;)V", native_unsafe_putRef);
    register_native("jdk/internal/misc/Unsafe", "putByte", "(Ljava/lang/Object;JB)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "putIntVolatile", "(Ljava/lang/Object;JI)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "putLongVolatile", "(Ljava/lang/Object;JJ)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "putReferenceVolatile", "(Ljava/lang/Object;JLjava/lang/Object;)V", native_unsafe_putRef);
    register_native("jdk/internal/misc/Unsafe", "putByteVolatile", "(Ljava/lang/Object;JB)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "putIntRelease", "(Ljava/lang/Object;JI)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "putLongRelease", "(Ljava/lang/Object;JJ)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "putReferenceRelease", "(Ljava/lang/Object;JLjava/lang/Object;)V", native_unsafe_putRef);
    register_native("jdk/internal/misc/Unsafe", "putByteRelease", "(Ljava/lang/Object;JB)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "putIntOpaque", "(Ljava/lang/Object;JI)V", native_unsafe_putInt);
    register_native("jdk/internal/misc/Unsafe", "putLongOpaque", "(Ljava/lang/Object;JJ)V", native_unsafe_putLong);
    register_native("jdk/internal/misc/Unsafe", "putReferenceOpaque", "(Ljava/lang/Object;JLjava/lang/Object;)V", native_unsafe_putRef);
    register_native("jdk/internal/misc/Unsafe", "putByteOpaque", "(Ljava/lang/Object;JB)V", native_unsafe_putByte);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetInt", "(Ljava/lang/Object;JII)Z", native_unsafe_casInt);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetLong", "(Ljava/lang/Object;JJJ)Z", native_unsafe_casLong);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetReference", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", native_unsafe_casRef);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetIntPlain", "(Ljava/lang/Object;JII)Z", native_unsafe_casInt);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetLongPlain", "(Ljava/lang/Object;JJJ)Z", native_unsafe_casLong);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetReferencePlain", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", native_unsafe_casRef);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetIntAcquire", "(Ljava/lang/Object;JII)Z", native_unsafe_casInt);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetLongAcquire", "(Ljava/lang/Object;JJJ)Z", native_unsafe_casLong);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetReferenceAcquire", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", native_unsafe_casRef);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetIntRelease", "(Ljava/lang/Object;JII)Z", native_unsafe_casInt);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetLongRelease", "(Ljava/lang/Object;JJJ)Z", native_unsafe_casLong);
    register_native("jdk/internal/misc/Unsafe", "weakCompareAndSetReferenceRelease", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", native_unsafe_casRef);
    register_native("jdk/internal/misc/Unsafe", "compareAndSetInt", "(Ljava/lang/Object;JII)Z", native_unsafe_casInt);
    register_native("jdk/internal/misc/Unsafe", "compareAndSetLong", "(Ljava/lang/Object;JJJ)Z", native_unsafe_casLong);
    register_native("jdk/internal/misc/Unsafe", "compareAndSetReference", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z", native_unsafe_casRef);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeInt", "(Ljava/lang/Object;JII)I", native_unsafe_witnessInt);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeLong", "(Ljava/lang/Object;JJJ)J", native_unsafe_witnessLong);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeReference", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", native_unsafe_witnessRef);
    register_native("jdk/internal/misc/Unsafe", "getAndAddInt", "(Ljava/lang/Object;JI)I", native_unsafe_getAndAddInt);
    register_native("jdk/internal/misc/Unsafe", "getAndAddLong", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndAddLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetInt", "(Ljava/lang/Object;JI)I", native_unsafe_getAndSetInt);
    register_native("jdk/internal/misc/Unsafe", "getAndSetLong", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndSetLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetReference", "(Ljava/lang/Object;JLjava/lang/Object;)Ljava/lang/Object;", native_unsafe_getAndSetRef);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeIntAcquire", "(Ljava/lang/Object;JII)I", native_unsafe_witnessInt);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeLongAcquire", "(Ljava/lang/Object;JJJ)J", native_unsafe_witnessLong);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeReferenceAcquire", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", native_unsafe_witnessRef);
    register_native("jdk/internal/misc/Unsafe", "getAndAddIntAcquire", "(Ljava/lang/Object;JI)I", native_unsafe_getAndAddInt);
    register_native("jdk/internal/misc/Unsafe", "getAndAddLongAcquire", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndAddLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetIntAcquire", "(Ljava/lang/Object;JI)I", native_unsafe_getAndSetInt);
    register_native("jdk/internal/misc/Unsafe", "getAndSetLongAcquire", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndSetLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetReferenceAcquire", "(Ljava/lang/Object;JLjava/lang/Object;)Ljava/lang/Object;", native_unsafe_getAndSetRef);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeIntRelease", "(Ljava/lang/Object;JII)I", native_unsafe_witnessInt);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeLongRelease", "(Ljava/lang/Object;JJJ)J", native_unsafe_witnessLong);
    register_native("jdk/internal/misc/Unsafe", "compareAndExchangeReferenceRelease", "(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", native_unsafe_witnessRef);
    register_native("jdk/internal/misc/Unsafe", "getAndAddIntRelease", "(Ljava/lang/Object;JI)I", native_unsafe_getAndAddInt);
    register_native("jdk/internal/misc/Unsafe", "getAndAddLongRelease", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndAddLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetIntRelease", "(Ljava/lang/Object;JI)I", native_unsafe_getAndSetInt);
    register_native("jdk/internal/misc/Unsafe", "getAndSetLongRelease", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndSetLong);
    register_native("jdk/internal/misc/Unsafe", "getAndSetReferenceRelease", "(Ljava/lang/Object;JLjava/lang/Object;)Ljava/lang/Object;", native_unsafe_getAndSetRef);
    register_native("jdk/internal/misc/Unsafe", "fullFence", "()V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "throwException", "(Ljava/lang/Throwable;)V", native_unsafe_throwException);
    register_native("jdk/internal/misc/Unsafe", "loadFence", "()V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "storeFence", "()V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "loadLoadFence", "()V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "storeStoreFence", "()V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "ensureClassInitialized", "(Ljava/lang/Class;)V", native_nothing);
    register_native("jdk/internal/misc/Unsafe", "shouldBeInitialized", "(Ljava/lang/Class;)Z", native_zero);
    register_native("jdk/internal/misc/Unsafe", "allocateInstance", "(Ljava/lang/Class;)Ljava/lang/Object;", native_unsafe_allocateInstance);
    register_native("jdk/internal/misc/Unsafe", "addressSize", "()I", native_eight);
    register_native("jdk/internal/misc/Unsafe", "pageSize", "()I", native_pageSize);
    register_native("jdk/internal/misc/Unsafe", "isBigEndian", "()Z", native_zero);
    register_native("jdk/internal/misc/Unsafe", "unalignedAccess", "()Z", native_one);
    register_native("jdk/internal/misc/CDS", "getRandomSeedForDumping", "()J", native_zero);
    register_native("jdk/internal/misc/CDS", "isDumpingClassList", "()Z", native_zero);
    register_native("jdk/internal/misc/CDS", "isDumpingArchive", "()Z", native_zero);
    register_native("jdk/internal/misc/CDS", "isSharingEnabled", "()Z", native_zero);
    register_native("jdk/internal/misc/CDS", "initializeFromArchive", "(Ljava/lang/Class;)V", native_nothing);
    register_native("jdk/internal/util/ArraysSupport", "hashCode", "([Ljava/lang/Object;III)I", native_arrayssupport_hashCode);
    register_native("java/lang/Class", "getSuperclass", "()Ljava/lang/Class;", native_class_getSuperclass);
    register_native("java/lang/Class", "isRecord0", "()Z", native_class_isRecord0);
    register_native("java/lang/Class", "getRecordComponents0", "()[Ljava/lang/reflect/RecordComponent;", native_class_getRecordComponents0);
    register_native("java/lang/Class", "getEnumConstantsShared", "()[Ljava/lang/Object;", native_class_getEnumConstantsShared);
    register_native("java/lang/Class", "getEnumConstants", "()[Ljava/lang/Object;", native_class_getEnumConstantsShared);
    register_native("java/lang/String", "join", "(Ljava/lang/CharSequence;Ljava/lang/Iterable;)Ljava/lang/String;", native_string_join_iterable);
    register_native("java/lang/CharSequence", "toString", "()Ljava/lang/String;", native_charseq_toString);
    register_native("java/lang/CharSequence", "length", "()I", native_charseq_length);
    register_native("java/lang/CharSequence", "charAt", "(I)C", native_charseq_charAt);
    register_native("java/lang/CharSequence", "subSequence", "(II)Ljava/lang/CharSequence;", native_charseq_subSequence);
    register_native("java/util/StringJoiner", "toString", "()Ljava/lang/String;", native_stringjoiner_toString);
    register_native("java/util/StringJoiner", "length", "()I", native_stringjoiner_length);
    register_native("jdk/internal/access/JavaLangAccess", "join", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;I)Ljava/lang/String;", native_jla_join);
    register_native("jdk/internal/access/JavaLangAccessImpl", "join", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;I)Ljava/lang/String;", native_jla_join);
    register_native("jdk/internal/access/JavaLangAccess", "getEnumConstantsShared", "(Ljava/lang/Class;)[Ljava/lang/Enum;", native_jla_getEnumConstantsShared);
    register_native("jdk/internal/access/JavaLangAccessImpl", "getEnumConstantsShared", "(Ljava/lang/Class;)[Ljava/lang/Enum;", native_jla_getEnumConstantsShared);
    register_native("java/lang/Comparable", "compareTo", "(Ljava/lang/Object;)I", native_comparable_compareTo);
    register_native("java/lang/Integer", "compareTo", "(Ljava/lang/Integer;)I", native_comparable_compareTo);
    register_native("java/lang/Long", "compareTo", "(Ljava/lang/Long;)I", native_comparable_compareTo);
    register_native("java/lang/Integer", "compare", "(II)I", native_integer_compare);
    register_native("java/lang/Integer", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Integer", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Integer", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Integer", "compareTo", "(Ljava/lang/Integer;)I", native_comparable_compareTo);
    register_native("java/lang/Long", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Long", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Long", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Long", "compareTo", "(Ljava/lang/Long;)I", native_comparable_compareTo);
    register_native("java/lang/Short", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Short", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Short", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Short", "compareTo", "(Ljava/lang/Short;)I", native_short_compareTo);
    register_native("java/lang/Byte", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Byte", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Byte", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Byte", "compareTo", "(Ljava/lang/Byte;)I", native_short_compareTo);
    /* a Character and a Boolean are no objects either: the bytecode of the JDK would read a field of them. The difference of the values. */
    register_native("java/lang/Character", "compareTo", "(Ljava/lang/Character;)I", native_short_compareTo);
    register_native("java/lang/Boolean", "compareTo", "(Ljava/lang/Boolean;)I", native_short_compareTo);
    register_native("java/lang/Double", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Double", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Double", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Double", "compareTo", "(Ljava/lang/Double;)I", native_comparable_compareTo);
    register_native("java/lang/Float", "equals", "(Ljava/lang/Object;)Z", native_number_equals);
    register_native("java/lang/Float", "hashCode", "()I", native_number_hashCode);
    register_native("java/lang/Float", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Float", "compareTo", "(Ljava/lang/Float;)I", native_comparable_compareTo);
    register_native("java/lang/Boolean", "equals", "(Ljava/lang/Object;)Z", native_tagged_equals);
    register_native("java/lang/Boolean", "hashCode", "()I", native_tagged_hashCode);
    register_native("java/lang/Boolean", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Character", "equals", "(Ljava/lang/Object;)Z", native_tagged_equals);
    register_native("java/lang/Character", "hashCode", "()I", native_tagged_hashCode);
    register_native("java/lang/Character", "toString", "()Ljava/lang/String;", native_number_toString);
    register_native("java/lang/Double", "compare", "(DD)I", native_double_compare);
    register_native("java/lang/Integer", "sum", "(II)I", native_int_sum);
    register_native("java/lang/Integer", "max", "(II)I", native_int_max);
    register_native("java/lang/Integer", "min", "(II)I", native_int_min);
    register_native("java/lang/Long", "sum", "(JJ)J", native_long_sum);
    register_native("java/lang/Double", "sum", "(DD)D", native_double_sum);
    register_native("java/lang/Long", "compare", "(JJ)I", native_long_compare);
    register_native("java/lang/StringBuilder", "length", "()I", native_sb_length);
    register_native("java/lang/StringBuilder", "charAt", "(I)C", native_sb_charAt);
    register_native("java/lang/StringBuilder", "setLength", "(I)V", native_sb_setLength);
    register_native("java/lang/StringBuilder", "deleteCharAt", "(I)Ljava/lang/StringBuilder;", native_sb_deleteCharAt);
    register_native("java/lang/String", "split", "(Ljava/lang/String;)[Ljava/lang/String;", native_string_split);
    register_native("java/lang/StringBuilder", "<init>", "()V", native_sb_init);
    register_native("java/lang/StringBuilder", "<init>", "(Ljava/lang/String;)V", native_sb_init_str);
    register_native("java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", native_sb_append_str);
    register_native("java/lang/StringBuilder", "append", "(I)Ljava/lang/StringBuilder;", native_sb_append_int);
    register_native("java/lang/StringBuilder", "append", "(J)Ljava/lang/StringBuilder;", native_sb_append_long);
    register_native("java/lang/StringBuilder", "append", "(C)Ljava/lang/StringBuilder;", native_sb_append_char);
    register_native("java/lang/StringBuilder", "append", "(Z)Ljava/lang/StringBuilder;", native_sb_append_bool);
    register_native("java/lang/StringBuilder", "append", "(D)Ljava/lang/StringBuilder;", native_sb_append_double);
    register_native("java/lang/StringBuilder", "append", "(F)Ljava/lang/StringBuilder;", native_sb_append_float);
    register_native("java/lang/StringBuilder", "append", "(Ljava/lang/CharSequence;)Ljava/lang/StringBuilder;", native_sb_append_obj);
    register_native("java/lang/StringBuilder", "append", "(Ljava/lang/Object;)Ljava/lang/StringBuilder;", native_sb_append_obj);
    register_native("java/lang/StringBuilder", "append", "(Ljava/lang/StringBuffer;)Ljava/lang/StringBuilder;", native_sb_append_obj);
    register_native("java/lang/StringBuilder", "append", "(Ljava/lang/CharSequence;II)Ljava/lang/StringBuilder;", native_sb_append_seq_range);
    register_native("java/lang/StringBuilder", "toString", "()Ljava/lang/String;", native_sb_toString);
    register_native("java/lang/StringBuilder", "ensureCapacity", "(I)V", native_sb_ensureCapacity);
    register_native("java/lang/StringBuilder", "capacity", "()I", native_sb_capacity);
    register_native("java/lang/StringBuilder", "reverse", "()Ljava/lang/StringBuilder;", native_sb_reverse);
    register_native("java/lang/StringBuilder", "insert", "(ILjava/lang/String;)Ljava/lang/StringBuilder;", native_sb_insert);
    register_native("java/lang/StringBuilder", "delete", "(II)Ljava/lang/StringBuilder;", native_sb_delete);
    register_native("java/lang/String", "isEmpty", "()Z", native_string_isEmpty);
    /* Object */
    register_native("java/lang/Object", "toString", "()Ljava/lang/String;", native_object_toString);
    /* Integer */
    register_native("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", native_box_int);
    /* A boxed primitive is its raw value in this interpreter: valueOf and xxxValue are the identity. */
    register_native("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", native_box_long);
    register_native("java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", native_box_bool);
    register_native("java/lang/Character", "valueOf", "(C)Ljava/lang/Character;", native_box_char);
    register_native("java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", native_box_short);
    register_native("java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", native_box_byte);
    register_native("java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", native_box_float);
    register_native("java/lang/Integer", "intValue", "()I", native_int_to_int);
    register_native("java/lang/Integer", "longValue", "()J", native_int_to_long);
    register_native("java/lang/Integer", "floatValue", "()F", native_int_to_float);
    register_native("java/lang/Integer", "doubleValue", "()D", native_int_to_double);
    register_native("java/lang/Integer", "shortValue", "()S", native_int_to_short);
    register_native("java/lang/Integer", "byteValue", "()B", native_int_to_byte);
    register_native("java/lang/Long", "intValue", "()I", native_long_to_int);
    register_native("java/lang/Long", "floatValue", "()F", native_long_to_float);
    register_native("java/lang/Long", "doubleValue", "()D", native_long_to_double);
    register_native("java/lang/Double", "doubleValue", "()D", native_double_to_double);
    register_native("java/lang/Double", "intValue", "()I", native_double_to_int);
    register_native("java/lang/Double", "longValue", "()J", native_double_to_long);
    register_native("java/lang/Double", "floatValue", "()F", native_double_to_float);
    register_native("java/lang/Float", "floatValue", "()F", native_float_to_float);
    register_native("java/lang/Float", "intValue", "()I", native_float_to_int);
    register_native("java/lang/Float", "longValue", "()J", native_float_to_long);
    register_native("java/lang/Float", "doubleValue", "()D", native_float_to_double);
    register_native("java/lang/Long", "longValue", "()J", native_long_to_long);
    register_native("java/lang/Boolean", "booleanValue", "()Z", native_unbox);
    register_native("java/lang/Character", "charValue", "()C", native_unbox);
    register_native("java/lang/Short", "shortValue", "()S", native_int_to_int);
    register_native("java/lang/Number", "intValue", "()I", native_number_intValue);
    register_native("java/lang/Number", "longValue", "()J", native_number_longValue);
    register_native("java/lang/Number", "floatValue", "()F", native_number_floatValue);
    register_native("java/lang/Number", "doubleValue", "()D", native_number_doubleValue);
    register_native("java/lang/Number", "byteValue", "()B", native_number_byteValue);
    register_native("java/lang/Number", "shortValue", "()S", native_number_shortValue);
    register_native("java/lang/Short", "intValue", "()I", native_int_to_int);
    register_native("java/lang/Short", "longValue", "()J", native_int_to_long);
    register_native("java/lang/Short", "floatValue", "()F", native_int_to_float);
    register_native("java/lang/Short", "doubleValue", "()D", native_int_to_double);
    register_native("java/lang/Byte", "intValue", "()I", native_int_to_int);
    register_native("java/lang/Byte", "longValue", "()J", native_int_to_long);
    register_native("java/lang/Byte", "floatValue", "()F", native_int_to_float);
    register_native("java/lang/Byte", "doubleValue", "()D", native_int_to_double);
    register_native("java/lang/Byte", "shortValue", "()S", native_int_to_int);
    register_native("java/lang/Short", "byteValue", "()B", native_int_to_int);
    register_native("java/lang/Byte", "byteValue", "()B", native_unbox);
    register_native("java/lang/Float", "floatValue", "()F", native_identity_int);
    register_native("java/lang/Double", "doubleValue", "()D", native_identity_int);
    register_native("java/lang/Integer", "toString", "(I)Ljava/lang/String;", native_integer_toString);
    /* JDK java.lang.Class intrinsics (minimal). */
    register_native("java/lang/Class", "forName", "(Ljava/lang/Module;Ljava/lang/String;)Ljava/lang/Class;", native_class_forNameModule);
    register_native("java/lang/Class", "newInstance", "()Ljava/lang/Object;", native_class_newInstance);
    register_native("java/lang/Class", "forName0", "(Ljava/lang/String;ZLjava/lang/ClassLoader;Ljava/lang/Class;)Ljava/lang/Class;", native_class_forName0);
    register_native("java/lang/Class", "getName0", "()Ljava/lang/String;", native_class_getName0);
    register_native("java/lang/Class", "getName", "()Ljava/lang/String;", native_class_getName);
    register_native("java/lang/Class", "isArray", "()Z", native_class_isArray);
    register_native("java/lang/Class", "isPrimitive", "()Z", native_class_isPrimitive);
    register_native("java/lang/Class", "getComponentType", "()Ljava/lang/Class;", native_class_getComponentType);
    register_native("java/lang/Class", "toString", "()Ljava/lang/String;", native_class_toString);
    register_native("java/lang/Class", "getSimpleName", "()Ljava/lang/String;", native_class_getSimpleName);
    register_native("java/lang/Object", "getClass", "()Ljava/lang/Class;", native_object_getClass);
    register_native("java/lang/Integer", "toHexString", "(I)Ljava/lang/String;", native_integer_toHexString);
    register_native("java/lang/Integer", "toBinaryString", "(I)Ljava/lang/String;", native_int_toBinaryString);
    register_native("java/lang/Integer", "toOctalString", "(I)Ljava/lang/String;", native_int_toOctalString);
    register_native("java/lang/Integer", "toUnsignedString", "(I)Ljava/lang/String;", native_int_toUnsignedString);
    register_native("java/lang/Long", "toBinaryString", "(J)Ljava/lang/String;", native_long_toBinaryString);
    register_native("java/lang/Long", "toOctalString", "(J)Ljava/lang/String;", native_long_toOctalString);
    register_native("java/lang/Long", "toHexString", "(J)Ljava/lang/String;", native_long_toHexString);
    register_native("java/lang/Long", "toUnsignedString", "(J)Ljava/lang/String;", native_long_toUnsignedString);
    register_native("java/lang/Integer", "toString", "(II)Ljava/lang/String;", native_integer_toString_radix);
    register_native("java/lang/String", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;", native_string_format);
    register_native("java/lang/Math", "sqrt", "(D)D", native_math_sqrt);
    register_native("java/lang/Math", "pow", "(DD)D", native_math_pow);
    register_native("java/lang/Math", "round", "(F)I", native_math_round_float);
    register_native("java/lang/Math", "round", "(D)J", native_math_round_double);
    register_native("java/lang/Math", "floor", "(D)D", native_math_floor);
    register_native("java/lang/Math", "ceil", "(D)D", native_math_ceil);
    /* String extra */
    register_native("java/lang/String", "indexOf", "(I)I", native_string_indexOf_char);
    register_native("java/lang/String", "indexOf", "(Ljava/lang/String;)I", native_string_indexOf_str);
    register_native("java/lang/String", "substring", "(II)Ljava/lang/String;", native_string_substring);
    register_native("java/lang/String", "subSequence", "(II)Ljava/lang/CharSequence;", native_string_substring);
    register_native("java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", native_string_concat);
    register_native("java/lang/String", "startsWith", "(Ljava/lang/String;)Z", native_string_startsWith);
    register_native("java/lang/String", "endsWith", "(Ljava/lang/String;)Z", native_string_endsWith);
    register_native("java/lang/Double", "parseDouble", "(Ljava/lang/String;)D", native_double_parseDouble);
    register_native("java/lang/Boolean", "parseBoolean", "(Ljava/lang/String;)Z", native_boolean_parseBoolean);
    register_native("java/util/Objects", "equals", "(Ljava/lang/Object;Ljava/lang/Object;)Z", native_object_equals);
    register_native("java/util/Objects", "hashCode", "(Ljava/lang/Object;)I", native_object_hashCode);
    register_native("java/util/Objects", "toString", "(Ljava/lang/Object;)Ljava/lang/String;", native_objects_toString);
    register_native("java/lang/String", "join", "(Ljava/lang/CharSequence;[Ljava/lang/CharSequence;)Ljava/lang/String;", native_string_join);
    /* Arrays */
    register_native("java/util/Arrays", "toString", "([I)Ljava/lang/String;", native_arrays_toString_int);
    register_native("java/util/Arrays", "toString", "([Ljava/lang/Object;)Ljava/lang/String;", native_arrays_toString_obj);
    register_native("java/lang/String", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;", native_string_format);
    /* Object */
    register_native("java/lang/Object", "hashCode", "()I", native_object_hashCode);
    register_native("java/lang/Object", "equals", "(Ljava/lang/Object;)Z", native_object_equals);
    /* System */
    register_native("java/lang/System", "currentTimeMillis", "()J", native_system_currentTimeMillis);
    register_native("java/lang/System", "nanoTime", "()J", native_system_nanoTime);
    register_native("java/lang/System", "getProperties", "()Ljava/util/Properties;", native_system_getProperties);
    register_native("java/lang/System", "getProperty", "(Ljava/lang/String;)Ljava/lang/String;", native_system_getProperty);
    register_native("java/lang/System", "getProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", native_system_getProperty);
    register_native("java/lang/System", "setProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", native_system_setProperty);
    register_native("java/lang/System", "clearProperty", "(Ljava/lang/String;)Ljava/lang/String;", native_system_clearProperty);
    register_native("java/lang/System", "lineSeparator", "()Ljava/lang/String;", native_system_lineSeparator);
    register_native("java/lang/System", "getenv", "(Ljava/lang/String;)Ljava/lang/String;", native_system_getenv);
    register_native("java/lang/System", "identityHashCode", "(Ljava/lang/Object;)I", native_system_identityHashCode);
    /* Long */
    register_native("java/lang/Long", "toString", "(J)Ljava/lang/String;", native_long_toString);
    register_native("java/lang/Long", "toString", "(JI)Ljava/lang/String;", native_long_toString_radix);
    /* Long.parseLong is the JDK's bytecode: it checks the digits, throws NumberFormatException and does not clamp to a 32-bit long on Windows */
    register_native("java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", native_box_double);
    /* Double */
    register_native("java/lang/Double", "toString", "(D)Ljava/lang/String;", native_double_toString);
    register_native("java/lang/String", "trim", "()Ljava/lang/String;", native_string_trim);
    register_native("java/lang/String", "toUpperCase", "()Ljava/lang/String;", native_string_toUpperCase);
    register_native("java/lang/String", "toLowerCase", "()Ljava/lang/String;", native_string_toLowerCase);
    register_native("java/lang/String", "toUpperCase", "(Ljava/util/Locale;)Ljava/lang/String;", native_string_toUpperCase);
    register_native("java/lang/String", "toLowerCase", "(Ljava/util/Locale;)Ljava/lang/String;", native_string_toLowerCase);
    register_native("java/lang/String", "replace", "(CC)Ljava/lang/String;", native_string_replace);
    register_native("java/lang/System", "arraycopy", "(Ljava/lang/Object;ILjava/lang/Object;II)V", native_system_arraycopy);
    /* Math */
    register_native("java/lang/Math", "abs", "(I)I", native_math_abs_int);
    register_native("java/lang/Math", "min", "(II)I", native_math_min);
    register_native("java/lang/Math", "max", "(II)I", native_math_max);
    register_native("java/lang/Math", "abs", "(J)J", native_math_abs_long);
    register_native("java/lang/Class", "getDeclaredMethods", "()[Ljava/lang/reflect/Method;", native_class_getDeclaredMethods);
    register_native("java/lang/Class", "getDeclaredConstructors", "()[Ljava/lang/reflect/Constructor;", native_class_getDeclaredConstructors);
    register_native("java/lang/Class", "getDeclaredFields", "()[Ljava/lang/reflect/Field;", native_class_getDeclaredFields);
    /* the private natives under them: the JDK bytecode of getDeclaredConstructors() & co. (a receiver that is dispatched by its class) ends here */
    register_native("java/util/zip/CRC32", "update", "(II)I", native_crc32_update);
    register_native("java/util/zip/CRC32", "updateBytes0", "(I[BII)I", native_crc32_updateBytes0);
    register_native("java/util/zip/CRC32", "updateByteBuffer0", "(IJII)I", native_crc32_updateByteBuffer0);
    register_native("java/util/zip/Adler32", "update", "(II)I", native_adler32_update);
    register_native("java/util/zip/Adler32", "updateBytes", "(I[BII)I", native_adler32_updateBytes);
    register_native("java/util/zip/Adler32", "updateByteBuffer", "(IJII)I", native_adler32_updateByteBuffer);
    register_native("java/util/zip/Deflater", "init", "(IIZ)J", native_deflater_init);
    register_native("java/util/zip/Deflater", "reset", "(J)V", native_deflater_reset);
    register_native("java/util/zip/Deflater", "end", "(J)V", native_deflater_end);
    register_native("java/util/zip/Deflater", "getAdler", "(J)I", native_deflater_getAdler);
    register_native("java/util/zip/Deflater", "setDictionary", "(J[BII)V", native_deflater_setDictionary);
    register_native("java/util/zip/Deflater", "setDictionaryBuffer", "(JJI)V", native_deflater_setDictionaryBuffer);
    register_native("java/util/zip/Deflater", "deflateBytesBytes", "(J[BII[BIIII)J", native_deflater_bytesBytes);
    register_native("java/util/zip/Deflater", "deflateBytesBuffer", "(J[BIIJIII)J", native_deflater_bytesBuffer);
    register_native("java/util/zip/Deflater", "deflateBufferBytes", "(JJI[BIIII)J", native_deflater_bufferBytes);
    register_native("java/util/zip/Deflater", "deflateBufferBuffer", "(JJIJIII)J", native_deflater_bufferBuffer);
    register_native("java/util/zip/Inflater", "init", "(Z)J", native_inflater_init);
    register_native("java/util/zip/Inflater", "reset", "(J)V", native_inflater_reset);
    register_native("java/util/zip/Inflater", "end", "(J)V", native_inflater_end);
    register_native("java/util/zip/Inflater", "getAdler", "(J)I", native_inflater_getAdler);
    register_native("java/util/zip/Inflater", "inflateBytesBytes", "(J[BII[BII)J", native_inflater_bytesBytes);
    /* the interpreter has no module system: every class is accessible to a Lookup (findClass, accessClass) */
    register_native("java/lang/invoke/MethodHandles$Lookup", "defineClass", "([B)Ljava/lang/Class;", native_lookup_defineClass);
    register_native("java/lang/invoke/MethodHandles$Lookup", "ensureInitialized", "(Ljava/lang/Class;)Ljava/lang/Class;", native_lookup_ensureInitialized);
    register_native("java/lang/invoke/MethodHandles$Lookup", "isClassAccessible", "(Ljava/lang/Class;)Z", native_lookup_class_accessible);
    register_native("java/lang/Class", "getEnclosingMethod", "()Ljava/lang/reflect/Method;", native_class_getEnclosingMethod);
    register_native("java/lang/Class", "getEnclosingConstructor", "()Ljava/lang/reflect/Constructor;", native_class_getEnclosingConstructor);
    register_native("java/lang/Class", "getNestMembers", "()[Ljava/lang/Class;", native_class_getNestMembers);
    register_native("java/lang/reflect/Constructor", "getTypeAnnotationBytes0", "()[B", native_no_bytes);
    register_native("java/lang/reflect/Method", "getTypeAnnotationBytes0", "()[B", native_no_bytes);
    register_native("java/lang/reflect/Field", "getTypeAnnotationBytes0", "()[B", native_no_bytes);
    register_native("java/lang/Class", "getRawTypeAnnotations", "()[B", native_no_bytes);
    register_native("java/lang/Class", "getDeclaringClass0", "()Ljava/lang/Class;", native_class_getDeclaringClass0);
    register_native("java/lang/Class", "getPermittedSubclasses", "()[Ljava/lang/Class;", native_class_getPermittedSubclasses0);
    register_native("java/lang/Class", "getSimpleBinaryName0", "()Ljava/lang/String;", native_class_getSimpleBinaryName0);
    register_native("java/lang/Class", "getEnclosingMethod0", "()[Ljava/lang/Object;", native_class_getEnclosingMethod0);
    register_native("java/lang/Class", "getGenericSignature0", "()Ljava/lang/String;", native_class_getGenericSignature0);
    register_native("java/lang/Class", "getInterfaces", "()[Ljava/lang/Class;", native_class_getInterfaces);
    register_native("java/lang/Class", "copyConstructors", "([Ljava/lang/reflect/Constructor;)[Ljava/lang/reflect/Constructor;", native_class_copyMembers);
    register_native("java/lang/Class", "copyMethods", "([Ljava/lang/reflect/Method;)[Ljava/lang/reflect/Method;", native_class_copyMembers);
    register_native("java/lang/Class", "copyFields", "([Ljava/lang/reflect/Field;)[Ljava/lang/reflect/Field;", native_class_copyMembers);
    register_native("java/lang/Class", "getDeclaredConstructors0", "(Z)[Ljava/lang/reflect/Constructor;", native_class_getDeclaredConstructors0);
    register_native("java/lang/Class", "getDeclaredMethods0", "(Z)[Ljava/lang/reflect/Method;", native_class_getDeclaredMethods0);
    register_native("java/lang/Class", "getDeclaredFields0", "(Z)[Ljava/lang/reflect/Field;", native_class_getDeclaredFields0);
    register_native("java/lang/Class", "getDeclaredMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", native_class_getDeclaredMethod);
    register_native("java/lang/Class", "getMethod", "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", native_class_getMethod);
    register_native("java/lang/Class", "getDeclaredConstructor", "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", native_class_getDeclaredConstructor);
    register_native("java/lang/Class", "getConstructor", "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", native_class_getConstructor);
    register_native("java/lang/Class", "getDeclaredField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;", native_class_getDeclaredField);
    register_native("java/lang/Class", "getField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;", native_class_getField);
    register_native("java/lang/reflect/Field", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", native_field_get);
    register_native("java/lang/reflect/Field", "getInt", "(Ljava/lang/Object;)I", native_field_getIntW);
    register_native("java/lang/reflect/Field", "getLong", "(Ljava/lang/Object;)J", native_field_getLongW);
    register_native("java/lang/reflect/Field", "getBoolean", "(Ljava/lang/Object;)Z", native_field_getBooleanW);
    register_native("java/lang/reflect/Field", "getDouble", "(Ljava/lang/Object;)D", native_field_getDoubleW);
    register_native("java/lang/reflect/Field", "getFloat", "(Ljava/lang/Object;)F", native_field_getFloatW);
    register_native("java/lang/reflect/Field", "getShort", "(Ljava/lang/Object;)S", native_field_getShortW);
    register_native("java/lang/reflect/Field", "getChar", "(Ljava/lang/Object;)C", native_field_getCharW);
    register_native("java/lang/reflect/Field", "getByte", "(Ljava/lang/Object;)B", native_field_getByteW);
    register_native("java/lang/reflect/Field", "setFloat", "(Ljava/lang/Object;F)V", native_field_setFloatW);
    register_native("java/lang/reflect/Field", "setShort", "(Ljava/lang/Object;S)V", native_field_setShortW);
    register_native("java/lang/reflect/Field", "setChar", "(Ljava/lang/Object;C)V", native_field_setCharW);
    register_native("java/lang/reflect/Field", "setByte", "(Ljava/lang/Object;B)V", native_field_setByteW);
    register_native("java/lang/reflect/Field", "setInt", "(Ljava/lang/Object;I)V", native_field_setIntW);
    register_native("java/lang/reflect/Field", "setLong", "(Ljava/lang/Object;J)V", native_field_setLongW);
    register_native("java/lang/reflect/Field", "setBoolean", "(Ljava/lang/Object;Z)V", native_field_setBooleanW);
    register_native("java/lang/reflect/Field", "setDouble", "(Ljava/lang/Object;D)V", native_field_setDoubleW);
    register_native("java/lang/reflect/Field", "set", "(Ljava/lang/Object;Ljava/lang/Object;)V", native_field_set);
    register_native("jdk/internal/reflect/ReflectionFactory", "newConstructorForSerialization", "(Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", native_serialization_constructor);
    register_native("java/io/ObjectStreamClass", "hasReadResolveMethod", "()Z", native_osc_hasReadResolveMethod);
    register_native("java/io/ObjectStreamClass", "invokeReadResolve", "(Ljava/lang/Object;)Ljava/lang/Object;", native_osc_invokeReadResolve);
    register_native("java/lang/reflect/Constructor", "newInstance", "([Ljava/lang/Object;)Ljava/lang/Object;", native_constructor_newInstance);
    register_native("java/lang/reflect/Method", "equals", "(Ljava/lang/Object;)Z", native_member_equals);
    register_native("java/lang/reflect/Constructor", "equals", "(Ljava/lang/Object;)Z", native_member_equals);
    register_native("java/lang/reflect/Field", "equals", "(Ljava/lang/Object;)Z", native_member_equals);
    register_native("java/lang/reflect/Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", native_method_invoke);
    register_native("jdk/internal/reflect/Reflection", "getCallerClass", "()Ljava/lang/Class;", native_reflection_getCallerClass);
    register_native("java/lang/String", "<init>", "()V", native_string_init_empty);
    register_native("java/lang/String", "<init>", "(Ljava/lang/String;)V", native_string_init_str);
    register_native("java/lang/String", "<init>", "([C)V", native_string_init_chars);
    register_native("java/lang/String", "<init>", "([CII)V", native_string_init_chars_range);
    register_native("java/lang/String", "<init>", "([B)V", native_string_init_bytes);
    register_native("java/lang/String", "<init>", "([BII)V", native_string_init_bytes_range);
    register_native("java/lang/String", "<init>", "([BIII)V", native_string_init_hibyte4);
    register_native("java/lang/String", "<init>", "([III)V", native_string_init_codepoints);
    register_native("java/lang/String", "<init>", "([BI)V", native_string_init_hibyte2);
    register_native("java/lang/String", "<init>", "([BLjava/nio/charset/Charset;)V", native_string_init_bytes);
    register_native("java/lang/String", "<init>", "([BIILjava/nio/charset/Charset;)V", native_string_init_bytes_range);
    register_native("java/lang/String", "valueOf", "([C)Ljava/lang/String;", native_string_valueOf_chars);
    register_native("java/lang/String", "copyValueOf", "([C)Ljava/lang/String;", native_string_valueOf_chars);
    register_native("java/lang/String", "toCharArray", "()[C", native_string_toCharArray);
    register_native("java/lang/String", "getBytes", "(II[BI)V", native_string_getBytes_range);
    register_native("java/lang/String", "getChars", "(II[CI)V", native_string_getChars);
    register_native("java/lang/String", "indexOf", "(II)I", native_string_indexOf_char_from);
    register_native("java/lang/String", "indexOf", "(Ljava/lang/String;I)I", native_string_indexOf_str_from);
    register_native("java/lang/String", "lastIndexOf", "(II)I", native_string_lastIndexOf_char_from);
    register_native("java/lang/String", "lastIndexOf", "(Ljava/lang/String;I)I", native_string_lastIndexOf_str_from);
    register_native("java/lang/String", "startsWith", "(Ljava/lang/String;I)Z", native_string_startsWith_from);
    register_native("java/lang/String", "getBytes", "()[B", native_string_getBytes);
    register_native("java/lang/String", "isLatin1", "()Z", native_string_isLatin1);
    register_native("java/lang/String", "coder", "()B", native_string_coder);
    register_native("java/lang/String", "value", "()[B", native_string_value);
    register_native("java/lang/StringCoding", "countNonZeroAscii", "(Ljava/lang/String;)I", native_stringcoding_countNonZeroAscii);
    register_native("java/lang/String", "newStringNoRepl", "([BLjava/nio/charset/Charset;)Ljava/lang/String;", native_string_newNoRepl);
    register_native("java/lang/String", "newStringUTF8NoRepl", "([BIIZ)Ljava/lang/String;", native_string_newUTF8NoRepl);
    register_native("java/lang/String", "getBytesNoRepl", "(Ljava/lang/String;Ljava/nio/charset/Charset;)[B", native_string_getBytes);
    register_native("java/lang/String", "getBytesUTF8NoRepl", "(Ljava/lang/String;)[B", native_string_getBytes);
    register_native("java/lang/String", "getBytes", "(Ljava/nio/charset/Charset;)[B", native_string_getBytes);
    register_native("java/lang/String", "getBytes", "(Ljava/lang/String;)[B", native_string_getBytes);
    register_native("java/lang/String", "valueOf", "(C)Ljava/lang/String;", native_string_valueOf_char);
    register_native("java/lang/Character", "toString", "(C)Ljava/lang/String;", native_string_valueOf_char);
    register_native("java/lang/Character", "toString", "(I)Ljava/lang/String;", native_string_valueOf_codepoint);
    register_native("java/lang/String", "<init>", "([BLjava/lang/String;)V", native_string_init_bytes);
    register_native("java/lang/String", "<init>", "([BIILjava/lang/String;)V", native_string_init_bytes_range);
    register_native("java/lang/String", "strip", "()Ljava/lang/String;", native_string_strip);
    register_native("java/lang/String", "codePointBefore", "(I)I", native_string_codePointBefore);
    register_native("java/lang/String", "codePointCount", "(II)I", native_string_codePointCount);
    register_native("java/lang/String", "offsetByCodePoints", "(II)I", native_string_offsetByCodePoints);
    register_native("java/lang/String", "codePoints", "()Ljava/util/stream/IntStream;", native_string_codePoints);
    register_native("java/lang/String", "compareToIgnoreCase", "(Ljava/lang/String;)I", native_string_compareToIgnoreCase);
    register_native("java/lang/StringConcatHelper", "concat", "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", native_sch_concat);
    register_native("java/lang/StringConcatHelper", "simpleConcat", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/String;", native_sch_simpleConcat);
    register_native("java/lang/System$1", "concat", "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", native_jla_concat);
    register_native("java/lang/String$CaseInsensitiveComparator", "compare", "(Ljava/lang/String;Ljava/lang/String;)I", native_string_cic_compare);
    register_native("java/lang/String", "contentEquals", "(Ljava/lang/CharSequence;)Z", native_string_contentEquals);
    register_native("java/lang/String", "contentEquals", "(Ljava/lang/StringBuffer;)Z", native_string_contentEquals);
    register_native("java/lang/String", "regionMatches", "(ILjava/lang/String;II)Z", native_string_regionMatches);
    register_native("java/lang/String", "regionMatches", "(ZILjava/lang/String;II)Z", native_string_regionMatches);
    register_native("java/lang/String", "intern", "()Ljava/lang/String;", native_string_intern);
    register_native("java/lang/String", "indent", "(I)Ljava/lang/String;", native_string_indent);
    register_native("java/lang/String", "stripIndent", "()Ljava/lang/String;", native_string_stripIndent);
    register_native("java/lang/String", "translateEscapes", "()Ljava/lang/String;", native_string_translateEscapes);
    register_native("java/lang/String", "transform", "(Ljava/util/function/Function;)Ljava/lang/Object;", native_string_transform);
    register_native("java/security/Security$SecPropLoader", "loadMaster", "()V", native_secproploader_loadMaster);
    register_native("java/lang/Class", "isInstance", "(Ljava/lang/Object;)Z", native_class_isInstance);
    register_native("java/lang/Class", "isAssignableFrom", "(Ljava/lang/Class;)Z", native_class_isAssignableFrom);
    register_native("java/lang/Class", "getModule", "()Ljava/lang/Module;", native_class_getModule);
    register_native("java/lang/Module", "isExported", "(Ljava/lang/String;)Z", native_module_true);
    register_native("java/lang/Module", "isExported", "(Ljava/lang/String;Ljava/lang/Module;)Z", native_module_true);
    register_native("java/lang/Module", "isOpen", "(Ljava/lang/String;)Z", native_module_true);
    register_native("java/lang/Module", "isOpen", "(Ljava/lang/String;Ljava/lang/Module;)Z", native_module_true);
    register_native("java/lang/Module", "canRead", "(Ljava/lang/Module;)Z", native_module_true);
    register_native("java/lang/Module", "isNamed", "()Z", native_module_false);
    register_native("java/lang/Module", "getName", "()Ljava/lang/String;", native_module_null);
    register_native("java/lang/Module", "getDescriptor", "()Ljava/lang/module/ModuleDescriptor;", native_module_null);
    register_native("java/lang/Module", "getClassLoader", "()Ljava/lang/ClassLoader;", native_module_null);
    register_native("java/lang/System", "mapLibraryName", "(Ljava/lang/String;)Ljava/lang/String;", native_system_mapLibraryName);
    register_native("jdk/internal/util/StaticProperty", "userLanguage", "()Ljava/lang/String;", native_sp_userLanguage);
    register_native("jdk/internal/util/StaticProperty", "userScript", "()Ljava/lang/String;", native_sp_userScript);
    register_native("jdk/internal/util/StaticProperty", "userCountry", "()Ljava/lang/String;", native_sp_userCountry);
    register_native("jdk/internal/util/StaticProperty", "userVariant", "()Ljava/lang/String;", native_sp_userVariant);
    register_native("jdk/internal/util/StaticProperty", "javaHome", "()Ljava/lang/String;", native_sp_javaHome);
    register_native("jdk/internal/util/StaticProperty", "userHome", "()Ljava/lang/String;", native_sp_userHome);
    register_native("jdk/internal/util/StaticProperty", "userDir", "()Ljava/lang/String;", native_sp_userDir);
    register_native("jdk/internal/util/StaticProperty", "userName", "()Ljava/lang/String;", native_sp_userName);
    register_native("jdk/internal/util/StaticProperty", "nativeEncoding", "()Ljava/lang/String;", native_sp_nativeEncoding);
    register_native("jdk/internal/util/StaticProperty", "fileEncoding", "()Ljava/lang/String;", native_sp_fileEncoding);
    register_native("jdk/internal/util/StaticProperty", "jnuEncoding", "()Ljava/lang/String;", native_sp_jnuEncoding);
    register_native("jdk/internal/util/StaticProperty", "javaIoTmpDir", "()Ljava/lang/String;", native_sp_tmpdir);
    register_native("jdk/internal/util/StaticProperty", "osName", "()Ljava/lang/String;", native_sp_osName);
    register_native("jdk/internal/util/StaticProperty", "osArch", "()Ljava/lang/String;", native_sp_osArch);
    register_native("jdk/internal/util/StaticProperty", "osVersion", "()Ljava/lang/String;", native_sp_osVersion);
    register_native("jdk/internal/util/StaticProperty", "javaLibraryPath", "()Ljava/lang/String;", native_sp_javaLibraryPath);
    register_native("jdk/internal/util/StaticProperty", "sunBootLibraryPath", "()Ljava/lang/String;", native_sp_bootLibraryPath);
    register_native("jdk/internal/util/StaticProperty", "userLanguageDisplay", "()Ljava/lang/String;", native_sp_userLanguageDisplay);
    register_native("jdk/internal/util/StaticProperty", "userCountryDisplay", "()Ljava/lang/String;", native_sp_userCountryDisplay);
    register_native("jdk/internal/util/StaticProperty", "userLanguageFormat", "()Ljava/lang/String;", native_sp_userLanguageFormat);
    register_native("jdk/internal/util/StaticProperty", "userCountryFormat", "()Ljava/lang/String;", native_sp_userCountryFormat);
    register_native("java/math/BigDecimal", "valueOf", "(D)Ljava/math/BigDecimal;", native_bigdecimal_valueOf_double);
    register_native("java/math/BigDecimal", "toString", "()Ljava/lang/String;", native_bigdecimal_toString);
    register_native("java/lang/String", "stripLeading", "()Ljava/lang/String;", native_string_stripLeading);
    register_native("java/lang/String", "stripTrailing", "()Ljava/lang/String;", native_string_stripTrailing);
    register_native("java/lang/String", "chars", "()Ljava/util/stream/IntStream;", native_string_chars);
    register_native("java/lang/String", "lines", "()Ljava/util/stream/Stream;", native_string_lines);
    register_native("java/lang/StringBuilder", "indexOf", "(Ljava/lang/String;)I", native_sb_indexOf);
    register_native("java/lang/ClassLoader", "registerAsParallelCapable", "()Z", native_true);
    register_native("java/lang/Object", "clone", "()Ljava/lang/Object;", native_object_clone);
    register_native("java/lang/String", "format", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;", native_string_format_l);
    register_native("java/lang/Double", "doubleToRawLongBits", "(D)J", native_bits_identity);
    register_native("java/lang/Double", "longBitsToDouble", "(J)D", native_bits_identity);
    register_native("java/lang/Double", "doubleToLongBits", "(D)J", native_double_toLongBits);
    register_native("java/lang/Float", "floatToRawIntBits", "(F)I", native_bits_identity);
    register_native("java/lang/Float", "intBitsToFloat", "(I)F", native_bits_identity);
    register_native("java/lang/Float", "floatToIntBits", "(F)I", native_float_toIntBits);
    register_native("java/lang/String", "formatted", "([Ljava/lang/Object;)Ljava/lang/String;", native_string_formatted);
    register_native("java/util/Formatter", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/util/Formatter;", native_formatter_format);
    register_native("java/util/Formatter", "format", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/util/Formatter;", native_formatter_format_l);
    register_native("java/io/PrintWriter", "printf", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintWriter;", native_writer_printf);
    register_native("java/io/PrintWriter", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintWriter;", native_writer_printf);
    register_native("java/io/PrintStream", "printf", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintStream;", native_stream_printf);
    register_native("java/io/PrintStream", "format", "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintStream;", native_stream_printf);
    register_native("java/io/PrintStream", "printf", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintStream;", native_stream_printf_l);
    register_native("java/io/PrintStream", "format", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintStream;", native_stream_printf_l);
    register_native("java/io/PrintWriter", "printf", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintWriter;", native_writer_printf_l);
    register_native("java/io/PrintWriter", "format", "(Ljava/util/Locale;Ljava/lang/String;[Ljava/lang/Object;)Ljava/io/PrintWriter;", native_writer_printf_l);
    register_fileio_natives();
    register_nio_natives();
    register_net_natives();
    register_process_natives();
    register_trace_natives();
#ifndef _WIN32
    if (getenv("NABU_NIO_STRING") == NULL) register_unixfs_natives();
#endif
    register_sb_natives("java/lang/StringBuilder");
    register_sb_natives("java/lang/StringBuffer");
    for (int sbi = 0; sbi < 2; sbi++) {
        const char *sbc = sbi == 0 ? "java/lang/StringBuilder" : "java/lang/StringBuffer";
        register_native(sbc, "chars", "()Ljava/util/stream/IntStream;", native_sb_chars);
        register_native(sbc, "codePoints", "()Ljava/util/stream/IntStream;", native_sb_codePoints);
    }
    {   /* StringBuffer: the same natives as StringBuilder (no locking needed under the GIL) */
        static const struct { const char *name, *desc; void (*fn)(nabu_interp_frame_t *, void **, int); } both[] = {
            { "length", "()I", native_sb_length }, { "charAt", "(I)C", native_sb_charAt }, { "setLength", "(I)V", native_sb_setLength },
            { "<init>", "()V", native_sb_init }, { "<init>", "(Ljava/lang/String;)V", native_sb_init_str },
            { "toString", "()Ljava/lang/String;", native_sb_toString }, { "ensureCapacity", "(I)V", native_sb_ensureCapacity },
            { "capacity", "()I", native_sb_capacity }, { "indexOf", "(Ljava/lang/String;)I", native_sb_indexOf },
        };
        for (size_t i = 0; i < sizeof both / sizeof both[0]; i++) register_native("java/lang/StringBuffer", both[i].name, both[i].desc, both[i].fn);
        static const struct { const char *name, *args; void (*fn)(nabu_interp_frame_t *, void **, int); } fluent[] = {
            { "deleteCharAt", "(I)", native_sb_deleteCharAt }, { "append", "(Ljava/lang/String;)", native_sb_append_str }, { "append", "(I)", native_sb_append_int },
            { "append", "(J)", native_sb_append_long }, { "append", "(C)", native_sb_append_char }, { "append", "(Z)", native_sb_append_bool },
            { "append", "(D)", native_sb_append_double }, { "append", "(F)", native_sb_append_float }, { "append", "(Ljava/lang/CharSequence;)", native_sb_append_obj },
            { "append", "(Ljava/lang/Object;)", native_sb_append_obj }, { "append", "(Ljava/lang/CharSequence;II)", native_sb_append_seq_range },
            { "reverse", "()", native_sb_reverse }, { "insert", "(ILjava/lang/String;)", native_sb_insert }, { "delete", "(II)", native_sb_delete },
        };
        for (size_t i = 0; i < sizeof fluent / sizeof fluent[0]; i++) {
            char d[200]; snprintf(d, sizeof d, "%sLjava/lang/StringBuffer;", fluent[i].args);
            register_native("java/lang/StringBuffer", fluent[i].name, d, fluent[i].fn);
        }
    }
    register_native("java/lang/Class", "getModifiers", "()I", native_class_getModifiers);
    register_native("java/lang/Class", "isInterface", "()Z", native_class_isInterface);
    register_native("java/lang/ProcessHandleImpl", "getCurrentPid0", "()J", native_current_pid);
    register_native("java/lang/ProcessHandleImpl", "initNative", "()V", native_noop);
    register_native("java/beans/Introspector", "decapitalize", "(Ljava/lang/String;)Ljava/lang/String;", native_decapitalize);
    register_native("java/lang/reflect/Method", "getDefaultValue", "()Ljava/lang/Object;", native_method_getDefaultValue);
    register_native("java/lang/reflect/Array", "newInstance", "(Ljava/lang/Class;I)Ljava/lang/Object;", native_array_newInstance);
    register_native("java/lang/reflect/Array", "getLength", "(Ljava/lang/Object;)I", native_array_getLength);
    register_native("java/lang/reflect/Array", "getInt", "(Ljava/lang/Object;I)I", native_array_getInt);
    register_native("java/lang/reflect/Array", "setInt", "(Ljava/lang/Object;II)V", native_array_setInt);
    register_native("java/lang/reflect/Array", "get", "(Ljava/lang/Object;I)Ljava/lang/Object;", native_array_get);
    register_native("java/lang/reflect/Array", "set", "(Ljava/lang/Object;ILjava/lang/Object;)V", native_array_set);
    register_native("jdk/internal/reflect/Reflection", "verifyMemberAccess", "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/Class;I)Z", native_one);
    register_native("java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", nabu_interp_thread_currentThread);
    register_native("java/lang/Thread", "currentCarrierThread", "()Ljava/lang/Thread;", nabu_interp_thread_currentCarrierThread);
    register_native("java/lang/Thread", "setCurrentThread", "(Ljava/lang/Thread;)V", nabu_interp_thread_setCurrentThread);
    register_native("java/lang/Thread", "scopedValueCache", "()[Ljava/lang/Object;", nabu_interp_thread_scopedValueCache);
    register_native("java/lang/Thread", "setScopedValueCache", "([Ljava/lang/Object;)V", nabu_interp_thread_setScopedValueCache);
    register_native("java/lang/Thread", "ensureMaterializedForStackWalk", "(Ljava/lang/Object;)V", native_null_return);
    register_native("java/lang/Thread", "yield0", "()V", nabu_interp_thread_yield0);
    register_native("java/lang/Thread", "sleep0", "(J)V", nabu_interp_thread_sleepNanos);
    register_native("java/lang/Thread", "sleepNanos0", "(J)V", nabu_interp_thread_sleepNanos);
    register_native("java/lang/VirtualThread", "registerNatives", "()V", native_null_return);
    register_native("java/lang/VirtualThread", "notifyJvmtiStart", "()V", native_null_return);
    register_native("java/lang/VirtualThread", "notifyJvmtiEnd", "()V", native_null_return);
    register_native("java/lang/VirtualThread", "notifyJvmtiMount", "(Z)V", native_null_return);
    register_native("java/lang/VirtualThread", "notifyJvmtiUnmount", "(Z)V", native_null_return);
    register_native("java/lang/VirtualThread", "notifyJvmtiDisableSuspend", "(Z)V", native_null_return);
    register_native("java/lang/VirtualThread", "postPinnedEvent", "(Ljava/lang/String;)V", native_null_return);
    register_native("java/lang/VirtualThread", "takeVirtualThreadListToUnblock", "()Ljava/lang/VirtualThread;", nabu_interp_vthread_takeToUnblock);
    register_native("jdk/internal/vm/Continuation", "registerNatives", "()V", native_null_return);
    register_native("jdk/internal/vm/Continuation", "enterSpecial", "(Ljdk/internal/vm/Continuation;ZZ)V", nabu_interp_cont_enterSpecial);
    register_native("jdk/internal/vm/Continuation", "doYield", "()I", nabu_interp_cont_doYield);
    register_native("jdk/internal/vm/Continuation", "pin", "()V", nabu_interp_cont_pin);
    register_native("jdk/internal/vm/Continuation", "unpin", "()V", nabu_interp_cont_unpin);
    register_native("jdk/internal/vm/Continuation", "isPinned0", "(Ljdk/internal/vm/ContinuationScope;)I", nabu_interp_cont_isPinned0);
    register_native("jdk/internal/vm/ContinuationSupport", "isSupported0", "()Z", native_continuations_supported);
    register_native("java/lang/Thread", "start", "()V", nabu_interp_thread_start);
    /* an executor with a thread per task starts its threads with their container, which is not kept here */
    register_native("java/lang/Thread", "start", "(Ljdk/internal/vm/ThreadContainer;)V", nabu_interp_thread_start);
    register_native("java/lang/ThreadBuilders$BoundVirtualThread", "start", "(Ljdk/internal/vm/ThreadContainer;)V", nabu_interp_thread_start);
    register_native("java/lang/Thread", "join", "()V", nabu_interp_thread_join);
    register_native("java/lang/Thread", "join", "(J)V", nabu_interp_thread_join);
    if (!nabu_interp_continuations()) register_native("java/lang/Thread", "sleep", "(J)V", nabu_interp_thread_sleep);   /* with continuations the JDK's own sleep runs: a virtual thread parks instead */
    register_native("java/lang/Thread", "isAlive", "()Z", nabu_interp_thread_isAlive);
    register_native("java/lang/ref/Reference", "refersToImpl", "(Ljava/lang/Object;)Z", native_reference_refersTo);
    register_native("java/lang/ref/PhantomReference", "refersToImpl", "(Ljava/lang/Object;)Z", native_reference_refersTo);
    register_native("java/lang/ref/Reference", "clear0", "()V", native_reference_clear0);
    register_native("java/lang/ref/Reference", "get0", "()Ljava/lang/Object;", native_reference_get0);
    register_native("java/lang/ref/Reference", "get", "()Ljava/lang/Object;", native_reference_get0);
    register_native("java/lang/ref/Reference", "<init>", "(Ljava/lang/Object;Ljava/lang/ref/ReferenceQueue;)V", native_reference_init);
    register_native("java/lang/ref/ReferenceQueue", "poll", "()Ljava/lang/ref/Reference;", native_referenceQueue_poll);
    register_native("java/lang/ref/ReferenceQueue", "remove", "()Ljava/lang/ref/Reference;", native_referenceQueue_remove);
    register_native("java/lang/ref/ReferenceQueue", "remove", "(J)Ljava/lang/ref/Reference;", native_referenceQueue_remove);
    register_native("java/lang/Runtime", "gc", "()V", native_runtime_gc);
    register_native("java/lang/Class", "getDeclaredAnnotations", "()[Ljava/lang/annotation/Annotation;", native_class_getDeclaredAnnotations);
    register_native("java/lang/Class", "getAnnotations", "()[Ljava/lang/annotation/Annotation;", native_class_getAnnotations);
    register_native("java/lang/Class", "getAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_class_getAnnotation);
    register_native("java/lang/Class", "getDeclaredAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_class_getDeclaredAnnotation);
    register_native("java/lang/Class", "isAnnotationPresent", "(Ljava/lang/Class;)Z", native_class_isAnnotationPresent);
    register_native("java/lang/reflect/Method", "getDeclaredAnnotations", "()[Ljava/lang/annotation/Annotation;", native_method_getDeclaredAnnotations);
    register_native("java/lang/reflect/Method", "getAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_method_getAnnotation);
    register_native("java/lang/reflect/Method", "getDeclaredAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_method_getAnnotation);
    register_native("java/lang/reflect/Method", "isAnnotationPresent", "(Ljava/lang/Class;)Z", native_method_isAnnotationPresent);
    register_native("java/lang/reflect/Method", "getAnnotations", "()[Ljava/lang/annotation/Annotation;", native_method_getDeclaredAnnotations);
    register_native("java/lang/reflect/Method", "getParameterAnnotations", "()[[Ljava/lang/annotation/Annotation;", native_method_getParameterAnnotations);
    register_native("java/lang/reflect/Constructor", "getDeclaredAnnotations", "()[Ljava/lang/annotation/Annotation;", native_ctor_getDeclaredAnnotations);
    register_native("java/lang/reflect/Constructor", "getAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_ctor_getAnnotation);
    register_native("java/lang/reflect/Constructor", "getDeclaredAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_ctor_getAnnotation);
    register_native("java/lang/reflect/Constructor", "isAnnotationPresent", "(Ljava/lang/Class;)Z", native_ctor_isAnnotationPresent);
    register_native("java/lang/reflect/Constructor", "getAnnotations", "()[Ljava/lang/annotation/Annotation;", native_ctor_getDeclaredAnnotations);
    register_native("java/lang/reflect/Constructor", "getParameterAnnotations", "()[[Ljava/lang/annotation/Annotation;", native_ctor_getParameterAnnotations);
    register_native("java/lang/reflect/Field", "getDeclaredAnnotations", "()[Ljava/lang/annotation/Annotation;", native_field_getDeclaredAnnotations);
    register_native("java/lang/reflect/Method", "getAnnotatedParameterTypes", "()[Ljava/lang/reflect/AnnotatedType;", native_method_getAnnotatedParameterTypes);
    register_native("java/lang/reflect/Method", "getAnnotatedReturnType", "()Ljava/lang/reflect/AnnotatedType;", native_method_getAnnotatedReturnType);
    register_native("java/lang/reflect/Constructor", "getAnnotatedParameterTypes", "()[Ljava/lang/reflect/AnnotatedType;", native_ctor_getAnnotatedParameterTypes);
    register_native("java/lang/reflect/Field", "getAnnotatedType", "()Ljava/lang/reflect/AnnotatedType;", native_field_getAnnotatedType);
    register_native("nabu/AnnotatedTypeImpl", "getType", "()Ljava/lang/reflect/Type;", native_at_getType);
    register_native("nabu/AnnotatedTypeImpl", "getAnnotations", "()[Ljava/lang/annotation/Annotation;", native_at_getAnnotations);
    register_native("nabu/AnnotatedTypeImpl", "getDeclaredAnnotations", "()[Ljava/lang/annotation/Annotation;", native_at_getAnnotations);
    register_native("nabu/AnnotatedTypeImpl", "getAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_at_getAnnotation);
    register_native("nabu/AnnotatedTypeImpl", "getDeclaredAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_at_getAnnotation);
    register_native("nabu/AnnotatedTypeImpl", "isAnnotationPresent", "(Ljava/lang/Class;)Z", native_at_isAnnotationPresent);
    register_native("nabu/AnnotatedTypeImpl", "getAnnotatedOwnerType", "()Ljava/lang/reflect/AnnotatedType;", native_at_null);
    register_native("nabu/AnnotatedTypeImpl", "getAnnotationsByType", "(Ljava/lang/Class;)[Ljava/lang/annotation/Annotation;", native_at_noAnnotations);
    register_native("java/lang/reflect/Field", "getAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_field_getAnnotation);
    register_native("java/lang/reflect/Field", "getDeclaredAnnotation", "(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;", native_field_getAnnotation);
    register_native("java/lang/reflect/Field", "isAnnotationPresent", "(Ljava/lang/Class;)Z", native_field_isAnnotationPresent);
    register_native("java/lang/reflect/Field", "getAnnotations", "()[Ljava/lang/annotation/Annotation;", native_field_getDeclaredAnnotations);
    register_native("NabuAnnotationHandler", "invoke", "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;", native_annotation_invoke);
    register_native("java/lang/ref/Reference", "refersTo0", "(Ljava/lang/Object;)Z", native_reference_refersTo);
    register_native("java/lang/ref/PhantomReference", "refersTo0", "(Ljava/lang/Object;)Z", native_reference_refersTo);
    register_native("jdk/internal/reflect/Reflection", "registerFieldsToFilter", "(Ljava/lang/Class;Ljava/util/Set;)V", native_nothing);
    register_native("jdk/internal/reflect/Reflection", "registerMethodsToFilter", "(Ljava/lang/Class;Ljava/util/Set;)V", native_nothing);
    register_native("jdk/internal/misc/VM", "getSavedProperty", "(Ljava/lang/String;)Ljava/lang/String;", native_null);
    register_native("jdk/internal/invoke/MhUtil", "findVarHandle", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_mhutil_findVarHandle);
    register_native("jdk/internal/invoke/MhUtil", "findVarHandle", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_mhutil_findVarHandle4);
    register_native("jdk/internal/invoke/MhUtil", "findStaticVarHandle", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_mhutil_findStaticVarHandle);
    {
        const char *L = "java/lang/invoke/MethodHandles$Lookup", *MH = "java/lang/invoke/MethodHandle", *MHS = "java/lang/invoke/MethodHandles";
        register_native(L, "revealDirect", "(Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandleInfo;", native_lookup_revealDirect);
        { const char *I = "nabu/MethodHandleInfoImpl";
          register_native(I, "getReferenceKind", "()I", native_mhi_kind); register_native(I, "getDeclaringClass", "()Ljava/lang/Class;", native_mhi_class);
          register_native(I, "getName", "()Ljava/lang/String;", native_mhi_name); register_native(I, "getMethodType", "()Ljava/lang/invoke/MethodType;", native_mhi_type);
          register_native(I, "reflectAs", "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/reflect/Member;", native_mhi_reflectAs);
          register_native(I, "getModifiers", "()I", native_mhi_modifiers); register_native(I, "toString", "()Ljava/lang/String;", native_mhi_toString); }
        register_native(L, "findStatic", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_lookup_findStatic);
        register_native(L, "findVirtual", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_lookup_findVirtual);
        register_native(L, "findSpecial", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_lookup_findSpecial);
        register_native(L, "findConstructor", "(Ljava/lang/Class;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_lookup_findConstructor);
        register_native(L, "findGetter", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_lookup_findGetter);
        register_native(L, "findSetter", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_lookup_findSetter);
        register_native(L, "findStaticGetter", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_lookup_findStaticGetter);
        register_native(L, "findStaticSetter", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_lookup_findStaticSetter);
        register_native(L, "unreflect", "(Ljava/lang/reflect/Method;)Ljava/lang/invoke/MethodHandle;", native_lookup_unreflect);
        register_native(L, "unreflectConstructor", "(Ljava/lang/reflect/Constructor;)Ljava/lang/invoke/MethodHandle;", native_lookup_unreflect);
        register_native(L, "unreflectGetter", "(Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;", native_lookup_unreflectGetter);
        register_native(L, "unreflectSetter", "(Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;", native_lookup_unreflectSetter);
        register_native(L, "bind", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_lookup_bind);
        register_native(MH, "bindTo", "(Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;", native_mh_bindTo);
        register_native(MH, "asType", "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_mh_asType);
        register_native(MH, "asSpreader", "(Ljava/lang/Class;I)Ljava/lang/invoke/MethodHandle;", native_mh_asSpreader);
        register_native(MH, "asSpreader", "(ILjava/lang/Class;I)Ljava/lang/invoke/MethodHandle;", native_mh_asSpreader);
        register_native(MH, "asCollector", "(Ljava/lang/Class;I)Ljava/lang/invoke/MethodHandle;", native_mh_asCollector);
        register_native(MH, "asCollector", "(ILjava/lang/Class;I)Ljava/lang/invoke/MethodHandle;", native_mh_asCollector);
        register_native(MH, "withVarargs", "(Z)Ljava/lang/invoke/MethodHandle;", native_mh_self);
        register_native(MH, "asFixedArity", "()Ljava/lang/invoke/MethodHandle;", native_mh_self);
        register_native(MH, "invokeWithArguments", "([Ljava/lang/Object;)Ljava/lang/Object;", nabu_interp_mh_invokeWithArguments);
        register_native(MH, "invokeWithArguments", "(Ljava/util/List;)Ljava/lang/Object;", nabu_interp_mh_invokeWithArguments);
        register_native(MHS, "insertArguments", "(Ljava/lang/invoke/MethodHandle;I[Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;", native_mhs_insertArguments);
        register_native(MHS, "dropArguments", "(Ljava/lang/invoke/MethodHandle;I[Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_dropArguments);
        register_native(MHS, "filterReturnValue", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_filterReturnValue);
        register_native(MHS, "filterArguments", "(Ljava/lang/invoke/MethodHandle;I[Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_filterArguments);
        register_native(MHS, "constant", "(Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;", native_mhs_constant);
        register_native(MHS, "identity", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_identity);
        register_native(MHS, "guardWithTest", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_guardWithTest);
        register_native(MHS, "explicitCastArguments", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_mhs_explicitCast);
        register_native(MHS, "permuteArguments", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;[I)Ljava/lang/invoke/MethodHandle;", native_mhs_permuteArguments);
        register_native(MHS, "foldArguments", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_foldArguments);
        register_native(MHS, "foldArguments", "(Ljava/lang/invoke/MethodHandle;ILjava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_foldArguments);
        register_native(MHS, "collectArguments", "(Ljava/lang/invoke/MethodHandle;ILjava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_collectArguments);
        register_native(MHS, "catchException", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_catchException);
        register_native("java/lang/reflect/AccessibleObject", "checkCanSetAccessible", "(Ljava/lang/Class;Ljava/lang/Class;Z)Z", native_check_can_set_accessible);
        register_native("java/lang/invoke/StringConcatFactory", "makeConcatWithConstants", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;", native_concat_withConstants);
        register_native("java/lang/invoke/StringConcatFactory", "makeConcat", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", native_concat_make);
        register_native(MHS, "exactInvoker", "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_mhs_invoker);
        register_native(MHS, "invoker", "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_mhs_invoker);
        register_native("java/lang/invoke/MutableCallSite", "dynamicInvoker", "()Ljava/lang/invoke/MethodHandle;", native_callsite_dynamicInvoker);
        register_native("java/lang/invoke/VolatileCallSite", "dynamicInvoker", "()Ljava/lang/invoke/MethodHandle;", native_callsite_dynamicInvoker);
        /* setTarget checks the type by identity, and the types of handles made here are not interned */
        register_native("java/lang/invoke/MutableCallSite", "setTarget", "(Ljava/lang/invoke/MethodHandle;)V", native_callsite_setTarget);
        register_native("java/lang/invoke/VolatileCallSite", "setTarget", "(Ljava/lang/invoke/MethodHandle;)V", native_callsite_setTarget);
        register_native(MHS, "dropReturn", "(Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_dropReturn);
        register_native(MH, "asVarargsCollector", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mh_self);
        register_native(MHS, "arrayElementGetter", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_arrayElementGetter);
        register_native(MHS, "arrayElementSetter", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_arrayElementSetter);
        register_native(MHS, "arrayLength", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_arrayLength);
        register_native(MHS, "throwException", "(Ljava/lang/Class;Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_throwException);
        register_native(MHS, "countedLoop", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_countedLoop);
        register_native(MHS, "countedLoop", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_countedLoop4);
        register_native(MHS, "whileLoop", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_whileLoop);
        register_native(MHS, "doWhileLoop", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_doWhileLoop);
        register_native(MHS, "iteratedLoop", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_iteratedLoop);
        register_native(MHS, "loop", "([[Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_loop);
        register_native(MHS, "tryFinally", "(Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_tryFinally);
        register_native(MHS, "tableSwitch", "(Ljava/lang/invoke/MethodHandle;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/MethodHandle;", native_mhs_tableSwitch);
        register_native("java/lang/invoke/MethodHandleProxies", "asInterfaceInstance", "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;", native_mhp_asInterfaceInstance);
        register_native("java/lang/invoke/MethodHandleProxies", "isWrapperInstance", "(Ljava/lang/Object;)Z", native_mhp_isWrapperInstance);
        register_native("java/lang/invoke/MethodHandleProxies", "wrapperInstanceTarget", "(Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;", native_mhp_wrapperInstanceTarget);
        register_native("java/lang/invoke/MethodHandleProxies", "wrapperInstanceType", "(Ljava/lang/Object;)Ljava/lang/Class;", native_mhp_wrapperInstanceType);
        register_native(MHS, "zero", "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;", native_mhs_zero);
        register_native(MHS, "empty", "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", native_mhs_empty);
        register_native(MHS, "publicLookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", native_mh_lookup);
    }
    register_native("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", native_mh_lookup);
    register_native("java/lang/invoke/MethodHandles", "privateLookupIn", "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/invoke/MethodHandles$Lookup;", native_mh_privateLookupIn);
    register_native("java/lang/invoke/VarHandle", "withInvokeExactBehavior", "()Ljava/lang/invoke/VarHandle;", native_mh_self);
    register_native("java/lang/invoke/VarHandle", "withInvokeBehavior", "()Ljava/lang/invoke/VarHandle;", native_mh_self);
    register_native("java/lang/invoke/MethodHandles", "byteArrayViewVarHandle", "(Ljava/lang/Class;Ljava/nio/ByteOrder;)Ljava/lang/invoke/VarHandle;", native_mh_byteArrayViewVarHandle);
    register_native("java/lang/invoke/MethodHandles", "arrayElementVarHandle", "(Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_mh_arrayElementVarHandle);
    register_native("java/lang/invoke/MethodHandles$Lookup", "findVarHandle", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_lookup_findVarHandle);
    register_native("java/lang/invoke/MethodHandles$Lookup", "findStaticVarHandle", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;", native_lookup_findStaticVarHandle);
    register_native("java/util/concurrent/ForkJoinPool", "managedBlock", "(Ljava/util/concurrent/ForkJoinPool$ManagedBlocker;)V", nabu_interp_managed_block);
    register_native("java/lang/String", "join", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;I)Ljava/lang/String;", native_string_join5);
    register_native("java/lang/Runtime", "availableProcessors", "()I", native_availableProcessors);
    register_native("java/lang/Runtime", "freeMemory", "()J", native_runtime_freeMemory);
    register_native("java/lang/Runtime", "totalMemory", "()J", native_runtime_totalMemory);
    register_native("java/lang/Runtime", "maxMemory", "()J", native_runtime_totalMemory);
    register_native("java/lang/System", "getenv", "()Ljava/util/Map;", native_system_getenv_all);
    register_native("jdk/internal/access/SharedSecrets", "getJavaLangAccess", "()Ljdk/internal/access/JavaLangAccess;", native_getJavaLangAccess);
    register_native("jdk/internal/ref/CleanerFactory", "cleaner", "()Ljava/lang/ref/Cleaner;", native_cleaner);
    register_native("java/lang/ref/Cleaner$Cleanable", "clean", "()V", native_cleanable_clean);
    register_native("java/lang/ref/Cleaner", "register", "(Ljava/lang/Object;Ljava/lang/Runnable;)Ljava/lang/ref/Cleaner$Cleanable;", native_cleaner_register);
    register_native("java/lang/Thread", "yield", "()V", native_thread_yield);
    register_native("java/lang/Thread", "onSpinWait", "()V", native_thread_yield);
    register_native("java/lang/ThreadGroup", "getMaxPriority", "()I", native_ten);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseAndInt", "(Ljava/lang/Object;JI)I", native_unsafe_getAndBitwiseAndInt);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseAndLong", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndBitwiseAndLong);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseOrLong", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndBitwiseOrLong);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseXorLong", "(Ljava/lang/Object;JJ)J", native_unsafe_getAndBitwiseXorLong);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseOrInt", "(Ljava/lang/Object;JI)I", native_unsafe_getAndBitwiseOrInt);
    register_native("jdk/internal/misc/Unsafe", "getAndBitwiseXorInt", "(Ljava/lang/Object;JI)I", native_unsafe_getAndBitwiseXorInt);
    register_native("jdk/internal/vm/SharedThreadContainer", "create", "(Ljava/lang/String;)Ljdk/internal/vm/SharedThreadContainer;", native_container_create);
    register_native("jdk/internal/vm/SharedThreadContainer", "start", "(Ljava/lang/Thread;)V", native_thread_start_of);
    register_native("jdk/internal/vm/SharedThreadContainer", "close", "()V", native_nothing);
    register_native("java/lang/Thread", "getState", "()Ljava/lang/Thread$State;", nabu_interp_thread_getState);
    register_native("java/lang/Thread", "interrupt", "()V", nabu_interp_thread_interrupt);
    register_native("java/lang/Thread", "isInterrupted", "()Z", nabu_interp_thread_isInterrupted);
    register_native("java/lang/Thread", "isInterrupted", "(Z)Z", nabu_interp_thread_isInterrupted);
    register_native("java/lang/Thread", "interrupted", "()Z", nabu_interp_thread_interrupted);
    register_native("jdk/internal/misc/Unsafe", "park", "(ZJ)V", nabu_interp_unsafe_park);
    register_native("jdk/internal/misc/Unsafe", "unpark", "(Ljava/lang/Object;)V", nabu_interp_unsafe_unpark);
    register_native("java/lang/Thread", "getThreadGroup", "()Ljava/lang/ThreadGroup;", native_null_return);
    register_native("java/lang/Thread$ThreadIdentifiers", "next", "()J", nabu_interp_thread_next_id);
    register_native("java/lang/Thread", "genThreadName", "()Ljava/lang/String;", nabu_interp_thread_gen_name);
    register_native("jdk/internal/misc/VM", "isBooted", "()Z", native_one);
    register_native("java/lang/Object", "wait", "()V", nabu_interp_object_wait);
    register_native("java/lang/Object", "wait", "(J)V", nabu_interp_object_wait);
    register_native("java/lang/Object", "notify", "()V", nabu_interp_object_notify);
    register_native("java/lang/Object", "notifyAll", "()V", nabu_interp_object_notifyAll);
    register_native("java/lang/Thread", "holdsLock", "(Ljava/lang/Object;)Z", nabu_interp_thread_holdsLock);
    register_native("java/lang/Class", "getClassLoader", "()Ljava/lang/ClassLoader;", native_class_getClassLoader);
    register_native("java/lang/Thread", "getContextClassLoader", "()Ljava/lang/ClassLoader;", native_thread_getContextClassLoader);
    register_native("java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", native_classloader_loadClass);
    register_native("java/lang/ClassLoader", "defineClass", "(Ljava/lang/String;[BII)Ljava/lang/Class;", native_classloader_defineClass);
    register_native("java/lang/ClassLoader", "defineClass", "(Ljava/lang/String;[BIILjava/security/ProtectionDomain;)Ljava/lang/Class;", native_classloader_defineClass);
    register_native("java/lang/ClassLoader", "findLoadedClass", "(Ljava/lang/String;)Ljava/lang/Class;", native_classloader_findLoadedClass);
    register_native("java/lang/ClassLoader", "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", native_classloader_findClass);
    register_native("java/lang/ClassLoader", "findBootstrapClassOrNull", "(Ljava/lang/String;)Ljava/lang/Class;", native_classloader_findClass);
    register_native("java/lang/ClassLoader", "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", native_classloader_findClass);
    register_native("java/lang/ClassLoader", "getParent", "()Ljava/lang/ClassLoader;", native_cl_getParent);
    register_native("java/lang/ClassLoader", "getName", "()Ljava/lang/String;", native_cl_getName);
    register_native("java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", native_classloader_loadClass2);
    register_native("java/lang/Class", "isHidden", "()Z", native_class_isHidden);
    register_native("java/lang/invoke/MethodHandles$Lookup", "defineHiddenClass", "([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;", native_lookup_defineHiddenClass);
    register_native("java/lang/Class", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", native_class_getResourceAsStream);
    register_native("java/lang/Module", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", native_loader_getResourceAsStream);
    register_native("java/lang/Class", "getPackage", "()Ljava/lang/Package;", native_class_getPackage);
    register_native("java/lang/ModuleLayer", "boot", "()Ljava/lang/ModuleLayer;", native_modulelayer_boot);
    register_native("java/lang/management/ManagementFactory", "loadNativeLib", "()V", native_noop_void);
    register_native("sun/management/VMManagementImpl", "getVersion0", "()Ljava/lang/String;", native_mgmt_version);
    register_native("sun/management/VMManagementImpl", "initOptionalSupportFields", "()V", native_noop_void);
    register_native("sun/management/VMManagementImpl", "getStartupTime", "()J", native_mgmt_zero);
    register_native("sun/management/VMManagementImpl", "getUptime0", "()J", native_mgmt_zero);
    register_native("sun/management/VMManagementImpl", "getVmArguments0", "()[Ljava/lang/String;", native_mgmt_no_args);
    register_native("java/util/ResourceBundle", "getBundle", "(Ljava/lang/String;)Ljava/util/ResourceBundle;", native_resourcebundle_getBundle);
    register_native("java/util/ResourceBundle", "getBundle", "(Ljava/lang/String;Ljava/util/Locale;)Ljava/util/ResourceBundle;", native_resourcebundle_getBundle);
    register_native("java/util/ResourceBundle", "getBundle", "(Ljava/lang/String;Ljava/util/Locale;Ljava/lang/ClassLoader;)Ljava/util/ResourceBundle;", native_resourcebundle_getBundle);
    register_native("java/lang/ClassLoader", "getResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", native_loader_getResourceAsStream);
    register_native("java/lang/ClassLoader", "getSystemResourceAsStream", "(Ljava/lang/String;)Ljava/io/InputStream;", native_loader_getSystemResourceAsStream);
    register_native("java/lang/ClassLoader", "getResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", native_loader_getResources);
    register_native("java/lang/ClassLoader", "findResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", native_loader_getResources);
    register_native("java/lang/ClassLoader", "getResource", "(Ljava/lang/String;)Ljava/net/URL;", native_loader_getResource);
    register_native("java/lang/ClassLoader", "findResource", "(Ljava/lang/String;)Ljava/net/URL;", native_loader_getResource);
    /* Module-based ServiceLoader */
    register_native("java/util/ServiceLoader", "load", "(Ljava/lang/ModuleLayer;Ljava/lang/Class;)Ljava/util/ServiceLoader;", native_sl_loadModule);
    /* Arrays */
    register_native("java/util/Arrays", "copyOf", "([II)[I", native_arrays_copyOf_int);
    register_native("java/util/Arrays", "copyOf", "([Ljava/lang/Object;I)[Ljava/lang/Object;", native_arrays_copyOf_obj);
    register_native("java/util/Arrays", "copyOf", "([Ljava/lang/Object;ILjava/lang/Class;)[Ljava/lang/Object;", native_arrays_copyOf_obj);
    register_native("java/util/Arrays", "sort", "([I)V", native_arrays_sort_int);
    register_native("java/lang/String", "replace", "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Ljava/lang/String;", native_string_replace_str);
    register_native("java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", native_cl_handle);
    /* ServiceLoader shim */
    register_native("java/util/ServiceLoader", "load", "(Ljava/lang/Class;)Ljava/util/ServiceLoader;", native_sl_load);
    register_native("java/util/ServiceLoader", "loadInstalled", "(Ljava/lang/Class;)Ljava/util/ServiceLoader;", native_sl_load);   /* the locale data of jdk.localedata */
    register_native("java/util/ServiceLoader", "load", "(Ljava/lang/Class;Ljava/lang/ClassLoader;)Ljava/util/ServiceLoader;", native_sl_load2);
    register_native("java/util/ServiceLoader", "iterator", "()Ljava/util/Iterator;", native_sl_iterator);
    register_native("java/util/ServiceLoader", "stream", "()Ljava/util/stream/Stream;", native_sl_stream);
    register_native("NabuServiceProviderHandler", "invoke", "(Ljava/lang/Object;Ljava/lang/reflect/Method;[Ljava/lang/Object;)Ljava/lang/Object;", native_provider_invoke);
    register_native("java/util/Iterator", "hasNext", "()Z", native_sl_hasNext);
    register_native("java/util/Iterator", "next", "()Ljava/lang/Object;", native_sl_next);
    /* BootLoader */
    register_native("jdk/internal/loader/BootLoader", "loadClassOrNull", "(Ljava/lang/String;)Ljava/lang/Class;", native_bootloader_loadClassOrNull);
    register_native("jdk/internal/loader/BootLoader", "loadClass", "(Ljava/lang/Module;Ljava/lang/String;)Ljava/lang/Class;", native_bootloader_loadClass);
    register_native("jdk/internal/loader/BootLoader", "getUnnamedModule", "()Ljava/lang/Module;", native_null_return);
    register_native("jdk/internal/loader/BootLoader", "hasClassPath", "()Z", native_true);
    register_native("sun/management/MemoryImpl", "getMemoryUsage0", "(Z)Ljava/lang/management/MemoryUsage;", native_memoryImpl_getMemoryUsage0);
    register_native("sun/management/VMManagementImpl", "getLiveThreadCount", "()I", native_live_thread_count);
    register_native("java/io/PrintStream", "close", "()V", native_std_close);
    register_native("java/io/PrintStream", "checkError", "()Z", native_std_checkError);
    register_native("java/util/prefs/FileSystemPreferences", "lockFile0", "(Ljava/lang/String;IZ)[I", native_prefs_lockFile0);
    register_native("java/util/prefs/FileSystemPreferences", "unlockFile0", "(I)I", native_prefs_unlockFile0);
    register_native("java/lang/System", "setOut0", "(Ljava/io/PrintStream;)V", native_system_setOut0);
    register_native("java/lang/System", "setIn0", "(Ljava/io/InputStream;)V", native_system_setIn0);
    register_native("java/lang/System", "setErr0", "(Ljava/io/PrintStream;)V", native_system_setErr0);
    register_native("jdk/internal/loader/NativeLibraries", "findBuiltinLib", "(Ljava/lang/String;)Ljava/lang/String;", native_find_builtin_lib);
    register_native("jdk/internal/loader/NativeLibraries", "load", "(Ljdk/internal/loader/NativeLibraries$NativeLibraryImpl;Ljava/lang/String;ZZ)Z", native_true);   /* no JNI: a library that was found counts as loaded */
    register_native("java/lang/StackStreamFactory", "checkStackWalkModes", "()Z", native_true);
    register_native("org/springframework/boot/SpringApplication", "deduceMainApplicationClass", "()Ljava/lang/Class;", native_spring_deduceMain);
    register_native("java/lang/StackWalker", "walk", "(Ljava/util/function/Function;)Ljava/lang/Object;", native_stackwalker_walk);
    register_native("java/lang/StackWalker", "forEach", "(Ljava/util/function/Consumer;)V", native_stackwalker_forEach);
    register_native("java/lang/StackWalker", "getCallerClass", "()Ljava/lang/Class;", native_stackwalker_getCallerClass);
    register_native(SF_CLASS, "getClassName", "()Ljava/lang/String;", native_sf_className);
    register_native(SF_CLASS, "getMethodName", "()Ljava/lang/String;", native_sf_methodName);
    register_native(SF_CLASS, "getFileName", "()Ljava/lang/String;", native_sf_fileName);
    register_native(SF_CLASS, "getLineNumber", "()I", native_sf_lineNumber);
    register_native(SF_CLASS, "getDescriptor", "()Ljava/lang/String;", native_sf_descriptor);
    register_native(SF_CLASS, "isNativeMethod", "()Z", native_sf_isNative);
    register_native(SF_CLASS, "getDeclaringClass", "()Ljava/lang/Class;", native_sf_declaringClass);
    register_native(SF_CLASS, "toStackTraceElement", "()Ljava/lang/StackTraceElement;", native_sf_toElement);
    register_native(SF_CLASS, "toString", "()Ljava/lang/String;", native_sf_toString);
    /* ClassLoaders */
    register_native("jdk/internal/loader/ClassLoaders", "bootLoader", "()Ljava/lang/ClassLoader;", native_null_return);
    register_native("jdk/internal/loader/ClassLoaders", "platformClassLoader", "()Ljava/lang/ClassLoader;", native_null_return);
    register_native("jdk/internal/loader/ClassLoaders", "appClassLoader", "()Ljava/lang/ClassLoader;", native_null_return);
    register_native("jdk/internal/loader/ClassLoaders", "bootLoader", "()Ljava/lang/ClassLoader;", native_null_return);
    register_native("jdk/internal/loader/ClassLoaders", "platformClassLoader", "()Ljava/lang/ClassLoader;", native_null_return);
    /* ServicesCatalog */
    register_native("jdk/internal/module/ServicesCatalog", "create", "()Ljdk/internal/module/ServicesCatalog;", native_null_return);
    register_native("jdk/internal/module/ServicesCatalog", "create", "(Ljava/lang/ModuleLayer;)Ljdk/internal/module/ServicesCatalog;", native_null_return);
    register_native("jdk/internal/module/ServicesCatalog", "getServicesCatalog", "(Ljava/lang/ClassLoader;)Ljdk/internal/module/ServicesCatalog;", native_null_return);
    register_native("jdk/internal/module/ServicesCatalog", "getServicesCatalogOrNull", "(Ljava/lang/ClassLoader;)Ljdk/internal/module/ServicesCatalog;", native_null_return);
    register_native("jdk/internal/module/ServicesCatalog", "putServicesCatalog", "(Ljava/lang/ClassLoader;Ljdk/internal/module/ServicesCatalog;)V", native_noop);
    register_native("jdk/internal/module/ServicesCatalog", "findServices", "(Ljava/lang/String;)Ljava/util/List;", native_null_return);
    register_native("jdk/internal/module/ServicesCatalog", "register", "(Ljava/lang/Module;)V", native_noop);
    register_native("java/util/Objects", "requireNonNull", "(Ljava/lang/Object;)Ljava/lang/Object;", native_requireNonNull);
    register_native("java/util/Objects", "checkIndex", "(II)I", native_objects_checkIndex);
    register_native("java/lang/System", "getSecurityManager", "()Ljava/lang/SecurityManager;", native_null_return);
    register_native("java/lang/ClassLoader", "getClassLoader", "(Ljava/lang/Class;)Ljava/lang/ClassLoader;", native_null_return);
    register_native("java/lang/System", "currentTimeMillis", "()J", native_zero_long);
    register_native("NabuReflect", "forName", "(Ljava/lang/String;)Ljava/lang/Object;", native_reflect_forName);
    register_native("NabuReflect", "getName", "(Ljava/lang/Object;)Ljava/lang/String;", native_reflect_getName);
    register_native("NabuReflect", "call", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJ)J", native_reflect_call);
    register_native("NabuReflect", "newInstance", "(Ljava/lang/String;)Ljava/lang/Object;", native_reflect_newInstance);
    register_native("NabuReflect", "callInstance", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;JJ)J", native_reflect_callInstance);
    register_native("NabuReflect", "loadServices", "(Ljava/lang/String;)[Ljava/lang/Object;", native_reflect_loadServices);
    register_native("NabuReflect", "newProxy", "(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;", native_reflect_newProxy);
    register_native("NabuReflect", "isProxy", "(Ljava/lang/Object;)Z", native_reflect_isProxy);
    register_native("NabuReflect", "getInvocationHandler", "(Ljava/lang/Object;)Ljava/lang/Object;", native_reflect_getInvocationHandler);
    /* Also on java/lang/reflect/Proxy for API compat */
    register_native("java/lang/reflect/Proxy", "isProxyClass", "(Ljava/lang/Class;)Z", native_reflect_isProxyClass);
    register_native("java/lang/reflect/Proxy", "getInvocationHandler", "(Ljava/lang/Object;)Ljava/lang/Object;", native_reflect_getInvocationHandler);
    register_native("java/lang/reflect/Proxy", "getInvocationHandler", "(Ljava/lang/Object;)Ljava/lang/reflect/InvocationHandler;", native_reflect_getInvocationHandler);
    register_native("java/lang/reflect/Proxy", "newProxyInstance", "(Ljava/lang/ClassLoader;[Ljava/lang/Class;Ljava/lang/reflect/InvocationHandler;)Ljava/lang/Object;", native_proxy_newProxyInstance);
    register_native("java/io/PrintStream", "write", "([BII)V", native_stdout_write_bytes);
    register_native("java/io/PrintStream", "write", "(I)V", native_stdout_write_byte);
    register_native("java/io/PrintStream", "flush", "()V", native_stdout_flush);
    register_native("java/io/PrintStream", "charset", "()Ljava/nio/charset/Charset;", native_stdout_charset);
    register_native("java/io/PrintStream", "println", "(I)V", native_println_int);
    register_native("java/io/PrintStream", "println", "(Ljava/lang/String;)V", native_println_str);
    register_native("java/io/PrintStream", "println", "(Ljava/lang/Object;)V", native_println_obj);
    register_native("java/io/PrintStream", "println", "(C)V", native_println_char);
    register_native("java/io/PrintStream", "println", "(J)V", native_println_long);
    register_native("java/io/PrintStream", "println", "(F)V", native_println_float);
    register_native("java/io/PrintStream", "println", "(D)V", native_println_double);
    register_native("java/io/PrintStream", "println", "(Z)V", native_println_boolean);
    register_native("java/io/PrintStream", "println", "(B)V", native_println_byte);
    register_native("java/io/PrintStream", "println", "(S)V", native_println_byte);
    register_native("java/io/PrintStream", "print", "(I)V", native_print_int);
    register_native("java/io/PrintStream", "print", "(Ljava/lang/String;)V", native_print_str);
    register_native("java/io/PrintStream", "print", "(Ljava/lang/Object;)V", native_print_obj);
    register_native("java/io/PrintStream", "println", "()V", native_println_nothing);
    register_native("java/io/PrintStream", "print", "(C)V", native_print_char);
    register_native("java/io/PrintStream", "print", "(J)V", native_print_long);
    register_native("java/io/PrintStream", "print", "(Z)V", native_print_bool);
    register_native("java/io/PrintStream", "print", "(F)V", native_print_float);
    register_native("java/io/PrintStream", "print", "(D)V", native_print_double);
}

/* Sentinel for System.out */
static void *stdout_sentinel = (void *)0x570D007;

/* ---- Class loading ---- */

/* Search classpath for a .class file given an internal class name (slashes). */
static char *nabu_find_class_file(const char *internal_name) {
    if (internal_name == NULL) return NULL;
    char tmp[512];
    snprintf(tmp, sizeof(tmp), "%s", internal_name);
    /* normalize: if dots, convert to slashes */
    for (char *p = tmp; *p; p++) if (*p == '.') *p = '/';
    /* candidate base dirs */
    char dev_base[3][600];
    snprintf(dev_base[0], sizeof(dev_base[0]), "%s/jtest2", nabu_dev_dir());
    snprintf(dev_base[1], sizeof(dev_base[1]), "%s/jtest", nabu_dev_dir());
    snprintf(dev_base[2], sizeof(dev_base[2]), "%s/jdkclasses/classes", nabu_dev_dir());
    const char *bases[] = { dev_base[0], dev_base[1], dev_base[2], NULL };
    /* also NABU_CLASSPATH env (colon-separated) */
    char *env_cp = getenv("NABU_CLASSPATH");
    size_t env_len = env_cp ? strlen(env_cp) + 1 : 1;   /* a Spring classpath is far longer than 4096 characters */
    char *env_buf = (char *)alloca(env_len);
    if (env_cp) memcpy(env_buf, env_cp, env_len);
    else env_buf[0] = 0;

    /* NABU_CLASSPATH first (';' on Windows, ':' elsewhere) */
    if (env_buf[0]) {
#ifdef _WIN32
        const char *sep = ";";
#else
        const char *sep = ":";
#endif
        char *save = NULL;
        char *tok = strtok_r(env_buf, sep, &save);
        while (tok) {
            char buf[1024];
            if (is_jar_path(tok)) { tok = strtok_r(NULL, sep, &save); continue; }   /* a jar has no files: its classes come from the zip */
            snprintf(buf, sizeof(buf), "%s/%s.class", tok, tmp);
            FILE *f = fopen(buf, "rb");
            if (f) { fclose(f); return strdup(buf); }
            tok = strtok_r(NULL, sep, &save);
        }
    }
    /* legacy development locations */
    for (int b = 0; bases[b] != NULL; b++) {
        char buf[1024];
        snprintf(buf, sizeof(buf), "%s/%s.class", bases[b], tmp);
        FILE *f = fopen(buf, "rb");
        if (f) { fclose(f); return strdup(buf); }
    }
    return NULL;
}

/* ---- Interface registry ----
 * class name -> its interface names; a growing array with an index on the name (a program like Spring loads many thousands of classes). */
typedef struct { char *class_name; char **interfaces; int count; } nabu_iface_entry_t;
static nabu_iface_entry_t *nabu_iface_table = NULL;
static int nabu_iface_count = 0, nabu_iface_cap = 0;
static int *nabu_iface_idx = NULL; static size_t nabu_iface_idx_cap = 0;   /* index + 1 into nabu_iface_table; 0 is empty */

static nabu_iface_entry_t *iface_find(const char *class_name) {
    if (class_name == NULL || nabu_iface_idx_cap == 0) return NULL;
    for (size_t i = name_hash(class_name) & (nabu_iface_idx_cap - 1);; i = (i + 1) & (nabu_iface_idx_cap - 1)) {
        if (nabu_iface_idx[i] == 0) return NULL;
        if (strcmp(nabu_iface_table[nabu_iface_idx[i] - 1].class_name, class_name) == 0) return &nabu_iface_table[nabu_iface_idx[i] - 1];
    }
}

WORLD_FN_VOID(nabu_register_interfaces, (const char *class_name, char **ifaces, int count), (class_name, ifaces, count)) {
    if (class_name == NULL || count <= 0) return;
    nabu_iface_entry_t *e = iface_find(class_name);
    if (e != NULL) { e->interfaces = ifaces; e->count = count; return; }
    if (nabu_iface_count >= nabu_iface_cap) {
        nabu_iface_cap = nabu_iface_cap ? nabu_iface_cap * 2 : 1024;
        nabu_iface_table = (nabu_iface_entry_t *)realloc(nabu_iface_table, sizeof(nabu_iface_entry_t) * (size_t)nabu_iface_cap);
    }
    nabu_iface_table[nabu_iface_count].class_name = strdup(class_name);
    nabu_iface_table[nabu_iface_count].interfaces = ifaces;
    nabu_iface_table[nabu_iface_count].count = count;
    nabu_iface_count++;
    if ((size_t)nabu_iface_count * 2 > nabu_iface_idx_cap) {
        size_t nc = nabu_iface_idx_cap ? nabu_iface_idx_cap * 2 : 2048;
        int *ni = (int *)calloc(nc, sizeof(int));
        for (int k = 0; k < nabu_iface_count; k++) { size_t j = name_hash(nabu_iface_table[k].class_name) & (nc - 1); while (ni[j] != 0) j = (j + 1) & (nc - 1); ni[j] = k + 1; }
        free(nabu_iface_idx); nabu_iface_idx = ni; nabu_iface_idx_cap = nc;
    } else {
        size_t j = name_hash(class_name) & (nabu_iface_idx_cap - 1); while (nabu_iface_idx[j] != 0) j = (j + 1) & (nabu_iface_idx_cap - 1); nabu_iface_idx[j] = nabu_iface_count;
    }
}

/* The superclass of a loaded class (NULL for Object, interfaces and unknown classes). */
WORLD_FN(const char *, nabu_class_super_name, (const char *name), (name)) {
    nabu_hier_t *h = name != NULL ? hier_find(name) : NULL;
    return h != NULL ? h->super_name : NULL;
}

WORLD_FN(int, nabu_get_interface_count, (const char *class_name), (class_name)) {
    nabu_iface_entry_t *e = iface_find(class_name);
    return e != NULL ? e->count : 0;
}

WORLD_FN(char **, nabu_get_interfaces, (const char *class_name), (class_name)) {
    nabu_iface_entry_t *e = iface_find(class_name);
    return e != NULL ? e->interfaces : NULL;
}

static int nabu_classfile_load_bytes(unsigned char *buf, int64_t sz, const char *origin);

/* A class that is an entry of a jar on NABU_CLASSPATH: loaded from the bytes of the entry; -1 when no jar has it. */
static int nabu_classfile_load_from_jar(const char *internal_name) {
    const char *cp = getenv("NABU_CLASSPATH");
    if (cp == NULL || !*cp) return -1;
    char entry[600];
    snprintf(entry, sizeof(entry), "%s.class", internal_name);
    for (char *q = entry; *q; q++) if (*q == '.') *q = '/';
    entry[strlen(entry) - 6] = '.';   /* the dot of ".class" was turned into a slash */
    char *copy = strdup(cp);
    char *save = NULL;
    int rc = -1;
    for (char *dir = strtok_r(copy, NABU_CP_SEP, &save); dir != NULL && rc != 0; dir = strtok_r(NULL, NABU_CP_SEP, &save)) {
        if (!is_jar_path(dir)) continue;
        size_t len = 0;
        unsigned char *bytes = zip_read(dir, entry, &len);
        if (bytes == NULL) continue;
        rc = nabu_classfile_load_bytes(bytes, (int64_t)len, dir);   /* takes the bytes */
    }
    free(copy);
    return rc;
}

/* ---- Standard exceptions without bytecode ----
 * An executable has no JDK class files. A plugin that throws an IllegalStateException (or extends RuntimeException) still works:
 * the well-known exception classes are made up here, with the hierarchy and the Throwable methods as natives. When the class
 * files of the JDK are there (NABU_DEV_DIR), they win and none of this is registered. */
static const char *const synth_exc[][2] = {
    {"java/lang/Throwable", "java/lang/Object"}, {"java/lang/Exception", "java/lang/Throwable"}, {"java/lang/Error", "java/lang/Throwable"},
    {"java/lang/RuntimeException", "java/lang/Exception"}, {"java/lang/IllegalStateException", "java/lang/RuntimeException"},
    {"java/lang/IllegalArgumentException", "java/lang/RuntimeException"}, {"java/lang/NumberFormatException", "java/lang/IllegalArgumentException"},
    {"java/lang/UnsupportedOperationException", "java/lang/RuntimeException"}, {"java/lang/NullPointerException", "java/lang/RuntimeException"},
    {"java/lang/ClassCastException", "java/lang/RuntimeException"}, {"java/lang/ArithmeticException", "java/lang/RuntimeException"},
    {"java/lang/SecurityException", "java/lang/RuntimeException"}, {"java/lang/NegativeArraySizeException", "java/lang/RuntimeException"},
    {"java/lang/ArrayStoreException", "java/lang/RuntimeException"}, {"java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException"},
    {"java/lang/ArrayIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"},
    {"java/lang/StringIndexOutOfBoundsException", "java/lang/IndexOutOfBoundsException"},
    {"java/util/NoSuchElementException", "java/lang/RuntimeException"}, {"java/util/ConcurrentModificationException", "java/lang/RuntimeException"},
    {"java/util/EmptyStackException", "java/lang/RuntimeException"}, {"java/lang/InterruptedException", "java/lang/Exception"},
    {"java/lang/CloneNotSupportedException", "java/lang/Exception"}, {"java/lang/ReflectiveOperationException", "java/lang/Exception"},
    {"java/lang/ClassNotFoundException", "java/lang/ReflectiveOperationException"}, {"java/lang/NoSuchMethodException", "java/lang/ReflectiveOperationException"},
    {"java/lang/NoSuchFieldException", "java/lang/ReflectiveOperationException"}, {"java/lang/InstantiationException", "java/lang/ReflectiveOperationException"},
    {"java/lang/IllegalAccessException", "java/lang/ReflectiveOperationException"}, {"java/io/IOException", "java/lang/Exception"},
    {"java/io/FileNotFoundException", "java/io/IOException"}, {"java/io/UncheckedIOException", "java/lang/RuntimeException"},
    {"java/util/concurrent/TimeoutException", "java/lang/Exception"}, {"java/util/concurrent/ExecutionException", "java/lang/Exception"},
    {"java/lang/VirtualMachineError", "java/lang/Error"}, {"java/lang/OutOfMemoryError", "java/lang/VirtualMachineError"},
    {"java/lang/StackOverflowError", "java/lang/VirtualMachineError"}, {"java/lang/AssertionError", "java/lang/Error"},
    {"java/lang/LinkageError", "java/lang/Error"},
    {"java/util/IllegalFormatException", "java/lang/IllegalArgumentException"}, {"java/util/MissingFormatArgumentException", "java/util/IllegalFormatException"},
    {"java/util/IllegalFormatConversionException", "java/util/IllegalFormatException"}, {"java/util/UnknownFormatConversionException", "java/util/IllegalFormatException"}, {"java/lang/NoClassDefFoundError", "java/lang/LinkageError"},
};
static void thr_set(void *self, int slot, void *v) { if (self != NULL) ((void **)((char *)self + sizeof(nabu_object)))[slot] = v; }
static void *thr_get(void *self, int slot) { return self != NULL ? ((void **)((char *)self + sizeof(nabu_object)))[slot] : NULL; }
static int thr_text(const void *p) { return (uintptr_t)p >= 0x100000000ull && (uintptr_t)p < NABU_PTR_LIMIT; }
static void native_thr_init0(nabu_interp_frame_t *frame, void **args, int nargs) { if (nargs >= 1) nabu_interp_trace_capture(args[0]); frame->has_result = 0; }
static void native_thr_init_s(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs >= 1) nabu_interp_trace_capture(args[0]);
    if (nargs >= 2) thr_set(args[0], 0, args[1]);
    frame->has_result = 0;
}
static void native_thr_init_sc(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs >= 1) nabu_interp_trace_capture(args[0]);
    if (nargs >= 3) { thr_set(args[0], 0, args[1]); thr_set(args[0], 1, args[2]); }
    frame->has_result = 0;
}
static void native_thr_init_c(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs >= 1) nabu_interp_trace_capture(args[0]);
    if (nargs >= 2) {
        thr_set(args[0], 1, args[1]);
        const char *cn = args[1] != NULL ? nabu_compiled_type_name(args[1]) : NULL;
        if (cn != NULL) {
            const char *m = thr_get(args[1], 0);
            size_t n = strlen(cn) + (thr_text(m) ? strlen(m) : 0) + 4;
            char *t = (char *)malloc(n);
            snprintf(t, n, "%s%s%s", cn, thr_text(m) ? ": " : "", thr_text(m) ? m : "");
            for (char *q = t; *q && *q != ':'; q++) if (*q == '/') *q = '.';
            thr_set(args[0], 0, t);
        }
    }
    frame->has_result = 0;
}
static void native_thr_getMessage(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; frame->result = thr_get(args[0], 0); frame->has_result = 1;
}
static void native_thr_getCause(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; frame->result = thr_get(args[0], 1); frame->has_result = 1;
}
static void native_thr_initCause(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nargs >= 2) thr_set(args[0], 1, args[1]);
    frame->result = args[0]; frame->has_result = 1;
}
static void native_thr_toString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    const char *cn = nabu_compiled_type_name(args[0]);
    const char *m = thr_get(args[0], 0);
    char *t = (char *)malloc(strlen(cn != NULL ? cn : "java/lang/Throwable") + (thr_text(m) ? strlen(m) : 0) + 4);
    strcpy(t, cn != NULL ? cn : "java/lang/Throwable");
    for (char *q = t; *q; q++) if (*q == '/') *q = '.';
    if (thr_text(m)) { strcat(t, ": "); strcat(t, m); }
    frame->result = t; frame->has_result = 1;
}
static void native_thr_fill(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nabu_interp_trace_capture(args[0]); frame->result = args[0]; frame->has_result = 1; }
static void native_thr_self(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = args[0]; frame->has_result = 1; }
static void native_thr_stack(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    int n = 0; const char *c, *m, *f; int l;
    while (nabu_interp_trace_get(args[0], n, &c, &m, &f, &l)) n++;
    void *arr = str_new_array(n, (int)sizeof(void *));
    for (int i = 0; i < n; i++) {
        nabu_interp_trace_get(args[0], i, &c, &m, &f, &l);
        char *dc = strdup(c); for (char *q = dc; *q; q++) if (*q == '/') *q = '.';
        void *a[4] = { dc, (void *)m, (void *)f, (void *)(intptr_t)l };
        ((void **)((char *)arr + 8))[i] = nio_new("java/lang/StackTraceElement", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V", a, 4);
    }
    nabu_interp_tag_array(arr, "[Ljava/lang/StackTraceElement;");
    frame->result = arr; frame->has_result = 1;
}
static void native_thr_fill_i(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nabu_interp_trace_capture(args[0]); frame->result = args[0]; frame->has_result = 1; }
/* Throwable of the JDK (bytecode): fillInStackTrace(int) is its native, getOurStackTrace reads what it made */
static void register_trace_natives(void) {
    register_native("java/lang/Throwable", "fillInStackTrace", "(I)Ljava/lang/Throwable;", native_thr_fill_i);
    register_native("java/lang/Throwable", "getOurStackTrace", "()[Ljava/lang/StackTraceElement;", native_thr_stack);
}
static void thr_print_one(void *t, const char *prefix, int depth) {
    const char *cn = nabu_compiled_type_name(t);
    const char *m = thr_get(t, 0);
    char *nm = strdup(cn != NULL ? cn : "java/lang/Throwable");
    for (char *q = nm; *q; q++) if (*q == '/') *q = '.';
    fprintf(stderr, "%s%s%s%s\n", prefix, nm, thr_text(m) ? ": " : "", thr_text(m) ? m : "");
    free(nm);
    const char *c, *mt, *f; int l;
    for (int i = 0; nabu_interp_trace_get(t, i, &c, &mt, &f, &l); i++) {
        char *dc = strdup(c); for (char *q = dc; *q; q++) if (*q == '/') *q = '.';
        if (l == -2) fprintf(stderr, "\tat %s.%s(Native Method)\n", dc, mt);
        else if (f != NULL && l >= 0) fprintf(stderr, "\tat %s.%s(%s:%d)\n", dc, mt, f, l);
        else if (f != NULL) fprintf(stderr, "\tat %s.%s(%s)\n", dc, mt, f);
        else fprintf(stderr, "\tat %s.%s(Unknown Source)\n", dc, mt);
        free(dc);
    }
    void *cause = thr_get(t, 1);
    if (cause != NULL && cause != t && depth < 8 && nabu_compiled_type_name(cause) != NULL) thr_print_one(cause, "Caused by: ", depth + 1);
}
static void native_thr_print(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs;
    thr_print_one(args[0], "", 0);
    frame->has_result = 0;
}
static void synth_throwable_once(void) {
    static int done = 0;
    if (done) return;
    done = 1;
    nabu_interp_register_field_ex("java/lang/Throwable", "detailMessage", 0, "Ljava/lang/String;", 2);
    nabu_interp_register_field_ex("java/lang/Throwable", "cause", 1, "Ljava/lang/Throwable;", 2);
    const char *T = "java/lang/Throwable";
    register_native(T, "<init>", "()V", native_thr_init0);
    register_native(T, "<init>", "(Ljava/lang/String;)V", native_thr_init_s);
    register_native(T, "<init>", "(Ljava/lang/String;Ljava/lang/Throwable;)V", native_thr_init_sc);
    register_native(T, "<init>", "(Ljava/lang/Throwable;)V", native_thr_init_c);
    register_native(T, "getMessage", "()Ljava/lang/String;", native_thr_getMessage);
    register_native(T, "getLocalizedMessage", "()Ljava/lang/String;", native_thr_getMessage);
    register_native(T, "getCause", "()Ljava/lang/Throwable;", native_thr_getCause);
    register_native(T, "initCause", "(Ljava/lang/Throwable;)Ljava/lang/Throwable;", native_thr_initCause);
    register_native(T, "toString", "()Ljava/lang/String;", native_thr_toString);
    register_native(T, "fillInStackTrace", "()Ljava/lang/Throwable;", native_thr_fill);
    register_native(T, "getStackTrace", "()[Ljava/lang/StackTraceElement;", native_thr_stack);
    register_native(T, "setStackTrace", "([Ljava/lang/StackTraceElement;)V", native_thr_init0);
    register_native(T, "addSuppressed", "(Ljava/lang/Throwable;)V", native_thr_init0);
    register_native(T, "printStackTrace", "()V", native_thr_print);
}
/* Makes a well-known exception class known (hierarchy, and Throwable's fields and methods). 0 when the name is not one of them. */
static int synth_exception_class(const char *name) {
    for (size_t i = 0; i < sizeof synth_exc / sizeof synth_exc[0]; i++) {
        if (strcmp(synth_exc[i][0], name) != 0) continue;
        register_builtins();
        synth_throwable_once();
        if (hier_find(name) == NULL) hier_register(name, synth_exc[i][1], NULL, 0);
        const char *sup = synth_exc[i][1];
        if (strcmp(sup, "java/lang/Object") != 0 && hier_find(sup) == NULL) synth_exception_class(sup);
        return 1;
    }
    return 0;
}

/* The names of classes that were looked for and are nowhere (a program asks again and again for the optional classes it knows). */
static char **missing_tab = NULL; static size_t missing_cap = 0, missing_n = 0;
static int missing_has(const char *n) {
    if (missing_cap == 0) return 0;
    for (size_t j = name_hash(n) & (missing_cap - 1); missing_tab[j] != NULL; j = (j + 1) & (missing_cap - 1)) if (strcmp(missing_tab[j], n) == 0) return 1;
    return 0;
}
static void missing_add(const char *n) {
    if ((missing_n + 1) * 2 > missing_cap) {
        size_t nc = missing_cap ? missing_cap * 2 : 256; char **nt = (char **)calloc(nc, sizeof(char *));
        for (size_t i = 0; i < missing_cap; i++) if (missing_tab[i] != NULL) { size_t j = name_hash(missing_tab[i]) & (nc - 1); while (nt[j] != NULL) j = (j + 1) & (nc - 1); nt[j] = missing_tab[i]; }
        free(missing_tab); missing_tab = nt; missing_cap = nc;
    }
    size_t j = name_hash(n) & (missing_cap - 1);
    while (missing_tab[j] != NULL) j = (j + 1) & (missing_cap - 1);
    missing_tab[j] = strdup(n); missing_n++;
}

WORLD_FN(int, nabu_classfile_load_class, (const char *internal_name), (internal_name)) {
    /* Skip if already loaded (check if any method registered for this class). */
    if (nabu_interp_find_method(internal_name, NULL, NULL) != NULL) return 0;
    if (missing_has(internal_name)) return -1;
    char *path = nabu_find_class_file(internal_name);
    if (path == NULL) {
        int rc = nabu_classfile_load_from_jar(internal_name);
        if (rc != 0 && synth_exception_class(internal_name)) return 0;
        if (rc != 0) missing_add(internal_name);
        return rc;
    }
    int rc = nabu_classfile_load(path);
    free(path);
    return rc;
}

WORLD_FN(int, nabu_classfile_load, (const char *path), (path)) {
    FILE *f = fopen(path, "rb");
    if (f == NULL) {
        fprintf(stderr, "classfile: cannot open %s\n", path);
        return -1;
    }
    fseek(f, 0, SEEK_END);
    int64_t sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    unsigned char *buf = (unsigned char *)malloc(sz);
    if (fread(buf, 1, sz, f) != (size_t)sz) {
        fclose(f); free(buf); return -1;
    }
    fclose(f);
    return nabu_classfile_load_bytes(buf, sz, path);
}

/* Loads the class file in buf (sz bytes; freed here); origin names where it came from, for messages. */
static int nabu_classfile_load_bytes(unsigned char *buf, int64_t sz, const char *path) {
    register_builtins();
    (void)sz;

    const unsigned char *p = buf;
    /* magic + version */
    unsigned int magic = rd_u4(p); p += 4;
    if (magic != 0xCAFEBABE) {
        fprintf(stderr, "classfile: bad magic in %s\n", path);
        free(buf); return -1;
    }
    p += 4; /* minor + major */

    /* Constant pool */
    int cp_count = rd_u2(p); p += 2;
    nabu_cp *cp = (nabu_cp *)calloc(1, sizeof(nabu_cp));
    cp->count = cp_count;
    cp->entries = (nabu_cp_entry *)calloc(cp_count, sizeof(nabu_cp_entry));
    for (int i = 1; i < cp_count; i++) {
        unsigned char tag = *p++;
        cp->entries[i].tag = tag;
        switch (tag) {
            case 1: { /* Utf8 */
                int len = rd_u2(p); p += 2;
                char *s = (char *)malloc(len + 1);
                memcpy(s, p, len);
                s[len] = 0;
                u8_fix_cesu(s);
                cp->entries[i].utf8 = s;
                p += len;
                break;
            }
            case 3: /* Integer */
            case 4: /* Float */
                cp->entries[i].int_val = (int)rd_u4(p);
                p += 4;
                break;
            case 5: /* Long */
            case 6: /* Double */ {
                /* takes two slots; store raw 64-bit bits in long_val */
                unsigned long long bits = 0;
                for (int b = 0; b < 8; b++) bits = (bits << 8) | p[b];
                cp->entries[i].long_val = (int64_t)bits;
                p += 8;
                i++; /* skip next slot */
                break;
            }
            case 7: /* Class */
            case 8: /* String */
            case 19: /* Module */
            case 20: /* Package */
                cp->entries[i].name_index = rd_u2(p); /* for String, this is string_index */
                if (tag == 8) cp->entries[i].str_index = cp->entries[i].name_index;
                p += 2;
                break;
            case 9:  /* Fieldref */
            case 10: /* Methodref */
            case 11: /* InterfaceMethodref */
                cp->entries[i].ref_class = rd_u2(p); p += 2;
                cp->entries[i].ref_nat = rd_u2(p); p += 2;
                break;
            case 12: /* NameAndType */
                cp->entries[i].nat_name = rd_u2(p); p += 2;
                cp->entries[i].nat_desc = rd_u2(p); p += 2;
                break;
            case 15: /* MethodHandle */
                cp->entries[i].int_val = *p; /* kind */
                p += 1;
                cp->entries[i].ref_nat = rd_u2(p); /* reference_index */
                p += 2;
                break;
            case 16: /* MethodType */
                cp->entries[i].name_index = rd_u2(p); /* descriptor_index */
                p += 2;
                break;
            case 17: /* Dynamic */
            case 18: /* InvokeDynamic */
                cp->entries[i].ref_class = rd_u2(p); p += 2; /* bootstrap_method_attr_index */
                cp->entries[i].ref_nat = rd_u2(p); p += 2; /* name_and_type_index */
                break;
            default:
                fprintf(stderr, "classfile: unknown cp tag %d\n", tag);
                /* bail */
                cp_free(cp); free(buf); return -1;
        }
    }

    /* access flags, this_class, super_class, interfaces */
    int class_access = rd_u2(p); p += 2;   /* access_flags */
    int this_class = rd_u2(p); p += 2;
    if (pending_define_k > 0 && this_class > 0 && this_class < cp->count && cp->entries[this_class].tag == 7) {
        /* defined by a loader of the program: from here on all class names of this class are looked at through that loader */
        loader_define_register(pending_define_k, nabu_cp_utf8(cp, cp->entries[this_class].name_index));
        cp->loader = pending_define_k;
        pending_define_k = 0;
    }
    char *this_class_name = nabu_cp_class_name(cp, this_class);
    if (this_class_name == NULL) this_class_name = strdup("Unknown");
    else this_class_name = strdup(this_class_name);

    int super_class = rd_u2(p); p += 2;
    char *super_name = (super_class > 0) ? nabu_cp_class_name(cp, super_class) : NULL;
    if (super_name) super_name = strdup(super_name);
    int iface_count = rd_u2(p); p += 2;

    /* Read interface names. */
    char **iface_names = NULL;
    if (iface_count > 0) {
        iface_names = (char **)calloc(iface_count, sizeof(char *));
        for (int i = 0; i < iface_count; i++) {
            int ic = rd_u2(p); p += 2;
            char *in = (ic > 0) ? nabu_cp_class_name(cp, ic) : NULL;
            iface_names[i] = in ? strdup(in) : NULL;
        }
    }


    /* Fields */
    int field_count = rd_u2(p); p += 2;
    /* Count existing fields for this class (for index assignment). */
    /* The fields of the superclass come first in the object. */
    if (super_name != NULL) nabu_classfile_load_class(super_name);
    int base_field_idx = own_field_count(this_class_name);
    if (base_field_idx == 0 && super_name != NULL) base_field_idx = nabu_interp_field_count(super_name);
    for (int i = 0; i < field_count; i++) {
        int faccess = rd_u2(p); p += 2;
        int fname_idx = rd_u2(p); p += 2;
        int fdesc_idx = rd_u2(p); p += 2;
        char *fname = nabu_cp_utf8(cp, fname_idx);
        /* register field */
        nabu_interp_register_field_ex(this_class_name, fname != NULL ? fname : "?", base_field_idx + i,
                                      nabu_cp_utf8(cp, fdesc_idx), faccess);
        int attr_count = rd_u2(p); p += 2;
        int saved_et_count = 0;
        const unsigned char *saved_exc_ptr = NULL;
        for (int a = 0; a < attr_count; a++) {
            int fattr = rd_u2(p); p += 2;   /* attr_name_index */
            unsigned int alen = rd_u4(p); p += 4;
            char *fattr_name = nabu_cp_utf8(cp, fattr);
            if (fattr_name != NULL && strcmp(fattr_name, "Signature") == 0 && alen == 2 && fname != NULL)
                member_sig_add(this_class_name, fname, nabu_cp_utf8(cp, fdesc_idx), nabu_cp_utf8(cp, rd_u2(p)));
            if (fattr_name != NULL && strcmp(fattr_name, "RuntimeVisibleAnnotations") == 0 && fname != NULL)
                annot_store(this_class_name, "f", fname, "", cp, p, alen);
            if (fattr_name != NULL && strcmp(fattr_name, "RuntimeVisibleTypeAnnotations") == 0 && fname != NULL)
                annot_store(this_class_name, "ft", fname, "", cp, p, alen);
            if ((faccess & 0x0008) && fattr_name != NULL && strcmp(fattr_name, "ConstantValue") == 0 && alen == 2 && fname != NULL) {
                /* a static final constant that the compiler did not inline: its value is there from the start */
                int ci = rd_u2(p);
                if (ci > 0 && ci < cp->count) {
                    nabu_cp_entry *ce = &cp->entries[ci];
                    void *cval = NULL; int have = 1;
                    if (ce->tag == 3 || ce->tag == 4) cval = (void *)(intptr_t)ce->int_val;
                    else if (ce->tag == 5 || ce->tag == 6) cval = (void *)(intptr_t)ce->long_val;
                    else if (ce->tag == 8) { char *sv = nabu_cp_utf8(cp, ce->str_index); cval = sv ? (void *)nabu_interp_intern(sv) : NULL; }
                    else have = 0;
                    if (have) nabu_interp_set_static(this_class_name, fname, cval);
                }
            }
            p += alen;
        }
    }

    /* Methods */
    int method_count = rd_u2(p); p += 2;
    for (int i = 0; i < method_count; i++) {
        int maccess = rd_u2(p); p += 2;
        int name_idx = rd_u2(p); p += 2;
        int desc_idx = rd_u2(p); p += 2;
        char *mname = nabu_cp_utf8(cp, name_idx);
        char *mdesc = nabu_cp_utf8(cp, desc_idx);
        if (mname == NULL) mname = strdup("?");
        else mname = strdup(mname);
        if (mdesc == NULL) mdesc = strdup("?");
        else mdesc = strdup(mdesc);

        int attr_count = rd_u2(p); p += 2;
        unsigned char *code_bytes = NULL;
        int code_len = 0;
        int max_stack = 16, max_locals = 16;
        int line_n_tmp = 0; unsigned short *line_pc_tmp = NULL, *line_no_tmp = NULL;
        int hidden_tmp = 0;
        int saved_et_count = 0;
        const unsigned char *saved_exc_ptr = NULL;
        for (int a = 0; a < attr_count; a++) {
            int attr_name_idx = rd_u2(p); p += 2;
            unsigned int alen = rd_u4(p); p += 4;
            char *attr_name = nabu_cp_utf8(cp, attr_name_idx);
            if (attr_name != NULL && strcmp(attr_name, "Code") == 0) {
                max_stack = rd_u2(p); p += 2;
                max_locals = rd_u2(p); p += 2;
                code_len = (int)rd_u4(p); p += 4;
                code_bytes = (unsigned char *)malloc(code_len);
                memcpy(code_bytes, p, code_len);
                p += code_len;
                /* exception table */
                int et_count = rd_u2(p); p += 2;
                const unsigned char *exc_ptr = p;
                p += et_count * 8;
                /* store for later (after method creation) */
                saved_et_count = et_count;
                saved_exc_ptr = exc_ptr;
                /* code attributes */
                int ca_count = rd_u2(p); p += 2;
                for (int c = 0; c < ca_count; c++) {
                    int can = rd_u2(p); p += 2;
                    unsigned int calen = rd_u4(p); p += 4;
                    const char *caname = nabu_cp_utf8(cp, can);
                    if (caname != NULL && strcmp(caname, "LineNumberTable") == 0 && calen >= 2) {
                        int n = rd_u2(p);
                        if (line_n_tmp == 0 && n > 0 && (unsigned)(2 + n * 4) <= calen) {
                            line_pc_tmp = (unsigned short *)malloc(sizeof(unsigned short) * (size_t)n); line_no_tmp = (unsigned short *)malloc(sizeof(unsigned short) * (size_t)n);
                            for (int k = 0; k < n; k++) { line_pc_tmp[k] = (unsigned short)rd_u2(p + 2 + k * 4); line_no_tmp[k] = (unsigned short)rd_u2(p + 4 + k * 4); }
                            line_n_tmp = n;
                        }
                    }
                    p += calen;
                }
            } else if (attr_name != NULL && strcmp(attr_name, "Signature") == 0 && alen == 2 && mname != NULL && mdesc != NULL) {
                member_sig_add(this_class_name, mname, mdesc, nabu_cp_utf8(cp, rd_u2(p)));
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "RuntimeVisibleAnnotations") == 0 && mname != NULL && mdesc != NULL) {
                annot_store(this_class_name, "m", mname, mdesc, cp, p, alen);
                if (annot_has_type(cp, p, "Ljdk/internal/vm/annotation/Hidden;")) hidden_tmp = 1;
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "RuntimeVisibleTypeAnnotations") == 0 && mname != NULL && mdesc != NULL) {
                annot_store(this_class_name, "t", mname, mdesc, cp, p, alen);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "RuntimeVisibleParameterAnnotations") == 0 && mname != NULL && mdesc != NULL) {
                annot_store(this_class_name, "p", mname, mdesc, cp, p, alen);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "Exceptions") == 0 && mname != NULL && mdesc != NULL) {
                int nc = rd_u2(p); size_t cap = 1; char *buf = (char *)calloc(1, 1);
                for (int k = 0; k < nc; k++) {
                    char *en = nabu_cp_class_name(cp, rd_u2(p + 2 + k * 2));
                    if (en == NULL) continue;
                    cap += strlen(en) + 1; buf = (char *)realloc(buf, cap); strcat(buf, en); strcat(buf, ";");
                }
                char key[300]; snprintf(key, sizeof key, "$exc:%s", mname);
                member_sig_add(this_class_name, key, mdesc, buf);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "AnnotationDefault") == 0 && mname != NULL && mdesc != NULL) {
                annot_default_add(this_class_name, mname, mdesc, cp, p, alen);
                p += alen;
            } else {
                p += alen;
            }
        }

        /* Create method. */
        nabu_interp_method_t *m = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
        m->class_name = strdup(this_class_name);
        m->name = mname;
        m->desc = mdesc;
        m->code = code_bytes;
        m->code_len = code_len;
        m->max_locals = max_locals;
        m->max_stack = max_stack;
        m->is_native = 0;
        m->native_fn = NULL;
        m->const_pool = cp; /* share cp (owned by class; leaked per class but fine) */
        m->line_n = line_n_tmp; m->line_pc = line_pc_tmp; m->line_no = line_no_tmp; m->hidden = hidden_tmp;

        /* Patch bytecode: resolve invoke* and getstatic/putstatic etc. */
        if (code_bytes != NULL) {
            int i = 0;
            while (i < code_len) {
                unsigned char op = code_bytes[i];
                /* Determine instruction length for skipping. */
                int skip = 1;
                switch (op) {
                    case 0x10: skip = 2; break; /* bipush */
                    case 0x11: skip = 3; break; /* sipush */
                    case 0x12: skip = 2; break; /* ldc */
                    case 0x13: skip = 3; break; /* ldc_w */
                    case 0x14: skip = 3; break; /* ldc2_w */
                    case 0x15: case 0x16: case 0x17: case 0x18: case 0x19:
                    case 0x36: case 0x37: case 0x38: case 0x39: case 0x3a:
                        skip = 2; break; /* xload/xstore */
                    case 0x84: skip = 3; break; /* iinc */
                    case 0x99: case 0x9a: case 0x9b: case 0x9c: case 0x9d: case 0x9e:
                    case 0x9f: case 0xa0: case 0xa1: case 0xa2: case 0xa3: case 0xa4:
                    case 0xa5: case 0xa6: case 0xa7: case 0xa8:
                        skip = 3; break; /* if/goto/jsr */
                    case 0xaa: /* tableswitch */ {
                        /* compute */
                        int pad = (4 - (i % 4)) % 4; /* not exact; JVM pads to 4-byte boundary relative to method start? Actually relative to instruction start */
                        /* Simplified: skip handled below; for patching we don't need to patch inside tableswitch */
                        /* Find next instruction: parse */
                        int base = i;
                        int j = i + 1;
                        /* padding to 4-byte boundary relative to method start? JVM: padding so default begins at 4-byte boundary */
                        while ((j - base) % 4 != 0) j++;
                        j += 4; /* default */
                        (void)j;
                        /* For skeleton, just skip to end conservatively: break out */
                        i = code_len;
                        continue;
                    }
                    case 0xab: /* lookupswitch */ {
                        i = code_len;
                        continue;
                    }
                    case 0xb2: case 0xb3: case 0xb4: case 0xb5:
                    case 0xb6: case 0xb7: case 0xb8:
                    case 0xbb: case 0xbc: case 0xbd: case 0xbe: case 0xbf:
                        skip = 3; break; /* invoke/new/etc. with 2-byte index (except multianewarray 0xc5 = 4) */
                    case 0xba: skip = 5; break; /* invokedynamic */
                    case 0xb9: skip = 5; break; /* invokeinterface */
                    case 0xc5: skip = 4; break; /* multianewarray */
                     case 0xc6: case 0xc7: skip = 3; break; /* ifnull/ifnonnull */
                    case 0xc8: case 0xc9: skip = 5; break; /* goto_w/jsr_w */
                    case 0xcc: skip = 2; break; /* breakpoint? */
                    default: skip = 1; break;
                }

                i += skip;
            }
        }

        /* Exception table. */
        m->exc_count = saved_et_count;
        if (saved_et_count > 0 && saved_exc_ptr != NULL) {
            m->exc_start_pc = (int *)malloc(sizeof(int) * saved_et_count);
            m->exc_end_pc = (int *)malloc(sizeof(int) * saved_et_count);
            m->exc_handler_pc = (int *)malloc(sizeof(int) * saved_et_count);
            m->exc_type_idx = (int *)malloc(sizeof(int) * saved_et_count);
            const unsigned char *pp = saved_exc_ptr;
            for (int e = 0; e < saved_et_count; e++) {
                m->exc_start_pc[e] = rd_u2(pp); pp += 2;
                m->exc_end_pc[e] = rd_u2(pp); pp += 2;
                m->exc_handler_pc[e] = rd_u2(pp); pp += 2;
                m->exc_type_idx[e] = rd_u2(pp); pp += 2;
            }
        } else {
            m->exc_start_pc = NULL;
            m->exc_end_pc = NULL;
            m->exc_handler_pc = NULL;
            m->exc_type_idx = NULL;
        }

        m->access = maccess;
        /* Register method. */
        nabu_interp_register_method(m);
    }

    /* Store cp on all methods of this class? We set const_pool per method above. Good. */
    /* Don't free cp; methods reference it. */

    /* Class-level attributes (after methods). */
    if (p < buf + sz) {
        int class_attr_count = rd_u2(p); p += 2;
        nabu_bootstrap_methods_t *bsm = NULL;
        for (int a = 0; a < class_attr_count; a++) {
            int aname = rd_u2(p); p += 2;
            unsigned int alen = rd_u4(p); p += 4;
            char *attr_name = nabu_cp_utf8(cp, aname);
            if (attr_name != NULL && strcmp(attr_name, "SourceFile") == 0 && alen == 2) {
                const char *sf = nabu_cp_utf8(cp, rd_u2(p));
                if (sf != NULL) source_file_add(this_class_name, sf);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "BootstrapMethods") == 0) {
                int num_bs = rd_u2(p); p += 2;
                bsm = (nabu_bootstrap_methods_t *)calloc(1, sizeof(nabu_bootstrap_methods_t));
                bsm->count = num_bs;
                bsm->methods = (nabu_bootstrap_method_t *)calloc(num_bs, sizeof(nabu_bootstrap_method_t));
                int **raw_args = (int **)calloc(num_bs > 0 ? num_bs : 1, sizeof(int *));   /* the constant pool indexes of each bootstrap's arguments */
                for (int b = 0; b < num_bs; b++) {
                    int bref = rd_u2(p); p += 2;   /* bootstrap_method_ref (method handle CP) */
                    char *bootstrap_owner_name = NULL;
                    if (bref > 0 && bref < cp->count && cp->entries[bref].tag == 15) {
                        int rr = cp->entries[bref].ref_nat;
                        if (rr > 0 && rr < cp->count && cp->entries[rr].tag == 10 && cp->entries[rr].ref_nat > 0) {
                            char *bc = nabu_cp_class_name(cp, cp->entries[rr].ref_class);
                            char *bn = nabu_cp_utf8(cp, cp->entries[cp->entries[rr].ref_nat].nat_name);
                            if (bc != NULL && bn != NULL) { size_t bl = strlen(bc) + strlen(bn) + 2; bootstrap_owner_name = (char *)malloc(bl); snprintf(bootstrap_owner_name, bl, "%s.%s", bc, bn); }
                        }
                    }
                    int num_args = rd_u2(p); p += 2;
                    bsm->methods[b].num_static_args = num_args;
                    bsm->methods[b].static_args = (char **)calloc(num_args > 0 ? num_args : 1, sizeof(char *));
                    bsm->methods[b].bootstrap_name = bootstrap_owner_name;
                    raw_args[b] = (int *)calloc(num_args > 0 ? num_args : 1, sizeof(int));
                    for (int k = 0; k < num_args; k++) {
                        int arg_cp = rd_u2(p); p += 2;
                        raw_args[b][k] = arg_cp;
                        /* Resolve: if String CP, get utf8. */
                        char *s = NULL;
                        if (arg_cp > 0 && arg_cp < cp->count) {
                            nabu_cp_entry *ae = &cp->entries[arg_cp];
                            if (ae->tag == 8) { /* String */
                                s = nabu_cp_utf8(cp, ae->str_index);
                                if (s) s = strdup(s);
                            } else if (ae->tag == 3) { /* Integer */
                                char buf[32];
                                snprintf(buf, sizeof(buf), "INT:%d", ae->int_val);
                                s = strdup(buf);
                            } else if (ae->tag == 4 || ae->tag == 5 || ae->tag == 6) { /* Float, Long, Double: the raw bits (explicitCast and the like) */
                                char buf[48];
                                if (ae->tag == 4) snprintf(buf, sizeof(buf), "FLOAT:%d", ae->int_val);
                                else snprintf(buf, sizeof(buf), "%s:%lld", ae->tag == 5 ? "LONG" : "DOUBLE", (long long)ae->long_val);
                                s = strdup(buf);
                            } else if (ae->tag == 7) { /* Class (the labels of a pattern switch) */
                                char *cn = nabu_cp_class_name(cp, arg_cp);
                                char buf[512];
                                snprintf(buf, sizeof(buf), "CL:%s", cn ? cn : "?");
                                s = strdup(buf);
                            } else if (ae->tag == 17) { /* a constant computed by a bootstrap (an enum label is resolved below): the interpreter computes it when it is used */
                                char buf[32];
                                snprintf(buf, sizeof(buf), "DY:%d", arg_cp);
                                s = strdup(buf);
                            } else if (ae->tag == 1) { /* Utf8 */
                                s = strdup(ae->utf8);
                            } else if (ae->tag == 16) { /* MethodType */
                                char *desc = (ae->name_index > 0) ? nabu_cp_utf8(cp, ae->name_index) : NULL;
                                char buf[512];
                                snprintf(buf, sizeof(buf), "MT:%s", desc ? desc : "?");
                                s = strdup(buf);
                            } else if (ae->tag == 15) { /* MethodHandle */
                                int ref = ae->ref_nat;
                                char *cname = NULL, *mname = NULL, *mdesc = NULL;
                                if (ref > 0 && ref < cp->count) {
                                    nabu_cp_entry *re = &cp->entries[ref];
                                    if (re->tag == 10 || re->tag == 9 || re->tag == 11) {
                                        cname = nabu_cp_class_name(cp, re->ref_class);
                                        int nat = re->ref_nat;
                                        if (nat > 0) {
                                            mname = nabu_cp_utf8(cp, cp->entries[nat].nat_name);
                                            mdesc = nabu_cp_utf8(cp, cp->entries[nat].nat_desc);
                                        }
                                    }
                                }
                                char buf[1024];
                                if (ref > 0 && ref < cp->count && cp->entries[ref].tag == 9)   /* a field getter (records): class, name and descriptor apart */
                                    snprintf(buf, sizeof(buf), "FH:%s\t%s\t%s", cname?cname:"?", mname?mname:"?", mdesc?mdesc:"");
                                else
                                snprintf(buf, sizeof(buf), "MH:%s/%s%s", cname?cname:"?", mname?mname:"?", mdesc?mdesc:"");
                                s = strdup(buf);
                            }
                        }
                        bsm->methods[b].static_args[k] = s;
                    }
                }
                /* An enum constant label of a pattern switch is EnumDesc.of(ClassDesc.of("Cls"), "NAME") computed by two bootstraps:
                 * "EN:cls/internal<TAB>NAME". */
                for (int b = 0; b < num_bs; b++) {
                    for (int k = 0; k < bsm->methods[b].num_static_args; k++) {
                        int arg_cp = raw_args[b][k];
                        if (arg_cp <= 0 || arg_cp >= cp->count || cp->entries[arg_cp].tag != 17) continue;
                        int eb = cp->entries[arg_cp].ref_class;
                        if (eb < 0 || eb >= num_bs || bsm->methods[eb].num_static_args < 3 || raw_args[eb] == NULL) continue;
                        int cd = raw_args[eb][1], nm = raw_args[eb][2];
                        char *cls = NULL, *name = NULL;
                        if (cd > 0 && cd < cp->count && cp->entries[cd].tag == 17) {
                            int cb = cp->entries[cd].ref_class;
                            if (cb >= 0 && cb < num_bs && bsm->methods[cb].num_static_args >= 2) cls = bsm->methods[cb].static_args[1];
                        }
                        if (nm > 0 && nm < cp->count && cp->entries[nm].tag == 8) name = nabu_cp_utf8(cp, cp->entries[nm].str_index);
                        if (cls != NULL && name != NULL) {
                            char buf[512];
                            snprintf(buf, sizeof(buf), "EN:%s\t%s", cls, name);
                            for (char *q = buf; *q && *q != '\t'; q++) if (*q == '.') *q = '/';
                            bsm->methods[b].static_args[k] = strdup(buf);
                        }
                    }
                }
                for (int b = 0; b < num_bs; b++) free(raw_args[b]);
                free(raw_args);
                cp->bootstrap_methods = bsm;
            } else if (attr_name != NULL && strcmp(attr_name, "RuntimeVisibleAnnotations") == 0) {
                annot_store(this_class_name, "@", "", "", cp, p, alen);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "Signature") == 0 && alen >= 2) {
                const char *sg = nabu_cp_utf8(cp, rd_u2(p));   /* the generic signature of the class (Class.getGenericSignature0) */
                if (sg != NULL) class_signature_put(this_class_name, sg);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "EnclosingMethod") == 0 && alen >= 4) {
                int eci = rd_u2(p), emi = rd_u2(p + 2);   /* a local or anonymous class: the class and the method it is declared in */
                char *ecn = eci > 0 ? nabu_cp_class_name(cp, eci) : NULL;
                if (ecn != NULL) {
                    member_sig_add(this_class_name, "$enclcls", "", ecn);
                    if (emi > 0 && emi < cp->count) {
                        char *en = nabu_cp_utf8(cp, cp->entries[emi].nat_name), *ed = nabu_cp_utf8(cp, cp->entries[emi].nat_desc);
                        if (en != NULL) member_sig_add(this_class_name, "$enclname", "", en);
                        if (ed != NULL) member_sig_add(this_class_name, "$encldesc", "", ed);
                    }
                }
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "NestMembers") == 0) {
                /* Class.getNestMembers: the classes of the nest, ';' separated */
                int nc = rd_u2(p); size_t cap = 1; char *buf = (char *)calloc(1, 1);
                for (int k = 0; k < nc; k++) {
                    char *mn = nabu_cp_class_name(cp, rd_u2(p + 2 + k * 2));
                    if (mn == NULL) continue;
                    cap += strlen(mn) + 1; buf = (char *)realloc(buf, cap); strcat(buf, mn); strcat(buf, ";");
                }
                member_sig_add(this_class_name, "$nest", "", buf);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "PermittedSubclasses") == 0) {
                /* Class.getPermittedSubclasses of a sealed class, ';' separated */
                int nc = rd_u2(p); size_t cap = 1; char *buf = (char *)calloc(1, 1);
                for (int k = 0; k < nc; k++) {
                    char *mn = nabu_cp_class_name(cp, rd_u2(p + 2 + k * 2));
                    if (mn == NULL) continue;
                    cap += strlen(mn) + 1; buf = (char *)realloc(buf, cap); strcat(buf, mn); strcat(buf, ";");
                }
                member_sig_add(this_class_name, "$permitted", "", buf);
                p += alen;
            } else if (attr_name != NULL && strcmp(attr_name, "InnerClasses") == 0) {
                /* a nested class has its own flags (public static ...): those are what Class.getModifiers gives */
                int ic = rd_u2(p);
                for (int k = 0; k < ic; k++) {
                    int inner = rd_u2(p + 2 + k * 8), iflags = rd_u2(p + 2 + k * 8 + 6);
                    char *in = inner > 0 ? nabu_cp_class_name(cp, inner) : NULL;
                    if (in != NULL && strcmp(in, this_class_name) == 0) {
                        class_access = iflags;
                        int outer = rd_u2(p + 2 + k * 8 + 2);
                        char *on = outer > 0 ? nabu_cp_class_name(cp, outer) : NULL;
                        if (on != NULL) member_sig_add(this_class_name, "$decl", "", on);   /* a member class: its declaring class */
                    }
                }
                p += alen;
            } else {
                p += alen;
            }
        }
    }

    hier_register(this_class_name, super_name, iface_names, iface_count);
    { nabu_hier_t *hh = hier_find(this_class_name); if (hh != NULL) hh->access = class_access; }

    /* Register interfaces. */
    if (iface_count > 0 && iface_names != NULL) {
        nabu_register_interfaces(this_class_name, iface_names, iface_count);
    }

    /* Build itable entries: for each interface, enumerate its methods and find concrete impl. */
    if (iface_count > 0 && iface_names != NULL) {
        for (int i = 0; i < iface_count; i++) {
            if (iface_names[i] == NULL) continue;
            nabu_classfile_load_class(iface_names[i]);
            nabu_interp_method_t **imethods = (nabu_interp_method_t **)malloc(sizeof(nabu_interp_method_t *) * 256);
            int icnt = nabu_interp_methods_for_class(iface_names[i], imethods, 256);
            for (int j = 0; j < icnt; j++) {
                nabu_interp_method_t *im = imethods[j];
                if (im == NULL || im->name == NULL) continue;
                nabu_interp_method_t *concrete = nabu_interp_find_method(this_class_name, im->name, im->desc);
                if (concrete == NULL || (!concrete->is_native && nabu_find_native(this_class_name, im->name, im->desc) != NULL)) {   /* a native wins over the bytecode of the JDK */
                    void *nf = nabu_find_native(this_class_name, im->name, im->desc);
                    if (nf != NULL) {
                        nabu_interp_method_t *nm = (nabu_interp_method_t *)calloc(1, sizeof(nabu_interp_method_t));
                        nm->class_name = strdup(this_class_name);
                        nm->name = strdup(im->name);
                        nm->desc = strdup(im->desc);
                        nm->is_native = 1;
                        nm->native_fn = nf;
                        nm->max_locals = 8; nm->max_stack = 8;
                        concrete = nm;
                    }
                }
                if (concrete != NULL) {
                    itable_insert(this_class_name, iface_names[i], im->name, im->desc,
                                  concrete->is_native ? NULL : concrete,
                                  concrete->is_native ? concrete->native_fn : NULL,
                                  concrete->is_native);
                }
            }
            free(imethods);
        }
    }

    /* Auto-load superclass. */
    if (super_name != NULL) {
        nabu_classfile_load_class(super_name);
    }

    free(super_name);
    free(this_class_name);
    free(buf);
    return 0;
}

/* ---- Bridge to the compiled runtime (jcl_lite.c): open-world class loading ---- */
extern int (*nabu_interp_load_hook)(const char *internal_name);
extern int (*nabu_interp_call_int_hook)(const char *internal_name, const char *method, int32_t a, int32_t b, int32_t *out);

static void bridge_init_once(void) {
    static int done = 0;
    if (!done) { done = 1; nabu_interp_init(); }
}

static int bridge_load(const char *internal_name) {
    bridge_init_once();
    return nabu_classfile_load_class(internal_name);
}

static int bridge_call_int(const char *internal_name, const char *method, int32_t a, int32_t b, int32_t *out) {
    bridge_init_once();
    if (nabu_interp_find_method(internal_name, method, "(II)I") == NULL) return -1;
    void *args[2];
    args[0] = (void *)(intptr_t)a;
    args[1] = (void *)(intptr_t)b;
    void *r = nabu_interp_invoke_by_name(internal_name, method, "(II)I", args, 2);
    *out = (int32_t)(intptr_t)r;
    return 0;
}

/* A value of the compiled program as the interpreter has it: ints are raw, a float or double is its bits, a String a C string, a box of
 * Integer/Short/Byte raw, a Boolean or Character tagged, the others heap objects. */
static void *bridge_to_interp(const nabu_bridge_val *v) {
    switch (v->kind) {
        case 'N': case 'V': return NULL;
        case 'T': return v->s != NULL ? (void *)strdup(v->s) : NULL;
        case 'P': return v->p;
    }
    if (!v->boxed) {
        switch (v->kind) {
            case 'J': return (void *)(intptr_t)v->i;
            case 'F': { float f = (float)v->d; int b; memcpy(&b, &f, sizeof b); return (void *)(intptr_t)b; }
            case 'D': { int64_t b; memcpy(&b, &v->d, sizeof b); return (void *)(intptr_t)b; }
            default: return (void *)(intptr_t)(int32_t)v->i;
        }
    }
    switch (v->kind) {
        case 'Z': return nabu_box_bool((int)v->i);
        case 'C': return nabu_box_char((int)v->i);
        case 'J': return nabu_interp_box_long(v->i);
        case 'F': return nabu_interp_box_float((float)v->d);
        case 'D': return nabu_interp_box_double(v->d);
        default: return nabu_interp_box_int((int32_t)v->i);
    }
}
/* The result of a call. res->kind says what the descriptor returns; for an Object-like return (res->boxed) the value is classified. */
static void bridge_from_interp(void *r, nabu_bridge_val *res) {
    char want = res->kind; int objlike = res->boxed;
    memset(res, 0, sizeof *res);
    switch (want) {
        case 'V': res->kind = 'V'; return;
        case 'Z': res->kind = 'Z'; res->i = ((int)(intptr_t)r) != 0; return;
        case 'B': case 'S': case 'I': res->kind = want; res->i = (int32_t)(intptr_t)r; return;
        case 'C': res->kind = 'C'; res->i = (uint16_t)(intptr_t)r; return;
        case 'J': res->kind = 'J'; res->i = (int64_t)(intptr_t)r; return;
        case 'F': { int b = (int)(intptr_t)r; float f; memcpy(&f, &b, sizeof f); res->kind = 'F'; res->d = f; return; }
        case 'D': { int64_t b = (int64_t)(intptr_t)r; res->kind = 'D'; memcpy(&res->d, &b, sizeof b); return; }
        case '[': res->kind = r == NULL ? 'N' : 'P'; res->p = r; return;
    }
    if (r == NULL) { res->kind = 'N'; return; }
    if (!objlike) { res->kind = 'T'; res->s = (const char *)r; return; }   /* a String return type */
    int bk = nabu_box_kind(r);
    if (bk == 1) { res->kind = 'Z'; res->boxed = 1; res->i = ((uintptr_t)r & 1) != 0; return; }
    if (bk == 2) { res->kind = 'C'; res->boxed = 1; res->i = (uintptr_t)r & 0xffff; return; }
    if (bk >= 4) { res->boxed = 1; res->kind = 'I'; res->i = (int64_t)(intptr_t)nabu_unbox(r); return; }
    if (bk == 3) { res->boxed = 1; res->kind = ((uintptr_t)r & 3) == 1 ? 'D' : ((uintptr_t)r & 3) == 2 ? 'F' : 'I'; return; }
    if ((uintptr_t)r < 0x100000000ull) { res->kind = 'I'; res->boxed = 1; res->i = (int32_t)(intptr_t)r; return; }
    if ((uintptr_t)r >= NABU_PTR_LIMIT) { res->kind = 'P'; res->p = r; return; }
    char k; int64_t bits;
    if (nabu_interp_heap_box(r, &k, &bits)) {
        res->boxed = 1; res->kind = k;
        if (k == 'J' || k == 'I') res->i = bits;
        else if (k == 'D') memcpy(&res->d, &bits, sizeof bits);
        else { int b = (int)bits; float f; memcpy(&f, &b, sizeof f); res->d = f; }
        return;
    }
    if (nabu_interp_array_desc(r) != NULL || nabu_compiled_type_name(r) != NULL) { res->kind = 'P'; res->p = r; return; }
    res->kind = 'T'; res->s = (const char *)r;   /* a plain C string */
}
static int bridge_call_any(int kind, const char *cls, const char *method, const char *desc, void *target,
                           const nabu_bridge_val *args, int nargs, nabu_bridge_val *res, char *err, int errcap) {
    bridge_init_once();
    const char *tn = cls;
    if (kind == 2) tn = nabu_interp_array_desc(target) != NULL ? "java/lang/Object" : nabu_compiled_type_name(target);
    if (tn == NULL) return -1;
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy(tn, method, desc, 0);
    if (m == NULL) m = nabu_interp_find_method(tn, method, desc);
    if (m == NULL) return -1;
    int total = nargs + (kind == 0 ? 0 : 1);
    void **a = (void **)calloc((size_t)(total > 0 ? total : 1), sizeof(void *));
    void *obj = NULL;
    int w = 0;
    if (kind == 1) { obj = nabu_interp_new_object(cls); a[w++] = obj; }
    else if (kind == 2) a[w++] = target;
    for (int i = 0; i < nargs; i++) a[w++] = bridge_to_interp(&args[i]);
    void *r = nabu_interp_invoke(m, a, total);
    free(a);
    {   /* an exception of the interpreted code: "class\nmessage" */
        char ec[256], em[2048];
        if (nabu_interp_take_exception(ec, (int)sizeof ec, em, (int)sizeof em)) { snprintf(err, (size_t)errcap, "%s\n%s", ec, em); return -2; }
    }
    if (kind == 1) { res->kind = 'P'; res->p = obj; res->boxed = 0; return 0; }
    bridge_from_interp(r, res);
    return 0;
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((constructor)) static void nabu_interp_install_hooks(void) {
    nabu_interp_call_hook = bridge_call_any;
    nabu_interp_load_hook = bridge_load;
    nabu_interp_call_int_hook = bridge_call_int;
}
#endif
