/**
 * Nabu Runtime Helpers â€” implementatie.
 *
 * Biedt de basisruntime-functionaliteit voor door de Nabu compiler
 * gegenereerde LLVM IR.
 *
 * Compilatie:
 *   gcc -shared -fPIC -o libnabu_runtime.so nabu_runtime.c -lpthread   (Linux)
 *   gcc -shared -o nabu_runtime.dll nabu_runtime.c -lpthread            (Windows/MinGW)
 *   clang -shared -fPIC -o libnabu_runtime.dylib nabu_runtime.c         (macOS)
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#ifdef __APPLE__
/* Before any include, as in jcl_lite.c (the two must agree): the ucontext routines of macOS need _XOPEN_SOURCE, and
 * without it ucontext_t has no room for the machine context that getcontext/makecontext/swapcontext write.
 * _DARWIN_C_SOURCE keeps the rest of the system interface visible. */
#define _XOPEN_SOURCE 600
#define _DARWIN_C_SOURCE
#endif
#include "nabu_runtime.h"
#include "nabu_gc.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>

#include <pthread.h>
#include <sched.h>
#include <time.h>
#ifndef _WIN32
#include <dlfcn.h>
#endif
#ifdef _WIN32
#include <windows.h>
#else
#include <stdatomic.h>
#include <signal.h>
#include <unistd.h>
#include <ucontext.h>
#include <execinfo.h>
#endif

/* -------------------------------------------------------
 * MSVC-CRT wordt niet ondersteund
 * -------------------------------------------------------
 *
 * De exception-ondersteuning hieronder is Itanium-ABI-gebaseerd:
 * nabu_seh_personality leest de LSDA (.gcc_except_table) die LLVM in
 * .xdata zet en installeert het landingpad met RAX/RDX. Een MSVC-CRT heeft
 * daarvoor een ander mechanisme: x64 *scope tables* met
 * __C_specific_handler, en __gcc_personality_v0 bestaat daar niet eens.
 *
 * We controleren dit op _MSC_VER en niet op het ontbreken van __GNUC__/
 * __clang__: clang definieert __clang__ Ã³Ã³k bij -target *-msvc, waardoor de
 * MSVC-target stilletjes de GCC-tak binnen zou lopen en pas veel later op
 * _GCC_specific_handler stuklopen. _MSC_VER wordt zowel door cl.exe als door
 * clang op een MSVC-target gezet, en dekt dus beide.
 *
 * Ondersteund voor Windows is het MinGW/SEH-pad (gcc/clang met de
 * Itanium-ABI), bijvoorbeeld target x86_64-w64-windows-gnu. Zie ook
 * Linker.msvcUnsupported() in de native-backend.
 */

#ifdef _MSC_VER
#error "nabu_runtime.c ondersteunt geen MSVC-CRT: de exception-personality is \
Itanium-ABI-gebaseerd (__gcc_personality_v0 + LSDA in .xdata) en bestaat niet \
in MSVC, dat x64 scope tables met __C_specific_handler gebruikt. Bouw voor \
Windows met een GCC/Clang-toolchain en het MinGW/SEH-target \
(x86_64-w64-windows-gnu)."
#endif

/* -------------------------------------------------------
 * Reflectie-metadata registry (fase 2): velden + annotaties
 * ------------------------------------------------------- */

/* Grows on demand: a large application (Spring, Hibernate) registers thousands of types. */
static const nabu_reflection_info **nabu_reflection_table = NULL;
static int nabu_reflection_count = 0;
static int nabu_reflection_capacity = 0;

/* Hash index (open addressing, slot = table index + 1) over the type names: with many registered classes a
 * linear scan per lookup is too slow. The first registration of a name wins, as before. */
static int *nabu_reflection_slots;
static unsigned nabu_reflection_slot_count;

static unsigned nabu_reflection_hash(const char *name) {
    unsigned h = 2166136261u;
    for (; *name; name++) h = (h ^ (unsigned char)*name) * 16777619u;
    return h;
}

static void nabu_reflection_index_add(int at) {
    if (nabu_reflection_slot_count < (unsigned)nabu_reflection_count * 2 + 16) {
        unsigned size = nabu_reflection_slot_count == 0 ? 1024 : nabu_reflection_slot_count;
        while (size < (unsigned)nabu_reflection_capacity * 2) size *= 2;
        int *slots = (int *) calloc(size, sizeof(int));
        if (slots == NULL) { fputs("nabu: out of memory for the reflection index", stderr); abort(); }
        free(nabu_reflection_slots);
        nabu_reflection_slots = slots;
        nabu_reflection_slot_count = size;
        for (int i = 0; i < at; i++) {
            unsigned h = nabu_reflection_hash(nabu_reflection_table[i]->type_name) & (size - 1);
            while (slots[h] != 0 && strcmp(nabu_reflection_table[slots[h] - 1]->type_name, nabu_reflection_table[i]->type_name) != 0) h = (h + 1) & (size - 1);
            if (slots[h] == 0) slots[h] = i + 1;
        }
    }
    unsigned mask = nabu_reflection_slot_count - 1;
    unsigned h = nabu_reflection_hash(nabu_reflection_table[at]->type_name) & mask;
    while (nabu_reflection_slots[h] != 0
            && strcmp(nabu_reflection_table[nabu_reflection_slots[h] - 1]->type_name, nabu_reflection_table[at]->type_name) != 0) {
        h = (h + 1) & mask;
    }
    if (nabu_reflection_slots[h] == 0) nabu_reflection_slots[h] = at + 1;
}

int nabu_register_reflection(const nabu_reflection_info *info) {
    if (info == NULL || info->type_name == NULL) {
        return 0;
    }
    if (nabu_reflection_count >= nabu_reflection_capacity) {
        int capacity = nabu_reflection_capacity == 0 ? 256 : nabu_reflection_capacity * 2;
        const nabu_reflection_info **grown =
            (const nabu_reflection_info **) realloc((void *) nabu_reflection_table,
                                                    sizeof(*grown) * (size_t) capacity);
        if (grown == NULL) {
            fprintf(stderr, "nabu: out of memory for the reflection metadata\n");
            abort();
        }
        nabu_reflection_table = grown;
        nabu_reflection_capacity = capacity;
    }
    nabu_reflection_table[nabu_reflection_count++] = info;
    nabu_reflection_index_add(nabu_reflection_count - 1);
    return 1;
}

/* The class table that holds an annotation entry, and the entry's index in
 * it: annotations nested in it are owned by "^index.element". */
const nabu_reflection_info *nabu_annotation_owner(const nabu_annotation_entry *entry, int *index) {
    for (int i = 0; i < nabu_reflection_count; i++) {
        const nabu_reflection_info *info = nabu_reflection_table[i];
        if (info->annotations != NULL && entry >= info->annotations
                && entry < info->annotations + info->annotation_count) {
            if (index != NULL) *index = (int)(entry - info->annotations);
            return info;
        }
    }
    return NULL;
}

const nabu_reflection_info *nabu_lookup_reflection(const char *internal_name) {
    if (internal_name == NULL) {
        return NULL;
    }
    if (nabu_reflection_slot_count == 0) {
        return NULL;
    }
    unsigned mask = nabu_reflection_slot_count - 1;
    for (unsigned h = nabu_reflection_hash(internal_name) & mask; nabu_reflection_slots[h] != 0; h = (h + 1) & mask) {
        const nabu_reflection_info *info = nabu_reflection_table[nabu_reflection_slots[h] - 1];
        if (strcmp(info->type_name, internal_name) == 0) {
            return info;
        }
    }
    return NULL;
}

intptr_t nabu_reflect_field_offset(const char *type_name, const char *field_name) {
    const nabu_reflection_info *info = nabu_lookup_reflection(type_name);
    if (info == NULL || field_name == NULL) {
        return -1;
    }
    for (int i = 0; i < info->field_count; i++) {
        /* A static field has no offset in an object: it lives in a global. */
        if (info->fields[i].static_address == NULL && strcmp(info->fields[i].name, field_name) == 0) {
            return (intptr_t)info->fields[i].offset;
        }
    }
    return -1;
}

const nabu_annotation_entry *nabu_get_annotation(const char *type_name,
                                                 const char *annotation_type_name) {
    const nabu_reflection_info *info = nabu_lookup_reflection(type_name);
    if (info == NULL || annotation_type_name == NULL) {
        return NULL;
    }
    for (int i = 0; i < info->annotation_count; i++) {
        const nabu_annotation_entry *entry = &info->annotations[i];
        if (entry->owner == NULL
                && strcmp(entry->type_name, annotation_type_name) == 0) {
            return entry;
        }
    }
    return NULL;
}

const nabu_annotation_entry *nabu_get_field_annotation(const char *type_name,
                                                       const char *field_name,
                                                       const char *annotation_type_name) {
    const nabu_reflection_info *info = nabu_lookup_reflection(type_name);
    if (info == NULL || field_name == NULL || annotation_type_name == NULL) {
        return NULL;
    }
    for (int i = 0; i < info->annotation_count; i++) {
        const nabu_annotation_entry *entry = &info->annotations[i];
        if (entry->owner != NULL
                && strcmp(entry->owner, field_name) == 0
                && strcmp(entry->type_name, annotation_type_name) == 0) {
            return entry;
        }
    }
    return NULL;
}

/* -------------------------------------------------------
 * Reflectie: getypte veldtoegang (onderlegger voor een lite
 * java.lang.reflect.Field). De offset komt uit de geregistreerde
 * reflectie-metadata.
 * ------------------------------------------------------- */

static size_t nabu_field_offset_for(void *obj,
                                    const char *type_name,
                                    const char *field_name) {
    if (obj == NULL || type_name == NULL || field_name == NULL) {
        return (size_t)-1;
    }
    intptr_t offset = nabu_reflect_field_offset(type_name, field_name);
    return offset < 0 ? (size_t)-1 : (size_t)offset;
}

int nabu_reflect_get_i32(void *obj, const char *type_name, const char *field_name) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return 0;
    int value;
    memcpy(&value, (char *)obj + off, sizeof(value));
    return value;
}

void nabu_reflect_set_i32(void *obj, const char *type_name, const char *field_name, int value) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return;
    memcpy((char *)obj + off, &value, sizeof(value));
}

int64_t nabu_reflect_get_i64(void *obj, const char *type_name, const char *field_name) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return 0;
    int64_t value;
    memcpy(&value, (char *)obj + off, sizeof(value));
    return value;
}

void nabu_reflect_set_i64(void *obj, const char *type_name, const char *field_name, int64_t value) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return;
    memcpy((char *)obj + off, &value, sizeof(value));
}

float nabu_reflect_get_f32(void *obj, const char *type_name, const char *field_name) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return 0.0f;
    float value;
    memcpy(&value, (char *)obj + off, sizeof(value));
    return value;
}

void nabu_reflect_set_f32(void *obj, const char *type_name, const char *field_name, float value) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return;
    memcpy((char *)obj + off, &value, sizeof(value));
}

double nabu_reflect_get_f64(void *obj, const char *type_name, const char *field_name) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return 0.0;
    double value;
    memcpy(&value, (char *)obj + off, sizeof(value));
    return value;
}

void nabu_reflect_set_f64(void *obj, const char *type_name, const char *field_name, double value) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return;
    memcpy((char *)obj + off, &value, sizeof(value));
}

void *nabu_reflect_get_ref(void *obj, const char *type_name, const char *field_name) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return NULL;
    void *value;
    memcpy(&value, (char *)obj + off, sizeof(value));
    return value;
}

void nabu_reflect_set_ref(void *obj, const char *type_name, const char *field_name, void *value) {
    size_t off = nabu_field_offset_for(obj, type_name, field_name);
    if (off == (size_t)-1) return;
    memcpy((char *)obj + off, &value, sizeof(value));
    NABU_WRITE_BARRIER(32, (char *)obj + off, value);
}

/* -------------------------------------------------------
 * Itanium ABI exception throwing (Linux / macOS / MinGW)
 * ------------------------------------------------------- */

#if defined(__GNUC__) || defined(__clang__)

#include <unwind.h>
#ifdef __APPLE__
/* libunwind's header of macOS does not have the types of the GCC one that the LSDA parser uses */
typedef uintptr_t _uleb128_t;
typedef intptr_t _sleb128_t;
typedef uintptr_t _Unwind_Ptr;
typedef uintptr_t _Unwind_Word;
#endif

/**
 * Unwind exception wrapper â€” bevat de Itanium ABI _Unwind_Exception
 * als eerste lid (voor pointer-compatibiliteit) plus de Nabu object pointer.
 *
 * Wanneer nabu_throw wordt aangeroepen, wordt een nabu_unwind_exception
 * gealloceerd, de Nabu object pointer erin opgeslagen, en
 * _Unwind_RaiseException aangeroepen. De unwinder zoekt dan het
 * dichtstbijzijnde catch-punt (landing pad) en geeft de pointer naar
 * het nabu_unwind_exception door aan de landing pad.
 *
 * De landing pad kan dan nabu_catch() aanroepen om de Nabu object
 * pointer uit de wrapper te extraheren.
 */
typedef struct nabu_unwind_exception {
    struct _Unwind_Exception unwind_header;
    void *nabu_object;
} nabu_unwind_exception;

/**
 * Unwind exception class identifier (8 bytes).
 * Gebruikt om Nabu exceptions te onderscheiden van C++ exceptions.
 */
static const uint64_t NABU_EXC_CLASS = 0x4e4142554e414255ULL; /* "NABUNABU" */

/* -------------------------------------------------------
 * Library-object allocatie (via type-naam; voor klassen waarvan de
 * backend geen layout kent, bv. java/lang/Exception).
 * ------------------------------------------------------- */

/* Cache voor runtime-gegenereerde type-info; max 64 typer namen per
   proces (voldoende voor dev/demo). Namen verwijzen naar constante
   backend-string-globals, dus de pointers blijven geldig. De array staat op
   file-scope zodat nabu_jcl_is_object de range kan toetsen (jcl-lite wil
   weten of een `void *`-argument een library-object óf een raw char* is:
   library-objects hebben hun type-pointer ín deze cache, string-literals
   staan in .rodata). */
#define NABU_MAX_TYPES 1024

static nabu_type_info nabu_type_cache[NABU_MAX_TYPES];
static int nabu_type_count = 0;

/**
 * Ingebouwde super-keten voor de kern java.lang/java.io exception-klassen
 * die de JCL-lite runtime (runtime/jcl_lite.c) zelf gooit via
 * jcl_throw/jcl_fill_throw met een hardcoded 'super'-naam (bijna altijd
 * "java/lang/RuntimeException", soms een tussenliggende klasse zoals
 * "java/lang/IndexOutOfBoundsException"). Die hardcoded super-naam wees op
 * een VERSE cache-entry die zelf nooit verder werd doorgekoppeld naar
 * Exception/Throwable: de keten stopte dus altijd bij RuntimeException.
 * Elke `catch (Exception e)` of `catch (Throwable t)` op een ingebouwde
 * runtime-exception faalde zo stilzwijgend via nabu_instanceof (geen
 * bezochte naam matchte "java/lang/Exception"/"java/lang/Throwable"),
 * nabu_can_catch gaf 0 terug, de exception werd ge-resumed in plaats van
 * gevangen, en liep — zonder een buitenste catch die wél exact op de
 * concrete klasse matcht — af tot een onbehandelde exception (abort).
 *
 * Deze tabel vult alleen de ONTBREKENDE schakel aan: bij het aanmaken van
 * een VERSE cache-entry voor een van deze basis-namen wordt diens eigen
 * super_type meteen goedgezet (recursief via nabu_type_info_for, dus de
 * keten loopt vanzelf door tot aan Throwable). Een expliciete super die een
 * aanroeper van nabu_init_object_ex zelf meegeeft blijft die ALTIJD winnen
 * (die overschrijft super_type na deze aanmaak gewoon opnieuw) — dit is dus
 * puur een betere default, geen vervanging van de bestaande logica.
 */
static const char *nabu_builtin_super_of(const char *name) {
    if (strcmp(name, "java/lang/RuntimeException") == 0) return "java/lang/Exception";
    if (strcmp(name, "java/lang/Exception") == 0) return "java/lang/Throwable";
    if (strcmp(name, "java/lang/Error") == 0) return "java/lang/Throwable";
    if (strcmp(name, "java/lang/IndexOutOfBoundsException") == 0) return "java/lang/RuntimeException";
    if (strcmp(name, "java/io/IOException") == 0) return "java/lang/Exception";
    if (strcmp(name, "java/lang/ReflectiveOperationException") == 0) return "java/lang/Exception";
    return NULL;
}

static pthread_mutex_t nabu_rt_mutex;
static pthread_once_t nabu_rt_once = PTHREAD_ONCE_INIT;

#ifndef _WIN32
static void nabu_sigsegv_handler(int sig, siginfo_t *si, void *ctx) {
    ucontext_t *uc = (ucontext_t *)ctx;
    void *fault_addr = si->si_addr;
    /* The registers of the fault: where the code is, and the two the compiled code keeps an itable and an object in.
     * The names of the registers are those of the processor and the system; elsewhere they are left out (NULL). */
    void *rip = NULL, *rax = NULL, *r13 = NULL;
#if defined(__linux__) && defined(__x86_64__)
    rip = (void *)uc->uc_mcontext.gregs[REG_RIP];
    rax = (void *)uc->uc_mcontext.gregs[REG_RAX];
    r13 = (void *)uc->uc_mcontext.gregs[REG_R13];
#elif defined(__linux__) && defined(__aarch64__)
    rip = (void *)uc->uc_mcontext.pc;
    rax = (void *)uc->uc_mcontext.regs[0];
    r13 = (void *)uc->uc_mcontext.regs[13];
#else
    (void)uc;
#endif
    dprintf(2, "[nabu crash] sig=%d fault_addr=%p pc=%p r0/rax(itable?)=%p r13(obj?)=%p\n",
            sig, fault_addr, rip, rax, r13);
    void *bt[32];
    int n = backtrace(bt, 32);
    backtrace_symbols_fd(bt, n, 2);
    struct sigaction sa;
    sa.sa_handler = SIG_DFL;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(sig, &sa, NULL);
    raise(sig);
}
static void nabu_install_crash_handler(void) {
    struct sigaction sa;
    sa.sa_sigaction = nabu_sigsegv_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
}
#endif

static void nabu_rt_init(void) {
    pthread_mutexattr_t attr;
    pthread_mutexattr_init(&attr);
    pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&nabu_rt_mutex, &attr);
}

void nabu_rt_lock(void) {
    pthread_once(&nabu_rt_once, nabu_rt_init);
    pthread_mutex_lock(&nabu_rt_mutex);
}

void nabu_rt_unlock(void) {
    pthread_mutex_unlock(&nabu_rt_mutex);
}

/* De vtable/itable van het gecompileerde java.lang.Object; NULL zolang het
 * programma die niet registreert. Hier gedeclareerd zodat nabu_type_info_for
 * er al naar kan verwijzen. */
static void *nabu_object_vtable = NULL;
static void *nabu_object_itable = NULL;

/* Kopieert vtable/itable van de gecompileerde type_info naar een runtime-cache-entry als
 * de compiled table al geregistreerd is. Lever 1 fase 2: vtable/itable zitten nu in
 * type_info, niet meer in de object-header; runtime-objecten (jcl_lite) krijgen zo
 * de juiste vtable. Veilig onder nabu_rt_mutex. */
/* Jcl_lite-cache-entries gebruiken altijd nabu_object_vtable en
 * nabu_object_itable, nooit de gecompileerde vtable/itable van de klasse:
 * voor interfaces zijn die leeg (nul bytes), wat crasht bij dispatch.
 * De fallbacks in nabu_type_info_for regelen de toewijzing. */
static void nabu_type_info_backfill_vtable(nabu_type_info *ti) {
    (void)ti; /* intentional no-op */
}

/* Index of nabu_type_cache by name (1 + the entry, 0 is free): every object the runtime makes (Class objects,
 * annotations, ...) looks its type info up here, and a scan with strcmp over all entries showed in the profile. */
static uint16_t nabu_type_name_index[2 * NABU_MAX_TYPES];

static uint32_t nabu_type_slot(const char *name) {
    uint32_t h = 2166136261u;
    for (const unsigned char *c = (const unsigned char *) name; *c; c++) h = (h ^ *c) * 16777619u;
    uint32_t i = h & (2 * NABU_MAX_TYPES - 1);
    while (nabu_type_name_index[i] != 0 && strcmp(nabu_type_cache[nabu_type_name_index[i] - 1].name, name) != 0) {
        i = (i + 1) & (2 * NABU_MAX_TYPES - 1);
    }
    return i;
}

static nabu_type_info *nabu_type_info_for(const char *name) {
    nabu_rt_lock();
    const uint32_t slot = nabu_type_slot(name);
    if (nabu_type_name_index[slot] != 0) {
        {
            nabu_type_info *found = &nabu_type_cache[nabu_type_name_index[slot] - 1];
            /* Jcl_lite-objecten gebruiken altijd de library-tabellen.
             * Overschrijf ook wanneer de entry al een waarde heeft: een eerdere
             * aanmaak kan een lege gecompileerde interface-tabel gekopieerd hebben. */
            if (nabu_object_vtable != NULL) found->vtable = nabu_object_vtable;
            if (nabu_object_itable != NULL) found->itable = nabu_object_itable;
            nabu_rt_unlock();
            return found;
        }
    }
    if (nabu_type_count >= NABU_MAX_TYPES) {
        fprintf(stderr, "nabu: too many runtime type info entries\n");
        abort();
    }
    nabu_type_info *ti = &nabu_type_cache[nabu_type_count++];
    ti->name = name;
    nabu_type_name_index[slot] = (uint16_t) nabu_type_count;
    ti->size = sizeof(nabu_object);
    ti->field_count = 0;
    /* Eerst NULL: de recursieve nabu_type_info_for-aanroep hieronder (voor
     * een bekende basisklasse) mag nooit op deze eigen, nog-niet-klare
     * entry stuiten (kan toch niet, de naam verschilt altijd, maar NULL is
     * ook de juiste default als er geen bekende basisklasse-super is). */
    ti->super_type = NULL;
    const char *builtinSuper = nabu_builtin_super_of(name);
    if (builtinSuper != NULL) {
        ti->super_type = nabu_type_info_for(builtinSuper);
    }
    /* Probeer compiled vtable; als die niet beschikbaar is, gebruik Object's vtable
     * als fallback voor jcl_lite-typen (Class, ClassLoader, …). */
    nabu_type_info_backfill_vtable(ti);
    if (ti->vtable  == NULL) ti->vtable  = nabu_object_vtable;
    if (ti->itable  == NULL) ti->itable  = nabu_object_itable;
    nabu_rt_unlock();
    return ti;
}

/**
 * Initialiseert de object-header van een object van een onbekende (library)-
 * klasse met geldige type-info, zodat nabu_instanceof/nabu_can_catch erop
 * werken. De type-info wordt per interne naam gecachet.
 *
 * De allocatie zelf doet de backend: alleen die weet welke GC-strategie geldt
 * (GC_malloc / malloc / stack). Zie de commentaar in nabu_runtime.h.
 */
/**
 * Registreert de vtable van java.lang.Object. De backend roept dit aan vanuit
 * een vroege module-constructor, vóór elke <clinit>.
 *
 * Lever 1 fase 2: de vtable zit nu in type_info, niet meer in de object-header.
 * Voor jcl_lite-beheerde typen (Class, ClassLoader, …) heeft de backend GEEN
 * gecompileerde type_info, dus nabu_register_type_infos kan hun vtable NIET
 * backfillen. Als fallback gebruiken zij Object's vtable: de backend compileert
 * hun vtable-aanroepen op basis van Object's vtable-layout (geen eigen compiled
 * type_info → geen eigen vtable-layout). Object's vtable is correct want Class
 * overschrijft geen van die methoden.
 */
void nabu_set_object_vtable(void *vtable) {
    nabu_object_vtable = vtable;
    /* Backfill runtime-cache-entries zonder vtable: dit zijn jcl_lite-objecten
     * (Class, ClassLoader, …) die de compiled-table niet kent. */
    nabu_rt_lock();
    for (int i = 0; i < nabu_type_count; i++) {
        if (nabu_type_cache[i].vtable == NULL) {
            nabu_type_cache[i].vtable = vtable;
        }
    }
    nabu_rt_unlock();
}

void nabu_set_object_itable(void *itable) {
    nabu_object_itable = itable;
    /* Zelfde backfill-logica als nabu_set_object_vtable: jcl_lite-typen die
     * vóór deze registratie aangemaakt zijn krijgen alsnog de library-itable. */
    nabu_rt_lock();
    for (int i = 0; i < nabu_type_count; i++) {
        if (nabu_type_cache[i].itable == NULL) {
            nabu_type_cache[i].itable = itable;
        }
    }
    nabu_rt_unlock();
}

/* De type-info van elke gecompileerde klasse (geen interfaces), geregistreerd
 * door de backend; voor opzoeken op naam (Class.getSuperclass). */
static const nabu_type_info *const *nabu_compiled_types = NULL;
static int32_t nabu_compiled_type_count = 0;

/* Name index of the table (open addressing, built when the table is registered, before any thread runs):
 * Class.isAssignableFrom and friends look up types by name all the time, and a scan over the tens of thousands
 * of compiled types made the start of a Spring application minutes long. */
static int32_t *nabu_type_index = NULL;
static uint32_t nabu_type_index_size = 0;

static uint32_t nabu_name_hash(const char *s) {
    uint32_t h = 2166136261u;
    for (; *s != 0; s++) h = (h ^ (uint8_t)*s) * 16777619u;
    return h;
}

