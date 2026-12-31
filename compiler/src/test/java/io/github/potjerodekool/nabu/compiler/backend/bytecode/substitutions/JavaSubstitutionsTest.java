package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The substitutions against the classes of the JDK that runs the test. A class that only another system has
 * (a Windows or a Unix path) is not there to look at.
 */
class JavaSubstitutionsTest {

    /** Methods that only one of the supported JDK versions has: 25 has the first, 21 the other two. */
    private static final Set<String> OF_ONE_JDK_VERSION = Set.of("loadMaster", "loadProps", "invalidateSMCache");

    @Test
    void everyBodyOfASubstitutionEndsUpInItsClass() throws IOException {
        final var bySubstitution = JavaSubstitutions.SUBSTITUTIONS.entrySet().stream()
                .collect(Collectors.groupingBy(e -> e.getValue(),
                        Collectors.mapping(e -> e.getKey(), Collectors.toList())));
        final var missing = new ArrayList<String>();

        for (final var entry : bySubstitution.entrySet()) {
            final var targets = new ArrayList<ClassNode>();
            for (final String name : entry.getValue()) {
                final ClassNode target = read(name);
                if (target != null) {
                    JavaSubstitutions.apply(target);
                    targets.add(target);
                }
            }
            if (targets.isEmpty()) {
                continue;
            }
            final ClassNode source = read(Type.getInternalName(entry.getKey()));
            assertNotNull(source);
            for (final MethodNode body : source.methods) {
                if (isOwnOfTheClass(body, entry.getValue()) || OF_ONE_JDK_VERSION.contains(body.name)) {
                    continue;
                }
                // not only the bridge to the method: the method itself, which the JDK's code calls
                final boolean copied = targets.stream().flatMap(t -> t.methods.stream())
                        .filter(m -> (m.access & Opcodes.ACC_BRIDGE) == 0)
                        .anyMatch(m -> m.name.equals(body.name) && parameters(m).equals(parameters(body))
                                && opcodes(m).equals(opcodes(body)));
                if (!copied) {
                    missing.add(source.name + "." + body.name + body.desc);
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    /** A helper of a substitution that the JDK class does not have would be a call to nothing. */
    @Test
    void whatACopiedBodyCallsInItsOwnClassExists() throws IOException {
        final var missing = new ArrayList<String>();
        for (final var entry : JavaSubstitutions.SUBSTITUTIONS.entrySet()) {
            final ClassNode target = read(entry.getKey());
            if (target == null) {
                continue;
            }
            JavaSubstitutions.apply(target);
            final ClassNode source = read(Type.getInternalName(entry.getValue()));
            for (final MethodNode body : source.methods) {
                for (final AbstractInsnNode insn : body.instructions) {
                    if (insn instanceof MethodInsnNode call && source.name.equals(call.owner)
                            && !declaresOrInherits(target, call.name, call.desc)
                            && target.methods.stream().anyMatch(m -> m.name.equals(body.name))) {
                        missing.add(target.name + "." + call.name + call.desc);
                    }
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    @Test
    void aCopiedBodyRefersToTheClassItIsIn() throws IOException {
        for (final var entry : JavaSubstitutions.SUBSTITUTIONS.entrySet()) {
            final ClassNode target = read(entry.getKey());
            if (target == null) {
                continue;
            }
            JavaSubstitutions.apply(target);
            final String substitution = Type.getInternalName(entry.getValue());
            for (final MethodNode method : target.methods) {
                for (final AbstractInsnNode insn : method.instructions) {
                    final String owner = insn instanceof MethodInsnNode call ? call.owner
                            : insn instanceof FieldInsnNode field ? field.owner : null;
                    assertFalse(substitution.equals(owner), target.name + "." + method.name);
                }
                assertFalse((method.access & Opcodes.ACC_NATIVE) != 0 && method.instructions.size() > 0,
                        "native with a body: " + target.name + "." + method.name);
            }
        }
    }

    @Test
    void theClassInitializerThatNeedsAVarHandleIsEmptiedAndAnotherIsKept() throws IOException {
        assertEquals(List.of(Opcodes.RETURN),
                opcodes(initializer("java/util/concurrent/atomic/AtomicIntegerArray")));
        assertFalse(opcodes(initializer("java/math/BigInteger")).equals(List.of(Opcodes.RETURN)));
    }

    @Test
    void onlyTheConstructorsOfTheListedClassesAreSubstituted() throws IOException {
        for (final String name : JavaSubstitutions.SUBSTITUTIONS.keySet()) {
            final ClassNode original = read(name);
            if (original == null || JavaSubstitutions.SUBSTITUTED_CONSTRUCTORS.contains(name)) {
                continue;
            }
            final ClassNode target = read(name);
            JavaSubstitutions.apply(target);
            assertEquals(constructors(original), constructors(target), name);
        }
    }

    @Test
    void theSizesThatTheJvmSetsAreThoseOfTheTarget() throws IOException {
        final var sizes = new ArrayList<String>();
        for (final AbstractInsnNode insn : initializer("jdk/internal/misc/UnsafeConstants").instructions) {
            if (insn instanceof FieldInsnNode field && insn.getPrevious() instanceof IntInsnNode value) {
                sizes.add(field.name + "=" + value.operand);
            }
        }
        assertEquals(List.of("ADDRESS_SIZE0=8", "PAGE_SIZE=4096"), sizes);
    }

    /** A constructor that the substitution class only has because it is a class, or a method the compiler made. */
    private static boolean isOwnOfTheClass(final MethodNode method, final List<String> targets) {
        if ((method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0 || "<clinit>".equals(method.name)) {
            return true;
        }
        return "<init>".equals(method.name)
                && targets.stream().noneMatch(JavaSubstitutions.SUBSTITUTED_CONSTRUCTORS::contains);
    }

    private static boolean declaresOrInherits(final ClassNode type, final String name, final String desc)
            throws IOException {
        if (type == null) {
            return false;
        }
        if (type.methods.stream().anyMatch(m -> m.name.equals(name) && m.desc.equals(desc))) {
            return true;
        }
        final var parents = new ArrayList<>(type.interfaces);
        if (type.superName != null) {
            parents.add(type.superName);
        }
        for (final String parent : parents) {
            if (declaresOrInherits(read(parent), name, desc)) {
                return true;
            }
        }
        return false;
    }

    private static String parameters(final MethodNode method) {
        return method.desc.substring(0, method.desc.indexOf(')') + 1);
    }

    private static List<String> constructors(final ClassNode node) {
        return node.methods.stream().filter(m -> "<init>".equals(m.name))
                .map(m -> m.desc + opcodes(m)).toList();
    }

    private static List<Integer> opcodes(final MethodNode method) {
        return Arrays.stream(method.instructions.toArray()).map(AbstractInsnNode::getOpcode)
                .filter(opcode -> opcode >= 0).toList();
    }

    private static MethodNode initializer(final String name) throws IOException {
        final ClassNode node = read(name);
        assertNotNull(node, name);
        JavaSubstitutions.apply(node);
        return node.methods.stream().filter(m -> "<clinit>".equals(m.name)).findFirst().orElseThrow();
    }

    private static ClassNode read(final String internalName) throws IOException {
        try (InputStream in = ClassLoader.getSystemResourceAsStream(internalName + ".class")) {
            if (in == null) {
                return null;
            }
            final var node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        }
    }

    @org.junit.jupiter.api.Test
    void beforeJdk25Striped64TakesTheProbeOfThreadLocalRandom() {
        final var striped = striped64(true, true);

        JavaSubstitutions.apply(striped);

        // the class initializer stops after the last VarHandle that is made
        org.junit.jupiter.api.Assertions.assertEquals(
                java.util.List.of("CELLSBUSY", "RETURN"), shape(striped, "<clinit>"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("getProbe", "RETURN"),
                shape(striped, "getProbe"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("ILOAD", "advanceProbe", "RETURN"),
                shape(striped, "advanceProbe"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("RETURN"), shape(striped, "other"));
    }

    @org.junit.jupiter.api.Test
    void striped64OfJdk25IsLeftAlone() {
        final var striped = striped64(false, true);

        JavaSubstitutions.apply(striped);

        org.junit.jupiter.api.Assertions.assertEquals(
                java.util.List.of("CELLSBUSY", "THREAD_PROBE", "RETURN"), shape(striped, "<clinit>"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of("RETURN"), shape(striped, "getProbe"));
    }

    @org.junit.jupiter.api.Test
    void aStriped64ThatLooksDifferentIsNotPatched() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> JavaSubstitutions.apply(striped64(true, false)));
    }

    private static org.objectweb.asm.tree.ClassNode striped64(final boolean probeField, final boolean cellsBusy) {
        final int opcode = org.objectweb.asm.Opcodes.PUTSTATIC;
        final var owner = "java/util/concurrent/atomic/Striped64";
        final var node = new org.objectweb.asm.tree.ClassNode();
        node.name = owner;
        if (probeField) {
            node.fields.add(new org.objectweb.asm.tree.FieldNode(0, "THREAD_PROBE", "I", null, null));
        }
        for (final String name : new String[]{"<clinit>", "getProbe", "advanceProbe", "other"}) {
            final var method = new org.objectweb.asm.tree.MethodNode(0, name, "()V", null, null);
            if (name.equals("<clinit>")) {
                if (cellsBusy) {
                    method.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(opcode, owner, "CELLSBUSY", "I"));
                }
                method.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(opcode, owner, "THREAD_PROBE", "I"));
            }
            method.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
            node.methods.add(method);
        }
        return node;
    }

    /** The fields and calls a method names, and its returns. */
    private static java.util.List<String> shape(final org.objectweb.asm.tree.ClassNode node, final String name) {
        final var method = node.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
        final var shape = new java.util.ArrayList<String>();
        for (final var instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.FieldInsnNode field) {
                shape.add(field.name);
            } else if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                shape.add(call.name);
            } else if (instruction.getOpcode() == org.objectweb.asm.Opcodes.ILOAD) {
                shape.add("ILOAD");
            } else if (instruction.getOpcode() == org.objectweb.asm.Opcodes.RETURN
                    || instruction.getOpcode() == org.objectweb.asm.Opcodes.IRETURN) {
                shape.add("RETURN");
            }
        }
        return shape;
    }
}
