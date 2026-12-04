package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code new PointerPointer<>(n)} has room for n pointers; a {@code put} at an index of n or more, or a count of more than
 * n in the call that reads it, writes or reads past the end of the native block. That is what the macOS arm64 crashes of
 * December 2026 were (reflectionInfoType: room for 6, seven puts, count 7): it corrupts the neighbouring block of the
 * allocator, which then shows as a null or garbage operand in a constant, a null element of a struct type or a freed
 * constant. glibc and Windows hide it. The sources of the emitters are checked for the pattern with literal sizes.
 */
class PointerPointerSizesTest {

    private static final Path SOURCES = Path.of("src/main/java/io/github/potjerodekool/nabu/compiler/backend/native_llvm");

    private static final Pattern ALLOCATION = Pattern.compile("(\\w+)\\s*=\\s*new PointerPointer(?:<[^>]*>)?\\((\\d+)\\)");

    @Test
    void noPointerPointerIsWrittenOrReadPastItsSize() throws IOException {
        final List<String> problems = new ArrayList<>();
        try (Stream<Path> files = Files.list(SOURCES)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                final List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    final var matcher = ALLOCATION.matcher(lines.get(i));
                    if (!matcher.find()) {
                        continue;
                    }
                    final String variable = matcher.group(1);
                    final int size = Integer.parseInt(matcher.group(2));
                    final var put = Pattern.compile("\\b" + variable + "\\.put\\((\\d+),");
                    final var count = Pattern.compile("\\b" + variable + ",\\s*(\\d+)\\b");
                    for (int j = i + 1; j < Math.min(lines.size(), i + 70); j++) {
                        final String line = lines.get(j);
                        if (Pattern.compile("\\b" + variable + "\\s*=\\s*new ").matcher(line).find()) {
                            break;
                        }
                        final var puts = put.matcher(line);
                        while (puts.find()) {
                            if (Integer.parseInt(puts.group(1)) >= size) {
                                problems.add(file.getFileName() + ":" + (j + 1) + " " + variable + ".put(" + puts.group(1)
                                        + ") but room for " + size);
                            }
                        }
                        final var counts = count.matcher(line);
                        while (counts.find()) {
                            if (Integer.parseInt(counts.group(1)) > size) {
                                problems.add(file.getFileName() + ":" + (j + 1) + " " + variable + " read with count "
                                        + counts.group(1) + " but room for " + size);
                            }
                        }
                    }
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }
}
