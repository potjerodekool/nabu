package io.github.potjerodekool.tools.model;

import java.util.List;

public interface Project {

    List<Module> modules();

    JDK jdk();

    DependencyManagement dependencyManagement();

    List<Repository> repositories();

    /** The compiler plugins of every module ({@code [plugins]} of project.toml). */
    default List<PluginDeclaration> plugins() {
        return List.of();
    }

    /** The versions of compiler plugins that a module may use without naming one ({@code [plugin-management]} of project.toml). */
    default List<PluginDeclaration> pluginManagement() {
        return List.of();
    }
}
