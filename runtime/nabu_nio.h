/* java.nio.file in the interpreter. The JDK's own file system (sun.nio.fs) rests on native dispatchers, native memory and, on Windows, a
 * second set of all of it; here a Path is the path as a String (a C string) and the methods of Path and the common statics of Files and
 * Paths are natives. Path methods are registered on java/lang/String, the class of the receiver: Path.startsWith, endsWith, compareTo,
 * equals, hashCode, toString and iterator act as the String's (so startsWith is a text prefix, not a prefix of names). Included by
 * nabu_classfile.c after nabu_fileio.h, which gives the file system helpers. */

static char *nio_strndup(const char *s, size_t n) { char *r = (char *)malloc(n + 1); memcpy(r, s, n); r[n] = 0; return r; }
#define strndup nio_strndup
#ifdef _WIN32
#define NIO_SEP '\\'
#else
#define NIO_SEP '/'
#endif
static int nio_is_sep(char c) { return c == '/' || c == NIO_SEP; }

/* ---- helpers to call into Java ---- */
static void *nio_new(const char *cls, const char *desc, void **extra, int n) {
    nabu_classfile_load_class(cls);
    void *o = nabu_interp_new_object(cls);
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy(cls, "<init>", desc, 0);
    if (o == NULL || init == NULL) return NULL;
    void *a[6]; a[0] = o; for (int i = 0; i < n && i < 5; i++) a[i + 1] = extra[i];
    nabu_interp_invoke(init, a, n + 1);
    return o;
}
static void *nio_call(const char *cls, const char *name, const char *desc, void **a, int n) {
    nabu_classfile_load_class(cls);
    nabu_interp_method_t *m = nabu_interp_resolve_in_hierarchy(cls, name, desc, 0);
    return m != NULL ? nabu_interp_invoke(m, a, n) : NULL;
}
/* a call of an interface method: the class of the receiver (args[0]) decides */
static void *nio_vcall(const char *iface, const char *name, const char *desc, void **a, int n) {
    const char *cls = (a[0] != NULL && (uintptr_t)a[0] >= 0x100000000ull) ? nabu_compiled_type_name(a[0]) : NULL;
    nabu_interp_method_t *m = NULL;
    if (cls != NULL) { nabu_classfile_load_class(cls); m = nabu_interp_resolve_in_hierarchy(cls, name, desc, 0); }
    if (m == NULL || (!m->is_native && m->code == NULL)) { nabu_classfile_load_class(iface); m = nabu_interp_resolve_in_hierarchy(iface, name, desc, 0); }
    return m != NULL ? nabu_interp_invoke(m, a, n) : NULL;
}
static void nio_throw(const char *cls, const char *super_cls, const char *msg) { nabu_interp_throw_msg(cls, super_cls, msg); }
static void nio_ret(nabu_interp_frame_t *frame, void *v) { frame->result = v; frame->has_result = 1; }
static void nio_void(nabu_interp_frame_t *frame) { frame->has_result = 0; }

/* an option array (OpenOption[], CopyOption[], LinkOption[]) holds enum constants: has one the given name? */
static int nio_has_option(void *arr, const char *name) {
    if (arr == NULL) return 0;
    int n = *(int *)arr;
    for (int i = 0; i < n; i++) {
        void *e = ((void **)((char *)arr + 8))[i];
        if (e == NULL) continue;
        const char *nm = (const char *)fio_field(e, "java/lang/Enum", "name");
        if (nm != NULL && strcmp(nm, name) == 0) return 1;
    }
    return 0;
}
static void nio_throw_errno(const char *path, int e) {
    if (e == ENOENT) nio_throw("java/nio/file/NoSuchFileException", "java/nio/file/FileSystemException", path);
    else if (e == EEXIST) nio_throw("java/nio/file/FileAlreadyExistsException", "java/nio/file/FileSystemException", path);
    else if (e == EACCES) nio_throw("java/nio/file/AccessDeniedException", "java/nio/file/FileSystemException", path);
    else if (e == ENOTEMPTY) nio_throw("java/nio/file/DirectoryNotEmptyException", "java/nio/file/FileSystemException", path);
    else { char m[1200]; snprintf(m, sizeof m, "%s: %s", path, strerror(e)); nio_throw("java/io/IOException", "java/lang/Exception", m); }
}
/* the whole content of a file */
static unsigned char *nio_read_file(const char *path, long *len) {
    int fd = open(path, O_RDONLY | FIO_BINARY);
    if (fd < 0) { nio_throw_errno(path, errno); return NULL; }
    struct stat st; long cap = (fstat(fd, &st) == 0 && st.st_size > 0) ? (long)st.st_size + 1 : 4096, n = 0;
    unsigned char *buf = (unsigned char *)malloc((size_t)cap + 1);
    for (;;) {
        if (n == cap) { cap *= 2; buf = (unsigned char *)realloc(buf, (size_t)cap + 1); }
        int r = (int)read(fd, buf + n, (unsigned)(cap - n));
        if (r < 0) { int e = errno; close(fd); free(buf); nio_throw_errno(path, e); return NULL; }
        if (r == 0) break;
        n += r;
    }
    close(fd); buf[n] = 0; *len = n; return buf;
}
static int nio_write_file(const char *path, const void *data, long len, int flags) {
    int fd = open(path, O_WRONLY | flags | FIO_BINARY, 0666);
    if (fd < 0) { nio_throw_errno(path, errno); return 0; }
    const char *p = (const char *)data;
    while (len > 0) { int w = (int)write(fd, p, (unsigned)(len > 1 << 30 ? 1 << 30 : len)); if (w < 0) { int e = errno; close(fd); nio_throw_errno(path, e); return 0; } p += w; len -= w; }
    close(fd); return 1;
}
static int nio_write_flags(void *opts) {   /* no options: CREATE, TRUNCATE_EXISTING, WRITE */
    if (opts == NULL || *(int *)opts == 0) return O_CREAT | O_TRUNC;
    int f = 0;
    if (nio_has_option(opts, "CREATE_NEW")) f |= O_CREAT | O_EXCL; else if (nio_has_option(opts, "CREATE")) f |= O_CREAT;
    if (nio_has_option(opts, "APPEND")) f |= O_APPEND;
    if (nio_has_option(opts, "TRUNCATE_EXISTING")) f |= O_TRUNC;
    return f;
}
static int nio_isdir(const char *p) { struct stat st; return stat(p, &st) == 0 && S_ISDIR(st.st_mode); }

