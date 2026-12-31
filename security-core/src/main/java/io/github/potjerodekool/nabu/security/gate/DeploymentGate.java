package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityCommand;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityScan;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.ExemptionEvaluation;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.policy.PolicyResolver;
import io.github.potjerodekool.nabu.security.sbom.Bom;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.nabu.security.sbom.SbomReader;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.nabu.security.tools.ToolRuntimes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The deployment gate ({@code nabu security gate deployment --artifacts <dir>}): the files that are about to be rolled out, judged where that
 * happens, without the project that built them. The directory holds the files and what the release left with them: the SBOM of each
 * ({@code <name>.cdx.json}), the provenance ({@code <name>.provenance.json}), and the signatures ({@code <file>.nabu-sig}).
 *
 * <ul>
 * <li>Every file has a signature of a key in {@code signing.trusted-keys} ({@code gates.deployment.require-signature}).</li>
 * <li>Every file to roll out is described by an SBOM in the directory ({@code gates.deployment.require-sbom}), which is matched against the
 * vulnerability data of <em>now</em>, not of the day of the release.</li>
 * <li>Every file that a provenance names has the hash that it says ({@code gates.deployment.require-provenance} also wants one for each).</li>
 * <li>With {@code --manifests}: every image of the Kubernetes manifests is named by its digest ({@code require-image-digest}), and the tools of
 * {@code tools.manifests} (such as Trivy or Checkov) run on them.</li>
 * </ul>
 *
 * The policy is that of {@code --project} (or the current directory), the organization and the developer; without any, the defaults apply. The
 * environment that is deployed to is not looked at.
 */
public final class DeploymentGate {

    private static final String SBOM = ".cdx.json";
    private static final String PROVENANCE = ".provenance.json";

    private DeploymentGate() {
    }

    public static BuildGate.Result run(final Path projectDirectory, final Path artifacts, final Path manifests, final Path nabuHome,
                                       final Map<String, String> environment, final Path dataOverride, final String toolVersion, final Instant now) {
        for (final var directory : new Path[]{artifacts, manifests}) {
            if (directory != null && !Files.isDirectory(directory)) {
                throw new IllegalStateException(directory + " is not a directory");
            }
        }
        final var layers = PolicyFiles.layers(projectDirectory, nabuHome, environment);
        final var policy = PolicyResolver.resolve(layers);
        final var findings = new ArrayList<SecurityFinding>();
        final var incomplete = new LinkedHashSet<String>();
        final var failures = new ArrayList<String>();
        final var notes = new ArrayList<String>();
        final var data = new LinkedHashMap<String, String>();
        final var problems = new ArrayList<ExemptionEvaluation.Problem>();
        if (layers.isEmpty()) {
            notes.add("there is no security policy: the defaults apply");
        }
        notes.add("the environment that is deployed to is not checked, only the files");

        if (artifacts == null) {
            notes.add("no --artifacts: no signature, SBOM or provenance of files was checked");
        } else {
            artifacts(artifacts, policy, nabuHome, environment, dataOverride, now, findings, incomplete, failures, notes, data, problems);
        }
        if (manifests != null) {
            final boolean digest = policy.requireDeployment("image-digest");
            final int images = Manifests.images(manifests, digest, failures, incomplete);
            notes.add(images + " image" + (images == 1 ? "" : "s") + " in the manifests" + (digest ? ""
                    : ", digests not required: gates.deployment.require-image-digest is false (" + policy.origin("gates.deployment.require-image-digest") + ")"));
            notes.add("the images themselves are not checked: not their signatures and not what is in them");
            BuildGate.externalTools(projectDirectory, manifests, List.of("manifests"), GatePhase.DEPLOYMENT, nabuHome, environment, policy,
                    ToolRuntimes.fromEnvironment(environment), now, findings, incomplete, problems, notes, new HashSet<>(), failures);
        } else if (!policy.toolsFor("manifests").isEmpty()) {
            notes.add("tools.manifests names tools, but there is no --manifests: they were not run");
        }

        return BuildGate.conclude(projectDirectory, nabuHome, layers, policy, GatePhase.DEPLOYMENT, findings, incomplete, problems, notes, failures,
                List.of(), data, List.of(), toolVersion, now);
    }

    private static void artifacts(final Path artifacts, final EffectivePolicy policy, final Path nabuHome, final Map<String, String> environment,
                                  final Path dataOverride, final Instant now, final List<SecurityFinding> findings,
                                  final java.util.Set<String> incomplete, final List<String> failures, final List<String> notes,
                                  final Map<String, String> data, final List<ExemptionEvaluation.Problem> problems) {
        final var files = files(artifacts, failures);
        final var released = new ArrayList<Path>();
        final var sboms = new LinkedHashMap<String, Path>();
        final var provenances = new ArrayList<Path>();
        for (final var file : files) {
            final var name = file.getFileName().toString();
            if (name.endsWith(SBOM)) {
                sboms.put(name.substring(0, name.length() - SBOM.length()), file);
            } else if (name.endsWith(PROVENANCE)) {
                provenances.add(file);
            } else if (!name.endsWith(".vex.json")) {
                released.add(file);
            }
        }
        if (released.isEmpty()) {
            incomplete.add("there is no file to roll out in " + artifacts);
        }

        if (policy.requireDeployment("signature")) {
            signatures(files, policy, failures, notes);
        } else {
            notes.add("signatures are not checked: gates.deployment.require-signature is false (" + policy.origin("gates.deployment.require-signature") + ")");
        }
        final var described = vulnerabilities(sboms, policy, nabuHome, environment, dataOverride, now, findings, incomplete, problems, data, notes);
        if (policy.requireDeployment("sbom")) {
            for (final var file : released) {
                final var name = file.getFileName().toString();
                if (described.stream().noneMatch(subject -> describes(subject, name))) {
                    incomplete.add("no SBOM in the directory describes " + name);
                }
            }
        }
        provenance(provenances, released, policy, failures, incomplete);
    }

