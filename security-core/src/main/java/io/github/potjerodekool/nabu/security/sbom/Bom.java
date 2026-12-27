package io.github.potjerodekool.nabu.security.sbom;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An SBOM before it is written: the module that it describes, what it consists of, who made it and when.
 *
 * @param subject      the module (a {@code library}, or an {@code application} if the module has a main class)
 * @param components   everything the module uses
 * @param dependsOn    the references that the module depends on itself (all of {@link #components} when the lock does not record the graph)
 * @param toolName     the program that made it
 * @param toolVersion  its version
 * @param timestamp    when
 * @param properties   Nabu's properties of the SBOM itself
 * @param graph        what each component depends on, by reference; empty for a component that needs nothing or when the graph is not known
 */
public record Bom(Component subject, List<Component> components, List<String> dependsOn, String toolName, String toolVersion,
                  Instant timestamp, Map<String, String> properties, Map<String, List<String>> graph) {

    /** A flat SBOM: what depends on what is not known. */
    public Bom(final Component subject, final List<Component> components, final List<String> dependsOn, final String toolName,
               final String toolVersion, final Instant timestamp, final Map<String, String> properties) {
        this(subject, components, dependsOn, toolName, toolVersion, timestamp, properties, Map.of());
    }

    public Bom {
        components = List.copyOf(components);
        dependsOn = List.copyOf(dependsOn);
        graph = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(graph));
        properties = properties == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(properties));
    }

    /** The components of which the inventory is incomplete. */
    public List<Component> incompleteComponents() {
        return components.stream().filter(c -> c.incompleteReason() != null).toList();
    }
}
