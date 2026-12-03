package io.github.potjerodekool.nabu.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Which tests {@code nabu test} runs.
 *
 * @param tests       patterns for test classes, {@code Name}, {@code pkg.Name} or with {@code *}, optionally followed by
 *                    {@code #method}; a pattern without a dot also matches the simple name. Empty: every test class
 * @param includeTags JUnit tag expressions a test must have (one of them)
 * @param excludeTags tag expressions a test must not have
 */
public record TestSelection(List<String> tests, List<String> includeTags, List<String> excludeTags) {

    public static final TestSelection ALL = new TestSelection(List.of(), List.of(), List.of());

    public TestSelection {
        tests = List.copyOf(tests);
        includeTags = List.copyOf(includeTags);
        excludeTags = List.copyOf(excludeTags);
    }

    /**
     * The arguments for the console launcher that select the tests: classes and methods that were asked for, found in the directory with
     * the compiled tests, or scanning that directory when no pattern was given. Then the tag filters.
     *
     * @throws BuildException when a pattern matches no test class
     */
    List<String> arguments(final Path testClasses) {
        final List<String> arguments = new ArrayList<>();
        if (tests.isEmpty()) {
            arguments.add("--scan-classpath=" + testClasses);
        } else {
            final List<String> classes = classNames(testClasses);
            for (final String test : tests) {
                final int hash = test.indexOf('#');
                final String classPattern = hash < 0 ? test : test.substring(0, hash);
                final String method = hash < 0 ? null : test.substring(hash + 1);
                if (classPattern.isEmpty() || (method != null && method.isEmpty())) {
                    throw new BuildException("--tests " + test + ": expected Class, pkg.Class, a pattern with *, or Class#method");
                }
                final Pattern regex = regex(classPattern);
                final List<String> matching = classes.stream().filter(c -> regex.matcher(c).matches()).toList();
                if (matching.isEmpty()) {
                    throw new BuildException("--tests " + test + ": no test class matches (classes: "
                            + (classes.size() > 10 ? String.join(", ", classes.subList(0, 10)) + ", ..." : String.join(", ", classes)) + ")");
                }
                for (final String c : matching) {
                    arguments.add(method == null ? "--select-class=" + c : "--select-method=" + c + "#" + method);
                }
            }
        }
        includeTags.forEach(t -> arguments.add("--include-tag=" + t));
        excludeTags.forEach(t -> arguments.add("--exclude-tag=" + t));
        return arguments;
    }

    static Pattern regex(final String glob) {
        final StringBuilder text = new StringBuilder();
        for (final String part : glob.split("\\*", -1)) {
            if (!text.isEmpty() || glob.startsWith("*")) {
                text.append(".*");
            }
            text.append(Pattern.quote(part));
        }
        // a name without a package also matches the simple name
        return Pattern.compile(glob.contains(".") ? text.toString() : "(.*[.])?" + text);
    }

    /** The top-level classes of the compiled tests, as binary names ({@code pkg.Name}). */
    private static List<String> classNames(final Path testClasses) {
        try (Stream<Path> files = Files.walk(testClasses)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".class") && !f.getFileName().toString().contains("$"))
                    .map(f -> testClasses.relativize(f).toString().replace('\\', '/'))
                    .map(f -> f.substring(0, f.length() - ".class".length()).replace('/', '.'))
                    .filter(c -> !c.equals("module-info"))
                    .sorted()
                    .toList();
        } catch (final IOException e) {
            throw new BuildException("cannot read " + testClasses + ": " + e.getMessage(), e);
        }
    }
}
