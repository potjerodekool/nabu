/* java.io files in the interpreter: the natives of the file system (UnixFileSystem on Linux and macOS, WinNTFileSystem on Windows),
 * FileDescriptor, FileInputStream, FileOutputStream and RandomAccessFile. They work on C file descriptors that are kept in the int
 * field `fd` of the FileDescriptor, so the JDK's own classes (File, FileReader, Scanner(File), PrintWriter(File) ...) run on them
 * as bytecode. Included by nabu_classfile.c, after str_new_array and register_native. Paths are UTF-8 and used as they are (on
 * Windows the ANSI functions: a file name outside the code page does not work). */
#ifndef _WIN32
#include <sys/ioctl.h>
#endif
#include <stdlib.h>
#include <time.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <dirent.h>
#ifdef _WIN32
#include <io.h>
#include <direct.h>
#define FIO_BINARY O_BINARY
int rand_s(unsigned int *);   /* msvcrt, declared by stdlib.h only with _CRT_RAND_S */
#define fio_mkdir(p) _mkdir(p)
#define rmdir _rmdir
#else
#define FIO_BINARY 0
#define fio_mkdir(p) mkdir((p), 0777)
#endif

static void *fio_field(void *obj, const char *cls, const char *name) {
    int fi = nabu_interp_field_index(cls, name);
    if (obj == NULL || fi < 0) return NULL;
    return ((void **)((char *)obj + sizeof(nabu_object)))[fi];
}
static void fio_set_field(void *obj, const char *cls, const char *name, void *v) {
    int fi = nabu_interp_field_index(cls, name);
    if (obj != NULL && fi >= 0) ((void **)((char *)obj + sizeof(nabu_object)))[fi] = v;
}
/* the C descriptor of a stream or random access file: this.fd.fd (-1 when closed) */
static int fio_fd(void *self, const char *cls) {
    void *fdo = fio_field(self, cls, "fd");
    if (fdo == NULL) return -1;
    int fd = (int)(intptr_t)fio_field(fdo, "java/io/FileDescriptor", "fd");
#ifdef _WIN32
    if (fd < 0) {   /* a pipe of a child process: the JDK's ProcessImpl gives the FileDescriptor a handle only; make it a descriptor of the C library, once */
        intptr_t hd = (intptr_t)fio_field(fdo, "java/io/FileDescriptor", "handle");
        if (hd != 0 && hd != -1) { fd = _open_osfhandle(hd, _O_BINARY); if (fd >= 0) fio_set_field(fdo, "java/io/FileDescriptor", "fd", (void *)(intptr_t)fd); }
    }
#endif
    return fd;
}
static const char *fio_path_of(void *file) { return (const char *)fio_field(file, "java/io/File", "path"); }
static const char *fio_errtext(int e) {
#ifdef _WIN32
    switch (e) { case ENOENT: return "The system cannot find the file specified"; case EACCES: return "Access is denied"; case EEXIST: return "The file exists"; default: break; }
#endif
    return strerror(e);
}
static void fio_throw_errno(const char *cls, const char *path, int e) {
    char msg[1200];
    if (path != NULL) snprintf(msg, sizeof msg, "%s (%s)", path, fio_errtext(e)); else snprintf(msg, sizeof msg, "%s", fio_errtext(e));
    nabu_interp_throw_msg(cls, "java/io/IOException", msg);
}
#define FIO_RET_INT(frame, v) do { (frame)->result = (void *)(intptr_t)(v); (frame)->has_result = 1; } while (0)
#define FIO_RET_LONG(frame, v) do { (frame)->result = (void *)(intptr_t)(int64_t)(v); (frame)->has_result = 1; } while (0)

/* ---- the file system ---- */
static void fio_noop(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->has_result = 0; }
static void fio_getBooleanAttributes0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; struct stat st; int r = 0;
    if (p != NULL && p[0] != 0 && stat(p, &st) == 0) {
        r |= 0x01;
        if (S_ISREG(st.st_mode)) r |= 0x02;
        if (S_ISDIR(st.st_mode)) r |= 0x04;
#ifndef _WIN32
        { const char *b = strrchr(p, '/'); b = b != NULL ? b + 1 : p; if (b[0] == '.') r |= 0x08; }   /* hidden */
#endif
    }
    FIO_RET_INT(frame, r);
}
static void fio_checkAccess0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; int bits = nargs > 2 ? (int)(intptr_t)args[2] : 0, m = 0;
    if (bits & 4) m |= 4;
    if (bits & 2) m |= 2;
