package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The schema of {@code [security]}: which keys exist, what type a value has, what the default is, and when a value is not weaker than
 * another (the rule that a lower layer may not relax a higher one). Keys are written here without the {@code security.} prefix.
 */
final class Settings {

    /** The version of the format that this code reads and writes. */
    static final int FORMAT = 1;

    enum Kind { FORMAT, BOOLEAN, PROFILE, SEVERITIES, DAYS, ROLES, NAMES, TOOLS, REVOCATIONS, KEY_FINGERPRINTS, FINGERPRINT, HTTPS_URL, CONFIG_FILE, CREDENTIAL, SIGNATURE_MODE, TEXT, HARDENING, AUTO_REMEDIATION }

    record Setting(String key, Kind kind, Object defaultValue) {
    }

    /** The hardening properties of an executable that a policy can require. */
    private static final List<String> HARDENING = List.of("pie", "relro", "nx", "canary", "no-rpath");

    private static final Pattern CONFIG_TOOL = Pattern.compile("[a-z0-9][a-z0-9_-]*");
    private static final Pattern CREDENTIAL_NAME = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern CREDENTIAL_REFERENCE = Pattern.compile("(env|keychain):[A-Za-z0-9_./-]+");

    private static final Map<String, Setting> FIXED = new LinkedHashMap<>();

    static {
        add("format", Kind.FORMAT, FORMAT);
        add("profile", Kind.PROFILE, Profile.STANDARD);
        add("sbom.supplier", Kind.TEXT, null);
        add("analysis.sast", Kind.BOOLEAN, false);
        add("analysis.secrets", Kind.BOOLEAN, true);
        add("analysis.dependency-scan", Kind.BOOLEAN, true);
        add("analysis.license-scan", Kind.BOOLEAN, false);
        add("analysis.sbom", Kind.BOOLEAN, true);
        for (final var phase : GatePhase.values()) {
            final var name = phase.name().toLowerCase(Locale.ROOT);
            add("gates." + name + ".block-on", Kind.SEVERITIES,
                    phase == GatePhase.DEVELOPMENT ? Set.of(Severity.CRITICAL) : Set.of(Severity.CRITICAL, Severity.HIGH));
            add("gates." + name + ".mandatory", Kind.BOOLEAN, phase != GatePhase.DEVELOPMENT);
            add("gates." + name + ".block-exploited", Kind.BOOLEAN, false);
        }
        add("gates.build.full", Kind.BOOLEAN, false);
        add("tools.sast", Kind.TOOLS, Set.of());
        add("tools.secrets", Kind.TOOLS, Set.of());
        add("tools.dependency-scan", Kind.TOOLS, Set.of());
        add("tools.license-scan", Kind.TOOLS, Set.of());
        add("tools.manifests", Kind.TOOLS, Set.of());
        add("tools.offline", Kind.BOOLEAN, true);
        add("tools.resolve-transitive", Kind.BOOLEAN, true);
        add("tools.require-pinned", Kind.BOOLEAN, false);
        add("tools.require-signed-config", Kind.BOOLEAN, false);
        add("tools.publisher-keys", Kind.NAMES, Set.of());
        add("tools.adapter-keys", Kind.NAMES, Set.of());
        add("tools.revocation-max-age-days", Kind.DAYS, 30);
        add("gates.deployment.require-signature", Kind.BOOLEAN, true);
        add("gates.deployment.require-sbom", Kind.BOOLEAN, true);
        add("gates.deployment.require-provenance", Kind.BOOLEAN, false);
        add("gates.deployment.require-image-digest", Kind.BOOLEAN, true);
        add("gates.release.require-sbom", Kind.BOOLEAN, true);
        add("gates.release.require-signature", Kind.BOOLEAN, false);
        add("gates.release.require-provenance", Kind.BOOLEAN, false);
        add("gates.release.require-reproducible", Kind.BOOLEAN, false);
        add("gates.release.require-reproducible-native", Kind.BOOLEAN, false);
        add("gates.release.require-hardening", Kind.HARDENING, Set.of());
        add("dependencies.allowed-repositories", Kind.NAMES, Set.of());
        add("dependencies.require-signature", Kind.SIGNATURE_MODE, SignatureMode.OFF);
        add("remediation.auto", Kind.AUTO_REMEDIATION, "none");
        add("dependencies.keyring", Kind.CONFIG_FILE, null);
        add("dependencies.key-max-age-days", Kind.DAYS, 30);
        add("dependencies.revoked-keys", Kind.KEY_FINGERPRINTS, Set.of());
        add("dependencies.revoked-keys-file", Kind.CONFIG_FILE, null);
        add("dependencies.revoked-keys-url", Kind.HTTPS_URL, null);
        add("dependencies.revoked-keys-signer", Kind.FINGERPRINT, null);
        add("dependencies.revoked-keys-max-age-days", Kind.DAYS, 7);
        add("signing.trusted-keys", Kind.NAMES, Set.of());
        add("signing.revoked-keys", Kind.REVOCATIONS, Set.of());
        add("vulnerability-data.max-age-days", Kind.DAYS, 7);
        add("exception-policy.max-days", Kind.DAYS, 90);
        add("exception-policy.approver-roles", Kind.ROLES, Set.of());
    }

