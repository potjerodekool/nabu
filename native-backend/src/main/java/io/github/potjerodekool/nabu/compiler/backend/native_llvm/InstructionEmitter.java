package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.CompileOptions;
import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.IRGlobal;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.llvm.LLVM.*;

import java.lang.ref.Reference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.bytedeco.llvm.global.LLVM.*;

/**
 * Vertaalt IRInstruction objecten naar LLVM builder-aanroepen.
 *
 * Ondersteunt:
 *   BinaryOp (inclusief float-varianten), Alloca, AllocaArray, Load, Store,
 *   Call (intern + extern + indirect),
 *   Branch, CondBranch, Return, Cast, Phi, Move,
 *   InstanceOf (runtime helper), Throw (runtime helper), Pop
 *
 * Waarde-resolutie:
 *   - localValueMap  : tijdelijke registers + parameters (per functie)
 *   - globalValueMap : functies, string-globals, gedeclareerde globals, runtime helpers
 */
public class InstructionEmitter {

    private final LLVMBuilderRef              builder;
    private final LLVMContextRef              ctx;
    private final TypeMapper types;
    private final ConstantResolver constants;
    private final Map<String, LLVMValueRef>   globalValueMap;
    private final Map<String, LLVMBasicBlockRef> blockMap;
    private final CompileOptions opts;
    private final ClassLayouts classLayouts;
    /** The module state that the bodies share. */
    private final ModuleEmitState shared;

    // Per-functie lokale registers
    private Map<String, LLVMValueRef> localValueMap;

// HeapAlloc-resultaten die wachten op hun constructor-aanroep.
// Worden gekoppeld aan een volgende Call(SPECIAL, *_init) als 'this'.
    private final Deque<IRValue> pendingConstructorAllocs = new ArrayDeque<>();
    /** The class (internal name) of each open allocation of {@link #pendingConstructorAllocs}. */
    private final Map<IRValue, String> pendingAllocClasses = new HashMap<>();
    // De meest recente HeapAlloc in de huidige functie. Nodig als de
    // wachtrij leeg is bij een constructor-aanroep: een delegerende
    // constructor ('this(...)') deelt het object van de eerste aanroep, dus
    // is er maar één HeapAlloc voor twee *_init-calls.
    private IRValue lastAllocatedObject;
    /** LLVM-waarden die zeker niet-null zijn (alloc-resultaten): null-checks erop zijn overbodig. */
    private final java.util.Set<LLVMValueRef> knownNonNull = new java.util.HashSet<>();
    /** Per-blok tracking van waarden die in dit blok al als niet-null zijn gecheckt. */
    private final java.util.Set<LLVMValueRef> blockNonNull = new java.util.HashSet<>();
    private LLVMBasicBlockRef blockNonNullOwner;
    // Dataflow-analyses per functie (null/bounds). Null als niet beschikbaar.
    private io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessAnalysis nullnessAnalysis;
    private io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.IntervalAnalysis intervalAnalysis;
    private io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessFlow.Result nullnessResult;
    private io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowResult<java.util.Map<String, io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Interval>> intervalResult;
    private java.util.function.Supplier<io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowResult<java.util.Map<String, io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Interval>>> intervalSupplier;
    private boolean intervalAsked;
    private String currentIrBlockLabel;
    /** Lengtes van stack-arrays (AllocaArray) met constante grootte. */
    private final java.util.Map<LLVMValueRef, Long> arrayLengths = new java.util.HashMap<>();
    // Naam van de functie die momenteel geëmitteerd wordt (diagnostiek).
    private String currentFunctionName;
    // Naam van de 'this'-parameter van de huidige constructor.
    private String thisParameterName;
    // Of de huidige functie een constructor is.
    private boolean inConstructor;


    /**
     * Whether the function that is emitted ends in a release fence: a constructor of a class with a final field.
     * ({@link #beginFunction} was meant to set this but is not called.)
     */
    public void setConstructorFence(final boolean on) {
        this.inConstructor = on;
    }

    /** The same LLVM block (the Java objects of JavaCPP are new on every call: compare the addresses). */
    private static boolean sameBlock(final LLVMBasicBlockRef a, final LLVMBasicBlockRef b) {
        return a != null && b != null && a.address() == b.address();
    }

    /** Reset de per-functie staat aan het begin van elke functie-body. */
    public void beginFunction(IRFunction fn) {
        this.currentFunctionName = fn != null ? fn.name : null;
        this.pendingConstructorAllocs.clear();
        this.pendingAllocClasses.clear();
        this.lastAllocatedObject = null;
        this.knownNonNull.clear();
        this.blockNonNull.clear();
        this.blockNonNullOwner = null;
        this.arrayLengths.clear();
        // the blocks of an earlier function can be gone (chunks), and a new block can have the address of one
        this.branchedBlocks.clear();
        this.inConstructor = false; // setConstructorFence decides (only constructors of a class with a final field)
        this.thisParameterName = fn != null && fn.isConstructor() && !fn.params.isEmpty()
                ? nameOf(fn.params.get(0))
                : null;
    }

    /**
     * Herkent de impliciete {@code this} van de functie die geëmitteerd wordt.
     * De frontend geeft die bij een super-constructor-aanroep ZELF mee als
     * eerste argument (bv. {@code [%this, %0]}); in dat geval mag
     * {@link #prependThis} niets toevoegen.
     */
    private boolean isFunctionThis(IRValue value) {
        if (!(value instanceof IRValue.Temp temp) || temp.name() == null) {
            return false;
        }
        return temp.name().equals(thisParameterName) || temp.name().contains("this");
    }

    // Reference to FunctionEmitter for try-region tracking
    private FunctionEmitter functionEmitter;

    // Continuatie-blokken (gemaakt door een invoke) en hun try-handler-label,
    // zodat opeenvolgende calls in Ã©Ã©n IR-try-regio allemaal als invoke worden
    // geÃ«mit (de handler geldt ook voor het gegenereerde continuatie-blok).
    private final Map<LLVMBasicBlockRef, String> continuationHandlers = new HashMap<>();

    public InstructionEmitter(ModuleEmitState shared,
                              LLVMBuilderRef builder,
                              LLVMContextRef ctx,
                              TypeMapper types,
                              ConstantResolver constants,
                              Map<String, LLVMValueRef> globalValueMap,
                              Map<String, LLVMBasicBlockRef> blockMap,
                              CompileOptions opts,
                              ClassLayouts classLayouts) {
        this.shared = shared;
        this.builder        = builder;
        this.ctx            = ctx;
        this.types          = types;
        this.constants      = constants;
        this.globalValueMap = globalValueMap;
        this.blockMap       = blockMap;
        this.opts           = opts;
        this.classLayouts   = classLayouts;
        this.tbaa           = new Tbaa(ctx);
    }

    public void setLocalValueMap(Map<String, LLVMValueRef> localValueMap) {
        this.localValueMap = localValueMap;
        this.continuationHandlers.clear();
    }

    public Map<String, LLVMValueRef> getLocalValueMap() {
        return localValueMap;
    }

    public void setFunctionEmitter(FunctionEmitter functionEmitter) {
        this.functionEmitter = functionEmitter;
    }

    public void setNullnessAnalysis(io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessAnalysis a) {
        this.nullnessAnalysis = a;
    }

    public void setIntervalAnalysis(io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.IntervalAnalysis a) {
        this.intervalAnalysis = a;
    }

    public void setNullnessResult(io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessFlow.Result r) {
        this.nullnessResult = r;
    }

    public void setIntervalResult(io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowResult<java.util.Map<String, io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Interval>> r) {
        this.intervalResult = r;
        this.intervalSupplier = null;
    }

    /**
     * The intervals of the function, worked out when a bounds check asks for them (an array of known length and an
     * index that is a temp) and not before: most functions have no such check, and the analysis takes more time than
     * the nullness analysis, on every function of the program.
     */
    public void setIntervalSupplier(java.util.function.Supplier<io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowResult<java.util.Map<String, io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Interval>>> supplier) {
        this.intervalSupplier = supplier;
        this.intervalResult = null;
        this.intervalAsked = false;
    }

    private io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowResult<java.util.Map<String, io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Interval>> intervalResult() {
        if (intervalSupplier != null && !intervalAsked) {
            intervalAsked = true;
            intervalResult = intervalSupplier.get();
        }
        return intervalResult;
    }

    /** The message for a null check of the instruction being emitted, when the frontend worded one. */
    private String nullMessage;

    public void setCurrentIrBlock(String label) {
        this.currentIrBlockLabel = label;
    }

    // -------------------------------------------------------
    // Dispatch
    // -------------------------------------------------------

    public void emit(IRInstruction instr) {
        nullMessage = instr.location().nullMessage();
        switch (instr) {
            case IRInstruction.BinaryOp      op -> emitBinaryOp(op);
            case IRInstruction.Alloca         a -> emitAlloca(a);
            case IRInstruction.AllocaArray    aa -> emitAllocaArray(aa);
            case IRInstruction.Load        load -> emitLoad(load);
            case IRInstruction.Store      store -> emitStore(store);
            case IRInstruction.Call        call -> emitCall(call);
            case IRInstruction.IndirectCall ic -> emitIndirectCall(ic);
            case IRInstruction.Branch        br -> emitBranch(br);
            case IRInstruction.CondBranch    cb -> emitCondBranch(cb);
            case IRInstruction.TableSwitch    ts -> { /* TODO: native tableswitch */ }
            case IRInstruction.LookupSwitch   ls -> { /* TODO: native lookupswitch */ }
            case IRInstruction.Return       ret -> emitReturn(ret);
            case IRInstruction.Cast           c -> emitCast(c);
            case IRInstruction.Phi           p -> emitPhi(p);
            case IRInstruction.Move           m -> emitMove(m);
            case IRInstruction.InstanceOf    io -> emitInstanceOf(io);
            case IRInstruction.Throw       thr -> emitThrow(thr);
            case IRInstruction.Unreachable     u -> emitUnreachable();
            case IRInstruction.Pop            p -> emitPop(p);
            case IRInstruction.HeapAlloc      ha -> emitHeapAlloc(ha);
            case IRInstruction.StackAlloc     sa -> emitStackAlloc(sa);
            case IRInstruction.ArrayLoad      al -> emitArrayLoad(al);
            case IRInstruction.ArrayStore     as -> emitArrayStore(as);
            case IRInstruction.ArrayLength    al -> emitArrayLength(al);
            case IRInstruction.MonitorEnter   me -> emitMonitorEnter(me);
            case IRInstruction.MonitorExit    mx -> emitMonitorExit(mx);
            case IRInstruction.TryCatchRegion tc -> {
                // TryCatchRegion is metadata — LLVM handles via landingpad/invoke
                // For now, no-op
            }
            default -> throw new UnsupportedOperationException(
                "Unsupported instruction: " + instr.getClass().getSimpleName());
        }
    }

    // -------------------------------------------------------
    // BinaryOp
    // -------------------------------------------------------

