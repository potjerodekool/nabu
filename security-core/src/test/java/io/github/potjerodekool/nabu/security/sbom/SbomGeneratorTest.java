package io.github.potjerodekool.nabu.security.sbom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SbomGeneratorTest {

    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

    @TempDir
    Path dir;

    private static SbomGenerator.Options options(final boolean nativeExecutable, final String platform) {
        return new SbomGenerator.Options("0.1.0", NOW, nativeExecutable, platform);
    }

    private Component find(final Bom bom, final String name) {
        return bom.components().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void everyLockedArtifactOfTheModuleIsAComponentWithTheHashOfTheLock() {
        SbomFixture.project(dir);
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux"));
        final var guava = find(bom, "guava");
        assertEquals("com.google.guava", guava.group());
        assertEquals("32.1.3-jre", guava.version());
        assertEquals(SbomFixture.H1, guava.sha256());
        assertEquals("pkg:maven/com.google.guava/guava@32.1.3-jre", guava.purl());
        assertEquals(SbomFixture.H2, find(bom, "slf4j-api").sha256());
        assertEquals(SbomFixture.H3, find(bom, "lib").sha256());
        assertEquals(SbomFixture.H4, find(bom, "data").sha256());
        assertEquals(SbomFixture.H5, find(bom, "junit-jupiter").sha256());
        assertEquals(SbomFixture.H6, find(bom, "processor").sha256());
        assertEquals(6, bom.components().size());
        assertEquals(bom.components().stream().map(Component::bomRef).toList(), bom.dependsOn());
    }

    @Test
    void withTheGraphInTheLockTheSbomTellsDirectFromTransitive() {
        final var lock = "format 3\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact org.example:a:1 compile " + SbomFixture.H1 + "\nby module\n"
                + "artifact org.example:b:1 compile " + SbomFixture.H2 + "\nby org.example:a:1\n"
                + "artifact org.example:t:1 test " + SbomFixture.H3 + "\nby module\n\n"
                + "module com.example.core:processors\ndeclared " + "b".repeat(64) + "\n"
                + "artifact org.example:p:1 compile " + SbomFixture.H4 + "\nby module\n"
                + "artifact org.example:b:1 compile " + SbomFixture.H2 + "\nby org.example:p:1\nby module\n\n"
                + "module com.example.app\ndeclared " + "c".repeat(64) + "\n"
                + "artifact org.example:a:1 compile " + SbomFixture.H1 + "\n"
                + "artifact org.example:b:1 compile " + SbomFixture.H2 + "\nby org.example:a:1\n";
        SbomFixture.project(dir, lock, "");
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux"));
        final String a = "pkg:maven/org.example/a@1";
        final String b = "pkg:maven/org.example/b@1";
        final String p = "pkg:maven/org.example/p@1";
        assertEquals("resolved", bom.properties().get("nabu:graph"));
        // b is what a and the processor need, not what the module declares
        assertEquals(List.of(a, "pkg:maven/org.example/t@1", p), bom.dependsOn());
        assertEquals(List.of(b), bom.graph().get(a));
        assertEquals(List.of(b), bom.graph().get(p));
        assertTrue(CycloneDx.write(bom).contains(a));
    }

    @Test
    void aLockWithoutTheGraphForAnyArtifactGivesAFlatSbom() {
        SbomFixture.project(dir);
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux"));
        assertEquals("flat", bom.properties().get("nabu:graph"));
        assertTrue(bom.graph().isEmpty());
    }

    @Test
    void licensesAndSuppliersOfTheLockAreInTheSbomAndWhatIsNotKnownIsSaid() {
        final var lock = "format 3\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact org.example:a:1 compile " + SbomFixture.H1 + "\nby module\n"
                + "license https://www.apache.org/licenses/LICENSE-2.0.txt The Apache Software License, Version 2.0\n"
                + "license https://example.org/own Our Own License\nsupplier Example  Foundation\n"
                + "artifact org.example:b:1 compile " + SbomFixture.H2 + "\nby module\n";
        SbomFixture.project(dir, lock, "");
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux").withSupplier("Us B.V."));
        final var a = find(bom, "a");
        assertEquals("Apache-2.0", a.licenses().get(0).spdxId());
        assertNull(a.licenses().get(1).spdxId());
        assertEquals("Example  Foundation", a.supplier());
        assertEquals("unknown", find(bom, "b").properties().get("nabu:license"));
        assertEquals("unknown", find(bom, "b").properties().get("nabu:supplier"));
        assertEquals("Us B.V.", bom.subject().supplier());
        final var json = CycloneDx.write(bom);
        assertTrue(json.contains("Apache-2.0") && json.contains("Our Own License") && json.contains("Us B.V."), json);
    }

    @Test
    void theScopeOfTheLockBecomesTheScopeOfTheSbom() {
        SbomFixture.project(dir);
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux"));
        assertEquals("required", find(bom, "guava").scope());
        assertEquals("required", find(bom, "slf4j-api").scope());
        assertEquals("optional", find(bom, "lib").scope());
        assertEquals("excluded", find(bom, "junit-jupiter").scope());
        assertEquals("test", find(bom, "junit-jupiter").properties().get("nabu:scope"));
        final var processor = find(bom, "processor");
        assertEquals("excluded", processor.scope());
        assertEquals("annotation-processor", processor.properties().get("nabu:purpose"));
    }

    @Test
    void theSubjectIsTheModuleAndAnApplicationOnlyWithAMainClass() {
        SbomFixture.project(dir);
        final var core = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux")).subject();
        assertEquals("library", core.type());
        assertEquals("com.example.core", core.name());
        assertEquals("1.2.0", core.version());
        final var app = SbomGenerator.generate(dir, "com.example.app", options(false, "Linux"));
        assertEquals("application", app.subject().type());
        final var workspace = find(app, "com.example.core");
        assertEquals("workspace", workspace.properties().get("nabu:origin"));
        assertEquals("1.2.0", workspace.version());
        assertNotNull(find(app, "guava"));
    }

    @Test
    void theGraphIsSaidToBeFlatAndTheSourceIsTheLock() {
        SbomFixture.project(dir);
        final var props = SbomGenerator.generate(dir, "com.example.core", options(false, "Linux")).properties();
        assertEquals("nabu.lock", props.get("nabu:source"));
        assertEquals("flat", props.get("nabu:graph"));
        assertTrue(props.get("nabu:inventory").startsWith("complete as far as the lock goes"));
    }

    @Test
    void aModuleMustBeNamedWhenThereAreSeveralAndMustExist() {
        SbomFixture.project(dir);
        assertTrue(assertThrows(SbomException.class, () -> SbomGenerator.generate(dir, null, options(false, "Linux"))).getMessage().contains("name one"));
        assertTrue(assertThrows(SbomException.class, () -> SbomGenerator.generate(dir, "nope", options(false, "Linux"))).getMessage().contains("no module nope"));
    }

    @Test
    void withoutALockOrWithoutAnEntryTheSbomCannotBeMade() throws Exception {
        SbomFixture.project(dir, null, "");
        assertTrue(assertThrows(SbomException.class, () -> SbomGenerator.generate(dir, "com.example.core", options(false, "Linux")))
                .getMessage().contains("run nabu build first"));
        Files.writeString(dir.resolve("nabu.lock"), "format 1\n\nmodule other\ndeclared " + "a".repeat(64) + "\n");
        assertTrue(assertThrows(SbomException.class, () -> SbomGenerator.generate(dir, "com.example.core", options(false, "Linux")))
                .getMessage().contains("no entry for module com.example.core"));
        assertTrue(assertThrows(SbomException.class, () -> SbomGenerator.generate(dir.resolve("nowhere"), null, options(false, "Linux")))
                .getMessage().contains("does not exist"));
    }

    @Test
    void aNativeExecutableListsWhatIsLinkedInAndMarksTheVersionsThatAreNotKnown() {
        SbomFixture.project(dir);
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(true, "Linux"));
        final var incomplete = bom.incompleteComponents().stream().map(Component::name).toList();
        assertEquals(List.of("openjdk-class-library", "libgc", "libgcc"), incomplete);
        final var runtime = find(bom, "nabu-runtime");
        assertEquals("0.1.0", runtime.version());
        assertEquals(null, runtime.incompleteReason());
        assertNull(find(bom, "libgc").version());
        assertTrue(find(bom, "libgc").incompleteReason().contains("8.2.12"));
        assertTrue(bom.properties().get("nabu:inventory").startsWith("incomplete (3 components"), bom.properties().get("nabu:inventory"));
        assertFalse(bom.components().stream().anyMatch(c -> c.name().equals("libwinpthread")));
    }

    @Test
    void onWindowsLibwinpthreadIsAlsoLinkedIn() {
        SbomFixture.project(dir);
        final var bom = SbomGenerator.generate(dir, "com.example.core", options(true, "Windows 11"));
        assertTrue(bom.incompleteComponents().stream().anyMatch(c -> c.name().equals("libwinpthread")));
    }

    @Test
    void aModuleWithANativeTableIsNativeWithoutTheOption() throws Exception {
        SbomFixture.project(dir);
        Files.writeString(dir.resolve("core").resolve("module.toml"),
                "[module]\nname = \"com.example.core\"\nversion = \"1.2.0\"\n\n[native]\noptions = [\"--gc\", \"BOEHM\"]\n");
        assertFalse(SbomGenerator.generate(dir, "com.example.core", options(false, "Linux")).incompleteComponents().isEmpty());
        assertTrue(SbomGenerator.generate(dir, "com.example.app", options(false, "Linux")).incompleteComponents().isEmpty());
    }
}
