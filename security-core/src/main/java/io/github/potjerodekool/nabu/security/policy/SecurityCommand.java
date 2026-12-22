package io.github.potjerodekool.nabu.security.policy;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * {@code nabu security ...}. For now: {@code nabu security config effective [--project <dir>]}, which prints every setting with the layer,
 * the file and the line that it comes from. The cli calls {@link #run} by reflection, as it does for the build commands.
 *
 * <p>The home of Nabu is {@code ~/.nabu} (the files {@code org-policy.toml} and {@code security.toml}); the organization file can be
 * named by {@code NABU_SECURITY_POLICY}.
 */
public final class SecurityCommand {

    private SecurityCommand() {
    }

    /** @param args the arguments after {@code security}; @return the exit code: 0, 1 (a policy that cannot be used) or 2 (the command line) */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err) {
        return run(args, out, err, Path.of(System.getProperty("user.home"), ".nabu"), System.getenv());
    }

    static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                   final java.util.Map<String, String> environment) {
        if (args.size() >= 2 && args.get(0).equals("config") && args.get(1).equals("effective")) {
            Path project = Path.of("").toAbsolutePath();
            final var options = args.subList(2, args.size());
            for (int i = 0; i < options.size(); i++) {
                if (options.get(i).equals("--project") && i + 1 < options.size()) {
                    project = Path.of(options.get(++i)).toAbsolutePath();
                } else {
                    err.println("nabu security: unknown option " + options.get(i));
                    err.println(usage());
                    return 2;
                }
            }
            try {
                out.print(PolicyFiles.load(project, nabuHome, environment).describe());
                return 0;
            } catch (final PolicyException e) {
                err.println("nabu security: " + e.getMessage());
                return 1;
            }
        }
        if (args.isEmpty() || args.get(0).equals("--help") || args.get(0).equals("-h") || args.get(0).equals("help")) {
            out.println(usage());
            return args.isEmpty() ? 2 : 0;
        }
        err.println("nabu security: unknown command: " + String.join(" ", args));
        err.println(usage());
        return 2;
    }

    static String usage() {
        return """
                Usage: nabu security <command>

                  config effective [--project <dir>]   the settings that apply, each with the layer, file and line it comes from
                """;
    }
}
