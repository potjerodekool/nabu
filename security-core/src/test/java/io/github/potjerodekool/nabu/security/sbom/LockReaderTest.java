package io.github.potjerodekool.nabu.security.sbom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockReaderTest {

    @TempDir
    Path dir;

    private Path lock(final String text) throws java.io.IOException {
        final var file = dir.resolve("nabu.lock");
        Files.writeString(file, text);
        return file;
    }

    @Test
    void readsThePinsOfAFormat2Lock() throws Exception {
        final var a = "a".repeat(40);
        final var b = "b".repeat(40);
        final var text = "format 2\npin org.zeta " + a + "\npin org.alpha " + b + "\npin org.alpha " + a + "\n\nmodule m\ndeclared " + "c".repeat(64) + "\n";
        final var file = lock(text);
        assertEquals(java.util.List.of(new LockedPin("org.alpha", a), new LockedPin("org.alpha", b), new LockedPin("org.zeta", a)), LockReader.readPins(file));
        assertEquals(1, LockReader.read(file).size());
        assertEquals(java.util.List.of(), LockReader.readPins(lock("format 1\nmodule m\ndeclared " + "c".repeat(64) + "\n")));
    }

    @Test
    void aPinThatIsWrongIsRefused() throws Exception {
        final var a = "a".repeat(40);
        final var module = "module m\ndeclared " + "c".repeat(64) + "\n";
        for (final var text : java.util.List.of(
                "format 1\npin org.a " + a + "\n" + module,
                "pin org.a " + a + "\nformat 2\n",
                "format 2\n" + module + "pin org.a " + a + "\n",
                "format 2\npin org.a " + a.substring(8) + "\n",
                "format 2\npin org.a " + a.toUpperCase() + "\n",
                "format 2\npin org.a bac30622339994c4\n",
                "format 2\npin org.a " + a + "\npin org.a " + a + "\n",
                "format 2\npin org.a\n")) {
            assertThrows(SbomException.class, () -> LockReader.read(lock(text)), text);
        }
    }

    @Test
    void readsModulesAndArtifactsWithClassifierAndExtension() throws Exception {
        final var modules = LockReader.read(lock(SbomFixture.LOCK));
        assertEquals(3, modules.size());
        assertEquals("com.example.core", modules.get(0).name());
        assertEquals("a".repeat(64), modules.get(0).declared());
        final var artifacts = modules.get(0).artifacts();
        assertEquals(5, artifacts.size());
        assertEquals(new LockedArtifact("com.google.guava", "guava", "32.1.3-jre", null, "jar", "compile", SbomFixture.H1), artifacts.get(0));
        assertEquals("sources", artifacts.get(2).classifier());
        assertEquals("zip", artifacts.get(3).extension());
        assertNull(artifacts.get(3).classifier());
        assertEquals("com.example.core:processors", modules.get(1).name());
    }

    @Test
    void thePackageUrlHasTheClassifierAndTheTypeWhenTheyAreNotTheDefault() {
        assertEquals("pkg:maven/com.google.guava/guava@32.1.3-jre",
                new LockedArtifact("com.google.guava", "guava", "32.1.3-jre", null, "jar", "compile", "x").purl());
        assertEquals("pkg:maven/org.example/lib@1.0?classifier=sources",
                new LockedArtifact("org.example", "lib", "1.0", "sources", "jar", "compile", "x").purl());
        assertEquals("pkg:maven/org.example/data@2.0?type=zip", new LockedArtifact("org.example", "data", "2.0", null, "zip", "compile", "x").purl());
        assertEquals("pkg:maven/org.example/lib@1.0?classifier=sources&type=zip",
                new LockedArtifact("org.example", "lib", "1.0", "sources", "zip", "compile", "x").purl());
    }

    @Test
    void aBrokenLockIsAnErrorWithTheLine() throws Exception {
        assertTrue(assertThrows(SbomException.class, () -> LockReader.read(lock("module a\n"))).getMessage().contains("format 1"));
        assertTrue(assertThrows(SbomException.class, () -> LockReader.read(lock("format 3\n"))).getMessage().contains("unknown format"));
        final var bad = assertThrows(SbomException.class, () -> LockReader.read(lock("format 1\nmodule a\nartifact g:a:1 compile abc\n")));
        assertTrue(bad.getMessage().contains("nabu.lock:3"), bad.getMessage());
        assertTrue(assertThrows(SbomException.class, () -> LockReader.read(lock("format 1\nmodule a\nartifact g:a compile " + SbomFixture.H1 + "\n")))
                .getMessage().contains("bad coordinates"));
        assertTrue(assertThrows(SbomException.class, () -> LockReader.read(lock("format 1\nwhat is this\n"))).getMessage().contains("unknown line"));
        assertTrue(assertThrows(SbomException.class, () -> LockReader.read(dir.resolve("none.lock"))).getMessage().contains("cannot read"));
    }
}
