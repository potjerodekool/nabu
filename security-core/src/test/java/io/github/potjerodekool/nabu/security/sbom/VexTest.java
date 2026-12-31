package io.github.potjerodekool.nabu.security.sbom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VexTest {

    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static final String GUAVA = "pkg:maven/com.google.guava/guava@32.1.3-jre";

    @TempDir
    Path dir;

    private Bom bom() {
        SbomFixture.project(dir);
        return SbomGenerator.generate(dir, "com.example.core", new SbomGenerator.Options("0.1.0", NOW, false, "Linux"));
    }

    private static String statement(final String component, final String status, final String extra) {
        return "[[statement]]\nvulnerability = \"CVE-2099-0001\"\ncomponent = \"" + component + "\"\nstatus = \"" + status
                + "\"\nowner = \"o\"\ndate = 2026-12-28\n" + extra;
    }

    private Path file(final String text) throws Exception {
        return Files.writeString(dir.resolve(Vex.FILE), text);
    }

    @Test
    void aStatementIsExportedForTheVersionThatItNames() throws Exception {
        final var statements = Vex.read(file(statement(GUAVA, "not_affected", "justification = \"code_not_reachable\"\ndetail = \"never called\"\n")
                + statement("pkg:maven/com.google.guava/guava@1.0", "affected", "")));
        final var document = Vex.write(bom(), statements, NOW);
        assertEquals(1, document.statements());
        assertEquals(1, document.unused().size());
        assertTrue(document.json().contains("\"not_affected\"") && document.json().contains("code_not_reachable"), document.json());
        assertFalse(document.json().contains("guava@1.0"), document.json());
    }

    @Test
    void aStoredSbomOfAnotherToolIsUsedWithoutItsQualifiers() throws Exception {
        final var sbom = Files.writeString(dir.resolve("bom.json"), "{\"bomFormat\": \"CycloneDX\", \"components\": [{\"type\": \"library\", "
                + "\"name\": \"guava\", \"purl\": \"" + GUAVA + "?type=jar\"}]}");
        final var document = Vex.write(SbomReader.read(sbom), Vex.read(file(statement(GUAVA, "fixed", ""))), NOW,
                java.util.Map.of("nabu:vex.sbom", "bom.json"));
        assertEquals(1, document.statements());
        assertTrue(document.json().contains(GUAVA + "?type=jar") && document.json().contains("nabu:vex.sbom"), document.json());
    }

    @Test
    void withoutAStatementNothingIsSaid() throws Exception {
        final var document = Vex.write(bom(), java.util.List.of(), NOW);
        assertEquals(0, document.statements());
        assertFalse(document.json().contains("not_affected"));
    }

    @Test
    void notAffectedNeedsAJustificationAndTheFileIsChecked() {
        for (final var wrong : java.util.List.of(
                statement(GUAVA, "not_affected", ""),
                statement(GUAVA, "affected", "justification = \"code_not_present\"\n"),
                statement(GUAVA, "not_affected", "justification = \"because\"\n"),
                statement(GUAVA, "fine", ""),
                statement(GUAVA, "affected", "extra = 1\n"),
                statement(GUAVA, "affected", "") + statement(GUAVA, "fixed", ""),
                "title = \"x\"\n")) {
            assertThrows(SbomException.class, () -> Vex.read(file(wrong)), wrong);
        }
    }
}
