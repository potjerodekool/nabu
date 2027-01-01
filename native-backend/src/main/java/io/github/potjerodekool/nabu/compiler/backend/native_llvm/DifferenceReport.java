package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.ClosureInfo;
import io.github.potjerodekool.nabu.backend.ir.optimize.RuntimeSymbols;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Says at build time where the executable will fail or differ from the JVM: each case with a code, the reason, what to
 * do instead and who calls it, from the program down. Methods that are only reached through dispatch, and those the C
 * runtime provides, are left out.
 */
final class DifferenceReport {

    enum Code {
        NABU_N001("native method without an implementation: calling it stops the program",
                "avoid the API, or report it: the runtime (jcl_lite.c) can provide it"),
        NABU_N002("MethodHandle or VarHandle invocation that was not rewritten: calling it stops the program",
                "call the method or access the field directly, or through reflection"),
        NABU_N003("method the build has no code for: calling it stops the program",
                "add its library to the class path, or check --exclude; for a method of the JDK, report it"),
        NABU_N004("not supported in a native executable: throws UnsupportedOperationException",
                "do not use this API in a native executable"),
        NABU_N005("no implementation, for a reason the build does not know: calling it stops the program",
                "report it"),
        NABU_N006("static field of a class outside the compiled closure: keeps its default value (0 or null)",
                "make the program use the class, or add it to the reflection configuration");

        private final String description;
        private final String advice;

        Code(final String description, final String advice) {
            this.description = description;
            this.advice = advice;
        }

        String id() {
            return name().replace('_', '-');
        }
    }

    /** The most callers that are listed of one method: the start at the program and the end at the method. */
    private static final int PATH_START = 8;
    private static final int PATH_END = 6;

    record Finding(Code code, String subject, List<String> path) {
    }

    private DifferenceReport() {
    }

    static List<Finding> findings(final List<String> unresolved, final List<String> defaultStaticFields) {
        final Set<String> runtime = RuntimeSymbols.load();
        runtime.addAll(RuntimeSymbols.definedThroughMacros());
        final List<Finding> findings = new ArrayList<>();
        for (final String symbol : unresolved) {
            if (runtime.contains(symbol)) {
                continue;
            }
            final ClosureInfo.Method method = ClosureInfo.find(symbol);
            if (method == null) {
                findings.add(new Finding(Code.NABU_N005, symbol, List.of()));
                continue;
            }
            final Code code = switch (method.kind()) {
                case NATIVE -> Code.NABU_N001;
                case POLYMORPHIC -> Code.NABU_N002;
                case MISSING -> Code.NABU_N003;
                case BODY -> Code.NABU_N005;
                // Dispatch goes to a subclass; an unsupported method has a body and is added below; a method of a
                // class that is not on the class path throws NoClassDefFoundError, as on the JVM.
                case ABSTRACT, UNSUPPORTED, ABSENT -> null;
            };
            if (code != null) {
                findings.add(new Finding(code, symbol, ClosureInfo.path(method.node())));
            }
        }
        for (final ClosureInfo.Method method : ClosureInfo.methods(ClosureInfo.Kind.UNSUPPORTED)) {
            findings.add(new Finding(Code.NABU_N004, readable(method.node()), ClosureInfo.path(method.node())));
        }
        for (final String field : defaultStaticFields) {
            findings.add(new Finding(Code.NABU_N006, field, List.of()));
        }
        return findings;
    }

    static List<String> lines(final List<Finding> findings) {
        final List<String> lines = new ArrayList<>();
        for (final Code code : Code.values()) {
            final List<Finding> ofCode = findings.stream().filter(f -> f.code() == code)
                    .sorted(Comparator.comparing(Finding::subject)).toList();
            if (ofCode.isEmpty()) {
                continue;
            }
            lines.add("# " + code.id() + " (" + ofCode.size() + ") " + code.description);
            lines.add("# instead: " + code.advice);
            final Map<String, List<Finding>> ofClass = ofCode.stream()
                    .collect(Collectors.groupingBy(DifferenceReport::owner, TreeMap::new, Collectors.toList()));
            ofClass.forEach((owner, members) -> addClass(lines, owner, members));
        }
        return lines;
    }

    /**
     * The places of one class below each other, with the callers of one of them: the shortest, as a report that
     * repeats a path for each method of a class is too long to read. That one comes first.
     */
    private static void addClass(final List<String> lines, final String owner, final List<Finding> members) {
        final Finding shown = members.stream().filter(member -> !member.path().isEmpty())
                .min(Comparator.comparingInt(member -> callers(member.path()).size()))
                .orElse(members.getFirst());
        if (members.size() > 1) {
            lines.add("# " + owner + " (" + members.size() + ")"
                    + (shown.path().isEmpty() ? "" : ", with the callers of the first"));
        }
        lines.add(shown.subject());
        addCallers(lines, callers(shown.path()));
        for (final Finding member : members) {
            if (member != shown) {
                lines.add(member.subject());
            }
        }
        // a blank line, so a class with one place does not look like part of the one before
        lines.add("");
    }

    private static void addCallers(final List<String> lines, final List<String> path) {
        for (int i = 0; i < path.size(); i++) {
            if (path.size() > PATH_START + PATH_END && i == PATH_START) {
                lines.add("    ... " + (path.size() - PATH_START - PATH_END) + " more");
                i = path.size() - PATH_END;
            }
            lines.add("    " + (i == 0 ? "from " : "  -> ") + path.get(i));
        }
    }

    /**
     * The class of a place. From the method itself when the closure knows it; else from the subject, which is
     * {@code pkg.Owner_member}: a member may have underscores of its own, so the first one after the package counts.
     */
    private static String owner(final Finding finding) {
        if (!finding.path().isEmpty()) {
            final String method = readable(finding.path().getLast());
            return method.substring(0, Math.max(0, method.lastIndexOf('.')));
        }
        final String subject = finding.subject();
        final int member = subject.indexOf('_', subject.lastIndexOf('.') + 1);
        return member < 0 ? subject : subject.substring(0, member);
    }

    /**
     * The path without the descriptors, overloads of one name once. A root of the closure that stands for the main
     * class or the reflection configuration is named as such.
     */
    private static List<String> callers(final List<String> nodes) {
        final List<String> callers = new ArrayList<>();
        for (final String node : nodes) {
            final String name = "reflection config".equals(node) ? "a root of the build" : readable(node);
            if (callers.isEmpty() || !callers.getLast().equals(name)) {
                callers.add(name);
            }
        }
        return callers;
    }

    /** {@code java/lang/Object.toString()Ljava/lang/String;} as {@code java.lang.Object.toString}. */
    private static String readable(final String node) {
        final int parameters = node.indexOf('(');
        return (parameters < 0 ? node : node.substring(0, parameters)).replace('/', '.');
    }

    /** Writes the report and prints one line; nothing when there is nothing to say. */
    static void report(final Path file, final List<String> unresolved, final List<String> defaultStaticFields) {
        final List<Finding> findings = findings(unresolved, defaultStaticFields);
        if (findings.isEmpty()) {
            return;
        }
        try {
            Files.write(file, lines(findings));
            System.err.println("[nabu/LLVM] " + findings.size() + " places where the executable can fail or differ from"
                    + " the JVM, with their callers: " + file);
        } catch (final IOException e) {
            System.err.println("[nabu/LLVM] could not write " + file + ": " + e.getMessage());
        }
    }
}
