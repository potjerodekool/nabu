package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.SecurityDefaults;

import java.io.File;

/**
 * The JDK reads the master {@code java.security} file of {@code $JAVA_HOME}, which a native executable does not have:
 * {@link SecurityDefaults} instead. JDK 25 does that in {@code Security.SecPropLoader.loadMaster}, JDK 21 in
 * {@code Security.loadProps}.
 */
public final class SecurityPropertiesSubstitution {

    private SecurityPropertiesSubstitution() {
    }

    private static void loadMaster() {
        SecurityDefaults.apply();
    }

    private static boolean loadProps(final File file, final String extra, final boolean override) {
        // without a file: the properties of -Djava.security.properties, which are not read here
        if (file != null) {
            SecurityDefaults.apply();
        }
        return true;
    }

    /** JDK 21: tells a SecurityManager that the list of restricted packages changed; there is none, nor module layers. */
    private static void invalidateSMCache(final String key) {
    }
}
