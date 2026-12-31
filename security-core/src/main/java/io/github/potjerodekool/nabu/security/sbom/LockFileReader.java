package io.github.potjerodekool.nabu.security.sbom;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.nabu.security.osv.Ecosystem;
import io.github.potjerodekool.nabu.security.osv.JsonReader;
import org.w3c.dom.Element;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads the lock file (or, where there is none, the dependency file) of another build tool as the components of an SBOM, so that it can be matched
 * without running that tool. The own packages of the project are left out. What does not come from the public registry (git, a file, another
 * registry) cannot be matched and is marked incomplete; so is a file that cannot say that it lists everything, so that a check of it is never
 * called complete.
 */
public final class LockFileReader {

    private static final long MAX_SIZE = 64L * 1024 * 1024;
    private static final String SUPPORTED = "package-lock.json, npm-shrinkwrap.json, Cargo.lock, gradle.lockfile, pom.xml, go.mod, poetry.lock, "
            + "uv.lock or requirements*.txt";

    /** @param bom the components; @param incomplete what is missing from the file as a whole */
    public record Result(Bom bom, List<String> incomplete) {
    }

    private final Map<String, Component> components = new LinkedHashMap<>();
    private final List<String> incomplete = new ArrayList<>();

    private LockFileReader() {
    }

    public static Result read(final Path file) {
        final var name = file.getFileName().toString();
        try {
            if (Files.size(file) > MAX_SIZE) {
                throw new SbomException(file + " is larger than " + MAX_SIZE + " bytes: not read");
            }
            final var reader = new LockFileReader();
            final var text = Files.readString(file, StandardCharsets.UTF_8);
            if (name.equals("package-lock.json") || name.equals("npm-shrinkwrap.json")) {
                reader.npm(text);
            } else if (name.equals("Cargo.lock")) {
                reader.cargo(text);
            } else if (name.endsWith("gradle.lockfile")) {
                reader.gradle(text);
            } else if (name.equals("pom.xml")) {
                reader.pom(text);
            } else if (name.equals("go.mod")) {
                reader.go(text);
            } else if (name.equals("poetry.lock") || name.equals("uv.lock")) {
                reader.python(text, name);
            } else if (name.startsWith("requirements") && name.endsWith(".txt")) {
                reader.requirements(text);
            } else {
                throw new SbomException(name + " is not a lock file that Nabu reads: " + SUPPORTED);
            }
            final var subject = new Component("application", "lock:subject", null, name, null, null, null, null, null, null, Map.of());
            return new Result(new Bom(subject, List.copyOf(reader.components.values()), List.of(), "lock file", "unknown", Instant.EPOCH, Map.of()),
                    List.copyOf(reader.incomplete));
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        } catch (final SbomException e) {
            throw e;
        } catch (final Exception e) {
            throw new SbomException(file + " cannot be read as " + name + ": " + e.getMessage());
        }
    }

    // npm

    /** Version 2 and 3 have {@code packages} by their place in node_modules; version 1 has {@code dependencies}, nested. */
    private void npm(final String text) {
        final var root = JsonReader.object(JsonReader.parse(text));
        if (root.get("packages") instanceof Map<?, ?> packages) {
            packages.forEach((key, value) -> {
                final var path = (String) key;
                final var entry = JsonReader.object(value);
                final int at = path.lastIndexOf("node_modules/");
                if (at < 0 || Boolean.TRUE.equals(entry.get("link"))) {
                    return; // the project itself and its workspaces
                }
                // "name" is there for an alias: what is installed under another name
                final var name = entry.get("name") instanceof String s ? s : path.substring(at + "node_modules/".length());
                npmPackage(name, entry.get("version"), entry.get("resolved"), Boolean.TRUE.equals(entry.get("dev")));
            });
        } else if (root.get("dependencies") instanceof Map<?, ?> dependencies) {
            npmVersion1(dependencies, 0);
        } else if (!root.containsKey("lockfileVersion")) {
            throw new SbomException("this is not a package-lock.json: there is no lockfileVersion");
        }
    }

    private void npmVersion1(final Map<?, ?> dependencies, final int depth) {
        if (depth > 64) {
            throw new SbomException("the dependencies of the lock file are nested more than 64 deep");
        }
        dependencies.forEach((key, value) -> {
            final var entry = JsonReader.object(value);
            npmPackage((String) key, entry.get("version"), entry.get("resolved"), Boolean.TRUE.equals(entry.get("dev")));
            if (entry.get("dependencies") instanceof Map<?, ?> nested) {
                npmVersion1(nested, depth + 1);
            }
        });
    }

    private void npmPackage(final String name, final Object version, final Object resolved, final boolean dev) {
        final var v = version instanceof String s && s.matches("\\d+\\.\\d+\\.\\d+.*") ? s : null;
        final var from = resolved instanceof String s ? s : "";
        // a tarball of a registry (also of a mirror) is https; git and files are not the package of the registry
        final boolean registry = v != null && (from.isEmpty() || from.startsWith("http"));
        add(Ecosystem.NPM, name, v, registry ? null : "not a package of a registry with a version (git, a file or a link)", dev);
    }

