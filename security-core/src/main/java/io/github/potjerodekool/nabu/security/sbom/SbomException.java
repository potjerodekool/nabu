package io.github.potjerodekool.nabu.security.sbom;

/** The SBOM cannot be made; the message says why. */
public final class SbomException extends RuntimeException {

    public SbomException(final String message) {
        super(message);
    }
}
