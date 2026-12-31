package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRBuilder;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The calls that go to a helper of the runtime instead of to the JDK. */
class RuntimeCallsTest {

    private static final String THREAD = "java/lang/Thread";
    private static final String THREAD_SUPPORT = RuntimeCalls.THREAD_SUPPORT;

    /** Helpers that are not compiled classes of the compiler: they are generated during a build. */
    private static final Set<String> GENERATED = Set.of(JbossLoggingSupportGenerator.SUPPORT,
            ParameterSupportGenerator.PARAMETER_SUPPORT, ThreadBridge.CLASS);

    @Test
    void everyRedirectNamesAStaticMethodThatExists() throws IOException {
        final var missing = new ArrayList<String>();
        for (final var redirect : RuntimeCalls.REDIRECTS) {
            if (GENERATED.contains(redirect.targetClass())) {
                continue;
            }
            final var helper = read(redirect.targetClass());
            final boolean found = helper.methods.stream().anyMatch(method -> method.name.equals(redirect.target())
                    && method.desc.equals(redirect.targetDesc()) && (method.access & Opcodes.ACC_STATIC) != 0);
            if (!found) {
                missing.add(redirect.targetClass() + "." + redirect.target() + redirect.targetDesc());
            }
        }
        assertEquals(List.of(), missing);
    }

    @Test
    void anInstanceCallBecomesAStaticCallThatTakesTheReceiver() {
        final var call = (MethodInsnNode) rewritten("test/Main", new MethodInsnNode(Opcodes.INVOKEVIRTUAL, THREAD,
                "getState", "()Ljava/lang/Thread$State;", false)).getFirst();

        assertEquals(Opcodes.INVOKESTATIC, call.getOpcode());
        assertEquals(THREAD_SUPPORT, call.owner);
        assertEquals("(Ljava/lang/Thread;)Ljava/lang/Thread$State;", call.desc);
    }

    @Test
    void onlyTheMethodThatIsNamedIsRedirected() {
        // an overload, and a static method with the signature of an instance method that is redirected
        final var overload = new MethodInsnNode(Opcodes.INVOKEVIRTUAL, THREAD, "getState", "(I)V", false);
        final var other = new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD, "getState",
                "()Ljava/lang/Thread$State;", false);

