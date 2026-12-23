package io.github.potjerodekool.nabu.security.tools;

import java.nio.file.Path;
import java.util.List;

/**
 * Where a tool runs. {@link LocalProcessRuntime} is the first one; a container or sandbox runtime comes behind the same interface and is
 * not tied to one product (a provider is any runtime that can meet {@link RunRequest} and say what it {@link #isolates()}).
 */
public interface ToolRuntime {

    String name();

    /** True if the runtime keeps a tool from the network and from writing outside its output; a tool that is not verified needs it. */
    boolean isolates();

    /** @throws ToolException if the tool cannot be started at all; a tool that fails is a {@link RunResult} with its exit code */
    RunResult run(RunRequest request);

    /**
     * @param executable      the file to run (from a verified install)
     * @param arguments       its arguments; there is no shell, so nothing in them is interpreted
     * @param passEnvironment the names of the variables to hand on (all others are removed)
     * @param maxOutputBytes  how much of standard output is kept
     * @param installDirectory the directory of the install that {@code executable} is in (null if not known): a runtime that runs the tool somewhere else puts it there, read-only
     * @param writableDirectory the one directory that the tool may write to besides its own work directory (where {@code {output}} is), or null
     * @param network         true if the tool needs the network (a runtime that isolates keeps every other tool from it)
     */
    record RunRequest(Path executable, List<String> arguments, List<String> passEnvironment, int timeoutSeconds, int maxOutputBytes, Path installDirectory,
                      Path writableDirectory, boolean network) {

        public RunRequest {
            arguments = List.copyOf(arguments);
            passEnvironment = List.copyOf(passEnvironment);
        }

        public RunRequest(final Path executable, final List<String> arguments, final List<String> passEnvironment, final int timeoutSeconds, final int maxOutputBytes) {
            this(executable, arguments, passEnvironment, timeoutSeconds, maxOutputBytes, null, null, false);
        }
    }

    /** @param exitCode -1 if the tool was stopped because it ran too long */
    record RunResult(int exitCode, String stdout, String stderr, boolean timedOut, boolean truncated) {
    }
}