#ifndef _WIN32
    if (bits & 1) m |= 1;
#endif
    FIO_RET_INT(frame, p != NULL && access(p, m) == 0);
}
static void fio_getLastModifiedTime0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; struct stat st;
    FIO_RET_LONG(frame, p != NULL && stat(p, &st) == 0 ? (int64_t)st.st_mtime * 1000 : 0);
}
static void fio_getLength0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; struct stat st;
    FIO_RET_LONG(frame, p != NULL && stat(p, &st) == 0 ? (int64_t)st.st_size : 0);
}
/* changes permission bits through an open descriptor: no gap between looking at the file and changing it */
static int fio_chmod_bits(const char *p, int set_bits, int clear_bits) {
#ifdef _WIN32
    (void)set_bits; if (clear_bits & S_IWUSR) return chmod(p, S_IREAD) == 0; return 1;
#else
    int fd = open(p, O_RDONLY); struct stat st; int ok = 0;
    if (fd < 0) return 0;
    if (fstat(fd, &st) == 0) ok = fchmod(fd, ((st.st_mode | (mode_t)set_bits) & ~(mode_t)clear_bits) & 07777) == 0;
    close(fd); return ok;
#endif
}
static void fio_setPermission0(nabu_interp_frame_t *frame, void **args, int nargs) {
#ifdef _WIN32
    (void)args; (void)nargs; FIO_RET_INT(frame, 1);
#else
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; int access_bits = nargs > 2 ? (int)(intptr_t)args[2] : 0, enable = nargs > 3 ? (int)(intptr_t)args[3] != 0 : 1, owner = nargs > 4 ? (int)(intptr_t)args[4] != 0 : 1;
    if (p == NULL) { FIO_RET_INT(frame, 0); return; }
    mode_t m = 0; if (access_bits & 4) m |= owner ? S_IRUSR : (S_IRUSR | S_IRGRP | S_IROTH); if (access_bits & 2) m |= owner ? S_IWUSR : (S_IWUSR | S_IWGRP | S_IWOTH); if (access_bits & 1) m |= owner ? S_IXUSR : (S_IXUSR | S_IXGRP | S_IXOTH);
    FIO_RET_INT(frame, enable ? fio_chmod_bits(p, (int)m, 0) : fio_chmod_bits(p, 0, (int)m));
#endif
}
static void fio_createFileExclusively0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? (const char *)args[1] : NULL;
    int fd = p != NULL ? open(p, O_WRONLY | O_CREAT | O_EXCL | FIO_BINARY, 0666) : -1;
    if (fd >= 0) { close(fd); FIO_RET_INT(frame, 1); return; }
    if (errno == EEXIST) { FIO_RET_INT(frame, 0); return; }
    fio_throw_errno("java/io/IOException", NULL, errno); frame->has_result = 0;
}
static void fio_delete_path(nabu_interp_frame_t *frame, const char *p) {
    int ok = p != NULL && (remove(p) == 0 || rmdir(p) == 0);
    FIO_RET_INT(frame, ok);
}
static void fio_delete0(nabu_interp_frame_t *frame, void **args, int nargs) { fio_delete_path(frame, nargs > 1 ? fio_path_of(args[1]) : NULL); }
static int fio_cmp_names(const void *a, const void *b) { return strcmp(*(char *const *)a, *(char *const *)b); }
static void fio_list0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; DIR *d = (p != NULL && p[0] != 0) ? opendir(p) : NULL;
    if (d == NULL) { frame->result = NULL; frame->has_result = 1; return; }
    int cap = 16, n = 0; char **names = (char **)malloc(sizeof(char *) * (size_t)cap);
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (strcmp(e->d_name, ".") == 0 || strcmp(e->d_name, "..") == 0) continue;
        if (n == cap) { cap *= 2; names = (char **)realloc(names, sizeof(char *) * (size_t)cap); }
        names[n++] = strdup(e->d_name);
    }
    closedir(d);
    qsort(names, (size_t)n, sizeof(char *), fio_cmp_names);   /* a stable order: the JDK gives the order of the file system */
    void *arr = str_new_array(n, 8);
    for (int i = 0; i < n; i++) ((void **)((char *)arr + 8))[i] = names[i];
    free(names);
    frame->result = arr; frame->has_result = 1;
}
static void fio_createDirectory0(nabu_interp_frame_t *frame, void **args, int nargs) { const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; FIO_RET_INT(frame, p != NULL && fio_mkdir(p) == 0); }
static void fio_rename0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *a = nargs > 1 ? fio_path_of(args[1]) : NULL, *b = nargs > 2 ? fio_path_of(args[2]) : NULL;
#ifdef _WIN32
    if (b != NULL) remove(b);   /* rename does not replace on Windows */
