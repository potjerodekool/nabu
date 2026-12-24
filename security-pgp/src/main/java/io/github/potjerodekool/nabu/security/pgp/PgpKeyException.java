package io.github.potjerodekool.nabu.security.pgp;

/** Key data that cannot be read, or that does not hold the key it should. The message never holds key material. */
public final class PgpKeyException extends RuntimeException {

    public PgpKeyException(final String message) {
        super(message);
    }

    public PgpKeyException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
