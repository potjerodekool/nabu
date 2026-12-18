/* The JDK's own file system on Linux and macOS (sun.nio.fs: UnixPath, UnixFileSystemProvider, UnixFileAttributes, UnixDirectoryStream, ...)
 * runs as bytecode over these natives: UnixNativeDispatcher (the system calls on paths in native memory), the FileChannelImpl dispatcher
 * (UnixFileDispatcherImpl) and the Linux/BSD specifics. A path is the address of a NUL terminated byte string in native memory (the
 * NativeBuffer of the JDK, made with Unsafe), a file is the int in the `fd` field of a FileDescriptor. Errors are a UnixException(errno),
 * which the Java side turns into NoSuchFileException, AccessDeniedException and so on. Included by nabu_classfile.c after nabu_net.h. */
#ifndef _WIN32
#include <dirent.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <sys/statvfs.h>
#include <sys/uio.h>
#include <pwd.h>
#include <grp.h>
#include <fcntl.h>
#include <errno.h>
#include <limits.h>

#define UFS_P(i) ((const char *)(intptr_t)args[i])
#define UFS_I(i) ((int)(intptr_t)args[i])
#define UFS_L(i) ((int64_t)(intptr_t)args[i])

/* throws UnixException(errno) */
static void ufs_throw(nabu_interp_frame_t *frame, int err) {
    void *a[1] = { (void *)(intptr_t)err };
    void *e = nio_new("sun/nio/fs/UnixException", "(I)V", a, 1);
    if (e != NULL) nabu_interp_throw_object(e);
    frame->has_result = 0;
}
static void ufs_ioe(nabu_interp_frame_t *frame, int err) {
    nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", strerror(err));
    frame->has_result = 0;
}
static void *ufs_bytes(const char *s, size_t n) {
    void *arr = str_new_array((int)n, 1); memcpy((char *)arr + 8, s, n); nabu_interp_tag_array(arr, "[B"); return arr;
}
/* a call that gives an int: the result, or a UnixException */
#define UFS_CALL_INT(frame, expr) do { int _r = (expr); if (_r < 0) { ufs_throw(frame, errno); return; } FIO_RET_INT(frame, _r); } while (0)
#define UFS_CALL_VOID(frame, expr) do { int _r = (expr); if (_r < 0) { ufs_throw(frame, errno); return; } (frame)->has_result = 0; } while (0)

static void ufs_init(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_INT(frame, 0); }
static void ufs_noop(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->has_result = 0; }
static void ufs_false(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_INT(frame, 0); }
static void ufs_getcwd(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs; char b[PATH_MAX]; if (getcwd(b, sizeof b) == NULL) { ufs_throw(frame, errno); return; }
    nio_ret(frame, ufs_bytes(b, strlen(b)));
}
static void ufs_dup(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_INT(frame, dup(UFS_I(0))); }
static void ufs_open0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_INT(frame, open(UFS_P(0), UFS_I(1), (mode_t)UFS_I(2))); }
static void ufs_openat0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_INT(frame, openat(UFS_I(0), UFS_P(1), UFS_I(2), (mode_t)UFS_I(3))); }
static void ufs_close0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, close(UFS_I(0))); }
static void ufs_link0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, link(UFS_P(0), UFS_P(1))); }
static void ufs_unlink0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, unlink(UFS_P(0))); }
static void ufs_unlinkat0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, unlinkat(UFS_I(0), UFS_P(1), UFS_I(2))); }
static void ufs_mknod0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, mknod(UFS_P(0), (mode_t)UFS_I(1), (dev_t)UFS_L(2))); }
static void ufs_rename0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, rename(UFS_P(0), UFS_P(1))); }
static void ufs_renameat0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, renameat(UFS_I(0), UFS_P(1), UFS_I(2), UFS_P(3))); }
static void ufs_mkdir0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, mkdir(UFS_P(0), (mode_t)UFS_I(1))); }
static void ufs_rmdir0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, rmdir(UFS_P(0))); }
static void ufs_readlink0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; char b[PATH_MAX + 1]; ssize_t n = readlink(UFS_P(0), b, PATH_MAX); if (n < 0) { ufs_throw(frame, errno); return; }
    nio_ret(frame, ufs_bytes(b, (size_t)n));
}
static void ufs_realpath0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; char b[PATH_MAX + 1]; if (realpath(UFS_P(0), b) == NULL) { ufs_throw(frame, errno); return; }
    nio_ret(frame, ufs_bytes(b, strlen(b)));
}
static void ufs_symlink0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, symlink(UFS_P(0), UFS_P(1))); }

