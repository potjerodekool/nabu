package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The versions of the tools that a project is checked with: {@code nabu.tools.lock} next to {@code nabu.lock} (a file of its own, because
 * {@code nabu build} writes {@code nabu.lock} again at every build). Commit it. A line pins one tool for one platform: the version and the
 * SHA-256 of the artifact, the one that the catalog gave and that the installer checked.
 *
 * <pre>
 * # nabu.tools.lock: written by nabu security tools pin. Commit it.
 * format 1
 * tool gitleaks 8.18.4 linux-x86_64 &lt;sha256&gt;
 * config gitleaks &lt;sha256&gt;
 * </pre>
 *
 * A {@code config} line pins the configuration that the policy gives a tool ({@code tools.config.<id>}, a file of the organization): the gate does not run the
 * tool when that file has changed since it was pinned, so that a change of the organization's rules shows in the project's history, and a build does not
 * change meaning without a commit.
 *
 * With a pin, every build uses the same tool: the gate does not run a tool whose installed version or hash differs from the pin (the gate
 * is INCOMPLETE, and says which command installs the right one), and {@code install} without a version installs the pinned one.
 */
public final class ToolPins {

    public static final String FILE = "nabu.tools.lock";

    private static final Pattern LINE = Pattern.compile("tool ([a-z0-9][a-z0-9._-]{0,63}) ([0-9A-Za-z][0-9A-Za-z._+-]{0,63}) ([a-z0-9_-]+) ([0-9a-f]{64})");

    private static final Pattern CONFIG_LINE = Pattern.compile("config ([a-z0-9][a-z0-9._-]{0,63}) ([0-9a-f]{64})");

    public record Pin(String id, String version, String platform, String sha256) {
    }

    private final List<Pin> pins;
    private final java.util.Map<String, String> configs;

    private ToolPins(final List<Pin> pins, final java.util.Map<String, String> configs) {
        this.pins = List.copyOf(pins);
        this.configs = java.util.Map.copyOf(configs);
    }

    public static ToolPins empty() {
        return new ToolPins(List.of(), java.util.Map.of());
    }

    /** The SHA-256 of the pinned configuration of a tool, or null. */
    public String config(final String id) {
        return configs.get(id);
    }

    public ToolPins withConfig(final String id, final String sha256) {
        final var copy = new java.util.HashMap<>(configs);
        copy.put(id, sha256);
        return new ToolPins(pins, copy);
    }

    public ToolPins withoutConfig(final String id) {
        final var copy = new java.util.HashMap<>(configs);
        copy.remove(id);
        return new ToolPins(pins, copy);
    }
    public List<Pin> pins() {
        return pins;
    }