    /** The regular files of the directory and below it, without the signatures; a link is not followed and is not accepted. */
    private static List<Path> files(final Path artifacts, final List<String> failures) {
        try (var walk = Files.walk(artifacts)) {
            final var result = new ArrayList<Path>();
            for (final var path : walk.sorted().toList()) {
                if (Files.isSymbolicLink(path)) {
                    failures.add(artifacts.relativize(path) + " is a link: only files are rolled out");
                } else if (Files.isRegularFile(path) && !path.getFileName().toString().endsWith(".nabu-sig")) {
                    result.add(path);
                }
            }
            return result;
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read " + artifacts + ": " + e.getMessage(), e);
        }
    }

    private static void signatures(final List<Path> files, final EffectivePolicy policy, final List<String> failures, final List<String> notes) {
        if (policy.trustedKeys().isEmpty()) {
            failures.add("signing.trusted-keys names no key, so no signature can be accepted");
            return;
        }
        int valid = 0;
        for (final var file : files) {
            final var result = Signatures.verify(file, null, policy.trustedKeys(), policy.revokedKeys());
            if (result.valid()) {
                valid++;
            } else {
                failures.add(file.getFileName() + ": " + result.status().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + ": " + result.message());
            }
        }
        notes.add(valid + " of " + files.size() + " files have a valid signature of a trusted key");
    }

    /** Matches the SBOMs against the data of now; @return what each of them describes */
    private static List<Bom> vulnerabilities(final Map<String, Path> sboms, final EffectivePolicy policy, final Path nabuHome,
                                             final Map<String, String> environment, final Path dataOverride, final Instant now,
                                             final List<SecurityFinding> findings, final java.util.Set<String> incomplete,
                                             final List<ExemptionEvaluation.Problem> problems, final Map<String, String> data,
                                             final List<String> notes) {
        final var directory = VulnerabilityCommand.dataDirectory(nabuHome, environment, dataOverride);
        final var exploited = BuildGate.exploitedCatalog(directory, GatePhase.DEPLOYMENT, policy, now, incomplete, data);
        final var result = new ArrayList<Bom>();
        final var found = new ArrayList<SecurityFinding>();
        boolean leftOutNative = false;
        for (final var entry : sboms.entrySet()) {
            final Bom bom;
            try {
                bom = SbomReader.read(entry.getValue());
            } catch (final SbomException e) {
                incomplete.add(e.getMessage());
                continue;
            }
            result.add(bom);
            if (!policy.enabled("dependency-scan")) {
                continue;
            }
            // as the release gate does: what is linked into a native executable has no version to match
            final var checked = BuildGate.withoutNative(bom);
            leftOutNative |= checked.components().size() != bom.components().size();
            final var outcome = VulnerabilityScan.scan(checked, VulnerabilityCommand.database(directory, checked), exploited,
                    policy.maxVulnerabilityDataAgeDays(), now);
            data.putAll(outcome.data());
            incomplete.addAll(outcome.result().incomplete());
            for (final var finding : outcome.result().findings()) {
                found.add(BuildGate.prefixed(finding, entry.getKey(), sboms.size() > 1));
            }
        }
        if (!policy.enabled("dependency-scan")) {
            notes.add("the vulnerability check is switched off: analysis.dependency-scan is false (" + policy.origin("analysis.dependency-scan") + ")");
            return result;
        }
        if (leftOutNative) {
            notes.add("not checked: the parts of a native executable that are not in nabu.lock (C runtime, toolchain libraries)");
        }
        final var evaluation = ExemptionEvaluation.evaluate(policy, found, "project", now.atZone(ZoneOffset.UTC).toLocalDate());
        findings.addAll(evaluation.findings());
        problems.addAll(evaluation.problems());
        if (exploited != null) {
            findings.replaceAll(exploited::mark);
        }
        return result;
    }

    /** {@code name-version.jar}, or the executable {@code name} ({@code name.exe}), of the subject of an SBOM. */
    private static boolean describes(final Bom bom, final String file) {
        final var name = bom.subject().name();
        final var version = bom.subject().version();
        return file.equals(name) || file.equals(name + ".exe") || version != null && file.equals(name + "-" + version + ".jar");
    }

    private static void provenance(final List<Path> provenances, final List<Path> released, final EffectivePolicy policy, final List<String> failures,
                                   final java.util.Set<String> incomplete) {
        final var attested = new LinkedHashSet<String>();
        for (final var file : provenances) {
            try {
                final var root = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
                for (final var entry : JsonReader.array(JsonReader.object(root.get("subject")).get("artifacts"))) {
                    final var artifact = JsonReader.object(entry);
                    final var path = (String) artifact.get("path");
                    final var name = path.substring(path.lastIndexOf('/') + 1);
                    for (final var candidate : released) {
                        if (candidate.getFileName().toString().equals(name)) {
                            if (Signatures.sha256(candidate).equals(artifact.get("sha256"))) {
                                attested.add(name);
                            } else {
                                failures.add(name + " is not the file that " + file.getFileName() + " attests: its SHA-256 differs");
                            }
                        }
                    }
                }
            } catch (final IOException | RuntimeException e) {
                incomplete.add(file.getFileName() + " cannot be read as provenance: " + e.getMessage());
            }
        }
        if (policy.requireDeployment("provenance")) {
            for (final var file : released) {
                if (!attested.contains(file.getFileName().toString())) {
                    failures.add("no provenance attests " + file.getFileName() + " (gates.deployment.require-provenance is true)");
                }
            }
        }
    }
}