    private void emitBinaryOp(IRInstruction.BinaryOp op) {
        // String-concat: ADD met minstens één String-operand (bv. "" + int of
        // count + "..*") -> nabu_concat; het resultaat is dan een String.
        if (op.op() == IRInstruction.BinaryOp.Op.ADD
                && (isStringType(op.left().type()) || isStringType(op.right().type()))) {
            emitStringConcat(op);
            return;
        }

        LLVMValueRef left  = resolveValue(op.left());
        LLVMValueRef right = resolveValue(op.right());
        BytePointer  name  = new BytePointer(nameOf(op.result()));

        // Bytecode rekent met boolean/byte/char/short als int: de operanden
        // van één instructie kunnen daardoor in breedte verschillen
        // (`icmp eq i1 %x, i32 0`) en een referentie wordt met de constante 0
        // vergeleken. LLVM eist identieke operand-types.
        LLVMTypeRef leftType  = LLVMTypeOf(left);
        LLVMTypeRef rightType = LLVMTypeOf(right);
        if (isIntegerType(leftType) && isIntegerType(rightType)) {
            int lw = LLVMGetIntTypeWidth(leftType);
            int rw = LLVMGetIntTypeWidth(rightType);
            final boolean leftUnsigned = isUnsigned(op.left());
            final boolean rightUnsigned = isUnsigned(op.right());
            if ((leftUnsigned || rightUnsigned) && lw > 1 && rw > 1 && lw < 32 && rw < 32) {
                // Een char rekent en vergelijkt als int (JLS 5.6.2): twee i16's
                // vergeleken met slt maakten van een char >= 0x8000 een
                // negatief getal.
                LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
                left = coerceInt(left, i32, leftUnsigned);
                right = coerceInt(right, i32, rightUnsigned);
            } else if (lw < rw) left = coerceInt(left, rightType, leftUnsigned);
            else if (rw < lw) right = coerceInt(right, leftType, rightUnsigned);
        } else if (isPointerType(leftType) && isIntegerType(rightType)) {
            right = intToPointer(right, leftType);
        } else if (isIntegerType(leftType) && isPointerType(rightType)) {
            left = intToPointer(left, rightType);
        }

        // The JVM uses only the low 5 (int) or 6 (long) bits of a shift distance; LLVM's shift by the width or
        // more is poison. Integer.rotateRight(x, n) shifts by -n, so the JDK relies on the mask.
        if ((op.op() == IRInstruction.BinaryOp.Op.SHL || op.op() == IRInstruction.BinaryOp.Op.SHR
                || op.op() == IRInstruction.BinaryOp.Op.USHR)
                && isIntegerType(LLVMTypeOf(left)) && isIntegerType(LLVMTypeOf(right))) {
            final LLVMTypeRef valueType = LLVMTypeOf(left);
            final int bits = LLVMGetIntTypeWidth(valueType);
            if (LLVMGetIntTypeWidth(LLVMTypeOf(right)) != bits) {
                right = coerceInt(right, valueType, false);
            }
            right = LLVMBuildAnd(builder, right, LLVMConstInt(valueType, bits - 1, 0), ".shift.mask");
        }
        final boolean integerDivision = (op.op() == IRInstruction.BinaryOp.Op.DIV || op.op() == IRInstruction.BinaryOp.Op.MOD)
                && !isFloat(op.left()) && isIntegerType(LLVMTypeOf(left)) && isIntegerType(LLVMTypeOf(right));
        LLVMValueRef divided = integerDivision ? emitIntegerDivision(op.op(), left, right, name) : null;
        LLVMValueRef result = switch (op.op()) {
            case ADD     -> isFloat(op.left()) ? LLVMBuildFAdd(builder, left, right, name)
                                               : LLVMBuildAdd (builder, left, right, name);
            case SUB     -> isFloat(op.left()) ? LLVMBuildFSub(builder, left, right, name)
                                               : LLVMBuildSub (builder, left, right, name);
            case MUL     -> isFloat(op.left()) ? LLVMBuildFMul(builder, left, right, name)
                                               : LLVMBuildMul (builder, left, right, name);
            case DIV     -> divided != null ? divided
                          : isFloat(op.left()) ? LLVMBuildFDiv(builder, left, right, name)
                                               : LLVMBuildSDiv(builder, left, right, name);
            case MOD     -> divided != null ? divided
                          : isFloat(op.left()) ? LLVMBuildFRem(builder, left, right, name)
                                               : LLVMBuildSRem(builder, left, right, name);
            case AND, BITAND -> LLVMBuildAnd (builder, left, right, name);
            case OR,  BITOR  -> LLVMBuildOr  (builder, left, right, name);
            case XOR, BITXOR -> LLVMBuildXor (builder, left, right, name);
            // Java-semantiek: >> is arithmetic (teken-uitbreidend, ASHR),
            // >>> is logical (nul-vullend, LSHR). De JVM maskeert het
            // shift-bedrag impliciet (int: &0x1F, long: &0x3F); LLVM's
            // shl/ashr/lshr doen dat NIET automatisch voor een te groot
            // shift-bedrag, maar reële Java-bytecode respecteert die
            // maskering altijd al op bronniveau (de JVM-spec garandeert
            // het), dus een expliciete mask hier is niet nodig voor
            // geldige invoer.
            case SHL  -> LLVMBuildShl (builder, left, right, name);
            case SHR  -> LLVMBuildAShr(builder, left, right, name);
            case USHR -> LLVMBuildLShr(builder, left, right, name);
            case EQ      -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealOEQ, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntEQ,   left, right, name);
            case NEQ     -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealONE, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntNE,   left, right, name);
            case LT      -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealOLT, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntSLT,  left, right, name);
            case LTE     -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealOLE, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntSLE,  left, right, name);
            case GT      -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealOGT, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntSGT,  left, right, name);
            case GTE     -> isFloat(op.left()) ? LLVMBuildFCmp(builder, LLVMRealOGE, left, right, name)
                                               : LLVMBuildICmp(builder, LLVMIntSGE,  left, right, name);
        };
        storeLocal(op.result(), result);
    }

    private boolean isStringType(IRType t) {
        return t instanceof IRType.Ptr p && p.pointee().equals(IRType.I8);
    }

    /**
     * Een concat-operand die al een String is. Elke referentie is een
     * {@code ptr i8}; alleen een descriptor zegt of het een String is. Een
     * {@code Integer} uit {@code Integer.valueOf} ging anders ongewijzigd als
     * "string" naar nabu_concat. Zonder descriptor (string-literal, null):
     * als String behandelen, zoals voorheen.
     */
    private boolean isStringOperand(IRType t) {
        if (!isStringType(t)) return false;
        final String descriptor = ((IRType.Ptr) t).jvmDescriptor();
        return descriptor == null || descriptor.equals("Ljava/lang/String;");
    }

    private void emitStringConcat(IRInstruction.BinaryOp op) {
        // Java: "" + x is String.valueOf(x); als geen van beide operanden
        // zeker een String is (bv. twee referenties zonder descriptor) blijft
        // de oude behandeling gelden.
        final boolean leftString = isStringOperand(op.left().type());
        final boolean rightString = isStringOperand(op.right().type());
        final boolean anyString = leftString || rightString;
        LLVMValueRef left  = anyString && !leftString ? toConcatOperand(op.left(), true) : toConcatOperand(op.left(), false);
        LLVMValueRef right = anyString && !rightString ? toConcatOperand(op.right(), true) : toConcatOperand(op.right(), false);
        LLVMValueRef fn = globalValueMap.get("@nabu_concat");
        if (fn == null)
            throw new IllegalStateException("Runtime helper @nabu_concat not defined");

        PointerPointer<Pointer> args = new PointerPointer<>(2);
        args.put(0, left);
        args.put(1, right);
        Reference.reachabilityFence(args);

        LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);
        LLVMValueRef result = LLVMBuildCall2(builder, fnType, fn, args, 2,
                nameOf(op.result()));
        storeLocal(op.result(), result);
    }

    /**
     * Een concat-operand: een string blijft zoals hij is, een primitieve waarde
     * wordt eerst naar zijn stringvorm omgezet (Java-semantiek van {@code "" + x}).
     */
    private LLVMValueRef toConcatOperand(IRValue operand, boolean asObject) {
        IRType type = operand.type();
        if (isStringType(type) && !asObject) {
            return resolveValue(operand);
        }
        LLVMValueRef fn;
        if (type instanceof IRType.Int intType && intType.bits() == 64) {
            fn = globalValueMap.get("@nabu_long_to_string");
        } else if (IRType.CHAR.equals(type)) {
            fn = globalValueMap.get("@nabu_char_to_string");
        } else if (type instanceof IRType.Int) {
            fn = globalValueMap.get("@nabu_int_to_string");
        } else if (type instanceof IRType.Float floatType && floatType.bits() == 32) {
            fn = globalValueMap.get("@nabu_float_to_string");
        } else if (type instanceof IRType.Float) {
            fn = globalValueMap.get("@nabu_double_to_string");
        } else if (type instanceof IRType.Bool) {
            LLVMValueRef boolFn = globalValueMap.get("@nabu_bool_to_string");
            if (boolFn == null) {
                throw new IllegalStateException("Runtime helper @nabu_bool_to_string not defined");
            }
            PointerPointer<Pointer> boolArgs = new PointerPointer<>(1);
            boolArgs.put(0, LLVMBuildZExt(builder, resolveValue(operand),
                    LLVMInt32TypeInContext(ctx), new BytePointer(".toint")));
            Reference.reachabilityFence(boolArgs);
            return LLVMBuildCall2(builder, LLVMGlobalGetValueType(boolFn), boolFn, boolArgs, 1,
                    ".tostr");
        } else if (isArrayReceiver(operand)) {
            // Een array heeft geen header/vtable (Java gaf "[C@1b6d3586").
            return constants.resolveJavaString("");
        } else if (type instanceof IRType.Ptr) {
            // Object-referentie: String.valueOf(obj) — "null" of de virtuele
            // toString(). Was een lege string, waardoor bv. "" + set leeg bleef.
            fn = globalValueMap.get("@nabu_object_to_string");
        } else {
            throw new IllegalStateException(
                    "String concat with a non-string, non-primitive operand: " + type
                            + " (value: " + nameOf(operand) + ")");
        }
        if (fn == null) {
            throw new IllegalStateException(
                    "Runtime helper for " + type + " -> string not defined");
        }
        LLVMValueRef value = resolveValue(operand);
        if (type instanceof IRType.Int intType && intType.bits() < 32) {
            // nabu_int_to_string neemt i32, maar char/byte/short zijn hier
            // nog smal. Een char verbreedt zonder teken, byte/short met.
            value = coerceInt(value, LLVMInt32TypeInContext(ctx), intType.unsigned());
        }
        PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, value);
        Reference.reachabilityFence(args);
        return LLVMBuildCall2(builder, LLVMGlobalGetValueType(fn), fn, args, 1, ".tostr");
    }

    // -------------------------------------------------------
    // Geheugen
    // -------------------------------------------------------

    private void emitAlloca(IRInstruction.Alloca a) {
        // Altijd in het entry-blok: de bytecode-lowering maakt het slot van
        // een lokale variabele aan waar die voor het eerst geschreven wordt,
        // en dat blok domineert lang niet elk later gebruik ("Instruction
        // does not dominate all uses"). Een slot in het entry-blok domineert
        // de hele functie (en mem2reg promoveert alleen entry-allocas).
        LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        LLVMBasicBlockRef entry = LLVMGetEntryBasicBlock(LLVMGetBasicBlockParent(current));
        LLVMValueRef firstInstr = LLVMGetFirstInstruction(entry);
        boolean hoist = firstInstr != null && !firstInstr.isNull();
        if (hoist) {
            LLVMPositionBuilder(builder, entry, firstInstr);
        }
        LLVMValueRef ptr = LLVMBuildAlloca(builder,
                types.map(a.allocType()),
                new BytePointer(nameOf(a.result())));
        if (hoist) {
            LLVMPositionBuilderAtEnd(builder, current);
        }
        storeLocal(a.result(), ptr);
    }

    private static boolean isIntegerType(LLVMTypeRef type) {
        return LLVMGetTypeKind(type) == LLVMIntegerTypeKind;
    }

    private static boolean isFloatingType(LLVMTypeRef type) {
        int kind = LLVMGetTypeKind(type);
        return kind == LLVMFloatTypeKind || kind == LLVMDoubleTypeKind;
    }

    private static boolean isPointerType(LLVMTypeRef type) {
        return LLVMGetTypeKind(type) == LLVMPointerTypeKind;
    }

    /**
     * Past een integer aan naar {@code target}: i1 (boolean) wordt
     * nul-uitgebreid, de rest teken-uitgebreid of afgekapt. LET OP: char en
     * short delen in de IR het type i16, dus een char >= 0x8000 wordt hier
     * (net als in {@link #emitCast}) ten onrechte teken-uitgebreid.
     */
    private LLVMValueRef coerceInt(LLVMValueRef value, LLVMTypeRef target) {
        return coerceInt(value, target, false);
    }

    /** Als {@link #coerceInt(LLVMValueRef, LLVMTypeRef)}; {@code unsigned} (char) verbreedt met nullen. */
    private LLVMValueRef coerceInt(LLVMValueRef value, LLVMTypeRef target, boolean unsigned) {
        int from = LLVMGetIntTypeWidth(LLVMTypeOf(value));
        int to = LLVMGetIntTypeWidth(target);
        if (from == to) return value;
        if (from > to) return LLVMBuildTrunc(builder, value, target, ".trunc");
        return from == 1 || unsigned
                ? LLVMBuildZExt(builder, value, target, ".zext")
                : LLVMBuildSExt(builder, value, target, ".sext");
    }

    /** Of de IR-waarde een char is (een i16 die zonder teken verbreedt). */
    private static boolean isUnsigned(final IRValue value) {
        return value != null && value.type() instanceof IRType.Int intType && intType.unsigned();
    }

    /** Een integer die als referentie gebruikt wordt (in bytecode: de 0 van ifnull). */
    private LLVMValueRef intToPointer(LLVMValueRef value, LLVMTypeRef pointerType) {
        if (LLVMIsConstant(value) != 0 && LLVMIsNull(value) != 0) {
            return LLVMConstPointerNull(pointerType);
        }
        return LLVMBuildIntToPtr(builder, value, pointerType, ".toptr");
    }

    /** Past {@code value} aan naar {@code target} als beide integers zijn. */
    private LLVMValueRef coerceTo(LLVMValueRef value, LLVMTypeRef target) {
        return coerceTo(value, target, false);
    }

    private LLVMValueRef coerceTo(LLVMValueRef value, LLVMTypeRef target, boolean unsigned) {
        LLVMTypeRef actual = LLVMTypeOf(value);
        if (isIntegerType(actual) && isIntegerType(target)) {
            return coerceInt(value, target, unsigned);
        }
        if (isIntegerType(actual) && isPointerType(target)
                && LLVMIsConstant(value) != 0 && LLVMIsNull(value) != 0) {
            return LLVMConstPointerNull(target);
        }
        return value;
    }

    private static final boolean ATOMIC_ARRAYS = !"false".equals(System.getProperty("nabu.atomicArrays"));

    private void emitAllocaArray(IRInstruction.AllocaArray a) {
        // Layout: [i32 length][ element 0 ][ element 1 ]...
        // Totale bytes = ARRAY_HEADER_SIZE + count * elemSize
        LLVMValueRef count = resolveValue(a.size());
        long elemSize = arrayElementSize(a.allocType());
        emitSizeCheck(count);
        LLVMValueRef totalBytes = arrayTotalBytes(count, elemSize);
        // An array of primitives has no pointers: the collector need not scan it (the memory of that allocation is not
        // cleared, so that is done here). -Dnabu.atomicArrays=false switches it off.
        final boolean pointerFree = ATOMIC_ARRAYS
                && (a.allocType() instanceof IRType.Int || a.allocType() instanceof IRType.Float);
        final LLVMValueRef array = emitGcAlloc(totalBytes, pointerFree, nameOf(a.result()));
        storeArrayLength(array, count);
        if (LLVMIsConstant(count) != 0 && LLVMIsAConstantInt(count) != null) {
            arrayLengths.put(array, LLVMConstIntGetSExtValue(count));
        }
        final String arrayClass = arrayClassName(a);
        storeArrayElemSize(array, elemSize | ((long) (arrayClass != null ? arrayTypeId(arrayClass) : 0) << 8));
        storeLocal(a.result(), array);
    }


    private int arrayTypeId(final String arrayClass) {
        return shared.arrayTypeId(arrayClass);
    }

    /** The array type names in index order, starting at index 1. */
    List<String> arrayTypeNames() {
        return shared.arrayTypeNames();
    }

    /**
     * Bytes per element. The AllocaArray carries the array type (source and
     * bytecode IR alike), whose descriptor says the element: `[I` 4, `[J` 8,
     * `[Z`/`[B` 1, a reference 8. The pointer size of the array type itself
     * gave every source array 8-byte elements in the header, while its
     * elements are stored 4 bytes apart (an int[]): System.arraycopy then
     * copied twice the bytes. A plain element type (direct IR) still works.
     */
    private long arrayElementSize(final IRType allocType) {
        if (allocType instanceof IRType.Ptr ptr && ptr.jvmDescriptor() != null
                && ptr.jvmDescriptor().startsWith("[") && ptr.jvmDescriptor().length() > 1) {
            return switch (ptr.jvmDescriptor().charAt(1)) {
                case 'Z', 'B' -> 1;
                case 'C', 'S' -> 2;
                case 'I', 'F' -> 4;
                case 'J', 'D' -> 8;
                default -> sizeOf(LLVMPointerTypeInContext(ctx, 0));
            };
        }
        return sizeOf(types.map(allocType));
    }

    /** The JVM name of the allocated array type ("[Ljava/lang/String;", "[I"), or null. */
    private static String arrayClassName(final IRInstruction.AllocaArray a) {
        if (a.allocType() instanceof IRType.Ptr ptr
                && ptr.jvmDescriptor() != null && ptr.jvmDescriptor().startsWith("[")) {
            return ptr.jvmDescriptor();
        }
        final String element = switch (a.allocType()) {
            case IRType.Ptr ptr when ptr.jvmDescriptor() != null
                    && (ptr.jvmDescriptor().startsWith("L") || ptr.jvmDescriptor().startsWith("[")) -> ptr.jvmDescriptor();
            case IRType.Bool ignored -> "Z";
            case IRType.Float f -> f.bits() == 32 ? "F" : "D";
            case IRType.Int i -> switch (i.bits()) {
                case 8 -> "B";
                case 16 -> i.unsigned() ? "C" : "S";
                case 64 -> "J";
                case 32 -> "I";
                default -> null;
            };
            default -> null;
        };
        return element != null ? "[" + element : null;
    }

    /**
     * {@code array.getClass()}: an array has no object header, so the class
     * comes from the runtime ({@code nabu_array_class}, from the element-type
     * index in the header). Object.getClass in C took the array's length for
     * a type pointer and answered String.
     */
    private boolean tryEmitArrayGetClass(final IRInstruction.Call call) {
        if (!"java.lang.Object_getClass".equals(call.function()) || call.args().isEmpty()
                || !isArrayReceiver(call.args().get(0))) {
            return false;
        }
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> params = new PointerPointer<>(1);
        params.put(0, ptrType);
        final LLVMTypeRef fnType = LLVMFunctionType(ptrType, params, 1, 0);
        LLVMValueRef fn = globalValueMap.get("@nabu_array_class");
        if (fn == null || fn.isNull()) {
            final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
            fn = LLVMGetNamedFunction(mod, "nabu_array_class");
            if (fn == null || fn.isNull()) {
                fn = LLVMAddFunction(mod, "nabu_array_class", fnType);
                LLVMSetLinkage(fn, LLVMExternalLinkage);
            }
            globalValueMap.put("@nabu_array_class", fn);
        }
        final PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, resolveValue(call.args().get(0)));
        final LLVMValueRef result = emitCallOrInvoke("nabu_array_class", fnType, fn, args, 1, call.result());
        if (call.result() != null) {
            storeLocal(call.result(), result);
        }
        return true;
    }

    private void emitHeapAlloc(IRInstruction.HeapAlloc ha) {
        // Registreer het resultaat voor koppeling aan de constructor-aanroep.
        pendingConstructorAllocs.addLast(ha.result());
        rememberAllocClass(ha.result(), ha.allocType());
        lastAllocatedObject = ha.result();

        ClassLayouts.ClassLayout layout = classLayouts.getFor(ha.allocType());
        if (layout != null) {
            final LLVMValueRef obj = emitGcAlloc(
                    LLVMConstInt(LLVMInt64TypeInContext(ctx), sizeOf(layout.structType), 0), false,
                    nameOf(ha.result()), classLayouts.mustStayOld(layout.internalName));
            initObjectHeader(obj, layout);
            storeLocal(ha.result(), obj);
            knownNonNull.add(obj);
            return;
        }

        // Fallback: geen bekende klasse — zoals voorheen een vaste buffer
        runHeapAllocFallback(ha);
    }

    private void emitStackAlloc(IRInstruction.StackAlloc sa) {
        // Stack-allocation van een niet-ontsnappend object: alloca van de struct,
        // header-init, en registratie voor constructor-koppeling.
        pendingConstructorAllocs.addLast(sa.result());
        rememberAllocClass(sa.result(), sa.allocType());
        lastAllocatedObject = sa.result();

        ClassLayouts.ClassLayout layout = classLayouts.getFor(sa.allocType());
        if (layout != null && sizeOf(layout.structType) <= 512) {
            // Alloca in het entry-blok (domineert de hele functie; mem2reg).
            LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
            LLVMBasicBlockRef entry = LLVMGetEntryBasicBlock(LLVMGetBasicBlockParent(current));
            LLVMValueRef firstInstr = LLVMGetFirstInstruction(entry);
            boolean hoist = firstInstr != null && !firstInstr.isNull();
            if (hoist) LLVMPositionBuilder(builder, entry, firstInstr);

            LLVMValueRef ptr = LLVMBuildAlloca(builder, layout.structType,
                    new BytePointer(nameOf(sa.result())));
            if (hoist) LLVMPositionBuilderAtEnd(builder, current);

            // Alloca is niet gezeroed: reference-velden zouden anders garbage bevatten.
            LLVMBuildMemSet(builder, ptr, LLVMConstInt(LLVMInt8TypeInContext(ctx), 0, 0),
                    LLVMConstInt(LLVMInt64TypeInContext(ctx), sizeOf(layout.structType), 0), 8);
            initObjectHeader(ptr, layout);
            storeLocal(sa.result(), ptr);
            knownNonNull.add(ptr);
            return;
        }

        // Fallback: onbekende klasse -> heap-alloc (stack-grootte onbekend).
        final IRInstruction.HeapAlloc ha = new IRInstruction.HeapAlloc(sa.result(), sa.allocType(), sa.location());
        emitHeapAlloc(ha);
    }

    /**
     * Extra bytes ná de object-header voor het runtime-state-slot van
     * library-objecten (offset sizeof(nabu_object) = 16B na Lever 1 fase 2).
     *
     * <p>De backend kent de instancevelden van niet-gecompileerde klassen
     * niet — veldtoegang loopt volledig via de runtime ({@code
     * java.lang.reflect.Field_getName(self)} enz.), die de bijbehorende C-struct dan
     * ook zelf moet onderbrengen. Die struct hangt aan het object via dit
     * slot; {@code nabu_init_object} zet het leeg. Grootte niet aanpassen
     * zonder {@code runtime/nabu_runtime.h} en {@code runtime/jcl_lite.c}
     * mee te nemen.
     */
    private static final long JCL_STATE_SLOT = 8;

    private void runHeapAllocFallback(IRInstruction.HeapAlloc ha) {
        // Onbekende (library) klassen bv. java/lang/Exception: de backend kent
        // geen layout, dus de runtime kan de object-header niet voor ons neerzetten
        // — die moet in IR gebeuren. Wij reserveren daarom zelf geheugen, met de
        // allocator van de gekozen strategie, en geven het aan de runtime die de
        // type-info in de header zet (`i8* nabu_init_object(i8* obj, i8* name)`).
        //
        // De grootte is één header plus het state-slot: meer instancevelden
        // weten we niet, die levert de runtime in haar eigen struct.
        final long headerSize = computeSizeOf(classLayouts.objectHeaderType());

        LLVMValueRef obj;
        if (ha.allocType() instanceof IRType.Ptr p && p.jvmDescriptor() != null) {
            final String internalName = ClassLayouts.fromDescriptor(p.jvmDescriptor());
            // A plain Thread has the room behind its state word that its subclasses have too (see
            // ClassLayouts.THREAD_ROOM_WORDS): the JDK writes there with Unsafe (the park blocker, the random
            // seed). With only the state word, LockSupport.setCurrentBlocker overwrote the next object.
            final long size = "java/lang/Thread".equals(internalName)
                    ? headerSize + 8L * ClassLayouts.THREAD_ROOM_WORDS
                    : headerSize + JCL_STATE_SLOT;
            obj = allocForStrategy(size, nameOf(ha.result()));
            // GC-strategie-onafhankelijk: het runtime-type-info komt van de naam.
            final LLVMValueRef initObjFn = globalValueMap.get("@nabu_init_object");
            if (initObjFn == null) {
                throw new IllegalStateException("Runtime helper @nabu_init_object not defined");
            }
            final LLVMValueRef nameStr = constants.resolveString(internalName, IRGlobal.Linkage.PRIVATE);
            PointerPointer<Pointer> args = new PointerPointer<>(2);
            args.put(0, obj);
            args.put(1, nameStr);
            obj = LLVMBuildCall2(builder, LLVMGlobalGetValueType(initObjFn), initObjFn, args, 2,
                    nameOf(ha.result()) + ".init");
        } else {
            // Geen interne naam (bv. een Ptr zonder descriptor): niemand kan dit
            // object identificeren, dus de header blijft leeg. Allocatie volgt
            // dezelfde strategie, zodat een GC-programma hier geen malloc-lek krijgt.
            obj = allocForStrategy(headerSize, nameOf(ha.result()));
        }
        storeLocal(ha.result(), obj);
    }

    /**
     * Reserveert {@code size} bytes met de allocator van de gekozen collector (zie {@code GarbageCollector}).
     */
    private LLVMValueRef allocForStrategy(final long size, final String name) {
        return emitGcAlloc(LLVMConstInt(LLVMInt64TypeInContext(ctx), size, 0), false, name, true);
    }

    static final String GC_ALLOC = "@nabu.gc.alloc";
    static final String GC_ALLOC_ATOMIC = "@nabu.gc.alloc.atomic";
    /** The allocation of the old generation: the same as GC_ALLOC unless the collector has a nursery. */
    static final String GC_ALLOC_OLD = "@nabu.gc.alloc.old";

    /**
     * A call to the allocation function of the collector. Zeroed memory that can hold pointers, or (pointerFree) memory
     * without pointers that the collector does not scan: that one is not cleared by the allocator, so it is cleared here.
     */
    private LLVMValueRef emitGcAlloc(final LLVMValueRef bytes, final boolean pointerFree, final String name) {
        return emitGcAlloc(bytes, pointerFree, name, false);
    }

    /** As above; old: the object must not live in a nursery (it can get a finalizer or a weak link, or is initialized by the runtime). */
    private LLVMValueRef emitGcAlloc(final LLVMValueRef bytes, final boolean pointerFree, final String name,
                                     final boolean old) {
        final LLVMValueRef allocFn = globalValueMap.get(old && !pointerFree ? GC_ALLOC_OLD
                : pointerFree ? GC_ALLOC_ATOMIC : GC_ALLOC);
        if (allocFn == null) {
            throw new IllegalStateException("Allocation helper not defined");
        }
        final PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, bytes);
        final LLVMValueRef memory = LLVMBuildCall2(builder, LLVMGlobalGetValueType(allocFn), allocFn, args, 1, name);
        if (pointerFree) {
            LLVMBuildMemSet(builder, memory, LLVMConstInt(LLVMInt8TypeInContext(ctx), 0, 0), bytes, 8);
        }
        return memory;
    }

    private final Tbaa tbaa;

    /**
     * The access tag of a field: its place in the struct and its type. A field a subclass inherits has the index it has
     * in the superclass, so every route to one field gives one tag; unrelated classes that share an index and a type
     * share a tag too (they may alias, which is safe).
     */
    private String fieldTag(final LLVMValueRef fieldPointer, final LLVMTypeRef type) {
        final LLVMValueRef gep = LLVMIsAGetElementPtrInst(fieldPointer);
        if (gep == null || gep.isNull() || LLVMGetNumOperands(gep) != 3) {
            return null;   // unknown place: no tag (an access without one may alias everything)
        }
        final LLVMValueRef index = LLVMGetOperand(gep, 2);
        if (LLVMIsAConstantInt(index) == null || LLVMIsAConstantInt(index).isNull()) {
            return null;
        }
        return "f" + LLVMConstIntGetZExtValue(index) + "." + Tbaa.typeKey(type);
    }

    private void initObjectHeader(LLVMValueRef obj, ClassLayouts.ClassLayout layout) {
        // obj[0] = header-struct H; H[0]=type-info (vtable/itable are in type_info, not the header)
        LLVMValueRef headerPtr = LLVMBuildStructGEP2(builder, layout.structType, obj, 0,
                ".header");
        LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                classLayouts.objectHeaderType(), headerPtr, ClassLayouts.HEADER_SLOT_TYPE,
                ".type.slot");
        LLVMBuildStore(builder, layout.typeInfoGlobal, typeSlot);
    }

    private void storeArrayLength(LLVMValueRef array, LLVMValueRef count) {
        // array[0] (i32) = count
        PointerPointer<Pointer> idx = new PointerPointer<>(1);
        idx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), 0, 0));
        LLVMValueRef lenSlot = LLVMBuildGEP2(builder, LLVMInt32TypeInContext(ctx),
                array, idx, 1, ".len.ptr");
        LLVMValueRef countI32 = LLVMBuildIntCast2(builder, count, LLVMInt32TypeInContext(ctx),
                0, new BytePointer(".len"));
        tbaa.mark(LLVMBuildStore(builder, countI32, lenSlot), "arr.len");
        Reference.reachabilityFence(idx);
    }

    /**
     * array[1] (i32) = grootte van één element in bytes. De runtime kent het
     * elementtype van een array niet, maar generieke kopieën
     * ({@code System.arraycopy}, {@code clone}) moeten weten hoeveel bytes een
     * element beslaat: met een vaste 8 schreef een kopie van een {@code byte[]}
     * acht keer voorbij het einde van de doel-array (heap-corruptie zodra
     * String/StringBuilder uit JDK-bytecode hun byte[]-buffers kopiëren).
     */
    private void storeArrayElemSize(LLVMValueRef array, long elemSize) {
        PointerPointer<Pointer> idx = new PointerPointer<>(1);
        idx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), 1, 0));
        LLVMValueRef slot = LLVMBuildGEP2(builder, LLVMInt32TypeInContext(ctx),
                array, idx, 1, ".esize.ptr");
        tbaa.mark(LLVMBuildStore(builder, LLVMConstInt(LLVMInt32TypeInContext(ctx), elemSize, 0), slot), "arr.esize");
        Reference.reachabilityFence(idx);
    }

    private LLVMValueRef arrayTotalBytes(LLVMValueRef count, long elemSize) {
        LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        LLVMValueRef c = LLVMBuildIntCast2(builder, count, i64, 0, new BytePointer(".c"));
        LLVMValueRef elemSz = LLVMConstInt(i64, elemSize, 0);
        LLVMValueRef dataBytes = LLVMBuildMul(builder, c, elemSz, new BytePointer(".data"));
        LLVMValueRef headerSize = LLVMConstInt(i64, ARRAY_HEADER_SIZE, 0);
        return LLVMBuildAdd(builder, headerSize, dataBytes, new BytePointer(".total"));
    }

    private void emitArrayLoad(IRInstruction.ArrayLoad al) {
        LLVMValueRef array = resolveValue(al.array());
        LLVMTypeRef elemType = types.map(al.elemType());
        final LLVMValueRef index = resolveValue(al.index());
        emitBoundsCheck(array, index, al.array(), al.index(), "Cannot load from " + arrayKind(al.elemType()) + " array");
        LLVMValueRef elemPtr = arrayElementPtr(array, index, elemType);
        LLVMValueRef val = LLVMBuildLoad2(builder, elemType, elemPtr,
                new BytePointer(nameOf(al.result())));
        tbaa.mark(val, "arr." + Tbaa.typeKey(elemType));
        storeLocal(al.result(), val);
    }

    /**
     * -Dnabu.gc.cardMarking=true (an experiment, see docs/gc-generational-design.md): every store of a reference into an
     * object or an array marks a card, one byte per 16 bytes of address space (a window of 256 MB, wrapping) in nabu_card_table (gc_boehm.c); with
     * NABU_CARD_STATS=1 the collector reports how many cards were dirty at each collection. Measures what the write
     * barrier of a generational collector would cost and how many cards a nursery collection would have to scan.
     */
    private static final boolean CARD_MARKING = Boolean.getBoolean("nabu.gc.cardMarking");

    private void markCard(final LLVMValueRef address) {
        final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
        final LLVMTypeRef i8 = LLVMInt8TypeInContext(ctx);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        LLVMValueRef table = LLVMGetNamedGlobal(mod, "nabu_card_table");
        if (table == null || table.isNull()) {
            table = LLVMAddGlobal(mod, LLVMArrayType(i8, 1 << 24), "nabu_card_table");
        }
        final LLVMValueRef bits = LLVMBuildPtrToInt(builder, address, i64, ".card.addr");
        final LLVMValueRef shifted = LLVMBuildLShr(builder, bits, LLVMConstInt(i64, 4, 0), ".card.shr");
        final LLVMValueRef index = LLVMBuildAnd(builder, shifted, LLVMConstInt(i64, (1 << 24) - 1, 0), ".card.idx");
        final PointerPointer<Pointer> indices = new PointerPointer<>(1);
        indices.put(0, index);
        final LLVMValueRef card = LLVMBuildGEP2(builder, i8, table, indices, 1, ".card.ptr");
        LLVMBuildStore(builder, LLVMConstInt(i8, 1, 0), card);
    }

    /**
     * -Dnabu.gc.nursery=true: the remembered-set barrier. A store of a reference into an object or array puts the address of
     * the slot in a buffer (nabu_remember) when the stored value points into the nursery, so that a nursery collection finds
     * the references from the old generation to young objects without scanning the old generation. The test is one
     * unsigned comparison against two globals of gc_boehm.c; the call is out of line.
     */
    private static final boolean NURSERY = Boolean.getBoolean("nabu.gc.nursery");

    private void rememberStore(final LLVMValueRef slot, final LLVMValueRef value) {
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final LLVMModuleRef mod = LLVMGetGlobalParent(function);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        LLVMValueRef lo = LLVMGetNamedGlobal(mod, "nabu_nursery_lo");
        if (lo == null || lo.isNull()) {
            lo = LLVMAddGlobal(mod, i64, "nabu_nursery_lo");
        }
        LLVMValueRef span = LLVMGetNamedGlobal(mod, "nabu_nursery_span");
        if (span == null || span.isNull()) {
            span = LLVMAddGlobal(mod, i64, "nabu_nursery_span");
        }
        LLVMValueRef fn = LLVMGetNamedFunction(mod, "nabu_remember");
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> params = new PointerPointer<>(1);
        params.put(0, ptrType);
        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), params, 1, 0);
        if (fn == null || fn.isNull()) {
            fn = LLVMAddFunction(mod, "nabu_remember", fnType);
            LLVMSetLinkage(fn, LLVMExternalLinkage);
        }
        final LLVMValueRef bits = LLVMBuildPtrToInt(builder, value, i64, ".rem.val");
        final LLVMValueRef loValue = LLVMBuildLoad2(builder, i64, lo, ".rem.lo");
        final LLVMValueRef spanValue = LLVMBuildLoad2(builder, i64, span, ".rem.span");
        final LLVMValueRef offset = LLVMBuildSub(builder, bits, loValue, ".rem.off");
        final LLVMValueRef young = LLVMBuildICmp(builder, LLVMIntULT, offset, spanValue, ".rem.young");
        // The new blocks belong to the same try region as the current one.
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef callBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("rem.call"));
        final LLVMBasicBlockRef doneBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("rem.done"));
        if (handler != null) {
            continuationHandlers.put(callBB, handler);
            continuationHandlers.put(doneBB, handler);
        }
        LLVMBuildCondBr(builder, young, callBB, doneBB);
        LLVMPositionBuilderAtEnd(builder, callBB);
        final PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, slot);
        LLVMBuildCall2(builder, fnType, fn, args, 1, "");
        LLVMBuildBr(builder, doneBB);
        LLVMPositionBuilderAtEnd(builder, doneBB);
    }

    private void emitArrayStore(IRInstruction.ArrayStore as) {
        LLVMValueRef array = resolveValue(as.array());
        LLVMTypeRef elemType = types.map(as.elemType());
        final LLVMValueRef index = resolveValue(as.index());
        emitBoundsCheck(array, index, as.array(), as.index(), "Cannot store to " + arrayKind(as.elemType()) + " array");
        final LLVMValueRef value = toElementWidth(resolveValue(as.value()), elemType, isUnsigned(as.value()));
        emitArrayStoreCheck(array, value);
        LLVMValueRef elemPtr = arrayElementPtr(array, index, elemType);
        final LLVMValueRef elementStore = LLVMBuildStore(builder, value, elemPtr);
        tbaa.mark(elementStore, "arr." + Tbaa.typeKey(elemType));
        if (CARD_MARKING && LLVMGetTypeKind(elemType) == LLVMPointerTypeKind) {
            markCard(elemPtr);
        }
        if (NURSERY && LLVMGetTypeKind(elemType) == LLVMPointerTypeKind) {
            rememberStore(elemPtr, LLVMGetOperand(elementStore, 0));
        }
    }

    private LLVMValueRef byteOffset(final LLVMValueRef pointer, final int bytes) {
        final PointerPointer<Pointer> indices = new PointerPointer<>(1);
        indices.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), bytes, 0));
        final LLVMValueRef result = LLVMBuildGEP2(builder, LLVMInt8TypeInContext(ctx), pointer, indices, 1, "");
        Reference.reachabilityFence(indices);
        return result;
    }

    /** Throws ArrayStoreException for a reference that the array, whose type may be narrower than declared, cannot hold. */
    private void emitArrayStoreCheck(final LLVMValueRef array, final LLVMValueRef value) {
        if (LLVMGetTypeKind(LLVMTypeOf(value)) != LLVMPointerTypeKind || LLVMIsAConstantPointerNull(value) != null) {
            return;
        }
        final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> params = new PointerPointer<>(2);
        params.put(0, ptrType);
        params.put(1, ptrType);
        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), params, 2, 0);
        LLVMValueRef fn = LLVMGetNamedFunction(mod, "nabu_check_array_store");
        if (fn == null || fn.isNull()) {
            fn = LLVMAddFunction(mod, "nabu_check_array_store", fnType);
            LLVMSetLinkage(fn, LLVMExternalLinkage);
        }
        // Inline: null, or a class of value that this array type took before (the runtime's cache), is a plain store
        final LLVMValueRef function = LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder));
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef checkBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("store.check"));
        final LLVMBasicBlockRef slowBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("store.slow"));
        final LLVMBasicBlockRef joinBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("store.done"));
        if (handler != null) {
            continuationHandlers.put(checkBB, handler);
            continuationHandlers.put(slowBB, handler);
            continuationHandlers.put(joinBB, handler);
        }
        final LLVMTypeRef i8 = LLVMInt8TypeInContext(ctx);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        LLVMBuildCondBr(builder, LLVMBuildICmp(builder, LLVMIntEQ, value, LLVMConstNull(ptrType), ""), joinBB, checkBB);

        LLVMPositionBuilderAtEnd(builder, checkBB);
        final LLVMValueRef type = LLVMBuildPtrToInt(builder, LLVMBuildLoad2(builder, ptrType, value, ""), i64, "");
        final LLVMValueRef word = LLVMBuildLoad2(builder, i32, byteOffset(array, 4), "");
        final LLVMValueRef hash = LLVMBuildXor(builder, LLVMBuildLShr(builder, type, LLVMConstInt(i64, 4, 0), ""),
                LLVMBuildZExt(builder, word, i64, ""), "");
        // nabu_array_store_cache of the runtime: 256 words, each rotr(type, 3) ^ (array type id << 44)
        final LLVMValueRef index = LLVMBuildAnd(builder, hash, LLVMConstInt(i64, 255, 0), "");
        LLVMValueRef cache = LLVMGetNamedGlobal(mod, "nabu_array_store_cache");
        if (cache == null || cache.isNull()) {
            cache = LLVMAddGlobal(mod, LLVMArrayType(i64, 256), "nabu_array_store_cache");
            LLVMSetLinkage(cache, LLVMExternalLinkage);
        }
        final PointerPointer<Pointer> indices = new PointerPointer<>(1);
        indices.put(0, index);
        final LLVMValueRef entry = LLVMBuildGEP2(builder, i64, cache, indices, 1, "");
        final LLVMValueRef rotated = LLVMBuildOr(builder, LLVMBuildLShr(builder, type, LLVMConstInt(i64, 3, 0), ""),
                LLVMBuildShl(builder, type, LLVMConstInt(i64, 61, 0), ""), "");
        final LLVMValueRef id = LLVMBuildZExt(builder, LLVMBuildLShr(builder, word, LLVMConstInt(i32, 8, 0), ""), i64, "");
        final LLVMValueRef key = LLVMBuildXor(builder, rotated, LLVMBuildShl(builder, id, LLVMConstInt(i64, 44, 0), ""), "");
        // one word, so another thread cannot show half an entry
        final LLVMValueRef seen = LLVMBuildLoad2(builder, i64, entry, "");
        LLVMSetOrdering(seen, LLVMAtomicOrderingMonotonic);
        LLVMSetAlignment(seen, 8);
        LLVMBuildCondBr(builder, LLVMBuildICmp(builder, LLVMIntEQ, seen, key, ""), joinBB, slowBB);

        LLVMPositionBuilderAtEnd(builder, slowBB);
        final PointerPointer<Pointer> args = new PointerPointer<>(2);
        args.put(0, array);
        args.put(1, value);
        emitCallOrInvoke("nabu_check_array_store", fnType, fn, args, 2, null);
        LLVMBuildBr(builder, joinBB);
        LLVMPositionBuilderAtEnd(builder, joinBB);
        Reference.reachabilityFence(indices);
        Reference.reachabilityFence(params);
        Reference.reachabilityFence(args);
    }

    /**
     * Integer division and remainder with the JVM's rules: a zero divisor throws ArithmeticException,
     * and Integer.MIN_VALUE / -1 wraps around (LLVM's sdiv would trap).
     */
    private LLVMValueRef emitIntegerDivision(final IRInstruction.BinaryOp.Op op, final LLVMValueRef left,
                                             final LLVMValueRef right, final BytePointer name) {
        final LLVMTypeRef type = LLVMTypeOf(right);
        final LLVMValueRef zero = LLVMConstInt(type, 0, 0);
        final LLVMValueRef minusOne = LLVMConstInt(type, -1L, 1);
        final LLVMValueRef one = LLVMConstInt(type, 1, 0);
        emitGuard(LLVMBuildICmp(builder, LLVMIntEQ, right, zero, ".div.zero"), "nabu_throw_arith");
        final LLVMValueRef isMinusOne = LLVMBuildICmp(builder, LLVMIntEQ, right, minusOne, ".div.m1");
        final LLVMValueRef safe = LLVMBuildSelect(builder, isMinusOne, one, right, ".div.safe");
        if (op == IRInstruction.BinaryOp.Op.DIV) {
            final LLVMValueRef quotient = LLVMBuildSDiv(builder, left, safe, ".div.q");
            final LLVMValueRef negated = LLVMBuildSub(builder, zero, left, ".div.neg");
            return LLVMBuildSelect(builder, isMinusOne, negated, quotient, name);
        }
        final LLVMValueRef remainder = LLVMBuildSRem(builder, left, safe, ".rem.r");
        return LLVMBuildSelect(builder, isMinusOne, zero, remainder, name);
    }

    /** Throws ArrayIndexOutOfBoundsException (or NullPointerException for a null array) for a bad index. */
    private void emitBoundsCheck(final LLVMValueRef array, final LLVMValueRef index,
                                final IRValue arrayIr, final IRValue indexIr, final String npeMessage) {
        if (LLVMGetTypeKind(LLVMTypeOf(index)) != LLVMIntegerTypeKind) {
            return;
        }
        // Dataflow: als de array bewezen non-null is, sla de null-check over.
        boolean skipNull = false;
        if (nullnessResult != null && arrayIr instanceof IRValue.Temp at) {
            final var m = nullnessResult;
            if (m != null && m.inAt(currentIrBlockLabel, at.name()) == io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NON_NULL) {
                skipNull = true;
            }
        }
        // Dataflow: als de index bewezen in-bounds is, sla de hele check over.
        boolean skipAll = false;
        // (the analysis is only worked out for an array of known length: that is the only case it can remove the check)
        if (indexIr instanceof IRValue.Temp it && arrayLengths.get(array) != null && intervalResult() != null) {
            final var m = intervalResult().in(currentIrBlockLabel);
            if (m != null) {
                final var iv = m.get(it.name());
                if (iv != null && !iv.isTop() && !iv.isBottom()) {
                    final Long len = arrayLengths.get(array);
                    if (len != null && iv.lo() >= 0 && iv.hi() < len) {
                        skipAll = true;
                    }
                }
            }
        }
        if (skipAll) return;

        // Const index binnen een bekende lengte: check overbodig.
        final Long len = arrayLengths.get(array);
        if (len != null && LLVMIsConstant(index) != 0 && LLVMIsAConstantInt(index) != null) {
            final long idx = LLVMConstIntGetSExtValue(index);
            if (idx >= 0 && idx < len) {
                return;
            }
        }
        if (!skipNull) {
            emitReceiverNullCheck(array, "array access", npeMessage);
        } else {
            // nog steeds null-check op blok-niveau? knownNonNull bevat de LLVM-waarde al.
            knownNonNull.add(array);
        }
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final PointerPointer<Pointer> zeroIdx = new PointerPointer<>(1);
        zeroIdx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), 0, 0));
        final LLVMValueRef lenPtr = LLVMBuildGEP2(builder, i32, array, zeroIdx, 1, ".arr.len.ptr");
        final LLVMValueRef length = LLVMBuildLoad2(builder, i32, lenPtr, ".arr.len");
        tbaa.mark(length, "arr.len");
        Reference.reachabilityFence(zeroIdx);
        final LLVMValueRef index32 = coerceInt(index, i32, false);
        // Unsigned: a negative index is a huge one.
        emitGuard(LLVMBuildICmp(builder, LLVMIntUGE, index32, length, ".arr.oob"), "nabu_throw_aioobe",
                index32, length);
    }

    /** Throws NegativeArraySizeException when the size of a new array is below zero. */
    private void emitSizeCheck(final LLVMValueRef count) {
        if (LLVMIsAConstantInt(count) != null && LLVMConstIntGetSExtValue(count) >= 0) {
            return;
        }
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMValueRef size = coerceInt(count, i32, false);
        emitGuard(LLVMBuildICmp(builder, LLVMIntSLT, size, LLVMConstInt(i32, 0, 0), ".arr.neg"), "nabu_throw_negative_size", size);
    }

    /**
     * Continues in a block where {@code failure} is false; when it is true, calls the runtime
     * function {@code thrower} (which does not return) with the given integer arguments.
     */
    private void emitGuard(final LLVMValueRef failure, final String thrower, final LLVMValueRef... args) {
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final LLVMModuleRef mod = LLVMGetGlobalParent(function);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final PointerPointer<Pointer> params = new PointerPointer<>(Math.max(args.length, 1));
        for (int i = 0; i < args.length; i++) {
            params.put(i, i32);
        }
        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), params, args.length, 0);
        LLVMValueRef fn = LLVMGetNamedFunction(mod, thrower);
        if (fn == null || fn.isNull()) {
            fn = LLVMAddFunction(mod, thrower, fnType);
            LLVMSetLinkage(fn, LLVMExternalLinkage);
        }
        // The new blocks belong to the same try region as the current one.
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef failBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("guard.fail"));
        final LLVMBasicBlockRef okBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("guard.ok"));
        if (handler != null) {
            continuationHandlers.put(failBB, handler);
            continuationHandlers.put(okBB, handler);
        }
        LLVMBuildCondBr(builder, failure, failBB, okBB);
        LLVMPositionBuilderAtEnd(builder, failBB);
        final PointerPointer<Pointer> callArgs = new PointerPointer<>(Math.max(args.length, 1));
        for (int i = 0; i < args.length; i++) {
            callArgs.put(i, args[i]);
        }
        emitCallOrInvoke(thrower, fnType, fn, callArgs, args.length, null);
        LLVMBuildUnreachable(builder);
        LLVMPositionBuilderAtEnd(builder, okBB);
        Reference.reachabilityFence(params);
        Reference.reachabilityFence(callArgs);
    }

    /**
     * Gives an integer value the width of the array element it is stored in: an int constant
     * stored into a char[] or byte[] would otherwise write past its element and overwrite the next one.
     */
    private LLVMValueRef toElementWidth(final LLVMValueRef value, final LLVMTypeRef elemType, final boolean unsigned) {
        final LLVMTypeRef valueType = LLVMTypeOf(value);
        if (LLVMGetTypeKind(valueType) != LLVMIntegerTypeKind || LLVMGetTypeKind(elemType) != LLVMIntegerTypeKind) {
            return value;
        }
        final int valueWidth = LLVMGetIntTypeWidth(valueType);
        final int elemWidth = LLVMGetIntTypeWidth(elemType);
        if (valueWidth > elemWidth) {
            return LLVMBuildTrunc(builder, value, elemType, ".elem.trunc");
        }
        if (valueWidth < elemWidth) {
            // a char widens without a sign: (int) of U+FFFF is 65535
            return valueWidth == 1 || unsigned
                    ? LLVMBuildZExt(builder, value, elemType, ".elem.zext")
                    : LLVMBuildSExt(builder, value, elemType, ".elem.sext");
        }
        return value;
    }

    private void emitArrayLength(IRInstruction.ArrayLength al) {
        LLVMValueRef array = resolveValue(al.array());
        emitReceiverNullCheck(array, "array length", "Cannot read the array length");
        PointerPointer<Pointer> idx = new PointerPointer<>(1);
        idx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), 0, 0));
        LLVMValueRef lenPtr = LLVMBuildGEP2(builder, LLVMInt32TypeInContext(ctx),
                array, idx, 1, nameOf(al.result()) + ".len.ptr");
        LLVMValueRef len = LLVMBuildLoad2(builder, LLVMInt32TypeInContext(ctx), lenPtr,
                new BytePointer(nameOf(al.result())));
        storeLocal(al.result(), len);
        Reference.reachabilityFence(idx);
    }

    /** Berekent de pointer naar element @p index: array + ARRAY_HEADER_SIZE + index*elemSize. */
    private LLVMValueRef arrayElementPtr(LLVMValueRef array, LLVMValueRef index,
                                         LLVMTypeRef elemType) {
        // base = array + ARRAY_HEADER_SIZE
        PointerPointer<Pointer> hIdx = new PointerPointer<>(1);
        hIdx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), ARRAY_HEADER_SIZE, 0));
        LLVMValueRef base = LLVMBuildGEP2(builder, LLVMInt8TypeInContext(ctx), array,
                hIdx, 1, ".arr.base");
        // elemPtr = base + index*elemSize
        PointerPointer<Pointer> eIdx = new PointerPointer<>(1);
        eIdx.put(0, index);
        LLVMValueRef elemPtr = LLVMBuildGEP2(builder, elemType, base, eIdx, 1,
                ".arr.elem");
        Reference.reachabilityFence(hIdx);
        Reference.reachabilityFence(eIdx);
        return elemPtr;
    }

    private static final long ARRAY_HEADER_SIZE = 8;

    private long sizeOf(LLVMTypeRef type) {
        LLVMTargetDataRef dl = LLVMCreateTargetData(new BytePointer(ClassLayouts.DATA_LAYOUT));
        long size = LLVMABISizeOfType(dl, type);
        LLVMDisposeTargetData(dl);
        return size;
    }

    private void emitMonitorEnter(IRInstruction.MonitorEnter me) {
        LLVMValueRef obj = resolveValue(me.object());
        if (nullMessage != null) {
            emitReceiverNullCheck(obj, "monitorenter", nullMessage);
        }
        LLVMValueRef fn = globalValueMap.get("@nabu_monitorenter");
        if (fn == null)
            throw new IllegalStateException("Runtime helper @nabu_monitorenter not defined");

        PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, obj);

        LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);
        LLVMBuildCall2(builder, fnType, fn, args, 1, "");
    }

    private void emitMonitorExit(IRInstruction.MonitorExit mx) {
        LLVMValueRef obj = resolveValue(mx.object());
        LLVMValueRef fn = globalValueMap.get("@nabu_monitorexit");
        if (fn == null)
            throw new IllegalStateException("Runtime helper @nabu_monitorexit not defined");

        PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, obj);

        LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);
        LLVMBuildCall2(builder, fnType, fn, args, 1, "");
    }

    private long computeSizeOf(LLVMTypeRef type) {
        LLVMTargetDataRef dataLayout = LLVMGetModuleDataLayout(
                LLVMGetGlobalParent(
                        LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))));
        return LLVMABISizeOfType(dataLayout, type);
    }

    private void emitLoad(IRInstruction.Load load) {
        IRValue target = load.ptr();

        // Object-veldtoegang: Values(obj, Named(...))
        if (isObjectFieldAccess(target)) {
            LLVMValueRef llvmPtr = resolveObjectFieldPointer(target, "Cannot read");
            if (llvmPtr == null) {
                // Onbekend veld (bibliotheek/layout): geen load bouwen;
                // het resultaat wordt als undef behandeld om verdere
                // emissie niet te laten crashen.
                if (load.result() != null) {
                    storeLocal(load.result(), LLVMGetUndef(types.map(load.result().type())));
                }
                return;
            }
            LLVMTypeRef pointee = types.map(objectFieldPointeeType(target));
            LLVMValueRef val = LLVMBuildLoad2(builder, pointee, llvmPtr,
                    new BytePointer(nameOf(load.result())));
            tbaa.mark(val, fieldTag(llvmPtr, pointee));
            val = markVolatileLoad(val, (IRValue.Named) ((IRValue.Values) target).values().getLast(), llvmPtr);
            storeLocal(load.result(), val);
            return;
        }

        IRType ptrType = target.type();

        // Statisch veld: het frontend-type is hier het WAARDE-type, terwijl
        // resolveValue het adres van de static global teruggeeft. Laad dan de
        // waarde van die global.
        //
        // De conditie mag NIET op de vorm van het type steunen: een
        // referentie-type is zelf een Ptr(I8, descriptor). Zou die tak dan
        // worden overgeslagen en belandt de load in de generieke
        // pointer-route, die `pointee()` (dus i8) laadt in plaats van de
        // verwijzing zelf. Voor primitieven (geen Ptr) gold die route ook
        // al; de static-ness dekt beide gevallen.
        if (target instanceof IRValue.Named namedStatic && namedStatic.isStatic()) {
            LLVMValueRef global = resolveValue(target);
            // resolveValue kan via de suffix-fallback een FUNCTIE teruggeven
            // (globalValueMap bevat functies en globals door elkaar). Het
            // value-type is dan een functietype; een load daarvan laat LLVM
            // (release-build, llvm_unreachable) de JVM hard crashen.
            LLVMValueRef asGlobalVar = LLVMIsAGlobalVariable(global);
            if (asGlobalVar == null || asGlobalVar.isNull()) {
                throw new IllegalStateException(
                        "Static field " + namedStatic.name()
                                + " (owner=" + namedStatic.ownerType()
                                + ") does not resolve to a global variable but to: "
                                + LLVMGetValueName(global).getString());
            }
            LLVMTypeRef valueType = LLVMGlobalGetValueType(global);
            if (valueType == null || valueType.isNull()) {
                valueType = types.map(ptrType);
            }
            LLVMValueRef val = LLVMBuildLoad2(builder, valueType, global,
                    new BytePointer(nameOf(load.result())));
            val = markVolatileLoad(val, namedStatic, global);
            storeLocal(load.result(), val);
            return;
        }

        LLVMValueRef llvmPtr;
        LLVMTypeRef loadType;
        if (target instanceof IRValue.Temp t && t.name().startsWith("%phi")) {
            // SSA-phi-slot: een `Temp` met een t-ye (i32 e.d.) verwijst naar
            // een gedeeld stackslot (aangemaakt in FunctionEmitter.emitBody).
            LLVMValueRef slotPtr = localValueMap.get(t.name());
            if (slotPtr == null) {
                throw new IllegalStateException(
                        "No phi slot alloca for: " + t.name());
            }
            // Alloca[type=phi-temp-type] -> load met het resultaat-type.
            loadType = types.map(load.result() != null
                    ? load.result().type() : t.type());
            LLVMValueRef val = LLVMBuildLoad2(builder, loadType, slotPtr,
                    new BytePointer(nameOf(load.result())));
            storeLocal(load.result(), val);
            return;
        }

        // Defensieve check: ptr moet een pointer-type zijn
        if (!(ptrType instanceof IRType.Ptr ptr)) {
            throw new IllegalStateException(
                    "emitLoad expects a pointer type, but got: "
                            + ptrType + " for value: " + nameOf(target)
                            + "\nTip: parameters are not pointers — use them directly "
                            + "or store them via emitAlloca + emitStore.");
        }

        llvmPtr = resolveValue(target);
        loadType = types.map(ptr.pointee());
        LLVMValueRef val     = LLVMBuildLoad2(builder,
                loadType, llvmPtr,
                new BytePointer(nameOf(load.result())));
        storeLocal(load.result(), val);
    }

    /**
     * A load of a volatile field must not be hoisted out of a loop, and a thread that spins on it must let
     * the others run: threads run one at a time (see nabu_gil_*), so the runtime is told about each such read.
     */
    private LLVMValueRef markVolatileLoad(final LLVMValueRef plainLoad, final IRValue.Named field, final LLVMValueRef address) {
        final boolean isVolatile = (field.ownerType() != null && classLayouts.isVolatileField(field.ownerType(), field.name()))
                || (field.isStatic() && classLayouts.isVolatileStatic(field.name()));
        if (!isVolatile) {
            return plainLoad;
        }
        final LLVMValueRef load;
        final LLVMTypeRef loadedType = LLVMTypeOf(plainLoad);
        if (LLVMGetTypeKind(loadedType) == LLVMIntegerTypeKind && LLVMGetIntTypeWidth(loadedType) == 1) {
            // A boolean is an i1, which has no atomic access: read the byte, atomically, and cut it back to a bit.
            // (A plain read here would let the Dekker pattern of VirtualThread park/unpark lose a wake-up on arm64.)
            final LLVMValueRef wide = LLVMBuildLoad2(builder, LLVMInt8TypeInContext(ctx), address, "volatile.byte");
            LLVMSetVolatile(wide, 1);
            makeAtomic(wide, LLVMTypeOf(wide));
            load = LLVMBuildTrunc(builder, wide, loadedType, "volatile.bool");
        } else {
            LLVMSetVolatile(plainLoad, 1);
            makeAtomic(plainLoad, loadedType);
            load = plainLoad;
        }
        final LLVMValueRef hint = globalValueMap.get("@nabu_spin_hint_value");
        final LLVMValueRef flag = globalValueMap.get("@nabu_spin_hints");
        if (hint == null || flag == null) {
            return load;
        }
        // Only while the threads take turns: a load and a jump instead of a call on every volatile read.
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        branchedBlocks.add(current);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMValueRef enabledValue = LLVMBuildLoad2(builder, i32, flag, "spinhints");
        LLVMSetAlignment(enabledValue, 4);
        LLVMSetOrdering(enabledValue, LLVMAtomicOrderingMonotonic);
        final LLVMValueRef enabled = LLVMBuildICmp(builder, LLVMIntNE, enabledValue, LLVMConstInt(i32, 0, 0), "spinning");
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final LLVMBasicBlockRef hintBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("spin.hint"));
        final LLVMBasicBlockRef contBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("spin.cont"));
        LLVMBuildCondBr(builder, enabled, hintBlock, contBlock);
        LLVMPositionBuilderAtEnd(builder, hintBlock);
        final LLVMValueRef bits = spinValueBits(load);
        if (bits != null) {
            final PointerPointer<Pointer> args = new PointerPointer<>(2);
            args.put(0, address);
            args.put(1, bits);
            LLVMBuildCall2(builder, LLVMGlobalGetValueType(hint), hint, args, 2, "");
            Reference.reachabilityFence(args);
        }
        LLVMBuildBr(builder, contBlock);
        LLVMPositionBuilderAtEnd(builder, contBlock);
        return load;
    }

    /**
     * The value that was read, as 64 bits: a spin keeps reading the same one, a counter does not. Null for a type
     * that cannot be shown that way.
     */
    private LLVMValueRef spinValueBits(final LLVMValueRef load) {
        final LLVMTypeRef type = LLVMTypeOf(load);
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(LLVMGetTypeContext(type));
        final int kind = LLVMGetTypeKind(type);
        if (kind == LLVMPointerTypeKind) {
            return LLVMBuildPtrToInt(builder, load, i64, "");
        }
        if (kind == LLVMDoubleTypeKind) {
            return LLVMBuildBitCast(builder, load, i64, "");
        }
        if (kind == LLVMFloatTypeKind) {
            final LLVMValueRef asInt = LLVMBuildBitCast(builder, load, LLVMInt32TypeInContext(LLVMGetTypeContext(type)), "");
            return LLVMBuildZExt(builder, asInt, i64, "");
        }
        if (kind == LLVMIntegerTypeKind) {
            return LLVMGetIntTypeWidth(type) == 64 ? load : LLVMBuildZExt(builder, load, i64, "");
        }
        return null;
    }

    /**
     * A volatile access is sequentially consistent (JLS 17.4): threads run in parallel, and the store of one must
     * be visible to the load of another in order. Only the sizes the hardware can do atomically.
     */
    private static void makeAtomic(final LLVMValueRef instruction, final LLVMTypeRef type) {
        final int kind = LLVMGetTypeKind(type);
        final int bytes;
        if (kind == LLVMPointerTypeKind || kind == LLVMDoubleTypeKind) {
            bytes = 8;
        } else if (kind == LLVMFloatTypeKind) {
            bytes = 4;
        } else if (kind == LLVMIntegerTypeKind) {
            final int bits = LLVMGetIntTypeWidth(type);
            if (bits != 8 && bits != 16 && bits != 32 && bits != 64) {
                return;
            }
            bytes = bits / 8;
        } else {
            return;
        }
        LLVMSetAlignment(instruction, bytes);
        LLVMSetOrdering(instruction, LLVMAtomicOrderingSequentiallyConsistent);
    }

    /** Whether a store to this target writes a volatile field. */
    private boolean isVolatileTarget(final IRValue target) {
        if (isObjectFieldAccess(target)) {
            final IRValue.Named named = (IRValue.Named) ((IRValue.Values) target).values().getLast();
            return named.ownerType() != null && classLayouts.isVolatileField(named.ownerType(), named.name());
        }
        return target instanceof IRValue.Named named && named.isStatic() && classLayouts.isVolatileStatic(named.name());
    }

    /** A store to a stack slot or a static (a global of the image) needs no remembered-set entry: both are roots. */
    private static boolean isStackSlotOrGlobal(final LLVMValueRef ptr) {
        final LLVMValueRef alloca = LLVMIsAAllocaInst(ptr);
        final LLVMValueRef global = LLVMIsAGlobalVariable(ptr);
        return (alloca != null && !alloca.isNull()) || (global != null && !global.isNull());
    }

    private void emitStore(IRInstruction.Store store) {
        IRValue target = store.ptr();
        LLVMValueRef ptr = isObjectFieldAccess(target)
                ? resolveObjectFieldPointer(target, "Cannot assign")
                : resolveValue(target);
        if (ptr == null) {
            // Geen layout (bibliotheekklasse): schrijven zou buiten het
            // object vallen, dus deze toewijzing wordt overgeslagen.
            return;
        }
        LLVMValueRef value = resolveValue(store.value());
        LLVMValueRef slot = LLVMIsAAllocaInst(ptr);
        if (slot != null && !slot.isNull()) {
            // Een stackslot heeft één vast type (bv. het i32-merge-slot van
            // de operand-stack), de geschreven waarde kan smaller zijn
            // (boolean/byte/char/short): zonder aanpassing blijven de hoge
            // bits van het slot ongedefinieerd.
            value = coerceTo(value, LLVMGetAllocatedType(slot), isUnsigned(store.value()));
        } else {
            // Hetzelfde voor een statisch veld (global) en een objectveld: de
            // bytecode zet een boolean/byte/char/short als int (`iconst_1;
            // putstatic COMPACT_STRINGS`). Een i32-store in een i1-global
            // schreef 4 bytes en overschreef de buren.
            final LLVMValueRef global = LLVMIsAGlobalVariable(ptr);
            if (global != null && !global.isNull()) {
                value = coerceTo(value, LLVMGlobalGetValueType(global), isUnsigned(store.value()));
            } else if (isObjectFieldAccess(target)) {
                value = coerceTo(value, types.map(objectFieldPointeeType(target)), isUnsigned(store.value()));
            }
        }
        final boolean isVolatileStore = isVolatileTarget(target);
        final LLVMTypeRef valueType = LLVMTypeOf(value);
        if (isVolatileStore && LLVMGetTypeKind(valueType) == LLVMIntegerTypeKind && LLVMGetIntTypeWidth(valueType) == 1) {
            // A boolean is an i1, which has no atomic access: write the byte.
            value = LLVMBuildZExt(builder, value, LLVMInt8TypeInContext(ctx), "volatile.byte");
        }
        final LLVMValueRef storeInstruction = LLVMBuildStore(builder, value, ptr);
        if (isObjectFieldAccess(target)) {
            tbaa.mark(storeInstruction, fieldTag(ptr, valueType));
        }
        if (isVolatileStore) {
            LLVMSetVolatile(storeInstruction, 1);
            makeAtomic(storeInstruction, LLVMTypeOf(value));
        }
        if (CARD_MARKING && isObjectFieldAccess(target) && LLVMGetTypeKind(valueType) == LLVMPointerTypeKind) {
            markCard(ptr);
        }
        if (NURSERY && LLVMGetTypeKind(valueType) == LLVMPointerTypeKind && !isStackSlotOrGlobal(ptr)) {
            rememberStore(ptr, value);
        }
    }

    // -------------------------------------------------------
    // Aanroepen
    // -------------------------------------------------------

    /**
     * De callee-parameters incl. de impliciete receiver: non-static callkinds
     * hebben de JVM-receiver als eerste 'arg' — de callee's IRFunction draagt
     * %this als eerste param, dus de overload-sleutel moet matchen.
     */
    private List<IRType> callParamsWithReceiver(final IRInstruction.Call call) {
        // Delegateer aan FnKeys: de overload-sleutel waarmee een callee
        // GEDECLAREERD wordt moet identiek zijn aan de sleutel waarmee hier
        // naar het symbol gezocht wordt. Twee losse implementaties liepen
        // hier uiteen (descriptorloos receiver vs. receiver mét descriptor)
        // en misten dan het eigen symbool ('PI32I32' vs 'P…I32I32').
        return new ArrayList<>(FnKeys.callParams(call));
    }

    private void emitCall(IRInstruction.Call rawCall) {
        // Super-constructor-aanroep (super(...)): de <Class>_super-call is een
        // frontend-bridge. Als de super-klasse in deze compilatie zit, emitteer
        // een DIRECTE call naar diens <Class>_init (args bevatten al 'this' als
        // eerste parameter); anders blijft het een no-op (de super heeft dan
        // geen native state die hier geïnitialiseerd moet worden).
        if (rawCall.function().endsWith("_super")) {
            if (!tryEmitSuperConstructor(rawCall) && "java.lang.Thread_super".equals(rawCall.function())) {
                // super(...) of a subclass of Thread: the C runtime makes the thread state, per number of arguments.
                final List<IRType> params = new ArrayList<>();
                params.add(new IRType.Ptr(IRType.I8));
                params.addAll(rawCall.paramTypes());
                emitCall(new IRInstruction.Call(CallKind.STATIC, IRType.VOID, params, null,
                        "java.lang.Thread_init$" + CallTargets.threadInitSuffix(rawCall.paramTypes()), rawCall.args(), rawCall.location()));
            }
            return;
        }

        // Array-clone met eigenaar-owner -> generiek Object_clone-symbool
        // (zie CallTargets); vóór de dispatch-routes, want een array heeft
        // geen vtable.
        final IRInstruction.Call call = classLayouts.canonicalize(CallTargets.normalize(rawCall));

        // getClass() of null throws; the runtime answers it for its own use
        if ("java.lang.Object_getClass".equals(call.function()) && !call.args().isEmpty() && !isFunctionThis(call.args().get(0))) {
            final LLVMValueRef target = resolveValue(call.args().get(0));
            if (LLVMGetTypeKind(LLVMTypeOf(target)) == LLVMPointerTypeKind) {
                emitReceiverNullCheck(target, call.function(), invokeMessage(call));
            }
        }

        if (tryEmitArrayGetClass(call)) {
            return;
        }

        // Virtuele dispatch: als de receiver een bekende klasse is met een
        // vtable-slot voor deze methode, roepen we indirect via de vtable aan.
        if (call.callKind() == CallKind.VIRTUAL && tryEmitVirtualCall(call)) {
            return;
        }
        // Een Object-methode via een interface-type (`invokeinterface
        // Appendable.toString`, JLS §9.2): geen itable-slot, maar elke vtable
        // begint met die van Object. Zonder dit werd het een directe call naar
        // Object.toString, en gaf Formatter.toString "java/lang/StringBuilder@…"
        // in plaats van de opgebouwde tekst.
        if (call.callKind() == CallKind.INTERFACE && call.function() != null
                && call.function().startsWith("java.lang.Object_")
                && tryEmitVirtualCall(call)) {
            return;
        }

        // Interface-dispatch: via de itable van de receiver-klasse. Ook wanneer
        // het statische type een interface is maar de call als VIRTUAL is
        // gemarkeerd: het object is dan een concrete implementatie en de enige
        // juiste route is de itable.
        // Not for invokespecial (`Iface.super.m()`, a default method calling the one of its super interface): that is
        // a direct call, also with an interface-typed receiver. Dispatching it ran the override that called it.
        // Nor for a static call: its first argument is no receiver (MetadataBuildingContext's default
        // isPreferJavaTimeJdbcTypesEnabled() calls the static one of that name with a ServiceRegistry, which was then
        // dispatched through the registry's itable).
        if ((call.callKind() == CallKind.INTERFACE
                || (call.callKind() != CallKind.SPECIAL && call.callKind() != CallKind.STATIC
                    && isInterfaceReceiver(call)))
                && tryEmitInterfaceCall(call)) {
            return;
        }
        // An invokevirtual of a method the class only inherits from an
        // interface (`AbstractImmutableList.contains` calls `this.indexOf`,
        // which only List declares): canonicalize maps it to the interface
        // method, which has no vtable slot. Dispatch through the itable as for
        // invokeinterface; a direct call went to the abstract declaration (a
        // stub, or a jcl-lite C version for C collections).
        if (call.callKind() == CallKind.VIRTUAL && classLayouts.ownedByInterface(call.function())
                && tryEmitInterfaceCall(call)) {
            return;
        }

        // A direct call of an instance method throws for a null receiver too: a private method, or a method that
        // no class implements. Only bytecode says for which calls (it then worded the message). Not for a method of
        // the JDK: the runtime has no object for some things the JVM has one for (a class loader, a module), and
        // the JDK calls methods on them.
        if (nullMessage != null && call.callKind() != CallKind.STATIC && !isConstructorCall(call)
                && !isJdkMember(call.function()) && !call.args().isEmpty() && !isFunctionThis(call.args().get(0))) {
            final LLVMValueRef receiver = resolveValue(call.args().get(0));
            if (LLVMGetTypeKind(LLVMTypeOf(receiver)) == LLVMPointerTypeKind) {
                emitReceiverNullCheck(receiver, call.function(), nullMessage);
            }
        }

        LLVMValueRef fn = null;
        if (isConstructorCall(call)) {
            // Een constructor die met een methode van dezelfde naam botst, staat
            // onder een eigen symbool: de gewone naam is die van de methode.
            // De parameterlijst is nodig om de juiste overload te kiezen:
            // overloads delen de IR-functienaam.
            if (hasExplicitReceiver(call) && constructorCollidesWithMethod(call.function())) {
                // The class also has a method of this name (a private init()): the constructor is declared under
                // its own symbol, and the key of the plain name belongs to the method.
                fn = globalValueMap.get("@" + FnKeys.fnKey(call.function() + "$ctor", call.paramTypes()));
                if (!arityMatches(fn, emittedArgCount(call))) {
                    fn = null;
                }
            }
            if ((fn == null || fn.isNull()) && hasExplicitReceiver(call)) {
                // Bytecode-conventie: de receiver staat in de operanden en de
                // paramTypes zijn exact die van de descriptor. De declaratie
                // staat onder precies die sleutel (zonder receiver), dus eerst
                // exact zoeken: de naam-gebaseerde lookup hieronder kiest bij
                // meerdere overloads met hetzelfde soort-profiel een
                // willekeurige, of vindt niets en laat een extern achter.
                fn = globalValueMap.get("@" + FnKeys.fnKey(
                        call.function(), call.paramTypes()));
                if (!arityMatches(fn, emittedArgCount(call))) {
                    fn = null;
                }
            }
            if (fn == null || fn.isNull()) {
                fn = lookupDeclared(call.function(), callParamsWithReceiver(call),
                        call.returnType());
            }
            if (fn == null || fn.isNull()) {
                // LET OP: de overload-sleutel wordt mét '@' opgeslagen
                // (FunctionEmitter.declareSignature), dus de lookup hoort hier
                // ook de '@' te bevatten. Zonder die prefix mist elke
                // sleutel-lookup en valt de call terug op de kale naam, waar de
                // laatste overload wint — LLVM meldt dan "Incorrect number of
                // arguments passed to called function".
                fn = globalValueMap.get("@" + FnKeys.fnKey(
                        call.function(), callParamsWithReceiver(call)));
            }
            if (fn == null || fn.isNull()) {
                // Alleen als de kale naam ook qua aantal argumenten past. Een
                // ad-hoc extern ('_init' van een niet-gecompileerde klasse) is
                // onder de kale naam geregistreerd met de shape van de EERSTE
                // call; zonder deze check bond een call met een ander aantal
                // argumenten daar aan en volgde "Incorrect number of arguments".
                fn = globalValueMap.get("@" + call.function());
                if (!arityMatches(fn, emittedArgCount(call))) {
                    fn = null;
                }
            }
        } else {
            fn = globalValueMap.get("@" + FnKeys.fnKey(
                    call.function(), call.paramTypes()));
            if (fn == null || fn.isNull()) {
                // Legacy: ook de receiver-meetellende sleutel proberen.
                fn = globalValueMap.get("@" + FnKeys.fnKey(
                        call.function(), callParamsWithReceiver(call)));
            }
            if (fn == null || fn.isNull()) {
                fn = lookupExternalInstance(call.function(), call);
            }
            // Eerst de overload-bewuste lookup, dan pas de kale naam: onder de
            // kale naam staat de EERST gedeclareerde overload, en die bond
            // elke aanroep waarvan de exacte sleutel miste (bv.
            // `isNonDefault(String[], String[])` aan `isNonDefault(Object,
            // Object)`).
            if (fn == null || fn.isNull()) {
                // De functie is wél in deze compilatie gedeclareerd, maar dan onder
                // de simple-owner naam terwijl de call de gekwalificeerde naam
                // gebruikt (bv. 'package.Owner_method' -> 'Owner_method').
                fn = lookupDeclared(call.function(), callParamsWithReceiver(call),
                        emittedArgCount(call), call.returnType());
            }
            if (fn == null || fn.isNull()) {
                // Legacy-lookups (bestaande gedeclareerden zonder overload-sleutel)
                fn = globalValueMap.get("@" + call.function());
                if (!arityMatches(fn, emittedArgCount(call))) {
                    fn = null;
                }
            }
        }
        if (fn == null || fn.isNull()) {
            if (isConstructorCall(call)) {
                fn = declareExternalConstructor(call);
            } else {
                fn = lookupInherited(call);
                if ((fn == null || fn.isNull()) && isSignaturePolymorphic(call.function())) {
                    fn = declareSignaturePolymorphic(call);
                }
            }
        }
        if (fn != null && !fn.isNull() && isSignaturePolymorphic(call.function())
                && !returnTypeMatches(fn, call)) {
            // Zelfde parameters, ander resultaattype: bij een signature-
            // polymorfe methode hoort het resultaattype bij de call-site.
            fn = declareSignaturePolymorphic(call);
        }
        if ((fn == null || fn.isNull()) && !isConstructorCall(call)) {
            // De methode is nergens in deze compilatie gedeclareerd met dit
            // parameterprofiel: typisch een methode die geërfd is van een
            // klasse buiten de sluiting (bv. ClassLoader.definePackage via
            // BuiltinClassLoader). Een extern voor precies deze call-site;
            // de runtime of een stub levert het symbool.
            fn = declareSignaturePolymorphic(call);
            if (fn != null && !fn.isNull()) {
                BuildDiagnostics.warn(BuildDiagnostics.Category.UNDECLARED_CALL,
                        call.function() + " with parameters " + call.paramTypes()
                                + " (called in " + enclosingFunctionName() + ")");
            }
        }
        if (fn == null || fn.isNull()) {
            final var diagParams = callParamsWithReceiver(call);
            final var resolved = classLayouts.resolveFunction(call.function(), diagParams);
            final var argTypes = call.args().stream()
                    .map(a -> String.valueOf(a.type())).toList();
            final var knownKeys = globalValueMap.keySet().stream()
                    .filter(k -> k.contains(simpleNameOf(call.function())))
                    .sorted().toList();
            throw new IllegalStateException(
                    "Unknown function: " + FnKeys.fnKey(call.function(), diagParams)
                            + "\n  in IR function : " + enclosingFunctionName()
                            + "\n  call.function(): " + call.function()
                            + "\n  callKind       : " + call.callKind()
                            + "\n  paramTypes     : " + call.paramTypes()
                            + "\n  args           : " + call.args().size() + " " + argTypes
                            + "\n  resolveFunction: " + (resolved == null
                                    ? "null" : resolved.name + " params=" + resolved.params.stream()
                                            .map(IRValue::type).toList())
                            + "\n  bekende sleutels: " + knownKeys);
        }

        // Het fnType van de daadwerkelijke gedeclareerde callee is de enige
        // bron van waarheid die gegarandeerd consistent is met de args die we
        // emitten (incl. de impliciete receiver). De overload-key-lookup
        // garandeert dat 'fn' de juiste overload is (bh. Math.max(ptr,ptr));
        // een elders gedeclareerde variant met een ander type-profiel wordt
        // daardoor niet per abuis gebruikt.
        LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);

        // Constructor-aanroep: koppel het voorafgaande HeapAlloc-resultaat als
        // 'this' (eerste parameter), net zoals de Java-backend dit doet.
        List<IRValue> callArgs = call.args();
        if (isConstructorCall(call)) {
            if (hasExplicitReceiver(call)) {
                // De receiver staat al vooraan; alleen de bijbehorende
                // openstaande HeapAlloc afboeken.
                pendingConstructorAllocs.removeLastOccurrence(call.args().getFirst());
                pendingAllocClasses.remove(call.args().getFirst());
            } else {
                callArgs = prependThis(call.function(), call.args());
            }
        }

        // De C-runtime-helpers (nabu_instanceof, nabu_reflect_*, ...) krijgen
        // type- en veldnamen als const char*; alleen nabu_concat werkt op
        // Java-strings.
        final boolean runtimeHelper = call.function().startsWith("nabu_")
                && !call.function().equals("nabu_concat");
        constants.setRawStrings(runtimeHelper);
        PointerPointer<Pointer> args;
        try {
            args = buildArgs(callArgs);
        } finally {
            constants.setRawStrings(false);
        }
        int argCount = callArgs.size();

        // Vangnet voor de naam-gebaseerde fallbacks hierboven: die kiezen bij
        // een gemiste overload-sleutel de eerste overload met evenveel
        // parameters. Passen de werkelijke operanden daar qua soort
        // (integer/floating/pointer) niet op, dan een overload van dezelfde
        // naam zoeken waar ze wél op passen (bv. `Byte.valueOf(String)` dat
        // aan `valueOf(byte)` bond).
        if (fnType != null && !fnType.isNull() && !argKindsMatch(fnType, args, argCount)) {
            LLVMValueRef alternative = findOverloadByKinds(call.function(), args, argCount);
            if (alternative != null) {
                fn = alternative;
                fnType = LLVMGlobalGetValueType(alternative);
            }
        }

        if (fnType == null || fnType.isNull()) {
            throw new IllegalStateException(
                    "fnctype null for " + call.function()
                            + " paramTypes=" + call.paramTypes());
        }
        if (fn == null || fn.isNull()) {
            throw new IllegalStateException("fn null for " + call.function());
        }

        LLVMValueRef result = emitCallOrInvoke(call.function(), fnType, fn, args,
                argCount, call.result());
        Reference.reachabilityFence(args);

        if (call.result() != null)
            storeLocal(call.result(), result);
    }

    /**
     * Emitteert de super-constructor-keten: een {@code <Class>_super}-call wordt
     * vertaald naar een directe call naar {@code <Class>_init} wanneer die functie
     * in deze compilatie aanwezig is (de super-klasse is dan mee ge-compileerd).
     * De argumenten van de {@code _super}-call bevatten 'this' al als eerste
     * parameter (frontend-conventie), dus er wordt geen 'this' toegevoegd.
     *
     * @return {@code true} als een echte call is ge-emitteerd; {@code false} als
     *         de super-klasse niet in deze compilatie zit (no-op, zoals voorheen).
     */
    private boolean tryEmitSuperConstructor(IRInstruction.Call call) {
        String fn = call.function();
        String initName = fn.substring(0, fn.length() - "_super".length()) + "_init";
        LLVMValueRef fnVal = globalValueMap.get("@" + FnKeys.fnKey(
                initName, callParamsWithReceiver(call)));
        if (fnVal == null || fnVal.isNull()) {
            fnVal = lookupDeclared(initName, callParamsWithReceiver(call));
        }
        if (fnVal == null || fnVal.isNull()) {
            fnVal = globalValueMap.get("@" + initName);
        }
        if (fnVal == null || fnVal.isNull()) {
            // De super-klasse is mee gecompileerd, maar de frontend schreef de
            // constructor onder de simple-owner naam (bv. 'Animal_init' i.p.v.
            // 'pkg.Animal_init').
            fnVal = lookupDeclared(initName, callParamsWithReceiver(call));
        }
        if (fnVal == null || fnVal.isNull()) return false;

        LLVMTypeRef fnType = LLVMGlobalGetValueType(fnVal);
        PointerPointer<Pointer> args = buildArgs(call.args());
        emitCallOrInvoke(initName, fnType, fnVal, args, call.args().size(), call.result());
        Reference.reachabilityFence(args);
        return true;
    }

    /**
     * Declareert een als extern bekendte constructor (bv. een klasse uit de
     * runtime/rt zoals {@code java.lang.Exception}) waarvan de '&lt;init&gt;'
     * in deze module niet zelf gecodeward wordt. In het objectmodel van deze
     * backend wordt 'this' als een opaque i8* doorgegeven en is de return void.
     */
    private LLVMValueRef declareExternalConstructor(IRInstruction.Call call) {
        String name = call.function();
        String key = "@" + FnKeys.fnKey(name, callParamsWithReceiver(call));

        // Elke parameterlijst krijgt zijn eigen declaratie: dezelfde
        // '_init' deelt de IR-functienaam tussen constructors met en zonder
        // argumenten. Eén gedeclareerde shape per naam liet de andere
        // overloads een verkeerd aantal argumenten krijgen.
        LLVMValueRef existing = globalValueMap.get(key);
        if (existing != null && !existing.isNull()
                && arityMatches(existing, emittedArgCount(call))) {
            return existing;
        }

        LLVMBasicBlockRef bb = LLVMGetInsertBlock(builder);
        LLVMValueRef currentFnRef = LLVMGetBasicBlockParent(bb);
        LLVMModuleRef mod = LLVMGetGlobalParent(currentFnRef);

        // De signatuur volgt uit de call-site, inclusief de impliciete
        // receiver. Die receiver staat NIET in call.args() (bv. een constructor
        // 'new ArrayList(5)' heeft daar alleen het argument), maar wordt bij het
        // emitteren wél als eerste operand meegegeven. Een declaratie uit
        // call.args() alleen was daardoor één parameter korter dan de call.
        final int nArgs = emittedArgCount(call);
        List<IRType> callParams = callParamsWithReceiver(call);
        // Bescherm tegen een IR-vorm waarin de profiel-lijst één langer is dan
        // het aantal te emitteren operanden: de LLVM-declaratie moet altijd
        // precies de geëmitteerde operanden beschrijven.
        if (callParams.size() != nArgs) {
            callParams = new ArrayList<>(callParams.subList(
                    0, Math.min(callParams.size(), nArgs)));
        }
        LLVMTypeRef[] paramArray = new LLVMTypeRef[callParams.size()];
        for (int i = 0; i < paramArray.length; i++) {
            paramArray[i] = types.map(callParams.get(i));
        }
        PointerPointer<Pointer> params = new PointerPointer<>(paramArray.length);
        for (int i = 0; i < paramArray.length; i++) {
            params.put(i, paramArray[i]);
        }
        LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), params,
                paramArray.length, 0);

        // Bezette naam (ctor-overload)? Deterministische suffix i.p.v. LLVM's
        // volgnummer-unieking — dezelfde stabiele symbolen als in
        // declareSignature; zie FnKeys.stableSymbol.
        final String symbol = FnKeys.stableSymbol(mod, name, callParams);
        LLVMValueRef ext = LLVMAddFunction(mod, new BytePointer(symbol), fnType);
        LLVMSetLinkage(ext, LLVMExternalLinkage);
        globalValueMap.put(key, ext);
        globalValueMap.putIfAbsent("@" + name, ext);
        return ext;
    }

    /** Of {@code fn} precies {@code arity} parameters heeft; null-safe. */
    private boolean arityMatches(final LLVMValueRef fn, final int arity) {
        if (fn == null || fn.isNull()) return false;
        // Let op: niet via de functietype tellen. LLVMGetElementType op een
        // FunctionType geeft het RETOURtype, niet de parameterlijst, waardoor
        // elke functie 0 parameters leek.
        return LLVMCountParams(fn) == arity;
    }

    /**
     * Probeert een virtuele aanroep via de vtable van de receiver te emitteren.
     * {@code true} als de virtuele dispatch daadwerkelijk is geëmitteerd;
     * anders {@code false} (geen bekende klasse of geen vtable-slot).
     */
    /** Of het statische type van de receiver een interface is. */
    private boolean isInterfaceReceiver(final IRInstruction.Call call) {
        if (call.args().isEmpty()) return false;
        final ClassLayouts.ClassLayout layout =
                classLayouts.getFor(call.args().get(0).type());
        return layout != null && layout.isInterface;
    }

    private static boolean isArrayReceiver(final IRValue receiver) {
        final IRType type = receiver.type();
        return type instanceof IRType.Array
                || (type instanceof IRType.Ptr p && p.jvmDescriptor() != null && p.jvmDescriptor().startsWith("["));
    }

    /** Een array-clone die CallTargets naar java.lang.Object_clone omlegde. */
    private boolean isArrayCallee(final IRInstruction.Call call) {
        return "java.lang.Object_clone".equals(call.function())
                && !call.args().isEmpty()
                && isArrayReceiver(call.args().get(0));
    }

    /** Whether the constructor under this IR name has its own symbol because a method of the class has the name. */
    private boolean constructorCollidesWithMethod(final String function) {
        if (function == null) {
            return false;
        }
        if (classLayouts.constructorSymbolName(function) != null) {
            return true;
        }
        final int dot = function.lastIndexOf('.');
        return dot >= 0 && classLayouts.constructorSymbolName(function.substring(dot + 1)) != null;
    }

    /** Calls turned into direct calls (virtual, interface), and the ones that stayed indirect (-Dnabu.closureStats). */
    static final long[] DEVIRTUALIZED = new long[2];
    static final long[] VIRTUAL_CALLS = new long[1];
    static final long[] INTERFACE_CALLS = new long[1];

    private boolean tryEmitVirtualCall(IRInstruction.Call call) {
        if (call.args().isEmpty()) return false;

        IRValue receiver = call.args().get(0);
        // Een array heeft geen object-header en dus geen vtable: `arr.clone()`
        // (ook binnen Arrays.copyOf) gaat direct naar de runtime. Sinds
        // Object.clone een vtable-slot heeft, las dispatch anders arraydata als
        // vtable-pointer.
        // An array only has the methods of Object. A receiver whose IR type says "array" for any other method is a
        // local slot that javac reused (an array of the enhanced for, later a Row): the load keeps the type of the
        // first store, and a direct call went to the body-less declaration (H2's Row.setValue: `unreachable`).
        if ((isArrayReceiver(receiver) && call.function() != null && call.function().startsWith("java.lang.Object_"))
                || isArrayCallee(call)) {
            return false;
        }
        LLVMValueRef obj = resolveValue(receiver);

        // De IR-laag bewaart het receiver-type soms alleen als een opaque pointer
        // zonder JVM-descriptor (bv. na SSA/optimalisatie of via een temporaar).
        // Dan is er geen layout bij het statische type, maar de vtable-dispatch
        // hoort dan bij de klasse die de methode daadwerkelijk declareert.
        ClassLayouts.ClassLayout layout = classLayouts.getFor(receiver.type());
        if (layout == null || layout.vtableGlobal == null || layout.isInterface) {
            layout = classLayouts.findLayoutForVtableSlot(
                    call.function(), callParamsWithReceiver(call));
        }
        // Een vtable-dispatch is alleen geldig als díe klasse ook een vtable
        // heeft. Ontbreekt de global, dan wijst de vtable-pointer in de header
        // naar een andere (of lege) array en is elke slot-index betekenisloos.
        if (layout == null || layout.vtableGlobal == null || layout.isInterface) {
            // GEEN fallback naar een andere klasse: de slot-index geldt
            // relatief aan de vtable van de ontvanger. Een index uit de vtable
            // van een andere klasse (bv. CommandLine met 123 slots) wijst in de
            // vtable van de ontvanger naar een willekeurige functie met een
            // ander parameterprofiel — LLVM weigert dat met "Incorrect number
            // of arguments". Beter een directe call dan een verkeerde vtable.
            //
            // Voor een interface-receiver geldt hetzelfde: zijn vtable is leeg,
            // dus dispatch hoort via de itable (tryEmitInterfaceCall).
            return false;
        }

        // Met de parameterlijst: overloads delen de IR-functienaam en hebben elk
        // een eigen vtable-slot. Zonder parameterlijst kreeg elke variant het
        // slot van de laatste en riep een call de verkeerde functie aan.
        List<IRType> slotParams = callParamsWithReceiver(call);
        int slot = layout.vtableSlot(call.function(), slotParams);
        if (slot < 0) {
            // De IR declareert met de simple eigenaar, de call gebruikt de
            // gekwalificeerde naam: het slot staat ook onder die naam
            // geregistreerd, maar zoek het alsnog op de functie zelf.
            IRFunction declared = classLayouts.resolveFunction(
                    call.function(), slotParams, call.returnType());
            slot = declared != null
                    ? layout.vtableSlot(declared.name, slotParams) : -1;
        }
        if (slot < 0) {
            // The receiver's IR type can be wrong for bytecode: javac reuses a
            // local slot (a caught exception, later an InputStream), and the
            // load keeps the type of the first. The method's own class then
            // gives the slot (its subclasses keep the index). A direct call
            // went to the body-less declaration of InputStream.close, which
            // is `unreachable`, instead of ByteArrayInputStream.close.
            final ClassLayouts.ClassLayout declaring = classLayouts.findLayoutForVtableSlot(
                    call.function(), slotParams);
            if (declaring != null && declaring.vtableGlobal != null && !declaring.isInterface) {
                final int declaringSlot = declaring.vtableSlot(call.function(), slotParams);
                if (declaringSlot >= 0) {
                    layout = declaring;
                    slot = declaringSlot;
                }
            }
        }
        if (slot < 0) return false;

        LLVMTypeRef ptrType = LLVMPointerType(LLVMInt8TypeInContext(ctx), 0);

        emitReceiverNullCheck(obj, call.function(), invokeMessage(call));
        final ArrayGuard arrayGuard = emitArrayReceiverGuard(call, receiver, obj);
        // Closed world: every concrete class under the receiver's class has the same function in this slot
        // by the class the call names (the verifier guarantees the receiver is one of its instances), not by the IR type
        // of the receiver: that can be wrong (a class literal typed as the class that calls hashCode on it)
        final ClassLayouts.ClassLayout named = classLayouts.ownerLayout(call.function());
        final int namedSlot = named != null && !named.isInterface && named.vtableGlobal != null
                ? named.vtableSlot(call.function(), slotParams) : -1;
        final LLVMValueRef direct = namedSlot >= 0 ? classLayouts.monomorphicVirtual(named, namedSlot) : null;
        LLVMValueRef fnPtr;
        if (direct != null) {
            fnPtr = direct;
            DEVIRTUALIZED[0]++;
        } else {
            // obj.type_info.vtable — header[0]=type_info, type_info[8]=vtable
            LLVMValueRef headerPtr = LLVMBuildStructGEP2(builder, layout.structType, obj, 0,
                    ".header");
            LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                    classLayouts.objectHeaderType(), headerPtr, ClassLayouts.HEADER_SLOT_TYPE,
                    ".type.slot");
            LLVMValueRef typeInfo = LLVMBuildLoad2(builder, ptrType, typeSlot, ".typeinfo");
            LLVMValueRef vtablePtrSlot = LLVMBuildStructGEP2(builder,
                    classLayouts.typeInfoStructType(), typeInfo, ClassLayouts.TYPE_INFO_SLOT_VTABLE,
                    ".vtable.slot");
            LLVMValueRef vtable = LLVMBuildLoad2(builder, ptrType, vtablePtrSlot, ".vtable");

            // vtable[slot]
            PointerPointer<Pointer> idx = new PointerPointer<>(1);
            idx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), slot, 0));
            LLVMValueRef fnPtrSlot = LLVMBuildGEP2(builder, ptrType, vtable, idx, 1,
                    ".vtable.fn");
            Reference.reachabilityFence(idx);
            fnPtr = LLVMBuildLoad2(builder, ptrType, fnPtrSlot, ".fnptr");
            VIRTUAL_CALLS[0]++;
        }

        // Signatuur: (this, paramTypes...) -> returnType
        List<IRType> fnParams = indirectCallParams(call);
        LLVMTypeRef fnType = types.map(new IRType.Function(call.returnType(), fnParams));

        PointerPointer<Pointer> args = buildArgs(call.args());
        LLVMValueRef result = emitCallOrInvoke(call.function(), fnType, fnPtr, args,
                call.args().size(), call.result());
        Reference.reachabilityFence(args);

        if (arrayGuard != null) {
            // Both branches meet: the result of the call is a phi of the array branch's and this one's.
            final LLVMBasicBlockRef objectEnd = LLVMGetInsertBlock(builder);
            LLVMBuildBr(builder, arrayGuard.join());
            LLVMPositionBuilderAtEnd(builder, arrayGuard.join());
            if (call.result() != null && result != null && !result.isNull()) {
                final LLVMValueRef merged = LLVMBuildPhi(builder, LLVMTypeOf(result), ".array.merge");
                final PointerPointer<Pointer> values = new PointerPointer<>(2);
                final PointerPointer<Pointer> blocks = new PointerPointer<>(2);
                values.put(0, arrayGuard.result());
                values.put(1, result);
                blocks.put(0, arrayGuard.arrayEnd());
                blocks.put(1, objectEnd);
                LLVMAddIncoming(merged, values, blocks, 2);
                Reference.reachabilityFence(values);
                Reference.reachabilityFence(blocks);
                storeLocal(call.result(), merged);
            }
            return true;
        }
        if (call.result() != null)
            storeLocal(call.result(), result);
        return true;
    }

    /** The blocks and value of the array branch of {@link #emitArrayReceiverGuard}. */
    private record ArrayGuard(LLVMBasicBlockRef join, LLVMBasicBlockRef arrayEnd, LLVMValueRef result) {
    }

    /**
     * {@code equals}, {@code hashCode} and {@code toString} on a receiver that is statically an Object: at run time
     * it can be an array, which has no object header and so no vtable (Spring's ObjectUtils.nullSafeEquals compares
     * arrays this way). An array is recognized by the runtime ({@code nabu_is_array}); Object's own methods
     * (identity equality and hash code, the {@code [I@hash} text) handle it. Emits the test and the array branch; returns the join block and
     * the array branch's result (the caller continues in the vtable branch and then branches to the join), or null
     * without a guard.
     */
    private ArrayGuard emitArrayReceiverGuard(final IRInstruction.Call call, final IRValue receiver,
                                                     final LLVMValueRef obj) {
        // The array branch calls Object's own method directly: the runtime's version knows arrays.
        final String helper = switch (call.function() == null ? "" : call.function()) {
            case "java.lang.Object_equals", "java.lang.Object_hashCode", "java.lang.Object_toString" -> call.function();
            default -> null;
        };
        if (helper == null) {
            return null;
        }
        final ClassLayouts.ClassLayout staticLayout = classLayouts.getFor(receiver.type());
        if (staticLayout != null && !"java/lang/Object".equals(staticLayout.internalName)) {
            return null;
        }
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final LLVMModuleRef mod = LLVMGetGlobalParent(function);
        final LLVMTypeRef ptr = LLVMPointerTypeInContext(ctx, 0);
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);

        LLVMValueRef isArrayFn = LLVMGetNamedFunction(mod, "nabu_is_array");
        final PointerPointer<Pointer> isArrayParams = new PointerPointer<>(1);
        isArrayParams.put(0, ptr);
        final LLVMTypeRef isArrayType = LLVMFunctionType(i32, isArrayParams, 1, 0);
        if (isArrayFn == null || isArrayFn.isNull()) {
            isArrayFn = LLVMAddFunction(mod, "nabu_is_array", isArrayType);
            LLVMSetLinkage(isArrayFn, LLVMExternalLinkage);
        }
        final List<IRType> fnParams = indirectCallParams(call);
        final LLVMTypeRef fnType = types.map(new IRType.Function(call.returnType(), fnParams));
        LLVMValueRef helperFn = LLVMGetNamedFunction(mod, helper);
        if (helperFn == null || helperFn.isNull()) {
            helperFn = LLVMAddFunction(mod, helper, fnType);
            LLVMSetLinkage(helperFn, LLVMExternalLinkage);
        }

        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef arrayBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("receiver.array"));
        final LLVMBasicBlockRef objectBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("receiver.object"));
        final LLVMBasicBlockRef joinBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("receiver.join"));
        if (handler != null) {
            continuationHandlers.put(arrayBB, handler);
            continuationHandlers.put(objectBB, handler);
            continuationHandlers.put(joinBB, handler);
        }
        // Inline first: null, or an object whose first word points into the executable (its type info), is no array;
        // only anything else asks nabu_is_array. Every virtual call on an Object receiver passes here.
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        final LLVMValueRef imageLo = globalValueMap.get("@nabu_image_lo");
        final LLVMValueRef imageSize = globalValueMap.get("@nabu_image_size");
        if (imageLo != null && imageSize != null) {
            final LLVMBasicBlockRef headerBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("receiver.header"));
            final LLVMBasicBlockRef askBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("receiver.ask"));
            if (handler != null) {
                continuationHandlers.put(headerBB, handler);
                continuationHandlers.put(askBB, handler);
            }
            LLVMBuildCondBr(builder, LLVMBuildIsNull(builder, obj, ".isnull"), objectBB, headerBB);
            LLVMPositionBuilderAtEnd(builder, headerBB);
            final LLVMValueRef firstWord = LLVMBuildLoad2(builder, i64, obj, ".word0");
            final LLVMValueRef lo = LLVMBuildLoad2(builder, i64, imageLo, ".image.lo");
            final LLVMValueRef size = LLVMBuildLoad2(builder, i64, imageSize, ".image.size");
            final LLVMValueRef inImage = LLVMBuildICmp(builder, LLVMIntULT,
                    LLVMBuildSub(builder, firstWord, lo, ".word0.off"), size, ".word0.inimage");
            LLVMBuildCondBr(builder, inImage, objectBB, askBB);
            LLVMPositionBuilderAtEnd(builder, askBB);
        }
        final PointerPointer<Pointer> isArrayArgs = new PointerPointer<>(1);
        isArrayArgs.put(0, obj);
        final LLVMValueRef flag = LLVMBuildCall2(builder, isArrayType, isArrayFn, isArrayArgs, 1, ".isarray");
        Reference.reachabilityFence(isArrayArgs);
        final LLVMValueRef isArray = LLVMBuildICmp(builder, LLVMIntNE, flag, LLVMConstInt(i32, 0, 0), ".isarray.bool");
        LLVMBuildCondBr(builder, isArray, arrayBB, objectBB);

        LLVMPositionBuilderAtEnd(builder, arrayBB);
        final PointerPointer<Pointer> args = buildArgs(call.args());
        final LLVMValueRef result = LLVMBuildCall2(builder, fnType, helperFn, args, call.args().size(), "");
        Reference.reachabilityFence(args);
        final LLVMBasicBlockRef arrayEnd = LLVMGetInsertBlock(builder);
        LLVMBuildBr(builder, joinBB);

        LLVMPositionBuilderAtEnd(builder, objectBB);
        return new ArrayGuard(joinBB, arrayEnd, result);
    }

    /**
     * Zoekt een functie die onder een ANDERE naam gedeclareerd is dan de
     * call-target: de IR declareert met de simple eigenaar ({@code Owner_method})
     * terwijl de call de gekwalificeerde naam gebruikt ({@code pkg.Owner_method}).
     * Zonder dit zou elke aanroep van een klasse in een package falen.
 */
    private static String simpleNameOf(final String qualified) {
        final int idx = qualified.lastIndexOf('_');
        return idx < 0 ? qualified : qualified.substring(idx + 1);
    }

    private String enclosingFunctionName() {
        return functionEmitter == null
                ? "?" : functionEmitter.currentFnNameForDiagnostics();
    }

    private LLVMValueRef lookupDeclared(String callTarget, List<IRType> params) {
        return lookupDeclared(callTarget, params, -1, null);
    }

    private LLVMValueRef lookupDeclared(String callTarget, List<IRType> params,
                                        IRType expectedReturnType) {
        return lookupDeclared(callTarget, params, -1, expectedReturnType);
    }

    private LLVMValueRef lookupDeclared(String callTarget, List<IRType> params,
                                        int emittedArgs,
                                        IRType expectedReturnType) {
        final IRFunction declared = classLayouts.resolveFunction(
                callTarget, params, expectedReturnType);
        if (declared == null) return null;
        // De sleutel waarmee dit IRFunction GEDEKLAREERD is, sleutelt op de
        // expliciete parameters (zonder receiver) — zie FnKeys.declaredParamsOf.
        final List<IRType> declaredParams = FnKeys.declaredParamsOf(declared);
        if (declared == null) return null;

        // Een constructor die met een methode van dezelfde naam botst staat
        // onder een eigen symbool.
        final String symbol = firstNonNull(
                classLayouts.constructorSymbol(declared), declared.name);
        // Eerst de klasse-gekwalificeerde sleutel (dezelfde als
        // FunctionEmitter.emitBody gebruikt): de kale sleutel is gedeeld door
        // elke klasse met dezelfde simple naam. picocli heeft zeven geneste
        // klassen 'Builder'; 'Builder_init#' wees daardoor naar de laatst
        // gedeclareerde, en `new RegexTransformer.Builder()` draaide de
        // constructor van een andere Builder.
        LLVMValueRef value = null;
        final String qualified = classLayouts.qualifiedName(declared);
        if (qualified != null) {
            final String q = symbol.equals(declared.name)
                    ? qualified
                    : qualified + symbol.substring(declared.name.length());
            value = globalValueMap.get("@" + FnKeys.fnKey(q, declaredParams));
        }
        if (value == null || value.isNull()) {
            value = globalValueMap.get("@" + FnKeys.fnKey(symbol, declaredParams));
        }
        if (value == null || value.isNull()) {
            value = globalValueMap.get("@" + FnKeys.fnKey(symbol, params));
        }
        if (value == null || value.isNull()) {
            value = globalValueMap.get("@" + symbol);
        }
        if ((value == null || value.isNull()) && !symbol.equals(declared.name)) {
            value = globalValueMap.get("@" + declared.name);
            if (value == null || value.isNull()) {
                value = globalValueMap.get("@" + FnKeys.fnKey(declared.name, params));
            }
        }
        // Ook hier moet het aantal parameters kloppen. De kale naam en de
        // naam-alias dekken samen maar één overload; zonder deze check bond een
        // constructor-call aan een variant met een ander aantal argumenten.
        final int expected = emittedArgs >= 0 ? emittedArgs : params.size();
        if (!arityMatches(value, expected)) {
            return null;
        }
        return value;
    }

    /** Of de operanden qua soort (integer/floating/pointer) op {@code fnType} passen. */
    private boolean argKindsMatch(final LLVMTypeRef fnType,
                                  final PointerPointer<Pointer> args,
                                  final int argCount) {
        if (LLVMGetTypeKind(fnType) != LLVMFunctionTypeKind
                || LLVMCountParamTypes(fnType) != argCount) {
            return false;
        }
        if (argCount == 0) return true;
        final PointerPointer<LLVMTypeRef> paramTypes = new PointerPointer<>(argCount);
        LLVMGetParamTypes(fnType, paramTypes);
        for (int i = 0; i < argCount; i++) {
            final LLVMTypeRef param = paramTypes.get(LLVMTypeRef.class, i);
            final LLVMTypeRef arg = LLVMTypeOf(new LLVMValueRef(args.get(i)));
            // Integers van verschillende breedte passen: die worden bij de
            // call aangepast (zie emitCallOrInvoke).
            if (isIntegerType(param) && isIntegerType(arg)) continue;
            if (LLVMGetTypeKind(param) != LLVMGetTypeKind(arg)) return false;
        }
        return true;
    }

    /**
     * Een functie die onder dezelfde naam (met een andere overload-sleutel of
     * symbool-suffix) geregistreerd is en waar de operanden op passen. De
     * sleutels worden gesorteerd doorlopen, zodat de keuze deterministisch is.
     */
    private LLVMValueRef findOverloadByKinds(final String function,
                                             final PointerPointer<Pointer> args,
                                             final int argCount) {
        final String bare = "@" + function;
        final List<String> keys = new ArrayList<>();
        for (final String key : globalValueMap.keySet()) {
            if (key.startsWith(bare) && key.length() > bare.length()
                    && (key.charAt(bare.length()) == '#' || key.charAt(bare.length()) == '$')) {
                keys.add(key);
            }
        }
        java.util.Collections.sort(keys);
        for (final String key : keys) {
            final LLVMValueRef candidate = globalValueMap.get(key);
            if (candidate == null || candidate.isNull()) continue;
            final LLVMValueRef asFunction = LLVMIsAFunction(candidate);
            if (asFunction == null || asFunction.isNull()) continue;
            if (argKindsMatch(LLVMGlobalGetValueType(candidate), args, argCount)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Geërfde methode: bytecode mag als eigenaar de SUBKLASSE noemen terwijl
     * de methode in een super-klasse gedeclareerd is (bv.
     * {@code BuiltinClassLoader.defineClass(String, ByteBuffer, CodeSource)},
     * die van {@code SecureClassLoader} komt). Loopt de super-keten af en
     * matcht alleen op de exacte overload-sleutel, zodat een gelijknamige
     * overload met een ander profiel nooit per abuis bindt.
     */
    private LLVMValueRef lookupInherited(IRInstruction.Call call) {
        String target = classLayouts.superCallTarget(call.function());
        while (target != null) {
            LLVMValueRef fn = globalValueMap.get("@" + FnKeys.fnKey(
                    target, call.paramTypes()));
            if (fn == null || fn.isNull()) {
                fn = globalValueMap.get("@" + FnKeys.fnKey(
                        target, callParamsWithReceiver(call)));
            }
            if (fn == null || fn.isNull()) {
                fn = lookupExternalInstance(target, call);
            }
            if (fn != null && !fn.isNull()
                    && arityMatches(fn, emittedArgCount(call))) {
                return fn;
            }
            target = classLayouts.superCallTarget(target);
        }
        return null;
    }

    /**
     * Externe (native/abstracte) instantie-methode: IRBuilder.
     * declareExternalFunction bewaart alleen de parametertypes, dus de
     * receiver heet daar {@code %arg0} en blijft — mét de descriptor van de
     * eigenaar — in de overload-sleutel staan (zie FnKeys.declaredParamsOf).
     * Een call-site sleutelt zonder receiver en miste zo elke overloaded
     * native (bv. {@code AbstractStackWalker.setContinuation(long, Object[],
     * Continuation)} naast {@code setContinuation(Continuation)}).
     */
    private LLVMValueRef lookupExternalInstance(final String target,
                                                final IRInstruction.Call call) {
        if (call.callKind() == CallKind.STATIC) return null;
        final String owner = classLayouts.ownerInternalName(target);
        if (owner == null) return null;
        final List<IRType> params = new ArrayList<>(call.paramTypes().size() + 1);
        params.add(new IRType.Ptr(IRType.I8, "L" + owner + ";"));
        params.addAll(call.paramTypes());
        final LLVMValueRef fn = globalValueMap.get("@" + FnKeys.fnKey(target, params));
        return arityMatches(fn, emittedArgCount(call)) ? fn : null;
    }

    /**
     * Signature-polymorfe methoden (JVMS §2.9.3): {@code MethodHandle.invoke}/
     * {@code invokeExact} en de access-mode-methoden van {@code VarHandle}.
     * Elke call-site draagt zijn EIGEN descriptor; de ene native declaratie
     * {@code (Object...)Object} past daar per definitie niet op.
     */
    private static boolean isSignaturePolymorphic(final String callTarget) {
        return callTarget != null
                && (callTarget.startsWith("java.lang.invoke.MethodHandle_")
                    || callTarget.startsWith("java.lang.invoke.VarHandle_"));
    }

    /**
     * Declareert een extern voor precies de shape van deze call-site (zelfde
     * route als de ad-hoc externen uit fase 2.5), zodat de module verifieert;
     * de runtime moet het symbool leveren.
     */
    private LLVMValueRef declareSignaturePolymorphic(final IRInstruction.Call call) {
        if (functionEmitter == null) return null;
        final String key = "@" + FnKeys.fnKey(call.function(), FnKeys.callParams(call));
        // Het resultaattype hoort bij de shape: `invokeBasic(Object)` komt
        // voor met een Object-, int- en void-resultaat.
        final String shape = key + "->" + call.returnType();
        LLVMValueRef fn = shared.polymorphicDeclarations.get(shape);
        if (fn == null) {
            fn = globalValueMap.get(key);
            if (fn == null || fn.isNull() || !returnTypeMatches(fn, call)) {
                functionEmitter.declareSignature(call);
                fn = globalValueMap.get(key);
            }
            shared.polymorphicDeclarations.put(shape, fn);
        }
        return arityMatches(fn, emittedArgCount(call)) ? fn : null;
    }

    /** Of het resultaattype van {@code fn} overeenkomt met dat van de call-site. */
    private boolean returnTypeMatches(final LLVMValueRef fn, final IRInstruction.Call call) {
        final LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);
        if (LLVMGetTypeKind(fnType) != LLVMFunctionTypeKind) return true;
        final LLVMTypeRef declared = LLVMGetReturnType(fnType);
        final LLVMTypeRef expected = types.map(call.returnType());
        if (LLVMGetTypeKind(declared) != LLVMGetTypeKind(expected)) return false;
        return !isIntegerType(declared)
                || LLVMGetIntTypeWidth(declared) == LLVMGetIntTypeWidth(expected);
    }

    private static String firstNonNull(String first, String fallback) {
        return first != null ? first : fallback;
    }

    /**
     * De parameters {@code (this, paramTypes...)} van een indirecte (vtable-/
     * itable-) aanroep. Dekken de paramTypes van de call-site de operanden
     * niet (bv. doordat de receiver erin is meegeteld), dan zijn de operanden
     * zelf de enige consistente bron voor de signatuur.
     */
    private List<IRType> indirectCallParams(final IRInstruction.Call call) {
        final List<IRType> fnParams = new ArrayList<>(call.args().size());
        fnParams.add(new IRType.Ptr(IRType.I8));
        if (call.paramTypes().size() + 1 == call.args().size()) {
            fnParams.addAll(call.paramTypes());
            return fnParams;
        }
        BuildDiagnostics.warn(BuildDiagnostics.Category.INDIRECT_CALL_SIGNATURE,
                call.function() + " in " + enclosingFunctionName()
                        + " has " + call.args().size() + " operands but paramTypes="
                        + call.paramTypes());
        for (int i = 1; i < call.args().size(); i++) {
            fnParams.add(call.args().get(i).type());
        }
        return fnParams;
    }

    /**
     * Probeert een interface-aanroep via de itable van de receiver te emitteren.
     * {@code true} als de dispatch is ge-emitteerd; anders {@code false}.
     */
    private boolean tryEmitInterfaceCall(IRInstruction.Call call) {
        if (call.args().isEmpty()) return false;

        IRValue receiver = call.args().get(0);
        LLVMValueRef obj = resolveValue(receiver);

        int slot = -1;
        // The interface that declares the method decides, not the receiver's
        // IR type: that can be too specific or wrong (a parameter typed
        // List<IExitCodeGenerator> carried the type argument's descriptor, so
        // List.iterator looked like a call on IExitCodeGenerator, which has no
        // implementers, and became a direct call to List_iterator).
        ClassLayouts.ClassLayout layout = classLayouts.ownerLayout(call.function());
        if (layout == null || !layout.isInterface) {
            layout = classLayouts.getFor(receiver.type());
        }
        if (layout != null) {
            if (layout.isInterface && !classLayouts.hasImplementers(layout.internalName)) {
                // Geen enkele klasse in deze compilatie implementeert de
                // interface: elke itable van een runtime-instantie is daar leeg
                // voor. Directe dispatch naar de interface-functie (declare/
                // default-body, of een C-implementatie uit jcl-lite) is dan de
                // enige juiste route — bv. annotatie-types, waarvan de
                // instanties door de C-runtime worden gemaakt.
                return false;
            }
            slot = layout.itableSlot(call.function(), call.paramTypes());
        }
        if (slot < 0) {
            // Het statische type is een interface zonder eigen layout-slot (bv.
            // een receiver die naar een opaque pointer is gedegenereerd): val terug
            // op de globale slot-index van de interface-methode.
            slot = classLayouts.interfaceSlotIndex(call.function(), call.paramTypes());
        }
        if (slot < 0) return false;

        LLVMTypeRef ptrType = LLVMPointerType(LLVMInt8TypeInContext(ctx), 0);

        // Het itable-veld staat op dezelfde index in de header van elk object,
        // dus de concrete layout van het ontvangertype is hier niet nodig: een
        // GEP op de header zelf volstaat (en werkt ook als het ontvangertype
        // tot een pointer zonder descriptor is gedegenereerd).
        emitReceiverNullCheck(obj, call.function(), invokeMessage(call));
        // Closed world: every concrete implementer of the interface has the same function for this method
        final LLVMValueRef direct = classLayouts.monomorphicInterface(call.function(), call.paramTypes());
        LLVMValueRef fnPtr;
        if (direct != null) {
            fnPtr = direct;
            DEVIRTUALIZED[1]++;
        } else {
            // obj (= header) [0]=type_info, type_info[9]=itable
            LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                    classLayouts.objectHeaderType(), obj,
                    ClassLayouts.HEADER_SLOT_TYPE, ".type.slot");
            LLVMValueRef typeInfo = LLVMBuildLoad2(builder, ptrType, typeSlot, ".typeinfo");
            LLVMValueRef itablePtrSlot = LLVMBuildStructGEP2(builder,
                    classLayouts.typeInfoStructType(), typeInfo,
                    ClassLayouts.TYPE_INFO_SLOT_ITABLE, ".itable.slot");
            LLVMValueRef itable = LLVMBuildLoad2(builder, ptrType, itablePtrSlot, ".itable");

            // itable[slot]
            PointerPointer<Pointer> idx = new PointerPointer<>(1);
            idx.put(0, LLVMConstInt(LLVMInt64TypeInContext(ctx), slot, 0));
            LLVMValueRef fnPtrSlot = LLVMBuildGEP2(builder, ptrType, itable, idx, 1,
                    ".itable.fn");
            Reference.reachabilityFence(idx);
            fnPtr = LLVMBuildLoad2(builder, ptrType, fnPtrSlot, ".ifnptr");
            INTERFACE_CALLS[0]++;
        }

        // Signatuur: (this, paramTypes...) -> returnType
        List<IRType> fnParams = indirectCallParams(call);
        LLVMTypeRef fnType = types.map(new IRType.Function(call.returnType(), fnParams));

        PointerPointer<Pointer> args = buildArgs(call.args());
        LLVMValueRef result = emitCallOrInvoke(call.function(), fnType, fnPtr, args,
                call.args().size(), call.result());
        Reference.reachabilityFence(args);

        if (call.result() != null)
            storeLocal(call.result(), result);
        return true;
    }

    /**
     * Emitteert een {@code call} of {@code invoke} (als het huidige blok in een
     * try-regio zit) en retourneert het resultaat.
     */
    private static final boolean NPE_SITES = Boolean.getBoolean("nabu.npeSites");

    /**
     * Een virtuele of interface-aanroep op {@code null} gooit
     * NullPointerException (JLS §15.12.4.4), in plaats van de vtable/itable
     * uit adres 0 te lezen. picocli rekent daarop: {@code Ansi.isTTY()} doet
     * {@code System.class.getMethod("console").invoke(null)} binnen een
     * {@code catch (Exception)}. De worp loopt via {@link #emitCallOrInvoke},
     * zodat een omringende try hem vangt.
     */
    private String tempNameOf(final LLVMValueRef obj) {
        for (final var e : localValueMap.entrySet()) {
            if (e.getValue() == obj) return e.getKey();
        }
        return null;
    }

    /** The element kind of an array as the JVM names it in the message of a NullPointerException. */
    private static String arrayKind(final IRType elemType) {
        if (IRType.CHAR.equals(elemType)) {
            return "char";
        }
        if (elemType instanceof IRType.Int i) {
            return switch (i.bits()) {
                case 1, 8 -> "byte/boolean";
                case 16 -> "short";
                case 64 -> "long";
                default -> "int";
            };
        }
        if (elemType instanceof IRType.Bool) {
            return "byte/boolean";
        }
        if (elemType instanceof IRType.Float f) {
            return f.bits() == 32 ? "float" : "double";
        }
        return "object";
    }

    /** {@code Cannot invoke "String.length()"}, from the name of the called function ({@code owner_method}). */
    private static String invokeMessage(final IRInstruction.Call call) {
        final String function = call.function();
        final int split = function.indexOf('_', function.lastIndexOf('.') + 1);
        if (split < 0) {
            return "Cannot invoke \"" + function + "()\"";
        }
        final var parameters = new java.util.StringJoiner(", ");
        for (int i = 1; i < call.args().size(); i++) {
            parameters.add(typeName(call.args().get(i).type()));
        }
        return "Cannot invoke \"" + shortName(function.substring(0, split)) + "." + function.substring(split + 1)
                + "(" + parameters + ")\"";
    }

    /** A type as Java writes it, from the descriptor of a reference. */
    private static String typeName(final IRType type) {
        if (type instanceof IRType.Ptr p) {
            String descriptor = p.jvmDescriptor();
            if (descriptor == null) {
                return "Object";
            }
            if (descriptor.startsWith("L[")) {
                descriptor = descriptor.substring(1, descriptor.length() - 1);
            }
            int dimensions = 0;
            while (descriptor.startsWith("[", dimensions)) {
                dimensions++;
            }
            final String element = descriptor.substring(dimensions);
            final String name = element.startsWith("L")
                    ? shortName(element.substring(1, element.length() - 1).replace('/', '.'))
                    : org.objectweb.asm.Type.getType(element).getClassName();
            return name + "[]".repeat(dimensions);
        }
        return arrayKind(type);
    }

    private static String shortName(final String className) {
        return "java.lang.String".equals(className) ? "String"
                : "java.lang.Object".equals(className) ? "Object" : className;
    }

    /** Null checks: candidates, removed by the nullness analysis, by this block, emitted. */
    static final java.util.concurrent.atomic.AtomicLong NC_CANDIDATES = new java.util.concurrent.atomic.AtomicLong(),
            NC_BY_ANALYSIS = new java.util.concurrent.atomic.AtomicLong(),
            NC_BY_BLOCK = new java.util.concurrent.atomic.AtomicLong(),
            NC_EMITTED = new java.util.concurrent.atomic.AtomicLong();

    static String nullCheckStats() {
        return "null checks: " + NC_CANDIDATES.get() + " candidates, " + NC_BY_ANALYSIS.get() + " by the analysis, "
                + NC_BY_BLOCK.get() + " by the block, "
                + NC_EMITTED.get() + " emitted";
    }

    private static boolean isJdkMember(final String function) {
        return function.startsWith("java.") || function.startsWith("javax.") || function.startsWith("jdk.")
                || function.startsWith("sun.") || function.startsWith("com.sun.");
    }

    private void emitReceiverNullCheck(final LLVMValueRef obj, final String callee, final String fallback) {
        final String message = nullMessage != null ? nullMessage : fallback;
        if (LLVMIsConstant(obj) != 0 && LLVMIsNull(obj) == 0) {
            return; // niet-null constante, bv. een String-literal
        }
        NC_CANDIDATES.incrementAndGet();
        // Dataflow: als de bijbehorende IR-temp bewezen non-null is, sla over.
        if (nullnessResult != null) {
            final String tn = tempNameOf(obj);
            if (tn != null) {
                final var m = nullnessResult;
                if (m != null && m.inAt(currentIrBlockLabel, tn) == io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NON_NULL) {
                    knownNonNull.add(obj);
                    NC_BY_ANALYSIS.incrementAndGet();
                    return;
                }
            }
        }
        final LLVMBasicBlockRef here = LLVMGetInsertBlock(builder);
        if (!sameBlock(here, blockNonNullOwner)) {
            blockNonNull.clear();
            blockNonNullOwner = here;
        }
        if (knownNonNull.contains(obj) || blockNonNull.contains(obj)) {
            NC_BY_BLOCK.incrementAndGet();
            return; // reeds bekend niet-null in dit blok
        }
        NC_EMITTED.incrementAndGet();
        LLVMValueRef npe = globalValueMap.get("@nabu_throw_npe");
        final PointerPointer<Pointer> npeParams = new PointerPointer<>(2);
        npeParams.put(0, LLVMPointerTypeInContext(ctx, 0));
        npeParams.put(1, LLVMPointerTypeInContext(ctx, 0));
        final LLVMTypeRef npeType = LLVMFunctionType(LLVMVoidTypeInContext(ctx), npeParams, 2, 0);
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        if (npe == null || npe.isNull()) {
            final LLVMModuleRef mod = LLVMGetGlobalParent(function);
            npe = LLVMGetNamedFunction(mod, "nabu_throw_npe");
            if (npe == null || npe.isNull()) {
                npe = LLVMAddFunction(mod, "nabu_throw_npe", npeType);
                LLVMSetLinkage(npe, LLVMExternalLinkage);
            }
            globalValueMap.put("@nabu_throw_npe", npe);
        }
        // De nieuwe blokken liggen in dezelfde try-regio als het huidige: zonder
        // die handler-erfenis werd elke aanroep ná de null-check een gewone call
        // in plaats van een invoke, en ving de omringende catch niets meer
        // (picocli's execute() liet zijn eigen ParameterException ontsnappen).
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef isNullBB = LLVMAppendBasicBlockInContext(ctx, function,
                new BytePointer("receiver.null"));
        final LLVMBasicBlockRef nonNullBB = LLVMAppendBasicBlockInContext(ctx, function,
                new BytePointer("receiver.nonnull"));
        if (handler != null) {
            continuationHandlers.put(isNullBB, handler);
            continuationHandlers.put(nonNullBB, handler);
        }
        final LLVMValueRef isNull = LLVMBuildICmp(builder, LLVMIntEQ, obj,
                LLVMConstNull(LLVMTypeOf(obj)), ".receiver.isnull");
        LLVMBuildCondBr(builder, isNull, isNullBB, nonNullBB);
        LLVMPositionBuilderAtEnd(builder, isNullBB);
        // De aanroepplek als C-string: nabu_throw_npe meldt hem bij
        // NABU_TRACE_NPE (een samengevoegde null-tak verraadt hem anders niet).
        // A string per call site is 60 MB of the petstore and a global each to make: only with -Dnabu.npeSites=true.
        final LLVMValueRef siteStr = NPE_SITES
                ? LLVMBuildGlobalStringPtr(builder, callee + " in " + enclosingFunctionName(), ".npe.site")
                : LLVMConstNull(LLVMPointerTypeInContext(ctx, 0));
        final PointerPointer<Pointer> npeArgs = new PointerPointer<>(2);
        npeArgs.put(0, siteStr);
        // the text of the exception: a string per field and method, shared by all places that use it
        npeArgs.put(1, constants.resolveString(message, IRGlobal.Linkage.PRIVATE));
        emitCallOrInvoke("nabu_throw_npe", npeType, npe, npeArgs, 2, null);
        LLVMBuildUnreachable(builder);
        LLVMPositionBuilderAtEnd(builder, nonNullBB);
        blockNonNull.add(obj);
        blockNonNullOwner = nonNullBB;
    }

    private LLVMValueRef emitCallOrInvoke(String calleeName,
                                          LLVMTypeRef fnType,
                                          LLVMValueRef fn,
                                          PointerPointer<Pointer> args,
                                          int argCount,
                                          IRValue resultValue) {
        String name = resultValue != null ? nameOf(resultValue) : "";

        // Integer-argumenten naar de breedte van de gedeclareerde parameter
        // (bytecode geeft een int door aan een boolean/byte/char/short-param).
        if (argCount == LLVMCountParamTypes(fnType) && argCount > 0) {
            PointerPointer<LLVMTypeRef> paramTypes = new PointerPointer<>(argCount);
            LLVMGetParamTypes(fnType, paramTypes);
            for (int i = 0; i < argCount; i++) {
                LLVMValueRef arg = new LLVMValueRef(args.get(i));
                final boolean unsigned = unsignedArgs != null && unsignedArgs.length == argCount && unsignedArgs[i];
                LLVMValueRef coerced = coerceTo(arg, paramTypes.get(LLVMTypeRef.class, i), unsigned);
                if (coerced != arg) args.put(i, coerced);
            }
        }

        String handlerLabel = getHandlerLabel();
        if (handlerLabel != null) {
            LLVMBasicBlockRef currentBB = LLVMGetInsertBlock(builder);
            LLVMBasicBlockRef contBB = LLVMAppendBasicBlockInContext(ctx,
                    LLVMGetBasicBlockParent(currentBB),
                    new BytePointer("invoke.cont." + calleeName));
            LLVMBasicBlockRef handlerBB = blockMap.get(handlerLabel);

            if (handlerBB == null)
                throw new IllegalStateException("Handler block not found: " + handlerLabel);

            continuationHandlers.put(contBB, handlerLabel);
            LLVMValueRef result = LLVMBuildInvoke2(builder, fnType, fn, args,
                    argCount, contBB, handlerBB, name);
            LLVMPositionBuilderAtEnd(builder, contBB);
            return result;
        }
        return LLVMBuildCall2(builder, fnType, fn, args, argCount, name);
    }

    /**
     * Herkent een constructor-aanroep: {@code _init} met {@code this} als
     * impliciete eerste parameter.
     */
    private boolean isConstructorCall(IRInstruction.Call call) {
        return call.callKind() == CallKind.SPECIAL
                && CallTargets.isInit(call.function());
    }

    /**
     * Het aantal operanden waarmee de call daadwerkelijk geëmitteerd wordt.
     *
     * <p>Niet per definitie {@code callParamsWithReceiver(...).size()}: alleen
     * bij een constructor wordt 'this' vooraan toegevoegd. Bij handgeschreven IR
     * (bv. een VIRTUAL call zonder receiver-operand) telt het
     * parameterprofiel er één te veel, terwijl er één operand wordt geëmitteerd —
     * een arity-check op het profiel zou dan de enige juiste declaratie
     * verwerpen.
     */
    private int emittedArgCount(final IRInstruction.Call call) {
        return isConstructorCall(call) && !hasExplicitReceiver(call)
                ? call.args().size() + 1 : call.args().size();
    }

    /**
     * Of een constructor-call zijn receiver al als eerste operand draagt.
     *
     * <p>De source-frontend laat 'this' weg (het object komt uit de
     * voorafgaande HeapAlloc, zie {@link #prependThis}); de bytecode-lowering
     * vertaalt {@code new/dup/invokespecial <init>} daarentegen letterlijk en
     * geeft de receiver expliciet mee, net als bij elke andere niet-statische
     * call. De operandenlijst is dan precies één langer dan het
     * parameterprofiel. Nogmaals 'this' ervoor zetten gaf
     * {@code StringBuilder_init(this, this)} — "Incorrect number of arguments".
     */
    private boolean hasExplicitReceiver(final IRInstruction.Call call) {
        return call.paramTypes() != null
                && call.args().size() == call.paramTypes().size() + 1;
    }

    private void rememberAllocClass(final IRValue object, final IRType allocType) {
        if (allocType instanceof IRType.Ptr p && p.jvmDescriptor() != null) {
            final String d = p.jvmDescriptor();
            pendingAllocClasses.put(object, d.startsWith("L") && d.endsWith(";") ? d.substring(1, d.length() - 1) : d);
        }
    }

    /**
     * The open allocation a constructor call without receiver belongs to: the last one of the constructor's own class,
     * else the last one. An allocation can stay open when the IR inliner removed the constructor call that belonged
     * to it (the empty constructor of a lambda without captures, which carries its receiver): taking simply the last
     * one gave {@code new Thread(() -> ...)} the lambda as its Thread.
     */
    private IRValue takePendingAlloc(final String constructor) {
        final int init = constructor.lastIndexOf("_init");
        if (init > 0) {
            final String owner = constructor.substring(0, init).replace('.', '/');
            for (final java.util.Iterator<IRValue> it = pendingConstructorAllocs.descendingIterator(); it.hasNext(); ) {
                final IRValue candidate = it.next();
                if (owner.equals(pendingAllocClasses.get(candidate))) {
                    it.remove();
                    pendingAllocClasses.remove(candidate);
                    return candidate;
                }
            }
        }
        final IRValue last = pendingConstructorAllocs.pollLast();
        if (last != null) pendingAllocClasses.remove(last);
        return last;
    }

    /**
     * Prepends the pending HeapAlloc-object ('this') aan de constructor-argumenten.
     */
    private List<IRValue> prependThis(String functionName, List<IRValue> args) {
        // Een openstaande HeapAlloc betekent dat deze call bij een `new`-expressie
        // hoort: het gealloceerde object IS de receiver. Dat moet vóór de
        // `this`-heuristiek worden nagegaan, want bij een niet-statische member
        // class is args[0] de ENCLOSING instance, die toevallig ook de `this`
        // van de huidige functie kan zijn.
        IRValue thisVal = takePendingAlloc(functionName);
        if (thisVal == null) {
            if (!args.isEmpty() && isFunctionThis(args.get(0))) {
                // Delegerende constructor (`this(...)`): het object is al
                // gealloceerd en de eerste aanroep heeft 'this' al verbruikt.
                return args;
            }
            thisVal = lastAllocatedObject;
        }
        if (thisVal == null) {
            throw new IllegalStateException(
                    "Constructor call '" + functionName
                            + "' without a preceding HeapAlloc (this is missing)"
                            + "; function=" + currentFunctionName
                            + ", args=" + args);
        }
        List<IRValue> result = new ArrayList<>(args.size() + 1);
        result.add(thisVal);
        result.addAll(args);
        return result;
    }

    private void emitIndirectCall(IRInstruction.IndirectCall ic) {
        LLVMValueRef callee    = resolveValue(ic.callee());
        LLVMTypeRef  fnType    = types.map(ic.fnType());
        PointerPointer<Pointer> args = buildArgs(ic.args());

        String name = ic.result() != null ? nameOf(ic.result()) : "";

        String handlerLabel = getHandlerLabel();
        LLVMValueRef result;

        if (handlerLabel != null) {
            LLVMBasicBlockRef currentBB = LLVMGetInsertBlock(builder);
            LLVMBasicBlockRef contBB = LLVMAppendBasicBlockInContext(ctx,
                    LLVMGetBasicBlockParent(currentBB),
                    new BytePointer("invoke.cont.icall"));
            LLVMBasicBlockRef handlerBB = blockMap.get(handlerLabel);

            if (handlerBB == null)
                throw new IllegalStateException("Handler block not found: " + handlerLabel);

            continuationHandlers.put(contBB, handlerLabel);

            result = LLVMBuildInvoke2(builder, fnType, callee, args,
                    ic.args().size(), contBB, handlerBB, name);

            LLVMPositionBuilderAtEnd(builder, contBB);
        } else {
            result = LLVMBuildCall2(builder, fnType, callee,
                    args, ic.args().size(), name);
        }

        Reference.reachabilityFence(args);

        if (ic.result() != null)
            storeLocal(ic.result(), result);
    }

    /**
     * Retourneert de handler-label als het huidige blok in een try-regio zit,
     * of null als het blok niet beschermd is.
     */
    /** The label of each block of blockMap; null until needed, reset when the blocks of a function are made. */
    private Map<LLVMBasicBlockRef, String> blockLabels;

    /** Called by the function emitter when blockMap has been filled for a new function. */
    void blockMapChanged() {
        blockLabels = null;
    }

    private String getHandlerLabel() {
        if (functionEmitter == null) return null;
        LLVMBasicBlockRef currentBB = LLVMGetInsertBlock(builder);
        if (currentBB == null || currentBB.isNull()) return null;

        // Continuatie-blok (uit een eerdere invoke in dezelfde try-regio):
        // erf dezelfde handler.
        String contHandler = continuationHandlers.get(currentBB);
        if (contHandler != null) return contHandler;

        // Zoek het blok-label op basis van het LLVM blok (reverse index: per instructie een scan van de blokken
        // van de functie kostte seconden)
        if (blockLabels == null) {
            blockLabels = new HashMap<>();
            for (var entry : blockMap.entrySet()) {
                blockLabels.putIfAbsent(entry.getValue(), entry.getKey());
            }
        }
        final String label = blockLabels.get(currentBB);
        if (label != null) {
            return functionEmitter.getHandlerLabel(label);
        }
        return functionEmitter.getHandlerLabelOfBodyBlock(currentBB);
    }

    // -------------------------------------------------------
    // Controle-stroom
    // -------------------------------------------------------

    /** The blocks that already have a terminator: a branch to one of them (or to its own block) jumps back. */
    private final java.util.Set<LLVMBasicBlockRef> branchedBlocks = new java.util.HashSet<>();

    /**
     * Before a jump back of a loop: look at nabu_safepoint_request and call nabu_safepoint_poll while it is set,
     * so that a thread that only computes can still give its stack to a thread that asks for it.
     */
    private void safepointBeforeBranch(final LLVMBasicBlockRef... targets) {
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        branchedBlocks.add(current);
        boolean back = false;
        for (final LLVMBasicBlockRef target : targets) {
            if (target != null && branchedBlocks.contains(target)) {
                back = true;
            }
        }
        if (back) {
            emitSafepointPoll();
        }
    }

    /**
     * Look at nabu_safepoint_request and call nabu_safepoint_poll while it is set. Emitted at the start of a
     * function that calls others, so that deep recursion and long runs of calls (no loop, no wait) answer too.
     */
    /** {@code -Dnabu.trace}: tells the runtime that the function was entered, with its first two parameters as numbers. */
    public void emitDiagTrace(final LLVMValueRef function, final String name) {
        final LLVMValueRef trace = globalValueMap.get("@nabu_diag_trace");
        if (trace == null) {
            return;
        }
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        final PointerPointer<Pointer> args = new PointerPointer<>(3);
        args.put(0, constants.resolveString(name, IRGlobal.Linkage.PRIVATE));
        final int count = LLVMCountParams(function);
        for (int i = 0; i < 2; i++) {
            LLVMValueRef value = LLVMConstInt(i64, 0, 0);
            if (i < count) {
                final LLVMValueRef param = LLVMGetParam(function, i);
                final int kind = LLVMGetTypeKind(LLVMTypeOf(param));
                if (kind == LLVMPointerTypeKind) {
                    value = LLVMBuildPtrToInt(builder, param, i64, "trace.p" + i);
                } else if (kind == LLVMIntegerTypeKind) {
                    value = LLVMBuildZExt(builder, param, i64, "trace.p" + i);
                }
            }
            args.put(1 + i, value);
        }
        LLVMBuildCall2(builder, LLVMGlobalGetValueType(trace), trace, args, 3, "");
        Reference.reachabilityFence(args);
    }

    public void emitSafepointPoll() {
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef flag = globalValueMap.get("@nabu_safepoint_request");
        final LLVMValueRef poll = globalValueMap.get("@nabu_safepoint_poll");
        if (flag == null || poll == null) {
            return;
        }
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMValueRef value = LLVMBuildLoad2(builder, i32, flag, "safepoint");
        LLVMSetAlignment(value, 4);
        LLVMSetOrdering(value, LLVMAtomicOrderingMonotonic);
        final LLVMValueRef requested = LLVMBuildICmp(builder, LLVMIntNE, value, LLVMConstInt(i32, 0, 0), "requested");
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final LLVMBasicBlockRef pollBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("safepoint.poll"));
        final LLVMBasicBlockRef contBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("safepoint.cont"));
        LLVMBuildCondBr(builder, requested, pollBlock, contBlock);
        LLVMPositionBuilderAtEnd(builder, pollBlock);
        LLVMBuildCall2(builder, LLVMGlobalGetValueType(poll), poll, new PointerPointer<Pointer>(0), 0, "");
        LLVMBuildBr(builder, contBlock);
        LLVMPositionBuilderAtEnd(builder, contBlock);
    }

    private void emitBranch(IRInstruction.Branch br) {
        LLVMBasicBlockRef target = blockMap.get(br.targetLabel());
        if (target == null) {
            // Optimizer-reductie-artefact: het blok-label is na
            // removeRedundantBranches weggevallen. Repoets naar het dichtst
            // bijzijnde bestaande blok met dezelfde label-prefix; anders
            // `unreachable` (de ASM-backend converteert dezelfde branches
            // immers weg).
            for (var entry : blockMap.entrySet()) {
                if (br.targetLabel().startsWith(entry.getKey())
                        || entry.getKey().startsWith(
                                br.targetLabel().replaceAll("\\.\\d+$", ""))) {
                    target = entry.getValue();
                    break;
                }
            }
            if (target == null) {
                LLVMBuildUnreachable(builder);
                return;
            }
        }
        safepointBeforeBranch(target);
        LLVMBuildBr(builder, target);
    }

    private void emitCondBranch(IRInstruction.CondBranch cb) {
        LLVMBasicBlockRef trueBlock  = blockMap.get(cb.trueLabel());
        LLVMBasicBlockRef falseBlock = blockMap.get(cb.falseLabel());
        if (trueBlock == null && falseBlock != null) {
            trueBlock = falseBlock;
        } else if (falseBlock == null && trueBlock != null) {
            falseBlock = trueBlock;
        }
        if (trueBlock == null || falseBlock == null) {
            throw new IllegalStateException("Unknown branch labels: " + cb.trueLabel() + " / " + cb.falseLabel());
        }
        final LLVMValueRef condition = resolveValue(cb.condition());
        safepointBeforeBranch(trueBlock, falseBlock);
        LLVMBuildCondBr(builder, condition, trueBlock, falseBlock);
    }

    private void emitReturn(IRInstruction.Return ret) {
        if (inConstructor) {
            // Zoals de JVM bij final-velden: de velden zijn geschreven voordat het object via een gewone store
            // (zonder volatile) voor een andere thread zichtbaar kan worden. Nodig op arm64.
            LLVMBuildFence(builder, LLVMAtomicOrderingRelease, 0, "");
        }
        if (ret.value() == null)
            LLVMBuildRetVoid(builder);
        else {
            // `ireturn` van een boolean/byte/char/short-methode levert een int.
            LLVMTypeRef returnType = LLVMGetReturnType(LLVMGlobalGetValueType(
                    LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))));
            LLVMBuildRet(builder, coerceTo(resolveValue(ret.value()), returnType, isUnsigned(ret.value())));
        }
    }

    // -------------------------------------------------------
    // Cast
    // -------------------------------------------------------

    private void emitCast(IRInstruction.Cast cast) {
        LLVMValueRef src    = resolveValue(cast.source());
        LLVMTypeRef  target = types.map(cast.targetType());
        BytePointer  name   = new BytePointer(nameOf(cast.result()));

        // De keuze volgt het WERKELIJKE LLVM-type van de bron, niet het
        // IR-type: dat laatste klopt niet altijd (een array-allocatie draagt
        // het element-type, een boolean is na een merge-slot een i32), en een
        // bitcast tussen bv. ptr en i32 of float en double is ongeldig.
        LLVMTypeRef actual = LLVMTypeOf(src);
        boolean srcInt = isIntegerType(actual);
        boolean dstInt = isIntegerType(target);
        boolean srcFp = isFloatingType(actual);
        boolean dstFp = isFloatingType(target);
        // Een char verbreedt zonder teken (JLS 5.1.2): (int) van U+FFFF is 65535.
        boolean srcUnsigned = isUnsigned(cast.source());
        LLVMValueRef result;
        if (srcInt && dstInt) {
            int from = LLVMGetIntTypeWidth(actual);
            int to = LLVMGetIntTypeWidth(target);
            if (from == to) result = src;
            else if (from > to) result = LLVMBuildTrunc(builder, src, target, name);
            else if (from == 1 || srcUnsigned) result = LLVMBuildZExt(builder, src, target, name);
            else result = LLVMBuildSExt(builder, src, target, name);
        } else if (srcInt && dstFp) {
            result = srcUnsigned
                    ? LLVMBuildUIToFP(builder, src, target, name)
                    : LLVMBuildSIToFP(builder, src, target, name);
        } else if (srcFp && dstInt) {
            result = floatingToInteger(src, target, name);
        } else if (srcFp && dstFp) {
            result = LLVMBuildFPCast(builder, src, target, name);
        } else if (isPointerType(actual) && dstInt) {
            result = LLVMBuildPtrToInt(builder, src, target, name);
        } else if (srcInt && isPointerType(target)) {
            result = intToPointer(src, target);
        } else {
            if (isPointerType(actual) && isPointerType(target)) {
                src = checkedClassCast(src, cast.targetType());
            }
            result = LLVMBuildBitCast(builder, src, target, name);
        }
        storeLocal(cast.result(), result);
    }

    /**
     * The conversion of Java (JLS 5.1.3): NaN is 0, and a value outside the range of the type is its smallest or largest value. A plain
     * {@code fptosi} is undefined there. A byte, short or char is what is left of the int.
     */
    private LLVMValueRef floatingToInteger(final LLVMValueRef src, final LLVMTypeRef target, final BytePointer name) {
        final int bits = LLVMGetIntTypeWidth(target);
        final LLVMTypeRef wide = bits == 64 ? target : LLVMInt32TypeInContext(LLVMGetTypeContext(target));
        final String intrinsic = "llvm.fptosi.sat.i" + (bits == 64 ? 64 : 32)
                + (LLVMGetTypeKind(LLVMTypeOf(src)) == LLVMFloatTypeKind ? ".f32" : ".f64");
        final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
        LLVMValueRef fn = LLVMGetNamedFunction(mod, intrinsic);
        final LLVMTypeRef type = LLVMFunctionType(wide, new PointerPointer<LLVMTypeRef>(1).put(0, LLVMTypeOf(src)), 1, 0);
        if (fn == null) {
            fn = LLVMAddFunction(mod, intrinsic, type);
        }
        if (bits >= 32) {
            return LLVMBuildCall2(builder, type, fn, src, 1, name);
        }
        return LLVMBuildTrunc(builder, LLVMBuildCall2(builder, type, fn, src, 1, new BytePointer(".sat")), target, name);
    }

    /**
     * A reference cast to a class, an interface or an array type of the program is checked at run time
     * (ClassCastException), as far as the runtime can tell: an object that C made, or an array of an unknown
     * type, passes. Casts to Object or to a class the program does not contain are not checked.
     */
    private LLVMValueRef checkedClassCast(final LLVMValueRef value, final IRType targetType) {
        if (!(targetType instanceof IRType.Ptr ptr) || ptr.jvmDescriptor() == null) {
            return value;
        }
        if (ptr.jvmDescriptor().startsWith("[")) {
            return checkedNameCast(value, ptr.jvmDescriptor());
        }
        if (!ptr.jvmDescriptor().startsWith("L")) {
            return value;
        }
        if (ptr.jvmDescriptor().startsWith("L[")) {
            // a checkcast to an array type comes from bytecode with the array descriptor wrapped as a class name
            return checkedNameCast(value, ptr.jvmDescriptor().substring(1, ptr.jvmDescriptor().length() - 1));
        }
        final String internal = ClassLayouts.fromDescriptor(ptr.jvmDescriptor());
        if (internal == null || "java/lang/Object".equals(internal)) {
            return value;
        }
        final ClassLayouts.ClassLayout layout = classLayouts.get(internal);
        // Class has no type info in the program; the runtime knows its objects by name
        if ((layout != null && layout.isInterface) || "java/lang/Class".equals(internal)) {
            return checkedNameCast(value, internal);
        }
        if (layout == null || layout.typeInfoGlobal == null) {
            return value;
        }
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMModuleRef castMod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(current));
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> params = new PointerPointer<>(2);
        params.put(0, ptrType);
        params.put(1, ptrType);
        final LLVMTypeRef fnType = LLVMFunctionType(ptrType, params, 2, 0);
        LLVMValueRef fn = LLVMGetNamedFunction(castMod, "nabu_checkcast_class");
        if (fn == null || fn.isNull()) {
            fn = LLVMAddFunction(castMod, "nabu_checkcast_class", fnType);
            LLVMSetLinkage(fn, LLVMExternalLinkage);
        }
        // Inline: null, or an object of exactly this class, passes without a call; the runtime sees the rest.
        final LLVMBasicBlockRef slowBB = castFastPath(value, layout.typeInfoGlobal, null);
        final PointerPointer<Pointer> args = new PointerPointer<>(2);
        args.put(0, value);
        args.put(1, layout.typeInfoGlobal);
        emitCallOrInvoke("nabu_checkcast_class", fnType, fn, args, 2, null);
        castJoin(slowBB);
        Reference.reachabilityFence(params);
        Reference.reachabilityFence(args);
        return value;
    }

    /** The join block of the inline cast in progress (see {@link #castFastPath}). */
    private LLVMBasicBlockRef castJoinBB;

    /**
     * The inline part of a checked cast: null, an object whose type is {@code expectedType} (a type info), or with a
     * {@code cacheSlot} (an i64 global) an object whose type was the last one this cast passed, jumps to the join
     * block. The builder is left in the block with the call of the runtime; {@link #castJoin} closes it. New blocks
     * belong to the try region of the current one.
     */
    private LLVMBasicBlockRef castFastPath(final LLVMValueRef value, final LLVMValueRef expectedType,
                                           final LLVMValueRef cacheSlot) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(current);
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef checkBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("cast.check"));
        final LLVMBasicBlockRef slowBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("cast.slow"));
        final LLVMBasicBlockRef joinBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("cast.done"));
        if (handler != null) {
            continuationHandlers.put(checkBB, handler);
            continuationHandlers.put(slowBB, handler);
            continuationHandlers.put(joinBB, handler);
        }
        final LLVMValueRef isNull = LLVMBuildICmp(builder, LLVMIntEQ, value, LLVMConstNull(ptrType), "");
        LLVMBuildCondBr(builder, isNull, joinBB, checkBB);
        LLVMPositionBuilderAtEnd(builder, checkBB);
        final LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                classLayouts.objectHeaderType(), value, ClassLayouts.HEADER_SLOT_TYPE, "");
        final LLVMValueRef actualType = LLVMBuildLoad2(builder, ptrType, typeSlot, "");
        final LLVMValueRef expected;
        if (cacheSlot != null) {
            final LLVMValueRef seen = LLVMBuildLoad2(builder, LLVMInt64TypeInContext(ctx), cacheSlot, "");
            LLVMSetOrdering(seen, LLVMAtomicOrderingMonotonic);
            LLVMSetAlignment(seen, 8);
            expected = LLVMBuildIntToPtr(builder, seen, ptrType, "");
        } else {
            expected = expectedType;
        }
        final LLVMValueRef same = LLVMBuildICmp(builder, LLVMIntEQ, actualType, expected, "");
        LLVMBuildCondBr(builder, same, joinBB, slowBB);
        LLVMPositionBuilderAtEnd(builder, slowBB);
        castJoinBB = joinBB;
        if (cacheSlot != null) {
            castSeenType = actualType;
        }
        return slowBB;
    }

    /** The type the inline cast loaded, for the cache store after the call. */
    private LLVMValueRef castSeenType;

    /** Ends the slow block of {@link #castFastPath} (after the runtime call) and continues in the join block. */
    private void castJoin(final LLVMBasicBlockRef slowBB) {
        LLVMBuildBr(builder, castJoinBB);
        LLVMPositionBuilderAtEnd(builder, castJoinBB);
        castJoinBB = null;
        castSeenType = null;
    }


    /** A cast to an interface (internal name) or an array type (JVM name), checked by name in the runtime. */
    private LLVMValueRef checkedNameCast(final LLVMValueRef value, final String wanted) {
        final LLVMBasicBlockRef current = LLVMGetInsertBlock(builder);
        final LLVMModuleRef castMod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(current));
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final PointerPointer<Pointer> params = new PointerPointer<>(2);
        params.put(0, ptrType);
        params.put(1, ptrType);
        final LLVMTypeRef fnType = LLVMFunctionType(ptrType, params, 2, 0);
        LLVMValueRef fn = LLVMGetNamedFunction(castMod, "nabu_checkcast_name");
        if (fn == null || fn.isNull()) {
            fn = LLVMAddFunction(castMod, "nabu_checkcast_name", fnType);
            LLVMSetLinkage(fn, LLVMExternalLinkage);
        }
        // Inline: null, or an object of the class this cast passed last (per call site: the answer for an object depends
        // on its class alone), passes without a call. An array is not an object with a type info: its first word is
        // its length and element type, which decide the answer as well, so the cache holds for it too.
        final LLVMModuleRef cacheMod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
        final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
        final LLVMValueRef cache = LLVMAddGlobal(cacheMod, i64, new BytePointer(".cast.cache." + shared.castCaches++));
        LLVMSetLinkage(cache, LLVMInternalLinkage);
        LLVMSetInitializer(cache, LLVMConstInt(i64, 0, 0));
        final LLVMBasicBlockRef slowBB = castFastPath(value, null, cache);
        final LLVMValueRef seenType = castSeenType;
        final PointerPointer<Pointer> args = new PointerPointer<>(2);
        args.put(0, value);
        args.put(1, constants.resolveString(wanted, IRGlobal.Linkage.PRIVATE));
        emitCallOrInvoke("nabu_checkcast_name", fnType, fn, args, 2, null);
        // the call returned, so the cast holds for objects of this class: remember it
        final LLVMValueRef remembered = LLVMBuildStore(builder, LLVMBuildPtrToInt(builder, seenType, i64, ""), cache);
        LLVMSetOrdering(remembered, LLVMAtomicOrderingMonotonic);
        LLVMSetAlignment(remembered, 8);
        castJoin(slowBB);
        Reference.reachabilityFence(params);
        Reference.reachabilityFence(args);
        return value;
    }

    // -------------------------------------------------------
    // SSA Phi
    // -------------------------------------------------------

    private void emitPhi(IRInstruction.Phi phi) {
        final var llvmType = types.map(phi.result().type());
        final int count = phi.incomingValues().size();
        final var values = new PointerPointer<>(count);
        final var blocks = new PointerPointer<>(count);

        for (int i = 0; i < count; i++) {
            final var incoming = phi.incomingValues().get(i);
            values.put(i, resolveValue(incoming.value()));
            blocks.put(i, blockMap.get(incoming.fromBlock().label()));
        }

        final LLVMValueRef result = LLVMBuildPhi(builder, llvmType,
                new BytePointer(nameOf(phi.result())));
        LLVMAddIncoming(result, values, blocks, count);
        storeLocal(phi.result(), result);
    }

    // -------------------------------------------------------
    // SSA Move
    // -------------------------------------------------------

    private void emitMove(IRInstruction.Move move) {
        final var value = resolveValue(move.value());
        storeLocal(move.result(), value);
    }

    // -------------------------------------------------------
    // InstanceOf
    // -------------------------------------------------------


    private void emitInstanceOf(IRInstruction.InstanceOf instanceOf) {
        LLVMValueRef source   = resolveValue(instanceOf.source());
        LLVMTypeRef  boolType = types.map(IRType.BOOL);

        // An array has no object header: the runtime recognizes it by its type id.
        final boolean arrayType = instanceOf.type() instanceof IRType.Ptr ap && ap.jvmDescriptor() != null
                && ap.jvmDescriptor().startsWith("[");
        final String helper = arrayType ? "nabu_instanceof_array" : "nabu_instanceof";
        LLVMValueRef fn = globalValueMap.get("@" + helper);
        if (fn == null && arrayType) {
            final LLVMModuleRef instanceofMod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
            fn = LLVMGetNamedFunction(instanceofMod, helper);
            if (fn == null || fn.isNull()) {
                fn = LLVMAddFunction(instanceofMod, helper, LLVMGlobalGetValueType(globalValueMap.get("@nabu_instanceof")));
                LLVMSetLinkage(fn, LLVMExternalLinkage);
            }
            globalValueMap.put("@" + helper, fn);
        }
        if (fn == null)
            throw new IllegalStateException("Runtime helper @nabu_instanceof not defined");

        // De runtime vergelijkt interne namen ("java/lang/Exception"), niet
        // de java-descriptor ("Ljava/lang/Exception;") en al zeker niet
        // type.toString() (dat is "ptr"). Een Ptr met jvmDescriptor zetten we
        // daarom om; alleen typen zonder descriptor vallen terug op de naam.
        String className = arrayType
                ? ((IRType.Ptr) instanceOf.type()).jvmDescriptor()
                : instanceOf.type() instanceof IRType.Ptr p && p.jvmDescriptor() != null
                ? ClassLayouts.fromDescriptor(p.jvmDescriptor())
                : instanceOf.type().toString();
        LLVMValueRef classStr = constants.resolveString(className, IRGlobal.Linkage.PRIVATE);

        // Lever 3: inline final-class instanceof — a single pointer comparison, no call, no cache slot.
        if (!arrayType && classLayouts.isFinalClass(className)) {
            emitFinalClassInstanceOf(source, classLayouts.get(className), boolType, instanceOf);
            return;
        }

        PointerPointer<Pointer> args = new PointerPointer<>(3);
        args.put(0, source);
        args.put(1, classStr);

        // A call site mostly sees one class: it keeps the answer for the last class it saw (the answer depends on the
        // class alone), so the runtime need not compare names along the superclasses and the interfaces.
        final LLVMValueRef cachedFn = arrayType ? null : globalValueMap.get("@nabu_instanceof_cached");
        if (cachedFn != null && !cachedFn.isNull()) {
            final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
            final LLVMTypeRef i64 = LLVMInt64TypeInContext(ctx);
            final LLVMValueRef cache = LLVMAddGlobal(mod, i64, new BytePointer(".io.cache." + shared.instanceOfCaches++));
            LLVMSetLinkage(cache, LLVMInternalLinkage);
            LLVMSetInitializer(cache, LLVMConstInt(i64, 0, 0));
            args.put(2, cache);
            storeLocal(instanceOf.result(), inlineCachedInstanceOf(source, cache, cachedFn, args, boolType, i64));
            Reference.reachabilityFence(args);
            return;
        }

        LLVMTypeRef  fnType = LLVMGlobalGetValueType(fn);
        LLVMValueRef result = LLVMBuildCall2(builder, fnType, fn, args, 2, "");

        result = LLVMBuildTrunc(builder, result, boolType,
                new BytePointer(nameOf(instanceOf.result())));
        storeLocal(instanceOf.result(), result);
    }

    /**
     * {@code instanceof} through the cache of its call site, the common case without a call: null is false, and an
     * object whose class is the one in the cache (the cache holds the class and, in its low bit, the answer) gets the
     * answer of the cache. Else {@code nabu_instanceof_cached} answers and fills the cache.
     */
    private LLVMValueRef inlineCachedInstanceOf(final LLVMValueRef source, final LLVMValueRef cache,
                                                final LLVMValueRef cachedFn, final PointerPointer<Pointer> args,
                                                final LLVMTypeRef boolType, final LLVMTypeRef i64) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMBasicBlockRef entryBB = LLVMGetInsertBlock(builder);
        final LLVMValueRef function = LLVMGetBasicBlockParent(entryBB);
        final String handler = getHandlerLabel();
        final LLVMBasicBlockRef checkBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer(".io.check"));
        final LLVMBasicBlockRef slowBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer(".io.slow"));
        final LLVMBasicBlockRef joinBB = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer(".io.done"));
        if (handler != null) {
            continuationHandlers.put(checkBB, handler);
            continuationHandlers.put(slowBB, handler);
            continuationHandlers.put(joinBB, handler);
        }
        final LLVMValueRef isNull = LLVMBuildICmp(builder, LLVMIntEQ, source, LLVMConstNull(ptrType), "");
        LLVMBuildCondBr(builder, isNull, joinBB, checkBB);

        LLVMPositionBuilderAtEnd(builder, checkBB);
        final LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                classLayouts.objectHeaderType(), source, ClassLayouts.HEADER_SLOT_TYPE, "");
        final LLVMValueRef actualType = LLVMBuildPtrToInt(builder, LLVMBuildLoad2(builder, ptrType, typeSlot, ""), i64, "");
        final LLVMValueRef seen = LLVMBuildLoad2(builder, i64, cache, "");
        LLVMSetOrdering(seen, LLVMAtomicOrderingMonotonic);
        LLVMSetAlignment(seen, 8);
        final LLVMValueRef seenType = LLVMBuildAnd(builder, seen, LLVMConstInt(i64, -2L, 1), "");
        final LLVMValueRef hit = LLVMBuildAnd(builder,
                LLVMBuildICmp(builder, LLVMIntEQ, seenType, actualType, ""),
                LLVMBuildICmp(builder, LLVMIntNE, actualType, LLVMConstInt(i64, 0, 0), ""), "");
        final LLVMValueRef cachedAnswer = LLVMBuildTrunc(builder, seen, boolType, "");
        LLVMBuildCondBr(builder, hit, joinBB, slowBB);

        LLVMPositionBuilderAtEnd(builder, slowBB);
        LLVMValueRef slowAnswer = LLVMBuildCall2(builder, LLVMGlobalGetValueType(cachedFn), cachedFn, args, 3, "");
        slowAnswer = LLVMBuildTrunc(builder, slowAnswer, boolType, "");
        final LLVMBasicBlockRef slowEnd = LLVMGetInsertBlock(builder);
        LLVMBuildBr(builder, joinBB);

        LLVMPositionBuilderAtEnd(builder, joinBB);
        final LLVMValueRef phi = LLVMBuildPhi(builder, boolType, "");
        final PointerPointer<Pointer> values = new PointerPointer<>(3);
        final PointerPointer<Pointer> blocks = new PointerPointer<>(3);
        values.put(0, LLVMConstInt(boolType, 0, 0)).put(1, cachedAnswer).put(2, slowAnswer);
        blocks.put(0, entryBB).put(1, checkBB).put(2, slowEnd);
        LLVMAddIncoming(phi, values, blocks, 3);
        Reference.reachabilityFence(values);
        Reference.reachabilityFence(blocks);
        return phi;
    }

    /**
     * Lever 3: emit an inline {@code instanceof} for a final class.
     * <p>
     * Result is {@code (source != null) && (source->type == layout.typeInfoGlobal)}.
     * No function call, no cache slot: a single pointer load + compare.
     */
    private void emitFinalClassInstanceOf(LLVMValueRef source,
                                          ClassLayouts.ClassLayout layout,
                                          LLVMTypeRef boolType,
                                          IRInstruction.InstanceOf instanceOf) {
        final LLVMTypeRef ptrType = LLVMPointerTypeInContext(ctx, 0);
        final LLVMValueRef nullPtr = LLVMConstNull(ptrType);

        final LLVMBasicBlockRef entryBB = LLVMGetInsertBlock(builder);
        final LLVMValueRef currentFn = LLVMGetBasicBlockParent(entryBB);
        final LLVMBasicBlockRef checkBB = LLVMAppendBasicBlockInContext(ctx, currentFn, ".io3.check");
        final LLVMBasicBlockRef mergeBB = LLVMAppendBasicBlockInContext(ctx, currentFn, ".io3.merge");

        // null → false (jump straight to merge block)
        final LLVMValueRef isNull = LLVMBuildICmp(builder, LLVMIntEQ, source, nullPtr, "");
        LLVMBuildCondBr(builder, isNull, mergeBB, checkBB);

        // checkBB: load type pointer and compare with the final class's type_info global
        LLVMPositionBuilderAtEnd(builder, checkBB);
        final LLVMValueRef typeSlot = LLVMBuildStructGEP2(builder,
                classLayouts.objectHeaderType(), source, ClassLayouts.HEADER_SLOT_TYPE, "");
        final LLVMValueRef actualType = LLVMBuildLoad2(builder, ptrType, typeSlot, "");
        final LLVMValueRef typeMatch = LLVMBuildICmp(builder, LLVMIntEQ,
                actualType, layout.typeInfoGlobal, "");
        LLVMBuildBr(builder, mergeBB);

        // mergeBB: phi(false from entryBB null-path, typeMatch from checkBB)
        LLVMPositionBuilderAtEnd(builder, mergeBB);
        final LLVMValueRef phi = LLVMBuildPhi(builder, boolType,
                new BytePointer(nameOf(instanceOf.result())));
        final PointerPointer<Pointer> inVals   = new PointerPointer<>(2);
        final PointerPointer<Pointer> inBlocks = new PointerPointer<>(2);
        inVals.put(0, LLVMConstInt(boolType, 0, 0)).put(1, typeMatch);
        inBlocks.put(0, entryBB).put(1, checkBB);
        LLVMAddIncoming(phi, inVals, inBlocks, 2);
        Reference.reachabilityFence(inVals);
        Reference.reachabilityFence(inBlocks);

        storeLocal(instanceOf.result(), phi);
    }

    // -------------------------------------------------------
    // Throw
    // -------------------------------------------------------

    /**
 * Sluit een blok af waarvan het pad onbereikbaar is. LLVM eist een
 * terminator per basic block; zonder deze instructie weigert de verifier
 * de module.
 */
