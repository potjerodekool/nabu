package io.github.potjerodekool.nabu.security.sbom;

import io.github.potjerodekool.nabu.security.report.Json;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes a {@link Bom} as CycloneDX 1.5 JSON. The serial number is derived from the content (the same inputs give the same document;
 * the timestamp is part of the content), so an SBOM can be compared with an earlier one. A component of which the inventory is
 * incomplete gets the property {@code nabu:incomplete} with the reason, and is listed in a composition with the aggregate {@code
 * incomplete}.
 */
public final class CycloneDx {

    public static final String SPEC_VERSION = "1.5";

    private CycloneDx() {
    }

    public static String write(final Bom bom) {
        final var withoutSerial = document(bom, null);
        final var serial = "urn:uuid:" + UUID.nameUUIDFromBytes(sha256(Json.write(withoutSerial)));
        return Json.write(document(bom, serial));
    }

    private static Map<String, Object> document(final Bom bom, final String serial) {
        final var root = new LinkedHashMap<String, Object>();
        root.put("bomFormat", "CycloneDX");
        root.put("specVersion", SPEC_VERSION);
        if (serial != null) {
            root.put("serialNumber", serial);
        }
        root.put("version", 1);

        final var tool = new LinkedHashMap<String, Object>();
        tool.put("type", "application");
        tool.put("author", "Nabu");
        tool.put("name", bom.toolName());
        tool.put("version", bom.toolVersion());
        final var tools = new LinkedHashMap<String, Object>();
        tools.put("components", List.of(tool));
        final var metadata = new LinkedHashMap<String, Object>();
        metadata.put("timestamp", bom.timestamp().toString());
        metadata.put("tools", tools);
        metadata.put("component", component(bom.subject()));
        final var properties = properties(bom.properties());
        if (!properties.isEmpty()) {
            metadata.put("properties", properties);
        }
        root.put("metadata", metadata);

        final var components = new ArrayList<Object>();
        for (final var c : bom.components()) {
            components.add(component(c));
        }
        root.put("components", components);

        final var dependencies = new ArrayList<Object>();
        final var subject = new LinkedHashMap<String, Object>();
        subject.put("ref", bom.subject().bomRef());
        subject.put("dependsOn", bom.dependsOn());
        dependencies.add(subject);
        for (final var c : bom.components()) {
            final var d = new LinkedHashMap<String, Object>();
            d.put("ref", c.bomRef());
            d.put("dependsOn", bom.graph().getOrDefault(c.bomRef(), List.of()));
            dependencies.add(d);
        }
        root.put("dependencies", dependencies);

        final var incomplete = bom.incompleteComponents();
        if (!incomplete.isEmpty()) {
            final var composition = new LinkedHashMap<String, Object>();
            composition.put("aggregate", "incomplete");
            composition.put("assemblies", incomplete.stream().map(Component::bomRef).toList());
            root.put("compositions", List.of(composition));
        }
        return root;
    }

    private static Map<String, Object> component(final Component c) {
        final var m = new LinkedHashMap<String, Object>();
        m.put("type", c.type());
        m.put("bom-ref", c.bomRef());
        if (c.group() != null) {
            m.put("group", c.group());
        }
        m.put("name", c.name());
        if (c.version() != null) {
            m.put("version", c.version());
        }
        if (c.scope() != null) {
            m.put("scope", c.scope());
        }
        if (c.sha256() != null) {
            final var hash = new LinkedHashMap<String, Object>();
            hash.put("alg", "SHA-256");
            hash.put("content", c.sha256());
            m.put("hashes", List.of(hash));
        }
        if (c.licenseName() != null) {
            final var license = new LinkedHashMap<String, Object>();
            license.put("name", c.licenseName());
            final var choice = new LinkedHashMap<String, Object>();
            choice.put("license", license);
            m.put("licenses", List.of(choice));
        } else if (!c.licenses().isEmpty()) {
            final var choices = new ArrayList<Object>();
            for (final var declared : c.licenses()) {
                final var license = new LinkedHashMap<String, Object>();
                if (declared.spdxId() != null) {
                    license.put("id", declared.spdxId());
                } else {
                    license.put("name", declared.name() != null ? declared.name() : declared.url());
                    if (declared.url() != null) {
                        license.put("url", declared.url());
                    }
                }
                choices.add(Map.of("license", license));
            }
            m.put("licenses", choices);
        }
        if (c.supplier() != null) {
            m.put("supplier", Map.of("name", c.supplier()));
        }
        if (c.purl() != null) {
            m.put("purl", c.purl());
        }
        final var all = new LinkedHashMap<String, String>(c.properties());
        if (c.incompleteReason() != null) {
            all.put("nabu:incomplete", c.incompleteReason());
        }
        final var properties = properties(all);
        if (!properties.isEmpty()) {
            m.put("properties", properties);
        }
        return m;
    }

    private static List<Object> properties(final Map<String, String> map) {
        final var result = new ArrayList<Object>();
        for (final var entry : map.entrySet()) {
            final var p = new LinkedHashMap<String, Object>();
            p.put("name", entry.getKey());
            p.put("value", entry.getValue());
            result.add(p);
        }
        return result;
    }

    private static byte[] sha256(final String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