/* ---- Path (a String) ---- */
static size_t nio_root_len(const char *p) {   /* "/" , "C:\" , "C:" , "\\server\share\" */
#ifdef _WIN32
    if (isalpha((unsigned char)p[0]) && p[1] == ':') return nio_is_sep(p[2]) ? 3 : 2;
    if (nio_is_sep(p[0]) && nio_is_sep(p[1])) { size_t i = 2; int seps = 0; while (p[i] && seps < 2) { if (nio_is_sep(p[i])) seps++; if (seps < 2) i++; } return i + (p[i] ? 1 : 0); }
#endif
    return nio_is_sep(p[0]) ? 1 : 0;
}
static char *nio_clean(const char *p) {   /* the separator of the platform, no doubled or trailing separators */
    size_t n = strlen(p), root = nio_root_len(p); char *r = (char *)malloc(n + 2); size_t w = 0;
    for (size_t i = 0; i < n; i++) {
        char c = p[i];
        if (nio_is_sep(c)) { c = NIO_SEP; if (i >= root && w > 0 && r[w - 1] == NIO_SEP) continue; }
        r[w++] = c;
    }
    while (w > root && w > 0 && r[w - 1] == NIO_SEP) w--;
    r[w] = 0; return r;
}
static void *nio_join(const char *a, const char *b) {
    if (a == NULL || a[0] == 0) return nio_clean(b != NULL ? b : "");
    if (b == NULL || b[0] == 0) return nio_clean(a);
    if (nio_root_len(b) > 0) return nio_clean(b);
    size_t la = strlen(a), lb = strlen(b); char *r = (char *)malloc(la + lb + 2);
    memcpy(r, a, la); size_t w = la; if (!nio_is_sep(a[la - 1])) r[w++] = NIO_SEP; memcpy(r + w, b, lb + 1);
    char *c = nio_clean(r); free(r); return c;
}
static void nio_Path_of(nabu_interp_frame_t *frame, void **args, int nargs) {   /* of(String, String...) */
    const char *first = nargs > 0 && args[0] != NULL ? (const char *)args[0] : "";
    void *more = nargs > 1 ? args[1] : NULL; char *cur = nio_clean(first);
    if (more != NULL) for (int i = 0; i < *(int *)more; i++) { const char *s = (const char *)((void **)((char *)more + 8))[i]; if (s != NULL && s[0]) { char *j = (char *)nio_join(cur, s); free(cur); cur = j; } }
    nio_ret(frame, cur);
}
static void nio_Path_ofURI(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; (void)args; nio_throw("java/lang/UnsupportedOperationException", "java/lang/RuntimeException", "Path.of(URI)"); nio_void(frame); }
static void nio_File_toPath(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; const char *p = fio_path_of(args[0]); nio_ret(frame, nio_clean(p != NULL ? p : "")); }
static void nio_Path_toFile(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; void *a[1] = { args[0] }; nio_ret(frame, nio_new("java/io/File", "(Ljava/lang/String;)V", a, 1)); }
static void nio_Path_isAbsolute(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0];
#ifdef _WIN32
    FIO_RET_INT(frame, nio_root_len(p) >= 3 && !(isalpha((unsigned char)p[0]) && p[1] == ':' && !nio_is_sep(p[2])));
#else
    FIO_RET_INT(frame, nio_is_sep(p[0]));
