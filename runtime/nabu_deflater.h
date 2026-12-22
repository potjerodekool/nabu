/* java.util.zip.Deflater on the zlib of the system, loaded when the first Deflater is made: the output is that of the JDK, byte for byte,
 * and nothing needs zlib to build. Without one the constructor throws. On Windows that is zlib1.dll (or libz.dll), found as any dll is:
 * next to the program or on the PATH (MinGW and Git for Windows have one). Header-only: every function is static. */
#ifndef NABU_DEFLATER_H
#define NABU_DEFLATER_H
#include <stdint.h>
#include <stdlib.h>
#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif

typedef struct {   /* z_stream of zlib.h */
    const unsigned char *next_in; unsigned avail_in; unsigned long total_in;
    unsigned char *next_out; unsigned avail_out; unsigned long total_out;
    const char *msg; void *state; void *zalloc, *zfree, *opaque;
    int data_type; unsigned long adler, reserved;
} nabu_zstream;

static struct {
    int tried, ok;
    const char *(*version)(void);
    int (*init)(nabu_zstream *, int, int, int, int, int, const char *, int);
    int (*deflate)(nabu_zstream *, int);
    int (*params)(nabu_zstream *, int, int);
    int (*set_dictionary)(nabu_zstream *, const unsigned char *, unsigned);
    int (*reset)(nabu_zstream *);
    int (*end)(nabu_zstream *);
} nabu_z;

#ifdef _WIN32
#define NABU_Z_SYM(h, n) ((void *)GetProcAddress((HMODULE)(h), (n)))
#else
#define NABU_Z_SYM(h, n) dlsym((h), (n))
#endif
static int nabu_zlib_load(void) {
    if (nabu_z.tried) return nabu_z.ok;
    nabu_z.tried = 1;
#if defined(_WIN32)
    void *h = (void *)LoadLibraryA("zlib1.dll");
    if (h == NULL) h = (void *)LoadLibraryA("libz.dll");
#elif defined(__APPLE__)
    void *h = dlopen("libz.dylib", RTLD_NOW | RTLD_LOCAL);
#else
    void *h = dlopen("libz.so.1", RTLD_NOW | RTLD_LOCAL);
#endif
    if (h == NULL) return 0;
    *(void **)&nabu_z.version = NABU_Z_SYM(h, "zlibVersion");
    *(void **)&nabu_z.init = NABU_Z_SYM(h, "deflateInit2_");
    *(void **)&nabu_z.deflate = NABU_Z_SYM(h, "deflate");
    *(void **)&nabu_z.params = NABU_Z_SYM(h, "deflateParams");
    *(void **)&nabu_z.set_dictionary = NABU_Z_SYM(h, "deflateSetDictionary");
    *(void **)&nabu_z.reset = NABU_Z_SYM(h, "deflateReset");
    *(void **)&nabu_z.end = NABU_Z_SYM(h, "deflateEnd");
    nabu_z.ok = nabu_z.version != NULL && nabu_z.init != NULL && nabu_z.deflate != NULL && nabu_z.params != NULL
        && nabu_z.set_dictionary != NULL && nabu_z.reset != NULL && nabu_z.end != NULL;
    return nabu_z.ok;
}

/* 0 when there is no zlib or it refuses the arguments */
static nabu_zstream *nabu_deflate_init(int level, int strategy, int nowrap) {
    if (!nabu_zlib_load()) return NULL;
    nabu_zstream *s = (nabu_zstream *)calloc(1, sizeof *s);
    if (s != NULL && nabu_z.init(s, level, 8 /* Z_DEFLATED */, nowrap ? -15 : 15, 8, strategy, nabu_z.version(), (int)sizeof *s) != 0) { free(s); s = NULL; }
    return s;
}

/* The result of the deflate natives of the JDK: input used, output used << 31, finished << 62, new parameters still to be set << 63.
 * -1 for an error of zlib. */
static int64_t nabu_deflate_call(nabu_zstream *s, const unsigned char *in, int in_len, unsigned char *out, int out_len, int flush, int params) {
    s->next_in = in; s->avail_in = (unsigned)in_len; s->next_out = out; s->avail_out = (unsigned)out_len;
    int finished = 0, pending = 0;
    int r = (params & 1) ? nabu_z.params(s, params >> 3, (params >> 1) & 3) : nabu_z.deflate(s, flush);
    if (r == 1 /* Z_STREAM_END */) finished = 1;
    else if (r == -5 /* Z_BUF_ERROR */) pending = params & 1;
    else if (r != 0) return -1;
    return (int64_t)(((uint64_t)(uint32_t)(in_len - (int)s->avail_in)) | ((uint64_t)(uint32_t)(out_len - (int)s->avail_out) << 31)
                     | ((uint64_t)finished << 62) | ((uint64_t)pending << 63));
}
#endif
