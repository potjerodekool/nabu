package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The names that call targets get before the module is emitted. */
class CallTargetsTest {

    private static final IRType OBJECT = new IRType.Ptr(IRType.I8, "Ljava/lang/Object;");
    private static final IRType ARRAY = new IRType.Ptr(IRType.I8, "[I");

    @Test
    void theThreadConstructorOfAVirtualThreadIsToldByItsLastParameters() {
        assertEquals("vt", CallTargets.threadInitSuffix(List.of(OBJECT, IRType.I32, IRType.BOOL)));
        assertEquals("vt", CallTargets.threadInitSuffix(List.of(OBJECT, IRType.I32, IRType.I32)));
    }

    @Test
    void theThreadConstructorOfABuilderHasCharacteristicsATargetAndAStackSize() {
        assertEquals("builder", CallTargets.threadInitSuffix(
                List.of(OBJECT, OBJECT, IRType.I32, OBJECT, IRType.I64)));
    }

    @Test
    void anyOtherThreadConstructorIsNamedByItsNumberOfParameters() {
        assertEquals("0", CallTargets.threadInitSuffix(List.of()));
        assertEquals("2", CallTargets.threadInitSuffix(List.of(OBJECT, OBJECT)));
        // Thread(ThreadGroup, Runnable, String, long)
        assertEquals("4", CallTargets.threadInitSuffix(List.of(OBJECT, OBJECT, OBJECT, IRType.I64)));
    }

    @Test
    void constructorsAreRecognisedByTheirName() {
        assertTrue(CallTargets.isInit("test.Main_init"));
        assertTrue(CallTargets.isInit("java.lang.Thread_init$2"));
        assertTrue(CallTargets.isInit("java.lang.Thread_init$vt"));
        assertTrue(CallTargets.isInit("java.lang.Thread_init$builder"));
        assertFalse(CallTargets.isInit("test.Main_run"));
        assertFalse(CallTargets.isInit("test.Main_init$x1"));
    }

    @Test
    void theThreadConstructorGetsItsSuffixFromBytecodeAndFromSource() {
        for (final String name : List.of("java.lang.Thread_init", "java_lang_Thread_init")) {
            final var call = call(CallKind.SPECIAL, name, List.of(OBJECT), List.of());
            assertEquals("java.lang.Thread_init$1", CallTargets.normalize(call).function());
        }
    }

    @Test
    void theCloneOfAnArrayIsADirectCallToObjectClone() {
        final var byReceiver = call(CallKind.VIRTUAL, "test.Color_clone", List.of(),
                List.of(new IRValue.Temp("values", ARRAY)));
        final var byOwner = call(CallKind.VIRTUAL, "[I_clone", List.of(), List.of());

        for (final var call : List.of(byReceiver, byOwner)) {
            final var normalized = CallTargets.normalize(call);
            assertEquals("java.lang.Object_clone", normalized.function());
            assertEquals(CallKind.SPECIAL, normalized.callKind());
        }
    }

    @Test
    void theCloneOfAnObjectKeepsItsName() {
        final var call = call(CallKind.VIRTUAL, "java.util.Vector_clone", List.of(),
                List.of(new IRValue.Temp("list", OBJECT)));
        assertSame(call, CallTargets.normalize(call));
    }

    private static IRInstruction.Call call(final CallKind kind, final String function, final List<IRType> types,
                                           final List<IRValue> arguments) {
        return new IRInstruction.Call(kind, IRType.VOID, types, null, function, arguments, null);
    }

    @Test
    void theShortestThreadConstructorOfAVirtualThread() {
        assertEquals("vt", CallTargets.threadInitSuffix(List.of(OBJECT, IRType.I32, IRType.BOOL)));
        assertEquals("2", CallTargets.threadInitSuffix(List.of(IRType.I32, IRType.BOOL)));
    }
}
