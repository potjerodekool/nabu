package io.github.potjerodekool.nabu.security.tools;

import java.util.Locale;
import java.util.Map;

/**
 * Which runtime runs the tools: {@code NABU_TOOLS_RUNTIME} is {@code local} (the default: a process of the user, which does not isolate) or {@code docker} or {@code podman} (a container, which
 * does, named by digest in {@code NABU_TOOLS_IMAGE}; {@code NABU_TOOLS_ENGINE} can name the program of the engine).
 */
public final class ToolRuntimes {

    private ToolRuntimes() {
    }

    public static ToolRuntime fromEnvironment(final Map<String, String> environment) {
        final var wanted = environment.get("NABU_TOOLS_RUNTIME");
        if (wanted == null || wanted.isBlank() || wanted.equalsIgnoreCase("local")) {
            return new LocalProcessRuntime();
        }
        final var kind = wanted.toLowerCase(Locale.ROOT);
        if (!kind.equals("docker") && !kind.equals("podman")) {
            throw new ToolException("NABU_TOOLS_RUNTIME is " + wanted + ": it must be local, docker or podman");
        }
        final var engine = environment.get("NABU_TOOLS_ENGINE");
        // the engine is found with the PATH of the process, and what the caller gives counts over it
        final var all = new java.util.HashMap<String, String>(System.getenv());
        all.putAll(environment);
        return new ContainerRuntime(engine == null || engine.isBlank() ? kind : engine, environment.get("NABU_TOOLS_IMAGE"), all);
    }
}
