package io.github.potjerodekool.nabu.security.sbom;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpdxTest {

    private static Component component(final String name, final String sha256, final List<License> licenses) {
        return new Component("library", "ref:" + name, "org.example", name, "1.0", "pkg:maven/org.example/" + name + "@1.0", sha256, "required",
                null, null, Map.of(), "Example", licenses);
    }

    private static Bom bom() {
        final var subject = new Component("application", "ref:app", null, "app", "2.0", null, null, null, null, null, Map.of());
        final var known = component("known", "a".repeat(64), List.of(new License("Apache-2.0", null)));
        final var own = component("own", null, List.of(new License("Our own license", "https://example.org/license")));
        final var two = component("two", null, List.of(new License("MIT", null), new License("EPL-2.0", null)));
        return new Bom(subject, List.of(known, own, two), List.of("ref:known", "ref:own"), "nabu", "0.1.0",
                Instant.parse("2026-12-31T12:00:00.5Z"), Map.of(), Map.of("ref:own", List.of("ref:two")));
    }

    @Test
    void thePackagesTheirLicensesAndWhatDependsOnWhatAreWritten() {
        final var spdx = Spdx.write(bom()).replaceAll("\\s", "");
        assertTrue(spdx.contains("\"spdxVersion\":\"SPDX-2.3\""), spdx);
        assertTrue(spdx.contains("\"created\":\"2026-12-31T12:00:00Z\""), spdx);
        assertTrue(spdx.contains("\"name\":\"org.example:known\""), spdx);
        assertTrue(spdx.contains("\"checksumValue\":\"" + "a".repeat(64) + "\""), spdx);
        assertTrue(spdx.contains("\"referenceLocator\":\"pkg:maven/org.example/known@1.0\""), spdx);
        assertTrue(spdx.contains("\"licenseDeclared\":\"Apache-2.0\""), spdx);
        assertTrue(spdx.contains("\"licenseDeclared\":\"LicenseRef-1\"") && spdx.contains("\"licenseId\":\"LicenseRef-1\""), spdx);
        assertTrue(spdx.contains("Thecomponentnamesmorethanonelicense:MIT;EPL-2.0"), spdx);
        assertTrue(spdx.contains("\"spdxElementId\":\"SPDXRef-Package-2-own\",\"relationshipType\":\"DEPENDS_ON\",\"relatedSpdxElement\":\"SPDXRef-Package-3-two\""), spdx);
    }

    @Test
    void theSameInputGivesTheSameDocument() {
        assertEquals(Spdx.write(bom()), Spdx.write(bom()));
    }
}
