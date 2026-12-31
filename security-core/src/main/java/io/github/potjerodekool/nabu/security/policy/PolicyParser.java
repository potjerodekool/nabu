package io.github.potjerodekool.nabu.security.policy;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.io.ParsingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Reads the {@code [security]} table of a TOML file: {@code project.toml}, or a file of the organization or of the developer (in those
 * the table is the only table). An unknown key, a value of the wrong type, a literal secret and an incomplete exception are errors that
 * name the file, the key and the line, so that a typo does not silently switch a check off.
 */
public final class PolicyParser {

    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SCOPE = Pattern.compile("project|module:[A-Za-z0-9_.-]+");
    private static final Pattern ARTIFACT = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*(:[A-Za-z0-9_][A-Za-z0-9_.-]*)?");
    private static final Pattern KEY_FINGERPRINT = Pattern.compile("[0-9a-fA-F]{40}");
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");
    private static final Set<String> KEY_PIN_KEYS = Set.of("group", "fingerprint", "reason");
    private static final Set<String> SIGNATURE_EXEMPTION_KEYS = Set.of("artifact", "reason", "owner", "expires");
    private static final Set<String> EXEMPTION_KEYS = Set.of("fingerprint", "reason", "owner", "scope", "expires", "approved-by");

    private PolicyParser() {
    }

    /**
     * Reads one file.
     *
     * @param kind       the layer that the file is
     * @param file       the file
     * @param standalone true for a file that only has the policy (organization, developer): another table is an error. For {@code
     *                   project.toml} it is false and the other tables are not looked at.
     */
    public static PolicyLayer parse(final LayerKind kind, final Path file, final boolean standalone) {
        final List<String> text;
        final Config root;
        try {
            text = Files.readAllLines(file, StandardCharsets.UTF_8);
            root = Config.of(LinkedHashMap::new, TomlFormat.instance());
            new TomlParser().parse(String.join("\n", text) + "\n", root, ParsingMode.REPLACE);
        } catch (final java.nio.file.NoSuchFileException e) {
            throw new PolicyException(file, "does not exist");
        } catch (final IOException e) {
            throw new PolicyException(file, "cannot be read: " + e.getMessage());
        } catch (final com.electronwill.nightconfig.core.io.ParsingException e) {
            throw new PolicyException(file, "not valid TOML: " + e.getMessage());
        }
        if (standalone) {
            for (final var entry : root.entrySet()) {
                if (!entry.getKey().equals("security")) {
                    throw new PolicyException(file, "unknown table " + entry.getKey() + " (this file has only [security])");
                }
            }
        }
        final var lines = lineIndex(text);
        final var values = new TreeMap<String, Object>();
        final var exemptions = new ArrayList<Exemption>();
        final var exemptionLines = new HashMap<String, Integer>();
        final var signatureExemptions = new ArrayList<SignatureExemption>();
        final var keyPins = new ArrayList<KeyPin>();
        if (root.contains("security")) {
            final Object security = root.get("security");
            if (!(security instanceof Config table)) {
                throw new PolicyException(file, "security must be a table");
            }
            readTable(file, "", table, lines, values, exemptions, exemptionLines, signatureExemptions, keyPins);
        }
        final var allLines = new HashMap<String, Integer>();
        for (final var key : values.keySet()) {
            allLines.put(key, lines.getOrDefault("security." + key, 0));
        }
        allLines.putAll(exemptionLines);
        final var layer = new PolicyLayer(kind, file, values, allLines, exemptions, signatureExemptions, keyPins);
        if (standalone && !values.containsKey("format")) {
            throw new PolicyException(file, "security.format is required in this file (use format = " + Settings.FORMAT + ")");
        }
        return layer;
    }

    private static void readTable(final Path file, final String prefix, final Config table, final Map<String, Integer> lines,
                                  final Map<String, Object> values, final List<Exemption> exemptions,
                                  final Map<String, Integer> exemptionLines, final List<SignatureExemption> signatureExemptions, final List<KeyPin> keyPins) {
        for (final var entry : table.entrySet()) {
            final var key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            final Object raw = entry.getValue();
            final var line = lines.getOrDefault("security." + key, 0);
            if (key.equals("exceptions")) {
                readExemptions(file, raw, lines, exemptions, exemptionLines);
                continue;
            }
            if (key.equals("dependencies.signature-exceptions")) {
                readSignatureExemptions(file, raw, lines, signatureExemptions, exemptionLines);
                continue;
            }
            if (key.equals("dependencies.signature-keys")) {
                readKeyPins(file, raw, lines, keyPins, exemptionLines);
                continue;
            }
            final var setting = Settings.find(key);
            if (setting != null) {
                final var problem = new ArrayList<String>();
                final var value = Settings.convert(setting, raw, problem);
                if (value == null) {
                    throw new PolicyException(file, at(line) + "security." + key + " " + problem.get(0));
                }
                // a configuration file is found relative to the policy file that names it, and from then on by its absolute path
                values.put(key, setting.kind() == Settings.Kind.CONFIG_FILE
                        ? file.toAbsolutePath().normalize().getParent().resolve((String) value).normalize().toString() : value);
            } else if (raw instanceof Config nested && isTableKey(key)) {
                readTable(file, key, nested, lines, values, exemptions, exemptionLines, signatureExemptions, keyPins);
            } else {
                throw new PolicyException(file, at(line) + "unknown key security." + key + " (known: " + Settings.keys()
                        + ", credentials.<name>, [[security.exceptions]] and [[security.dependencies.signature-exceptions]] and [[security.dependencies.signature-keys]])");
            }
        }
    }

