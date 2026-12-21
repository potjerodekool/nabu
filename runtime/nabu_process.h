/* Processes in the interpreter: the natives of java.lang.ProcessImpl and ProcessHandleImpl, so that the JDK's own ProcessBuilder,
 * Runtime.exec and Process run as bytecode. POSIX (Linux, macOS): fork and execvp with pipes. On Windows starting a process is an
 * IOException. Included by nabu_classfile.c, after nabu_net.h. */
#ifdef _WIN32
/* Windows: the natives of the JDK's own ProcessImpl (CreateProcessW with pipes) and ProcessHandleImpl (by process id). */
#include <io.h>
#include <fcntl.h>
static int proc_block_begin(void) { if (!nabu_threads_active) return 0; nabu_gil_release(); return 1; }   /* the other threads run while this one waits */
static void proc_block_end(int released) { if (released) nabu_gil_acquire(); }
/* An interpreter String (UTF-8, the char 0 as C0 80) as UTF-16 with `*len` units (a NUL after them); free() it. */
static wchar_t *proc_wide(const char *s, int *len) {
    size_t n = strlen(s); char *b = (char *)malloc(n + 1); size_t w = 0;
    for (size_t i = 0; i < n; i++) { if ((unsigned char)s[i] == 0xC0 && (unsigned char)s[i + 1] == 0x80) { b[w++] = 0; i++; } else b[w++] = s[i]; }
    int u = MultiByteToWideChar(CP_UTF8, 0, b, (int)w, NULL, 0);
    wchar_t *out = (wchar_t *)calloc((size_t)u + 2, sizeof(wchar_t));
    MultiByteToWideChar(CP_UTF8, 0, b, (int)w, out, u);
    free(b); if (len != NULL) *len = u;
    return out;
}
static void proc_win_throw(const char *what, DWORD e) {
    char text[300] = "", msg[400];
    FormatMessageA(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, NULL, e, 0, text, sizeof text, NULL);
    size_t n = strlen(text); while (n > 0 && (text[n - 1] == '\r' || text[n - 1] == '\n' || text[n - 1] == ' ' || text[n - 1] == '.')) text[--n] = 0;
    snprintf(msg, sizeof msg, "%s error=%lu, %s", what, (unsigned long)e, text);
    nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", msg);
}
/* create(cmdstr, envblock, dir, long[] handles, redirectErrorStream): handles[i] is -1 for a pipe (the parent's end is put there), else a handle the
 * child gets. The result is the handle of the process. */
