package io.github.potjerodekool.nabu.build.resolve;

/** An artifact that a dependency does not want below it; {@code *} for every group or every artifact. */
public record Exclusion(String groupId, String artifactId) {
}