/* the fields of UnixFileAttributes */
static void ufs_fill_attrs(void *at, const struct stat *st) {
    const char *C = "sun/nio/fs/UnixFileAttributes";
#define SETF(n, v) fio_set_field(at, C, n, (void *)(intptr_t)(int64_t)(v))
    SETF("st_mode", st->st_mode); SETF("st_ino", st->st_ino); SETF("st_dev", st->st_dev); SETF("st_rdev", st->st_rdev);
    SETF("st_nlink", st->st_nlink); SETF("st_uid", st->st_uid); SETF("st_gid", st->st_gid); SETF("st_size", st->st_size);
#ifdef __APPLE__
    SETF("st_atime_sec", st->st_atimespec.tv_sec); SETF("st_atime_nsec", st->st_atimespec.tv_nsec);
    SETF("st_mtime_sec", st->st_mtimespec.tv_sec); SETF("st_mtime_nsec", st->st_mtimespec.tv_nsec);
    SETF("st_ctime_sec", st->st_ctimespec.tv_sec); SETF("st_ctime_nsec", st->st_ctimespec.tv_nsec);
    SETF("st_birthtime_sec", st->st_birthtimespec.tv_sec); SETF("st_birthtime_nsec", st->st_birthtimespec.tv_nsec); SETF("birthtime_available", 1);
#else
    SETF("st_atime_sec", st->st_atim.tv_sec); SETF("st_atime_nsec", st->st_atim.tv_nsec);
    SETF("st_mtime_sec", st->st_mtim.tv_sec); SETF("st_mtime_nsec", st->st_mtim.tv_nsec);
    SETF("st_ctime_sec", st->st_ctim.tv_sec); SETF("st_ctime_nsec", st->st_ctim.tv_nsec);
#endif
#undef SETF
}
static void ufs_stat0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* returns the errno, 0 for success */
    (void)nargs; struct stat st; if (stat(UFS_P(0), &st) < 0) { FIO_RET_INT(frame, errno); return; }
    ufs_fill_attrs(args[1], &st); FIO_RET_INT(frame, 0);
}
static void ufs_lstat0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct stat st; if (lstat(UFS_P(0), &st) < 0) { ufs_throw(frame, errno); return; }
    ufs_fill_attrs(args[1], &st); frame->has_result = 0;
}
static void ufs_fstat0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct stat st; if (fstat(UFS_I(0), &st) < 0) { ufs_throw(frame, errno); return; }
    ufs_fill_attrs(args[1], &st); frame->has_result = 0;
}
static void ufs_fstatat0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct stat st; if (fstatat(UFS_I(0), UFS_P(1), &st, UFS_I(2)) < 0) { ufs_throw(frame, errno); return; }
    ufs_fill_attrs(args[3], &st); frame->has_result = 0;
}
static void ufs_chown0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, chown(UFS_P(0), (uid_t)UFS_I(1), (gid_t)UFS_I(2))); }
static void ufs_lchown0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, lchown(UFS_P(0), (uid_t)UFS_I(1), (gid_t)UFS_I(2))); }
static void ufs_fchown0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, fchown(UFS_I(0), (uid_t)UFS_I(1), (gid_t)UFS_I(2))); }
static void ufs_chmod0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, chmod(UFS_P(0), (mode_t)UFS_I(1))); }
static void ufs_fchmod0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, fchmod(UFS_I(0), (mode_t)UFS_I(1))); }
static void ufs_fchmodat0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; UFS_CALL_VOID(frame, fchmodat(UFS_I(0), UFS_P(1), (mode_t)UFS_I(2), UFS_I(3))); }
static void ufs_timespec(struct timespec *ts, int64_t nanos) { ts->tv_sec = (time_t)(nanos / 1000000000LL); ts->tv_nsec = (long)(nanos % 1000000000LL); if (ts->tv_nsec < 0) { ts->tv_nsec += 1000000000L; ts->tv_sec--; } }
static void ufs_futimens0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct timespec t[2]; ufs_timespec(&t[0], UFS_L(1)); ufs_timespec(&t[1], UFS_L(2)); UFS_CALL_VOID(frame, futimens(UFS_I(0), t));
}
static void ufs_utimensat0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct timespec t[2]; ufs_timespec(&t[0], UFS_L(2)); ufs_timespec(&t[1], UFS_L(3)); UFS_CALL_VOID(frame, utimensat(UFS_I(0), UFS_P(1), t, UFS_I(4)));
}
static void ufs_opendir0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; DIR *d = opendir(UFS_P(0)); if (d == NULL) { ufs_throw(frame, errno); return; } FIO_RET_LONG(frame, (intptr_t)d);
}
static void ufs_fdopendir(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; DIR *d = fdopendir(UFS_I(0)); if (d == NULL) { ufs_throw(frame, errno); return; } FIO_RET_LONG(frame, (intptr_t)d);
}
static void ufs_closedir(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; closedir((DIR *)(intptr_t)UFS_L(0)); frame->has_result = 0; }
static void ufs_readdir0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; errno = 0; struct dirent *e = readdir((DIR *)(intptr_t)UFS_L(0));
    if (e == NULL) { if (errno != 0) { ufs_throw(frame, errno); return; } nio_ret(frame, NULL); return; }
    nio_ret(frame, ufs_bytes(e->d_name, strlen(e->d_name)));
}
static void ufs_read0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = read(UFS_I(0), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2)); if (n < 0) { ufs_throw(frame, errno); return; } FIO_RET_INT(frame, n);
}
static void ufs_write0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = write(UFS_I(0), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2)); if (n < 0) { ufs_throw(frame, errno); return; } FIO_RET_INT(frame, n);
}
static void ufs_access0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_INT(frame, access(UFS_P(0), UFS_I(1)) < 0 ? errno : 0); }
static void ufs_getpwuid(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct passwd *p = getpwuid((uid_t)UFS_I(0)); if (p == NULL) { ufs_throw(frame, errno ? errno : ENOENT); return; } nio_ret(frame, ufs_bytes(p->pw_name, strlen(p->pw_name)));
}
static void ufs_getgrgid(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct group *g = getgrgid((gid_t)UFS_I(0)); if (g == NULL) { ufs_throw(frame, errno ? errno : ENOENT); return; } nio_ret(frame, ufs_bytes(g->gr_name, strlen(g->gr_name)));
}
static void ufs_getpwnam0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct passwd *p = getpwnam(UFS_P(0)); FIO_RET_INT(frame, p != NULL ? (int)p->pw_uid : -1); }
static void ufs_getgrnam0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct group *g = getgrnam(UFS_P(0)); FIO_RET_INT(frame, g != NULL ? (int)g->gr_gid : -1); }
static void ufs_statvfs0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; struct statvfs s; if (statvfs(UFS_P(0), &s) < 0) { ufs_throw(frame, errno); return; }
    const char *C = "sun/nio/fs/UnixFileStoreAttributes";
    fio_set_field(args[1], C, "f_frsize", (void *)(intptr_t)s.f_frsize); fio_set_field(args[1], C, "f_blocks", (void *)(intptr_t)s.f_blocks);
    fio_set_field(args[1], C, "f_bfree", (void *)(intptr_t)s.f_bfree); fio_set_field(args[1], C, "f_bavail", (void *)(intptr_t)s.f_bavail);
    frame->has_result = 0;
}
/* LinuxNativeDispatcher.directCopy0(dst, src, addressToPollForCancel): copies the file; a non-zero int at the address cancels */
static void ufs_directCopy0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int dst = UFS_I(0), src = UFS_I(1); volatile int *cancel = (volatile int *)(intptr_t)UFS_L(2);
    char buf[65536]; ssize_t n;
    while ((n = read(src, buf, sizeof buf)) > 0) {
        if (cancel != NULL && *cancel != 0) { ufs_throw(frame, ECANCELED); return; }
        for (ssize_t off = 0; off < n; ) { ssize_t w = write(dst, buf + off, (size_t)(n - off)); if (w < 0) { ufs_throw(frame, errno); return; } off += w; }
    }
    if (n < 0) { ufs_throw(frame, errno); return; }
    FIO_RET_INT(frame, 0);
}
#ifdef __APPLE__
#include <sys/clonefile.h>
/* BsdNativeDispatcher.clonefile0(src, dst, flags): 0 or the errno (the copy of a file on macOS tries a clone first) */
static void ufs_clonefile0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int r = clonefile(UFS_P(0), UFS_P(1), (uint32_t)UFS_I(2)); FIO_RET_INT(frame, r == 0 ? 0 : errno);
}
#endif
/* UnixFileSystem.bufferedCopy0(dst, src, address, size, addressToPollForCancel): the copy of the other systems than Linux (macOS) */
static void ufs_bufferedCopy0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int dst = UFS_I(0), src = UFS_I(1); char *buf = (char *)(intptr_t)UFS_L(2); int size = UFS_I(3); volatile int *cancel = (volatile int *)(intptr_t)UFS_L(4);
    ssize_t n;
    while ((n = read(src, buf, (size_t)size)) > 0) {
        if (cancel != NULL && *cancel != 0) { ufs_throw(frame, ECANCELED); return; }
        for (ssize_t off = 0; off < n; ) { ssize_t w = write(dst, buf + off, (size_t)(n - off)); if (w < 0) { ufs_throw(frame, errno); return; } off += w; }
    }
    if (n < 0) { ufs_throw(frame, errno); return; }
    nio_void(frame);
}
/* MacOSXNativeDispatcher.normalizepath(char[], form): the path as it is (not normalized to NFD/NFC; macOS only, untested here) */
static void ufs_normalizepath(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int n = args[0] != NULL ? *(int *)args[0] : 0;
    void *arr = str_new_array(n, 2); if (n > 0) memcpy((char *)arr + 8, (char *)args[0] + 8, (size_t)n * 2); nabu_interp_tag_array(arr, "[C"); nio_ret(frame, arr);
}
static void ufs_strerror(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; const char *m = strerror(UFS_I(0)); nio_ret(frame, ufs_bytes(m, strlen(m))); }

