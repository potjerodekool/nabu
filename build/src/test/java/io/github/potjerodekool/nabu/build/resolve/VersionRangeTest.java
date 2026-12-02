package io.github.potjerodekool.nabu.build.resolve;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class VersionRangeTest {

    private static final List<Version> AVAILABLE = List.of("1.0", "1.5", "2.14.9", "2.15.0", "2.15.1", "2.16.0-SNAPSHOT",
            "2.20.0", "3.0.0-rc1", "3.0.0", "3.1.0").stream().map(Version::parse).toList();

    private static Optional<String> pick(final String range) {
        return VersionRange.parse(range).select(AVAILABLE).map(Version::toString);
    }

    @Test
    void aPlainVersionIsThatVersion() {
        final var range = VersionRange.parse("32.1.3");
        assertTrue(range.isPlain());
        assertEquals(Version.parse("32.1.3"), range.recommended());
        assertEquals(Optional.of(Version.parse("32.1.3")), range.select(List.of()));
        assertTrue(range.contains(Version.parse("32.1.3.0")));
        assertFalse(range.contains(Version.parse("32.1.4")));
    }

    @Test
    void theNotationOfTheTomlFiles() {
        assertEquals(Optional.of("2.20.0"), pick(">=2.15.0, <3.0.0"));
        assertEquals(Optional.of("2.15.1"), pick(">=2.15.0, <2.16.0"));
        assertEquals(Optional.of("2.15.0"), pick(">=2.15.0,<=2.15.0"));
        assertEquals(Optional.of("3.1.0"), pick(">2.15.1"));
        assertEquals(Optional.of("1.5"), pick("<2"));
        assertEquals(Optional.of("2.15.0"), pick("=2.15.0"));
        assertEquals(Optional.empty(), pick(">3.1.0"));
        assertEquals(Optional.empty(), pick(">=2.16.0, <2.20.0")); // the snapshot in between is never chosen
    }

    @Test
    void aPreReleaseIsChosenOnlyWhenARangeAsksForIt() {
        assertEquals(Optional.of("2.20.0"), pick("<3.0.0"));                 // not 3.0.0-rc1, which is below 3.0.0
        assertEquals(Optional.of("3.1.0"), pick(">=3.0.0-rc1"));
        assertEquals(Optional.of("3.0.0-rc1"), pick(">=3.0.0-rc1, <3.0.0"));
        assertTrue(Version.parse("3.0.0-rc1").isPreRelease());
        assertTrue(Version.parse("1.0-SNAPSHOT").isPreRelease());
        assertTrue(Version.parse("1.0-beta-2").isPreRelease());
        assertFalse(Version.parse("32.1.3-jre").isPreRelease());
        assertFalse(Version.parse("1.0-sp1").isPreRelease());
        assertFalse(Version.parse("1.0.0.Final").isPreRelease());
    }

    @Test
    void constraintsAreCombined() {
        assertEquals(Optional.of("2.15.1"), pick(">=2.15.0, >=2.14.0, <2.20.0, <3"));
        assertTrue(VersionRange.parse(">=1, <3").contains(Version.parse("2")));
        assertFalse(VersionRange.parse(">=1, <3").contains(Version.parse("3")));
        assertFalse(VersionRange.parse(">1").contains(Version.parse("1")));
        assertTrue(VersionRange.parse(">=1").contains(Version.parse("1.0.0")));
    }

    @Test
    void theNotationOfMaven() {
        assertEquals(Optional.of("1.5"), pick("[1.5]"));
        assertEquals(Optional.of("2.15.1"), pick("[2.15.0,2.16.0)"));
        assertEquals(Optional.of("2.15.0"), pick("(2.14.9,2.15.0]"));
        assertEquals(Optional.of("3.1.0"), pick("[3.0.0,)"));
        assertEquals(Optional.of("1.5"), pick("(,2.0]"));
        assertEquals(Optional.of("3.1.0"), pick("(,1.0],[3.0.0,)"));
        assertEquals(Optional.of("1.0"), pick("(,1.0],[1.1,1.2]"));
        assertEquals(Optional.empty(), pick("(1.0,1.5)"));
        assertEquals(Optional.empty(), pick("[4.0,)"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", " ", "1.0,2.0", "1.*", "[1.0", "[1.0,2.0,3.0]", "(1.0)", "[,]", "[2.0,1.0]", ">=", ">=1,", ">= ", "[1.0)x",
            ">=3, <2", ">1, <1", "(1.0,1.0]", "~1.0",
    })
    void whatIsNotARange(final String text) {
        assertThrows(IllegalArgumentException.class, () -> VersionRange.parse(text), "\"" + text + "\"");
    }

    @Test
    void keepsTheTextAsWritten() {
        assertEquals(">=2.15.0, <3.0.0", VersionRange.parse(" >=2.15.0, <3.0.0 ").toString());
    }
}
