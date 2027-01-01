package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The system proxies ({@code -Djava.net.useSystemProxies=true}) of {@code sun.net.spi.DefaultProxySelector}: the C
 * runtime reads the settings of the system (jcl_lite.c), this class chooses the proxies from them. Written for bytecode
 * lowering: no string concatenation with {@code +} and no lambdas.
 *
 * <p>What the runtime answers starts with the kind of system:
 * <ul>
 *   <li>{@code windows}, then the proxy setting ({@code host:port}, or {@code http=host:port;https=...}) and the hosts
 *       that bypass it, each on a line of its own;</li>
 *   <li>{@code mac}, then the settings as {@code key=value} lines with the names of CFNetwork;</li>
 *   <li>{@code uris}, then the proxies for the address asked, as GLib gives them ({@code http://host:port}).</li>
 * </ul>
 * A proxy auto-configuration script is not evaluated.
 */
public final class ProxySelectorSupport {

    private ProxySelectorSupport() {
    }

    /** Whether the settings of this system can be read. */
    static native boolean supported0();

    /** The settings, see the class; for GLib those for {@code url}. Null when there are none. */
    static native String settings0(String url);

    public static boolean supported() {
        return supported0();
    }

    /** {@code protocol} is http, https, ftp or socks; null when the system asks for a direct connection. */
    public static Proxy[] proxies(final String protocol, final String host) {
        final String settings = settings0(new StringBuilder(protocol).append("://").append(host).toString());
        return settings == null ? null : choose(settings, protocol.toLowerCase(Locale.ROOT), host);
    }

    static Proxy[] choose(final String settings, final String protocol, final String host) {
        final List<String> lines = split(settings, '\n');
        final List<Proxy> proxies = new ArrayList<>();
        final String kind = lines.get(0);
        if ("windows".equals(kind)) {
            windows(line(lines, 1), line(lines, 2), protocol, host, proxies);
        } else if ("mac".equals(kind)) {
            mac(lines, protocol, host, proxies);
        } else {
            for (int i = 1; i < lines.size(); i++) {
                uri(lines.get(i), proxies);
            }
        }
        return proxies.isEmpty() ? null : proxies.toArray(new Proxy[0]);
    }

    private static void windows(final String setting, final String bypass, final String protocol, final String host,
                                final List<Proxy> proxies) {
        final List<String> excluded = split(bypass.replace(' ', ';'), ';');
        for (int i = 0; i < excluded.size(); i++) {
            final String pattern = excluded.get(i);
            if (pattern.equalsIgnoreCase("<local>") ? host.indexOf('.') < 0 : matches(pattern, host)) {
                return;
            }
        }
        final List<String> entries = split(setting.replace(' ', ';'), ';');
        for (int i = 0; i < entries.size(); i++) {
            final String entry = entries.get(i);
            final int equals = entry.indexOf('=');
            if (equals < 0) {
                add(proxies, protocol, entry);
                return;
            }
            if (entry.substring(0, equals).equalsIgnoreCase(protocol)) {
                add(proxies, protocol, entry.substring(equals + 1));
                return;
            }
        }
    }

    private static void mac(final List<String> lines, final String protocol, final String host,
                            final List<Proxy> proxies) {
        if (host.indexOf('.') < 0 && "1".equals(value(lines, "ExcludeSimpleHostnames"))) {
            return;
        }
        final String exceptions = value(lines, "ExceptionsList");
        if (exceptions != null) {
            final List<String> excluded = split(exceptions, ';');
            for (int i = 0; i < excluded.size(); i++) {
                if (matches(excluded.get(i), host)) {
                    return;
                }
            }
        }
        final String prefix = protocol.toUpperCase(Locale.ROOT);
        final String name = value(lines, new StringBuilder(prefix).append("Proxy").toString());
        if (name == null || !"1".equals(value(lines, new StringBuilder(prefix).append("Enable").toString()))) {
            return;
        }
        final String port = value(lines, new StringBuilder(prefix).append("Port").toString());
        add(proxies, protocol, port == null ? name : new StringBuilder(name).append(':').append(port).toString());
    }

    /** One proxy of GLib, {@code scheme://[user@]host:port}; {@code direct://} adds none. */
    private static void uri(final String uri, final List<Proxy> proxies) {
        final int scheme = uri.indexOf("://");
        if (scheme < 0 || uri.startsWith("direct")) {
            return;
        }
        String address = uri.substring(scheme + 3);
        final int user = address.lastIndexOf('@');
        if (user >= 0) {
            address = address.substring(user + 1);
        }
        final int path = address.indexOf('/');
        if (path >= 0) {
            address = address.substring(0, path);
        }
        add(proxies, uri.startsWith("socks") ? "socks" : uri.substring(0, scheme), address);
    }

    /** {@code host}, {@code host:port} or {@code [ipv6]:port}, also with a scheme in front. */
    private static void add(final List<Proxy> proxies, final String protocol, final String address) {
        final int scheme = address.indexOf("://");
        String name = scheme < 0 ? address : address.substring(scheme + 3);
        int port = 0;
        final int colon = name.lastIndexOf(':');
        if (colon >= 0 && colon > name.lastIndexOf(']')) {
            port = number(name.substring(colon + 1));
            name = name.substring(0, colon);
        }
        if (name.isEmpty()) {
            return;
        }
        if (port == 0) {
            port = "socks".equals(protocol) ? 1080 : "https".equals(protocol) ? 443 : 80;
        }
        proxies.add(new Proxy("socks".equals(protocol) ? Proxy.Type.SOCKS : Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(name, port)));
    }

    /** 0 when it is not a port number. */
    private static int number(final String text) {
        int number = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c < '0' || c > '9' || number > 65535) {
                return 0;
            }
            number = number * 10 + c - '0';
        }
        return number > 65535 ? 0 : number;
    }

    /** Whether the host matches a pattern in which {@code *} stands for any text; case does not matter. */
    private static boolean matches(final String pattern, final String host) {
        final String wanted = pattern.toLowerCase(Locale.ROOT);
        final String name = host.toLowerCase(Locale.ROOT);
        int p = 0;
        int n = 0;
        int star = -1;
        int resume = 0;
        while (n < name.length()) {
            if (p < wanted.length() && wanted.charAt(p) == '*') {
                star = p++;
                resume = n;
            } else if (p < wanted.length() && wanted.charAt(p) == name.charAt(n)) {
                p++;
                n++;
            } else if (star >= 0) {
                p = star + 1;
                n = ++resume;
            } else {
                return false;
            }
        }
        while (p < wanted.length() && wanted.charAt(p) == '*') {
            p++;
        }
        return p == wanted.length();
    }

    private static String value(final List<String> lines, final String key) {
        for (int i = 1; i < lines.size(); i++) {
            final String line = lines.get(i);
            final int equals = line.indexOf('=');
            if (equals == key.length() && line.startsWith(key)) {
                return line.substring(equals + 1);
            }
        }
        return null;
    }

    private static String line(final List<String> lines, final int index) {
        return index < lines.size() ? lines.get(index) : "";
    }

    /** The parts between the separators, the empty ones left out, except that the place of a line counts. */
    private static List<String> split(final String text, final char separator) {
        final List<String> parts = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= text.length(); i++) {
            if (i == text.length() || text.charAt(i) == separator) {
                if (i > start || separator == '\n') {
                    parts.add(text.substring(start, i));
                }
                start = i + 1;
            }
        }
        return parts;
    }
}
