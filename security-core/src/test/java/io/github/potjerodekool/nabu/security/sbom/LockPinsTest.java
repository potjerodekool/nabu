package io.github.potjerodekool.nabu.security.sbom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockPinsTest {

    private static final String A = "a".repeat(40);
    private static final String B = "b".repeat(40);
    private static final String LOCK = "# nabu.lock: written by nabu build. Commit it.\nformat 1\n\nmodule m\ndeclared " + "c".repeat(64)
            + "\nartifact g:a:1 compile " + "d".repeat(64) + "\n";

    @TempDir
    Path dir;

    private Path lock(final String text) throws Exception {
        return Files.writeString(dir.resolve("nabu.lock"), text);
    }

    @Test
    void pinsAreAddedAfterTheFormatLineAndNothingElseChanges() throws Exception {
        final var file = lock(LOCK);
        LockPins.write(file, List.of(new LockedPin("org.zeta", A), new LockedPin("org.alpha", B), new LockedPin("org.alpha", B)));
        assertEquals(LOCK.replace("format 1\n", "format 2\npin org.alpha " + B + "\npin org.zeta " + A + "\n"), Files.readString(file));
        assertEquals(2, LockReader.readPins(file).size());
        assertEquals(1, LockReader.read(file).size());
    }

    @Test
    void pinsAreReplacedAndRemovingTheLastOneGivesTheOriginalBack() throws Exception {
        final var file = lock(LOCK);
        LockPins.write(file, List.of(new LockedPin("org.a", A)));
        LockPins.write(file, List.of(new LockedPin("org.a", A), new LockedPin("org.b", B)));
        assertEquals(2, LockReader.readPins(file).size());
        LockPins.write(file, List.of(new LockedPin("org.b", B)));
        assertEquals(List.of(new LockedPin("org.b", B)), LockReader.readPins(file));
        LockPins.write(file, List.of());
        assertEquals(LOCK, Files.readString(file));
        assertFalse(Files.exists(dir.resolve("nabu.lock.part")));
    }

    @Test
    void aLockThatCannotBeReadIsNeverChanged() throws Exception {
        final var bad = "format 1\nwhat is this\n";
        final var file = lock(bad);
        assertThrows(SbomException.class, () -> LockPins.write(file, List.of(new LockedPin("org.a", A))));
        assertEquals(bad, Files.readString(file));
        assertThrows(SbomException.class, () -> LockPins.write(dir.resolve("none.lock"), List.of()));
    }

    @Test
    void withAddsAPinOnceAndKeepsTheOrder() {
        final var one = LockPins.with(List.of(new LockedPin("org.b", B)), new LockedPin("org.a", A));
        assertEquals(List.of(new LockedPin("org.a", A), new LockedPin("org.b", B)), one);
        assertEquals(one, LockPins.with(one, new LockedPin("org.a", A)));
        assertTrue(LockPins.with(List.of(), new LockedPin("g", A)).size() == 1);
    }
}
