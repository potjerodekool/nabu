package io.github.potjerodekool.nabu.cli;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** The {@code nabu} command. */
public final class Nabu {

    private static final String NATIVE_IMAGE = "io.github.potjerodekool.nabu.nativeimage.NativeImage";
    private static final String BUILD = "io.github.potjerodekool.nabu.build.BuildCommand";
    private static final String SECURITY = "io.github.potjerodekool.nabu.security.policy.SecurityCommand";

    private final Settings settings;
    private final PrintStream out;
    private final PrintStream err;

    Nabu(final Settings settings, final PrintStream out, final PrintStream err) {
        this.settings = settings;
        this.out = out;
        this.err = err;
    }

    public static void main(final String[] args) {
        // before anything reads the JDK: a native executable has no java.home of its own
        JavaHome.ensure(System.getProperties(), System.getenv());
        // before the first HTTP client: the JDK does not read HTTPS_PROXY
        ProxySettings.apply(System.getProperties(), System.getenv(), System.err);
        System.exit(new Nabu(Settings.fromSystem(), System.out, System.err).run(List.of(args)));
    }

    int run(final List<String> args) {
        if (args.isEmpty() || args.get(0).equals("-h") || args.get(0).equals("--help") || args.get(0).equals("help")) {
            out.println(usage());
            return args.isEmpty() ? 1 : 0;
        }
        final List<String> rest = args.subList(1, args.size());
        return switch (args.get(0)) {
            case "version", "--version", "-v" -> version();
            case "doctor" -> doctor();
            case "self-update" -> selfUpdate(rest);
            case "native-image" -> nativeImage(rest);
            case "build", "test", "run", "native", "clean", "deps", "check", "reproduce", "plugins" -> System.getProperty("java.home") == null ? noJdk() : invokeBuild(args);
            case "security" -> !rest.isEmpty() && rest.get(0).equals("analyze") ? analyze(rest.subList(1, rest.size()))
                    : rest.size() > 1 && rest.get(0).equals("fix") && rest.contains("--apply") ? applyFix(rest) : invokeSecurity(rest);
            default -> {
                err.println("nabu: unknown command: " + args.get(0));
                err.println(usage());
                yield 2;
            }
        };
    }

    private int noJdk() {
        err.println("nabu: no JDK found; set JAVA_HOME (or NABU_JAVA_HOME) to the directory of a JDK");
        return 1;
    }

    static String usage() {
        return """
                Usage: nabu <command>

                  version            the version, the platform and whether the native backend is installed
                  doctor             check what Nabu needs on this machine and say what is missing
                  self-update        install the latest release (see: nabu self-update --help)
                  native-image ...   compile a Java program to a native executable (needs the native backend)

                  build [module...]  build the modules of project.toml without Maven or Gradle (see: nabu build --help)
                  test [module...]   build, then compile and run the tests of the modules (JUnit)
                  run [module] [-- args]  build the module, then run its main class
                  native [module] [-- args]  build the module, then compile it to an executable (needs the native backend)
                  clean              remove what build made (target/nabu)
                  deps [module]      show the dependencies a module resolves to
                  check              read project.toml and the module.toml files and report what is wrong
                  plugins <command>  find, add, update and remove compiler plugins
                  reproduce [module...]  build twice and compare (--native: the executable too)
                  security ...       security policy (see: nabu security --help)
                """;
    }

    private int version() {
        out.println("nabu " + settings.version() + " (" + settings.platform() + ")");
        if (settings.home() != null) {
            out.println("  native backend: " + (settings.nativeInstalled(settings.version())
                    ? "installed" : "not installed (nabu self-update --native)"));
        }
        return 0;
    }

