package io.github.potjerodekool.tools.model;

import java.util.Collections;
import java.util.List;

public class MutableProject implements Project {

    private List<Module> modules;
    private JDK jdk;
    private List<Repository> repositories;
    private DependencyManagement dependencyManagement;

    public void modules(final List<Module> modules) {
        this.modules = modules;
    }

    public void jdk(final JDK jdk) {
        this.jdk = jdk;
    }

    public void repositories(final List<Repository> repositories) {
        this.repositories = repositories;
    }

    @Override
    public List<Module> modules() {
        return modules != null ? modules : Collections.emptyList();
    }

    @Override
    public JDK jdk() {
        return jdk;
    }

    @Override
    public List<Repository> repositories() {
        return repositories != null ? repositories : Collections.emptyList();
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

    private List<PluginDeclaration> pluginManagement;

    @Override
    public List<PluginDeclaration> pluginManagement() {
        return pluginManagement != null ? pluginManagement : Collections.emptyList();
    }

    public void pluginManagement(final List<PluginDeclaration> pluginManagement) {
        this.pluginManagement = pluginManagement;
    }
}
