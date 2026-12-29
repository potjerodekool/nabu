package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The line tables of a macOS executable. Apple's linker leaves the DWARF in the object files, where the runtime cannot
 * read it for the line numbers and the inlined frames of a stack trace. The executable is linked with empty sections for
 * it, {@code dsymutil} collects the DWARF with the addresses of that executable, and a second link fills the sections.
 * Both links have the same sections, so that the header has the same size and the code the same addresses.
 */
final class MacLineTables {

    /** The segment of the sections; the runtime reads them by this name (nabu_runtime.c). */
    static final String SEGMENT = "__NABU";

    private static final List<String> SECTIONS = List.of(
            "__debug_line", "__debug_info", "__debug_abbrev", "__debug_ranges", "__debug_str");

    private MacLineTables() {
    }

    /** Creates the empty sections in {@code work} and gives the arguments that put them into the executable. */
    static List<String> sectionArguments(final Path work) throws IOException {
        final List<String> arguments = new ArrayList<>();
        for (final String section : SECTIONS) {
            final Path content = work.resolve(section);
            Files.write(content, new byte[0]);
            arguments.addAll(List.of("-Xlinker", "-sectcreate", "-Xlinker", SEGMENT,
                    "-Xlinker", section, "-Xlinker", content.toString()));
        }
        return arguments;
    }

    /**
     * Writes the DWARF of the linked executable into the files of {@link #sectionArguments}.
     *
     * @param objectDirectory the directory the debug map names its object files relative to, or null when the names are
     *                        absolute
     * @return false when the executable has no DWARF, so that a second link has nothing to add
     */
    static boolean collect(final Path executable,
                           final Path objectDirectory,
                           final Path work) throws IOException, InterruptedException {
        final Path bundle = work.resolve("lines.dSYM");
        final List<String> command = new ArrayList<>(List.of("dsymutil", "-o", bundle.toString()));
        if (objectDirectory != null) {
            command.add("--oso-prepend-path=" + objectDirectory);
        }
        command.add(executable.toAbsolutePath().toString());
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        final String output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) {
            throw new IOException("dsymutil failed: " + output);
        }
        final Path dwarf = bundle.resolve("Contents/Resources/DWARF").resolve(executable.getFileName().toString());
        if (!Files.isRegularFile(dwarf)) {
            return false;
        }
        final ByteBuffer file = ByteBuffer.wrap(Files.readAllBytes(dwarf)).order(ByteOrder.LITTLE_ENDIAN);
        final var sections = sections(file);
        for (final var section : sections.entrySet()) {
            Files.write(work.resolve(section.getKey()), section.getValue());
        }
        return !sections.isEmpty();
    }

    /** The DWARF sections of a 64-bit Mach-O file that the runtime reads, in a fixed order. */
    static java.util.Map<String, byte[]> sections(final ByteBuffer file) {
        final var found = new java.util.TreeMap<String, byte[]>();
        if (file.limit() < 32 || file.getInt(0) != 0xfeedfacf) {
            return found;
        }
        final int commands = file.getInt(16);
        int command = 32;
        for (int i = 0; i < commands; i++) {
            if (file.getInt(command) == 0x19) { // LC_SEGMENT_64
                final int count = file.getInt(command + 64);
                for (int s = 0; s < count; s++) {
                    final int section = command + 72 + s * 80;
                    final String name = name(file, section);
                    final int size = (int) file.getLong(section + 40);
                    if (SECTIONS.contains(name) && size > 0) {
                        final byte[] content = new byte[size];
                        file.get(file.getInt(section + 48), content);
                        found.put(name, content);
                    }
                }
            }
            command += file.getInt(command + 4);
        }
        return found;
    }

    private static String name(final ByteBuffer file, final int offset) {
        final byte[] bytes = new byte[16];
        file.get(offset, bytes);
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            length++;
        }
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }

    static void delete(final Path directory) {
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (final IOException ignored) {
            // a temporary directory that stays behind does no harm
        }
    }
}
