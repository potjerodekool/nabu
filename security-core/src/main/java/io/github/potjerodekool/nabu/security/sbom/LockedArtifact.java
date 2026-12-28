package io.github.potjerodekool.nabu.security.sbom;

import java.util.List;

/**
 * One {@code artifact} line of {@code nabu.lock}: what was resolved, with the SHA-256 of the jar.
 *
 * @param groupId    the group
 * @param artifactId the artifact
 * @param version    the version
 * @param classifier the classifier, or null
 * @param extension  the file type ({@code jar} when the line has none)
 * @param scope      {@code compile}, {@code runtime}, {@code provided} or {@code test}
 * @param sha256     the hash of the file, 64 hexadecimal characters
 * @param by         who asks for it: {@code module} and the package URLs of artifacts; empty when the lock does not record it (before format 3)
 * @param licenses   what the POM says about its license, empty when it names none or the lock does not record it
 * @param supplier   the organization of the POM, or null
 */
public record LockedArtifact(String groupId, String artifactId, String version, String classifier, String extension, String scope,
                             String sha256, List<String> by, List<License> licenses, String supplier) {

    public LockedArtifact {
        by = List.copyOf(by);
        licenses = List.copyOf(licenses);
    }

    public LockedArtifact(final String groupId, final String artifactId, final String version, final String classifier, final String extension,
                          final String scope, final String sha256) {
        this(groupId, artifactId, version, classifier, extension, scope, sha256, List.of(), List.of(), null);
    }

    /** The package URL: {@code pkg:maven/group/artifact@version?classifier=..&type=..} (the type is left out for a jar). */
    public String purl() {
        final var sb = new StringBuilder("pkg:maven/").append(groupId).append('/').append(artifactId).append('@').append(version);
        var separator = '?';
        if (classifier != null) {
            sb.append(separator).append("classifier=").append(classifier);
            separator = '&';
        }
        if (!extension.equals("jar")) {
            sb.append(separator).append("type=").append(extension);
        }
        return sb.toString();
    }
}
