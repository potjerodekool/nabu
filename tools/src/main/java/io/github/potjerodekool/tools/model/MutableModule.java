package io.github.potjerodekool.tools.model;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

public class MutableModule implements Module {

    private String name;
    private String version;
    private String mainClass;
    private Path directory;
    private JDK jdk;
    private List<String> sources;
    private List<String> resources;
    private List<? extends Dependency> annotationProcessors;
    private NativeSettings nativeSettings;
    private List<String> testSources;
    private List<String> testResources;
    private List<String> moduleDependencies;
    private List<? extends Dependency> dependencies;
    private List<Repository> repositories;
    private DependencyManagement dependencyManagement;
    private List<String> providedModuleDependencies = List.of();
    private List<String> testModuleDependencies = List.of();
    private Antlr antlr;
    private List<CopySet> copies = List.of();

    @Override
    public List<CopySet> copies() {
        return copies;
    }

    public void copies(final List<CopySet> copies) {
        this.copies = copies;
    }
    private List<String> testJvmOptions = List.of();

    @Override
    public List<String> providedModuleDependencies() {
        return providedModuleDependencies;
    }

    public void providedModuleDependencies(final List<String> providedModuleDependencies) {
        this.providedModuleDependencies = providedModuleDependencies;
    }

    @Override
    public List<String> testModuleDependencies() {
        return testModuleDependencies;
    }

    public void testModuleDependencies(final List<String> testModuleDependencies) {
        this.testModuleDependencies = testModuleDependencies;
    }

    @Override
    public Antlr antlr() {
        return antlr;
    }

    public void antlr(final Antlr antlr) {
        this.antlr = antlr;
    }

    @Override
    public List<String> testJvmOptions() {
        return testJvmOptions;
    }

    public void testJvmOptions(final List<String> testJvmOptions) {
        this.testJvmOptions = testJvmOptions;
    }

    @Override
    public String name() {
        return name;
    }

    public void name(final String name) {
        this.name = name;
    }

    @Override
    public String version() {
        return version;
    }

    public void version(final String version) {
        this.version = version;
    }

    @Override
    public JDK jdk() {
        return jdk;
    }

    public void jdk(final JDK jdk) {
        this.jdk = jdk;
    }

    @Override
    public List<? extends Dependency> dependencies() {
        return dependencies != null ? dependencies : Collections.emptyList();
    }

    public void dependencies(final List<? extends Dependency> dependencies) {
        this.dependencies = dependencies;
    }

    @Override
    public List<Repository> repositories() {
        return repositories != null ? repositories : Collections.emptyList();
    }

    public void repositories(final List<Repository> repositories) {
        this.repositories = repositories;
    }

    @Override
    public String mainClass() {
        return mainClass;
    }

    public void mainClass(final String mainClass) {
        this.mainClass = mainClass;
    }

    @Override
    public Path directory() {
        return directory;
    }

    public void directory(final Path directory) {
        this.directory = directory;
    }

    @Override
    public List<String> sources() {
        return sources != null ? sources : List.of("src/main/java", "src/main/nabu");
    }

    public void sources(final List<String> sources) {
        this.sources = sources;
    }

    @Override
    public List<String> resources() {
        return resources != null ? resources : List.of("src/main/resources");
    }

    public void resources(final List<String> resources) {
        this.resources = resources;
    }

    @Override
    public NativeSettings nativeSettings() {
        return nativeSettings != null ? nativeSettings : NativeSettings.NONE;
    }

    public void nativeSettings(final NativeSettings nativeSettings) {
        this.nativeSettings = nativeSettings;
    }

    @Override
    public List<? extends Dependency> annotationProcessors() {
        return annotationProcessors != null ? annotationProcessors : Collections.emptyList();
    }

    public void annotationProcessors(final List<? extends Dependency> annotationProcessors) {
        this.annotationProcessors = annotationProcessors;
    }

    @Override
    public List<String> testSources() {
        return testSources != null ? testSources : List.of("src/test/java", "src/test/nabu");
    }

    public void testSources(final List<String> testSources) {
        this.testSources = testSources;
    }

    @Override
    public List<String> testResources() {
        return testResources != null ? testResources : List.of("src/test/resources");
    }

    public void testResources(final List<String> testResources) {
        this.testResources = testResources;
    }

    @Override
    public List<String> moduleDependencies() {
        return moduleDependencies != null ? moduleDependencies : Collections.emptyList();
    }

    public void moduleDependencies(final List<String> moduleDependencies) {
        this.moduleDependencies = moduleDependencies;
    }

    @Override
    public DependencyManagement dependencyManagement() {
        return dependencyManagement != null ? dependencyManagement : DependencyManagement.NONE;
    }

    public void dependencyManagement(final DependencyManagement dependencyManagement) {
        this.dependencyManagement = dependencyManagement;
    }

    private List<PluginDeclaration> plugins;

    @Override
    public List<PluginDeclaration> plugins() {
        return plugins != null ? plugins : Collections.emptyList();
    }

    public void plugins(final List<PluginDeclaration> plugins) {
        this.plugins = plugins;
    }
}
