package io.github.potjerodekool.tools.model;

import java.nio.file.Path;
import java.util.List;

public interface Module {

    String name();

    String version();

    /** The class of the Main-Class attribute of the jar, or null. */
    String mainClass();

    /** The directory of module.toml; the other paths of the module are relative to it. */
    Path directory();

    JDK jdk();

    /** Source directories, relative to {@link #directory()}. Default: src/main/java and src/main/nabu. */
    List<String> sources();

    /** Resource directories, relative to {@link #directory()}. Default: src/main/resources. */
    List<String> resources();

    /** The dependencies on artifacts of a repository. */
    List<? extends Dependency> dependencies();

    /** The names of the modules of the workspace that this module depends on (key {@code "module:<name>"}). */
    List<String> moduleDependencies();

    DependencyManagement dependencyManagement();

    List<Repository> repositories();
}