void nabu_register_type_infos(const void *table, int32_t count) {
    /* A class that the program only extends (never creates itself) has no entry in the table, but its type info exists:
     * it is the super_type of its subclasses. It must be found by name too (Class.getDeclaredField of java.util.Random,
     * which SecureRandom extends), so the superclasses of the table's classes are added behind the table. */
    const nabu_type_info *const *given = (const nabu_type_info *const *)table;
    int32_t capacity = count + count / 2 + 64;
    const nabu_type_info **all = (const nabu_type_info **)malloc(sizeof(void *) * (size_t)capacity);
    if (all == NULL) {
        nabu_compiled_types = given;
        nabu_compiled_type_count = count;
        return;
    }
    memcpy(all, given, sizeof(void *) * (size_t)count);
    uint32_t size = 16;
    while (size < (uint32_t)capacity * 2u) size <<= 1;
    int32_t *index = (int32_t *)malloc(sizeof(int32_t) * size);
    if (index == NULL) {
        free(all);
        nabu_compiled_types = given;
        nabu_compiled_type_count = count;
        return;
    }
    for (uint32_t i = 0; i < size; i++) index[i] = -1;
    int32_t n = count;
    for (int32_t i = 0; i < n; i++) {
        const nabu_type_info *ti = all[i];
        for (int depth = 0; ti != NULL && depth < 64; depth++, ti = ti->super_type) {
            if (ti->name == NULL) break;
            uint32_t h = nabu_name_hash(ti->name) & (size - 1);
            int found = 0;
            while (index[h] >= 0) {
                if (strcmp(all[index[h]]->name, ti->name) == 0) { found = 1; break; } /* the first one wins, as the scan did */
                h = (h + 1) & (size - 1);
            }
            if (found) {
                if (depth > 0) break;   /* a superclass that is known: its own superclasses were handled with it */
                continue;
            }
            if (depth == 0) { index[h] = i; continue; }
            if (n >= capacity) break;
            all[n] = ti;
            index[h] = n;
            n++;
        }
    }
    nabu_compiled_types = (const nabu_type_info *const *)all;
    nabu_compiled_type_count = n;
    nabu_type_index_size = size;
    nabu_type_index = index;
}

int32_t nabu_compiled_type_count_for_trace(void) { return nabu_compiled_type_count; }

const nabu_type_info *nabu_compiled_type_for(const char *internal_name) {
    if (internal_name == NULL) return NULL;
    if (nabu_type_index != NULL) {
        uint32_t h = nabu_name_hash(internal_name) & (nabu_type_index_size - 1);
        while (nabu_type_index[h] >= 0) {
            const nabu_type_info *ti = nabu_compiled_types[nabu_type_index[h]];
            if (strcmp(ti->name, internal_name) == 0) return ti;
            h = (h + 1) & (nabu_type_index_size - 1);
        }
    } else {
        for (int32_t i = 0; i < nabu_compiled_type_count; i++) {
            const nabu_type_info *ti = nabu_compiled_types[i];
            if (ti != NULL && ti->name != NULL && strcmp(ti->name, internal_name) == 0) return ti;
        }
    }
    /* Fallback: interpreted types (runtime-registered, niet in de compiled table). */
    return nabu_interpreted_type_for(internal_name);
}

/* -------------------------------------------------------
 * Interpreted types (runtime-registered, voor de bytecode-interpreter)
 * ------------------------------------------------------- */

#define NABU_MAX_INTERPRETED_TYPES 4096

static nabu_type_info **nabu_interpreted_types = NULL;
static int32_t nabu_interpreted_type_count_val = 0;
static int32_t nabu_interpreted_type_cap = 0;

/* Two indexes over the interpreted types (open addressing, grown by building a new generation; old generations are never freed so
 * that a reader without the lock keeps a valid table): by name, and by address (what is the class of this object). */
typedef struct { size_t cap; nabu_type_info *slot[1]; } itype_idx_t;
static itype_idx_t *itype_by_name = NULL, *itype_by_ptr = NULL;
static size_t itype_name_hash(const char *s) { size_t h = 1469598103934665603ull; for (; *s; s++) h = (h ^ (unsigned char)*s) * 1099511628211ull; return h ^ (h >> 29); }
static size_t itype_ptr_hash(const void *p) { return (((uintptr_t)p >> 4) * 0x9E3779B97F4A7C15ull) >> 20; }
static itype_idx_t *itype_idx_new(size_t cap) { itype_idx_t *x = (itype_idx_t *)calloc(1, sizeof(itype_idx_t) + cap * sizeof(nabu_type_info *)); x->cap = cap; return x; }
static void itype_idx_put(itype_idx_t *x, nabu_type_info *ti, size_t h) { size_t j = h & (x->cap - 1); while (x->slot[j] != NULL) j = (j + 1) & (x->cap - 1); x->slot[j] = ti; }
/* Called with the lock held, after the type is in the array. */
static void itype_index_add(nabu_type_info *ti) {
    size_t n = (size_t)nabu_interpreted_type_count_val + 1;
    if (itype_by_name == NULL || n * 2 > itype_by_name->cap) {
        size_t nc = itype_by_name ? itype_by_name->cap * 2 : 4096;
        itype_idx_t *a = itype_idx_new(nc), *b = itype_idx_new(nc);
        for (int32_t i = 0; i < nabu_interpreted_type_count_val; i++) {
            nabu_type_info *t = nabu_interpreted_types[i];
            if (t == NULL) continue;
            if (t->name != NULL) itype_idx_put(a, t, itype_name_hash(t->name));
            itype_idx_put(b, t, itype_ptr_hash(t));
        }
        itype_idx_put(a, ti, itype_name_hash(ti->name)); itype_idx_put(b, ti, itype_ptr_hash(ti));
        itype_by_ptr = b; itype_by_name = a;
    } else {
        itype_idx_put(itype_by_name, ti, itype_name_hash(ti->name)); itype_idx_put(itype_by_ptr, ti, itype_ptr_hash(ti));
    }
}
static nabu_type_info *itype_find_name(const char *name) {
    itype_idx_t *x = itype_by_name;
    if (x == NULL) return NULL;
    for (size_t j = itype_name_hash(name) & (x->cap - 1);; j = (j + 1) & (x->cap - 1)) {
        if (x->slot[j] == NULL) return NULL;
        if (strcmp(x->slot[j]->name, name) == 0) return x->slot[j];
    }
}
static nabu_type_info *itype_find_ptr(const void *p) {
    itype_idx_t *x = itype_by_ptr;
    if (x == NULL || p == NULL) return NULL;
    for (size_t j = itype_ptr_hash(p) & (x->cap - 1);; j = (j + 1) & (x->cap - 1)) {
        if (x->slot[j] == NULL) return NULL;
        if (x->slot[j] == p) return x->slot[j];
    }
}

const nabu_type_info *nabu_interpreted_type_for(const char *internal_name) {
    if (internal_name == NULL) return NULL;
    nabu_rt_lock();
    const nabu_type_info *found = itype_find_name(internal_name);
    nabu_rt_unlock();
    return found;
}

int32_t nabu_interpreted_type_count(void) {
    return nabu_interpreted_type_count_val;
}

nabu_type_info *nabu_register_interpreted_type(const char *name,
                                                const char *super_name,
                                                size_t size,
                                                void **vtable,
                                                void **itable) {
    if (name == NULL) return NULL;
    nabu_rt_lock();
    {   /* an existing registration: idempotent */
        nabu_type_info *ti = itype_find_name(name);
        if (ti != NULL) {
            nabu_rt_unlock();
            return ti;
        }
    }
    if (nabu_interpreted_type_count_val >= nabu_interpreted_type_cap) {
        int32_t newcap = nabu_interpreted_type_cap == 0 ? 64 : nabu_interpreted_type_cap * 2;
        nabu_type_info **arr = (nabu_type_info **)realloc(nabu_interpreted_types,
                                                           sizeof(nabu_type_info *) * newcap);
        if (arr == NULL) {
            nabu_rt_unlock();
            return NULL;
        }
        nabu_interpreted_types = arr;
        nabu_interpreted_type_cap = newcap;
    }
    nabu_type_info *ti = (nabu_type_info *)calloc(1, sizeof(nabu_type_info));
    if (ti == NULL) {
        nabu_rt_unlock();
        return NULL;
    }
    ti->name = strdup(name);
    ti->size = size == 0 ? sizeof(nabu_object) : size;
    ti->field_count = 0;
    ti->interface_count = 0;
    ti->interfaces = NULL;
    ti->instance_fields = NULL;
    ti->instance_field_count = 0;
    ti->vtable = vtable;
    ti->itable = itable;
    if (super_name == NULL || strcmp(super_name, "java/lang/Object") == 0) {
        /* Probeer compiled Object; anders NULL. */
        const nabu_type_info *obj = nabu_compiled_type_for("java/lang/Object");
        if (obj == NULL) obj = nabu_interpreted_type_for("java/lang/Object");
        ti->super_type = (nabu_type_info *)obj;
    } else {
        const nabu_type_info *st = nabu_compiled_type_for(super_name);
        if (st == NULL) st = nabu_interpreted_type_for(super_name);
        ti->super_type = (nabu_type_info *)st;
    }
    /* Fallback vtable/itable naar Object's als niet gezet. */
    if (ti->vtable == NULL) {
        const nabu_type_info *obj = nabu_compiled_type_for("java/lang/Object");
        if (obj != NULL) ti->vtable = obj->vtable;
    }
    if (ti->itable == NULL) {
        const nabu_type_info *obj = nabu_compiled_type_for("java/lang/Object");
        if (obj != NULL) ti->itable = obj->itable;
    }
    nabu_interpreted_types[nabu_interpreted_type_count_val] = ti;
    itype_index_add(ti);
    nabu_interpreted_type_count_val++;
    nabu_rt_unlock();
    return ti;
}

/* -------------------------------------------------------
 * JIT hook (Fase 4): no-op default in v1
 * ------------------------------------------------------- */

static nabu_jit_compile_fn nabu_jit_fn = NULL;

void nabu_register_jit(nabu_jit_compile_fn fn) {
    nabu_jit_fn = fn;
}

/* Try to load Cranelift JIT from shared library. */
void nabu_jit_init(void) {
#ifdef _WIN32
    return; /* the Cranelift JIT is only available through dlopen (POSIX) */
#else
    /* Try dlopen on the Cranelift shared library. */
    void *handle = dlopen("libcranelift_jit.so", RTLD_NOW | RTLD_GLOBAL);
    if (handle == NULL) {
        /* Try absolute path. */
        const char *dev = getenv("NABU_DEV_DIR");
        char path[1024];
        snprintf(path, sizeof(path), "%s/libcranelift_jit.so", (dev && *dev) ? dev : "/tmp/opencode");
        handle = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    }
    if (handle == NULL) return;
    /* Look up cranelift_init and cranelift_compile_to_so (preferred) or cranelift_compile_bytecode (fallback). */
    typedef int (*init_fn)(void);
    typedef void *(*compile_fn)(const uint8_t *, size_t, const char *, const char *);
    init_fn init = (init_fn)dlsym(handle, "cranelift_init");
    compile_fn compile = (compile_fn)dlsym(handle, "cranelift_compile_to_so");
    if (compile == NULL) {
        compile = (compile_fn)dlsym(handle, "cranelift_compile_bytecode");
    }
    if (init && compile) {
        if (init() == 0) {
            nabu_register_jit((nabu_jit_compile_fn)compile);
        }
    }
#endif
}

void *nabu_jit_compile(const uint8_t *bytecode, size_t len,
                        const char *class_name, const char *method_name) {
    if (nabu_jit_fn == NULL) return NULL;
    return nabu_jit_fn(bytecode, len, class_name, method_name);
}

/* Answers of nabu_instance_field_offset per (type info, name), direct mapped on the two pointers: the runtime asks for
 * the same few fields all the time (Reference.referent on every ThreadLocal access, a socket's fd). A record never
 * changes once published, and holds its own copy of the name, so a caller that passes a name in a buffer it reuses
 * only misses. */
typedef struct { const void *type; const char *name; intptr_t offset; } nabu_field_offset_rec;
static nabu_field_offset_rec *volatile nabu_field_offset_cache[1024];

intptr_t nabu_instance_field_offset(const void *obj, const char *name) {
    if (obj == NULL || name == NULL) return -1;
    const void *type = ((const nabu_object *) obj)->type;
    nabu_field_offset_rec *volatile *slot =
            &nabu_field_offset_cache[(((uintptr_t) type >> 4) ^ ((uintptr_t) name >> 3)) & 1023];
    const nabu_field_offset_rec *rec = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (rec != NULL && rec->type == type && strcmp(rec->name, name) == 0) return rec->offset;
    if (nabu_compiled_type_name(obj) == NULL) return -1;
    intptr_t offset = -1;
    for (const nabu_type_info *ti = ((const nabu_object *)obj)->type; ti != NULL && offset < 0; ti = ti->super_type) {
        for (int i = 0; i < ti->instance_field_count; i++) {
            if (strcmp(ti->instance_fields[i].name, name) == 0) {
                offset = (intptr_t)ti->instance_fields[i].offset;
                break;
            }
        }
    }
    const size_t len = strlen(name);
    nabu_field_offset_rec *fresh = (nabu_field_offset_rec *) nabu_gc_alloc(sizeof *fresh);
    char *copy = (char *) nabu_gc_alloc_atomic(len + 1);
    if (fresh != NULL && copy != NULL) {
        memcpy(copy, name, len + 1);
        fresh->type = type;
        fresh->name = copy;
        fresh->offset = offset;
        __atomic_store_n(slot, fresh, __ATOMIC_RELEASE);
    }
    return offset;
}

void *nabu_init_object(void *obj, const char *type_name) {
    nabu_object *header = (nabu_object *)obj;
    /* Header nulzetten plus het state-slot direct erachter (8 bytes; zie
     * JCL_STATE_SLOT in de backend). Dat slot is leeg zolang de runtime er
     * geen eigen struct in hangt — de betekenis van de bytes dáárachter is
     * aan de library-implementatie (runtime/jcl_lite.c), niet aan ons. */
    memset(header, 0, sizeof(nabu_object) + sizeof(void *));
    /* vtable en itable zitten in type_info (Lever 1 fase 2); alleen type zetten. */
    header->type = nabu_type_info_for(type_name);
    return header;
}

/**
 * Als nabu_init_object, maar met een expliciete super-klasse. Nodig voor
 * exception-objecten: de super-keten (NumberFormatException ->
 * IllegalArgumentException -> ...) bepaalt of `catch (Exception)` vangt via
 * nabu_instanceof. Super mag NULL zijn.
 */
void *nabu_init_object_ex(void *obj, const char *type_name, const char *super_name) {
    nabu_object *header = (nabu_object *)nabu_init_object(obj, type_name);
    nabu_type_info *ti = (nabu_type_info *)header->type;
    nabu_type_info *sup = super_name != NULL ? nabu_type_info_for(super_name) : NULL;
    if (__atomic_load_n(&ti->super_type, __ATOMIC_RELAXED) != sup) __atomic_store_n(&ti->super_type, sup, __ATOMIC_RELAXED);   /* threads set the same value */
    return header;
}

/**
 * Of `p` een library-object is (jcl-lite-object: header->type wijst ín de
 * runtime-type-cache) en dus géén raw char*-literal.
 *
 * Heuristiek voor jcl-lite's gemengde argument-conventie: String-format-args,
 * map-keys e.d. mengen boxed objecten met `char *`-literals. Een string-
 * literal gelezen als type-pointer geeft ASCII-bytes als adres — dat valt
 * buiten het cache-bereik. Leest geen geheugen buiten `p` zelf (alleen de
 * eerste 8 bytes), dus ook veilig voor literals.
 */
int nabu_jcl_is_object(const void *p) {
    if (p == NULL) return 0;
    const void *t = ((const void *const *)p)[0];
    /* Library types (runtime cache). */
    if (t >= (const void *)nabu_type_cache
            && t < (const void *)(nabu_type_cache + NABU_MAX_TYPES)
            && ((size_t)((const char *)t - (const char *)nabu_type_cache)
                % sizeof(nabu_type_info)) == 0) {
        return 1;
    }
    /* Interpreted types (runtime-registered). */
    return itype_find_ptr(t) != NULL;
}

/* ---------------------------------------------------------------
 * Library-object state-slot (offset sizeof(nabu_object); zie JCL_STATE_SLOT in de backend)
 * --------------------------------------------------------------- */

#define NABU_JCL_STATE_IDX (sizeof(nabu_object) / sizeof(void *))

void *nabu_jcl_state(void *obj) {
    if (obj == NULL) return NULL;
    return ((void **)obj)[NABU_JCL_STATE_IDX];
}

void nabu_jcl_set_state(void *obj, void *state) {
    if (obj == NULL) return;
    ((void **)obj)[NABU_JCL_STATE_IDX] = state;
}

/**
 * Constructor van java.lang.Exception (en objecten met lege layout).
 * De runtime voorziet de definitie zodat het externe symbool resolvet.
 */
void java_lang_Exception_init(void *self) {
    (void)self; /* geen instantievelden in de minimale layout */
}

/**
 * Cleanup callback â€” wordt door de unwinder aangeroepen wanneer de
 * exception niet meer nodig is (bijv. na een catch of wanneer geen
 * handler gevonden is).
 */
static void nabu_exception_cleanup(_Unwind_Reason_Code reason,
                                   struct _Unwind_Exception *exc) {
    (void)reason;
    (void)exc;
    /* The wrapper is collector memory: a collector reclaims it by itself, one that does not collect frees it here. */
    nabu_gc_discard((nabu_unwind_exception *)exc);
}

/* -------------------------------------------------------
 * Stack traces
 *
 * nabu_capture_frames walks the stack with the unwinder (the code has DWARF
 * unwind data, not the Windows .pdata) and keeps the return addresses.
 * nabu_frame_name finds the function of an address in the symbol table of
 * the executable; there is no line information.
 * ------------------------------------------------------- */

typedef struct { uintptr_t ip[256]; int count; int max; int skip; } nabu_frame_walk;

static _Unwind_Reason_Code nabu_frame_cb(struct _Unwind_Context *context, void *arg) {
    nabu_frame_walk *w = (nabu_frame_walk *) arg;
    int before = 0;
    uintptr_t ip = (uintptr_t) _Unwind_GetIPInfo(context, &before);
    if (ip == 0) return _URC_END_OF_STACK;
    if (w->skip > 0) { w->skip--; return _URC_NO_REASON; }
    if (w->count >= w->max) return _URC_END_OF_STACK;
    /* A return address points after the call; the call itself is one byte back. */
    w->ip[w->count++] = before ? ip : ip - 1;
    return _URC_NO_REASON;
}

#ifdef _WIN32
/* The addresses of the calling frames, innermost first (this function's own frame excluded). On Windows x64 the frames
 * are walked with the unwind data of the executable (RtlLookupFunctionEntry + RtlVirtualUnwind) directly: the walk of
 * _Unwind_Backtrace also looks up the exception handler and language data of every frame, which a stack trace does not
 * need. The frames and their order are the same.
 *
 * Even so a frame costs ~55 ns, and a throw at a depth of 40 frames 2.5 us (Hibernate throws a handful per request:
 * 4.8% of the running time of a petstore findByStatus). For a function without a frame register the unwinding of one
 * return address is a constant: the stack pointer moves by the same number of bytes every time, and the return address
 * is the word below it. That number is kept per return address (a table of 64K words, each ip (48 bits) and the number
 * of bytes (16 bits) in one word, so that a reader sees both or none). The fast walk is only used when every frame of
 * the walk is in the table; the slow walk (which fills the table) handles the rest, and takes over from the start.
 * NABU_VERIFY_FRAMES=1 compares the two on every capture. */
#define NABU_FRAME_CACHE_BITS 16
#define NABU_FRAME_NOCACHE 0xFFFFu
static volatile uint64_t nabu_frame_cache[1u << NABU_FRAME_CACHE_BITS];
static int nabu_verify_frames = 0;

__attribute__((constructor)) static void nabu_frames_init(void) {
    nabu_verify_frames = getenv("NABU_VERIFY_FRAMES") != NULL;
}

static inline uint32_t nabu_frame_slot(uint64_t ip) {
    return (uint32_t) ((ip * 0x9E3779B97F4A7C15ull) >> (64 - NABU_FRAME_CACHE_BITS));
}

/* The walk with the unwind data of the system; keeps what it learns about the frames in the table. */
static int nabu_capture_frames_slow(CONTEXT ctx, uintptr_t *out, int max) {
    int n = 0;
    while (n < max) {
        DWORD64 ip = ctx.Rip;
        if (ip == 0) break;
        DWORD64 base = 0;
        PRUNTIME_FUNCTION fn = RtlLookupFunctionEntry(ip, &base, NULL);
        if (fn == NULL) break; /* no unwind data: not code of this program (nor of a DLL with unwind data) */
        DWORD64 before = ctx.Rsp;
        PVOID handler_data = NULL;
        DWORD64 frame = 0;
        RtlVirtualUnwind(UNW_FLAG_NHANDLER, base, ip, fn, &ctx, &handler_data, &frame, NULL);
        /* UNWIND_INFO: byte 0 = version (3 bits) and flags (5 bits; 4 = chained), byte 3 = frame register (low 4 bits). */
        const unsigned char *info = (const unsigned char *) (base + fn->UnwindData);
        uint64_t delta = ctx.Rsp - before;
        int constant = (info[0] & 0x04) == 0 && (info[3] & 0x0F) == 0 && delta > 0 && delta < NABU_FRAME_NOCACHE;
        nabu_frame_cache[nabu_frame_slot(ip)] = ((uint64_t) ip << 16) | (constant ? delta : NABU_FRAME_NOCACHE);
        if (ctx.Rip == 0) break;
        /* ctx.Rip is the return address into the caller: the call itself is one byte back. */
        out[n++] = (uintptr_t) (ctx.Rip - 1);
    }
    return n;
}

int nabu_capture_frames(uintptr_t *out, int max) {
    if (max > 256) max = 256;
    CONTEXT start;
    RtlCaptureContext(&start);
    uint64_t rsp = start.Rsp, rip = start.Rip;
    int n = 0;
    while (n < max) {
        if (rip == 0) break;
        uint64_t e = nabu_frame_cache[nabu_frame_slot(rip)];
        if ((e >> 16) != rip || (e & 0xFFFFu) == NABU_FRAME_NOCACHE) {
            return nabu_capture_frames_slow(start, out, max);
        }
        rsp += e & 0xFFFFu;
        rip = *(const uint64_t *) (rsp - 8);
        if (rip == 0) break;
        out[n++] = (uintptr_t) (rip - 1);
    }
    if (nabu_verify_frames) {
        uintptr_t check[256];
        int m = nabu_capture_frames_slow(start, check, max);
        int same = m == n;
        for (int i = 0; same && i < n; i++) same = check[i] == out[i];
        if (!same) fprintf(stderr, "[nabu_capture_frames] fast walk differs from the slow walk: %d against %d frames\n", n, m);
    }
    return n;
}
#else
/* The addresses of the calling frames, innermost first (this function's own frame excluded). */
int nabu_capture_frames(uintptr_t *out, int max) {
    nabu_frame_walk w;
    w.count = 0;
    w.max = max < 256 ? max : 256;
    w.skip = 1;
    _Unwind_Backtrace(nabu_frame_cb, &w);
    for (int i = 0; i < w.count; i++) out[i] = w.ip[i];
    return w.count;
}
#endif

#ifdef _WIN32
typedef struct { uintptr_t addr; char *name; } nabu_sym;

static nabu_sym *nabu_syms = NULL;
static size_t nabu_sym_count = 0;
static int nabu_syms_loaded = 0;
static uintptr_t nabu_image_end = 0;

/* Sorts the symbols by address: a radix sort on the distance to the lowest one, 11 bits per pass. A server has more than
 * half a million symbols, and the first stack trace (a logger that asks for its caller) waits for this: qsort took 26 ms of
 * it, the two or three passes here a few. scratch has room for count entries. */
static void nabu_sym_sort(nabu_sym *syms, size_t count, nabu_sym *scratch) {
    if (count < 2) return;
    uintptr_t low = syms[0].addr, high = syms[0].addr;
    for (size_t i = 1; i < count; i++) {
        if (syms[i].addr < low) low = syms[i].addr;
        if (syms[i].addr > high) high = syms[i].addr;
    }
    nabu_sym *from = syms, *to = scratch;
    for (int shift = 0; shift < (int) (8 * sizeof(uintptr_t)) && ((high - low) >> shift) != 0; shift += 11) {
        size_t start[2048] = { 0 };
        for (size_t i = 0; i < count; i++) start[((from[i].addr - low) >> shift) & 2047]++;
        for (size_t d = 0, sum = 0; d < 2048; d++) {
            const size_t n = start[d];
            start[d] = sum;
            sum += n;
        }
        for (size_t i = 0; i < count; i++) to[start[((from[i].addr - low) >> shift) & 2047]++] = from[i];
        nabu_sym *swap = from;
        from = to;
        to = swap;
    }
    if (from != syms) memcpy(syms, from, count * sizeof *syms);
}

#endif /* _WIN32: symbols */

/* -------------------------------------------------------
 * Line numbers
 *
 * The backend gives every function that comes from source a DWARF line table
 * (version 4, see DebugLines). nabu_load_lines reads the .debug_line section
 * of the executable into one table of rows sorted by address. The "directory"
 * of the file of a row is the symbol of the function the line belongs to
 * (which differs from the function around the address when LLVM inlined it).
 * ------------------------------------------------------- */

typedef struct { uintptr_t addr; uint32_t seq; const char *dir; const char *file; int line; } nabu_line_row;

static nabu_line_row *nabu_rows = NULL;
static size_t nabu_row_count = 0;
static size_t nabu_row_cap = 0;

static void nabu_row_add(uintptr_t addr, const char *dir, const char *file, int line) {
    if (nabu_row_count == nabu_row_cap) {
        size_t cap = nabu_row_cap == 0 ? 256 : nabu_row_cap * 2;
        nabu_line_row *p = realloc(nabu_rows, cap * sizeof *p);
        if (p == NULL) return;
        nabu_rows = p;
        nabu_row_cap = cap;
    }
    nabu_line_row *r = &nabu_rows[nabu_row_count];
    r->addr = addr; r->seq = (uint32_t) nabu_row_count; r->dir = dir; r->file = file; r->line = line;
    nabu_row_count++;
}

