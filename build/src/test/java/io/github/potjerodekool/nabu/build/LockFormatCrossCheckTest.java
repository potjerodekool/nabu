package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.MavenCoordinates;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nabu Secure reads {@code nabu.lock} with a reader of its own (it must not depend on the build). This test writes a lock with the
 * build's {@link LockFile} and reads it with that reader, so that a change of the format breaks one of them here and not in a release.
 */
class LockFormatCrossCheckTest {

    @TempDir
    Path dir;

    @Test
    void theGraphIsFormat3AndBothReadersAndThePinWriterKeepIt() throws Exception {
        final var lock = new LockFile(List.of(new LockFile.ModuleLock("m", "c".repeat(64), List.of(
                new LockFile.Artifact(new MavenCoordinates("org.example", "lib", "1.0", null, "jar"), "compile", "ab".repeat(32), List.of("module")),
                new LockFile.Artifact(new MavenCoordinates("org.example", "data", "2.0", "tests", "zip"), "compile", "cd".repeat(32),
                        List.of("org.example:lib:1.0"))))));
        final var file = dir.resolve(LockFile.NAME);
        Files.writeString(file, lock.format());
        assertTrue(lock.format().contains("format 3\n"));
        assertEquals(lock.format(), LockFile.read(file).format());
        final var read = LockReader.read(file).get(0).artifacts();
        assertEquals(List.of("module"), read.get(0).by());
        assertEquals(List.of("pkg:maven/org.example/lib@1.0"), read.get(1).by());

        io.github.potjerodekool.nabu.security.sbom.LockPins.write(file,
                List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.example", "1".repeat(40))));
        final var pinned = lock.withPins(List.of(new LockFile.Pin("org.example", "1".repeat(40))));
        assertEquals(pinned.format(), Files.readString(file));
        assertEquals(1, LockFile.read(file).pins().size());
        assertEquals(1, LockReader.readPins(file).size());
        io.github.potjerodekool.nabu.security.sbom.LockPins.write(file, List.of());
        assertEquals(lock.format(), Files.readString(file));
    }

    @Test
    void licensesAndSuppliersAreWrittenAndReadByBoth() throws Exception {
        final var licenses = List.of(new io.github.potjerodekool.nabu.build.resolve.License("The MIT License", "https://opensource.org/licenses/MIT"),
                new io.github.potjerodekool.nabu.build.resolve.License(null, "https://example.org/l"),
                new io.github.potjerodekool.nabu.build.resolve.License("Name Only", null));
        final var lock = new LockFile(List.of(new LockFile.ModuleLock("m", "c".repeat(64), List.of(
                new LockFile.Artifact(new MavenCoordinates("org.example", "lib", "1.0", null, "jar"), "compile", "ab".repeat(32), List.of("module"),
                        licenses, "The Example Project")))));
        final var file = dir.resolve(LockFile.NAME);
        Files.writeString(file, lock.format());
        assertEquals(lock.format(), LockFile.read(file).format());
        final var read = LockReader.read(file).get(0).artifacts().get(0);
        assertEquals("The Example Project", read.supplier());
        assertEquals(3, read.licenses().size());
        assertEquals("MIT", read.licenses().get(0).spdxId());
        assertEquals("Name Only", read.licenses().get(2).name());
    }

    @Test
    void theReaderOfNabuSecureReadsWhatTheBuildWrites() throws Exception {
        final var h = "ab".repeat(32);
        final var lock = new LockFile(List.of(
                new LockFile.ModuleLock("com.example.core", "c".repeat(64), List.of(
                        new LockFile.Artifact(new MavenCoordinates("com.google.guava", "guava", "32.1.3-jre", null, "jar"), "compile", h),
                        new LockFile.Artifact(new MavenCoordinates("org.example", "lib", "1.0", "sources", "jar"), "provided", "01".repeat(32)),
                        new LockFile.Artifact(new MavenCoordinates("org.example", "data", "2.0", null, "zip"), "runtime", "02".repeat(32)),
                        new LockFile.Artifact(new MavenCoordinates("org.example", "both", "3.0", "tests", "zip"), "test", "03".repeat(32)))),
                new LockFile.ModuleLock("com.example.core:processors", "d".repeat(64), List.of())),
                List.of(new LockFile.Pin("org.example", "1".repeat(40)), new LockFile.Pin("com.google.guava", "ab".repeat(20)),
                        new LockFile.Pin("org.example", "0".repeat(40))));
        final var file = dir.resolve(LockFile.NAME);
        Files.writeString(file, lock.format());

        assertEquals(lock.pins().size(), LockReader.readPins(file).size());
        for (int i = 0; i < lock.pins().size(); i++) {
            assertEquals(lock.pins().get(i).group(), LockReader.readPins(file).get(i).group());
            assertEquals(lock.pins().get(i).fingerprint(), LockReader.readPins(file).get(i).fingerprint());
        }

        // the key command edits the lock with its own writer: the same text as the build writes for the same pins
        final var plain = new LockFile(lock.modules());
        Files.writeString(file, plain.format());
        final var pins = List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.example", "1".repeat(40)),
                new io.github.potjerodekool.nabu.security.sbom.LockedPin("com.google.guava", "ab".repeat(20)));
        io.github.potjerodekool.nabu.security.sbom.LockPins.write(file, pins);
        assertEquals(plain.withPins(List.of(new LockFile.Pin("org.example", "1".repeat(40)), new LockFile.Pin("com.google.guava", "ab".repeat(20)))).format(),
                Files.readString(file));
        io.github.potjerodekool.nabu.security.sbom.LockPins.write(file, List.of());
        assertEquals(plain.format(), Files.readString(file));
        Files.writeString(file, lock.format());

        final var read = LockReader.read(file);
        assertEquals(lock.modules().size(), read.size());
        for (int i = 0; i < read.size(); i++) {
            final var written = lock.modules().get(i);
            assertEquals(written.name(), read.get(i).name());
            assertEquals(written.declared(), read.get(i).declared());
            assertEquals(written.artifacts().size(), read.get(i).artifacts().size());
            for (int j = 0; j < written.artifacts().size(); j++) {
                final var w = written.artifacts().get(j);
                final var r = read.get(i).artifacts().get(j);
                assertEquals(w.coordinates().groupId(), r.groupId());
                assertEquals(w.coordinates().artifactId(), r.artifactId());
                assertEquals(w.coordinates().version(), r.version());
                assertEquals(w.coordinates().classifier(), r.classifier());
                assertEquals(w.coordinates().extension(), r.extension());
                assertEquals(w.scope(), r.scope());
                assertEquals(w.sha256(), r.sha256());
            }
        }
    }
}
