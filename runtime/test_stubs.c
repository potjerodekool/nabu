/* Stubs for symbols normally provided by the compiled module. */
#include "nabu_runtime.h"

const char *const nabu_array_type_names[] = { NULL };
const struct { const char *package; const char *where; } nabu_package_modules[] = { { "", "" } };
const int nabu_package_module_count = 0;
const int32_t nabu_array_type_count = 1;

typedef struct nabu_exception_entry { const char *name; void *type; int64_t size; void (*init)(void *, void *); } nabu_exception_entry;
const nabu_exception_entry nabu_exception_table[] = { { NULL, NULL, 0, NULL } };
const int32_t nabu_exception_count = 0;

nabu_string_meta_t nabu_string_meta = { NULL, NULL, NULL };

/* weak so they don't conflict if defined elsewhere */
__attribute__((weak)) int nabu_class_is_annotation(const char *internal) { (void)internal; return 0; }
/* the hooks that jcl_lite.c defines in a real program */
int (*nabu_interp_load_hook)(const char *) = 0;
int (*nabu_interp_call_int_hook)(const char *, const char *, int32_t, int32_t, int32_t *) = 0;
int (*nabu_interp_call_hook)(int, const char *, const char *, const char *, void *, const nabu_bridge_val *, int, nabu_bridge_val *, char *, int) = 0;
