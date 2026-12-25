package io.github.potjerodekool.nabu.build;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * Gives CGLIB's {@code FastClass} a fixed numbering of the methods. It numbers them in the order in which the JVM lists them, which for a generated proxy
 * class differs from run to run, so two builds of a Spring application with a proxied {@code @Configuration} gave different executables (#289).
 *
 * <p>For the AOT run only, a copy of Spring's {@code FastClassEmitter} is put before the jar on the class path, in which the lists of methods and of
 * constructors are sorted on their {@code toString()} after CGLIB has filtered them. The jar is not changed, and nothing of it ends up in the executable:
 * the generated classes are compiled from the AOT run's output.</p>
 */
final class CglibMethodOrder {

    static final String EMITTER = "org/springframework/cglib/reflect/FastClassEmitter.class";
    private static final String FILTERS = "org/springframework/cglib/core/CollectionUtils";

    private CglibMethodOrder() {
    }

    /** {@code ABSENT}: no jar of the class path has the class, so there is nothing to order. */
    enum Result {
        PATCHED, ABSENT, NOT_RECOGNIZED
    }

    /** Writes the copy under {@code directory} if a jar of the class path has the class and it looks as expected. */
    static Result patch(final List<Path> classpath, final Path directory) throws IOException {
        for (final Path entry : classpath) {
            if (!Files.isRegularFile(entry)) {
                continue;
            }
            try (JarFile jar = new JarFile(entry.toFile())) {
                final ZipEntry emitter = jar.getEntry(EMITTER);
                if (emitter == null) {
                    continue;
                }
                final byte[] patched;
                try (InputStream in = jar.getInputStream(emitter)) {
                    patched = sortFiltered(in.readAllBytes());
                }
                if (patched == null) {
                    return Result.NOT_RECOGNIZED;
                }
                final Path file = directory.resolve(EMITTER);
                Files.createDirectories(file.getParent());
                Files.write(file, patched);
                return Result.PATCHED;
            }
        }
        return Result.ABSENT;
    }

    /**
     * The class with a sort after the second and third call of {@code CollectionUtils.filter} of its constructor (the methods after the duplicates are gone,
     * and the constructors); null when the constructor does not call it three times. Sorting earlier could change which of two duplicates is kept.
     */
    static byte[] sortFiltered(final byte[] original) {
        final ClassReader reader = new ClassReader(original);
        final ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        final int[] calls = {0};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor, final String signature, final String[] exceptions) {
                final MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"<init>".equals(name)) {
                    return method;
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitMethodInsn(final int opcode, final String owner, final String called, final String desc, final boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, called, desc, isInterface);
                        if (FILTERS.equals(owner) && "filter".equals(called) && ++calls[0] >= 2) {
                            sort(this.mv);
                        }
                    }
                };
            }
        }, 0);
        return calls[0] == 3 ? writer.toByteArray() : null;
    }

    /** {@code ((List) top).sort(Comparator.comparing(Object::toString))}, leaving the collection on the stack. */
    private static void sort(final MethodVisitor code) {
        code.visitInsn(Opcodes.DUP);
        code.visitTypeInsn(Opcodes.CHECKCAST, "java/util/List");
        final Handle metafactory = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false);
        code.visitInvokeDynamicInsn("apply", "()Ljava/util/function/Function;", metafactory,
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"),
                new Handle(Opcodes.H_INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false),
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/String;"));
        code.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Comparator", "comparing", "(Ljava/util/function/Function;)Ljava/util/Comparator;", true);
        code.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "sort", "(Ljava/util/Comparator;)V", true);
    }
}
