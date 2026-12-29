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

    /** Test source directories, relative to {@link #directory()}. Default: src/test/java and src/test/nabu. */
    List<String> testSources();

    /** Test resource directories, relative to {@link #directory()}. Default: src/test/resources. */
    List<String> testResources();

    /**
     * The annotation processors of the module ({@code [annotation-processors]}): artifacts that go on the processor path of the compiler,
     * with what they need, and not on the class path.
     */
    List<? extends Dependency> annotationProcessors();

    /** What {@code nabu native} needs besides the class path ({@code [native]}). */
    NativeSettings nativeSettings();

    /** The dependencies on artifacts of a repository. */
    List<? extends Dependency> dependencies();

    /** The names of the modules of the workspace that this module depends on (key {@code "module:<name>"}). */
    List<String> moduleDependencies();

    /** Of {@link #moduleDependencies()}, those of scope provided: on the class path of this module and not passed on. */
    default List<String> providedModuleDependencies() {
        return List.of();
    }

    /** The modules that only the tests of this module depend on. They are not in {@link #moduleDependencies()}. */
    default List<String> testModuleDependencies() {
        return List.of();
    }

    /** The ANTLR grammars to generate sources from ({@code [antlr]}), or null. */
    default Antlr antlr() {
        return null;
    }

    /** Options of the JVM that runs the tests ({@code [test] jvm-options}). */
    default List<String> testJvmOptions() {
        return List.of();
    }

    /** What is copied into the jar besides the resources ({@code [[copy]]}). */
    default List<CopySet> copies() {
        return List.of();
    }

    DependencyManagement dependencyManagement();

    List<Repository> repositories();

    /**
     * The compiler plugins of this module ({@code [plugins]} of module.toml): added to those of the project, or, with {@code enabled = false},
     * taken away from them. What the module ends up with is {@link io.github.potjerodekool.tools.Plugins#of}.
     */
    default List<PluginDeclaration> plugins() {
        return List.of();
    }
}
