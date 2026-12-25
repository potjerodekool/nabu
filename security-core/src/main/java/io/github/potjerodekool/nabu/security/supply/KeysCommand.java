package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.pgp.PgpKeyException;
import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.pgp.PgpVerifier;
import io.github.potjerodekool.nabu.security.sbom.LockPins;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedPin;
import io.github.potjerodekool.nabu.security.sbom.SbomException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * {@code nabu security deps keys}: which OpenPGP key may sign what a group publishes (decisions of 2026-12-24 in {@code docs/pgp-verification-proposal.md}).
 *
 * <pre>
 * list    [--project &lt;dir&gt;]                                   the pins of nabu.lock and the keys that were fetched
 * fetch   &lt;fingerprint&gt; [--keyserver &lt;https url&gt;] [--from &lt;file&gt;]   gets a key and shows it; pins nothing
 * pin     &lt;group&gt; &lt;fingerprint&gt; [--accept &lt;fingerprint&gt;] [--project &lt;dir&gt;]   shows the key; with --accept it is written to nabu.lock
 * unpin   &lt;group&gt; [&lt;fingerprint&gt;] [--project &lt;dir&gt;]           takes a pin away
 * refresh [&lt;fingerprint&gt;] [--keyserver &lt;https url&gt;] [--project &lt;dir&gt;]   gets the key data of the pinned keys again
 * revocations [--project &lt;dir&gt;]                                     fetches the signed revocation list of the organization (dependencies.revoked-keys-url)
 * suggest [--project &lt;dir&gt;] [--repository &lt;dir&gt;]                  which key each group without a pin was signed with, as a question to ask, not as a pin
 * </pre>
 *
 * <b>Only {@code fetch} and {@code refresh} use the network</b>, and only to ask the keyserver for a key by its full fingerprint (a short key id is refused:
 * it can be forged). {@code --from <file>} reads the key from a file instead, for an organization that hands out its keys itself. The answer of the
 * keyserver is not trusted: it is kept only if it holds a key with exactly that fingerprint and that key has a self-signature that verifies. A key that was
 * fetched is not trusted for anything; <b>the pin is the consent</b>, and it is written only when the person repeats the full fingerprint with
 * {@code --accept} after seeing the key. What the key says about itself (user ids) is shown with control characters taken out; it is not an identity.
 * Exit code: 0, 1 (something was refused or could not be done), 2 (the command line).
 */
public final class KeysCommand {

    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");

