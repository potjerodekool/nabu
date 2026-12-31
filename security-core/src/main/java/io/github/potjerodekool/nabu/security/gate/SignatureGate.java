package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.SignatureExemption;
import io.github.potjerodekool.nabu.security.policy.SignatureMode;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedPin;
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
public final class SignatureGate {

    private SignatureGate() {
    }

    /** One line for the report: how many artifacts are in which state, e.g. {@code 120 VERIFIED, 3 UNSIGNED, 2 EXCEPTED (of 125)}. */
    static String summary(final List<SignatureCheck.Entry> entries) {
        final var counts = new java.util.EnumMap<SignatureCheck.State, Integer>(SignatureCheck.State.class);
        entries.forEach(e -> counts.merge(e.state(), 1, Integer::sum));
        final var text = new StringBuilder();
        for (final var state : SignatureCheck.State.values()) {
            if (counts.containsKey(state)) {
                text.append(text.length() == 0 ? "" : ", ").append(counts.get(state)).append(' ').append(state);
            }
        }
        return text + " (of " + entries.size() + ")";
    }

    /**
     * The states of the signatures of the artifacts of {@code nabu.lock} as the policy sees them, or an empty list if the policy does not ask for signatures
     * ({@code dependencies.require-signature = "off"}) or the keyring cannot be read (the gate says so). Used to write them into the SBOM.
     */
    public static List<SignatureCheck.Entry> entries(final Path projectDirectory, final Path nabuHome, final EffectivePolicy policy, final Instant now) {
        if (policy.requireDependencySignature() == SignatureMode.OFF) {
            return List.of();
        }
        final var today = now.atZone(ZoneOffset.UTC).toLocalDate();
        final var exemptions = policy.signatureExemptions().stream().map(s -> s.exemption())
                .filter(e -> !e.expires().isAfter(today.plusDays(policy.maxExceptionDays()))).toList();
        try {
            final byte[] keyring = policy.dependencyKeyring() == null ? null : Files.readAllBytes(Path.of(policy.dependencyKeyring()));
            return SignatureCheck.check(projectDirectory, nabuHome.resolve("repository"), new KeyStore(nabuHome), keyring, exemptions, today, policy.keyMaxAgeDays(), pinsOf(policy),
                    io.github.potjerodekool.nabu.security.supply.RevokedList.all(policy, nabuHome, now));
        } catch (final IOException | RuntimeException e) {
            return List.of();
        }
    }

    /**
     * The states of the signatures of some artifacts of {@code nabu.lock} that must be signed whatever the policy asks for the other dependencies, such as the compiler
     * plugins and their libraries, which run inside the compiler. They are checked as the gate checks dependencies: the pins of {@code nabu.lock} and of the policy, its
     * signature exceptions, its keyring and its revoked keys, when there is a policy; without one the pins of {@code nabu.lock} only.
     *
     * @param repository the local repository the build fetched into (where the {@code .asc} files are kept)
     * @param groups     the names of the groups of {@code nabu.lock} ({@code module <name>}) whose artifacts must be signed, such as {@code app:plugins}
     * @return an entry for each artifact of those groups, in the order of the lock
     * @throws IllegalStateException when the lock, the policy or the keyring cannot be read
     */
    public static List<SignatureCheck.Entry> required(final Path projectDirectory, final Path repository, final Path nabuHome, final Map<String, String> environment,
                                                      final java.util.Set<String> groups, final Instant now) {
        final var purls = new java.util.HashSet<String>();
        try {
            for (final var module : LockReader.read(projectDirectory.resolve("nabu.lock"))) {
                if (groups.contains(module.name())) {
                    module.artifacts().forEach(a -> purls.add(a.purl()));
                }
            }
        } catch (final io.github.potjerodekool.nabu.security.sbom.SbomException e) {
            throw new IllegalStateException("nabu.lock cannot be read: " + e.getMessage(), e);
        }
        if (purls.isEmpty()) {
            return List.of();
        }
        final var layers = io.github.potjerodekool.nabu.security.policy.PolicyFiles.layers(projectDirectory, nabuHome, environment);
        final EffectivePolicy policy = layers.isEmpty() ? null : io.github.potjerodekool.nabu.security.policy.PolicyResolver.resolve(layers);
        final var today = now.atZone(ZoneOffset.UTC).toLocalDate();
        List<SignatureExemption> exemptions = List.of();
        byte[] keyring = null;
        Integer maxKeyAge = null;
        List<LockedPin> policyPins = List.of();
        java.util.Set<String> revoked = java.util.Set.of();
        try {
            if (policy != null) {
                exemptions = policy.signatureExemptions().stream().map(s -> s.exemption())
                        .filter(e -> !e.expires().isAfter(today.plusDays(policy.maxExceptionDays()))).toList();
                keyring = policy.dependencyKeyring() == null ? null : Files.readAllBytes(Path.of(policy.dependencyKeyring()));
                maxKeyAge = policy.keyMaxAgeDays();
                policyPins = pinsOf(policy);
                revoked = policy.revokedDependencyKeys();
                try {
                    revoked = io.github.potjerodekool.nabu.security.supply.RevokedList.all(policy, nabuHome, now);
                } catch (final RuntimeException e) {
                    // a list that was not fetched: the keys that the policy names itself still count
                }
            }
        } catch (final IOException e) {
            throw new IllegalStateException("the keyring of the policy cannot be read: " + e.getMessage(), e);
        }
        return SignatureCheck.check(projectDirectory, repository, new KeyStore(nabuHome), keyring, exemptions, today, maxKeyAge, policyPins, revoked).stream()
                .filter(e -> purls.contains(e.purl()))
                .toList();
    }

