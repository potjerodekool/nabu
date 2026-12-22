package io.github.potjerodekool.nabu.security.policy;

import java.time.Instant;
import java.util.Map;

/** Gives the tests of other packages the package-private timestamp of the command. */
public final class SecurityCommandAccess {

    private SecurityCommandAccess() {
    }

    public static Instant timestamp(final Map<String, String> environment) {
        return SecurityCommand.timestamp(environment);
    }
}