#endif
}
static void nio_Path_getRoot(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; const char *p = (const char *)args[0]; size_t r = nio_root_len(p); nio_ret(frame, r > 0 ? strndup(p, r) : NULL); }
static void nio_Path_getFileName(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; size_t root = nio_root_len(p), n = strlen(p);
    if (n <= root) { nio_ret(frame, n == 0 ? strdup("") : NULL); return; }
    size_t i = n; while (i > root && !nio_is_sep(p[i - 1])) i--;
    nio_ret(frame, strdup(p + i));
}
static void nio_Path_getParent(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; size_t root = nio_root_len(p), n = strlen(p);
    if (n <= root) { nio_ret(frame, NULL); return; }
    size_t i = n; while (i > root && !nio_is_sep(p[i - 1])) i--;
    if (i <= root) { nio_ret(frame, root > 0 ? strndup(p, root) : NULL); return; }
    size_t e = i - 1; while (e > root && nio_is_sep(p[e - 1])) e--;
    nio_ret(frame, strndup(p, e > root ? e : root));
}
static void nio_Path_resolve(nabu_interp_frame_t *frame, void **args, int nargs) { nio_ret(frame, nio_join((const char *)args[0], nargs > 1 ? (const char *)args[1] : "")); }
static void nio_Path_resolveSibling(nabu_interp_frame_t *frame, void **args, int nargs) {
    nabu_interp_frame_t tmp; void *a[1] = { args[0] }; nio_Path_getParent(&tmp, a, 1);
    nio_ret(frame, nio_join((const char *)tmp.result, nargs > 1 ? (const char *)args[1] : ""));
}
static int nio_names(const char *p, const char **start, int *len, int max) {   /* the name elements */
    int n = 0; size_t i = nio_root_len(p), L = strlen(p);
    while (i < L && n < max) { while (i < L && nio_is_sep(p[i])) i++; if (i >= L) break; size_t s = i; while (i < L && !nio_is_sep(p[i])) i++; start[n] = p + s; len[n] = (int)(i - s); n++; }
    return n;
}
static void nio_Path_getNameCount(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; const char *st[256]; int ln[256]; const char *p = (const char *)args[0]; int n = nio_names(p, st, ln, 256); FIO_RET_INT(frame, n == 0 && p[0] == 0 ? 1 : n); }
static void nio_Path_getName(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *st[256]; int ln[256]; int n = nio_names((const char *)args[0], st, ln, 256), i = nargs > 1 ? (int)(intptr_t)args[1] : 0;
    if (i < 0 || i >= n) { nio_throw("java/lang/IllegalArgumentException", "java/lang/RuntimeException", NULL); nio_void(frame); return; }
    nio_ret(frame, strndup(st[i], (size_t)ln[i]));
}
static void nio_Path_normalize(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; size_t root = nio_root_len(p);
    const char *st[256]; int ln[256]; int n = nio_names(p, st, ln, 256), keep = 0; const char *ks[256]; int kl[256];
    for (int i = 0; i < n; i++) {
        if (ln[i] == 1 && st[i][0] == '.') continue;
        if (ln[i] == 2 && st[i][0] == '.' && st[i][1] == '.') { if (keep > 0 && !(kl[keep - 1] == 2 && ks[keep - 1][0] == '.' && ks[keep - 1][1] == '.')) { keep--; continue; } if (root > 0) continue; }
        ks[keep] = st[i]; kl[keep] = ln[i]; keep++;
    }
    char *r = (char *)malloc(strlen(p) + 2); size_t w = 0; memcpy(r, p, root); w = root;
    for (int i = 0; i < keep; i++) { if (i > 0) r[w++] = NIO_SEP; memcpy(r + w, ks[i], (size_t)kl[i]); w += (size_t)kl[i]; }
    r[w] = 0; char *c = nio_clean(r); free(r); nio_ret(frame, c);
}
static char *nio_absolute(const char *p) {
    char cwd[4096]; if (nio_root_len(p) >= (size_t)
#ifdef _WIN32
        3
#else
        1
#endif
        ) return nio_clean(p);
    if (getcwd(cwd, sizeof cwd) == NULL) cwd[0] = 0;
    return (char *)nio_join(cwd, p);
}
static void nio_Path_toAbsolutePath(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nio_ret(frame, nio_absolute((const char *)args[0])); }
static void nio_Path_toRealPath(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; struct stat st;
    if (stat(p, &st) != 0) { nio_throw_errno(p, errno); nio_void(frame); return; }
    nabu_interp_frame_t tmp; void *a[2] = { NULL, (void *)p }; fio_canonicalize0(&tmp, a, 2); nio_ret(frame, tmp.result);
}
static void nio_Path_relativize(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = (const char *)args[0], *b = nargs > 1 ? (const char *)args[1] : "";
    const char *sa[256], *sb[256]; int la[256], lb[256]; int na = nio_names(a, sa, la, 256), nb = nio_names(b, sb, lb, 256), c = 0;
    while (c < na && c < nb && la[c] == lb[c] && strncmp(sa[c], sb[c], (size_t)la[c]) == 0) c++;
    char *r = (char *)calloc(1, strlen(a) * 3 + strlen(b) + 8); size_t w = 0;
    for (int i = c; i < na; i++) { if (w) r[w++] = NIO_SEP; r[w++] = '.'; r[w++] = '.'; }
    for (int i = c; i < nb; i++) { if (w) r[w++] = NIO_SEP; memcpy(r + w, sb[i], (size_t)lb[i]); w += (size_t)lb[i]; }
    r[w] = 0; nio_ret(frame, r);
}

