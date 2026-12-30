package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.Fingerprints;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.osv.OsvStore;
import io.github.potjerodekool.nabu.security.tools.Trust;
import io.github.potjerodekool.nabu.security.tools.ToolStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gates and the tools of the policy: {@code tools.secrets} and the others hand an analysis to an installed tool. */
class GateToolsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("windows");
    private static final String FINDING = "{\"runs\":[{\"results\":[{\"ruleId\":\"aws-key\",\"level\":\"error\",\"message\":{\"text\":\"a key\"},"
            + "\"locations\":[{\"physicalLocation\":{\"artifactLocation\":{\"uri\":\"src/Main.java\"},\"region\":{\"startLine\":3}}}]}]}]}";
    private static final String NOTHING = "{\"runs\":[{\"results\":[]}]}";

    @TempDir
    Path dir;

    private record Result(int code, String out, String err) {
    }

    private Path project(final String security) throws Exception {
        final var project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n" + security);
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core").resolve("module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact com.google.guava:guava:33.0 compile " + "1".repeat(64) + "\n");
        final var record = dir.resolve("r.json");
        Files.writeString(record, "{\"id\":\"GHSA-x\",\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"other:other\"},\"ranges\":[{\"type\":\"ECOSYSTEM\","
                + "\"events\":[{\"introduced\":\"0\"},{\"fixed\":\"1\"}]}]}]}");
        new OsvStore(dir.resolve("home").resolve("security").resolve("osv")).importOsv(record, "fixture", "", NOW);
        return project;
    }

    /** Puts a tool in the store of the tool manager, as an install would, that prints {@code sarif} and exits with 0. */
    private void install(final String id, final String sarif, final Trust trust, final boolean network) throws Exception {
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var directory = store.directory(id, "1.0", "test");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("result.sarif"), sarif);
        final var name = WINDOWS ? "tool.cmd" : "tool";
        final var script = directory.resolve(name);
        Files.writeString(script, WINDOWS ? "@echo off\r\ntype \"%~dp0result.sarif\"\r\n" : "#!/bin/sh\ncat \"$(dirname \"$0\")/result.sarif\"\n");
        script.toFile().setExecutable(true);
        store.register(new ToolStore.Installed(id, "1.0", "test", "0".repeat(64), trust, NOW, name, true, id, "secret", false, network, !network,
                List.of("{input}"), List.of("--config", "{config}"), List.of(0), 20, List.of()));
    }

    private Result gate(final Path project, final String... extra) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var args = new java.util.ArrayList<>(List.of("build", "--project", project.toString()));
        args.addAll(List.of(extra));
        final int code = GateCommand.run("gate", args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static final String POLICY = "[security]\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n";

    @Test
    void aFindingOfAToolBlocksTheGateLikeAnyOther() throws Exception {
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var result = gate(project(POLICY));
        assertEquals(1, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("build gate: FAIL (blocks)"), result.out());
        assertTrue(result.out().contains("aws-key at src/Main.java:3 (fake)"), result.out());
        assertTrue(result.out().contains("fake (secrets): 1 finding"), result.out());
    }

    private BuildGate.Result ordinaryBuild(final Path project) {
        return BuildGate.runForBuild(project, null, dir.resolve("home"), Map.of(), null, "0.1.0", NOW);
    }

    @Test
    void anOrdinaryBuildDoesNotRunTheToolsAndSaysSo() throws Exception {
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var result = ordinaryBuild(project(POLICY));
        final var reasons = String.join("\n", result.judgement().gate().reasons());
        assertTrue(!result.blocks(), reasons);
        assertTrue(reasons.contains("not run by this build: fake (secrets); nabu security analyze runs them"), reasons);
        assertTrue(!reasons.contains("aws-key"), reasons);
    }

    @Test
    void aFullBuildLeavesTheToolsToTheGateAfterCompilingAndThatRunsThem() throws Exception {
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var project = project("[security]\nprofile = \"standard\"\n\n[security.gates.build]\nfull = true\n\n[security.tools]\nsecrets = [\"fake\"]\n");
        final var before = ordinaryBuild(project);
        assertTrue(!before.blocks() && before.policy().buildFull(), before.judgement().gate().reasons().toString());
        assertTrue(!String.join("\n", before.judgement().gate().reasons()).contains("not run by this build"), before.judgement().gate().reasons().toString());
        final var after = gate(project);
        assertEquals(1, after.code(), after.out());
        assertTrue(after.out().contains("aws-key"), after.out());
    }

    @Test
    void aProjectCannotSwitchOffTheFullBuildOfTheOrganization() throws Exception {
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), "[security]\nformat = 1\n[security.gates.build]\nfull = true\n");
        final var project = project("[security]\n[security.gates.build]\nfull = false\n");
        assertThrows(io.github.potjerodekool.nabu.security.policy.PolicyException.class, () -> ordinaryBuild(project));
    }

    @Test
    void aToolThatFindsNothingPasses() throws Exception {
        install("fake", NOTHING, Trust.OFFICIAL, false);
        final var result = gate(project(POLICY));
        assertEquals(0, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("build gate: PASS") && result.out().contains("fake (secrets): 0 findings"), result.out());
    }

    @Test
    void aToolThatIsNamedButNotInstalledMakesTheMandatoryGateIncompleteAndNeverAPass() throws Exception {
        final var result = gate(project(POLICY));
        assertEquals(1, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("INCOMPLETE") && result.out().contains("fake is not installed (nabu security tools install fake)"), result.out());
    }

    @Test
    void aToolThatIsNotVerifiedIsNotRunByTheLocalRuntimeAndSoTheGateIsIncomplete() throws Exception {
        install("fake", FINDING, Trust.UNVERIFIED, false);
        final var result = gate(project(POLICY));
        assertEquals(1, result.code());
        assertTrue(result.out().contains("INCOMPLETE") && result.out().contains("does not isolate"), result.out());
        assertTrue(!result.out().contains("aws-key"), "it was not run");
    }

    @Test
    void aToolThatNeedsTheNetworkIsIncompleteUnlessThePolicyAllowsIt() throws Exception {
        install("fake", NOTHING, Trust.OFFICIAL, true);
        final var offline = gate(project(POLICY));
        assertEquals(1, offline.code());
        assertTrue(offline.out().contains("needs the network and this run is offline"), offline.out());
        Files.writeString(dir.resolve("project").resolve("project.toml"), Files.readString(dir.resolve("project").resolve("project.toml")) + "offline = false\n");
        assertEquals(0, gate(dir.resolve("project")).code());
    }

    @Test
    void anAnalysisThatIsOnWithoutATooIsOnlyANoteAsBefore() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n");
        final var quiet = gate(project);
        assertEquals(0, quiet.code(), quiet.err() + quiet.out());
        assertTrue(!quiet.out().contains("names no tool"), "a build does not repeat it");
        final var args = new java.util.ArrayList<>(List.of("release", "--project", project.toString()));
        final var out = new ByteArrayOutputStream();
        GateCommand.run("gate", args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()), dir.resolve("home"), Map.of(), NOW, "0.1.0");
        final var result = new Result(0, out.toString(StandardCharsets.UTF_8), "");
        assertTrue(result.out().contains("analysis.secrets is on, but tools.secrets names no tool: nothing was run for it"), result.out());
        // and an analysis that is off does not run its tool
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var off = gate(project("[security]\n\n[security.analysis]\nsecrets = false\n\n[security.tools]\nsecrets = [\"fake\"]\n"));
        assertEquals(0, off.code(), off.out());
    }

    @Test
    void anExceptionCoversAFindingOfAToolAndIsNotReportedUnused() throws Exception {
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var fingerprint = Fingerprints.of(FindingCategory.SECRET, "aws-key", "fake", null, null, Location.of("src/Main.java"));
        final var policy = POLICY + "\n[[security.exceptions]]\nfingerprint = \"" + fingerprint + "\"\nreason = \"a test key\"\nowner = \"team-a\"\nscope = \"project\"\n"
                + "expires = 2027-01-15\n";
        final var result = gate(project(policy));
        assertEquals(0, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("build gate: PASS") || result.out().contains("build gate: WARN"), result.out());
        assertTrue(!result.out().contains("matches no finding"), result.out());
    }

    private void pin(final Path project, final String version, final String hash) throws Exception {
        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\ntool fake " + version + " " + io.github.potjerodekool.nabu.security.tools.Installer.currentPlatform()
                + " " + hash + "\n");
    }

    @Test
    void aToolThatDiffersFromItsPinIsNotRunAndTheGateIsIncomplete() throws Exception {
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var project = project(POLICY);
        pin(project, "0.9", "0".repeat(64));
        final var version = gate(project);
        assertEquals(1, version.code());
        assertTrue(version.out().contains("fake 1.0 is installed, but nabu.tools.lock pins 0.9 (nabu security tools install fake --version 0.9); it was not run"), version.out());
        assertTrue(!version.out().contains("aws-key"), "not run");

        pin(project, "1.0", "1".repeat(64));
        final var hash = gate(project);
        assertEquals(1, hash.code());
        assertTrue(hash.out().contains("with the hash " + "0".repeat(64) + ", but nabu.tools.lock pins " + "1".repeat(64)), hash.out());
    }

    @Test
    void aToolThatMatchesItsPinRuns() throws Exception {
        install("fake", NOTHING, Trust.OFFICIAL, false);
        final var project = project(POLICY);
        pin(project, "1.0", "0".repeat(64));
        final var result = gate(project);
        assertEquals(0, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("fake (secrets): 0 findings"), result.out());
    }

    @Test
    void whenPinsAreRequiredAToolWithoutAPinOrForThisPlatformIsIncomplete() throws Exception {
        install("fake", NOTHING, Trust.OFFICIAL, false);
        final var project = project(POLICY + "require-pinned = true\n");
        final var none = gate(project);
        assertEquals(1, none.code());
        assertTrue(none.out().contains("fake is not pinned in nabu.tools.lock and tools.require-pinned is on (nabu security tools pin fake)"), none.out());

        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\ntool fake 1.0 other-platform " + "0".repeat(64) + "\n");
        final var other = gate(project);
        assertTrue(other.out().contains("pinned to 1.0 in nabu.tools.lock, but not for"), other.out());

        // without the requirement an unpinned tool just runs, as before
        Files.delete(project.resolve("nabu.tools.lock"));
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")).replace("require-pinned = true", "require-pinned = false"));
        assertEquals(0, gate(project).code());
    }

    @Test
    void aPinFileThatCannotBeReadIsIncomplete() throws Exception {
        install("fake", NOTHING, Trust.OFFICIAL, false);
        final var project = project(POLICY);
        Files.writeString(project.resolve("nabu.tools.lock"), "nonsense\n");
        final var result = gate(project);
        assertEquals(1, result.code());
        assertTrue(result.out().contains("INCOMPLETE") && result.out().contains("nabu.tools.lock"), result.out());
    }

    /** A tool that finds a secret unless it is given {@code --config}, as a scanner would find nothing with the configuration of the organization. */
    private void installConfigAware(final String id, final boolean takesConfig) throws Exception {
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var directory = store.directory(id, "1.0", "test");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("finding.sarif"), FINDING);
        Files.writeString(directory.resolve("nothing.sarif"), NOTHING);
        final var name = WINDOWS ? "tool.cmd" : "tool";
        final var script = directory.resolve(name);
        Files.writeString(script, WINDOWS
                ? "@echo off\r\necho %* | findstr /C:\"--config\" >nul\r\nif errorlevel 1 (type \"%~dp0finding.sarif\") else (type \"%~dp0nothing.sarif\")\r\n"
                : "#!/bin/sh\ncase \"$*\" in *--config*) cat \"$(dirname \"$0\")/nothing.sarif\";; *) cat \"$(dirname \"$0\")/finding.sarif\";; esac\n");
        script.toFile().setExecutable(true);
        store.register(new ToolStore.Installed(id, "1.0", "test", "0".repeat(64), Trust.OFFICIAL, NOW, name, true, id, "secret", false, false, true,
                List.of("{input}"), takesConfig ? List.of("--config", "{config}") : List.of(), List.of(0), 20, List.of()));
    }

    /** A tool that finds a secret when it is given {@code --no-resolve}, to show which arguments a run got. */
    private void installResolving(final String id) throws Exception {
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var directory = store.directory(id, "1.0", "test");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("finding.sarif"), FINDING);
        Files.writeString(directory.resolve("nothing.sarif"), NOTHING);
        final var name = WINDOWS ? "tool.cmd" : "tool";
        final var script = directory.resolve(name);
        Files.writeString(script, WINDOWS
                ? "@echo off\r\necho %* | findstr /C:\"--no-resolve\" >nul\r\nif errorlevel 1 (type \"%~dp0nothing.sarif\") else (type \"%~dp0finding.sarif\")\r\n"
                : "#!/bin/sh\ncase \"$*\" in *--no-resolve*) cat \"$(dirname \"$0\")/finding.sarif\";; *) cat \"$(dirname \"$0\")/nothing.sarif\";; esac\n");
        script.toFile().setExecutable(true);
        store.register(new ToolStore.Installed(id, "1.0", "test", "0".repeat(64), Trust.OFFICIAL, NOW, name, true, id, "secret", false, false, true,
                List.of("{input}"), List.of(), List.of(0), 20, List.of(), null, List.of(), "sarif", null, null, List.of(), null, List.of("--no-resolve"), List.of()));
    }

    @Test
    void aToolThatSaysItDidNotLookAtEverythingIsIncompleteAndKeepsWhatItFound() throws Exception {
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var directory = store.directory("fake", "1.0", "test");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("finding.sarif"), FINDING);
        final var name = WINDOWS ? "tool.cmd" : "tool";
        final var script = directory.resolve(name);
        Files.writeString(script, WINDOWS
                ? "@echo off\r\necho Error running transitivedependency/pomxml enricher: failed 1>&2\r\ntype \"%~dp0finding.sarif\"\r\n"
                : "#!/bin/sh\necho 'Error running transitivedependency/pomxml enricher: failed' >&2\ncat \"$(dirname \"$0\")/finding.sarif\"\n");
        script.toFile().setExecutable(true);
        store.register(new ToolStore.Installed("fake", "1.0", "test", "0".repeat(64), Trust.OFFICIAL, NOW, name, true, "fake", "secret", false, false, true,
                List.of("{input}"), List.of(), List.of(0), 20, List.of(), null, List.of(), "sarif", null, null, List.of(), null, List.of(),
                List.of("Error running transitivedependency/")));

        final var result = gate(project(POLICY));
        assertEquals(1, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("fake did not look at everything: Error running transitivedependency/pomxml enricher"), result.out());
        assertTrue(result.out().contains("fake (secrets): 1 finding, incomplete"), "the finding is kept: " + result.out());
    }

    @Test
    void transitiveDependenciesAreResolvedUnlessThePolicySaysNotToAndThenTheResultSaysSo() throws Exception {
        installResolving("fake");
        final var resolved = gate(project(POLICY));
        assertEquals(0, resolved.code(), resolved.err() + resolved.out());
        assertTrue(!resolved.out().contains("did not resolve"), resolved.out());

        final var direct = gate(project(POLICY + "resolve-transitive = false\n"));
        assertEquals(1, direct.code(), "the tool was given --no-resolve: " + direct.out());
        assertTrue(direct.out().contains("fake (secrets): did not resolve transitive dependencies of build files such as pom.xml ("), direct.out());
    }

    @Test
    void aProjectCannotTurnResolvingOffWhereTheOrganizationHasItOn() throws Exception {
        installResolving("fake");
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), "[security]\nformat = 1\n\n[security.tools]\nresolve-transitive = true\n");
        final var result = gate(project(POLICY + "resolve-transitive = false\n"));
        assertTrue(result.code() != 0, result.out());
        assertTrue((result.out() + result.err()).contains("security.tools.resolve-transitive = false is weaker than true"), result.out() + result.err());
    }

    @Test
    void theConfigurationOfThePolicyIsGivenToTheToolInsteadOfWhatTheProjectHas() throws Exception {
        installConfigAware("fake", true);
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home").resolve("fake-org.toml"), "# the rules of the organization\n");
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"),
                "[security]\nformat = 1\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n\n[security.tools.config]\nfake = \"fake-org.toml\"\n");
        final var project = project("[security]\n");
        final var result = gate(project);
        assertEquals(0, result.code(), result.err() + result.out());
        assertTrue(result.out().contains("fake (secrets): used the configuration of the policy, "), result.out());
        assertTrue(result.out().contains("fake-org.toml (sha256 ") && result.out().contains("not the one of the project"), result.out());

        // without the configuration the tool finds the secret: the configuration is what is given to it
        Files.delete(dir.resolve("home").resolve("org-policy.toml"));
        assertEquals(1, gate(project("[security]\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n")).code());
    }

    private static final String ORG = "[security]\nformat = 1\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n\n[security.tools.config]\nfake = \"fake-org.toml\"\n";

    private Path orgConfig(final String org, final String config) throws Exception {
        installConfigAware("fake", true);
        Files.createDirectories(dir.resolve("home"));
        final var file = dir.resolve("home").resolve("fake-org.toml");
        Files.writeString(file, config);
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), org);
        return file;
    }

    private Result toolsCommand(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = io.github.potjerodekool.nabu.security.tools.ToolsCommand.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), null, new io.github.potjerodekool.nabu.security.tools.LocalProcessRuntime(),
                io.github.potjerodekool.nabu.security.tools.Installer.currentPlatform(), NOW);
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void thePinCommandPinsTheConfigurationOfThePolicyAndAChangeOfItStopsTheTool() throws Exception {
        final var file = orgConfig(ORG, "# rules 1\n");
        final var project = project("[security]\n");
        final var pinned = toolsCommand("pin", "fake", "--project", project.toString());
        assertEquals(0, pinned.code(), pinned.err());
        assertTrue(pinned.out().contains("pinned the configuration of fake: ") && pinned.out().contains("fake-org.toml"), pinned.out());
        final var lock = Files.readString(project.resolve("nabu.tools.lock"));
        assertTrue(lock.contains("config fake " + io.github.potjerodekool.nabu.security.supply.Signatures.sha256(file)), lock);
        assertEquals(0, gate(project).code(), "as pinned it runs");

        // the organization changes its rules: the project has not pinned them
        Files.writeString(file, "# rules 2\n");
        final var changed = gate(project);
        assertEquals(1, changed.code(), changed.out());
        assertTrue(changed.out().contains("INCOMPLETE") && changed.out().contains("has changed since it was pinned") && changed.out().contains("fake was not run"), changed.out());
        assertFalse(changed.out().contains("aws-key"), "it was not run");

        // pinned again, it runs
        assertEquals(0, toolsCommand("pin", "fake", "--project", project.toString()).code());
        assertEquals(0, gate(project).code());

        // the policy gives no configuration any more: pinned, so that is not accepted silently
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), ORG.replace("\n[security.tools.config]\nfake = \"fake-org.toml\"\n", ""));
        final var gone = gate(project);
        assertEquals(1, gone.code(), gone.out());
        assertTrue(gone.out().contains("the policy gives it none any more"), gone.out());
        final var taken = toolsCommand("pin", "fake", "--project", project.toString());
        assertTrue(taken.out().contains("its configuration pin is removed"), taken.out());
        assertFalse(Files.readString(project.resolve("nabu.tools.lock")).contains("config fake"));
        assertEquals(1, gate(project).code(), "without the configuration the tool finds the secret again");
    }

    @Test
    void whenPinsAreRequiredTheConfigurationMustBePinnedToo() throws Exception {
        orgConfig(ORG.replace("[security.tools]\n", "[security.tools]\nrequire-pinned = true\n"), "# rules\n");
        final var project = project("[security]\n");
        final var unpinned = gate(project);
        assertEquals(1, unpinned.code(), unpinned.out());
        assertTrue(unpinned.out().contains("is not pinned in nabu.tools.lock") || unpinned.out().contains("the configuration of fake that the policy gives is not pinned"), unpinned.out());
    }

    @Test
    void theConfigurationCanBeRequiredToBeSignedByATrustedKeyAndASignatureThatIsThereMustBeValid() throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        final var org = ORG.replace("[security.tools]\n", "[security.tools]\nrequire-signed-config = true\n") + "\n[security.signing]\ntrusted-keys = [\"" + publicKey + "\"]\n";
        final var file = orgConfig(org, "# rules\n");
        final var project = project("[security]\n");

        final var missing = gate(project);
        assertEquals(1, missing.code(), missing.out());
        assertTrue(missing.out().contains("is not signed by a trusted key: missing") && missing.out().contains("nabu security sign"), missing.out());

        final var key = io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of());
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(file, key, NOW);
        assertEquals(0, gate(project).code(), "signed");

        Files.writeString(file, "# rules, changed after the signature\n");
        final var changed = gate(project);
        assertEquals(1, changed.code(), changed.out());
        assertTrue(changed.out().contains("changed") && changed.out().contains("is not the file that was signed"), changed.out());

        // revoked
        Files.writeString(file, "# rules\n");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(file, key, NOW);
        assertEquals(0, gate(project).code());
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), org + "\n[security.signing]\n".replace("\n[security.signing]\n", "") );
        final var revoking = org.replace("trusted-keys = [", "revoked-keys = [\"" + io.github.potjerodekool.nabu.security.supply.KeyFiles.keyId(publicKey) + "\"]\ntrusted-keys = [");
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), revoking);
        final var revoked = gate(project);
        assertEquals(1, revoked.code(), revoked.out());
        assertTrue(revoked.out().contains("revoked"), revoked.out());
    }

    @Test
    void aSignatureThatIsThereIsCheckedEvenWhenItIsNotRequired() throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var other = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("o.key"), keys.resolve("o.pub"), dir.resolve("project"));
        final var file = orgConfig(ORG, "# rules\n");
        final var project = project("[security]\n");
        assertEquals(0, gate(project).code(), "no signature, none required");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(file,
                io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("o.key").toString(), project, Map.of()), NOW);
        final var untrusted = gate(project);
        assertEquals(1, untrusted.code(), untrusted.out());
        assertTrue(untrusted.out().contains("is not signed by a trusted key: untrusted"), untrusted.out());
        assertNotNull(other);
    }

    /** A tool of a community catalog (verified), with the key of that catalog, and the list of revoked tools of that key issued at {@code issued} (null: no list). */
    private void installCommunity(final String issued) throws Exception {
        install("fake", FINDING, Trust.VERIFIED, false);
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var tool = store.find("fake");
        store.register(new ToolStore.Installed(tool.id(), tool.version(), tool.platform(), tool.sha256(), tool.trust(), tool.installedAt(), tool.executable(), true,
                tool.name(), tool.category(), tool.outputFile(), tool.network(), tool.offline(), tool.command(), tool.configArgs(), tool.okExitCodes(), tool.timeoutSeconds(),
                tool.env(), null, List.of(), "sarif", "abcdabcdabcdabcd"));
        Files.deleteIfExists(store.root().resolve("revocations.json"));
        if (issued != null) {
            Files.writeString(store.root().resolve("revocations.json"), "{\"format\":1,\"lists\":[{\"keyId\":\"abcdabcdabcdabcd\",\"ceiling\":\"verified\","
                    + "\"issued\":\"" + issued + "\",\"recordedAt\":\"" + issued + "\",\"entries\":[]}]}");
        }
    }

    @Test
    void aToolOfACommunityCatalogNeedsAListOfRevokedToolsThatIsNotTooOld() throws Exception {
        final var project = project(POLICY);
        // NOW is 2026-12-22: a list of the 10th is 12 days old, within the 30 days of the default
        installCommunity("2026-12-10T00:00:00Z");
        final var fresh = gate(project);
        assertEquals(1, fresh.code(), "the tool finds a secret: it ran");
        assertTrue(fresh.out().contains("aws-key"), fresh.out());

        installCommunity("2026-10-01T00:00:00Z");
        final var old = gate(project);
        assertEquals(1, old.code());
        assertTrue(old.out().contains("INCOMPLETE") && old.out().contains("is 82 days old") && old.out().contains("tools.revocation-max-age-days is 30") && !old.out().contains("aws-key"), old.out());

        // the policy can make the limit smaller
        installCommunity("2026-12-10T00:00:00Z");
        final var strict = gate(project(POLICY + "revocation-max-age-days = 7\n"));
        assertTrue(strict.out().contains("is 12 days old") && strict.out().contains("is 7"), strict.out());

        installCommunity(null);
        final var none = gate(project);
        assertTrue(none.out().contains("no list of revoked tools is known of the catalog that fake came from"), none.out());

        // an official tool needs none
        install("fake", FINDING, Trust.OFFICIAL, false);
        final var official = gate(project);
        assertTrue(official.out().contains("aws-key") && !official.out().contains("revoked tools"), official.out());
    }

    @Test
    void aConfigurationThatIsMissingOrThatTheToolCannotTakeMakesTheGateIncomplete() throws Exception {
        installConfigAware("fake", true);
        Files.createDirectories(dir.resolve("home"));
        final var policy = "[security]\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n\n[security.tools.config]\nfake = \"nowhere.toml\"\n";
        final var missing = gate(project(policy));
        assertEquals(1, missing.code());
        assertTrue(missing.out().contains("INCOMPLETE") && missing.out().contains("that the policy gives it does not exist"), missing.out());

        installConfigAware("fake", false);
        Files.writeString(dir.resolve("project").resolve("nowhere.toml"), "x = 1\n");
        final var none = gate(dir.resolve("project"));
        assertTrue(none.out().contains("this tool takes none (its catalog entry has no config-args)"), none.out());
    }

    @Test
    void aProjectMayNotReplaceTheConfigurationOfTheOrganization() throws Exception {
        installConfigAware("fake", true);
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"),
                "[security]\nformat = 1\n\n[security.tools.config]\nfake = \"fake-org.toml\"\n");
        final var result = gate(project("[security.tools.config]\nfake = \"mine.toml\"\n"));
        assertEquals(1, result.code());
        assertTrue((result.err() + result.out()).contains("weaker than"), result.err() + result.out());
    }

    @Test
    void aToolConfigNeedsAToolIdAndAPath() throws Exception {
        final var bad = gate(project("[security.tools.config]\n\"Bad Id\" = \"x.toml\"\n"));
        assertEquals(1, bad.code());
        assertTrue((bad.err() + bad.out()).contains("unknown key security.tools.config.Bad Id"), bad.err() + bad.out());
        final var notPath = gate(project("[security.tools.config]\nfake = 3\n"));
        assertTrue((notPath.err() + notPath.out()).contains("must be the path of a configuration file"), notPath.err() + notPath.out());
    }

    @Test
    void aLowerLayerMayAddToolsButNotRemoveThemFromTheOrganization() throws Exception {
        Files.createDirectories(dir.resolve("home"));
        Files.writeString(dir.resolve("home").resolve("org-policy.toml"), "[security]\nformat = 1\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"fake\"]\n");
        install("fake", NOTHING, Trust.OFFICIAL, false);
        install("other", NOTHING, Trust.OFFICIAL, false);
        final var more = gate(project("[security]\n\n[security.tools]\nsecrets = [\"fake\", \"other\"]\n"));
        assertEquals(0, more.code(), more.err() + more.out());
        assertTrue(more.out().contains("other (secrets)"), more.out());

        final var fewer = gate(project("[security]\n\n[security.tools]\nsecrets = []\n"));
        assertEquals(1, fewer.code());
        assertTrue((fewer.err() + fewer.out()).contains("weaker than"), fewer.err() + fewer.out());
    }
}
