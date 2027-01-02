package io.github.potjerodekool.nabu.nativeimage;

import com.sun.net.httpserver.HttpServer;
import io.github.potjerodekool.nabu.compiler.backend.native_llvm.Linker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The command on programs that are only a jar: no source of ours, built by javac. */
class NativeImageCommandIT {

    @TempDir
    Path temp;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void aJarWithAMainClassBecomesAnExecutable() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.util.List;

                public class Main {
                    public static void main(String[] args) {
                        System.out.println("hello " + List.of("a", "b") + " args=" + args.length);
                    }
                }
                """), Map.of());

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("hello [a, b] args=1\n", run(exe, "x"));
        assertTrue(!Files.exists(temp.resolve("bin/.nabu-build-hello")), "the work directory is removed");
    }

    @Test
    void theDifferencesReportSaysWhoCallsAMethodWithoutImplementation() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    static native int missing(int x);

                    public static void main(String[] args) {
                        System.out.println(args.length > 3 ? missing(1) : 0);
                    }
                }
                """), Map.of());

        build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        final String report = Files.readString(temp.resolve("bin/hello.differences.txt")).replace("\r\n", "\n");
        assertTrue(report.contains("""
                app.Main_missing
                    from a root of the build
                      -> app.Main.main
                      -> app.Main.missing
                """), report);
        assertTrue(report.contains("# NABU-N001"), report);
    }

    @Test
    void theDefaultProxySelectorFollowsTheProxyPropertiesAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.net.ProxySelector;
                import java.net.URI;

                public class Main {
                    public static void main(String[] args) {
                        ProxySelector selector = ProxySelector.getDefault();
                        System.out.println(selector.getClass().getName());
                        System.out.println(selector.select(URI.create("http://example.com/")));
                        System.setProperty("http.proxyHost", "proxy.example");
                        System.setProperty("http.proxyPort", "3128");
                        System.out.println(selector.select(URI.create("http://example.com/")));
                        System.out.println(selector.select(URI.create("http://localhost/")));
                        System.out.println(selector.select(URI.create("http://127.0.0.1/")));
                    }
                }
                """), Map.of());

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("""
                sun.net.spi.DefaultProxySelector
                [DIRECT]
                [HTTP @ proxy.example/<unresolved>:3128]
                [DIRECT]
                [DIRECT]
                """, run(exe));
    }

    /**
     * The settings of the system are read, so the proxies are compared with what {@code java} gives on the same machine.
     * On a runner of GitHub, which is thrown away afterwards, a proxy is set first on Windows and macOS; for GNOME on
     * Linux the settings come from a file of the test.
     */
    @Test
    void theSystemProxiesAreThoseThatTheJvmReads() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.net.ProxySelector;
                import java.net.URI;

                public class Main {
                    public static void main(String[] args) {
                        System.setProperty("java.net.useSystemProxies", "true");
                        String[] addresses = {"http://example.com/", "https://example.com/", "socket://example.com:80",
                                "http://build.internal.example/", "http://localhost/", "http://direct.example.com/",
                                "http://intranet/"};
                        for (String address : addresses) {
                            System.out.println(address + " " + ProxySelector.getDefault().select(URI.create(address)));
                        }
                    }
                }
                """), Map.of());
        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());
        final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        final String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        final Map<String, String> environment = new HashMap<>();
        final boolean throwAway = "github-hosted".equals(System.getenv("RUNNER_ENVIRONMENT"));
        if (os.contains("linux")) {
            final Path keyfile = temp.resolve("config/glib-2.0/settings/keyfile");
            Files.createDirectories(keyfile.getParent());
            Files.writeString(keyfile, """
                    [system/proxy]
                    mode='manual'
                    ignore-hosts=['localhost', '*.internal.example']

                    [system/proxy/http]
                    host='proxy.example'
                    port=3128
                    """);
            environment.put("GSETTINGS_BACKEND", "keyfile");
            environment.put("XDG_CONFIG_HOME", temp.resolve("config").toString());
            environment.put("XDG_CURRENT_DESKTOP", "GNOME");
        }
        final boolean sets = throwAway && !os.contains("linux");

        try {
            if (sets) {
                setSystemProxy(os);
            }
            final String jvm = output(environment, java, "-cp", jar.toString(), "app.Main");
            final String executable = output(environment, exe.toString());

            System.out.println("system proxies of " + os + ":\n" + jvm);
            assertEquals(jvm, executable);
            if (throwAway) {
                assertTrue(jvm.contains("HTTP @ proxy.example"), jvm);
            }
        } finally {
            // the runner sends its log through the proxy of the system: a proxy left behind loses the log
            if (sets) {
                removeSystemProxy(os);
            }
        }
    }

    /** A script that says which proxy to use, served by the test; only on a runner of GitHub, as it changes settings. */
    @Test
    void theProxiesOfAnAutoConfigurationScriptAreThoseThatTheJvmReads() throws Exception {
        final String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        assumeTrue("github-hosted".equals(System.getenv("RUNNER_ENVIRONMENT")) && !os.contains("linux"));
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.net.ProxySelector;
                import java.net.URI;

                public class Main {
                    public static void main(String[] args) {
                        System.setProperty("java.net.useSystemProxies", "true");
                        String[] addresses = {"http://example.com/", "https://example.com/", "http://direct.example.com/",
                                "http://build.internal.example/"};
                        for (String address : addresses) {
                            System.out.println(address + " " + ProxySelector.getDefault().select(URI.create(address)));
                        }
                    }
                }
                """), Map.of());
        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());
        final byte[] script = """
                function FindProxyForURL(url, host) {
                    if (host == "direct.example.com") return "DIRECT";
                    if (shExpMatch(host, "*.internal.example")) return "PROXY internal.example:8081";
                    return "PROXY pac.example:8080";
                }
                """.getBytes(StandardCharsets.UTF_8);
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/proxy.pac", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/x-ns-proxy-autoconfig");
            exchange.sendResponseHeaders(200, script.length);
            exchange.getResponseBody().write(script);
            exchange.close();
        });
        server.start();
        try {
            setAutoConfiguration(os, "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy.pac");
            final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

            final String jvm = output(Map.of(), java, "-cp", jar.toString(), "app.Main");
            final String executable = output(Map.of(), exe.toString());

            System.out.println("auto-configured proxies of " + os + ":\n" + jvm);
            assertEquals(jvm, executable);
            assertTrue(jvm.contains("HTTP @ pac.example"), jvm);
        } finally {
            setAutoConfiguration(os, null);
            server.stop(0);
        }
    }

    /** {@code url} null takes the script away again. */
    private static void setAutoConfiguration(final String os, final String url) throws Exception {
        if (os.contains("windows")) {
            final String key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
            if (url != null) {
                output(Map.of(), "reg", "add", key, "/v", "AutoConfigURL", "/d", url, "/f");
            } else {
                output(Map.of(), "reg", "delete", key, "/v", "AutoConfigURL", "/f");
            }
            return;
        }
        for (final String service : output(Map.of(), "networksetup", "-listallnetworkservices").lines().skip(1).toList()) {
            final String name = service.startsWith("*") ? service.substring(1) : service;
            if (url != null) {
                // a proxy set by hand would stand before the script
                output(Map.of(), "sudo", "-n", "networksetup", "-setwebproxystate", name, "off");
                output(Map.of(), "sudo", "-n", "networksetup", "-setsecurewebproxystate", name, "off");
                output(Map.of(), "sudo", "-n", "networksetup", "-setautoproxyurl", name, url);
            } else {
                output(Map.of(), "sudo", "-n", "networksetup", "-setautoproxystate", name, "off");
            }
        }
    }

    private static void removeSystemProxy(final String os) throws Exception {
        if (os.contains("windows")) {
            final String key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
            output(Map.of(), "reg", "add", key, "/v", "ProxyEnable", "/t", "REG_DWORD", "/d", "0", "/f");
            output(Map.of(), "reg", "delete", key, "/v", "ProxyServer", "/f");
            output(Map.of(), "reg", "delete", key, "/v", "ProxyOverride", "/f");
            return;
        }
        for (final String service : output(Map.of(), "networksetup", "-listallnetworkservices").lines().skip(1).toList()) {
            final String name = service.startsWith("*") ? service.substring(1) : service;
            output(Map.of(), "sudo", "-n", "networksetup", "-setwebproxystate", name, "off");
            output(Map.of(), "sudo", "-n", "networksetup", "-setsecurewebproxystate", name, "off");
            output(Map.of(), "sudo", "-n", "networksetup", "-setproxybypassdomains", name, "Empty");
        }
    }

    /** Only for a machine that is thrown away: it changes the settings of the system. */
    private void setSystemProxy(final String os) throws Exception {
        if (os.contains("windows")) {
            final String key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
            output(Map.of(), "reg", "add", key, "/v", "ProxyEnable", "/t", "REG_DWORD", "/d", "1", "/f");
            output(Map.of(), "reg", "add", key, "/v", "ProxyServer", "/d", "proxy.example:3128", "/f");
            output(Map.of(), "reg", "add", key, "/v", "ProxyOverride", "/d", "*.internal.example;direct.;<local>", "/f");
            return;
        }
        for (final String service : output(Map.of(), "networksetup", "-listallnetworkservices").lines().skip(1).toList()) {
            final String name = service.startsWith("*") ? service.substring(1) : service;
            output(Map.of(), "sudo", "-n", "networksetup", "-setwebproxy", name, "proxy.example", "3128");
            output(Map.of(), "sudo", "-n", "networksetup", "-setsecurewebproxy", name, "proxy.example", "3128");
            output(Map.of(), "sudo", "-n", "networksetup", "-setproxybypassdomains", name, "*.internal.example", "localhost",
                    "direct.example.com");
        }
    }

    private static String output(final Map<String, String> environment, final String... command) throws Exception {
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        final Process process = builder.start();
        final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), output);
        assertEquals(0, process.exitValue(), output);
        return output.replace("\r\n", "\n");
    }

    @Test
    void arraycopyAndTheTypesOfArraysBehaveAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.io.Serializable;

                public class Main {
                    static void copy(Object from, int fromIndex, Object to, int toIndex, int length) {
                        try {
                            System.arraycopy(from, fromIndex, to, toIndex, length);
                            System.out.println("copied");
                        } catch (RuntimeException e) {
                            System.out.println(e.getClass().getName() + ": " + e.getMessage());
                        }
                    }

                    public static void main(String[] args) {
                        copy(new int[1], 0, new long[1], 0, 1);
                        copy(new int[1], 0, new Object[1], 0, 0);
                        copy(new String[1], 0, new int[1], 0, 1);
                        copy("x", 0, new long[1], 0, 1);
                        copy(new long[1], 0, new Main(), 0, 1);
                        copy(new Object[] {"a", 1}, 0, new String[2], 0, 2);
                        copy(new int[1], -1, new int[1], 0, 1);
                        copy(new int[1], 0, new int[1], -1, 1);
                        copy(new String[1], 0, new Object[1], 0, -1);
                        copy(new int[1], 0, new int[1], 0, 2);
                        copy(new byte[2], 0, new byte[1], 0, 2);
                        copy(new int[1], 1, new int[1], 1, 0);
                        Object[] values = {new int[1], new String[1], "text"};
                        for (Object value : values) {
                            System.out.println((value instanceof Serializable) + " " + (value instanceof Cloneable)
                                    + " " + Serializable.class.isInstance(value) + " " + Cloneable.class.isInstance(value)
                                    + " " + Comparable.class.isInstance(value));
                        }
                    }
                }
                """), Map.of());
        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());
        final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        assertEquals(output(Map.of(), java, "-cp", jar.toString(), "app.Main"), output(Map.of(), exe.toString()));
    }

    @Test
    void aClassThatIsNotOnTheClassPathThrowsAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    public static void main(String[] args) {
                        try {
                            lib.Lib.hello();
                        } catch (NoClassDefFoundError e) {
                            System.out.println("static " + e.getMessage());
                        }
                        try {
                            new lib.Lib();
                        } catch (NoClassDefFoundError e) {
                            System.out.println("new " + e.getMessage());
                        }
                    }
                }
                """, "lib/Lib.java", """
                package lib;

                public class Lib {
                    public static void hello() {
                    }
                }
                """), Map.of(), "lib/");

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("static lib/Lib\nnew lib/Lib\n", run(exe));
        // It does what the JVM does, so it is no difference.
        final Path report = temp.resolve("bin/hello.differences.txt");
        assertTrue(!Files.exists(report) || !Files.readString(report).contains("lib.Lib"));
    }

    @Test
    void theLanguageIsThatOfTheSystemAndIncludedLanguagesAreWrittenAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.time.LocalDate;
                import java.time.format.DateTimeFormatter;
                import java.util.Locale;

                public class Main {
                    public static void main(String[] args) {
                        System.out.println(Locale.getDefault().getLanguage() + " " + Locale.getDefault(Locale.Category.FORMAT).getLanguage());
                        System.out.println(String.format(Locale.GERMANY, "%,.2f", 1234567.5));
                        System.out.println(DateTimeFormatter.ofPattern("d MMMM", Locale.GERMANY).format(LocalDate.of(2026, 3, 1)));
                        System.out.println(String.format(Locale.US, "%,.2f", 1234567.5));
                    }
                }
                """), Map.of());

        final Path exe = build(0, "--include-locales", "de-DE", "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals(Locale.getDefault().getLanguage() + " " + Locale.getDefault(Locale.Category.FORMAT).getLanguage() + "\n"
                + "1.234.567,50\n1 M\u00e4rz\n1,234,567.50\n", run(exe));
    }

    @Test
    void floatingPointNumbersConvertToIntegersAsTheJvmDoes() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    static double[] values = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e19, -1e19, -2.9};

                    public static void main(String[] args) {
                        for (double d : values) {
                            float f = (float) d;
                            System.out.println((int) d + " " + (long) d + " " + (short) d + " " + (int) (char) d + " " + (byte) d
                                    + " " + (int) f + " " + (long) f);
                        }
                    }
                }
                """), Map.of());

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        final String high = "2147483647 9223372036854775807 -1 65535 -1 2147483647 9223372036854775807\n";
        final String low = "-2147483648 -9223372036854775808 0 0 0 -2147483648 -9223372036854775808\n";
        assertEquals("0 0 0 0 0 0 0\n" + high + low + "2147483647 9223372036854775807 -1 65535 -1 2147483647 9223372036854775807\n" + low
                + "-2 -2 -2 65534 -2 -2 -2\n", run(exe));
    }

    @Test
    void objectsArraysAndTextsBehaveAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    record Pair(char left, float right) {}
                    static class Box { int f; }
                    static Object[] nothing = {null};
                    static int[] negative = {-1};

                    static String thrown(Runnable action) {
                        try {
                            action.run();
                            return "none";
                        } catch (RuntimeException e) {
                            return e.getClass().getSimpleName();
                        }
                    }

                    public static void main(String[] args) {
                        System.out.println(thrown(() -> new int[negative[0]].clone()));
                        System.out.println(thrown(() -> ((Box) nothing[0]).f = 1));
                        System.out.println(thrown(() -> System.out.println(((int[]) nothing[0]).length)));
                        System.out.println(thrown(() -> nothing[0].getClass()));
                        for (int i = 0; i < 1; i++) {
                            int[] numbers = new int[1];
                            numbers[0] = (char) negative[0];
                            System.out.println(numbers[0]);
                        }
                        try {
                            Object[] objects = new Object[1];
                            objects[negative[0]] = null;
                        } catch (RuntimeException e) {
                            System.out.println(e.getClass().getSimpleName());
                        }
                        char c = 'q';
                        System.out.println("v=" + c + " " + new Pair(c, 1.5f) + " " + new Pair(c, 1.5f).hashCode() + " " + Double.MIN_VALUE);
                    }
                }
                """), Map.of());

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("NegativeArraySizeException\nNullPointerException\nNullPointerException\nNullPointerException\n65535\n"
                + "ArrayIndexOutOfBoundsException\nv=q Pair[left=q, right=1.5] " + (31 * 'q' + Float.hashCode(1.5f)) + " 4.9E-324\n", run(exe));
    }

    @Test
    void storesCastsAndNullReferencesThrowAsOnTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    static class Box { int f; int[] a; String s; }
                    static class Names<T> extends java.util.ArrayList<T> { }

                    static void thrown(Runnable action) {
                        try {
                            action.run();
                            System.out.println("none");
                        } catch (RuntimeException e) {
                            System.out.println(e.getClass().getSimpleName() + ": " + e.getMessage());
                        }
                    }

                    static Object id(Object o) {
                        return o;
                    }

                    public static void main(String[] args) {
                        Box box = new Box();
                        Box none = (Box) id(null);
                        thrown(() -> { Object[] o = new String[1]; o[0] = id(1); });
                        thrown(() -> { Object[] o = new CharSequence[2]; o[0] = "s"; o[1] = null; });
                        thrown(() -> { Object[] o = new Number[1]; o[0] = id(1); });
                        thrown(() -> { Object[] o = new Comparable<?>[1]; o[0] = id("s"); });
                        thrown(() -> { Object[] o = new String[1]; o[0] = new int[1]; });
                        // objects that the runtime makes itself: the generic types and the main thread
                        thrown(() -> {
                            java.lang.reflect.Type[] types = new java.lang.reflect.Type[2];
                            types[0] = Names.class.getTypeParameters()[0];
                            types[1] = Names.class.getGenericSuperclass();
                            System.out.println(((java.lang.reflect.Type) id(types[0])) != null);
                            System.out.println(((java.lang.reflect.ParameterizedType) id(types[1])) != null);
                        });
                        thrown(() -> { Runnable[] r = new Runnable[1]; r[0] = Thread.currentThread(); });
                        String[] target = new String[2];
                        thrown(() -> System.arraycopy(new Object[] {"a", 1}, 0, target, 0, 2));
                        System.out.println(target[0]);
                        thrown(() -> System.out.println(((int[]) id(box)).length));
                        thrown(() -> System.out.println(((String[]) id("s")).length));
                        thrown(() -> ((String) id(new int[1])).length());
                        thrown(() -> System.out.println(((Class<?>) id("s")).getName()));
                        thrown(() -> none.f = 1);
                        thrown(() -> System.out.println(none.f));
                        thrown(() -> box.a[0] = 1);
                        thrown(() -> System.out.println(box.a.length));
                        thrown(() -> box.s.length());
                        char zero = (char) args.length;
                        String joined = "q" + zero + "r";
                        System.out.println(joined.length() + " " + (int) joined.charAt(1));
                    }
                }
                """), Map.of("META-INF/native-image/test/reflect-config.json",
                "[ { \"name\": \"app.Main$Names\", \"allDeclaredMethods\": true } ]"));

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        assertEquals(output(Map.of(), java, "-cp", jar.toString(), "app.Main"), output(Map.of(), exe.toString()));
    }

    @Test
    void theMessagesOfNullPointerAndClassCastExceptionsAreThoseOfTheJvm() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                import java.util.*;

                public class Main {
                    static class Node { Node next; int value; String name; int[] data; Node[] kids; long[][] grid;
                        Node get() { return next; } static Node none() { return null; } void take(String s, int[] a, Object o, long l) {} }
                    interface Shape { int area(); }
                    static final class Square implements Shape { public int area() { return 1; } }
                    static Node shared;
                    static int[] ints;
                    static String text;
                    static Object lock;

                    static void run(Runnable r) {
                        try { r.run(); System.out.println("no exception"); }
                        catch (RuntimeException e) { System.out.println(e.getClass().getSimpleName() + ": " + e.getMessage()); }
                    }

                    static void param(Node n, long skip, Node m) { m.value++; }
                    static void reassigned(Node n) { n = null; n.value = 1; }
                    void self() { shared.next.take(null, null, null, 0); }

                    static void cases() {
                        Node a = new Node();
                        Node z = null;
                        run(() -> z.value = 1);
                        run(() -> System.out.println(a.next.value));
                        run(() -> a.next.next = null);
                        run(() -> a.next.next.next = null);
                        run(() -> System.out.println(a.get().value));
                        run(() -> System.out.println(Node.none().name.length()));
                        run(() -> shared.get());
                        run(() -> System.out.println(ints[0]));
                        run(() -> ints[1] = 2);
                        run(() -> System.out.println(ints.length));
                        run(() -> System.out.println(a.data[3]));
                        run(() -> System.out.println(a.kids[1].value));
                        run(() -> { a.kids = new Node[3]; int i = 2; a.kids[i].value = 4; });
                        run(() -> System.out.println(a.kids[a.value].name));
                        run(() -> System.out.println(a.kids[a.kids.length - 1].name));
                        run(() -> System.out.println(a.grid[0][1]));
                        run(() -> { a.grid = new long[2][]; a.grid[1][0] = 5; });
                        run(() -> System.out.println(text.charAt(0)));
                        run(() -> a.take(text.trim(), null, null, 0));
                        run(() -> { Node n = a.next; n.take("x", new int[0], n, 1L); });
                        run(() -> { Integer boxed = null; int v = boxed; });
                        run(() -> { List<String> list = null; list.add("x"); });
                        run(() -> { Shape s = null; s.area(); });
                        run(() -> { Object o = null; System.out.println(o.hashCode()); });
                        run(() -> { Object[] os = null; os[0] = "x"; });
                        run(() -> { char[] c = null; System.out.println(c[0]); });
                        run(() -> { byte[] c = null; c[0] = 1; });
                        run(() -> { double[] c = null; System.out.println(c[0]); });
                        run(() -> { short[] c = null; c[0] = 1; });
                        run(() -> { RuntimeException e = null; throw e; });
                        run(() -> { throw null; });
                        run(() -> { synchronized (lock) { System.out.println(); } });
                        run(() -> param(a, 1L, null));
                        run(() -> reassigned(a));
                        run(() -> new Main().self());
                        run(() -> { String s = a.value > 0 ? "a" : null; s.length(); });
                        run(() -> { String s = (String) null; ((CharSequence) s).length(); });
                        run(() -> { Map<String, Integer> m = new HashMap<>(); int v = m.get("q"); });
                        run(() -> System.out.println(a.name.toUpperCase().isEmpty()));
                        Object o = "text";
                        run(() -> System.out.println((Integer) o));
                        run(() -> System.out.println((Node) o));
                        run(() -> System.out.println((Shape) o));
                        Object n = new Node();
                        run(() -> System.out.println((String) n));
                        run(() -> System.out.println((Shape) n));
                        run(() -> System.out.println((java.sql.Date) o));
                        Object arr = new int[1];
                        run(() -> System.out.println((String) arr));
                        run(() -> System.out.println((long[]) arr));
                        Object objs = new Object[1];
                        run(() -> System.out.println((String[]) objs));
                        run(() -> System.out.println((Node[]) objs));
                        run(() -> System.out.println(((Node[]) (Object) new String[0]).length));
                    }

                    public static void main(String[] args) { System.out.println(new Square().area()); cases(); }
                }
                """), Map.of());
        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());
        final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        assertEquals(output(Map.of(), java, "-cp", jar.toString(), "app.Main"), output(Map.of(), exe.toString()));
    }

    @Test
    void aClassInTheDefaultPackageLinksWithMethodsThatNothingImplements() throws Exception {
        final Path jar = jar("Main", Map.of("Main.java", """
                public class Main {
                    interface Shape { int area(); default int twice() { return 2; } }
                    static abstract class Base { abstract int size(); }
                    static final class Only { int v; private int secret() { return 1; } final int fixed() { return 2; } int plain() { return 3; } }
                    static native void missing();
                    static Shape shape;
                    static Base base;
                    static Only only;

                    static void run(Runnable r) {
                        try { r.run(); System.out.println("no exception"); }
                        catch (NullPointerException e) { System.out.println(e.getMessage()); }
                    }

                    public static void main(String[] args) {
                        run(() -> shape.area());
                        run(() -> shape.twice());
                        run(() -> base.size());
                        run(() -> only.secret());
                        run(() -> only.fixed());
                        run(() -> only.plain());
                        if (args.length > 0) missing();
                    }
                }
                """), Map.of());
        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());
        final String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        assertEquals(output(Map.of(), java, "-cp", jar.toString(), "Main"), output(Map.of(), exe.toString()));
    }

    @Test
    void aMethodCalledInitIsNotTheConstructor() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    interface Lifecycle {
                        default void init() { System.out.println("default init"); }
                        default void init(int n) { System.out.println("default init " + n); }
                    }
                    static class Plain implements Lifecycle { }
                    static class WithConstructor implements Lifecycle {
                        WithConstructor() { System.out.println("constructor"); }
                    }
                    static class Own {
                        int x;
                        Own() { x = 1; }
                        void init() { x += 10; }
                        void init(int n) { x += n; }
                    }
                    static class Sub extends Own { }
                    static class Base { void init() { System.out.println("base init"); } }
                    static class Middle extends Base { }
                    static class Leaf extends Middle {
                        @Override void init() { System.out.println("leaf init"); super.init(); }
                    }
                    static class Static {
                        static int n;
                        Static() { n += 1; }
                        static void init() { n += 100; }
                    }
                    interface Initer { void init(); }

                    public static void main(String[] args) throws java.io.IOException {
                        Plain plain = new Plain();
                        plain.init();
                        plain.init(5);
                        WithConstructor built = new WithConstructor();
                        built.init();
                        Sub sub = new Sub();
                        sub.init();
                        sub.init(100);
                        System.out.println(sub.x);
                        new Leaf().init();
                        new Static();
                        Static.init();
                        Initer lambda = () -> System.out.println("lambda");
                        lambda.init();
                        Initer reference = Static::init;
                        reference.init();
                        System.out.println(Static.n);
                        // a file lock calls a static native method of the JDK that is called init
                        java.nio.file.Path file = java.nio.file.Files.createTempFile("lock", null);
                        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE);
                             var lock = channel.tryLock()) {
                            System.out.println(lock.isValid());
                        }
                        java.nio.file.Files.delete(file);
                    }
                }
                """), Map.of());

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("""
                default init
                default init 5
                constructor
                default init
                111
                leaf init
                base init
                lambda
                201
                true
                """, run(exe));
    }

    @Test
    void pgoTrainRunsTheWholeCycleAndTheProgramStillWorks() throws Exception {
        assumeTrue(NativeImage.findProfdata() != null, "needs llvm-profdata (PATH or NABU_LLVM_PROFDATA)");
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    public static void main(String[] args) {
                        long sum = 0;
                        for (int i = 0; i < 1000; i++) {
                            sum += i % 7;
                        }
                        System.out.println("pgo " + sum + " " + args.length);
                    }
                }
                """), Map.of());
        final String train = NativeImage.executableSuffix().isEmpty() ? "\"$NABU_PGO_EXE\" a" : "%NABU_PGO_EXE% a";

        final Path exe = build(0, "--pgo-train", train, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("pgo 2997 1\n", run(exe, "x"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("PGO 4/4"), out.toString(StandardCharsets.UTF_8));
        assertTrue(!Files.exists(temp.resolve("bin/.nabu-pgo-hello")), "the profile directory is removed");
        assertTrue(Files.isRegularFile(temp.resolve("bin/hello.profdata")), "the profile is kept");
    }

    @Test
    void aStaticExecutableRunsWithoutTheToolchainOnThePath() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    public static void main(String[] args) {
                        System.out.println("static " + args.length);
                    }
                }
                """), Map.of());

        final Path exe = build(0, "--static", "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertTrue(Files.isRegularFile(exe));
        final Process process = new ProcessBuilder(exe.toString(), "a").redirectErrorStream(true).start();
        final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        assertEquals("static 1\n", output);
    }

    @Test
    void serviceLoaderFindsTheProvidersOfTheServicesFiles() throws Exception {
        final Path jar = jar("app.Main", Map.of(
                "app/Greeter.java", """
                        package app;

                        public interface Greeter {
                            String greet(String name);
                        }
                        """,
                "app/Polite.java", """
                        package app;

                        public class Polite implements Greeter {
                            public String greet(String name) {
                                return "Good day, " + name;
                            }
                        }
                        """,
                "app/Casual.java", """
                        package app;

                        public class Casual implements Greeter {
                            public String greet(String name) {
                                return "Hi " + name;
                            }
                        }
                        """,
                "app/Main.java", """
                        package app;

                        import java.util.ServiceLoader;

                        public class Main {
                            public static void main(String[] args) {
                                int count = 0;
                                for (Greeter greeter : ServiceLoader.load(Greeter.class)) {
                                    System.out.println(greeter.greet("Nabu"));
                                    count++;
                                }
                                System.out.println(count + " providers");
                            }
                        }
                        """),
                Map.of("META-INF/services/app.Greeter", "# the greeters\napp.Polite\napp.Casual # informal\n"));

        final Path exe = build(0, "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertEquals("Good day, Nabu\nHi Nabu\n2 providers\n", run(exe));
    }

    @Test
    void strictFailsOnANativeMethodOfTheProgram() throws Exception {
        final Path jar = jar("app.Main", Map.of("app/Main.java", """
                package app;

                public class Main {
                    static native int answer();

                    public static void main(String[] args) {
                        System.out.println(args.length > 5 ? answer() : 0);
                    }
                }
                """), Map.of());

        build(1, "--strict", "-d", temp.resolve("bin").toString(), "-jar", jar.toString());

        assertTrue(err.toString(StandardCharsets.UTF_8).contains("app.Main_answer"), err.toString(StandardCharsets.UTF_8));
        assertTrue(!Files.exists(temp.resolve("bin/hello" + NativeImage.executableSuffix())));
    }

    @Test
    void aMissingMainClassIsReportedBeforeTheBuild() {
        final int exit = NativeImage.run(List.of("-cp", temp.toString(), "no.Such"),
                new PrintStream(out), new PrintStream(err, true, StandardCharsets.UTF_8));

        assertEquals(2, exit);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("no.Such not found"));
    }

    private Path build(final int expectedExit, final String... args) {
        final int exit = NativeImage.run(List.of(args),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(expectedExit, exit, err.toString(StandardCharsets.UTF_8));
        return temp.resolve("bin").resolve("hello" + NativeImage.executableSuffix());
    }

    /** Compiles the sources with javac and puts the classes and the resources in {@code hello.jar}. */
    private Path jar(final String mainClass, final Map<String, String> sources, final Map<String, String> resources)
            throws IOException {
        return jar(mainClass, sources, resources, null);
    }

    /** @param leftOut a prefix of classes that are compiled but not put in the jar, or null */
    private Path jar(final String mainClass, final Map<String, String> sources, final Map<String, String> resources,
                     final String leftOut) throws IOException {
        final String gcc = Linker.resolveCompiler("gcc");
        assumeTrue(!gcc.equals("gcc") && Files.isExecutable(Path.of(gcc)),
                "no gcc: set -Dnabu.gcc=<path> or -Dnabu.toolchain.bin=<dir>");
        final var javac = ToolProvider.getSystemJavaCompiler();
        assumeTrue(javac != null, "needs a JDK");

        final Path src = temp.resolve("src");
        final Path classes = Files.createDirectories(temp.resolve("classes"));
        final List<String> javacArgs = new ArrayList<>(List.of("-d", classes.toString()));
        for (final var source : new LinkedHashMap<>(sources).entrySet()) {
            final Path file = src.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            javacArgs.add(file.toString());
        }
        assertEquals(0, javac.run(null, null, null, javacArgs.toArray(String[]::new)));

        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, mainClass);
        final Path jar = temp.resolve("hello.jar");
        try (var jarOut = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var walk = Files.walk(classes)) {
            for (final Path file : walk.filter(Files::isRegularFile).toList()) {
                if (leftOut != null && classes.relativize(file).toString().replace('\\', '/').startsWith(leftOut)) {
                    continue;
                }
                jarOut.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                jarOut.write(Files.readAllBytes(file));
                jarOut.closeEntry();
            }
            for (final var resource : resources.entrySet()) {
                jarOut.putNextEntry(new JarEntry(resource.getKey()));
                jarOut.write(resource.getValue().getBytes(StandardCharsets.UTF_8));
                jarOut.closeEntry();
            }
        }
        return jar;
    }

    private String run(final Path exe, final String... args) throws Exception {
        assertTrue(Files.isRegularFile(exe), "no executable " + exe + "\n" + out.toString(StandardCharsets.UTF_8));
        final List<String> command = new ArrayList<>(List.of(exe.toString()));
        command.addAll(List.of(args));
        final var pb = new ProcessBuilder(command).redirectErrorStream(true);
        final Path bin = Path.of(Linker.resolveCompiler("gcc")).toAbsolutePath().getParent();
        if (bin != null) {
            pb.environment().keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst()
                    .ifPresent(k -> pb.environment().compute(k, (key, v) -> bin + File.pathSeparator + v));
        }
        final Process process = pb.start();
        final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        assertTrue(process.waitFor(60, TimeUnit.SECONDS));
        return output;
    }
}