static uint64_t nabu_uleb(const unsigned char **p, const unsigned char *end) {
    uint64_t v = 0; int shift = 0;
    while (*p < end) {
        unsigned char b = *(*p)++;
        if (shift < 64) v |= (uint64_t) (b & 0x7f) << shift;
        shift += 7;
        if ((b & 0x80) == 0) break;
    }
    return v;
}

static int64_t nabu_sleb(const unsigned char **p, const unsigned char *end) {
    int64_t v = 0; int shift = 0; unsigned char b = 0;
    while (*p < end) {
        b = *(*p)++;
        if (shift < 64) v |= (int64_t) (b & 0x7f) << shift;
        shift += 7;
        if ((b & 0x80) == 0) break;
    }
    if (shift < 64 && (b & 0x40)) v |= -((int64_t) 1 << shift);
    return v;
}

/* Parses the line programs in data[0..size); addresses are moved by `delta` (load address - preferred base). */
static void nabu_parse_lines(const unsigned char *data, size_t size, intptr_t delta) {
    const unsigned char *p = data, *end = data + size;
    while (p + 4 <= end) {
        uint32_t unit_len; memcpy(&unit_len, p, 4); p += 4;
        if (unit_len == 0xffffffffu || p + unit_len > end) return;
        const unsigned char *unit_end = p + unit_len;
        if (p + 2 > unit_end) return;
        uint16_t version; memcpy(&version, p, 2); p += 2;
        if (version < 2 || version > 4) { p = unit_end; continue; } /* only what the backend writes */
        uint32_t header_len; memcpy(&header_len, p, 4); p += 4;
        const unsigned char *program = p + header_len;
        unsigned min_inst = *p++;
        if (version >= 4) p++; /* maximum_operations_per_instruction */
        p++; /* default_is_stmt */
        int line_base = (signed char) *p++;
        unsigned line_range = *p++;
        unsigned opcode_base = *p++;
        const unsigned char *op_lens = p;
        p += opcode_base > 0 ? opcode_base - 1 : 0;
        if (line_range == 0 || program > unit_end) { p = unit_end; continue; }
        /* include_directories */
        size_t dcap = 64; unsigned ndirs = 1;
        const char **dirs = malloc(dcap * sizeof *dirs);
        if (dirs == NULL) return;
        dirs[0] = NULL;
        while (p < program && *p != 0) {
            if (ndirs == dcap) { dcap *= 2; const char **n = realloc(dirs, dcap * sizeof *dirs); if (n == NULL) { free(dirs); return; } dirs = n; }
            dirs[ndirs++] = strdup((const char *) p);
            p += strlen((const char *) p) + 1;
        }
        p++;
        /* file_names */
        size_t fcap = 64; unsigned nfiles = 1;
        const char **fnames = malloc(fcap * sizeof *fnames);
        unsigned *fdirs = malloc(fcap * sizeof *fdirs);
        if (fnames == NULL || fdirs == NULL) { free(dirs); free(fnames); free(fdirs); return; }
        fnames[0] = NULL; fdirs[0] = 0;
        while (p < program && *p != 0) {
            const char *name = strdup((const char *) p);
            p += strlen((const char *) p) + 1;
            unsigned d = (unsigned) nabu_uleb(&p, program);
            nabu_uleb(&p, program); nabu_uleb(&p, program);
            if (nfiles == fcap) {
                fcap *= 2;
                const char **nn = realloc(fnames, fcap * sizeof *fnames);
                unsigned *nd = realloc(fdirs, fcap * sizeof *fdirs);
                if (nn == NULL || nd == NULL) return;
                fnames = nn; fdirs = nd;
            }
            fnames[nfiles] = name; fdirs[nfiles] = d; nfiles++;
        }
        p = program;
        /* the line number program */
        uint64_t addr = 0; unsigned file = 1; int64_t line = 1;
        while (p < unit_end) {
            unsigned op = *p++;
            int emit = 0, end_seq = 0;
            if (op >= opcode_base) {
                unsigned adj = op - opcode_base;
                addr += (uint64_t) (adj / line_range) * min_inst;
                line += line_base + (int) (adj % line_range);
                emit = 1;
            } else if (op == 0) {
                uint64_t len = nabu_uleb(&p, unit_end);
                const unsigned char *next = p + len;
                if (len == 0 || next > unit_end) break;
                unsigned ext = *p++;
                if (ext == 1) { emit = 1; end_seq = 1; }
                else if (ext == 2 && len == 9) { memcpy(&addr, p, 8); }
                p = next;
            } else switch (op) {
                case 1: emit = 1; break;
                case 2: addr += nabu_uleb(&p, unit_end) * min_inst; break;
                case 3: line += nabu_sleb(&p, unit_end); break;
                case 4: file = (unsigned) nabu_uleb(&p, unit_end); break;
                case 8: addr += (uint64_t) ((255 - opcode_base) / line_range) * min_inst; break;
                case 9: { uint16_t a; memcpy(&a, p, 2); p += 2; addr += a; break; }
                default:
                    for (unsigned i = 0; i < op_lens[op - 1]; i++) nabu_uleb(&p, unit_end);
                    break;
            }
            if (emit) {
                uintptr_t a = (uintptr_t) ((intptr_t) addr + delta);
                if (end_seq) {
                    nabu_row_add(a, NULL, NULL, 0);
                    addr = 0; file = 1; line = 1;
                } else if (file > 0 && file < nfiles) {
                    unsigned d = fdirs[file];
                    nabu_row_add(a, d > 0 && d < ndirs ? dirs[d] : NULL, fnames[file], (int) line);
                }
            }
        }
        free(dirs); free(fnames); free(fdirs);
        p = unit_end;
    }
}

static int nabu_row_cmp(const void *a, const void *b) {
    const nabu_line_row *x = (const nabu_line_row *) a, *y = (const nabu_line_row *) b;
    if (x->addr != y->addr) return x->addr < y->addr ? -1 : 1;
    int xe = x->file == NULL, ye = y->file == NULL; /* an end of sequence comes before the next start */
    if (xe != ye) return xe ? -1 : 1;
    return x->seq < y->seq ? -1 : x->seq > y->seq ? 1 : 0;
}

/* -------------------------------------------------------
 * Inlined functions
 *
 * LLVM inlines small functions, and then a return address says nothing about the functions that were inlined into the
 * one around it. The line tables of the backend come with DWARF debug info that does: a DW_TAG_inlined_subroutine for
 * every inlined call, with the ranges of its code and the line of the call in its caller. nabu_parse_inlines reads
 * those (DWARF 4, written by the backend: units whose producer is "nabu") into a list of address ranges.
 * ------------------------------------------------------- */

typedef struct nabu_inl { const char *name; int call_line; struct nabu_inl *parent; uint64_t origin; } nabu_inl;
typedef struct { uintptr_t lo, hi; nabu_inl *rec; } nabu_inl_range;

static nabu_inl_range *nabu_inl_ranges = NULL;
static size_t nabu_inl_count = 0;
static size_t nabu_inl_cap = 0;

static void nabu_inl_add(uintptr_t lo, uintptr_t hi, nabu_inl *rec) {
    if (lo >= hi) return;
    if (nabu_inl_count == nabu_inl_cap) {
        size_t cap = nabu_inl_cap == 0 ? 256 : nabu_inl_cap * 2;
        nabu_inl_range *p = realloc(nabu_inl_ranges, cap * sizeof *p);
        if (p == NULL) return;
        nabu_inl_ranges = p;
        nabu_inl_cap = cap;
    }
    nabu_inl_ranges[nabu_inl_count].lo = lo;
    nabu_inl_ranges[nabu_inl_count].hi = hi;
    nabu_inl_ranges[nabu_inl_count].rec = rec;
    nabu_inl_count++;
}

typedef struct { unsigned code, tag, children; unsigned nattr; uint32_t *attr; /* pairs: name, form */ } nabu_abbrev;

/* The abbreviations of the table at `offset`, indexed by code (index 0 is unused). */
static nabu_abbrev *nabu_read_abbrevs(const unsigned char *abbrev, size_t size, size_t offset, unsigned *count) {
    const unsigned char *p = abbrev + offset, *end = abbrev + size;
    unsigned cap = 64, n = 1;
    if (offset >= size) return NULL;
    nabu_abbrev *table = calloc(cap, sizeof *table);
    if (table == NULL) return NULL;
    while (p < end) {
        unsigned code = (unsigned) nabu_uleb(&p, end);
        if (code == 0) break;
        unsigned tag = (unsigned) nabu_uleb(&p, end);
        unsigned children = p < end ? *p++ : 0;
        unsigned acap = 8, na = 0;
        uint32_t *attrs = malloc(acap * 2 * sizeof *attrs);
        if (attrs == NULL) break;
        for (;;) {
            unsigned at = (unsigned) nabu_uleb(&p, end), form = (unsigned) nabu_uleb(&p, end);
            if (at == 0 && form == 0) break;
            if (na == acap) {
                acap *= 2;
                uint32_t *g = realloc(attrs, acap * 2 * sizeof *attrs);
                if (g == NULL) { free(attrs); attrs = NULL; break; }
                attrs = g;
            }
            attrs[2 * na] = at; attrs[2 * na + 1] = form; na++;
            if (p >= end) break;
        }
        if (attrs == NULL) break;
        if (code >= cap) {
            unsigned ncap = cap;
            while (ncap <= code) ncap *= 2;
            nabu_abbrev *g = realloc(table, ncap * sizeof *table);
            if (g == NULL) { free(attrs); break; }
            memset(g + cap, 0, (ncap - cap) * sizeof *g);
            table = g; cap = ncap;
        }
        table[code].code = code; table[code].tag = tag; table[code].children = children;
        table[code].nattr = na; table[code].attr = attrs;
        if (code >= n) n = code + 1;
    }
    *count = n;
    return table;
}

static void nabu_free_abbrevs(nabu_abbrev *table, unsigned count) {
    for (unsigned i = 1; i < count; i++) free(table[i].attr);
    free(table);
}

/* Reads the value of an attribute of form `form`; `cstr` gets the text of a DW_FORM_string. Returns 0 when the form is
   not known (the unit cannot be read further). */
static int nabu_read_form(unsigned form, const unsigned char **pp, const unsigned char *end, unsigned addr_size,
                          uint64_t *value, const char **cstr) {
    const unsigned char *p = *pp;
    uint64_t v = 0;
    *cstr = NULL;
    switch (form) {
        case 0x01: if (p + addr_size > end) return 0; memcpy(&v, p, addr_size < 8 ? addr_size : 8); p += addr_size; break;
        case 0x03: { if (p + 2 > end) return 0; uint16_t n; memcpy(&n, p, 2); p += 2 + n; break; }
        case 0x04: { if (p + 4 > end) return 0; uint32_t n; memcpy(&n, p, 4); p += 4 + (size_t) n; break; }
        case 0x05: case 0x12: { if (p + 2 > end) return 0; uint16_t x; memcpy(&x, p, 2); v = x; p += 2; break; }
        case 0x06: case 0x13: case 0x0e: case 0x10: case 0x17:
            { if (p + 4 > end) return 0; uint32_t x; memcpy(&x, p, 4); v = x; p += 4; break; }
        case 0x07: case 0x14: case 0x20: if (p + 8 > end) return 0; memcpy(&v, p, 8); p += 8; break;
        case 0x08: *cstr = (const char *) p; while (p < end && *p) p++; p++; break;
        case 0x09: case 0x18: { uint64_t n = nabu_uleb(&p, end); p += n; break; }
        case 0x0a: { if (p + 1 > end) return 0; unsigned n = *p++; p += n; break; }
        case 0x0b: case 0x0c: case 0x11: if (p + 1 > end) return 0; v = *p++; break;
        case 0x0d: v = (uint64_t) nabu_sleb(&p, end); break;
        case 0x0f: case 0x15: v = nabu_uleb(&p, end); break;
        case 0x16: { unsigned f = (unsigned) nabu_uleb(&p, end); *pp = p; return nabu_read_form(f, pp, end, addr_size, value, cstr); }
        case 0x19: break;
        default: return 0;
    }
    if (p > end) return 0;
    *pp = p;
    *value = v;
    return 1;
}

typedef struct { uint64_t offset; const char *name; } nabu_abstract;

static void nabu_parse_inlines(const unsigned char *info, size_t info_size, const unsigned char *abbrev, size_t abbrev_size,
                               const char *str, size_t str_size, const unsigned char *ranges, size_t ranges_size,
                               intptr_t delta) {
    const unsigned char *p = info, *end = info + info_size;
    while (p + 11 <= end) {
        const unsigned char *unit = p;
        uint32_t unit_len; memcpy(&unit_len, p, 4); p += 4;
        if (unit_len == 0xffffffffu || p + unit_len > end) return;
        const unsigned char *unit_end = p + unit_len;
        uint16_t version; memcpy(&version, p, 2); p += 2;
        uint32_t abbrev_off; memcpy(&abbrev_off, p, 4); p += 4;
        unsigned addr_size = *p++;
        if (version != 4 || addr_size != 8) { p = unit_end; continue; }
        unsigned abbrev_count = 0;
        nabu_abbrev *abbrevs = nabu_read_abbrevs(abbrev, abbrev_size, abbrev_off, &abbrev_count);
        if (abbrevs == NULL) { p = unit_end; continue; }
        size_t acap = 16, anum = 0, rcap = 16, rnum = 0;
        nabu_abstract *abstracts = malloc(acap * sizeof *abstracts);
        nabu_inl **recs = malloc(rcap * sizeof *recs);
        size_t scap = 32, depth = 0;
        nabu_inl **stack = malloc(scap * sizeof *stack);
        uint64_t base = 0;
        int ours = 0, first = 1, ok = abstracts != NULL && recs != NULL && stack != NULL;
        while (ok && p < unit_end) {
            const unsigned char *die = p;
            unsigned code = (unsigned) nabu_uleb(&p, unit_end);
            if (code == 0) { if (depth > 0) depth--; continue; }
            if (code >= abbrev_count || abbrevs[code].code == 0) break;
            const nabu_abbrev *ab = &abbrevs[code];
            uint64_t low = 0, high = 0, origin = 0, call_line = 0, ranges_off = 0;
            int has_low = 0, has_high = 0, has_ranges = 0, is_inline = 0, bad = 0;
            const char *name = NULL, *producer = NULL;
            for (unsigned i = 0; i < ab->nattr; i++) {
                unsigned at = ab->attr[2 * i], form = ab->attr[2 * i + 1];
                uint64_t v; const char *text;
                if (!nabu_read_form(form, &p, unit_end, addr_size, &v, &text)) { bad = 1; break; }
                const char *s = text;
                if (form == 0x0e) s = v < str_size ? str + v : NULL;
                switch (at) {
                    case 0x03: name = s; break;                       /* name */
                    case 0x25: producer = s; break;                   /* producer */
                    case 0x11: low = v; has_low = 1; break;           /* low_pc */
                    case 0x12: high = v; has_high = 1; break;         /* high_pc: a size (the data forms) */
                    case 0x20: is_inline = 1; break;                  /* inline */
                    case 0x31: origin = v; break;                     /* abstract_origin */
                    case 0x55: ranges_off = v; has_ranges = 1; break; /* ranges */
                    case 0x59: call_line = v; break;                  /* call_line */
                    default: break;
                }
            }
            if (bad) break;
            if (first) {
                first = 0;
                if (ab->tag != 0x11 || producer == NULL || strcmp(producer, "nabu") != 0) break; /* not ours */
                ours = 1;
                base = has_low ? low : 0;
            }
            nabu_inl *current = depth > 0 ? stack[depth - 1] : NULL;
            nabu_inl *pushed = current;
            if (ab->tag == 0x2e && is_inline && name != NULL) {       /* subprogram: an abstract one */
                if (anum == acap) {
                    acap *= 2;
                    nabu_abstract *g = realloc(abstracts, acap * sizeof *g);
                    if (g == NULL) break;
                    abstracts = g;
                }
                abstracts[anum].offset = (uint64_t) (die - unit); abstracts[anum].name = name; anum++;
            } else if (ab->tag == 0x2e) {
                pushed = NULL;                                        /* a function itself: the outermost */
            } else if (ab->tag == 0x1d) {                             /* inlined_subroutine */
                nabu_inl *rec = calloc(1, sizeof *rec);
                if (rec == NULL) break;
                rec->origin = origin; rec->call_line = (int) call_line; rec->parent = current;
                if (rnum == rcap) {
                    rcap *= 2;
                    nabu_inl **g = realloc(recs, rcap * sizeof *g);
                    if (g == NULL) { free(rec); break; }
                    recs = g;
                }
                recs[rnum++] = rec;
                if (has_ranges && ranges != NULL && ranges_off < ranges_size) {
                    const unsigned char *r = ranges + ranges_off, *rend = ranges + ranges_size;
                    uint64_t rbase = base;
                    while (r + 16 <= rend) {
                        uint64_t a, b; memcpy(&a, r, 8); memcpy(&b, r + 8, 8); r += 16;
                        if (a == 0 && b == 0) break;
                        if (a == ~(uint64_t) 0) { rbase = b; continue; }
                        nabu_inl_add((uintptr_t) ((intptr_t) (rbase + a) + delta), (uintptr_t) ((intptr_t) (rbase + b) + delta), rec);
                    }
                } else if (has_low && has_high) {
                    nabu_inl_add((uintptr_t) ((intptr_t) low + delta), (uintptr_t) ((intptr_t) (low + high) + delta), rec);
                }
                pushed = rec;
            }
            if (ab->children) {
                if (depth == scap) {
                    scap *= 2;
                    nabu_inl **g = realloc(stack, scap * sizeof *g);
                    if (g == NULL) break;
                    stack = g;
                }
                stack[depth++] = pushed;
            }
        }
        if (ours) {
            for (size_t i = 0; i < rnum; i++) {
                for (size_t k = 0; k < anum; k++) {
                    if (abstracts[k].offset == recs[i]->origin) { recs[i]->name = abstracts[k].name; break; }
                }
            }
        } else {
            for (size_t i = 0; i < rnum; i++) free(recs[i]);
        }
        free(abstracts); free(recs); free(stack);
        nabu_free_abbrevs(abbrevs, abbrev_count);
        p = unit_end;
    }
}

/* The debug sections of the executable, read by the platform code. */
typedef struct {
    unsigned char *line, *info, *abbrev, *ranges;
    char *str;
    size_t line_size, info_size, abbrev_size, ranges_size, str_size;
} nabu_debug_sections;

/* Parses what was read: the line tables and the inlined functions. The string section stays (names point into it). */
static void nabu_digest_debug(nabu_debug_sections *d, intptr_t delta) {
    if (d->line != NULL) {
        nabu_parse_lines(d->line, d->line_size, delta);
        qsort(nabu_rows, nabu_row_count, sizeof *nabu_rows, nabu_row_cmp);
    }
    char *keep = NULL;
    if (d->info != NULL && d->abbrev != NULL && d->str != NULL) {
        nabu_parse_inlines(d->info, d->info_size, d->abbrev, d->abbrev_size, d->str, d->str_size,
                           d->ranges, d->ranges_size, delta);
        keep = d->str;
    }
    free(d->line); free(d->info); free(d->abbrev); free(d->ranges);
    if (d->str != keep) free(d->str);
    memset(d, 0, sizeof *d);
}

static void nabu_ensure_debug(void);

/* The inlined functions at the address, innermost first: the function and the line of the call in its caller. */
int nabu_frame_inlines(uintptr_t addr, const char **names, int *call_lines, int max) {
    nabu_ensure_debug();
    const nabu_inl *innermost = NULL;
    int best = -1;
    for (size_t i = 0; i < nabu_inl_count; i++) {
        if (nabu_inl_ranges[i].lo <= addr && addr < nabu_inl_ranges[i].hi) {
            int d = 0;
            for (const nabu_inl *r = nabu_inl_ranges[i].rec; r != NULL; r = r->parent) d++;
            if (d > best) { best = d; innermost = nabu_inl_ranges[i].rec; }
        }
    }
    int n = 0;
    for (const nabu_inl *r = innermost; r != NULL && n < max; r = r->parent) {
        if (r->name == NULL) break;
        names[n] = r->name; call_lines[n] = r->call_line; n++;
    }
    return n;
}

/* The source file of the function with this symbol, from the line table, or NULL. */
const char *nabu_symbol_file(const char *symbol) {
    nabu_ensure_debug();
    for (size_t i = 0; i < nabu_row_count; i++) {
        if (nabu_rows[i].dir != NULL && nabu_rows[i].file != NULL && nabu_rows[i].file[0] != '<'
                && strcmp(nabu_rows[i].dir, symbol) == 0) {
            return nabu_rows[i].file;
        }
    }
    return NULL;
}

#ifdef _WIN32
/* The big temporary buffers of the symbol loader come straight from the system: the heap of the C runtime keeps a freed
 * block of tens of megabytes committed, which was 28 MB of the resident memory of a server for good. */
static void *nabu_va(size_t n) { return VirtualAlloc(NULL, n, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE); }
static void nabu_va_free(void *p) { if (p != NULL) VirtualFree(p, 0, MEM_RELEASE); }

/* Reads the COFF symbol table of the running executable: the functions in code sections. */
static void nabu_load_symbols(void) {
    nabu_syms_loaded = 1;
    char path[MAX_PATH];
    if (GetModuleFileNameA(NULL, path, MAX_PATH) == 0) return;
    FILE *f = fopen(path, "rb");
    if (f == NULL) return;
    IMAGE_DOS_HEADER dos;
    IMAGE_NT_HEADERS64 nt;
    IMAGE_SECTION_HEADER *sections = NULL;
    char *strings = NULL;
    unsigned char *table = NULL;
    int keep_strings = 0;
    unsigned char *view = NULL;
    do {
        if (fread(&dos, sizeof dos, 1, f) != 1 || dos.e_magic != IMAGE_DOS_SIGNATURE) break;
        if (fseek(f, dos.e_lfanew, SEEK_SET) != 0 || fread(&nt, sizeof nt, 1, f) != 1) break;
        DWORD nsyms = nt.FileHeader.NumberOfSymbols;
        DWORD symoff = nt.FileHeader.PointerToSymbolTable;
        WORD nsec = nt.FileHeader.NumberOfSections;
        if (nsyms == 0 || symoff == 0 || nsec == 0) break;
        sections = malloc(nsec * sizeof *sections);
        if (sections == NULL) break;
        long secoff = dos.e_lfanew + 4 + (long) sizeof(IMAGE_FILE_HEADER) + nt.FileHeader.SizeOfOptionalHeader;
        if (fseek(f, secoff, SEEK_SET) != 0 || fread(sections, sizeof *sections, nsec, f) != nsec) break;
        /* The symbol table and its string table (28 MB of names in a server) are read through a mapping of the file: the
         * pages that nothing asks for stay out of the resident memory, and a stack trace needs only a few names. */
        {
            HANDLE hf = CreateFileA(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
                    OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
            if (hf == INVALID_HANDLE_VALUE) break;
            HANDLE hm = CreateFileMappingA(hf, NULL, PAGE_READONLY, 0, 0, NULL);
            if (hm != NULL) view = MapViewOfFile(hm, FILE_MAP_READ, 0, 0, 0);
            if (hm != NULL) CloseHandle(hm);
            CloseHandle(hf);
            if (view == NULL) break;
        }
        table = view + symoff;
        strings = (char *) (view + symoff + (size_t) nsyms * 18);
        uint32_t strsize = 0;
        memcpy(&strsize, strings, 4);
        if (strsize < 4) break;
        uintptr_t base = (uintptr_t) GetModuleHandleA(NULL);
        nabu_image_end = base + nt.OptionalHeader.SizeOfImage;
        nabu_sym *found = nabu_va((size_t) nsyms * sizeof *found);
        size_t found_count = 0;
        if (found == NULL) break;
        for (DWORD i = 0; i < nsyms; ) {
            unsigned char *e = table + (size_t) i * 18;
            uint32_t value; int16_t secnum; unsigned char aux = e[17];
            memcpy(&value, e + 8, 4);
            memcpy(&secnum, e + 12, 2);
            if (secnum > 0 && secnum <= nsec
                    && (sections[secnum - 1].Characteristics & IMAGE_SCN_CNT_CODE) != 0) {
                const char *name = NULL;
                char shortname[9];
                uint32_t zero, off;
                memcpy(&zero, e, 4);
                memcpy(&off, e + 4, 4);
                if (zero == 0) {
                    if (off < strsize) name = strings + off; /* not read here unless the names are copied */
                } else {
                    memcpy(shortname, e, 8);
                    shortname[8] = 0;
                    name = shortname;
                }
                if (name != NULL && (zero == 0 || (name[0] != 0 && name[0] != '.'))) {
                    nabu_sym *slot = &found[found_count++];
                    slot->addr = base + sections[secnum - 1].VirtualAddress + value;
                    /* A long name is read from the string table, which stays allocated: a copy of each of the 500 000
                     * names of a large executable was 40 MB of the resident memory of a server. */
                    slot->name = name == shortname ? strdup(name) : name;
                }
            }
            i += 1 + aux;
        }
        nabu_sym *exact = malloc((found_count + 1) * sizeof *exact);
        if (exact == NULL) { nabu_va_free(found); break; }
        memcpy(exact, found, found_count * sizeof *exact);
        nabu_sym_sort(exact, found_count, found);
        nabu_va_free(found);
        keep_strings = 1;
        /* the pages of the symbol table that the scan touched leave the resident memory (unlocking a page that is not
         * locked takes it out of the working set) */
        VirtualUnlock(table, (size_t) nsyms * 18);
        nabu_syms = exact;
        nabu_sym_count = found_count;
        nabu_debug_sections ds;
        memset(&ds, 0, sizeof ds);
        for (WORD si = 0; si < nsec; si++) {
            char secname[9];
            memcpy(secname, sections[si].Name, 8);
            secname[8] = 0;
            const char *sname = secname;
            if (secname[0] == '/') {
                uint32_t off = (uint32_t) atoi(secname + 1);
                if (off < strsize) sname = strings + off;
            }
            unsigned char **slot = NULL;
            size_t *slot_size = NULL;
            if (strcmp(sname, ".debug_line") == 0) { slot = &ds.line; slot_size = &ds.line_size; }
            else if (strcmp(sname, ".debug_info") == 0) { slot = &ds.info; slot_size = &ds.info_size; }
            else if (strcmp(sname, ".debug_abbrev") == 0) { slot = &ds.abbrev; slot_size = &ds.abbrev_size; }
            else if (strcmp(sname, ".debug_ranges") == 0) { slot = &ds.ranges; slot_size = &ds.ranges_size; }
            else if (strcmp(sname, ".debug_str") == 0) { slot = (unsigned char **) &ds.str; slot_size = &ds.str_size; }
            if (slot == NULL) continue;
            DWORD size = sections[si].SizeOfRawData;
            if (sections[si].Misc.VirtualSize != 0 && sections[si].Misc.VirtualSize < size) size = sections[si].Misc.VirtualSize;
            unsigned char *buf = malloc(size + 1);
            if (buf != NULL && fseek(f, (long) sections[si].PointerToRawData, SEEK_SET) == 0
                    && fread(buf, 1, size, f) == size) {
                buf[size] = 0;
                *slot = buf;
                *slot_size = size;
            } else {
                free(buf);
            }
        }
        nabu_digest_debug(&ds, (intptr_t) (base - (uintptr_t) nt.OptionalHeader.ImageBase));
    } while (0);
    free(sections);
    if (!keep_strings && view != NULL) UnmapViewOfFile(view);
    fclose(f);
}

static volatile int nabu_syms_ready = 0;

/* The symbol tables are read once, by the first thread that needs them; the others wait for it. */
static void nabu_ensure_symbols(void) {
    if (__atomic_load_n(&nabu_syms_ready, __ATOMIC_ACQUIRE)) return;
    nabu_rt_lock();
    if (!nabu_syms_loaded) {
        nabu_load_symbols();
        __atomic_store_n(&nabu_syms_ready, 1, __ATOMIC_RELEASE);
    }
    nabu_rt_unlock();
}

static void nabu_ensure_debug(void) { nabu_ensure_symbols(); }

/* The symbol of the function that contains the address, or NULL. */
const char *nabu_frame_name(uintptr_t addr) {
    nabu_ensure_symbols();
    if (addr >= nabu_image_end) return NULL; /* a system DLL */
    size_t lo = 0, hi = nabu_sym_count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (nabu_syms[mid].addr <= addr) lo = mid + 1; else hi = mid;
    }
    return lo == 0 ? NULL : nabu_syms[lo - 1].name;
}

