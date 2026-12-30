package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.OutputFormat;
import io.github.potjerodekool.nabu.security.gate.SignatureGate;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.policy.PolicyResolver;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.supply.PluginZip;
import io.github.potjerodekool.nabu.security.supply.SignatureCheck;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/**
 * What the plugins of a project bring to Nabu Secure: tools ({@code security-tool.toml} in a jar, data only) and readers of tool output
 * ({@code <security-output-format>} in {@code plugin.xml}, code). They are the plugins of {@code [plugins]}, as {@code nabu.lock} has them
 * after a build; nothing is downloaded here.
 * <p>
 * A jar is used only when its signature holds, as for the compiler. A tool of a plugin counts as {@link Trust#VERIFIED} at most, and only when
 * the <b>policy</b> names the key that signed it (a key that the project trusted on first use is not enough to run a program without isolation);
 * otherwise it is {@link Trust#UNVERIFIED}. A reader runs in the Nabu process: {@code tools.adapter-keys} of the policy limits who may sign one.
 */
public final class SecurityPlugins {

    /** How a tool from a plugin is recorded in place of the key of a catalog. */
    public static final String CATALOG_KEY = "plugin:";

    private static final String FRAGMENT = "security-tool.toml";
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    private record Jar(Path file, String group, String key, String id, Map<String, String> formats, String fragment) {
    }

    private final Path project;
    private final Path nabuHome;
    private final Map<String, String> environment;
    private List<Jar> jars;
    private EffectivePolicy policy;
    private Map<String, OutputFormat> loaded;

    public SecurityPlugins(final Path project, final Path nabuHome, final Map<String, String> environment) {
        this.project = project.toAbsolutePath();
        this.nabuHome = nabuHome;
        this.environment = environment;
    }

    /** The tools of the plugins, with the id of the plugin that brought each. */
    public Map<ToolDefinition, String> tools() {
        final var formats = formatNames();
        final var result = new LinkedHashMap<ToolDefinition, String>();
        final var ids = new LinkedHashSet<String>();
        for (final var jar : jars()) {
            if (jar.fragment() == null) {
                continue;
            }
            for (final var tool : Catalog.fragment(Path.of(jar.id()), jar.fragment(), ceiling(jar), formats)) {
                if (!ids.add(tool.id())) {
                    throw new ToolException("two plugins define the tool " + tool.id());
                }
                result.put(tool, jar.id());
            }
        }
        return result;
    }

