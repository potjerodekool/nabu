#ifndef NABU_RUNTIME_H
#define NABU_RUNTIME_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Runtime helpers voor de Nabu LLVM backend.
 *
 * Deze functies worden aangeroepen door LLVM IR dat door de compiler
 * wordt gegenereerd. Ze moeten worden gecompilerd en gelinked met de
 * LLVM output.
 *
 * Compilatie:
 *   gcc -shared -o libnabu_runtime.so nabu_runtime.c -lpthread   (Linux)
 *   gcc -shared -o nabu_runtime.dll  nabu_runtime.c -lpthread   (Windows/MinGW)
 *   clang -shared -o libnabu_runtime.dylib nabu_runtime.c       (macOS)
 */

/**
 * Type descriptor struct voor runtime type info.
 * Elke nabu-klasse krijgt een static instance van dit type.
 */
/** Eigen instantieveld van een gecompileerde klasse: naam en byte-offset. */
typedef struct nabu_type_field {
    const char *name;
    size_t      offset;
} nabu_type_field;

typedef struct nabu_type_info {
    const char *name;
    size_t      size;
    struct nabu_type_info *super_type;
    int         field_count;
    /* Interne namen van de geïmplementeerde interfaces (incl. bekende
     * superinterfaces), voor `instanceof Interface`. Moet overeenkomen met
     * ClassLayouts.typeInfoStructType() in de native-backend. */
    const char *const *interfaces;
    int         interface_count;
    /* Eigen instantievelden (zonder die van super-klassen; die staan in hun
     * eigen type-info), voor Unsafe.objectFieldOffset. */
    const nabu_type_field *instance_fields;
    int         instance_field_count;
    /* Vtable en itable ingebakken door de backend (slots 8 en 9 in LLVM-IR).
     * NULL voor library-super-types die niet gecompileerd zijn. */
    void **vtable;
    void **itable;
    /* The byte offsets of the reference fields of an instance (own and inherited, flat), for a precise collector; NULL and 0
     * when there are none. Slots 10 and 11 of ClassLayouts.typeInfoStructType(). */
    const int32_t *ref_offsets;
    int         ref_count;
} nabu_type_info;

/**
 * Object header struct — elke heap-object begint hiermee.
 *
 * De veldvolgorde MOET overeenkomen met ClassLayouts.objectHeaderType() in de
 * native-backend (`{ ptr type, i32 monitor, i32 thread }`): de backend schrijft
 * type in de header; vtable en itable zitten in nabu_type_info (slot 8 en 9).
 * Op een 64-bittig target geeft dat offsets 0/8/12 en grootte 16.
 */
typedef struct nabu_object {
    void    *type;          /* offset 0  — nabu_type_info* */
    int32_t  monitor_count; /* offset 8  — voor synchronized */
    int32_t  thread_id;     /* offset 12 — welke thread bezit de monitor */
} nabu_object;

/** Minimale objectgrootte: één header zonder instantievelden (16 B). */
#define NABU_HEADER_SIZE ((size_t) sizeof(nabu_object))

/**
 * InstanceOf check.
 * @param obj       Pointer naar het object (mag NULL zijn)
 * @param type_name Interne naam van het type (bv "java/lang/String")
 * @return 1 als het object een instantie is van het type, 0 anders
 */
int nabu_instanceof(void *obj, const char *type_name);

/**
 * Voeg twee strings samen (concatenatie).
 * @param a Eerste string (mag NULL zijn, wordt als "" behandeld)
 * @param b Tweede string (mag NULL zijn, wordt als "" behandeld)
 * @return Nieuw gealloceerde, nul-afgesloten string a+b
 */
char *nabu_concat(const char *a, const char *b);

/**
 * Bouwt een java.lang.String[] (args) op uit de argv die het besturings-
 * systeem aan main(argc, argv) geeft, zonder het programmapad (argv[0]).
 * Gebruikt door de door NativeLLVMBackend.ensureMainEntry gesynthetiseerde
 * main()-bridge om de echte commandline-argumenten door te geven aan de
 * Nabu/Java-entrymethode (zie jcl_lite.c).
 * @param argc Aantal argv-elementen (inclusief het programmapad op index 0)
 * @param argv De argv die het besturingssysteem aan main() gaf
 * @return Een nieuw String[] (lengte argc - 1, of 0 als argc <= 1)
 */