#endif
    FIO_RET_INT(frame, a != NULL && b != NULL && rename(a, b) == 0);
}
static void fio_setLastModifiedTime0(nabu_interp_frame_t *frame, void **args, int nargs) {
#ifdef _WIN32
    (void)args; (void)nargs; FIO_RET_INT(frame, 1);
#else
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL; int64_t ms = nargs > 2 ? (int64_t)(intptr_t)args[2] : 0;
    struct timeval tv[2]; tv[0].tv_sec = tv[1].tv_sec = (time_t)(ms / 1000); tv[0].tv_usec = tv[1].tv_usec = (suseconds_t)((ms % 1000) * 1000);
    FIO_RET_INT(frame, p != NULL && utimes(p, tv) == 0);
#endif
}
static void fio_setReadOnly0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 ? fio_path_of(args[1]) : NULL;
    FIO_RET_INT(frame, p != NULL && fio_chmod_bits(p, 0, S_IWUSR
#ifndef _WIN32
        | S_IWGRP | S_IWOTH
#endif
        ));
}
static void fio_getSpace0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_LONG(frame, 0); }
static void fio_getNameMax0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_LONG(frame, 255); }
/* the canonical form: symbolic links resolved for what exists, "." and ".." removed from the rest */
static void fio_canonicalize0(nabu_interp_frame_t *frame, void **args, int nargs) {
    const char *p = nargs > 1 && args[1] != NULL ? (const char *)args[1] : "";
    char full[4096], res[4096];
#ifdef _WIN32
    if (_fullpath(res, p, sizeof res) == NULL) snprintf(res, sizeof res, "%s", p);
    for (char *q = res; *q; q++) if (*q == '/') *q = '\\';
    (void)full;
#else
    if (realpath(p, res) == NULL) {
        if (p[0] == '/') snprintf(full, sizeof full, "%s", p);
        else { if (getcwd(full, sizeof full) == NULL) full[0] = 0; size_t l = strlen(full); snprintf(full + l, sizeof full - l, "/%s", p); }
        char *parts[256]; int np = 0; for (char *tok = strtok(full, "/"); tok != NULL && np < 256; tok = strtok(NULL, "/")) {
            if (strcmp(tok, ".") == 0 || tok[0] == 0) continue;
            if (strcmp(tok, "..") == 0) { if (np > 0) np--; continue; }
            parts[np++] = tok;
        }
        res[0] = 0; for (int i = 0; i < np; i++) { size_t l = strlen(res); snprintf(res + l, sizeof res - l, "/%s", parts[i]); }
        if (res[0] == 0) strcpy(res, "/");
    }
#endif
    frame->result = strdup(res); frame->has_result = 1;
}
static void fio_getFinalPath0(nabu_interp_frame_t *frame, void **args, int nargs) { frame->result = nargs > 1 ? args[1] : NULL; frame->has_result = 1; }
static void fio_getDriveDirectory(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = strdup(""); frame->has_result = 1; }
static void fio_listRoots0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_INT(frame, 0x4); }   /* C: */

