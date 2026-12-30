package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.CompileOptions;
import org.bytedeco.javacpp.IntPointer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.bytedeco.llvm.global.LLVM.LLVMGetVersion;

/**
 * What an executable was built with: {@code <name>.build.json} next to it ({@code nabu-native-build/1}), with the hash of the executable, so that whoever
 * reads it can tell that it is about that file. The provenance of Nabu Secure takes it over. It is published with the provenance, so it holds no paths and
 * no environment variables other than {@code SOURCE_DATE_EPOCH}.
 */
public final class BuildRecord {

    static final String FORMAT = "nabu-native-build/1";

    /** The system properties that change what is built. Only these are recorded: another property may hold anything. */
    private static final List<String> PROPERTIES = List.of("nabu.locales", "nabu.alignBranches", "nabu.atomicArrays", "nabu.clinit.ownSkip", "nabu.deadFields",
            "nabu.devirt", "nabu.framePointers", "nabu.gc.cardMarking", "nabu.gc.debugAlloc", "nabu.gc.nursery", "nabu.gc.vendored", "nabu.inlineInfo",
            "nabu.interpreter", "nabu.itable.shareSlots", "nabu.link.bindNow", "nabu.link.lld", "nabu.link.pie", "nabu.link.static", "nabu.link.staticGc",
            "nabu.link.staticLibgcc", "nabu.llvm.codegenThreads", "nabu.llvm.discardNames", "nabu.llvm.partitions", "nabu.npeSites", "nabu.optimizeClosure",
            "nabu.pgo", "nabu.pgo.cold", "nabu.pgo.coldOptnone", "nabu.pgo.pipeline", "nabu.reflection.allSignatures", "nabu.runtime.opt",
            "nabu.safepointEveryCall", "nabu.tbaa");

    private static final Pattern GC_VERSION = Pattern.compile("#define GC_(?:TMP_)?VERSION_(MAJOR|MINOR|MICRO) (\\d+)");

    private BuildRecord() {
    }

    static Path file(final Path executable) {
        final var name = executable.getFileName().toString();
        return executable.resolveSibling((name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name) + ".build.json");
    }

    /**
     * Takes the record of {@code built} along to {@code executable}, a copy of it that may have been changed since (stripped): the record gets the hash of that
     * file. Without a record of {@code built} there is none for the copy either.
     */
    public static void carry(final Path built, final Path executable) throws IOException {
        final var from = file(built);
        if (!Files.isRegularFile(from)) {
            Files.deleteIfExists(file(executable));
            return;
        }
        Files.writeString(file(executable), Files.readString(from, StandardCharsets.UTF_8).replace(sha256(built), sha256(executable)), StandardCharsets.UTF_8);
    }

    /** Writes the record; a build does not fail when it cannot be made. */
    static void write(final Path executable, final String triple, final CompileOptions options, final List<String> linkCommand) {
        try {
            final var root = new LinkedHashMap<String, Object>();
            root.put("format", FORMAT);
            root.put("executableSha256", sha256(executable));
            root.put("target", triple);
            root.put("optLevel", String.valueOf(options.optLevel()));
            root.put("debugInfo", options.debugInfo());
            root.put("gc", String.valueOf(options.gcStrategy()));
            root.put("SOURCE_DATE_EPOCH", System.getenv().getOrDefault("SOURCE_DATE_EPOCH", "not set"));
            root.put("properties", properties());
            root.put("tools", tools(options.gcStrategy(), linkCommand));
            Files.writeString(file(executable), json(root) + "\n", StandardCharsets.UTF_8);
        } catch (final IOException | RuntimeException e) {
            System.err.println("[NativeLLVMBackend] could not record what " + executable.getFileName() + " was built with: " + e.getMessage());
        }
    }

    /** The properties of {@link #PROPERTIES} that are set; of a path only the file name, and of a profile also its hash. */
    static Map<String, Object> properties() throws IOException {
        final var result = new TreeMap<String, Object>();
        final var names = new ArrayList<>(PROPERTIES);
        System.getProperties().stringPropertyNames().stream().filter(n -> n.startsWith("nabu.opt.")).forEach(names::add);
        for (final var name : names) {
            final var value = System.getProperty(name);
            if (value == null) {
                continue;
            }
            final var path = value.contains("/") || value.contains("\\");
            var recorded = path ? value.substring(Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\')) + 1) : value;
            if (name.equals("nabu.pgo") && !value.equals("instrument") && !value.isBlank() && Files.isRegularFile(Path.of(value))) {
                recorded += " sha256 " + sha256(Path.of(value));
            }
            result.put(name, recorded);
        }
        return result;
    }

    /** The JDK that compiled: its classes are part of the executable, so another update of it can give other bytes. */
    static String jdk() {
        return System.getProperty("java.version", "unknown") + " (" + System.getProperty("java.vendor", "unknown") + ")";
    }

    private static Map<String, Object> tools(final CompileOptions.GcStrategy gc, final List<String> linkCommand) {
        final var tools = new LinkedHashMap<String, Object>();
        tools.put("jdk", jdk());
        try (var major = new IntPointer(1); var minor = new IntPointer(1); var patch = new IntPointer(1)) {
            LLVMGetVersion(major, minor, patch);
            tools.put("llvm", major.get() + "." + minor.get() + "." + patch.get());
        }
        final var compiler = linkCommand.getFirst();
        tools.put("compiler", firstLine(run(List.of(compiler, "--version"), "")));
        final var lld = linkCommand.contains("-fuse-ld=lld") ? Linker.findLld() : null;
        var linker = lld == null ? null : lld.toString();
        if (linker == null) {
            linker = firstLine(run(List.of(compiler, "-print-prog-name=ld"), ""));
        }
        tools.put("linker", "unknown".equals(linker) ? linker : firstLine(run(List.of(linker, "--version"), "")));
        if (gc == CompileOptions.GcStrategy.BOEHM) {
            final var command = new ArrayList<String>();
            command.add(compiler);
            linkCommand.stream().filter(a -> a.startsWith("-I")).forEach(command::add);
            command.addAll(List.of("-dM", "-E", "-x", "c", "-"));
            tools.put("libgc", gcVersion(run(command, "#include <gc.h>\n")));
        }
        return tools;
    }

    /** The version in the macros of the headers of the collector, or unknown. */
    static String gcVersion(final String macros) {
        final var parts = new TreeMap<String, String>();
        final var matcher = GC_VERSION.matcher(macros);
        while (matcher.find()) {
            parts.put(matcher.group(1), matcher.group(2));
        }
        return parts.size() == 3 ? parts.get("MAJOR") + "." + parts.get("MINOR") + "." + parts.get("MICRO") : "unknown";
    }

    private static String firstLine(final String output) {
        return output.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("unknown");
    }

    /** The output of a command that ends with 0, else nothing. */
    private static String run(final List<String> command, final String input) {
        try {
            final var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (OutputStream in = process.getOutputStream()) {
                in.write(input.getBytes(StandardCharsets.UTF_8));
            }
            final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0 ? output : "";
        } catch (final IOException e) {
            return "";
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static String sha256(final Path file) throws IOException {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String json(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream().map(e -> json(String.valueOf(e.getKey())) + ": " + json(e.getValue()))
                    .collect(java.util.stream.Collectors.joining(", ", "{", "}"));
        }
        if (value instanceof Boolean) {
            return value.toString();
        }
        final var out = new StringBuilder("\"");
        for (final char c : String.valueOf(value).toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
