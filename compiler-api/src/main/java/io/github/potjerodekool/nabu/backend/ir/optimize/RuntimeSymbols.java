package io.github.potjerodekool.nabu.backend.ir.optimize;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * De JDK-symbolen ({@code pkg.Owner_member}) die de C-runtime zelf levert,
 * afgelezen uit de gebundelde runtime-bronnen. Elke string-literal met de
 * vorm van zo'n symbool telt mee: te ruim is hier veilig (een symbool blijft
 * dan extern en een ontbrekende definitie komt bij het linken boven water),
 * te krap zou een stub naast de C-definitie zetten.
 */
public final class RuntimeSymbols {

    private static final Pattern SYMBOL =
            Pattern.compile("\"([A-Za-z_\\[][\\w.$\\[;]*\\.[\\w.$\\[;]*_[\\w$<>]+(?:\\.m)?)\"");

    /**
     * {@code JCL_FS("name")} in jcl_lite.c: a file-system native, bound as
     * {@code java.io.WinNTFileSystem_name} or {@code java.io.UnixFileSystem_name}
     * depending on the platform.
     */
    private static final Pattern FILE_SYSTEM_SYMBOL = Pattern.compile("JCL_FS\\(\"([\\w$]+)\"\\)");

    /**
     * {@code JCL_FDI("name")}: a native of the dispatcher of {@code FileChannel}, bound as
     * {@code sun.nio.ch.FileDispatcherImpl_name} (Windows) or {@code sun.nio.ch.UnixFileDispatcherImpl_name}.
     */
    private static final Pattern FILE_DISPATCHER_SYMBOL = Pattern.compile("JCL_FDI\\(\"([\\w$]+)\"\\)");

    private static final String[] SOURCES = {"jcl_lite.c", "nabu_runtime.c"};

    private RuntimeSymbols() {
    }

    /** A prefix of symbol names, {@code #define JCL_X "pkg.Owner_"}. */
    private static final Pattern PREFIX = Pattern.compile("#define (JCL_[A-Z_]+) \"([\\w.$]+_)\"");

    /** A symbol written as such a prefix and a member: {@code JCL_X "member"}. */
    private static final Pattern PREFIXED = Pattern.compile("(JCL_[A-Z_]+) \"([\\w$]+)\"");

    /** A macro that makes a symbol of a member, {@code #define JCL_X(n) "pkg.Owner_" n}. */
    private static final Pattern MACRO = Pattern.compile("#define (JCL_[A-Z_]+)\\((\\w+)\\) \"([\\w.$]+_)\" \\2\\b");

    /**
     * The symbols of the C runtime that are written as a macro and a member. {@link #load()} does not see them: their
     * functions get a stub that the linker replaces, so this is for saying what has no implementation.
     */
    public static Set<String> definedThroughMacros() {
        final Set<String> symbols = new HashSet<>();
        for (final String source : SOURCES) {
            try (var in = open("nabu/runtime/" + source)) {
                if (in == null) {
                    continue;
                }
                final String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                final java.util.Map<String, String> prefixes = new java.util.HashMap<>();
                final Matcher prefix = PREFIX.matcher(text);
                while (prefix.find()) {
                    prefixes.put(prefix.group(1), prefix.group(2));
                }
                final Matcher prefixed = PREFIXED.matcher(text);
                while (prefixed.find()) {
                    final String start = prefixes.get(prefixed.group(1));
                    if (start != null) {
                        symbols.add(start + prefixed.group(2));
                    }
                }
                // the same with a macro that takes the member: #define JCL_X(n) "pkg.Owner_" n, used as JCL_X("member")
                final Matcher macro = MACRO.matcher(text);
                while (macro.find()) {
                    final Matcher used = Pattern.compile(Pattern.quote(macro.group(1)) + "\\(\"([\\w$]+)\"\\)").matcher(text);
                    while (used.find()) {
                        symbols.add(macro.group(3) + used.group(1));
                    }
                }
            } catch (final IOException e) {
                // nothing to read off
            }
        }
        return symbols;
    }

    public static Set<String> load() {
        final Set<String> symbols = new HashSet<>();
        for (final String source : SOURCES) {
            try (var in = open("nabu/runtime/" + source)) {
                if (in == null) {
                    continue;
                }
                final String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                final Matcher matcher = SYMBOL.matcher(text);
                while (matcher.find()) {
                    symbols.add(matcher.group(1));
                }
                final Matcher fileSystem = FILE_SYSTEM_SYMBOL.matcher(text);
                while (fileSystem.find()) {
                    symbols.add("java.io.WinNTFileSystem_" + fileSystem.group(1));
                    symbols.add("java.io.UnixFileSystem_" + fileSystem.group(1));
                }
                final Matcher dispatcher = FILE_DISPATCHER_SYMBOL.matcher(text);
                while (dispatcher.find()) {
                    symbols.add("sun.nio.ch.FileDispatcherImpl_" + dispatcher.group(1));
                    symbols.add("sun.nio.ch.UnixFileDispatcherImpl_" + dispatcher.group(1));
                }
            } catch (final IOException e) {
                // Zonder de bron is er niets af te lezen; de linker meldt
                // dan zelf wat er dubbel of afwezig is.
            }
        }
        return symbols;
    }

    /**
     * Registers a class loader that can see the bundled runtime sources. They are resources of the native backend,
     * which is not in the class loader of this class when it is loaded as a plugin (as the Maven plugin does).
     */
    public static void registerLoader(final ClassLoader loader) {
        if (loader != null) {
            LOADERS.add(loader);
        }
    }

    private static final java.util.Set<ClassLoader> LOADERS = new java.util.concurrent.CopyOnWriteArraySet<>();

    private static java.io.InputStream open(final String resource) {
        final java.util.List<ClassLoader> loaders = new java.util.ArrayList<>();
        loaders.add(RuntimeSymbols.class.getClassLoader());
        loaders.addAll(LOADERS);
        for (final ClassLoader loader : loaders) {
            if (loader == null) {
                continue;
            }
            final var in = loader.getResourceAsStream(resource);
            if (in != null) {
                return in;
            }
        }
        return null;
    }
}