    /** The keys that are tables with keys of their own. */
    private static boolean isTableKey(final String key) {
        return key.equals("analysis") || key.equals("gates") || key.equals("vulnerability-data") || key.equals("exception-policy")
                || key.equals("dependencies") || key.equals("signing") || key.equals("tools") || key.equals("tools.config")
                || key.equals("credentials") || key.equals("remediation") || (key.startsWith("gates.") && key.indexOf('.', 6) < 0);
    }

    private static void readExemptions(final Path file, final Object raw, final Map<String, Integer> lines,
                                       final List<Exemption> exemptions, final Map<String, Integer> exemptionLines) {
        if (!(raw instanceof List<?> list)) {
            throw new PolicyException(file, at(lines.getOrDefault("security.exceptions", 0))
                    + "security.exceptions must be a list of tables, written as [[security.exceptions]]");
        }
        int index = 0;
        for (final var item : list) {
            final var line = lines.getOrDefault("security.exceptions[" + index + "]", 0);
            final var where = at(line) + "security.exceptions[" + index + "] ";
            if (!(item instanceof Config table)) {
                throw new PolicyException(file, where + "must be a table");
            }
            for (final var entry : table.entrySet()) {
                if (!EXEMPTION_KEYS.contains(entry.getKey())) {
                    throw new PolicyException(file, where + "has an unknown key " + entry.getKey() + " (allowed: "
                            + new TreeSet<>(EXEMPTION_KEYS) + ")");
                }
            }
            final var fingerprint = requiredText(file, where, table, "fingerprint");
            if (!FINGERPRINT.matcher(fingerprint).matches()) {
                throw new PolicyException(file, where + "fingerprint must be the 64 hexadecimal characters of one finding (no wildcard, no part)");
            }
            final var reason = requiredText(file, where, table, "reason");
            final var owner = requiredText(file, where, table, "owner");
            final var scope = requiredText(file, where, table, "scope");
            if (!SCOPE.matcher(scope).matches()) {
                throw new PolicyException(file, where + "scope must be \"project\" or \"module:<name>\", not \"" + scope + "\"");
            }
            final Object expiresRaw = table.get("expires");
            if (!(expiresRaw instanceof LocalDate expires)) {
                throw new PolicyException(file, where + "expires is required and must be a date (for example 2027-03-31), not " + Settings.show(expiresRaw));
            }
            final Object approved = table.get("approved-by");
            if (approved != null && (!(approved instanceof String s) || s.isBlank())) {
                throw new PolicyException(file, where + "approved-by must be a role name");
            }
            exemptions.add(new Exemption(fingerprint, reason, owner, scope, expires, (String) approved));
            exemptionLines.put("exceptions[" + index + "]", line);
            index++;
        }
    }

    private static void readKeyPins(final Path file, final Object raw, final Map<String, Integer> lines, final List<KeyPin> result,
                                    final Map<String, Integer> pinLines) {
        final var name = "security.dependencies.signature-keys";
        if (!(raw instanceof List<?> list)) {
            throw new PolicyException(file, at(lines.getOrDefault(name, 0)) + name + " must be a list of tables, written as [[" + name + "]]");
        }
        int index = 0;
        for (final var item : list) {
            final var line = lines.getOrDefault(name + "[" + index + "]", 0);
            final var where = at(line) + name + "[" + index + "] ";
            if (!(item instanceof Config table)) {
                throw new PolicyException(file, where + "must be a table");
            }
            for (final var entry : table.entrySet()) {
                if (!KEY_PIN_KEYS.contains(entry.getKey())) {
                    throw new PolicyException(file, where + "has an unknown key " + entry.getKey() + " (allowed: " + new TreeSet<>(KEY_PIN_KEYS) + ")");
                }
            }
            final var group = requiredText(file, where, table, "group");
            if (!GROUP.matcher(group).matches()) {
                throw new PolicyException(file, where + "group must be one group id (no wildcard, no artifact id), not \"" + group + "\"");
            }
            final var fingerprint = requiredText(file, where, table, "fingerprint").toLowerCase(java.util.Locale.ROOT);
            if (!KEY_FINGERPRINT.matcher(fingerprint).matches()) {
                throw new PolicyException(file, where + "fingerprint must be the full fingerprint of the primary key: 40 hexadecimal characters (not a key id, which anyone can make up)");
            }
            final Object reason = table.get("reason");
            if (reason != null && !(reason instanceof String)) {
                throw new PolicyException(file, where + "reason must be a text");
            }
            result.add(new KeyPin(group, fingerprint, (String) reason));
            pinLines.put("signature-keys[" + index + "]", line);
            index++;
        }
    }

