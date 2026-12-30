package io.github.potjerodekool.tools;

import java.util.Arrays;
import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.io.ParsingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.tools.model.*;
import io.github.potjerodekool.tools.model.Module;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * Reads project.toml and module.toml. A key that is not known, a value of the wrong type and a missing required value are
 * errors ({@link ProjectException}) that name the file and the key, so a typo does not silently build something else.
 */
public final class Parser {

    /** An id of the marketplace, as in the {@code <id>} of plugin.xml: no colon, and nothing that changes a path. */
    private static final java.util.regex.Pattern MARKETPLACE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*");

    /** The prefix of a dependency key that names another module of the workspace instead of an artifact. */
    public static final String MODULE_PREFIX = "module:";

    public static final String DEFAULT_SCOPE = "compile";

    private static final Set<String> SCOPES = Set.of("compile", "runtime", "provided", "test");

    private Parser() {
    }

    public static Project parseProject(final Path path) {
        try {
            final var config = read(path);
            // "security" is read by Nabu Secure (security-core), not here: only its presence is allowed
            checkKeys(path, "", config, Set.of("workspace", "java", "repositories", "dependency-management", "plugins", "plugin-management", "security"));

            final var project = new MutableProject();
            if (config.contains("workspace")) {
                project.modules(parseModules(table(path, "workspace", config.get("workspace")), path));
            }
            if (config.contains("java")) {
                project.jdk(parseJdk(table(path, "java", config.get("java")), path));
            }
            if (config.contains("repositories")) {
                project.repositories(parseRepositories(table(path, "repositories", config.get("repositories")), path));
            }
            if (config.contains("dependency-management")) {
                project.dependencyManagement(parseManagement(table(path, "dependency-management", config.get("dependency-management")), path));
            }
            if (config.contains("plugins")) {
                project.plugins(parsePlugins(table(path, "plugins", config.get("plugins")), path, "plugins", false));
            }
            if (config.contains("plugin-management")) {
                project.pluginManagement(parsePlugins(table(path, "plugin-management", config.get("plugin-management")), path, "plugin-management", true));
            }
            return project;
        } catch (final com.electronwill.nightconfig.core.io.ParsingException e) {
            throw new ProjectException(path, "not valid TOML: " + e.getMessage());
        }
    }

    /** The file as a tree of tables that keeps the order of the keys: the order of the dependencies is the order of the class path. */
    private static Config read(final Path path) {
        final Config config = Config.of(LinkedHashMap::new, TomlFormat.instance());
        try (var reader = Files.newBufferedReader(path)) {
            new TomlParser().parse(reader, config, ParsingMode.REPLACE);
        } catch (final java.nio.file.NoSuchFileException e) {
            throw new ProjectException(path, "does not exist");
        } catch (final IOException e) {
            throw new ProjectException(path, "cannot be read: " + e.getMessage());
        }
        return config;
    }

    private static List<Module> parseModules(final Config value, final Path path) {
        checkKeys(path, "workspace", value, Set.of("members"));
        final var members = strings(path, "workspace.members", value.get("members"));
        if (members == null) {
            throw new ProjectException(path, "workspace.members is required");
        }

        return members.stream()
                .map(moduleName -> parseModule(path.resolveSibling(moduleName + "/module.toml").toAbsolutePath()))
                .toList();
    }

    //Module

    public static Module parseModule(final Path path) {
        try {
            final var config = read(path);
            checkKeys(path, "", config, Set.of("module", "java", "sources", "dependencies", "annotation-processors", "plugins", "native", "dependency-management", "repositories", "antlr", "test", "copy"));

            final var module = new MutableModule();
            module.directory(path.toAbsolutePath().getParent());

            if (!config.contains("module")) {
                throw new ProjectException(path, "the table [module] is required");
            }
            parseModule(table(path, "module", config.get("module")), module, path);

            if (config.contains("java")) {
                module.jdk(parseJdk(table(path, "java", config.get("java")), path));
            }
            if (config.contains("sources")) {
                parseSources(table(path, "sources", config.get("sources")), module, path);
            }
            if (config.contains("dependencies")) {
                parseDependencies(table(path, "dependencies", config.get("dependencies")), module, path);
            }
            if (config.contains("annotation-processors")) {
                parseProcessors(table(path, "annotation-processors", config.get("annotation-processors")), module, path);
            }
            if (config.contains("plugins")) {
                module.plugins(parsePlugins(table(path, "plugins", config.get("plugins")), path, "plugins", false));
            }
            if (config.contains("native")) {
                module.nativeSettings(parseNative(table(path, "native", config.get("native")), path));
            }
            if (config.contains("dependency-management")) {
                module.dependencyManagement(parseManagement(table(path, "dependency-management", config.get("dependency-management")), path));
            }
            if (config.contains("repositories")) {
                module.repositories(parseRepositories(table(path, "repositories", config.get("repositories")), path));
            }
            if (config.contains("copy")) {
                module.copies(parseCopies(config.get("copy"), path));
            }
            if (config.contains("antlr")) {
                module.antlr(parseAntlr(table(path, "antlr", config.get("antlr")), path));
            }
            if (config.contains("test")) {
                final Config test = table(path, "test", config.get("test"));
                checkKeys(path, "test", test, Set.of("jvm-options"));
                final var options = strings(path, "test.jvm-options", test.get("jvm-options"));
                module.testJvmOptions(options != null ? options : List.of());
            }
            return module;
        } catch (final com.electronwill.nightconfig.core.io.ParsingException e) {
            throw new ProjectException(path, "not valid TOML: " + e.getMessage());
        }
    }