    // Cargo

    private void cargo(final String text) {
        for (final var entry : tomlPackages(text, "Cargo.lock")) {
            final String source = entry.get("source");
            if (source == null) {
                continue; // a package of the workspace, or one by its path
            }
            final boolean registry = source.equals("registry+https://github.com/rust-lang/crates.io-index") || source.equals("sparse+https://index.crates.io/");
            add(Ecosystem.CARGO, entry.get("name"), entry.get("version"), registry ? null : "not from crates.io: " + source, false);
        }
    }

    private static List<Config> tomlPackages(final String text, final String kind) {
        final Config root = new TomlParser().parse(text);
        if (!(root.get("package") instanceof List<?> packages)) {
            throw new SbomException("this is not a " + kind + ": there is no [[package]]");
        }
        return packages.stream().map(Config.class::cast).toList();
    }

    // Python

    private void python(final String text, final String kind) {
        for (final var entry : tomlPackages(text, kind)) {
            final Config source = entry.get("source");
            String other = null;
            if (kind.equals("uv.lock") && source != null) {
                if (source.get("virtual") != null || source.get("editable") != null) {
                    continue; // the project and its workspace members
                }
                final String registry = source.get("registry");
                other = registry != null && registry.startsWith("https://pypi.org/") ? null : "not from PyPI";
            } else if (source != null) {
                other = "not from PyPI (" + source.<String>get("type") + ")";
            }
            add(Ecosystem.PYPI, Ecosystem.PYPI.normalize(entry.get("name")), entry.get("version"), other, false);
        }
    }

