package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OsvParserTest {

    @Test
    void aMavenRecordIsNormalizedWithItsOrigin() {
        final var a = OsvParser.parse("osv", OsvFixture.GUAVA);
        assertNotNull(a);
        assertEquals("osv", a.source());
        assertEquals("GHSA-guav-0001-test", a.id());
        assertEquals(List.of("CVE-2099-0001"), a.aliases());
        assertEquals("Guava: a test advisory", a.summary());
        assertEquals(Severity.HIGH, a.severity());
        assertEquals("CVSS_V3 7.5", a.severityBasis());
        assertEquals("2026-12-01T00:00:00Z", a.modified());
        assertEquals(List.of("https://example.org/advisory/1"), a.references());
        assertEquals(64, a.recordSha256().length());
        assertEquals(OsvParser.sha256(OsvFixture.GUAVA), a.recordSha256());
        final var affected = a.affected().get(0);
        assertEquals("com.google.guava:guava", affected.name());
        assertEquals(List.of(new Advisory.Event("introduced", "32.0.0"), new Advisory.Event("fixed", "32.1.3-jre")), affected.ranges().get(0).events());
    }

    @Test
    void withoutAVectorTheWordOfGithubIsUsedAndWithoutThatThereIsNoSeverity() {
        final var slf4j = OsvParser.parse("osv", OsvFixture.SLF4J);
        assertEquals(Severity.MEDIUM, slf4j.severity());
        assertEquals("database_specific MODERATE", slf4j.severityBasis());
        assertEquals(List.of("2.0.8", "2.0.9"), slf4j.affected().get(0).versions());
        final var lib = OsvParser.parse("osv", OsvFixture.LIB);
        assertNull(lib.severity());
        assertNull(lib.severityBasis());
    }

    @Test
    void otherEcosystemsAreLeftOut() {
        assertNull(OsvParser.parse("osv", OsvFixture.NPM));
    }

    @Test
    void gitRangesAreNotStored() {
        final var json = """
                {"id":"X-1","affected":[{"package":{"ecosystem":"Maven","name":"g:a"},"ranges":[{"type":"GIT","repo":"https://x","events":[{"introduced":"0"}]},
                 {"type":"SEMVER","events":[{"introduced":"1.0.0"}]}]}]}""";
        final var a = OsvParser.parse("osv", json);
        assertEquals(1, a.affected().get(0).ranges().size());
        assertEquals("SEMVER", a.affected().get(0).ranges().get(0).type());
    }

    @Test
    void whatIsNotAnOsvRecordIsAnError() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> OsvParser.parse("osv", "[1,2]")).getMessage().contains("not an OSV record"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> OsvParser.parse("osv", "{\"summary\":\"x\"}")).getMessage().contains("no id"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> OsvParser.parse("osv", "{\"id\":")).getMessage().contains("not an OSV record"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> OsvParser.parse("osv", "nonsense")).getMessage().contains("not an OSV record"));
    }
}
