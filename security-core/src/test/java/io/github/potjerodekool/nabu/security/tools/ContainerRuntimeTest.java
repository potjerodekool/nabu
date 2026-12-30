package io.github.potjerodekool.nabu.security.tools;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The command line, the mounts, the environment and the time limit of the container runtime, tested with a stand-in for the engine: no real engine or image is used. */
class ContainerRuntimeTest {

    private static final String IMAGE = "debian@sha256:" + "ab".repeat(32);
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("windows");

    @TempDir
    Path dir;

    private ToolRuntime.RunRequest request(final boolean network, final List<String> passEnvironment) throws Exception {
        final var install = Files.createDirectories(dir.resolve("install/tool/1.0/linux-x86_64"));
        final var executable = Files.writeString(install.resolve("bin-tool"), "x");
        final var project = Files.createDirectories(dir.resolve("project"));
        final var config = Files.writeString(dir.resolve("rules.yml"), "rules: []\n");
        final var out = Files.createDirectories(dir.resolve("out"));
        return new ToolRuntime.RunRequest(executable, List.of("scan", "--config", config.toString(), "--format", "sarif", "--output", out.resolve("result.sarif").toString(),
                project.toString()), passEnvironment, 30, 1000, install, out, network);
    }

    @Test
    void aContainerHasNoNetworkNoCapabilitiesAReadOnlyRootAndOnlyWhatTheRunNeeds() throws Exception {
        final var runtime = new ContainerRuntime("docker", IMAGE, Map.of("SECRET_TOKEN", "do-not-print-me", "OTHER", "x"));
        final var command = runtime.command(request(false, List.of("SECRET_TOKEN", "NOT_SET")), "nabu-tool-test");
        final var text = String.join(" ", command);
        assertEquals("docker", command.get(0));
        assertTrue(text.contains("--network none") && text.contains("--read-only") && text.contains("--cap-drop ALL") && text.contains("--security-opt no-new-privileges"), text);
        assertTrue(text.contains("--pids-limit 1024") && text.contains("--memory 4g") && text.contains("--tmpfs /work:rw,size=1g,mode=1777") && text.contains("--name nabu-tool-test"), text);
        assertTrue(text.contains(":/tool:ro"), "the install directory is read-only: " + text);
        assertTrue(text.contains(":/out:rw"), text);
        assertTrue(text.contains("-e SECRET_TOKEN") && !text.contains("do-not-print-me"), "a variable is passed by name, never by value: " + text);
        assertFalse(text.contains("NOT_SET") || text.contains("OTHER"), "only what the definition names, and only if it is set: " + text);
        // the image, then the executable inside /tool, then the arguments with the host paths translated
        final int image = command.indexOf(IMAGE);
        assertEquals("/tool/bin-tool", command.get(image + 1));
        final var arguments = command.subList(image + 2, command.size());
        assertEquals("scan", arguments.get(0));
        assertTrue(arguments.get(2).matches("/in/\\d+/rules\\.yml"), arguments.toString());
        assertEquals("/out/result.sarif", arguments.get(6));
        assertTrue(arguments.get(7).matches("/in/\\d+"), arguments.toString());
        assertTrue(text.contains(":" + arguments.get(7) + ":ro") && text.contains(":" + arguments.get(2) + ":ro"), "the inputs are read-only: " + text);
        assertFalse(arguments.stream().anyMatch(a -> a.contains(dir.toString())), "no host path is left in the arguments: " + arguments);
    }

    @Test
    void onlyAToolThatNeedsTheNetworkGetsOne() throws Exception {
        final var runtime = new ContainerRuntime("podman", IMAGE, Map.of());
        assertTrue(String.join(" ", runtime.command(request(true, List.of()), "n")).contains("--network private"), "Podman gets its own default network (a bridge needs nftables)");
        assertTrue(String.join(" ", new ContainerRuntime("docker", IMAGE, Map.of()).command(request(true, List.of()), "n")).contains("--network bridge"));
        assertTrue(String.join(" ", new ContainerRuntime("docker", IMAGE, Map.of()).command(request(false, List.of()), "n")).contains("--network none"));
        assertEquals("podman", runtime.command(request(false, List.of()), "n").get(0));
        assertTrue(runtime.isolates());
        assertTrue(runtime.name().startsWith("container"));
    }

