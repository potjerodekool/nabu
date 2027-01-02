package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The messages of the NullPointerExceptions that the instructions of a method throw, as the JVM words them
 * (JEP 358): what could not be done and, when the bytecode tells where the null came from, why
 * ({@code Cannot read field "next" because "<local1>.next" is null}). The JVM derives the text when it is asked
 * for; a native executable has no bytecode, so it is derived here and compiled in.
 */
final class NullPointerMessages {

    /** How far the JVM follows where a value came from. */
    private static final int MAX_DETAIL = 5;

    private final MethodNode method;
    private final Supplier<MethodNode> debugMethod;
    private final AbstractInsnNode[] instructions;
    private final Map<AbstractInsnNode, Integer> indexes = new IdentityHashMap<>();
    private Frame<SourceValue>[] frames;
    private List<Local> locals;
    private int[] ordinals;

    private record Local(int slot, int start, int end, String name) {
    }

    /**
     * @param debugMethod the same method read with its debug information, for the names of local variables; it is
     *                    only asked for when a message names a local, and may give null.
     */
    static Map<AbstractInsnNode, String> of(final String owner,
                                            final MethodNode method,
                                            final Supplier<MethodNode> debugMethod) {
        final var messages = new NullPointerMessages(method, debugMethod);
        return messages.collect(owner);
    }

    private NullPointerMessages(final MethodNode method, final Supplier<MethodNode> debugMethod) {
        this.method = method;
        this.debugMethod = debugMethod;
        this.instructions = method.instructions.toArray();
    }

    private Map<AbstractInsnNode, String> collect(final String owner) {
        final Map<AbstractInsnNode, String> result = new IdentityHashMap<>();
        for (int i = 0; i < instructions.length; i++) {
            indexes.put(instructions[i], i);
        }
        for (int i = 0; i < instructions.length; i++) {
            final AbstractInsnNode insn = instructions[i];
            if (!throwsOnNull(insn)) {
                continue;
            }
            if (frames == null && !analyze(owner)) {
                return result;
            }
            final Frame<SourceValue> frame = frames[i];
            if (frame == null) {
                continue;
            }
            final SourceValue value = frame.getStack(frame.getStackSize() - 1 - depth(insn));
            String message = action(insn);
            final AbstractInsnNode source = source(value);
            if (source != null) {
                final String description = describe(source, MAX_DETAIL);
                if (description != null) {
                    message += source instanceof MethodInsnNode
                            ? " because the return value of \"" + description + "\" is null"
                            : " because \"" + description + "\" is null";
                }
            }
            result.put(insn, message);
        }
        return result;
    }

    /** The value that an instruction leaves alone, so that the one it copied or checked is the source. */
    private static final class Origins extends SourceInterpreter {

        private Origins() {
            super(Opcodes.ASM9);
        }

        @Override
        public SourceValue copyOperation(final AbstractInsnNode insn, final SourceValue value) {
            final int opcode = insn.getOpcode();
            return opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD
                    ? super.copyOperation(insn, value)
                    : value;
        }

        @Override
        public SourceValue unaryOperation(final AbstractInsnNode insn, final SourceValue value) {
            return insn.getOpcode() == Opcodes.CHECKCAST ? value : super.unaryOperation(insn, value);
        }
    }

    private boolean analyze(final String owner) {
        try {
            frames = new Analyzer<>(new Origins()).analyze(owner, method);
            return true;
        } catch (final AnalyzerException e) {
            return false;
        }
    }

    private static boolean throwsOnNull(final AbstractInsnNode insn) {
        final int opcode = insn.getOpcode();
        return opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD
                || opcode >= Opcodes.IASTORE && opcode <= Opcodes.SASTORE
                || opcode == Opcodes.ARRAYLENGTH
                || opcode == Opcodes.GETFIELD
                || opcode == Opcodes.PUTFIELD
                || opcode == Opcodes.INVOKEVIRTUAL
                || opcode == Opcodes.INVOKEINTERFACE
                || opcode == Opcodes.INVOKESPECIAL && !"<init>".equals(((MethodInsnNode) insn).name)
                || opcode == Opcodes.ATHROW
                || opcode == Opcodes.MONITORENTER
                || opcode == Opcodes.MONITOREXIT;
    }

    /** How many values lie on the stack above the one that may be null. */
    private static int depth(final AbstractInsnNode insn) {
        final int opcode = insn.getOpcode();
        if (opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD || opcode == Opcodes.PUTFIELD) {
            return 1;
        }
        if (opcode >= Opcodes.IASTORE && opcode <= Opcodes.SASTORE) {
            return 2;
        }
        return insn instanceof MethodInsnNode call ? Type.getArgumentTypes(call.desc).length : 0;
    }

    private static String action(final AbstractInsnNode insn) {
        final int opcode = insn.getOpcode();
        if (opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD) {
            return "Cannot load from " + arrayKind(opcode - Opcodes.IALOAD) + " array";
        }
        if (opcode >= Opcodes.IASTORE && opcode <= Opcodes.SASTORE) {
            return "Cannot store to " + arrayKind(opcode - Opcodes.IASTORE) + " array";
        }
        return switch (opcode) {
            case Opcodes.ARRAYLENGTH -> "Cannot read the array length";
            case Opcodes.GETFIELD -> "Cannot read field \"" + ((FieldInsnNode) insn).name + "\"";
            case Opcodes.PUTFIELD -> "Cannot assign field \"" + ((FieldInsnNode) insn).name + "\"";
            case Opcodes.ATHROW -> "Cannot throw exception";
            case Opcodes.MONITORENTER -> "Cannot enter synchronized block";
            case Opcodes.MONITOREXIT -> "Cannot exit synchronized block";
            default -> "Cannot invoke \"" + methodName((MethodInsnNode) insn) + "\"";
        };
    }