void *nabu_args_from_argv(int32_t argc, char **argv);
void nabu_main_returned(int32_t status);
/* The exit code that the process is about to end with: said right before exit(), or before main returns. */
void nabu_set_exit_status(int32_t status);

/**
 * Zet een geheel getal om naar zijn decimale stringrepresentatie, zoals Java's
 * {@code String.valueOf(int)} / {@code "" + int}. Nodig voor string-concat met
 * een primitieve operand (bv. {@code arity.min + "..*"}), die de JVM met
 * StringBuilder doet maar die een native backend zelf moet vormen.
 * @param value Het getal
 * @return Nieuw gealloceerde, nul-afgesloten string (nooit NULL)
 */
char *nabu_int_to_string(int32_t value);

/** The string of one Java char. */
char *nabu_char_to_string(int32_t value);

/** Als {@link nabu_int_to_string}, maar voor 64-bits gehele getallen. */
char *nabu_long_to_string(int64_t value);

/** Converteert een double naar een Java-achtige stringrepresentatie. */
char *nabu_double_to_string(double value);

/** Converteert een float naar een Java-achtige stringrepresentatie. */
char *nabu_float_to_string(float value);

/** "true" of "false", zoals Java's Boolean.toString. */
char *nabu_bool_to_string(int32_t value);

/** String.valueOf(Object): "null" of de virtuele toString() van het object. */
char *nabu_object_to_string(void *obj);

/** Registreert het vtable-slot van Object.toString voor nabu_object_to_string. */
void nabu_set_object_tostring_slot(int32_t slot);
/* Object's vtable for the runtime's own objects, with their toString (jcl_lite.c). */
void nabu_set_library_vtable(void **vtable, int32_t length, int32_t tostring_slot);

/**
 * Het uit bytecode gecompileerde {@code valueOf(primitief)} van een wrapper,
 * per soort (0=Integer, 1=Long, 2=Boolean, 3=Double, 4=Float, 5=Short,
 * 6=Byte, 7=Character; zelfde volgorde als de B_*-soorten in jcl_lite.c).
 * De runtime boxt daarmee (reflectie: Field.get) tot een echt object met de
 * vtable van de wrapper; NULL als het programma die functie niet bevat.
 */
void nabu_set_box_fn(int32_t kind, void *fn);
void *nabu_box_fn(int32_t kind);

/**
 * Gooi een exception.
 * @param exception Pointer naar het exception-object
 * Wordt nooit teruggekeerd (tenzij geen handler gevonden).
 */
void nabu_throw(void *exception);

/** Gooit java.lang.NullPointerException (aanroep op een null-ontvanger). */
void nabu_throw_npe(const char *site, const char *message);

/** A checked cast to a class: obj, or ClassCastException when it is an object of a compiled class that is no instance. */
void *nabu_checkcast_class(void *obj, nabu_type_info *wanted);

/** A checked cast to an interface or an array type, by name: obj, or ClassCastException when the runtime can tell it is no instance. */
void *nabu_checkcast_name(void *obj, const char *wanted);

/** Whether `value` may be stored in the reference array `array`; yes when the runtime cannot tell. */
int nabu_array_store_allowed(void *array, void *value);

/** ArrayStoreException when `value` may not be stored in `array`. */
void nabu_check_array_store(void *array, void *value);

/** ArrayStoreException with the class of `value`. */
void nabu_throw_array_store(void *value);

/** Whether obj is an array of the type (JVM name, "[B", "[Ljava/lang/String;"); arrays have no object header. */
int nabu_instanceof_array(void *obj, const char *wanted);

/** Throws ArithmeticException("/ by zero"). */
void nabu_throw_arith(void);

/** Throws ArrayIndexOutOfBoundsException for an index outside the array. */
void nabu_throw_aioobe(int32_t index, int32_t length);
void nabu_throw_negative_size(int32_t size);
void nabu_throw_no_class_def(const char *internal_name);

/**
 * Bepaalt of een gevangen exception-object van het gegeven type is (of een
 * subtype). Wordt in een landing pad gebruikt om een catch-handler al dan
 * niet te selecteren; wanneer dit 0 retourneert moet de handler re-throwen.
 * @param obj        Het gevangen exception-object (nooit NULL)
 * @param type_name  Interne naam van het catch-type (bv "test/Exception")
 * @return 1 als het object een instantie is van het type, 0 anders
 */
int nabu_can_catch(void *obj, const char *type_name);

