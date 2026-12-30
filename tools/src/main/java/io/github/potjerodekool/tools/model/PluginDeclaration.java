package io.github.potjerodekool.tools.model;

/**
 * A compiler plugin in {@code [plugins]} or {@code [plugin-management]}: {@code "groupId:artifactId" = { version = "...", enabled = false }}.
 *
 * A key without a colon is an id of the marketplace.
 *
 * @param groupId    the group id, null for a marketplace id
 * @param artifactId the artifact id, or the marketplace id
 * @param version    the version, null when it comes from {@code [plugin-management]} of the project
 * @param enabled    false to switch off, in a module, a plugin that {@code [plugins]} of the project gives every module
 */
public record PluginDeclaration(String groupId, String artifactId, String version, boolean enabled) {

    /** True when the key is an id of the marketplace: then {@code groupId} is null and {@code artifactId} is the id. */
    public boolean marketplace() {
        return groupId == null;
    }

    /** {@code groupId:artifactId}, or the marketplace id. */
    public String key() {
        return groupId == null ? artifactId : groupId + ":" + artifactId;
    }
}
