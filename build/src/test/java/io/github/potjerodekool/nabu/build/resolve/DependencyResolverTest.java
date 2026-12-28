package io.github.potjerodekool.nabu.build.resolve;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.github.potjerodekool.nabu.build.resolve.PomRepo.Pom.exclusion;
import static org.junit.jupiter.api.Assertions.*;

class DependencyResolverTest {

    @TempDir
    Path dir;

    PomRepo repo;

    @BeforeEach
    void setUp() {
        repo = new PomRepo(dir.resolve("repo"));
    }

    private DependencyResolver resolver(final boolean offline) {
        final var fetcher = new ArtifactFetcher(dir.resolve("cache"), new Transport.Default(), new ArtifactFetcher.Options(offline, false));
        return new DependencyResolver(fetcher, offline ? List.of() : List.of(repo.repository()));
    }

    /** {@code roots("a:a:1", "t:t:1:test")}: group:artifact:version[:scope]. */
    private DependencyResolver.Resolution resolve(final String... roots) {
        return resolveWith(false, roots);
    }

    private DependencyResolver.Resolution resolveWith(final boolean offline, final String... roots) {
        final List<DependencyResolver.Root> list = new ArrayList<>();
        for (final String r : roots) {
            final String[] p = r.split(":", -1);
            list.add(new DependencyResolver.Root(p[0], p[1], p[2], p.length > 3 ? p[3] : "compile"));
        }
        return resolver(offline).resolve(list);
    }

    private static List<String> names(final DependencyResolver.Resolution r) {
        return PomRepo.names(r);
    }

    private String message(final String... roots) {
        return assertThrows(ResolveException.class, () -> resolve(roots)).getMessage();
    }

    // The tree

    @Test
    void whatADependencyNeedsComesAfterItDepthFirst() {
        repo.pom("a:a:1").dep("b:b:1").dep("c:c:1").publish();
        repo.pom("b:b:1").dep("d:d:1").publish();
        repo.pom("c:c:1").dep("e:e:1").publish();
        repo.leaf("d:d:1", "e:e:1");
        assertEquals(List.of("a:1", "b:1", "d:1", "c:1", "e:1"), names(resolve("a:a:1")));
    }

    @Test
    void theResultHasTheFileTheChecksumAndTheWayItWasReached() throws Exception {
        repo.pom("a:a:1").dep("b:b:1").publish();
        repo.leaf("b:b:1");
        final var r = resolve("a:a:1").artifacts().get(1);
        assertEquals("b", r.coordinates().artifactId());
        assertTrue(Files.isRegularFile(r.file()));
        assertEquals(64, r.sha256().length());
        assertEquals("test", r.repository());
        assertEquals("b:b:1 <- a:a:1 <- the module", r.requestedBy());
    }

    @Test
    void everyArtifactSaysWhoAsksForIt() {
        repo.pom("a:a:1").dep("c:c:1").dep("d:d:1").publish();
        repo.pom("b:b:1").dep("c:c:2").publish();
        repo.pom("c:c:1").dep("a:a:1").publish();
        repo.pom("d:d:1").publish();
        repo.leaf("c:c:2");
        final var by = resolve("a:a:1", "b:b:1", "d:d:1").artifacts().stream()
                .collect(java.util.stream.Collectors.toMap(r -> r.coordinates().toString(), DependencyResolver.Resolved::by));
        // a is declared and is also needed by c (a cycle); b asks for c, though the version it names lost
        assertEquals(List.of("c:c:1", "module"), by.get("a:a:1"));
        assertEquals(List.of("a:a:1", "b:b:1"), by.get("c:c:1"));
        assertEquals(List.of("module"), by.get("b:b:1"));
        assertEquals(List.of("a:a:1", "module"), by.get("d:d:1"));
    }