/* ---- Files ---- */
static void nio_Files_exists(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct stat st; FIO_RET_INT(frame, args[0] != NULL && stat((const char *)args[0], &st) == 0); }
static void nio_Files_notExists(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct stat st; FIO_RET_INT(frame, args[0] != NULL && stat((const char *)args[0], &st) != 0 && errno == ENOENT); }
static void nio_Files_isDirectory(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_INT(frame, args[0] != NULL && nio_isdir((const char *)args[0])); }
static void nio_Files_isRegularFile(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct stat st; FIO_RET_INT(frame, args[0] != NULL && stat((const char *)args[0], &st) == 0 && S_ISREG(st.st_mode)); }
static void nio_Files_isReadable(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_INT(frame, args[0] != NULL && access((const char *)args[0], 4) == 0); }
static void nio_Files_isWritable(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_INT(frame, args[0] != NULL && access((const char *)args[0], 2) == 0); }
static void nio_Files_isSymbolicLink(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; (void)args; FIO_RET_INT(frame, 0); }
static void nio_Files_size(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct stat st; const char *p = (const char *)args[0];
    if (stat(p, &st) != 0) { nio_throw_errno(p, errno); nio_void(frame); return; }
    FIO_RET_LONG(frame, (int64_t)st.st_size);
}
static void nio_Files_delete(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; nio_void(frame);
    if (remove(p) == 0 || rmdir(p) == 0) return;
    int e = errno; nio_throw_errno(p, e == EEXIST ? ENOTEMPTY : e);
}
static void nio_Files_deleteIfExists(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0];
    if (remove(p) == 0 || rmdir(p) == 0) { FIO_RET_INT(frame, 1); return; }
    int e = errno; if (e == ENOENT) { FIO_RET_INT(frame, 0); return; }
    nio_throw_errno(p, e == EEXIST ? ENOTEMPTY : e); frame->has_result = 0;
}
static void nio_Files_createFile(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; int fd = open(p, O_WRONLY | O_CREAT | O_EXCL | FIO_BINARY, 0666);
    if (fd < 0) { nio_throw_errno(p, errno); nio_void(frame); return; }
    close(fd); nio_ret(frame, args[0]);
}
static void nio_Files_createDirectory(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0];
    if (fio_mkdir(p) != 0) { nio_throw_errno(p, errno); nio_void(frame); return; }
    nio_ret(frame, args[0]);
}
static void nio_Files_createDirectories(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; const char *p = (const char *)args[0]; char *t = strdup(p); size_t n = strlen(t);
    for (size_t i = nio_root_len(t) + 1; i <= n; i++) {
        if (i == n || nio_is_sep(t[i])) { char c = t[i]; t[i] = 0; if (!nio_isdir(t) && fio_mkdir(t) != 0 && !nio_isdir(t)) { int e = errno; free(t); nio_throw_errno(p, e); nio_void(frame); return; } t[i] = c; }
    }
    free(t); nio_ret(frame, args[0]);
}
static void nio_Files_readAllBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; long n = 0; unsigned char *d = nio_read_file((const char *)args[0], &n);
    if (d == NULL) { nio_void(frame); return; }
    void *arr = str_new_array((int)n, 1); memcpy((char *)arr + 8, d, (size_t)n); free(d); nio_ret(frame, arr);
}
static void nio_Files_readString(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; long n = 0; unsigned char *d = nio_read_file((const char *)args[0], &n);
    if (d == NULL) { nio_void(frame); return; }
    nio_ret(frame, d);   /* the file as the C string it is (a NUL inside ends it) */
}
static void *nio_new_list(void) { return nio_new("java/util/ArrayList", "()V", NULL, 0); }
static void nio_list_add(void *list, void *v) { void *a[2] = { list, v }; nio_call("java/util/ArrayList", "add", "(Ljava/lang/Object;)Z", a, 2); }
static void *nio_lines_of(const unsigned char *d, long n) {
    void *list = nio_new_list(); long s = 0;
    for (long i = 0; i <= n; i++) {
        if (i == n || d[i] == '\n' || d[i] == '\r') {
            if (i == n && s == n) break;
            nio_list_add(list, strndup((const char *)d + s, (size_t)(i - s)));
            if (i < n && d[i] == '\r' && i + 1 < n && d[i + 1] == '\n') i++;
            s = i + 1;
        }
    }
    return list;
}
static void nio_Files_readAllLines(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; long n = 0; unsigned char *d = nio_read_file((const char *)args[0], &n);
    if (d == NULL) { nio_void(frame); return; }
    nio_ret(frame, nio_lines_of(d, n)); free(d);
}
static void nio_Files_lines(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; long n = 0; unsigned char *d = nio_read_file((const char *)args[0], &n);
    if (d == NULL) { nio_void(frame); return; }
    void *list = nio_lines_of(d, n); free(d); void *a[1] = { list };
    nio_ret(frame, nio_call("java/util/ArrayList", "stream", "()Ljava/util/stream/Stream;", a, 1));
}
static void nio_Files_write_bytes(nabu_interp_frame_t *frame, void **args, int nargs) {   /* write(Path, byte[], OpenOption...) */
    const char *p = (const char *)args[0]; void *arr = args[1];
    if (nio_write_file(p, arr != NULL ? (char *)arr + 8 : "", arr != NULL ? *(int *)arr : 0, nio_write_flags(nargs > 2 ? args[2] : NULL))) nio_ret(frame, args[0]); else nio_void(frame);
}
static void nio_Files_writeString(nabu_interp_frame_t *frame, void **args, int nargs) {   /* writeString(Path, CharSequence[, Charset], OpenOption...) */
    const char *p = (const char *)args[0]; const char *s = args[1] != NULL ? (const char *)args[1] : ""; void *opts = nargs > 2 ? args[nargs - 1] : NULL;
    if (nio_write_file(p, s, (long)strlen(s), nio_write_flags(opts))) nio_ret(frame, args[0]); else nio_void(frame);
}
static void nio_Files_write_lines(nabu_interp_frame_t *frame, void **args, int nargs) {   /* write(Path, Iterable, [Charset,] OpenOption...) */
    const char *p = (const char *)args[0]; void *opts = nargs > 2 ? args[nargs - 1] : NULL; void *it = args[1];
    size_t cap = 256, n = 0; char *buf = (char *)malloc(cap);
    void *a[1] = { it }; void *iter = nio_vcall("java/lang/Iterable", "iterator", "()Ljava/util/Iterator;", a, 1);
    for (;;) {
        void *h[1] = { iter }; if (!(int)(intptr_t)nio_vcall("java/util/Iterator", "hasNext", "()Z", h, 1)) break;
        void *e = nio_vcall("java/util/Iterator", "next", "()Ljava/lang/Object;", h, 1);
        const char *s = e != NULL ? (const char *)e : "null"; size_t l = strlen(s);
        while (n + l + 3 > cap) { cap *= 2; buf = (char *)realloc(buf, cap); }
        memcpy(buf + n, s, l); n += l;
#ifdef _WIN32
        buf[n++] = '\r';
#endif
        buf[n++] = '\n';
    }
    if (nio_write_file(p, buf, (long)n, nio_write_flags(opts))) nio_ret(frame, args[0]); else nio_void(frame);
    free(buf);
}
static int nio_copy_file(const char *a, const char *b, int replace) {
    struct stat st; if (stat(a, &st) != 0) { nio_throw_errno(a, errno); return 0; }
    if (!replace && stat(b, &st) == 0) { nio_throw_errno(b, EEXIST); return 0; }
    if (nio_isdir(a)) { if (!nio_isdir(b) && fio_mkdir(b) != 0) { nio_throw_errno(b, errno); return 0; } return 1; }
    long n = 0; unsigned char *d = nio_read_file(a, &n); if (d == NULL) return 0;
    int ok = nio_write_file(b, d, n, O_CREAT | O_TRUNC); free(d); return ok;
}
static void nio_Files_copy(nabu_interp_frame_t *frame, void **args, int nargs) {
    if (nio_copy_file((const char *)args[0], (const char *)args[1], nio_has_option(nargs > 2 ? args[2] : NULL, "REPLACE_EXISTING"))) nio_ret(frame, args[1]); else nio_void(frame);
}
static void nio_Files_move(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = (const char *)args[0], *b = (const char *)args[1]; int replace = nio_has_option(nargs > 2 ? args[2] : NULL, "REPLACE_EXISTING"); int ok;
#ifdef _WIN32
    ok = MoveFileExA(a, b, replace ? MOVEFILE_REPLACE_EXISTING : 0) != 0; if (!ok) errno = GetLastError() == ERROR_FILE_NOT_FOUND || GetLastError() == ERROR_PATH_NOT_FOUND ? ENOENT : GetLastError() == ERROR_ALREADY_EXISTS || GetLastError() == ERROR_FILE_EXISTS ? EEXIST : EACCES;
#else
    if (replace) ok = rename(a, b) == 0;
    else if (link(a, b) == 0) ok = unlink(a) == 0;   /* fails when b exists: no gap between looking and moving */
    else if (errno == EPERM || errno == EXDEV) ok = rename(a, b) == 0;   /* a directory, or another file system */
    else ok = 0;
#endif
    if (!ok) { int e = errno; nio_throw_errno(e == EEXIST ? b : a, e); nio_void(frame); return; }
    nio_ret(frame, args[1]);
}
static char *nio_temp_name(const char *dir, const char *prefix, const char *suffix) {
    static unsigned long ctr = 0; char buf[4400];
    snprintf(buf, sizeof buf, "%s%c%s%lu%lu%s", dir, NIO_SEP, prefix != NULL ? prefix : "", (unsigned long)time(NULL) * 7919UL + (ctr++) * 104729UL + (unsigned long)clock(), (unsigned long)(size_t)&buf % 100000UL, suffix != NULL ? suffix : "");
    return strdup(buf);
}
static const char *nio_tmpdir(void) {
    const char *t = getenv("TMPDIR"); if (t == NULL) t = getenv("TEMP"); if (t == NULL) t = getenv("TMP");
#ifdef _WIN32
    return t != NULL ? t : "C:\\Windows\\Temp";
#else
    return t != NULL ? t : "/tmp";
#endif
}
static void nio_make_temp(nabu_interp_frame_t *frame, const char *dir, const char *prefix, const char *suffix, int is_dir) {
    for (int tries = 0; tries < 100; tries++) {
        char *p = nio_temp_name(dir, prefix, suffix);
        if (is_dir ? fio_mkdir(p) == 0 : ((tries = tries), 1)) {
            if (!is_dir) { int fd = open(p, O_WRONLY | O_CREAT | O_EXCL | FIO_BINARY, 0600); if (fd < 0) { if (errno == EEXIST) { free(p); continue; } nio_throw_errno(p, errno); nio_void(frame); return; } close(fd); }
            nio_ret(frame, p); return;
        }
        if (errno != EEXIST) { nio_throw_errno(p, errno); nio_void(frame); return; }
        free(p);
    }
    nio_throw("java/io/IOException", "java/lang/Exception", "Unable to create temporary file"); nio_void(frame);
}
static void nio_Files_createTempFile(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nio_make_temp(frame, nio_tmpdir(), (const char *)args[0], args[1] != NULL ? (const char *)args[1] : ".tmp", 0); }
static void nio_Files_createTempFileIn(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nio_make_temp(frame, (const char *)args[0], (const char *)args[1], args[2] != NULL ? (const char *)args[2] : ".tmp", 0); }
static void nio_Files_createTempDirectory(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nio_make_temp(frame, nio_tmpdir(), (const char *)args[0], "", 1); }
static void nio_Files_createTempDirectoryIn(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; nio_make_temp(frame, (const char *)args[0], (const char *)args[1], "", 1); }
static void *nio_dir_entries(const char *p, int recursive) {   /* an ArrayList of paths, a directory before what is in it */
    void *list = nio_new_list(); DIR *d = opendir(p);
    if (d == NULL) { nio_throw_errno(p, errno == ENOTDIR ? ENOTDIR : errno); return NULL; }
    int cap = 16, n = 0; char **names = (char **)malloc(sizeof(char *) * (size_t)cap); struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (strcmp(e->d_name, ".") == 0 || strcmp(e->d_name, "..") == 0) continue;
        if (n == cap) { cap *= 2; names = (char **)realloc(names, sizeof(char *) * (size_t)cap); }
        names[n++] = strdup(e->d_name);
    }
    closedir(d); qsort(names, (size_t)n, sizeof(char *), fio_cmp_names);
    for (int i = 0; i < n; i++) {
        char *full = (char *)nio_join(p, names[i]); nio_list_add(list, full);
        if (recursive && nio_isdir(full)) { void *sub = nio_dir_entries(full, 1); if (sub != NULL) { void *a[1] = { sub }; void *it = nio_call("java/util/ArrayList", "iterator", "()Ljava/util/Iterator;", a, 1);
            for (;;) { void *h[1] = { it }; if (!(int)(intptr_t)nio_vcall("java/util/Iterator", "hasNext", "()Z", h, 1)) break; nio_list_add(list, nio_vcall("java/util/Iterator", "next", "()Ljava/lang/Object;", h, 1)); } } }
        free(names[i]);
    }
    free(names); return list;
}
static void nio_Files_list(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; void *l = nio_dir_entries((const char *)args[0], 0); if (l == NULL) { nio_void(frame); return; }
    void *a[1] = { l }; nio_ret(frame, nio_call("java/util/ArrayList", "stream", "()Ljava/util/stream/Stream;", a, 1));
}
static void nio_Files_walk(nabu_interp_frame_t *frame, void **args, int nargs) {   /* walk(Path, FileVisitOption...) and walk(Path, int, FileVisitOption...) */
    const char *p = (const char *)args[0]; int depth1 = nargs > 2;
    if (!nio_isdir(p)) { void *l = nio_new_list(); nio_list_add(l, args[0]); void *a[1] = { l }; nio_ret(frame, nio_call("java/util/ArrayList", "stream", "()Ljava/util/stream/Stream;", a, 1)); return; }
    void *l = nio_dir_entries(p, !(depth1 && (int)(intptr_t)args[1] <= 1)); if (l == NULL) { nio_void(frame); return; }
    void *root = nio_new_list(); nio_list_add(root, args[0]);
    { void *a[2] = { root, l }; nio_call("java/util/ArrayList", "addAll", "(Ljava/util/Collection;)Z", a, 2); }
    void *a[1] = { root }; nio_ret(frame, nio_call("java/util/ArrayList", "stream", "()Ljava/util/stream/Stream;", a, 1));
}
static void nio_Files_newInputStream(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; void *a[1] = { args[0] }; nio_ret(frame, nio_new("java/io/FileInputStream", "(Ljava/lang/String;)V", a, 1)); }
static void nio_Files_newOutputStream(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a[2] = { args[0], (void *)(intptr_t)(nio_has_option(nargs > 1 ? args[1] : NULL, "APPEND") ? 1 : 0) };
    nio_ret(frame, nio_new("java/io/FileOutputStream", "(Ljava/lang/String;Z)V", a, 2));
}
static void nio_Files_newBufferedReader(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; void *a[1] = { args[0] }; void *fr = nio_new("java/io/FileReader", "(Ljava/lang/String;)V", a, 1);
    if (fr == NULL) { nio_void(frame); return; }
    void *b[1] = { fr }; nio_ret(frame, nio_new("java/io/BufferedReader", "(Ljava/io/Reader;)V", b, 1));
}
static void nio_Files_newBufferedWriter(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *a[2] = { args[0], (void *)(intptr_t)(nio_has_option(nargs > 1 ? args[nargs - 1] : NULL, "APPEND") ? 1 : 0) };
    void *fw = nio_new("java/io/FileWriter", "(Ljava/lang/String;Z)V", a, 2);
    if (fw == NULL) { nio_void(frame); return; }
    void *b[1] = { fw }; nio_ret(frame, nio_new("java/io/BufferedWriter", "(Ljava/io/Writer;)V", b, 1));
}
static void nio_Files_getLastModifiedTime(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct stat st; const char *p = (const char *)args[0];
    if (stat(p, &st) != 0) { nio_throw_errno(p, errno); nio_void(frame); return; }
    void *a[1] = { (void *)(intptr_t)((int64_t)st.st_mtime * 1000) };
    nio_ret(frame, nio_call("java/nio/file/attribute/FileTime", "fromMillis", "(J)Ljava/nio/file/attribute/FileTime;", a, 1));
}
static void nio_Files_isSameFile(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; nabu_interp_frame_t t1, t2; void *a1[2] = { NULL, args[0] }, *a2[2] = { NULL, args[1] }; fio_canonicalize0(&t1, a1, 2); fio_canonicalize0(&t2, a2, 2);
    FIO_RET_INT(frame, strcmp((const char *)t1.result, (const char *)t2.result) == 0);
}

