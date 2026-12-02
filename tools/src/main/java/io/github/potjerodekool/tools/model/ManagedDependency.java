package io.github.potjerodekool.tools.model;

/** A version (and optionally a scope) that the module gives to an artifact wherever it occurs, also below other dependencies. */
public record ManagedDependency(String groupId, String artifactId, String version, String scope) {
}
