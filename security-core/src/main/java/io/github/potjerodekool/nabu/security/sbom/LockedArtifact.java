package io.github.potjerodekool.nabu.security.sbom;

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
 */
public record LockedArtifact(String groupId, String artifactId, String version, String classifier, String extension, String scope,
                             String sha256) {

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