/**
 * Vang een exception op — wordt aangeroepen vanuit LLVM landing pads.
 * @param unwind_exc Pointer naar de _Unwind_Exception (van landingpad resultaat)
 * @return Pointer naar het Nabu exception-object
 */
void *nabu_catch(void *unwind_exc);

/**
 * Her-gooi de exception die naar het landingspad van deze frame leidde.
 *
 * Wordt gebruikt in het rethrow-pad van een type-check: wanneer geen enkele
 * catch-clause van deze frame matcht, moet de unwind doorgaan naar de
 * omringende handlers — dat is een {@code _Unwind_Resume} op dezelfde
 * {@code _Unwind_Exception}, niet een nieuw {@code nabu_throw}. Een nieuwe
 * throw zou een verse exception starten op de rethrow-locatie, buiten het
 * beschermde bereik, en daarmee de omringende handlers in thezelfde frame
 * overslaan.
 *
 * @param unwind_exc De rauwe {@code _Unwind_Exception}-pointer die het
 *                   landingspad ontving (dus nog vóór {@code nabu_catch}).
 * Wordt nooit teruggekeerd (tenzij er nergens een handler is).
 */
void nabu_resume(void *unwind_exc);

/**
 * Initialiseert de object-header van een object van een onbekende (library)-
 * klasse, zodat nabu_instanceof/nabu_can_catch erop werken (de type-info wordt
 * per interne naam gecachet).
 *
 * De *allocatie* gebeurt bewust door de backend, niet hier: alleen die weet
 * welke GC-strategie geldt. BOEHM moet via GC_malloc en
 * NONE via de stack. Als de runtime zelf mallocte, zouden zulke objecten onder
 * BOEHM onzichtbaar zijn voor de collector en dus permanent lekken.
 *
 * De backend reserveert ná de header één extra pointerwoord voor het
 * *runtime-state-slot* (JCL_STATE_SLOT, offset sizeof(nabu_object)): instancevelden van
 * library-klassen worden volledig door de runtime beheerd (jcl_lite.c) en
 * die hangt haar C-struct aan het object via dit slot. De hele reservering
 * wordt hier nulgezet.
 *
 * @param obj       Minstens {@code sizeof(nabu_object) + sizeof(void*)} bytes
 * @param type_name Interne naam van de klasse (bv "java/lang/Exception")
 * @return Dezelfde pointer als `obj`
 */
void *nabu_init_object(void *obj, const char *type_name);

/**
 * Als nabu_init_object, maar met expliciete super-klasse (super mag NULL
 * zijn). Zet de super-keten zodat nabu_instanceof langs de hele keten loopt —
 * nodig voor exception-hiërarchieën (NumberFormatException -> ... -> Throwable).
 */
void *nabu_init_object_ex(void *obj, const char *type_name, const char *super_name);

/**
 * Registreert de vtable van java.lang.Object; nabu_init_object zet die in de
 * header van elk library-object, zodat een virtuele Object-methode-aanroep
 * (equals/toString) erop een geldige functie vindt.
 */
void nabu_set_object_vtable(void *vtable);

/**
 * Registreert de library-itable: per interface-slot de functie van de interface
 * zelf, voor interface-aanroepen op library-objecten.
 */
void nabu_set_object_itable(void *itable);

/**
 * Registreert Throwable.getMessage(this) van het programma, zodat een
 * onbehandelde exception ook zijn melding toont.
 */
void nabu_set_throwable_message_fn(void *fn);

/** Registers the compiled Throwable.printStackTrace() for unhandled exceptions. */
void nabu_set_throwable_print_fn(void *fn);

/** Registers the program's shutdown hooks runner; it runs when the process exits (main returns, System.exit, an uncaught exception). */
void nabu_set_shutdown_fn(void *fn);

/**
 * Registreert de type-info van alle gecompileerde klassen (geen interfaces),
 * zodat de runtime een klasse op interne naam kan vinden.
 */
void nabu_register_type_infos(const void *table, int32_t count);

/** De gecompileerde type-info voor een interne naam ("pkg/Cls"), of NULL. */
const nabu_type_info *nabu_compiled_type_for(const char *internal_name);

