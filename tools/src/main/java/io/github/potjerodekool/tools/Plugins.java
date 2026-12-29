package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.PluginDeclaration;
import io.github.potjerodekool.tools.model.Project;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The compiler plugins that a module is built with, as in Maven: {@code [plugins]} of project.toml gives every module its plugins,
 * {@code [plugins]} of module.toml adds plugins or, with {@code enabled = false}, takes one of the project away, and a plugin without
 * a version gets the version of {@code [plugin-management]} of project.toml.
 */
public final class Plugins {

    private Plugins() {
    }

    /**
     * @return the plugins of the module, each with its version, in the order of project.toml and then module.toml
     * @throws ProjectException when a plugin has no version, or a module switches off a plugin that the project does not have
     */
    public static List<PluginDeclaration> of(final Project project, final Module module) {
        final Map<String, PluginDeclaration> plugins = new LinkedHashMap<>();
        for (final PluginDeclaration plugin : project.plugins()) {
            if (plugin.enabled()) {
                plugins.put(plugin.key(), plugin);
            }
        }
        for (final PluginDeclaration plugin : module.plugins()) {
            if (!plugin.enabled()) {
                if (plugins.remove(plugin.key()) == null) {
                    throw new ProjectException("module " + module.name() + ": plugins.\"" + plugin.key()
                            + "\" is switched off, but [plugins] of project.toml does not have it");
                }
                continue;
            }
            final PluginDeclaration earlier = plugins.get(plugin.key());
            plugins.put(plugin.key(), plugin.version() == null && earlier != null ? earlier : plugin);
        }
        final List<PluginDeclaration> result = new ArrayList<>(plugins.size());
        for (final PluginDeclaration plugin : plugins.values()) {
            if (plugin.version() != null) {
                result.add(plugin);
                continue;
            }
            final String managed = project.pluginManagement().stream()
                    .filter(m -> m.key().equals(plugin.key()))
                    .map(PluginDeclaration::version)
                    .findFirst()
                    .orElseThrow(() -> new ProjectException("module " + module.name() + ": the plugin " + plugin.key()
                            + " has no version: give it one, or add it to [plugin-management] of project.toml"));
            result.add(new PluginDeclaration(plugin.groupId(), plugin.artifactId(), managed, true));
        }
        return List.copyOf(result);
    }
}
