package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.ir.MethodSymbols;
import io.github.potjerodekool.nabu.backend.ClosureInfo;
import io.github.potjerodekool.nabu.backend.CompileOptions;
import io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.GarbageCollector;
import io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.GarbageCollectors;
import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.llvm.LLVM.*;

import java.util.TreeMap;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;
import java.lang.ref.Reference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.bytedeco.llvm.global.LLVM.*;

/**
 * Orkestreert de volledige vertaling van IRModule naar LLVM IR.
 *
 * Volgorde (verplicht):
 *   1. Globals emitteren (string-literals, variabelen)
 *   2. Functie-signaturen declareren (voor wederzijdse recursie)
 *   3. Functie-bodies emitteren
 */
public class LLVMModuleEmitter {

    private final LLVMContextRef ctx;
    private final LLVMModuleRef  mod;

    // Module-niveau: functies + gedeclareerde globals + string-globals
    private final Map<String, LLVMValueRef>      globalValueMap = new HashMap<>();
    // Per-functie basisblokken (gedeeld met InstructionEmitter)
    private final Map<String, LLVMBasicBlockRef> blockMap       = new HashMap<>();

    private final TypeMapper types;
    private final ConstantResolver   constants;
    private final GlobalEmitter globals;
    private final ClassLayouts classLayouts;
    private final ModuleEmitState shared;
    private final InstructionEmitter instructions;
    private final FunctionEmitter functions;
    private final EmitWorker worker;

    private final CompileOptions opts;

    // Fase 2: reflectie-metadata-emissie (kan leeg/null zijn voor single-module tests)
    private io.github.potjerodekool.nabu.backend.nativeimage.ReflectionRegistry reflectionRegistry;

    public LLVMModuleEmitter(LLVMContextRef ctx,
                             LLVMModuleRef mod,
                             LLVMBuilderRef builder,
                             CompileOptions opts) {
        this.ctx   = ctx;
        this.mod   = mod;
        this.opts  = opts;
        this.gc    = GarbageCollectors.of(opts.gcStrategy());

        this.types       = new TypeMapper(ctx);
        this.constants   = new ConstantResolver(ctx, mod, types, globalValueMap);
        this.classLayouts = new ClassLayouts(ctx, globalValueMap);
        this.globals     = new GlobalEmitter(mod, types, constants, globalValueMap);
        this.shared      = new ModuleEmitState();
        this.instructions = new InstructionEmitter(
                shared, builder, ctx, types, constants, globalValueMap, blockMap, opts, classLayouts);
        this.functions   = new FunctionEmitter(
                shared, ctx, mod, builder, types, constants, instructions, globalValueMap, blockMap, classLayouts,
                opts.debugInfo());
        this.worker      = new EmitWorker(functions);
    }

public void setReflectionRegistry(
            final io.github.potjerodekool.nabu.backend.nativeimage.ReflectionRegistry reflectionRegistry) {
        this.reflectionRegistry = reflectionRegistry;
        this.classLayouts.setReflectionRegistry(reflectionRegistry);
    }

    /**
     * Vertaalt ǸǸn IRModule naar LLVM IR (single-module compilatie).
     */
    public void emit(IRModule module) {
        emitAll(List.of(module));
    }

    /**
     * Vertaalt meerdere IRModules in één LLVM-module.
     *
     * De passen zijn bewust over álle modules gespreid:
     *   1. globals  + signaturen (wederzijdse recursie én vtable-verwijzingen)
     *   2. objectmodel-registratie (structs, type-info, vtable/itable) —
     *      alle klassen in één keer, zodat super-velden en override-slots
     *      over klassen heen gedeeld kunnen worden
     *   3. bodies
     */
    /** Compiles the bodies in chunks while they are emitted (null: all at the end), see {@link ChunkedCodegen}. */
    private final GarbageCollector gc;

    private ChunkedCodegen chunker;
    private long chunkInstructions;

    public void setChunker(final ChunkedCodegen chunker, final long instructionsPerChunk) {
        this.chunker = chunker;
        this.chunkInstructions = instructionsPerChunk;
        functions.setCompiledNames(chunker != null ? chunker.compiledFunctions() : null);
    }

    /** The chunker of this worker (see {@link #setChunker}); the primary worker reads the others' to join them. */
    ChunkedCodegen chunker() {
        return chunker;
    }

    /** Needed before emitting: how the list of String literals is named in the object files of the target. */
    void setTargetTriple(final String triple) {
        constants.setTargetTriple(triple);
    }

    /** Names the String literals after their text (parallel emission), see ConstantResolver.setContentNames. */
    void useContentNames() {
        constants.setContentNames(true);
    }

    /** The symbols that the bodies of all workers have claimed (null with one worker), see ModuleEmitState. */
    void setClaimedSymbols(final java.util.Set<String> claimed) {
        shared.claimedSymbols = claimed;
    }

    /**
     * Makes this a secondary worker after its prelude: it only emits bodies. What the prelude defined belongs to the
     * primary worker, the array types are numbered in its table and what the bodies create is named with
     * {@code prefix}.
     */
    void becomeSecondary(final LLVMModuleEmitter primary, final String prefix) {
        shared.shareArrayTypesWith(primary.shared);
        // A function that the prelude defines (a stub, a bridge) must not get a second definition from the body of an
        // IR function with the same symbol in another worker: the symbol is taken.
        final java.util.Set<String> definedByPrelude = chunker.dropDefinitions(prefix);
        if (shared.claimedSymbols != null) {
            shared.claimedSymbols.addAll(definedByPrelude);
        }
    }

    public void emitAll(List<IRModule> modules) {
        emitPrelude(modules);
        emitBodies(modules, 0, modules.size());
        emitTail();
    }

    /**
     * Everything before the bodies: runtime helpers, globals, signatures, the object model, the tables and
     * constructors. A secondary worker of a parallel emission runs it too (it needs the same types, values and
     * state) and then drops what it defined, see {@link ChunkedCodegen#dropDefinitions}.
     */
    public void emitPrelude(List<IRModule> modules) {
        final boolean timing = Boolean.getBoolean("nabu.llvm.phaseTiming");
        long tp = System.nanoTime();
        // 0. Runtime helpers declareren
        declareRuntimeHelpers();
        functions.setEntryPolls(SafepointPlan.entryPolls(modules));
        // Which instance fields does the program read? Dead-field elimination leaves the others out of the object
        // struct (FieldReachability); the same scan feeds the closureStats report.
        final boolean eliminate = FieldReachability.eliminate();
        if (eliminate || Boolean.getBoolean("nabu.closureStats")) {
            final FieldReachability reach = FieldReachability.analyze(modules);
            if (Boolean.getBoolean("nabu.closureStats")) {
                FieldReachability.report(modules, reach);
            }
            if (eliminate) {
                this.classLayouts.setFieldReachability(reach);
            }
        }

        // 0.5 Modules indexeren (naam-normalisatie, functie-resolutie, itable-slot-
        //     volgorde). Moet vóór stap 2 en 2.5: die moeten kunnen zien of een
        //     call-target naar een functie verwijst die hier gedeclareerd is.
        this.classLayouts.indexModules(modules);

        tp = lap(timing, "index", tp);
        // 1. Globals (string-literals, variabelen) — vóór functies
        for (var module : modules)
            for (var global : module.globals().values())
                globals.emit(global);

        tp = lap(timing, "globals", tp);
        // 2. Alle signaturen — vóór bodies (wederzijdse recursie)
        //    Ook nodig vóór de vtable-opbouw, die functiepointers gebruikt.
        for (var module : modules)
            for (IRFunction fn : module.functions())
                functions.declareSignature(fn);

        tp = lap(timing, "signatures", tp);
        // 2.5 Laat-externe callee's: calls naar functies die in geen enkele
        //     te-compileren module als IRFunction gedeclareerd zijn (bv.
        //     interface-calls java.util.Iterator_hasNext). Zonder declaratie
        //     kunnen latere stappen (vtable/itable) geen functiepointer
        //     oplossen.
        for (var module : modules) {
            for (IRFunction fn : module.functions()) {
                if (fn.isExternal()) {
                    continue;
                }
                for (var block : fn.blocks()) {
                    for (IRInstruction instr : block.instructions()) {
                        if (instr instanceof IRInstruction.Call raw) {
                            // Array-clone met eigenaar-owner -> het generieke
                            // Object_clone-symbool (zie CallTargets): dezelfde
                            // normalisatie als de emissie, zodat declaratie en
                            // aanroep hetzelfde symbool delen.
                            final IRInstruction.Call call = this.classLayouts.canonicalize(
                                    CallTargets.normalize(raw));
                            if (call.function() != null
                                && !call.function().endsWith("_super")
                                && !CallTargets.isInit(call.function())
                                // Per parameterlijst kijken, niet per naam: de
                                // overloads (bv. de zeven println-varianten)
                                // delen de IR-functienaam.
                                && !globalValueMap.containsKey("@" + FnKeys.fnKey(
                                        call.function(), FnKeys.callParams(call)))
                                // Alleen een naam uitbreiden die een eerdere
                                // ad-hoc extern zelf heeft aangemaakt. Is de naam
                                // al vanuit een echte IRFunction gedeclareerd,
                                // dan zou een ad-hoc extern die echte functie
                                // met een verkeerde signatuur overschrijven —
                                // de call sprong dan naar een lege extern stub.
                                && (functions.isAdHocExternal(call.function())
                                    || !globalValueMap.containsKey("@" + call.function()))
                                // Gedeclareerd onder de simple-owner naam: niet
                                // opnieuw als extern verklaren, dat zou de echte
                                // functie overschrijven met een verkeerde signatuur.
                                && this.classLayouts.resolveFunction(call.function()) == null) {
                                functions.declareSignature(call);
                            }
                        }
                    }
                }
            }
        }

        tp = lap(timing, "late externals", tp);
        // 3. Objectmodel (struct-layouts + type-info + vtable/itable) — na
        //    signaturen. Ouders vóór kinderen binnen één registerAll.
        this.classLayouts.registerAll(mod, modules);
        if (Boolean.getBoolean("nabu.closureStats")) {
            System.err.println("[nabu/LLVM] dead-field elimination: " + this.classLayouts.eliminatedFieldCount()
                    + " instance fields left out of object structs");
        }
        emitStringMeta();
        emitPropertiesMeta();
        emitEnumTable(modules);
        emitCtorTable(modules);
        emitClassFlagsTable(modules);
        emitStaticFieldTable(modules);
        emitMainClassName();
        emitExceptionTable(modules);
        emitPackageModuleTable();

        tp = lap(timing, "object model", tp);
        // 3.5 Reflectie-metadata (reflect-config-geregistreerde klassen):
        //     nabu_reflection_info-globals + @llvm.global_ctors-registratie.
        //     3.6 GC-init hoort in dezelfde ctor-array: één appending global
        //     per module, dus alles wat vóór main moet draaien staat hier.
        final ModuleCtors ctors = new ModuleCtors(ctx, mod);
        new ReflectionInfoEmitter(ctx, mod, globalValueMap,
                internalName -> instructions.classInitFunction(internalName, mod))
                .emit(mod, this.classLayouts, modules, reflectionRegistry, ctors);
        registerGcInit(ctors);
        registerObjectVtable(ctors);
        registerBootstrapInit(ctors);
        // <clinit>-functies draaien precies één keer (JLS §12.4): lazy via de
        // `.clinit.once`-bewaking bij toegang tot een statisch veld en aan het
        // begin van statische methoden en constructors, en daarnaast eager
        // vóór main voor klassen waarvan niet elke toegang bewaakt wordt
        // (source-klassen met korte eigenaarnamen). Eager wordt ook de
        // once-wrapper aangeroepen, niet de kale initializer: die draaide
        // anders twee keer, en de lazy run vond dan half-geïnitialiseerde of
        // gereset statische velden.
        registerClassInitCtors(ctors, modules);
        ctors.emit();

        tp = lap(timing, "reflection/ctors", tp);
    }