static void proc_win_create(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = NULL; frame->has_result = 1;
    if (nargs < 5 || args[0] == NULL || args[3] == NULL) return;
    int64_t *h = (int64_t *)((char *)args[3] + 8);
    int merge = (int)(intptr_t)args[4] & 1;
    HANDLE child[3] = { NULL, NULL, NULL }, parent[3] = { NULL, NULL, NULL };
    SECURITY_ATTRIBUTES sa = { sizeof sa, NULL, TRUE };
    DWORD err = 0;
    for (int i = 0; i < 3 && err == 0; i++) {
        if (i == 2 && merge) { child[2] = child[1]; continue; }
        if (h[i] != -1) {
            if (!DuplicateHandle(GetCurrentProcess(), (HANDLE)(intptr_t)h[i], GetCurrentProcess(), &child[i], 0, TRUE, DUPLICATE_SAME_ACCESS)) err = GetLastError();
        } else {
            HANDLE r, w;
            if (!CreatePipe(&r, &w, &sa, 0)) { err = GetLastError(); break; }
            child[i] = i == 0 ? r : w; parent[i] = i == 0 ? w : r;
            SetHandleInformation(parent[i], HANDLE_FLAG_INHERIT, 0);
        }
    }
    int cl = 0, el = 0; wchar_t *cmd = NULL, *env = NULL, *dir = NULL;
    PROCESS_INFORMATION pi; memset(&pi, 0, sizeof pi);
    if (err == 0) {
        cmd = proc_wide((const char *)args[0], &cl);
        env = args[1] != NULL ? proc_wide((const char *)args[1], &el) : NULL;
        dir = args[2] != NULL ? proc_wide((const char *)args[2], NULL) : NULL;
        STARTUPINFOW si; memset(&si, 0, sizeof si); si.cb = sizeof si; si.dwFlags = STARTF_USESTDHANDLES;
        si.hStdInput = child[0]; si.hStdOutput = child[1]; si.hStdError = child[2];
        fflush(NULL);
        if (!CreateProcessW(NULL, cmd, NULL, NULL, TRUE, CREATE_UNICODE_ENVIRONMENT, env, dir, &si, &pi)) err = GetLastError();
    }
    for (int i = 0; i < 3; i++) if (child[i] != NULL && !(i == 2 && merge)) CloseHandle(child[i]);
    free(cmd); free(env); free(dir);
    if (err != 0) {
        for (int i = 0; i < 3; i++) if (parent[i] != NULL) CloseHandle(parent[i]);
        proc_win_throw("CreateProcess", err);
        return;
    }
    CloseHandle(pi.hThread);
    for (int i = 0; i < 3; i++) h[i] = parent[i] != NULL ? (int64_t)(intptr_t)parent[i] : -1;
    frame->result = (void *)(intptr_t)pi.hProcess;
}
#define PROC_H(i) ((HANDLE)(intptr_t)args[i])
static void proc_win_stillActive(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)STILL_ACTIVE; frame->has_result = 1; }
static void proc_win_exitCode(nabu_interp_frame_t *frame, void **args, int nargs) {
    DWORD c = 0; (void)nargs; if (!GetExitCodeProcess(PROC_H(0), &c)) c = (DWORD)-1;
    frame->result = (void *)(intptr_t)(int)c; frame->has_result = 1;
}
static void proc_win_wait(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (handle) and (handle, millis): other threads run meanwhile */
    DWORD ms = INFINITE; if (nargs > 1) { int64_t m = (int64_t)(intptr_t)args[1]; ms = m < 0 ? 0 : m > 0x7ffffff0 ? 0x7ffffff0 : (DWORD)m; }
    int released = proc_block_begin();
    WaitForSingleObject(PROC_H(0), ms);
    proc_block_end(released);
    frame->has_result = 0;
}
static void proc_win_terminate(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; TerminateProcess(PROC_H(0), 1); frame->has_result = 0; }
static void proc_win_pid0(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = (void *)(intptr_t)GetProcessId(PROC_H(0)); frame->has_result = 1; }
static void proc_win_alive(nabu_interp_frame_t *frame, void **args, int nargs) {
    DWORD c = 0; (void)nargs; frame->result = (void *)(intptr_t)(GetExitCodeProcess(PROC_H(0), &c) && c == STILL_ACTIVE); frame->has_result = 1;
}
static void proc_win_closeHandle(nabu_interp_frame_t *frame, void **args, int nargs) { (void)nargs; frame->result = (void *)(intptr_t)(CloseHandle(PROC_H(0)) != 0); frame->has_result = 1; }
static void proc_win_environmentBlock(nabu_interp_frame_t *frame, void **args, int nargs) {   /* "NAME=value" entries, each followed by a char 0 */
    (void)args; (void)nargs;
    wchar_t *e = GetEnvironmentStringsW(); size_t cap = 4096, n = 0; char *out = (char *)malloc(cap);
    for (wchar_t *p = e; p != NULL && *p; ) {
        int u = WideCharToMultiByte(CP_UTF8, 0, p, -1, NULL, 0, NULL, NULL);
        if (n + (size_t)u + 4 > cap) { cap = (n + (size_t)u + 4) * 2; out = (char *)realloc(out, cap); }
        WideCharToMultiByte(CP_UTF8, 0, p, -1, out + n, u, NULL, NULL);
        n += (size_t)u - 1; out[n++] = (char)0xC0; out[n++] = (char)0x80;
        p += wcslen(p) + 1;
    }
    out[n] = 0;
    if (e != NULL) FreeEnvironmentStringsW(e);
    frame->result = (void *)interp_string_dup(out); frame->has_result = 1; free(out);
}
/* ProcessHandleImpl on Windows, by process id */
static void proc_win_getCurrentPid(nabu_interp_frame_t *frame, void **args, int nargs) { (void)args; (void)nargs; frame->result = (void *)(intptr_t)GetCurrentProcessId(); frame->has_result = 1; }
static void proc_win_waitPid(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; HANDLE p = OpenProcess(SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, (DWORD)(intptr_t)args[0]);
    DWORD c = 0; int code = -1;
    if (p != NULL) { int released = proc_block_begin(); WaitForSingleObject(p, INFINITE); proc_block_end(released); if (GetExitCodeProcess(p, &c)) code = (int)c; CloseHandle(p); }
    frame->result = (void *)(intptr_t)code; frame->has_result = 1;
}
static void proc_win_isAlivePid(nabu_interp_frame_t *frame, void **args, int nargs) {   /* the start time (0: not known), -1 when there is no such process */
    (void)nargs; HANDLE p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, (DWORD)(intptr_t)args[0]); DWORD c = 0; int64_t r = -1;
    if (p != NULL) { if (GetExitCodeProcess(p, &c) && c == STILL_ACTIVE) r = 0; CloseHandle(p); }
    frame->result = (void *)(intptr_t)r; frame->has_result = 1;
}
static void proc_win_destroyPid(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; HANDLE p = OpenProcess(PROCESS_TERMINATE, FALSE, (DWORD)(intptr_t)args[0]); int ok = 0;
    if (p != NULL) { ok = TerminateProcess(p, 1) != 0; CloseHandle(p); }
    frame->result = (void *)(intptr_t)ok; frame->has_result = 1;
}
/* the processes of the system with their parents (a snapshot); start times are not looked at (0 is "not known" for the JDK) */
#include <tlhelp32.h>
static int64_t proc_win_start_ms(DWORD pid) {   /* the start of the process in ms since 1970, 0 when it cannot be read */
    HANDLE p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid); FILETIME c, e, k, u; int64_t r = 0;
    if (p != NULL) { if (GetProcessTimes(p, &c, &e, &k, &u)) r = (int64_t)((((uint64_t)c.dwHighDateTime << 32) | c.dwLowDateTime) / 10000ull) - 11644473600000ll; CloseHandle(p); }
    return r;
}
static void proc_win_parent0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (pid, startTime): the parent, -1 when there is none (or it started later) */
    (void)nargs; DWORD pid = (DWORD)(intptr_t)args[0]; int64_t parent = -1;
    HANDLE s = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0); PROCESSENTRY32W e; e.dwSize = sizeof e;
    if (s != INVALID_HANDLE_VALUE) {
        for (BOOL ok = Process32FirstW(s, &e); ok; ok = Process32NextW(s, &e)) if (e.th32ProcessID == pid) { parent = (int64_t)e.th32ParentProcessID; break; }
        CloseHandle(s);
    }
    if (parent > 0) { int64_t ps = proc_win_start_ms((DWORD)parent), cs = proc_win_start_ms(pid); if (ps == 0 || (cs != 0 && ps > cs)) parent = -1; }   /* the id of a parent that has ended may be used again */
    frame->result = (void *)(intptr_t)parent; frame->has_result = 1;
}
static void proc_win_pids0(nabu_interp_frame_t *frame, void **args, int nargs) {   /* (pid, long[] pids, long[] ppids, long[] startTimes): the children of pid (all processes for 0); the count, the arrays filled as far as they go */
    (void)nargs; DWORD pid = (DWORD)(intptr_t)args[0]; int64_t *pa = args[1] != NULL ? (int64_t *)((char *)args[1] + 8) : NULL, *qa = args[2] != NULL ? (int64_t *)((char *)args[2] + 8) : NULL, *ta = args[3] != NULL ? (int64_t *)((char *)args[3] + 8) : NULL;
    int cap = args[1] != NULL ? *(int *)args[1] : 0, n = 0;
    HANDLE s = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0); PROCESSENTRY32W e; e.dwSize = sizeof e;
    if (s != INVALID_HANDLE_VALUE) {
        for (BOOL ok = Process32FirstW(s, &e); ok; ok = Process32NextW(s, &e)) {
            if (pid != 0 && e.th32ParentProcessID != pid) continue;
            if (n < cap) { pa[n] = e.th32ProcessID; if (qa != NULL) qa[n] = e.th32ParentProcessID; if (ta != NULL) ta[n] = 0; }
            n++;
        }
        CloseHandle(s);
    }
    frame->result = (void *)(intptr_t)n; frame->has_result = 1;
}
/* openForAtomicAppend(path): the handle of the file for Redirect.appendTo (every write goes to the end) */
static void proc_win_openAppend(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)nargs; frame->result = (void *)(intptr_t)-1; frame->has_result = 1;
    if (args[0] == NULL) return;
    wchar_t *w = proc_wide((const char *)args[0], NULL);
    HANDLE h = CreateFileW(w, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    free(w);
    if (h == INVALID_HANDLE_VALUE) { proc_win_throw("CreateFile", GetLastError()); return; }
    frame->result = (void *)(intptr_t)h;
}
static void register_process_natives(void) {
    const char *P = "java/lang/ProcessImpl", *H = "java/lang/ProcessHandleImpl";
    register_native(P, "create", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[JZ)J", proc_win_create);
    register_native(P, "getStillActive", "()I", proc_win_stillActive);
    register_native(P, "getExitCodeProcess", "(J)I", proc_win_exitCode);
    register_native(P, "waitForInterruptibly", "(J)V", proc_win_wait);
    register_native(P, "waitForTimeoutInterruptibly", "(JJ)V", proc_win_wait);
    register_native(P, "terminateProcess", "(J)V", proc_win_terminate);
    register_native(P, "getProcessId0", "(J)I", proc_win_pid0);
    register_native(P, "isProcessAlive", "(J)Z", proc_win_alive);
    register_native(P, "closeHandle", "(J)Z", proc_win_closeHandle);
    register_native(P, "openForAtomicAppend", "(Ljava/lang/String;)J", proc_win_openAppend);
    register_native("java/lang/ProcessEnvironment", "environmentBlock", "()Ljava/lang/String;", proc_win_environmentBlock);
    register_native(H, "initNative", "()V", native_noop);
    register_native(H, "getCurrentPid0", "()J", proc_win_getCurrentPid);
    register_native(H, "waitForProcessExit0", "(JZ)I", proc_win_waitPid);
    register_native(H, "isAlive0", "(J)J", proc_win_isAlivePid);
    register_native(H, "destroy0", "(JJZ)Z", proc_win_destroyPid);
    register_native(H, "parent0", "(JJ)J", proc_win_parent0);
    register_native(H, "getProcessPids0", "(J[J[J[J)I", proc_win_pids0);
}
#else
#include <signal.h>
#include <sys/wait.h>
#include <unistd.h>

static void proc_close(int *fd) { if (*fd >= 0) { close(*fd); *fd = -1; } }

/* The NUL separated strings of a byte[] as a vector with `first` empty places. */
static char **proc_vector(void *block, int count, int first) {
    char **v = (char **)calloc((size_t)(first + count + 1), sizeof(char *));
    char *p = block != NULL ? (char *)block + 8 : NULL;
    for (int i = 0; p != NULL && i < count; i++) { v[first + i] = p; p += strlen(p) + 1; }
    return v;
}

/* forkAndExec(mode, helper, prog, argBlock, argc, envBlock, envc, dir, fds, redirectErrorStream): fds[i] is -1 for a pipe (the
 * parent's end is put there), else the descriptor the child gets. */
static void proc_forkAndExec(nabu_interp_frame_t *frame, void **args, int nargs) {
    frame->result = (void *)(intptr_t)-1; frame->has_result = 1;
    if (nargs < 11 || args[3] == NULL || args[9] == NULL) return;
    char *prog = (char *)args[3] + 8;
    char **argv = proc_vector(args[4], (int)(intptr_t)args[5], 1);
    argv[0] = prog;
    char **envp = args[6] != NULL ? proc_vector(args[6], (int)(intptr_t)args[7], 0) : NULL;
    const char *dir = args[8] != NULL ? (const char *)args[8] + 8 : NULL;
    int *fds = (int *)((char *)args[9] + 8);
    int merge = (int)(intptr_t)args[10] & 1;
    int pipes[3][2] = {{-1, -1}, {-1, -1}, {-1, -1}}, report[2] = {-1, -1}, child[3], err = 0;
    for (int i = 0; i < 3; i++) {
        if (i == 2 && merge) { child[i] = -1; continue; }
        if (fds[i] != -1) { child[i] = fds[i]; continue; }
        if (pipe(pipes[i]) != 0) { err = errno; goto done; }
        fcntl(pipes[i][0], F_SETFD, FD_CLOEXEC); fcntl(pipes[i][1], F_SETFD, FD_CLOEXEC);
        child[i] = pipes[i][i == 0 ? 0 : 1];
    }
    if (pipe(report) != 0) { err = errno; goto done; }   /* the errno of a failed exec */
    fcntl(report[1], F_SETFD, FD_CLOEXEC);
    signal(SIGPIPE, SIG_IGN);
    fflush(NULL);
    pid_t pid = fork();
    if (pid == 0) {
        signal(SIGPIPE, SIG_DFL);
        for (int i = 0; i < 3; i++) if (child[i] >= 0) { if (child[i] == i) fcntl(i, F_SETFD, 0); else dup2(child[i], i); }
        if (merge) dup2(1, 2);
        if (dir == NULL || chdir(dir) == 0) {
            if (envp != NULL) environ = envp;
            execvp(prog, argv);
        }
        int e = errno;
        if (write(report[1], &e, sizeof e) < 0) _exit(126);
        _exit(127);
    }
    if (pid < 0) { err = errno; goto done; }
    proc_close(&report[1]);
    { int e = 0; if (read(report[0], &e, sizeof e) == (ssize_t)sizeof e) { err = e; waitpid(pid, NULL, 0); } }
    if (err == 0) {
        frame->result = (void *)(intptr_t)pid;
        for (int i = 0; i < 3; i++) {
            fds[i] = pipes[i][i == 0 ? 1 : 0];
            if (i == 0) pipes[i][1] = -1; else pipes[i][0] = -1;   /* the parent keeps it */
        }
    }
done:
    for (int i = 0; i < 3; i++) { proc_close(&pipes[i][0]); proc_close(&pipes[i][1]); }
    proc_close(&report[0]); proc_close(&report[1]);
    free(argv); free(envp);
    if (err != 0) {
        char msg[256]; snprintf(msg, sizeof msg, "error=%d, %s", err, strerror(err));
        nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", msg);
    }
}

/* waitForProcessExit0(pid, reap): the exit code, 128 + the signal for a killed process. Other threads run meanwhile. */
static void proc_waitForExit(nabu_interp_frame_t *frame, void **args, int nargs) {
    pid_t pid = nargs > 0 ? (pid_t)(intptr_t)args[0] : 0;
    int status = 0, code = -2, released = net_block_begin();
    pid_t r;
    do { r = waitpid(pid, &status, 0); } while (r < 0 && errno == EINTR);
    net_block_end(released);
    if (r == pid) code = WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : status;
    frame->result = (void *)(intptr_t)code; frame->has_result = 1;
}
/* isAlive0(pid): the start time of the process (0: not known), -1 when there is none */
static void proc_isAlive(nabu_interp_frame_t *frame, void **args, int nargs) {
    pid_t pid = nargs > 0 ? (pid_t)(intptr_t)args[0] : 0;
    frame->result = (void *)(intptr_t)(pid > 0 && kill(pid, 0) == 0 ? 0 : -1); frame->has_result = 1;
}
static void proc_destroy(nabu_interp_frame_t *frame, void **args, int nargs) {
    pid_t pid = nargs > 0 ? (pid_t)(intptr_t)args[0] : 0;
    int force = nargs > 2 ? (int)(intptr_t)args[2] & 1 : 0;
    frame->result = (void *)(intptr_t)(pid > 0 && kill(pid, force ? SIGKILL : SIGTERM) == 0); frame->has_result = 1;
}
static void register_process_natives(void) {
    register_native("java/lang/ProcessImpl", "init", "()V", native_noop);
    register_native("java/lang/ProcessImpl", "forkAndExec", "(I[B[B[BI[BI[B[IZ)I", proc_forkAndExec);
    register_native("java/lang/ProcessHandleImpl", "waitForProcessExit0", "(JZ)I", proc_waitForExit);
    register_native("java/lang/ProcessHandleImpl", "isAlive0", "(J)J", proc_isAlive);
    register_native("java/lang/ProcessHandleImpl", "destroy0", "(JJZ)Z", proc_destroy);
}
#endif