    private static List<CopySet> parseCopies(final Object value, final Path path) {
        if (!(value instanceof List<?> list)) {
            throw new ProjectException(path, "copy must be written as [[copy]]");
        }
        return list.stream().map(entry -> {
            final Config copy = table(path, "copy", entry);
            checkKeys(path, "copy", copy, Set.of("from", "into", "include"));
            final var include = strings(path, "copy.include", copy.get("include"));
            return new CopySet(requiredString(path, "copy.from", copy.get("from")), requiredString(path, "copy.into", copy.get("into")),
                    include != null ? include : List.of("**"));
        }).toList();
    }

    private static Antlr parseAntlr(final Config config, final Path path) {
        checkKeys(path, "antlr", config, Set.of("version", "sources", "visitor"));
        final var sources = strings(path, "antlr.sources", config.get("sources"));
        final Object visitor = config.get("visitor");
        if (visitor != null && !(visitor instanceof Boolean)) {
            throw new ProjectException(path, "antlr.visitor must be true or false, not " + describe(visitor));
        }
        return new Antlr(requiredString(path, "antlr.version", config.get("version")),
                sources != null ? sources : List.of("src/main/antlr4"), Boolean.TRUE.equals(visitor));
    }

    private static NativeSettings parseNative(final Config config, final Path path) {
        checkKeys(path, "native", config, Set.of("aot", "exclude", "options", "remove-services"));
        final String aot = optionalString(path, "native.aot", config.get("aot"));
        if (aot != null && !aot.equals("spring")) {
            throw new ProjectException(path, "native.aot must be \"spring\", not \"" + aot + "\"");
        }
        final var exclude = strings(path, "native.exclude", config.get("exclude"));
        final var options = strings(path, "native.options", config.get("options"));
        final var removed = strings(path, "native.remove-services", config.get("remove-services"));
        return new NativeSettings(aot, exclude != null ? exclude : List.of(), options != null ? options : List.of(), removed != null ? removed : List.of());
    }

    private static void parseModule(final Config config, final MutableModule module, final Path path) {
        checkKeys(path, "module", config, Set.of("name", "version", "main"));
        module.name(requiredString(path, "module.name", config.get("name")));
        module.version(requiredString(path, "module.version", config.get("version")));
        module.mainClass(optionalString(path, "module.main", config.get("main")));
    }

    private static void parseSources(final Config config, final MutableModule module, final Path path) {
        checkKeys(path, "sources", config, Set.of("main", "resources", "test", "test-resources"));
        final var main = strings(path, "sources.main", config.get("main"));
        if (main != null) {
            module.sources(main);
        }
        final var resources = strings(path, "sources.resources", config.get("resources"));
        if (resources != null) {
            module.resources(resources);
        }
        final var test = strings(path, "sources.test", config.get("test"));
        if (test != null) {
            module.testSources(test);
        }
        final var testResources = strings(path, "sources.test-resources", config.get("test-resources"));
        if (testResources != null) {
            module.testResources(testResources);
        }
    }

    private static void parseProcessors(final Config config, final MutableModule module, final Path path) {
        final var processors = new ArrayList<Dependency>();
        for (final var entry : config.entrySet()) {
            final String key = entry.getKey();
            final String where = "annotation-processors.\"" + key + "\"";
            final var processorConfig = table(path, where, entry.getValue());
            final var groupAndArtifact = key.split(":");
            if (groupAndArtifact.length != 2 || groupAndArtifact[0].isBlank() || groupAndArtifact[1].isBlank()) {
                throw new ProjectException(path, where + ": expected \"groupId:artifactId\"");
            }
            checkKeys(path, where, processorConfig, Set.of("version"));
            processors.add(new MutableDependency(groupAndArtifact[0], groupAndArtifact[1],
                    optionalString(path, where + ".version", processorConfig.get("version")), DEFAULT_SCOPE));
        }
        module.annotationProcessors(processors);
    }