static void register_nio_natives(void) {
    static const char *const P = "Ljava/nio/file/Path;";
    char d[400];
#ifndef _WIN32
    if (getenv("NABU_NIO_STRING") == NULL) return;   /* Linux and macOS: the JDK's own file system (sun.nio.fs) runs as bytecode over nabu_unixfs.h; NABU_NIO_STRING brings the Path-as-String natives back */
#endif
    register_native("java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", nio_Path_of);
    register_native("java/nio/file/Path", "of", "(Ljava/net/URI;)Ljava/nio/file/Path;", nio_Path_ofURI);
    register_native("java/nio/file/Paths", "get", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", nio_Path_of);
    register_native("java/io/File", "toPath", "()Ljava/nio/file/Path;", nio_File_toPath);
    const char *S = "java/lang/String";
    register_native(S, "toFile", "()Ljava/io/File;", nio_Path_toFile);
    register_native(S, "isAbsolute", "()Z", nio_Path_isAbsolute);
    register_native(S, "getRoot", "()Ljava/nio/file/Path;", nio_Path_getRoot);
    register_native(S, "getFileName", "()Ljava/nio/file/Path;", nio_Path_getFileName);
    register_native(S, "getParent", "()Ljava/nio/file/Path;", nio_Path_getParent);
    register_native(S, "getNameCount", "()I", nio_Path_getNameCount);
    register_native(S, "getName", "(I)Ljava/nio/file/Path;", nio_Path_getName);
    register_native(S, "normalize", "()Ljava/nio/file/Path;", nio_Path_normalize);
    register_native(S, "toAbsolutePath", "()Ljava/nio/file/Path;", nio_Path_toAbsolutePath);
    register_native(S, "toRealPath", "([Ljava/nio/file/LinkOption;)Ljava/nio/file/Path;", nio_Path_toRealPath);
    register_native(S, "resolve", "(Ljava/lang/String;)Ljava/nio/file/Path;", nio_Path_resolve);
    register_native(S, "resolve", "(Ljava/nio/file/Path;)Ljava/nio/file/Path;", nio_Path_resolve);
    register_native(S, "resolveSibling", "(Ljava/lang/String;)Ljava/nio/file/Path;", nio_Path_resolveSibling);
    register_native(S, "resolveSibling", "(Ljava/nio/file/Path;)Ljava/nio/file/Path;", nio_Path_resolveSibling);
    register_native(S, "relativize", "(Ljava/nio/file/Path;)Ljava/nio/file/Path;", nio_Path_relativize);
    const char *F = "java/nio/file/Files";
#define NIO_F(name, sig, fn) do { snprintf(d, sizeof d, "%s", sig); register_native(F, name, d, fn); } while (0)
    NIO_F("exists", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", nio_Files_exists);
    NIO_F("notExists", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", nio_Files_notExists);
    NIO_F("isDirectory", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", nio_Files_isDirectory);
    NIO_F("isRegularFile", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", nio_Files_isRegularFile);
    NIO_F("isReadable", "(Ljava/nio/file/Path;)Z", nio_Files_isReadable);
    NIO_F("isWritable", "(Ljava/nio/file/Path;)Z", nio_Files_isWritable);
    NIO_F("isSymbolicLink", "(Ljava/nio/file/Path;)Z", nio_Files_isSymbolicLink);
    NIO_F("size", "(Ljava/nio/file/Path;)J", nio_Files_size);
    NIO_F("delete", "(Ljava/nio/file/Path;)V", nio_Files_delete);
    NIO_F("deleteIfExists", "(Ljava/nio/file/Path;)Z", nio_Files_deleteIfExists);
    NIO_F("createFile", "(Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createFile);
    NIO_F("createDirectory", "(Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createDirectory);
    NIO_F("createDirectories", "(Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createDirectories);
    NIO_F("readAllBytes", "(Ljava/nio/file/Path;)[B", nio_Files_readAllBytes);
    NIO_F("readString", "(Ljava/nio/file/Path;)Ljava/lang/String;", nio_Files_readString);
    NIO_F("readString", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/lang/String;", nio_Files_readString);
    NIO_F("readAllLines", "(Ljava/nio/file/Path;)Ljava/util/List;", nio_Files_readAllLines);
    NIO_F("readAllLines", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/util/List;", nio_Files_readAllLines);
    NIO_F("lines", "(Ljava/nio/file/Path;)Ljava/util/stream/Stream;", nio_Files_lines);
    NIO_F("lines", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/util/stream/Stream;", nio_Files_lines);
    NIO_F("write", "(Ljava/nio/file/Path;[B[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;", nio_Files_write_bytes);
    NIO_F("write", "(Ljava/nio/file/Path;Ljava/lang/Iterable;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;", nio_Files_write_lines);
    NIO_F("write", "(Ljava/nio/file/Path;Ljava/lang/Iterable;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;", nio_Files_write_lines);
    NIO_F("writeString", "(Ljava/nio/file/Path;Ljava/lang/CharSequence;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;", nio_Files_writeString);
    NIO_F("writeString", "(Ljava/nio/file/Path;Ljava/lang/CharSequence;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/nio/file/Path;", nio_Files_writeString);
    NIO_F("copy", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;", nio_Files_copy);
    NIO_F("move", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;", nio_Files_move);
    NIO_F("createTempFile", "(Ljava/lang/String;Ljava/lang/String;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createTempFile);
    NIO_F("createTempFile", "(Ljava/nio/file/Path;Ljava/lang/String;Ljava/lang/String;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createTempFileIn);
    NIO_F("createTempDirectory", "(Ljava/lang/String;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createTempDirectory);
    NIO_F("createTempDirectory", "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/file/Path;", nio_Files_createTempDirectoryIn);
    NIO_F("list", "(Ljava/nio/file/Path;)Ljava/util/stream/Stream;", nio_Files_list);
    NIO_F("walk", "(Ljava/nio/file/Path;[Ljava/nio/file/FileVisitOption;)Ljava/util/stream/Stream;", nio_Files_walk);
    NIO_F("walk", "(Ljava/nio/file/Path;I[Ljava/nio/file/FileVisitOption;)Ljava/util/stream/Stream;", nio_Files_walk);
    NIO_F("newInputStream", "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;", nio_Files_newInputStream);
    NIO_F("newOutputStream", "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/OutputStream;", nio_Files_newOutputStream);
    NIO_F("newBufferedReader", "(Ljava/nio/file/Path;)Ljava/io/BufferedReader;", nio_Files_newBufferedReader);
    NIO_F("newBufferedReader", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;", nio_Files_newBufferedReader);
    NIO_F("newBufferedWriter", "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/BufferedWriter;", nio_Files_newBufferedWriter);
    NIO_F("newBufferedWriter", "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/io/BufferedWriter;", nio_Files_newBufferedWriter);
    NIO_F("getLastModifiedTime", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileTime;", nio_Files_getLastModifiedTime);
    NIO_F("isSameFile", "(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z", nio_Files_isSameFile);
#undef NIO_F
    (void)P;
}
