package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.lang.model.element.Element;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.tools.CompilerContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The {@code lombok.config} files that apply to a source file: the one in its directory and in the directories above
 * it, up to the first one with {@code config.stopBubbling = true}; a nearer file wins. Supported lines are
 * {@code key = value}, {@code key += value}, {@code key -= value}, {@code clear key} and comments.
 *
 * <p>The configuration of a class is found by the name of its top-level class: it is registered when the file is parsed
 * ({@link LombokTrees#apply}).
 */
public final class LombokConfig {

    public static final LombokConfig EMPTY = new LombokConfig(Map.of());

    private static final Map<Path, LombokConfig> CACHE = new ConcurrentHashMap<>();

    private final Map<String, List<String>> values;

    private LombokConfig(final Map<String, List<String>> values) {
        this.values = values;
    }

    /** The first value of the key, or null. */
    public String get(final String key) {
        final var list = values.get(key);
        return list == null || list.isEmpty() ? null : list.getFirst();
    }

    public List<String> list(final String key) {
        return values.getOrDefault(key, List.of());
    }

    public boolean bool(final String key, final boolean fallback) {
        final var value = get(key);
        return value == null ? fallback : Boolean.parseBoolean(value);
    }

    /** The configuration for a source file (found from the directory of the file upwards). */
    public static LombokConfig forFile(final String fileName) {
        if (fileName == null) {
            return EMPTY;
        }
        try {
            final var directory = Path.of(fileName).toAbsolutePath().getParent();
            return directory == null ? EMPTY : forDirectory(directory);
        } catch (final RuntimeException e) {
            return EMPTY;
        }
    }

    private static LombokConfig forDirectory(final Path directory) {
        final var cached = CACHE.get(directory);
        if (cached != null) {
            return cached;
        }
        final var file = directory.resolve("lombok.config");
        LombokConfig result;
        if (Files.isRegularFile(file)) {
            final var own = parse(file);
            final boolean stop = "true".equalsIgnoreCase(own.getOrDefault("config.stopBubbling", List.of("false")).getFirst());
            final var parent = directory.getParent();
            final var merged = new HashMap<String, List<String>>();
            if (!stop && parent != null) {
                forDirectory(parent).values.forEach((key, list) -> merged.put(key, new ArrayList<>(list)));
            }
            apply(own, merged);
            result = new LombokConfig(merged);
        } else {
            final var parent = directory.getParent();
            result = parent == null ? EMPTY : forDirectory(parent);
        }
        CACHE.put(directory, result);
        return result;
    }

    /** The lines of a file as operations, in order: the value list per key, with {@code +=} and {@code -=} as markers. */
    private static Map<String, List<String>> parse(final Path file) {
        final var operations = new java.util.LinkedHashMap<String, List<String>>();
        try {
            for (var line : Files.readAllLines(file)) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("clear ")) {
                    operations.computeIfAbsent(line.substring(6).strip(), k -> new ArrayList<>()).add("\u0000clear");
                    continue;
                }
                final var plus = line.indexOf("+=");
                final var minus = line.indexOf("-=");
                final var equals = line.indexOf('=');
                if (equals < 0) {
                    continue;
                }
                if (plus > 0 && plus < equals) {
                    operations.computeIfAbsent(line.substring(0, plus).strip(), k -> new ArrayList<>())
                            .add("\u0000add" + line.substring(plus + 2).strip());
                } else if (minus > 0 && minus < equals) {
                    operations.computeIfAbsent(line.substring(0, minus).strip(), k -> new ArrayList<>())
                            .add("\u0000remove" + line.substring(minus + 2).strip());
                } else {
                    operations.computeIfAbsent(line.substring(0, equals).strip(), k -> new ArrayList<>())
                            .add("\u0000set" + line.substring(equals + 1).strip());
                }
            }
        } catch (final IOException ignored) {
            // an unreadable file counts as empty
        }
        return operations;
    }

    private static void apply(final Map<String, List<String>> operations,
                              final Map<String, List<String>> into) {
        operations.forEach((key, list) -> {
            for (final var operation : list) {
                if (operation.startsWith("\u0000clear")) {
                    into.remove(key);
                } else if (operation.startsWith("\u0000set")) {
                    into.put(key, new ArrayList<>(List.of(operation.substring(4))));
                } else if (operation.startsWith("\u0000add")) {
                    into.computeIfAbsent(key, k -> new ArrayList<>()).add(operation.substring(4));
                } else if (operation.startsWith("\u0000remove")) {
                    final var existing = into.get(key);
                    if (existing != null) {
                        existing.remove(operation.substring(7));
                    }
                }
            }
        });
    }

    // --- the configuration per class

    private static final String ATTRIBUTE = "lombok.config";

    /** Remembers the configuration of a top-level class (by its qualified name). */
    static void register(final CompilerContext context,
                         final String qualifiedName,
                         final LombokConfig config) {
        if (config == EMPTY || !(context instanceof CompilerContextImpl impl)) {
            return;
        }
        var map = impl.get(Registry.class);
        if (map == null) {
            map = new Registry();
            impl.put(Registry.class, map);
        }
        map.configs.put(qualifiedName, config);
    }

    /** The configuration of the class (of its top-level class); empty when there is none. */
    public static LombokConfig of(final CompilerContext context,
                                  final Element element) {
        if (!(context instanceof CompilerContextImpl impl)) {
            return EMPTY;
        }
        final var registry = impl.get(Registry.class);
        if (registry == null) {
            return EMPTY;
        }
        Element current = element;
        String name = null;
        while (current != null && current.getKind() != ElementKind.PACKAGE && current.getKind() != ElementKind.MODULE) {
            if (current instanceof ClassSymbol clazz) {
                name = clazz.getQualifiedName();
            }
            current = current.getEnclosingElement();
        }
        if (name == null) {
            return EMPTY;
        }
        final var dollar = name.indexOf('$');
        return registry.configs.getOrDefault(dollar < 0 ? name : name.substring(0, dollar), EMPTY);
    }

    private static final class Registry {
        final Map<String, LombokConfig> configs = new ConcurrentHashMap<>();
    }
}
