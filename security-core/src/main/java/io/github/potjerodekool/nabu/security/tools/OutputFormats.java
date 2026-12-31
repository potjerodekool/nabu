package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.SecurityFinding;

import java.nio.file.Path;
import java.util.List;

/**
 * The formats of the output of a tool that Nabu can read ({@code output-format} in the catalog): {@code sarif} (SARIF 2.1), {@code nabu-findings} (the
 * format of {@link NabuFindingsAdapter}, for a tool or a wrapper that is made for Nabu) {@code semgrep-json} (the JSON of {@code semgrep --json}) {@code trivy-json} (the JSON of {@code trivy --format json}) and {@code hadolint-json} (the JSON of {@code hadolint --format json}). Every
 * adapter treats the output as untrusted input and throws a {@link ToolException} for what it cannot read, which makes a run INCOMPLETE and never a pass.
 */
public final class OutputFormats {

    /** The format of a tool that reports no findings (Syft, Cosign): it is installed, checked and pinned, and no analysis runs it. */
    public static final String NONE = "none";

    public static final List<String> NAMES = List.of("sarif", "nabu-findings", "semgrep-json", "trivy-json", "hadolint-json", "checksec-json", NONE);

    private OutputFormats() {
    }

    /** As {@link #parse(String, String, String, FindingCategory, Path, List)}, with the formats that plugins read; a built in one goes first. */
    static List<SecurityFinding> parse(final String format, final String text, final String tool, final FindingCategory category, final Path projectRoot,
                                       final List<Path> extraRoots, final SecurityPlugins plugins) {
        if (format == null || known(format) || plugins == null) {
            return parse(format, text, tool, category, projectRoot, extraRoots);
        }
        final var adapter = plugins.format(format);
        if (adapter == null) {
            return parse(format, text, tool, category, projectRoot, extraRoots);
        }
        try {
            final var findings = adapter.parse(text, tool, category.name().toLowerCase(java.util.Locale.ROOT), projectRoot);
            return List.copyOf(findings);
        } catch (final RuntimeException | LinkageError e) {
            throw new ToolException(tool + ": the plugin that reads " + format + " failed: " + SarifAdapter.clean(String.valueOf(e.getMessage()), 300));
        }
    }

    public static boolean known(final String format) {
        return NAMES.contains(format);
    }

    /** The extension of the file that a tool is asked to write. */
    public static String extension(final String format) {
        return format.equals("sarif") ? "sarif" : "json";
    }

    /** @param extraRoots more directories that a SARIF location is made relative to after the project (the local repository for a tool that reads the jars of the lock); other formats name files of the project */
    public static List<SecurityFinding> parse(final String format, final String text, final String tool, final FindingCategory category, final Path projectRoot,
                                              final List<Path> extraRoots) {
        if (format.equals("sarif") && !extraRoots.isEmpty()) {
            final var roots = new java.util.ArrayList<Path>();
            roots.add(projectRoot);
            roots.addAll(extraRoots);
            return SarifAdapter.parse(text, tool, category, roots);
        }
        return parse(format, text, tool, category, projectRoot);
    }

    public static List<SecurityFinding> parse(final String format, final String text, final String tool, final FindingCategory category, final Path projectRoot) {
        return switch (format == null ? "sarif" : format) {
            case "sarif" -> SarifAdapter.parse(text, tool, category, projectRoot);
            case "nabu-findings" -> NabuFindingsAdapter.parse(text, tool, category, projectRoot);
            case "semgrep-json" -> SemgrepJsonAdapter.parse(text, tool, category, projectRoot);
            case "trivy-json" -> TrivyJsonAdapter.parse(text, tool, category, projectRoot);
            case "hadolint-json" -> HadolintJsonAdapter.parse(text, tool, category, projectRoot);
            case "checksec-json" -> ChecksecJsonAdapter.parse(text, tool, projectRoot);
            default -> throw new ToolException(tool + ": the output format " + format + " is not one that Nabu reads (" + String.join(", ", NAMES) + ")");
        };
    }
}