    /**
     * The SBOM with, for every component that has a state, the properties {@code nabu:signature} (the state), {@code nabu:signing-key} (the full fingerprint of the key
     * that signed, for {@code VERIFIED}), {@code nabu:signature-excepted} (what was excepted, and {@code nabu:signature-exception-until}). Without entries the SBOM is as it was.
     */
    public static io.github.potjerodekool.nabu.security.sbom.Bom annotate(final io.github.potjerodekool.nabu.security.sbom.Bom bom, final List<SignatureCheck.Entry> entries) {
        if (entries.isEmpty()) {
            return bom;
        }
        final var byPurl = new java.util.HashMap<String, SignatureCheck.Entry>();
        entries.forEach(e -> byPurl.put(e.purl(), e));
        final var components = new ArrayList<io.github.potjerodekool.nabu.security.sbom.Component>();
        for (final var c : bom.components()) {
            final var entry = byPurl.get(c.purl());
            if (entry == null) {
                components.add(c);
                continue;
            }
            final var properties = new java.util.LinkedHashMap<String, String>(c.properties());
            properties.put("nabu:signature", entry.state().name());
            if (entry.key() != null) {
                properties.put("nabu:signing-key", entry.key());
            }
            if (entry.state() == SignatureCheck.State.EXCEPTED) {
                properties.put("nabu:signature-excepted", entry.underlying().name());
                properties.put("nabu:signature-exception-until", entry.until().toString());
            }
            components.add(new io.github.potjerodekool.nabu.security.sbom.Component(c.type(), c.bomRef(), c.group(), c.name(), c.version(), c.purl(), c.sha256(), c.scope(),
                    c.licenseName(), c.incompleteReason(), properties));
        }
        return new io.github.potjerodekool.nabu.security.sbom.Bom(bom.subject(), components, bom.dependsOn(), bom.toolName(), bom.toolVersion(), bom.timestamp(), bom.properties());
    }

