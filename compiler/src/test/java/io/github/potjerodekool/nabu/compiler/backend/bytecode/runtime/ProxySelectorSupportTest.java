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
        final String settings = "windows\nproxy.example:3128\n*.internal.example;build <local>";

        assertEquals("[HTTP @ proxy.example:3128]", choose(settings, "http", "example.com"));
        assertEquals("[HTTP @ proxy.example:3128]", choose(settings, "https", "example.com"));
        assertEquals("[SOCKS @ proxy.example:3128]", choose(settings, "socks", "example.com"));
        assertEquals("direct", choose(settings, "http", "builder.example.com"));
        assertEquals("direct", choose(settings, "http", "intranet"));
        // as the JDK: * is no wildcard
        assertEquals("[HTTP @ proxy.example:3128]", choose(settings, "http", "a.internal.example"));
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
    void theProxiesOfMacOsAndLinuxComeAsUris() {
        assertEquals("[HTTP @ web:8080, SOCKS @ tunnel:1080]",
                choose("uris\nhttp://user@web:8080\nsocks5://tunnel\ndirect://", "http", "example.com"));
        assertEquals("direct", choose("uris\ndirect://", "http", "example.com"));
    }

    @Test
    void theDirectConnectionThatMacOsListsIsKept() {
        assertEquals("[HTTP @ proxy.example:3128, DIRECT]",
                choose("uris\nhttp://proxy.example:3128\nnone://", "http", "example.com"));
    }
}
