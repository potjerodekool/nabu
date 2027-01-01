package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

import org.junit.jupiter.api.Test;

import java.net.Proxy;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProxySelectorSupportTest {

    private static String choose(final String settings, final String protocol, final String host) {
        final Proxy[] proxies = ProxySelectorSupport.choose(settings, protocol, host);
        return proxies == null ? "direct" : Arrays.toString(proxies).replace("/<unresolved>", "");
    }

    @Test
    void oneProxyOfWindowsServesEveryProtocolExceptForTheHostsThatBypassIt() {
        final String settings = "windows\nproxy.example:3128\n*.internal.example;<local>";

        assertEquals("[HTTP @ proxy.example:3128]", choose(settings, "http", "example.com"));
        assertEquals("[HTTP @ proxy.example:3128]", choose(settings, "https", "example.com"));
        assertEquals("[SOCKS @ proxy.example:3128]", choose(settings, "socks", "example.com"));
        assertEquals("direct", choose(settings, "http", "Build.Internal.example"));
        assertEquals("direct", choose(settings, "http", "intranet"));
    }

    @Test
    void aProxyPerProtocolOfWindows() {
        final String settings = "windows\nhttp=web:8080;https=secure;socks=[::1]:9\n";

        assertEquals("[HTTP @ web:8080]", choose(settings, "http", "example.com"));
        assertEquals("[HTTP @ secure:443]", choose(settings, "https", "example.com"));
        assertEquals("[SOCKS @ [::1]:9]", choose(settings, "socks", "example.com"));
        assertEquals("direct", choose(settings, "ftp", "example.com"));
        assertEquals("direct", choose("windows\n\n", "http", "example.com"));
    }

    @Test
    void theProxiesOfMacOsAreThoseThatAreEnabled() {
        final String settings = "mac\nHTTPEnable=1\nHTTPProxy=web\nHTTPPort=8080\nHTTPSEnable=0\nHTTPSProxy=off"
                + "\nSOCKSEnable=1\nSOCKSProxy=tunnel\nExceptionsList=*.local;169.254/16\nExcludeSimpleHostnames=1";

        assertEquals("[HTTP @ web:8080]", choose(settings, "http", "example.com"));
        assertEquals("direct", choose(settings, "https", "example.com"));
        assertEquals("[SOCKS @ tunnel:1080]", choose(settings, "socks", "example.com"));
        assertEquals("direct", choose(settings, "http", "printer.local"));
        assertEquals("direct", choose(settings, "http", "printer"));
    }

    @Test
    void theProxiesOfGLibComeAsUris() {
        assertEquals("[HTTP @ web:8080, SOCKS @ tunnel:1080]",
                choose("uris\nhttp://user@web:8080\nsocks5://tunnel\ndirect://", "http", "example.com"));
        assertEquals("direct", choose("uris\ndirect://", "http", "example.com"));
    }
}
