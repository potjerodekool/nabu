package io.github.potjerodekool.nabu.security.policy;

/**
 * A key that the policy says may sign what a group publishes ({@code [[security.dependencies.signature-keys]]}): the same statement as a {@code pin} line of
 * {@code nabu.lock}, but made once by the organization (or the project) for every build that the policy covers.
 *
 * @param group       the group id, matched exactly
 * @param fingerprint the full fingerprint of the primary OpenPGP key: 40 lower case hexadecimal characters
 * @param reason      why this key (for example where the fingerprint was compared), or null
 */
public record KeyPin(String group, String fingerprint, String reason) {
}
