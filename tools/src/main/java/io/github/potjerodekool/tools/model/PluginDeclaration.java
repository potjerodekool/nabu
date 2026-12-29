package io.github.potjerodekool.tools.model;

/**
 * A compiler plugin in {@code [plugins]} or {@code [plugin-management]}: {@code "groupId:artifactId" = { version = "...", enabled = false }}.
 *
 * @param groupId    the group id
 * @param artifactId the artifact id
 * @param version    the version, null when it comes from {@code [plugin-management]} of the project
 * @param enabled    false to switch off, in a module, a plugin that {@code [plugins]} of the project gives every module
 */
public record PluginDeclaration(String groupId, String artifactId, String version, boolean enabled) {

    /** {@code groupId:artifactId}. */
    public String key() {
        return groupId + ":" + artifactId;
    }
}
