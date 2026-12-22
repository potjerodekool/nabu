package io.github.potjerodekool.nabu.security.sbom;

import io.github.potjerodekool.nabu.security.MiniJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static io.github.potjerodekool.nabu.security.MiniJson.array;
import static io.github.potjerodekool.nabu.security.MiniJson.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CycloneDxTest {

    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

    @TempDir
    Path dir;

    private Bom bom(final boolean nativeExecutable) {
        SbomFixture.project(dir);
        return SbomGenerator.generate(dir, "com.example.core", new SbomGenerator.Options("0.1.0", NOW, nativeExecutable, "Linux"));
    }

    @Test
    void theDocumentHasTheStructureOfCycloneDx() {
        final var root = object(MiniJson.parse(CycloneDx.write(bom(false))));
        assertEquals("CycloneDX", root.get("bomFormat"));
        assertEquals("1.5", root.get("specVersion"));
        assertTrue(((String) root.get("serialNumber")).matches("urn:uuid:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        assertEquals(1L, root.get("version"));
        final var metadata = object(root.get("metadata"));
        assertEquals("2026-12-22T12:00:00Z", metadata.get("timestamp"));
        assertEquals("nabu", object(array(object(metadata.get("tools")).get("components")).get(0)).get("name"));
        assertEquals("com.example.core", object(metadata.get("component")).get("name"));
        assertEquals("library", object(metadata.get("component")).get("type"));
        final var components = array(root.get("components"));
        assertEquals(6, components.size());
        // every bom-ref is unique and every dependency points at a component or the subject
        final var refs = new java.util.HashSet<String>();
        refs.add("module:com.example.core");
        for (final var c : components) {
            assertTrue(refs.add((String) object(c).get("bom-ref")), "unique bom-ref");
        }
        for (final var d : array(root.get("dependencies"))) {
            assertTrue(refs.contains(object(d).get("ref")));
            for (final var target : array(object(d).get("dependsOn"))) {
                assertTrue(refs.contains(target), "" + target);
            }
        }
        assertEquals(7, array(root.get("dependencies")).size());
        assertEquals(6, array(object(array(root.get("dependencies")).get(0)).get("dependsOn")).size());
    }

    @Test
    void theHashesOfTheLockAreInTheDocument() {
        final var root = object(MiniJson.parse(CycloneDx.write(bom(false))));
        final var guava = object(array(root.get("components")).get(0));
        assertEquals("guava", guava.get("name"));
        final var hash = object(array(guava.get("hashes")).get(0));
        assertEquals("SHA-256", hash.get("alg"));
        assertEquals(SbomFixture.H1, hash.get("content"));
        assertEquals("required", guava.get("scope"));
        assertEquals("pkg:maven/com.google.guava/guava@32.1.3-jre", guava.get("purl"));
        assertEquals("com.google.guava", guava.get("group"));
    }

    @Test
    void aCompleteSbomHasNoCompositionAndAnIncompleteOneListsWhatIsIncomplete() {
        assertTrue(!object(MiniJson.parse(CycloneDx.write(bom(false)))).containsKey("compositions"));
        final var root = object(MiniJson.parse(CycloneDx.write(bom(true))));
        final var composition = object(array(root.get("compositions")).get(0));
        assertEquals("incomplete", composition.get("aggregate"));
        assertEquals(java.util.List.of("native:openjdk-class-library", "native:libgc", "native:libgcc"), array(composition.get("assemblies")));
        for (final var c : array(root.get("components"))) {
            final var component = object(c);
            if (((String) component.get("bom-ref")).equals("native:libgc")) {
                assertTrue(!component.containsKey("version"), "no version where none is known");
                final var props = array(component.get("properties"));
                assertTrue(props.stream().anyMatch(p -> object(p).get("name").equals("nabu:incomplete")));
                assertEquals("Boehm-Demers-Weiser GC license", object(object(array(component.get("licenses")).get(0)).get("license")).get("name"));
            }
        }
    }

    @Test
    void theSameInputGivesTheSameDocumentAndAnotherInputAnotherSerialNumber() {
        final var a = CycloneDx.write(bom(false));
        assertEquals(a, CycloneDx.write(bom(false)));
        final var other = CycloneDx.write(bom(true));
        assertNotEquals(object(MiniJson.parse(a)).get("serialNumber"), object(MiniJson.parse(other)).get("serialNumber"));
    }

    @Test
    void theTimestampComesFromSourceDateEpochWhenItIsSet() {
        assertEquals(Instant.ofEpochSecond(1766404800L), io.github.potjerodekool.nabu.security.policy.SecurityCommandAccess.timestamp(Map.of("SOURCE_DATE_EPOCH", "1766404800")));
        assertNotEquals(Instant.ofEpochSecond(0), io.github.potjerodekool.nabu.security.policy.SecurityCommandAccess.timestamp(Map.of("SOURCE_DATE_EPOCH", "soon")));
    }
}
