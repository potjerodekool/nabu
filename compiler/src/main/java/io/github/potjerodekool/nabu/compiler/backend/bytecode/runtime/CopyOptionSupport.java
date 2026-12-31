package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

import java.nio.file.CopyOption;
import java.nio.file.StandardCopyOption;

/**
 * What the substituted {@code Files.copy} and {@code Files.move} ask about their options. Not a method of
 * {@code FilesSubstitution}: a copied body calls the JDK class it is in, and {@code Files} has no such method.
 */
public final class CopyOptionSupport {

    private CopyOptionSupport() {
    }

    public static boolean replaceExisting(final CopyOption[] options) {
        for (final CopyOption option : options) {
            if (option == StandardCopyOption.REPLACE_EXISTING) {
                return true;
            }
        }
        return false;
    }
}