/* ---- file descriptors and streams ---- */
static void fio_set_fd(void *self, const char *cls, int fd) {
    void *fdo = fio_field(self, cls, "fd");
    if (fdo != NULL) fio_set_field(fdo, "java/io/FileDescriptor", "fd", (void *)(intptr_t)fd);
#ifdef _WIN32
    /* the JDK's ProcessImpl hands the handle of a redirect (Redirect.to(file)) to the child: the descriptor's handle is there too */
    if (fdo != NULL && fd >= 0) fio_set_field(fdo, "java/io/FileDescriptor", "handle", (void *)(intptr_t)_get_osfhandle(fd));
#endif
}
static void fio_FileDescriptor_close0(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *self = nargs > 0 ? args[0] : NULL; int fd = (int)(intptr_t)fio_field(self, "java/io/FileDescriptor", "fd");
    if (fd > 2) close(fd);
    if (fd >= 0) fio_set_field(self, "java/io/FileDescriptor", "fd", (void *)(intptr_t)-1);
    frame->has_result = 0;
}
static void fio_getHandle(nabu_interp_frame_t *frame, void **args, int nargs) {
#ifdef _WIN32
    int fd = nargs > 0 ? (int)(intptr_t)args[0] : -1;
    if (fd >= 0) { intptr_t h = _get_osfhandle(fd); FIO_RET_LONG(frame, h == -1 ? -1 : (int64_t)h); return; }
#else
    (void)args; (void)nargs;
#endif
    FIO_RET_LONG(frame, -1);
}
static void fio_getAppend(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_INT(frame, 0); }
static void fio_sync0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->has_result = 0; }
static void fio_cleanupClose0(nabu_interp_frame_t *frame, void **args, int nargs) { int fd = nargs > 0 ? (int)(intptr_t)args[0] : -1; if (fd > 2) close(fd); frame->has_result = 0; }

static int fio_open_checked(void *self, const char *cls, const char *path, int flags, int mode_bits) {
    if (path == NULL) { nabu_interp_throw_msg("java/lang/NullPointerException", "java/lang/RuntimeException", NULL); return -1; }
    int fd = open(path, flags | FIO_BINARY, mode_bits);
    if (fd < 0) { fio_throw_errno("java/io/FileNotFoundException", path, errno); return -1; }
    struct stat st;
    if (fstat(fd, &st) == 0 && S_ISDIR(st.st_mode)) { char msg[1200]; close(fd); snprintf(msg, sizeof msg, "%s (Is a directory)", path); nabu_interp_throw_msg("java/io/FileNotFoundException", "java/io/IOException", msg); return -1; }
    fio_set_fd(self, cls, fd);
    return fd;
}
static void fio_FileInputStream_open0(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_open_checked(args[0], "java/io/FileInputStream", nargs > 1 ? (const char *)args[1] : NULL, O_RDONLY, 0); frame->has_result = 0;
}
static void fio_FileOutputStream_open0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int append = nargs > 2 && (int)(intptr_t)args[2] != 0;
    fio_open_checked(args[0], "java/io/FileOutputStream", nargs > 1 ? (const char *)args[1] : NULL, O_WRONLY | O_CREAT | (append ? O_APPEND : O_TRUNC), 0666); frame->has_result = 0;
}
static void fio_RandomAccessFile_open0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int mode = nargs > 2 ? (int)(intptr_t)args[2] : 1;   /* 1 read, 2 read and write */
    fio_open_checked(args[0], "java/io/RandomAccessFile", nargs > 1 ? (const char *)args[1] : NULL, (mode & 2) ? (O_RDWR | O_CREAT) : O_RDONLY, 0666); frame->has_result = 0;
}
/* reading or writing a pipe (a process) can block: the other threads run meanwhile */
static int fio_wait_begin(int fd) {
#ifndef _WIN32
    struct stat st;
    if (nabu_threads_active && fstat(fd, &st) == 0 && (S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode) || S_ISCHR(st.st_mode))) { nabu_gil_release(); return 1; }   /* a pipe, a socket or a terminal */
#else
    (void)fd;
