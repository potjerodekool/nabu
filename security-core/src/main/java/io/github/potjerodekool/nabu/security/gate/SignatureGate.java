package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.SignatureExemption;
import io.github.potjerodekool.nabu.security.policy.SignatureMode;
import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.SignatureCheck;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the gate does with the OpenPGP signatures of dependencies ({@code dependencies.require-signature}); the check itself is {@link SignatureCheck} (offline, from what
 * the build kept, the pins of {@code nabu.lock} and the keys that were fetched; <b>the gate never fetches a key or a signature</b>).
 *
 * <ul>
 *   <li>{@code off}: nothing is checked and nothing is said.</li>
 *   <li>{@code warn}: everything that is not {@code VERIFIED} or {@code EXCEPTED} is a warning.</li>
 *   <li>{@code fail}: a signature that is {@code BAD} fails the gate (only a signature exception for that artifact changes it); what cannot be checked ({@code UNSIGNED},
 *       {@code NOT_PINNED}, {@code KEY_MISSING}, {@code UNKNOWN}) makes it INCOMPLETE, never a pass, and says which command fixes it.</li>
 * </ul>
 *
 * An exception that ends later than {@code exception-policy.max-days} from today does not count, and is a warning. An exception that has ended does not count either (the
 * check says so).
 */
final class SignatureGate {

    private SignatureGate() {
    }

    static void run(final Path projectDirectory, final Path repository, final Path nabuHome, final EffectivePolicy policy, final Instant now,
                    final List<String> failures, final java.util.Set<String> incomplete, final List<String> warnings, final List<String> notes) {
        final var mode = policy.requireDependencySignature();
        if (mode == SignatureMode.OFF) {
            return;
        }
        final var today = now.atZone(ZoneOffset.UTC).toLocalDate();
        final var exemptions = new ArrayList<SignatureExemption>();
        for (final var sourced : policy.signatureExemptions()) {
            final var e = sourced.exemption();
            if (e.expires().isAfter(today.plusDays(policy.maxExceptionDays()))) {
                warnings.add("the signature exception for " + e.artifact() + " ends on " + e.expires() + ", more than exception-policy.max-days (" + policy.maxExceptionDays()
                        + ") from today, and does not count (" + sourced.origin() + ")");
            } else {
                exemptions.add(e);
            }
        }
        byte[] keyring = null;
        if (policy.dependencyKeyring() != null) {
            try {
                keyring = Files.readAllBytes(Path.of(policy.dependencyKeyring()));
            } catch (final IOException | RuntimeException e) {
                incomplete.add("the keyring dependencies.keyring = " + policy.dependencyKeyring() + " cannot be read, so keys that are only there cannot be used: " + e.getMessage());
            }
        }
        final List<SignatureCheck.Entry> entries;
        try {
            entries = SignatureCheck.check(projectDirectory, repository, new KeyStore(nabuHome), keyring, exemptions, today);
        } catch (final RuntimeException e) {
            incomplete.add("the signatures of the dependencies could not be checked: " + e.getMessage());
            return;
        }
        if (entries.isEmpty()) {
            return;
        }
        int verified = 0;
        int excepted = 0;
        final var problems = new TreeMap<String, List<SignatureCheck.Entry>>();   // "STATE group" -> entries
        for (final var entry : entries) {
            switch (entry.state()) {
                case VERIFIED -> verified++;
                case EXCEPTED -> {
                    excepted++;
                    notes.add("signature of " + entry.purl() + " excepted (" + entry.underlying() + "): " + entry.detail());
                }
                default -> problems.computeIfAbsent(entry.state() + " " + entry.group(), k -> new ArrayList<>()).add(entry);
            }
        }
        notes.add("signatures of dependencies (dependencies.require-signature = " + mode.toml() + "): " + verified + " of " + entries.size() + " verified"
                + (excepted == 0 ? "" : ", " + excepted + " excepted"));
        for (final Map.Entry<String, List<SignatureCheck.Entry>> group : problems.entrySet()) {
            final var items = group.getValue();
            final var first = items.get(0);
            final var text = first.state() + ": " + (items.size() == 1 ? first.purl() + ": " + first.detail()
                    : items.size() + " artifacts of " + first.group() + " (" + first.purl() + ", ...): " + first.detail());
            if (mode == SignatureMode.WARN) {
                warnings.add(text);
            } else if (first.state() == SignatureCheck.State.BAD) {
                items.forEach(i -> failures.add("signature of " + i.purl() + " does not hold: " + i.detail()));
            } else {
                incomplete.add("signatures cannot be checked, " + text);
            }
        }
    }
}
