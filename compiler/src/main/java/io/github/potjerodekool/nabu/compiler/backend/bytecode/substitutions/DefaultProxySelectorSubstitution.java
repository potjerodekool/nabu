package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ProxySelectorSupport;

import java.net.Proxy;

/**
 * The natives of {@code sun.net.spi.DefaultProxySelector} that read the proxies of the system, see
 * {@link ProxySelectorSupport}.
 */
public final class DefaultProxySelectorSubstitution {

    private DefaultProxySelectorSubstitution() {
    }

    public static boolean init() {
        return ProxySelectorSupport.supported();
    }

    public Proxy[] getSystemProxies(final String protocol, final String host) {
        return ProxySelectorSupport.proxies(protocol, host);
    }
}