    /** @return the artifacts of which the signature passed because of an exception */
    static List<SignatureCheck.Entry> run(final Path projectDirectory, final Path repository, final Path nabuHome, final EffectivePolicy policy, final Instant now,
                    final List<String> failures, final java.util.Set<String> incomplete, final List<String> warnings, final List<String> notes,
                    final Map<String, String> data) {
        final var mode = policy.requireDependencySignature();
        if (mode == SignatureMode.OFF) {
            listBroken(broken(projectDirectory, repository, nabuHome, policy, now), failures);
            return List.of();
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
        java.util.Set<String> revoked = policy.revokedDependencyKeys();
        try {
            revoked = io.github.potjerodekool.nabu.security.supply.RevokedList.all(policy, nabuHome, now);
        } catch (final RuntimeException e) {
            incomplete.add(e.getMessage() + ": without it a withdrawn key could still count");
        }
        final List<SignatureCheck.Entry> entries;
        try {
            entries = SignatureCheck.check(projectDirectory, repository, new KeyStore(nabuHome), keyring, exemptions, today, policy.keyMaxAgeDays(), pinsOf(policy), revoked);
        } catch (final RuntimeException e) {
            incomplete.add("the signatures of the dependencies could not be checked: " + e.getMessage());
            return List.of();
        }
        if (entries.isEmpty()) {
            return List.of();
        }
        int verified = 0;
        int excepted = 0;
        int notUsed = 0;
        final var problems = new java.util.EnumMap<SignatureCheck.State, List<SignatureCheck.Entry>>(SignatureCheck.State.class);
        final var exceptedEntries = new ArrayList<SignatureCheck.Entry>();
        for (final var entry : entries) {
            switch (entry.state()) {
                case VERIFIED -> verified++;
                case NOT_USED -> notUsed++;
                case EXCEPTED -> {
                    excepted++;
                    exceptedEntries.add(entry);
                }
                default -> problems.computeIfAbsent(entry.state(), k -> new ArrayList<>()).add(entry);
            }
        }
        for (final var entry : exceptedEntries.subList(0, Math.min(LISTED, exceptedEntries.size()))) {
            notes.add("signature of " + entry.purl() + " excepted (" + entry.underlying() + "): " + entry.detail());
        }
        if (exceptedEntries.size() > LISTED) {
            notes.add("and " + (exceptedEntries.size() - LISTED) + " more excepted signatures (" + ALL + ")");
        }
        notes.add("signatures of dependencies (dependencies.require-signature = " + mode.toml() + "): " + verified + " of " + entries.size() + " verified"
                + (excepted == 0 ? "" : ", " + excepted + " excepted")
                + (notUsed == 0 ? "" : ", " + notUsed + " only for running tests and not fetched by this build"));
        data.put("dependency-signatures", summary(entries));
        for (final var state : problems.entrySet()) {
            final var items = state.getValue();
            if (mode == SignatureMode.WARN) {
                warnings.add(describe(state.getKey(), items));
            } else if (state.getKey() == SignatureCheck.State.BAD) {
                listBroken(items, failures);
            } else {
                incomplete.add("signatures cannot be checked, " + describe(state.getKey(), items));
            }
        }
        return exceptedEntries;
    }

    /** A signature that does not hold is a failure of its own, so each is named (up to a number); the rest is in the command. */
    private static void listBroken(final List<SignatureCheck.Entry> items, final List<String> failures) {
        items.subList(0, Math.min(LISTED, items.size())).forEach(i -> failures.add("signature of " + i.purl() + " does not hold: " + i.detail()));
        if (items.size() > LISTED) {
            failures.add((items.size() - LISTED) + " more signatures do not hold (" + ALL + ")");
        }
    }

    /**
     * For a project without a security policy: what contradicts a key that {@code nabu.lock} pins, one line each; empty if nothing does. A pin is an explicit statement
     * about who may sign, so it counts although nobody asked for signatures.
     */
    public static List<String> brokenPinnedSignatures(final Path projectDirectory, final Path nabuHome, final Instant now) {
        final var lines = new ArrayList<String>();
        listBroken(broken(projectDirectory, nabuHome.resolve("repository"), nabuHome, null, now), lines);
        return lines;
    }

    /**
     * What is checked when signatures are not asked for ({@code dependencies.require-signature = "off"}, or no policy): only the groups that have a pinned key, and only
     * what contradicts that pin, that is a signature of other bytes or by another key, or a revoked key. What is missing (a signature, a key) says nothing here, and
     * neither does a signature that cannot be judged, for instance because the key data is old.
     */
    private static List<SignatureCheck.Entry> broken(final Path projectDirectory, final Path repository, final Path nabuHome, final EffectivePolicy policy, final Instant now) {
        final var lock = projectDirectory.resolve("nabu.lock");
        final var policyPins = policy == null ? List.<LockedPin>of() : pinsOf(policy);
        final var pins = new ArrayList<>(policyPins);
        final List<SignatureCheck.Entry> entries;
        final var store = new KeyStore(nabuHome);
        byte[] keyring = null;
        try {
            if (java.nio.file.Files.isRegularFile(lock)) {
                pins.addAll(LockReader.readPins(lock));
            }
            if (pins.isEmpty()) {
                return List.of();
            }
            final var today = now.atZone(ZoneOffset.UTC).toLocalDate();
            var revoked = java.util.Set.<String>of();
            List<SignatureExemption> exemptions = List.of();
            if (policy != null) {
                exemptions = policy.signatureExemptions().stream().map(s -> s.exemption())
                        .filter(e -> !e.expires().isAfter(today.plusDays(policy.maxExceptionDays()))).toList();
                revoked = policy.revokedDependencyKeys();
                try {
                    revoked = io.github.potjerodekool.nabu.security.supply.RevokedList.all(policy, nabuHome, now);
                } catch (final RuntimeException e) {
                    // a list that was not fetched: the keys that the policy names itself still count
                }
                if (policy.dependencyKeyring() != null && Files.isRegularFile(Path.of(policy.dependencyKeyring()))) {
                    keyring = Files.readAllBytes(Path.of(policy.dependencyKeyring()));
                }
            }
            entries = SignatureCheck.check(projectDirectory, repository, store, keyring, exemptions, today, null, policyPins, revoked);
        } catch (final IOException | RuntimeException e) {
            return List.of();   // a lock or a keyring that cannot be read is for the checks that were asked for
        }
        final var keys = keyring;
        return entries.stream()
                .filter(e -> e.state() == SignatureCheck.State.BAD)
                .filter(e -> pins.stream().anyMatch(p -> p.group().equals(e.group())))
                .filter(e -> !e.detail().startsWith("MALFORMED:") && !e.detail().startsWith("KEY_NOT_VALID_AT_SIGNING:"))
                // "another key" proves nothing while one of the keys that may sign is not here
                .filter(e -> !e.detail().startsWith("NOT_PINNED:")
                        || pins.stream().filter(p -> p.group().equals(e.group())).allMatch(p -> SignatureCheck.hasKey(p.fingerprint(), store, keys)))
                .toList();
    }

    /** The keys that the policy pins, as pins of {@code nabu.lock} are. */
    static List<io.github.potjerodekool.nabu.security.sbom.LockedPin> pinsOf(final EffectivePolicy policy) {
        return policy.keyPins().stream().map(p -> new io.github.potjerodekool.nabu.security.sbom.LockedPin(p.pin().group(), p.pin().fingerprint())).toList();
    }

    /** How many artifacts a line names before it says "and N more"; the complete list is one command away. */
    private static final int LISTED = 3;

    private static final String ALL = "all of them: nabu security signatures --verify";

    /** One line for all the artifacts in one state: how many, a few of them, and what to do. Never a line per group. */
    private static String describe(final SignatureCheck.State state, final List<SignatureCheck.Entry> items) {
        final var first = items.get(0);
        if (items.size() == 1) {
            return state + ": " + first.purl() + ": " + first.detail();
        }
        final var groups = items.stream().map(SignatureCheck.Entry::group).distinct().count();
        final var named = items.subList(0, Math.min(LISTED, items.size())).stream().map(SignatureCheck.Entry::purl).toList();
        final var what = switch (state) {
            case NOT_PINNED -> "the group has no pinned key; see which key each group claims with: nabu security deps keys suggest, then pin it";
            case KEY_MISSING -> "a pinned key is not in the key store; fetch it: nabu security deps keys fetch <fingerprint>";
            case KEY_STALE -> "the data of the key is too old to rule out a revocation; refresh it: nabu security deps keys refresh";
            case UNSIGNED -> "the repository has no signature";
            default -> first.detail();
        };
        return state + ": " + items.size() + " artifacts of " + groups + (groups == 1 ? " group (" : " groups (") + String.join(", ", named)
                + (items.size() > LISTED ? ", and " + (items.size() - LISTED) + " more" : "") + "): " + what + " (" + ALL + ")";
    }
}
