package io.github.potjerodekool.nabu.compiler.extension;

import io.github.potjerodekool.nabu.lang.spi.SourceParser;
import io.github.potjerodekool.nabu.log.LogLevel;
import io.github.potjerodekool.nabu.log.Logger;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.FileObject;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The plugins of a compilation, from three places, in this order:
 * <ol>
 *     <li>the plugin path of the compilation ({@code --plugin-path}): what the project declares. Every jar in it with a {@code plugin.xml}
 *     is a plugin, the others are its libraries; they share one class loader, as the processors of the processor path do;</li>
 *     <li>the class path of Nabu itself (the compiler, the Nabu language, the Java backend);</li>
 *     <li>{@code ~/.nabu/plugins}: what Nabu installs for the user (the native backend), one class loader per jar.</li>
 * </ol>
 * A plugin id that was already loaded from an earlier place is skipped, so the version that the project declares wins.
 * <p>
 * A plugin of the plugin path that cannot be loaded is an error of the compilation ({@link #getErrors()}): the project asked for it. One in
 * {@code ~/.nabu/plugins} is a warning, and the other plugins are loaded.
 */
public class PluginRegistry {

    private final Logger logger = Logger.getLogger(PluginRegistry.class.getName());
    private final ExtensionManager extensionManager = new ExtensionManager(this);
    private final LanguageParserManager languageParserManager = new LanguageParserManager(this);
    private final LanguageSupportManager languageSupportManager = new LanguageSupportManager(this);
    private final Path userPluginsDirectory;
    private final Map<String, String> loadedPlugins = new LinkedHashMap<>();
    private final List<String> errors = new ArrayList<>();

    /**
     * The class loaders of the plugin jars, kept for the life of the JVM. The generated ANTLR parsers of a plugin
     * (for example the Nabu language) keep their DFA in a static field, built lazily and slowly: a new class loader per
     * compilation made every compilation in a long living JVM (mvnd, the daemon, an IDE) start with a cold parser.
     * A jar that changes (path, modification time or size) gets a new loader.
     */
    private static final Map<PluginLoaderKey, PluginClassLoader> PLUGIN_CLASS_LOADERS = new ConcurrentHashMap<>();

    private record JarStamp(Path jarFile, long lastModified, long size) {

        static JarStamp of(final Path jarFile) throws IOException {
            return new JarStamp(jarFile.toAbsolutePath().normalize(), Files.getLastModifiedTime(jarFile).toMillis(), Files.size(jarFile));
        }
    }

    private record PluginLoaderKey(List<JarStamp> jars, ClassLoader parent) {
    }

    public PluginRegistry() {
        this(userPluginsDirectory());
    }

    /**
     * @param userPluginsDirectory the plugins of the user, null for none
     */
    PluginRegistry(final Path userPluginsDirectory) {
        this.userPluginsDirectory = userPluginsDirectory;
    }

    private static Path userPluginsDirectory() {
        final var userHome = System.getProperty("user.home");
        return userHome != null ? Paths.get(userHome, ".nabu", "plugins") : null;
    }

    public void registerPlugins(final CompilerContext compilerContext) {
        languageParserManager.init(compilerContext);
        languageSupportManager.init(compilerContext);
        this.extensionManager.init(compilerContext);

        final var pluginPath = compilerContext.getCompilerOptions()
                .getOption(CompilerOption.PLUGIN_PATH)
                .map(PluginRegistry::splitPath)
                .orElse(List.of());
        loadPlugins(pluginPath);
    }

    static List<Path> splitPath(final String path) {
        return Arrays.stream(path.split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !entry.isBlank())
                .map(Path::of)
                .toList();
    }

    /** Loads the plugins of the plugin path, of the class path and of the user directory, in that order. */
    void loadPlugins(final List<Path> pluginPath) {
        loadPluginsFromPluginPath(pluginPath);
        loadPluginsFromClassPath();
        loadPluginsFromUserDirectory();
    }

    /**
     * The problems with the plugins of the plugin path: a jar that does not exist or cannot be read, a plugin.xml that is wrong. The
     * compilation stops when there is one.
     */
    public List<String> getErrors() {
        return List.copyOf(errors);
    }

    /** The ids of the plugins that were loaded, with where each came from. */
    public Map<String, String> getLoadedPlugins() {
        return Collections.unmodifiableMap(loadedPlugins);
    }

    private void loadPluginsFromPluginPath(final List<Path> pluginPath) {
        if (pluginPath.isEmpty()) {
            return;
        }
        final var jars = new ArrayList<Path>();
        for (final var entry : pluginPath) {
            if (Files.isRegularFile(entry)) {
                jars.add(entry);
            } else {
                errors.add("plugin path: " + entry + " is not a file");
            }
        }
        final var descriptors = new LinkedHashMap<Path, PluginDescriptor>();
        for (final var jar : jars) {
            try {
                readDescriptor(jar).ifPresent(descriptor -> descriptors.put(jar, descriptor));
            } catch (final PluginException e) {
                errors.add(e.getMessage());
            }
        }
        if (descriptors.isEmpty()) {
            if (!jars.isEmpty() && errors.isEmpty()) {
                errors.add("plugin path: none of " + jars + " has a plugin.xml");
            }
            return;
        }
        final ClassLoader loader;
        try {
            loader = pluginClassLoader(jars);
        } catch (final IOException e) {
            errors.add("plugin path: " + e);
            return;
        }
        descriptors.forEach((jar, descriptor) -> register(descriptor, loader, jar.toString()));
    }

    private void loadPluginsFromClassPath() {
        final var loader = getClass().getClassLoader();
        final Enumeration<URL> resources;
        try {
            resources = loader.getResources("plugin.xml");
        } catch (final IOException e) {
            logger.log(LogLevel.ERROR, "Failed to load plugins from the class path: " + e);
            return;
        }
        resources.asIterator().forEachRemaining(url -> {
            try (var in = url.openStream()) {
                register(PluginDescriptor.parse(in, url.toString()), loader, url.toString());
            } catch (final IOException | PluginException e) {
                errors.add(e instanceof PluginException ? e.getMessage() : url + ": " + e);
            }
        });
    }

    private void loadPluginsFromUserDirectory() {
        if (userPluginsDirectory == null) {
            return;
        }
        if (!Files.exists(userPluginsDirectory)) {
            try {
                Files.createDirectories(userPluginsDirectory);
            } catch (final IOException ignored) {
                // nothing installed there, and nothing can be
            }
            return;
        }
        final List<Path> jars;
        try (var stream = Files.list(userPluginsDirectory)) {
            jars = stream.filter(it -> it.getFileName().toString().endsWith(".jar")).sorted().toList();
        } catch (final IOException e) {
            logger.log(LogLevel.WARN, "nabu: the plugins in " + userPluginsDirectory + " cannot be listed: " + e);
            return;
        }
        for (final var jar : jars) {
            logger.log(LogLevel.DEBUG, "Loading plugins from: " + jar);
            try {
                final var descriptor = readDescriptor(jar)
                        .orElseThrow(() -> new PluginException(jar + " has no plugin.xml"));
                if (isLoaded(descriptor, jar.toString())) {
                    continue;
                }
                register(descriptor, pluginClassLoader(List.of(jar)), jar.toString());
            } catch (final PluginException e) {
                logger.log(LogLevel.WARN, "nabu: plugin not loaded: " + e.getMessage());
            } catch (final IOException e) {
                logger.log(LogLevel.WARN, "nabu: plugin not loaded: " + jar + ": " + e);
            }
        }
    }

    /**
     * The plugin.xml of a jar, read through the zip file system, not a jar: URL: the JDK caches the JarFile behind a jar: URL connection
     * and never closes it, which kept the plugin jar locked on Windows.
     *
     * @return empty when the jar has no plugin.xml (a library of a plugin)
     */
    private static Optional<PluginDescriptor> readDescriptor(final Path jar) {
        try (var fs = FileSystems.newFileSystem(jar, (ClassLoader) null);
             var in = Files.newInputStream(fs.getPath("plugin.xml"))) {
            return Optional.of(PluginDescriptor.parse(in, jar.toString()));
        } catch (final NoSuchFileException e) {
            return Optional.empty();
        } catch (final IOException | RuntimeException e) {
            if (e instanceof PluginException pluginException) {
                throw pluginException;
            }
            throw new PluginException(jar + " cannot be read as a jar: " + e, e);
        }
    }

    private boolean isLoaded(final PluginDescriptor descriptor, final String source) {
        final var earlier = loadedPlugins.get(descriptor.id());
        if (earlier != null) {
            logger.log(LogLevel.DEBUG, "Plugin " + descriptor.id() + " of " + source + " skipped: already loaded from " + earlier);
            return true;
        }
        return false;
    }

    private void register(final PluginDescriptor descriptor, final ClassLoader loader, final String source) {
        if (isLoaded(descriptor, source)) {
            return;
        }
        logger.log(LogLevel.DEBUG, "Plugin " + descriptor.id() + " " + Objects.requireNonNullElse(descriptor.version(), "") + " from " + source);
        loadedPlugins.put(descriptor.id(), source);
        for (final var extension : descriptor.extensions()) {
            extensionManager.registerExtension(extension.name(), new PluginExtension(descriptor.id(), extension.attributes(), loader));
        }
    }

    private PluginClassLoader pluginClassLoader(final List<Path> jars) throws IOException {
        final var stamps = new ArrayList<JarStamp>(jars.size());
        for (final var jar : jars) {
            stamps.add(JarStamp.of(jar));
        }
        final var key = new PluginLoaderKey(List.copyOf(stamps), getClass().getClassLoader());
        final var existing = PLUGIN_CLASS_LOADERS.get(key);
        if (existing != null) {
            return existing;
        }
        final var urls = new URL[stamps.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = loadFrom(stamps.get(i));
        }
        return PLUGIN_CLASS_LOADERS.computeIfAbsent(key, k -> new PluginClassLoader(urls, k.parent()));
    }

    private URL loadFrom(final JarStamp stamp) throws MalformedURLException {
        try {
            return shadowCopy(stamp).toUri().toURL();
        } catch (final IOException e) {
            logger.log(LogLevel.WARN, "Could not copy " + stamp.jarFile() + " (" + e + "); loading it in place");
            return stamp.jarFile().toUri().toURL();
        }
    }

    /**
     * The loader reads a copy of the jar, not the jar itself: a loader kept for the life of the JVM keeps its jar open,
     * and on Windows an open jar cannot be replaced (a build that installs a new native-backend.jar into
     * ~/.nabu/plugins failed while mvnd or the daemon had compiled with the old one). The copy is named after the
     * path, the modification time and the size of the jar, so a JVM that sees the same jar again reuses it; older copies of the
     * same jar are removed when they are no longer open. Two jars with the same name in other directories (a library of two plugins)
     * have copies of their own.
     */
    private static Path shadowCopy(final JarStamp stamp) throws IOException {
        final var directory = Paths.get(System.getProperty("java.io.tmpdir"), "nabu-plugins");
        Files.createDirectories(directory);
        final var name = stamp.jarFile().getFileName().toString();
        final var base = (name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name) + "-" + pathHash(stamp.jarFile());
        final var copy = directory.resolve(base + "-" + stamp.lastModified() + "-" + stamp.size() + ".jar");
        if (!Files.exists(copy) || Files.size(copy) != stamp.size()) {
            final var partial = Files.createTempFile(directory, base, ".part");
            try {
                Files.copy(stamp.jarFile(), partial, StandardCopyOption.REPLACE_EXISTING);
                Files.move(partial, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException e) {
                Files.deleteIfExists(partial);
                if (!Files.exists(copy) || Files.size(copy) != stamp.size()) {
                    throw e;
                }
                // another JVM made the same copy at the same time (and has it open): use that one
            }
        }
        try (var others = Files.list(directory)) {
            others.filter(other -> !other.equals(copy))
                    .filter(other -> other.getFileName().toString().matches(Pattern.quote(base) + "-\\d+-\\d+\\.jar"))
                    .forEach(other -> {
                        try {
                            Files.deleteIfExists(other);
                        } catch (final IOException ignored) {
                            // still open in some JVM
                        }
                    });
        }
        return copy;
    }

    private static String pathHash(final Path path) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256").digest(path.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<PluginExtension> getExtensions(final String name) {
        return this.extensionManager.getExtensions(name);
    }

    public <T> List<T> createExtensions(final String name,
                                        final Class<T> extensionClass,
                                        final CompilerContext compilerContext) {
        final var extensions = this.extensionManager.getExtensions(name);
        if (extensions.isEmpty()) {
            return List.of();
        }

        return extensions.stream()
                .map(extension ->
                        createExtension(
                                extension,
                                extensionClass,
                                compilerContext
                        )
                )
                .toList();
    }

    @SuppressWarnings("unchecked")
    public <T> T createExtension(final PluginExtension extension,
                                 final Class<T> extensionClass,
                                 final CompilerContext compilerContext) {
        final var singleton = extension.getSingleton();

        if (singleton != null) {
            return (T) singleton;
        }

        final var implementationClass = extension.getImplementationClass();
        if (implementationClass == null) {
            throw new PluginException("plugin " + extension.getPluginId() + ": no implementationClass for an extension of type " + extensionClass.getName());
        }
        final Class<?> clazz;
        try {
            clazz = Class.forName(implementationClass, false, extension.getClassLoader());
        } catch (final ClassNotFoundException | LinkageError e) {
            throw new PluginException("plugin " + extension.getPluginId() + ": class " + implementationClass + " cannot be loaded: " + e, e);
        }
        if (!extensionClass.isAssignableFrom(clazz)) {
            throw new PluginException("plugin " + extension.getPluginId() + ": " + implementationClass + " is not a " + extensionClass.getName());
        }
        try {
            final T instance;
            final var constructors = clazz.getDeclaredConstructors();

            if (constructors.length == 0) {
                throw new PluginException("plugin " + extension.getPluginId() + ": " + implementationClass + " has no declared constructors");
            } else {
                final var constructor = constructors[0];
                if (constructor.getParameterCount() == 0) {
                    instance = (T) constructor.newInstance();
                } else {
                    instance = (T) constructor.newInstance(compilerContext);
                }
            }

            extension.setSingleton(instance);
            return instance;
        } catch (final ReflectiveOperationException e) {
            throw new PluginException("plugin " + extension.getPluginId() + ": " + implementationClass + " cannot be created: " + e, e);
        }
    }

    public Collection<FileObject.Kind> getSourceKindsForCompilation() {
        return languageParserManager.getSourceKinds();
    }

    public ExtensionManager getExtensionManager() {
        return extensionManager;
    }

    public Optional<? extends SourceParser> getSourceParser(final FileObject.Kind kind) {
        var sourceParserOptional = getLanguageSupportManager().getLanguageSupporter(kind);

        if (sourceParserOptional.isPresent()) {
            return sourceParserOptional;
        } else {
            return getLanguageParserManager().getLanguageParser(kind);
        }
    }

    public LanguageParserManager getLanguageParserManager() {
        return languageParserManager;
    }

    public LanguageSupportManager getLanguageSupportManager() {
        return languageSupportManager;
    }
}
