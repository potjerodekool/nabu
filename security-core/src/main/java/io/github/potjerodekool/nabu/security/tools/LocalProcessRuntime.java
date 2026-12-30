package io.github.potjerodekool.nabu.security.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs a tool as a process of the user. What it <b>does</b> enforce: no shell (the executable and its arguments only), a clean
 * environment (only {@code PATH}, the system variables Windows needs, a work directory as {@code HOME} and {@code TEMP}, and the
 * variables that the definition names), standard input closed, a time limit (the process and its children are killed), a limit on
 * what is kept of the output, a fresh work directory that is removed afterwards, and a refusal to run as {@code root}. What it
 * <b>cannot</b> enforce, and says so in {@link #isolates()}: that the network is off, that the input is read-only, and limits of memory
 * and CPU. A tool that must be isolated (not verified) is therefore not run here; a container or sandbox runtime, behind {@link
 * ToolRuntime}, is for later and is not tied to one product.
 */
public final class LocalProcessRuntime implements ToolRuntime {

    private static final List<String> KEEP = List.of("PATH", "SystemRoot", "SYSTEMROOT", "ComSpec", "COMSPEC", "PATHEXT", "LANG", "LC_ALL");

    private final Map<String, String> environment;

    public LocalProcessRuntime() {
        this(System.getenv());
    }

    public LocalProcessRuntime(final Map<String, String> environment) {
        this.environment = environment;
    }

    @Override
    public String name() {
        return "local process";
    }

    @Override
    public boolean isolates() {
        return false;
    }

    /**
     * The executable and its arguments. A jar is run with the Java of the machine ({@code JAVA_HOME}, else {@code java} on the PATH): its leading
     * {@code -D} and {@code -X} arguments are for the virtual machine. No shell script of the tool is involved, so nothing has to be quoted for one.
     */
    List<String> commandLine(final RunRequest request) {
        final var command = new ArrayList<String>();
        final var arguments = request.arguments();
        int first = 0;
        if (request.executable().toString().endsWith(".jar")) {
            final var home = environment.get("JAVA_HOME");
            command.add(home == null || home.isBlank() ? "java" : Path.of(home, "bin", "java").toString());
            while (first < arguments.size() && (arguments.get(first).startsWith("-D") || arguments.get(first).startsWith("-X"))) {
                command.add(arguments.get(first++));
            }
            command.add("-jar");
        }
        command.add(request.executable().toString());
        command.addAll(arguments.subList(first, arguments.size()));
        return command;
    }

    @Override
    public RunResult run(final RunRequest request) {
        if ("root".equals(System.getProperty("user.name")) && !System.getProperty("os.name", "").toLowerCase().contains("windows")) {
            throw new ToolException("not running a tool as root");
        }
        final Path work;
        try {
            work = Files.createTempDirectory("nabu-tool");
        } catch (final IOException e) {
            throw new ToolException("cannot make a work directory: " + e.getMessage());
        }
        try {
            final var command = new ArrayList<String>();
            command.addAll(commandLine(request));
            final var builder = new ProcessBuilder(command).directory(work.toFile()).redirectInput(ProcessBuilder.Redirect.from(nullFile()));
            final var env = builder.environment();
            env.clear();
            for (final var name : KEEP) {
                final var value = environment.get(name);
                if (value != null) {
                    env.put(name, value);
                }
            }
            env.put("HOME", work.toString());
            env.put("USERPROFILE", work.toString());
            // a Python must not write bytecode into its own installation: the installation is checked against its hash
            env.put("PYTHONDONTWRITEBYTECODE", "1");
            env.put("TEMP", work.toString());
            env.put("TMP", work.toString());
            env.put("TMPDIR", work.toString());
            for (final var name : request.passEnvironment()) {
                final var value = environment.get(name);
                if (value != null) {
                    env.put(name, value);
                }
            }
            final Process process;
            try {
                process = builder.start();
            } catch (final IOException e) {
                throw new ToolException("cannot start " + request.executable().getFileName() + ": " + e.getMessage());
            }
            final var stdout = new Capture(process.getInputStream(), request.maxOutputBytes());
            final var stderr = new Capture(process.getErrorStream(), 65536);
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
                process.descendants().forEach(ProcessHandle::destroyForcibly);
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
        } finally {
            ToolStore.deleteTree(work);
        }
    }

    private static java.io.File nullFile() {
        return new java.io.File(System.getProperty("os.name", "").toLowerCase().contains("windows") ? "NUL" : "/dev/null");
    }

    /** Reads a stream in a thread, keeps at most {@code limit} bytes and drops the rest (so that the tool is never blocked on a full pipe). */
    static final class Capture extends Thread {

        private final InputStream in;
        private final int limit;
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private volatile boolean truncated;

        Capture(final InputStream in, final int limit) {
            super("nabu-tool-output");
            setDaemon(true);
            this.in = in;
            this.limit = limit;
        }

        @Override
        public void run() {
            final var buffer = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(buffer)) > 0) {
                    final int room = limit - kept.size();
                    if (room > 0) {
                        kept.write(buffer, 0, Math.min(n, room));
                    }
                    if (n > room) {
                        truncated = true;
                    }
                }
            } catch (final IOException e) {
                // the process ended: what was read is what there is
            }
        }

        void finish() {
            try {
                join(5000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        String text() {
            return kept.toString(StandardCharsets.UTF_8);
        }

        boolean truncated() {
            return truncated;
        }
    }
}