/* ---- the dispatcher of FileChannelImpl (sun.nio.ch.UnixFileDispatcherImpl) ---- */
static int ufs_fd_of(void *fdo) { int fd = (int)(intptr_t)fio_field(fdo, "java/io/FileDescriptor", "fd"); return fd; }
static int ufs_blocking_begin(void) { if (!nabu_threads_active) return 0; nabu_gil_release(); return 1; }
static void ufs_blocking_end(int b) { if (b) nabu_gil_acquire(); }
/* IOS_EOF (-1) for the end of the file, else the count */
static void ufs_fd_read0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int b = ufs_blocking_begin(); ssize_t n = read(ufs_fd_of(args[0]), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2)); int err = errno; ufs_blocking_end(b);
    if (n < 0) { ufs_ioe(frame, err); return; } FIO_RET_INT(frame, n == 0 ? -1 : n);
}
static void ufs_fd_pread0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = pread(ufs_fd_of(args[0]), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2), (off_t)UFS_L(3)); if (n < 0) { ufs_ioe(frame, errno); return; } FIO_RET_INT(frame, n == 0 ? -1 : n);
}
static void ufs_fd_readv0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = readv(ufs_fd_of(args[0]), (struct iovec *)(intptr_t)UFS_L(1), UFS_I(2)); if (n < 0) { ufs_ioe(frame, errno); return; } FIO_RET_LONG(frame, n == 0 ? -1 : n);
}
static void ufs_fd_write0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int b = ufs_blocking_begin(); ssize_t n = write(ufs_fd_of(args[0]), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2)); int err = errno; ufs_blocking_end(b);
    if (n < 0) { ufs_ioe(frame, err); return; } FIO_RET_INT(frame, n);
}
static void ufs_fd_pwrite0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = pwrite(ufs_fd_of(args[0]), (void *)(intptr_t)UFS_L(1), (size_t)UFS_I(2), (off_t)UFS_L(3)); if (n < 0) { ufs_ioe(frame, errno); return; } FIO_RET_INT(frame, n);
}
static void ufs_fd_writev0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; ssize_t n = writev(ufs_fd_of(args[0]), (struct iovec *)(intptr_t)UFS_L(1), UFS_I(2)); if (n < 0) { ufs_ioe(frame, errno); return; } FIO_RET_LONG(frame, n);
}
static void ufs_fd_force0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; int r = fsync(ufs_fd_of(args[0])); if (r < 0) { ufs_ioe(frame, errno); return; } FIO_RET_INT(frame, 0); }
static void ufs_fd_seek0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int64_t off = UFS_L(1); off_t r = off < 0 ? lseek(ufs_fd_of(args[0]), 0, SEEK_CUR) : lseek(ufs_fd_of(args[0]), (off_t)off, SEEK_SET);
    if (r < 0) { ufs_ioe(frame, errno); return; } FIO_RET_LONG(frame, r);
}
static void ufs_fd_truncate0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; if (ftruncate(ufs_fd_of(args[0]), (off_t)UFS_L(1)) < 0) { ufs_ioe(frame, errno); return; } FIO_RET_INT(frame, 0); }
static void ufs_fd_size0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct stat st; if (fstat(ufs_fd_of(args[0]), &st) < 0) { ufs_ioe(frame, errno); return; } FIO_RET_LONG(frame, st.st_size); }
static void ufs_fd_available0(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; int fd = ufs_fd_of(args[0]); struct stat st; if (fstat(fd, &st) < 0) { ufs_ioe(frame, errno); return; }
    off_t pos = lseek(fd, 0, SEEK_CUR); int64_t n = S_ISREG(st.st_mode) && pos >= 0 ? st.st_size - pos : 0; if (n < 0) n = 0; if (n > 2147483647) n = 2147483647; FIO_RET_INT(frame, n);
}
static void ufs_fd_isOther0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; struct stat st; if (fstat(ufs_fd_of(args[0]), &st) < 0) { ufs_ioe(frame, errno); return; } FIO_RET_INT(frame, !S_ISREG(st.st_mode)); }
static void ufs_fd_lock0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_INT(frame, 0); }   /* LOCKED: one process here */
static void ufs_fd_granularity0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_LONG(frame, sysconf(_SC_PAGESIZE)); }
static void ufs_fd_map0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* prot: MAP_RO 0, MAP_RW 1, MAP_PV 2 */
    (void)nargs; int prot = UFS_I(1), pr = prot == 0 ? PROT_READ : PROT_READ | PROT_WRITE, fl = prot == 2 ? MAP_PRIVATE : MAP_SHARED;
    void *p = mmap(NULL, (size_t)UFS_L(3), pr, fl, ufs_fd_of(args[0]), (off_t)UFS_L(2)); if (p == MAP_FAILED) { ufs_ioe(frame, errno); return; } FIO_RET_LONG(frame, (intptr_t)p);
}
static void ufs_fd_unmap0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; FIO_RET_INT(frame, munmap((void *)(intptr_t)UFS_L(0), (size_t)UFS_L(1))); }
static void ufs_fd_unsupported(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; FIO_RET_LONG(frame, -6); }   /* IOS_UNSUPPORTED_CASE: the JDK copies by itself */