/* The line of the address: its row's function symbol, file and line; 0 when there is none. */
int nabu_frame_line(uintptr_t addr, const char **scope, const char **file) {
    nabu_ensure_symbols();
    size_t lo = 0, hi = nabu_row_count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (nabu_rows[mid].addr <= addr) lo = mid + 1; else hi = mid;
    }
    if (lo == 0) return 0;
    const nabu_line_row *r = &nabu_rows[lo - 1];
    if (r->file == NULL) return 0; /* after the end of a sequence */
    *scope = r->dir;
    *file = r->file;
    return r->line;
}

/* ---- NABU_PROFILE=<file>: a sampling profiler for the executable itself (Windows) ----
 * A thread of the runtime stops every thread of the process in turn about every 2 ms, reads where it stands (the
 * instruction pointer only: the compiled code has no frame pointers to walk) and lets it go. Every 5 seconds the
 * counts per function are written to <file>, the largest first, after the share per package. Samples in system DLLs
 * are named by DLL and export (ntdll!ZwWaitForSingleObject...); those in a wait function are the waiting threads and
 * are counted apart. The timer resolution is set to 1 ms for the sampler's sleep. The sampling thread allocates
 * nothing while another thread is stopped. */
#include <tlhelp32.h>
#define NABU_PROF_MAX_THREADS 256
#define NABU_PROF_MAX_SAMPLES 4000000
static uintptr_t *nabu_prof_samples;
static size_t nabu_prof_count;
static DWORD *nabu_prof_tids;   /* the thread of every sample */

/* The exported function of a system DLL at or before addr (the export table of the loaded image), or NULL. */
static const char *nabu_prof_export_name(HMODULE module, uintptr_t addr) {
    const unsigned char *base = (const unsigned char *) module;
    const IMAGE_DOS_HEADER *dos = (const IMAGE_DOS_HEADER *) base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE) return NULL;
    const IMAGE_NT_HEADERS *nt = (const IMAGE_NT_HEADERS *) (base + dos->e_lfanew);
    const IMAGE_DATA_DIRECTORY *dir = &nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT];
    if (dir->VirtualAddress == 0) return NULL;
    const IMAGE_EXPORT_DIRECTORY *exp = (const IMAGE_EXPORT_DIRECTORY *) (base + dir->VirtualAddress);
    const DWORD *names = (const DWORD *) (base + exp->AddressOfNames);
    const WORD *ordinals = (const WORD *) (base + exp->AddressOfNameOrdinals);
    const DWORD *functions = (const DWORD *) (base + exp->AddressOfFunctions);
    const uintptr_t rva = addr - (uintptr_t) base;
    const char *best = NULL;
    DWORD best_rva = 0;
    for (DWORD i = 0; i < exp->NumberOfNames; i++) {
        const DWORD f = functions[ordinals[i]];
        if (f <= rva && f >= best_rva) { best_rva = f; best = (const char *) (base + names[i]); }
    }
    return best;
}

static int nabu_prof_cmp(const void *a, const void *b) {
    uintptr_t x = *(const uintptr_t *)a, y = *(const uintptr_t *)b;
    return x < y ? -1 : (x > y ? 1 : 0);
}

static void nabu_prof_write(const char *path) {
    size_t n = nabu_prof_count;
    uintptr_t *copy = (uintptr_t *)malloc((n + 1) * sizeof(uintptr_t));
    if (copy == NULL) return;
    memcpy(copy, nabu_prof_samples, n * sizeof(uintptr_t));
    qsort(copy, n, sizeof(uintptr_t), nabu_prof_cmp);
    typedef struct { const char *name; size_t count; } entry;
    entry *entries = (entry *)calloc(n + 1, sizeof(entry));
    size_t entry_count = 0;
    size_t system = 0;
    /* the names of the system DLLs the samples fell in (a few: kept for the life of the process) */
    static char dll_names[512][96];
    static HMODULE dll_handles[512];
    static const char *dll_exports[512];
    static int dll_count = 0;
    const char *previous_name = NULL;
    for (size_t i = 0; i < n; i++) {
        if (i > 0 && copy[i] == copy[i - 1] && previous_name != NULL) {
            /* sorted: the same address as the sample before (threads waiting stand on a few addresses) */
            entries[entry_count - 1].count++;
            if (copy[i] >= nabu_image_end) system++;
            continue;
        }
        const char *name = copy[i] < nabu_image_end ? nabu_frame_name(copy[i]) : NULL;
        if (copy[i] >= nabu_image_end) {
            system++;
            HMODULE module = NULL;
            name = "[system: ?]";
            if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                                   (LPCSTR) copy[i], &module) && module != NULL) {
                const char *export_name = nabu_prof_export_name(module, copy[i]);
                int k = 0;
                while (k < dll_count && (dll_handles[k] != module || dll_exports[k] != export_name)) k++;
                if (k == dll_count && dll_count < 512) {
                    char full[MAX_PATH];
                    const DWORD len = GetModuleFileNameA(module, full, sizeof full);
                    const char *base = full;
                    for (DWORD c = 0; c < len; c++) if (full[c] == '\\' || full[c] == '/') base = full + c + 1;
                    snprintf(dll_names[k], sizeof dll_names[k], "[system: %s!%s]", len > 0 ? base : "?",
                             export_name != NULL ? export_name : "?");
                    dll_handles[k] = module;
                    dll_exports[k] = export_name;
                    dll_count++;
                }
                if (k < dll_count) name = dll_names[k];
            }
        }
        if (name == NULL) name = "?";
        previous_name = name;
        if (entry_count > 0 && strcmp(entries[entry_count - 1].name, name) == 0) entries[entry_count - 1].count++;
        else { entries[entry_count].name = name; entries[entry_count].count = 1; entry_count++; }
    }
    /* the same function can come from separate runs of addresses: merge by name with a simple pass over a sorted copy */
    for (size_t i = 0; i < entry_count; i++) {
        for (size_t j = i + 1; j < entry_count; j++) {
            if (entries[j].count > entries[i].count) { entry t = entries[i]; entries[i] = entries[j]; entries[j] = t; }
        }
        if (i > 400) break;
    }
    FILE *f = fopen(path, "w");
    if (f != NULL) {
        /* waiting threads stand in a wait function of ntdll: they are left out of the rest */
        size_t waiting = 0;
        for (size_t i = 0; i < entry_count; i++) {
            if (strstr(entries[i].name, "!ZwWait") != NULL || strstr(entries[i].name, "!NtWait") != NULL
                    || strstr(entries[i].name, "!ZwDelayExecution") != NULL || strstr(entries[i].name, "!ZwRemoveIoCompletion") != NULL) {
                waiting += entries[i].count;
                entries[i].count = 0;
            }
        }
        const size_t busy = n - waiting;
        fprintf(f, "samples %zu: waiting %zu, running %zu (in the program %zu)\n", n, waiting, busy, n - system);
        /* per package of the compiled code (the name up to the class, its package), and the runtime and system apart */
        {
            typedef struct { char key[96]; size_t count; } group;
            static group groups[1024];
            int group_count = 0;
            for (size_t i = 0; i < entry_count; i++) {
                if (entries[i].count == 0) continue;
                const char *name = entries[i].name;
                char key[96];
                if (name[0] == '[') snprintf(key, sizeof key, "[system]");
                else if (strncmp(name, "GC_", 3) == 0) snprintf(key, sizeof key, "[gc]");
                else if (strchr(name, '.') == NULL) snprintf(key, sizeof key, "[runtime]");
                else {
                    const char *cls_end = strchr(name, '_');
                    size_t len = cls_end != NULL ? (size_t) (cls_end - name) : strlen(name);
                    size_t pkg = 0;
                    for (size_t c = 0; c < len; c++) if (name[c] == '.') pkg = c;
                    /* two levels of the package: java.util, org.hibernate, org.springframework ... */
                    size_t dots = 0, cut = pkg;
                    for (size_t c = 0; c < pkg; c++) if (name[c] == '.' && ++dots == 2) { cut = c; break; }
                    if (cut >= sizeof key) cut = sizeof key - 1;
                    memcpy(key, name, cut);
                    key[cut] = '\0';
                }
                int g = 0;
                while (g < group_count && strcmp(groups[g].key, key) != 0) g++;
                if (g == group_count) {
                    if (group_count == 1024) continue;
                    snprintf(groups[g].key, sizeof groups[g].key, "%s", key);
                    groups[g].count = 0;
                    group_count++;
                }
                groups[g].count += entries[i].count;
            }
            for (int a = 0; a < group_count; a++)
                for (int b = a + 1; b < group_count; b++)
                    if (groups[b].count > groups[a].count) { group t = groups[a]; groups[a] = groups[b]; groups[b] = t; }
            for (int g = 0; g < group_count && g < 40; g++)
            {
                /* tenths of a percent as integers: printf of a double can take the C library's exit lock (see
                   nabu_main_returned in jcl_lite.c) */
                const size_t tenths = busy > 0 ? groups[g].count * 1000 / busy : 0;
                fprintf(f, "  %3zu.%zu%% %s\n", tenths / 10, tenths % 10, groups[g].key);
            }
        }
        /* the functions, largest first (sort again: the waits were zeroed) */
        for (size_t a = 0; a < entry_count && a < 400; a++)
            for (size_t b = a + 1; b < entry_count; b++)
                if (entries[b].count > entries[a].count) { entry t = entries[a]; entries[a] = entries[b]; entries[b] = t; }
        for (size_t i = 0; i < entry_count && i < 400 && entries[i].count > 0; i++) fprintf(f, "%zu %s\n", entries[i].count, entries[i].name);
        fclose(f);
    }
    free(entries);
    free(copy);
}

static DWORD WINAPI nabu_prof_thread(LPVOID arg) {
    const char *path = (const char *) arg;
    nabu_ensure_symbols();
    {
        /* Sleep(1) sleeps 1 ms instead of a tick of 15.6 ms (NtSetTimerResolution: no link to winmm) */
        typedef LONG (WINAPI *set_resolution_fn)(ULONG, BOOLEAN, PULONG);
        set_resolution_fn set_resolution = (set_resolution_fn) (void *) GetProcAddress(GetModuleHandleA("ntdll.dll"), "NtSetTimerResolution");
        ULONG current = 0;
        if (set_resolution != NULL) set_resolution(10000, TRUE, &current);
    }
    HANDLE handles[NABU_PROF_MAX_THREADS];
    DWORD handle_ids[NABU_PROF_MAX_THREADS];
    int handle_count = 0;
    const DWORD pid = GetCurrentProcessId(), self = GetCurrentThreadId();
    ULONGLONG last_refresh = 0, last_write = GetTickCount64();
    for (;;) {
        const ULONGLONG now = GetTickCount64();
        if (now - last_refresh > 200) {
            for (int i = 0; i < handle_count; i++) CloseHandle(handles[i]);
            handle_count = 0;
            HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0);
            if (snap != INVALID_HANDLE_VALUE) {
                THREADENTRY32 te;
                te.dwSize = sizeof te;
                for (BOOL ok = Thread32First(snap, &te); ok; ok = Thread32Next(snap, &te)) {
                    if (te.th32OwnerProcessID != pid || te.th32ThreadID == self || handle_count >= NABU_PROF_MAX_THREADS) continue;
                    HANDLE h = OpenThread(THREAD_SUSPEND_RESUME | THREAD_GET_CONTEXT | THREAD_QUERY_INFORMATION, FALSE, te.th32ThreadID);
                    if (h != NULL) { handle_ids[handle_count] = te.th32ThreadID; handles[handle_count++] = h; }
                }
                CloseHandle(snap);
            }
            last_refresh = now;
        }
        for (int i = 0; i < handle_count; i++) {
            if (SuspendThread(handles[i]) == (DWORD) -1) continue;
            CONTEXT ctx;
            ctx.ContextFlags = CONTEXT_CONTROL;
            const BOOL ok = GetThreadContext(handles[i], &ctx);
            ResumeThread(handles[i]);
            if (ok && nabu_prof_count < NABU_PROF_MAX_SAMPLES) {
                nabu_prof_tids[nabu_prof_count] = handle_ids[i];
                nabu_prof_samples[nabu_prof_count++] = (uintptr_t) ctx.Rip;
            }
        }
        if (now - last_write > 5000) {
            nabu_prof_write(path);
            last_write = now;
        }
        Sleep(1);
    }
    return 0;
}

__attribute__((constructor(120))) static void nabu_prof_start(void) {
    const char *path = getenv("NABU_PROFILE");
    if (path == NULL || path[0] == '\0') return;
    nabu_prof_samples = (uintptr_t *) malloc((size_t) NABU_PROF_MAX_SAMPLES * sizeof(uintptr_t));
    nabu_prof_tids = (DWORD *) malloc((size_t) NABU_PROF_MAX_SAMPLES * sizeof(DWORD));
    if (nabu_prof_samples == NULL || nabu_prof_tids == NULL) return;
    CreateThread(NULL, 0, nabu_prof_thread, (LPVOID) path, 0, NULL);
}
#else
#include <dlfcn.h>
const char *nabu_frame_name(uintptr_t addr) {
    Dl_info info;
    if (dladdr((void *) addr, &info) == 0 || info.dli_sname == NULL) return NULL;
#ifdef __APPLE__
    /* Mach-O symbols carry a leading underscore that the ELF/COFF names (and everything that matches them) lack. */
    if (info.dli_sname[0] == '_') return info.dli_sname + 1;
#endif
    return info.dli_sname;
}
#if defined(__linux__)
#include <elf.h>
static int nabu_lines_loaded = 0;
static volatile int nabu_lines_ready = 0;

/* Reads the .debug_line section of the running ELF executable (the backend's line tables, see above). The
   addresses in it are link-time addresses: a position independent executable is moved by its load address. */
static void nabu_load_lines(void) {
    nabu_lines_loaded = 1;
    FILE *f = fopen("/proc/self/exe", "rb");
    if (f == NULL) return;
    Elf64_Ehdr eh;
    Elf64_Shdr *sh = NULL;
    char *names = NULL;
    do {
        if (fread(&eh, sizeof eh, 1, f) != 1 || memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0
                || eh.e_ident[EI_CLASS] != ELFCLASS64) break;
        if (eh.e_shnum == 0 || eh.e_shentsize != sizeof *sh || eh.e_shstrndx >= eh.e_shnum) break;
        sh = malloc(eh.e_shnum * sizeof *sh);
        if (sh == NULL || fseek(f, (long) eh.e_shoff, SEEK_SET) != 0
                || fread(sh, sizeof *sh, eh.e_shnum, f) != eh.e_shnum) break;
        const Elf64_Shdr *str = &sh[eh.e_shstrndx];
        names = malloc(str->sh_size + 1);
        if (names == NULL || fseek(f, (long) str->sh_offset, SEEK_SET) != 0
                || fread(names, 1, str->sh_size, f) != str->sh_size) break;
        names[str->sh_size] = 0;
        Dl_info info;
        intptr_t delta = 0;
        if (eh.e_type == ET_DYN && dladdr((void *) nabu_load_lines, &info) != 0) delta = (intptr_t) info.dli_fbase;
        nabu_debug_sections ds;
        memset(&ds, 0, sizeof ds);
        for (unsigned i = 0; i < eh.e_shnum; i++) {
            if (sh[i].sh_name >= str->sh_size) continue;
            const char *sname = names + sh[i].sh_name;
            unsigned char **slot = NULL;
            size_t *slot_size = NULL;
            if (strcmp(sname, ".debug_line") == 0) { slot = &ds.line; slot_size = &ds.line_size; }
            else if (strcmp(sname, ".debug_info") == 0) { slot = &ds.info; slot_size = &ds.info_size; }
            else if (strcmp(sname, ".debug_abbrev") == 0) { slot = &ds.abbrev; slot_size = &ds.abbrev_size; }
            else if (strcmp(sname, ".debug_ranges") == 0) { slot = &ds.ranges; slot_size = &ds.ranges_size; }
            else if (strcmp(sname, ".debug_str") == 0) { slot = (unsigned char **) &ds.str; slot_size = &ds.str_size; }
            if (slot == NULL) continue;
            unsigned char *buf = malloc(sh[i].sh_size + 1);
            if (buf != NULL && fseek(f, (long) sh[i].sh_offset, SEEK_SET) == 0
                    && fread(buf, 1, sh[i].sh_size, f) == sh[i].sh_size) {
                buf[sh[i].sh_size] = 0;
                *slot = buf;
                *slot_size = sh[i].sh_size;
            } else {
                free(buf);
            }
        }
        nabu_digest_debug(&ds, delta);
    } while (0);
    free(sh);
    free(names);
    fclose(f);
}
#elif defined(__APPLE__)
#include <mach-o/dyld.h>
#include <mach-o/getsect.h>
#include <mach-o/ldsyms.h>
static int nabu_lines_loaded = 0;
static volatile int nabu_lines_ready = 0;

/* A copy of a section of the segment __NABU, which the second link of the backend adds (MacLineTables). */
static unsigned char *nabu_line_section(const char *name, size_t *size) {
    unsigned long length = 0;
    const uint8_t *data = getsectiondata(&_mh_execute_header, "__NABU", name, &length);
    unsigned char *copy = data != NULL && length > 0 ? malloc(length + 1) : NULL;
    if (copy == NULL) return NULL;
    memcpy(copy, data, length);
    copy[length] = 0;
    *size = length;
    return copy;
}

static void nabu_load_lines(void) {
    nabu_lines_loaded = 1;
    nabu_debug_sections ds;
    memset(&ds, 0, sizeof ds);
    ds.line = nabu_line_section("__debug_line", &ds.line_size);
    ds.info = nabu_line_section("__debug_info", &ds.info_size);
    ds.abbrev = nabu_line_section("__debug_abbrev", &ds.abbrev_size);
    ds.ranges = nabu_line_section("__debug_ranges", &ds.ranges_size);
    ds.str = (void *) nabu_line_section("__debug_str", &ds.str_size);
    nabu_digest_debug(&ds, (intptr_t) _dyld_get_image_vmaddr_slide(0));
}
#else
static int nabu_lines_loaded = 1; /* no line tables read on this platform */
static volatile int nabu_lines_ready = 0;
static void nabu_load_lines(void) {
}
#endif

static void nabu_ensure_debug(void) {
    if (!__atomic_load_n(&nabu_lines_ready, __ATOMIC_ACQUIRE)) {
        nabu_rt_lock();
        if (!nabu_lines_loaded) {
            nabu_load_lines();
            __atomic_store_n(&nabu_lines_ready, 1, __ATOMIC_RELEASE);
        }
        nabu_rt_unlock();
    }
}

/* The line of the address: its row's function symbol, file and line; 0 when there is none. */
int nabu_frame_line(uintptr_t addr, const char **scope, const char **file) {
    nabu_ensure_debug();
    size_t lo = 0, hi = nabu_row_count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (nabu_rows[mid].addr <= addr) lo = mid + 1; else hi = mid;
    }
    if (lo == 0) return 0;
    const nabu_line_row *r = &nabu_rows[lo - 1];
    if (r->file == NULL) return 0; /* after the end of a sequence */
    *scope = r->dir;
    *file = r->file;
    return r->line;
}
#endif

/* Throwable.getMessage van het programma (zie nabu_set_throwable_message_fn);
 * alleen voor de melding bij een onbehandelde exception. */
static void *(*nabu_throwable_message_fn)(void *) = NULL;

void nabu_set_throwable_message_fn(void *fn) {
    nabu_throwable_message_fn = (void *(*)(void *))fn;
}

/* The shutdown hooks of the program (ShutdownSupport.runHooks), run once when the process exits. */
static void (*nabu_shutdown_fn)(void) = NULL;

static void nabu_run_shutdown(void) {
    void (*fn)(void) = nabu_shutdown_fn;
    nabu_shutdown_fn = NULL;
    if (fn != NULL) fn();
}

void nabu_set_shutdown_fn(void *fn) {
    static int registered = 0;
    nabu_shutdown_fn = (void (*)(void))fn;
    if (!registered) {
        registered = 1;
        atexit(nabu_run_shutdown);
    }
}

static int32_t nabu_exit_status = 0;
static int nabu_exit_status_set = 0;

void nabu_set_exit_status(int32_t status) {
    nabu_exit_status = status;
    nabu_exit_status_set = 1;
}

#ifdef _WIN32
/* winpthreads (seen in 14.0.0 of MSYS2) registers an exit handler of its own, which frees its thread-local index. A thread
 * that still runs then (a daemon) calls abort() at its next pthread call, and the process ends with 0xC0000409 instead of
 * its exit code. This handler is registered before all others of the runtime, so it runs after them and before that of
 * winpthreads, and ends the process there. Only when the exit code is known: another way out is left as it is. */
static void nabu_end_before_winpthreads(void) {
    if (!nabu_threads_active || !nabu_exit_status_set) return;
    fflush(NULL);
    _exit(nabu_exit_status);
}

__attribute__((constructor(101))) static void nabu_end_before_winpthreads_register(void) {
    atexit(nabu_end_before_winpthreads);
}
#endif

/* Throwable.printStackTrace() van het programma; voor een onbehandelde exception. */
static void (*nabu_throwable_print_fn)(void *) = NULL;

void nabu_set_throwable_print_fn(void *fn) {
    nabu_throwable_print_fn = (void (*)(void *))fn;
}

void nabu_throw(void *exception) {
    /* Collector memory, so that the Throwable inside stays reachable while the unwinder holds only
     * this wrapper (malloc memory is not scanned), and so that the wrapper is not leaked: nothing
     * calls the cleanup after a normal catch. */
    nabu_unwind_exception *exc = nabu_gc_alloc(sizeof(nabu_unwind_exception));
    if (exc == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for exception\n");
        abort();
    }

    memset(&exc->unwind_header, 0, sizeof(struct _Unwind_Exception));
    exc->unwind_header.exception_class = NABU_EXC_CLASS;
    exc->unwind_header.exception_cleanup = nabu_exception_cleanup;
    exc->nabu_object = exception;

    _Unwind_Reason_Code result = _Unwind_RaiseException(&exc->unwind_header);

    /* Als we hier komen is er geen handler gevonden */
    (void)result;
    if (exception != NULL && nabu_throwable_print_fn != NULL && !nabu_jcl_is_object(exception)) {
        /* Like the JVM: Exception in thread "main" <class>: <message> and the trace. */
        fflush(stdout);
        fprintf(stderr, "Exception in thread \"main\" ");
        fflush(stderr);
        nabu_throwable_print_fn(exception);
        fflush(stderr);
        nabu_set_exit_status(1);
        exit(1);
    }
    fprintf(stderr, "nabu: unhandled exception\n");
    if (exception != NULL) {
        nabu_type_info *ti = ((nabu_object *)exception)->type;
        if (ti != NULL && ti->name != NULL) {
            fprintf(stderr, "nabu: exception class: %s\n", ti->name);
            /* Alleen voor gecompileerde Throwables: een library-exception
             * (jcl-object) heeft de velden van Throwable niet. */
            if (nabu_throwable_message_fn != NULL && !nabu_jcl_is_object(exception)) {
                void *msg = nabu_throwable_message_fn(exception);
                if (msg != NULL) {
                    fprintf(stderr, "nabu: message: %s\n", nabu_cstr(msg));
                }
            }
        } else {
            fprintf(stderr, "nabu: exception class: <unknown, type=%p>\n", (void *)ti);
        }
    } else {
        fprintf(stderr, "nabu: exception object is NULL\n");
    }
    fflush(stderr);
    abort();
}