    private Settings() {
    }

    private static void add(final String key, final Kind kind, final Object defaultValue) {
        FIXED.put(key, new Setting(key, kind, defaultValue));
    }

    /** The setting of this key, or null if there is none. A credential has a name of its own: {@code credentials.<name>}. */
    static Setting find(final String key) {
        final var fixed = FIXED.get(key);
        if (fixed != null) {
            return fixed;
        }
        if (key.startsWith("tools.config.") && CONFIG_TOOL.matcher(key.substring("tools.config.".length())).matches()) {
            return new Setting(key, Kind.CONFIG_FILE, null);
        }
        if (key.startsWith("credentials.") && CREDENTIAL_NAME.matcher(key.substring("credentials.".length())).matches()) {
            return new Setting(key, Kind.CREDENTIAL, null);
        }
        return null;
    }

    static Map<String, Object> defaults() {
        final var result = new LinkedHashMap<String, Object>();
        for (final var setting : FIXED.values()) {
            result.put(setting.key(), setting.defaultValue());
        }
        return result;
    }

    static Set<String> keys() {
        return new TreeSet<>(FIXED.keySet());
    }

    /** Reads a value of the TOML file as the type of the setting; returns null and fills {@code problem} if it does not fit. */
    static Object convert(final Setting setting, final Object raw, final List<String> problem) {
        switch (setting.kind()) {
            case FORMAT -> {
                if (raw instanceof Number n && n.intValue() == FORMAT && n.doubleValue() == FORMAT) {
                    return FORMAT;
                }
                problem.add("must be " + FORMAT + " (this version of Nabu reads format " + FORMAT + " only), not " + show(raw));
                return null;
            }
            case BOOLEAN -> {
                if (raw instanceof Boolean) {
                    return raw;
                }
                problem.add("must be true or false, not " + show(raw));
                return null;
            }
            case PROFILE -> {
                final var profile = raw instanceof String s ? Profile.parse(s) : null;
                if (profile == null) {
                    problem.add("must be one of basic, standard, strict, not " + show(raw));
                }
                return profile;
            }
            case SEVERITIES -> {
                if (!(raw instanceof List<?> list)) {
                    problem.add("must be a list of severities (" + allSeverities() + "), not " + show(raw));
                    return null;
                }
                final var severities = new TreeSet<Severity>();
                for (final var item : list) {
                    final var severity = item instanceof String s ? severity(s) : null;
                    if (severity == null) {
                        problem.add("has " + show(item) + ", which is not a severity (" + allSeverities() + ")");
                        return null;
                    }
                    severities.add(severity);
                }
                return Set.copyOf(severities);
            }
            case DAYS -> {
                if (raw instanceof Number n && n.longValue() >= 1 && n.longValue() <= 36500 && n.doubleValue() == n.longValue()) {
                    return n.intValue();
                }
                problem.add("must be a number of days from 1 to 36500, not " + show(raw));
                return null;
            }
            case ROLES, NAMES, TOOLS, REVOCATIONS -> {
                final var what = setting.kind() == Kind.ROLES ? "role name" : setting.kind() == Kind.TOOLS ? "tool id" : setting.kind() == Kind.REVOCATIONS ? "key or key id" : "text";
                if (!(raw instanceof List<?> list)) {
                    problem.add("must be a list of " + what + "s, not " + show(raw));
                    return null;
                }
                final var roles = new TreeSet<String>();
                for (final var item : list) {
                    if (!(item instanceof String s) || s.isBlank()) {
                        problem.add("has " + show(item) + ", which is not a " + what);
                        return null;
                    }
                    roles.add(s);
                }
                return Set.copyOf(roles);
            }
            case HARDENING -> {
                if (!(raw instanceof List<?> list) || !list.stream().allMatch(i -> i instanceof String p && HARDENING.contains(p))) {
                    problem.add("must be a list of " + String.join(", ", HARDENING) + ", not " + show(raw));
                    return null;
                }
                final var properties = new TreeSet<String>();
                list.forEach(i -> properties.add((String) i));
                return Set.copyOf(properties);
            }
            case KEY_FINGERPRINTS -> {
                if (!(raw instanceof List<?> list)) {
                    problem.add("must be a list of full fingerprints (40 hexadecimal characters), not " + show(raw));
                    return null;
                }
                final var fingerprints = new TreeSet<String>();
                for (final var item : list) {
                    final var normalized = item instanceof String s ? s.replace(" ", "").toLowerCase(Locale.ROOT) : null;
                    if (normalized == null || !normalized.matches("[0-9a-f]{40}")) {
                        problem.add("has " + show(item) + ", which is not a full fingerprint of 40 hexadecimal characters (a key id would never match a pinned key, so it is refused)");
                        return null;
                    }
                    fingerprints.add(normalized);
                }
                return Set.copyOf(fingerprints);
            }
            case FINGERPRINT -> {
                final var normalized = raw instanceof String s ? s.replace(" ", "").toLowerCase(Locale.ROOT) : null;
                if (normalized == null || !normalized.matches("[0-9a-f]{40}")) {
                    problem.add("must be the full fingerprint of a primary key (40 hexadecimal characters), not " + show(raw));
                    return null;
                }
                return normalized;
            }
            case HTTPS_URL -> {
                try {
                    final var uri = raw instanceof String s ? java.net.URI.create(s) : null;
                    if (uri != null && io.github.potjerodekool.nabu.security.osv.Fetcher.allowed(uri)) {
                        return uri.toString();
                    }
                } catch (final IllegalArgumentException e) {
                    // falls through to the message
                }
                problem.add("must be an https address (http only to localhost), not " + show(raw));
                return null;
            }
            case AUTO_REMEDIATION -> {
                if ("none".equals(raw) || "patch".equals(raw)) {
                    return raw;
                }
                problem.add("must be \"none\" or \"patch\"");
                return null;
            }
            case SIGNATURE_MODE -> {
                final var mode = raw instanceof String s ? SignatureMode.parse(s) : null;
                if (mode == null) {
                    problem.add("must be one of off, warn, fail, not " + show(raw));
                }
                return mode;
            }
            case TEXT -> {
                if (raw instanceof String s && !s.isBlank()) {
                    return s.strip();
                }
                problem.add("must be a text, not " + show(raw));
                return null;
            }
            case CONFIG_FILE -> {
                if (raw instanceof String s && !s.isBlank()) {
                    return s;
                }
                problem.add("must be the path of a configuration file, not " + show(raw));
                return null;
            }
            case CREDENTIAL -> {
                if (raw instanceof String s && CREDENTIAL_REFERENCE.matcher(s).matches()) {
                    return s;
                }
                problem.add("must be a reference to the secret (env:NAME or keychain:NAME), not the secret itself");
                return null;
            }
            default -> throw new IllegalStateException();
        }
    }

