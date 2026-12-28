package io.github.potjerodekool.nabu.security.sbom;

import java.util.List;
import java.util.Map;

/**
 * A component of the SBOM.
 *
 * @param type             the CycloneDX type: {@code library} or {@code application}
 * @param bomRef           the reference that other parts of the SBOM use
 * @param group            the group, or null
 * @param name             the name
 * @param version          the version, or null if it is not known
 * @param purl             the package URL, or null
 * @param sha256           the hash of the file, or null if there is no file in the lock
 * @param scope            the CycloneDX scope: {@code required}, {@code optional} or {@code excluded}
 * @param licenseName      the name of the license as the notices of Nabu give it, or null
 * @param incompleteReason why what is known about this component is incomplete (no version, origin not established), or null if it is
 *                         complete; such a component is marked in the SBOM and is part of a composition that is {@code incomplete}
 * @param properties       Nabu's own properties ({@code nabu:...}), in the order given
 * @param supplier         who supplies it, or null if that is not known
 * @param licenses         the licenses that its POM names
 */
public record Component(String type, String bomRef, String group, String name, String version, String purl, String sha256, String scope,
                        String licenseName, String incompleteReason, Map<String, String> properties,
                        String supplier, List<License> licenses) {

    /** A component of which supplier and licenses are not said. */
    public Component(final String type, final String bomRef, final String group, final String name, final String version, final String purl,
                     final String sha256, final String scope, final String licenseName, final String incompleteReason,
                     final Map<String, String> properties) {
        this(type, bomRef, group, name, version, purl, sha256, scope, licenseName, incompleteReason, properties, null, List.of());
    }

    public Component {
        licenses = List.copyOf(licenses);
        properties = properties == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(properties));
    }
}
