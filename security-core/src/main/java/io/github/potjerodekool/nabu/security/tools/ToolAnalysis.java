package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisCapabilities;
import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.AnalysisProvider;
import io.github.potjerodekool.nabu.security.AnalysisResult;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GatePhase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * An installed tool as an {@link AnalysisProvider}. It never throws for a problem of the tool: <b>everything that keeps the tool from
 * giving a full answer is an {@code incomplete} reason</b> (not installed, needs isolation that the runtime lacks, needs the network
 * while the run is offline, exit code that is not an ok one, timed out, output cut off, output that is not SARIF), so that a mandatory
 * gate is INCOMPLETE and never silently passes.
 */
public final class ToolAnalysis implements AnalysisProvider {

    private static final int MAX_OUTPUT = 32 * 1024 * 1024;
    private static final java.util.regex.Pattern RESOURCE = java.util.regex.Pattern.compile("\\{resource:([a-z0-9-]{1,60}\\.txt)}");

    private final String id;
    private final ToolStore store;
    private final ToolRuntime runtime;
    private final java.nio.file.Path configFile;
    private final java.nio.file.Path repository;
    private boolean resolveTransitive = true;
    private SecurityPlugins plugins;

    public ToolAnalysis(final String id, final ToolStore store, final ToolRuntime runtime) {
        this(id, store, runtime, null);
    }

    /** @param configFile the configuration that the policy gives the tool ({@code tools.config.<id>}), or null: the tool then uses what it finds itself */
    public ToolAnalysis(final String id, final ToolStore store, final ToolRuntime runtime, final java.nio.file.Path configFile) {
        this(id, store, runtime, configFile, null);
    }

    /** @param repository the local repository where {@code {artifacts}} looks for the files of {@code nabu.lock}; null for {@code ~/.nabu/repository} */
    public ToolAnalysis(final String id, final ToolStore store, final ToolRuntime runtime, final java.nio.file.Path configFile, final java.nio.file.Path repository) {
        this.repository = repository == null ? ArtifactFiles.defaultRepository() : repository;
        this.id = id;
        this.store = store;
        this.runtime = runtime;
        this.configFile = configFile;
    }

    /** Runs a tool that has {@code no-resolve-args} with them ({@code tools.resolve-transitive = false}); another tool runs as always. */
    public ToolAnalysis withoutTransitiveResolution() {
        resolveTransitive = false;
        return this;
    }

    /** The plugins that may read the output of the tool. */
    public ToolAnalysis withPlugins(final SecurityPlugins securityPlugins) {
        plugins = securityPlugins;
        return this;
    }