    /**
     * True if {@code candidate} asks for at least as much as {@code floor}: a lower layer may only give such a value where a higher layer
     * has set one.
     */
    @SuppressWarnings("unchecked")
    static boolean atLeastAsStrict(final Setting setting, final Object candidate, final Object floor) {
        return switch (setting.kind()) {
            case FORMAT, CREDENTIAL -> true;
            case CONFIG_FILE, FINGERPRINT, HTTPS_URL, TEXT -> candidate.equals(floor);
            case BOOLEAN -> !((Boolean) floor) || (Boolean) candidate;
            case PROFILE -> ((Profile) candidate).compareTo((Profile) floor) >= 0;
            case SIGNATURE_MODE -> ((SignatureMode) candidate).compareTo((SignatureMode) floor) >= 0;
            case AUTO_REMEDIATION -> candidate.equals("none") || floor.equals("patch");
            case SEVERITIES -> ((Set<Severity>) candidate).containsAll((Set<Severity>) floor);
            case DAYS -> (Integer) candidate <= (Integer) floor;
            case TOOLS, REVOCATIONS, KEY_FINGERPRINTS, HARDENING -> ((Set<String>) candidate).containsAll((Set<String>) floor);
            case ROLES, NAMES -> {
                final var higher = (Set<String>) floor;
                final var lower = (Set<String>) candidate;
                yield higher.isEmpty() || (!lower.isEmpty() && higher.containsAll(lower));
            }
        };
    }

    static String show(final Object value) {
        if (value == null) {
            return "nothing";
        }
        if (value instanceof Profile p) {
            return p.toml();
        }
        if (value instanceof SignatureMode m) {
            return "\"" + m.toml() + "\"";
        }
        if (value instanceof Set<?> set) {
            final var items = new ArrayList<String>();
            for (final var item : set) {
                items.add(String.valueOf(item));
            }
            java.util.Collections.sort(items);
            return items.toString();
        }
        if (value instanceof String s) {
            return "\"" + s + "\"";
        }
        return String.valueOf(value);
    }

    private static Severity severity(final String text) {
        for (final var severity : Severity.values()) {
            if (severity.name().equalsIgnoreCase(text)) {
                return severity;
            }
        }
        return null;
    }

    private static String allSeverities() {
        return Arrays.toString(Severity.values());
    }
}
