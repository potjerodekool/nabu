package io.github.potjerodekool.tools.model;

public record MutableDependency(String groupId,
                                String artifactId,
                                String version,
                                String scope,
                                String classifier) implements Dependency {

    public MutableDependency(final String groupId, final String artifactId, final String version, final String scope) {
        this(groupId, artifactId, version, scope, null);
    }
}