    /**
     * {@code "groupId:artifactId" = { version = "...", enabled = false }}. In {@code [plugin-management]} a version is required and
     * {@code enabled} is not allowed: it only says which version a module gets.
     */
    private static List<PluginDeclaration> parsePlugins(final Config config, final Path path, final String table, final boolean management) {
        final var plugins = new ArrayList<PluginDeclaration>();
        for (final var entry : config.entrySet()) {
            final String key = entry.getKey();
            final String where = table + ".\"" + key + "\"";
            final var pluginConfig = table(path, where, entry.getValue());
            final var groupAndArtifact = key.split(":", -1);
            final boolean marketplace = groupAndArtifact.length == 1 && MARKETPLACE_ID.matcher(key).matches();
            if (!marketplace && (groupAndArtifact.length != 2 || groupAndArtifact[0].isBlank() || groupAndArtifact[1].isBlank())) {
                throw new ProjectException(path, where + ": expected \"groupId:artifactId\" or a marketplace id");
            }
            checkKeys(path, where, pluginConfig, management ? Set.of("version") : Set.of("version", "enabled"));
            final String version = optionalString(path, where + ".version", pluginConfig.get("version"));
            if (management && version == null) {
                throw new ProjectException(path, where + ": a version is required in [plugin-management]");
            }
            final Object enabled = pluginConfig.get("enabled");
            if (enabled != null && !(enabled instanceof Boolean)) {
                throw new ProjectException(path, where + ".enabled: expected true or false");
            }
            plugins.add(new PluginDeclaration(marketplace ? null : groupAndArtifact[0], marketplace ? key : groupAndArtifact[1], version, enabled == null || (Boolean) enabled));
        }
        return List.copyOf(plugins);
    }

    private static void parseDependencies(final Config config, final MutableModule module, final Path path) {
        final var artifacts = new ArrayList<Dependency>();
        final var modules = new ArrayList<String>();
        final var provided = new ArrayList<String>();
        final var test = new ArrayList<String>();

        for (final var entry : config.entrySet()) {
            final String key = entry.getKey();
            final String where = "dependencies.\"" + key + "\"";
            final var dependencyConfig = table(path, where, entry.getValue());

            if (key.startsWith(MODULE_PREFIX)) {
                checkKeys(path, where, dependencyConfig, Set.of("scope"));
                final String name = key.substring(MODULE_PREFIX.length());
                if (name.isBlank()) {
                    throw new ProjectException(path, where + ": the name of the module is missing");
                }
                final String scope = optionalString(path, where + ".scope", dependencyConfig.get("scope"));
                if (scope == null || scope.equals(DEFAULT_SCOPE)) {
                    modules.add(name);
                } else if (scope.equals("provided")) {
                    modules.add(name);
                    provided.add(name);
                } else if (scope.equals("test")) {
                    test.add(name);
                } else {
                    throw new ProjectException(path, where + ".scope: a module is compile, provided or test, not \"" + scope + "\"");
                }
                continue;
            }

            final var groupAndArtifact = key.split(":");
            if (groupAndArtifact.length < 2 || groupAndArtifact.length > 3 || Arrays.stream(groupAndArtifact).anyMatch(String::isBlank)) {
                throw new ProjectException(path, where + ": expected \"groupId:artifactId\", \"groupId:artifactId:classifier\" or \""
                        + MODULE_PREFIX + "name\"");
            }
            checkKeys(path, where, dependencyConfig, Set.of("version", "scope"));
            // no version: the dependency management of the module (or the project) has to give one; the build says so when it does not
            final String version = optionalString(path, where + ".version", dependencyConfig.get("version"));
            final String scope = optionalString(path, where + ".scope", dependencyConfig.get("scope"));
            if (scope != null && !SCOPES.contains(scope)) {
                throw new ProjectException(path, where + ".scope: \"" + scope + "\" is not one of " + new java.util.TreeSet<>(SCOPES));
            }
            artifacts.add(new MutableDependency(
                    groupAndArtifact[0],
                    groupAndArtifact[1],
                    version,
                    scope != null ? scope : DEFAULT_SCOPE,
                    groupAndArtifact.length == 3 ? groupAndArtifact[2] : null
            ));
        }
        module.dependencies(artifacts);
        module.moduleDependencies(modules);
        module.providedModuleDependencies(List.copyOf(provided));
        module.testModuleDependencies(List.copyOf(test));
    }