/**
 * Registreert een door de interpreter aangemaakte klasse als "interpreted"
 * type, zodat deze zichtbaar wordt voor nabu_instanceof, nabu_compiled_type_for
 * (als fallback) en de object-herkenningshelpers. Interpreted types delen het
 *zelfde nabu_type_info-layout als gecompileerde types (zie docs/runtime-abi.md).
 *
 * @param name        Interne naam (bv. "pkg/Cls"), stabiel (wordt gekopieerd).
 * @param super_name  Interne naam van de super-klasse, of NULL/"java/lang/Object".
 * @param size        sizeof van het object (header + instantievelden), of 0 voor
 *                    alleen de header.
 * @param vtable      Vtable-array van functiepointers, of NULL.
 * @param itable      Itable-array, of NULL.
 * @return De (eigendom van de runtime) nabu_type_info*.
 */
nabu_type_info *nabu_register_interpreted_type(const char *name,
                                                const char *super_name,
                                                size_t size,
                                                void **vtable,
                                                void **itable);

/** Zoekt een interpreted type op naam, of NULL. */
const nabu_type_info *nabu_interpreted_type_for(const char *internal_name);

/** Aantal geregistreerde interpreted types (voor tests/tracing). */
int32_t nabu_interpreted_type_count(void);

/* -------------------------------------------------------
 * JIT hook (Fase 4): interface voor toekomstige JIT-compilatie
 * ------------------------------------------------------- */

/**
 * Functiepointer-type voor JIT-compilatie. In v1 is dit een no-op.
 * Later (Fase 4) wordt de daemon gekoppeld via out-of-process compile → .so → dlopen.
 */
typedef void *(*nabu_jit_compile_fn)(const uint8_t *bytecode, size_t len,
                                      const char *class_name, const char *method_name);

/**
 * Registreert een JIT-compile-functie. Default is no-op (geen JIT).
 * In v1 wordt deze functie aangeroepen maar doet niets.
 */
void nabu_register_jit(nabu_jit_compile_fn fn);

/**
 * Roept de geregistreerde JIT-functie aan (indien aanwezig).
 * Retourneert NULL als er geen JIT is geregistreerd of als compilatie faalt.
 */
void *nabu_jit_compile(const uint8_t *bytecode, size_t len,
                        const char *class_name, const char *method_name);

/** Initialiseert de JIT (probeert Cranelift shared library te laden). */
void nabu_jit_init(void);

/**
 * Het (geïnterneerde) Class-object voor een class-literal. iname is de interne
 * naam ("pkg/Cls") of de descriptor van een primitief ("I").
 */
void *nabu_class_literal(const char *iname);

/* As nabu_class_literal; *slot keeps the Class object of the name, so a call site looks the name up once. */
void *nabu_class_literal_cached(void **slot, const char *iname);

/**
 * Of `p` een library-object is waarvan de type-pointer ín de runtime-type-cache
 * staat, en dus géén raw char*-literal. Zie implementatie voor de heuristiek.
 * Gebruikt door jcl-lite om gemengde (object | char*) argumenten te scheiden.
 */
int nabu_jcl_is_object(const void *p);

/* ---------------------------------------------------------------
 * Library-object state-slot (offset sizeof(nabu_object) = 16B na Lever 1 fase 2)
 * ---------------------------------------------------------------
 *
 * Library-objecten worden door de backend als `header + slot` geallocceerd;
 * veldtoegang gaat via runtime-functies (`java.util.List_size(self)`), die
 * de eigen struct via dit slot ophalen. Zie runtime/jcl_lite.c. */

/** Leest het state-slot van een library-object (NULL als nog niet gevuld). */
void *nabu_jcl_state(void *obj);

/** Vult het state-slot van een library-object. */
void nabu_jcl_set_state(void *obj, void *state);

/**
 * Reflectie-metadata (fase 2): veld- en annotatie-informatie voor klassen
 * die via de native-image-config (reflect-config.json) zijn geregistreerd
 * of runtime-operaties hebben.
 *
 * De backend emitteert per reflectie-geregistreerde klasse een
 * nabu_reflection_info-const-global en roept bij opstart
 * nabu_register_reflection aan.
 */
typedef struct nabu_field_info {
    const char *name;         /* veldnaam */
    const char *type_desc;    /* JVM-descriptor van het veldtype */
    size_t      offset;       /* offset t.o.v. objectbegin */
    int32_t     modifiers;    /* JVM-toegangsvlaggen (public 0x1, private 0x2, ...) */
    void       *static_address; /* een statisch veld: zijn global (offset geldt dan niet), anders NULL */
    void      (*class_init)(void); /* initialisatie van de klasse voor een statisch veld, of NULL */
    const char *signature;    /* generieke signatuur (Signature-attribuut), of NULL */
} nabu_field_info;