    @Test
    void anImageThatIsNotNamedByDigestAndAnUnknownRuntimeAreRefused() throws Exception {
        assertTrue(assertThrows(ToolException.class, () -> new ContainerRuntime("docker", "debian:12", Map.of())).getMessage().contains("by digest"));
        assertThrows(ToolException.class, () -> new ContainerRuntime("docker", null, Map.of()));
        assertThrows(ToolException.class, () -> new ContainerRuntime("docker", "debian@sha256:abc", Map.of()));
        assertTrue(assertThrows(ToolException.class, () -> ToolRuntimes.fromEnvironment(Map.of("NABU_TOOLS_RUNTIME", "kubernetes"))).getMessage().contains("local, docker or podman"));
        assertTrue(ToolRuntimes.fromEnvironment(Map.of()) instanceof LocalProcessRuntime);
        assertTrue(ToolRuntimes.fromEnvironment(Map.of("NABU_TOOLS_RUNTIME", "local")) instanceof LocalProcessRuntime);
        final var docker = ToolRuntimes.fromEnvironment(Map.of("NABU_TOOLS_RUNTIME", "Docker", "NABU_TOOLS_IMAGE", IMAGE));
        assertTrue(docker instanceof ContainerRuntime && docker.isolates());
        assertThrows(ToolException.class, () -> ToolRuntimes.fromEnvironment(Map.of("NABU_TOOLS_RUNTIME", "docker")), "no image");
        final var runtime = new ContainerRuntime("docker", IMAGE, Map.of());
        final var outside = new ToolRuntime.RunRequest(dir.resolve("elsewhere"), List.of(), List.of(), 5, 100, dir.resolve("install"), null, false);
        assertTrue(assertThrows(ToolException.class, () -> runtime.command(outside, "n")).getMessage().contains("directory of the install"));
        assertThrows(ToolException.class, () -> runtime.command(new ToolRuntime.RunRequest(dir.resolve("elsewhere"), List.of(), List.of(), 5, 100), "n"));
    }

    @Test
    void underDockerWithoutRootTheToolRunsAsTheRootOfTheContainer() throws Exception {
        Assumptions.assumeFalse(WINDOWS, "the owner of a directory is a number only on a Unix file system");
        final var runtime = new ContainerRuntime("docker", IMAGE, Map.of());
        final var request = request(false, List.of());
        final var usual = runtime.command(request, "n", false);
        final var rootless = runtime.command(request, "n", true);
        assertEquals("0:0", rootless.get(rootless.indexOf("--user") + 1));
        org.junit.jupiter.api.Assertions.assertNotEquals("0:0", usual.get(usual.indexOf("--user") + 1));
        assertTrue(rootless.contains("--cap-drop") && rootless.contains("no-new-privileges"), rootless.toString());
    }

    /** A script that stands in for the engine: it writes its arguments to the output, exits with the code in {@code EXIT} and logs a {@code kill}. */
    private Path fakeEngine(final String body) throws Exception {
        final var script = dir.resolve("fake-engine");
        Files.writeString(script, "#!/bin/sh\n" + body + "\n");
        script.toFile().setExecutable(true);
        return script;
    }

    @Test
    void theRunReturnsTheExitCodeAndTheOutputOfTheEngine() throws Exception {
        Assumptions.assumeFalse(WINDOWS, "the stand-in for the engine is a shell script");
        final var engine = fakeEngine("echo \"args: $*\"; echo problem >&2; exit 3");
        final var result = new ContainerRuntime(engine.toString(), IMAGE, Map.of("PATH", System.getenv("PATH"))).run(request(false, List.of()));
        assertEquals(3, result.exitCode());
        assertTrue(result.stdout().contains("args: run --rm --name nabu-tool-") && result.stdout().contains("--network none"), result.stdout());
        assertEquals("problem", result.stderr().strip());
        assertFalse(result.timedOut());
    }

    @Test
    void aRunThatTakesTooLongIsStoppedByAskingTheEngineToKillTheContainer() throws Exception {
        Assumptions.assumeFalse(WINDOWS, "the stand-in for the engine is a shell script");
        final var log = dir.resolve("log.txt");
        final var engine = fakeEngine("if [ \"$1\" = kill ]; then echo \"kill $2\" >> " + log + "; exit 0; fi\nexec sleep 30");
        final var slow = new ToolRuntime.RunRequest(request(false, List.of()).executable(), List.of(), List.of(), 1, 1000, dir.resolve("install/tool/1.0/linux-x86_64"), null, false);
        final var result = new ContainerRuntime(engine.toString(), IMAGE, Map.of("PATH", System.getenv("PATH"))).run(slow);
        assertTrue(result.timedOut());
        assertEquals(-1, result.exitCode());
        assertTrue(Files.readString(log).startsWith("kill nabu-tool-"), "the container was killed by name");
    }

    @Test
    void anEngineThatIsNotThereIsAToolErrorAndNotAPass() throws Exception {
        final var runtime = new ContainerRuntime(dir.resolve("no-such-engine").toString(), IMAGE, Map.of());
        assertTrue(assertThrows(ToolException.class, () -> runtime.run(request(false, List.of()))).getMessage().contains("cannot start"));
    }
}
