package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.JDK;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.Project;

import java.util.*;

/** What can be said about a project without building it: the names, the order of the modules and the JDK. */
public final class Checks {

    private Checks() {
    }

    /** The problems of the project, empty when there are none. {@code runningJdk} is the feature version of the JDK that builds. */
    public static List<String> check(final Project project, final int runningJdk) {
        final var problems = new ArrayList<String>();
        final var names = new HashSet<String>();
        for (final Module module : project.modules()) {
            if (!names.add(module.name())) {
                problems.add("the module name " + module.name() + " is used more than once");
            }
        }
        for (final Module module : project.modules()) {
            final var all = new ArrayList<>(module.moduleDependencies());
            all.addAll(module.testModuleDependencies());
            for (final String dependency : all) {
                if (dependency.equals(module.name())) {
                    problems.add("module " + module.name() + " depends on itself");
                } else if (!names.contains(dependency)) {
                    problems.add("module " + module.name() + " depends on " + dependency
                            + ", which is not a member of the workspace (members: " + new TreeSet<>(names) + ")");
                }
            }
        }
        if (problems.isEmpty()) {
            try {
                order(project);
            } catch (final ProjectException e) {
                problems.add(e.getMessage());
            }
        }
        for (final Module module : project.modules()) {
            final JDK jdk = module.jdk() != null ? module.jdk() : project.jdk();
            final String problem = jdkProblem(jdk, runningJdk);
            if (problem != null) {
                problems.add("module " + module.name() + ": " + problem);
            }
        }
        for (final Module module : project.modules()) {
            try {
                Plugins.of(project, module);
            } catch (final ProjectException e) {
                problems.add(e.getMessage());
            }
        }
        if (project.modules().isEmpty() && project.jdk() != null) {
            final String problem = jdkProblem(project.jdk(), runningJdk);
            if (problem != null) {
                problems.add(problem);
            }
        }
        return problems;
    }

    private static String jdkProblem(final JDK jdk, final int running) {
        if (jdk == null) {
            return null;
        }
        if (running < jdk.minimalVersion()) {
            return "needs Java " + jdk.minimalVersion() + " or later, this is Java " + running;
        }
        if (jdk.maximalVersion() != null && running > jdk.maximalVersion()) {
            return "supports Java up to " + jdk.maximalVersion() + ", this is Java " + running;
        }
        return null;
    }

    /**
     * The modules in the order in which they can be built: a module comes after the modules it depends on; modules that do not
     * depend on each other keep the order of the workspace. A cycle is an error that names it.
     */
    public static List<Module> order(final Project project) {
        final Map<String, Module> byName = new LinkedHashMap<>();
        for (final Module module : project.modules()) {
            byName.putIfAbsent(module.name(), module);
        }
        final List<Module> result = new ArrayList<>();
        final Set<String> done = new HashSet<>();
        final Deque<String> path = new ArrayDeque<>();
        for (final Module module : byName.values()) {
            visit(module, byName, done, path, result);
        }
        return result;
    }

    private static void visit(final Module module, final Map<String, Module> byName, final Set<String> done,
                              final Deque<String> path, final List<Module> result) {
        if (done.contains(module.name())) {
            return;
        }
        if (path.contains(module.name())) {
            final var cycle = new ArrayList<>(path);
            Collections.reverse(cycle);
            cycle.subList(0, cycle.indexOf(module.name())).clear();
            cycle.add(module.name());
            throw new ProjectException("the modules depend on each other in a cycle: " + String.join(" -> ", cycle));
        }
        path.push(module.name());
        for (final String dependency : module.moduleDependencies()) {
            final Module other = byName.get(dependency);
            if (other != null) {
                visit(other, byName, done, path, result);
            }
        }
        path.pop();
        done.add(module.name());
        result.add(module);
    }
}