typedef struct nabu_annotation_value {
    const char *name;         /* attribuutnaam (mag NULL zijn) */
    const char *text;         /* waarde als string (of ge-renderde array) */
    int         is_string;    /* 1 = stringwaarde, 0 = numeriek/boolean */
    double      num_value;    /* numerieke waarde (of 0/1 voor boolean) */
} nabu_annotation_value;

typedef struct nabu_annotation_entry {
    const char *type_name;    /* interne naam van het annotatietype
                                 (bv "picocli/CommandLine$Option") */
    const char *owner;        /* veldnaam bij veld-annotaties, NULL bij klasse-annotaties */
    int         value_count;
    const nabu_annotation_value *values;
} nabu_annotation_entry;

typedef struct nabu_reflection_info {
    const char *type_name;    /* interne naam van de eigen klasse */
    int         field_count;
    const nabu_field_info *fields;
    int         annotation_count;
    const nabu_annotation_entry *annotations;
    const char *signature;    /* generieke signatuur van de klasse (typeparameters), of NULL */
    void      (*class_init)(void); /* de initialisatie van de klasse (Class.forName met initialize), of NULL */
} nabu_reflection_info;

/**
 * Registreert ('open declareert') een reflectie-metadata-tabel.
 * Wordt door de backend per geregistreerde klasse aangeroepen (bij opstart
 * vanuit de <clinit>-volgorde van de module).
 * @param info De metadata-const (blijft geldig voor de levensduur van het proces)
 * @return 1 bij succes
 */
int nabu_register_reflection(const nabu_reflection_info *info);

/**
 * Opzoeken van reflectie-metadata per interne naam; NULL als onbekend.
 */
const nabu_reflection_info *nabu_lookup_reflection(const char *internal_name);

/** The class table holding an annotation entry, and its index in it; NULL if none. */
const nabu_reflection_info *nabu_annotation_owner(const nabu_annotation_entry *entry, int *index);

/**
 * Offset van een veld bij naam; -1 wanneer onbekend.
 * Retourneert intptr_t (64-bit op alle 64-bit targets) zodat de IR
 * (i64) de waarde rechtstreeks overneemt — C `long` is op Windows
 * x64 slechts 32-bit (LLP64) en zou -1 als 0x00000000FFFFFFFF lezen.
 */
intptr_t nabu_reflect_field_offset(const char *type_name, const char *field_name);

/**
 * Annotatie-entry opzoeken op klasse (klasse-annotaties; owner == NULL) of NULL.
 */
const nabu_annotation_entry *nabu_get_annotation(const char *type_name,
                                                 const char *annotation_type_name);

/**
 * Annotatie-entry opzoeken op veld (velden die van dit type gemerkt zijn) of NULL.
 */
const nabu_annotation_entry *nabu_get_field_annotation(const char *type_name,
                                                       const char *field_name,
                                                       const char *annotation_type_name);

/**
 * Getypte reflectieve veldtoegang (onderlegger voor een lite
 * java.lang.reflect.Field). De offset komt uit de geregistreerde
 * reflectie-metadata.
 *
 * Bij een onbekend type, veld of NULL-object retourneren de getters 0 / NULL.
 */
int   nabu_reflect_get_i32(void *obj, const char *type_name, const char *field_name);
void  nabu_reflect_set_i32(void *obj, const char *type_name, const char *field_name, int value);
int64_t nabu_reflect_get_i64(void *obj, const char *type_name, const char *field_name);
void  nabu_reflect_set_i64(void *obj, const char *type_name, const char *field_name, int64_t value);
float nabu_reflect_get_f32(void *obj, const char *type_name, const char *field_name);
void  nabu_reflect_set_f32(void *obj, const char *type_name, const char *field_name, float value);
double nabu_reflect_get_f64(void *obj, const char *type_name, const char *field_name);
void  nabu_reflect_set_f64(void *obj, const char *type_name, const char *field_name, double value);
void  *nabu_reflect_get_ref(void *obj, const char *type_name, const char *field_name);
void  nabu_reflect_set_ref(void *obj, const char *type_name, const char *field_name, void *value);

/**
 * Constructor van java.lang.Exception (runtime-definitie; vult geen velden).
 */