    @Test
    void licensesAndOrganizationAreThoseOfTheNearestPomThatNamesThem() throws Exception {
        repo.pom("p:parent:1").packaging("pom").publish();
        repo.pom("a:a:1").parent("p:parent:1").publish();
        final var parent = dir.resolve("repo/p/parent/1/parent-1.pom");
        Files.writeString(parent, Files.readString(parent).replace("</project>", "<organization><name>The\n  Org</name></organization>"
                + "<licenses><license><name>MIT</name><url>https://example.org/mit</url></license></licenses></project>"));
        // the pom was changed, so its checksum is written again
        final var digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(parent));
        Files.writeString(parent.resolveSibling("parent-1.pom.sha256"), java.util.HexFormat.of().formatHex(digest));
        final var a = resolve("a:a:1").artifacts().get(0);
        assertEquals("The Org", a.supplier());
        assertEquals(List.of(new License("MIT", "https://example.org/mit")), a.licenses());
    }

    @Test
    void aCycleEndsWhereItCameBack() {
        repo.pom("a:a:1").dep("b:b:1").publish();
        repo.pom("b:b:1").dep("a:a:1").publish();
        assertEquals(List.of("a:1", "b:1"), names(resolve("a:a:1")));
    }

    // Mediation

    @Test
    void theNearestVersionWinsAndWhatTheLoserNeedsIsLeftOut() {
        repo.pom("a:a:1").dep("d:d:1").publish();
        repo.pom("d:d:1").dep("e:e:1").publish();
        repo.pom("c:c:1").dep("x:x:1").publish();
        repo.pom("x:x:1").dep("d:d:3").publish();
        repo.pom("d:d:3").dep("f:f:1").publish();
        repo.leaf("e:e:1", "f:f:1");
        assertEquals(List.of("a:1", "d:1", "e:1", "c:1", "x:1"), names(resolve("a:a:1", "c:c:1")));
    }

    @Test
    void atTheSameDistanceTheFirstDeclaredWins() {
        repo.pom("a:a:1").dep("d:d:1").publish();
        repo.pom("b:b:1").dep("d:d:2").publish();
        repo.leaf("d:d:1", "d:d:2");
        assertEquals(List.of("a:1", "d:1", "b:1"), names(resolve("a:a:1", "b:b:1")));
        assertEquals(List.of("b:1", "d:2", "a:1"), names(resolve("b:b:1", "a:a:1")));
    }

    @Test
    void aDirectDependencyBeatsATransitiveOne() {
        repo.pom("a:a:1").dep("d:d:1").publish();
        repo.leaf("d:d:1", "d:d:2");
        assertEquals(List.of("a:1", "d:2"), names(resolve("a:a:1", "d:d:2")));
    }

    // Scopes, optional, exclusions

    @Test
    void testAndProvidedAreNotPassedOnAndRuntimeMakesRuntime() {
        repo.pom("a:a:1").dep("b:b:1:runtime").dep("t:t:1:test").dep("p:p:1:provided").publish();
        repo.pom("b:b:1").dep("c:c:1").publish();
        repo.leaf("c:c:1", "t:t:1", "p:p:1");
        assertEquals(List.of("a:1", "b:1(runtime)", "c:1(runtime)"), names(resolve("a:a:1")));
    }

    @Test
    void whatABuildNeedsOnlyForTestsStaysTest() {
        repo.pom("t:t:1").dep("y:y:1").publish();
        repo.leaf("y:y:1");
        assertEquals(List.of("t:1(test)", "y:1(test)"), names(resolve("t:t:1:test")));
        assertEquals(List.of("t:1(provided)", "y:1(provided)"), names(resolve("t:t:1:provided")));
        assertEquals(List.of("t:1(runtime)", "y:1(runtime)"), names(resolve("t:t:1:runtime")));
    }

    @Test
    void anArtifactGetsTheWidestScopeAndSoDoesWhatItNeeds() {
        repo.pom("x:x:1").dep("y:y:1").publish();
        repo.pom("a:a:1").dep("x:x:1").publish();
        repo.leaf("y:y:1");
        // x is a test dependency of the module and also needed by a: it is then needed in compile, and so is y
        assertEquals(List.of("x:1", "y:1", "a:1"), names(resolve("x:x:1:test", "a:a:1")));
    }

    @Test
    void anOptionalDependencyOfADependencyIsLeftOut() {
        repo.pom("a:a:1").dep("b:b:1", "<optional>true</optional>").dep("c:c:1").publish();
        repo.leaf("b:b:1", "c:c:1");
        assertEquals(List.of("a:1", "c:1"), names(resolve("a:a:1")));
    }

    @Test
    void anExclusionTakesAnArtifactOutBelowTheDependencyThatDeclaresIt() {
        repo.pom("a:a:1").dep("b:b:1", exclusion("c", "c")).dep("d:d:1").publish();
        repo.pom("b:b:1").dep("c:c:1").dep("e:e:1").publish();
        repo.pom("d:d:1").dep("c:c:1").publish();
        repo.leaf("c:c:1", "e:e:1");
        // c stays where a path reaches it without the exclusion: through d
        assertEquals(List.of("a:1", "b:1", "e:1", "d:1", "c:1"), names(resolve("a:a:1")));
    }

    @Test
    void aWildcardExclusionTakesEverythingBelowOut() {
        repo.pom("a:a:1").dep("b:b:1", exclusion("*", "*")).publish();
        repo.pom("b:b:1").dep("c:c:1").publish();
        repo.leaf("c:c:1");
        assertEquals(List.of("a:1", "b:1"), names(resolve("a:a:1")));
    }

    // Poms: parent, properties, management, BOM

    @Test
    void aParentGivesPropertiesManagementAndDependencies() {
        repo.pom("p:parent:1").packaging("pom").property("lib.version", "2").manage("lib:lib:${lib.version}").dep("common:common:1").publish();
        repo.pom("a:a:1").parent("p:parent:1").dep("lib:lib").publish();
        repo.leaf("lib:lib:2", "common:common:1");
        assertEquals(List.of("a:1", "common:1", "lib:2"), names(resolve("a:a:1")));
    }

    @Test
    void aChildOverridesTheParentsProperty() {
        repo.pom("p:parent:1").packaging("pom").property("lib.version", "2").manage("lib:lib:${lib.version}").publish();
        repo.pom("a:a:1").parent("p:parent:1").property("lib.version", "3").dep("lib:lib").publish();
        repo.leaf("lib:lib:2", "lib:lib:3");
        assertEquals(List.of("a:1", "lib:3"), names(resolve("a:a:1")));
    }

    @Test
    void theProjectVersionIsThatOfTheChildEvenInTheParent() {
        repo.pom("p:parent:1").packaging("pom").dep("sibling:sibling:${project.version}").publish();
        repo.pom("a:a:7").parent("p:parent:1").publish();
        repo.leaf("sibling:sibling:7");
        assertEquals(List.of("a:7", "sibling:7"), names(resolve("a:a:7")));
    }

    @Test
    void aBomManagesTheVersionAndWhatThePomManagesItselfWins() {
        repo.pom("b:bom:1").packaging("pom").manage("lib:lib:7").manage("other:other:5").publish();
        repo.pom("a:a:1").bom("b:bom:1").manage("other:other:6").dep("lib:lib").dep("other:other").publish();
        repo.leaf("lib:lib:7", "other:other:5", "other:other:6");
        assertEquals(List.of("a:1", "lib:7", "other:6"), names(resolve("a:a:1")));
    }

    @Test
    void aDependencyThatNamesItsVersionKeepsIt() {
        repo.pom("a:a:1").manage("lib:lib:9").dep("lib:lib:2").publish();
        repo.leaf("lib:lib:2", "lib:lib:9");
        assertEquals(List.of("a:1", "lib:2"), names(resolve("a:a:1")));
    }

    @Test
    void theManagementGivesTheScope() {
        repo.pom("a:a:1").manage("lib:lib:2:runtime").dep("lib:lib").publish();
        repo.leaf("lib:lib:2");
        assertEquals(List.of("a:1", "lib:2(runtime)"), names(resolve("a:a:1")));
    }

    // Versions that are ranges

    @Test
    void aRangeInAPomAndInTheModuleTakesTheHighestThatFits() {
        repo.pom("a:a:1").dep("r:r:[1.0,2.0)").publish();
        repo.leaf("r:r:1.0", "r:r:1.5", "r:r:2.0");
        repo.metadata("r", "r", "1.0", "1.5", "2.0");
        assertEquals(List.of("a:1", "r:1.5"), names(resolve("a:a:1")));
        assertEquals(List.of("r:2.0"), names(resolve("r:r:>=1.0")));
        assertEquals(List.of("r:1.0"), names(resolve("r:r:<1.5")));
    }

    // Other kinds of dependency

    @Test
    void aTestJarHasTheClassifierTests() {
        repo.pom("a:a:1").dep("t:t:1", "<type>test-jar</type>").publish();
        repo.pom("t:t:1").publish();
        repo.write("t/t/1/t-1-tests.jar", "tests of t");
        final var r = resolve("a:a:1");
        assertEquals("tests", r.artifacts().get(1).coordinates().classifier());
    }

    @Test
    void aDependencyOfTypePomHasNoFileButItsDependenciesCount() {
        repo.pom("a:a:1").dep("b:b:1", "<type>pom</type>").publish();
        repo.pom("b:b:1").packaging("pom").dep("c:c:1").publish();
        repo.leaf("c:c:1");
        final var r = resolve("a:a:1");
        assertEquals(List.of("a:1", "b:1", "c:1"), names(r));
        assertNull(r.artifacts().get(1).file());
    }

    // What cannot be done is said

    @Test
    void profilesWithDependenciesAreReportedAsNotUsed() {
        repo.pom("a:a:1").raw("<profiles><profile><id>x</id><dependencies><dependency><groupId>z</groupId><artifactId>z</artifactId>"
                + "<version>1</version></dependency></dependencies></profile></profiles>").publish();
        final var r = resolve("a:a:1");
        assertEquals(List.of("a:1"), names(r));
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("profiles"), r.warnings().toString());
    }

    @Test
    void aMissingPomNamesTheArtifact() {
        assertTrue(message("nothing:nothing:1").contains("nothing:nothing:1"));
    }

    @Test
    void aDependencyWithoutAVersionNamesThePomAndTheDependency() {
        repo.pom("a:a:1").dep("lib:lib").publish();
        final String m = message("a:a:1");
        assertTrue(m.contains("a:a:1") && m.contains("lib:lib") && m.contains("without a version"), m);
    }

    @Test
    void anUnknownPropertyInACoordinateIsAnError() {
        repo.pom("a:a:1").dep("${no.such.group}:lib:1").publish();
        final String m = message("a:a:1");
        assertTrue(m.contains("groupId is not known"), m);
    }

    @Test
    void parentsInACycleAreAnError() {
        repo.pom("a:a:1").parent("b:b:1").publish();
        repo.pom("b:b:1").parent("a:a:1").publish();
        assertTrue(message("a:a:1").contains("cycle"));
    }

    @Test
    void bomsThatImportEachOtherAreAnError() {
        repo.pom("a:a:1").bom("b:b:1").publish();
        repo.pom("b:b:1").packaging("pom").bom("a:a:1").publish();
        assertTrue(message("a:a:1").contains("cycle"));
    }

    @Test
    void whatIsNotSupportedIsAnError() {
        repo.pom("a:a:1").dep("w:w:1", "<type>war</type>").publish();
        assertTrue(message("a:a:1").contains("type war"));
        repo.pom("s:s:1").dep("w:w:1:system").publish();
        assertTrue(message("s:s:1").contains("system"));
        assertTrue(message("a:a:1:everywhere").contains("unknown scope"));
    }

    @Test
    void aRangeThatNothingFitsIsAnError() {
        repo.pom("a:a:1").dep("r:r:[3.0,4.0)").publish();
        repo.metadata("r", "r", "1.0");
        assertTrue(message("a:a:1").contains("no version of r:r fits"));
    }

    // The dependency management of the module

    private DependencyResolver.Resolution resolveManaged(final List<String> boms, final java.util.Map<String, DependencyResolver.Managed> entries,
                                                         final String... roots) {
        final List<DependencyResolver.Root> list = new ArrayList<>();
        for (final String r : roots) {
            final String[] p = r.split(":", -1);
            list.add(new DependencyResolver.Root(p[0], p[1], p[2].isEmpty() ? null : p[2], p.length > 3 ? p[3] : "compile"));
        }
        return resolver(false).resolve(list, new DependencyResolver.Management(boms, entries));
    }

    private static DependencyResolver.Managed version(final String version) {
        return new DependencyResolver.Managed(version, null);
    }

    @Test
    void aDependencyWithoutAVersionGetsTheManagedOne() {
        repo.leaf("lib:lib:2");
        final var r = resolveManaged(List.of(), java.util.Map.of("lib:lib", version("2")), "lib:lib:");
        assertEquals(List.of("lib:2"), names(r));
    }

    @Test
    void theManagedVersionReplacesTheOneBelowOtherDependencies() {
        repo.pom("a:a:1").dep("lib:lib:1").publish();
        repo.leaf("lib:lib:1", "lib:lib:2");
        assertEquals(List.of("a:1", "lib:2"), names(resolveManaged(List.of(), java.util.Map.of("lib:lib", version("2")), "a:a:1")));
        assertEquals(List.of("a:1", "lib:1"), names(resolve("a:a:1")), "without management it stays what the pom says");
    }

    @Test
    void aVersionThatTheModuleNamesItselfIsKept() {
        repo.leaf("lib:lib:1", "lib:lib:2");
        assertEquals(List.of("lib:1"), names(resolveManaged(List.of(), java.util.Map.of("lib:lib", version("2")), "lib:lib:1")));
    }

    @Test
    void aBomGivesVersionsToTheModuleAndToWhatIsBelowIt() {
        repo.pom("b:bom:1").packaging("pom").manage("lib:lib:7").manage("a:a:3").publish();
        repo.pom("a:a:3").dep("lib:lib:1").publish();
        repo.leaf("lib:lib:7", "lib:lib:1");
        // a has no version in the module: the BOM gives 3; lib below it is 7, not the 1 that the pom of a says
        assertEquals(List.of("a:3", "lib:7"), names(resolveManaged(List.of("b:bom:1"), java.util.Map.of(), "a:a:")));
    }

    @Test
    void whatTheModuleNamesWinsOverABomAndAnEarlierBomOverALaterOne() {
        repo.pom("b:bom1:1").packaging("pom").manage("lib:lib:1").manage("other:other:1").publish();
        repo.pom("b:bom2:1").packaging("pom").manage("lib:lib:2").manage("other:other:2").manage("third:third:2").publish();
        repo.leaf("lib:lib:1", "lib:lib:2", "lib:lib:3", "other:other:1", "other:other:2", "third:third:2");
        final var r = resolveManaged(List.of("b:bom1:1", "b:bom2:1"), java.util.Map.of("lib:lib", version("3")), "lib:lib:", "other:other:", "third:third:");
        assertEquals(List.of("lib:3", "other:1", "third:2"), names(r));
    }

    @Test
    void anExclusionThatABomManagesIsAddedToTheDependency() {
        repo.pom("b:bom:1").packaging("pom").manage("a:a:1", exclusion("c", "c")).publish();
        repo.pom("a:a:1").dep("c:c:1").dep("d:d:1").publish();
        repo.leaf("c:c:1", "d:d:1");
        assertEquals(List.of("a:1", "d:1"), names(resolveManaged(List.of("b:bom:1"), java.util.Map.of(), "a:a:")));
    }

    @Test
    void aManagedScopeApplies() {
        repo.pom("a:a:1").dep("lib:lib:1").publish();
        repo.leaf("lib:lib:1");
        final var r = resolveManaged(List.of(), java.util.Map.of("lib:lib", new DependencyResolver.Managed("1", "runtime")), "a:a:1");
        assertEquals(List.of("a:1", "lib:1(runtime)"), names(r));
    }

    @Test
    void noVersionAndNothingManagingItIsAnErrorThatSaysWhatToDo() {
        final var e = assertThrows(ResolveException.class, () -> resolveManaged(List.of(), java.util.Map.of(), "lib:lib:"));
        assertTrue(e.getMessage().contains("lib:lib names no version"), e.getMessage());
        assertTrue(e.getMessage().contains("[dependency-management]"), e.getMessage());
    }

    // Offline

    @Test
    void whatWasResolvedCanBeResolvedAgainOffline() throws Exception {
        repo.pom("a:a:1").dep("b:b:1").publish();
        repo.leaf("b:b:1");
        final var online = resolve("a:a:1");
        final var offline = resolveWith(true, "a:a:1");
        assertEquals(names(online), names(offline));
        assertEquals("cache", offline.artifacts().get(0).repository());
        assertEquals(online.artifacts().get(1).sha256(), offline.artifacts().get(1).sha256());
    }
}
