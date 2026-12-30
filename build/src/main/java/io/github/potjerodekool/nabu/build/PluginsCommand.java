package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.ProjectException;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.PluginDeclaration;
import io.github.potjerodekool.tools.model.Project;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code nabu plugins}: finds plugins in the marketplace, and adds, removes and updates them in {@code project.toml}, {@code module.toml} and
 * {@code nabu.lock}. The next build resolves and checks what changed.
 */
final class PluginsCommand {

    static final String USAGE = """
            usage: nabu plugins <command>

              search <text>                  plugins of the marketplace
              info <id>                      one plugin, its key and its versions
              list                           the plugins of the project
              add <id|group:artifact>[@version] [--module <name>]
                                             add to project.toml (every module), or to the module.toml of one module
              remove <id|group:artifact> [--module <name>]
              update [<id>] [--accept-key <key>]
                                             take the newest versions of the marketplace plugins

              --project <file>               the project.toml (default: the one of this directory or above)

            The marketplace is https://potjerodekool.ddns.net/marketplace-api. Another one: NABU_MARKETPLACE_URL,
            or url in [marketplace] of ~/.nabu/settings.toml.
            """;

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*(:[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*)?");
    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z._+-]*");

    private final Path workingDirectory;
    private final Path nabuHome;
    private final Map<String, String> environment;
    private final Transport transport;
    private final PrintStream out;

    PluginsCommand(final Path workingDirectory, final Path nabuHome, final Map<String, String> environment, final Transport transport,
                   final PrintStream out) {
        this.workingDirectory = workingDirectory;
        this.nabuHome = nabuHome;
        this.environment = environment;
        this.transport = transport;
        this.out = out;
    }

    private record Arguments(String command, String operand, String module, String acceptKey, Path project) {
    }

    /** A place where a plugin is declared. {@code module} is null for project.toml. */
    private record Place(Path file, String table, String module, PluginDeclaration plugin) {
    }