void java_lang_Exception_init(void *self);

/**
 * Betreed een monitor (synchronized).
 * @param obj Pointer naar het lock-object
 */
void nabu_monitorenter(void *obj);

/**
 * Verlaat een monitor (synchronized).
 * @param obj Pointer naar het lock-object
 */
void nabu_monitorexit(void *obj);

/*
 * Threads run one at a time under a global lock (see nabu_runtime.c). Until the first Thread.start
 * nabu_threads_active is 0 and the functions below do nothing.
 */
extern volatile int nabu_threads_active;
/** 1 when threads run in parallel (NABU_PARALLEL=1): the GIL functions below then do nothing and waits poll. */
extern volatile int nabu_parallel;
extern void (*nabu_gil_hook_release)(void);   /* without the lock between threads: what a blocking native does before and after it blocks */
extern void (*nabu_gil_hook_acquire)(void);
int nabu_current_thread_id(void);
void nabu_set_current_thread_id(int id);
void nabu_gil_acquire(void);
void nabu_gil_release(void);
void nabu_gil_yield(void);
int nabu_gil_contended(void);
void nabu_gil_signal(void);
/** A volatile read at the address: after many reads of one address in a row the thread lets the others run. */
void nabu_spin_hint(const void *address);
void nabu_spin_hint_value(const void *address, uint64_t value);
extern volatile int nabu_spin_hints;
extern volatile int nabu_safepoint_request;
void nabu_safepoint_poll(void);
/** Gives up the lock until nabu_gil_signal or the timeout (ms, negative: none); 1 when the time passed. */
int nabu_gil_wait(int64_t timeout_ms);
/** The wake-up counter of the global lock mode (NABU_GIL=1): the ticket of a waiter there, see nabu_waiter_ticket. */
unsigned long nabu_gil_ticket(void);
/** The number of threads that wait for a monitor: the one that leaves a monitor signals only when there are some. */
extern volatile int nabu_monitor_waiters;

/**
 * Targeted wake-ups for threads in parallel: every thread has a waiter of its own. A thread that waits reads the
 * ticket of its waiter, checks what it waits for and waits with the ticket; whoever changes what it waits for wakes
 * its waiter (a wake after the ticket was read ends the wait at once, also one that comes before the wait begins).
 * A thread that waits for a thing that has no thread of its own (a monitor, the end of a class initializer) puts
 * its waiter in the queue of a key (the address of the thing) BEFORE it checks, and removes it afterwards.
 * With the global lock (NABU_GIL=1) all of these fall back on the one shared signal.
 */
typedef struct nabu_waiter nabu_waiter;
nabu_waiter *nabu_waiter_self(void);
unsigned long nabu_waiter_ticket(nabu_waiter *waiter);
/** Returns 1 when the time (milliseconds, negative: none) has passed. */
int nabu_waiter_wait(nabu_waiter *waiter, unsigned long ticket, int64_t timeout_ms);
void nabu_waiter_wake(nabu_waiter *waiter);
void nabu_keyq_add(const void *key, nabu_waiter *waiter);
void nabu_keyq_remove(const void *key, nabu_waiter *waiter);
void nabu_keyq_wake(const void *key);
/** Wakes the first waiter of the key (the one that waits longest): for a monitor, which one thread can take. */
void nabu_keyq_wake_one(const void *key);
/**
 * A function that runs on a thread when it comes out of a wait (nabu_waiter_wait) and now and then when it spins
 * on a volatile field: a thread that is asked for its stack trace gives it there, where it is not busy.
 */
typedef void (*nabu_wake_hook_fn)(void);
void nabu_set_wake_hook(nabu_wake_hook_fn hook);
/* Where the running thread tells what it waits for (Thread.getState): 0 runs, 1 timed waiting, 2 waiting, 3 blocked. */
void nabu_set_wait_slot(volatile int *slot);
/**
 * Class initialization (JLS 12.4.2). state is the class's flag: 0 not initialized, 2 initialized, odd = being
 * initialized by the thread (state >> 1). nabu_clinit_begin returns 1 when the caller has to run the initializer
 * (it then calls nabu_clinit_end) and 0 when there is nothing to do: the class is initialized, or the calling
 * thread is already initializing it. A thread that finds another one initializing the class waits for it.
 */