    /** Why the data of the tool cannot be used (none, or older than the tool allows), or null: a run on missing or old data is INCOMPLETE and never a pass. */
    private String dataProblem(final ToolStore.Installed tool) {
        if (tool.data() == null) {
            return "its command has {data} and its registry entry has no data (reinstall it)";
        }
        final var updated = store.dataUpdated(id);
        if (updated == null || !Files.isDirectory(store.dataDirectory(id))) {
            return "it has no data yet (nabu security tools update-data " + id + ")";
        }
        final var age = java.time.Duration.between(updated, java.time.Instant.now()).toDays();
        if (age > tool.data().maxAgeDays()) {
            return "its data is " + age + " days old, more than " + tool.data().maxAgeDays() + " (nabu security tools update-data " + id + ")";
        }
        return null;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public AnalysisCapabilities capabilities() {
        final var tool = store.find(id);
        return new AnalysisCapabilities(Set.of(), Set.of(), Set.of(GatePhase.values()), Set.of(id), tool == null ? Set.of() : Set.of(tool.platform()),
                tool != null && tool.offline());
    }

    @Override
    public AnalysisResult analyze(final AnalysisContext context) {
        final ToolStore.Installed tool;
        try {
            tool = store.find(id);
        } catch (final ToolException e) {
            return AnalysisResult.incomplete(id + ": " + e.getMessage());
        }
        if (tool == null) {
            return AnalysisResult.incomplete(id + " is not installed (nabu security tools install " + id + ")");
        }
        if (OutputFormats.NONE.equals(tool.outputFormat())) {
            return AnalysisResult.incomplete(id + " reports no findings (it is installed and pinned, not a scanner); it was not run");
        }
        final var revoked = new Revocations(store.root()).problem(tool);
        if (revoked != null) {
            return AnalysisResult.incomplete(revoked + "; it was not run");
        }
        final var changed = store.changedSinceInstall(tool);
        if (changed != null) {
            return AnalysisResult.incomplete(id + ": " + changed + "; it was not run");
        }
        if (tool.trust().needsIsolation() && !runtime.isolates()) {
            return AnalysisResult.incomplete(id + " is not verified and the " + runtime.name() + " runtime does not isolate; it was not run");
        }
        if (context.offline() && tool.network() && !tool.offline()) {
            return AnalysisResult.incomplete(id + " needs the network and this run is offline");
        }
        if (configFile != null && !Files.isRegularFile(configFile)) {
            return AnalysisResult.incomplete(id + ": the configuration " + configFile + " that the policy gives it does not exist");
        }
        final boolean needsConfig = tool.command().stream().anyMatch(a -> a.contains("{config}"));
        if (needsConfig && configFile == null) {
            return AnalysisResult.incomplete(id + " cannot run without a configuration (for Semgrep: a rules file) and the policy gives none (tools.config); it was not run");
        }
        if (configFile != null && tool.configArgs().isEmpty() && !needsConfig) {
            return AnalysisResult.incomplete(id + ": the policy gives it a configuration, and this tool takes none (its catalog entry has no config-args)");
        }
        final var category = category(tool.category());
        final var outDir = outputDirectory();
        java.nio.file.Path staged = null;
        try {
            final var outFile = outDir.resolve("result." + OutputFormats.extension(tool.outputFormat()));
            final var arguments = new ArrayList<String>();
            final boolean wantsFiles = tool.command().contains("{files}");
            final var files = wantsFiles ? ProjectFiles.find(context.projectRoot(), tool.fileTypes(), id) : List.<java.nio.file.Path>of();
            if (wantsFiles && files.isEmpty()) {
                // nothing of the kind this tool looks at (no Dockerfile for a Dockerfile linter): there is nothing to find, and the tool is not started
                return AnalysisResult.complete(List.of());
            }
            final boolean wantsData = tool.command().contains("{data}");
            if (wantsData) {
                final var problem = dataProblem(tool);
                if (problem != null) {
                    return AnalysisResult.incomplete(id + ": " + problem + "; it was not run");
                }
            }
            final boolean wantsDirectory = tool.command().contains(ArtifactFiles.DIRECTORY);
            final boolean wantsArtifacts = wantsDirectory || tool.command().stream().anyMatch(a -> ArtifactFiles.flagOf(a) != null);
            final var artifacts = wantsArtifacts ? ArtifactFiles.find(context.projectRoot(), repository, id) : List.<java.nio.file.Path>of();
            if (wantsArtifacts && artifacts.isEmpty()) {
                // no nabu.lock, or none of the files it names: nothing to look at, and the tool is not started
                return AnalysisResult.complete(List.of());
            }
            if (wantsDirectory) {
                // not the output directory, which the tool may write to
                staged = Files.createTempDirectory("nabu-tool-artifacts").toRealPath();
                ArtifactFiles.stage(artifacts, repository, staged);
            }
            final var classes = tool.command().contains(ProjectClasses.CLASSES) ? ProjectClasses.find(context.projectRoot(), id) : null;
            if (classes != null) {
                if (!classes.missing().isEmpty()) {
                    return AnalysisResult.incomplete(id + ": there are no classes of " + String.join(", ", classes.missing()) + " (build the project first); it was not run");
                }
                if (classes.directories().isEmpty()) {
                    return AnalysisResult.complete(List.of());
                }
            }
            final var executables = tool.command().contains(ProjectClasses.EXECUTABLES) ? ProjectClasses.executables(context.projectRoot(), id) : null;
            if (executables != null && executables.isEmpty()) {
                return AnalysisResult.complete(List.of());
            }
            for (final var a : tool.command()) {
                if (a.equals(ProjectClasses.EXECUTABLES)) {
                    final var file = outDir.resolve("executables.txt");
                    Files.write(file, executables.stream().map(java.nio.file.Path::toString).toList());
                    arguments.add(file.toString());
                    continue;
                }
                if (a.equals(ProjectClasses.CLASSES)) {
                    classes.directories().forEach(f -> arguments.add(f.toString()));
                    continue;
                }
                if (a.equals(ProjectClasses.SOURCES)) {
                    arguments.add(ProjectClasses.find(context.projectRoot(), id).sources().stream().map(java.nio.file.Path::toString)
                            .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
                    continue;
                }
                if (a.equals(ProjectClasses.CLASSPATH)) {
                    final var file = outDir.resolve("classpath.txt");
                    Files.write(file, ArtifactFiles.find(context.projectRoot(), repository, id).stream()
                            .filter(f -> f.toString().endsWith(".jar")).map(java.nio.file.Path::toString).toList());
                    arguments.add(file.toString());
                    continue;
                }
                if (a.equals(ArtifactFiles.DIRECTORY)) {
                    arguments.add(staged.toString());
                    continue;
                }
                if (a.equals("{files}")) {
                    files.forEach(f -> arguments.add(f.toString()));
                    continue;
                }
                if (a.equals("{data}")) {
                    arguments.add(store.dataDirectory(id).toString());
                    continue;
                }
                final var flag = ArtifactFiles.flagOf(a);
                if (flag != null) {
                    artifacts.forEach(f -> {
                        if (!flag.isEmpty()) {
                            arguments.add(flag);
                        }
                        arguments.add(f.toString());
                    });
                    continue;
                }
                arguments.add(resources(a, outDir).replace("{input}", context.projectRoot().toAbsolutePath().toString()).replace("{output}", outFile.toString())
                        .replace("{config}", configFile == null ? "" : configFile.toAbsolutePath().toString()));
            }
            if (!resolveTransitive) {
                arguments.addAll(tool.noResolveArgs());
            }
            if (configFile != null && !needsConfig) {
                for (final var a : tool.configArgs()) {
                    arguments.add(a.replace("{config}", configFile.toAbsolutePath().toString()));
                }
            }
            final ToolRuntime.RunResult result;
            try {
                result = runtime.run(new ToolRuntime.RunRequest(store.executable(tool), arguments, tool.env(), tool.timeoutSeconds(), MAX_OUTPUT,
                        store.directory(tool.id(), tool.version(), tool.platform()), outDir, tool.network()));
            } catch (final ToolException e) {
                return AnalysisResult.incomplete(id + ": " + e.getMessage());
            }
            if (result.timedOut()) {
                return AnalysisResult.incomplete(id + " did not finish in " + tool.timeoutSeconds() + " seconds and was stopped");
            }
            if (!tool.okExitCodes().contains(result.exitCode())) {
                return AnalysisResult.incomplete(id + " exited with " + result.exitCode() + (result.stderr().isBlank() ? "" : ": " + SarifAdapter.clean(firstLine(result.stderr()), 300)));
            }
            final String text;
            if (tool.outputFile()) {
                if (!Files.isRegularFile(outFile)) {
                    return AnalysisResult.incomplete(id + " did not write its result");
                }
                if (Files.size(outFile) > MAX_OUTPUT) {
                    return AnalysisResult.incomplete(id + " wrote more than " + MAX_OUTPUT + " bytes; the result is not used");
                }
                text = Files.readString(outFile, StandardCharsets.UTF_8);
            } else {
                if (result.truncated()) {
                    return AnalysisResult.incomplete(id + " wrote more than " + MAX_OUTPUT + " bytes; the result is not used");
                }
                text = result.stdout();
            }
            final var findings = OutputFormats.parse(tool.outputFormat(), text, id, category, context.projectRoot(),
                    !wantsArtifacts ? List.of() : List.of(wantsDirectory ? staged : repository.toAbsolutePath().normalize()), plugins);
            // an ok exit code is not enough for a tool that says itself that it did not look at everything: what it found stands, but the run is not complete
            final var gap = result.stderr().lines().filter(line -> tool.incompleteOutput().stream().anyMatch(line::contains)).findFirst();
            return gap.map(line -> new AnalysisResult(findings, List.of(id + " did not look at everything: " + SarifAdapter.clean(line.trim(), 300))))
                    .orElseGet(() -> AnalysisResult.complete(findings));
        } catch (final ToolException e) {
            return AnalysisResult.incomplete(e.getMessage());
        } catch (final IOException | RuntimeException e) {
            return AnalysisResult.incomplete(id + ": " + e.getMessage());
        } finally {
            ToolStore.deleteTree(outDir);
            if (staged != null) {
                ToolStore.deleteTree(staged);
            }
        }
    }

    /** {@code {resource:name}}: a file that comes with Nabu (not with the tool), written where the tool can read it. */
    private static String resources(final String argument, final java.nio.file.Path directory) throws IOException {
        final var m = RESOURCE.matcher(argument);
        if (!m.find()) {
            return argument;
        }
        final var file = directory.resolve(m.group(1));
        try (var in = ToolAnalysis.class.getResourceAsStream(m.group(1))) {
            if (in == null) {
                throw new ToolException("Nabu has no file " + m.group(1) + " that the command of the tool asks for (the catalog is newer than this Nabu)");
            }
            Files.copy(in, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return argument.substring(0, m.start()) + file + argument.substring(m.end());
    }

    private static java.nio.file.Path outputDirectory() {
        try {
            return Files.createTempDirectory("nabu-tool-out");
        } catch (final IOException e) {
            throw new ToolException("cannot make an output directory: " + e.getMessage());
        }
    }

    private static String firstLine(final String text) {
        final var i = text.indexOf('\n');
        return i < 0 ? text.trim() : text.substring(0, i).trim();
    }

    private static FindingCategory category(final String name) {
        try {
            return FindingCategory.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            return FindingCategory.CODE;
        }
    }
}