static void register_unixfs_natives(void) {
    const char *U = "sun/nio/fs/UnixNativeDispatcher";
    register_native(U, "init", "()I", ufs_init);
    register_native(U, "getcwd", "()[B", ufs_getcwd);
    register_native(U, "dup", "(I)I", ufs_dup);
    register_native(U, "open0", "(JII)I", ufs_open0);
    register_native(U, "openat0", "(IJII)I", ufs_openat0);
    register_native(U, "close0", "(I)V", ufs_close0);
    register_native(U, "link0", "(JJ)V", ufs_link0);
    register_native(U, "unlink0", "(J)V", ufs_unlink0);
    register_native(U, "unlinkat0", "(IJI)V", ufs_unlinkat0);
    register_native(U, "mknod0", "(JIJ)V", ufs_mknod0);
    register_native(U, "rename0", "(JJ)V", ufs_rename0);
    register_native(U, "renameat0", "(IJIJ)V", ufs_renameat0);
    register_native(U, "mkdir0", "(JI)V", ufs_mkdir0);
    register_native(U, "rmdir0", "(J)V", ufs_rmdir0);
    register_native(U, "readlink0", "(J)[B", ufs_readlink0);
    register_native(U, "realpath0", "(J)[B", ufs_realpath0);
    register_native(U, "symlink0", "(JJ)V", ufs_symlink0);
    register_native(U, "stat0", "(JLsun/nio/fs/UnixFileAttributes;)I", ufs_stat0);
    register_native(U, "lstat0", "(JLsun/nio/fs/UnixFileAttributes;)V", ufs_lstat0);
    register_native(U, "fstat0", "(ILsun/nio/fs/UnixFileAttributes;)V", ufs_fstat0);
    register_native(U, "fstatat0", "(IJILsun/nio/fs/UnixFileAttributes;)V", ufs_fstatat0);
    register_native(U, "chown0", "(JII)V", ufs_chown0);
    register_native(U, "lchown0", "(JII)V", ufs_lchown0);
    register_native(U, "fchown0", "(III)V", ufs_fchown0);
    register_native(U, "chmod0", "(JI)V", ufs_chmod0);
    register_native(U, "fchmod0", "(II)V", ufs_fchmod0);
    register_native(U, "fchmodat0", "(IJII)V", ufs_fchmodat0);
    register_native(U, "futimens0", "(IJJ)V", ufs_futimens0);
    register_native(U, "utimensat0", "(IJJJI)V", ufs_utimensat0);
    register_native(U, "opendir0", "(J)J", ufs_opendir0);
    register_native(U, "fdopendir", "(I)J", ufs_fdopendir);
    register_native(U, "closedir", "(J)V", ufs_closedir);
    register_native(U, "readdir0", "(J)[B", ufs_readdir0);
    register_native(U, "read0", "(IJI)I", ufs_read0);
    register_native(U, "write0", "(IJI)I", ufs_write0);
    register_native(U, "access0", "(JI)I", ufs_access0);
    register_native(U, "getpwuid", "(I)[B", ufs_getpwuid);
    register_native(U, "getgrgid", "(I)[B", ufs_getgrgid);
    register_native(U, "getpwnam0", "(J)I", ufs_getpwnam0);
    register_native(U, "getgrnam0", "(J)I", ufs_getgrnam0);
    register_native(U, "statvfs0", "(JLsun/nio/fs/UnixFileStoreAttributes;)V", ufs_statvfs0);
    register_native(U, "strerror", "(I)[B", ufs_strerror);
    register_native(U, "fchmodatNoFollowSupported0", "()Z", ufs_false);
    register_native("sun/nio/fs/LinuxNativeDispatcher", "init", "()V", ufs_noop);
    register_native("sun/nio/fs/LinuxNativeDispatcher", "directCopy0", "(IIJ)I", ufs_directCopy0);
    register_native("sun/nio/fs/BsdFileSystem", "directCopy0", "(IIJ)I", ufs_directCopy0);
#ifdef __APPLE__
    register_native("sun/nio/fs/BsdNativeDispatcher", "clonefile0", "(JJI)I", ufs_clonefile0);
#endif
    register_native("sun/nio/fs/UnixFileSystem", "bufferedCopy0", "(IIJIJ)V", ufs_bufferedCopy0);
    register_native("sun/nio/fs/BsdNativeDispatcher", "initIDs", "()V", ufs_noop);
    register_native("sun/nio/fs/MacOSXNativeDispatcher", "initIDs", "()V", ufs_noop);
    register_native("sun/nio/fs/MacOSXNativeDispatcher", "normalizepath", "([CI)[C", ufs_normalizepath);
    const char *D = "sun/nio/ch/UnixFileDispatcherImpl";
    const char *FD = "Ljava/io/FileDescriptor;";
    char d[160];
#define UFS_D(name, rest, fn) do { snprintf(d, sizeof d, "(%s%s", FD, rest); register_native(D, name, d, fn); } while (0)
    UFS_D("read0", "JI)I", ufs_fd_read0); UFS_D("pread0", "JIJ)I", ufs_fd_pread0); UFS_D("readv0", "JI)J", ufs_fd_readv0);
    UFS_D("write0", "JI)I", ufs_fd_write0); UFS_D("pwrite0", "JIJ)I", ufs_fd_pwrite0); UFS_D("writev0", "JI)J", ufs_fd_writev0);
    UFS_D("force0", "Z)I", ufs_fd_force0); UFS_D("seek0", "J)J", ufs_fd_seek0); UFS_D("truncate0", "J)I", ufs_fd_truncate0);
    UFS_D("size0", ")J", ufs_fd_size0); UFS_D("available0", ")I", ufs_fd_available0); UFS_D("isOther0", ")Z", ufs_fd_isOther0);
    UFS_D("lock0", "ZJJZ)I", ufs_fd_lock0); UFS_D("release0", "JJ)V", ufs_noop);
    UFS_D("map0", "IJJZ)J", ufs_fd_map0); UFS_D("setDirect0", ")I", ufs_false);
    register_native(D, "allocationGranularity0", "()J", ufs_fd_granularity0);
    register_native(D, "unmap0", "(JJ)I", ufs_fd_unmap0);
    snprintf(d, sizeof d, "(%sJJ%sZ)J", FD, FD); register_native(D, "transferTo0", d, ufs_fd_unsupported);
    snprintf(d, sizeof d, "(%s%sJJZ)J", FD, FD); register_native(D, "transferFrom0", d, ufs_fd_unsupported);
    register_native(D, "init0", "()V", ufs_noop);
    register_native("sun/nio/ch/FileDispatcherImpl", "init0", "()V", ufs_noop);
#undef UFS_D
}
#endif