    private static DependencyManagement parseManagement(final Config config, final Path path) {
        final List<String> imports = new ArrayList<>();
        final List<ManagedDependency> dependencies = new ArrayList<>();
        for (final var entry : config.entrySet()) {
            final String key = entry.getKey();
            if (key.equals("import")) {
                for (final String bom : strings(path, "dependency-management.import", entry.getValue())) {
                    final String[] p = bom.split(":");
                    if (p.length != 3 || p[0].isBlank() || p[1].isBlank() || p[2].isBlank()) {
                        throw new ProjectException(path, "dependency-management.import: expected \"groupId:artifactId:version\", not \"" + bom + "\"");
                    }
                    imports.add(bom);
                }
                continue;
            }
            final String where = "dependency-management.\"" + key + "\"";
            final String[] groupAndArtifact = key.split(":");
            if (groupAndArtifact.length != 2 || groupAndArtifact[0].isBlank() || groupAndArtifact[1].isBlank()) {
                throw new ProjectException(path, where + ": expected \"groupId:artifactId\" (or the key import)");
            }
            final Config dependencyConfig = table(path, where, entry.getValue());
            checkKeys(path, where, dependencyConfig, Set.of("version", "scope"));
            final String scope = optionalString(path, where + ".scope", dependencyConfig.get("scope"));
            if (scope != null && !SCOPES.contains(scope)) {
                throw new ProjectException(path, where + ".scope: \"" + scope + "\" is not one of " + new java.util.TreeSet<>(SCOPES));
            }
            dependencies.add(new ManagedDependency(groupAndArtifact[0], groupAndArtifact[1],
                    requiredString(path, where + ".version", dependencyConfig.get("version")), scope));
        }
        return new DependencyManagement(List.copyOf(imports), List.copyOf(dependencies));
    }

    static JDK parseJdk(final Config value, final Path path) {
        checkKeys(path, "java", value, Set.of("preferred-distribution", "min", "max", "recommended"));
        final var preferredDistribution = optionalString(path, "java.preferred-distribution", value.get("preferred-distribution"));
        final Integer minimalVersion = optionalInt(path, "java.min", value.get("min"));
        if (minimalVersion == null) {
            throw new ProjectException(path, "java.min is required");
        }
        final Integer maximalVersion = optionalInt(path, "java.max", value.get("max"));
        final Integer recommendedVersion = optionalInt(path, "java.recommended", value.get("recommended"));

        if (maximalVersion != null && maximalVersion < minimalVersion) {
            throw new ProjectException(path, "java.max (" + maximalVersion + ") is lower than java.min (" + minimalVersion + ")");
        }
        return new JDK(preferredDistribution, minimalVersion, maximalVersion, recommendedVersion);
    }

    static List<Repository> parseRepositories(final Config config, final Path path) {
        return config.entrySet().stream().map(entry -> {
            final var name = entry.getKey();
            final var url = requiredString(path, "repositories." + name, entry.getValue());
            return new Repository(name, url);
        }).toList();
    }

    // Reading values

    private static void checkKeys(final Path path, final String table, final Config config, final Set<String> allowed) {
        for (final var entry : config.entrySet()) {
            if (!allowed.contains(entry.getKey())) {
                final String where = table.isEmpty() ? entry.getKey() : table + "." + entry.getKey();
                throw new ProjectException(path, "unknown key " + where
                        + (allowed.isEmpty() ? " (nothing is allowed here)" : " (allowed here: " + new java.util.TreeSet<>(allowed) + ")"));
            }
        }
    }

    private static Config table(final Path path, final String where, final Object value) {
        if (value instanceof Config config) {
            return config;
        }
        throw new ProjectException(path, where + " must be a table, not " + describe(value));
    }

    private static String requiredString(final Path path, final String where, final Object value) {
        final String result = optionalString(path, where, value);
        if (result == null) {
            throw new ProjectException(path, where + " is required");
        }
        return result;
    }

    private static String optionalString(final Path path, final String where, final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        throw new ProjectException(path, where + " must be a non-empty string, not " + describe(value));
    }

    private static Integer optionalInt(final Path path, final String where, final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Integer || value instanceof Long) {
            return ((Number) value).intValue();
        }
        throw new ProjectException(path, where + " must be a whole number, not " + describe(value));
    }

    private static List<String> strings(final Path path, final String where, final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            final var result = new ArrayList<String>();
            for (final Object item : list) {
                if (!(item instanceof String string) || string.isBlank()) {
                    throw new ProjectException(path, where + " must be a list of non-empty strings, found " + describe(item));
                }
                result.add(string);
            }
            return List.copyOf(result);
        }
        throw new ProjectException(path, where + " must be a list of strings, not " + describe(value));
    }

    private static String describe(final Object value) {
        return value == null ? "nothing" : value instanceof String s ? "\"" + s + "\"" : value.getClass().getSimpleName().toLowerCase() + " " + value;
    }
}
