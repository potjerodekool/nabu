package io.github.potjerodekool.nabu.compiler;

import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.CompilerOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A second compilation in the same JVM (a daemon, a build tool) gives the classes of the first one (#289). */
class RepeatedCompilationTest {

    @TempDir
    Path tempDir;

    @Test
    void boundMethodReferenceGivesTheSameClassTwice() throws IOException {
        final var srcDir = tempDir.resolve("src");
        final var source = srcDir.resolve("mini/Refs.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package mini;
                import java.util.function.Supplier;
                public class Refs {
                    public static String run() {
                        String text = "abc";
                        Supplier<String> upper = text::toUpperCase;
                        return upper.get();
                    }
                }
                """);

        assertArrayEquals(compile(srcDir, "first"), compile(srcDir, "second"));
    }

    private byte[] compile(final Path srcDir, final String name) throws IOException {
        final var outDir = tempDir.resolve(name);
        final var options = new CompilerOptions.CompilerOptionsBuilder()
                .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, "true")
                .option(CompilerOption.SOURCE_PATH, srcDir.toString())
                .option(CompilerOption.CLASS_OUTPUT, outDir.toString())
                .option(CompilerOption.SOURCE_OUTPUT, tempDir.resolve(name + "-gen").toString())
                .option(CompilerOption.BACKEND, "ASM")
                .option(CompilerOption.INCREMENTAL, "false")
                .build();
        final var compiler = new NabuCompiler();
        final var messages = new java.util.ArrayList<String>();
        compiler.setListener(d -> messages.add(d.getMessage(java.util.Locale.ROOT).toString()));
        assertEquals(0, compiler.compile(options), String.join("\n", messages));
        return Files.readAllBytes(outDir.resolve("mini/Refs.class"));
    }
}