#endif
    return 0;
}
static void fio_wait_end(int released) {
#ifndef _WIN32
    if (released) nabu_gil_acquire();
#else
    (void)released;
#endif
}
static int fio_read_bytes(nabu_interp_frame_t *frame, int fd, void *arr, int off, int len) {
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", "Stream Closed"); frame->has_result = 0; return 0; }
    int alen = arr != NULL ? *(int *)arr : 0;
    if (arr == NULL || off < 0 || len < 0 || off + len > alen) { nabu_interp_throw_msg("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException", NULL); frame->has_result = 0; return 0; }
    if (len == 0) { FIO_RET_INT(frame, 0); return 0; }
    if (fd == 0) fflush(stdout);
    int released = fio_wait_begin(fd);
    int n = (int)read(fd, (char *)arr + 8 + off, (unsigned)len);
    int err = errno;
    fio_wait_end(released);
    errno = err;
    if (n < 0) { fio_throw_errno("java/io/IOException", NULL, errno); frame->has_result = 0; return 0; }
    FIO_RET_INT(frame, n == 0 ? -1 : n);
    return n;
}
static void fio_FileInputStream_readBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_read_bytes(frame, fio_fd(args[0], "java/io/FileInputStream"), nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : 0);
}
static void fio_RandomAccessFile_readBytes0(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_read_bytes(frame, fio_fd(args[0], "java/io/RandomAccessFile"), nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : 0);
}
static void fio_read_one(nabu_interp_frame_t *frame, int fd) {
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", "Stream Closed"); frame->has_result = 0; return; }
    unsigned char c; int released = fio_wait_begin(fd);
    int n = (int)read(fd, &c, 1);
    int rerr = errno;
    fio_wait_end(released);
    errno = rerr;
    if (n < 0) { fio_throw_errno("java/io/IOException", NULL, errno); frame->has_result = 0; return; }
    FIO_RET_INT(frame, n == 0 ? -1 : (int)c);
}
static void fio_FileInputStream_read0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; fio_read_one(frame, fio_fd(args[0], "java/io/FileInputStream")); }
static void fio_RandomAccessFile_read0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; fio_read_one(frame, fio_fd(args[0], "java/io/RandomAccessFile")); }
static int64_t fio_seek(int fd, int64_t off, int whence) {
#ifdef _WIN32
    return _lseeki64(fd, off, whence);
#else
    return (int64_t)lseek(fd, (off_t)off, whence);
#endif
}
static int64_t fio_size(int fd) { struct stat st; return fstat(fd, &st) == 0 ? (int64_t)st.st_size : 0; }
static void fio_FileInputStream_length0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_LONG(frame, fio_size(fio_fd(args[0], "java/io/FileInputStream"))); }
static void fio_FileInputStream_position0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_LONG(frame, fio_seek(fio_fd(args[0], "java/io/FileInputStream"), 0, SEEK_CUR)); }
static void fio_FileInputStream_skip0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int fd = fio_fd(args[0], "java/io/FileInputStream"); int64_t n = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;
    int64_t cur = fio_seek(fd, 0, SEEK_CUR), end = fio_seek(fd, n, SEEK_CUR);
    FIO_RET_LONG(frame, cur < 0 || end < 0 ? 0 : end - cur);
}
static void fio_FileInputStream_available0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int fd = fio_fd(args[0], "java/io/FileInputStream"); struct stat st;
    if (fd >= 0 && fstat(fd, &st) == 0 && !S_ISREG(st.st_mode)) {
#ifdef _WIN32
        { HANDLE h = (HANDLE)_get_osfhandle(fd); DWORD avail = 0;   /* a pipe (standard input of a program that is piped to): the bytes that can be read now */
          if (h != INVALID_HANDLE_VALUE && GetFileType(h) == FILE_TYPE_PIPE && PeekNamedPipe(h, NULL, 0, NULL, &avail, NULL) && avail > 0) { FIO_RET_INT(frame, avail > 2147483647u ? 2147483647 : (int)avail); return; } }
#else
        /* a pipe or a socket: the bytes that can be read now (the reader of a child's output drains what is left when the child ends) */
        int n = 0;
        if ((S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode)) && ioctl(fd, FIONREAD, &n) == 0 && n > 0) { FIO_RET_INT(frame, n); return; }