        assertEquals(List.of(overload, other), rewritten("test/Main", overload, other));
    }

    @Test
    void theHelpersThemselvesAreNotRewritten() {
        final var call = new MethodInsnNode(Opcodes.INVOKEVIRTUAL, THREAD, "getState",
                "()Ljava/lang/Thread$State;", false);

        assertEquals(List.of(call), rewritten(RuntimeCalls.RUNTIME_PACKAGE + "ThreadSupport", call));
    }

    @Test
    void superInterruptStaysACallOfThread() {
        final var interrupt = new MethodInsnNode(Opcodes.INVOKESPECIAL, THREAD, "interrupt", "()V", false);
        final var interrupted = new MethodInsnNode(Opcodes.INVOKESPECIAL, THREAD, "isInterrupted", "()Z", false);

        assertEquals(List.of(interrupt, interrupted), rewritten("test/Worker", interrupt, interrupted));
    }

    @Test
    void theFieldsThatThreadDoesNotHaveAreAskedFor() {
        final var result = rewritten("test/Main",
                new FieldInsnNode(Opcodes.GETFIELD, THREAD, "interruptLock", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.GETFIELD, THREAD, "threadLocals", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.PUTFIELD, THREAD, "threadLocals", "Ljava/lang/Object;"));

        assertEquals("interruptLock", ((MethodInsnNode) result.get(0)).name);
        assertEquals("threadLocals()Ljava/lang/Object;", signature(result.get(1)));
        assertEquals("setThreadLocals(Ljava/lang/Object;)V", signature(result.get(2)));
    }

    @Test
    void theStaticBlockedOnTakesTheCurrentThreadAsItsReceiver() {
        final var result = rewritten("test/Main", new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD, "blockedOn",
                "(Ljava/lang/Object;)V", false));

        assertEquals(3, result.size());
        assertEquals("currentThread", ((MethodInsnNode) result.get(0)).name);
        assertEquals(Opcodes.SWAP, ((InsnNode) result.get(1)).getOpcode());
        assertEquals(Opcodes.INVOKEVIRTUAL, result.get(2).getOpcode());
    }

    @Test
    void superRunOfAThreadRunsItsTarget() {
        final var call = (MethodInsnNode) rewritten("test/Worker",
                new MethodInsnNode(Opcodes.INVOKESPECIAL, THREAD, "run", "()V", false)).getFirst();

        assertEquals("runTarget", call.name);
        assertEquals(THREAD_SUPPORT, call.owner);
    }

    @Test
    void aCallInSourceCodeGetsTheReceiverAsAParameter() {
        final var call = rewrittenSource(CallKind.VIRTUAL, "java.lang.Thread_join", IRType.I64);

        assertTrue(call.function().startsWith(THREAD_SUPPORT.replace('/', '.') + "_"), call.function());
        assertEquals(CallKind.STATIC, call.callKind());
        assertEquals(2, call.paramTypes().size());
    }

    @Test
    void theKindsOfTheArgumentsTellTheOverloadsApart() {
        // join(long) and join(Duration) have one argument each: an int is neither
        assertEquals("java.lang.Thread_join",
                rewrittenSource(CallKind.VIRTUAL, "java.lang.Thread_join", IRType.I32).function());
    }

    @Test
    void superInterruptInSourceCodeStaysACallOfThread() {
        assertEquals("java.lang.Thread_interrupt",
                rewrittenSource(CallKind.SPECIAL, "java.lang.Thread_interrupt").function());
        assertTrue(rewrittenSource(CallKind.VIRTUAL, "java.lang.Thread_interrupt").function()
                .startsWith(THREAD_SUPPORT.replace('/', '.')));
    }

    private static String signature(final AbstractInsnNode instruction) {
        final var call = (MethodInsnNode) instruction;
        return call.name + call.desc;
    }

    private static List<AbstractInsnNode> rewritten(final String className, final AbstractInsnNode... instructions) {
        final var classNode = new ClassNode();
        classNode.name = className;
        final var method = new MethodNode(Opcodes.ACC_PUBLIC, "test", "()V", null, null);
        Arrays.stream(instructions).forEach(method.instructions::add);
        classNode.methods.add(method);
        RuntimeCalls.rewrite(classNode);
        return Arrays.asList(method.instructions.toArray());
    }

    /** The call after the rewrite of a source module that makes one call with these arguments besides the receiver. */
    private static IRInstruction.Call rewrittenSource(final CallKind kind, final String function,
                                                      final IRType... types) {
        final var thread = new IRValue.Temp("thread", new IRType.Ptr(IRType.I8, "Ljava/lang/Thread;"));
        final var builder = new IRBuilder("test/Main");
        final var arguments = new ArrayList<IRValue>();
        arguments.add(thread);
        for (int i = 0; i < types.length; i++) {
            arguments.add(new IRValue.Temp("a" + i, types[i]));
        }
        builder.beginFunction("Main_run", IRType.VOID, arguments, 0L);
        builder.emitCall(kind, function, IRType.VOID, List.of(types), arguments);
        builder.emitReturn(null);
        builder.endFunction();
        final IRModule module = builder.build();
        RuntimeCalls.rewrite(module);
        return module.functions().stream()
                .flatMap(f -> f.blocks().stream())
                .flatMap(b -> b.instructions().stream())
                .filter(IRInstruction.Call.class::isInstance)
                .map(IRInstruction.Call.class::cast)
                .findFirst().orElseThrow();
    }

    private static ClassNode read(final String internalName) throws IOException {
        try (InputStream in = RuntimeCallsTest.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            assertTrue(in != null, "no class " + internalName);
            final var node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE);
            return node;
        }
    }

    @Test
    void aSuperCallOfAnotherMethodOfThreadIsRedirected() {
        final var call = (MethodInsnNode) rewritten("test/Worker", new MethodInsnNode(Opcodes.INVOKESPECIAL, THREAD,
                "getState", "()Ljava/lang/Thread$State;", false)).getFirst();

        assertEquals(THREAD_SUPPORT, call.owner);
    }

    @Test
    void theFieldsOfAVirtualThreadAreAskedForToo() {
        final String virtual = "java/lang/VirtualThread";
        final var result = rewritten("test/Main",
                new FieldInsnNode(Opcodes.GETFIELD, virtual, "interruptLock", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.GETFIELD, virtual, "nioBlocker", "Lsun/nio/ch/Interruptible;"),
                new FieldInsnNode(Opcodes.GETFIELD, THREAD, "nioBlocker", "Lsun/nio/ch/Interruptible;"),
                new FieldInsnNode(Opcodes.GETFIELD, THREAD, "inheritableThreadLocals", "Ljava/lang/Object;"));

        assertEquals("interruptLock", ((MethodInsnNode) result.get(0)).name);
        assertEquals("nioBlocker()Lsun/nio/ch/Interruptible;", signature(result.get(1)));
        assertEquals("nioBlocker()Lsun/nio/ch/Interruptible;", signature(result.get(2)));
        assertEquals("inheritableThreadLocals()Ljava/lang/Object;", signature(result.get(3)));
    }

    @Test
    void otherFieldsAreLeftAlone() {
        final var instructions = new AbstractInsnNode[]{
                new FieldInsnNode(Opcodes.GETFIELD, "test/Main", "interruptLock", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.GETFIELD, "test/Main", "nioBlocker", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.GETFIELD, "test/Main", "threadLocals", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.PUTFIELD, THREAD, "interruptLock", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.PUTFIELD, THREAD, "nioBlocker", "Ljava/lang/Object;"),
                new FieldInsnNode(Opcodes.GETFIELD, THREAD, "name", "Ljava/lang/String;")};

        assertEquals(Arrays.asList(instructions), rewritten("test/Main", instructions));
    }

    @Test
    void theStackGrowsForTheStaticBlockedOn() {
        final var classNode = new ClassNode();
        classNode.name = "test/Main";
        final var method = new MethodNode(Opcodes.ACC_PUBLIC, "test", "()V", null, null);
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD, "blockedOn",
                "(Ljava/lang/Object;)V", false));
        method.maxStack = 1;
        classNode.methods.add(method);

        RuntimeCalls.rewrite(classNode);

        assertEquals(2, method.maxStack);
    }

    @Test
    void everyRedirectIsTakenInSourceCodeWithArgumentsOfItsKinds() {
        final var left = new ArrayList<String>();
        for (final var redirect : RuntimeCalls.REDIRECTS) {
            final var types = new ArrayList<IRType>();
            for (final var type : org.objectweb.asm.Type.getArgumentTypes(redirect.desc())) {
                types.add(switch (type.getSort()) {
                    case org.objectweb.asm.Type.LONG -> IRType.I64;
                    case org.objectweb.asm.Type.INT -> IRType.I32;
                    case org.objectweb.asm.Type.BOOLEAN -> IRType.BOOL;
                    default -> new IRType.Ptr(IRType.I8, type.getDescriptor());
                });
            }
            final var arguments = new ArrayList<IRValue>();
            if (!redirect.isStatic()) {
                arguments.add(new IRValue.Temp("receiver", new IRType.Ptr(IRType.I8, "L" + redirect.owner() + ";")));
            }
            types.forEach(type -> arguments.add(new IRValue.Temp("a" + arguments.size(), type)));
            final var builder = new IRBuilder("test/Main");
            builder.beginFunction("Main_run", IRType.VOID, arguments, 0L);
            builder.emitCall(redirect.isStatic() ? CallKind.STATIC : CallKind.VIRTUAL,
                    redirect.owner().replace('/', '.') + "_" + redirect.name(), IRType.VOID, types, arguments);
            builder.emitReturn(null);
            builder.endFunction();
            if (!RuntimeCalls.rewrite(builder.build())) {
                left.add(redirect.owner() + "." + redirect.name() + redirect.desc());
            }
        }
        assertEquals(List.of(), left);
    }

    @Test
    void aSourceModuleWithoutSuchCallsIsNotChanged() {
        final var builder = new IRBuilder("test/Main");
        builder.beginFunction("Main_run", IRType.VOID, List.of(), 0L);
        builder.emitCall(CallKind.STATIC, "test.Main_other", IRType.VOID, List.of(), List.of());
        builder.emitReturn(null);
        builder.endFunction();

        org.junit.jupiter.api.Assertions.assertFalse(RuntimeCalls.rewrite(builder.build()));
    }
}
