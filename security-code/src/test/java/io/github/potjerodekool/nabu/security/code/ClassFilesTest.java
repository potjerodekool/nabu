package io.github.potjerodekool.nabu.security.code;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.tree.MethodInsnNode;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClassFilesTest {

    @TempDir
    Path dir;

    private Path compile(final String source) throws IOException {
        final var file = dir.resolve("src/p/Sample.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        final var classes = dir.resolve("classes");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), file.toString()));
        return classes;
    }

    private static final String SOURCE = """
            package p;
            import java.lang.annotation.*;
            public class Sample {
                @Retention(RetentionPolicy.RUNTIME) public @interface Kept {}
                @Retention(RetentionPolicy.CLASS) public @interface InClass {}
                void m(@Kept String a, int b, @InClass String c) {
                    b++;
                    System.out.println(a);
                }
                void m(int b) {}
                class Inner { Inner(@Kept String a) {} }
                enum E { A("x"); E(@Kept String a) {} }
            }
            """;

    private static AnalyzedMethod method(final ClassFiles.Result result, final String type, final String name, final String descriptor) {
        return result.classes().stream().filter(c -> c.name().equals(type)).flatMap(c -> c.methods().stream())
                .filter(m -> m.name().equals(name) && m.descriptor().equals(descriptor)).findFirst().orElseThrow();
    }

    @Test
    void methodsHaveDescriptorsLinesAndTheAnnotationsOfTheirParameters() throws IOException {
        final var result = ClassFiles.read(compile(SOURCE));
        assertEquals(List.of(), result.incomplete());
        final var m = method(result, "p.Sample", "m", "(Ljava/lang/String;ILjava/lang/String;)V");
        assertEquals("p/Sample.java", m.owner().sourcePath());
        assertEquals(List.of(List.of("p.Sample$Kept"), List.of(), List.of("p.Sample$InClass")), m.parameterAnnotations());
        final var println = Arrays.stream(m.node().instructions.toArray()).filter(i -> i instanceof MethodInsnNode).findFirst().orElseThrow();
        assertEquals(8, m.line(println));
        assertEquals(List.of(List.of()), method(result, "p.Sample", "m", "(I)V").parameterAnnotations());
    }

    @Test
    void theParametersThatACompilerAddsDoNotShiftTheAnnotations() throws IOException {
        final var result = ClassFiles.read(compile(SOURCE));
        assertEquals(List.of(List.of(), List.of("p.Sample$Kept")),
                method(result, "p.Sample$Inner", "<init>", "(Lp/Sample;Ljava/lang/String;)V").parameterAnnotations());
        assertEquals(List.of(List.of(), List.of(), List.of("p.Sample$Kept")),
                method(result, "p.Sample$E", "<init>", "(Ljava/lang/String;ILjava/lang/String;)V").parameterAnnotations());
    }

    @Test
    void whatCannotBeReadIsSaid() throws IOException {
        final var classes = compile(SOURCE);
        Files.writeString(classes.resolve("p/Broken.class"), "no class");
        final var result = ClassFiles.read(classes);
        assertEquals(1, result.incomplete().size(), result.incomplete().toString());
        assertTrue(result.incomplete().getFirst().startsWith("p/Broken.class cannot be read"), result.incomplete().toString());
        assertTrue(!result.classes().isEmpty());
        assertEquals(1, ClassFiles.read(dir.resolve("nothing")).incomplete().size());
    }
}