#endif
        FIO_RET_INT(frame, 0); return;
    }
    if (fd < 0 || fstat(fd, &st) != 0) { FIO_RET_INT(frame, 0); return; }
    int64_t cur = fio_seek(fd, 0, SEEK_CUR), left = (int64_t)st.st_size - cur;
    FIO_RET_INT(frame, left < 0 ? 0 : left > 2147483647 ? 2147483647 : (int)left);
}
static void fio_FileInputStream_isRegularFile0(nabu_interp_frame_t *frame, void **args, int nargs) {
    void *fdo = nargs > 1 ? args[1] : NULL; int fd = (int)(intptr_t)fio_field(fdo, "java/io/FileDescriptor", "fd"); struct stat st;
    FIO_RET_INT(frame, fd >= 0 && fstat(fd, &st) == 0 && S_ISREG(st.st_mode));
}
static void fio_write_bytes(nabu_interp_frame_t *frame, int fd, void *arr, int off, int len) {
    frame->has_result = 0;
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", "Stream Closed"); return; }
    int alen = arr != NULL ? *(int *)arr : 0;
    if (arr == NULL || off < 0 || len < 0 || off + len > alen) { nabu_interp_throw_msg("java/lang/IndexOutOfBoundsException", "java/lang/RuntimeException", NULL); return; }
    if (fd == 1) fflush(stdout); else if (fd == 2) fflush(stderr);
    const char *p = (const char *)arr + 8 + off; int left = len;
    int released = fio_wait_begin(fd), err = 0;
    while (left > 0) { int n = (int)write(fd, p, (unsigned)left); if (n < 0) { err = errno; break; } p += n; left -= n; }
    fio_wait_end(released);
    if (err != 0) fio_throw_errno("java/io/IOException", NULL, err);
}
static void fio_FileOutputStream_writeBytes(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_write_bytes(frame, fio_fd(args[0], "java/io/FileOutputStream"), nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : 0);
}
static void fio_RandomAccessFile_writeBytes0(nabu_interp_frame_t *frame, void **args, int nargs) {
    fio_write_bytes(frame, fio_fd(args[0], "java/io/RandomAccessFile"), nargs > 1 ? args[1] : NULL, nargs > 2 ? (int)(intptr_t)args[2] : 0, nargs > 3 ? (int)(intptr_t)args[3] : 0);
}
static void fio_write_one(nabu_interp_frame_t *frame, int fd, int b) {
    frame->has_result = 0;
    if (fd < 0) { nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", "Stream Closed"); return; }
    if (fd == 1) fflush(stdout); else if (fd == 2) fflush(stderr);
    unsigned char c = (unsigned char)b;
    if (write(fd, &c, 1) < 0) fio_throw_errno("java/io/IOException", NULL, errno);
}
static void fio_FileOutputStream_write(nabu_interp_frame_t *frame, void **args, int nargs) { fio_write_one(frame, fio_fd(args[0], "java/io/FileOutputStream"), nargs > 1 ? (int)(intptr_t)args[1] : 0); }
static void fio_RandomAccessFile_write0(nabu_interp_frame_t *frame, void **args, int nargs) { fio_write_one(frame, fio_fd(args[0], "java/io/RandomAccessFile"), nargs > 1 ? (int)(intptr_t)args[1] : 0); }
static void fio_RandomAccessFile_getFilePointer(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_LONG(frame, fio_seek(fio_fd(args[0], "java/io/RandomAccessFile"), 0, SEEK_CUR)); }
static void fio_RandomAccessFile_seek0(nabu_interp_frame_t *frame, void **args, int nargs) { fio_seek(fio_fd(args[0], "java/io/RandomAccessFile"), nargs > 1 ? (int64_t)(intptr_t)args[1] : 0, SEEK_SET); frame->has_result = 0; }
static void fio_RandomAccessFile_length0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_LONG(frame, fio_size(fio_fd(args[0], "java/io/RandomAccessFile"))); }
static void fio_RandomAccessFile_setLength0(nabu_interp_frame_t *frame, void **args, int nargs) {
    int fd = fio_fd(args[0], "java/io/RandomAccessFile"); int64_t n = nargs > 1 ? (int64_t)(intptr_t)args[1] : 0;
    int64_t pos = fio_seek(fd, 0, SEEK_CUR);
#ifdef _WIN32
    _chsize_s(fd, n);
#else
    if (ftruncate(fd, (off_t)n) != 0) fio_throw_errno("java/io/IOException", NULL, errno);
#endif
    if (pos > n) fio_seek(fd, n, SEEK_SET);
    frame->has_result = 0;
}

/* FileInputStream.getChannel() / FileOutputStream.getChannel(): the JDK's FileChannelImpl needs direct buffers and the native dispatcher, so a
 * channel over the stream is given instead (Channels.newChannel): enough to read or write bytes (Scanner(File), Channels.newReader),
 * not for position(), size() or transferTo. */
