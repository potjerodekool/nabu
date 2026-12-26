package io.github.potjerodekool.tools.model;

public interface Dependency {

    String groupId();
    String artifactId();
    String version();
    String scope();

    /** The classifier of the artifact, or null. {@code ${platform}} stands for the platform of the machine that builds. */
    default String classifier() {
        return null;
    }
}
