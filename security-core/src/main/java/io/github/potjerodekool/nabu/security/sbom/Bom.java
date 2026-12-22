package io.github.potjerodekool.nabu.security.sbom;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * An SBOM before it is written: the module that it describes, what it consists of, who made it and when.
 *
 * @param subject      the module (a {@code library}, or an {@code application} if the module has a main class)
 * @param components   everything the module uses
 * @param dependsOn    the references that the module depends on (all of {@link #components}: the lock is a flat list, so the graph below
 *                     it is not known)
 * @param toolName     the program that made it
 * @param toolVersion  its version
 * @param timestamp    when
 * @param properties   Nabu's properties of the SBOM itself
 */
public record Bom(Component subject, List<Component> components, List<String> dependsOn, String toolName, String toolVersion,
                  Instant timestamp, Map<String, String> properties) {

    public Bom {
        components = List.copyOf(components);
        dependsOn = List.copyOf(dependsOn);
        properties = properties == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(properties));
    }

    /** The components of which the inventory is incomplete. */
    public List<Component> incompleteComponents() {
        return components.stream().filter(c -> c.incompleteReason() != null).toList();
    }
}
