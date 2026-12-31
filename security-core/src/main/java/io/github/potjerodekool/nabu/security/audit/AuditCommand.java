package io.github.potjerodekool.nabu.security.audit;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/** {@code nabu security audit verify}: whether the chain of the audit log is whole. Exit code 0 if it is (or there is no log), 1 if not, 2 for the command line. */
public final class AuditCommand {

    private AuditCommand() {
    }

    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome) {
        if (!args.equals(List.of("verify"))) {
            err.println("nabu security audit: verify is the only command");
            return 2;
        }
        final var log = new AuditLog(nabuHome);
        try {
            final var result = log.verify();
            if (result.lines() == 0) {
                out.println("nabu security: there is no audit log (" + log.file() + ")");
                return 0;
            }
            if (!result.problems().isEmpty()) {
                result.problems().forEach(p -> err.println("nabu security: " + p));
                err.println("nabu security: the audit log is NOT whole: " + log.file());
                return 1;
            }
            out.println("nabu security: the audit log is whole: " + result.lines() + " lines in " + log.file());
            out.println("nabu security: hash of the last line: " + result.head() + " (lines cut off at the end are only seen by comparing this)");
            return 0;
        } catch (final IOException e) {
            err.println("nabu security: cannot read the audit log: " + e.getMessage());
            return 1;
        }
    }
}
