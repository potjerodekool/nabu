package io.github.potjerodekool.nabu.security.tools;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.io.ParsingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.nabu.security.supply.Signatures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A catalog of tool definitions: a TOML file ({@code format = 1}, {@code [[tool]]}, {@code [[tool.version]]}, {@code
 * [[tool.version.artifact]]}). The file is read strictly: an unknown key, a missing hash or a command with something other than plain
 * arguments is an error, and a definition has <b>no script</b>: it names an executable that comes from the verified artifact and a list of
 * arguments in which {@code {input}} and {@code {output}} are the basic placeholders ({@code {config}} too, for a tool that cannot run without a configuration file
 * of the policy, like Semgrep without rules: it is then not in {@code config-args}, and a run without one is incomplete).
 *
 * <p><b>Trust comes from the signature of the catalog, not from what a definition says about itself.</b> A catalog whose signature
 * ({@code <file>.nabu-sig}, made as in {@link Signatures}) is valid for a trusted key keeps the trust levels it declares. Any other
 * catalog (no signature, a bad one, a key that is not trusted) is read, and every tool in it is {@link Trust#UNVERIFIED}.
 */
public final class Catalog {

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z._+-]{0,63}");
    /** What a wheel names as its directory to say "the site-packages of the main artifact of this platform". */
    static final String SITE = "{site-packages}";
    private static final Set<String> TOP = Set.of("format", "tool", "issued", "revoked");
    private static final Set<String> REVOKED = Set.of("id", "version", "sha256", "reason", "date");
    private static final Set<String> TOOL = Set.of("id", "name", "description", "trust", "license", "network", "offline", "category", "languages",
            "file-types", "phases", "output-format", "output", "command", "config-args", "no-resolve-args", "incomplete-output", "ok-exit-codes", "health-check", "timeout-seconds", "env", "version", "data-dir", "data-update", "data-update-key-env", "data-max-age-days", "provenance");
    private static final Set<String> VERSION_KEYS = Set.of("version", "artifact");
    private static final Set<String> ARTIFACT = Set.of("platform", "url", "sha256", "size", "kind", "executable", "into", "skip-links", "site-packages");

    private final List<ToolDefinition> tools;
    private final Signatures.Result signature;
    private final Trust ceiling;
    private final java.time.Instant issued;
    private final List<Revocation> revocations;

    /**
     * A tool, a version or the bytes of an artifact that must not be used any more. {@code version} and {@code sha256} are null for "every version" and "whatever the bytes".
     * A revocation counts only if the catalog is signed (see {@link Revocations#record}).
     */
    public record Revocation(String id, String version, String sha256, String reason, java.time.LocalDate date) {
    }

    private Catalog(final List<ToolDefinition> tools, final Signatures.Result signature, final Trust ceiling, final java.time.Instant issued,
                    final List<Revocation> revocations) {
        this.tools = List.copyOf(tools);
        this.signature = signature;
        this.ceiling = ceiling;
        this.issued = issued;
        this.revocations = List.copyOf(revocations);
    }

    /** When the catalog (and so its list of revocations) was issued; null if it says nothing. The release stamps it when it signs the catalog. */
    public java.time.Instant issued() {
        return issued;
    }

    /** The revocations of the catalog; they count only if {@link #ceiling()} is not UNVERIFIED. */
    public List<Revocation> revocations() {
        return revocations;
    }

    /** The highest trust that the signature of the catalog allows: OFFICIAL (a trusted key), VERIFIED (a publisher of the keyring) or UNVERIFIED. */
    public Trust ceiling() {
        return ceiling;
    }

    public List<ToolDefinition> tools() {
        return tools;
    }

    /** How the signature of the catalog came out (VALID, MISSING, UNTRUSTED, ...). */
    public Signatures.Result signature() {
        return signature;
    }

    public boolean signed() {
        return signature.valid();
    }

    public ToolDefinition find(final String id) {
        return tools.stream().filter(t -> t.id().equals(id)).findFirst().orElse(null);
    }

    public List<ToolDefinition> search(final String text) {
        final var q = text.toLowerCase(Locale.ROOT);
        return tools.stream().filter(t -> t.id().contains(q) || t.name().toLowerCase(Locale.ROOT).contains(q)
                || t.description().toLowerCase(Locale.ROOT).contains(q) || t.category().toLowerCase(Locale.ROOT).contains(q)).toList();
    }

    /** @param trustedKeys the public keys whose signature of the catalog counts */
    public static Catalog load(final Path file, final Set<String> trustedKeys) {
        return load(file, trustedKeys, Set.of());
    }

    /** @param revokedKeys keys (besides those that come with Nabu) whose signature does not count, also if they are in {@code trustedKeys} */
    public static Catalog load(final Path file, final Set<String> trustedKeys, final Set<String> revokedKeys) {
        return load(file, trustedKeys, revokedKeys, Set.of());
    }

    /**
     * @param publisherKeys the keys of the publishers of the keyring: a catalog that only one of these signed has its tools counted as {@link Trust#VERIFIED} at most,
     *                      whatever they declare. A key that is also in {@code trustedKeys} counts as trusted, and a revoked key counts for neither.
     */
    public static Catalog load(final Path file, final Set<String> trustedKeys, final Set<String> revokedKeys, final Set<String> publisherKeys) {
        final String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new ToolException("cannot read the catalog " + file + ": " + e.getMessage());
        }
        var signature = Signatures.verify(file, null, trustedKeys, revokedKeys);
        var ceiling = signature.valid() ? Trust.OFFICIAL : Trust.UNVERIFIED;
        if (!signature.valid() && !publisherKeys.isEmpty()
                && signature.status() == Signatures.Status.UNTRUSTED) {
            final var byPublisher = Signatures.verify(file, null, publisherKeys, revokedKeys);
            if (byPublisher.valid()) {
                signature = byPublisher;
                ceiling = Trust.VERIFIED;
            }
        }
        final Config root;
        try {
            root = Config.of(LinkedHashMap::new, TomlFormat.instance());
            new TomlParser().parse(text, root, ParsingMode.REPLACE);
        } catch (final RuntimeException e) {
            throw new ToolException(file.getFileName() + ": not valid TOML: " + e.getMessage());
        }
        check(file, "", root, TOP);
        if (!(root.get("format") instanceof Number n) || n.intValue() != 1) {
            throw new ToolException(file.getFileName() + ": format must be 1");
        }
        java.time.Instant issued = null;
        if (root.get("issued") != null) {
            try {
                issued = java.time.Instant.parse(string(file, "issued", root.get("issued"), true));
            } catch (final java.time.format.DateTimeParseException e) {
                throw new ToolException(file.getFileName() + ": issued must be a time like 2026-12-22T10:00:00Z");
            }
        }
        final var revocations = new ArrayList<Revocation>();
        for (final var item : list(file, "revoked", root.get("revoked"))) {
            final var c = asConfig(file, "revoked", item);
            check(file, "revoked", c, REVOKED);
            final var id = string(file, "revoked.id", c.get("id"), true);
            if (!ID.matcher(id).matches()) {
                throw new ToolException(file.getFileName() + ": revoked.id " + id + " must be lower case letters, digits, . _ -");
            }
            final var version = c.get("version") == null ? null : string(file, "revoked " + id + ".version", c.get("version"), true);
            if (version != null && !VERSION.matcher(version).matches()) {
                throw new ToolException(file.getFileName() + ": revoked " + id + ".version is not a version");
            }
            final var sha = c.get("sha256") == null ? null : string(file, "revoked " + id + ".sha256", c.get("sha256"), true);
            if (sha != null && !SHA.matcher(sha).matches()) {
                throw new ToolException(file.getFileName() + ": revoked " + id + ".sha256 must be 64 hexadecimal digits");
            }
            final var reason = string(file, "revoked " + id + ".reason", c.get("reason"), true);
            if (reason.length() > 500) {
                throw new ToolException(file.getFileName() + ": revoked " + id + ".reason is longer than 500 characters");
            }
            final java.time.LocalDate date;
            try {
                date = java.time.LocalDate.parse(string(file, "revoked " + id + ".date", c.get("date"), true));
            } catch (final java.time.format.DateTimeParseException e) {
                throw new ToolException(file.getFileName() + ": revoked " + id + ".date must be a date like 2026-12-22");
            }
            revocations.add(new Revocation(id, version, sha, reason, date));
        }
        final var tools = new ArrayList<ToolDefinition>();
        final var ids = new java.util.HashSet<String>();
        for (final var item : list(file, "tool", root.get("tool"))) {
            final var tool = tool(file, asConfig(file, "tool", item), ceiling, Set.of());
            if (!ids.add(tool.id())) {
                throw new ToolException(file.getFileName() + ": the tool " + tool.id() + " is defined twice");
            }
            tools.add(tool);
        }
        return new Catalog(tools, signature, ceiling, issued, revocations);
    }

    /**
     * The {@code [[tool]]} definitions that a plugin brings ({@code security-tool.toml}): the format of the catalog, without its signature
     * (the jar is signed) and without revocations.
     *
     * @param label   the plugin, for the messages
     * @param ceiling the most that its signature allows
     * @param formats the output formats that plugins read, besides the built in ones
     */
    static List<ToolDefinition> fragment(final Path label, final String text, final Trust ceiling, final Set<String> formats) {
        final Config root;
        try {
            root = Config.of(LinkedHashMap::new, TomlFormat.instance());
            new TomlParser().parse(text, root, ParsingMode.REPLACE);
        } catch (final RuntimeException e) {
            throw new ToolException(label.getFileName() + ": not valid TOML: " + e.getMessage());
        }
        check(label, "", root, Set.of("format", "tool"));
        final var tools = new ArrayList<ToolDefinition>();
        for (final var item : list(label, "tool", root.get("tool"))) {
            tools.add(tool(label, asConfig(label, "tool", item), ceiling, formats));
        }
        return tools;
    }

    /** This catalog with the tools of plugins added; a tool of the catalog keeps its place over one of a plugin with the same id. */
    Catalog with(final List<ToolDefinition> more) {
        final var all = new ArrayList<>(tools);
        more.stream().filter(t -> all.stream().noneMatch(o -> o.id().equals(t.id()))).forEach(all::add);
        return new Catalog(all, signature, ceiling, issued, revocations);
    }

    /** No catalog file: only what plugins bring. */
    static Catalog empty() {
        return new Catalog(List.of(), new Signatures.Result(Signatures.Status.MISSING, "there is no catalog", null), Trust.UNVERIFIED, null, List.of());
    }

    private static ToolDefinition tool(final Path file, final Config c, final Trust ceiling, final Set<String> formats) {
        check(file, "tool", c, TOOL);
        final var id = string(file, "tool.id", c.get("id"), true);
        if (!ID.matcher(id).matches()) {
            throw new ToolException(file.getFileName() + ": tool.id " + id + " must be lower case letters, digits, . _ -");
        }
        final var where = "tool " + id;
        final var declared = Trust.parse(string(file, where + ".trust", c.getOrElse("trust", "unverified"), true));
        if (declared == null) {
            throw new ToolException(file.getFileName() + ": " + where + ".trust must be official, verified or unverified");
        }
        final var command = strings(file, where + ".command", c.get("command"));
        if (command == null) {
            throw new ToolException(file.getFileName() + ": " + where + ".command is required (the arguments, without the executable)");
        }
        if (OutputFormats.NONE.equals(c.get("output-format")) && !command.isEmpty()) {
            throw new ToolException(file.getFileName() + ": " + where + " has the output-format none (it reports no findings), so its command is empty");
        }
        int filesPlaceholders = 0;
        int artifactPlaceholders = 0;
        int dataPlaceholders = 0;
        for (final var argument : command) {
            if (argument.equals("{files}")) {
                filesPlaceholders++;
                continue;
            }
            if (ArtifactFiles.flagOf(argument) != null || argument.equals(ArtifactFiles.DIRECTORY)) {
                artifactPlaceholders++;
                continue;
            }
            if (argument.equals("{data}")) {
                dataPlaceholders++;
                continue;
            }
            if (argument.equals(ProjectClasses.CLASSES) || argument.equals(ProjectClasses.SOURCES) || argument.equals(ProjectClasses.CLASSPATH) || argument.equals(ProjectClasses.EXECUTABLES)) {
                continue;
            }
            final var stripped = argument.replace("{input}", "").replace("{output}", "").replace("{config}", "")
                    .replaceAll("\\{resource:[a-z0-9-]{1,60}\\.txt}", "");
            if (stripped.contains("{") || stripped.contains("}") || argument.indexOf('\0') >= 0) {
                throw new ToolException(file.getFileName() + ": " + where + ".command has " + argument + ": {input}, {output}, {config}, {files}, {artifacts} (or {artifacts:--flag}, or {artifacts-dir}) and {data}, {classes}, {sources}, {classpath-file}, {executables-file} (as whole arguments) and {resource:name.txt} are the only placeholders");
            }
        }
        final var fileTypes = strings(file, where + ".file-types", c.get("file-types"));
        if (filesPlaceholders > 1) {
            throw new ToolException(file.getFileName() + ": " + where + ".command has {files} more than once");
        }
        final var data = data(file, where, c, dataPlaceholders);
        if (artifactPlaceholders > 1) {
            throw new ToolException(file.getFileName() + ": " + where + ".command has {artifacts} more than once");
        }
        if (artifactPlaceholders == 1 && filesPlaceholders == 1) {
            throw new ToolException(file.getFileName() + ": " + where + ".command has {files} and {artifacts}; a tool looks at the files of the project or at the files of nabu.lock, not both");
        }
        if (filesPlaceholders == 1 && (fileTypes == null || fileTypes.isEmpty())) {
            throw new ToolException(file.getFileName() + ": " + where + ".command has {files}, so file-types (the patterns of the file names) is required");
        }
        if (fileTypes != null) {
            for (final var pattern : fileTypes) {
                if (!pattern.matches("[A-Za-z0-9._*-]{1,100}") || pattern.equals("*") || pattern.replace("*", "").isEmpty()) {
                    throw new ToolException(file.getFileName() + ": " + where + ".file-types " + pattern + " is not a pattern of a file name (letters, digits, . _ - and *, and more than only *)");
                }
            }
        }
        final var configArgs = strings(file, where + ".config-args", c.get("config-args"));
        if (configArgs != null) {
            for (final var argument : configArgs) {
                if (argument.replace("{config}", "").contains("{") || argument.replace("{config}", "").contains("}") || argument.indexOf('\0') >= 0) {
                    throw new ToolException(file.getFileName() + ": " + where + ".config-args has " + argument + ": {config} is the only placeholder");
                }
            }
        }
        if (configArgs != null && !configArgs.isEmpty() && command.stream().anyMatch(a -> a.contains("{config}"))) {
            throw new ToolException(file.getFileName() + ": " + where + " has {config} in its command and config-args: a tool that cannot run without a configuration has it in the command only");
        }
        final var noResolveArgs = strings(file, where + ".no-resolve-args", c.get("no-resolve-args"));
        if (noResolveArgs != null && noResolveArgs.stream().anyMatch(a -> a.contains("{") || a.contains("}") || a.indexOf('\0') >= 0)) {
            throw new ToolException(file.getFileName() + ": " + where + ".no-resolve-args has a placeholder: it takes none");
        }
        final var incompleteOutput = strings(file, where + ".incomplete-output", c.get("incomplete-output"));
        if (incompleteOutput != null && incompleteOutput.stream().anyMatch(String::isBlank)) {
            throw new ToolException(file.getFileName() + ": " + where + ".incomplete-output has a blank text, which every output contains");
        }
        final var output = string(file, where + ".output", c.getOrElse("output", "stdout"), true);
        if (!output.equals("stdout") && !output.equals("file")) {
            throw new ToolException(file.getFileName() + ": " + where + ".output must be stdout or file");
        }
        if (output.equals("file") && command.stream().noneMatch(a -> a.contains("{output}"))) {
            throw new ToolException(file.getFileName() + ": " + where + ".output is file, so the command needs {output}");
        }
        final var format = string(file, where + ".output-format", c.getOrElse("output-format", "sarif"), true);
        if (!OutputFormats.known(format) && !formats.contains(format)) {
            throw new ToolException(file.getFileName() + ": " + where + ".output-format must be one of " + String.join(", ", OutputFormats.NAMES));
        }
        final var versions = new ArrayList<ToolDefinition.Version>();
        for (final var v : list(file, where + ".version", c.get("version"))) {
            versions.add(version(file, where, asConfig(file, where + ".version", v)));
        }
        if (versions.isEmpty()) {
            throw new ToolException(file.getFileName() + ": " + where + " has no [[tool.version]]");
        }
        final var okCodes = new ArrayList<Integer>();
        final var rawCodes = c.get("ok-exit-codes");
        if (rawCodes == null) {
            okCodes.add(0);
        } else {
            for (final var code : list(file, where + ".ok-exit-codes", rawCodes)) {
                if (!(code instanceof Number n) || n.intValue() < 0 || n.intValue() > 255) {
                    throw new ToolException(file.getFileName() + ": " + where + ".ok-exit-codes has " + code);
                }
                okCodes.add(n.intValue());
            }
        }
        final var timeout = c.getOrElse("timeout-seconds", 300);
        if (!(timeout instanceof Number t) || t.intValue() < 1 || t.intValue() > 86400) {
            throw new ToolException(file.getFileName() + ": " + where + ".timeout-seconds must be 1 to 86400");
        }
        final var healthCheck = strings(file, where + ".health-check", c.get("health-check"));
        // the signature of the catalog is the most that a tool can be: a definition never gives itself more
        final var trust = declared.ordinal() >= ceiling.ordinal() ? declared : ceiling;
        return new ToolDefinition(id, string(file, where + ".name", c.getOrElse("name", id), true),
                string(file, where + ".description", c.getOrElse("description", ""), false), trust, declared,
                string(file, where + ".license", c.getOrElse("license", "unknown"), true), bool(file, where + ".network", c.getOrElse("network", false)),
                bool(file, where + ".offline", c.getOrElse("offline", true)), string(file, where + ".category", c.getOrElse("category", "code"), true),
                strings(file, where + ".languages", c.get("languages")), fileTypes,
                strings(file, where + ".phases", c.get("phases")), format, output.equals("file"), command, configArgs, noResolveArgs, incompleteOutput,
                healthCheck == null ? List.of("--version") : healthCheck, List.copyOf(okCodes), t.intValue(),
                strings(file, where + ".env", c.get("env")), List.copyOf(versions), data, provenance(file, where, c.get("provenance")));
    }

    private static final Set<String> SIGNED = Set.of("slsa", "github-attestation", "pgp", "pypi-attestation");
    private static final java.util.regex.Pattern PACKAGE = java.util.regex.Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Set<String> UNSIGNED = Set.of("checksums", "digest");

    private static ToolDefinition.Provenance provenance(final Path file, final String where, final Object value) {
        if (value == null) {
            return null;
        }
        final var at = where + ".provenance";
        final var c = asConfig(file, at, value);
        check(file, at, c, Set.of("method", "signer", "publishers"));
        final var method = string(file, at + ".method", c.get("method"), true);
        final var signer = c.get("signer") == null ? null : string(file, at + ".signer", c.get("signer"), true);
        final boolean signed = SIGNED.contains(method);
        if (!signed && !UNSIGNED.contains(method)) {
            throw new ToolException(file.getFileName() + ": " + at + ".method is checksums, digest, slsa, github-attestation, pgp or pypi-attestation, not " + method);
        }
        if (signed == (signer == null || signer.isBlank())) {
            throw new ToolException(file.getFileName() + ": " + at + ".signer " + (signed ? "is required for " : "does not go with ") + method);
        }
        final var publishers = new java.util.TreeMap<String, String>();
        if (c.get("publishers") != null) {
            if (!method.equals("pypi-attestation")) {
                throw new ToolException(file.getFileName() + ": " + at + ".publishers does not go with " + method);
            }
            for (final var e : asConfig(file, at + ".publishers", c.get("publishers")).valueMap().entrySet()) {
                if (!PACKAGE.matcher(e.getKey()).matches()) {
                    throw new ToolException(file.getFileName() + ": " + at + ".publishers has " + e.getKey() + ", which is not a normalized package name");
                }
                publishers.put(e.getKey(), string(file, at + ".publishers." + e.getKey(), e.getValue(), true));
            }
        }
        return new ToolDefinition.Provenance(method, signed ? signer : null, publishers);
    }

    /**
     * {@code data-dir = true} gives a tool a directory of its own for data that it keeps between runs; {@code {data}} (a whole argument) is that directory. Its refresh is
     * {@code data-update} (arguments, with {@code {data}} and, for a key, {@code {key}} as whole arguments); the name of the environment variable that holds the key is
     * {@code data-update-key-env} and the value is never in the catalog. {@code data-max-age-days} (1 to 3650, default 7) is how old the data may be for a run.
     */
    private static ToolData data(final Path file, final String where, final Config c, final int dataPlaceholders) {
        final var dir = c.getOrElse("data-dir", false);
        final var update = strings(file, where + ".data-update", c.get("data-update"));
        final var keyEnv = c.get("data-update-key-env");
        if (!Boolean.TRUE.equals(dir)) {
            if (dir instanceof Boolean == false || dataPlaceholders > 0 || update != null || keyEnv != null || c.get("data-max-age-days") != null) {
                throw new ToolException(file.getFileName() + ": " + where + " has {data} or data-* keys without data-dir = true");
            }
            return null;
        }
        if (dataPlaceholders != 1) {
            throw new ToolException(file.getFileName() + ": " + where + " has data-dir = true, so its command has {data} (once, as a whole argument)");
        }
        if (update == null || update.isEmpty()) {
            throw new ToolException(file.getFileName() + ": " + where + " has data-dir = true, so data-update (the arguments that refresh the data) is required");
        }
        int dataArgs = 0;
        int keyArgs = 0;
        for (final var a : update) {
            if (a.equals("{data}")) {
                dataArgs++;
            } else if (a.equals("{key}")) {
                keyArgs++;
            } else if (a.contains("{") || a.contains("}") || a.indexOf('\0') >= 0) {
                throw new ToolException(file.getFileName() + ": " + where + ".data-update has " + a + ": {data} and {key} (as whole arguments) are the only placeholders");
            }
        }
        if (dataArgs != 1) {
            throw new ToolException(file.getFileName() + ": " + where + ".data-update has {data} " + dataArgs + " times (once, as a whole argument)");
        }
        if (keyArgs > 1 || keyArgs == 1 && keyEnv == null || keyArgs == 0 && keyEnv != null) {
            throw new ToolException(file.getFileName() + ": " + where + ".data-update has {key} once if and only if data-update-key-env names the environment variable of the key");
        }
        if (keyEnv != null && !(keyEnv instanceof String s && ToolData.ENV_NAME.matcher(s).matches())) {
            throw new ToolException(file.getFileName() + ": " + where + ".data-update-key-env must be the name of an environment variable (capitals, digits, _)");
        }
        final var age = c.getOrElse("data-max-age-days", 7);
        if (!(age instanceof Number n) || n.intValue() < 1 || n.intValue() > 3650) {
            throw new ToolException(file.getFileName() + ": " + where + ".data-max-age-days must be 1 to 3650");
        }
        return new ToolData(update, (String) keyEnv, ((Number) age).intValue());
    }

    private static ToolDefinition.Version version(final Path file, final String tool, final Config c) {
        check(file, tool + ".version", c, VERSION_KEYS);
        final var version = string(file, tool + ".version.version", c.get("version"), true);
        if (!VERSION.matcher(version).matches()) {
            throw new ToolException(file.getFileName() + ": " + tool + " has the version " + version + ", which is not a version");
        }
        final var artifacts = new ArrayList<ToolDefinition.Artifact>();
        for (final var a : list(file, tool + " " + version + ".artifact", c.get("artifact"))) {
            final var ac = asConfig(file, tool + ".artifact", a);
            check(file, tool + " " + version + ".artifact", ac, ARTIFACT);
            final var where = tool + " " + version;
            final var platform = string(file, where + " platform", ac.get("platform"), true);
            final var sha = string(file, where + " " + platform + " sha256", ac.get("sha256"), true);
            if (!SHA.matcher(sha).matches()) {
                throw new ToolException(file.getFileName() + ": " + where + " " + platform + " needs a sha256 of 64 hexadecimal characters; an artifact without a hash is not accepted");
            }
            final var kind = string(file, where + " kind", ac.getOrElse("kind", "file"), true);
            if (!kind.equals("file") && !kind.equals("zip") && !kind.equals("tar.gz") && !kind.equals("wheel") && !kind.equals("add-on")) {
                throw new ToolException(file.getFileName() + ": " + where + " " + platform + " kind must be file, zip, tar.gz, wheel or add-on");
            }
            final boolean wheel = kind.equals("wheel");
            final boolean addOn = kind.equals("add-on");
            if (platform.equals(ToolDefinition.ANY) && kind.equals("file")) {
                throw new ToolException(file.getFileName() + ": " + where + " the platform any is for a wheel or an archive (zip, tar.gz) with something that runs on every platform (a program that is one file is made for a platform)");
            }
            String executable = null;
            String into = null;
            if (addOn) {
                if (ac.get("executable") != null || ac.get("site-packages") != null) {
                    throw new ToolException(file.getFileName() + ": " + where + " an add-on has no executable and no site-packages (it is a file next to the main artifact)");
                }
                into = relative(file, where + " into", string(file, where + " into", ac.get("into"), true));
            } else if (wheel) {
                if (ac.get("executable") != null) {
                    throw new ToolException(file.getFileName() + ": " + where + " a wheel has no executable (the executable is that of the main artifact)");
                }
                into = string(file, where + " into", ac.get("into"), true);
                relative(file, where + " into", into.replace(SITE, "x"));
                if (ac.get("site-packages") != null) {
                    throw new ToolException(file.getFileName() + ": " + where + " site-packages is for the main artifact (the wheels say into = \"" + SITE + "\")");
                }
            } else {
                if (ac.get("into") != null) {
                    throw new ToolException(file.getFileName() + ": " + where + " into is for wheels and add-ons only");
                }
                executable = relative(file, where + " executable", string(file, where + " executable", ac.get("executable"), true));
            }
            String sitePackages = null;
            if (!wheel && ac.get("site-packages") != null) {
                sitePackages = relative(file, where + " site-packages", string(file, where + " site-packages", ac.get("site-packages"), true));
            }
            final var skipLinks = ac.get("skip-links");
            if (skipLinks != null && (!(skipLinks instanceof Boolean) || !kind.equals("tar.gz"))) {
                throw new ToolException(file.getFileName() + ": " + where + " skip-links is true or false, and only for a tar.gz");
            }
            final var size = ac.get("size");
            artifacts.add(new ToolDefinition.Artifact(platform, string(file, where + " url", ac.get("url"), true), sha,
                    size instanceof Number n ? n.longValue() : -1, kind, executable, into, Boolean.TRUE.equals(skipLinks), sitePackages));
        }
        if (artifacts.isEmpty()) {
            throw new ToolException(file.getFileName() + ": " + tool + " " + version + " has no [[tool.version.artifact]]");
        }
        final var mainPlatforms = new java.util.HashSet<String>();
        for (final var a : artifacts) {
            if (!a.extra() && !mainPlatforms.add(a.platform())) {
                throw new ToolException(file.getFileName() + ": " + tool + " " + version + " has two main artifacts for " + a.platform() + " (a bundle has one: the rest are wheels and add-ons)");
            }
        }
        if (mainPlatforms.contains(ToolDefinition.ANY) && mainPlatforms.size() > 1) {
            throw new ToolException(file.getFileName() + ": " + tool + " " + version + " has a main artifact for any platform and one for " + mainPlatforms.stream().filter(p -> !p.equals(ToolDefinition.ANY)).sorted().findFirst().orElse("")
                    + "; it is one or the other, so that it is clear which bytes a platform gets");
        }
        for (final var a : artifacts) {
            if (a.wheel() && a.into().contains(SITE)) {
                for (final var main : artifacts) {
                    if (!main.extra() && (a.platform().equals(ToolDefinition.ANY) || a.platform().equals(main.platform())) && main.sitePackages() == null) {
                        throw new ToolException(file.getFileName() + ": " + tool + " " + version + " has a wheel with into = \"" + SITE + "\" and the main artifact for " + main.platform()
                                + " has no site-packages");
                    }
                }
            }
            if (a.extra() && !a.platform().equals(ToolDefinition.ANY) && !mainPlatforms.contains(a.platform())) {
                throw new ToolException(file.getFileName() + ": " + tool + " " + version + " has a " + a.kind() + " for " + a.platform() + " and no main artifact for it");
            }
        }
        return new ToolDefinition.Version(version, List.copyOf(artifacts));
    }

    private static String relative(final Path file, final String where, final String value) {
        if (value.startsWith("/") || value.startsWith("\\") || value.contains("..") || value.contains(":")) {
            throw new ToolException(file.getFileName() + ": " + where + " " + value + " must be a relative path without ..");
        }
        return value;
    }

    private static void check(final Path file, final String where, final Config c, final Set<String> allowed) {
        for (final var key : c.valueMap().keySet()) {
            if (!allowed.contains(key)) {
                throw new ToolException(file.getFileName() + ": unknown key " + (where.isEmpty() ? "" : where + ".") + key + " (allowed: " + new java.util.TreeSet<>(allowed) + ")");
            }
        }
    }

    private static Config asConfig(final Path file, final String where, final Object o) {
        if (o instanceof Config c) {
            return c;
        }
        throw new ToolException(file.getFileName() + ": " + where + " must be a table");
    }

    private static List<?> list(final Path file, final String where, final Object o) {
        if (o == null) {
            return List.of();
        }
        if (o instanceof List<?> l) {
            return l;
        }
        throw new ToolException(file.getFileName() + ": " + where + " must be a list of tables, written as [[" + where + "]]");
    }

    private static String string(final Path file, final String where, final Object o, final boolean required) {
        if (o instanceof String s && (!required || !s.isBlank())) {
            return s;
        }
        throw new ToolException(file.getFileName() + ": " + where + " must be a text" + (required ? " that is not empty" : ""));
    }

    private static boolean bool(final Path file, final String where, final Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        throw new ToolException(file.getFileName() + ": " + where + " must be true or false");
    }

    private static List<String> strings(final Path file, final String where, final Object o) {
        if (o == null) {
            return null;
        }
        if (!(o instanceof List<?> l)) {
            throw new ToolException(file.getFileName() + ": " + where + " must be a list of texts");
        }
        final var result = new ArrayList<String>();
        for (final var item : l) {
            if (!(item instanceof String s)) {
                throw new ToolException(file.getFileName() + ": " + where + " has " + item + ", which is not a text");
            }
            result.add(s);
        }
        return List.copyOf(result);
    }

    /** For a bundle: of how many of its wheels the publisher is verified, so that the method does not say more than is checked. */
    private static String signedWheels(final ToolDefinition t) {
        if (!t.provenance().method().equals("pypi-attestation")) {
            return "";
        }
        final var wheels = t.versions().stream().flatMap(v -> v.artifacts().stream()).filter(ToolDefinition.Artifact::wheel)
                .map(a -> a.url().substring(a.url().lastIndexOf('/') + 1)).distinct().toList();
        final long signed = wheels.stream()
                .filter(f -> t.provenance().publishers().containsKey(f.split("-")[0].toLowerCase(Locale.ROOT).replaceAll("[_.]+", "-"))).count();
        return " (" + signed + " of " + wheels.size() + " wheels signed, the others by hash)";
    }

    /** For the commands: what a definition says, one line. */
    public static String describe(final ToolDefinition t, final Map<String, String> installed) {
        return t.id() + "  " + t.versions().stream().map(ToolDefinition.Version::version).toList() + "  " + t.trust().name().toLowerCase(Locale.ROOT)
                + (t.trust() != t.declaredTrust() ? " (declared " + t.declaredTrust().name().toLowerCase(Locale.ROOT)
                + (t.trust() == Trust.VERIFIED ? ", the catalog is signed by a publisher of the keyring: verified at most)" : ", the catalog is not signed by a trusted key)") : "")
                + "  " + t.license() + "  " + (t.network() ? "needs network" : "no network") + "  " + t.name()
                + "  provenance: " + (t.provenance() == null ? "not declared" : t.provenance().method() + signedWheels(t))
                + (installed.containsKey(t.id()) ? "  [installed " + installed.get(t.id()) + "]" : "");
    }
}
