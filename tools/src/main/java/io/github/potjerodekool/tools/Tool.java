package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.JDK;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.Project;

import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

public class Tool {

    public Set<JDK> findJdkRange(final Project project) {
        final var allJdks = new HashSet<JDK>();

        if (project.jdk() != null)  {
            allJdks.add(project.jdk());
        }

        project.modules().stream()
                .map(Module::jdk)
                .filter(Objects::nonNull)
                .forEach(allJdks::add);

        return allJdks;
    }

    /** Reads the project file (default project.toml) and reports what is wrong with it; exit code 1 when something is. */
    public static void main(final String[] args) {
        final var path = Paths.get(args.length > 0 ? args[0] : "project.toml");
        try {
            final var project = Parser.parseProject(path);
            final var problems = Checks.check(project, Runtime.version().feature());
            problems.forEach(problem -> System.err.println(path + ": " + problem));
            if (!problems.isEmpty()) {
                System.exit(1);
            }
            System.out.println(path + ": " + project.modules().size() + " modules, build order: "
                    + Checks.order(project).stream().map(Module::name).toList());
        } catch (final ProjectException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }
}