void *nabu_catch(void *unwind_exc) {
    if (unwind_exc == NULL) {
        return NULL;
    }
    nabu_unwind_exception *exc = (nabu_unwind_exception *)unwind_exc;
    return exc->nabu_object;
}

/**
 * Vervolg de unwind van de exception die het landingspad in deze frame
 * bereikte. Zie nabu_runtime.h.
 */
void nabu_resume(void *unwind_exc) {
    /* unwind_exc is the Nabu exception object itself, not an _Unwind_Exception: the backend
     * (FunctionEmitter.emitLandingPadChain) already took it out of the wrapper with nabu_catch()
     * before it calls nabu_resume. Handing it to _Unwind_Resume made the unwinder read the
     * object's fields as unwinder state: private_1 (offset 16, into the exception object's
     * own data) would be misread as the stop function of a forced unwind, so a rethrown
     * RuntimeException would jump into garbage data.
     *
     * A fresh raise from the landing pad starts a new search above this frame instead. The
     * landing pad lies outside every call-site range of the LSDA (it is not a protected region),
     * so the personality continues the unwind and the surrounding handlers are found. On Windows
     * this is also needed: once the SEH handler of a frame has been established, _Unwind_Resume
     * returns to the same landing pad (an endless loop at 100% CPU). Without a handler,
     * nabu_throw returns and the program ends cleanly with "unhandled exception".
     */
    nabu_throw(unwind_exc);
    abort(); /* nabu_throw only returns when there is no handler */
}

int nabu_can_catch(void *obj, const char *type_name) {
    return nabu_instanceof(obj, type_name);
}

/* -------------------------------------------------------
 * Nabu-eigen SEH / Itanium persoonlijkheid
 * -------------------------------------------------------
 * Op Windows/x86_64-MinGW (SEH) bestaat __gcc_personality_v0 NIET; de
 * enige unwinder is libgcc_s_seh-1.dll, die functies als
 * _GCC_specific_handler en _Unwind_* exporteert.
 *
 * Een .xdata-EHANDLER wordt met de rauwe 4-arg SEH-signatuur
 * (PEXCEPTION_RECORD, void*, PCONTEXT, PDISPATCHER_CONTEXT) aangeroepen.
 * GCC's eigen persoonlijkheden zijn 4-arg wrappers die doorsturen naar
 * _GCC_specific_handler(ms_exc, frame, ctx, disp, echte_itanium_personality).
 *
 * Hier doen we precies hetzelfde: nabu_seh_personality is de 4-arg wrapper
 * die in .xdata staat en doorstuurt naar nabu_itanium_personality. Die leest
 * de LSDA (.gcc_except_table) die LLVM in .xdata plaatst (=$disp->HandlerData),
 * zoekt de call-site voor de gooiende IP en installeert het landingspad met
 * RAX=nabu_unwind_exception* en RDX=selector. De echte type-filter gebeurt in
 * code via nabu_can_catch.
 */

#ifdef _WIN32
#include <windows.h>
#endif

/* leb128-decoders (excerpt uit GCC unwind-pe.h). */
static const unsigned char *
nabu_read_uleb128(const unsigned char *p, _uleb128_t *val) {
    _uleb128_t v = 0;
    unsigned int shift = 0;
    unsigned char b;
    do {
        b = *p++;
        v |= (_uleb128_t)(b & 0x7f) << shift;
        shift += 7;
    } while (b & 0x80);
    *val = v;
    return p;
}

static const unsigned char *
nabu_read_sleb128(const unsigned char *p, _sleb128_t *val) {
    _sleb128_t v = 0;
    unsigned int shift = 0;
    unsigned char b;
    do {
        b = *p++;
        v |= (_sleb128_t)(b & 0x7f) << shift;
        shift += 7;
    } while (b & 0x80);
    if (shift < (8 * sizeof(v)) && (b & 0x40))
        v |= -(_sleb128_t)1 << shift;
    *val = v;
    return p;
}

/* Beperkte DW_EH_PE-ondersteuning (wat LLVM/SEH daadwerkelijk emitteert). */
#define NABU_DW_EH_PE_absptr     0x00
#define NABU_DW_EH_PE_omit       0xff
#define NABU_DW_EH_PE_uleb128    0x01
#define NABU_DW_EH_PE_sleb128    0x09
#define NABU_DW_EH_PE_udata2     0x02
#define NABU_DW_EH_PE_udata4     0x03
#define NABU_DW_EH_PE_udata8     0x04
#define NABU_DW_EH_PE_sdata2     0x0a
#define NABU_DW_EH_PE_sdata4     0x0b
#define NABU_DW_EH_PE_sdata8     0x0c

static const unsigned char *
nabu_read_encoded_value(struct _Unwind_Context *context,
                        unsigned char encoding,
                        const unsigned char *p,
                        _Unwind_Ptr *val) {
    union { _Unwind_Ptr result; unsigned short s2; unsigned int s4;
            unsigned long long s8; unsigned char bytes[8]; } u;
    (void)context;

    switch (encoding & 0x0f) {
    case NABU_DW_EH_PE_absptr:
        switch (encoding & 0x70) {
        case NABU_DW_EH_PE_udata2: u.s2 = (unsigned short)(p[0] | (p[1] << 8)); p += 2; break;
        case NABU_DW_EH_PE_udata4: u.s4 = (unsigned int)p[0] | ((unsigned int)p[1] << 8)
                                    | ((unsigned int)p[2] << 16) | ((unsigned int)p[3] << 24); p += 4; break;
        case NABU_DW_EH_PE_udata8: for (int i = 0; i < 8; ++i) u.bytes[i] = p[i]; p += 8; break;
        default: u.result = (unsigned int)p[0] | ((unsigned int)p[1] << 8)
                            | ((unsigned int)p[2] << 16) | ((unsigned int)p[3] << 24); p += 4; break;
        }
        break;
    case NABU_DW_EH_PE_uleb128: { _uleb128_t tmp; p = nabu_read_uleb128(p, &tmp); u.result = (_Unwind_Ptr)tmp; break; }
    case NABU_DW_EH_PE_sleb128: { _sleb128_t tmp; p = nabu_read_sleb128(p, &tmp); u.result = (_Unwind_Ptr)tmp; break; }
    case NABU_DW_EH_PE_udata2:  u.s2 = (unsigned short)(p[0] | (p[1] << 8)); p += 2; break;
    case NABU_DW_EH_PE_udata4:  u.s4 = (unsigned int)p[0] | ((unsigned int)p[1] << 8)
                                    | ((unsigned int)p[2] << 16) | ((unsigned int)p[3] << 24); p += 4; break;
    case NABU_DW_EH_PE_udata8:  for (int i = 0; i < 8; ++i) u.bytes[i] = p[i]; p += 8; break;
    default: return 0;
    }
    *val = u.result;
    return p;
}

typedef struct {
    _Unwind_Ptr Start;
    _Unwind_Ptr LPStart;
    unsigned char ttype_encoding;
    unsigned char call_site_encoding;
    const unsigned char *TType;
    const unsigned char *action_table;
} nabu_lsda_info;

static const unsigned char *
nabu_parse_lsda_header(struct _Unwind_Context *context,
                       const unsigned char *p,
                       nabu_lsda_info *info) {
    unsigned char lpstart_encoding;
    _uleb128_t tmp;

    info->Start = context ? _Unwind_GetRegionStart(context) : 0;

    lpstart_encoding = *p++;
    if (lpstart_encoding != NABU_DW_EH_PE_omit)
        p = nabu_read_encoded_value(context, lpstart_encoding, p, &info->LPStart);
    else
        info->LPStart = info->Start;

    info->ttype_encoding = *p++;
    if (info->ttype_encoding != NABU_DW_EH_PE_omit) {
        p = nabu_read_uleb128(p, &tmp);
        info->TType = p + tmp;
    } else
        info->TType = 0;

    info->call_site_encoding = *p++;
    p = nabu_read_uleb128(p, &tmp);
    info->action_table = p + tmp;
    return p;
}

/* Itanium-persoonlijkheid; door _GCC_specific_handler aangeroepen (5-arg). */
static _Unwind_Reason_Code
nabu_itanium_personality(int version,
                         _Unwind_Action actions,
                         _Unwind_Exception_Class exception_class,
                         struct _Unwind_Exception *ue_header,
                         struct _Unwind_Context *context) {
    nabu_lsda_info info;
    const unsigned char *lsda, *p;
    _Unwind_Ptr landing_pad, ip;
    int ip_before_insn = 0;
    int selector = 0;

    if (version != 1)
        return _URC_FATAL_PHASE1_ERROR;
    (void)exception_class;

    lsda = (const unsigned char *)_Unwind_GetLanguageSpecificData(context);
    if (!lsda)
        return _URC_CONTINUE_UNWIND;

    p = nabu_parse_lsda_header(context, lsda, &info);

    ip = _Unwind_GetIPInfo(context, &ip_before_insn);
    if (!ip_before_insn)
        --ip;

    landing_pad = 0;

    /* Doorzoek de call-site tabel. */
    while (p < info.action_table) {
        _Unwind_Ptr cs_start, cs_len, cs_lp;
        _uleb128_t cs_action;

        p = nabu_read_encoded_value(context, info.call_site_encoding, p, &cs_start);
        p = nabu_read_encoded_value(context, info.call_site_encoding, p, &cs_len);
        p = nabu_read_encoded_value(context, info.call_site_encoding, p, &cs_lp);
        p = nabu_read_uleb128(p, &cs_action);

        if (ip < info.Start + cs_start) {
            p = info.action_table;   /* gesorteerd: voorbij */
            break;
        }
        if (ip < info.Start + cs_start + cs_len) {
            if (cs_lp) {
                landing_pad = info.LPStart + cs_lp;
                /* Selector = 1 bij een actie-record; de echte type-filter
                   gebeurt in code via nabu_can_catch. */
                selector = cs_action ? 1 : 0;
            }
            break;
        }
    }

    if (landing_pad == 0)
        return _URC_CONTINUE_UNWIND;

    if (actions & _UA_SEARCH_PHASE)
        return _URC_HANDLER_FOUND;

    if (actions & _UA_HANDLER_FRAME) {
        /* NB: (_Unwind_Word) i.p.v. (long): geen 32-bit truncatie op Windows. */
        _Unwind_SetGR(context, 0, (_Unwind_Word)ue_header);   /* RAX = exception */
        _Unwind_SetGR(context, 1, (_Unwind_Word)selector);    /* RDX = selector */
        _Unwind_SetIP(context, landing_pad);
        return _URC_INSTALL_CONTEXT;
    }

    return _URC_CONTINUE_UNWIND;
}

/* Rauwe 4-arg SEH-handler (in .xdata geregistreerd); stuurt door naar
   _GCC_specific_handler met onze Itanium-persoonlijkheid als 5e arg. */
#if defined(_WIN32) && (defined(__GNUC__) || defined(__clang__))
EXCEPTION_DISPOSITION
nabu_seh_personality(PEXCEPTION_RECORD msexc, void *frame,
                     PCONTEXT msctx, PDISPATCHER_CONTEXT disp) {
    return _GCC_specific_handler(msexc, frame, msctx, disp,
                                 nabu_itanium_personality);
}
#endif

#ifndef _WIN32
/* Linux and macOS: the unwinder calls the personality directly (no SEH wrapper in between). The name is the one
   the backend puts on every function with a landing pad. */
_Unwind_Reason_Code
nabu_seh_personality(int version, _Unwind_Action actions, _Unwind_Exception_Class exception_class,
                     struct _Unwind_Exception *ue_header, struct _Unwind_Context *context) {
    return nabu_itanium_personality(version, actions, exception_class, ue_header, context);
}
#endif

#else
/* -------------------------------------------------------
 * Zonder GCC/Clang-ABI
 * -------------------------------------------------------
 *
 * MSVC is hierboven al afgewezen via #error (_MSC_VER). De Itanium-ABI-tak
 * hierboven geldt dus voor Linux, macOS, MinGW en voor elke andere
 * GCC/Clang-toolchain; de #else is alleen bereikbaar als er geen GCC- en geen
 * Clang-ABI is, en dan weten we niet welk unwinding-mechanisme geldt. Faal
 * daarom in plaats van een runtime te bouwen die nabu_throw stilzwijgend
 * afbreekt.
 */

#error "nabu_runtime.c heeft een GCC- of Clang-toolchain nodig voor exception \
unwinding (Itanium-ABI); geen herkenbare ABI op dit platform. Op Windows: \
gebruik MinGW/gcc met target x86_64-w64-windows-gnu."

#endif

/* -------------------------------------------------------
 * InstanceOf
 * ------------------------------------------------------- */

#ifdef __APPLE__
#include <mach-o/loader.h>
extern const struct mach_header_64 _mh_execute_header;
#endif
/* The address range of the executable, for the inline check of the compiled code before a virtual call on an Object
 * receiver: a first word in this range is the type info of an object (an array starts with its length). While they
 * are 0 every receiver takes the slow path through nabu_is_array. */
uintptr_t nabu_image_lo = 0, nabu_image_size = 0;

__attribute__((constructor(101))) static void nabu_image_range_init(void) {
#ifdef _WIN32
    MEMORY_BASIC_INFORMATION mbi;
    HMODULE mod = GetModuleHandleA(NULL);
    const char *lo = (const char *) mod, *hi = lo;
    while (VirtualQuery(hi, &mbi, sizeof mbi) == sizeof mbi && mbi.AllocationBase == (void *) mod) {
        hi = (const char *) mbi.BaseAddress + mbi.RegionSize;
    }
    nabu_image_lo = (uintptr_t) lo;
    nabu_image_size = (uintptr_t) (hi - lo);
#elif defined(__linux__)
    extern const char __executable_start;
    extern const char end;
    nabu_image_lo = (uintptr_t) &__executable_start;
    nabu_image_size = (uintptr_t) &end - (uintptr_t) &__executable_start;
#elif defined(__APPLE__)
    /* From the Mach-O header to the end of the last segment; the slide of ASLR is the difference between the header and
     * where __TEXT asks to be (as in nabu_compiled_type_name). */
    const struct mach_header_64 *mh = &_mh_execute_header;
    const struct load_command *lc = (const struct load_command *)(mh + 1);
    intptr_t slide = 0;
    for (uint32_t i = 0; i < mh->ncmds; i++, lc = (const struct load_command *)((const char *)lc + lc->cmdsize)) {
        if (lc->cmd == LC_SEGMENT_64) {
            const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
            if (strcmp(seg->segname, "__TEXT") == 0) slide = (intptr_t)((uintptr_t)mh - seg->vmaddr);
        }
    }
    lc = (const struct load_command *)(mh + 1);
    const char *hi = (const char *)mh;
    for (uint32_t i = 0; i < mh->ncmds; i++, lc = (const struct load_command *)((const char *)lc + lc->cmdsize)) {
        if (lc->cmd == LC_SEGMENT_64) {
            const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
            const char *end = (const char *)(seg->vmaddr + slide + seg->vmsize);
            if (seg->vmsize > 0 && strcmp(seg->segname, "__PAGEZERO") != 0 && end > hi) hi = end;
        }
    }
    nabu_image_lo = (uintptr_t)mh;
    nabu_image_size = (uintptr_t)(hi - (const char *)mh);
#endif
}

const char *nabu_compiled_type_name(const void *p) {
    if (p == NULL) return NULL;
    /* A boxed Boolean or Character of the interpreter is a tagged value (see nabu_interpreter.h), not a pointer. */
    if (((uintptr_t)p >> 48) == 0x5A5A || ((uintptr_t)p >> 48) == 0x5A5B) return NULL;
    const void *interp_t = ((const void *const *)p)[0];
    /* Interpreted type? */
    { const nabu_type_info *it = itype_find_ptr(interp_t); if (it != NULL) return it->name; }
#ifdef _WIN32
    static const char *image_lo = NULL, *image_hi = NULL;
    if (p == NULL) return NULL;
    if (image_lo == NULL) {
        MEMORY_BASIC_INFORMATION mbi;
        HMODULE mod = GetModuleHandleA(NULL);
        image_lo = (const char *) mod;
        image_hi = image_lo;
        while (VirtualQuery(image_hi, &mbi, sizeof mbi) == sizeof mbi
                && mbi.AllocationBase == (void *) mod) {
            image_hi = (const char *) mbi.BaseAddress + mbi.RegionSize;
        }
    }
    /* Een waarde in het image zelf is een constante (C-string, tabel); een
     * object-header daar hoort alleen bij een statisch String-object, en dat
     * herkent nabu_is_jstring al. */
    const char *t = ((const char *const *) p)[0];
    if (t < image_lo || t >= image_hi) return NULL;
    const char *name = ((const nabu_type_info *) t)->name;
    if (name < image_lo || name >= image_hi) return NULL;
    return name;
#elif defined(__linux__)
    /* Same idea as on Windows: the first word of a compiled object points to its type info, which is part of
       the executable's own data (between __executable_start and end). */
    extern const char __executable_start;
    extern const char end;
    if (p == NULL) return NULL;
    const char *t = ((const char *const *) p)[0];
    if (t < &__executable_start || t >= &end) return NULL;
    const char *name = ((const nabu_type_info *) t)->name;
    if (name < &__executable_start || name >= &end) return NULL;
    return name;
#elif defined(__APPLE__)
    /* Same idea: the type info is part of the executable's own segments, from the Mach-O header to the end of the
       last segment (the slide of ASLR is the difference between the header and where __TEXT asks to be). */
    static const char *volatile image_hi = NULL;
    static const char *volatile image_lo = NULL;
    if (p == NULL) return NULL;
    if (image_lo == NULL) {
        const struct mach_header_64 *mh = &_mh_execute_header;
        const struct load_command *lc = (const struct load_command *)(mh + 1);
        intptr_t slide = 0;
        for (uint32_t i = 0; i < mh->ncmds; i++, lc = (const struct load_command *)((const char *)lc + lc->cmdsize)) {
            if (lc->cmd == LC_SEGMENT_64) {
                const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
                if (strcmp(seg->segname, "__TEXT") == 0) slide = (intptr_t)((uintptr_t)mh - seg->vmaddr);
            }
        }
        lc = (const struct load_command *)(mh + 1);
        const char *hi = (const char *)mh;
        for (uint32_t i = 0; i < mh->ncmds; i++, lc = (const struct load_command *)((const char *)lc + lc->cmdsize)) {
            if (lc->cmd == LC_SEGMENT_64) {
                const struct segment_command_64 *seg = (const struct segment_command_64 *)lc;
                const char *end = (const char *)(seg->vmaddr + slide + seg->vmsize);
                if (seg->vmsize > 0 && strcmp(seg->segname, "__PAGEZERO") != 0 && end > hi) hi = end;
            }
        }
        image_hi = hi;
        image_lo = (const char *)mh;
    }
    const char *t = ((const char *const *) p)[0];
    if (t < image_lo || t >= image_hi) return NULL;
    const char *name = ((const nabu_type_info *) t)->name;
    if (name < image_lo || name >= image_hi) return NULL;
    return name;
#else
    (void) p;
    return NULL;
#endif
}

extern int nabu_class_is_annotation(const char *internal) __attribute__((weak));

/* The caches below that need two words per entry: threads run in parallel and take no lock, so a sequence number guards
 * the pair. It is odd while an entry is written; a reader that sees that, or another number than before it read, misses.
 * A writer that finds another one busy leaves the entry to it. */
typedef struct { uint32_t seq; uintptr_t first; uintptr_t second; } nabu_cache_pair;

static int nabu_cache_holds(nabu_cache_pair *e, uintptr_t first, uintptr_t mask, uintptr_t second, uintptr_t *found) {
    const uint32_t before = __atomic_load_n(&e->seq, __ATOMIC_ACQUIRE);
    if ((before & 1) != 0) return 0;
    const uintptr_t a = __atomic_load_n(&e->first, __ATOMIC_RELAXED);
    const uintptr_t b = __atomic_load_n(&e->second, __ATOMIC_RELAXED);
    __atomic_thread_fence(__ATOMIC_ACQUIRE);
    if (__atomic_load_n(&e->seq, __ATOMIC_RELAXED) != before || (a & mask) != first || b != second) return 0;
    if (found != NULL) *found = a;
    return 1;
}

