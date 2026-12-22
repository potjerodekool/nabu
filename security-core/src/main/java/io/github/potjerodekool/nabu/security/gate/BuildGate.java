package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.SecurityReport;
import io.github.potjerodekool.nabu.security.osv.OsvStore;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityCommand;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityScan;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.ExemptionEvaluation;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.policy.PolicyResolver;
import io.github.potjerodekool.nabu.security.report.JsonReport;
import io.github.potjerodekool.nabu.security.sbom.Bom;
import io.github.potjerodekool.nabu.security.sbom.CycloneDx;
import io.github.potjerodekool.nabu.security.sbom.SbomGenerator;
import io.github.potjerodekool.nabu.security.supply.Provenance;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.ProjectException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The gate of a phase for the modules of a project, as {@code nabu build} and {@code nabu security gate} run it: the effective policy,
 * the SBOM of every module, the vulnerability check against the local data, the exceptions, the judgement. The report is written to
 * {@code target/nabu/security/last-gate.json} of the project ({@code nabu security status} shows it).
 *
 * <p><b>The gate is only active in a project that has a security policy</b>: the {@code [security]} table of {@code project.toml}, the
 * organization file or the developer's file. Without any of them Nabu Secure does nothing, so that a build that never asked for it does
 * not start to fail for want of vulnerability data. With one, the defaults of the policy apply (the build gate is mandatory) unless it
 * says otherwise.
 *
 * <p>What the gate does not check: the parts of a native executable that are not in the lock (the C runtime, the toolchain's libraries)
 * are left out of the check and said so in the report; the check of an executable belongs to the release gate.
 */
public final class BuildGate {

    public static final String LAST_RESULT = "target/nabu/security/last-gate.json";

    /**
     * @param active     false if the project has no security policy: nothing was checked
     * @param judgement  the judgement (null if not active)
     * @param report     the full report (null if not active)
     * @param policy     the effective policy (null if not active)
     */
    public record Result(boolean active, GateEngine.Judgement judgement, SecurityReport report, EffectivePolicy policy) {

        public boolean blocks() {
            return active && judgement.blocks();
        }

        static Result inactive() {
            return new Result(false, null, null, null);
        }
    }

    private BuildGate() {
    }

    /**
     * @param projectDirectory the directory of {@code project.toml}
     * @param modules          the modules to check, or null for all
     * @param nabuHome         {@code ~/.nabu}
     * @param dataOverride     the vulnerability data, or null for the default place
     */
    public static Result run(final Path projectDirectory, final List<String> modules, final GatePhase phase, final Path nabuHome,
                             final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now) {
        final var layers = PolicyFiles.layers(projectDirectory, nabuHome, environment);
        if (layers.isEmpty()) {
            return Result.inactive();
        }
        final var policy = PolicyResolver.resolve(layers);
        final var findings = new ArrayList<SecurityFinding>();
        final var incomplete = new LinkedHashSet<String>();
        final var problems = new ArrayList<ExemptionEvaluation.Problem>();
        final var notes = new ArrayList<String>();
        final var data = new LinkedHashMap<String, String>();

        final var failures = new ArrayList<String>();
        final var names = modules != null ? modules : SbomGenerator.moduleNames(projectDirectory);
        allowedRepositories(projectDirectory, names, policy, failures);
        if (policy.enabled("dependency-scan")) {
            final var store = new OsvStore(VulnerabilityCommand.dataDirectory(nabuHome, environment, dataOverride));
            final var database = store.state().isEmpty() ? null : store.load();
            final var unusedByExemption = new LinkedHashMap<Object, Integer>();
            final var unusedMessage = new LinkedHashMap<Object, ExemptionEvaluation.Problem>();
            boolean leftOutNative = false;
            for (final var name : names) {
                final var full = SbomGenerator.generate(projectDirectory, name, new SbomGenerator.Options(toolVersion, now, false, ""));
                final var bom = withoutNative(full);
                leftOutNative |= bom.components().size() != full.components().size();
                final var outcome = VulnerabilityScan.scan(bom, database, policy.maxVulnerabilityDataAgeDays(), now);
                data.putAll(outcome.data());
                incomplete.addAll(outcome.result().incomplete());
                final var evaluation = ExemptionEvaluation.evaluate(policy, outcome.result().findings(), "module:" + name,
                        now.atZone(ZoneOffset.UTC).toLocalDate());
                for (final var finding : evaluation.findings()) {
                    findings.add(prefixed(finding, name, names.size() > 1));
                }
                for (final var problem : evaluation.problems()) {
                    if (problem.kind() == ExemptionEvaluation.Kind.UNUSED) {
                        unusedByExemption.merge(problem.exemption(), 1, Integer::sum);
                        unusedMessage.putIfAbsent(problem.exemption(), problem);
                    } else if (!problems.stream().anyMatch(p -> p.exemption() == problem.exemption() && p.kind() == problem.kind())) {
                        problems.add(problem);
                    }
                }
            }
            // an exception is unused only if no module of this check has the finding
            for (final var entry : unusedByExemption.entrySet()) {
                if (entry.getValue() == names.size()) {
                    problems.add(unusedMessage.get(entry.getKey()));
                }
            }
            if (leftOutNative) {
                notes.add("not checked by the build gate: the parts of a native executable that are not in nabu.lock (C runtime, toolchain libraries)");
            }
        } else {
            notes.add("the vulnerability check is switched off: analysis.dependency-scan is false (" + policy.origin("analysis.dependency-scan") + ")");
        }
        if (phase == GatePhase.RELEASE) {
            release(projectDirectory, names, policy, toolVersion, now, incomplete, notes, failures);
        }

        final var judgement = GateEngine.judge(policy, phase, findings, new ArrayList<>(incomplete), problems, notes, failures);
        final var report = new SecurityReport("nabu", toolVersion, now, judgement.findings(), List.of(judgement.gate()),
                new ArrayList<>(incomplete), data);
        try {
            final var file = projectDirectory.resolve(LAST_RESULT);
            Files.createDirectories(file.getParent());
            Files.writeString(file, JsonReport.write(report));
        } catch (final IOException e) {
            incomplete.add("the result could not be written to " + LAST_RESULT + ": " + e.getMessage());
            return new Result(true, GateEngine.judge(policy, phase, findings, new ArrayList<>(incomplete), problems, notes, failures), report, policy);
        }
        return new Result(true, judgement, report, policy);
    }

    /**
     * The release gate: the SBOM and the provenance of every module (made here when the policy asks for them and the policy does not ask for
     * a signature; a signed file is never made again, because a new file would not be the one that was signed), and, if the policy asks
     * for signatures, a valid signature of a trusted key on the jar, the SBOM and the provenance.
     */
    private static void release(final Path projectDirectory, final List<String> names, final EffectivePolicy policy, final String toolVersion,
                                final Instant now, final java.util.Set<String> incomplete, final List<String> notes, final List<String> failures) {
        final boolean signed = policy.requireSignature();
        for (final var name : names) {
            final var sbomFile = projectDirectory.resolve("target/nabu/security").resolve(name + ".cdx.json");
            final var provenanceFile = Provenance.file(projectDirectory, name);
            try {
                if (policy.requireSbom() && !signed) {
                    final var bom = SbomGenerator.generate(projectDirectory, name, new SbomGenerator.Options(toolVersion, now, true, System.getProperty("os.name", "")));
                    Files.createDirectories(sbomFile.getParent());
                    Files.writeString(sbomFile, CycloneDx.write(bom));
                    notes.add("SBOM of " + name + ": " + projectDirectory.relativize(sbomFile).toString().replace('\\', '/')
                            + (bom.incompleteComponents().isEmpty() ? "" : " (incomplete: " + bom.incompleteComponents().size() + " components, see nabu:incomplete)"));
                }
                if (policy.requireProvenance() && !signed) {
                    notes.add("provenance of " + name + ": " + projectDirectory.relativize(Provenance.write(projectDirectory, name, toolVersion, now,
                            System.getenv())).toString().replace('\\', '/'));
                }
            } catch (final IOException | RuntimeException e) {
                incomplete.add("the SBOM or provenance of " + name + " could not be made: " + e.getMessage());
            }
            if (signed) {
                final var files = new ArrayList<Path>();
                try {
                    final var module = Parser.parseProject(projectDirectory.resolve("project.toml")).modules().stream()
                            .filter(m -> m.name().equals(name)).findFirst().orElseThrow();
                    files.add(module.directory().resolve("target/nabu").resolve(module.name() + "-" + module.version() + ".jar"));
                } catch (final RuntimeException e) {
                    incomplete.add("the jar of " + name + " could not be located: " + e.getMessage());
                }
                if (policy.requireSbom()) {
                    files.add(sbomFile);
                }
                if (policy.requireProvenance()) {
                    files.add(provenanceFile);
                }
                for (final var file : files) {
                    final var result = Signatures.verify(file, null, policy.trustedKeys());
                    if (result.valid()) {
                        notes.add(result.message());
                    } else {
                        failures.add(name + ": " + result.status().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + ": " + result.message()
                                + (result.status() == Signatures.Status.MISSING ? " (nabu security sbom, provenance and sign make them)" : ""));
                    }
                }
            } else if (policy.requireProvenance() && !Files.exists(provenanceFile)) {
                failures.add(name + ": no provenance");
            }
        }
    }

    /** Every repository that a module uses must be one of the allowed prefixes, when the policy names any. */
    private static void allowedRepositories(final Path projectDirectory, final List<String> names, final EffectivePolicy policy,
                                            final List<String> failures) {
        final var allowed = policy.allowedRepositories();
        if (allowed.isEmpty()) {
            return;
        }
        try {
            final var project = Parser.parseProject(projectDirectory.resolve("project.toml"));
            final var used = new java.util.LinkedHashMap<String, String>();
            project.repositories().forEach(r -> used.putIfAbsent(r.name(), r.url()));
            for (final var module : project.modules()) {
                if (names.contains(module.name())) {
                    module.repositories().forEach(r -> used.putIfAbsent(r.name(), r.url()));
                }
            }
            for (final var repository : used.entrySet()) {
                if (allowed.stream().noneMatch(prefix -> repository.getValue().startsWith(prefix))) {
                    failures.add("the repository " + repository.getKey() + " (" + repository.getValue() + ") is not allowed by dependencies.allowed-repositories ("
                            + policy.origin("dependencies.allowed-repositories") + ")");
                }
            }
        } catch (final ProjectException e) {
            failures.add("the repositories cannot be checked: " + e.getMessage());
        }
    }

    private static Bom withoutNative(final Bom bom) {
        return new Bom(bom.subject(), bom.components().stream().filter(c -> !c.properties().containsKey("nabu:linked-into")).toList(),
                bom.dependsOn(), bom.toolName(), bom.toolVersion(), bom.timestamp(), bom.properties());
    }

    private static SecurityFinding prefixed(final SecurityFinding f, final String module, final boolean several) {
        if (!several) {
            return f;
        }
        return new SecurityFinding(module + ":" + f.id(), f.ruleId(), f.category(), f.severity(), f.confidence(), f.title(), f.description(),
                f.location(), f.componentId(), f.vulnerabilityId(), f.sourceTool(), f.fingerprint(), f.references(), f.status(),
                f.remediation(), f.originalResult());
    }

    /** What {@code nabu security status} shows: the last report as it was written, or null. */
    public static String lastResult(final Path projectDirectory) throws IOException {
        final var file = projectDirectory.resolve(LAST_RESULT);
        return Files.exists(file) ? Files.readString(file) : null;
    }
}
