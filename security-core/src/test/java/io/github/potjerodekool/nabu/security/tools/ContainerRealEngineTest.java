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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ContainerRuntime} against a real engine and a real image. It runs only with {@code -Dnabu.container.image=<name@sha256:...>} (an image that is already on the machine; nothing is
 * pulled) and, if the engine is not {@code docker}, {@code -Dnabu.container.engine=<program>}. The "tool" is a shell script in the install directory, run by the {@code /bin/sh} of the image
 * (a Linux with busybox, for example Alpine): the test is about what the container allows, not about a real tool.
 */
class ContainerRealEngineTest {

    @TempDir
    Path dir;

    private ContainerRuntime runtime() {
        final var image = System.getProperty("nabu.container.image");
        Assumptions.assumeTrue(image != null && !image.isBlank(), "no image given (-Dnabu.container.image=name@sha256:...)");
        final var env = new java.util.HashMap<>(System.getenv());
        env.put("NABU_TEST_SECRET", "must-not-reach-the-tool");
        return new ContainerRuntime(System.getProperty("nabu.container.engine", "docker"), image, env);
    }

    private ToolRuntime.RunRequest request(final String script, final boolean network, final List<String> args, final int seconds) throws Exception {
        final var install = Files.createDirectories(dir.resolve("install"));
        final var tool = install.resolve("tool.sh");
        Files.writeString(tool, "#!/bin/sh\n" + script + "\n");
        tool.toFile().setExecutable(true);
        final var out = Files.createDirectories(dir.resolve("out"));
        return new ToolRuntime.RunRequest(tool, args, List.of(), seconds, 100_000, install, out, network);
    }

    @Test
    void theToolRunsReadOnlyWithoutNetworkAndWritesOnlyToTheOutputDirectory() throws Exception {
        final var runtime = runtime();
        final var input = Files.writeString(dir.resolve("input.txt"), "the input\n");
        final var outFile = dir.resolve("out").resolve("result.txt");
        final var script = String.join("\n",
                "echo \"args: $*\"",
                "echo \"input: $(cat \"$1\")\"",
                "echo \"home: $HOME\"",
                "echo \"secret: ${NABU_TEST_SECRET:-none}\"",
                "echo \"whoami-uid: $(id -u)\"",
                "(echo x > /tool/new.txt) 2>/dev/null && echo tool-writable || echo tool-readonly",
                "(echo x > /in/0/input.txt) 2>/dev/null && echo input-writable || echo input-readonly",
                "(echo x > /etc/nabu-test) 2>/dev/null && echo root-writable || echo root-readonly",
                "(echo x > /work/w.txt) 2>/dev/null && echo work-writable || echo work-readonly",
                "(echo done > \"$2\") 2>/dev/null && echo out-writable || echo out-readonly",
                "(wget -q -T 3 -O /dev/null http://1.1.1.1/) 2>/dev/null && echo network-up || echo network-down",
                "exit 4");
        final var result = runtime.run(request(script, false, List.of(input.toString(), outFile.toString()), 120));
        System.out.println("ContainerRealEngineTest stdout:\n" + result.stdout() + "stderr: " + result.stderr());
        assertEquals(4, result.exitCode(), result.stderr());
        final var out = result.stdout();
        assertTrue(out.contains("input: the input"), out);
        assertTrue(out.contains("home: /work"), out);
        // Docker without root: root in the container is the unprivileged user that started it
        assertEquals(Boolean.getBoolean("nabu.container.rootless"), out.contains("whoami-uid: 0"), "the tool runs as root only in a container of an engine without root: " + out);
        assertTrue(out.contains("secret: none"), "a variable of the host that the definition does not name does not reach the tool: " + out);
        assertTrue(out.contains("tool-readonly") && out.contains("input-readonly") && out.contains("root-readonly"), out);
        assertTrue(out.contains("work-writable"), "the work directory is in memory and writable: " + out);
        assertTrue(out.contains("out-writable") && out.contains("network-down"), out);
        assertTrue(Files.isRegularFile(outFile), "what the tool wrote to /out is on the host");
        assertEquals("done", Files.readString(outFile).strip());
        assertFalse(Files.exists(dir.resolve("install").resolve("new.txt")), "the install directory was not written to");
    }

    @Test
    void aRunThatTakesTooLongIsKilledAndTheContainerIsGone() throws Exception {
        final var runtime = runtime();
        final long started = System.nanoTime();
        final var result = runtime.run(request("sleep 120", false, List.of(), 5));
        final long seconds = (System.nanoTime() - started) / 1_000_000_000L;
        assertTrue(result.timedOut(), result.toString());
        assertTrue(seconds < 60, "stopped after " + seconds + " s");
    }

    @Test
    void aToolThatNeedsTheNetworkGetsItAndAToolThatDoesNotCannotUseIt() throws Exception {
        final var runtime = runtime();
        final var script = "ls /sys/class/net | grep -vc '^lo$' || true";
        final var without = runtime.run(request(script, false, List.of(), 60));
        final var with = runtime.run(request(script, true, List.of(), 60));
        System.out.println("interfaces without network: " + without.stdout().strip() + ", with network: " + with.stdout().strip());
        assertTrue(Integer.parseInt(without.stdout().strip().split("\\s+")[0]) == 0, without.stdout());
        assertTrue(Integer.parseInt(with.stdout().strip().split("\\s+")[0]) >= 1, with.stdout());
    }

    /**
     * A real tool in the container: the Linux Semgrep that {@code SemgrepTest} installs from the catalog ({@code -Dnabu.container.semgrep=<the linux-x86_64 install directory>}, a
     * Linux x86-64 host, and an image with glibc), run without network, read-only, as the user of the output directory. Its output is read by the adapter.
     */
    @Test
    void theRealSemgrepRunsInTheContainerAndItsOutputIsRead() throws Exception {
        final var home = System.getProperty("nabu.container.semgrep");
        Assumptions.assumeTrue(home != null && !home.isBlank(), "no Semgrep installation given (-Dnabu.container.semgrep=<install directory>)");
        final var runtime = runtime();
        final var install = Path.of(home);
        final var src = Files.createDirectories(dir.resolve("src"));
        Files.writeString(src.resolve("A.java"), "class A { void f() throws Exception { java.security.MessageDigest.getInstance(\"MD5\"); } }\n");
        final var rules = Files.writeString(dir.resolve("rules.yml"), String.join("\n",
                "rules:", "  - id: no-md5", "    languages: [java]", "    severity: WARNING", "    message: MD5 is broken", "    pattern: java.security.MessageDigest.getInstance(\"MD5\")", ""));
        final var out = Files.createDirectories(dir.resolve("out"));
        final var request = new ToolRuntime.RunRequest(install.resolve("python/bin/python3.13"),
                List.of("-s", "-m", "semgrep.console_scripts.pysemgrep", "scan", "--json", "--metrics=off", "--disable-version-check", "--quiet", "--config", rules.toString(), src.toString()),
                List.of(), 300, 5_000_000, install, out, false);
        final var result = runtime.run(request);
        System.out.println("semgrep in the container: exit " + result.exitCode() + ", stderr " + result.stderr().lines().filter(l -> !l.contains("level=warning")).limit(3).toList());
        assertEquals(0, result.exitCode(), result.stderr());
        final var found = SemgrepJsonAdapter.parse(result.stdout(), "semgrep", io.github.potjerodekool.nabu.security.FindingCategory.CODE, dir);
        assertEquals(1, found.size(), result.stdout());
        assertTrue(found.get(0).ruleId().endsWith("no-md5"), found.get(0).ruleId());
    }
}
