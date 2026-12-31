package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs a tool in a container of {@code docker} or {@code podman}, so that it is <b>isolated</b> ({@link #isolates()}): a tool that is not verified may be started here.
 * What the container gets: no network (only a tool whose definition says it needs one gets the default network), a read-only root file system, no capabilities, no new
 * privileges, a limit on processes and memory, the install directory read-only as {@code /tool}, every path that the arguments name read-only as {@code /in/<n>}, the one writable
 * directory of the run (where {@code {output}} is) as {@code /out}, a small work directory and {@code /tmp} that are gone with the container, a user that is not root on the machine (in rootless Docker that is
 * user 0 of the container, see below), and only the environment variables the
 * definition names (passed <b>by name</b>, never as a value on a command line).
 *
 * <p><b>The image is named by digest</b> ({@code name@sha256:...}, in {@code NABU_TOOLS_IMAGE}): a tag can be moved, so Nabu refuses one. It is only a base for the tool (a Linux
 * with a libc that the tool runs on): the tool itself comes from the install directory and has been checked against its hashes. A tool that is built for another operating system than the
 * container's (a Windows program) does not start here. This runtime has been tested with a stand-in for the engine (the command line, the mounts, the exit code, the time limit) and, with
 * {@code ContainerRealEngineTest}, against Docker 29 and an Alpine image.
 */
public final class ContainerRuntime implements ToolRuntime {

    private static final Pattern DIGEST = Pattern.compile(".+@sha256:[0-9a-f]{64}");

    private final String engine;
    private final String image;
    private final Map<String, String> environment;
    private Boolean rootlessDocker;

    /** @param engine {@code docker} or {@code podman}, or the path of such a program */
    public ContainerRuntime(final String engine, final String image, final Map<String, String> environment) {
        if (engine == null || engine.isBlank()) {
            throw new ToolException("no container engine (docker or podman)");
        }
        if (image == null || !DIGEST.matcher(image).matches()) {
            throw new ToolException("the image of the container runtime must be named by digest (name@sha256:<64 hexadecimal characters>) in NABU_TOOLS_IMAGE, not by a tag: "
                    + (image == null ? "none given" : image));
        }
        this.engine = engine;
        this.image = image;
        this.environment = environment;
    }

    @Override
    public String name() {
        return "container (" + Path.of(engine).getFileName() + ")";
    }

    @Override
    public boolean isolates() {
        return true;
    }

    /** The arguments of the engine for a run, and nothing is started. {@code containerName} names the container so that it can be stopped. */
    List<String> command(final RunRequest request, final String containerName) {
        if (request.executable().toString().endsWith(".jar")) {
            throw new ToolException("the container runtime cannot run a Java tool");
        }
        if (request.installDirectory() == null || !request.executable().normalize().startsWith(request.installDirectory().normalize())) {
            throw new ToolException("the container runtime needs the directory of the install and an executable inside it");
        }
        final var install = request.installDirectory().toAbsolutePath().normalize();
        final var inside = "/tool/" + install.relativize(request.executable().toAbsolutePath().normalize()).toString().replace('\\', '/');
        final var command = new ArrayList<String>();
        command.addAll(List.of(engine, "run", "--rm", "--name", containerName, "--network", request.network() ? (isPodman() ? "private" : "bridge") : "none", "--read-only", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "--pids-limit", "1024", "--memory", "4g", "--tmpfs", "/work:rw,size=1g,mode=1777", "--tmpfs", "/tmp:rw,size=1g,mode=1777", "-w", "/work",
                "-e", "HOME=/work", "-e", "USERPROFILE=/work", "-e", "TEMP=/tmp", "-e", "TMP=/tmp", "-e", "TMPDIR=/tmp", "-e", "PYTHONDONTWRITEBYTECODE=1"));
        for (final var name : request.passEnvironment()) {
            if (environment.get(name) != null) {
                command.add("-e");
                command.add(name);
            }
        }
        command.addAll(List.of("-v", install + ":/tool:ro"));
        final var arguments = new ArrayList<String>();
        final var mounted = new LinkedHashMap<Path, String>();
        final var writable = request.writableDirectory() == null ? null : request.writableDirectory().toAbsolutePath().normalize();
        if (writable != null) {
            command.addAll(List.of("-v", writable + ":/out:rw"));
        }
        int n = 0;
        for (final var argument : request.arguments()) {
            Path path = null;
            try {
                final var candidate = Path.of(argument);
                path = candidate.isAbsolute() ? candidate.normalize() : null;
            } catch (final java.nio.file.InvalidPathException e) {
                // not a path: an option or a word
            }
            if (path != null && writable != null && path.startsWith(writable)) {
                arguments.add("/out/" + writable.relativize(path).toString().replace('\\', '/'));
            } else if (path != null && Files.exists(path)) {
                var target = mounted.get(path);
                if (target == null) {
                    target = "/in/" + (n++) + (Files.isDirectory(path) ? "" : "/" + path.getFileName());
                    mounted.put(path, target);
                    command.addAll(List.of("-v", path + ":" + target + ":ro"));
                }
                arguments.add(target);
            } else {
                arguments.add(argument);
            }
        }
        final var uid = ownerOf(writable);
        // never root on the machine: the owner of the writable directory where the file system tells, otherwise nobody (65534). Rootless Docker maps the user that started it to 0 in the
        // container, and every other number to one that owns nothing of the tool or the output, so there the tool runs as 0: the user that started the engine, without capabilities
        command.addAll(List.of("--user", uid == null ? "65534:65534" : isRootlessDocker() ? "0:0" : uid));
        if (uid != null && isPodman()) {
            // rootless Podman maps the user that starts it to root in the container; with keep-id that user keeps its own number, so that files it owns (the tool, the output directory) are its own there too
            command.add("--userns=keep-id");
        }
        command.add(image);
        command.add(inside);
        command.addAll(arguments);
        return command;
    }

    /** Podman's own default network (pasta when rootless, a bridge for root); a bridge needs nftables, which rootless Podman does not need. */
    private boolean isPodman() {
        final var name = Path.of(engine).getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.equals("podman") || name.equals("podman.exe");
    }

    /** Whether the engine is a Docker that runs without root; asked once. An engine that does not answer is not taken for one. */
    boolean isRootlessDocker() {
        if (rootlessDocker == null) {
            rootlessDocker = false;
            if (!isPodman()) {
                try {
                    final var builder = new ProcessBuilder(engine, "info", "--format", "{{.SecurityOptions}}").redirectError(ProcessBuilder.Redirect.DISCARD);
                    builder.environment().clear();
                    builder.environment().putAll(clientEnvironment(List.of()));
                    final var process = builder.start();
                    final var output = new LocalProcessRuntime.Capture(process.getInputStream(), 65536);
                    output.start();
                    if (process.waitFor(30, TimeUnit.SECONDS)) {
                        output.finish();
                        rootlessDocker = process.exitValue() == 0 && output.text().contains("name=rootless");
                    } else {
                        process.destroyForcibly();
                    }
                } catch (final IOException e) {
                    // no engine: the run says so
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return rootlessDocker;
    }

    /** The environment of the engine's program: what it needs to find its engine (on Windows Podman keeps that in the application data), and the variables that are passed on by name. */
    private Map<String, String> clientEnvironment(final List<String> passEnvironment) {
        final var kept = new HashMap<String, String>();
        for (final var name : List.of("PATH", "SystemRoot", "SYSTEMROOT", "ComSpec", "COMSPEC", "PATHEXT", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "XDG_RUNTIME_DIR",
                "DOCKER_HOST", "CONTAINER_HOST")) {
            if (environment.get(name) != null) {
                kept.put(name, environment.get(name));
            }
        }
        for (final var name : passEnvironment) {
            if (environment.get(name) != null) {
                kept.put(name, environment.get(name));
            }
        }
        return kept;
    }

    /** The user and group of the writable directory (so that the tool can write there as the same user), where the file system tells; otherwise none. */
    private static String ownerOf(final Path directory) {
        if (directory == null) {
            return null;
        }
        try {
            final var uid = Files.getAttribute(directory, "unix:uid");
            final var gid = Files.getAttribute(directory, "unix:gid");
            return uid + ":" + gid;
        } catch (final UnsupportedOperationException | IllegalArgumentException | IOException e) {
            return null;
        }
    }

    @Override
    public RunResult run(final RunRequest request) {
        final var containerName = "nabu-tool-" + UUID.randomUUID().toString().substring(0, 12);
        final var command = command(request, containerName);
        final var builder = new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.from(new java.io.File(
                System.getProperty("os.name", "").toLowerCase().contains("windows") ? "NUL" : "/dev/null")));
        builder.environment().clear();
        builder.environment().putAll(clientEnvironment(request.passEnvironment()));
        final Process process;
        try {
            process = builder.start();
        } catch (final IOException e) {
            throw new ToolException("cannot start " + engine + ": " + e.getMessage());
        }
        final var stdout = new LocalProcessRuntime.Capture(process.getInputStream(), request.maxOutputBytes());
        final var stderr = new LocalProcessRuntime.Capture(process.getErrorStream(), 65536);
        stdout.start();
        stderr.start();
        boolean finished;
        try {
            finished = process.waitFor(request.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            // stopping the client does not stop the container: the engine is asked to
            try {
                final var kill = new ProcessBuilder(engine, "kill", containerName).redirectErrorStream(true).start();
                kill.getInputStream().readAllBytes();
                kill.waitFor(30, TimeUnit.SECONDS);
            } catch (final IOException e) {
                // the engine does not answer: the client is stopped below
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            process.destroyForcibly();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        stdout.finish();
        stderr.finish();
        return new RunResult(finished ? process.exitValue() : -1, stdout.text(), stderr.text(), !finished, stdout.truncated());
    }
}
