package io.github.potjerodekool.nabu.security.sbom;

import io.github.potjerodekool.nabu.security.report.Json;

import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes a {@link Bom} as SPDX 2.3 JSON, for who asks for that format; CycloneDX stays the SBOM of Nabu itself (the gates, the scan and the
 * signatures use it). The same inputs give the same document.
 *
 * <p>What SPDX has no field for (Nabu's properties, the scope, why a component is incomplete) is in the {@code comment} of the package. A
 * license is only declared when there is no doubt about it: a component with more than one license gets {@code NOASSERTION} with the names in
 * {@code licenseComments}, because a POM does not say whether they are a choice or all apply.
 */
public final class Spdx {

    public static final String SPEC_VERSION = "SPDX-2.3";

    private static final String NONE = "NOASSERTION";
    private static final String DOCUMENT = "SPDXRef-DOCUMENT";

    private Spdx() {
    }

    public static String write(final Bom bom) {
        final var withoutNamespace = document(bom, "");
        final var namespace = "urn:uuid:" + UUID.nameUUIDFromBytes(Json.write(withoutNamespace).getBytes(StandardCharsets.UTF_8));
        return Json.write(document(bom, namespace));
    }

    private static Map<String, Object> document(final Bom bom, final String namespace) {
        final var all = new ArrayList<Component>();
        all.add(bom.subject());
        all.addAll(bom.components());
        final var ids = new LinkedHashMap<String, String>();
        for (int i = 0; i < all.size(); i++) {
            final var component = all.get(i);
            ids.put(component.bomRef(), "SPDXRef-Package-" + i + "-" + component.name().replaceAll("[^A-Za-z0-9.-]", "-"));
        }

        final var root = new LinkedHashMap<String, Object>();
        root.put("spdxVersion", SPEC_VERSION);
        root.put("dataLicense", "CC0-1.0");
        root.put("SPDXID", DOCUMENT);
        root.put("name", bom.subject().name() + (bom.subject().version() == null ? "" : "-" + bom.subject().version()));
        root.put("documentNamespace", namespace);
        final var creation = new LinkedHashMap<String, Object>();
        creation.put("created", bom.timestamp().truncatedTo(ChronoUnit.SECONDS).toString());
        creation.put("creators", List.of("Tool: " + bom.toolName() + "-" + bom.toolVersion()));
        root.put("creationInfo", creation);

        // licenses that have no SPDX id: each name once, as a LicenseRef of this document
        final var extracted = new LinkedHashMap<License, String>();
        final var packages = new ArrayList<Object>();
        for (final var component : all) {
            packages.add(pkg(component, ids.get(component.bomRef()), extracted));
        }
        root.put("packages", packages);

        final var relationships = new ArrayList<Object>();
        relationships.add(relationship(DOCUMENT, "DESCRIBES", ids.get(bom.subject().bomRef())));
        depends(relationships, ids, bom.subject().bomRef(), bom.dependsOn());
        for (final var component : bom.components()) {
            depends(relationships, ids, component.bomRef(), bom.graph().getOrDefault(component.bomRef(), List.of()));
        }
        root.put("relationships", relationships);

        if (!extracted.isEmpty()) {
            final var infos = new ArrayList<Object>();
            extracted.forEach((license, id) -> {
                final var info = new LinkedHashMap<String, Object>();
                info.put("licenseId", id);
                final var text = license.name() != null ? license.name() : license.url();
                info.put("name", text);
                info.put("extractedText", "Named by the component as: " + text + ". The text of the license is not in the SBOM.");
                if (license.url() != null && license.url().matches("https?://\\S+")) {
                    info.put("seeAlsos", List.of(license.url()));
                }
                infos.add(info);
            });
            root.put("hasExtractedLicensingInfos", infos);
        }
        return root;
    }

    private static Map<String, Object> pkg(final Component c, final String id, final Map<License, String> extracted) {
        final var m = new LinkedHashMap<String, Object>();
        m.put("SPDXID", id);
        m.put("name", c.group() == null ? c.name() : c.group() + ":" + c.name());
        if (c.version() != null) {
            m.put("versionInfo", c.version());
        }
        m.put("primaryPackagePurpose", c.type().equals("application") ? "APPLICATION" : "LIBRARY");
        m.put("supplier", c.supplier() == null ? NONE : "Organization: " + c.supplier());
        m.put("downloadLocation", NONE);
        m.put("filesAnalyzed", false);
        if (c.sha256() != null) {
            m.put("checksums", List.of(Map.of("algorithm", "SHA256", "checksumValue", c.sha256())));
        }

        final var licenses = c.licenseName() != null ? List.of(new License(c.licenseName(), null)) : c.licenses();
        m.put("licenseConcluded", NONE);
        if (licenses.size() == 1) {
            final var license = licenses.getFirst();
            m.put("licenseDeclared", license.spdxId() != null ? license.spdxId()
                    : extracted.computeIfAbsent(license, l -> "LicenseRef-" + (extracted.size() + 1)));
        } else {
            m.put("licenseDeclared", NONE);
            if (!licenses.isEmpty()) {
                m.put("licenseComments", "The component names more than one license: "
                        + String.join("; ", licenses.stream().map(l -> l.name() != null ? l.name() : l.url()).toList()));
            }
        }
        m.put("copyrightText", NONE);
        if (c.purl() != null) {
            m.put("externalRefs", List.of(Map.of("referenceCategory", "PACKAGE-MANAGER", "referenceType", "purl", "referenceLocator", c.purl())));
        }

        final var comment = new ArrayList<String>();
        if (c.scope() != null) {
            comment.add("scope: " + c.scope());
        }
        c.properties().forEach((key, value) -> comment.add(key + ": " + value));
        if (c.incompleteReason() != null) {
            comment.add("nabu:incomplete: " + c.incompleteReason());
        }
        if (!comment.isEmpty()) {
            m.put("comment", String.join("\n", comment));
        }
        return m;
    }

    private static void depends(final List<Object> relationships, final Map<String, String> ids, final String from, final List<String> on) {
        for (final var ref : on) {
            if (ids.containsKey(ref)) {
                relationships.add(relationship(ids.get(from), "DEPENDS_ON", ids.get(ref)));
            }
        }
    }

    private static Map<String, Object> relationship(final String from, final String type, final String to) {
        final var m = new LinkedHashMap<String, Object>();
        m.put("spdxElementId", from);
        m.put("relationshipType", type);
        m.put("relatedSpdxElement", to);
        return m;
    }
}