static void nabu_cache_put(nabu_cache_pair *e, uintptr_t first, uintptr_t second) {
    uint32_t seq = __atomic_load_n(&e->seq, __ATOMIC_RELAXED);
    if ((seq & 1) != 0
            || !__atomic_compare_exchange_n(&e->seq, &seq, seq + 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) return;
    __atomic_thread_fence(__ATOMIC_RELEASE);
    __atomic_store_n(&e->first, first, __ATOMIC_RELAXED);
    __atomic_store_n(&e->second, second, __ATOMIC_RELAXED);
    __atomic_store_n(&e->seq, seq + 2, __ATOMIC_RELEASE);
}

#define NABU_INSTANCEOF_CACHE 2048
/* first: the type info of the class with the answer in its low bit; second: the name asked for, by its address */
static nabu_cache_pair nabu_instanceof_cache[NABU_INSTANCEOF_CACHE];

/* The answer of nabu_instanceof without its cache, or -1 for what has no object header. */
static int nabu_instanceof_walk(void *obj, const char *type_name) {
    if (!nabu_jcl_is_object(obj) && nabu_compiled_type_name(obj) == NULL) return -1;
    nabu_object *header = (nabu_object *) obj;
    nabu_type_info *current = header->type;
    if (current == NULL) return -1;

    int answer = 0;
    while (current != NULL && !answer) {
        if (strcmp(current->name, type_name) == 0) {
            answer = 1;
            break;
        }
        for (int i = 0; i < current->interface_count; i++) {
            if (strcmp(current->interfaces[i], type_name) == 0) {
                answer = 1;
                break;
            }
        }
        current = current->super_type;
    }

    /* An annotation object (made by the runtime for an annotation type) is an Annotation. */
    if (!answer && nabu_class_is_annotation != NULL
            && strcmp(type_name, "java/lang/annotation/Annotation") == 0
            && nabu_class_is_annotation(((nabu_type_info *)header->type)->name)) {
        answer = 1;
    }
    return answer;
}

static const char *nabu_array_type_of(const void *obj);

static int nabu_is_array_supertype(const char *name) {
    return strcmp(name, "java/lang/Object") == 0 || strcmp(name, "java/lang/Cloneable") == 0
            || strcmp(name, "java/io/Serializable") == 0;
}

/* type_name has to stay where it is: the cache knows a name by its address. */
int nabu_instanceof(void *obj, const char *type_name) {
    if (obj == NULL) {
        return 0;
    }
    /* Geen object met een header (een kale C-string uit de C-runtime, bv. een
     * klassenaam die als Class dient, of een object waarvan het eerste woord geen
     * geldig type-adres is): dan is het van geen enkel type een instantie.
     * Was #ifdef _WIN32: op Windows returnt nabu_compiled_type_name altijd NULL
     * en zijn valide objecten herkenbaar via nabu_jcl_is_object. Op Linux werkt
     * nabu_compiled_type_name via /proc/self/maps — de guard moet ook daar gelden. */
    nabu_object *header = (nabu_object *)obj;
    nabu_type_info *current = header->type;

    /* The answer depends on the type info and the name alone: kept per (type, name pointer), direct mapped. A call
     * site with its own cache (nabu_instanceof_cached) still lands here whenever it sees another class than last time.
     * Looked at before the check below that obj has a header: only a type info that passed that check is ever stored,
     * and the first word of an array (its length and element type) cannot equal the address of one. The names are
     * constants of the program or of the runtime, or the name of a Class object: they do not move. */
    nabu_cache_pair *entry =
            &nabu_instanceof_cache[(((uintptr_t) current >> 4) ^ ((uintptr_t) type_name >> 3)) & (NABU_INSTANCEOF_CACHE - 1)];
    uintptr_t seen;
    if (current != NULL
            && nabu_cache_holds(entry, (uintptr_t) current, ~(uintptr_t) 1, (uintptr_t) type_name, &seen)) {
        return (int) (seen & 1);
    }

    const int answer = nabu_instanceof_walk(obj, type_name);
    /* an array has no header: it is an Object, Cloneable and Serializable */
    if (answer < 0) return nabu_is_array_supertype(type_name) && nabu_array_type_of(obj) != NULL;
    nabu_cache_put(entry, (uintptr_t) header->type | (uintptr_t) answer, (uintptr_t) type_name);
    return answer;
}

/* nabu_instanceof with a cache of the call site: *cache holds the class (a type info, so its low bit is free) of the
 * last object seen there with the answer in the low bit. The answer for a compiled object depends on its class alone. */
int nabu_instanceof_cached(void *obj, const char *type_name, uintptr_t *cache) {
    if (obj == NULL) {
        return 0;
    }
    const uintptr_t type = ((const uintptr_t *) obj)[0];
    const uintptr_t seen = __atomic_load_n(cache, __ATOMIC_RELAXED);
    if (type != 0 && (seen & ~(uintptr_t) 1) == type) {
        return (int) (seen & 1);
    }
    const int answer = nabu_instanceof(obj, type_name);
    /* only a class the program made is remembered (an array or an object of the C runtime is not a type info) */
    if (nabu_compiled_type_name(obj) != NULL) {
        __atomic_store_n(cache, type | (uintptr_t) (answer != 0), __ATOMIC_RELAXED);
    }
    return answer;
}

/* Whether the internal class name `actual` is `wanted` or a subtype of it (compiled classes only). */
static int nabu_type_assignable(const char *actual, const char *wanted) {
    if (strcmp(actual, wanted) == 0 || strcmp(wanted, "java/lang/Object") == 0) return 1;
    for (const nabu_type_info *ti = nabu_compiled_type_for(actual); ti != NULL; ti = ti->super_type) {
        if (strcmp(ti->name, wanted) == 0) return 1;
        for (int i = 0; i < ti->interface_count; i++) {
            if (strcmp(ti->interfaces[i], wanted) == 0) return 1;
        }
    }
    return 0;
}

int nabu_instanceof_array(void *obj, const char *wanted);
extern const char *nabu_array_type_name(int32_t id);

/* The packages of the JDK and the module and loader of their classes, emitted by the backend. */
typedef struct nabu_package_module {
    const char *package;
    const char *where;
} nabu_package_module;
extern const nabu_package_module nabu_package_modules[];
extern const int32_t nabu_package_module_count;

/* "module java.base of loader 'bootstrap'" for a class (internal name, or the JVM name of an array type, which is
 * in the module of its elements). A class outside the JDK is in the unnamed module. */
static const char *nabu_module_of(const char *name) {
    const int is_array = name[0] == '[';
    while (*name == '[') name++;
    if (is_array) {
        if (*name != 'L') return "module java.base of loader 'bootstrap'";   /* a primitive array */
        name++;
    }
    const char *slash = strrchr(name, '/');
    if (slash != NULL) {
        const size_t length = (size_t) (slash - name);
        for (int32_t i = 0; i < nabu_package_module_count; i++) {
            const char *package = nabu_package_modules[i].package;
            if (strncmp(package, name, length) == 0 && package[length] == 0) return nabu_package_modules[i].where;
        }
    }
    return "unnamed module of loader 'app'";
}

/* Throws ClassCastException for an object of class `actual` cast to `wanted` (internal names), with the message
 * of the JVM. */
static void nabu_throw_cce(const char *actual, const char *wanted) {
    char classes[2][512];
    snprintf(classes[0], sizeof classes[0], "%s", actual);
    snprintf(classes[1], sizeof classes[1], "%s", wanted);
    for (int i = 0; i < 2; i++) {
        for (char *p = classes[i]; *p; p++) if (*p == '/') *p = '.';
    }
    const char *from = nabu_module_of(actual), *to = nabu_module_of(wanted);
    char message[2560];
    if (strcmp(from, to) == 0) {
        snprintf(message, sizeof message, "class %s cannot be cast to class %s (%s and %s are in %s)",
                 classes[0], classes[1], classes[0], classes[1], from);
    } else {
        snprintf(message, sizeof message, "class %s cannot be cast to class %s (%s is in %s; %s is in %s)",
                 classes[0], classes[1], classes[0], from, classes[1], to);
    }
    void *exception = nabu_new_exception("java/lang/ClassCastException", message);
    if (exception == NULL) {
        exception = calloc(1, sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(exception, "java/lang/ClassCastException", "java/lang/RuntimeException");
    }
    nabu_throw(exception);
    fprintf(stderr, "nabu: unhandled ClassCastException\n");
    abort();
}

/* The JVM name of the array type of obj, or NULL when obj is not an array of a known type. */
static const char *nabu_array_type_of(const void *obj) {
    if (nabu_jcl_is_object(obj)) return NULL;
    const int32_t *w = (const int32_t *) obj;
    const int32_t es = w[1] & 0xff;
    if (w[0] < 0 || !(es == 1 || es == 2 || es == 4 || es == 8)) return NULL;
    return nabu_array_type_name((int32_t) ((uint32_t) w[1] >> 8));
}

/* What has no class name may be an array: it casts to Object, Cloneable and Serializable only. */
static void *nabu_checkcast_unnamed(void *obj, const char *wanted) {
    const char *array = nabu_array_type_of(obj);
    if (array == NULL || nabu_is_array_supertype(wanted)) return obj;
    nabu_throw_cce(array, wanted);
    return obj;
}

/* A checked cast to a class: obj if it is an instance of the class (or null), else ClassCastException. Only an
 * object of a compiled class can fail: an object the C runtime made, or a class the program does not know, passes. */
/* Casts to a class that succeeded, per (class of the object, wanted class), direct mapped: a hit skips the check that the
 * object is of a compiled class and the walk up the superclasses. An entry says "this class may be cast to that one",
 * which holds for every object of the class. */
static nabu_cache_pair nabu_class_cast_cache[1024];

void *nabu_checkcast_class(void *obj, nabu_type_info *wanted) {
    if (obj == NULL || wanted == NULL) return obj;
    /* the usual case, without any lookups: the object is of exactly the class that is asked */
    const nabu_type_info *own = ((const nabu_type_info *const *) obj)[0];
    if (own == wanted) return obj;
    nabu_cache_pair *entry = &nabu_class_cast_cache[(((uintptr_t) own >> 4) ^ ((uintptr_t) wanted >> 3)) & 1023];
    if (own != NULL && nabu_cache_holds(entry, (uintptr_t) own, ~(uintptr_t) 0, (uintptr_t) wanted, NULL)) return obj;
    const char *actual = nabu_compiled_type_name(obj);
    if (actual == NULL) return nabu_checkcast_unnamed(obj, wanted->name);
    for (const nabu_type_info *t = ((nabu_object *) obj)->type; t != NULL; t = t->super_type) {
        if (t == wanted) {
            nabu_cache_put(entry, (uintptr_t) own, (uintptr_t) wanted);
            return obj;
        }
    }
    if (nabu_instanceof(obj, wanted->name)) return obj;
    nabu_throw_cce(actual, wanted->name);
}

/* A checked cast to an interface or an array type, by name ("java/lang/Runnable", "[Ljava/lang/String;"). It
 * only fails for what the runtime can judge: an object of a compiled class, or an array of a known type. */
/* Answers of checkcast_name per (class, wanted name), direct mapped. A class and the name pointer decide the answer
 * for a compiled object, so a hit skips the type lookups and the strcmp chains. */
static nabu_cache_pair nabu_cast_cache[1024];

void *nabu_checkcast_name(void *obj, const char *wanted) {
    if (obj == NULL || wanted == NULL) return obj;
    if (wanted[0] != '[') {
        const uintptr_t type = ((const uintptr_t *) obj)[0];
        nabu_cache_pair *e = &nabu_cast_cache[((type >> 4) ^ ((uintptr_t) wanted >> 3)) & 1023];
        if (type != 0 && nabu_cache_holds(e, type, ~(uintptr_t) 0, (uintptr_t) wanted, NULL)) return obj;
    }
    const char *actual = nabu_compiled_type_name(obj);
    if (wanted[0] == '[') {
        if (actual != NULL) nabu_throw_cce(actual, wanted);
        const int32_t *w = (const int32_t *) obj;
        int32_t es = w[1] & 0xff;
        if (w[0] < 0 || !(es == 1 || es == 2 || es == 4 || es == 8)) return obj;
        const char *array = nabu_array_type_name((int32_t) ((uint32_t) w[1] >> 8));
        if (array == NULL || nabu_instanceof_array(obj, wanted)) return obj;
        nabu_throw_cce(array, wanted);
    }
    if (actual == NULL) return nabu_checkcast_unnamed(obj, wanted);
    if (nabu_instanceof(obj, wanted)) {
        const uintptr_t type = ((const uintptr_t *) obj)[0];
        nabu_cache_put(&nabu_cast_cache[((type >> 4) ^ ((uintptr_t) wanted >> 3)) & 1023], type, (uintptr_t) wanted);
        return obj;
    }
    nabu_throw_cce(actual, wanted);
    return obj;
}

/* `obj instanceof T[]`: `wanted` is the JVM name of the array type ("[B", "[Ljava/lang/String;"). An array has
 * no object header; it is recognized by its length, element size and the array type id the backend writes. */
int nabu_instanceof_array(void *obj, const char *wanted) {
    if (obj == NULL) return 0;
    const int32_t *w = (const int32_t *) obj;
    int32_t es = w[1] & 0xff;
    if (w[0] < 0 || !(es == 1 || es == 2 || es == 4 || es == 8)) return 0;
    const char *actual = nabu_array_type_name((int32_t) ((uint32_t) w[1] >> 8));
    if (actual == NULL) return 0; /* an object, or an array of unknown type */
    if (strcmp(actual, wanted) == 0) return 1;
    if (actual[0] != '[' || wanted[0] != '[') return 0;
    /* Reference arrays are covariant: String[] is an Object[] and a CharSequence[]. */
    const char *a = actual + 1, *b = wanted + 1;
    while (*a == '[' && *b == '[') { a++; b++; }
    if (*b == '[') return 0;
    if (*a != 'L' && *a != '[') return 0;       /* a primitive array only matches itself */
    if (*b != 'L') return 0;
    if (*a == '[') return strcmp(b, "Ljava/lang/Object;") == 0;
    char actual_name[256], wanted_name[256];
    size_t la = strlen(a), lb = strlen(b);
    if (la < 3 || lb < 3 || la >= sizeof actual_name || lb >= sizeof wanted_name) return 0;
    memcpy(actual_name, a + 1, la - 2); actual_name[la - 2] = 0;
    memcpy(wanted_name, b + 1, lb - 2); wanted_name[lb - 2] = 0;
    return nabu_type_assignable(actual_name, wanted_name);
}

/* Arrays are covariant: what is declared an Object[] may be a String[], so a store has to look at the array itself. Only
 * what the runtime can judge is refused: an object of a compiled class or an array of a known type. */
/* Per array type and class of the value, the last answers that were yes, direct mapped. The compiled code looks here
 * before it calls (see InstructionEmitter.emitArrayStoreCheck): the key and the index are known there. Threads run in
 * parallel and take no lock, so an entry is one word, written and read at once: the type address without its three
 * zero bits (44 bits) and the array type id above it (20 bits). An empty entry matches nothing that the check could
 * refuse, as that has an array type id. */
uint64_t nabu_array_store_cache[256];

/* The entry for this pair, or 0 when it does not fit one. */
static uint64_t nabu_array_store_key(uintptr_t type, uint32_t word) {
    const uint32_t id = word >> 8;
    if ((type & 7) != 0 || ((uint64_t) type >> 47) != 0 || id >= (1u << 20)) return 0;
    return ((uint64_t) type >> 3) ^ ((uint64_t) id << 44);
}

int nabu_array_store_allowed(void *array, void *value) {
    if (array == NULL || value == NULL) return 1;
    const uint32_t word = ((const uint32_t *) array)[1];
    const uintptr_t type = ((const uintptr_t *) value)[0];
    uint64_t *e = &nabu_array_store_cache[((type >> 4) ^ word) & 255];
    const uint64_t key = nabu_array_store_key(type, word);
    if (key != 0 && __atomic_load_n(e, __ATOMIC_RELAXED) == key) return 1;
    const char *name = nabu_array_type_name((int32_t) (word >> 8));
    if (name == NULL || name[0] != '[') return 1;
    const char *element = name + 1;
    if (strcmp(element, "Ljava/lang/Object;") == 0) {
        if (key != 0) __atomic_store_n(e, key, __ATOMIC_RELAXED);
        return 1;
    }
    const char *actual = nabu_compiled_type_name(value);
    int allowed = 1;
    if (element[0] == '[') {
        if (actual != NULL) allowed = 0;               /* an object where an array is wanted */
        else {
            const int32_t *w = (const int32_t *) value;
            const int32_t es = w[1] & 0xff;
            if (w[0] >= 0 && (es == 1 || es == 2 || es == 4 || es == 8)
                    && nabu_array_type_name((int32_t) ((uint32_t) w[1] >> 8)) != NULL) {
                return nabu_instanceof_array(value, element);
            }
        }
    } else if (element[0] == 'L' && actual == NULL && !nabu_jcl_is_object(value)) {
        const int32_t *w = (const int32_t *) value;
        const int32_t es = w[1] & 0xff;
        if (w[0] >= 0 && (es == 1 || es == 2 || es == 4 || es == 8)
                && nabu_array_type_name((int32_t) ((uint32_t) w[1] >> 8)) != NULL) {
            return strcmp(element, "Ljava/lang/Cloneable;") == 0 || strcmp(element, "Ljava/io/Serializable;") == 0;
        }
    } else if (element[0] == 'L' && actual != NULL) {
        char wanted[256];
        const size_t length = strlen(element);
        if (length < 3 || length >= sizeof wanted) return 1;
        memcpy(wanted, element + 1, length - 2);
        wanted[length - 2] = 0;
        allowed = nabu_instanceof_walk(value, wanted) != 0;
    }
    /* the first word of an array is its length and element type, not a class: only a class is remembered */
    if (allowed && key != 0 && (actual != NULL || nabu_jcl_is_object(value))) __atomic_store_n(e, key, __ATOMIC_RELAXED);
    return allowed;
}

void nabu_throw_array_store(void *value) {
    char message[512];
    const char *actual = nabu_compiled_type_name(value);
    if (actual == NULL && !nabu_jcl_is_object(value)) {   /* an array: the JVM names its type ("[I") */
        actual = nabu_array_type_name((int32_t) (((const uint32_t *) value)[1] >> 8));
    }
    snprintf(message, sizeof message, "%s", actual != NULL ? actual : "");
    for (char *p = message; *p; p++) if (*p == '/') *p = '.';
    void *exception = nabu_new_exception("java/lang/ArrayStoreException", message);
    if (exception == NULL) {
        exception = calloc(1, sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(exception, "java/lang/ArrayStoreException", "java/lang/RuntimeException");
    }
    nabu_throw(exception);
    fprintf(stderr, "nabu: unhandled ArrayStoreException\n");
    abort();
}

void nabu_check_array_store(void *array, void *value) {
    if (!nabu_array_store_allowed(array, value)) nabu_throw_array_store(value);
}

/* -------------------------------------------------------
 * String-concat
 * ------------------------------------------------------- */

#define NABU_STR_MEM(n) nabu_gc_alloc(n)
/* Text and bytes hold no pointers: the collector does not scan them. The memory is not cleared. */
#define NABU_STR_DATA(n) nabu_gc_alloc_atomic(n)

/* Spiegel van de layout die de backend voor java.lang.String emitteert:
 * header + de instantievelden in classfile-volgorde. */
/* Array classes: the upper 24 bits of the element-size word index
 * nabu_array_type_names (emitted by the backend, the types the program
 * allocates) and, from nabu_array_type_count on, the types the runtime met
 * later (annotation arrays, Array.newInstance, ...). */
extern const char *const nabu_array_type_names[];
extern const int32_t nabu_array_type_count;

#define NABU_MAX_ARRAY_TYPES (1 << 24)

static char **nabu_dyn_array_names = NULL;
static int32_t nabu_dyn_array_count = 0;
static int32_t nabu_dyn_array_cap = 0;
static volatile char nabu_array_lock = 0;

static void nabu_array_lock_acquire(void) { while (__sync_lock_test_and_set(&nabu_array_lock, 1)) { } }
static void nabu_array_lock_release(void) { __sync_lock_release(&nabu_array_lock); }

/* The JVM name of an array type id, or NULL when the id is unknown. */
const char *nabu_array_type_name(int32_t id) {
    if (id <= 0) return NULL;
    if (id < nabu_array_type_count) return nabu_array_type_names[id];
    int32_t k = id - nabu_array_type_count;
    const char *name = NULL;
    nabu_array_lock_acquire();
    if (k < nabu_dyn_array_count) name = nabu_dyn_array_names[k];
    nabu_array_lock_release();
    return name;
}

/* The id of an array type by its JVM name; a name the program does not
 * allocate gets a new id, so every array the runtime makes has its class. */
/* Hash index of the backend's array type names (the table is constant; built on first use, id 0 marks a free slot):
 * Method.getParameterTypes and Arrays.copyOf ask for an id by name, and a strcmp over every array type showed. */
typedef struct { uint32_t mask; int32_t slots[]; } nabu_array_name_index;
static nabu_array_name_index *volatile nabu_array_index = NULL;

static uint32_t nabu_array_name_hash(const char *name) {
    uint32_t h = 2166136261u;
    for (const unsigned char *c = (const unsigned char *) name; *c; c++) h = (h ^ *c) * 16777619u;
    return h;
}

static nabu_array_name_index *nabu_array_index_get(void) {
    nabu_array_name_index *index = __atomic_load_n(&nabu_array_index, __ATOMIC_ACQUIRE);
    if (index != NULL) return index;
    uint32_t size = 16;
    while (size < 2u * (uint32_t) nabu_array_type_count) size <<= 1;
    index = (nabu_array_name_index *) calloc(1, sizeof *index + size * sizeof(int32_t));
    if (index == NULL) return NULL;
    index->mask = size - 1;
    for (int32_t i = 1; i < nabu_array_type_count; i++) {
        if (nabu_array_type_names[i] == NULL) continue;
        uint32_t h = nabu_array_name_hash(nabu_array_type_names[i]) & index->mask;
        while (index->slots[h] != 0) {
            if (strcmp(nabu_array_type_names[index->slots[h]], nabu_array_type_names[i]) == 0) break;  /* first one wins */
            h = (h + 1) & index->mask;
        }
        if (index->slots[h] == 0) index->slots[h] = i;
    }
    nabu_array_name_index *expected = NULL;
    if (!__atomic_compare_exchange_n(&nabu_array_index, &expected, index, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        free(index);           /* another thread built it first */
        index = expected;
    }
    return index;
}

int32_t nabu_array_type_id(const char *name) {
    const nabu_array_name_index *index = nabu_array_index_get();
    if (index != NULL) {
        for (uint32_t h = nabu_array_name_hash(name) & index->mask; index->slots[h] != 0; h = (h + 1) & index->mask) {
            if (strcmp(nabu_array_type_names[index->slots[h]], name) == 0) return index->slots[h];
        }
    } else {
        for (int32_t i = 1; i < nabu_array_type_count; i++) {
            if (nabu_array_type_names[i] != NULL && strcmp(nabu_array_type_names[i], name) == 0) return i;
        }
    }
    int32_t id = 0;
    nabu_array_lock_acquire();
    for (int32_t k = 0; k < nabu_dyn_array_count; k++) {
        if (strcmp(nabu_dyn_array_names[k], name) == 0) { id = nabu_array_type_count + k; break; }
    }
    if (id == 0 && nabu_array_type_count + nabu_dyn_array_count < NABU_MAX_ARRAY_TYPES) {
        if (nabu_dyn_array_count == nabu_dyn_array_cap) {
            int32_t cap = nabu_dyn_array_cap == 0 ? 16 : nabu_dyn_array_cap * 2;
            char **grown = realloc(nabu_dyn_array_names, (size_t) cap * sizeof *grown);
            if (grown != NULL) { nabu_dyn_array_names = grown; nabu_dyn_array_cap = cap; }
        }
        char *copy = nabu_dyn_array_count < nabu_dyn_array_cap ? strdup(name) : NULL;
        if (copy != NULL) {
            nabu_dyn_array_names[nabu_dyn_array_count] = copy;
            id = nabu_array_type_count + nabu_dyn_array_count;
            nabu_dyn_array_count++;
        }
    }
    nabu_array_lock_release();
    return id;
}

static int32_t nabu_byte_array_id = -1;

void nabu_array_tag(void *arr, const char *name) {
    if (arr == NULL) return;
    int32_t es = ((int32_t *) arr)[1] & 0xff;
    ((int32_t *) arr)[1] = es | (nabu_array_type_id(name) << 8);
}

static void *nabu_str_mem(size_t n) {
    void *p = NABU_STR_MEM(n);
    if (p == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for a string\n");
        abort();
    }
    return p;
}

/* As nabu_str_mem for data without pointers (not cleared, not scanned). */
static void *nabu_str_data(size_t n) {
    void *p = NABU_STR_DATA(n);
    if (p == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for a string\n");
        abort();
    }
    return p;
}

/* Een virtuele/interface-aanroep op null (zie InstructionEmitter.
 * emitReceiverNullCheck): gooit java.lang.NullPointerException. `site`
 * ("callee in functie") wordt gemeld als NABU_TRACE_NPE gezet is. */
/* Exceptions the runtime throws itself, as real compiled objects: the
 * backend emits their type, tables, size and (String) constructor
 * (LLVMModuleEmitter.emitExceptionTable). A header-only shell made compiled
 * code that called getMessage() on a caught exception read past its end. */
typedef struct nabu_exception_entry {
    const char *name; void *type; int64_t size; void (*init)(void *, void *);
} nabu_exception_entry;
extern const nabu_exception_entry nabu_exception_table[];
extern const int32_t nabu_exception_count;

void *nabu_new_exception(const char *internal_name, const char *message) {
    for (int32_t i = 0; i < nabu_exception_count; i++) {
        const nabu_exception_entry *e = &nabu_exception_table[i];
        if (strcmp(e->name, internal_name) == 0) {
            nabu_object *obj = (nabu_object *) nabu_str_mem((size_t) e->size);
            obj->type = e->type;
            /* vtable/itable are now in type_info, not the object header */
            e->init(obj, message != NULL ? nabu_jstring_new(message) : NULL);
            return obj;
        }
    }
    return NULL;
}

void nabu_throw_npe(const char *site, const char *message) {
    static int trace = -1;
    if (trace < 0) trace = getenv("NABU_TRACE_NPE") != NULL;
    if (trace) fprintf(stderr, "nabu: NullPointerException: %s\n", site != NULL ? site : "?");
    void *obj = nabu_new_exception("java/lang/NullPointerException", message);
    if (obj == NULL) {
        obj = nabu_str_mem(sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(obj, "java/lang/NullPointerException", "java/lang/RuntimeException");
    }
    nabu_throw(obj);
    fprintf(stderr, "nabu: unhandled NullPointerException\n");
    abort();
}

/* A method of a class that is not on the class path: the message is the internal name, as the JVM gives it. */
void nabu_throw_no_class_def(const char *internal_name) {
    void *obj = nabu_new_exception("java/lang/NoClassDefFoundError", internal_name);
    if (obj == NULL) {
        obj = nabu_str_mem(sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(obj, "java/lang/NoClassDefFoundError", "java/lang/Error");
    }
    nabu_throw(obj);
    fprintf(stderr, "nabu: unhandled NoClassDefFoundError: %s\n", internal_name);
    abort();
}

/* An integer division or remainder by zero. */
void nabu_throw_arith(void) {
    void *obj = nabu_new_exception("java/lang/ArithmeticException", "/ by zero");
    if (obj == NULL) {
        obj = nabu_str_mem(sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(obj, "java/lang/ArithmeticException", "java/lang/RuntimeException");
    }
    nabu_throw(obj);
    fprintf(stderr, "nabu: unhandled ArithmeticException\n");
    abort();
}

/* An array index outside 0 .. length-1. */
void nabu_throw_aioobe(int32_t index, int32_t length) {
    char message[96];
    snprintf(message, sizeof message, "Index %d out of bounds for length %d", (int) index, (int) length);
    void *obj = nabu_new_exception("java/lang/ArrayIndexOutOfBoundsException", message);
    if (obj == NULL) {
        obj = nabu_str_mem(sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(obj, "java/lang/ArrayIndexOutOfBoundsException", "java/lang/RuntimeException");
    }
    nabu_throw(obj);
    fprintf(stderr, "nabu: unhandled ArrayIndexOutOfBoundsException\n");
    abort();
}

/* A new array of a size below zero. */
void nabu_throw_negative_size(int32_t size) {
    char message[24];
    snprintf(message, sizeof message, "%d", (int) size);
    void *obj = nabu_new_exception("java/lang/NegativeArraySizeException", message);
    if (obj == NULL) {
        obj = nabu_str_mem(sizeof(nabu_object) + 2 * sizeof(void *));
        nabu_init_object_ex(obj, "java/lang/NegativeArraySizeException", "java/lang/RuntimeException");
    }
    nabu_throw(obj);
    fprintf(stderr, "nabu: unhandled NegativeArraySizeException\n");
    abort();
}

int nabu_is_jstring(const void *p) {
    return p != NULL && nabu_string_meta.type != NULL
            && ((const void *const *) p)[0] == nabu_string_meta.type;
}

static size_t nabu_utf8_put(char *out, uint32_t cp) {
    /* NUL is written as the two bytes C0 80 (modified UTF-8): a C string cannot hold it, and the decoder reads it back. */
    if (cp < 0x80 && cp != 0) { out[0] = (char) cp; return 1; }
    if (cp < 0x800) {
        out[0] = (char) (0xC0 | (cp >> 6));
        out[1] = (char) (0x80 | (cp & 0x3F));
        return 2;
    }
    if (cp < 0x10000) {
        out[0] = (char) (0xE0 | (cp >> 12));
        out[1] = (char) (0x80 | ((cp >> 6) & 0x3F));
        out[2] = (char) (0x80 | (cp & 0x3F));
        return 3;
    }
    out[0] = (char) (0xF0 | (cp >> 18));
    out[1] = (char) (0x80 | ((cp >> 12) & 0x3F));
    out[2] = (char) (0x80 | ((cp >> 6) & 0x3F));
    out[3] = (char) (0x80 | (cp & 0x3F));
    return 4;
}

const char *nabu_cstr(const void *p) {
    if (p == NULL) return "";
    if (!nabu_is_jstring(p)) return (const char *) p;

    const nabu_jstring *js = (const nabu_jstring *) p;
    if (js->value == NULL) return "";
    int32_t byte_len = *(const int32_t *) js->value;
    const unsigned char *data = (const unsigned char *) js->value + 8;
    if (byte_len < 0) byte_len = 0;

    /* Ruimste geval: elk LATIN1-byte wordt 2 bytes, elke UTF16-unit 3. */
    if (js->coder == 0) {
        /* all ASCII (the usual case): the bytes are the C string */
        int ascii = 1;
        for (int32_t i = 0; i < byte_len; i++) {
            if (data[i] == 0 || data[i] >= 0x80) { ascii = 0; break; }
        }
        if (ascii) {
            char *plain = (char *) nabu_str_data((size_t) byte_len + 1);
            memcpy(plain, data, (size_t) byte_len);
            plain[byte_len] = 0;
            return plain;
        }
    }
    char *out = (char *) nabu_str_data((size_t) byte_len * 2 + 1);
    size_t n = 0;
    if (js->coder == 0) {
        for (int32_t i = 0; i < byte_len; i++) n += nabu_utf8_put(out + n, data[i]);
    } else {
        int32_t units = byte_len / 2;
        for (int32_t i = 0; i < units; i++) {
            uint32_t cp = (uint32_t) data[2 * i] | ((uint32_t) data[2 * i + 1] << 8);
            if (cp >= 0xD800 && cp < 0xDC00 && i + 1 < units) {
                uint32_t lo = (uint32_t) data[2 * i + 2] | ((uint32_t) data[2 * i + 3] << 8);
                if (lo >= 0xDC00 && lo < 0xE000) {
                    cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                    i++;
                }
            }
            n += nabu_utf8_put(out + n, cp);
        }
    }
    out[n] = 0;
    return out;
}

/* The next code point of modified UTF-8 at in[*i]; advances *i. */
static uint32_t nabu_utf8_next(const unsigned char *in, size_t in_len, size_t *i) {
    uint32_t cp = in[*i];
    size_t extra = 0;
    if (cp >= 0xF0 && cp < 0xF8) { cp &= 0x07; extra = 3; }
    else if (cp >= 0xE0) { cp &= 0x0F; extra = 2; }
    else if (cp >= 0xC0) { cp &= 0x1F; extra = 1; }
    (*i)++;
    for (; extra > 0 && *i < in_len && (in[*i] & 0xC0) == 0x80; extra--, (*i)++) {
        cp = (cp << 6) | (in[*i] & 0x3F);
    }
    return cp;
}

static void *nabu_jstring_from_array(unsigned char *arr, int latin1) {
    nabu_jstring *js = (nabu_jstring *) nabu_str_mem(sizeof(nabu_jstring));
    js->header.type = nabu_string_meta.type;
    /* vtable/itable zitten in type_info, niet in de object-header */
    js->value = arr;
    js->coder = latin1 ? 0 : 1;
    return js;
}

static unsigned char *nabu_new_byte_array(size_t byte_len) {
    unsigned char *arr = (unsigned char *) nabu_str_data(8 + byte_len);
    ((int32_t *) arr)[0] = (int32_t) byte_len;
    if (nabu_byte_array_id < 0) nabu_byte_array_id = nabu_array_type_id("[B");
    ((int32_t *) arr)[1] = 1 | (nabu_byte_array_id << 8); /* byte[] */
    return arr;
}

/* ---- String.intern ----
 * One table of canonical Strings by text. It starts with the literals of the program: the backend lists their addresses in
 * a section of their own. The cells are in malloc memory, which the collector does not scan, and a String of the heap is
 * held weakly there, so interning does not keep a String alive. */
#if defined(_WIN32)
/* writable like the entries of the backend: sections of the same name with other flags are not put together */
static void *nabu_lits_first __attribute__((section("nlit$a"), used)) = NULL;
static void *nabu_lits_last __attribute__((section("nlit$z"), used)) = NULL;
#define NABU_LITS_BEGIN (&nabu_lits_first)
#define NABU_LITS_END (&nabu_lits_last)
#elif defined(__APPLE__)
extern void *const nabu_lits_begin[] __asm("section$start$__DATA$nabu_lits");
extern void *const nabu_lits_end[] __asm("section$end$__DATA$nabu_lits");
#define NABU_LITS_BEGIN nabu_lits_begin
#define NABU_LITS_END nabu_lits_end
#else
extern void *const __start_nabu_lits[] __attribute__((weak, visibility("hidden")));
extern void *const __stop_nabu_lits[] __attribute__((weak, visibility("hidden")));
#define NABU_LITS_BEGIN __start_nabu_lits
#define NABU_LITS_END __stop_nabu_lits
#endif

typedef struct nabu_interned {
    struct nabu_interned *next;
    void *string;               /* a weak slot (nabu_gc_weak_set), or a plain pointer to a literal */
    uint32_t hash;
} nabu_interned;

static pthread_mutex_t nabu_intern_lock = PTHREAD_MUTEX_INITIALIZER;
static nabu_interned **nabu_intern_table = NULL;
static size_t nabu_intern_size = 0, nabu_intern_count = 0;

static uint32_t nabu_intern_hash(const nabu_jstring *s) {
    const int32_t n = *(const int32_t *) s->value;
    const unsigned char *data = (const unsigned char *) s->value + 8;
    uint32_t h = 2166136261u ^ (uint32_t) s->coder;
    for (int32_t i = 0; i < n; i++) h = (h ^ data[i]) * 16777619u;
    return h;
}

static int nabu_intern_equal(const nabu_jstring *a, const nabu_jstring *b) {
    const int32_t n = *(const int32_t *) a->value;
    return a->coder == b->coder && n == *(const int32_t *) b->value
            && memcmp((const char *) a->value + 8, (const char *) b->value + 8, (size_t) n) == 0;
}

static void nabu_intern_grow(void) {
    const size_t size = nabu_intern_size == 0 ? 4096 : nabu_intern_size * 2;
    nabu_interned **table = (nabu_interned **) calloc(size, sizeof *table);
    if (table == NULL) { fprintf(stderr, "nabu: cannot allocate memory for the interned strings\n"); abort(); }
    for (size_t i = 0; i < nabu_intern_size; i++) {
        for (nabu_interned *e = nabu_intern_table[i], *next; e != NULL; e = next) {
            next = e->next;
            e->next = table[e->hash & (size - 1)];
            table[e->hash & (size - 1)] = e;      /* the cell stays where it is: its weak slot stays registered */
        }
    }
    free(nabu_intern_table);
    nabu_intern_table = table;
    nabu_intern_size = size;
}

/* The canonical String with the text of s: the one in the table, else s itself, which is then added. Under the lock. */
static void *nabu_intern_locked(void *s) {
    const uint32_t hash = nabu_intern_hash((const nabu_jstring *) s);
    if (nabu_intern_count >= nabu_intern_size) nabu_intern_grow();
    nabu_interned **link = &nabu_intern_table[hash & (nabu_intern_size - 1)];
    while (*link != NULL) {
        nabu_interned *e = *link;
        void *other = nabu_gc_weak_get(&e->string);
        if (other == NULL) {                      /* collected */
            *link = e->next;
            free(e);
            nabu_intern_count--;
            continue;
        }
        if (e->hash == hash && nabu_intern_equal((const nabu_jstring *) other, (const nabu_jstring *) s)) return other;
        link = &e->next;
    }
    nabu_interned *e = (nabu_interned *) malloc(sizeof *e);
    if (e == NULL) { fprintf(stderr, "nabu: cannot allocate memory for the interned strings\n"); abort(); }
    e->hash = hash;
    e->string = s;
    e->next = NULL;
#if defined(NABU_GC_BOEHM)
    /* an object of the nursery cannot be held weakly and may move: a copy in the heap of the collector is canonical */
    if ((uint64_t) (uintptr_t) s - nabu_nursery_lo < nabu_nursery_span) {
        const nabu_jstring *young = (const nabu_jstring *) s;
        const size_t size = ((const nabu_type_info *) young->header.type)->size;
        const size_t bytes = 8 + (size_t) *(const int32_t *) young->value;
        nabu_jstring *copy = (nabu_jstring *) nabu_gc_alloc(size);
        void *value = nabu_gc_alloc_atomic(bytes);
        memcpy(copy, young, size);
        memcpy(value, young->value, bytes);
        copy->value = value;
        e->string = s = copy;
    }
#endif
    nabu_gc_weak_set(&e->string, s);
    *link = e;
    nabu_intern_count++;
    return s;
}

void *nabu_string_intern(void *s) {
    if (!nabu_is_jstring(s)) return s;            /* String was not compiled: strings are C strings */
    pthread_mutex_lock(&nabu_intern_lock);
    if (nabu_intern_table == NULL) {
        nabu_intern_grow();
        for (void *const *p = NABU_LITS_BEGIN; p < NABU_LITS_END; p++) {
            if (*p != NULL) nabu_intern_locked(*p);
        }
    }
    void *result = nabu_intern_locked(s);
    pthread_mutex_unlock(&nabu_intern_lock);
    return result;
}

void *nabu_jstring_new(const char *utf8) {
    if (utf8 == NULL) utf8 = "";
    size_t in_len = strlen(utf8);
    if (nabu_string_meta.type == NULL) {
        char *copy = (char *) nabu_str_mem(in_len + 1);
        memcpy(copy, utf8, in_len + 1);
        return copy;
    }
    const unsigned char *in = (const unsigned char *) utf8;

    /* all ASCII (and no NUL): the bytes are the LATIN1 value */
    size_t k = 0;
    while (k < in_len && in[k] < 0x80) k++;
    if (k == in_len) {
        unsigned char *arr = nabu_new_byte_array(in_len);
        memcpy(arr + 8, in, in_len);
        return nabu_jstring_from_array(arr, 1);
    }

    /* pass 1: the number of code points and UTF-16 units, and whether everything fits LATIN1 */
    size_t count = 0;
    int latin1 = 1;
    size_t utf16_units = 0;
    for (size_t i = 0; i < in_len;) {
        uint32_t cp = nabu_utf8_next(in, in_len, &i);
        if (cp > 0xFF) latin1 = 0;
        utf16_units += cp >= 0x10000 ? 2 : 1;
        count++;
    }
    size_t byte_len = latin1 ? count : utf16_units * 2;
    unsigned char *arr = nabu_new_byte_array(byte_len);
    unsigned char *data = arr + 8;
    /* pass 2 */
    size_t o = 0;
    for (size_t i = 0; i < in_len;) {
        uint32_t cp = nabu_utf8_next(in, in_len, &i);
        if (latin1) {
            data[o++] = (unsigned char) cp;
        } else if (cp >= 0x10000) {
            cp -= 0x10000;
            uint32_t hi = 0xD800 + (cp >> 10);
            uint32_t lo = 0xDC00 + (cp & 0x3FF);
            data[o++] = (unsigned char) (hi & 0xFF); data[o++] = (unsigned char) (hi >> 8);
            data[o++] = (unsigned char) (lo & 0xFF); data[o++] = (unsigned char) (lo >> 8);
        } else {
            data[o++] = (unsigned char) (cp & 0xFF); data[o++] = (unsigned char) (cp >> 8);
        }
    }
    return nabu_jstring_from_array(arr, latin1);
}

char *nabu_concat(const char *a, const char *b) {
    /* Two String objects with LATIN1 or UTF16 contents (or null): join the arrays, no conversion in between. */
    if (nabu_string_meta.type != NULL && (a == NULL || nabu_is_jstring(a)) && (b == NULL || nabu_is_jstring(b))) {
        static const unsigned char null_bytes[4] = {'n', 'u', 'l', 'l'};
        const nabu_jstring *ja = (const nabu_jstring *) a;
        const nabu_jstring *jb = (const nabu_jstring *) b;
        const unsigned char *da = null_bytes, *db = null_bytes;
        size_t la = 4, lb = 4;
        int ca = 0, cb = 0;
        if (ja != NULL && ja->value != NULL) {
            la = (size_t) *(const int32_t *) ja->value; da = (const unsigned char *) ja->value + 8; ca = ja->coder;
        } else if (ja != NULL) { la = 0; }
        if (jb != NULL && jb->value != NULL) {
            lb = (size_t) *(const int32_t *) jb->value; db = (const unsigned char *) jb->value + 8; cb = jb->coder;
        } else if (jb != NULL) { lb = 0; }
        const int latin1 = ca == 0 && cb == 0;
        unsigned char *arr;
        if (latin1) {
            arr = nabu_new_byte_array(la + lb);
            memcpy(arr + 8, da, la);
            memcpy(arr + 8 + la, db, lb);
        } else {
            const size_t ua = ca == 0 ? la : la / 2, ub = cb == 0 ? lb : lb / 2;
            arr = nabu_new_byte_array((ua + ub) * 2);
            unsigned char *out = arr + 8;
            if (ca == 0) { for (size_t i = 0; i < ua; i++) { out[2 * i] = da[i]; out[2 * i + 1] = 0; } }
            else memcpy(out, da, ua * 2);
            out += ua * 2;
            if (cb == 0) { for (size_t i = 0; i < ub; i++) { out[2 * i] = db[i]; out[2 * i + 1] = 0; } }
            else memcpy(out, db, ub * 2);
        }
        return (char *) nabu_jstring_from_array(arr, latin1);
    }
    /* Java: een null-operand in een string-concat wordt "null". */
    a = a == NULL ? "null" : nabu_cstr(a);
    b = b == NULL ? "null" : nabu_cstr(b);
    if (nabu_string_meta.type != NULL) {
        size_t la = strlen(a);
        size_t lb = strlen(b);
        char *joined = (char *) nabu_str_mem(la + lb + 1);
        memcpy(joined, a, la);
        memcpy(joined + la, b, lb + 1);
        return (char *) nabu_jstring_new(joined);
    }

    size_t la = strlen(a);
    size_t lb = strlen(b);

    char *out = malloc(la + lb + 1);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for concat\n");
        abort();
    }

    memcpy(out, a, la);
    memcpy(out + la, b, lb + 1);
    return out;
}

/* Java-semantiek: "" + int levert de decimale representatie, zonder teken voor
 * positieve getallen. snprintf in de C11-buffer is de kortste vorm; de runtime
 * ondersteunt ook oudere MSVC, dus val terug op een eigen buffer. */
char *nabu_int_to_string(int32_t value) {
    char buf[16];
    int n = snprintf(buf, sizeof(buf), "%d", value);
    if (n < 0) n = 0;
    char *out = malloc((size_t) n + 1);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for int->string\n");
        abort();
    }
    memcpy(out, buf, (size_t) n + 1);
    return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new(out) : out;
}

/* "" + c: the one character, in the UTF-8 that the runtime keeps strings in. */
char *nabu_char_to_string(int32_t value) {
    unsigned c = (unsigned) value & 0xFFFFu;
    char *out = malloc(4);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for char->string\n");
        abort();
    }
    out[nabu_utf8_put(out, c)] = '\0';      /* the character 0 as well: a C string cannot hold it as one byte */
    return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new(out) : out;
}

char *nabu_long_to_string(int64_t value) {
    char buf[24];
    int n = snprintf(buf, sizeof(buf), "%lld", (long long) value);
    if (n < 0) n = 0;
    char *out = malloc((size_t) n + 1);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for long->string\n");
        abort();
    }
    memcpy(out, buf, (size_t) n + 1);
    return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new(out) : out;
}

/* Java-semantiek van Double.toString: altijd een decimaalteken of exponent, en
 * NaN/Infinity met een hoofdletter. %g levert "1" voor 1.0, dus daarachter een
 * ".0" toevoegen. */
/* Double.toString / Float.toString: the shortest digits that read back as the same value, in plain notation for
 * 1e-3 <= |v| < 1e7 and as computerized scientific notation ("1.0E10") otherwise. */
static void nabu_java_fp(char *out, size_t cap, double v, int is_float) {
    if (v != v) { snprintf(out, cap, "NaN"); return; }
    if (v > 1.7976931348623157e308) { snprintf(out, cap, "Infinity"); return; }
    if (v < -1.7976931348623157e308) { snprintf(out, cap, "-Infinity"); return; }
    if (v == 0) { snprintf(out, cap, signbit(v) ? "-0.0" : "0.0"); return; }
    char sci[48];
    /* two digits at least, as Java: the smallest double is 4.9E-324, although 5E-324 reads back as the same value */
    for (int prec = 1; prec <= 17; prec++) {
        snprintf(sci, sizeof sci, "%.*e", prec, v);
        if (is_float ? strtof(sci, NULL) == (float) v : strtod(sci, NULL) == v) break;
    }
    /* sci is [-]d[.ddd]e[+-]xx */
    const char *p = sci;
    int negative = 0;
    if (*p == '-') { negative = 1; p++; }
    char digits[24];
    int nd = 0;
    while (*p && *p != 'e') {
        if (*p != '.' && nd < 20) digits[nd++] = *p;
        p++;
    }
    int exp10 = (*p == 'e') ? atoi(p + 1) : 0;
    while (nd > 1 && digits[nd - 1] == '0') nd--;
    digits[nd] = 0;
    char *o = out;
    size_t left = cap;
    #define NABU_PUT(c) do { if (left > 1) { *o++ = (c); left--; } } while (0)
    if (negative) NABU_PUT('-');
    if (exp10 >= -3 && exp10 < 7) {
        if (exp10 >= 0) {
            for (int k = 0; k <= exp10; k++) NABU_PUT(k < nd ? digits[k] : '0');
            NABU_PUT('.');
            if (nd > exp10 + 1) { for (int k = exp10 + 1; k < nd; k++) NABU_PUT(digits[k]); }
            else NABU_PUT('0');
        } else {
            NABU_PUT('0'); NABU_PUT('.');
            for (int k = 0; k < -exp10 - 1; k++) NABU_PUT('0');
            for (int k = 0; k < nd; k++) NABU_PUT(digits[k]);
        }
    } else {
        NABU_PUT(digits[0]); NABU_PUT('.');
        if (nd > 1) { for (int k = 1; k < nd; k++) NABU_PUT(digits[k]); }
        else NABU_PUT('0');
        NABU_PUT('E');
        char e[16];
        snprintf(e, sizeof e, "%d", exp10);
        for (const char *q = e; *q; q++) NABU_PUT(*q);
    }
    #undef NABU_PUT
    *o = 0;
}

static char *nabu_fp_result(const char *buf) {
    size_t len = strlen(buf);
    char *out = malloc(len + 1);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for double->string\n");
        abort();
    }
    memcpy(out, buf, len + 1);
    return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new(out) : out;
}

char *nabu_double_to_string(double value) {
    char buf[48];
    nabu_java_fp(buf, sizeof buf, value, 0);
    return nabu_fp_result(buf);
}

char *nabu_float_to_string(float value) {
    char buf[48];
    nabu_java_fp(buf, sizeof buf, (double) value, 1);
    return nabu_fp_result(buf);
}

char *nabu_bool_to_string(int32_t value) {
    const char *text = value ? "true" : "false";
    size_t len = strlen(text);
    char *out = malloc(len + 1);
    if (out == NULL) {
        fprintf(stderr, "nabu: cannot allocate memory for bool->string\n");
        abort();
    }
    memcpy(out, text, len + 1);
    return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new(out) : out;
}

/* Gecompileerde wrapper-valueOf's per soort (zie nabu_set_box_fn). */
static void *nabu_box_fns[8];

void nabu_set_box_fn(int32_t kind, void *fn) {
    if (kind >= 0 && kind < 8) nabu_box_fns[kind] = fn;
}

void *nabu_box_fn(int32_t kind) {
    return kind >= 0 && kind < 8 ? nabu_box_fns[kind] : NULL;
}

/* Vtable-slot van Object.toString (zie nabu_set_object_tostring_slot). */
static int32_t nabu_tostring_slot = -1;

void nabu_set_object_tostring_slot(int32_t slot) {
    nabu_tostring_slot = slot;
}

/* Java-semantiek van String.valueOf(Object) voor een object-operand in een
 * string-concat ("" + set): "null" of de virtuele toString() van het object.
 * Een String (of een kale C-string uit de runtime) gaat ongewijzigd door. */
char *nabu_object_to_string(void *obj) {
    if (obj == NULL) {
        return nabu_string_meta.type != NULL ? (char *) nabu_jstring_new("null") : (char *) "null";
    }
    if (nabu_is_jstring(obj) || nabu_tostring_slot < 0) {
        return (char *) obj;
    }
    const nabu_type_info *ti = (const nabu_type_info *) ((nabu_object *) obj)->type;
    if (ti == NULL) return (char *) obj;
    void **vtable = ti->vtable;
    if (vtable == NULL || vtable[nabu_tostring_slot] == NULL) {
        return (char *) obj;
    }
    void *(*to_string)(void *) = (void *(*)(void *)) vtable[nabu_tostring_slot];
    void *result = to_string(obj);
    return result != NULL ? (char *) result : nabu_object_to_string(NULL);
}

/*
 * Threads. Compiled code and the runtime are not thread safe, so threads run one at a time: a global lock (the
 * GIL) is held by the running thread and handed over only where a thread blocks (sleep, join, wait, park, a
 * contended monitor, yield) or ends. A thread that spins on a variable without calling one of those never gives
 * the others a turn. The lock is a ticket lock, so waiting threads run in the order they asked. Until the first
 * Thread.start nothing is locked and these functions do next to nothing.
 */
static pthread_mutex_t nabu_gil_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t nabu_gil_turn = PTHREAD_COND_INITIALIZER;
static pthread_cond_t nabu_gil_event = PTHREAD_COND_INITIALIZER;
static unsigned long nabu_gil_next = 0;
static unsigned long nabu_gil_serving = 0;
static unsigned long nabu_gil_events = 0;
volatile int nabu_threads_active = 0;
volatile int nabu_parallel = 0;
volatile int nabu_monitor_waiters = 0;
/* Where the running thread tells what it waits for, see nabu_wait_mark. */
NABU_TLS_VAR(volatile int *, nabu_wait_slot, NULL)
#define nabu_wait_slot NABU_TLS(nabu_wait_slot)

void nabu_set_wait_slot(volatile int *slot) { nabu_wait_slot = slot; }
void nabu_wait_mark(int state) { if (nabu_wait_slot != NULL) *nabu_wait_slot = state; }

/* The id of the running thread, in the header of the object whose monitor it holds. The main thread is 1. */
NABU_TLS_VAR(int, nabu_thread_id, 1)
#define nabu_thread_id NABU_TLS(nabu_thread_id)

int nabu_current_thread_id(void) { return nabu_thread_id; }
void nabu_set_current_thread_id(int id) { nabu_thread_id = id; }

int nabu_clinit_begin(volatile int32_t *state) {
    const int32_t marker = (nabu_thread_id << 1) | 1;
    struct timespec began;
    clock_gettime(CLOCK_REALTIME, &began);
    nabu_waiter *waiter = NULL;
    int result;
    for (;;) {
        const unsigned long ticket = waiter != NULL ? nabu_waiter_ticket(waiter) : 0;
        int32_t seen = __atomic_load_n(state, __ATOMIC_ACQUIRE);
        if (seen == 2 || seen == marker) { result = 0; break; }
        if (seen == 0) {
            int32_t expected = 0;
            if (__atomic_compare_exchange_n(state, &expected, marker, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
                result = 1;
                break;
            }
            continue;
        }
        /* another thread is initializing the class: wait for it. An initializer that threw never finishes, so
         * after a long wait carry on as the old code did (the class stays half initialized). */
        struct timespec now;
        clock_gettime(CLOCK_REALTIME, &now);
        if ((now.tv_sec - began.tv_sec) * 1000L + (now.tv_nsec - began.tv_nsec) / 1000000L > 10000) { result = 0; break; }
        if (waiter == NULL) {
            /* in the queue of the class before the next look at its state */
            waiter = nabu_waiter_self();
            nabu_keyq_add((const void *) state, waiter);
            continue;
        }
        if (nabu_threads_active) {
            nabu_waiter_wait(waiter, ticket, 100);
        }
    }
    if (waiter != NULL) nabu_keyq_remove((const void *) state, waiter);
    return result;
}

void nabu_clinit_end(volatile int32_t *state) {
    __atomic_store_n(state, 2, __ATOMIC_SEQ_CST);
    nabu_keyq_wake((const void *) state);
}

/* Waits for the turn, with the mutex held. */
static void nabu_gil_take_turn(void) {
    unsigned long ticket = nabu_gil_next++;
    while (nabu_gil_serving != ticket) {
        pthread_cond_wait(&nabu_gil_turn, &nabu_gil_mutex);
    }
}

/* The interpreter keeps the lock of its tables while a native runs; a native that blocks gives it up (see nabu_gil_release). */
void (*nabu_gil_hook_release)(void) = NULL;
void (*nabu_gil_hook_acquire)(void) = NULL;

void nabu_gil_acquire(void) {
    if (nabu_parallel) { if (nabu_gil_hook_acquire != NULL) nabu_gil_hook_acquire(); return; }
    pthread_mutex_lock(&nabu_gil_mutex);
    nabu_gil_take_turn();
    pthread_mutex_unlock(&nabu_gil_mutex);
}

void nabu_gil_release(void) {
    if (nabu_parallel) { if (nabu_gil_hook_release != NULL) nabu_gil_hook_release(); return; }
    pthread_mutex_lock(&nabu_gil_mutex);
    nabu_gil_serving++;
    pthread_cond_broadcast(&nabu_gil_turn);
    pthread_mutex_unlock(&nabu_gil_mutex);
}

/* Non-zero when another thread waits for its turn. */
int nabu_gil_contended(void) {
    return __atomic_load_n(&nabu_gil_next, __ATOMIC_RELAXED) - __atomic_load_n(&nabu_gil_serving, __ATOMIC_RELAXED) > 1;
}

/* Lets the other threads run, and waits for the next turn. */
void nabu_gil_yield(void) {
    if (!nabu_threads_active) return;
    if (nabu_parallel) { sched_yield(); return; }
    pthread_mutex_lock(&nabu_gil_mutex);
    nabu_gil_serving++;
    pthread_cond_broadcast(&nabu_gil_turn);
    nabu_gil_take_turn();
    pthread_mutex_unlock(&nabu_gil_mutex);
}

/* Wakes the threads in nabu_gil_wait: something they may be waiting for has changed. */
void nabu_gil_signal(void) {
    /* in parallel mode every wake-up is aimed at a thread (nabu_waiter_wake, nabu_keyq_wake) */
    if (!nabu_threads_active || nabu_parallel) return;
    pthread_mutex_lock(&nabu_gil_mutex);
    nabu_gil_events++;
    pthread_cond_broadcast(&nabu_gil_event);
    pthread_mutex_unlock(&nabu_gil_mutex);
}

unsigned long nabu_gil_ticket(void) {
    return __atomic_load_n(&nabu_gil_events, __ATOMIC_SEQ_CST);
}

struct nabu_waiter {
    pthread_mutex_t mutex;
    pthread_cond_t wake;
    unsigned long seq;
    int sleeping;
};

NABU_TLS_VAR(nabu_waiter *, nabu_self_waiter, NULL)
#define nabu_self_waiter NABU_TLS(nabu_self_waiter)

/* Never freed: another thread may still try to wake the waiter of a thread that has ended. */
nabu_waiter *nabu_waiter_self(void) {
    if (nabu_self_waiter == NULL) {
        nabu_waiter *waiter = (nabu_waiter *) calloc(1, sizeof *waiter);
        pthread_mutex_init(&waiter->mutex, NULL);
        pthread_cond_init(&waiter->wake, NULL);
        nabu_self_waiter = waiter;
    }
    return nabu_self_waiter;
}

static nabu_wake_hook_fn nabu_wake_hook = NULL;

void nabu_set_wake_hook(nabu_wake_hook_fn hook) { nabu_wake_hook = hook; }

unsigned long nabu_waiter_ticket(nabu_waiter *waiter) {
    return nabu_parallel ? __atomic_load_n(&waiter->seq, __ATOMIC_SEQ_CST) : nabu_gil_ticket();
}

/* A wait of at most this long at a time as a safety net; every wake-up is targeted, so a thread that waits does not wake for nothing. */
#define NABU_WAITER_SPAN_MS 1000

/* NABU_TRACE_PARK=1: says when a wait ends only because of the safety net, and whether a wake-up had been sent. */
static void nabu_trace_safety_net(int woken) {
    static int on = -1;
    if (on < 0) { const char *v = getenv("NABU_TRACE_PARK"); on = v != NULL && v[0] == '1'; }
    if (on) fprintf(stderr, "HANG park: safety net of %d ms, %s\n", NABU_WAITER_SPAN_MS,
                    woken ? "a wake-up was sent and missed" : "no wake-up was sent");
}

int nabu_waiter_wait(nabu_waiter *waiter, unsigned long ticket, int64_t timeout_ms) {
    if (!nabu_threads_active) return 1;
    if (!nabu_parallel) {
        const int timed_out = nabu_gil_wait(timeout_ms);
        if (nabu_wake_hook != NULL) nabu_wake_hook();
        return timed_out;
    }
    if (timeout_ms == 0) return 1;
    const int bounded = timeout_ms > 0 && timeout_ms <= NABU_WAITER_SPAN_MS;
    const int64_t span = bounded ? timeout_ms : NABU_WAITER_SPAN_MS;
    struct timespec deadline;
    clock_gettime(CLOCK_REALTIME, &deadline);
    deadline.tv_sec += (time_t)(span / 1000);
    deadline.tv_nsec += (long)(span % 1000) * 1000000L;
    if (deadline.tv_nsec >= 1000000000L) { deadline.tv_sec++; deadline.tv_nsec -= 1000000000L; }
    int timed_out = 0;
    pthread_mutex_lock(&waiter->mutex);
    /* sleeping first, then the look at the counter: the waker raises the counter first and then looks at sleeping */
    __atomic_store_n(&waiter->sleeping, 1, __ATOMIC_SEQ_CST);
    while (__atomic_load_n(&waiter->seq, __ATOMIC_SEQ_CST) == ticket && !timed_out) {
        if (pthread_cond_timedwait(&waiter->wake, &waiter->mutex, &deadline) != 0) timed_out = 1;
    }
    __atomic_store_n(&waiter->sleeping, 0, __ATOMIC_SEQ_CST);
    pthread_mutex_unlock(&waiter->mutex);
    if (timed_out && !bounded) nabu_trace_safety_net(__atomic_load_n(&waiter->seq, __ATOMIC_SEQ_CST) != ticket);
    if (nabu_wake_hook != NULL) nabu_wake_hook();
    return timed_out && bounded;
}

void nabu_waiter_wake(nabu_waiter *waiter) {
    if (!nabu_parallel) {
        nabu_gil_signal();
        return;
    }
    if (waiter == NULL) return;
    __atomic_add_fetch(&waiter->seq, 1, __ATOMIC_SEQ_CST);
    if (__atomic_load_n(&waiter->sleeping, __ATOMIC_SEQ_CST)) {
        pthread_mutex_lock(&waiter->mutex);
        pthread_cond_signal(&waiter->wake);
        pthread_mutex_unlock(&waiter->mutex);
    }
}

/* The queues of the keys: the waiters of a monitor, of a class initializer. */
#define NABU_KEYQ_BUCKETS 256

/* collector memory that is a root: an entry holds the monitor and the virtual thread that waits for it, which nothing else
 * may refer to */
#define NABU_KEYQ_ALLOC(n) nabu_gc_alloc_pinned(n)
#define NABU_KEYQ_FREE(p) nabu_gc_free(p)

typedef struct nabu_keyq_entry {
    const void *key;
    nabu_waiter *waiter;
    void *vthread; /* instead of a waiter: a virtual thread that is parked until it is unparked */
    struct nabu_keyq_entry *next;
} nabu_keyq_entry;

static pthread_mutex_t nabu_keyq_locks[NABU_KEYQ_BUCKETS];
static nabu_keyq_entry *nabu_keyq_heads[NABU_KEYQ_BUCKETS];
static nabu_keyq_entry *nabu_keyq_tails[NABU_KEYQ_BUCKETS];
static pthread_once_t nabu_keyq_once = PTHREAD_ONCE_INIT;

static void nabu_keyq_init(void) {
    for (int i = 0; i < NABU_KEYQ_BUCKETS; i++) pthread_mutex_init(&nabu_keyq_locks[i], NULL);
}

static unsigned nabu_keyq_bucket(const void *key) {
    return (unsigned) (((uintptr_t) key >> 4) * 2654435761u) % NABU_KEYQ_BUCKETS;
}

static void nabu_keyq_add_entry(const void *key, nabu_waiter *waiter, void *vthread) {
    if (!nabu_parallel) return;
    pthread_once(&nabu_keyq_once, nabu_keyq_init);
    nabu_keyq_entry *entry = (nabu_keyq_entry *) NABU_KEYQ_ALLOC(sizeof *entry);
    entry->key = key;
    entry->waiter = waiter;
    entry->vthread = vthread;
    const unsigned bucket = nabu_keyq_bucket(key);
    entry->next = NULL;
    pthread_mutex_lock(&nabu_keyq_locks[bucket]);
    /* at the end: the one that waits longest is woken first */
    if (nabu_keyq_tails[bucket] != NULL) nabu_keyq_tails[bucket]->next = entry; else nabu_keyq_heads[bucket] = entry;
    nabu_keyq_tails[bucket] = entry;
    pthread_mutex_unlock(&nabu_keyq_locks[bucket]);
}

void nabu_keyq_add(const void *key, nabu_waiter *waiter) { nabu_keyq_add_entry(key, waiter, NULL); }

static void nabu_keyq_remove_entry(const void *key, nabu_waiter *waiter, void *vthread) {
    if (!nabu_parallel) return;
    pthread_once(&nabu_keyq_once, nabu_keyq_init);
    const unsigned bucket = nabu_keyq_bucket(key);
    pthread_mutex_lock(&nabu_keyq_locks[bucket]);
    nabu_keyq_entry *previous = NULL;
    for (nabu_keyq_entry *entry = nabu_keyq_heads[bucket]; entry != NULL; previous = entry, entry = entry->next) {
        if (entry->key == key && entry->waiter == waiter && entry->vthread == vthread) {
            if (previous != NULL) previous->next = entry->next; else nabu_keyq_heads[bucket] = entry->next;
            if (nabu_keyq_tails[bucket] == entry) nabu_keyq_tails[bucket] = previous;
            NABU_KEYQ_FREE(entry);
            break;
        }
    }
    pthread_mutex_unlock(&nabu_keyq_locks[bucket]);
}

void nabu_keyq_remove(const void *key, nabu_waiter *waiter) { nabu_keyq_remove_entry(key, waiter, NULL); }

/* Set by the class library: how a virtual thread that waits for a monitor is parked and unparked. */
static void *(*nabu_monitor_current_vthread_fn)(void) = NULL;
static void (*nabu_monitor_park_fn)(void) = NULL;
static void (*nabu_monitor_unpark_fn)(void *) = NULL;

void nabu_keyq_wake_one(const void *key) {
    if (!nabu_parallel) {
        nabu_gil_signal();
        return;
    }
    pthread_once(&nabu_keyq_once, nabu_keyq_init);
    const unsigned bucket = nabu_keyq_bucket(key);
    void *vthread = NULL;
    pthread_mutex_lock(&nabu_keyq_locks[bucket]);
    for (nabu_keyq_entry *entry = nabu_keyq_heads[bucket]; entry != NULL; entry = entry->next) {
        if (entry->key == key) {
            if (entry->vthread != NULL) vthread = entry->vthread; else nabu_waiter_wake(entry->waiter);
            break;
        }
    }
    pthread_mutex_unlock(&nabu_keyq_locks[bucket]);
    /* outside of the lock: the unpark runs Java code */
    if (vthread != NULL && nabu_monitor_unpark_fn != NULL) nabu_monitor_unpark_fn(vthread);
}

void nabu_keyq_wake(const void *key) {
    if (!nabu_parallel) {
        nabu_gil_signal();
        return;
    }
    pthread_once(&nabu_keyq_once, nabu_keyq_init);
    const unsigned bucket = nabu_keyq_bucket(key);
    pthread_mutex_lock(&nabu_keyq_locks[bucket]);
    for (nabu_keyq_entry *entry = nabu_keyq_heads[bucket]; entry != NULL; entry = entry->next) {
        if (entry->key == key) nabu_waiter_wake(entry->waiter);
    }
    pthread_mutex_unlock(&nabu_keyq_locks[bucket]);
}

/*
 * Gives up the lock until nabu_gil_signal is called or the time (milliseconds, negative: no limit) has passed,
 * then waits for the turn. Returns 1 when the time passed. A signal can be for another waiter, so callers check
 * what they wait for and call again. The signal cannot be missed: the signalling thread holds the lock, and this
 * thread reads the counter before it gives the lock up.
 */
int nabu_gil_wait(int64_t timeout_ms) {
    if (!nabu_threads_active) return 1;
    struct timespec deadline;
    if (timeout_ms >= 0) {
        clock_gettime(CLOCK_REALTIME, &deadline);
        deadline.tv_sec += (time_t)(timeout_ms / 1000);
        deadline.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
        if (deadline.tv_nsec >= 1000000000L) { deadline.tv_sec++; deadline.tv_nsec -= 1000000000L; }
    }
    int timed_out = 0;
    pthread_mutex_lock(&nabu_gil_mutex);
    unsigned long seen = nabu_gil_events;
    nabu_gil_serving++;
    pthread_cond_broadcast(&nabu_gil_turn);
    while (nabu_gil_events == seen && !timed_out) {
        if (timeout_ms < 0) {
            pthread_cond_wait(&nabu_gil_event, &nabu_gil_mutex);
        } else if (pthread_cond_timedwait(&nabu_gil_event, &nabu_gil_mutex, &deadline) != 0) {
            timed_out = 1;
        }
    }
    nabu_gil_take_turn();
    pthread_mutex_unlock(&nabu_gil_mutex);
    return timed_out;
}

/*
 * A read of a volatile field. A thread that reads the same one over and over, and keeps getting the same value, is
 * waiting for another thread to change it, and only gets a turn when it gives its own up. A counter that is read
 * in a hot loop changes every time, so it is no spin. The state is one thread-local struct: every thread-local
 * variable costs a lookup, and this runs on every volatile read of the class library.
 */
struct nabu_spin_state {
    const void *address;
    uint64_t value;
    unsigned count;
};
NABU_TLS_VAR(struct nabu_spin_state, nabu_spin_st, {0})
#define nabu_spin_st NABU_TLS(nabu_spin_st)

/* 1 when the threads take turns (NABU_GIL=1): only then a thread that spins has to give its turn away. Threads that
 * run in parallel are scheduled by the operating system, and a thread that wants the stack of another gets it at the
 * next loop jump (nabu_safepoint_request), so compiled code skips the hint while this is 0. */
volatile int nabu_spin_hints = 0;

void nabu_spin_hint_value(const void *address, uint64_t value) {
    if (!nabu_threads_active) return;
    struct nabu_spin_state *s = &nabu_spin_st;
    if (address != s->address || value != s->value) {
        s->address = address;
        s->value = value;
        s->count = 0;
    } else if (++s->count >= 200) {
        s->count = 0;
        if (nabu_wake_hook != NULL) nabu_wake_hook();
        nabu_gil_yield();
    }
}

/* The same without the value (the runtime itself polls a flag of its own). */
void nabu_spin_hint(const void *address) {
    nabu_spin_hint_value(address, 0);
}

/* Compiled loops look at nabu_safepoint_request on every jump back; while it is not 0 (another thread wants
 * the stack of a thread that never waits) they call nabu_safepoint_poll, where the wake hook gives the stack. */
volatile int nabu_safepoint_request = 0;

void nabu_safepoint_poll(void) {
    if (nabu_wake_hook != NULL) nabu_wake_hook();
}

/* -------------------------------------------------------
 * Monitor (synchronized): guarded by the GIL
 * ------------------------------------------------------- */

/* The monitors the running thread holds (counting re-entries). A continuation that holds one cannot yield: the
 * monitor belongs to the thread, not to the stack of the continuation. */
NABU_TLS_VAR(int, nabu_held_monitor_count, 0)
#define nabu_held_monitor_count NABU_TLS(nabu_held_monitor_count)

int nabu_held_monitors(void) { return nabu_held_monitor_count; }

/* A continuation that yields takes the monitors it holds with it (their owner is the virtual thread, not the
 * carrier), so the count of the carrier is set back and, when it runs again, raised on another carrier. */
void nabu_set_held_monitors(int count) { nabu_held_monitor_count = count; }

/* Set by the class library when virtual threads run on continuations. A virtual thread that cannot get a monitor
 * must not keep its carrier (the owner may be a virtual thread that needs one to go on): it queues up with the
 * waiters of the monitor and parks, which unmounts it, until the release of the monitor unparks it. */
void nabu_set_monitor_virtual_fns(void *(*current)(void), void (*park)(void), void (*unpark)(void *)) {
    nabu_monitor_current_vthread_fn = current;
    nabu_monitor_park_fn = park;
    nabu_monitor_unpark_fn = unpark;
}

/* An array has no object header (length and element-size word, then the elements), so the lock word and the count of its
 * monitor cannot live in it: they would overwrite its elements, or lie behind a zero-length array. The monitor of an array
 * is one of a fixed number of monitors, chosen by the address of the array. Arrays that share one only share the lock:
 * what a thread does under the monitor of one array is also exclusive of the other (a wait on it can wake for the other:
 * a wait may wake without a notify). */
#define NABU_ARRAY_MONITORS 4096
static nabu_object nabu_array_monitors[NABU_ARRAY_MONITORS];

/* An array: a length, an element size of 1, 2, 4 or 8 and the id of an array type (which is a small number, where the
 * first word of an object is a pointer to its type: its upper half is no id). */
static inline int nabu_is_array_word(const void *obj) {
    const int32_t *w = (const int32_t *)obj;
    const int32_t size = w[1] & 0xff;
    if (w[0] < 0 || !(size == 1 || size == 2 || size == 4 || size == 8)) return 0;
    const uint32_t id = (uint32_t)w[1] >> 8;
    return id > 0 && id < (uint32_t)nabu_array_type_count + (uint32_t)nabu_dyn_array_count;
}

/* The object whose lock word and count are the monitor of obj: obj itself, or for an array the monitor of its group. The
 * key of the queue of a monitor is the result too. A monitor passes through unchanged. */
void *nabu_monitor_object(void *obj) {
    if (obj == NULL || !nabu_is_array_word(obj)) return obj;
    return &nabu_array_monitors[(unsigned)(((uintptr_t)obj >> 4) * 2654435761u) % NABU_ARRAY_MONITORS];
}

/* Object.wait: gives up the monitor completely, returns how many times the thread held it. */
int nabu_monitor_release_all(void *obj) {
    obj = nabu_monitor_object(obj);
    nabu_object *header = (nabu_object *)obj;
    const int depth = header->monitor_count;
    header->monitor_count = 0;
    __atomic_store_n(&header->thread_id, 0, __ATOMIC_SEQ_CST);
    nabu_held_monitor_count -= depth;
    if (nabu_parallel) {
        if (__atomic_load_n(&nabu_monitor_waiters, __ATOMIC_SEQ_CST) > 0) nabu_keyq_wake_one(obj);
    } else {
        nabu_gil_signal();
    }
    return depth;
}

/* Gets the monitor back, as many times as it was held. */
void nabu_monitor_acquire_n(void *obj, int depth) {
    obj = nabu_monitor_object(obj);
    nabu_monitorenter(obj);
    ((nabu_object *)obj)->monitor_count = depth;
    nabu_held_monitor_count += depth - 1;
}

void nabu_monitorenter(void *obj) {
    if (obj == NULL) {
        /* synchronized (null) throws a NullPointerException; nothing was entered. */
        nabu_throw_npe("monitorenter", NULL);
    }
    nabu_held_monitor_count++;
    obj = nabu_monitor_object(obj);
    nabu_object *header = (nabu_object *)obj;
    const int me = nabu_thread_id;
    if (nabu_parallel) {
        /* thread_id is the lock word: 0 free, else the owner; only the owner touches monitor_count */
        if (header->thread_id != me) {
            int free_word = 0;
            if (!__atomic_compare_exchange_n(&header->thread_id, &free_word, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                void *vthread = nabu_monitor_current_vthread_fn != NULL ? nabu_monitor_current_vthread_fn() : NULL;
                if (vthread != NULL) {
                    nabu_keyq_add_entry(obj, NULL, vthread);
                    __atomic_add_fetch(&nabu_monitor_waiters, 1, __ATOMIC_SEQ_CST);
                    for (;;) {
                        free_word = 0;
                        if (__atomic_compare_exchange_n(&header->thread_id, &free_word, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                            break;
                        }
                        nabu_monitor_park_fn();
                    }
                    __atomic_sub_fetch(&nabu_monitor_waiters, 1, __ATOMIC_SEQ_CST);
                    nabu_keyq_remove_entry(obj, NULL, vthread);
                } else {
                    nabu_wait_mark(3);
                    nabu_waiter *waiter = nabu_waiter_self();
                    nabu_keyq_add(obj, waiter);
                    __atomic_add_fetch(&nabu_monitor_waiters, 1, __ATOMIC_SEQ_CST);
                    for (;;) {
                        const unsigned long ticket = nabu_waiter_ticket(waiter);
                        free_word = 0;
                        if (__atomic_compare_exchange_n(&header->thread_id, &free_word, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
                            break;
                        }
                        nabu_waiter_wait(waiter, ticket, -1);
                    }
                    __atomic_sub_fetch(&nabu_monitor_waiters, 1, __ATOMIC_SEQ_CST);
                    nabu_keyq_remove(obj, waiter);
                    nabu_wait_mark(0);
                }
            }
            header->monitor_count = 1;
        } else {
            header->monitor_count++;
        }
        return;
    }
    if (header->monitor_count > 0 && header->thread_id != me) {
        nabu_wait_mark(3);
        while (header->monitor_count > 0 && header->thread_id != me) {
            nabu_gil_wait(-1);
        }
        nabu_wait_mark(0);
    }
    header->monitor_count++;
    header->thread_id = me;
}

void nabu_monitorexit(void *obj) {
    nabu_held_monitor_count--;
    if (obj == NULL) {
        fprintf(stderr, "nabu: synchronized on null object\n");
        abort();
    }
    obj = nabu_monitor_object(obj);
    nabu_object *header = (nabu_object *)obj;
    if (nabu_parallel) {
        if (--header->monitor_count == 0) {
            __atomic_store_n(&header->thread_id, 0, __ATOMIC_SEQ_CST);
            if (__atomic_load_n(&nabu_monitor_waiters, __ATOMIC_SEQ_CST) > 0) {
                nabu_keyq_wake_one(obj);
            }
        }
        return;
    }
    header->monitor_count--;
    if (header->monitor_count == 0) {
        header->thread_id = 0;
        nabu_gil_signal();
    }
}

/* -Dnabu.trace=<names>: the functions whose name contains one of them call this at their entry. Every thread keeps its
 * last events in a ring; when org.h2.message.DbException.get(90007) is called ("the object is already closed") the events
 * of all threads, in order, are written to stderr. For hunting a race between threads. */
#define NABU_TRACE_RING 2048
#define NABU_TRACE_THREADS 64
typedef struct { unsigned long seq; const char *name; int64_t a, b; int tid; } nabu_trace_event;
typedef struct { nabu_trace_event events[NABU_TRACE_RING]; unsigned long count; } nabu_trace_ring;
static nabu_trace_ring *nabu_trace_rings[NABU_TRACE_THREADS];
static volatile int nabu_trace_ring_count = 0;
static volatile unsigned long nabu_trace_seq = 0;
static volatile int nabu_trace_dumps = 0;
static __thread nabu_trace_ring *nabu_trace_mine = NULL;
typedef struct { uint64_t object; int tid; } nabu_trace_owner;
static nabu_trace_owner nabu_trace_owners[4096];

static int nabu_trace_cmp(const void *x, const void *y) {
    const unsigned long a = ((const nabu_trace_event *)x)->seq, b = ((const nabu_trace_event *)y)->seq;
    return a < b ? -1 : a > b ? 1 : 0;
}

static void nabu_trace_dump(void) {
    if (__atomic_add_fetch(&nabu_trace_dumps, 1, __ATOMIC_SEQ_CST) > 3) return;
    const int rings = nabu_trace_ring_count;
    nabu_trace_event *all = (nabu_trace_event *)malloc(sizeof(nabu_trace_event) * NABU_TRACE_RING * (size_t)(rings > 0 ? rings : 1));
    size_t n = 0;
    for (int r = 0; r < rings; r++) {
        const nabu_trace_ring *ring = nabu_trace_rings[r];
        if (ring == NULL) continue;
        for (int i = 0; i < NABU_TRACE_RING; i++) {
            if (ring->events[i].name != NULL) all[n++] = ring->events[i];
        }
    }
    qsort(all, n, sizeof *all, nabu_trace_cmp);
    const size_t from = n > 2500 ? n - 2500 : 0;
    fprintf(stderr, "[nabu/trace] ---- 90007 on thread %d: the last %zu events of all threads\n", nabu_thread_id, n - from);
    for (size_t i = from; i < n; i++) {
        fprintf(stderr, "[nabu/trace] #%lu t%d %s %llx %llx\n", all[i].seq, all[i].tid, all[i].name,
                (unsigned long long)all[i].a, (unsigned long long)all[i].b);
    }
    fflush(stderr);
    free(all);
}

void nabu_diag_trace(const char *name, int64_t a, int64_t b) {
    nabu_trace_ring *ring = nabu_trace_mine;
    if (ring == NULL) {
        ring = (nabu_trace_ring *)calloc(1, sizeof *ring);
        const int slot = __atomic_fetch_add(&nabu_trace_ring_count, 1, __ATOMIC_SEQ_CST);
        if (slot >= NABU_TRACE_THREADS) { __atomic_fetch_sub(&nabu_trace_ring_count, 1, __ATOMIC_SEQ_CST); return; }
        nabu_trace_rings[slot] = ring;
        nabu_trace_mine = ring;
    }
    nabu_trace_event *e = &ring->events[ring->count % NABU_TRACE_RING];
    ring->count++;
    e->seq = __atomic_add_fetch(&nabu_trace_seq, 1, __ATOMIC_SEQ_CST);
    e->name = name;
    e->a = a;
    e->b = b;
    e->tid = nabu_thread_id;
    if (a == 90007 && strstr(name, "DbException_get") != NULL) nabu_trace_dump();
    /* A JdbcResultSet closed by another thread than the one that made it (the anomaly behind the 90007 errors): show the
     * events that led to it. */
    if (strstr(name, "JdbcResultSet_init") != NULL) {
        nabu_trace_owner *o = &nabu_trace_owners[((uint64_t)a >> 4) & 4095];
        o->object = (uint64_t)a;
        o->tid = nabu_thread_id;
    } else if (strstr(name, "JdbcResultSet_closeInternal") != NULL) {
        const nabu_trace_owner *o = &nabu_trace_owners[((uint64_t)a >> 4) & 4095];
        if (o->object == (uint64_t)a && o->tid != nabu_thread_id) {
            fprintf(stderr, "[nabu/trace] ResultSet %llx made by thread %d is closed by thread %d\n", (unsigned long long)a, o->tid, nabu_thread_id);
            nabu_trace_dump();
        }
    }
}

/* The process must end when a missing function is called, whatever the trace below runs into (a lock held by
 * another thread, a slow symbol lookup): a watchdog ends it after a few seconds. */
static void *nabu_unresolved_watchdog(void *arg) {
    (void)arg;
    for (int i = 0; i < 50; i++) {
#ifdef _WIN32
        Sleep(100);
#else
        usleep(100000);
#endif
    }
    fflush(stderr);
    _exit(127);
    return NULL;
}

void nabu_unresolved(const char *symbol) {
    static volatile int entered = 0;
    if (entered) {
        for (;;) {
#ifdef _WIN32
            Sleep(1000);
#else
            sleep(1);
#endif
        }
    }
    entered = 1;
    fprintf(stderr, "nabu: call to a JDK function without an implementation: %s\n",
            symbol != NULL ? symbol : "?");
    pthread_t watchdog;
    if (pthread_create(&watchdog, NULL, nabu_unresolved_watchdog, NULL) == 0) pthread_detach(watchdog);
    /* Where it was called from, so the missing function can be traced to the Java code that needs it. */
    uintptr_t frames[64];
    int n = nabu_capture_frames(frames, 64);
    for (int i = 1; i < n; i++) {
        const char *name = nabu_frame_name(frames[i]);
        if (name == NULL || strcmp(name, "main") == 0) break;
        char text[512];
        snprintf(text, sizeof text, "%s", name);
        char *sep = strrchr(text, '_');
        if (sep != NULL && sep != text) *sep = '.';
        fprintf(stderr, "    at %s\n", text);
    }
    fflush(stderr);
    _exit(127);
}

/* Scanning the class tables (Class.getNestMembers, Class.getDeclaredClasses). */
int nabu_reflection_table_size(void) { return nabu_reflection_count; }
const char *nabu_reflection_table_name(int i) { return nabu_reflection_table[i]->type_name; }
const char *nabu_compiled_type_name_at(int32_t i) {
    return nabu_compiled_types != NULL && nabu_compiled_types[i] != NULL ? nabu_compiled_types[i]->name : NULL;
}