/**
 * The lock of the runtime's own shared tables (the type cache, the class objects, the symbol tables): with threads
 * in parallel, two threads must not extend them at the same time. Recursive; keep the sections short.
 */
void nabu_rt_lock(void);
void nabu_rt_unlock(void);

int nabu_clinit_begin(volatile int32_t *state);
void nabu_clinit_end(volatile int32_t *state);
void nabu_wait_mark(int state);
/** Registers the program's ThreadSupport.runThread(Thread), which a new thread runs. */
void nabu_set_thread_run_fn(void *fn);
/** Registers ContinuationBridge.enter(Object), which runs the body of a continuation on its own stack. */
void nabu_set_continuation_run_fn(void *fn);
/** Registers ContinuationBridge.create(), which makes the object with the methods of the JDK VirtualThread. */
void nabu_set_virtual_ops_fn(void *fn);
/** Registers ContinuationBridge.startRoot(Object), the start() of a virtual thread on a continuation. */
void nabu_set_virtual_start_fn(void *fn);
/** The monitor enters of the running thread that have not been exited; a continuation cannot yield while it holds one. */
int nabu_held_monitors(void);
/** Sets the count of held monitors of the running thread (a continuation takes its monitors along when it yields). */
void nabu_set_held_monitors(int count);
/** See nabu_monitorenter: how a virtual thread waits for a monitor (returns 1 for a mounted virtual thread). */
void nabu_set_monitor_virtual_fns(void *(*current)(void), void (*park)(void), void (*unpark)(void *));
/** Object.wait: gives up the monitor completely; returns how many times it was held. */
int nabu_monitor_release_all(void *obj);
/** The object that holds the monitor of obj (obj itself; for an array, the monitor of its group): its lock word and count,
 *  and the key of the queue of the threads that wait for the monitor. */
void *nabu_monitor_object(void *obj);
/** Gets a monitor back that nabu_monitor_release_all gave up. */
void nabu_monitor_acquire_n(void *obj, int depth);
/** Registers ThreadSupport.unparkVirtual(Object), which unparks a virtual thread (a notify wakes it). */
void nabu_set_virtual_unpark_fn(void *fn);
/** Registers ThreadSupport.backoffVirtual(int), how a virtual thread waits for a monitor. */
void nabu_set_virtual_backoff_fn(void *fn);

/* Aangeroepen door de stub van een JDK-functie zonder implementatie (native,
 * signature-polymorf): meldt het symbool en breekt het programma af. */
void nabu_unresolved(const char *symbol);

/* ---------------------------------------------------------------
 * java.lang.String als echt object
 *
 * Compileert de backend de JDK-bytecode van java.lang.String mee, dan is een
 * Java-string een object met header + de velden van die klasse (value, coder,
 * hash, hashIsZero) en geen kale C-string meer. De backend vult
 * nabu_string_meta met de type-info, vtable en itable van die klasse; staat
 * `type` op NULL, dan is String niet meegecompileerd en blijft een Java-string
 * een C-string.
 * --------------------------------------------------------------- */
typedef struct nabu_string_meta_t {
    void *type;
    void *vtable;
    void *itable;
} nabu_string_meta_t;

extern nabu_string_meta_t nabu_string_meta;

/**
 * Layout van een gecompileerd java.lang.String-object (header: nabu_object, 16 bytes).
 * value: pointer naar byte[] (int32_t length op offset 0, data op offset 8).
 * coder: 0 = LATIN1, 1 = UTF16 (little-endian).
 */
typedef struct nabu_jstring {
    nabu_object header;
    void   *value;        /* byte[]: int32_t lengte op 0, data op 8 */
    int8_t  coder;        /* 0 = LATIN1, 1 = UTF16 (little endian) */
    int32_t hash;
    int8_t  hash_is_zero;
} nabu_jstring;

/** String.intern: the canonical instance of the text of a java.lang.String; the literals of the program are canonical. */
void *nabu_string_intern(void *s);

/* ---------------------------------------------------------------
 * java.util.Properties (uit bytecode gecompileerd)
 * ---------------------------------------------------------------
 * De backend emitteert nabu_properties_meta zodat System.getProperties()
 * een échte gecompileerde Properties bouwt: geheugen van `size` bytes met
 * deze header, dan `init(self)` en per property `set_property(self, k, v)`
 * met Java-strings. Staat `type` op NULL, dan is Properties niet
 * meegecompileerd en levert de runtime haar eigen object.
 * Moet overeenkomen met LLVMModuleEmitter.emitPropertiesMeta().
 * --------------------------------------------------------------- */
