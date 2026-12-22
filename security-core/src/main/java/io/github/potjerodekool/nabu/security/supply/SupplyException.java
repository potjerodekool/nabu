package io.github.potjerodekool.nabu.security.supply;

/** What was asked of the supply chain tools cannot be done; the message says why (and never contains a key). */
public final class SupplyException extends RuntimeException {

    public SupplyException(final String message) {
        super(message);
    }
}
