package io.github.potjerodekool.nabu.build.resolve;

import java.util.regex.Pattern;

/**
 * The address of a file in a Maven repository: {@code group/path/artifactId/version/artifactId-version[-classifier].extension}.
 * The parts come from project files, and they become part of a path in the cache and of a URL, so they are checked: letters,
 * digits and {@code . _ - +}, no empty or {@code ..} segment.
 */
public record MavenCoordinates(String groupId, String artifactId, String version, String classifier, String extension) {

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_+\\-]+(\\.[A-Za-z0-9_+\\-]+)*");

    public MavenCoordinates {
        groupId = checked("groupId", groupId);
        artifactId = checked("artifactId", artifactId);
        version = checked("version", version);
        classifier = classifier == null || classifier.isEmpty() ? null : checked("classifier", classifier);
        extension = extension == null || extension.isEmpty() ? "jar" : checked("extension", extension);
    }

    public static MavenCoordinates of(final String groupId, final String artifactId, final String version) {
        return new MavenCoordinates(groupId, artifactId, version, null, "jar");
    }

    private static String checked(final String what, final String value) {
        if (value == null || !SEGMENT.matcher(value).matches()) {
            throw new ResolveException("not a valid " + what + ": \"" + value + "\" (letters, digits and . _ - + only)");
        }
        return value;
    }

    public MavenCoordinates withExtension(final String other) {
        return new MavenCoordinates(groupId, artifactId, version, classifier, other);
    }

    public MavenCoordinates pom() {
        return new MavenCoordinates(groupId, artifactId, version, null, "pom");
    }

    /** {@code com/google/guava/guava/32.1.3-jre} */
    public String directory() {
        return groupDirectory(groupId, artifactId) + "/" + version;
    }

    /** {@code guava-32.1.3-jre.jar} */
    public String fileName() {
        return artifactId + "-" + version + (classifier != null ? "-" + classifier : "") + "." + extension;
    }

    /** The path of the file below the root of a repository, with {@code /} as separator. */
    public String path() {
        return directory() + "/" + fileName();
    }

    /** {@code com/google/guava/guava}: where the versions of an artifact are listed. */
    static String groupDirectory(final String groupId, final String artifactId) {
        return checked("groupId", groupId).replace('.', '/') + "/" + checked("artifactId", artifactId);
    }

    @Override
    public String toString() {
        return groupId + ":" + artifactId + ":" + version + (classifier != null ? ":" + classifier : "")
                + (extension.equals("jar") ? "" : "@" + extension);
    }
}
