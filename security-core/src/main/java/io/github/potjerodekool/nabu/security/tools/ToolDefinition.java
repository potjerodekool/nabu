package io.github.potjerodekool.nabu.security.tools;

import java.util.List;
import java.util.Locale;

/**
 * What a catalog says about a tool.
 *
 * @param trust         the trust that counts: what the catalog declares if its signature is valid, otherwise {@link Trust#UNVERIFIED}
 * @param declaredTrust what the definition says about itself
 * @param network       true if the tool needs the network (it is then not run in a gate that is offline)
 * @param offline       true if it works without one
 * @param category      the {@code FindingCategory} of its findings in lower case ({@code secret}, {@code code}, {@code vulnerability}, ...)
 * @param outputFile    true if the result is written to the file {@code {output}}, false if it is on standard output
 * @param command       the arguments after the executable; {@code {input}} is the directory to look at, {@code {output}} the result file
 * @param healthCheck   the arguments that show that the installed tool starts
 * @param okExitCodes   the exit codes that are not a failure (a scanner often exits with 1 when it has findings)
 * @param configArgs   extra arguments for when the policy gives the tool a configuration file ({@code {config}} is its path); empty if the tool takes none
 * @param env           the names of environment variables that are passed on to the tool (a secret is passed by name, never by value on a
 *                      command line); all others are removed
 */
public record ToolDefinition(String id, String name, String description, Trust trust, Trust declaredTrust, String license, boolean network,
                             boolean offline, String category, List<String> languages, List<String> fileTypes, List<String> phases,
                             String outputFormat, boolean outputFile, List<String> command, List<String> configArgs, List<String> healthCheck, List<Integer> okExitCodes,
                             int timeoutSeconds, List<String> env, List<Version> versions) {

    public ToolDefinition {
        languages = languages == null ? List.of() : List.copyOf(languages);
        fileTypes = fileTypes == null ? List.of() : List.copyOf(fileTypes);
        phases = phases == null ? List.of() : List.copyOf(phases);
        env = env == null ? List.of() : List.copyOf(env);
        configArgs = configArgs == null ? List.of() : List.copyOf(configArgs);
    }

    public record Version(String version, List<Artifact> artifacts) {

        public Artifact forPlatform(final String platform) {
            return artifacts.stream().filter(a -> a.platform().equals(platform)).findFirst().orElse(null);
        }
    }

    /**
     * @param kind       {@code file} (the artifact is the executable) or {@code zip} (the executable is inside)
     * @param executable the name of the executable, relative to the directory of the install
     */
    public record Artifact(String platform, String url, String sha256, long size, String kind, String executable) {
    }

    /** The versions that have an artifact for the platform, the highest first (the order of the versions of the build). */
    public List<String> versionsFor(final String platform) {
        return versions.stream().filter(v -> v.forPlatform(platform) != null).map(Version::version)
                .sorted((a, b) -> io.github.potjerodekool.nabu.security.osv.Version.parse(b).compareTo(io.github.potjerodekool.nabu.security.osv.Version.parse(a)))
                .toList();
    }

    public Version version(final String version) {
        return versions.stream().filter(v -> v.version().equals(version)).findFirst().orElse(null);
    }

    public String categoryName() {
        return category.toUpperCase(Locale.ROOT);
    }
}
