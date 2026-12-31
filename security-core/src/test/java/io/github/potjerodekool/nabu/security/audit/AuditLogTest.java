package io.github.potjerodekool.nabu.security.audit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditLogTest {

    private static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");

    @TempDir
    Path dir;

    private static AuditLog.Event event(final String kind) {
        return new AuditLog.Event(kind, Map.of("text", "two\nlines"));
    }

    private AuditLog filled() throws Exception {
        final var log = new AuditLog(dir);
        log.append(NOW, List.of(event("a"), event("b")));
        log.append(NOW, List.of(event("c")));
        return log;
    }

    @Test
    void everyEventIsOneLineThatFollowsTheLineBefore() throws Exception {
        final var log = filled();
        final var lines = Files.readAllLines(log.file());
        assertEquals(3, lines.size());
        assertTrue(lines.get(2).contains(AuditLog.sha256(lines.get(1))), lines.get(2));
        final var result = log.verify();
        assertEquals(List.of(), result.problems());
        assertEquals(AuditLog.sha256(lines.get(2)), result.head());
    }

    @Test
    void aChangedOrRemovedLineInTheMiddleIsSeen() throws Exception {
        final var log = filled();
        final var lines = Files.readAllLines(log.file());

        final var changed = new ArrayList<>(lines);
        changed.set(1, changed.get(1).replace("\"b\"", "\"x\""));
        Files.writeString(log.file(), String.join("\n", changed) + "\n");
        assertEquals(1, log.verify().problems().size());
        assertTrue(log.verify().problems().getFirst().startsWith("line 3 "));

        Files.writeString(log.file(), lines.get(0) + "\n" + lines.get(2) + "\n");
        assertTrue(log.verify().problems().getFirst().startsWith("line 2 "));
    }

    @Test
    void aLineThatWasCutOffStaysALineOfItsOwnAndIsNamed() throws Exception {
        final var log = filled();
        Files.writeString(log.file(), Files.readString(log.file()) + "{\"seq\": 4, \"ti");
        log.append(NOW, List.of(event("d")));
        assertEquals(List.of("line 4 cannot be read"), log.verify().problems());
    }

    @Test
    void manyThreadsKeepTheChainWhole() throws Exception {
        final var log = new AuditLog(dir);
        final var threads = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    for (int n = 0; n < 10; n++) {
                        log.append(NOW, List.of(event("t")));
                    }
                } catch (final java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }));
        }
        for (final var thread : threads) {
            thread.join();
        }
        assertEquals(80, log.verify().lines());
        assertEquals(List.of(), log.verify().problems());
    }

    @Test
    void aPolicyFileIsWrittenWhenItIsNewAndWhenItHasChanged() throws Exception {
        final var log = new AuditLog(dir);
        final var policy = Files.writeString(dir.resolve("security.toml"), "a");
        assertEquals(1, log.changedFiles(List.of(policy)).size());
        log.append(NOW, log.changedFiles(List.of(policy)));
        assertEquals(List.of(), log.changedFiles(List.of(policy)));
        Files.writeString(policy, "b");
        assertEquals(1, log.changedFiles(List.of(policy)).size());
    }

    @Test
    void theCommandSaysWhetherTheChainIsWhole() throws Exception {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var print = new PrintStream(out, true, StandardCharsets.UTF_8);
        final var errors = new PrintStream(err, true, StandardCharsets.UTF_8);
        assertEquals(0, AuditCommand.run(List.of("verify"), print, errors, dir));
        assertTrue(out.toString().contains("there is no audit log"), out.toString());
        final var log = filled();
        assertEquals(0, AuditCommand.run(List.of("verify"), print, errors, dir));
        assertTrue(out.toString().contains("is whole: 3 lines"), out.toString());
        Files.writeString(log.file(), Files.readString(log.file()).replaceFirst("\"a\"", "\"z\""));
        assertEquals(1, AuditCommand.run(List.of("verify"), print, errors, dir));
        assertTrue(err.toString().contains("NOT whole"), err.toString());
        assertEquals(2, AuditCommand.run(List.of(), print, errors, dir));
    }
}