static void fio_getChannel_impl(nabu_interp_frame_t *frame, void *stream, const char *impl, const char *ctor_desc) {
    nabu_classfile_load_class(impl);
    void *o = nabu_interp_new_object(impl);
    nabu_interp_method_t *init = nabu_interp_resolve_in_hierarchy(impl, "<init>", ctor_desc, 0);
    if (o != NULL && init != NULL) { void *ia[2] = { o, stream }; nabu_interp_invoke(init, ia, 2); }
    frame->result = o; frame->has_result = 1;
}
/* (Channels.newChannel would ask the stream for its channel again) */
static void fio_getChannel_in(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; fio_getChannel_impl(frame, args[0], "java/nio/channels/Channels$ReadableByteChannelImpl", "(Ljava/io/InputStream;)V"); }
static void fio_getChannel_out(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; fio_getChannel_impl(frame, args[0], "java/nio/channels/Channels$WritableByteChannelImpl", "(Ljava/io/OutputStream;)V"); }

/* SeedGenerator.getSystemEntropy: the JDK mixes properties, the network adapters and a listing of the temp directory (through sun.nio.fs); the
 * operating system's own random bytes do the same job */
static void fio_getSystemEntropy(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    void *arr = str_new_array(20, 1); unsigned char *b = (unsigned char *)arr + 8;
#ifdef _WIN32
    for (int i = 0; i < 20; i += 4) { unsigned int v = 0; rand_s(&v); memcpy(b + i, &v, 4); }
#else
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd < 0 || read(fd, b, 20) != 20) { for (int i = 0; i < 20; i++) b[i] = (unsigned char)(rand() ^ (int)time(NULL)); }
    if (fd >= 0) close(fd);
