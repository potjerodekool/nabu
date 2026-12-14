/* Generic driver: test_run <file.class> <ClassName> — loads the class file and runs ClassName.main(String[]). */
#include <stdio.h>
#include <stdlib.h>
#include "nabu_interpreter.h"
#include "nabu_runtime.h"

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: %s <file.class> <ClassName>\n", argv[0]); return 2; }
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
    const char *ex = nabu_interp_uncaught_exception();
    if (ex != NULL) { const char *msg = nabu_interp_uncaught_message(); fprintf(stderr, "Exception in thread \"main\" %s%s%s\n", ex, msg != NULL ? ": " : "", msg != NULL ? msg : ""); return 1; }
    return 0;
}
