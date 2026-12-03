package io.github.potjerodekool.nabu.build.resolve;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VersionTest {

    private static Version v(final String text) {
        return Version.parse(text);
    }

    /** Each version is lower than the next one in the list. */
    @ParameterizedTest
    @ValueSource(strings = {
            "1.0-alpha-1,1.0-alpha-2,1.0-beta-1,1.0-rc-1,1.0-SNAPSHOT,1.0,1.0-sp1,1.0.1,1.1,1.2,1.10,2.0",
            "1.0-a1,1.0-b1,1.0-m1,1.0-rc1,1.0",
            "1,1-1,1-2,1.0.1",
            "1.0,1.0-abc,1.0-abd,1.0-1",
            "2.15.0,2.15.1,2.16.0,3.0.0-alpha1,3.0.0",
            "0.9,0.10,0.100,1.0",
            "32.1.3-jre,32.1.4-jre",
            "1.0.0.Final-1,1.0.1",
    })
    void order(final String chain) {
        final String[] versions = chain.split(",");
        for (int i = 0; i < versions.length - 1; i++) {
            assertTrue(v(versions[i]).compareTo(v(versions[i + 1])) < 0, versions[i] + " < " + versions[i + 1]);
            assertTrue(v(versions[i + 1]).compareTo(v(versions[i])) > 0, versions[i + 1] + " > " + versions[i]);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1,1.0,1.0.0",
            "1.0,1.0-final,1.0-ga,1.0-release,1.0.0",
            "1.0-cr1,1.0-rc1",
            "1.0-ALPHA1,1.0-alpha1,1.0-a1",
            "1.0-0,1.0",
    })
    void equal(final String group) {
        final String[] versions = group.split(",");
        for (final String other : versions) {
            assertEquals(0, v(versions[0]).compareTo(v(other)), versions[0] + " = " + other);
            assertEquals(v(versions[0]), v(other));
            assertEquals(v(versions[0]).hashCode(), v(other).hashCode(), versions[0] + " hash " + other);
        }
    }

    @Test
    void sortsAList() {
        final List<Version> versions = new ArrayList<>(List.of(v("1.10"), v("1.2"), v("1.2-SNAPSHOT"), v("1.9"), v("1.2-rc1")));
        Collections.sort(versions);
        assertEquals(List.of("1.2-rc1", "1.2-SNAPSHOT", "1.2", "1.9", "1.10"), versions.stream().map(Version::toString).toList());
    }

    @Test
    void snapshots() {
        assertTrue(v("1.0-SNAPSHOT").isSnapshot());
        assertFalse(v("1.0").isSnapshot());
        assertFalse(v("1.0-rc1").isSnapshot());
    }

    @Test
    void bigNumbersDoNotOverflow() {
        assertTrue(v("20260101123456789012345").compareTo(v("2026")) > 0);
    }

    @Test
    void emptyIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> Version.parse(""));
        assertThrows(IllegalArgumentException.class, () -> Version.parse("  "));
    }

    @Test
    void keepsTheTextAsWritten() {
        assertEquals("1.0-SNAPSHOT", v("1.0-SNAPSHOT").toString());
    }
}
