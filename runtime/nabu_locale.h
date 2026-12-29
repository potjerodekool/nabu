/*
 * The language of the system, found as the JDK finds it (java_props_md.c): the one a person reads (user.language) and the
 * one numbers and dates are written in (user.language.format). Used by the native runtime (jcl_lite.c) and the interpreter.
 */
#ifndef NABU_LOCALE_H
#define NABU_LOCALE_H

#include <ctype.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef _WIN32
#include <windows.h>
#elif defined(__APPLE__)
#include <dlfcn.h>
#endif

typedef struct {
    char language[9];
    char script[5];
    char country[4];
} nabu_locale_t;

/* "nl_NL.UTF-8@euro", "zh-Hans-CN": 0 when the text names no language (empty, "C", "POSIX", "UTF-8"). */
static int nabu_locale_parse(const char *text, nabu_locale_t *out) {
    memset(out, 0, sizeof *out);
    if (text == NULL) return 0;
    size_t n = 0;
    while (isalpha((unsigned char)text[n])) n++;
    if (n < 2 || n > 3 || (text[n] != '\0' && strchr("_-.@", text[n]) == NULL)) return 0;
    if (strncmp(text, "UTF", 3) == 0) return 0;
    for (size_t i = 0; i < n; i++) out->language[i] = (char)tolower((unsigned char)text[i]);
    const char *p = text + n;
    while (*p == '_' || *p == '-') {
        p++;
        size_t part = 0;
        while (isalnum((unsigned char)p[part])) part++;
        if (part == 4 && out->script[0] == '\0') memcpy(out->script, p, 4);
        else if ((part == 2 || part == 3) && out->country[0] == '\0') memcpy(out->country, p, part);
        p += part;
    }
    return 1;
}

#ifdef _WIN32
static void nabu_locale_of_lcid(LCID lcid, nabu_locale_t *out) {
    memset(out, 0, sizeof *out);
    if (GetLocaleInfoA(lcid, LOCALE_SISO639LANGNAME, out->language, (int)sizeof out->language) == 0) {
        strcpy(out->language, "en");
    }
    if (GetLocaleInfoA(lcid, LOCALE_SISO3166CTRYNAME, out->country, (int)sizeof out->country) == 0) out->country[0] = '\0';
}

static void nabu_system_locale(nabu_locale_t *display, nabu_locale_t *format) {
    nabu_locale_of_lcid(MAKELCID(GetUserDefaultUILanguage(), SORT_DEFAULT), display);
    nabu_locale_of_lcid(GetUserDefaultLCID(), format);
}
#else
#ifdef __APPLE__
/* Without a locale in the environment macOS keeps it in the preferences of the user. Loaded when needed, so that a program
 * does not have to be linked with the framework. */
static void nabu_locale_from_preferences(int messages, nabu_locale_t *out) {
    void *cf = dlopen("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", RTLD_LAZY);
    if (cf == NULL) return;
    const void *(*copy_current)(void) = (const void *(*)(void))dlsym(cf, "CFLocaleCopyCurrent");
    const void *(*identifier)(const void *) = (const void *(*)(const void *))dlsym(cf, "CFLocaleGetIdentifier");
    const void *(*copy_languages)(void) = (const void *(*)(void))dlsym(cf, "CFLocaleCopyPreferredLanguages");
    long (*count)(const void *) = (long (*)(const void *))dlsym(cf, "CFArrayGetCount");
    const void *(*at)(const void *, long) = (const void *(*)(const void *, long))dlsym(cf, "CFArrayGetValueAtIndex");
    unsigned char (*to_c)(const void *, char *, long, unsigned int) =
            (unsigned char (*)(const void *, char *, long, unsigned int))dlsym(cf, "CFStringGetCString");
    void (*release)(const void *) = (void (*)(const void *))dlsym(cf, "CFRelease");
    if (copy_current == NULL || identifier == NULL || copy_languages == NULL || count == NULL || at == NULL || to_c == NULL
            || release == NULL) {
        return;
    }
    const void *owner = messages ? copy_languages() : copy_current();
    if (owner == NULL) return;
    const void *name = messages ? (count(owner) > 0 ? at(owner, 0) : NULL) : identifier(owner);
    char text[64];
    nabu_locale_t found;
    /* 0x08000100: kCFStringEncodingUTF8 */
    if (name != NULL && to_c(name, text, (long)sizeof text, 0x08000100u) && nabu_locale_parse(text, &found)) *out = found;
    release(owner);
}
#endif

static void nabu_locale_of_category(const char *category, int messages, nabu_locale_t *out) {
    const char *value = getenv("LC_ALL");
    if (value == NULL || value[0] == '\0') value = getenv(category);
    if (value == NULL || value[0] == '\0') value = getenv("LANG");
    if (nabu_locale_parse(value, out)) return;
    strcpy(out->language, "en");
#ifdef __APPLE__
    nabu_locale_from_preferences(messages, out);
#else
    (void)messages;
#endif
}

static void nabu_system_locale(nabu_locale_t *display, nabu_locale_t *format) {
    nabu_locale_of_category("LC_MESSAGES", 1, display);
    nabu_locale_of_category("LC_CTYPE", 0, format);
}
#endif

#endif