    /** The bodies of {@code modules[first, last)}, in chunks when there is a chunker. */
    public void emitBodies(List<IRModule> modules, int first, int last) {
        final boolean timing = Boolean.getBoolean("nabu.llvm.phaseTiming");
        long tp = System.nanoTime();
        // 4. Bodies
        long sinceChunk = 0;
        // Optimized chunks import the small functions of the whole program, so those come first.
        final java.util.Set<IRFunction> small = chunker != null && chunker.optimizes()
                ? emitSmallBodies(modules.subList(first, last))
                : java.util.Set.of();
        for (int index = first; index < last; index++) {
            final IRModule module = modules.get(index);
            for (IRFunction fn : module.functions()) {
                if (small.contains(fn)) {
                    continue;
                }
                final long size = worker.emitBody(fn);
                if (chunker != null) {
                    sinceChunk += size;
                }
            }
            if (chunker != null && sinceChunk >= chunkInstructions) {
                flushChunk();
                sinceChunk = 0;
            }
        }

        tp = lap(timing, "bodies", tp);
        worker.finishDebugInfo();
    }

    /** A function with at most this many IR instructions is copied into the chunks that call it. */
    private static final int IMPORT_LIMIT = Integer.getInteger("nabu.llvm.importIrInstructions", 24);

    private java.util.Set<IRFunction> emitSmallBodies(final List<IRModule> modules) {
        final java.util.Set<IRFunction> small =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (final IRModule module : modules) {
            for (final IRFunction fn : module.functions()) {
                if (!fn.isExternal()
                        && fn.blocks().stream().mapToInt(block -> block.instructions().size()).sum() <= IMPORT_LIMIT) {
                    small.add(fn);
                    worker.emitBody(fn);
                }
            }
        }
        worker.finishDebugInfo();
        try {
            chunker.flushImports();
        } catch (final io.github.potjerodekool.nabu.util.CompileException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        return small;
    }

    /** What comes after the bodies: the array class table. Only the primary worker emits it. */
    public void emitTail() {
        if (Boolean.getBoolean("nabu.closureStats")) {
            System.err.println("[closureStats] devirtualized calls: virtual " + InstructionEmitter.DEVIRTUALIZED[0]
                    + " (indirect " + InstructionEmitter.VIRTUAL_CALLS[0] + "), interface "
                    + InstructionEmitter.DEVIRTUALIZED[1] + " (indirect " + InstructionEmitter.INTERFACE_CALLS[0] + ")");
        }
        // 5. Array classes, after the bodies that allocate the arrays.
        emitArrayTypeTable(instructions.arrayTypeNames());
    }

    private void flushChunk() {
        final long t = System.nanoTime();
        worker.finishDebugInfo();
        try {
            chunker.flush();
        } catch (final io.github.potjerodekool.nabu.util.CompileException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        if (Boolean.getBoolean("nabu.llvm.phaseTiming")) {
            System.err.println("[LLVMModuleEmitter] chunk " + chunker.objects().size() + ": "
                    + (System.nanoTime() - t) / 1_000_000L + " ms; " + InstructionEmitter.nullCheckStats()
                    + "; constructors " + FunctionEmitter.CTORS.get()
                    + ", with a release fence " + FunctionEmitter.CTORS_FENCED.get());
        }
    }

    private static long lap(final boolean on, final String phase, final long since) {
        final long now = System.nanoTime();
        if (on) {
            System.err.println("[LLVMModuleEmitter] " + phase + ": " + (now - since) / 1_000_000L + " ms");
        }
        return now;
    }

    /**
     * Emits {@code nabu_package_modules} and {@code nabu_package_module_count}: for each package of the JDK
     * the module and class loader of its classes, as the JVM words them in the message of a ClassCastException.
     */
    private void emitPackageModuleTable() {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> memberTypes = new PointerPointer<>(2);
        memberTypes.put(0, ptrType);
        memberTypes.put(1, ptrType);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, memberTypes, 2, 0);
        final List<LLVMValueRef> entries = new java.util.ArrayList<>();
        for (final var reference : java.lang.module.ModuleFinder.ofSystem().findAll().stream()
                .sorted(java.util.Comparator.comparing(module -> module.descriptor().name()))
                .toList()) {
            final String module = reference.descriptor().name();
            final String loader = ModuleLayer.boot().findModule(module)
                    .map(found -> found.getClassLoader() == null ? "bootstrap" : found.getClassLoader().getName())
                    .orElse("platform");
            final LLVMValueRef where = privateString(".module.of." + module,
                    "module " + module + " of loader '" + loader + "'");
            for (final String packageName : new java.util.TreeSet<>(reference.descriptor().packages())) {
                final LLVMValueRef[] fields = {
                        privateString(".module.package." + entries.size(), packageName.replace('.', '/')),
                        where};
                entries.add(LLVMConstNamedStruct(entryType, new PointerPointer<>(fields), fields.length));
            }
        }
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            elems.put(i, entries.get(i));
        }
        final LLVMValueRef table = LLVMAddGlobal(mod, LLVMArrayType(entryType, entries.size()),
                new BytePointer("nabu_package_modules"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, entries.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx),
                new BytePointer("nabu_package_module_count"));
        LLVMSetInitializer(count, LLVMConstInt(LLVMInt32TypeInContext(ctx), entries.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    private LLVMValueRef privateString(final String symbol, final String value) {
        final LLVMValueRef str = LLVMConstStringInContext(ctx, new BytePointer(value), value.length(), 0);
        final LLVMValueRef global = LLVMAddGlobal(mod, LLVMTypeOf(str), new BytePointer(symbol));
        LLVMSetLinkage(global, LLVMPrivateLinkage);
        LLVMSetGlobalConstant(global, 1);
        LLVMSetInitializer(global, str);
        return global;
    }

    /**
     * Emits {@code nabu_array_type_names} (index 0 is null, "unknown") and
     * {@code nabu_array_type_count}: the JVM names of the allocated array
     * types, indexed as in the upper bits of each array's element-size word.
     */
    private void emitArrayTypeTable(final List<String> names) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> elems = new PointerPointer<>(names.size() + 1);
        elems.put(0, LLVMConstNull(ptrType));
        for (int i = 0; i < names.size(); i++) {
            final String name = names.get(i);
            final LLVMValueRef str = LLVMConstStringInContext(ctx, new BytePointer(name), name.length(), 0);
            final LLVMValueRef global = LLVMAddGlobal(mod, LLVMTypeOf(str), new BytePointer(".array.type." + i));
            LLVMSetLinkage(global, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(global, 1);
            LLVMSetInitializer(global, str);
            elems.put(i + 1, global);
        }
        final LLVMTypeRef arrayType = LLVMArrayType(ptrType, names.size() + 1);
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_array_type_names"));
        LLVMSetInitializer(table, LLVMConstArray(ptrType, elems, names.size() + 1));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx),
                new BytePointer("nabu_array_type_count"));
        LLVMSetInitializer(count, LLVMConstInt(LLVMInt32TypeInContext(ctx), names.size() + 1, 0));
        LLVMSetGlobalConstant(count, 1);
    }

    /**
     * Geeft elke JDK-functie die wél wordt aangeroepen maar nergens een
     * definitie heeft (een native methode, een signature-polymorfe
     * MethodHandle/VarHandle-aanroep, ...) een stub die bij aanroep
     * {@code nabu_unresolved(naam)} aanroept. Zonder definitie faalt de link
     * op een undefined reference, ook als het pad nooit wordt uitgevoerd.
     *
     * <p>Symbolen die de C-runtime levert blijven extern.
     *
     * @return de namen die een stub kregen, gesorteerd.
     */
    public List<String> stubUnresolvedSymbols() {
        final java.util.Set<String> runtime = io.github.potjerodekool.nabu.backend.ir.optimize.RuntimeSymbols.load();
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> trapParams = new PointerPointer<>(1);
        trapParams.put(0, ptrType);
        final LLVMTypeRef trapType = LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                trapParams, 1, 0);
        final LLVMValueRef trap = LLVMAddFunction(mod, "nabu_unresolved", trapType);
        final LLVMValueRef noClass = LLVMAddFunction(mod, "nabu_throw_no_class_def", trapType);

        final List<String> stubbed = new java.util.ArrayList<>();
        final LLVMBuilderRef stubBuilder = LLVMCreateBuilderInContext(ctx);
        for (LLVMValueRef fn = LLVMGetFirstFunction(mod); fn != null && !fn.isNull();
             fn = LLVMGetNextFunction(fn)) {
            if (LLVMIsDeclaration(fn) == 0 || LLVMGetIntrinsicID(fn) != 0) continue;
            final String name = LLVMGetValueName(fn).getString();
            // With chunks, the callers of a function are gone by now (and the function that was compiled in a chunk
            // is a declaration again): what was seen while they were there counts.
            if (chunker != null && chunker.compiledFunctions().contains(name)) continue;
            final var firstUse = LLVMGetFirstUse(fn);
            if ((firstUse == null || firstUse.isNull()) && (chunker == null || !chunker.usedDeclarations().contains(name))) continue;
            // Only members of Java classes. A symbol of the C runtime, libc or the GC has no dot in its name, and
            // neither has a member of a class in the default package: the closure knows that one.
            if (name.indexOf('.') < 0 && ClosureInfo.find(name) == null
                    || name.startsWith("llvm.") || runtime.contains(name)) {
                continue;
            }
            // Weak: a definition in the C runtime (a BIND of jcl_lite.c) replaces the stub when the program is
            // linked, so a missing JDK function can be added without compiling the whole program again.
            LLVMSetLinkage(fn, LLVMWeakAnyLinkage);
            LLVMPositionBuilderAtEnd(stubBuilder,
                    LLVMAppendBasicBlockInContext(ctx, fn, new BytePointer("entry")));
            final LLVMValueRef symbolName = LLVMBuildGlobalStringPtr(stubBuilder,
                    new BytePointer(name), new BytePointer(".unresolved.name"));
            final PointerPointer<Pointer> args = new PointerPointer<>(1);
            args.put(0, symbolName);
            final boolean nativeSetup = (name.endsWith("_registerNatives")
                    || name.endsWith("_initIDs"))
                    && LLVMGetTypeKind(LLVMGetReturnType(LLVMGlobalGetValueType(fn)))
                            == LLVMVoidTypeKind;
            if (nativeSetup) {
                // Koppelt in een JVM de native methoden van de klasse aan hun
                // implementatie; hier valt er niets te koppelen. Wordt vanuit
                // <clinit> aangeroepen, dus afbreken zou elk programma bij
                // het opstarten stoppen.
                LLVMBuildRetVoid(stubBuilder);
                continue;
            }
            final ClosureInfo.Method method = ClosureInfo.find(name);
            if (method != null && method.kind() == ClosureInfo.Kind.ABSENT) {
                // A class that is not on the class path: fail as the JVM does, with an error that can be caught.
                final String owner = method.node().substring(0, method.node().lastIndexOf('.'));
                args.put(0, LLVMBuildGlobalStringPtr(stubBuilder, new BytePointer(owner), new BytePointer(".absent.name")));
                LLVMBuildCall2(stubBuilder, trapType, noClass, args, 1, "");
            } else {
                LLVMBuildCall2(stubBuilder, trapType, trap, args, 1, "");
            }
            LLVMBuildUnreachable(stubBuilder);
            java.lang.ref.Reference.reachabilityFence(args);
            stubbed.add(name);
        }
        LLVMDisposeBuilder(stubBuilder);
        java.lang.ref.Reference.reachabilityFence(trapParams);
        java.util.Collections.sort(stubbed);
        return stubbed;
    }

