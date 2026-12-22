package io.github.potjerodekool.nabu.security.osv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OsvStoreTest {

    private static final Instant T1 = Instant.parse("2026-12-20T10:00:00Z");
    private static final Instant T2 = Instant.parse("2026-12-22T10:00:00Z");

    @TempDir
    Path dir;

    @Test
    void anArchiveIsImportedWithItsStateAndReadBackIdentically() throws Exception {
        final var archive = OsvFixture.zip(dir, OsvFixture.GUAVA, OsvFixture.SLF4J, OsvFixture.NPM, OsvFixture.LIB);
        final var store = new OsvStore(dir.resolve("data"));
        final var state = store.importOsv(archive, "https://example.org/all.zip", "ab".repeat(32), T1);
        final var source = state.sources().get(0);
        assertEquals("osv", source.name());
        assertEquals(3, source.records());
        assertEquals(1, source.skipped());
        assertEquals(T1, source.fetchedAt());
        assertEquals(Files.size(archive), source.archiveBytes());

        final var loaded = new OsvStore(dir.resolve("data")).load();
        assertEquals(state, loaded.state());
        assertEquals(3, loaded.size());
        final var guava = loaded.forPackage("com.google.guava:guava").get(0);
        assertEquals(OsvParser.parse("osv", OsvFixture.GUAVA), guava);
        assertEquals(1, loaded.forPackage("org.slf4j:slf4j-api").size());
        assertTrue(loaded.forPackage("left-pad").isEmpty());
    }

    @Test
    void aDirectoryAndASingleFileCanBeImportedToo() throws Exception {
        final var records = Files.createDirectories(dir.resolve("records"));
        Files.writeString(records.resolve("a.json"), OsvFixture.GUAVA);
        Files.writeString(records.resolve("b.json"), OsvFixture.LIB);
        assertEquals(2, new OsvStore(dir.resolve("d1")).importOsv(records, "records", "", T1).sources().get(0).records());
        assertEquals(1, new OsvStore(dir.resolve("d2")).importOsv(records.resolve("a.json"), "a.json", "", T1).sources().get(0).records());
    }

    @Test
    void anUpdateReplacesTheSourceAsAWhole() throws Exception {
        final var store = new OsvStore(dir.resolve("data"));
        store.importOsv(OsvFixture.zip(dir, OsvFixture.GUAVA, OsvFixture.LIB), "one", "", T1);
        Files.delete(dir.resolve("all.zip"));
        final var state = store.importOsv(OsvFixture.zip(dir, OsvFixture.SLF4J), "two", "", T2);
        assertEquals(1, state.sources().size());
        assertEquals("two", state.sources().get(0).url());
        assertEquals(T2, state.sources().get(0).fetchedAt());
        final var loaded = store.load();
        assertEquals(1, loaded.size());
        assertTrue(loaded.forPackage("com.google.guava:guava").isEmpty());
    }

    @Test
    void aBrokenRecordFailsTheUpdateAndLeavesTheDatabaseAsItWas() throws Exception {
        final var store = new OsvStore(dir.resolve("data"));
        store.importOsv(OsvFixture.zip(dir, OsvFixture.GUAVA), "one", "", T1);
        Files.delete(dir.resolve("all.zip"));
        final var failure = assertThrows(IllegalStateException.class, () -> store.importOsv(OsvFixture.zip(dir, OsvFixture.SLF4J, "{\"id\":"), "two", "", T2));
        assertTrue(failure.getMessage().contains("record-1.json"), failure.getMessage());
        assertEquals("one", store.state().sources().get(0).url());
        assertEquals(1, store.load().size());
    }

    @Test
    void noStateMeansAnEmptyDatabaseAndABrokenStateIsAnError() throws Exception {
        final var data = Files.createDirectories(dir.resolve("data"));
        assertTrue(new OsvStore(data).state().isEmpty());
        Files.writeString(data.resolve("state.json"), "{\"format\":1,");
        assertTrue(assertThrows(IllegalStateException.class, () -> new OsvStore(data).state()).getMessage().contains("nabu security update"));
        Files.writeString(data.resolve("state.json"), "{\"format\":2,\"sources\":[]}");
        assertTrue(assertThrows(IllegalStateException.class, () -> new OsvStore(data).state()).getMessage().contains("unknown format"));
    }

    @Test
    void theStateSaysHowOldTheDatabaseIs() throws Exception {
        final var store = new OsvStore(dir.resolve("data"));
        final var state = store.importOsv(OsvFixture.zip(dir, OsvFixture.GUAVA), "one", "", T1);
        assertEquals(2, state.ageDays(T2));
        assertEquals(0, state.ageDays(T1));
        assertEquals(-1, DatabaseState.empty().ageDays(T2));
        assertEquals("2", state.describe(T2).get("vulnerability-data.age-days"));
    }
}