    private static final Pattern REQUIREMENT = Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]*)\\s*(?:\\[[^]]*])?\\s*===?\\s*([A-Za-z0-9.!+_-]+)\\s*(?:;.*)?");

    private void requirements(final String text) {
        boolean allHashed = true;
        for (var line : text.replace("\r\n", "\n").replace("\\\n", " ").split("\n")) {
            line = line.replaceAll("(^|\\s)#.*", "").strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("-")) {
                if (line.matches("(-r|-c|-e|--requirement|--constraint|--editable|-i|--index-url|--extra-index-url|-f|--find-links)\\b.*")) {
                    incomplete.add("requirements: not followed: " + line);
                }
                continue;
            }
            final int options = line.indexOf(" --");
            allHashed &= line.contains("--hash=");
            final var requirement = options >= 0 ? line.substring(0, options).strip() : line;
            final var m = REQUIREMENT.matcher(requirement);
            if (m.matches()) {
                add(Ecosystem.PYPI, Ecosystem.PYPI.normalize(m.group(1)), m.group(2), null, false);
            } else {
                add(Ecosystem.PYPI, requirement, null, "not pinned to one version with ==", false);
            }
        }
        if (!allHashed) {
            incomplete.add("requirements: not every requirement has a --hash (as pip-compile --generate-hashes writes), so dependencies of dependencies may be missing");
        }
    }

    // Gradle

    private void gradle(final String text) {
        for (var line : text.split("\\R")) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("empty=")) {
                continue;
            }
            final int equals = line.indexOf('=');
            final var coordinates = (equals < 0 ? line : line.substring(0, equals)).split(":");
            if (coordinates.length != 3) {
                throw new SbomException("not a line of a gradle.lockfile: " + line);
            }
            final var configurations = equals < 0 ? "" : line.substring(equals + 1);
            final boolean test = !configurations.isEmpty() && java.util.Arrays.stream(configurations.split(",")).allMatch(c -> c.startsWith("test"));
            maven(coordinates[0], coordinates[1], coordinates[2], null, test);
        }
    }

    // pom.xml

    private void pom(final String text) throws Exception {
        final var factory = DocumentBuilderFactory.newInstance();
        // no DTD, so no entities that read files or the network
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        final var project = factory.newDocumentBuilder().parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
        if (!project.getTagName().equals("project")) {
            throw new SbomException("this is not a pom.xml: the root is <" + project.getTagName() + ">");
        }
        final var properties = new HashMap<String, String>();
        for (final var parent : children(project, "parent")) {
            put(properties, "project.groupId", value(parent, "groupId"));
            put(properties, "project.version", value(parent, "version"));
        }
        put(properties, "project.groupId", value(project, "groupId"));
        put(properties, "project.version", value(project, "version"));
        for (final var block : children(project, "properties")) {
            for (var node = block.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element e) {
                    properties.put(e.getTagName(), e.getTextContent().strip());
                }
            }
        }
        final var managed = new HashMap<String, String>();
        for (final var management : children(project, "dependencyManagement")) {
            for (final var dependency : dependencies(management)) {
                put(managed, resolve(value(dependency, "groupId"), properties) + ":" + resolve(value(dependency, "artifactId"), properties),
                        value(dependency, "version"));
            }
        }
        for (final var dependency : dependencies(project)) {
            final var group = resolve(value(dependency, "groupId"), properties);
            final var artifact = resolve(value(dependency, "artifactId"), properties);
            var version = value(dependency, "version");
            version = resolve(version != null ? version : managed.get(group + ":" + artifact), properties);
            final boolean fixed = version != null && !version.contains("${") && !version.matches("[\\[(].*");
            maven(group, artifact, fixed ? version : null, fixed ? null : "its version is not in this pom.xml (a parent, a BOM or a range gives it)",
                    "test".equals(value(dependency, "scope")));
        }
        incomplete.add("pom.xml: only the declared dependencies are checked, not what Maven resolves from them (nor profiles and parents)");
    }

    private static List<Element> dependencies(final Element element) {
        return children(element, "dependencies").stream().flatMap(d -> children(d, "dependency").stream()).toList();
    }

    private static List<Element> children(final Element element, final String name) {
        final var result = new ArrayList<Element>();
        for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element e && e.getTagName().equals(name)) {
                result.add(e);
            }
        }
        return result;
    }

    private static String value(final Element element, final String name) {
        return children(element, name).stream().findFirst().map(e -> e.getTextContent().strip()).orElse(null);
    }

    private static void put(final Map<String, String> map, final String key, final String value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static String resolve(final String text, final Map<String, String> properties) {
        var result = text;
        for (int i = 0; result != null && i < 10 && result.contains("${"); i++) {
            final var before = result;
            for (final var property : properties.entrySet()) {
                result = result.replace("${" + property.getKey() + "}", property.getValue());
            }
            if (result.equals(before)) {
                break;
            }
        }
        return result;
    }

    // Go

    private void go(final String text) {
        final var required = new ArrayList<String[]>();
        final var replaced = new HashMap<String, String[]>();
        String block = null;
        boolean module = false;
        for (var line : text.split("\\R")) {
            final int comment = line.indexOf("//");
            line = (comment >= 0 ? line.substring(0, comment) : line).strip();
            if (line.isEmpty()) {
                continue;
            }
            if (line.equals(")")) {
                block = null;
                continue;
            }
            var words = line.split("\\s+");
            var keyword = block;
            if (keyword == null) {
                keyword = words[0];
                if (words.length == 2 && words[1].equals("(")) {
                    block = keyword;
                    continue;
                }
                words = java.util.Arrays.copyOfRange(words, 1, words.length);
            }
            module |= keyword.equals("module");
            if (keyword.equals("require") && words.length >= 2) {
                required.add(words);
            } else if (keyword.equals("replace")) {
                final var arrow = List.of(words).indexOf("=>");
                if (arrow > 0) {
                    // old [version] => new [version]; without a version the new one is a directory
                    replaced.put(words[0] + (arrow > 1 ? " " + words[1] : ""), java.util.Arrays.copyOfRange(words, arrow + 1, words.length));
                }
            } else if (keyword.equals("go") && words.length == 1 && words[0].matches("1\\.(\\d|1[0-6])(\\..*)?")) {
                incomplete.add("go.mod: before Go 1.17 the indirect dependencies are not listed");
            }
        }
        if (!module) {
            throw new SbomException("this is not a go.mod: there is no module line");
        }
        for (final var requirement : required) {
            var target = replaced.getOrDefault(requirement[0] + " " + requirement[1], replaced.get(requirement[0]));
            target = target != null ? target : requirement;
            final var version = target.length > 1 ? target[1].replaceFirst("^v", "") : null;
            add(Ecosystem.GO, version != null ? target[0] : requirement[0], version, version != null ? null : "replaced by a directory", false);
        }
    }

    // components

    private void maven(final String group, final String artifact, final String version, final String why, final boolean test) {
        final var purl = "pkg:maven/" + group + "/" + artifact + (version == null ? "" : "@" + encode(version));
        put(new Component("library", purl, group, artifact, version, why == null ? purl : null, null, null, null, why, scope(test)), why);
    }

    private void add(final Ecosystem ecosystem, final String name, final String version, final String why, final boolean dev) {
        final var encoded = name.startsWith("@") ? "%40" + name.substring(1) : name;
        final var purl = ecosystem.purlPrefix() + encoded + (version == null ? "" : "@" + encode(version));
        put(new Component("library", purl, null, name, version, why == null ? purl : null, null, null, null, why, scope(dev)), why);
    }

    private static String encode(final String version) {
        return URLEncoder.encode(version, StandardCharsets.UTF_8);
    }

    private static Map<String, String> scope(final boolean dev) {
        return dev ? Map.of("nabu:scope", "test") : Map.of();
    }

    private void put(final Component component, final String why) {
        // the same package in two places of the tree is one component; used at run time wins over used to develop only
        components.merge(component.bomRef() + (why == null ? "" : " " + why), component, (a, b) -> a.properties().isEmpty() ? a : b);
    }
}
