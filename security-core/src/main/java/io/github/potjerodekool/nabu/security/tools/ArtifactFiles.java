package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.nabu.security.supply.Signatures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The files that {@code {artifacts}} in the command of a tool stands for: the jars (and other files) that {@code nabu.lock} of the project names, found in the local repository
 * ({@code ~/.nabu/repository}, the layout of Maven). It is strict, never a guess:
 * <ul>
 *   <li>a file that is not in the repository makes the run INCOMPLETE (a tool that looks at fewer jars than the lock has is not a pass);</li>
 *   <li>a file whose SHA-256 is not the one of the lock makes it INCOMPLETE too (the lock is what was built and checked);</li>
 *   <li>a link is not followed, more than {@link #MAX_FILES} files is an error and not a silent cut;</li>
 *   <li>every scope counts (a test dependency is looked at too), every module of the lock, each file once, sorted by path.</li>
 * </ul>
 * No {@code nabu.lock} or a lock without artifacts: an empty list, and the tool is not started.
 */
public final class ArtifactFiles {

    public static final int MAX_FILES = 5000;

    /**
     * The other placeholder: one argument, a directory that holds (copies of) the files. A tool whose command line would be too long with one argument per
     * file takes this one: a Windows batch file is limited to 8191 characters, which is some tens of jars.
     */
    public static final String DIRECTORY = "{artifacts-dir}";

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{artifacts(?::(-[A-Za-z0-9-]{1,40}))?}");

    private ArtifactFiles() {
    }

    /**
     * Whether an argument of a command is the placeholder: {@code null} if it is not, an empty string for {@code {artifacts}} (the files, one argument each) and the flag for
     * {@code {artifacts:--scan}} (each file preceded by that flag: a tool that takes one file per option, as Dependency-Check does with {@code --scan}).
     */
    public static String flagOf(final String argument) {
        final var m = PLACEHOLDER.matcher(argument);
        return m.matches() ? (m.group(1) == null ? "" : m.group(1)) : null;
    }

    /**
     * Copies the files into {@code directory}, each at its path relative to the repository, so that a finding names it as it would in the repository. Copies,
     * not links: a tool must not be able to change the repository through them.
     */
    public static void stage(final List<Path> files, final Path repository, final Path directory) throws IOException {
        final var repo = repository.toAbsolutePath().normalize();
        for (final var file : files) {
            final var target = directory.resolve(repo.relativize(file).toString());
            Files.createDirectories(target.getParent());
            Files.copy(file, target);
        }
    }

    /** The local repository of the user: {@code ~/.nabu/repository}. */
    public static Path defaultRepository() {
        return Path.of(System.getProperty("user.home"), ".nabu", "repository");
    }

    public static List<Path> find(final Path projectRoot, final Path repository, final String tool) throws IOException {
        final var lock = projectRoot.resolve("nabu.lock");
        if (!Files.isRegularFile(lock)) {
            return List.of();
        }
        final var repo = repository.toAbsolutePath().normalize();
        final var found = new TreeSet<Path>();
        final var problems = new ArrayList<String>();
        try {
            for (final var module : LockReader.read(lock)) {
                for (final var a : module.artifacts()) {
                    final var name = a.artifactId() + "-" + a.version() + (a.classifier() == null ? "" : "-" + a.classifier()) + "." + a.extension();
                    final var file = repo.resolve(a.groupId().replace('.', '/')).resolve(a.artifactId()).resolve(a.version()).resolve(name).normalize();
                    if (!file.startsWith(repo) || a.groupId().contains("..") || a.artifactId().contains("..") || a.version().contains("..")) {
                        throw new ToolException(tool + ": " + a.groupId() + ":" + a.artifactId() + ":" + a.version() + " of nabu.lock names a path outside the repository");
                    }
                    if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                        problems.add(a.groupId() + ":" + a.artifactId() + ":" + a.version() + " is not in " + repo);
                    } else if (!Signatures.sha256(file).equals(a.sha256())) {
                        problems.add(a.groupId() + ":" + a.artifactId() + ":" + a.version() + " in " + repo + " is not the file of nabu.lock (other SHA-256)");
                    } else {
                        found.add(file);
                    }
                }
            }
        } catch (final SbomException e) {
            throw new ToolException(tool + ": " + e.getMessage());
        }
        if (!problems.isEmpty()) {
            throw new ToolException(tool + ": " + problems.size() + " of the files of nabu.lock cannot be given to it; the first: " + problems.get(0));
        }
        if (found.size() > MAX_FILES) {
            throw new ToolException(tool + ": nabu.lock has more than " + MAX_FILES + " files; none are given to it");
        }
        return List.copyOf(found);
    }
}