    private int doctor() {
        boolean ok = true;
        out.println("nabu " + settings.version());
        final int java = Runtime.version().feature();
        out.println("  java      " + System.getProperty("java.version") + " (" + System.getProperty("java.home") + ")"
                + (java >= 21 ? "" : "  TOO OLD: Nabu needs Java 21 or later (set NABU_JAVA_HOME or JAVA_HOME)"));
        ok &= java >= 21;
        out.println("  system    " + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + "  [" + settings.platform() + "]");
        if (settings.home() == null) {
            out.println("  home      not started through the launcher (no nabu.home)");
        } else {
            out.println("  home      " + settings.home());
        }

        if (Files.isRegularFile(Path.of("project.toml"))) {
            out.print("  project   ");
            ok &= invokeBuild(List.of("check")) == 0;
        }

        final boolean hasNative = settings.home() != null && settings.nativeInstalled(settings.version());
        if (!hasNative) {
            out.println("  native    not installed: nabu self-update --native (the JVM backend needs nothing more)");
            return ok ? 0 : 1;
        }
        out.println("  native    installed");
        ok &= windowsRuntime();
        final int nativeCode = invokeNativeImage(List.of("--doctor"));
        return ok && nativeCode == 0 ? 0 : 1;
    }

    /** The LLVM libraries of the native backend need the Microsoft Visual C++ runtime, which Nabu does not ship. */
    private boolean windowsRuntime() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return true;
        }
        for (final String library : List.of("vcruntime140", "msvcp140")) {
            try {
                System.loadLibrary(library);
            } catch (final UnsatisfiedLinkError e) {
                final String arch = settings.platform().endsWith("arm64") ? "arm64" : "x64";
                out.println("  " + library + "  MISSING: install the Microsoft Visual C++ Redistributable "
                        + "(https://aka.ms/vs/17/release/vc_redist." + arch + ".exe)");
                return false;
            }
        }
        out.println("  vc++      the Microsoft Visual C++ runtime is installed");
        return true;
    }

    private int selfUpdate(final List<String> args) {
        if (args.contains("--help") || args.contains("-h")) {
            out.println(SelfUpdate.usage());
            return 0;
        }
        final SelfUpdate.Options options = SelfUpdate.parse(args, err);
        if (options == null) {
            return 2;
        }
        return new SelfUpdate(settings, new Releases(settings.releasesUrl()), out, err).run(options);
    }

    private int nativeImage(final List<String> args) {
        return invokeNativeImage(args);
    }

    /** The two commands that {@code nabu security analyze} is: the build, then the whole build gate. */
    record Analyze(List<String> build, List<String> gate) {

        /** @return null if the options are not those of analyze */
        static Analyze of(final List<String> options) {
            Path project = Path.of("");
            final var build = new ArrayList<>(List.of("build"));
            final var gate = new ArrayList<>(List.of("gate", "build"));
            for (int i = 0; i < options.size(); i++) {
                final String option = options.get(i);
                if (option.equals("--offline")) {
                    build.add(option);
                } else if (i + 1 == options.size()) {
                    return null;
                } else if (option.equals("--project")) {
                    project = Path.of(options.get(++i));
                } else if (option.equals("--module")) {
                    build.add(options.get(++i));
                    gate.addAll(List.of(option, options.get(i)));
                } else if (option.equals("--data")) {
                    gate.addAll(List.of(option, options.get(++i)));
                } else {
                    return null;
                }
            }
            // the build takes the file, the gate the directory
            build.addAll(List.of("--project", project.resolve("project.toml").toString()));
            gate.addAll(List.of("--project", project.toAbsolutePath().toString()));
            return new Analyze(build, gate);
        }
    }

    private int analyze(final List<String> options) {
        final Analyze analyze = Analyze.of(options);
        if (analyze == null) {
            err.println("nabu security analyze [--project <dir>] [--module <name>] [--data <dir>] [--offline]");
            return 2;
        }
        if (System.getProperty("java.home") == null) {
            return noJdk();
        }
        final int built = invokeBuild(analyze.build());
        return built != 0 ? built : invokeSecurity(analyze.gate());
    }

    /** What {@code nabu security fix} returns when there is nothing to apply. */
    private static final int NOTHING_TO_APPLY = 3;

    /**
     * {@code nabu security fix --apply}: the new versions are written, then the project is built and its tests are run. With {@code --auto} a
     * failure puts back what was there; without it the change stays, for the person who asked for it to look at.
     */
    private int applyFix(final List<String> args) {
        if (System.getProperty("java.home") == null) {
            return noJdk();
        }
        final int applied = invokeSecurity(args);
        if (applied != 0) {
            return applied == NOTHING_TO_APPLY ? 0 : applied;
        }
        final int at = args.indexOf("--project");
        final Path project = at >= 0 && at + 1 < args.size() ? Path.of(args.get(at + 1)) : Path.of("");
        // --update: the versions changed, so nabu.lock has to be resolved and written again
        final int tested = invokeBuild(List.of("test", "--update", "--project", project.resolve("project.toml").toString()));
        invokeSecurity(List.of("fix", "--done", "--project", project.toAbsolutePath().toString()));
        if (tested == 0) {
            out.println("nabu security fix: the build and the tests pass with the new versions");
        } else if (args.contains("--auto")) {
            invokeSecurity(List.of("fix", "--restore", "--project", project.toAbsolutePath().toString()));
        } else {
            err.println("nabu security fix: the build or the tests fail; the change is left as it is (nabu security fix --restore puts it back)");
        }
        return tested;
    }

    /** The commands that build a project: {@code BuildCommand.run(List, PrintStream, PrintStream)}, the first argument is the command. */
    private int invokeBuild(final List<String> args) {
        final Method run;
        try {
            run = Class.forName(BUILD).getMethod("run", List.class, PrintStream.class, PrintStream.class);
        } catch (final ClassNotFoundException | NoClassDefFoundError e) {
            err.println("nabu: the build commands are not part of this installation; run: nabu self-update");
            return 1;
        } catch (final NoSuchMethodException e) {
            err.println("nabu: the build commands do not fit this nabu (" + e.getMessage() + "); run: nabu self-update");
            return 1;
        }
        try {
            return (Integer) run.invoke(null, args, out, err);
        } catch (final InvocationTargetException e) {
            err.println("nabu: " + e.getCause());
            return 1;
        } catch (final IllegalAccessException e) {
            err.println("nabu: " + e);
            return 1;
        }
    }

    /** {@code nabu security ...}: {@code SecurityCommand.run(List, PrintStream, PrintStream)}, the arguments are those after {@code security}. */
    private int invokeSecurity(final List<String> args) {
        final Method run;
        try {
            run = Class.forName(SECURITY).getMethod("run", List.class, PrintStream.class, PrintStream.class);
        } catch (final ClassNotFoundException | NoClassDefFoundError e) {
            err.println("nabu: the security commands are not part of this installation; run: nabu self-update");
            return 1;
        } catch (final NoSuchMethodException e) {
            err.println("nabu: the security commands do not fit this nabu (" + e.getMessage() + "); run: nabu self-update");
            return 1;
        }
        try {
            return (Integer) run.invoke(null, args, out, err);
        } catch (final InvocationTargetException e) {
            err.println("nabu: " + e.getCause());
            return 1;
        } catch (final IllegalAccessException e) {
            err.println("nabu: " + e);
            return 1;
        }
    }

    /** The native backend brings its own front door: {@code NativeImage.run(List, PrintStream, PrintStream)}. */
    private int invokeNativeImage(final List<String> args) {
        final Method run;
        try {
            run = Class.forName(NATIVE_IMAGE).getMethod("run", List.class, PrintStream.class, PrintStream.class);
        } catch (final ClassNotFoundException | NoClassDefFoundError e) {
            err.println("nabu: the native backend is not installed. Install it with: nabu self-update --native");
            return 1;
        } catch (final NoSuchMethodException e) {
            err.println("nabu: the native backend does not fit this nabu (" + e.getMessage() + "); "
                    + "run: nabu self-update");
            return 1;
        }
        try {
            return (Integer) run.invoke(null, args, out, err);
        } catch (final InvocationTargetException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof NoClassDefFoundError || cause instanceof UnsatisfiedLinkError) {
                err.println("nabu: the native backend cannot be loaded: " + cause);
                return 1;
            }
            err.println("nabu: " + cause);
            return 1;
        } catch (final IllegalAccessException e) {
            err.println("nabu: " + e);
            return 1;
        }
    }
}
