package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.supply.SignatureCheck;
import io.github.potjerodekool.nabu.security.policy.PolicyLayer;
import io.github.potjerodekool.nabu.security.audit.AuditLog;
import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.SecurityReport;
import io.github.potjerodekool.nabu.security.osv.KevStore;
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
import io.github.potjerodekool.nabu.security.sbom.LockFileReader;
import io.github.potjerodekool.nabu.security.sbom.SbomGenerator;
import io.github.potjerodekool.nabu.security.sbom.SbomReader;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.nabu.security.supply.Provenance;
import io.github.potjerodekool.nabu.security.supply.Reproducibility;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.nabu.security.tools.Installer;
import io.github.potjerodekool.nabu.security.tools.LocalProcessRuntime;
import io.github.potjerodekool.nabu.security.tools.ToolException;
import io.github.potjerodekool.nabu.security.tools.ToolPins;
import io.github.potjerodekool.nabu.security.tools.ToolAnalysis;
import io.github.potjerodekool.nabu.security.tools.ToolRuntime;
import io.github.potjerodekool.nabu.security.tools.ToolStore;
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
        return run(projectDirectory, modules, phase, nabuHome, environment, dataOverride, toolVersion, now,
                io.github.potjerodekool.nabu.security.tools.ToolRuntimes.fromEnvironment(environment));
    }

    /**
     * The gate of an ordinary build ({@code nabu build}, {@code test}, {@code run}, {@code native}), before anything is compiled: the build gate
     * without the expensive checks, the external tools of the policy, which {@code nabu security analyze}, {@code gate build} and the release gate
     * run. What is left out is said in the reasons, so that a pass is not read as more than it is. With {@code gates.build.full = true} the build
     * runs the whole gate with {@link #run} once the classes are there, and nothing is said to be left out.
     */
    public static Result runForBuild(final Path projectDirectory, final List<String> modules, final Path nabuHome,
                                     final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now) {
        return evaluate(projectDirectory, modules, GatePhase.BUILD, nabuHome, environment, dataOverride, toolVersion, now,
                io.github.potjerodekool.nabu.security.tools.ToolRuntimes.fromEnvironment(environment), true);
    }

    /** @param runtime where the external tools of the policy run */
    public static Result run(final Path projectDirectory, final List<String> modules, final GatePhase phase, final Path nabuHome,
                             final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now,
                             final ToolRuntime runtime) {
        return evaluate(projectDirectory, modules, phase, nabuHome, environment, dataOverride, toolVersion, now, runtime, false);
    }

    private static Result evaluate(final Path projectDirectory, final List<String> modules, final GatePhase phase, final Path nabuHome,
                                   final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now,
                                   final ToolRuntime runtime, final boolean ordinaryBuild) {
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
        final var warnings = new ArrayList<String>();
        final var exceptedSignatures = SignatureGate.run(projectDirectory, nabuHome.resolve("repository"), nabuHome, policy, now, failures, incomplete, warnings, notes, data);
        final var toolFingerprints = new java.util.HashSet<String>();
        // an ordinary build runs no tool: with gates.build.full the whole gate runs once the classes are there
        final var leftOut = ordinaryBuild ? namedTools(policy) : List.<String>of();
        if (!ordinaryBuild) {
            externalTools(projectDirectory, projectDirectory, TOOL_ANALYSES, phase, nabuHome, environment, policy, runtime, now, findings, incomplete, problems, notes,
                    toolFingerprints, failures);
        } else if (!leftOut.isEmpty() && !policy.buildFull()) {
            notes.add("not run by this build: " + String.join(", ", leftOut)
                    + "; nabu security analyze runs them (gates.build.full = true runs them in every build)");
        }
        final var exploited = exploitedCatalog(VulnerabilityCommand.dataDirectory(nabuHome, environment, dataOverride), phase, policy, now,
                incomplete, data);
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
                final var outcome = VulnerabilityScan.scan(bom, database, exploited, policy.maxVulnerabilityDataAgeDays(), now);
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
                // with tools left out, an exception may be for a finding of one of them: whether it is used cannot be said
                if (leftOut.isEmpty() && entry.getValue() == names.size() && !toolFingerprints.contains(unusedMessage.get(entry.getKey()).exemption().exemption().fingerprint())) {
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
            release(projectDirectory, names, policy, toolVersion, now, incomplete, notes, failures, nabuHome);
        }

        if (exploited != null) {
            findings.replaceAll(exploited::mark); // those of the tools too
        }
        if (phase == GatePhase.BUILD) {
            // the build that follows nabu security fix: what was there before and is left does not block it
            final var baseline = FixBaseline.of(projectDirectory);
            findings.removeIf(f -> {
                final boolean left = f.status() != FindingStatus.EXCEPTED && baseline.contains(f.fingerprint());
                if (left) {
                    warnings.add("left as it was, does not block the build of nabu security fix: " + f.title());
                }
                return left;
            });
        }
        return conclude(projectDirectory, nabuHome, layers, policy, phase, findings, incomplete, problems, notes, failures, warnings,
                data, exceptedSignatures, toolVersion, now);
    }

    /**
     * The build gate over what is already there, without a Nabu project: the lock files of another build tool ({@code nabu security gate build
     * --lock}) and stored SBOMs ({@code --sbom}), for example those of releases that are watched for new advisories. It is the vulnerability
     * check, the exceptions (with the scope {@code project}), the judgement, the report and the audit log, as for a Nabu project. What needs a
     * Nabu project (signatures of dependencies, repositories, external tools, the release checks) is left out and said so. <b>Without a security
     * policy the defaults apply</b>: the gate was asked for, and passing without having looked would be worse.
     */
    public static Result runForStored(final Path projectDirectory, final List<Path> lockFiles, final List<Path> sboms, final Path nabuHome,
                                      final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now) {
        final var layers = PolicyFiles.layers(projectDirectory, nabuHome, environment);
        final var policy = PolicyResolver.resolve(layers);
        final var findings = new ArrayList<SecurityFinding>();
        final var incomplete = new LinkedHashSet<String>();
        final var notes = new ArrayList<String>();
        final var failures = new ArrayList<String>();
        final var data = new LinkedHashMap<String, String>();
        final var problems = new ArrayList<ExemptionEvaluation.Problem>();
        if (layers.isEmpty()) {
            notes.add("there is no security policy: the defaults apply");
        }
        final var kinds = lockFiles.isEmpty() ? "SBOMs" : sboms.isEmpty() ? "lock files" : "lock files and SBOMs";
        notes.add("only the vulnerabilities of the " + kinds + " are checked: signatures, repositories, external tools and the release checks are about a Nabu project");

        final var directory = VulnerabilityCommand.dataDirectory(nabuHome, environment, dataOverride);
        final var exploited = exploitedCatalog(directory, GatePhase.BUILD, policy, now, incomplete, data);
        if (policy.enabled("dependency-scan")) {
            final var files = new ArrayList<>(lockFiles);
            files.addAll(sboms);
            final var names = names(files);
            boolean leftOutNative = false;
            for (int i = 0; i < files.size(); i++) {
                final var file = files.get(i).toAbsolutePath().normalize();
                final var name = names.get(i);
                final boolean lock = i < lockFiles.size();
                final Bom bom;
                if (lock) {
                    final var locked = LockFileReader.read(file);
                    bom = locked.bom();
                    incomplete.addAll(locked.incomplete());
                    data.put("lock-file." + name, file.toString());
                } else {
                    try {
                        data.put("sbom." + name, file.toString());
                        data.put("sbom-signature." + name, VulnerabilityCommand.signatureOf(file, policy));
                    } catch (final SbomException e) {
                        failures.add(e.getMessage());
                        continue;
                    } catch (final IOException e) {
                        incomplete.add(name + " cannot be read: " + e.getMessage());
                        continue;
                    }
                    final Bom stored;
                    try {
                        stored = SbomReader.read(file);
                    } catch (final SbomException e) {
                        incomplete.add(e.getMessage());
                        continue;
                    }
                    // as the release gate does: what is linked into a native executable has no version to match
                    bom = withoutNative(stored);
                    leftOutNative |= bom.components().size() != stored.components().size();
                }
                final var outcome = VulnerabilityScan.scan(bom, VulnerabilityCommand.database(directory, bom), exploited,
                        policy.maxVulnerabilityDataAgeDays(), now);
                data.putAll(outcome.data());
                incomplete.addAll(outcome.result().incomplete());
                if (bom.components().isEmpty()) {
                    incomplete.add(name + (lock ? " lists no packages" : " lists no components"));
                }
                for (final var finding : outcome.result().findings()) {
                    findings.add(prefixed(finding, name, files.size() > 1));
                }
            }
            if (leftOutNative) {
                notes.add("not checked: the parts of a native executable that are not in nabu.lock (C runtime, toolchain libraries)");
            }
            // all files together, so that an exception is unused only if none of them has the finding
            final var evaluation = ExemptionEvaluation.evaluate(policy, findings, "project", now.atZone(ZoneOffset.UTC).toLocalDate());
            findings.clear();
            findings.addAll(evaluation.findings());
            problems.addAll(evaluation.problems());
        } else {
            notes.add("the vulnerability check is switched off: analysis.dependency-scan is false (" + policy.origin("analysis.dependency-scan") + ")");
        }
        if (exploited != null) {
            findings.replaceAll(exploited::mark);
        }
        return conclude(projectDirectory, nabuHome, layers, policy, GatePhase.BUILD, findings, incomplete, problems, notes, failures, List.of(),
                data, List.of(), toolVersion, now);
    }

    /** The name of each file, or its path where two of them have the same name: releases often call their SBOM the same. */
    private static List<String> names(final List<Path> files) {
        final var plain = files.stream().map(f -> f.getFileName().toString()).toList();
        final var result = new ArrayList<String>();
        for (int i = 0; i < files.size(); i++) {
            result.add(java.util.Collections.frequency(plain, plain.get(i)) > 1
                    ? files.get(i).toAbsolutePath().normalize().toString().replace('\\', '/') : plain.get(i));
        }
        return result;
    }

    /** The judgement, the report in {@code target/nabu/security/last-gate.json} and the entry in the audit log. */
    static Result conclude(final Path projectDirectory, final Path nabuHome, final List<PolicyLayer> layers, final EffectivePolicy policy,
                                   final GatePhase phase, final List<SecurityFinding> findings, final java.util.Set<String> incomplete,
                                   final List<ExemptionEvaluation.Problem> problems, final List<String> notes, final List<String> failures,
                                   final List<String> warnings, final Map<String, String> data,
                                   final List<SignatureCheck.Entry> exceptedSignatures, final String toolVersion, final Instant now) {
        var judgement = GateEngine.judge(policy, phase, findings, new ArrayList<>(incomplete), problems, notes, failures, warnings);
        final var report = new SecurityReport("nabu", toolVersion, now, judgement.findings(), List.of(judgement.gate()),
                new ArrayList<>(incomplete), data);
        try {
            final var file = projectDirectory.resolve(LAST_RESULT);
            Files.createDirectories(file.getParent());
            Files.writeString(file, JsonReport.write(report));
        } catch (final IOException e) {
            incomplete.add("the result could not be written to " + LAST_RESULT + ": " + e.getMessage());
            judgement = GateEngine.judge(policy, phase, findings, new ArrayList<>(incomplete), problems, notes, failures, warnings);
        }
        try {
            audit(projectDirectory, nabuHome, layers, policy, judgement, data, exceptedSignatures, now);
        } catch (final IOException | RuntimeException e) {
            incomplete.add("the run could not be written to the audit log: " + e.getMessage());
            judgement = GateEngine.judge(policy, phase, findings, new ArrayList<>(incomplete), problems, notes, failures, warnings);
        }
        return new Result(true, judgement, report, policy);
    }

    /** The policy files that changed, the gate run itself and every exception that it used, in the audit log. */
    private static void audit(final Path projectDirectory, final Path nabuHome, final List<PolicyLayer> layers, final EffectivePolicy policy,
                              final GateEngine.Judgement judgement, final Map<String, String> data,
                              final List<SignatureCheck.Entry> exceptedSignatures, final Instant now) throws IOException {
        final var log = new AuditLog(nabuHome);
        final var events = new ArrayList<>(log.changedFiles(layers.stream().map(PolicyLayer::file).toList()));
        final var project = projectDirectory.toAbsolutePath().normalize().toString();

        final var gate = new LinkedHashMap<String, Object>();
        gate.put("project", project);
        gate.put("phase", judgement.gate().phase().name().toLowerCase(java.util.Locale.ROOT));
        gate.put("outcome", judgement.gate().outcome().name());
        gate.put("blocks", judgement.blocks());
        // without where each setting comes from: moving a line of a file does not change the policy
        gate.put("policy", AuditLog.sha256(policy.describe().replaceAll("(?m) +# .*$", "")));
        gate.put("data", data);
        events.add(new AuditLog.Event("gate", gate));

        for (final var finding : judgement.findings()) {
            if (finding.status() != FindingStatus.EXCEPTED) {
                continue;
            }
            final var used = new LinkedHashMap<String, Object>();
            used.put("project", project);
            used.put("finding", finding.id());
            used.put("fingerprint", finding.fingerprint());
            policy.exemptions().stream().map(EffectivePolicy.SourcedExemption::exemption)
                    .filter(e -> e.fingerprint().equals(finding.fingerprint())).findFirst().ifPresent(e -> {
                        used.put("owner", e.owner());
                        used.put("expires", e.expires().toString());
                    });
            events.add(new AuditLog.Event("exception", used));
        }
        for (final var entry : exceptedSignatures) {
            final var used = new LinkedHashMap<String, Object>();
            used.put("project", project);
            used.put("artifact", entry.purl());
            used.put("expires", String.valueOf(entry.until()));
            events.add(new AuditLog.Event("signature-exception", used));
        }
        log.append(now, events);
    }

    /** The analyses that have their tools here. */
    private static final List<String> TOOL_ANALYSES = List.of("sast", "secrets", "license-scan", "dependency-scan");

    /** "tool (analysis)" for every tool that the gate would run. */
    private static List<String> namedTools(final EffectivePolicy policy) {
        return TOOL_ANALYSES.stream().filter(policy::enabled)
                .flatMap(analysis -> new java.util.TreeSet<>(policy.toolsFor(analysis)).stream().map(id -> id + " (" + analysis + ")"))
                .toList();
    }

    /**
     * The analyses that the policy hands to installed tools ({@code tools.sast}, {@code tools.secrets}, {@code tools.license-scan}). An analysis
     * that is switched on and names tools runs each of them on the project; <b>a tool that is not installed, that cannot run here or that fails
     * makes the gate INCOMPLETE, never a pass</b>. An analysis that is on and names no tool is only a note: nothing runs, and the report says so.
     */
    private static final String HARDENING = "hardening";

    /** Judges what checksec said of the native executables against {@code gates.release.require-hardening}. */
    private static void hardening(final Path projectDirectory, final EffectivePolicy policy, final List<SecurityFinding> results,
                                  final java.util.Set<String> incomplete, final List<String> failures, final List<String> notes) {
        final var projectFile = projectDirectory.resolve("project.toml");
        final var expected = new ArrayList<Path>();
        if (Files.isRegularFile(projectFile)) {
            for (final var module : Parser.parseProject(projectFile).modules()) {
                final var directory = module.directory().resolve("target/nabu/native");
                final var file = java.util.stream.Stream.of(module.name(), module.name() + ".exe").map(directory::resolve).filter(Files::isRegularFile).findFirst();
                file.ifPresent(expected::add);
                if (file.isEmpty() && module.nativeSettings() != io.github.potjerodekool.tools.model.NativeSettings.NONE) {
                    incomplete.add(module.name() + ": gates.release.require-hardening is set and it has no native executable (nabu native " + module.name() + ")");
                }
            }
        }
        if (expected.isEmpty()) {
            incomplete.add("gates.release.require-hardening is set and there is no native executable to check (nabu native)");
            return;
        }
        final var checked = results.stream().filter(f -> f.ruleId().equals("hardening.checked")).count();
        if (checked != expected.size()) {
            incomplete.add("the hardening of " + (expected.size() - checked) + " of " + expected.size() + " native executables was not checked");
        }
        for (final var finding : results) {
            if (finding.ruleId().startsWith("hardening.") && policy.requireHardening().contains(finding.ruleId().substring("hardening.".length()))) {
                failures.add(finding.description() + " (gates.release.require-hardening names " + finding.ruleId().substring("hardening.".length()) + ")");
            }
        }
        notes.add("hardening checked for " + checked + " native executable" + (checked == 1 ? "" : "s") + ": " + String.join(", ", new java.util.TreeSet<>(policy.requireHardening()))
                + " (an executable that is older than its classes is not noticed)");
    }

    /** @param target what the tools look at; @param lists the {@code tools.*} lists whose tools run */
    static void externalTools(final Path projectDirectory, final Path target, final List<String> lists, final GatePhase phase, final Path nabuHome, final Map<String, String> environment,
                                      final EffectivePolicy policy,
                                      final ToolRuntime runtime, final Instant now, final List<SecurityFinding> findings,
                                      final java.util.Set<String> incomplete, final List<ExemptionEvaluation.Problem> problems,
                                      final List<String> notes, final java.util.Set<String> toolFingerprints, final List<String> failures) {
        final var store = new ToolStore(nabuHome.resolve("tools"));
        final ToolPins pins;
        try {
            pins = ToolPins.read(projectDirectory);
        } catch (final ToolException e) {
            incomplete.add(e.getMessage());
            return;
        }
        final var plugins = new io.github.potjerodekool.nabu.security.tools.SecurityPlugins(projectDirectory, nabuHome, environment);
        final var context = new AnalysisContext(target, phase, policy.toolsOffline());
        final var all = new ArrayList<SecurityFinding>();
        // the hardening of the executables is a requirement of the release gate, not one of the analyses that can be switched on and off
        final var hardening = phase == GatePhase.RELEASE && !policy.requireHardening().isEmpty();
        final var analyses = new ArrayList<>(lists);
        if (hardening) {
            analyses.add(HARDENING);
        }
        for (final var analysis : analyses) {
            // the tools for the manifests have no switch of their own: naming them is switching them on
            if (!analysis.equals(HARDENING) && !analysis.equals("manifests") && !policy.enabled(analysis)) {
                continue;
            }
            final var tools = new java.util.TreeSet<>(analysis.equals(HARDENING) ? java.util.Set.of("checksec") : policy.toolsFor(analysis));
            if (tools.isEmpty()) {
                if (analysis.equals("dependency-scan")) {
                    continue; // the gate has its own check of nabu.lock; a tool is an addition, and not having one is not worth a note
                }
                // said at the gates that count for a release, not at every build of a project that never named a tool
                if (!analysis.equals("manifests") && (phase == GatePhase.RELEASE || phase == GatePhase.DEPLOYMENT)) {
                    notes.add("analysis." + analysis + " is on, but tools." + analysis + " names no tool: nothing was run for it");
                }
                continue;
            }
            for (final var id : tools) {
                final String pinProblem;
                try {
                    pinProblem = pins.problem(store.find(id), id, Installer.currentPlatform(), policy.toolsRequirePinned());
                } catch (final ToolException e) {
                    incomplete.add(id + ": " + e.getMessage());
                    continue;
                }
                if (pinProblem != null) {
                    incomplete.add(pinProblem + "; it was not run");
                    notes.add(id + " (" + analysis + "): not run, see above");
                    continue;
                }
                // a tool of a community catalog needs a list of revoked tools that is not too old; the list itself is checked by the analysis
                final var installedTool = store.find(id);
                final var ageProblem = installedTool == null ? null : new io.github.potjerodekool.nabu.security.tools.Revocations(store.root()).ageProblem(installedTool, now, policy.toolsRevocationMaxAgeDays());
                if (ageProblem != null) {
                    incomplete.add(ageProblem + "; " + id + " was not run");
                    notes.add(id + " (" + analysis + "): not run, see above");
                    continue;
                }
                final var config = policy.toolConfig(id);
                final var configProblem = configProblem(id, config, pins, policy);
                if (configProblem != null) {
                    incomplete.add(configProblem + "; " + id + " was not run");
                    notes.add(id + " (" + analysis + "): not run, see above");
                    continue;
                }
                final var analyzer = new ToolAnalysis(id, store, runtime, config == null ? null : Path.of(config))
                        .withPlugins(plugins);
                final var directOnly = !policy.toolsResolveTransitive() && installedTool != null && !installedTool.noResolveArgs().isEmpty();
                final var result = (directOnly ? analyzer.withoutTransitiveResolution() : analyzer).analyze(context);
                incomplete.addAll(result.incomplete());
                all.addAll(result.findings());
                if (config != null) {
                    notes.add(id + " (" + analysis + "): used the configuration of the policy, " + config + configHash(config) + " ("
                            + policy.origin("tools.config." + id) + "), not the one of the project");
                }
                if (directOnly) {
                    // what was not looked at is said with the result, so that a pass is not read as more than it is
                    notes.add(id + " (" + analysis + "): did not resolve transitive dependencies of build files such as pom.xml ("
                            + policy.origin("tools.resolve-transitive") + ")");
                }
                notes.add(id + " (" + analysis + "): " + result.findings().size() + " finding" + (result.findings().size() == 1 ? "" : "s")
                        + (result.isComplete() ? "" : ", incomplete"));
            }
        }
        if (hardening) {
            hardening(projectDirectory, policy, all, incomplete, failures, notes);
            all.removeIf(f -> f.ruleId().startsWith("hardening."));
        }
        if (all.isEmpty()) {
            return;
        }
        final var evaluation = ExemptionEvaluation.evaluate(policy, all, "project", now.atZone(ZoneOffset.UTC).toLocalDate());
        findings.addAll(evaluation.findings());
        all.forEach(f -> toolFingerprints.add(f.fingerprint()));
        for (final var problem : evaluation.problems()) {
            if (problem.kind() != ExemptionEvaluation.Kind.UNUSED
                    && problems.stream().noneMatch(p -> p.exemption() == problem.exemption() && p.kind() == problem.kind())) {
                problems.add(problem);
            }
        }
    }

    /**
     * The release gate: the SBOM and the provenance of every module (made here when the policy asks for them and the policy does not ask for
     * a signature; a signed file is never made again, because a new file would not be the one that was signed), and, if the policy asks
     * for signatures, a valid signature of a trusted key on the jar, the SBOM and the provenance.
     */
    private static void release(final Path projectDirectory, final List<String> names, final EffectivePolicy policy, final String toolVersion,
                                final Instant now, final java.util.Set<String> incomplete, final List<String> notes, final List<String> failures,
                                final Path nabuHome) {
        final boolean signed = policy.requireSignature();
        final var signatureEntries = SignatureGate.entries(projectDirectory, nabuHome, policy, now);
        for (final var name : names) {
            final var sbomFile = projectDirectory.resolve("target/nabu/security").resolve(name + ".cdx.json");
            final var provenanceFile = Provenance.file(projectDirectory, name);
            try {
                if (policy.requireSbom() && !signed) {
                    final var bom = SignatureGate.annotate(SbomGenerator.generate(projectDirectory, name, new SbomGenerator.Options(toolVersion, now, true, System.getProperty("os.name", "")).withSupplier(policy.sbomSupplier())), signatureEntries);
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
            final var jar = jarOf(projectDirectory, name);
            if (jar == null) {
                incomplete.add("the jar of " + name + " could not be located");
            }
            if (signed) {
                final var files = new ArrayList<Path>();
                if (jar != null) {
                    files.add(jar);
                }
                if (policy.requireSbom()) {
                    files.add(sbomFile);
                }
                if (policy.requireProvenance()) {
                    files.add(provenanceFile);
                }
                for (final var file : files) {
                    final var result = Signatures.verify(file, null, policy.trustedKeys(), policy.revokedKeys());
                    if (result.valid()) {
                        notes.add(result.message());
                        if (file.equals(sbomFile)) {
                            currentSbom(projectDirectory, name, file, toolVersion, now, failures);
                        } else if (file.equals(provenanceFile)) {
                            currentProvenance(projectDirectory, name, file, jar, failures);
                        }
                    } else {
                        failures.add(name + ": " + result.status().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + ": " + result.message()
                                + (result.status() == Signatures.Status.MISSING ? " (nabu security sbom, provenance and sign make them)" : ""));
                    }
                }
            } else if (policy.requireProvenance() && !Files.exists(provenanceFile)) {
                failures.add(name + ": no provenance");
            }
            if (policy.requireReproducible() && jar != null) {
                final var result = Reproducibility.of(projectDirectory, name, jar);
                if (result.status() == Reproducibility.Status.REPRODUCIBLE) {
                    notes.add(name + ": " + result.message());
                } else {
                    failures.add(name + ": " + result.message() + " (gates.release.require-reproducible is on; nabu reproduce " + name + ")");
                }
            }
        }
        if (policy.requireReproducibleNative()) {
            nativeReproducibility(projectDirectory, names, incomplete, notes, failures);
        }
    }

    /**
     * {@code gates.release.require-reproducible-native}: every native executable needs a result of {@code nabu reproduce --native} for exactly
     * its bytes. A module without an executable is a library; if no module has one, there is nothing that the requirement was checked on.
     */
    private static void nativeReproducibility(final Path projectDirectory, final List<String> names, final java.util.Set<String> incomplete,
                                              final List<String> notes, final List<String> failures) {
        int found = 0;
        for (final var name : names) {
            final var jar = jarOf(projectDirectory, name);
            if (jar == null) {
                continue; // said above: the jar of the module could not be located
            }
            // the jar and the executable are both in target/nabu of the module, the executable one directory further
            final var executable = Provenance.nativeExecutable(jar.getParent().getParent().getParent(), name);
            if (executable == null) {
                continue;
            }
            found++;
            final var result = Reproducibility.ofNative(projectDirectory, name, executable);
            if (result.status() == Reproducibility.Status.REPRODUCIBLE) {
                notes.add(name + ": " + result.message());
            } else {
                failures.add(name + ": " + result.message() + " (gates.release.require-reproducible-native is on; nabu reproduce --native " + name + ")");
            }
        }
        if (found == 0) {
            incomplete.add("gates.release.require-reproducible-native is set and there is no native executable to check (nabu native)");
        }
    }

    /** What is wrong with the configuration that the policy gives a tool (pin, signature), or null. A configuration that does not exist is said by the analysis itself. */
    /**
     * What a build without a policy says about {@code nabu.tools.lock}: an installed tool that is not the one that the project pins. Nothing about a
     * tool that is not installed, as not everyone who builds runs the tools.
     */
    public static List<String> pinWarnings(final Path projectDirectory, final Path nabuHome) {
        try {
            final var pins = ToolPins.read(projectDirectory);
            final var store = new ToolStore(nabuHome.resolve("tools"));
            return pins.pins().stream().map(ToolPins.Pin::id).distinct().sorted()
                    .map(id -> pins.problem(store.find(id), id, Installer.currentPlatform(), false))
                    .filter(java.util.Objects::nonNull)
                    .toList();
        } catch (final ToolException e) {
            return List.of(e.getMessage());
        }
    }

    private static String configProblem(final String id, final String config, final ToolPins pins, final EffectivePolicy policy) {
        String hash = null;
        if (config != null && Files.isRegularFile(Path.of(config))) {
            try {
                hash = Signatures.sha256(Path.of(config));
            } catch (final IOException e) {
                return id + ": cannot read the configuration " + config + ": " + e.getMessage();
            }
        }
        if (config != null && hash == null) {
            return null;
        }
        final var pin = pins.configProblem(id, hash, policy.toolsRequirePinned());
        if (pin != null) {
            return pin;
        }
        if (config != null) {
            final var file = Path.of(config);
            if (policy.toolsRequireSignedConfig() || Files.exists(Signatures.signatureFile(file))) {
                final var result = Signatures.verify(file, null, policy.trustedKeys(), policy.revokedKeys());
                if (!result.valid()) {
                    return "the configuration of " + id + " that the policy gives is not signed by a trusted key: " + result.status().name().toLowerCase(java.util.Locale.ROOT)
                            + ": " + result.message() + (result.status() == Signatures.Status.MISSING ? " (nabu security sign " + config + ")" : "");
                }
            }
        }
        return null;
    }

    private static String configHash(final String config) {
        try {
            return " (sha256 " + Signatures.sha256(Path.of(config)) + ")";
        } catch (final IOException | RuntimeException e) {
            return "";
        }
    }

    private static Path jarOf(final Path projectDirectory, final String name) {
        try {
            final var module = Parser.parseProject(projectDirectory.resolve("project.toml")).modules().stream()
                    .filter(m -> m.name().equals(name)).findFirst().orElseThrow();
            return module.directory().resolve("target/nabu").resolve(module.name() + "-" + module.version() + ".jar");
        } catch (final RuntimeException e) {
            return null;
        }
    }

    /** A signed SBOM must still be the SBOM of {@code nabu.lock}: the same components (by package URL) as the one that would be made now. */
    private static void currentSbom(final Path projectDirectory, final String name, final Path file, final String toolVersion, final Instant now,
                                    final List<String> failures) {
        try {
            final var map = io.github.potjerodekool.nabu.security.osv.JsonReader.object(io.github.potjerodekool.nabu.security.osv.JsonReader.parse(Files.readString(file)));
            final var signed = new java.util.TreeSet<String>();
            if (map.get("components") instanceof List<?> components) {
                for (final var c : components) {
                    // the parts of a native executable that are not in the lock (C runtime, libraries) depend on the system it was made on: not compared
                    if (c instanceof Map<?, ?> m && m.get("purl") instanceof String purl && !linkedIntoNative(m)) {
                        signed.add(purl);
                    }
                }
            }
            final var current = new java.util.TreeSet<String>();
            SbomGenerator.generate(projectDirectory, name, new SbomGenerator.Options(toolVersion, now, false, ""))
                    .components().forEach(c -> {
                        if (c.purl() != null) {
                            current.add(c.purl());
                        }
                    });
            if (!signed.equals(current)) {
                final var missing = new java.util.TreeSet<>(current);
                missing.removeAll(signed);
                final var extra = new java.util.TreeSet<>(signed);
                extra.removeAll(current);
                failures.add(name + ": the signed SBOM is not current for nabu.lock (" + missing.size() + " components of the lock are not in it, " + extra.size()
                        + " in it are not in the lock); make it and sign it again");
            }
        } catch (final IOException | RuntimeException e) {
            failures.add(name + ": the signed SBOM cannot be compared with nabu.lock: " + e.getMessage());
        }
    }

    private static boolean linkedIntoNative(final Map<?, ?> component) {
        return component.get("properties") instanceof List<?> properties && properties.stream()
                .anyMatch(p -> p instanceof Map<?, ?> m && "nabu:linked-into".equals(m.get("name")));
    }

    /** A signed provenance must still be the provenance of this jar and this {@code nabu.lock}. */
    private static void currentProvenance(final Path projectDirectory, final String name, final Path file, final Path jar, final List<String> failures) {
        try {
            final var map = io.github.potjerodekool.nabu.security.osv.JsonReader.object(io.github.potjerodekool.nabu.security.osv.JsonReader.parse(Files.readString(file)));
            final var materials = io.github.potjerodekool.nabu.security.osv.JsonReader.object(map.get("materials"));
            final var lock = projectDirectory.resolve("nabu.lock");
            if (!("nabu.lock sha256 " + Signatures.sha256(lock)).equals(materials.get("lock"))) {
                failures.add(name + ": the signed provenance is not current: nabu.lock is not the one it was made from; make it and sign it again");
            }
            final var subject = io.github.potjerodekool.nabu.security.osv.JsonReader.object(map.get("subject"));
            final var artifacts = io.github.potjerodekool.nabu.security.osv.JsonReader.array(subject.get("artifacts"));
            final var recorded = artifacts.isEmpty() ? null : io.github.potjerodekool.nabu.security.osv.JsonReader.object(artifacts.get(0)).get("sha256");
            if (jar != null && Files.exists(jar) && !Signatures.sha256(jar).equals(recorded)) {
                failures.add(name + ": the signed provenance is not current: it is for another jar than the one that is there now; make it and sign it again");
            }
        } catch (final IOException | RuntimeException e) {
            failures.add(name + ": the signed provenance cannot be compared with the jar and nabu.lock: " + e.getMessage());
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

    /** The catalog, or null. If the policy blocks on it, a missing or old catalog makes the gate INCOMPLETE. */
    static KevStore.Catalog exploitedCatalog(final Path directory, final GatePhase phase, final EffectivePolicy policy, final Instant now,
                                                     final java.util.Set<String> incomplete, final java.util.Map<String, String> data) {
        final boolean needed = policy.blockExploited(phase);
        final var setting = "gates." + phase.name().toLowerCase(java.util.Locale.ROOT) + ".block-exploited";
        KevStore.Catalog catalog = null;
        try {
            catalog = new KevStore(directory).load();
        } catch (final IllegalStateException e) {
            incomplete.add(e.getMessage());
            return null;
        }
        if (catalog == null) {
            if (needed) {
                incomplete.add(setting + " is on, but there is no catalog of exploited vulnerabilities: run nabu security update --kev");
            }
            return null;
        }
        data.putAll(catalog.describe(now));
        if (needed && catalog.ageDays(now) > policy.maxVulnerabilityDataAgeDays()) {
            incomplete.add("the catalog of exploited vulnerabilities is " + catalog.ageDays(now) + " days old, more than the "
                    + policy.maxVulnerabilityDataAgeDays() + " days that the policy allows (vulnerability-data.max-age-days): run nabu security update --kev");
        }
        return catalog;
    }

    static Bom withoutNative(final Bom bom) {
        return new Bom(bom.subject(), bom.components().stream().filter(c -> !c.properties().containsKey("nabu:linked-into")).toList(),
                bom.dependsOn(), bom.toolName(), bom.toolVersion(), bom.timestamp(), bom.properties(), bom.graph());
    }

    static SecurityFinding prefixed(final SecurityFinding f, final String module, final boolean several) {
        if (!several) {
            return f;
        }
        return new SecurityFinding(module + ":" + f.id(), f.ruleId(), f.category(), f.severity(), f.confidence(), f.title(), f.description(),
                f.location(), f.componentId(), f.vulnerabilityId(), f.sourceTool(), f.fingerprint(), f.references(), f.status(),
                f.remediation(), f.originalResult(), f.exploited());
    }

    /** What {@code nabu security status} shows: the last report as it was written, or null. */
    public static String lastResult(final Path projectDirectory) throws IOException {
        final var file = projectDirectory.resolve(LAST_RESULT);
        return Files.exists(file) ? Files.readString(file) : null;
    }
}
