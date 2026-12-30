package io.github.potjerodekool.nabu.build.resolve;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.io.ParsingException;
import com.electronwill.nightconfig.core.io.ParsingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The logins of the repositories, by the name of the repository in {@code [repositories]}. They are never in the project: they are in
 * {@code ~/.nabu/settings.toml} or in the environment, like the {@code <servers>} of Maven's {@code settings.xml}.
 *
 * <pre>
 * [repository.acme]
 * username = "deploy"
 * password = "${env:ACME_REPO_PASSWORD}"
 *
 * [repository.internal]
 * token = "${env:INTERNAL_TOKEN}"     # sent as "Authorization: Bearer ..."
 * </pre>
 *
 * The environment wins over the file: {@code NABU_REPOSITORY_<NAME>_USERNAME}, {@code _PASSWORD} and {@code _TOKEN}, where {@code <NAME>} is the
 * name of the repository in capitals with every other character than a letter or a digit replaced by {@code _} ({@code acme-releases} gives
 * {@code NABU_REPOSITORY_ACME_RELEASES_TOKEN}).
 * <p>
 * A value {@code ${env:NAME}} is read from the environment when the repository is used, so a missing variable only matters for a repository
 * that the build needs.
 */
public final class RepositoryCredentials {

    /** A login: a token (bearer), or a user name with a password (basic). */
    public record Login(String username, String password, String token) {

        /** The value of the {@code Authorization} header. */
        public String authorization() {
            if (token != null) {
                return "Bearer " + token;
            }
            return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String toString() {
            return token != null ? "Login[token]" : "Login[username=" + username + "]";
        }
    }

    private record Entry(String username, String password, String token, String origin) {
    }

    private static final Pattern ENV = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Set<String> KEYS = Set.of("username", "password", "token");

    private final Map<String, Entry> file;
    private final Map<String, String> environment;
    private final List<String> warnings;

    private RepositoryCredentials(final Map<String, Entry> file, final Map<String, String> environment, final List<String> warnings) {
        this.file = file;
        this.environment = environment;
        this.warnings = warnings;
    }

    /** No logins at all (not even from the environment). */
    public static RepositoryCredentials none() {
        return new RepositoryCredentials(Map.of(), Map.of(), List.of());
    }

    /** The settings of the user ({@code ~/.nabu/settings.toml}) and the environment of this process. */
    public static RepositoryCredentials ofUser() {
        return load(defaultSettings(), System.getenv());
    }

    public static Path defaultSettings() {
        return Path.of(System.getProperty("user.home"), ".nabu", "settings.toml");
    }

    /**
     * @param settings    the settings file; it need not exist
     * @param environment the environment variables
     * @throws ResolveException when the file cannot be read or a {@code [repository.<name>]} table is wrong
     */
    public static RepositoryCredentials load(final Path settings, final Map<String, String> environment) {
        if (settings == null || !Files.isRegularFile(settings)) {
            return new RepositoryCredentials(Map.of(), Map.copyOf(environment), List.of());
        }
        final Config config = Config.of(LinkedHashMap::new, TomlFormat.instance());
        try (Reader reader = Files.newBufferedReader(settings, StandardCharsets.UTF_8)) {
            new TomlParser().parse(reader, config, ParsingMode.REPLACE);
        } catch (final IOException | ParsingException e) {
            throw new ResolveException(settings + ": " + e.getMessage(), e);
        }
        final Map<String, Entry> entries = new LinkedHashMap<>();
        boolean literal = false;
        final Object table = config.get("repository");
        if (table != null) {
            if (!(table instanceof Config repositories)) {
                throw new ResolveException(settings + ": repository must be a table of [repository.<name>] tables");
            }
            for (final Config.Entry repository : repositories.entrySet()) {
                final String where = settings + ": [repository." + repository.getKey() + "]";
                if (!(repository.getValue() instanceof Config values)) {
                    throw new ResolveException(where + " must be a table");
                }
                final Map<String, String> strings = new LinkedHashMap<>();
                for (final Config.Entry value : values.entrySet()) {
                    if (!KEYS.contains(value.getKey())) {
                        throw new ResolveException(where + ": unknown key " + value.getKey() + " (username, password, token)");
                    }
                    if (!(value.getValue() instanceof String text)) {
                        throw new ResolveException(where + ": " + value.getKey() + " must be a string");
                    }
                    strings.put(value.getKey(), text);
                    literal |= !value.getKey().equals("username") && !ENV.matcher(text).matches();
                }
                final Entry entry = new Entry(strings.get("username"), strings.get("password"), strings.get("token"), where);
                check(entry.username(), entry.password(), entry.token(), where);
                entries.put(repository.getKey(), entry);
            }
        }
        final List<String> warnings = new ArrayList<>();
        if (literal && readableByOthers(settings)) {
            warnings.add(settings + " has a password or token and others can read it: chmod 600 " + settings
                    + " (or use ${env:NAME})");
        }
        return new RepositoryCredentials(Map.copyOf(entries), Map.copyOf(environment), List.copyOf(warnings));
    }

    /** What the user should know about the settings file, such as a password in a file that others can read. */
    public List<String> warnings() {
        return warnings;
    }

    /**
     * The login for a repository.
     *
     * @throws ResolveException when the login is incomplete or names an environment variable that is not set
     */
    public Optional<Login> forRepository(final String name) {
        final String prefix = "NABU_REPOSITORY_" + environmentName(name) + "_";
        final String username = environment.get(prefix + "USERNAME");
        final String password = environment.get(prefix + "PASSWORD");
        final String token = environment.get(prefix + "TOKEN");
        if (username != null || password != null || token != null) {
            check(username, password, token, "the environment (" + prefix + "*)");
            return Optional.of(new Login(username, password, token));
        }
        final Entry entry = file.get(name);
        if (entry == null) {
            return Optional.empty();
        }
        return Optional.of(new Login(
                expand(entry.username(), entry.origin()),
                expand(entry.password(), entry.origin()),
                expand(entry.token(), entry.origin())));
    }

    /** {@code acme-releases} gives {@code ACME_RELEASES}. */
    static String environmentName(final String repository) {
        return repository.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
    }

    /** Where to put the login of a repository, for a message. */
    public static String hint(final String repository) {
        return "[repository." + repository + "] in ~/.nabu/settings.toml, or NABU_REPOSITORY_" + environmentName(repository) + "_TOKEN"
                + " (or _USERNAME and _PASSWORD)";
    }

    private static void check(final String username, final String password, final String token, final String where) {
        if (token != null) {
            if (username != null || password != null) {
                throw new ResolveException(where + ": a token, or a username with a password, not both");
            }
            return;
        }
        if (username == null || password == null) {
            throw new ResolveException(where + ": a username needs a password (or use a token)");
        }
    }

    private String expand(final String value, final String origin) {
        if (value == null) {
            return null;
        }
        final Matcher matcher = ENV.matcher(value);
        final StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            final String variable = environment.get(matcher.group(1));
            if (variable == null) {
                throw new ResolveException(origin + ": the environment variable " + matcher.group(1) + " is not set");
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(variable));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static boolean readableByOthers(final Path file) {
        final PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (view == null) {
            return false;
        }
        try {
            final Set<PosixFilePermission> permissions = view.readAttributes().permissions();
            return permissions.contains(PosixFilePermission.GROUP_READ) || permissions.contains(PosixFilePermission.OTHERS_READ);
        } catch (final IOException e) {
            return false;
        }
    }
}
