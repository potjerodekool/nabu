package io.github.potjerodekool.nabu.build.resolve;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Nabu Secure has a copy of {@link Version} (it must not depend on the build). This test compares the order of the two over every pair
 * of a list of versions, so that a change of one of them that is not made in the other breaks here.
 */
class VersionCrossCheckTest {

    private static final List<String> VERSIONS = List.of("0", "1", "1.0", "1.0.0", "1.0-alpha1", "1.0-beta1", "1.0-rc1", "1.0-SNAPSHOT", "1.0-sp1", "1.0.1",
            "1.0-1", "1.2", "1.10", "1.10.0-RC2", "2.0.9", "2.0.10", "32.0.0", "32.0.0-rc1", "32.1.2-jre", "32.1.3-jre", "33.0.0-android", "5.3.0.RELEASE",
            "5.3.1.Final", "2.17.0", "2.17.0-beta", "3.0.0-M4", "1.0.0.x1", "1.0.0-x2", "4.1.100.Final", "10.0", "9.9.9", "1.0+build5", "1_0");

    @Test
    void bothVersionClassesOrderEveryPairTheSame() {
        for (final var a : VERSIONS) {
            for (final var b : VERSIONS) {
                final int build = Integer.signum(Version.parse(a).compareTo(Version.parse(b)));
                final int secure = Integer.signum(io.github.potjerodekool.nabu.security.osv.Version.parse(a)
                        .compareTo(io.github.potjerodekool.nabu.security.osv.Version.parse(b)));
                assertEquals(build, secure, a + " against " + b);
            }
        }
    }
}
