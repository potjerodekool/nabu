package io.github.potjerodekool.nabu.security.code;

import io.github.potjerodekool.nabu.security.AnalysisCapabilities;
import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.AnalysisProvider;
import io.github.potjerodekool.nabu.security.AnalysisResult;
import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.Fingerprints;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import org.objectweb.asm.tree.analysis.AnalyzerException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Nabu's own analysis of the classes of one module. */
public final class CodeAnalysis implements AnalysisProvider {

    public static final String ID = "nabu.code";

    private final Path classes;
    private final List<Path> sourceRoots;
    private int methods;

    /**
     * @param classes     the directory with the compiled classes of the module
     * @param sourceRoots where their sources are, to name the file of a finding
     */
    public CodeAnalysis(final Path classes, final List<Path> sourceRoots) {
        this.classes = classes;
        this.sourceRoots = List.copyOf(sourceRoots);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public AnalysisCapabilities capabilities() {
        return new AnalysisCapabilities(Set.of(), Set.of("class"), Set.of(GatePhase.BUILD, GatePhase.RELEASE), Set.of(), Set.of(), true);
    }

    /** What was looked at, to be said with the result: a pass says no more than this. */
    public String note() {
        return "code analysis: rule " + SqlInjection.RULE + ", " + methods + " method" + (methods == 1 ? "" : "s")
                + "; input that goes through another method is not followed";
    }

    @Override
    public AnalysisResult analyze(final AnalysisContext context) {
        final var read = ClassFiles.read(classes);
        final var incomplete = new ArrayList<>(read.incomplete());
        final var findings = new ArrayList<SecurityFinding>();
        methods = 0;
        for (final var type : read.classes()) {
            for (final var method : type.methods()) {
                try {
                    SqlInjection.analyze(method).forEach(flow -> findings.add(finding(context.projectRoot(), flow)));
                    methods++;
                } catch (final AnalyzerException | RuntimeException e) {
                    incomplete.add(type.name() + "." + method.name() + " cannot be analysed: " + e.getMessage());
                }
            }
        }
        return new AnalysisResult(findings, incomplete);
    }

    private SecurityFinding finding(final Path project, final SqlInjection.Flow flow) {
        final var method = flow.method();
        final var type = method.owner();
        final var location = new Location(path(project, type), method.line(flow.instruction()));
        // not the line: an exception survives an edit above it
        final var fingerprint = Fingerprints.of(FindingCategory.CODE, SqlInjection.RULE, ID, null,
                type.name() + "#" + method.name() + method.descriptor() + " " + flow.sink() + " " + flow.occurrence(), location);
        final var sink = flow.sink().substring(0, flow.sink().indexOf('('));
        return new SecurityFinding(ID + ":" + fingerprint.substring(0, 16), SqlInjection.RULE, FindingCategory.CODE, Severity.HIGH, Confidence.MEDIUM,
                "SQL built from request input", "In " + type.name() + "." + method.name() + " the query of " + sink + " is built from "
                + String.join(" and ", flow.sources().stream().sorted().toList()) + ".", location, null, null, ID, fingerprint,
                List.of("https://cwe.mitre.org/data/definitions/89.html"), FindingStatus.OPEN,
                "Use a query with parameters and pass the input as a parameter.", null);
    }

    /** The source file relative to the project, or what the class file says of it. */
    private String path(final Path project, final AnalyzedClass type) {
        final var source = type.sourcePath();
        if (source == null) {
            return type.name();
        }
        for (final var root : sourceRoots) {
            final var file = root.resolve(source).toAbsolutePath().normalize();
            if (Files.isRegularFile(file) && file.startsWith(project.toAbsolutePath().normalize())) {
                return project.toAbsolutePath().normalize().relativize(file).toString().replace('\\', '/');
            }
        }
        return source;
    }
}