#endif
    frame->result = arr; frame->has_result = 1;
}
/* System.exit: Shutdown.exit logs the exit through System.Logger first (a ServiceLoader and the module system, which crash here): no log; halt0 ends the process */
static void fio_Shutdown_halt0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)frame; fflush(stdout); fflush(stderr); _exit(nargs > 0 ? (int)(intptr_t)args[0] : 0);   /* exit() would wait for the other threads (Windows) */
}
static void register_fileio_natives(void) {
    static const char *const fs[] = { "java/io/UnixFileSystem", "java/io/WinNTFileSystem" };
    for (int i = 0; i < 2; i++) {
        const char *c = fs[i];
        register_native(c, "initIDs", "()V", fio_noop);
        register_native(c, "getBooleanAttributes0", "(Ljava/io/File;)I", fio_getBooleanAttributes0);
        register_native(c, "checkAccess0", "(Ljava/io/File;I)Z", fio_checkAccess0);
        register_native(c, "getLastModifiedTime0", "(Ljava/io/File;)J", fio_getLastModifiedTime0);
        register_native(c, "getLength0", "(Ljava/io/File;)J", fio_getLength0);
        register_native(c, "setPermission0", "(Ljava/io/File;IZZ)Z", fio_setPermission0);
        register_native(c, "createFileExclusively0", "(Ljava/lang/String;)Z", fio_createFileExclusively0);
        register_native(c, "list0", "(Ljava/io/File;)[Ljava/lang/String;", fio_list0);
        register_native(c, "createDirectory0", "(Ljava/io/File;)Z", fio_createDirectory0);
        register_native(c, "rename0", "(Ljava/io/File;Ljava/io/File;)Z", fio_rename0);
        register_native(c, "setLastModifiedTime0", "(Ljava/io/File;J)Z", fio_setLastModifiedTime0);
        register_native(c, "setReadOnly0", "(Ljava/io/File;)Z", fio_setReadOnly0);
        register_native(c, "getSpace0", "(Ljava/io/File;I)J", fio_getSpace0);
        register_native(c, "getNameMax0", "(Ljava/lang/String;)J", fio_getNameMax0);
        register_native(c, "getNameMax0", "(Ljava/lang/String;)I", fio_getNameMax0);
        register_native(c, "canonicalize0", "(Ljava/lang/String;)Ljava/lang/String;", fio_canonicalize0);
        register_native(c, "delete0", "(Ljava/io/File;)Z", fio_delete0);
        register_native(c, "delete0", "(Ljava/io/File;Z)Z", fio_delete0);
        register_native(c, "getFinalPath0", "(Ljava/lang/String;)Ljava/lang/String;", fio_getFinalPath0);
        register_native(c, "getDriveDirectory", "(I)Ljava/lang/String;", fio_getDriveDirectory);
        register_native(c, "listRoots0", "()I", fio_listRoots0);
    }
    register_native("sun/security/provider/SeedGenerator", "getSystemEntropy", "()[B", fio_getSystemEntropy);
    register_native("java/lang/Shutdown", "logRuntimeExit", "(I)V", fio_noop);
    register_native("java/lang/Shutdown", "halt0", "(I)V", fio_Shutdown_halt0);
    register_native("java/lang/Shutdown", "beforeHalt", "()V", fio_noop);
    register_native("java/io/FileDescriptor", "initIDs", "()V", fio_noop);
    register_native("java/io/FileDescriptor", "close0", "()V", fio_FileDescriptor_close0);
    register_native("java/io/FileDescriptor", "getHandle", "(I)J", fio_getHandle);
    register_native("java/io/FileDescriptor", "getAppend", "(I)Z", fio_getAppend);
    register_native("java/io/FileDescriptor", "sync0", "()V", fio_sync0);
    register_native("java/io/FileCleanable", "cleanupClose0", "(IJ)V", fio_cleanupClose0);
    register_native("java/io/FileInputStream", "initIDs", "()V", fio_noop);
    register_native("java/io/FileInputStream", "getChannel", "()Ljava/nio/channels/FileChannel;", fio_getChannel_in);
    register_native("java/io/FileOutputStream", "getChannel", "()Ljava/nio/channels/FileChannel;", fio_getChannel_out);
    register_native("java/io/FileInputStream", "open0", "(Ljava/lang/String;)V", fio_FileInputStream_open0);
    register_native("java/io/FileInputStream", "read0", "()I", fio_FileInputStream_read0);
    register_native("java/io/FileInputStream", "readBytes", "([BII)I", fio_FileInputStream_readBytes);
    register_native("java/io/FileInputStream", "length0", "()J", fio_FileInputStream_length0);
    register_native("java/io/FileInputStream", "position0", "()J", fio_FileInputStream_position0);
    register_native("java/io/FileInputStream", "skip0", "(J)J", fio_FileInputStream_skip0);
    register_native("java/io/FileInputStream", "available0", "()I", fio_FileInputStream_available0);
    register_native("java/io/FileInputStream", "isRegularFile0", "(Ljava/io/FileDescriptor;)Z", fio_FileInputStream_isRegularFile0);
    register_native("java/io/FileOutputStream", "initIDs", "()V", fio_noop);
    register_native("java/io/FileOutputStream", "open0", "(Ljava/lang/String;Z)V", fio_FileOutputStream_open0);
    register_native("java/io/FileOutputStream", "write", "(IZ)V", fio_FileOutputStream_write);
    register_native("java/io/FileOutputStream", "writeBytes", "([BIIZ)V", fio_FileOutputStream_writeBytes);
    register_native("java/io/RandomAccessFile", "initIDs", "()V", fio_noop);
    register_native("java/io/RandomAccessFile", "open0", "(Ljava/lang/String;I)V", fio_RandomAccessFile_open0);
    register_native("java/io/RandomAccessFile", "read0", "()I", fio_RandomAccessFile_read0);
    register_native("java/io/RandomAccessFile", "readBytes0", "([BII)I", fio_RandomAccessFile_readBytes0);
    register_native("java/io/RandomAccessFile", "write0", "(I)V", fio_RandomAccessFile_write0);
    register_native("java/io/RandomAccessFile", "writeBytes0", "([BII)V", fio_RandomAccessFile_writeBytes0);
    register_native("java/io/RandomAccessFile", "getFilePointer", "()J", fio_RandomAccessFile_getFilePointer);
    register_native("java/io/RandomAccessFile", "seek0", "(J)V", fio_RandomAccessFile_seek0);
    register_native("java/io/RandomAccessFile", "length0", "()J", fio_RandomAccessFile_length0);
    register_native("java/io/RandomAccessFile", "setLength0", "(J)V", fio_RandomAccessFile_setLength0);
}