    /** The kind of array, in the order of the opcodes IALOAD..SALOAD. */
    private static String arrayKind(final int index) {
        return switch (index) {
            case 0 -> "int";
            case 1 -> "long";
            case 2 -> "float";
            case 3 -> "double";
            case 4 -> "object";
            case 5 -> "byte/boolean";
            case 6 -> "char";
            default -> "short";
        };
    }

    /** The one instruction that made the value; null when there are none or more, as the JVM then says nothing. */
    private static AbstractInsnNode source(final SourceValue value) {
        return value.insns.size() == 1 ? value.insns.iterator().next() : null;
    }

    private String describeOperand(final int index, final int depth, final int detail) {
        final Frame<SourceValue> frame = frames[index];
        final AbstractInsnNode source = source(frame.getStack(frame.getStackSize() - 1 - depth));
        return source == null ? null : describe(source, detail - 1);
    }

    private String describe(final AbstractInsnNode insn, final int detail) {
        if (detail <= 0) {
            return null;
        }
        final int opcode = insn.getOpcode();
        final int index = indexes.get(insn);
        if (opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD) {
            return localName(index, ((VarInsnNode) insn).var);
        }
        if (opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD) {
            final String array = describeOperand(index, 1, detail);
            final String element = describeOperand(index, 0, detail);
            return (array != null ? array : "<array>") + "[" + (element != null ? element : "...") + "]";
        }
        if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
            return String.valueOf(opcode - Opcodes.ICONST_0);
        }
        return switch (opcode) {
            case Opcodes.ACONST_NULL -> "null";
            case Opcodes.BIPUSH, Opcodes.SIPUSH -> String.valueOf(((IntInsnNode) insn).operand);
            case Opcodes.ARRAYLENGTH -> {
                final String array = describeOperand(index, 0, detail);
                yield (array != null ? array : "<array>") + ".length";
            }
            case Opcodes.GETSTATIC -> className(((FieldInsnNode) insn).owner) + "." + ((FieldInsnNode) insn).name;
            case Opcodes.GETFIELD -> {
                final String object = describeOperand(index, 0, detail);
                final String name = ((FieldInsnNode) insn).name;
                yield object != null ? object + "." + name : name;
            }
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE, Opcodes.INVOKESPECIAL, Opcodes.INVOKESTATIC ->
                    methodName((MethodInsnNode) insn);
            default -> null;
        };
    }

    private static String methodName(final MethodInsnNode call) {
        final String parameters = java.util.Arrays.stream(Type.getArgumentTypes(call.desc))
                .map(type -> shortened(type.getClassName()))
                .collect(Collectors.joining(", "));
        return className(call.owner) + "." + call.name + "(" + parameters + ")";
    }

    private static String className(final String internalName) {
        return shortened(internalName.replace('/', '.'));
    }

    private static String shortened(final String name) {
        return switch (name) {
            case "java.lang.Object" -> "Object";
            case "java.lang.String" -> "String";
            default -> name;
        };
    }

    private String localName(final int index, final int slot) {
        if (locals == null) {
            readLocals();
        }
        final int ordinal = ordinals[index];
        for (final Local local : locals) {
            if (local.slot() == slot && ordinal >= local.start() && ordinal < local.end()) {
                return local.name();
            }
        }
        if (!written(slot)) {
            int next = 0;
            if ((method.access & Opcodes.ACC_STATIC) == 0) {
                if (slot == 0) {
                    return "this";
                }
                next = 1;
            }
            final Type[] parameters = Type.getArgumentTypes(method.desc);
            for (int i = 0; i < parameters.length; i++) {
                if (next == slot) {
                    return "<parameter" + (i + 1) + ">";
                }
                next += parameters[i].getSize();
            }
        }
        return "<local" + slot + ">";
    }

    private boolean written(final int slot) {
        for (final AbstractInsnNode insn : instructions) {
            if (insn instanceof VarInsnNode store && store.var == slot
                    && store.getOpcode() >= Opcodes.ISTORE && store.getOpcode() <= Opcodes.ASTORE
                    || insn instanceof IincInsnNode increment && increment.var == slot) {
                return true;
            }
        }
        return false;
    }

    /**
     * The local variable table, with its ranges counted in instructions: the method read with debug information has
     * line numbers and labels that the one being compiled does not have.
     */
    private void readLocals() {
        ordinals = ordinals(instructions);
        locals = new ArrayList<>();
        final MethodNode debug = debugMethod.get();
        if (debug == null || debug.localVariables == null || debug.localVariables.isEmpty()) {
            return;
        }
        final AbstractInsnNode[] debugInstructions = debug.instructions.toArray();
        final int[] debugOrdinals = ordinals(debugInstructions);
        final Map<LabelNode, Integer> labels = new IdentityHashMap<>();
        for (int i = 0; i < debugInstructions.length; i++) {
            if (debugInstructions[i] instanceof LabelNode label) {
                labels.put(label, debugOrdinals[i]);
            }
        }
        for (final var variable : debug.localVariables) {
            final Integer start = labels.get(variable.start);
            final Integer end = labels.get(variable.end);
            if (start != null && end != null) {
                locals.add(new Local(variable.index, start, end, variable.name));
            }
        }
    }

    /** For each node, the number of instructions before it. */
    private static int[] ordinals(final AbstractInsnNode[] nodes) {
        final int[] result = new int[nodes.length];
        int count = 0;
        for (int i = 0; i < nodes.length; i++) {
            result[i] = count;
            if (nodes[i].getOpcode() >= 0) {
                count++;
            }
        }
        return result;
    }
}
