package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The files of a project that {@code {files}} in the command of a tool stands for: the regular files whose <b>name</b> matches one of the patterns of {@code file-types} ({@code Dockerfile},
 * {@code Dockerfile.*}, {@code *.dockerfile}; {@code *} is any run of characters, nothing else is special, a pattern never has a directory in it). The search is strict about what it does not
 * do: <b>a symbolic link is never followed</b> (a link to a file or a directory is not a file of the project, so a link cannot make a tool read outside the project), the directory {@code .git}
 * is not searched, and more than {@link #MAX_FILES} files, or a directory tree deeper than {@link #MAX_DEPTH}, is an error (the run is INCOMPLETE) and never a silent cut. The paths are
 * absolute and sorted, so that a run is the same every time.
 */
public final class ProjectFiles {

    public static final int MAX_FILES = 200;
    public static final int MAX_DEPTH = 40;

    private ProjectFiles() {
    }

    public static List<Path> find(final Path root, final List<String> patterns, final String tool) throws IOException {
        final var base = root.toAbsolutePath().normalize();
        final var matchers = patterns.stream().map(ProjectFiles::compile).toList();
        final var found = new ArrayList<Path>();
        Files.walkFileTree(base, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || !dir.equals(base) && dir.getFileName().toString().equals(".git")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (base.relativize(dir).getNameCount() > MAX_DEPTH) {
                    throw new ToolException(tool + ": the project has directories deeper than " + MAX_DEPTH + "; the files for it are not searched");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !attrs.isSymbolicLink()) {
                    final var name = file.getFileName().toString();
                    if (matchers.stream().anyMatch(m -> m.matcher(name).matches())) {
                        if (found.size() >= MAX_FILES) {
                            throw new ToolException(tool + ": the project has more than " + MAX_FILES + " files that it should look at; none are given to it");
                        }
                        found.add(file.toAbsolutePath().normalize());
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(final Path file, final IOException e) throws IOException {
                throw e;
            }
        });
        found.sort(null);
        return found;
    }

    private static Pattern compile(final String pattern) {
        final var regex = new StringBuilder();
        for (final var part : pattern.split("\\*", -1)) {
            if (regex.length() > 0) {
                regex.append(".*");
            }
            regex.append(Pattern.quote(part));
        }
        return Pattern.compile(regex.toString());
    }
}
