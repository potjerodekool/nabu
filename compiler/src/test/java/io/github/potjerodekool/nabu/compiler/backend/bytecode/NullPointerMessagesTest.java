package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The names of local variables in the messages, with and without the local variable table (javac -g). */
class NullPointerMessagesTest {

    private static final String SOURCE = """
            public class Sample {
                Sample next;
                int value;

                void method(Sample first, long skipped, Sample second) {
                    second.value = 1;
                    Sample local = first.next;
                    local.value = 2;
                }
            }
            """;

    @TempDir
    Path temp;

    @Test
    void withoutLocalVariableTableParametersAndLocalsAreNumbered() throws IOException {
        assertEquals(List.of(
                "Cannot assign field \"value\" because \"<parameter3>\" is null",
                "Cannot read field \"next\" because \"<parameter1>\" is null",
                "Cannot assign field \"value\" because \"<local5>\" is null"), messages("-g:none"));
    }

    @Test
    void theLocalVariableTableGivesTheNames() throws IOException {
        assertEquals(List.of(
                "Cannot assign field \"value\" because \"second\" is null",
                "Cannot read field \"next\" because \"first\" is null",
                "Cannot assign field \"value\" because \"local\" is null"), messages("-g"));
    }

    /** The messages of {@code Sample.method}, in the order of its instructions. */
    private List<String> messages(final String debugOption) throws IOException {
        final Path source = Files.writeString(temp.resolve("Sample.java"), SOURCE);
        assertEquals(0, ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, debugOption, "-d", temp.toString(), source.toString()));
        final byte[] bytes = Files.readAllBytes(temp.resolve("Sample.class"));

        final MethodNode compiled = method(bytes, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        final var messages = NullPointerMessages.of("Sample", compiled, () -> method(bytes, ClassReader.SKIP_FRAMES));

        return java.util.Arrays.stream(compiled.instructions.toArray())
                .filter(messages::containsKey)
                .map(messages::get)
                .toList();
    }

    private static MethodNode method(final byte[] bytes, final int flags) {
        final var node = new ClassNode();
        new ClassReader(bytes).accept(node, flags);
        return node.methods.stream().filter(method -> method.name.equals("method")).findFirst().orElseThrow();
    }
}
