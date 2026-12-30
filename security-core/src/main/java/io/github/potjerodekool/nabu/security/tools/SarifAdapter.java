package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.Fingerprints;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns SARIF from a tool into findings. <b>The output of a tool is untrusted input:</b> the size is limited (by the runtime and here),
 * a text that is not SARIF is an error and not an empty result, texts are shortened and cleaned of control characters, and a path of a
 * location is made relative to the project and is never absolute or outside it. The result of the tool is kept in {@code
 * originalResult}, except for secrets: a finding of a scanner for secrets would hold the secret, and the report must not.
 */
public final class SarifAdapter {

    static final int MAX_RESULTS = 20000;
    private static final int MAX_TEXT = 2000;
    private static final int MAX_ORIGINAL = 4000;

    private SarifAdapter() {
    }

    /** @throws ToolException if the text is not SARIF that can be read */
    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory category, final Path projectRoot) {
        return parse(text, tool, category, List.of(projectRoot));
    }

    /**
     * @param roots the directories that a location is made relative to, the first that contains it wins: the project, and for a tool that looks at the jars of {@code nabu.lock}
     *              the local repository, so that a jar is {@code commons-io/commons-io/2.6/commons-io-2.6.jar} and not a path that looks like a file of the project
     * @throws ToolException if the text is not SARIF that can be read
     */
    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory category, final List<Path> roots) {
        final Map<String, Object> root;
        try {
            root = JsonReader.object(JsonReader.parse(text));
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + clean(e.getMessage(), 200) + ")");
        }
        if (root == null || !(root.get("runs") instanceof List<?> runs)) {
            throw new ToolException(tool + ": the output is not SARIF (it has no runs)");
        }
        final var findings = new ArrayList<SecurityFinding>();
        int index = 0;
        for (final var run : runs) {
            if (!(run instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": the output is not SARIF (a run is not an object)");
            }
            final var runMap = JsonReader.object(run);
            final var rules = rules(runMap);
            final var bases = bases(runMap);
            if (runMap.get("results") == null) {
                continue;
            }
            if (!(runMap.get("results") instanceof List<?> results)) {
                throw new ToolException(tool + ": the output is not SARIF (results is not a list)");
            }
            for (final var item : results) {
                if (!(item instanceof Map<?, ?>)) {
                    throw new ToolException(tool + ": the output is not SARIF (a result is not an object)");
                }
                if (++index > MAX_RESULTS) {
                    throw new ToolException(tool + ": more than " + MAX_RESULTS + " results; the output is not used");
                }
                findings.add(finding(JsonReader.object(item), rules, bases, tool, category, roots, index));
            }
        }
        return findings;
    }

    private static SecurityFinding finding(final Map<String, Object> r, final Map<String, Map<String, Object>> rules,
                                           final Map<String, String> bases, final String tool,
                                           final FindingCategory category, final List<Path> roots, final int index) {
        final var ruleId = r.get("ruleId") instanceof String s && !s.isBlank() ? clean(s, 200) : "unknown";
        final var rule = rules.getOrDefault(ruleId, Map.of());
        final var message = r.get("message") instanceof Map<?, ?> m && JsonReader.object(m).get("text") instanceof String t ? clean(t, MAX_TEXT) : ruleId;
        final var short_ = rule.get("shortDescription") instanceof Map<?, ?> m && JsonReader.object(m).get("text") instanceof String t ? clean(t, 200) : null;
        final var severity = severity(r, rule, category);
        final var location = location(r, bases, roots);
        // a scanner of dependencies reports one rule (an advisory) for every package it is in: the package is in the message, and it belongs in the fingerprint,
        // so that an exception for the advisory in one package does not hide it in another
        final var fingerprint = Fingerprints.of(category, ruleId, tool, null, category == FindingCategory.VULNERABILITY ? message : null, location);
        final String original = category == FindingCategory.SECRET ? null : clean(Json.write(r), MAX_ORIGINAL);
        return new SecurityFinding(tool + "-" + index, ruleId, category, severity, Confidence.MEDIUM, short_ != null ? short_ : firstLine(message), message,
                location, null, null, tool, fingerprint, List.of(), FindingStatus.OPEN, null, original);
    }

    private static Severity severity(final Map<String, Object> result, final Map<String, Object> rule, final FindingCategory category) {
        final var number = number(result, rule);
        if (number >= 0) {
            return number >= 9.0 ? Severity.CRITICAL : number >= 7.0 ? Severity.HIGH : number >= 4.0 ? Severity.MEDIUM : number > 0 ? Severity.LOW : Severity.INFO;
        }
        // a secret that a scanner found, without a level of its own (Gitleaks gives none), is serious: HIGH, and not the MEDIUM of an unknown level
        final var level = result.get("level") instanceof String s ? s
                : rule.get("defaultConfiguration") instanceof Map<?, ?> d && JsonReader.object(d).get("level") instanceof String s ? s
                : category == FindingCategory.SECRET ? "error" : "warning";
        return switch (level) {
            case "error" -> Severity.HIGH;
            case "warning" -> Severity.MEDIUM;
            case "note" -> Severity.LOW;
            case "none" -> Severity.INFO;
            default -> Severity.MEDIUM;
        };
    }

    /** The {@code security-severity} (0 to 10) of the result or its rule, or -1. */
    private static double number(final Map<String, Object> result, final Map<String, Object> rule) {
        for (final var holder : List.of(result, rule)) {
            if (holder.get("properties") instanceof Map<?, ?> p) {
                final var v = JsonReader.object(p).get("security-severity");
                try {
                    if (v instanceof Number n) {
                        return n.doubleValue();
                    }
                    if (v instanceof String s) {
                        return Double.parseDouble(s);
                    }
                } catch (final NumberFormatException e) {
                    // a text that is not a number: the level is used
                }
            }
        }
        return -1;
    }

    private static Location location(final Map<String, Object> result, final Map<String, String> bases, final List<Path> roots) {
        if (!(result.get("locations") instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?> first)) {
            return null;
        }
        final var physical = JsonReader.object(first).get("physicalLocation");
        if (!(physical instanceof Map<?, ?> pm)) {
            return null;
        }
        final var phys = JsonReader.object(pm);
        final var artifact = phys.get("artifactLocation");
        if (!(artifact instanceof Map<?, ?> am) || !(JsonReader.object(am).get("uri") instanceof String uri)) {
            return null;
        }
        int line = 0;
        if (phys.get("region") instanceof Map<?, ?> rm && JsonReader.object(rm).get("startLine") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
            line = n.intValue();
        }
        // a path below a base that the run names (SpotBugs: the source directory); a path that is absolute already stays as it is
        final var base = JsonReader.object(am).get("uriBaseId") instanceof String id ? bases.get(id) : null;
        return new Location(relative(base == null || uri.startsWith("/") || uri.startsWith("file:") ? uri : base + uri, roots), line);
    }

    /** A path that is relative to the project with {@code /}; what is absolute is cut to the part below the project or else to its name. */
    static String relative(final String uri, final Path projectRoot) {
        return relative(uri, List.of(projectRoot));
    }

    static String relative(final String uri, final List<Path> roots) {
        var path = clean(uri, 1000).replace('\\', '/');
        if (path.startsWith("file:///")) {
            path = path.substring(7);
            if (path.length() > 2 && path.charAt(0) == '/' && path.charAt(2) == ':') {
                path = path.substring(1);
            }
        } else if (path.startsWith("file://") && path.length() > 8 && Character.isLetter(path.charAt(7)) && path.charAt(8) == ':') {
            path = path.substring(7);   // file://C:/dir: a drive letter after two slashes (Dependency-Check writes it so)
        } else if (path.startsWith("file:")) {
            path = path.substring(5);
        }
        // /C:/dir, from file:/C:/dir as Java writes it: the drive letter is where the path starts
        if (path.length() > 2 && path.charAt(0) == '/' && Character.isLetter(path.charAt(1)) && path.charAt(2) == ':') {
            path = path.substring(1);
        }
        for (final var r : roots) {
            final var root = r.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (path.regionMatches(true, 0, root + "/", 0, root.length() + 1)) {
                path = path.substring(root.length() + 1);
                break;
            }
        }
        final var parts = new ArrayList<String>();
        for (final var part : path.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.contains(":")) {
                continue;
            }
            if (part.equals("..")) {
                if (!parts.isEmpty()) {
                    parts.remove(parts.size() - 1);
                }
                continue;
            }
            parts.add(part);
        }
        return parts.isEmpty() ? "unknown" : String.join("/", parts);
    }

    private static Map<String, String> bases(final Map<String, Object> run) {
        final var result = new java.util.HashMap<String, String>();
        if (run.get("originalUriBaseIds") instanceof Map<?, ?> ids) {
            JsonReader.object(ids).forEach((id, value) -> {
                if (value instanceof Map<?, ?> m && JsonReader.object(m).get("uri") instanceof String uri) {
                    final var directory = directory(uri);
                    result.put(id, directory.endsWith("/") ? directory : directory + "/");
                }
            });
        }
        return result;
    }

    /** The path of a {@code file:} URI, with what is escaped in it (a space) as it is on disk; anything else unchanged. */
    private static String directory(final String uri) {
        if (!uri.startsWith("file:")) {
            return uri;
        }
        try {
            final var path = java.net.URI.create(uri).getPath();
            return path == null ? uri : path;
        } catch (final IllegalArgumentException e) {
            return uri;
        }
    }

    private static Map<String, Map<String, Object>> rules(final Map<String, Object> run) {
        final var result = new java.util.HashMap<String, Map<String, Object>>();
        if (run.get("tool") instanceof Map<?, ?> t && JsonReader.object(t).get("driver") instanceof Map<?, ?> d
                && JsonReader.object(d).get("rules") instanceof List<?> rules) {
            for (final var rule : rules) {
                if (rule instanceof Map<?, ?> m && JsonReader.object(m).get("id") instanceof String id) {
                    result.put(clean(id, 200), JsonReader.object(m));
                }
            }
        }
        return result;
    }

    private static String firstLine(final String text) {
        final var i = text.indexOf('\n');
        final var line = i < 0 ? text : text.substring(0, i);
        return line.length() > 200 ? line.substring(0, 200) : line;
    }

    /** Without control characters (a tool could write escape sequences to a terminal) and not longer than {@code max}. */
    static String clean(final String text, final int max) {
        if (text == null) {
            return "";
        }
        final var out = new StringBuilder();
        for (int i = 0; i < text.length() && out.length() < max; i++) {
            final var c = text.charAt(i);
            out.append(c == '\n' || c == '\t' || c >= ' ' && c != 0x7f ? c : ' ');
        }
        return out.toString();
    }
}
