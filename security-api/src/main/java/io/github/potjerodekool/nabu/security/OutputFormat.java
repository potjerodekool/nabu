package io.github.potjerodekool.nabu.security;

import java.nio.file.Path;
import java.util.List;

/**
 * Reads the output of a tool that Nabu has no reader for. A plugin of a project announces one in its {@code plugin.xml}:
 * {@code <security-output-format name="acme-json" implementationClass="..."/>}, and a tool names it as its {@code output-format}.
 * The implementation has a constructor without arguments. It runs in the Nabu process.
 * <p>
 * The output is untrusted input. For output that it cannot read it throws a {@link RuntimeException}: the run is then INCOMPLETE, never a pass.
 */
public interface OutputFormat {

    /**
     * @param text     the output of the tool
     * @param tool     the id of the tool
     * @param category what the tool looks at, such as {@code secret} or {@code code}
     * @param root     the project directory
     */
    List<SecurityFinding> parse(String text, String tool, String category, Path root);
}
