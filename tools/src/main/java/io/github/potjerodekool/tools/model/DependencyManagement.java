package io.github.potjerodekool.tools.model;

import java.util.List;

/**
 * The {@code [dependency-management]} table: BOMs to import ({@code group:artifact:version}, a pom that has a dependencyManagement)
 * and versions of artifacts. What it manages is used for the dependencies of the module that name no version, and replaces the
 * version of the same artifact anywhere below them, as the dependencyManagement of a Maven project does.
 */
public record DependencyManagement(List<String> imports, List<ManagedDependency> dependencies) {

    public static final DependencyManagement NONE = new DependencyManagement(List.of(), List.of());

    public boolean isEmpty() {
        return imports.isEmpty() && dependencies.isEmpty();
    }
}
