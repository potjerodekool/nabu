/* Processes in the interpreter: the natives of java.lang.ProcessImpl and ProcessHandleImpl, so that the JDK's own ProcessBuilder,
 * Runtime.exec and Process run as bytecode. POSIX (Linux, macOS): fork and execvp with pipes. On Windows starting a process is an
 * IOException. Included by nabu_classfile.c, after nabu_net.h. */
#ifdef _WIN32
static void proc_create_unsupported(nabu_interp_frame_t *frame, void **args, int nargs) {
    (void)args; (void)nargs;
    nabu_interp_throw_msg("java/io/IOException", "java/lang/Exception", "the interpreter cannot start processes on Windows");
    frame->result = NULL; frame->has_result = 1;
}
static void register_process_natives(void) {
    register_native("java/lang/ProcessImpl", "create", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[JZ)J", proc_create_unsupported);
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