    /** @return the exit code; 2 and the usage for wrong arguments is up to the caller, which catches {@link IllegalArgumentException} */
    int execute(final List<String> args) {
        if (args.isEmpty() || args.contains("-h") || args.contains("--help")) {
            out.print(USAGE);
            return 0;
        }
        final Arguments a = parse(args);
        try {
            switch (a.command()) {
                case "search" -> search(a.operand());
                case "info" -> info(a.operand());
                case "list" -> list(a);
                case "add" -> add(a);
                case "remove" -> remove(a);
                case "update" -> update(a);
                default -> throw new IllegalStateException(a.command());
            }
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        return 0;
    }

    private static Arguments parse(final List<String> args) {
        final String command = args.getFirst();
        if (!List.of("search", "info", "list", "add", "remove", "update").contains(command)) {
            throw new IllegalArgumentException("unknown command: plugins " + command);
        }
        String operand = null;
        String module = null;
        String acceptKey = null;
        Path project = null;
        for (int i = 1; i < args.size(); i++) {
            final String a = args.get(i);
            if (a.equals("--module") || a.equals("--accept-key") || a.equals("--project") || a.equals("-p")) {
                if (++i >= args.size()) {
                    throw new IllegalArgumentException(a + " needs a value");
                }
                if (a.equals("--module")) {
                    module = args.get(i);
                } else if (a.equals("--accept-key")) {
                    acceptKey = args.get(i);
                } else {
                    project = Path.of(args.get(i));
                }
            } else if (a.startsWith("-") || operand != null) {
                throw new IllegalArgumentException("unexpected argument: " + a);
            } else {
                operand = a;
            }
        }
        if (operand == null && !command.equals("list") && !command.equals("update")) {
            throw new IllegalArgumentException("plugins " + command + " needs an argument");
        }
        if (acceptKey != null && (operand == null || !command.equals("update") && !command.equals("add"))) {
            throw new IllegalArgumentException("--accept-key goes with add, or with update of one plugin");
        }
        return new Arguments(command, operand, module, acceptKey, project);
    }

    private Marketplace marketplace() {
        return Marketplace.of(nabuHome.resolve("settings.toml"), environment, transport);
    }

    private void search(final String text) {
        final List<Marketplace.Hit> hits = marketplace().search(text);
        if (hits.isEmpty()) {
            out.println("no plugin found");
        }
        hits.forEach(h -> out.println(h.id() + "  [" + h.kind() + "]  " + h.name() + ": " + h.description().replace('\n', ' ')));
    }

    private void info(final String id) {
        final Marketplace.Plugin p = marketplace().plugin(id);
        out.println(p.id() + "  [" + p.kind() + "]  " + p.name());
        out.println(p.description());
        out.println("source: " + (p.source().equals("maven") ? p.coordinates() + " in " + p.repositoryUrl() : "GitHub releases of " + p.githubRepository()));
        out.println("key: " + p.lockKey());
        out.println("versions: " + String.join(", ", p.releases().stream().map(Marketplace.Release::version).toList()));
    }

    private Path projectFile(final Arguments a) {
        if (a.project() != null) {
            return workingDirectory.resolve(a.project()).toAbsolutePath().normalize();
        }
        for (Path dir = workingDirectory.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("project.toml"))) {
                return dir.resolve("project.toml");
            }
        }
        throw new BuildException("there is no project.toml in " + workingDirectory + " or above it");
    }

    private static List<Place> places(final Path projectFile, final Project project) {
        final List<Place> places = new ArrayList<>();
        project.plugins().forEach(p -> places.add(new Place(projectFile, "plugins", null, p)));
        project.pluginManagement().forEach(p -> places.add(new Place(projectFile, "plugin-management", null, p)));
        for (final Module module : project.modules()) {
            module.plugins().forEach(p -> places.add(new Place(module.directory().resolve("module.toml"), "plugins", module.name(), p)));
        }
        return places;
    }

    private void list(final Arguments a) {
        final Path projectFile = projectFile(a);
        final LockFile lock = lock(projectFile);
        final List<Place> places = places(projectFile, Parser.parseProject(projectFile));
        if (places.isEmpty()) {
            out.println("the project declares no plugins");
        }
        for (final Place place : places) {
            final PluginDeclaration p = place.plugin();
            final LockFile.LockedPlugin locked = p.version() == null ? null : lock.plugin(p.key(), p.version());
            out.println(p.key() + (p.version() == null ? "" : "@" + p.version()) + (p.enabled() ? "" : " (switched off)") + "  "
                    + (place.module() == null ? "project.toml [" + place.table() + "]" : "module " + place.module())
                    + (locked == null ? "" : "  key " + locked.key()));
        }
    }

    private void add(final Arguments a) {
        final String[] operand = a.operand().split("@", -1);
        final String id = operand[0];
        String version = operand.length == 2 ? operand[1] : null;
        if (operand.length > 2 || !ID.matcher(id).matches() || version != null && !VERSION.matcher(version).matches()) {
            throw new BuildException("expected <id> or <group:artifact>, with an optional @version: " + a.operand());
        }
        final Path projectFile = projectFile(a);
        final Project project = Parser.parseProject(projectFile);
        final Path file = a.module() == null ? projectFile : module(project, a.module()).directory().resolve("module.toml");
        if (places(projectFile, project).stream().anyMatch(p -> p.file().equals(file) && p.table().equals("plugins") && p.plugin().key().equals(id))) {
            throw new BuildException(id + " is declared there already; use nabu plugins update");
        }

        LockFile lock = lock(projectFile);
        final List<String> notices = new ArrayList<>();
        if (!id.contains(":")) {
            if (version == null) {
                version = marketplace().plugin(id).releases().stream().map(Marketplace.Release::version).findFirst()
                        .filter(v -> VERSION.matcher(v).matches())
                        .orElseThrow(() -> new BuildException("the marketplace has no checked version of " + id));
            }
            lock = new MarketplaceLock(marketplace(), nabuHome).record(lock, id, version, a.acceptKey(), notices);
        } else if (version == null) {
            throw new BuildException("give a version: " + id + "@<version>");
        }

        change(projectFile, file, TomlEdit.add(TomlEdit.read(file), "plugins", id, version));
        save(projectFile, lock);
        notices.forEach(out::println);
        out.println("added " + id + " " + version + " to " + projectFile.getParent().relativize(file));
    }

    private void remove(final Arguments a) {
        final String id = a.operand();
        final Path projectFile = projectFile(a);
        final Project project = Parser.parseProject(projectFile);
        final Path file = a.module() == null ? projectFile : module(project, a.module()).directory().resolve("module.toml");
        final String text = TomlEdit.remove(TomlEdit.read(file), "plugins", id);
        if (text == null) {
            throw new BuildException("there is no line for " + id + " in [plugins] of " + file);
        }
        change(projectFile, file, text);
        final boolean stillUsed = places(projectFile, Parser.parseProject(projectFile)).stream().anyMatch(p -> p.plugin().key().equals(id));
        final LockFile lock = lock(projectFile);
        save(projectFile, stillUsed ? lock : lock.withPlugins(lock.plugins().stream().filter(p -> !p.id().equals(id)).toList()));
        out.println("removed " + id + " from " + projectFile.getParent().relativize(file));
        if (!stillUsed && !lock.pins().isEmpty()) {
            out.println("the pins in nabu.lock are kept: nabu security deps keys lists them");
        }
    }

    private void update(final Arguments a) {
        final Path projectFile = projectFile(a);
        final List<Place> places = places(projectFile, Parser.parseProject(projectFile)).stream()
                .filter(p -> p.plugin().marketplace() && p.plugin().version() != null)
                .filter(p -> a.operand() == null || p.plugin().key().equals(a.operand()))
                .toList();
        if (places.isEmpty()) {
            if (a.operand() != null) {
                throw new BuildException("the project has no marketplace plugin " + a.operand() + " with a version");
            }
            out.println("the project has no marketplace plugins");
            return;
        }
        final Set<String> ids = new LinkedHashSet<>();
        places.forEach(p -> ids.add(p.plugin().key()));

        // everything that can be refused comes first: nothing is written when a key changed
        LockFile lock = lock(projectFile);
        final List<String> notices = new ArrayList<>();
        final MarketplaceLock marketplaceLock = new MarketplaceLock(marketplace(), nabuHome);
        final Map<Path, String> files = new java.util.LinkedHashMap<>();
        final List<String> changes = new ArrayList<>();
        for (final String id : ids) {
            final List<Marketplace.Release> releases = marketplace().plugin(id).releases();
            if (releases.isEmpty()) {
                throw new BuildException("the marketplace has no checked version of " + id);
            }
            final String newest = releases.getFirst().version();
            if (!VERSION.matcher(newest).matches()) {
                throw new BuildException(id + ": not a version: " + newest);
            }
            lock = marketplaceLock.record(lock, id, newest, a.acceptKey(), notices);
            for (final Place place : places) {
                final String old = place.plugin().version();
                if (!place.plugin().key().equals(id) || old.equals(newest)) {
                    continue;
                }
                final String text = TomlEdit.setVersion(files.computeIfAbsent(place.file(), TomlEdit::read), place.table(), id, old, newest);
                if (text == null) {
                    throw new BuildException("change the version of " + id + " in " + place.file() + " by hand: it is not on one line");
                }
                files.put(place.file(), text);
                changes.add(id + " " + old + " -> " + newest);
            }
            // the lines of the versions that nothing uses any longer
            lock = lock.withPlugins(lock.plugins().stream().filter(p -> !p.id().equals(id) || p.version().equals(newest)).toList());
        }
        files.forEach((file, text) -> change(projectFile, file, text));
        save(projectFile, lock);
        notices.forEach(out::println);
        if (changes.isEmpty()) {
            out.println("the marketplace plugins are up to date");
        }
        changes.forEach(out::println);
    }

    private static Module module(final Project project, final String name) {
        return project.modules().stream().filter(m -> m.name().equals(name)).findFirst()
                .orElseThrow(() -> new BuildException("the project has no module " + name));
    }

    /** Writes a toml file, and puts it back when the project cannot be read with it. */
    private static void change(final Path projectFile, final Path file, final String text) {
        final String old = TomlEdit.read(file);
        TomlEdit.write(file, text);
        try {
            Parser.parseProject(projectFile);
        } catch (final ProjectException e) {
            TomlEdit.write(file, old);
            throw new BuildException("not changed, " + file + " would not be readable: " + e.getMessage(), e);
        }
    }

    private static LockFile lock(final Path projectFile) {
        final Path lock = projectFile.resolveSibling(LockFile.NAME);
        return Files.isRegularFile(lock) ? LockFile.read(lock) : LockFile.empty();
    }

    /** The entries of the plugins of the modules are dropped, so that the next build resolves them again. */
    private static void save(final Path projectFile, final LockFile lock) {
        final LockFile result = lock.without(m -> m.name().endsWith(WorkspaceBuilder.PLUGINS));
        final Path file = projectFile.resolveSibling(LockFile.NAME);
        if (Files.isRegularFile(file) || !result.plugins().isEmpty()) {
            result.write(file);
        }
    }
}