typedef struct nabu_properties_meta_t {
    void *type;
    void *vtable;
    void *itable;
    int64_t size;
    void (*init)(void *self);
    void *(*set_property)(void *self, void *key, void *value);
    void *(*get_property)(void *self, void *key);
    void *(*remove)(void *self, void *key);
} nabu_properties_meta_t;

extern const nabu_properties_meta_t nabu_properties_meta;


/** Byte-offset van instantieveld `name` van een gecompileerd object (eigen
 *  klasse of super-klassen), of -1. */
intptr_t nabu_instance_field_offset(const void *obj, const char *name);

/** De interne klassenaam van een door de backend gecompileerd object, of NULL
 *  als p dat niet is (bv. een kale C-string of een array). Herkenning: het
 *  eerste woord wijst naar een type-info binnen het image van het programma. */
const char *nabu_compiled_type_name(const void *p);

/** Of p een java.lang.String-object is (en dus geen kale C-string). */
int nabu_is_jstring(const void *p);
/* The same test for the files that include this header: no call into nabu_runtime.c for a pointer compare. */
static inline int nabu_is_jstring_inline(const void *p) {
    return p != NULL && nabu_string_meta.type != NULL
            && ((const void *const *) p)[0] == nabu_string_meta.type;
}

/** De tekst van een Java-string als NUL-getermineerde UTF-8; een kale
 *  C-string komt ongewijzigd terug. */
const char *nabu_cstr(const void *p);

/** Maakt een Java-string van UTF-8-tekst: een String-object als String is
 *  meegecompileerd, anders een kopie van de C-string. */
void *nabu_jstring_new(const char *utf8);

/** Sets the class of an array the runtime allocated (JVM name, e.g. "[Ljava/lang/String;"). */
void nabu_array_tag(void *arr, const char *name);

/** The JVM name of an array type id (the upper 24 bits of an array's element-size word), or NULL. */
const char *nabu_array_type_name(int32_t id);

/* Open world (jcl_lite.c <-> nabu_classfile.c): a value that crosses between the compiled program and the interpreter, which have
 * their own representation of strings, boxes and objects. */
typedef struct {
    char kind;          /* 'V' nothing (void), 'N' null, 'Z' 'B' 'S' 'C' 'I' 'J' 'F' 'D' a primitive or a box of it, 'T' a String, 'P' a pointer (an
                         * object of the interpreter, kept as a handle, or an array) */
    char boxed;         /* 1: the value is an object (Integer, Double ...) */
    int64_t i;          /* an integer value; Z is 0 or 1 */
    double d;           /* F and D */
    const char *s;      /* T: UTF-8 text */
    void *p;            /* P */
} nabu_bridge_val;
/* Calls into the interpreter: kind 0 a static method, 1 a constructor (the result is the new object), 2 an instance method of `target`.
 * Returns 0, -1 when the class or method is not found, -2 when it threw (err has the text). */
extern int (*nabu_interp_call_hook)(int kind, const char *cls, const char *method, const char *desc, void *target,
                                    const nabu_bridge_val *args, int nargs, nabu_bridge_val *result, char *err, int errcap);

/** The id of an array type by its JVM name; registers names the program does not allocate. */
int32_t nabu_array_type_id(const char *name);

/** Return addresses of the calling frames, innermost first; returns how many (at most max, 256). */
int nabu_capture_frames(uintptr_t *out, int max);

/** The symbol of the function that contains the address, or NULL (no line numbers). */
const char *nabu_frame_name(uintptr_t addr);

/** The source line of the address (0 if unknown); scope is the symbol of the function the line belongs to. */
int nabu_frame_line(uintptr_t addr, const char **scope, const char **file);
/* The functions LLVM inlined at the address, innermost first (name and the line of the call in its caller); the number. */
int nabu_frame_inlines(uintptr_t addr, const char **names, int *call_lines, int max);
/* The source file of the function with this symbol, or NULL. */
const char *nabu_symbol_file(const char *symbol);

/** A real compiled exception of a class in nabu_exception_table, made with
 *  its (String) constructor, or NULL if the class is not in the table. */
void *nabu_new_exception(const char *internal_name, const char *message);

#ifdef __cplusplus
}
#endif

#endif /* NABU_RUNTIME_H */