    /** @return the pins of the project; empty if there is no file; @throws ToolException if the file cannot be read */
    public static ToolPins read(final Path projectDirectory) {
        final var file = projectDirectory.resolve(FILE);
        if (!Files.exists(file)) {
            return empty();
        }
        final List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new ToolException("cannot read " + file + ": " + e.getMessage());
        }
        final var result = new ArrayList<Pin>();
        final var configs = new java.util.HashMap<String, String>();
        boolean format = false;
        int number = 0;
        for (final var raw : lines) {
            number++;
            final var line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.equals("format 1")) {
                format = true;
                continue;
            }
            final var c = CONFIG_LINE.matcher(line);
            if (c.matches()) {
                if (configs.putIfAbsent(c.group(1), c.group(2)) != null) {
                    throw new ToolException(FILE + ":" + number + ": the configuration of " + c.group(1) + " is pinned twice");
                }
                continue;
            }
            final var m = LINE.matcher(line);
            if (!m.matches()) {
                throw new ToolException(FILE + ":" + number + ": cannot read \"" + line + "\" (expected: tool <id> <version> <platform> <sha256>, or config <id> <sha256>)");
            }
            final var pin = new Pin(m.group(1), m.group(2), m.group(3), m.group(4));
            if (result.stream().anyMatch(p -> p.id().equals(pin.id()) && p.platform().equals(pin.platform()))) {
                throw new ToolException(FILE + ":" + number + ": " + pin.id() + " is pinned twice for " + pin.platform());
            }
            result.add(pin);
        }
        if (!format) {
            throw new ToolException(FILE + " has no \"format 1\" line (this nabu reads format 1)");
        }
        final var versions = new java.util.HashMap<String, String>();
        for (final var pin : result) {
            final var other = versions.putIfAbsent(pin.id(), pin.version());
            if (other != null && !other.equals(pin.version())) {
                throw new ToolException(FILE + ": " + pin.id() + " is pinned to " + other + " and " + pin.version() + "; a tool has one version in a project");
            }
        }
        return new ToolPins(result, configs);
    }

    public boolean pinsTool(final String id) {
        return pins.stream().anyMatch(p -> p.id().equals(id));
    }

    public Pin find(final String id, final String platform) {
        return pins.stream().filter(p -> p.id().equals(id) && p.platform().equals(platform)).findFirst().orElse(null);
    }

    /** The version that the project pins for a tool (the same on every platform), or null. */
    public String version(final String id) {
        return pins.stream().filter(p -> p.id().equals(id)).map(Pin::version).findFirst().orElse(null);
    }

    /** A copy with this pin: a pin of the same tool and platform is replaced, and the pins of the same tool at another version are dropped. */
    public ToolPins with(final Pin pin) {
        final var result = new ArrayList<Pin>();
        for (final var p : pins) {
            if (!p.id().equals(pin.id()) || p.version().equals(pin.version()) && !p.platform().equals(pin.platform())) {
                result.add(p);
            }
        }
        result.add(pin);
        return new ToolPins(result, configs);
    }

    /** A copy without the pins of this tool. */
    public ToolPins without(final String id) {
        return new ToolPins(pins.stream().filter(p -> !p.id().equals(id)).toList(), configs).withoutConfig(id);
    }

    public void write(final Path projectDirectory) {
        final var text = new StringBuilder("# " + FILE + ": written by nabu security tools pin. Commit it.\nformat 1\n");
        pins.stream().sorted(Comparator.comparing(Pin::id).thenComparing(Pin::platform))
                .forEach(p -> text.append("tool ").append(p.id()).append(' ').append(p.version()).append(' ').append(p.platform()).append(' ')
                        .append(p.sha256()).append('\n'));
        configs.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .forEach(e -> text.append("config ").append(e.getKey()).append(' ').append(e.getValue()).append('\n'));
        final var file = projectDirectory.resolve(FILE);
        try {
            if (pins.isEmpty() && configs.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            final var temporary = projectDirectory.resolve(FILE + ".tmp");
            Files.writeString(temporary, text.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new ToolException("cannot write " + file + ": " + e.getMessage());
        }
    }

    /**
     * What keeps a tool from being run with the configuration that the policy gives it, or null.
     *
     * @param configHash   the SHA-256 of the configuration file of the policy, or null if the policy gives the tool none
     * @param requirePinned {@code tools.require-pinned}: a configuration that the policy gives must then be pinned
     */
    public String configProblem(final String id, final String configHash, final boolean requirePinned) {
        final var pinned = configs.get(id);
        if (configHash == null) {
            return pinned == null ? null : "the configuration of " + id + " is pinned in " + FILE + ", and the policy gives it none any more (nabu security tools pin " + id + " takes the pin away)";
        }
        if (pinned == null) {
            return requirePinned ? "the configuration of " + id + " that the policy gives is not pinned in " + FILE + " and tools.require-pinned is on (nabu security tools pin " + id + ")" : null;
        }
        return pinned.equals(configHash) ? null : "the configuration of " + id + " that the policy gives has changed since it was pinned (sha256 " + configHash
                + ", pinned " + pinned + " in " + FILE + "); nabu security tools pin " + id + " pins the new one";
    }

    /**
     * What keeps an installed tool from being used in this project, or null if it may be used.
     *
     * @param requirePinned true if a tool that the project names must be pinned ({@code tools.require-pinned})
     * @return null when the tool is not installed (the analysis says that itself), when it matches its pin, or when it is not pinned and a pin is
     *         not required
     */
    public String problem(final ToolStore.Installed installed, final String id, final String platform, final boolean requirePinned) {
        if (installed == null) {
            return null;
        }
        final var pin = find(id, platform);
        if (pin == null) {
            if (pinsTool(id)) {
                return id + " is pinned to " + version(id) + " in " + FILE + ", but not for " + platform + " (nabu security tools pin " + id + " adds it)";
            }
            return requirePinned ? id + " is not pinned in " + FILE + " and tools.require-pinned is on (nabu security tools pin " + id + ")" : null;
        }
        if (!pin.version().equals(installed.version())) {
            return id + " " + installed.version() + " is installed, but " + FILE + " pins " + pin.version() + " (nabu security tools install " + id
                    + " --version " + pin.version() + ")";
        }
        if (!pin.sha256().equals(installed.sha256())) {
            return id + " " + installed.version() + " is installed with the hash " + installed.sha256() + ", but " + FILE + " pins " + pin.sha256()
                    + " (nabu security tools install " + id + " installs the pinned bytes, or fails if the catalog has others)";
        }
        return null;
    }
}