    private KeysCommand() {
    }

    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final KeyServer keyServer) {
        return run(args, out, err, nabuHome, keyServer, System.getenv());
    }

    /** @param environment where the policy of the organization is found, for the pins that it makes */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final KeyServer keyServer,
                          final java.util.Map<String, String> environment) {
        if (args.isEmpty()) {
            err.println(usage());
            return 2;
        }
        final var rest = args.subList(1, args.size());
        try {
            return switch (args.get(0)) {
                case "list" -> list(rest, out, err, nabuHome, environment);
                case "fetch" -> fetch(rest, out, err, nabuHome, keyServer);
                case "pin" -> pin(rest, out, err, nabuHome, environment);
                case "unpin" -> unpin(rest, out, err);
                case "refresh" -> refresh(rest, out, err, nabuHome, keyServer);
                case "suggest" -> suggest(rest, out, err, nabuHome, environment);
                case "revocations" -> revocations(rest, out, err, nabuHome, keyServer, environment);
                default -> {
                    err.println("nabu security deps keys: unknown command " + args.get(0));
                    err.println(usage());
                    yield 2;
                }
            };
        } catch (final UsageException e) {
            err.println("nabu security deps keys: " + e.getMessage());
            return 2;
        } catch (final SbomException | PgpKeyException | IOException | IllegalArgumentException e) {
            err.println("nabu security deps keys: " + e.getMessage());
            return 1;
        }
    }

    public static String usage() {
        return """
                Usage: nabu security deps keys <command>

                  list [--project <dir>]                    the pins of nabu.lock and the keys that were fetched
                  fetch <fingerprint> [--keyserver <https url>] [--from <file>]
                                                            gets the key (from the keyserver, or from a file) and shows it; nothing is pinned
                  pin <group> <fingerprint> [--accept <fingerprint>] [--project <dir>]
                                                            shows the key; with --accept (the full fingerprint again) the pin is written to nabu.lock
                  unpin <group> [<fingerprint>] [--project <dir>]
                                                            takes a pin away
                  refresh [<fingerprint>] [--keyserver <https url>] [--project <dir>]
                                                            gets the key data of the pinned keys (or this key) again, to learn of an extended or revoked key
                  revocations [--project <dir>]
                                                            fetches the signed revocation list of the organization (dependencies.revoked-keys-url) and keeps it
                  suggest [--project <dir>] [--repository <dir>]
                                                            for each group without a pin: the key that its signatures say they were made with (offline; pins nothing)
                """;
    }

    // list

    private static int list(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final java.util.Map<String, String> environment) throws IOException {
        final var options = new Options(args, Set.of("--project"));
        options.noPositionals();
        final var pins = pinsOf(options.project());
        final var store = new KeyStore(nabuHome);
        Set<String> revoked;
        try {
            revoked = revokedByPolicy(options.project(), nabuHome, environment);
        } catch (final IllegalArgumentException e) {
            err.println("warning: the revocation list of the organization cannot be used, so the keys on it are not marked: " + e.getMessage());
            revoked = Set.of();
        }
        final var stored = new TreeSet<>(store.list());
        if (pins.isEmpty()) {
            out.println("No pins in " + options.project().resolve("nabu.lock") + ".");
        } else {
            out.println("Pins in " + options.project().resolve("nabu.lock") + ":");
            for (final var pin : pins) {
                out.println("  " + pin.group() + "  " + pin.fingerprint() + "  " + shown(revoked, store, pin.fingerprint()));
                stored.remove(pin.fingerprint());
            }
        }
        final var policyPins = policyPinsOf(options.project(), nabuHome, environment);
        if (!policyPins.isEmpty()) {
            out.println("Pins of the policy (they count for every build that the policy covers):");
            for (final var sourced : policyPins) {
                final var pin = sourced.pin();
                out.println("  " + pin.group() + "  " + pin.fingerprint() + "  " + shown(revoked, store, pin.fingerprint()) + "  # " + sourced.origin());
                stored.remove(pin.fingerprint());
            }
        }
        if (!stored.isEmpty()) {
            out.println("Fetched, not pinned in this project (a key in the store is not trusted for anything):");
            for (final var fingerprint : stored) {
                out.println("  " + fingerprint + "  " + shown(revoked, store, fingerprint));
            }
        }
        return 0;
    }

    private static String shown(final Set<String> revokedByPolicy, final KeyStore store, final String fingerprint) throws IOException {
        final var state = state(store, store.read(fingerprint), fingerprint);
        return revokedByPolicy.contains(fingerprint) ? "ON THE REVOCATION LIST OF THE ORGANIZATION (dependencies.revoked-keys, revoked-keys-file or revoked-keys-url), signatures by it count for nothing; " + state : state;
    }

    private static String state(final KeyStore store, final byte[] data, final String fingerprint) throws IOException {
        if (data == null) {
            return "key not fetched (run: nabu security deps keys fetch " + fingerprint + ")";
        }
        try {
            final var info = PgpKeys.describe(data, fingerprint);
            final var fetched = store.fetchedAt(fingerprint);
            final long age = fetched == null ? 0 : java.time.Duration.between(fetched, java.time.Instant.now()).toDays();
            return (info.revoked() ? "REVOKED" : "key fetched") + (info.expires() == null ? "" : ", expires " + info.expires()) + ", data from " + (age == 0 ? "today" : age + " days ago")
                    + " (nabu security deps keys refresh " + fingerprint + " to learn of a revocation)";
        } catch (final PgpKeyException e) {
            return "the stored key cannot be read";
        }
    }

    // fetch

    private static int fetch(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final KeyServer keyServer) throws IOException {
        final var options = new Options(args, Set.of("--keyserver", "--from"));
        final var fingerprint = fingerprint(options.positional(0, "<fingerprint>"));
        options.noMorePositionals(1);
        final var data = obtain(fingerprint, options.value("--keyserver"), options.value("--from"), keyServer, out);
        final var store = new KeyStore(nabuHome);
        final var before = store.read(fingerprint);
        final var cut = keep(data, before, fingerprint, out);
        store.write(fingerprint, cut);
        out.println(before == null ? "Fetched the key and kept it in the key store." : "Fetched the key again; the key store is updated.");
        show(out, PgpKeys.describe(cut, fingerprint));
        out.println("Nothing is trusted yet. To trust it for a group: nabu security deps keys pin <group> " + fingerprint);
        return 0;
    }

    /** The data of the key from the keyserver or from the file; never trusted. */
    private static byte[] obtain(final String fingerprint, final String server, final String from, final KeyServer keyServer, final PrintStream out) throws IOException {
        if (from != null) {
            final var file = Path.of(from);
            if (!Files.isRegularFile(file)) {
                throw new IOException(from + " does not exist");
            }
            if (Files.size(file) > KeyServer.MAX_BYTES) {
                throw new IOException(from + " is more than " + KeyServer.MAX_BYTES + " bytes: not a key");
            }
            return Files.readAllBytes(file);
        }
        final var uri = KeyServer.lookup(server == null ? KeyServer.DEFAULT : server, fingerprint);
        out.println("Asking " + uri.getHost() + " for the key " + fingerprint + " (it learns which key you want).");
        return keyServer.get(uri);
    }

    /**
     * What to keep of an answer when {@code old} is what the store has (or null). <b>A revocation is never undone:</b> a revocation without the key is added to the stored key,
     * and an answer without the revocation that the store has does not replace it.
     */
    private static byte[] keep(final byte[] data, final byte[] old, final String fingerprint, final PrintStream out) {
        if (old != null && !PgpKeys.holds(data, fingerprint)) {
            if (PgpKeys.describe(old, fingerprint).revoked() && PgpKeys.claimsRevocation(data, fingerprint)) {
                return old;
            }
            final var revoked = PgpKeys.withRevocation(old, data, fingerprint);
            if (revoked != null) {
                out.println(fingerprint + ": the answer holds only a revocation, signed by this key; it is added to the key that you have");
                return revoked;
            }
        }
        final var cut = accept(data, fingerprint);
        if (old != null && PgpKeys.describe(old, fingerprint).revoked() && !PgpKeys.describe(cut, fingerprint).revoked()) {
            out.println(fingerprint + ": the answer lacks the revocation that you have; what you have is kept");
            return old;
        }
        return cut;
    }

    /** The data of just this key, if it holds it and the key is usable; never what the other side said it was. */
    private static byte[] accept(final byte[] data, final String fingerprint) {
        if (!PgpKeys.holds(data, fingerprint)) {
            throw new PgpKeyException("the answer holds no key with the fingerprint " + fingerprint + "; nothing was kept"
                    + (PgpKeys.claimsRevocation(data, fingerprint) ? " (it is a revocation of that key without the key, so it cannot be checked: do not trust the key)" : ""));
        }
        final var cut = PgpKeys.extract(data, fingerprint);
        if (!PgpKeys.describe(cut, fingerprint).certified()) {
            throw new PgpKeyException("the key " + fingerprint + " has no self-signature that verifies, so its data cannot be used; nothing was kept");
        }
        return cut;
    }

    private static void show(final PrintStream out, final PgpKeys.Info info) {
        out.println("  fingerprint  " + info.fingerprint());
        out.println("  key          " + info.algorithm() + (info.bits() > 0 ? " " + info.bits() : "") + ", created " + info.created()
                + (info.expires() == null ? ", does not expire" : ", expires " + info.expires()));
        for (final var user : info.userIds()) {
            out.println("  user id      " + clean(user) + "   (the key says this of itself; it is not checked)");
        }
        for (final var sub : info.subKeys()) {
            out.println("  subkey       " + sub.keyId() + " " + sub.algorithm() + (sub.bits() > 0 ? " " + sub.bits() : "") + (sub.canSign() ? ", signs" : ", does not sign")
                    + (sub.expires() == null ? "" : ", expires " + sub.expires()) + (sub.bound() ? "" : ", NOT BOUND to the key (ignored)") + (sub.revoked() ? ", REVOKED" : ""));
        }
        if (info.revoked()) {
            out.println("  WARNING      this key was REVOKED: signatures by it will be refused");
        }
    }

    // pin and unpin

    private static int pin(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final java.util.Map<String, String> environment) throws IOException {
        final var options = new Options(args, Set.of("--accept", "--project"));
        final var group = group(options.positional(0, "<group>"));
        final var fingerprint = fingerprint(options.positional(1, "<fingerprint>"));
        options.noMorePositionals(2);
        final var lock = lockOf(options.project());
        if (revokedByPolicy(options.project(), nabuHome, environment).contains(fingerprint)) {
            err.println("nabu security deps keys: the key " + fingerprint + " is on the revocation list of the organization (dependencies.revoked-keys, revoked-keys-file or revoked-keys-url); it is not pinned");
            return 1;
        }
        final var data = new KeyStore(nabuHome).read(fingerprint);
        if (data == null) {
            err.println("nabu security deps keys: the key " + fingerprint + " is not in the key store; run: nabu security deps keys fetch " + fingerprint);
            return 1;
        }
        final var info = PgpKeys.describe(data, fingerprint);
        show(out, info);
        if (info.revoked()) {
            err.println("nabu security deps keys: the key is revoked; it is not pinned");
            return 1;
        }
        final var accept = options.value("--accept");
        if (accept == null) {
            out.println("Nothing was written. To trust this key for everything that the group " + group + " publishes, repeat the command with --accept " + fingerprint);
            return 1;
        }
        if (!fingerprint.equals(PgpVerifier.normalizeFingerprint(accept))) {
            err.println("nabu security deps keys: --accept must be the full fingerprint of this key, " + fingerprint);
            return 2;
        }
        final var pins = pinsOf(options.project());
        final var pin = new LockedPin(group, fingerprint);
        if (pins.contains(pin)) {
            out.println("The key is already pinned for " + group + ".");
            return 0;
        }
        LockPins.write(lock, LockPins.with(pins, pin));
        out.println("Pinned: " + group + " " + fingerprint + " in " + lock + ". Commit nabu.lock.");
        return 0;
    }

    private static int unpin(final List<String> args, final PrintStream out, final PrintStream err) throws IOException {
        final var options = new Options(args, Set.of("--project"));
        final var group = group(options.positional(0, "<group>"));
        final var fingerprint = options.positionals().size() > 1 ? fingerprint(options.positional(1, "<fingerprint>")) : null;
        options.noMorePositionals(2);
        final var lock = lockOf(options.project());
        final var pins = pinsOf(options.project());
        final var kept = new ArrayList<LockedPin>();
        int removed = 0;
        for (final var pin : pins) {
            if (pin.group().equals(group) && (fingerprint == null || pin.fingerprint().equals(fingerprint))) {
                removed++;
            } else {
                kept.add(pin);
            }
        }
        if (removed == 0) {
            err.println("nabu security deps keys: no such pin for " + group);
            return 1;
        }
        LockPins.write(lock, kept);
        out.println("Removed " + removed + (removed == 1 ? " pin" : " pins") + " of " + group + " from " + lock + ".");
        return 0;
    }

    // refresh

    private static int refresh(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final KeyServer keyServer) throws IOException {
        final var options = new Options(args, Set.of("--keyserver", "--project"));
        options.noMorePositionals(1);
        final var fingerprints = new TreeSet<String>();
        if (!options.positionals().isEmpty()) {
            fingerprints.add(fingerprint(options.positional(0, "<fingerprint>")));
        } else {
            pinsOf(options.project()).forEach(p -> fingerprints.add(p.fingerprint()));
        }
        if (fingerprints.isEmpty()) {
            out.println("Nothing to refresh: no pins in " + options.project().resolve("nabu.lock") + ".");
            return 0;
        }
        final var store = new KeyStore(nabuHome);
        int failed = 0;
        for (final var fingerprint : fingerprints) {
            try {
                final var data = obtain(fingerprint, options.value("--keyserver"), null, keyServer, out);
                final var old = store.read(fingerprint);
                final var cut = keep(data, old, fingerprint, out);
                final var info = PgpKeys.describe(cut, fingerprint);
                final var oldInfo = old == null ? null : PgpKeys.describe(old, fingerprint);
                store.write(fingerprint, cut);
                if (oldInfo == null) {
                    out.println(fingerprint + ": fetched (it was not in the key store)");
                } else if (oldInfo.equals(info)) {
                    out.println(fingerprint + ": unchanged");
                } else {
                    out.println(fingerprint + ": CHANGED" + (info.revoked() && !oldInfo.revoked() ? ", now REVOKED" : "")
                            + (java.util.Objects.equals(info.expires(), oldInfo.expires()) ? "" : ", expiry " + oldInfo.expires() + " -> " + info.expires()));
                    show(out, info);
                }
            } catch (final IOException | PgpKeyException | IllegalArgumentException e) {
                err.println(fingerprint + ": not refreshed, the key store is unchanged: " + e.getMessage());
                failed++;
            }
        }
        return failed == 0 ? 0 : 1;
    }

    // suggest

    /**
     * For every group of {@code nabu.lock} that has no pin: the keys that the kept signatures of its artifacts <b>say</b> they were made with. This is a claim of the files
     * that are checked, not something to trust: it saves looking for the key id in the files, and it says which key to ask for. A key that is in the key store is
     * shown with its primary fingerprint and the command to pin it; for others, the command is {@code fetch}, and the person has to get the fingerprint from a source
     * they trust (the publisher's site, a signed release note), since a fingerprint that a repository gives for its own files proves nothing. Nothing is fetched or written.
     */
    private static int suggest(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final java.util.Map<String, String> environment) throws IOException {
        final var options = new Options(args, Set.of("--project", "--repository"));
        options.noPositionals();
        lockOf(options.project());
        final var repo = (options.value("--repository") == null ? nabuHome.resolve("repository") : Path.of(options.value("--repository"))).toAbsolutePath().normalize();
        final var pinned = new TreeSet<String>();
        pinsOf(options.project()).forEach(p -> pinned.add(p.group()));
        policyPinsOf(options.project(), nabuHome, environment).forEach(p -> pinned.add(p.pin().group()));
        // group -> issuer -> artifacts
        final var found = new java.util.TreeMap<String, java.util.Map<PgpKeys.Issuer, List<String>>>();
        int unreadable = 0;
        int unsigned = 0;
        final var seen = new java.util.HashSet<String>();
        try {
            for (final var module : LockReader.read(options.project().resolve("nabu.lock"))) {
                for (final var a : module.artifacts()) {
                    if (pinned.contains(a.groupId()) || !seen.add(a.purl())) {
                        continue;
                    }
                    final var file = SignatureReport.fileOf(repo, a);
                    if (file == null || !Files.isRegularFile(file.resolveSibling(file.getFileName() + ".asc"))) {
                        unsigned++;
                        continue;
                    }
                    final var issuer = PgpKeys.issuerOf(file.resolveSibling(file.getFileName() + ".asc"));
                    if (issuer == null) {
                        unreadable++;
                        continue;
                    }
                    found.computeIfAbsent(a.groupId(), g -> new java.util.LinkedHashMap<>()).computeIfAbsent(issuer, i -> new ArrayList<>()).add(a.purl());
                }
            }
        } catch (final SbomException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        if (found.isEmpty()) {
            final var lock = options.project().resolve("nabu.lock");
            if (unsigned == 0 && unreadable == 0) {
                out.println("Nothing to suggest: every group of " + lock + " has a pin.");
            } else {
                // not "all is pinned": there are artifacts without a pin, and nothing here says which key signed them
                out.println("Nothing to suggest, but not every group of " + lock + " has a pin: of the artifacts of groups without one, " + unsigned + " have no signature in " + repo
                        + (unreadable == 0 ? "" : " and " + unreadable + " have a signature file that cannot be read")
                        + " (unsigned, not fetched, or cached before the build kept signatures; see: nabu security signatures).");
            }
            return 0;
        }
        final var store = new KeyStore(nabuHome);
        final var stored = new java.util.LinkedHashMap<String, byte[]>();
        for (final var fingerprint : store.list()) {
            final var data = store.read(fingerprint);
            if (data != null) {
                stored.put(fingerprint, data);
            }
        }
        out.println("The signatures below only SAY which key made them: the repository that gave you the files gave you these too. Nothing here is pinned or fetched; get the full");
        out.println("fingerprint of each key from a source you trust (the publisher's site or release notes) and compare, before you pin.");
        for (final var group : found.entrySet()) {
            final int count = group.getValue().values().stream().mapToInt(List::size).sum();
            out.println();
            out.println(group.getKey() + " (" + count + (count == 1 ? " artifact" : " artifacts") + ")");
            for (final var entry : group.getValue().entrySet()) {
                final var issuer = entry.getKey();
                final var wanted = issuer.fingerprint() != null ? issuer.fingerprint() : issuer.keyId();
                String primary = null;
                for (final var data : stored.values()) {
                    primary = PgpKeys.primaryOf(data, wanted);
                    if (primary != null) {
                        break;
                    }
                }
                out.println("  signed with key id " + issuer.keyId() + (issuer.fingerprint() == null ? "" : ", fingerprint " + issuer.fingerprint()) + " (" + entry.getValue().size() + " files)");
                if (primary != null) {
                    out.println("    in your key store, primary key " + primary + ":");
                    out.println("    nabu security deps keys pin " + group.getKey() + " " + primary + " --accept " + primary + "   (after comparing it with the publisher's)");
                } else if (issuer.fingerprint() != null) {
                    out.println("    not in your key store. If this fingerprint is the primary key of the publisher: nabu security deps keys fetch " + issuer.fingerprint());
                    out.println("    (if it is a subkey, fetch refuses it: use the fingerprint of the primary key)");
                } else {
                    out.println("    not in your key store, and the signature gives only the short key id: find the full fingerprint of the primary key, then: nabu security deps keys fetch <fingerprint>");
                }
            }
        }
        if (unreadable > 0) {
            out.println();
            out.println(unreadable + " signature files cannot be read.");
        }
        return 0;
    }

    // revocations

    /**
     * {@code revocations}: fetches the list of {@code dependencies.revoked-keys-url} and its signature, checks that the key of {@code dependencies.revoked-keys-signer} made it, and keeps
     * it for the builds, which are offline. Nothing is replaced by a list that is not signed, or older than the one that is kept.
     */
    private static int revocations(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final KeyServer transport,
                                   final java.util.Map<String, String> environment) {
        final var options = new Options(args, Set.of("--project"));
        options.noPositionals();
        if (!Files.exists(options.project().resolve("project.toml"))) {
            throw new IllegalArgumentException(options.project() + " has no project.toml: the address of the list is in the policy");
        }
        final var policy = io.github.potjerodekool.nabu.security.policy.PolicyFiles.load(options.project(), nabuHome, environment);
        out.println("Asking " + policy.revokedDependencyKeysUrl() + " for the list and its signature (it learns that you ask).");
        final var result = RevokedList.refresh(policy, nabuHome, transport, java.time.Instant.now());
        out.println("Kept: " + result.keys().size() + " keys, signed by " + policy.revokedDependencyKeysSigner() + (result.signedAt() == null ? "" : " at " + result.signedAt())
                + "; " + result.added().size() + " not on the list that you had before" + (result.added().isEmpty() ? "." : ":"));
        result.added().forEach(key -> out.println("  " + key));
        return 0;
    }

    // helpers

    /** The keys that the policy of the project has withdrawn its trust from (none if the project has no {@code project.toml}). */
    private static Set<String> revokedByPolicy(final Path project, final Path nabuHome, final java.util.Map<String, String> environment) {
        if (!Files.exists(project.resolve("project.toml"))) {
            return Set.of();
        }
        try {
            return RevokedList.all(io.github.potjerodekool.nabu.security.policy.PolicyFiles.load(project, nabuHome, environment), nabuHome, java.time.Instant.now());
        } catch (final RuntimeException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    /** The pins that the policy of the project makes (none if the project has no {@code project.toml}). */
    private static List<io.github.potjerodekool.nabu.security.policy.EffectivePolicy.SourcedKeyPin> policyPinsOf(final Path project, final Path nabuHome,
                                                                                                                  final java.util.Map<String, String> environment) {
        if (!Files.exists(project.resolve("project.toml"))) {
            return List.of();
        }
        try {
            return io.github.potjerodekool.nabu.security.policy.PolicyFiles.load(project, nabuHome, environment).keyPins();
        } catch (final RuntimeException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    private static List<LockedPin> pinsOf(final Path project) {
        final var lock = project.resolve("nabu.lock");
        return Files.isRegularFile(lock) ? LockReader.readPins(lock) : List.of();
    }

    private static Path lockOf(final Path project) {
        final var lock = project.resolve("nabu.lock");
        if (!Files.isRegularFile(lock)) {
            throw new IllegalArgumentException("there is no nabu.lock in " + project + " (the build writes it; run nabu build first)");
        }
        return lock;
    }

    private static String fingerprint(final String text) {
        final var normal = PgpVerifier.normalizeFingerprint(text);
        if (normal == null) {
            throw new IllegalArgumentException("not a full fingerprint: " + clean(text) + " (40 hexadecimal characters; a short key id can be forged and is not accepted)");
        }
        return normal;
    }

    private static String group(final String text) {
        if (!GROUP.matcher(text).matches()) {
            throw new IllegalArgumentException("not a group id: " + clean(text));
        }
        return text;
    }

    /** Text of someone else, for a terminal: control characters (and so escape sequences) are replaced, and it is cut at a sensible length. */
    static String clean(final String text) {
        final var sb = new StringBuilder();
        text.codePoints().limit(120).forEach(c -> sb.appendCodePoint(c < 0x20 || (c >= 0x7f && c < 0xa0) ? '?' : c));
        return sb.toString();
    }

    private static final class UsageException extends RuntimeException {

        UsageException(final String message) {
            super(message);
        }
    }

    /** The positional arguments and the options with a value of one command. */
    private static final class Options {

        private final List<String> positionals = new ArrayList<>();
        private final java.util.Map<String, String> values = new java.util.HashMap<>();

        Options(final List<String> args, final java.util.Set<String> known) {
            for (int i = 0; i < args.size(); i++) {
                final var arg = args.get(i);
                if (arg.startsWith("--")) {
                    if (!known.contains(arg) || i + 1 >= args.size()) {
                        throw new UsageException(known.contains(arg) ? arg + " needs a value" : "unknown option " + arg);
                    }
                    values.put(arg, args.get(++i));
                } else {
                    positionals.add(arg);
                }
            }
        }

        List<String> positionals() {
            return positionals;
        }

        String positional(final int index, final String name) {
            if (index >= positionals.size()) {
                throw new UsageException(name + " is required");
            }
            return positionals.get(index);
        }

        void noMorePositionals(final int allowed) {
            if (positionals.size() > allowed) {
                throw new UsageException("unexpected argument " + positionals.get(allowed));
            }
        }

        void noPositionals() {
            noMorePositionals(0);
        }

        String value(final String option) {
            return values.get(option);
        }

        Path project() {
            return values.containsKey("--project") ? Path.of(values.get("--project")).toAbsolutePath() : Path.of("").toAbsolutePath();
        }
    }
}
