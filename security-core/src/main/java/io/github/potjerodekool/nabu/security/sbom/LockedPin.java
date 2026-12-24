package io.github.potjerodekool.nabu.security.sbom;

/**
 * One {@code pin} line of {@code nabu.lock}: the key that may sign what a group publishes.
 *
 * @param group       the group id, matched exactly ({@code org.apache} does not cover {@code org.apache.commons})
 * @param fingerprint the full fingerprint of the primary OpenPGP key: 40 lower case hexadecimal characters
 */
public record LockedPin(String group, String fingerprint) implements Comparable<LockedPin> {

    @Override
    public int compareTo(final LockedPin other) {
        final int byGroup = group.compareTo(other.group);
        return byGroup != 0 ? byGroup : fingerprint.compareTo(other.fingerprint);
    }
}
