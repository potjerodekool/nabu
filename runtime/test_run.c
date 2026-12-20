/* Generic driver: test_run <file.class> <ClassName> — loads the class file and runs ClassName.main(String[]). */
#include <stdio.h>
#include <stdlib.h>
#include "nabu_interpreter.h"
#include "nabu_runtime.h"
#ifndef _WIN32
#include <execinfo.h>
#include <signal.h>
#include <unistd.h>
/* NABU_CRASH_BT=1: a crash prints the call stack (symbols of the executable) */
static void crash_handler(int sig) {
    void *fr[64]; int n = backtrace(fr, 64);
    dprintf(2, "CRASH signal %d\n", sig);
    backtrace_symbols_fd(fr, n, 2);
    _exit(139);
}
#endif

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: %s <file.class> <ClassName>\n", argv[0]); return 2; }
#ifndef _WIN32
    if (getenv("NABU_CRASH_BT") != NULL) { signal(SIGSEGV, crash_handler); signal(SIGBUS, crash_handler); }
#endif
    nabu_interp_init();
    if (nabu_classfile_load(argv[1]) != 0) { fprintf(stderr, "load fail\n"); return 1; }
    /* main(String[] args): the arguments after the class name (an empty array when there are none: Spring rejects null) */
    int nargs = argc - 3;
    void *arr = calloc(1, 8 + (size_t)(nargs > 0 ? nargs : 1) * sizeof(void *));
    *(int *)arr = nargs > 0 ? nargs : 0;
    ((int *)arr)[1] = 8;
    for (int i = 0; i < nargs; i++) ((void **)((char *)arr + 8))[i] = argv[3 + i];
    void *margs[1] = { arr };
    nabu_interp_invoke_by_name(argv[2], "main", "([Ljava/lang/String;)V", margs, 1);
    int handled = nabu_interp_handle_uncaught();
    const char *ex = nabu_interp_uncaught_exception();
    if (ex != NULL) { const char *msg = nabu_interp_uncaught_message(); fprintf(stderr, "Exception in thread \"main\" %s%s%s\n", ex, msg != NULL ? ": " : "", msg != NULL ? msg : ""); }
    nabu_interp_await_threads();   /* the non-daemon threads, while main's thread locals still exist */
    nabu_interp_run_shutdown_hooks();
    return ex != NULL || handled ? 1 : 0;
}