    /**
     * Emitteert {@code nabu_string_meta} (type-info, vtable en itable van
     * java.lang.String) voor de C-runtime en schakelt string-literals over op
     * echte String-objecten. Zonder meegecompileerde String blijft alles
     * nul en blijven strings C-strings.
     */
    private void emitStringMeta() {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final ClassLayouts.ClassLayout layout = this.classLayouts.getFor(
                new io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr(
                        io.github.potjerodekool.nabu.backend.ir.types.IRType.I8,
                        "Ljava/lang/String;"));
        LLVMValueRef typeInfo = LLVMGetNamedGlobal(mod,
                new BytePointer("_ZNabujava_lang_StringEtype_info"));
        if (typeInfo != null && typeInfo.isNull()) typeInfo = null;
        final boolean compiled = layout != null && layout.vtableGlobal != null
                && typeInfo != null;

        final LLVMValueRef nullPtr = LLVMConstNull(ptrType);
        final LLVMValueRef[] fields = {
                compiled ? typeInfo : nullPtr,
                compiled ? layout.vtableGlobal : nullPtr,
                compiled && layout.itableGlobal != null ? layout.itableGlobal : nullPtr};
        final LLVMValueRef init = LLVMConstStructInContext(ctx,
                new PointerPointer<>(fields), fields.length, 0);
        final LLVMValueRef meta = LLVMAddGlobal(mod, LLVMTypeOf(init),
                new BytePointer("nabu_string_meta"));
        LLVMSetInitializer(meta, init);
        LLVMSetGlobalConstant(meta, 1);

        if (compiled) {
            constants.setStringLayout(layout.structType, this.classLayouts.objectHeaderType(),
                    typeInfo, layout.vtableGlobal, layout.itableGlobal);
        }
    }

    /**
     * Emitteert {@code nabu_properties_meta}: alles wat de C-runtime nodig
     * heeft om voor {@code System.getProperties()} een échte, uit bytecode
     * gecompileerde {@code java.util.Properties} te bouwen — type-info,
     * vtable, itable, objectgrootte, de no-arg-constructor en
     * {@code setProperty(String, String)}.
     *
     * <p>Een runtime-eigen Properties-object (alleen header plus state-slot)
     * kreeg de vtable van Object; de gecompileerde aanroepers dispatchen via
     * de vtable van Properties en sprongen dan naar slot 28 van een te korte
     * tabel. Ontbreekt iets (Properties niet bereikt), dan blijft alles nul
     * en valt de runtime terug op haar eigen object.
     */
    private void emitPropertiesMeta() {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        final ClassLayouts.ClassLayout layout = this.classLayouts.getFor(
                new io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr(
                        io.github.potjerodekool.nabu.backend.ir.types.IRType.I8,
                        "Ljava/util/Properties;"));
        LLVMValueRef typeInfo = LLVMGetNamedGlobal(mod,
                new BytePointer("_ZNabujava_util_PropertiesEtype_info"));
        if (typeInfo != null && typeInfo.isNull()) typeInfo = null;
        final LLVMValueRef ctor = definedFunction("java/util/Properties",
                "java.util.Properties_init", List.of());
        final LLVMValueRef setProperty = definedFunction("java/util/Properties",
                "java.util.Properties_setProperty", List.of("Ljava/lang/String;", "Ljava/lang/String;"));
        final LLVMValueRef getProperty = definedFunction("java/util/Properties",
                "java.util.Properties_getProperty", List.of("Ljava/lang/String;"));
        final LLVMValueRef remove = definedFunction("java/util/Properties",
                "java.util.Properties_remove", List.of("Ljava/lang/Object;"));
        final boolean compiled = layout != null && layout.vtableGlobal != null
                && typeInfo != null && ctor != null && setProperty != null && getProperty != null && remove != null;

        final LLVMValueRef nullPtr = LLVMConstNull(ptrType);
        long size = 0;
        if (compiled) {
            final LLVMTargetDataRef dl = LLVMCreateTargetData(new BytePointer(ClassLayouts.DATA_LAYOUT));
            size = LLVMABISizeOfType(dl, layout.structType);
            LLVMDisposeTargetData(dl);
        }
        final LLVMValueRef[] fields = {
                compiled ? typeInfo : nullPtr,
                compiled ? layout.vtableGlobal : nullPtr,
                compiled && layout.itableGlobal != null ? layout.itableGlobal : nullPtr,
                LLVMConstInt(i64, size, 0),
                compiled ? ctor : nullPtr,
                compiled ? setProperty : nullPtr,
                compiled ? getProperty : nullPtr,
                compiled ? remove : nullPtr};
        final LLVMValueRef init = LLVMConstStructInContext(ctx,
                new PointerPointer<>(fields), fields.length, 0);
        final LLVMValueRef meta = LLVMAddGlobal(mod, LLVMTypeOf(init),
                new BytePointer("nabu_properties_meta"));
        LLVMSetInitializer(meta, init);
        LLVMSetGlobalConstant(meta, 1);
    }

