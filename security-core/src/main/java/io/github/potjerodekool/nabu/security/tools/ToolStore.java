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
     * @param healthChecked false if the health check was not run (a tool that is not verified is not started without isolation)
     */
    public record Installed(String id, String version, String platform, String sha256, Trust trust, Instant installedAt, String executable,
                            boolean healthChecked, String name, String category, boolean outputFile, boolean network, boolean offline,
                            List<String> command, List<String> configArgs, List<Integer> okExitCodes, int timeoutSeconds, List<String> env) {

        public Installed {
            command = List.copyOf(command);
            configArgs = List.copyOf(configArgs);
            okExitCodes = List.copyOf(okExitCodes);
            env = List.copyOf(env);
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
                        strings(m.get("env"))));
            }
            return result;
        } catch (final IOException | RuntimeException e) {
            if (e instanceof ToolException te) {
                throw te;
            }
            throw new ToolException(file + " cannot be read (" + e.getMessage() + "): reinstall the tools");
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