    private static void readSignatureExemptions(final Path file, final Object raw, final Map<String, Integer> lines,
                                                final List<SignatureExemption> result, final Map<String, Integer> exemptionLines) {
        final var name = "security.dependencies.signature-exceptions";
        if (!(raw instanceof List<?> list)) {
            throw new PolicyException(file, at(lines.getOrDefault(name, 0)) + name + " must be a list of tables, written as [[" + name + "]]");
        }
        int index = 0;
        for (final var item : list) {
            final var line = lines.getOrDefault(name + "[" + index + "]", 0);
            final var where = at(line) + name + "[" + index + "] ";
            if (!(item instanceof Config table)) {
                throw new PolicyException(file, where + "must be a table");
            }
            for (final var entry : table.entrySet()) {
                if (!SIGNATURE_EXEMPTION_KEYS.contains(entry.getKey())) {
                    throw new PolicyException(file, where + "has an unknown key " + entry.getKey() + " (allowed: "
                            + new TreeSet<>(SIGNATURE_EXEMPTION_KEYS) + ")");
                }
            }
            final var artifact = requiredText(file, where, table, "artifact");
            if (!ARTIFACT.matcher(artifact).matches()) {
                throw new PolicyException(file, where + "artifact must be a group id or groupId:artifactId (no wildcard, no version), not \"" + artifact + "\"");
            }
            final var reason = requiredText(file, where, table, "reason");
            final var owner = requiredText(file, where, table, "owner");
            final Object expiresRaw = table.get("expires");
            if (!(expiresRaw instanceof LocalDate expires)) {
                throw new PolicyException(file, where + "expires is required and must be a date (for example 2027-03-31), not " + Settings.show(expiresRaw));
            }
            result.add(new SignatureExemption(artifact, reason, owner, expires));
            exemptionLines.put("signature-exceptions[" + index + "]", line);
            index++;
        }
    }

    private static String requiredText(final Path file, final String where, final Config table, final String key) {
        final Object value = table.get(key);
        if (!(value instanceof String s) || s.isBlank()) {
            throw new PolicyException(file, where + key + " is required (a text that is not empty)");
        }
        return s;
    }

    private static String at(final int line) {
        return line > 0 ? "line " + line + ": " : "";
    }

    /**
     * The line of every key and table header, as {@code table.key -> line} (1 for the first line); the n-th {@code [[x]]} is {@code x[n]}.
     * It looks at the text and not at the parsed tree, because the parser does not keep positions. It handles the forms that the
     * schema has: {@code [table]}, {@code [[table]]} and {@code key = value}.
     */
    static Map<String, Integer> lineIndex(final List<String> text) {
        final var result = new HashMap<String, Integer>();
        final var counts = new HashMap<String, Integer>();
        var prefix = "";
        for (int i = 0; i < text.size(); i++) {
            final var line = text.get(i).strip();
            if (line.startsWith("[[") && line.contains("]]")) {
                final var name = line.substring(2, line.indexOf("]]")).strip();
                final int n = counts.merge(name, 1, Integer::sum) - 1;
                prefix = name + "[" + n + "]";
                result.put(prefix, i + 1);
                result.putIfAbsent(name, i + 1);
            } else if (line.startsWith("[") && line.contains("]")) {
                prefix = line.substring(1, line.indexOf(']')).strip();
                result.putIfAbsent(prefix, i + 1);
            } else if (!line.startsWith("#")) {
                final int eq = line.indexOf('=');
                if (eq > 0) {
                    final var key = line.substring(0, eq).strip().replace("\"", "");
                    if (!key.isEmpty() && key.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.')) {
                        result.putIfAbsent(prefix.isEmpty() ? key : prefix + "." + key, i + 1);
                    }
                }
            }
        }
        return result;
    }
}