private void emitUnreachable() {
        LLVMBuildUnreachable(builder);
    }

private void emitThrow(IRInstruction.Throw throwInst) {
        LLVMValueRef fn = globalValueMap.get("@nabu_throw");
        if (fn == null)
            throw new IllegalStateException("Runtime helper @nabu_throw not defined");

        // De te gooien waarde; de frontend vult result() na het alloceren van
        // het exception-object. Als deze nog null is, alloceren we een
        // placeholder-object van het gegooid type (fallback).
        LLVMValueRef exValue = throwInst.result() != null
                ? resolveValue(throwInst.result())
                : ensureThrowableValue(throwInst.type());

        // throw null throws a NullPointerException
        if (nullMessage != null && LLVMGetTypeKind(LLVMTypeOf(exValue)) == LLVMPointerTypeKind) {
            emitReceiverNullCheck(exValue, "athrow", nullMessage);
        }

        PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, exValue);
        LLVMTypeRef fnType = LLVMGlobalGetValueType(fn);

        String handlerLabel = getHandlerLabel();
        if (handlerLabel != null) {
            // Throw binnen een try-regio: gooi als invoke naar de handler,
            // zodat de Itanium unwinder het ocept richting deze functie.
            LLVMBasicBlockRef currentBB = LLVMGetInsertBlock(builder);
            LLVMBasicBlockRef contBB = LLVMAppendBasicBlockInContext(ctx,
                    LLVMGetBasicBlockParent(currentBB),
                    new BytePointer("throw.cont"));
            LLVMBasicBlockRef handlerBB = blockMap.get(handlerLabel);
            if (handlerBB == null)
                throw new IllegalStateException("Handler block not found: " + handlerLabel);
            continuationHandlers.put(contBB, handlerLabel);
            LLVMBuildInvoke2(builder, fnType, fn, args, 1, contBB, handlerBB, "");
            LLVMPositionBuilderAtEnd(builder, contBB);
            // nabu_throw keert nooit normaal terug.
            LLVMBuildUnreachable(builder);
        } else {
            // Onbevangen throw: directe call, daarna unreachable.
            LLVMBuildCall2(builder, fnType, fn, args, 1, "");
            LLVMBuildUnreachable(builder);
        }
    }

    /**
     * Alloceert een placeholder-exception-object voor het gegeven type.
     * Wordt gebruikt wanneer de frontend (nog) geen exception-object vult.
     */
    private LLVMValueRef ensureThrowableValue(IRType thrownType) {
        ClassLayouts.ClassLayout layout = classLayouts.getFor(thrownType);
        if (layout == null) {
            // Onbekende (library) exceptionklasse: net als runHeapAllocFallback
            // kennen we geen layout, dus alloceren we zelf een header (+
            // state-slot) en laten we de runtime de type-info zetten via
            // nabu_init_object. Zonder deze aanroep bleef de header leeg
            // (type == NULL), waardoor nabu_instanceof/nabu_can_catch er
            // nooit een match op vonden en elke catch dus werd overgeslagen
            // (tot aan "onbehandelde exception").
            final long headerSize = computeSizeOf(classLayouts.objectHeaderType());
            if (thrownType instanceof IRType.Ptr p && p.jvmDescriptor() != null) {
                final String internalName = ClassLayouts.fromDescriptor(p.jvmDescriptor());
                LLVMValueRef obj = allocForStrategy(headerSize + JCL_STATE_SLOT, ".exc");
                final LLVMValueRef initObjFn = globalValueMap.get("@nabu_init_object");
                if (initObjFn == null) {
                    throw new IllegalStateException("Runtime helper @nabu_init_object not defined");
                }
                final LLVMValueRef nameStr = constants.resolveString(internalName, IRGlobal.Linkage.PRIVATE);
                PointerPointer<Pointer> args = new PointerPointer<>(2);
                args.put(0, obj);
                args.put(1, nameStr);
                return LLVMBuildCall2(builder, LLVMGlobalGetValueType(initObjFn), initObjFn, args, 2,
                        ".exc.init");
            }
            return allocForStrategy(headerSize, ".exc");
        }
        final LLVMValueRef obj = emitGcAlloc(
                LLVMConstInt(LLVMInt64TypeInContext(ctx), sizeOf(layout.structType), 0), false, ".exc", true);
        initObjectHeader(obj, layout);
        return obj;
    }

    // -------------------------------------------------------
    // Pop
    // -------------------------------------------------------

    private void emitPop(IRInstruction.Pop pop) {
        // Pop: resolve het resultaat maar sla het nergens op
        // (verwijdert de bovenste waarde van de stack)
        if (pop.result() != null) {
            resolveValue(pop.result());
        }
    }

    // -------------------------------------------------------
    // Waarde-resolutie
    // -------------------------------------------------------

    /**
     * Resolveert een IRValue naar een LLVMValueRef.
     * Volgorde: lokaal → globaal → constante → SSA-undef-fallback.
     */
    public LLVMValueRef resolveValue(IRValue value) {
        return switch (value) {
            case IRValue.Temp t -> {
                LLVMValueRef v = localValueMap.get(t.name());
                if (v == null) v = globalValueMap.get(t.name());
                if (v == null) {
                    // Cross-block SSA-waarde waarvan de definiërende
                    // instructie pas in een later (of niet-taken) blok
                    // staat: het ASM-backend draait dit via slot-allocatie;
                    // in deze fase volstaan we met een `undef` zodat de
                    // batch compileert (per JLS-semantiek is de waarde ook
                    // in het niet-taken pad ongedefinieerd).
                    yield LLVMGetUndef(types.map(t.type()));
                }
                yield v;
            }
            case IRValue.Named n -> {
                final LLVMValueRef javaString = constants.javaStringForGlobal(n.name());
                if (javaString != null) {
                    yield javaString;
                }
                LLVMValueRef v = globalValueMap.get(n.name());
                if (v == null && !n.name().startsWith("@")
                        && n.ownerType() instanceof IRType.Ptr ownerPtr
                        && ownerPtr.jvmDescriptor() != null) {
                    final var desc = ownerPtr.jvmDescriptor();
                    if (desc.startsWith("L") && desc.endsWith(";")) {
                        final var dotted = desc.substring(1, desc.length() - 1)
                                .replace('/', '.');
                        v = globalValueMap.get("@" + dotted + "_" + n.name());
                        if (v == null) {
                            v = globalValueMap.get(dotted + "_" + n.name());
                        }
                        if (v == null) {
                            // De source-frontend declareert een statisch veld
                            // onder de simple naam van zijn klasse
                            // (`ParserSpec_DEFAULT_SEPARATOR`). Exact op die
                            // naam zoeken, vóór de suffix-zoektocht hieronder:
                            // die pakt het eerste veld met dezelfde naam, van
                            // welke klasse dan ook.
                            final String simpleOwner = dotted.substring(
                                    Math.max(dotted.lastIndexOf('.'), dotted.lastIndexOf('$')) + 1);
                            v = globalValueMap.get("@" + simpleOwner + "_" + n.name());
                        }
                    }
                }
                if (v == null && n.name().startsWith("@")
                        && n.ownerType() instanceof IRType.Ptr ownerPtr
                        && ownerPtr.jvmDescriptor() != null) {
                    final var desc = ownerPtr.jvmDescriptor();
                    if (desc.startsWith("L") && desc.endsWith(";")) {
                        final var dotted = desc.substring(1, desc.length() - 1)
                                .replace('/', '.');
                        v = globalValueMap.get("@" + dotted + "_" + n.name().substring(1));
                        if (v == null) {
                            v = globalValueMap.get(dotted + "_" + n.name().substring(1));
                        }
                    }
                }
                if (v == null) {
                    // Geërfd statisch veld: bytecode mag de SUBKLASSE als
                    // eigenaar noemen (bv. `Field.reflectionFactory`, dat in
                    // AccessibleObject staat). Loop de super-keten af vóór de
                    // suffix-fallback hieronder, die anders een willekeurige
                    // gelijknamige global zou kunnen kiezen.
                    final String plain = n.name().startsWith("@")
                            ? n.name().substring(1) : n.name();
                    // The field of the named class itself comes first: a class and its superclass can
                    // both declare a field with the same name (Buffer and MappedByteBuffer: SCOPED_MEMORY_ACCESS).
                    v = globalValueMap.get("@" + plain);
                    String inherited = classLayouts.superCallTarget(plain);
                    while (v == null && inherited != null) {
                        v = globalValueMap.get("@" + inherited);
                        inherited = classLayouts.superCallTarget(inherited);
                    }
                    if (v == null) {
                        for (final String viaInterface : classLayouts.interfaceMemberTargets(plain)) {
                            v = globalValueMap.get("@" + viaInterface);
                            if (v != null) {
                                break;
                            }
                        }
                    }
                }
                if (v == null) {
                    // A fully qualified name (`java.lang.System_out`), also
                    // the key declareOutsideStaticField registers.
                    v = globalValueMap.get("@" + n.name());
                }
                if (v == null) {
                    v = shared.suffixMatches.get(n.name());
                }
                if (v == null) {
                    // Legacy owner-in-name-codeing (wat het ASM-backend via
                    // resolveOwnerForNamed oplost): een `Named` zonder
                    // owner-fundamental. Zoek de global waarvan de key op
                    // `<owner>_<name>` (of `<name>` zelf) eindigt. A linear
                    // scan of every global, so the hit is remembered.
                    v = globalBySuffix(n.name());
                    if (v != null) {
                        shared.suffixMatches.put(n.name(), v);
                    }
                }
                if (v == null) {
                    v = declareOutsideStaticField(n);
                }
                if (v == null)
                    throw new IllegalStateException("Unknown global: " + n.name());
                yield preferGlobalVariable(n, v);
            }
            case IRValue.FunctionRef r -> {
                LLVMValueRef v = globalValueMap.get("@" + r.name());
                if (v == null)
                    throw new IllegalStateException("Unknown function reference: " + r.name());
                yield v;
            }
            case IRValue.ConstString c ->
                // Inline string — maak global aan via ConstantResolver
                constants.resolveJavaString(c.value());

            case IRValue.ConstClass c -> emitClassLiteral(c);

            case IRValue.Values v -> {
                // Meerdere waarden: emitter elke waarde, retourneer de laatste
                LLVMValueRef last = null;
                for (IRValue val : v.values())
                    last = resolveValue(val);
                yield last;
            }

            default -> constants.resolve(value);
        };
    }

    /**
     * Een class-literal ({@code X.class}) wordt het Class-object dat de runtime
     * per naam interneert ({@code nabu_class_literal}). De kale C-string met de
     * naam is geen object: een virtuele aanroep erop (bv. {@code equals} via een
     * Object-parameter) las de tekst als vtable-pointer. Phi's zijn op dit punt
     * al weg (PhiElimination), dus de aanroep staat altijd in een gewoon blok.
     */
    private LLVMValueRef emitClassLiteral(final IRValue.ConstClass c) {
        final LLVMValueRef fn = globalValueMap.get("@nabu_class_literal");
        final LLVMValueRef name = constants.resolveString(
                ConstantResolver.classNameFromDescriptor(c.type()), IRGlobal.Linkage.PRIVATE);
        // Een nabu_*-runtime-helper verwacht de naam zelf (const char*).
        if (fn == null || constants.isRawStrings()) {
            return name;
        }
        // The runtime looks the name up (a hash of the whole name and a comparison) at every call; the Class object
        // of a name never changes, so the code keeps it in a global of its own per name.
        final LLVMValueRef cached = globalValueMap.get("@nabu_class_literal_cached");
        if (cached != null && !cached.isNull()) {
            final LLVMModuleRef module = LLVMGetGlobalParent(LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder)));
            final String className = ConstantResolver.classNameFromDescriptor(c.type());
            LLVMValueRef slot = shared.classLiteralSlots.get(className);
            if (slot == null) {
                final LLVMTypeRef ptr = LLVMPointerTypeInContext(ctx, 0);
                slot = LLVMAddGlobal(module, ptr, new BytePointer(".class.slot." + shared.classLiteralSlots.size()));
                LLVMSetLinkage(slot, LLVMInternalLinkage);
                LLVMSetInitializer(slot, LLVMConstNull(ptr));
                shared.classLiteralSlots.put(className, slot);
            }
            final PointerPointer<Pointer> cachedArgs = new PointerPointer<>(2);
            cachedArgs.put(0, slot);
            cachedArgs.put(1, name);
            final LLVMValueRef cachedClass = LLVMBuildCall2(builder, LLVMGlobalGetValueType(cached), cached,
                    cachedArgs, 2, ".class");
            Reference.reachabilityFence(cachedArgs);
            return cachedClass;
        }
        final PointerPointer<Pointer> args = new PointerPointer<>(1);
        args.put(0, name);
        final LLVMValueRef cls = LLVMBuildCall2(builder, LLVMGlobalGetValueType(fn), fn,
                args, 1, ".class");
        Reference.reachabilityFence(args);
        return cls;
    }


    /**
     * Een statisch veld en een methode van dezelfde klasse kunnen dezelfde
     * IR-naam dragen (bv. het veld {@code BuiltinClassLoader.packageToModule}
     * naast de methode {@code packageToModule()}). De functie-declaratie
     * overschrijft dan de {@code "@"+naam}-sleutel van het veld in
     * globalValueMap, waardoor een veld-load/-store op de FUNCTIE zou werken.
     * Globals worden vóór de functies geëmitteerd, dus de global variable
     * draagt in de module de kale naam (de functie krijgt LLVM's volgnummer);
     * die heeft hier voorrang.
     */
    private LLVMValueRef preferGlobalVariable(IRValue.Named named, LLVMValueRef resolved) {
        final LLVMValueRef global = globalVariableFor(named, resolved);
        final LLVMValueRef asGlobalVar = LLVMIsAGlobalVariable(global);
        if (asGlobalVar != null && !asGlobalVar.isNull()) {
            // Toegang tot een statisch veld initialiseert de klasse (JLS §12.4.1).
            final String plain = named.name().startsWith("@")
                    ? named.name().substring(1) : named.name();
            if (!plain.startsWith(".")) {
                // Een source-veld-toegang noemt alleen de veldnaam (`ENGLISH`)
                // met het eigenaartype apart; uit de naam alleen viel geen
                // eigenaar af te leiden en bleef bv. Locale ongeïnitialiseerd.
                String owner = named.ownerType() instanceof IRType.Ptr ownerPtr
                        && ownerPtr.jvmDescriptor() != null
                        && ownerPtr.jvmDescriptor().startsWith("L")
                        ? ClassLayouts.fromDescriptor(ownerPtr.jvmDescriptor())
                        : null;
                if (owner == null || classLayouts.moduleOf(owner) == null) {
                    owner = classLayouts.ownerInternalName(plain);
                }
                if (!initializedInCurrentFunction(owner)) {
                    emitClassInit(owner);
                }
                // A field inherited from an interface (AESCrypt.AES_KEYSIZES from AESConstants): initializing
                // the class does not initialize that interface, reading its field does.
                final String declaringName = LLVMGetValueName(asGlobalVar).getString();
                if (declaringName != null && !declaringName.isEmpty() && !declaringName.equals(plain)) {
                    final String declaring = classLayouts.ownerInternalName(declaringName);
                    if (declaring != null && !declaring.equals(owner)) {
                        emitClassInit(declaring);
                    }
                }
            }
        }
        return global;
    }

    /**
     * Een statisch veld van een JDK-klasse buiten de sluiting (bv.
     * {@code File.separatorChar}, nu {@code java.io.File} door de C-runtime
     * wordt geleverd): een nul-geïnitialiseerde global, zodat de module
     * compileert en linkt. De waarde is dus de default (0/null) tot de
     * runtime het veld zelf gaat leveren; de waarschuwing noemt het veld.
     */
    /** Static fields of System that nabu.runtime.Bootstrap assigns at start-up: they do get a value. */
    private static final java.util.Set<String> BOOTSTRAP_FIELDS = java.util.Set.of(
            "java.lang.System_out", "java.lang.System_err", "java.lang.System_in");


    /**
     * A global whose key ends with {@code $name}, {@code .name} or {@code _name}: a scan of every global. A large
     * program asks this a few dozen times (names of classes outside the compilation, which are then declared), so an
     * index of every suffix of every key costs much more than it saves.
     */
    private LLVMValueRef globalBySuffix(final String name) {
        final int length = name.length();
        for (var entry : globalValueMap.entrySet()) {
            final String key = entry.getKey();
            final int at = key.length() - length - 1;
            if (at >= 0 && key.regionMatches(at + 1, name, 0, length)) {
                final char c = key.charAt(at);
                if (c == '$' || c == '.' || c == '_') {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private LLVMValueRef declareOutsideStaticField(final IRValue.Named named) {
        final String plain = named.name().startsWith("@")
                ? named.name().substring(1) : named.name();
        if (plain.indexOf('.') < 0 || plain.startsWith(".") || named.type() == null) {
            return null;
        }
        // Alleen voor klassen buiten deze compilatie: een veld van een klasse
        // die wél gecompileerd wordt en hier niet gevonden is, is een
        // lookup-fout en mag niet stil een tweede, lege global krijgen. Behalve als de superklasse-keten de
        // compilatie verlaat: dan kan het veld van de ontbrekende superklasse komen.
        if (classLayouts.ownerInternalName(plain) != null && !classLayouts.superChainLeavesCompilation(plain)) {
            return null;
        }
        final LLVMBasicBlockRef bb = LLVMGetInsertBlock(builder);
        if (bb == null || bb.isNull()) return null;
        final LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(bb));
        final LLVMTypeRef type = types.map(named.type());
        if (LLVMGetTypeKind(type) == LLVMVoidTypeKind
                || LLVMGetTypeKind(type) == LLVMFunctionTypeKind) {
            return null;
        }
        final LLVMValueRef global = LLVMAddGlobal(mod, type, new BytePointer(plain));
        LLVMSetInitializer(global, LLVMConstNull(type));
        globalValueMap.put("@" + plain, global);
        if (!BOOTSTRAP_FIELDS.contains(plain)) {
            BuildDiagnostics.warn(BuildDiagnostics.Category.STATIC_FIELD_OUTSIDE_CLOSURE, plain);
        }
        return global;
    }

    private LLVMValueRef globalVariableFor(IRValue.Named named, LLVMValueRef resolved) {
        LLVMValueRef asGlobalVar = LLVMIsAGlobalVariable(resolved);
        if (asGlobalVar != null && !asGlobalVar.isNull()) return resolved;

        LLVMBasicBlockRef bb = LLVMGetInsertBlock(builder);
        if (bb == null || bb.isNull()) return resolved;
        LLVMModuleRef mod = LLVMGetGlobalParent(LLVMGetBasicBlockParent(bb));
        String plain = named.name().startsWith("@")
                ? named.name().substring(1) : named.name();
        LLVMValueRef global = LLVMGetNamedGlobal(mod, new BytePointer(plain));
        return global != null && !global.isNull() ? global : resolved;
    }

    // -------------------------------------------------------
    // Klasse-initialisatie
    // -------------------------------------------------------

    /**
     * Whether {@code owner} is initialized (or being initialized by this thread) whenever the current function runs: the
     * function is a static method, constructor or class initializer (see
     * {@link FunctionEmitter#currentFunctionImpliesClassInit}) and {@code owner} is its class or a superclass of it
     * (initializing a class initializes its superclasses first). Not for an interface: initializing a class does not
     * initialize the interfaces it implements. Not in an instance method either: String.coder runs on the String
     * constants of the image before String's initializer, and without the check read COMPACT_STRINGS as false.
     */
    private boolean initializedInCurrentFunction(final String owner) {
        if (owner == null || functionEmitter == null || "false".equals(System.getProperty("nabu.clinit.ownSkip"))
                || !functionEmitter.currentFunctionImpliesClassInit()) {
            return false;
        }
        final io.github.potjerodekool.nabu.backend.ir.IRModule ownerModule = classLayouts.moduleOf(owner);
        if (ownerModule == null || io.github.potjerodekool.nabu.lang.Flags.hasFlag(ownerModule.flags,
                io.github.potjerodekool.nabu.lang.Flags.INTERFACE)) {
            return false;
        }
        String current = classLayouts.ownerInternalName(functionEmitter.currentFnNameForDiagnostics());
        for (int depth = 0; current != null && depth < 64; depth++) {
            if (current.equals(owner)) {
                return true;
            }
            current = classLayouts.superInternalName(current);
        }
        return false;
    }


    /**
     * Roept (hooguit eenmaal effectief) de statische initializer aan van een
     * uit bytecode gecompileerde klasse, met zijn super-klassen eerst.
     *
     * <p>De JVM initialiseert een klasse lazy bij het eerste gebruik. Een
     * {@code _clinit} uit bytecode wordt daarom niet vooraf gedraaid maar via
     * deze bewaking: bij toegang tot een statisch veld en aan het begin van
     * elke statische methode en constructor.
     */
    public void emitClassInit(final String internalName) {
        if (internalName == null) return;
        final LLVMBasicBlockRef bb = LLVMGetInsertBlock(builder);
        if (bb == null || bb.isNull()) return;
        final LLVMValueRef initFn = classInitFn(internalName,
                LLVMGetGlobalParent(LLVMGetBasicBlockParent(bb)));
        if (initFn == null) return;
        final LLVMValueRef flag = shared.classInitFlags.get(internalName);
        if (flag == null) {
            LLVMBuildCall2(builder, LLVMGlobalGetValueType(initFn), initFn,
                    new PointerPointer<>(0), 0, "");
            return;
        }
        // The check of the flag is inline, the call only on the slow path: the once function is a call into another
        // partition, made on every static method, constructor and static field access (5% of the petstore's time).
        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMValueRef state = LLVMBuildLoad2(builder, i32, flag, "clinit.state");
        LLVMSetAlignment(state, 4);
        LLVMSetOrdering(state, LLVMAtomicOrderingAcquire);
        final LLVMValueRef ready = LLVMBuildICmp(builder, LLVMIntEQ, state, LLVMConstInt(i32, 2, 0), "clinit.ready");
        final LLVMValueRef function = LLVMGetBasicBlockParent(bb);
        final LLVMBasicBlockRef slowBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("clinit.slow"));
        final LLVMBasicBlockRef contBlock = LLVMAppendBasicBlockInContext(ctx, function, new BytePointer("clinit.cont"));
        // the rest of the block goes on in contBlock: inside a try its calls must still unwind to the handler
        final String handler = getHandlerLabel();
        if (handler != null) {
            continuationHandlers.put(slowBlock, handler);
            continuationHandlers.put(contBlock, handler);
        }
        LLVMBuildCondBr(builder, ready, contBlock, slowBlock);
        LLVMPositionBuilderAtEnd(builder, slowBlock);
        LLVMBuildCall2(builder, LLVMGlobalGetValueType(initFn), initFn, new PointerPointer<>(0), 0, "");
        LLVMBuildBr(builder, contBlock);
        LLVMPositionBuilderAtEnd(builder, contBlock);
    }


    /**
     * De (zo nodig nu aangemaakte) {@code <klasse>.clinit.once}-functie, of
     * null als de klasse en haar supers geen {@code <clinit>} hebben. Voor de
     * runtime-metadata die de initialisatie van buitenaf moet kunnen starten.
     */
    LLVMValueRef classInitFunction(final String internalName, final LLVMModuleRef mod) {
        return classInitFn(internalName, mod);
    }

    private LLVMValueRef classInitFn(final String internalName, final LLVMModuleRef mod) {
        if (shared.classInitFns.containsKey(internalName)) {
            return shared.classInitFns.get(internalName);
        }
        shared.classInitFns.put(internalName, null);   // breekt een cyclische super-keten

        final String dotted = internalName.replace('/', '.');
        LLVMValueRef clinit = globalValueMap.get("@" + dotted + "_clinit");
        if (clinit == null || clinit.isNull()) {
            clinit = globalValueMap.get("@" + dotted + "_clinit#");
        }
        if (clinit != null && !clinit.isNull()) {
            final LLVMValueRef asFn = LLVMIsAFunction(clinit);
            if (asFn == null || asFn.isNull() || LLVMCountParams(clinit) != 0) clinit = null;
        } else {
            clinit = null;
        }
        if (clinit == null) {
            // Een source-klasse noemt haar initializer `Owner_<clinit>` (korte
            // eigenaar, dus niet uniek over klassen): via haar eigen module.
            final var module = classLayouts.moduleOf(internalName);
            if (module != null) {
                for (final var fn : module.functions()) {
                    if (fn.name != null && fn.name.contains("<clinit>") && fn.params.isEmpty()
                            && !fn.blocks().isEmpty()) {
                        final LLVMValueRef value = classLayouts.functionValue(fn);
                        if (value != null && !value.isNull()) clinit = value;
                        break;
                    }
                }
            }
        }
        final String superName = classLayouts.superInternalName(internalName);
        final LLVMValueRef superInit = superName != null ? classInitFn(superName, mod) : null;
        if (clinit == null && superInit == null) {
            return null;
        }

        final LLVMTypeRef i32 = LLVMInt32TypeInContext(ctx);
        final LLVMTypeRef fnType = LLVMFunctionType(LLVMVoidTypeInContext(ctx),
                new PointerPointer<>(0), 0, 0);
        final LLVMValueRef fn = LLVMAddFunction(mod, dotted + ".clinit.once", fnType);
        LLVMSetLinkage(fn, LLVMInternalLinkage);
        // Only reached while the class is not initialized (the check of the flag is inline at every use): not worth
        // inlining, else every caller got the whole class initializer behind its check.
        LLVMAddAttributeAtIndex(fn, -1, LLVMCreateEnumAttribute(ctx, LLVMGetEnumAttributeKindForName("noinline", 8), 0));
        LLVMAddAttributeAtIndex(fn, -1, LLVMCreateEnumAttribute(ctx, LLVMGetEnumAttributeKindForName("cold", 4), 0));
        // The flag is the state of the initialization: 0 not yet, 2 done, odd while one thread runs it
        // (nabu_clinit_begin). The initializer touches its own static fields: the thread that runs it passes.
        final LLVMValueRef flag = LLVMAddGlobal(mod, i32,
                new BytePointer(dotted + ".clinit.done"));
        LLVMSetLinkage(flag, LLVMInternalLinkage);
        LLVMSetInitializer(flag, LLVMConstInt(i32, 0, 0));

        final LLVMBuilderRef b = LLVMCreateBuilderInContext(ctx);
        final LLVMBasicBlockRef entry = LLVMAppendBasicBlockInContext(ctx, fn, new BytePointer("entry"));
        final LLVMBasicBlockRef claim = LLVMAppendBasicBlockInContext(ctx, fn, new BytePointer("claim"));
        final LLVMBasicBlockRef run = LLVMAppendBasicBlockInContext(ctx, fn, new BytePointer("run"));
        final LLVMBasicBlockRef done = LLVMAppendBasicBlockInContext(ctx, fn, new BytePointer("done"));
        LLVMPositionBuilderAtEnd(b, entry);
        final LLVMValueRef state = LLVMBuildLoad2(b, i32, flag, new BytePointer("state"));
        LLVMSetAlignment(state, 4);
        LLVMSetOrdering(state, LLVMAtomicOrderingAcquire);
        LLVMBuildCondBr(b, LLVMBuildICmp(b, LLVMIntEQ, state, LLVMConstInt(i32, 2, 0),
                new BytePointer("already")), done, claim);
        LLVMPositionBuilderAtEnd(b, claim);
        final LLVMValueRef beginFn = globalValueMap.get("@nabu_clinit_begin");
        final LLVMValueRef endFn = globalValueMap.get("@nabu_clinit_end");
        final PointerPointer<Pointer> flagArg = new PointerPointer<>(1);
        flagArg.put(0, flag);
        final LLVMValueRef mine = LLVMBuildCall2(b, LLVMGlobalGetValueType(beginFn), beginFn, flagArg, 1, "mine");
        LLVMBuildCondBr(b, LLVMBuildICmp(b, LLVMIntNE, mine, LLVMConstInt(i32, 0, 0),
                new BytePointer("owner")), run, done);
        LLVMPositionBuilderAtEnd(b, run);
        if (superInit != null) {
            LLVMBuildCall2(b, fnType, superInit, new PointerPointer<>(0), 0, "");
        }
        if (clinit != null) {
            LLVMBuildCall2(b, LLVMGlobalGetValueType(clinit), clinit, new PointerPointer<>(0), 0, "");
        }
        LLVMBuildCall2(b, LLVMGlobalGetValueType(endFn), endFn, flagArg, 1, "");
        Reference.reachabilityFence(flagArg);
        LLVMBuildBr(b, done);
        LLVMPositionBuilderAtEnd(b, done);
        LLVMBuildRetVoid(b);
        LLVMDisposeBuilder(b);

        shared.classInitFns.put(internalName, fn);
        shared.classInitFlags.put(internalName, flag);
        return fn;
    }

    // -------------------------------------------------------
    // Hulp
    // -------------------------------------------------------

    /**
     * Per argument van de laatst gebouwde argumentlijst: of het een char is.
     * emitCallOrInvoke past de argumenten daarna pas aan de parametertypes
     * aan en ziet zelf alleen LLVM-waarden.
     */
    private boolean[] unsignedArgs;

    private PointerPointer<Pointer> buildArgs(java.util.List<IRValue> args) {
        unsignedArgs = new boolean[args.size()];
        for (int i = 0; i < args.size(); i++) unsignedArgs[i] = isUnsigned(args.get(i));
        LLVMValueRef[] arr = args.stream()
                .map(this::resolveValue)
                .toArray(LLVMValueRef[]::new);
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == null || arr[i].isNull()) {
                throw new IllegalStateException(
                        "arg " + i + " null for call with args=" + args);
            }
        }
        PointerPointer<Pointer> pp = new PointerPointer<>(arr.length);
        for (int i = 0; i < arr.length; i++) pp.put(i, arr[i]);
        return pp;
    }

    private void storeLocal(IRValue value, LLVMValueRef ref) {
        localValueMap.put(IRValue.nameOf(value), ref);
    }

    private String nameOf(IRValue value) {
        return IRValue.nameOf(value);
    }

    private boolean isFloat(IRValue value) {
        return value.type() instanceof IRType.Float;
    }

    // -------------------------------------------------------
    // Object-veldtoegang
    // -------------------------------------------------------

    /**
     * Herkent Values(obj, Named(...)) voor een INSTANTIE-veld.
     * Statische velden worden als globale behandeld (niet hier).
     */
    private boolean isObjectFieldAccess(IRValue value) {
        if (!(value instanceof IRValue.Values values)) return false;
        var list = values.values();
        if (list.isEmpty()) return false;
        IRValue last = list.getLast();
        if (!(last instanceof IRValue.Named named)) return false;
        return !named.isStatic() && named.ownerType() != null;
    }

    /** Retourneert het IRType van het veld dat door een field-access waarde wordt aangeduid. */
    private IRType objectFieldPointeeType(IRValue value) {
        IRValue.Named named = (IRValue.Named) ((IRValue.Values) value).values().getLast();
        return named.type();
    }

    /** Resolveert Values(obj, Named(...)) naar een GEP-pointer in het object-struct,
     * of {@code null} als de klasse geen layout heeft (bibliotheekklasse buiten
     * deze compilatie) — dan kan de caller degraderen in plaats van falen. */
    private LLVMValueRef resolveObjectFieldPointer(IRValue value, final String access) {
        IRValue.Values values = (IRValue.Values) value;
        var list = values.values();
        IRValue.Named named = (IRValue.Named) list.getLast();

        // receiver-object = alles vóór de Named
        LLVMValueRef obj = resolveValue(list.get(0));
        // a field of null throws (this is never null)
        if (!isFunctionThis(list.get(0)) && LLVMGetTypeKind(LLVMTypeOf(obj)) == LLVMPointerTypeKind) {
            emitReceiverNullCheck(obj, named.name(), access + " field \"" + named.name() + "\"");
        }

        ClassLayouts.ClassLayout layout;
        int fieldIndex = named.fieldIndex();
        final var directOwner = classLayouts.getFor(named.ownerType());
        // Binnen de eigenaar-module is de veldnaam eenduidig en dus leidend;
        // de teller van de frontend is alleen een hint. Een teller die naast
        // de synthetische velden (this$0) telt, wees anders zonder foutmelding
        // naar een ANDER, bestaand veld.
        final int ownerByName = directOwner != null
                ? classLayouts.fieldIndexIn(classLayouts.moduleOf(directOwner.internalName), named.name())
                : -1;
        if (ownerByName >= 0) {
            layout = directOwner;
            fieldIndex = ownerByName;
        } else if (directOwner != null && fieldIndex >= 0) {
            layout = directOwner;
        } else {
            // fieldIndex == -1: de frontend gaf geen teller mee (Nabu-source
            // velden). Zoek de index dan op veldnaam: eerst binnen de
            // eigenaar-module, anders in de hele batch (dan declareert een
            // andere klasse het veld en levert dat de layout).
            layout = directOwner;
            final int byName = classLayouts.fieldIndexIn(
                    classLayouts.moduleOf(directOwner != null
                            ? directOwner.internalName : null),
                    named.name());
            ClassLayouts.ClassLayout inherited = null;
            int inheritedIndex = -1;
            if (byName < 0 && directOwner != null) {
                // Het veld is geërfd: de instructie noemt de subklasse als
                // eigenaar. De super-velden staan in de subklasse-struct op
                // dezelfde indices, dus de layout van de declarerende
                // super-klasse geeft het juiste adres.
                for (String sup = classLayouts.superInternalName(directOwner.internalName);
                     sup != null && inherited == null;
                     sup = classLayouts.superInternalName(sup)) {
                    final int idx = classLayouts.fieldIndexIn(classLayouts.moduleOf(sup), named.name());
                    if (idx >= 0) {
                        final var supLayout = classLayouts.getFor(new IRType.Ptr(IRType.I8, "L" + sup + ";"));
                        if (supLayout != null && supLayout.structIndex(idx) >= 0) {
                            inherited = supLayout;
                            inheritedIndex = idx;
                        }
                    }
                }
            }
            if (byName >= 0) {
                    fieldIndex = byName;
            } else if (inherited != null) {
                layout = inherited;
                fieldIndex = inheritedIndex;
            } else {
                final var fieldOwner = classLayouts.findField(named.name(), fieldIndex);
                if (fieldOwner == null) {
                    // Bibliotheekklasse buiten deze compilatie: we kennen geen
                    // layout en dus geen veld-offset. Dat is een beperking van
                    // de backend, geen fatale compilatiefout.
                    warnUnsupportedField(named, "no layout for the owner");
                    return null;
                }
                layout = fieldOwner.layout();
                fieldIndex = fieldOwner.fieldIndex();
            }
        }
        int structIndex = layout.structIndex(fieldIndex);
        if (structIndex < 0 && classLayouts.isEliminatedField(named.name())) {
            // Left out of the struct on purpose (dead-field elimination): a read becomes undef, a write a no-op.
            // No fallback to a same-named field of another class, that would alias the two.
            return null;
        }
        if (structIndex < 0) {
            // De teller-index uit het IR is een HINT: de frontend telt over
            // getEnclosedElements(), terwijl de IRModule ook synthetische
            // velden kan bevatten (bv. this$0 van een inner class). Dan klopt
            // de index niet en is de veldnaam leidend: eerst binnen de
            // layout-module, anders via de declarerende klasse in de batch.
            final int byName = classLayouts.fieldIndexIn(
                    classLayouts.moduleOf(layout.internalName), named.name());
            if (byName >= 0) {
                structIndex = layout.structIndex(byName);
            }
        }
        if (structIndex < 0) {
            final var declaring = classLayouts.findField(named.name(), -1);
            if (declaring != null) {
                final int alt = declaring.layout().structIndex(declaring.fieldIndex());
                if (alt >= 0) {
                    layout = declaring.layout();
                    structIndex = alt;
                }
            }
        }
        if (structIndex < 0) {
            warnUnsupportedField(named, "unknown field offset in " + layout.internalName
                    + " (fields: [" + classLayouts.fieldDiagnostics(layout.internalName) + "])");
            return null;
        }

        LLVMValueRef fieldPtr = LLVMBuildStructGEP2(builder, layout.structType, obj, structIndex,
                ".field." + named.name());
        return fieldPtr;
    }

    /**
     * Meldt één keer per veld dat een veldtoegang niet benaderbaar is, omdat
     * de declarerende klasse buiten deze compilatie ligt. De toegang degradeert
     * dan naar {@code undef} (lezen) of een no-op (schrijven): het object is
     * immers exact één header groot, dus schrijven zou geheugen beschadigen.
     */
    private void warnUnsupportedField(IRValue.Named named, String reason) {
        if (!shared.warnedUnsupportedFields.add(named.name() + "@" + named.fieldIndex())) {
            return;
        }
        BuildDiagnostics.warn(BuildDiagnostics.Category.INACCESSIBLE_FIELD,
                "'" + named.name() + "' (index " + named.fieldIndex() + "): " + reason);
    }
}