    /** The reader of this format, or null when no plugin has it. */
    public synchronized OutputFormat format(final String name) {
        if (loaded == null) {
            loaded = new LinkedHashMap<>();
        }
        final var earlier = loaded.get(name);
        if (earlier != null) {
            return earlier;
        }
        final var owners = jars().stream().filter(j -> j.formats().containsKey(name)).toList();
        if (owners.isEmpty()) {
            return null;
        }
        if (owners.size() > 1) {
            throw new ToolException("two plugins read the output format " + name);
        }
        final var owner = owners.get(0);
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
            throw new ToolException(owner.id() + " reads " + name + " with code of its own, which a native nabu cannot load; use the nabu that runs on a JDK");
        }
        final var allowed = policy == null ? Set.<String>of() : policy.adapterKeys();
        if (!allowed.isEmpty() && !allowed.contains(owner.key())) {
            throw new ToolException(owner.id() + " reads " + name + ", and tools.adapter-keys of the policy does not have the key that signed it (" + owner.key() + ")");
        }
        // with a limit on the keys, the libraries it runs with are held to it too
        final var urls = jars().stream().filter(j -> allowed.isEmpty() || allowed.contains(j.key())).map(j -> {
            try {
                return j.file().toUri().toURL();
            } catch (final IOException e) {
                throw new ToolException(j.file() + ": " + e.getMessage());
            }
        }).toArray(URL[]::new);
        try {
            // kept open for as long as this process: the reader may load classes at any time
            final var loader = new URLClassLoader(urls, OutputFormat.class.getClassLoader());
            final var type = Class.forName(owner.formats().get(name), true, loader);
            final var format = (OutputFormat) type.getConstructor().newInstance();
            loaded.put(name, format);
            return format;
        } catch (final ReflectiveOperationException | ClassCastException | LinkageError e) {
            throw new ToolException(owner.id() + ": the reader of " + name + " cannot be loaded: " + e);
        }
    }

    private Set<String> formatNames() {
        final var names = new LinkedHashSet<String>();
        jars().forEach(j -> names.addAll(j.formats().keySet()));
        return names;
    }

    private Trust ceiling(final Jar jar) {
        if (policy == null || jar.key() == null) {
            return Trust.UNVERIFIED;
        }
        final boolean named = jar.group() == null
                ? policy.publisherKeys().contains(jar.key()) || policy.trustedKeys().contains(jar.key())
                : policy.keyPins().stream().anyMatch(p -> p.pin().group().equals(jar.group()) && p.pin().fingerprint().equals(jar.key()));
        return named ? Trust.VERIFIED : Trust.UNVERIFIED;
    }

    private synchronized List<Jar> jars() {
        if (jars == null) {
            jars = read();
        }
        return jars;
    }

    private List<Jar> read() {
        final var lock = project.resolve("nabu.lock");
        if (!Files.isRegularFile(lock)) {
            return List.of();
        }
        try {
            final var layers = PolicyFiles.layers(project, nabuHome, environment);
            policy = layers.isEmpty() ? null : PolicyResolver.resolve(layers);
            final var result = new ArrayList<Jar>();
            fromRepository(lock, result);
            fromReleases(lock, result);
            // only compiler plugins: nothing of them is for Nabu Secure
            return result.stream().anyMatch(j -> j.fragment() != null || !j.formats().isEmpty()) ? List.copyOf(result) : List.of();
        } catch (final ToolException e) {
            throw e;
        } catch (final IOException | RuntimeException e) {
            throw new ToolException("the plugins of the project cannot be used: " + e.getMessage());
        }
    }

    private void fromRepository(final Path lock, final List<Jar> result) throws IOException {
        final var repository = nabuHome.resolve("repository");
        final var groups = new LinkedHashSet<String>();
        final var files = new LinkedHashMap<String, Path>();
        for (final var module : LockReader.read(lock)) {
            if (!module.name().endsWith(":plugins")) {
                continue;
            }
            groups.add(module.name());
            for (final var a : module.artifacts()) {
                final var name = a.artifactId() + "-" + a.version() + (a.classifier() == null ? "" : "-" + a.classifier()) + "." + a.extension();
                if ((a.groupId() + a.artifactId() + a.version() + name).contains("..")) {
                    throw new ToolException("nabu.lock has coordinates with .. : " + a.purl());
                }
                files.put(a.purl(), repository.resolve(a.groupId().replace('.', '/')).resolve(a.artifactId()).resolve(a.version()).resolve(name));
            }
        }
        if (files.isEmpty()) {
            return;
        }
        // look at what they bring before the signatures: a project with compiler plugins only is not stopped here
        if (files.values().stream().noneMatch(SecurityPlugins::brings)) {
            return;
        }
        final var keys = new LinkedHashMap<String, String>();
        for (final var entry : SignatureGate.required(project, repository, nabuHome, environment, groups, Instant.now())) {
            if (entry.state() != SignatureCheck.State.VERIFIED && entry.state() != SignatureCheck.State.EXCEPTED) {
                throw new ToolException("a plugin is not used, " + entry.purl() + ": " + entry.state() + ": " + entry.detail());
            }
            keys.put(entry.purl(), entry.key());
        }
        for (final var module : LockReader.read(lock)) {
            if (!groups.contains(module.name())) {
                continue;
            }
            for (final var a : module.artifacts()) {
                final var file = files.get(a.purl());
                if (file != null && a.extension().equals("jar") && result.stream().noneMatch(j -> j.file().equals(file))) {
                    result.add(jar(file, a.groupId(), keys.get(a.purl())));
                }
            }
        }
    }

    private void fromReleases(final Path lock, final List<Jar> result) throws IOException {
        for (final var plugin : LockReader.readPlugins(lock)) {
            if (!plugin.source().equals("github")) {
                continue;
            }
            final var directory = nabuHome.resolve("repository").resolve(".plugins").resolve(plugin.sha256());
            final var zip = directory.resolve(plugin.url().substring(plugin.url().lastIndexOf('/') + 1));
            if (!zip.normalize().startsWith(directory) || !Files.isRegularFile(zip)) {
                throw new ToolException(plugin.id() + " is not in the cache: run nabu build");
            }
            if (policy != null && policy.revokedKeys().contains(plugin.key())) {
                throw new ToolException(plugin.id() + ": the key that signed it is revoked by the policy");
            }
            final var signature = zip.resolveSibling(zip.getFileName() + ".nabu-sig");
            for (final var file : PluginZip.jars(plugin.id(), zip, signature, plugin.sha256(), plugin.key(), directory.resolve("jars"))) {
                result.add(jar(file, null, plugin.key()));
            }
        }
    }

    private static boolean brings(final Path file) {
        if (!Files.isRegularFile(file) || !file.getFileName().toString().endsWith(".jar")) {
            return false;
        }
        try {
            final var jar = jar(file, null, null);
            return jar.fragment() != null || !jar.formats().isEmpty();
        } catch (final IOException e) {
            return false;
        }
    }

    /** What a jar announces; a library announces nothing. */
    private static Jar jar(final Path file, final String group, final String key) throws IOException {
        final var formats = new LinkedHashMap<String, String>();
        String id = file.getFileName().toString();
        String fragment = null;
        try (var jar = new JarFile(file.toFile())) {
            final var descriptor = jar.getEntry("plugin.xml");
            if (descriptor == null) {
                return new Jar(file, group, key, id, Map.of(), null);
            }
            final var factory = DocumentBuilderFactory.newInstance();
            // a plugin.xml of a downloaded jar: no DOCTYPE, so no entities
            try (var in = jar.getInputStream(descriptor)) {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                final var root = factory.newDocumentBuilder().parse(in).getDocumentElement();
                for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                    if (node.getNodeName().equals("id")) {
                        id = node.getTextContent().strip();
                    }
                }
                final var readers = root.getElementsByTagName("security-output-format");
                for (int i = 0; i < readers.getLength(); i++) {
                    final var element = (org.w3c.dom.Element) readers.item(i);
                    final var name = element.getAttribute("name");
                    final var type = element.getAttribute("implementationClass");
                    if (!NAME.matcher(name).matches() || type.isBlank() || OutputFormats.known(name)) {
                        throw new ToolException(id + ": a security-output-format needs an implementationClass and a name of its own, not: " + name);
                    }
                    formats.put(name, type);
                }
            } catch (final javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
                throw new ToolException(id + ": plugin.xml cannot be read: " + e.getMessage());
            }
            final var entry = jar.getEntry(FRAGMENT);
            if (entry != null) {
                try (var in = jar.getInputStream(entry)) {
                    final var bytes = in.readNBytes(1024 * 1024 + 1);
                    if (bytes.length > 1024 * 1024) {
                        throw new ToolException(id + ": " + FRAGMENT + " is larger than 1 MiB");
                    }
                    fragment = new String(bytes, StandardCharsets.UTF_8);
                }
            }
        }
        return new Jar(file, group, key, id, formats, fragment);
    }
}
