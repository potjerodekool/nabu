package io.github.potjerodekool.nabu.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The proxy of the environment becomes the properties that the JDK reads. */
class ProxySettingsTest {

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private Properties apply(final Properties properties, final Map<String, String> environment) {
        ProxySettings.apply(properties, environment, new PrintStream(err));
        return properties;
    }

    @Test
    void theVariablesBecomePropertiesAndASetPropertyWins() {
        final var properties = apply(new Properties(), Map.of("HTTPS_PROXY", "http://proxy.example:3128", "http_proxy", "other.example:8080",
                "NO_PROXY", "intern.example, .corp.example,host:8443"));
        assertEquals("proxy.example", properties.getProperty("https.proxyHost"));
        assertEquals("3128", properties.getProperty("https.proxyPort"));
        assertEquals("other.example", properties.getProperty("http.proxyHost"));
        assertEquals("8080", properties.getProperty("http.proxyPort"));
        assertEquals("localhost|127.*|[::1]|intern.example|*.intern.example|corp.example|*.corp.example|host|*.host", properties.getProperty("http.nonProxyHosts"));

        final var set = new Properties();
        set.setProperty("https.proxyHost", "mine.example");
        assertEquals("mine.example", apply(set, Map.of("HTTPS_PROXY", "http://proxy.example:3128")).getProperty("https.proxyHost"));
        assertNull(set.getProperty("https.proxyPort"));
        assertEquals("*", ProxySettings.nonProxyHosts("a.example,*"));
        assertEquals("", err.toString());
    }

    @Test
    void nothingWithoutAProxyAndAPasswordIsNeverShown() {
        assertTrue(apply(new Properties(), Map.of("NO_PROXY", "a.example")).isEmpty());
        final var signIn = apply(new Properties(), Map.of("HTTPS_PROXY", "http://me:hunter2@proxy.example"));
        assertEquals("proxy.example", signIn.getProperty("https.proxyHost"));
        assertEquals("80", signIn.getProperty("https.proxyPort"));
        assertTrue(apply(new Properties(), Map.of("HTTPS_PROXY", "socks5://me:hunter2@proxy.example:1080")).isEmpty());
        assertTrue(apply(new Properties(), Map.of("HTTPS_PROXY", "http://me:hunter2 @x")).isEmpty());
        assertTrue(err.toString().contains("HTTPS_PROXY has a user name"), err.toString());
        assertFalse(err.toString().contains("hunter2"), err.toString());
    }
}
