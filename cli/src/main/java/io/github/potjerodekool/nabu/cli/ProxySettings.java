package io.github.potjerodekool.nabu.cli;

import java.io.PrintStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * The proxy of the environment ({@code HTTPS_PROXY}, {@code HTTP_PROXY}, {@code NO_PROXY}, in lower or upper case), which the HTTP client of the JDK does not read: it reads the
 * properties {@code https.proxyHost} and the like, so those are set from the environment. A property that is set wins. A proxy that asks for a user name is not supported; what the
 * variable holds is never shown, since it can hold a password.
 */
final class ProxySettings {

    private static final String LOCAL = "localhost|127.*|[::1]";

    private ProxySettings() {
    }

    static void apply(final Properties properties, final Map<String, String> environment, final PrintStream err) {
        var any = proxy("https", properties, environment, err);
        any |= proxy("http", properties, environment, err);
        final var none = value(environment, "NO_PROXY");
        if (any && none != null && properties.getProperty("http.nonProxyHosts") == null) {
            // one property for both, http and https
            properties.setProperty("http.nonProxyHosts", nonProxyHosts(none));
        }
    }

    private static boolean proxy(final String scheme, final Properties properties, final Map<String, String> environment, final PrintStream err) {
        final var variable = scheme.toUpperCase(Locale.ROOT) + "_PROXY";
        final var value = value(environment, variable);
        if (value == null || properties.getProperty(scheme + ".proxyHost") != null) {
            return false;
        }
        final URI uri;
        try {
            uri = URI.create(value.contains("://") ? value : "http://" + value);
        } catch (final IllegalArgumentException e) {
            err.println("nabu: " + variable + " is not an address of a proxy (host:port); it is not used");
            return false;
        }
        if (uri.getHost() == null || !"http".equalsIgnoreCase(uri.getScheme())) {
            err.println("nabu: " + variable + " is not an address of a proxy (http://host:port); it is not used");
            return false;
        }
        if (uri.getRawUserInfo() != null) {
            err.println("nabu: " + variable + " has a user name; Nabu does not sign in to a proxy, so that proxy may refuse it");
        }
        properties.setProperty(scheme + ".proxyHost", uri.getHost());
        properties.setProperty(scheme + ".proxyPort", Integer.toString(uri.getPort() < 0 ? 80 : uri.getPort()));
        return true;
    }

    /** {@code NO_PROXY} names hosts and domains (with the hosts below them), with commas; the property has patterns with {@code |}. */
    static String nonProxyHosts(final String none) {
        final List<String> patterns = new ArrayList<>(List.of(LOCAL));
        for (var entry : none.split(",")) {
            entry = entry.strip().replaceFirst(":\\d+$", "");
            if (entry.equals("*")) {
                return "*";
            }
            if (entry.startsWith("*.")) {
                entry = entry.substring(2);
            } else if (entry.startsWith(".")) {
                entry = entry.substring(1);
            }
            if (!entry.isEmpty()) {
                patterns.add(entry);
                patterns.add("*." + entry);
            }
        }
        return String.join("|", patterns);
    }

    private static String value(final Map<String, String> environment, final String name) {
        var value = environment.get(name.toLowerCase(Locale.ROOT));
        if (value == null || value.isBlank()) {
            value = environment.get(name);
        }
        return value == null || value.isBlank() ? null : value.strip();
    }
}
