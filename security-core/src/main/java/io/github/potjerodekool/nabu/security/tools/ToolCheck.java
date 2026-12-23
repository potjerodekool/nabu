package io.github.potjerodekool.nabu.security.tools;

/**
 * The check of an installed tool: <b>is it still the bytes that were installed</b>, and <b>does it start</b> (its health check). A tool that is not verified is
 * not started in a runtime that does not isolate; it is started here only when the user says so ({@code runUnisolated}), and only after the bytes have been
 * compared with what was installed, which is what the user accepted by its hash.
 */
public final class ToolCheck {

    public enum Status {
        /** The bytes are the installed ones and the tool started. */
        OK,
        /** The bytes are right; the tool was not started (it is not verified and the runtime does not isolate, and it was not asked for). */
        NOT_STARTED,
        /** The executable differs from what was installed, or is gone. */
        CHANGED,
        /** The tool does not start (exit code, time) or its health check is not known. */
        FAILED
    }

    public record Result(Status status, String message) {
    }

    private ToolCheck() {
    }

    public static Result check(final ToolStore store, final ToolRuntime runtime, final ToolStore.Installed tool, final boolean runUnisolated) {
        final var revoked = new Revocations(store.root()).problem(tool);
        if (revoked != null) {
            return new Result(Status.FAILED, revoked);
        }
        final var changed = store.changedSinceInstall(tool);
        if (changed != null) {
            return new Result(Status.CHANGED, changed);
        }
        final var recorded = ToolStore.hashRecorded(tool)
                ? "the executable is the installed one (sha256 " + tool.executableSha256() + ")"
                + (tool.treeSha256() == null ? "" : ", and so is every other file of the installation (sha256 of its manifest " + tool.treeSha256() + ")")
                : "the hash of the executable was not recorded when it was installed (reinstall it to have it checked)";
        if (tool.healthCheck().isEmpty()) {
            return new Result(Status.FAILED, recorded + "; its health check is not recorded: reinstall it");
        }
        if (tool.trust().needsIsolation() && !runtime.isolates() && !runUnisolated) {
            return new Result(Status.NOT_STARTED, recorded + "; not started: it is not verified and the " + runtime.name()
                    + " runtime does not isolate (--run-unisolated starts it here, without isolation)");
        }
        final ToolRuntime.RunResult result;
        try {
            result = runtime.run(new ToolRuntime.RunRequest(store.executable(tool), tool.healthCheck(), java.util.List.of(), 60, 65536,
                    store.directory(tool.id(), tool.version(), tool.platform()), null, false));
        } catch (final ToolException e) {
            return new Result(Status.FAILED, e.getMessage());
        }
        if (result.timedOut() || result.exitCode() != 0) {
            return new Result(Status.FAILED, recorded + "; it does not start (" + (result.timedOut() ? "no answer in 60 seconds" : "exit code " + result.exitCode())
                    + ") with " + String.join(" ", tool.healthCheck()));
        }
        return new Result(Status.OK, recorded + "; it starts with " + String.join(" ", tool.healthCheck())
                + (tool.trust().needsIsolation() && !runtime.isolates() ? " (started without isolation, as asked)" : ""));
    }
}
