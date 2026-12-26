package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The tools that are installed: a directory ({@code ~/.nabu/tools}) with {@code <id>/<version>/<platform>/...} and {@code
 * installed.json}, which says which version of every tool is active, the hash that it was verified against, its trust level and the part
 * of its definition that is needed to run it (so that running needs no catalog). The registry is written after the install has succeeded.
 */
public final class ToolStore {

    /**
     * The part of the definition that a run needs.
     *
     * @param healthChecked    false if the health check was not run (a tool that is not verified is not started without isolation)
     * @param executableSha256 the SHA-256 of the executable as it was unpacked (null for a tool that was installed before this was recorded): what is run must be these bytes
     * @param healthCheck      the arguments that show that the tool starts (empty if not recorded)
     * @param catalogKey       the id of the key that signed the catalog the tool was installed from (null if that catalog was not signed): whose list of revocations governs the tool
     * @param fileTypes        the patterns of file names that {@code {files}} in the command stands for (empty if the command has no {@code {files}})
     * @param treeSha256       the hash of the whole installation (see {@link TreeHash}), null for a tool that was installed before it was recorded: every file under the install directory must still be these bytes
     */
    public record Installed(String id, String version, String platform, String sha256, Trust trust, Instant installedAt, String executable,
                            boolean healthChecked, String name, String category, boolean outputFile, boolean network, boolean offline,
                            List<String> command, List<String> configArgs, List<Integer> okExitCodes, int timeoutSeconds, List<String> env,
                            String executableSha256, List<String> healthCheck, String outputFormat, String catalogKey, String treeSha256, List<String> fileTypes, ToolData data, List<String> noResolveArgs, List<String> incompleteOutput) {

        public Installed {
            command = List.copyOf(command);
            configArgs = List.copyOf(configArgs);
            noResolveArgs = noResolveArgs == null ? List.of() : List.copyOf(noResolveArgs);
            incompleteOutput = incompleteOutput == null ? List.of() : List.copyOf(incompleteOutput);
            okExitCodes = List.copyOf(okExitCodes);
            env = List.copyOf(env);
            healthCheck = List.copyOf(healthCheck);
            fileTypes = fileTypes == null ? List.of() : List.copyOf(fileTypes);
            outputFormat = outputFormat == null ? "sarif" : outputFormat;
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env, final String executableSha256,
                         final List<String> healthCheck, final String outputFormat, final String catalogKey, final String treeSha256, final List<String> fileTypes,
                         final ToolData data) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, outputFormat, catalogKey, treeSha256, fileTypes, data, List.of(), List.of());
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env, final String executableSha256,
                         final List<String> healthCheck, final String outputFormat, final String catalogKey, final String treeSha256, final List<String> fileTypes) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, outputFormat, catalogKey, treeSha256, fileTypes, null);
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env, final String executableSha256,
                         final List<String> healthCheck, final String outputFormat, final String catalogKey, final String treeSha256) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, outputFormat, catalogKey, treeSha256, List.of(), null);
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env, final String executableSha256,
                         final List<String> healthCheck, final String outputFormat, final String catalogKey) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, outputFormat, catalogKey, null);
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env, final String executableSha256,
                         final List<String> healthCheck) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, "sarif", null);
        }

        public Installed(final String id, final String version, final String platform, final String sha256, final Trust trust, final Instant installedAt,
                         final String executable, final boolean healthChecked, final String name, final String category, final boolean outputFile,
                         final boolean network, final boolean offline, final List<String> command, final List<String> configArgs,
                         final List<Integer> okExitCodes, final int timeoutSeconds, final List<String> env) {
            this(id, version, platform, sha256, trust, installedAt, executable, healthChecked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, null, List.of(), "sarif", null);
        }

        public Installed withHealthChecked(final boolean checked) {
            return new Installed(id, version, platform, sha256, trust, installedAt, executable, checked, name, category, outputFile, network, offline, command,
                    configArgs, okExitCodes, timeoutSeconds, env, executableSha256, healthCheck, outputFormat, catalogKey, treeSha256, fileTypes, data, noResolveArgs, incompleteOutput);
        }
    }

    private final Path root;

    public ToolStore(final Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    public Path directory(final String id, final String version, final String platform) {
        return root.resolve(id).resolve(version).resolve(platform);
    }

    public List<Installed> installed() {
        final var file = root.resolve("installed.json");
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            final var map = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            if (!Long.valueOf(1).equals(map.get("format"))) {
                throw new ToolException(file + ": unknown format (this nabu reads format 1)");
            }
            final var result = new ArrayList<Installed>();
            for (final var item : JsonReader.array(map.get("tools"))) {
                final var m = JsonReader.object(item);
                final var codes = new ArrayList<Integer>();
                for (final var c : JsonReader.array(m.get("okExitCodes"))) {
                    codes.add(((Long) c).intValue());
                }
                result.add(new Installed((String) m.get("id"), (String) m.get("version"), (String) m.get("platform"), (String) m.get("sha256"),
                        Trust.parse((String) m.get("trust")), Instant.parse((String) m.get("installedAt")), (String) m.get("executable"),
                        (Boolean) m.get("healthChecked"), (String) m.get("name"), (String) m.get("category"), (Boolean) m.get("outputFile"),
                        (Boolean) m.get("network"), (Boolean) m.get("offline"), strings(m.get("command")), m.get("configArgs") == null ? List.<String>of() : strings(m.get("configArgs")), codes, ((Long) m.get("timeoutSeconds")).intValue(),
                        strings(m.get("env")), (String) m.get("executableSha256"), m.get("healthCheck") == null ? List.<String>of() : strings(m.get("healthCheck")),
                        (String) m.get("outputFormat"), (String) m.get("catalogKey"), (String) m.get("treeSha256"),
                        m.get("fileTypes") == null ? List.<String>of() : strings(m.get("fileTypes")), data(m.get("data")),
                        m.get("noResolveArgs") == null ? List.<String>of() : strings(m.get("noResolveArgs")),
                        m.get("incompleteOutput") == null ? List.<String>of() : strings(m.get("incompleteOutput"))));
            }
            return result;
        } catch (final IOException | RuntimeException e) {
            if (e instanceof ToolException te) {
                throw te;
            }
            throw new ToolException(file + " cannot be read (" + e.getMessage() + "): reinstall the tools");
        }
    }

    private static ToolData data(final Object value) {
        if (value == null) {
            return null;
        }
        final var m = JsonReader.object(value);
        return new ToolData(strings(m.get("update")), (String) m.get("keyEnv"), ((Long) m.get("maxAgeDays")).intValue());
    }

    /** The directory of the data of a tool ({@code {data}}): next to the store, so that it is not part of any installation. */
    public Path dataDirectory(final String id) {
        return root.resolveSibling("tools-data").resolve(id);
    }

    private Path dataStamp(final String id) {
        return root.resolveSibling("tools-data").resolve(id + ".updated");
    }

    /** When the data of the tool was last refreshed by {@code update-data}, or null if it never was. */
    public Instant dataUpdated(final String id) {
        try {
            final var stamp = dataStamp(id);
            return Files.isRegularFile(stamp) ? Instant.parse(Files.readString(stamp, StandardCharsets.UTF_8).strip()) : null;
        } catch (final IOException | RuntimeException e) {
            return null;
        }
    }

    void markDataUpdated(final String id, final Instant now) {
        try {
            Files.createDirectories(dataDirectory(id));
            Files.writeString(dataStamp(id), now.toString() + "\n", StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new ToolException("cannot write the date of the data of " + id + ": " + e.getMessage());
        }
    }

    public Installed find(final String id) {
        return installed().stream().filter(i -> i.id().equals(id)).findFirst().orElse(null);
    }

    /** The absolute path of the executable of an installed tool, which must be inside the directory of the store. */
    public Path executable(final Installed tool) {
        final var path = directory(tool.id(), tool.version(), tool.platform()).resolve(tool.executable()).normalize();
        if (!path.startsWith(root)) {
            throw new ToolException("the registry names an executable outside " + root + ": " + tool.executable());
        }
        return path;
    }

    /** Where the manifest of an installation is kept (next to its directory, so that removing the tool removes it). */
    Path manifestFile(final String id, final String version, final String platform) {
        return root.resolve(id).resolve(version).resolve(platform + ".manifest");
    }

    /**
     * Whether the executable on disk is the one that was installed.
     *
     * @return null if it is (or if the hash was not recorded: {@link #hashRecorded}); otherwise what is wrong
     */
    public String changedSinceInstall(final Installed tool) {
        final Path path;
        try {
            path = executable(tool);
        } catch (final ToolException e) {
            return e.getMessage();
        }
        if (!Files.isRegularFile(path)) {
            return "the executable " + path + " is gone";
        }
        if (tool.executableSha256() == null) {
            return null;
        }
        try {
            final var actual = io.github.potjerodekool.nabu.security.supply.Signatures.sha256(path);
            if (!actual.equals(tool.executableSha256())) {
                return "the executable " + path.getFileName() + " has changed since it was installed (sha256 " + actual + ", installed " + tool.executableSha256() + "); reinstall it";
            }
        } catch (final IOException e) {
            return "cannot read the executable " + path + ": " + e.getMessage();
        }
        return tool.treeSha256() == null ? null : changedTree(tool);
    }

    /** Whether any file under the install directory is not what was installed: a changed, added or removed one. null if the installation is as it was. */
    private String changedTree(final Installed tool) {
        final var dir = directory(tool.id(), tool.version(), tool.platform());
        try {
            final var current = TreeHash.manifest(dir);
            if (TreeHash.hash(current).equals(tool.treeSha256())) {
                return null;
            }
            final var file = manifestFile(tool.id(), tool.version(), tool.platform());
            String what = "";
            if (Files.isRegularFile(file)) {
                final var recorded = Files.readString(file, StandardCharsets.UTF_8);
                if (TreeHash.hash(recorded).equals(tool.treeSha256())) {
                    what = ": " + String.join(", ", TreeHash.differences(recorded, current, 3));
                }
            }
            return "the installation of " + tool.id() + " " + tool.version() + " has changed since it was installed" + what + "; reinstall it";
        } catch (final IOException e) {
            return "cannot read the installation of " + tool.id() + ": " + e.getMessage();
        }
    }

    /** False for a tool that was installed before the hash of the executable was recorded: its executable cannot be compared. */
    public static boolean hashRecorded(final Installed tool) {
        return tool.executableSha256() != null;
    }

    public void register(final Installed tool) {
        final var all = new ArrayList<Installed>(installed().stream().filter(i -> !i.id().equals(tool.id())).toList());
        all.add(tool);
        write(all);
    }

    /** Removes the tool, its files and its entry. @return false if it was not installed */
    public boolean remove(final String id) {
        final var all = new ArrayList<Installed>(installed());
        if (!all.removeIf(i -> i.id().equals(id))) {
            return false;
        }
        write(all);
        final var dir = root.resolve(id).normalize();
        if (dir.startsWith(root) && !dir.equals(root) && Files.isDirectory(dir)) {
            deleteTree(dir);
        }
        return true;
    }

    static void deleteTree(final Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (final var p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (final IOException e) {
            throw new ToolException("cannot remove " + dir + ": " + e.getMessage());
        }
    }

    private void write(final List<Installed> all) {
        final var tools = new ArrayList<Object>();
        for (final var t : all) {
            final var m = new LinkedHashMap<String, Object>();
            m.put("id", t.id());
            m.put("version", t.version());
            m.put("platform", t.platform());
            m.put("sha256", t.sha256());
            m.put("trust", t.trust().lower());
            m.put("installedAt", t.installedAt().toString());
            m.put("executable", t.executable());
            m.put("healthChecked", t.healthChecked());
            m.put("name", t.name());
            m.put("category", t.category());
            m.put("outputFile", t.outputFile());
            m.put("network", t.network());
            m.put("offline", t.offline());
            m.put("command", t.command());
            m.put("configArgs", t.configArgs());
            m.put("okExitCodes", t.okExitCodes());
            m.put("timeoutSeconds", t.timeoutSeconds());
            m.put("env", t.env());
            if (t.executableSha256() != null) {
                m.put("executableSha256", t.executableSha256());
            }
            m.put("healthCheck", t.healthCheck());
            m.put("fileTypes", t.fileTypes());
            if (!t.noResolveArgs().isEmpty()) {
                m.put("noResolveArgs", t.noResolveArgs());
            }
            if (!t.incompleteOutput().isEmpty()) {
                m.put("incompleteOutput", t.incompleteOutput());
            }
            if (t.data() != null) {
                final Map<String, Object> d = new LinkedHashMap<>();
                d.put("update", t.data().update());
                if (t.data().keyEnv() != null) {
                    d.put("keyEnv", t.data().keyEnv());
                }
                d.put("maxAgeDays", t.data().maxAgeDays());
                m.put("data", d);
            }
            m.put("outputFormat", t.outputFormat());
            if (t.catalogKey() != null) {
                m.put("catalogKey", t.catalogKey());
            }
            if (t.treeSha256() != null) {
                m.put("treeSha256", t.treeSha256());
            }
            tools.add(m);
        }
        final Map<String, Object> root = new LinkedHashMap<>();
        root.put("format", 1);
        root.put("tools", tools);
        try {
            Files.createDirectories(this.root);
            final var temporary = this.root.resolve("installed.json.tmp");
            Files.writeString(temporary, Json.write(root), StandardCharsets.UTF_8);
            Files.move(temporary, this.root.resolve("installed.json"), StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new ToolException("cannot write the registry of tools: " + e.getMessage());
        }
    }

    private static List<String> strings(final Object o) {
        final var result = new ArrayList<String>();
        for (final var s : JsonReader.array(o)) {
            result.add((String) s);
        }
        return result;
    }
}
