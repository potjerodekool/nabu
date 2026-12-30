package io.github.potjerodekool.nabu.security.tools;

import java.util.List;
import java.util.Map;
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
 * @param noResolveArgs extra arguments for when the policy says not to resolve transitive dependencies; empty if the tool has no such mode
 * @param incompleteOutput texts that the tool writes (to stderr) when it could not look at everything although it exits with an ok code
 * @param configArgs   extra arguments for when the policy gives the tool a configuration file ({@code {config}} is its path); empty if the tool takes none
 * @param env           the names of environment variables that are passed on to the tool (a secret is passed by name, never by value on a
 *                      command line); all others are removed
 * @param data          the data that the tool keeps between runs and how it is refreshed ({@code data-dir} in the catalog), or null if it has none
 */
public record ToolDefinition(String id, String name, String description, Trust trust, Trust declaredTrust, String license, boolean network,
                             boolean offline, String category, List<String> languages, List<String> fileTypes, List<String> phases,
                             String outputFormat, boolean outputFile, List<String> command, List<String> configArgs, List<String> noResolveArgs, List<String> incompleteOutput, List<String> healthCheck, List<Integer> okExitCodes,
                             int timeoutSeconds, List<String> env, List<Version> versions, ToolData data, Provenance provenance) {

    /**
     * How the writer of the catalog verifies that the artifacts are those of the publisher (a declaration that is checked when the catalog is
     * written and released, not at installation).
     *
     * @param signer     the workflow that may have signed, for a signed method (for {@code pypi-attestation}: of the Python of the bundle); null otherwise
     * @param publishers for {@code pypi-attestation}: the publisher of the attestation by package name; the wheels of other packages have their hash only. Empty otherwise
     */
    public record Provenance(String method, String signer, Map<String, String> publishers) {
        public Provenance {
            publishers = publishers == null ? Map.of() : Map.copyOf(publishers);
        }
    }

    public ToolDefinition {
        languages = languages == null ? List.of() : List.copyOf(languages);
        fileTypes = fileTypes == null ? List.of() : List.copyOf(fileTypes);
        phases = phases == null ? List.of() : List.copyOf(phases);
        env = env == null ? List.of() : List.copyOf(env);
        configArgs = configArgs == null ? List.of() : List.copyOf(configArgs);
        noResolveArgs = noResolveArgs == null ? List.of() : List.copyOf(noResolveArgs);
        incompleteOutput = incompleteOutput == null ? List.of() : List.copyOf(incompleteOutput);
    }

    public record Version(String version, List<Artifact> artifacts) {

        /** The main artifact for the platform: the one with the executable (not a wheel), or the one for {@code any} platform; null if the version is not made for the platform. */
        public Artifact forPlatform(final String platform) {
            return artifacts.stream().filter(a -> a.platform().equals(platform) && !a.extra()).findFirst()
                    .or(() -> artifacts.stream().filter(a -> a.platform().equals(ANY) && !a.extra()).findFirst()).orElse(null);
        }

        /**
         * Everything that is installed for the platform: the main artifact first, then the wheels and add-ons for the platform and those for {@code any}, in the order of the catalog.
         * A tool that is one file has a bundle of one.
         */
        public List<Artifact> bundle(final String platform) {
            final var main = forPlatform(platform);
            if (main == null) {
                return List.of();
            }
            final var all = new java.util.ArrayList<Artifact>();
            all.add(main);
            artifacts.stream().filter(a -> a.extra() && (a.platform().equals(platform) || a.platform().equals(ANY))).forEach(all::add);
            return List.copyOf(all);
        }

        /**
         * The hash that stands for the bytes of the whole bundle: the SHA-256 of the artifact if there is one, otherwise the SHA-256 of the sorted hashes of its parts
         * (one per line). A pin and the consent for a tool that is not verified are for this hash, so a catalog that changes one wheel changes it.
         */
        public String bundleSha256(final String platform) {
            final var parts = bundle(platform);
            if (parts.isEmpty()) {
                return null;
            }
            if (parts.size() == 1) {
                return parts.get(0).sha256();
            }
            final var text = parts.stream().map(Artifact::sha256).sorted().collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            return io.github.potjerodekool.nabu.security.supply.Signatures.sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /** The platform of a wheel that is the same everywhere ({@code py3-none-any}). */
    public static final String ANY = "any";

    /**
     * @param kind       {@code file} (the artifact is the executable), {@code zip} or {@code tar.gz} (the executable is inside), or {@code wheel} (a Python wheel, which is a zip: its
     *                   files are unpacked into {@code into} of the install, and it has no executable of its own), or {@code add-on} (a file that is put as it is into
     *                   the directory {@code into} of the install, under the name it has in its URL: a plugin of the tool)
     * @param executable the name of the executable, relative to the directory of the install; null for a wheel
     * @param into       for a wheel the directory of the install it is unpacked into (the {@code site-packages} of the Python of the tool); null otherwise
     * @param skipLinks  for a {@code tar.gz}: symbolic links in the archive are left out instead of refused (a Python distribution has them; they are not needed)
     * @param sitePackages for a main artifact: the directory of the install where wheels go for this platform ({@code python/lib/python3.13/site-packages} on Linux and macOS,
     *                   {@code python/Lib/site-packages} on Windows); a wheel names it as {@code into = "{site-packages}"}, so that a wheel that is the same on every platform
     *                   needs one entry. null if the artifact has none.
     */
    public record Artifact(String platform, String url, String sha256, long size, String kind, String executable, String into, boolean skipLinks, String sitePackages) {

        public Artifact(final String platform, final String url, final String sha256, final long size, final String kind, final String executable) {
            this(platform, url, sha256, size, kind, executable, null, false, null);
        }

        public boolean wheel() {
            return kind.equals("wheel");
        }

        /** Something that comes with the main artifact and is not the program itself. */
        public boolean extra() {
            return wheel() || kind.equals("add-on");
        }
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
