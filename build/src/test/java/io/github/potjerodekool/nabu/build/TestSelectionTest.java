package io.github.potjerodekool.nabu.build;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code --tests}, {@code --tag} and {@code --exclude-tag}: the arguments for the console launcher. */
class TestSelectionTest {

    @TempDir
    Path classes;

    @BeforeEach
    void setUp() throws IOException {
        for (final String c : List.of("app/FooTest", "app/BarTest", "app/FooTest$Inner", "app/sub/BazTests", "RootTest", "module-info")) {
            final Path file = classes.resolve(c + ".class");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x");
        }
    }

    private List<String> args(final List<String> tests, final List<String> include, final List<String> exclude) {
        return new TestSelection(tests, include, exclude).arguments(classes);
    }

    @Test
    void withoutPatternsTheDirectoryIsScanned() {
        assertEquals(List.of("--scan-classpath=" + classes), TestSelection.ALL.arguments(classes));
    }

    @Test
    void aSimpleNameMatchesInEveryPackageButNotAsPartOfAnotherName() {
        assertEquals(List.of("--select-class=app.FooTest"), args(List.of("FooTest"), List.of(), List.of()));
        assertEquals(List.of("--select-class=RootTest"), args(List.of("RootTest"), List.of(), List.of()));
        assertThrows(BuildException.class, () -> args(List.of("Foo"), List.of(), List.of()));
    }

    @Test
    void aQualifiedNameAndWildcards() {
        assertEquals(List.of("--select-class=app.sub.BazTests"), args(List.of("app.sub.BazTests"), List.of(), List.of()));
        assertEquals(List.of("--select-class=app.BarTest", "--select-class=app.FooTest", "--select-class=app.sub.BazTests"),
                args(List.of("app.*"), List.of(), List.of()));
        assertEquals(List.of("--select-class=app.BarTest", "--select-class=app.FooTest"), args(List.of("*Test"), List.of(), List.of()).stream()
                .filter(a -> !a.contains("RootTest")).toList());
    }

    @Test
    void aMethodIsSelectedOfTheClassesThatMatch() {
        assertEquals(List.of("--select-method=app.FooTest#works"), args(List.of("FooTest#works"), List.of(), List.of()));
    }

    @Test
    void tagsAreAddedAfterTheSelection() {
        assertEquals(List.of("--select-class=RootTest", "--include-tag=fast", "--include-tag=unit", "--exclude-tag=slow"),
                args(List.of("RootTest"), List.of("fast", "unit"), List.of("slow")));
        assertEquals(List.of("--scan-classpath=" + classes, "--exclude-tag=slow"), args(List.of(), List.of(), List.of("slow")));
    }

    @Test
    void aPatternWithoutAMatchIsAnErrorThatNamesTheClasses() {
        final BuildException e = assertThrows(BuildException.class, () -> args(List.of("Nope"), List.of(), List.of()));
        assertTrue(e.getMessage().contains("--tests Nope"), e.getMessage());
        assertTrue(e.getMessage().contains("app.FooTest"), e.getMessage());
    }

    @Test
    void emptyPartsAreErrors() {
        assertThrows(BuildException.class, () -> args(List.of("#m"), List.of(), List.of()));
        assertThrows(BuildException.class, () -> args(List.of("FooTest#"), List.of(), List.of()));
    }
}
