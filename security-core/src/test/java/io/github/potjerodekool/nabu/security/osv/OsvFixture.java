package io.github.potjerodekool.nabu.security.osv;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Records in the form of OSV, and an archive of them as the OSV bucket serves it. */
final class OsvFixture {

    /** guava 32.0.0 up to but not including 32.1.3 (CVSS 7.5); the lock of the SBOM fixture has 32.1.3-jre, which is not affected. */
    static final String GUAVA = """
            {"id":"GHSA-guav-0001-test","aliases":["CVE-2099-0001"],"summary":"Guava: a test advisory","details":"details",
             "modified":"2026-12-01T00:00:00Z",
             "severity":[{"type":"CVSS_V3","score":"CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:N/A:N"}],
             "affected":[{"package":{"ecosystem":"Maven","name":"com.google.guava:guava"},
               "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"32.0.0"},{"fixed":"32.1.3-jre"}]}]}],
             "references":[{"type":"ADVISORY","url":"https://example.org/advisory/1"}]}""";

    /** slf4j-api 2.0.9 is in the versions list (and in no range); GitHub's severity word is used because there is no vector. */
    static final String SLF4J = """
            {"id":"GHSA-slf4-0002-test","summary":"slf4j: another","modified":"2026-12-02T00:00:00Z",
             "database_specific":{"severity":"MODERATE"},
             "affected":[{"package":{"ecosystem":"Maven","name":"org.slf4j:slf4j-api"},"versions":["2.0.8","2.0.9"]}]}""";

    /** An advisory of another ecosystem: left out. */
    static final String NPM = """
            {"id":"GHSA-npm0-0003-test","summary":"npm","affected":[{"package":{"ecosystem":"npm","name":"left-pad"},"ranges":[{"type":"SEMVER","events":[{"introduced":"0"}]}]}]}""";

    /** org.example:lib: affected up to and including 1.0 (last_affected), no vector and no severity word. */
    static final String LIB = """
            {"id":"CVE-2099-0004","summary":"lib","affected":[{"package":{"ecosystem":"Maven","name":"org.example:lib"},
               "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"last_affected":"1.0"}]}]}]}""";

    private OsvFixture() {
    }

    static Path zip(final Path dir, final String... records) throws IOException {
        final var file = dir.resolve("all.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
            int i = 0;
            for (final var record : records) {
                out.putNextEntry(new ZipEntry("record-" + (i++) + ".json"));
                out.write(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return file;
    }
}
