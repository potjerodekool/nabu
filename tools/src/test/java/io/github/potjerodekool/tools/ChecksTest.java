package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.JDK;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.MutableModule;
import io.github.potjerodekool.tools.model.MutableProject;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChecksTest {

    private static MutableModule module(final String name, final String... dependsOn) {
        final var module = new MutableModule();
        module.name(name);
        module.moduleDependencies(List.of(dependsOn));
        return module;
    }

    private static MutableProject project(final Module... modules) {
        final var project = new MutableProject();
        project.modules(List.of(modules));
        return project;
    }

    private static List<String> names(final List<Module> modules) {
        return modules.stream().map(Module::name).toList();
    }

    @Test
    void orderPutsDependenciesFirstAndKeepsTheRest() {
        final var project = project(module("app", "core", "api"), module("api", "core"), module("core"), module("tools"));
        assertEquals(List.of("core", "api", "app", "tools"), names(Checks.order(project)));
        assertEquals(List.of(), Checks.check(project, 21));
    }

    @Test
    void aCycleIsNamed() {
        final var project = project(module("a", "b"), module("b", "c"), module("c", "b"));
        final var e = assertThrows(ProjectException.class, () -> Checks.order(project));
        assertTrue(e.getMessage().contains("b -> c -> b"), e.getMessage());
        assertEquals(1, Checks.check(project, 21).size());
    }

    @Test
    void unknownSelfAndDuplicateModules() {
        final var problems = Checks.check(project(module("a", "a", "missing"), module("a")), 21);
        assertEquals(3, problems.size(), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.contains("used more than once")));
        assertTrue(problems.stream().anyMatch(p -> p.contains("depends on itself")));
        assertTrue(problems.stream().anyMatch(p -> p.contains("missing, which is not a member")));
    }

    @Test
    void theJdkMustBeInTheRange() {
        final var inRange = module("a");
        inRange.jdk(new JDK(null, 21, 25, null));
        final var project = project(inRange);
        assertEquals(List.of(), Checks.check(project, 21));
        assertEquals(List.of(), Checks.check(project, 25));
        assertEquals(List.of("module a: needs Java 21 or later, this is Java 17"), Checks.check(project, 17));
        assertEquals(List.of("module a: supports Java up to 25, this is Java 26"), Checks.check(project, 26));
    }

    @Test
    void aModuleWithoutRangeUsesTheOneOfTheProject() {
        final var project = project(module("a"));
        project.jdk(new JDK("temurin", 21, null, null));
        assertEquals(List.of(), Checks.check(project, 25));
        assertEquals(1, Checks.check(project, 17).size());
    }

    @Test
    void theWorkspaceFileOfTheTestResourcesIsFine() {
        final var project = Parser.parseProject(Path.of("src/test/resources/project.toml"));
        assertEquals(List.of(), Checks.check(project, 21));
        assertEquals(List.of("com.example.core", "com.example.payments", "com.example.api"), names(Checks.order(project)));
    }
}