    /**
     * Emits {@code nabu_class_flags} ({@code { i8* internalName, i32 flags }}) and {@code nabu_class_flag_count}: what
     * {@code Class.isInterface}, {@code isAnnotation}, {@code getModifiers} and {@code isRecord} answer for the classes
     * of the program. The flags are those of a class file (public 0x1, final 0x10, interface 0x200, abstract 0x400,
     * synthetic 0x1000, annotation 0x2000, enum 0x4000) plus 0x10000 for a record.
     */
    private void emitClassFlagsTable(final List<IRModule> modules) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final PointerPointer<Pointer> memberTypes = new PointerPointer<>(2);
        memberTypes.put(0, ptrType);
        memberTypes.put(1, i32);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, memberTypes, 2, 0);
        // sorted by the bytes of the name: the runtime searches the table as it is
        final TreeMap<byte[], Integer> classes = new TreeMap<>(Arrays::compareUnsigned);
        for (final IRModule module : modules) {
            final String internalName = ClassLayouts.normalizeInternalName(module.name);
            if (internalName == null || classes.containsKey(internalName.getBytes(StandardCharsets.UTF_8))) {
                continue;
            }
            int flags = 0;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.PUBLIC)) flags |= 0x0001;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.FINAL)) flags |= 0x0010;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.STATIC)) flags |= 0x0008;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.INTERFACE)) flags |= 0x0200 | 0x0400;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.ABSTRACT)) flags |= 0x0400;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.SYNTHETIC)) flags |= 0x1000;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.ANNOTATION)) flags |= 0x2000;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.ENUM)) flags |= 0x4000;
            if (flag(module, io.github.potjerodekool.nabu.lang.Flags.RECORD)
                    || (module.superType() instanceof io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr p
                        && "Ljava/lang/Record;".equals(p.jvmDescriptor()))) {
                flags |= 0x10000;
            }
            // An enum (without constant bodies) and a record are implicitly final.
            if ((flags & (0x4000 | 0x10000)) != 0 && (flags & 0x0400) == 0) {
                flags |= 0x0010;
            }
            classes.put(internalName.getBytes(StandardCharsets.UTF_8), flags);
        }
        final List<LLVMValueRef> entries = new java.util.ArrayList<>();
        for (final var entry : classes.entrySet()) {
            final LLVMValueRef nameStr = LLVMConstStringInContext(ctx, new BytePointer(entry.getKey()),
                    entry.getKey().length, 0);
            final LLVMValueRef nameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(nameStr),
                    new BytePointer(".flags.name." + entries.size()));
            LLVMSetLinkage(nameGlobal, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(nameGlobal, 1);
            LLVMSetInitializer(nameGlobal, nameStr);
            final LLVMValueRef[] fields = {nameGlobal, LLVMConstInt(i32, entry.getValue(), 0)};
            entries.add(LLVMConstNamedStruct(entryType, new PointerPointer<>(fields), fields.length));
        }
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            elems.put(i, entries.get(i));
        }
        final LLVMTypeRef arrayType = LLVMArrayType(entryType, entries.size());
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_class_flags"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, entries.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, i32, new BytePointer("nabu_class_flag_count"));
        LLVMSetInitializer(count, LLVMConstInt(i32, entries.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    /**
     * Emits {@code nabu_static_fields} ({@code { i8* symbol, ptr address }}, sorted by the bytes of the symbol
     * {@code <class>_<field>}) and {@code nabu_static_field_count}: what {@code Class.getDeclaredField} needs for a
     * static field without reflection data. Without it the runtime read and sorted the symbol table of the
     * executable at the first such call, during the start of a server.
     */
    private void emitStaticFieldTable(final List<IRModule> modules) {
        final TreeMap<byte[], LLVMValueRef> fields = new TreeMap<>(Arrays::compareUnsigned);
        for (final IRModule module : modules) {
            for (final var global : module.globals().values()) {
                if (!global.isStatic() || global.initializer() instanceof IRValue.ConstString) {
                    continue;
                }
                final LLVMValueRef value = globalValueMap.get("@" + global.name());
                if (value != null && !value.isNull() && LLVMIsAGlobalVariable(value) != null) {
                    fields.put(global.name().getBytes(StandardCharsets.UTF_8), value);
                }
            }
        }
        final LLVMTypeRef ptr = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final PointerPointer<Pointer> types = new PointerPointer<>(2);
        types.put(0, ptr);
        types.put(1, ptr);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, types, 2, 0);
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, fields.size()));
        int index = 0;
        for (final var field : fields.entrySet()) {
            final LLVMValueRef nameStr = LLVMConstStringInContext(ctx,
                    new BytePointer(field.getKey()), field.getKey().length, 0);
            final LLVMValueRef nameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(nameStr),
                    new BytePointer(".static.name." + index));
            LLVMSetLinkage(nameGlobal, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(nameGlobal, 1);
            LLVMSetInitializer(nameGlobal, nameStr);
            final LLVMValueRef[] entry = {nameGlobal, field.getValue()};
            elems.put(index++, LLVMConstNamedStruct(entryType, new PointerPointer<>(entry), entry.length));
        }
        final LLVMTypeRef arrayType = LLVMArrayType(entryType, fields.size());
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_static_fields"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, fields.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, i32, new BytePointer("nabu_static_field_count"));
        LLVMSetInitializer(count, LLVMConstInt(i32, fields.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    private String mainClassName;

    /** The internal name of the class with the entry point; {@code nabu_main_class_name} holds it. */
    public void setMainClassName(final String mainClassName) {
        this.mainClassName = mainClassName;
    }

    /**
     * Emits {@code nabu_main_class_name}, the class with {@code main}: a native program has no stack to find it in
     * ({@code StackWalker}, which Spring Boot uses to deduce its main application class).
     */
    private void emitMainClassName() {
        final String name = mainClassName != null ? ClassLayouts.normalizeInternalName(mainClassName) : null;
        if (name == null) {
            return;
        }
        final LLVMValueRef text = LLVMConstStringInContext(ctx, new BytePointer(name), name.length(), 0);
        final LLVMValueRef global = LLVMAddGlobal(mod, LLVMTypeOf(text), new BytePointer("nabu_main_class_name"));
        LLVMSetInitializer(global, text);
        LLVMSetGlobalConstant(global, 1);
    }

    private static boolean flag(final IRModule module, final long flag) {
        return io.github.potjerodekool.nabu.lang.Flags.hasFlag(module.flags, flag);
    }

    /**
     * Emitteert {@code nabu_ctor_table} ({@code { i8* internalName, ptr type,
     * ptr vtable, ptr itable, i64 size, ptr init }} per instantieerbare
     * klasse met een no-arg-constructor) en {@code nabu_ctor_count}. Daarmee
     * implementeert de runtime {@code Constructor.newInstance()} en
     * {@code Class.newInstance()} (Class en Constructor zijn VM-gebonden) door
     * een echt, gecompileerd object te bouwen. De JDK instantieert zo o.a. zijn
     * locale-provider-adapters ({@code LocaleProviderAdapter.forType}), wat
     * String.format met {@code %d} nodig heeft.
     */
    private void emitCtorTable(final List<IRModule> modules) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        // { i8* name, i8* type, i64 size, i8* init } — vtable/itable in type_info
        final PointerPointer<Pointer> memberTypes = new PointerPointer<>(4);
        memberTypes.put(0, ptrType);
        memberTypes.put(1, ptrType);
        memberTypes.put(2, i64);
        memberTypes.put(3, ptrType);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, memberTypes, 4, 0);
        Reference.reachabilityFence(memberTypes);
        final List<LLVMValueRef> entries = new java.util.ArrayList<>();
        final java.util.Set<String> seen = new java.util.HashSet<>();
        final LLVMTargetDataRef dl = LLVMCreateTargetData(new BytePointer(ClassLayouts.DATA_LAYOUT));
        int index = 0;
        for (final IRModule module : modules) {
            if (io.github.potjerodekool.nabu.lang.Flags.hasFlag(module.flags, io.github.potjerodekool.nabu.lang.Flags.ABSTRACT)
                    || io.github.potjerodekool.nabu.lang.Flags.hasFlag(module.flags, io.github.potjerodekool.nabu.lang.Flags.INTERFACE)) {
                continue;
            }
            final String internalName = ClassLayouts.normalizeInternalName(module.name);
            if (internalName == null || !seen.add(internalName)) {
                continue;
            }
            final IRFunction init = module.functions().stream()
                    .filter(fn -> fn.name != null && fn.name.endsWith("_init") && fn.isConstructor()
                            && fn.params.size() == 1 && !fn.isExternal() && !fn.blocks().isEmpty())
                    .findFirst().orElse(null);
            if (init == null) {
                continue;
            }
            final LLVMValueRef initValue = this.classLayouts.functionValue(init);
            final ClassLayouts.ClassLayout layout = this.classLayouts.getFor(
                    new io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr(
                            io.github.potjerodekool.nabu.backend.ir.types.IRType.I8,
                            "L" + internalName + ";"));
            LLVMValueRef typeInfo = LLVMGetNamedGlobal(mod,
                    new BytePointer("_ZNabu" + this.classLayouts.typeSymbol(internalName) + "Etype_info"));
            if (initValue == null || initValue.isNull() || layout == null
                    || typeInfo == null || typeInfo.isNull()) {
                continue;
            }
            final LLVMValueRef nameStr = LLVMConstStringInContext(ctx, new BytePointer(internalName),
                    internalName.length(), 0);
            final LLVMValueRef nameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(nameStr),
                    new BytePointer(".ctor.name." + (index++)));
            LLVMSetLinkage(nameGlobal, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(nameGlobal, 1);
            LLVMSetInitializer(nameGlobal, nameStr);
            // vtable/itable are in type_info now; entry only needs name, type, size, init
            final LLVMValueRef[] fields = {
                    nameGlobal,
                    typeInfo,
                    LLVMConstInt(i64, LLVMABISizeOfType(dl, layout.structType), 0),
                    initValue};
            entries.add(LLVMConstNamedStruct(entryType, new PointerPointer<>(fields), fields.length));
        }
        LLVMDisposeTargetData(dl);
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            elems.put(i, entries.get(i));
        }
        final LLVMTypeRef arrayType = LLVMArrayType(entryType, entries.size());
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_ctor_table"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, entries.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx), new BytePointer("nabu_ctor_count"));
        LLVMSetInitializer(count, LLVMConstInt(LLVMInt32TypeInContext(ctx), entries.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    /**
     * Emits {@code nabu_exception_table} ({@code { i8* internalName, ptr type,
     * ptr vtable, ptr itable, i64 size, ptr init(self, String) }}) and
     * {@code nabu_exception_count} for the exceptions the C runtime throws
     * itself ({@link io.github.potjerodekool.nabu.backend.RuntimeExceptions}),
     * so that {@code nabu_new_exception} creates real objects. Before, the
     * runtime allocated a header-only shell, and {@code getMessage()} on a
     * caught exception read past its end.
     */
    private void emitExceptionTable(final List<IRModule> modules) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        // { i8* name, i8* type, i64 size, i8* init } — vtable/itable in type_info
        final PointerPointer<Pointer> memberTypes = new PointerPointer<>(4);
        memberTypes.put(0, ptrType);
        memberTypes.put(1, ptrType);
        memberTypes.put(2, i64);
        memberTypes.put(3, ptrType);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, memberTypes, 4, 0);
        Reference.reachabilityFence(memberTypes);
        final List<LLVMValueRef> entries = new java.util.ArrayList<>();
        final java.util.Set<String> wanted = new java.util.HashSet<>(
                io.github.potjerodekool.nabu.backend.RuntimeExceptions.CLASSES);
        final LLVMTargetDataRef dl = LLVMCreateTargetData(new BytePointer(ClassLayouts.DATA_LAYOUT));
        int index = 0;
        for (final IRModule module : modules) {
            final String internalName = ClassLayouts.normalizeInternalName(module.name);
            if (internalName == null || !wanted.remove(internalName)) {
                continue;
            }
            final IRFunction init = module.functions().stream()
                    .filter(fn -> fn.name != null && fn.name.endsWith("_init") && fn.isConstructor()
                            && fn.params.size() == 2 && !fn.isExternal() && !fn.blocks().isEmpty()
                            && fn.params.get(1).type() instanceof io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr p
                            && "Ljava/lang/String;".equals(p.jvmDescriptor()))
                    .findFirst().orElse(null);
            if (init == null) {
                continue;
            }
            final LLVMValueRef initValue = this.classLayouts.functionValue(init);
            final ClassLayouts.ClassLayout layout = this.classLayouts.getFor(
                    new io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr(
                            io.github.potjerodekool.nabu.backend.ir.types.IRType.I8,
                            "L" + internalName + ";"));
            final LLVMValueRef typeInfo = LLVMGetNamedGlobal(mod,
                    new BytePointer("_ZNabu" + this.classLayouts.typeSymbol(internalName) + "Etype_info"));
            if (initValue == null || initValue.isNull() || layout == null
                    || typeInfo == null || typeInfo.isNull()) {
                continue;
            }
            final LLVMValueRef nameStr = LLVMConstStringInContext(ctx, new BytePointer(internalName),
                    internalName.length(), 0);
            final LLVMValueRef nameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(nameStr),
                    new BytePointer(".exception.name." + (index++)));
            LLVMSetLinkage(nameGlobal, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(nameGlobal, 1);
            LLVMSetInitializer(nameGlobal, nameStr);
            // vtable/itable are in type_info now; entry only needs name, type, size, init
            final LLVMValueRef[] fields = {
                    nameGlobal,
                    typeInfo,
                    LLVMConstInt(i64, LLVMABISizeOfType(dl, layout.structType), 0),
                    initValue};
            entries.add(LLVMConstNamedStruct(entryType, new PointerPointer<>(fields), fields.length));
        }
        LLVMDisposeTargetData(dl);
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            elems.put(i, entries.get(i));
        }
        final LLVMTypeRef arrayType = LLVMArrayType(entryType, entries.size());
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_exception_table"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, entries.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx),
                new BytePointer("nabu_exception_count"));
        LLVMSetInitializer(count, LLVMConstInt(LLVMInt32TypeInContext(ctx), entries.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    /**
     * Emitteert {@code nabu_enum_table} ({@code { i8* internalName, ptr values }}
     * per enum-klasse) en {@code nabu_enum_count}: daarmee implementeert de
     * runtime Class.isEnum/getEnumConstants (Class is VM-gebonden) door de
     * echte, gecompileerde {@code values()} aan te roepen. Enum.valueOf — o.a.
     * picocli's TraceLevel en enum-opties — loopt daarlangs (zie
     * EnumSubstitution).
     */
    private void emitEnumTable(final List<IRModule> modules) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> memberTypes = new PointerPointer<>(2);
        memberTypes.put(0, ptrType);
        memberTypes.put(1, ptrType);
        final LLVMTypeRef entryType = LLVMStructTypeInContext(ctx, memberTypes, 2, 0);
        final List<LLVMValueRef> entries = new java.util.ArrayList<>();
        int index = 0;
        for (final IRModule module : modules) {
            if (!io.github.potjerodekool.nabu.lang.Flags.hasFlag(module.flags, io.github.potjerodekool.nabu.lang.Flags.ENUM)) {
                continue;
            }
            final IRFunction values = module.functions().stream()
                    .filter(fn -> fn.name != null && fn.name.endsWith("_values") && fn.params.isEmpty()
                            && !fn.blocks().isEmpty()
                            && io.github.potjerodekool.nabu.lang.Flags.hasFlag(fn.getFlags(),
                                    io.github.potjerodekool.nabu.lang.Flags.STATIC))
                    .findFirst().orElse(null);
            final LLVMValueRef fnValue = values != null ? this.classLayouts.functionValue(values) : null;
            if (fnValue == null || fnValue.isNull()) {
                continue;
            }
            final String internalName = ClassLayouts.normalizeInternalName(module.name);
            final LLVMValueRef nameStr = LLVMConstStringInContext(ctx, new BytePointer(internalName),
                    internalName.length(), 0);
            final LLVMValueRef nameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(nameStr),
                    new BytePointer(".enum.name." + (index++)));
            LLVMSetLinkage(nameGlobal, LLVMPrivateLinkage);
            LLVMSetGlobalConstant(nameGlobal, 1);
            LLVMSetInitializer(nameGlobal, nameStr);
            final PointerPointer<Pointer> members = new PointerPointer<>(2);
            members.put(0, nameGlobal);
            members.put(1, fnValue);
            entries.add(LLVMConstNamedStruct(entryType, members, 2));
        }
        final PointerPointer<Pointer> elems = new PointerPointer<>(Math.max(1, entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            elems.put(i, entries.get(i));
        }
        final LLVMTypeRef arrayType = LLVMArrayType(entryType, entries.size());
        final LLVMValueRef table = LLVMAddGlobal(mod, arrayType, new BytePointer("nabu_enum_table"));
        LLVMSetInitializer(table, LLVMConstArray(entryType, elems, entries.size()));
        LLVMSetGlobalConstant(table, 1);
        final LLVMValueRef count = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx), new BytePointer("nabu_enum_count"));
        LLVMSetInitializer(count, LLVMConstInt(LLVMInt32TypeInContext(ctx), entries.size(), 0));
        LLVMSetGlobalConstant(count, 1);
    }

    /**
     * De LLVM-functie van de instantiemethode {@code name} van
     * {@code ownerInternalName} met precies deze expliciete parametertypes
     * (JVM-descriptors; een primitief als {@code "Z"} e.d.), mits het module
     * haar met een body definieert; anders null (een declaratie zonder body
     * wordt later een abort-stub). Overloads delen de IR-naam, dus de keuze
     * gaat op de parameters.
     */
    private LLVMValueRef definedFunction(final String ownerInternalName,
                                         final String name,
                                         final List<String> paramDescriptors) {
        final IRModule owner = this.classLayouts.moduleOf(ownerInternalName);
        if (owner == null) {
            return null;
        }
        for (final IRFunction fn : owner.functions()) {
            if (!name.equals(fn.name) || fn.isExternal() || fn.blocks().isEmpty()
                    || fn.params.size() != paramDescriptors.size() + 1) {
                continue;
            }
            boolean matches = true;
            for (int i = 0; i < paramDescriptors.size() && matches; i++) {
                matches = paramDescriptors.get(i).equals(descriptorOf(fn.params.get(i + 1).type()));
            }
            if (matches) {
                final LLVMValueRef value = this.classLayouts.functionValue(fn);
                return value != null && !value.isNull() ? value : null;
            }
        }
        return null;
    }

    private static String descriptorOf(final io.github.potjerodekool.nabu.backend.ir.types.IRType type) {
        if (type instanceof io.github.potjerodekool.nabu.backend.ir.types.IRType.Ptr p) {
            return p.jvmDescriptor();
        }
        if (type instanceof io.github.potjerodekool.nabu.backend.ir.types.IRType.Bool) {
            return "Z";
        }
        if (type instanceof io.github.potjerodekool.nabu.backend.ir.types.IRType.Int i) {
            return switch (i.bits()) {
                case 8 -> "B";
                case 16 -> "S";
                case 64 -> "J";
                default -> "I";
            };
        }
        return null;
    }

    /**
     * Roept de gesynthetiseerde {@code nabu.runtime.Bootstrap.init()} aan
     * (zie BytecodeReachabilityCompiler.BOOTSTRAP_CLASS): het deel van
     * {@code System.initPhase1} dat de JDK-bytecode nodig heeft — de
     * JavaLangAccess-implementatie en System.out/err — als bytecode. Draait
     * vóór de {@code <clinit>}s; zonder bytecode-sluiting bestaat de functie
     * niet en gebeurt er niets.
     */
    /**
     * Eén module-constructor per source-klasse met een {@code <clinit>}: haar
     * once-wrapper. Uit bytecode gecompileerde klassen ({@code pkg.Owner_clinit})
     * zijn volledig bewaakt en initialiseren puur lazy, zoals op de JVM: eager
     * draaiden anders ook initializers van JDK-klassen die het programma nooit
     * gebruikt (DateTimeFormatterBuilder.<clinit> gooide InternalError).
     */
    private void registerClassInitCtors(final ModuleCtors ctors, final List<IRModule> modules) {
        for (final IRModule module : modules) {
            final boolean hasClinit = module.functions().stream()
                    .anyMatch(fn -> fn.name != null && !fn.blocks().isEmpty() && fn.params.isEmpty()
                            && fn.name.contains("<clinit>"));
            if (!hasClinit) {
                continue;
            }
            final LLVMValueRef once = instructions.classInitFunction(
                    ClassLayouts.normalizeInternalName(module.name), mod);
            if (once != null && !once.isNull()) {
                ctors.add(once);
            }
        }
    }

    private void registerBootstrapInit(final ModuleCtors ctors) {
        final IRModule bootstrap = this.classLayouts.moduleOf("nabu/runtime/Bootstrap");
        if (bootstrap == null) {
            return;
        }
        final IRFunction init = bootstrap.functions().stream()
                .filter(fn -> fn.name.equals("nabu.runtime.Bootstrap_" + MethodSymbols.INIT_METHOD) && fn.params.isEmpty()
                        && !fn.blocks().isEmpty())
                .findFirst().orElse(null);
        final LLVMValueRef initFn = init != null ? this.classLayouts.functionValue(init) : null;
        if (initFn == null || initFn.isNull()) {
            return;
        }
        ctors.add(initFn);
    }

    private void declareRuntimeHelpers() {
        LLVMTypeRef i8ptr = LLVMPointerTypeInContext(ctx, 0);
        LLVMTypeRef i64   = LLVMInt64TypeInContext(ctx);

        // --- InstanceOf (altijd nodig) ---
        // int nabu_instanceof(void* obj, i8* type_name). Let op: de retourtype
        // is i32 — de C-functie retourneert een int (0/1), en de emitter
        // trunct die naar i1.
        PointerPointer<Pointer> instanceofParams = new PointerPointer<>(2);
        instanceofParams.put(0, i8ptr);
        instanceofParams.put(1, i8ptr);
        LLVMTypeRef instanceofFnType = LLVMFunctionType(LLVMInt32TypeInContext(ctx),
                instanceofParams, 2, 0);
        LLVMValueRef instanceofFn = LLVMAddFunction(mod,
                new BytePointer("nabu_instanceof"), instanceofFnType);
        LLVMSetLinkage(instanceofFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_instanceof", instanceofFn);
        // int nabu_instanceof_cached(void* obj, i8* type_name, i64* cache): as nabu_instanceof, the cache of the call site
        // remembers the answer for the last class it saw
        PointerPointer<Pointer> cachedParams = new PointerPointer<>(3);
        cachedParams.put(0, i8ptr);
        cachedParams.put(1, i8ptr);
        cachedParams.put(2, i8ptr);
        final LLVMValueRef instanceofCachedFn = LLVMAddFunction(mod, new BytePointer("nabu_instanceof_cached"),
                LLVMFunctionType(LLVMInt32TypeInContext(ctx), cachedParams, 3, 0));
        LLVMSetLinkage(instanceofCachedFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_instanceof_cached", instanceofCachedFn);

        // --- Throw (altijd nodig) ---
        PointerPointer<Pointer> throwParams = new PointerPointer<>(1);
        throwParams.put(0, i8ptr);
        LLVMTypeRef throwFnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), throwParams, 1, 0);
        LLVMValueRef throwFn = LLVMAddFunction(mod,
                new BytePointer("nabu_throw"), throwFnType);
        LLVMSetLinkage(throwFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_throw", throwFn);

        // --- Catch (altijd nodig voor exception handling) ---
        // void* nabu_catch(void* unwind_exc)
        PointerPointer<Pointer> catchParams = new PointerPointer<>(1);
        catchParams.put(0, i8ptr);
        LLVMTypeRef catchFnType = LLVMFunctionType(i8ptr, catchParams, 1, 0);
        LLVMValueRef catchFn = LLVMAddFunction(mod,
                new BytePointer("nabu_catch"), catchFnType);
        LLVMSetLinkage(catchFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_catch", catchFn);

        // --- CanCatch (catch type-filtering; altijd nodig) ---
        // int nabu_can_catch(void* obj, i8* type_name)
        PointerPointer<Pointer> canCatchParams = new PointerPointer<>(2);
        canCatchParams.put(0, i8ptr);
        canCatchParams.put(1, i8ptr);
        LLVMTypeRef canCatchFnType = LLVMFunctionType(LLVMInt32TypeInContext(ctx),
                canCatchParams, 2, 0);
        LLVMValueRef canCatchFn = LLVMAddFunction(mod,
                new BytePointer("nabu_can_catch"), canCatchFnType);
        LLVMSetLinkage(canCatchFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_can_catch", canCatchFn);

        // --- Resume (rethrow van een niet-gewipte exception) ---
        // void nabu_resume(void* unwind_exc): vervolgt de unwind van een
        // exception die dit landingspad bereikte, richting de omringende
        // handlers. Niet een nieuwe throw: die zou de same-frame handlers
        // overslaan. Zie runtime/nabu_runtime.h.
        PointerPointer<Pointer> resumeParams = new PointerPointer<>(1);
        resumeParams.put(0, i8ptr);
        LLVMTypeRef resumeFnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                resumeParams, 1, 0);
        LLVMValueRef resumeFn = LLVMAddFunction(mod,
                new BytePointer("nabu_resume"), resumeFnType);
        LLVMSetLinkage(resumeFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_resume", resumeFn);

        // --- MonitorEnter / MonitorExit (altijd nodig voor synchronized) ---
        PointerPointer<Pointer> monitorParams = new PointerPointer<>(1);
        monitorParams.put(0, i8ptr);
        LLVMTypeRef monitorFnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), monitorParams, 1, 0);
        LLVMValueRef monitorEnterFn = LLVMAddFunction(mod,
                new BytePointer("nabu_monitorenter"), monitorFnType);
        LLVMSetLinkage(monitorEnterFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_monitorenter", monitorEnterFn);

        LLVMValueRef monitorExitFn = LLVMAddFunction(mod,
                new BytePointer("nabu_monitorexit"), monitorFnType);
        LLVMSetLinkage(monitorExitFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_monitorexit", monitorExitFn);

        // --- class initialization: i32 nabu_clinit_begin(ptr state), void nabu_clinit_end(ptr state) ---
        LLVMValueRef clinitBeginFn = LLVMAddFunction(mod, new BytePointer("nabu_clinit_begin"),
                LLVMFunctionType(LLVMInt32TypeInContext(ctx), monitorParams, 1, 0));
        LLVMSetLinkage(clinitBeginFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_clinit_begin", clinitBeginFn);
        LLVMValueRef clinitEndFn = LLVMAddFunction(mod, new BytePointer("nabu_clinit_end"), monitorFnType);
        LLVMSetLinkage(clinitEndFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_clinit_end", clinitEndFn);

        // --- void nabu_spin_hint(i8* address): a volatile load; lets another thread run when it is a spin ---
        LLVMValueRef spinHintFn = LLVMAddFunction(mod,
                new BytePointer("nabu_spin_hint"), monitorFnType);
        LLVMSetLinkage(spinHintFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_spin_hint", spinHintFn);

        // --- void nabu_spin_hint_value(i8* address, i64 value): the same, with the value that was read ---
        final PointerPointer<Pointer> spinValueParams = new PointerPointer<>(2);
        spinValueParams.put(0, LLVMPointerTypeInContext(ctx, 0));
        spinValueParams.put(1, LLVMInt64TypeInContext(ctx));
        LLVMValueRef spinHintValueFn = LLVMAddFunction(mod, new BytePointer("nabu_spin_hint_value"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), spinValueParams, 2, 0));
        LLVMSetLinkage(spinHintValueFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_spin_hint_value", spinHintValueFn);
        Reference.reachabilityFence(spinValueParams);
        // --- nabu_spin_hints: compiled code calls the hint only while this is not 0 (threads that take turns) ---
        final LLVMValueRef spinHintsFlag = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx),
                new BytePointer("nabu_spin_hints"));
        LLVMSetLinkage(spinHintsFlag, LLVMExternalLinkage);
        globalValueMap.put("@nabu_spin_hints", spinHintsFlag);

        // --- The address range of the executable (set by the runtime before main; 0 until then): a virtual call on an
        // Object receiver sees an object, not an array, when its first word points in there ---
        for (final String name : new String[] {"nabu_image_lo", "nabu_image_size"}) {
            final LLVMValueRef g = LLVMAddGlobal(mod, LLVMInt64TypeInContext(ctx), new BytePointer(name));
            LLVMSetLinkage(g, LLVMExternalLinkage);
            globalValueMap.put("@" + name, g);
        }

        // --- A compiled loop reads nabu_safepoint_request on every jump back, and calls nabu_safepoint_poll
        // while it is not 0: that is how another thread gets the stack of a thread that never waits ---
        final LLVMValueRef safepointFlag = LLVMAddGlobal(mod, LLVMInt32TypeInContext(ctx),
                new BytePointer("nabu_safepoint_request"));
        LLVMSetLinkage(safepointFlag, LLVMExternalLinkage);
        globalValueMap.put("@nabu_safepoint_request", safepointFlag);
        LLVMValueRef safepointPollFn = LLVMAddFunction(mod, new BytePointer("nabu_safepoint_poll"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), new PointerPointer<Pointer>(0), 0, 0));
        LLVMSetLinkage(safepointPollFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_safepoint_poll", safepointPollFn);
        // -Dnabu.trace=<name,name>: a call of void nabu_diag_trace(i8* name, i64 a, i64 b) at the entry of the functions that
        // match (a hunt for races: the runtime keeps the events of every thread and shows them on an error)
        {
            final PointerPointer<Pointer> traceParams = new PointerPointer<>(3);
            traceParams.put(0, LLVMPointerTypeInContext(ctx, 0));
            traceParams.put(1, LLVMInt64TypeInContext(ctx));
            traceParams.put(2, LLVMInt64TypeInContext(ctx));
            final LLVMValueRef traceFn = LLVMAddFunction(mod, new BytePointer("nabu_diag_trace"),
                    LLVMFunctionType(LLVMVoidTypeInContext(ctx), traceParams, 3, 0));
            LLVMSetLinkage(traceFn, LLVMExternalLinkage);
            globalValueMap.put("@nabu_diag_trace", traceFn);
        }

        // --- String-concat (altijd nodig) ---
        // i8* nabu_concat(i8* a, i8* b)
        PointerPointer<Pointer> concatParams = new PointerPointer<>(2);
        concatParams.put(0, i8ptr);
        concatParams.put(1, i8ptr);
        LLVMTypeRef concatFnType = LLVMFunctionType(i8ptr, concatParams, 2, 0);
        LLVMValueRef concatFn = LLVMAddFunction(mod,
                new BytePointer("nabu_concat"), concatFnType);
        LLVMSetLinkage(concatFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_concat", concatFn);

        // --- argv -> String[] (altijd nodig voor de main()-bridge) ---
        // i8* nabu_args_from_argv(i32 argc, i8* argv). 'argv' is in de
        // LLVM-IR van deze backend een opaque i8*, net als elke andere
        // pointer (zie i8ptr hierboven) -- de C-kant (jcl_lite.c) kent het
        // echte char** type.
        PointerPointer<Pointer> argsFromArgvParams = new PointerPointer<>(2);
        argsFromArgvParams.put(0, LLVMInt32TypeInContext(ctx));
        argsFromArgvParams.put(1, i8ptr);
        LLVMTypeRef argsFromArgvFnType = LLVMFunctionType(i8ptr, argsFromArgvParams, 2, 0);
        LLVMValueRef argsFromArgvFn = LLVMAddFunction(mod,
                new BytePointer("nabu_args_from_argv"), argsFromArgvFnType);
        LLVMSetLinkage(argsFromArgvFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_args_from_argv", argsFromArgvFn);

        // void nabu_main_returned(int status): the main()-bridge calls it after the entry method returned (jcl_lite.c)
        final PointerPointer<LLVMTypeRef> mainReturnedParams = new PointerPointer<>(1);
        mainReturnedParams.put(0, LLVMInt32TypeInContext(ctx));
        final LLVMTypeRef mainReturnedFnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), mainReturnedParams, 1, 0);
        final LLVMValueRef mainReturnedFn = LLVMAddFunction(mod, new BytePointer("nabu_main_returned"), mainReturnedFnType);
        LLVMSetLinkage(mainReturnedFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_main_returned", mainReturnedFn);

        // --- Primitief -> string (voor concat met een numerieke operand) ---
        // i8* nabu_int_to_string(i32), i8* nabu_long_to_string(i64)
        LLVMValueRef intToString = LLVMAddFunction(mod,
                new BytePointer("nabu_int_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMInt32TypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(intToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_int_to_string", intToString);
        // i8* nabu_char_to_string(i32): the character, not its number
        LLVMValueRef charToString = LLVMAddFunction(mod,
                new BytePointer("nabu_char_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMInt32TypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(charToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_char_to_string", charToString);
        LLVMValueRef longToString = LLVMAddFunction(mod,
                new BytePointer("nabu_long_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMInt64TypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(longToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_long_to_string", longToString);
        LLVMValueRef doubleToString = LLVMAddFunction(mod,
                new BytePointer("nabu_double_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMDoubleTypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(doubleToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_double_to_string", doubleToString);
        LLVMValueRef floatToString = LLVMAddFunction(mod,
                new BytePointer("nabu_float_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMFloatTypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(floatToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_float_to_string", floatToString);
        // i8* nabu_bool_to_string(i32) — de i1 operand wordt bij de call
        // uitgebreid naar i32, zodat de C-signatuur integer blijft.
        LLVMValueRef boolToString = LLVMAddFunction(mod,
                new BytePointer("nabu_bool_to_string"),
                LLVMFunctionType(i8ptr,
                        new PointerPointer<>(new Pointer[] { LLVMInt32TypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(boolToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_bool_to_string", boolToString);
        // i8* nabu_object_to_string(i8*) — String.valueOf(Object) via het
        // vtable-slot van toString (zie nabu_set_object_tostring_slot).
        LLVMValueRef objectToString = LLVMAddFunction(mod,
                new BytePointer("nabu_object_to_string"),
                LLVMFunctionType(i8ptr, new PointerPointer<>(new Pointer[] { i8ptr }), 1, 0));
        LLVMSetLinkage(objectToString, LLVMExternalLinkage);
        globalValueMap.put("@nabu_object_to_string", objectToString);
        LLVMValueRef setToStringSlot = LLVMAddFunction(mod,
                new BytePointer("nabu_set_object_tostring_slot"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                        new PointerPointer<>(new Pointer[] { LLVMInt32TypeInContext(ctx) }), 1, 0));
        LLVMSetLinkage(setToStringSlot, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_object_tostring_slot", setToStringSlot);
        LLVMValueRef setBoxFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_box_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                        new PointerPointer<>(new Pointer[] { LLVMInt32TypeInContext(ctx), i8ptr }), 2, 0));
        LLVMSetLinkage(setBoxFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_box_fn", setBoxFn);

        // --- Personality functie voor exception handling ---
        // Nabu-eigen SEH-persoonlijkheid (nabu_seh_personality): een 4-arg
        // SEH-wrapper die in .xdata wordt geregistreerd en via
        // _GCC_specific_handler naar onze Itanium-persoonlijkheid
        // (nabu_itanium_personality) doorstuurt. Deze leest vervolgens de LSDA
        // (.gcc_except_table) die LLVM emitteert voor landingpads met catch-clauses.
        // NB: Key blijft "@__gcc_personality_v0" (FunctionEmitter gebruikt die),
        //      maar de *geëmitteerde symboolnaam* is nu nabu_seh_personality.
        LLVMTypeRef personalityFnType = LLVMFunctionType(LLVMInt32TypeInContext(ctx),
                new PointerPointer<>(0), 0, 1);
        LLVMValueRef personalityFn = LLVMAddFunction(mod,
                new BytePointer("nabu_seh_personality"), personalityFnType);
        LLVMSetLinkage(personalityFn, LLVMExternalLinkage);
        globalValueMap.put("@__gcc_personality_v0", personalityFn);

        // --- Exception typeinfo-marker voor LSDA-emissie ---
        // Landingpads moeten een echte catch-clause hebben voordat LLVM een
        // LSDA (.gcc_except_table) emitteert. De nabu-type-filtering gebeurt in
        // code via nabu_can_catch, dus de clause hoeft geen specifiek type te
        // zijn. Deze gegarandeerd aanwezige typeinfo-global dient als
        // LSDA-trigger-clause; FunctionEmitter refereert hem via
        // "@nabu_exception_typeinfo".
        LLVMValueRef excNameStr = LLVMConstStringInContext(ctx,
                new BytePointer("nabu/exceptions"), "nabu/exceptions".length(), 0);
        LLVMValueRef excNameGlobal = LLVMAddGlobal(mod, LLVMTypeOf(excNameStr),
                new BytePointer(".exc.marker"));
        LLVMSetLinkage(excNameGlobal, LLVMPrivateLinkage);
        LLVMSetGlobalConstant(excNameGlobal, 1);
        LLVMSetInitializer(excNameGlobal, excNameStr);

        // struct nabu_type_info { name, size, super_type, field_count,
        //                         interfaces, interface_count, instance_fields, instance_field_count,
        //                         vtable, itable }
        LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        PointerPointer<Pointer> excInfoTypes = new PointerPointer<>(10);
        excInfoTypes.put(0, i8ptr);
        excInfoTypes.put(1, i64);
        excInfoTypes.put(2, i8ptr);
        excInfoTypes.put(3, i32);
        excInfoTypes.put(4, i8ptr);
        excInfoTypes.put(5, i32);
        excInfoTypes.put(6, i8ptr);
        excInfoTypes.put(7, i32);
        excInfoTypes.put(8, i8ptr);  // vtable
        excInfoTypes.put(9, i8ptr);  // itable
        LLVMTypeRef excInfoType = LLVMStructTypeInContext(ctx, excInfoTypes, 10, 0);
        Reference.reachabilityFence(excInfoTypes);

        LLVMValueRef excTypeInfo = LLVMAddGlobal(mod, excInfoType,
                new BytePointer("_ZNabunabu.exceptionsEtype_info"));
        LLVMSetLinkage(excTypeInfo, LLVMExternalLinkage);
        LLVMSetGlobalConstant(excTypeInfo, 1);

        PointerPointer<Pointer> excInfoFields = new PointerPointer<>(10);
        excInfoFields.put(0, excNameGlobal);
        excInfoFields.put(1, LLVMConstInt(i64, 0, 0));
        excInfoFields.put(2, LLVMConstNull(i8ptr));
        excInfoFields.put(3, LLVMConstInt(i32, 0, 0));
        excInfoFields.put(4, LLVMConstNull(i8ptr));
        excInfoFields.put(5, LLVMConstInt(i32, 0, 0));
        excInfoFields.put(6, LLVMConstNull(i8ptr));
        excInfoFields.put(7, LLVMConstInt(i32, 0, 0));
        excInfoFields.put(8, LLVMConstNull(i8ptr));
        excInfoFields.put(9, LLVMConstNull(i8ptr));
        LLVMValueRef excInit = LLVMConstNamedStruct(excInfoType, excInfoFields, 10);
        LLVMSetInitializer(excTypeInfo, excInit);
        Reference.reachabilityFence(excInit);
        globalValueMap.put("@nabu_exception_typeinfo", excTypeInfo);

        // --- Library/onbekende klassen: nabu_init_object ---
        // Voor klassen waarvan de backend geen layout kent (bv
        // java/lang/Exception) reserveert de backend zelf geheugen — met de
        // allocator van de gekozen strategie — en laat de runtime alleen de
        // object-header (type-info) vullen.
        // Signatuur: i8* nabu_init_object(i8* obj, i8* name).
        PointerPointer<Pointer> initObjParams = new PointerPointer<>(2);
        initObjParams.put(0, i8ptr);
        initObjParams.put(1, i8ptr);
        LLVMTypeRef initObjType = LLVMFunctionType(i8ptr, initObjParams, 2, 0);
        LLVMValueRef initObjFn = LLVMAddFunction(mod,
                new BytePointer("nabu_init_object"), initObjType);
        LLVMSetLinkage(initObjFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_init_object", initObjFn);

        // --- Class-literals: i8* nabu_class_literal(i8* name) ---
        // Een class-literal is een (geïnterneerd) Class-object van de runtime,
        // geen kale C-string met de naam: achter een Object-referentie krijgt
        // het virtuele aanroepen (equals), en die lezen een vtable uit de header.
        PointerPointer<Pointer> classLitParams = new PointerPointer<>(1);
        classLitParams.put(0, i8ptr);
        LLVMValueRef classLitFn = LLVMAddFunction(mod,
                new BytePointer("nabu_class_literal"),
                LLVMFunctionType(i8ptr, classLitParams, 1, 0));
        LLVMSetLinkage(classLitFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_class_literal", classLitFn);
        // void *nabu_class_literal_cached(void **slot, const char *name): the slot keeps the answer
        final PointerPointer<Pointer> classLitCachedParams = new PointerPointer<>(2);
        classLitCachedParams.put(0, i8ptr);
        classLitCachedParams.put(1, i8ptr);
        final LLVMValueRef classLitCachedFn = LLVMAddFunction(mod, new BytePointer("nabu_class_literal_cached"),
                LLVMFunctionType(i8ptr, classLitCachedParams, 2, 0));
        LLVMSetLinkage(classLitCachedFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_class_literal_cached", classLitCachedFn);

        // --- void nabu_set_object_vtable(i8* vtable) ---
        PointerPointer<Pointer> setVtableParams = new PointerPointer<>(1);
        setVtableParams.put(0, i8ptr);
        LLVMValueRef setVtableFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_object_vtable"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setVtableParams, 1, 0));
        LLVMSetLinkage(setVtableFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_object_vtable", setVtableFn);

        // --- void nabu_set_object_itable(i8* itable) ---
        PointerPointer<Pointer> setItableParams = new PointerPointer<>(1);
        setItableParams.put(0, i8ptr);
        LLVMValueRef setItableFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_object_itable"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setItableParams, 1, 0));
        LLVMSetLinkage(setItableFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_object_itable", setItableFn);

        // --- void nabu_set_throwable_message_fn(i8* fn) ---
        PointerPointer<Pointer> setMsgParams = new PointerPointer<>(1);
        setMsgParams.put(0, i8ptr);
        LLVMValueRef setMsgFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_throwable_message_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setMsgFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_throwable_message_fn", setMsgFn);

        // --- void nabu_set_throwable_print_fn(i8* fn) ---
        LLVMValueRef setPrintFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_throwable_print_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setPrintFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_throwable_print_fn", setPrintFn);

        // --- void nabu_set_shutdown_fn(i8* fn) ---
        LLVMValueRef setShutdownFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_shutdown_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setShutdownFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_shutdown_fn", setShutdownFn);

        // --- void nabu_set_thread_run_fn(i8* fn) ---
        LLVMValueRef setThreadRunFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_thread_run_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setThreadRunFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_thread_run_fn", setThreadRunFn);

        // --- void nabu_set_continuation_run_fn(i8* fn) ---
        LLVMValueRef setContinuationRunFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_continuation_run_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setContinuationRunFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_continuation_run_fn", setContinuationRunFn);

        // --- void nabu_set_virtual_ops_fn(i8* fn) ---
        LLVMValueRef setVirtualOpsFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_virtual_ops_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setVirtualOpsFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_virtual_ops_fn", setVirtualOpsFn);

        // --- void nabu_set_virtual_start_fn(i8* fn) ---
        LLVMValueRef setVirtualStartFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_virtual_start_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setVirtualStartFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_virtual_start_fn", setVirtualStartFn);

        // --- void nabu_set_virtual_unpark_fn(i8* fn), nabu_set_virtual_backoff_fn(i8* fn) ---
        LLVMValueRef setVirtualUnparkFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_virtual_unpark_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setVirtualUnparkFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_virtual_unpark_fn", setVirtualUnparkFn);
        LLVMValueRef setVirtualBackoffFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_virtual_backoff_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setVirtualBackoffFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_virtual_backoff_fn", setVirtualBackoffFn);

        // --- void nabu_set_nio_interrupt_fn(i8* fn) ---
        LLVMValueRef setNioInterruptFn = LLVMAddFunction(mod,
                new BytePointer("nabu_set_nio_interrupt_fn"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), setMsgParams, 1, 0));
        LLVMSetLinkage(setNioInterruptFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_set_nio_interrupt_fn", setNioInterruptFn);

        // --- void nabu_register_type_infos(i8* table, i32 count) ---
        PointerPointer<Pointer> regTypesParams = new PointerPointer<>(2);
        regTypesParams.put(0, i8ptr);
        regTypesParams.put(1, LLVMInt32TypeInContext(ctx));
        LLVMValueRef regTypesFn = LLVMAddFunction(mod,
                new BytePointer("nabu_register_type_infos"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), regTypesParams, 2, 0));
        LLVMSetLinkage(regTypesFn, LLVMExternalLinkage);
        globalValueMap.put("@nabu_register_type_infos", regTypesFn);

        declareGcHelpers(i8ptr, i64);
    }

    /** The two allocation functions of the collector: {@code i8* f(i64)}. The collector starts itself (a constructor in its C file). */
    private void declareGcHelpers(LLVMTypeRef i8ptr, LLVMTypeRef i64) {
        final PointerPointer<Pointer> params = new PointerPointer<>(1);
        params.put(0, i64);
        final LLVMTypeRef allocType = LLVMFunctionType(i8ptr, params, 1, 0);
        final LLVMValueRef alloc = LLVMAddFunction(mod, new BytePointer(gc.allocateSymbol()), allocType);
        LLVMSetLinkage(alloc, LLVMExternalLinkage);
        globalValueMap.put(InstructionEmitter.GC_ALLOC, alloc);
        final LLVMValueRef old;
        if (gc.hasNursery()) {
            old = LLVMAddFunction(mod, new BytePointer(gc.allocateOldSymbol()), allocType);
            LLVMSetLinkage(old, LLVMExternalLinkage);
            globalValueMap.put(InstructionEmitter.GC_ALLOC_OLD, old);
        } else {
            old = alloc;
            globalValueMap.put(InstructionEmitter.GC_ALLOC_OLD, alloc);
        }
        // memory without pointers: not cleared
        final LLVMValueRef atomic = LLVMAddFunction(mod, new BytePointer(gc.allocateAtomicSymbol()), allocType);
        LLVMSetLinkage(atomic, LLVMExternalLinkage);
        globalValueMap.put(InstructionEmitter.GC_ALLOC_ATOMIC, atomic);
        // The memory an allocation returns is not reachable by any other pointer yet (noalias), and the function does not
        // unwind: the optimizer can then tell the new object from everything else.
        for (final LLVMValueRef allocation : new LLVMValueRef[] {alloc, atomic, old}) {
            LLVMAddAttributeAtIndex(allocation, 0,
                    LLVMCreateEnumAttribute(ctx, LLVMGetEnumAttributeKindForName("noalias", 7), 0));
            LLVMAddAttributeAtIndex(allocation, -1,
                    LLVMCreateEnumAttribute(ctx, LLVMGetEnumAttributeKindForName("nounwind", 8), 0));
        }
        // void nabu_gc_init(): starts the collector (idempotent; the collector's own constructor calls it too)
        final LLVMValueRef init = LLVMAddFunction(mod, new BytePointer("nabu_gc_init"),
                LLVMFunctionType(LLVMVoidTypeInContext(ctx), new PointerPointer<>(0), 0, 0));
        LLVMSetLinkage(init, LLVMExternalLinkage);
        globalValueMap.put("@nabu_gc_init", init);
    }

    /**
     * Starts the collector before anything else of the program: the first of the constructors (the driver
     * nabu_run_constructors calls them in order; a linker does not always keep to the priorities). It is the same call
     * for every collector.
     */
    private void registerGcInit(final ModuleCtors ctors) {
        final LLVMValueRef gcInit = globalValueMap.get("@nabu_gc_init");
        if (gcInit == null) {
            throw new IllegalStateException("Runtime helper @nabu_gc_init not defined");
        }
        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), new PointerPointer<>(0), 0, 0);
        final LLVMValueRef thunk = LLVMAddFunction(mod, new BytePointer("nabu_gc_init_thunk"), fnType);
        LLVMSetLinkage(thunk, LLVMExternalLinkage);
        final LLVMBasicBlockRef block = LLVMAppendBasicBlockInContext(ctx, thunk, new BytePointer("entry"));
        final LLVMBuilderRef builder = LLVMCreateBuilderInContext(ctx);
        LLVMPositionBuilderAtEnd(builder, block);
        LLVMBuildCall2(builder, LLVMGlobalGetValueType(gcInit), gcInit, new PointerPointer<>(0), 0, "");
        LLVMBuildRetVoid(builder);
        LLVMDisposeBuilder(builder);
        ctors.add(thunk);
    }

    /**
     * Geeft de runtime de vtable van java.lang.Object en de library-itable, voor
     * de header van library-objecten (zie nabu_set_object_vtable/-itable). Vroeg
     * geregistreerd: een {@code <clinit>} kan al library-objecten aanmaken, en
     * die houden de tabellen die op dat moment bekend zijn.
     */
    private void registerObjectVtable(final ModuleCtors ctors) {
        final ClassLayouts.ClassLayout object = classLayouts.get("java/lang/Object");
        final LLVMValueRef vtable = object != null ? object.vtableGlobal : null;
        final LLVMValueRef itable = classLayouts.libraryItable();
        final LLVMValueRef getMessage = throwableGetMessage();
        final LLVMValueRef printStackTrace = throwableMethod("java.lang.Throwable_printStackTrace");
        // Alleen nodig als het programma Class.getSuperclass() aanroept (de
        // runtime zoekt dan de klasse op naam op).
        final LLVMValueRef superclassFn = LLVMGetNamedFunction(mod, "java.lang.Class_getSuperclass");
        // Ook voor Unsafe.objectFieldOffset: de runtime zoekt de veldoffset in
        // de type-info van de klasse met die naam.
        final LLVMValueRef fieldOffsetFn = LLVMGetNamedFunction(mod, "jdk.internal.misc.Unsafe_objectFieldOffset1");
        // En voor Class.forName: die kent alleen klassen uit de type-tabel.
        final LLVMValueRef forNameFn = LLVMGetNamedFunction(mod, "java.lang.Class_forName");
        final boolean needsTypeTable = (superclassFn != null && !superclassFn.isNull())
                || (fieldOffsetFn != null && !fieldOffsetFn.isNull())
                || (forNameFn != null && !forNameFn.isNull());
        final LLVMValueRef[] typeTable = needsTypeTable ? classLayouts.buildTypeInfoTable(mod) : null;
        final LLVMValueRef[] boxFns = compiledBoxFunctions();
        final boolean anyBoxFn = java.util.Arrays.stream(boxFns).anyMatch(java.util.Objects::nonNull);
        if (vtable == null && itable == null && getMessage == null && printStackTrace == null
                && typeTable == null && !anyBoxFn) {
            return;
        }

        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                new PointerPointer<>(0), 0, 0);
        final LLVMValueRef thunk = LLVMAddFunction(mod,
                new BytePointer("nabu_object_vtable_init"), fnType);
        LLVMSetLinkage(thunk, LLVMInternalLinkage);

        final LLVMBasicBlockRef block = LLVMAppendBasicBlockInContext(ctx, thunk, new BytePointer("entry"));
        final LLVMBuilderRef builder = LLVMCreateBuilderInContext(ctx);
        LLVMPositionBuilderAtEnd(builder, block);
        if (vtable != null) {
            final int toStringSlot = object.toStringSlot();
            if (toStringSlot >= 0) {
                final LLVMValueRef setter = globalValueMap.get("@nabu_set_object_tostring_slot");
                final PointerPointer<Pointer> args = new PointerPointer<>(1);
                args.put(0, LLVMConstInt(LLVMInt32TypeInContext(ctx), toStringSlot, 0));
                LLVMBuildCall2(builder, LLVMGlobalGetValueType(setter), setter, args, 1, "");
                Reference.reachabilityFence(args);
                // The runtime's own objects (Method, Field, Class) get a copy
                // of Object's vtable with their own toString in that slot.
                final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
                final LLVMTypeRef libraryVtableType = LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                        new PointerPointer<>(new Pointer[] {LLVMPointerTypeInContext(ctx, 0), i32, i32}), 3, 0);
                LLVMValueRef libraryVtable = LLVMGetNamedFunction(mod, "nabu_set_library_vtable");
                if (libraryVtable == null || libraryVtable.isNull()) {
                    libraryVtable = LLVMAddFunction(mod, new BytePointer("nabu_set_library_vtable"), libraryVtableType);
                    LLVMSetLinkage(libraryVtable, LLVMExternalLinkage);
                }
                final PointerPointer<Pointer> vtableArgs = new PointerPointer<>(3);
                vtableArgs.put(0, vtable);
                vtableArgs.put(1, LLVMConstInt(i32, LLVMGetArrayLength(LLVMGlobalGetValueType(vtable)), 0));
                vtableArgs.put(2, LLVMConstInt(i32, toStringSlot, 0));
                LLVMBuildCall2(builder, libraryVtableType, libraryVtable, vtableArgs, 3, "");
                Reference.reachabilityFence(vtableArgs);
            } else {
                callSetter(builder, "@nabu_set_object_vtable", vtable);
            }
        }
        if (itable != null) {
            callSetter(builder, "@nabu_set_object_itable", itable);
        }
        if (getMessage != null) {
            callSetter(builder, "@nabu_set_throwable_message_fn", getMessage);
        }
        if (printStackTrace != null) {
            callSetter(builder, "@nabu_set_throwable_print_fn", printStackTrace);
        }
        // The shutdown hooks of the program, when it registers any.
        final String runHooksName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ShutdownSupport_runHooks";
        final IRFunction runHooksIr = classLayouts.resolveFunction(runHooksName);
        final LLVMValueRef runHooks = LLVMGetNamedFunction(mod, runHooksName);
        if (runHooksIr != null && !runHooksIr.blocks().isEmpty() && runHooks != null && !runHooks.isNull()) {
            callSetter(builder, "@nabu_set_shutdown_fn", runHooks);
        }
        // The body of a started thread (Thread.start in the C runtime calls it).
        final String runThreadName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ThreadSupport_runThread";
        final IRFunction runThreadIr = classLayouts.resolveFunction(runThreadName);
        final LLVMValueRef runThread = LLVMGetNamedFunction(mod, runThreadName);
        if (runThreadIr != null && !runThreadIr.blocks().isEmpty() && runThread != null && !runThread.isNull()) {
            callSetter(builder, "@nabu_set_thread_run_fn", runThread);
        }
        // The body of a continuation (Continuation.enterSpecial in the C runtime calls it).
        final String enterName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ContinuationBridge_enter";
        final IRFunction enterIr = classLayouts.resolveFunction(enterName);
        final LLVMValueRef enterFn = LLVMGetNamedFunction(mod, enterName);
        if (enterIr != null && !enterIr.blocks().isEmpty() && enterFn != null && !enterFn.isNull()) {
            callSetter(builder, "@nabu_set_continuation_run_fn", enterFn);
        }
        // The factory of the object that gives ThreadSupport the methods of the JDK's VirtualThread.
        final String createName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ContinuationBridge_create";
        final IRFunction createIr = classLayouts.resolveFunction(createName);
        final LLVMValueRef createFn = LLVMGetNamedFunction(mod, createName);
        if (createIr != null && !createIr.blocks().isEmpty() && createFn != null && !createFn.isNull()) {
            callSetter(builder, "@nabu_set_virtual_ops_fn", createFn);
        }
        // Thread.start() of a virtual thread on a continuation runs VirtualThread.start(root container).
        final String startRootName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ContinuationBridge_startRoot";
        final IRFunction startRootIr = classLayouts.resolveFunction(startRootName);
        final LLVMValueRef startRootFn = LLVMGetNamedFunction(mod, startRootName);
        if (startRootIr != null && !startRootIr.blocks().isEmpty() && startRootFn != null && !startRootFn.isNull()) {
            callSetter(builder, "@nabu_set_virtual_start_fn", startRootFn);
        }
        // A notify unparks a virtual thread that waits; a virtual thread that waits for a monitor backs off.
        final String unparkName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ThreadSupport_unparkVirtual";
        final IRFunction unparkIr = classLayouts.resolveFunction(unparkName);
        final LLVMValueRef unparkFn = LLVMGetNamedFunction(mod, unparkName);
        if (unparkIr != null && !unparkIr.blocks().isEmpty() && unparkFn != null && !unparkFn.isNull()) {
            callSetter(builder, "@nabu_set_virtual_unpark_fn", unparkFn);
        }
        final String backoffName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ThreadSupport_backoffVirtual";
        final IRFunction backoffIr = classLayouts.resolveFunction(backoffName);
        final LLVMValueRef backoffFn = LLVMGetNamedFunction(mod, backoffName);
        if (backoffIr != null && !backoffIr.blocks().isEmpty() && backoffFn != null && !backoffFn.isNull()) {
            callSetter(builder, "@nabu_set_virtual_backoff_fn", backoffFn);
        }
        // Thread.interrupt closes the channel a thread is blocked on.
        final String nioInterruptName =
                "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.InterruptBridge_interrupt";
        final IRFunction nioInterruptIr = classLayouts.resolveFunction(nioInterruptName);
        final LLVMValueRef nioInterruptFn = LLVMGetNamedFunction(mod, nioInterruptName);
        if (nioInterruptIr != null && !nioInterruptIr.blocks().isEmpty() && nioInterruptFn != null && !nioInterruptFn.isNull()) {
            callSetter(builder, "@nabu_set_nio_interrupt_fn", nioInterruptFn);
        }
        for (int kind = 0; kind < boxFns.length; kind++) {
            if (boxFns[kind] == null) continue;
            final LLVMValueRef setter = globalValueMap.get("@nabu_set_box_fn");
            final PointerPointer<Pointer> args = new PointerPointer<>(2);
            args.put(0, LLVMConstInt(LLVMInt32TypeInContext(ctx), kind, 0));
            args.put(1, boxFns[kind]);
            LLVMBuildCall2(builder, LLVMGlobalGetValueType(setter), setter, args, 2, "");
            Reference.reachabilityFence(args);
        }
        if (typeTable != null) {
            final LLVMValueRef register = globalValueMap.get("@nabu_register_type_infos");
            final PointerPointer<Pointer> args = new PointerPointer<>(2);
            args.put(0, typeTable[0]);
            args.put(1, typeTable[1]);
            LLVMBuildCall2(builder, LLVMGlobalGetValueType(register), register, args, 2, "");
            Reference.reachabilityFence(args);
        }
        LLVMBuildRetVoid(builder);
        LLVMDisposeBuilder(builder);

        ctors.addEarly(thunk);
    }

    /**
     * De uit bytecode gecompileerde {@code valueOf(primitief)} per wrapper, in
     * de volgorde van nabu_set_box_fn (Integer, Long, Boolean, Double, Float,
     * Short, Byte, Character); null waar het programma die niet bevat. Overloads
     * delen de IR-naam, dus de variant met precies die ene primitieve parameter.
     */
    private LLVMValueRef[] compiledBoxFunctions() {
        final String[] owners = {"Integer", "Long", "Boolean", "Double", "Float", "Short", "Byte", "Character"};
        final String[] keys = {"I32", "I64", "Z", "F64", "F32", "I16", "I8", "I16"};
        final LLVMTypeRef[] params = {
                LLVMInt32TypeInContext(ctx), LLVMInt64TypeInContext(ctx), LLVMInt1TypeInContext(ctx),
                LLVMDoubleTypeInContext(ctx), LLVMFloatTypeInContext(ctx), LLVMInt16TypeInContext(ctx),
                LLVMInt8TypeInContext(ctx), LLVMInt16TypeInContext(ctx)};
        final IRType[] irParams = {
                new IRType.Int(32), new IRType.Int(64), new IRType.Bool(), new IRType.Float(64),
                new IRType.Float(32), IRType.I16, IRType.I8, IRType.CHAR};
        final LLVMValueRef[] result = new LLVMValueRef[owners.length];
        for (int kind = 0; kind < owners.length; kind++) {
            final String base = "java.lang." + owners[kind] + "_valueOf";
            // De bodies worden pas later geëmit; de IR zegt of er een is.
            if (!classLayouts.hasDefinedFunction(base, irParams[kind])) continue;
            for (final String name : new String[] {base, base + "$" + keys[kind]}) {
                final LLVMValueRef fn = LLVMGetNamedFunction(mod, name);
                if (fn != null && !fn.isNull()
                        && LLVMCountParams(fn) == 1
                        && LLVMTypeOf(LLVMGetParam(fn, 0)).equals(params[kind])) {
                    result[kind] = fn;
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Het gecompileerde {@code Throwable.getMessage()} (uit JDK-bytecode), zodat
     * de runtime bij een onbehandelde exception de melding kan tonen; null als
     * het programma die methode niet met een body bevat.
     */
    private LLVMValueRef throwableGetMessage() {
        return throwableMethod("java.lang.Throwable_getMessage");
    }

    /** A compiled instance method of Throwable without arguments, or null when the program has no body for it. */
    private LLVMValueRef throwableMethod(final String name) {
        final IRFunction fn = classLayouts.resolveFunction(name);
        if (fn == null || fn.blocks().isEmpty() || fn.params.size() != 1) {
            return null;
        }
        final LLVMValueRef value = LLVMGetNamedFunction(mod, name);
        return value != null && !value.isNull() ? value : null;
    }

    private void callSetter(final LLVMBuilderRef builder, final String name, final LLVMValueRef table) {
        final LLVMValueRef setter = globalValueMap.get(name);
        final PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, table);
        LLVMBuildCall2(builder, LLVMGlobalGetValueType(setter), setter, args, 1, "");
        Reference.reachabilityFence(args);
    }

    /**
     * Geeft de globalValueMap terug — voor tests en debuggen.
     */
    public Map<String, LLVMValueRef> globalValueMap() {
        return java.util.Collections.unmodifiableMap(globalValueMap);
    }
}
