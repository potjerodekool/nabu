package io.github.potjerodekool.nabu.build.resolve;

import org.apache.maven.artifact.versioning.ComparableVersion;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Version must order every pair of versions as the ComparableVersion of Maven does. */
class VersionVersusMavenTest {

    private static final List<String> VERSIONS = List.of(
            "1", "1.0", "1.0.0", "1.0.1", "1.1", "1.2", "1.9", "1.10", "1.10.1", "2", "2.0-alpha1", "2.0-alpha-1", "2.0-a1",
            "2.0-beta1", "2.0-b2", "2.0-m1", "2.0-milestone-2", "2.0-rc1", "2.0-cr1", "2.0-SNAPSHOT", "2.0", "2.0-ga", "2.0-final",
            "2.0-release", "2.0-sp1", "2.0-sp", "2.0-1", "2.0-2", "2.0.1", "2.0.1-SNAPSHOT", "2.0-abc", "2.0-abd", "2.0-xyz1",
            "2.0.0.RELEASE", "2.0.0.Final", "2.0.0.RC1", "2.0.0.M1", "2.0.0.BUILD-SNAPSHOT", "1.0-1-1", "1.0-1.1", "1.0-1-2",
            "1.0.0-0", "1.0-alpha", "1.0-alpha.1", "1.0-alpha.beta", "1.0-beta.2", "1.0-beta.11", "1.0.0.0.0.1", "1.0.0.0.0",
            "2.15.0", "2.15.1", "2.16.0", "3.0.0", "3.0.0-rc1", "3.0.0-RC2", "32.1.3-jre", "32.1.3-android", "32.1.4-jre",
            "5.10.0", "5.10.0-M1", "5.10.0-RC1", "6.1.3", "6.0.0-M1", "1.0.0-20260101.123456-1", "20260101", "2026.1", "2026.01.15",
            "1.0-final-1", "1.0-ga-1", "1.0-sp1-1", "0.9", "0.10", "0.100", "1-1", "1-2", "1.0+build5", "1_0", "1.0_1"
    );

    @Test
    void sameOrderAsMaven() {
        for (final String a : VERSIONS) {
            for (final String b : VERSIONS) {
                final int expected = Integer.signum(new ComparableVersion(a).compareTo(new ComparableVersion(b)));
                final int actual = Integer.signum(Version.parse(a).compareTo(Version.parse(b)));
                assertEquals(expected, actual, "compare(" + a + ", " + b + ")");
            }
        }
    }
}
