# Proposal: verifying the PGP signatures of dependencies (part 1 of #289)

Status: built (step 1 in #292 and #293; step 2 as described under "As built" in `docs/security-design.md`). The text below is the proposal as it was written and is not kept up to date. Written 2026-12-24 from the code of `nabu build` and `docs/security-design.md`. The facts about Maven Central,
GnuPG, Sequoia and Gradle below are from memory and **not checked for this document**; check them before a decision rests on them.

## What the build does today

`ArtifactFetcher` downloads a file, reads the `.sha256` (else `.sha1`) **of the same repository**, and stores the file only if they match; a
missing checksum file is an error (`allowMissingChecksum` is `false` and nothing in the CLI sets it). The SHA-256 of what was stored goes into
`nabu.lock`, and every later build refuses a jar whose hash differs. Only https is accepted (except loopback). The allowed repositories are
limited by `dependencies.allowed-repositories`.

What that protects against: corruption, a changed file after the first resolve, a downgrade to http, a repository that is not allowed.
What it does **not** protect against: a repository (or a mirror, or an account on it) that serves a malicious file **with a matching checksum
file** on the first resolve. The checksum comes from the same place as the file, so it proves nothing about who made the file. That is the
gap that a signature of the publisher can close.

## What a signature can and cannot say

A valid `.asc` says: the holder of key K signed exactly these bytes. It says nothing about whether K is the legitimate maintainer. So the
whole question is **which keys are trusted for which dependency**, not the cryptography.

## Where the key comes from (the decision that matters)

| Model | How | Weakness |
|---|---|---|
| A. Pin in the lock (trust on first use, reviewed) | `nabu.lock` records the key fingerprint per group (or artifact). First time: a command shows the fingerprint, a person accepts it. A different key later = the build fails. | The first acceptance is only as good as the person's check. |
| B. A keyring of the organization | The policy holds `group -> fingerprints`, controlled by whoever owns the policy layer; lower layers may narrow, never widen (the rule the policy already has). | Someone must maintain it. |
| C. Trust a keyserver / web of trust | Any key that a keyserver returns for the signature. | Proves nothing: anyone can upload a key. Rejected. |

Recommendation: **A with B as the way to preconfigure it.** The build never fetches keys: a separate, explicit command
(`nabu security deps keys`) fetches a key by fingerprint from a configured keyserver, shows the fingerprint, user ids and expiry, and writes the
pin only after consent. That keeps the build offline-capable and keeps "no secret or choice made silently". (Gradle's dependency verification
works in much the same way, with a file that pins keys; it is a useful precedent for how people accept the first-use step.)

## How to verify (the technical decision)

The JDK has no OpenPGP. Three ways:

1. **A library (Bouncy Castle's OpenPGP part).** Complete and maintained, but a large dependency in a tool whose purpose is to reduce
   supply chain risk; it would need its own pinning and review like any other.
2. **A small verifier of our own** for what Maven Central uses in practice: detached V4 signatures, RSA and EdDSA/ECDSA, SHA-256/512,
   and the key packets with subkeys, expiry and revocation. The JDK has RSA, EC and Ed25519, so it is possible. The danger is parsing:
   OpenPGP has many edge cases, and a verifier with a bug that accepts something it should not is worse than none. Needs fuzzing and a test
   set of real signatures.
3. **An external verifier through the tool manager** (`gpgv` of GnuPG, or Sequoia's `sqv`): checked on 2026-12-24, **it does not fit**. The tool manager
   needs, per version and platform, a URL with a fixed SHA-256 and one executable. Neither tool offers that:
   - `gpgv`: gnupg.org says it does not distribute binaries in general. Windows has only Gpg4win (a full installer, not `gpgv` alone), macOS has GPGTools or
     Homebrew/MacPorts/Nix, Linux has the package of the distribution.
   - `sqv`: packages exist for Debian, Arch, Red Hat and Homebrew (with bottles for macOS), but the upstream project has no release or package for download
     (the GitLab API lists none), and for Windows only `cargo install` was found (an inference from finding nothing, not a confirmed fact).
   An entry in the catalog would point at an installer, or at a binary that we build and publish ourselves, which makes us the publisher of a
   security tool. **Dropped**, unless a publisher starts to offer standalone binaries.

**Bouncy Castle, what it would mean** (looked up 2026-12-24 on Maven Central and in the pom; **not tried in Nabu**):
- Artifacts: `org.bouncycastle:bcpg-jdk18on` (the OpenPGP part, 781 KB), which depends on `bcprov-jdk18on` (7.3 MB) and `bcutil-jdk18on` (804 KB); version 1.87,
  last updated 2026-11-11. About **8.9 MB** in three jars, to read a few hundred bytes of signature.
- Licence: the Bouncy Castle Licence (an MIT style licence) and Apache 2.0 are both named in the pom.
- Each of the three jars has an `.asc` on Central, so the signature check that we are building would apply to our own dependency from the first day.
- A dependency of the **build** itself, not of a project: it would be in the supply chain of every Nabu user, in the tool that is meant to reduce risk. It needs the
  same pinning, review and update routine as the tools of the catalog, and a decision on whether the native executable of Nabu can carry it (the
  providers are found by reflection; **not checked**, and the size of the executable grows).
- Alternative: a verifier of our own (option 2) is about the size of the formats it reads (V4 signatures, the key packets with subkeys, expiry and revocation,
  RSA/EdDSA/ECDSA) but then **we** own the parsing; with a library the parsing is someone else's and widely used.

Recommendation, after this look: **Bouncy Castle (the three jars: `bcpg` needs the other two), loaded in a separate class loader or a separate module of the build, so that only
the verification of signatures can reach it**, with a test set of real signatures of Maven Central
(both armor forms, RSA and EdDSA). Option 2 is the fallback if the size or the native image rules it out. This is a recommendation, not a decision.

## What the policy and the report get

- `dependencies.require-signature = "off" | "warn" | "fail"` (default `off`, so no existing project changes), with exceptions per group
  (many libraries are unsigned or have no published key): the exceptions use the same exemption mechanism as findings, with an expiry date.
- The fetcher also downloads the `.asc` (a missing one is "unsigned", not an error unless the policy says so) and stores it next to the file
  in the cache, like the `.sha256` sidecar.
- The SBOM and the report say per artifact which of these holds: **hash only**, **hash and signature (fingerprint)**, **signature invalid**,
  **signature of an unpinned key**, **unsigned**. INCOMPLETE, never PASS, when verification was required and could not run (no verifier, no key).
- The gate checks the lock: every artifact has a pin when `require-signature = "fail"`.

## What this does not solve

- A maintainer whose key is stolen, or a legitimate maintainer who ships bad code.
- Key rotation: a rotated key looks like an attack until a person approves it; that is correct but will be noisy at first.
- Expired and revoked keys: need a refresh by the explicit command, since the build is offline.
- Artifacts that are not signed at all (some are not, even on Maven Central): they stay "hash only" and the policy decides.

## Order of work

1. **Report only (built, 2026-12-24):** fetch the `.asc`, store it, show per artifact whether one exists. No verification, no key. Costs little and tells how
   many of the real dependencies (the petstore, Nabu itself) are signed at all, which decides whether the rest is worth doing.
2. **Verify against a pin:** the chosen verifier, the pins in the lock, the policy setting, the gate.
3. **Key management:** `nabu security deps keys` (fetch, show, accept, refresh), organization keyring in the policy.

### Step 2 in parts

Each part is its own pull request, in this order (2b and 2c can go in either order; 2d needs all three before it):

- **2a. The verifier (built).** The module `security-pgp` is the only place that depends on Bouncy Castle (1.87: `bcpg`, `bcprov`, `bcutil`). One class,
  `PgpVerifier.verify(file, signature, keyData, pinnedFingerprint)`, answers VALID, BAD_SIGNATURE, MALFORMED, NOT_PINNED, KEY_REVOKED, KEY_NOT_VALID_AT_SIGNING
  or KEY_CANNOT_SIGN; only VALID is a pass. The key data is not trusted: a subkey counts only with a binding signature that verifies against the pinned primary
  key, and expiry, key flags and revocations are read only from signatures that verify. A signature by any other key is NOT_PINNED. The tests use real
  signatures (RSA, ECDSA, DSA, legacy EdDSA, the `PGP MESSAGE` armor, the expired key of `hamcrest 3.0`) and keys made in the test (expiry of the primary key and of a
  subkey, an encrypt-only subkey, a revoked key and subkey, a revocation by someone else, a subkey that an attacker grafted into the key data). Not checked, and
  said in the class: the back-signature of a signing subkey, a lifetime in the signature itself, and the difference between a hard and a "superseded" revocation (both refuse).
  Nothing calls the class yet, and Bouncy Castle is not yet behind a class loader of its own (the module is the first fence).
- **2b. Pins in `nabu.lock` (built).** `pin <groupId> <fingerprint>` lines before the first module: the full fingerprint (40 lower case hexadecimal characters) of the primary
  key that may sign what the group publishes; several for one group are allowed (a key that is replaced), and the group is matched exactly (`org.apache` does not cover
  `org.apache.commons`). A lock with pins says `format 2`, so that an older Nabu refuses it by the format; a lock without pins is written exactly as before
  (`format 1`, no change for existing projects). The pins are sorted, not part of `declared` (they do not change what is resolved), kept when the build writes the lock again,
  and read by `LockFile` of the build and by `LockReader.readPins` of the security core; the cross-check test covers both. A short key id, upper case, a
  pin after a module, a pin in a format 1 lock and a pin twice are refused with the line. Nothing writes a pin yet except `LockFile.withPins`: the command is 2c.
- **2c. Keys and the command (built).** `nabu security deps keys list | fetch | pin | unpin | refresh`. `fetch <fingerprint>` asks one keyserver over https
  (`keyserver.ubuntu.com` unless `--keyserver`; HKP `pks/lookup` by the full fingerprint; at most 1 MiB; it says that the server learns which key is wanted), or reads a file with `--from`
  (an organization's own keyring, no network). The answer is not trusted: it is kept only if it holds a key with exactly that fingerprint and that key has a self-signature that verifies,
  and what is kept is only that key, in `<nabu home>/keys/<fingerprint>.asc` (outside every project; a key in the store is trusted for nothing). The command shows fingerprint, algorithm,
  creation and expiry, user ids (with control characters taken out; they are not an identity) and subkeys (a subkey without a binding that verifies is marked ignored; revoked keys say so).
  `pin <group> <fingerprint>` shows the key and writes nothing; only with `--accept <the full fingerprint again>` is the pin written to `nabu.lock` (the consent), never for a revoked key.
  `unpin` takes pins away, and a lock that loses its last pin is `format 1` again, byte for byte. `refresh` asks again for the pinned keys and tells what changed (expiry, revoked); a key
  that cannot be had again, or that comes back wrong, leaves the store as it was. A short key id is refused everywhere. Only `fetch` and `refresh` use the network. Not built: an
  organization keyring named in the policy (it arrives with the policy setting in 2d; `--from` covers the need for now).
- **2d. The check**, in four PRs, each of which can be merged and used on its own. Until 2d-3 nothing a build does changes: the earlier parts only add what a person can
  look at.
  - **2d-1. The settings (built).** `dependencies.require-signature = off | warn | fail` (default `off`), `dependencies.signature-exceptions` (one entry per
    `group:artifact` or `group`, with reason, owner and an end date, validated like the exceptions for findings: no entry without end date, none longer than
    `exception-policy.max-days`), and `dependencies.keyring` (a file with the keys of the organization, so no keyserver is asked). The exceptions are `[[security.dependencies.signature-exceptions]]` with `artifact` (`group` or `group:artifact`, no wildcard, no version), `reason`, `owner`, `expires`; developer preferences may not have them, and a lower layer can make the mode stricter but not weaker. Whether an end date is within `exception-policy.max-days` is judged when the exceptions are used (2d-3), as for findings. Only `Settings`, `PolicyResolver`,
    `EffectivePolicy` and the policy documentation; no behaviour yet. Pins preconfigured in the policy (decision 2) are `[[security.dependencies.signature-keys]]`, built after 2e.
  - **2d-2. The check as a command (built).** `SignatureCheck` in `security-core`: for every artifact of `nabu.lock` it looks at the kept `.asc`, the pin of its group and the key
    in the store (or the keyring), and gives one state: `VERIFIED`, `UNSIGNED` (no `.asc`), `NOT_PINNED` (group without pin), `KEY_MISSING` (pin without a key in the store),
    `BAD` (signature does not verify, or key revoked, not valid at signing, cannot sign) or `EXCEPTED` (with the end date). Shown by
    `nabu security signatures --verify [--project] [--repository]`, exit code 1 if anything is `BAD`, and 1 with `--strict` for anything not `VERIFIED` or `EXCEPTED`.
    It reads and writes nothing else, so it can be tried on the petstore lock (125 signed artifacts, 41 keys) before a gate depends on it.
  - **2d-3. The gate (built).** The file of the artifact must also be the one of `nabu.lock` (same SHA-256), else the state is `BAD`: a signature of another file proves nothing. `UNKNOWN` (never looked for) also makes the gate INCOMPLETE in `fail`. `BuildGate` runs `SignatureCheck` when `require-signature` is not `off`. `warn`: every state but `VERIFIED` and `EXCEPTED` is a WARN reason.
    `fail`: `BAD` is a failure (no severity set or exception for a finding turns it into a warning; only a signature exception for that artifact does), and `UNSIGNED`,
    `NOT_PINNED` and `KEY_MISSING` make the gate INCOMPLETE, never a pass, with the command that fixes each (`fetch`, `pin`). An exception past its end date counts
    as no exception and says so. The build never fetches a key or a signature to get there.
  - **2d-4. The report and the SBOM (built).** The states per artifact in `SecurityReport` and as properties of the CycloneDX component (`nabu:signature`, `nabu:signing-key`),
    and in `nabu security status`; the same text that the gate gave. No new judgement.
- **2e. Revocation and the rest (built).** A build is offline, so it can never learn that a key was revoked since the key data was fetched; only `nabu security deps keys refresh`
  does. What can be done is to bound how long that can go on: `dependencies.key-max-age-days` (default 30, as `tools.revocation-max-age-days`; a lower layer may only shorten it) is the
  oldest that the data of a key in the key store may be (the date the file was last fetched or refreshed). A signature that verifies with older key data is `KEY_STALE`: a warning in
  `warn`, INCOMPLETE (never a pass) in `fail`, with the `refresh` command; an exception can cover it. `refresh` writes the data again, also when nothing changed, which is what makes it
  current. `deps keys list` shows how old each key's data is. The keyring of the organization is not judged by this (the organization keeps it).
  **Bouncy Castle of a project.** The check of Nabu runs in the class loader of Nabu and never sees a project's copy; Nabu's tests run in another JVM. The one place where they met
  was the class loader of the annotation processors: its parent is the class path of Nabu, so a processor that brings Bouncy Castle 1.80 got the 1.87 of Nabu (tried with a real
  processor locked to `bcprov-jdk18on:1.80`, for the JDK compiler and for the Nabu compiler). `ProcessorClassLoader` now loads it from the jars of the processor first
  (the same processor then gets 1.80 on both paths); a processor that does not bring it gets that of Nabu. ASM was found the same way (a processor locked to `asm:9.5` got the 9.11.1 of Nabu). Both are now one rule: `ProcessorClassLoader` takes **every** class from the jars of the processor first, except the JDK
  and the API that Nabu and a processor exchange objects through (`io.github.potjerodekool.*`); tried with Bouncy Castle 1.80, ASM 9.5, ANTLR 4.10.1 and picocli 4.7.6, on the JDK compiler path and on the Nabu compiler path.
  Resources follow the classes: a resource that the processor's jars have (a property file, the class file of one of its libraries, the `META-INF/services` file of a library it brings) is theirs alone, the
  one of Nabu is not listed next to it; the shared names, and what the processor does not have, are parent-first as before (so `javax.annotation.processing.Processor` still lists the processors of both,
  in the same order). The loader of plug-ins is not changed (the compiler hands them ASM objects). A revocation list of the organization is built: `dependencies.revoked-keys` (full fingerprints; a lower layer can only add), see `docs/security-design.md`.
  **Designated revoker (built).** A key can name another key that may revoke it (the `Revocation Key` subpacket in one of its own signatures that verifies; the subpacket is deprecated in RFC 9580
  and I found it on none of the 41 keys of the petstore demo). A revocation signature in the key data whose issuer is such a named revoker counts as a revocation: `KEY_REVOKED`, with the message
  naming the revoker. The signature itself needs the key of the revoker, which the key data of the pinned key does not hold. If that key is in the key store (or the keyring of the organization) the signature is checked against it:
  one that holds is a revocation (the message says that it was checked), one that does not hold was not made by the revoker and is ignored. If the key is not known the revocation still counts, and the message
  says to fetch it (`deps keys fetch <fingerprint>`): that is the safe side to be wrong on (key data from a keyserver is untrusted, so someone could add a signature that claims to be the revoker's), and a
  signature exception of the project covers the group when that happens. A naming that is
  not made by the key itself, a revocation by a key that was not named, and a revoker without the class bit `0x80` do nothing. If the revoker's own key is revoked, or had expired when it signed the revocation, the message says so, but the revocation still counts: a revoker that can no longer be trusted can only make a key
  unusable, never trusted, so counting it is the safe side, and the note is for the person who decides whether it is genuine (a signature exception covers the group).

## What step 1 found (2026-12-24)

Two samples, both against Maven Central, nothing verified (only whether a detached signature file exists):

- **The petstore demo** (`nabu.lock`: 130 lines, 125 different artifacts): fetched with the real `ArtifactFetcher` into an empty cache; all 130 matched the
  SHA-256 of the lock; **125 of 125 have a signature**, none without, none not looked at.
- **Nabu's own Maven build**: the third-party jars of the modules (107, all scopes; the list is not complete, because Maven could not resolve one module offline),
  checked directly against Central: **104 have a signature, 3 have none** (`aopalliance:aopalliance:1.0`, `javax.inject:javax.inject:1`,
  `org.jboss.logging:jboss-logging:3.6.1.Final`).
- **A format the first version missed:** five of the 107 (picocli, picocli-codegen, MapStruct, mapstruct-processor, Jandex) publish the detached signature with
  the armor header `PGP MESSAGE` instead of `PGP SIGNATURE`; the fetcher accepts both now (#293). A real verifier has to read that form too.

What this says: for Maven Central, signatures are the rule, not the exception, so a policy of "require a signature, with exceptions per group" is workable
(the exceptions would be a handful, with an expiry date). What it does not say: that the signatures are valid, which keys signed them, or whether those keys are
the maintainers'. That is step 2, and it needs the decisions below.

## Trial with Bouncy Castle (2026-12-24)

A throw-away program (not in the repository) with `bcpg`, `bcprov` and `bcutil` 1.87 from Maven Central (the three jars matched the SHA-1 that Central
publishes), run on the 125 signatures that step 1 had fetched for the petstore demo. For each: read the signature, look the key up at
`keyserver.ubuntu.com` by key id, verify the jar. **Nothing was trusted:** whatever key the keyserver gave for the id was used, which says that the
library can verify, not that a key belongs to a maintainer.

- **Reading:** all 125 parse, in both armor forms (`PGP SIGNATURE` and `PGP MESSAGE`), with one call, `PGPUtil.getDecoderStream`.
- **Verifying:** all 125 verify against their key; 41 different keys were needed and the keyserver had all of them. The signatures use RSA (111, SHA-256 or SHA-512),
  DSA (3), ECDSA (4) and legacy EdDSA (7): a verifier of our own would have to do all four.
- **Providers:** the result is the same with the Bouncy Castle provider registered and without it (the JDK's providers). The jars are needed in both cases.
- **Negative cases**, each refused: one byte of the jar changed, the last byte missing, the signature of another file, a garbage signature (an exception, not a pass).
- **Its own jars:** `bcpg`, `bcprov` and `bcutil` 1.87 verify against their own signatures, with the same program.
- **Speed:** the 125 signatures and 41 key lookups took 4.4 seconds in total.
- **A harness error that matters for the design:** the first run lost 4 keys because key ids were printed without their leading zero (`e325becb6962a24` for
  `0e325becb6962a24`) and the keyserver answered 404. A key must be identified by its **full fingerprint**, never by a short id.
- **A real case of an expired key:** `hamcrest 3.0` was signed in August 2024 by a key that, as the keyserver publishes it, was valid for two years from 2018.
  Either the keyserver has an old copy (a maintainer extends a key with a new self-signature, which only reaches a keyserver if it is uploaded), or the
  maintainer signs with an expired key. A strict verifier would reject it. The design needs a way to refresh a key (the explicit key command) and an
  exception for a case like this. My check of the expiry in the trial is crude (the validity of the key, not of the binding signature of the subkey).
- **Not tried:** revocation, the binding of subkeys, a key with several user ids, key rings with several keys, a signature by a subkey that is expired; and
  the native executable. **The `nabu` command line is not a native executable:** the release holds `nabu-<version>.zip` with jars that run on a JVM, and a separate
  zip for the native-image tool (from the lines of `release.yml` that I read), so the verification in `nabu build` would run on the JVM, where the native question
  does not arise. Whether a native `nabu` is planned I do not know.

What this says: Bouncy Castle does what is needed for the signatures of Maven Central, with little code. What it costs is 8.9 MB of dependency and a place in the
supply chain of every user. The remaining risk is in the key handling (expiry, refresh, revocation), which is the same with any verifier.

## Decisions (owner, 2026-12-24)

Taken as recommended in the overview of 2026-12-24 (the numbers are those of that overview; step 1 is built, step 2 follows from these):

1. **Verifier: Bouncy Castle** (`bcpg`, `bcprov`, `bcutil`), kept in a separate class loader or module of the build so that only the verification of signatures can reach
   it, with the same pinning and update routine as the tools of the catalog. A verifier of our own is the fallback if the size or the supply-chain cost
   proves unacceptable. The external verifier (`gpgv`, `sqv`) is dropped.
2. **Pin per group, by the full fingerprint** (never a short key id), recorded in `nabu.lock`; the policy can preconfigure pins. An exception for one artifact stays possible.
   A key that is trusted for a group may sign everything of that group.
3. **`dependencies.require-signature` defaults to `off`**; `warn` may become the default for new projects later. Exceptions have an end date, like the exceptions to findings.
   Known without a signature on Maven Central: `aopalliance:aopalliance:1.0`, `javax.inject:javax.inject:1`, `org.jboss.logging:jboss-logging:3.6.1.Final`.
4. **Keys are never fetched by the build.** An explicit command fetches a key by its fingerprint from one configured keyserver (default `keyserver.ubuntu.com`, what the trial used;
   `keys.openpgp.org` is the alternative), shows fingerprint, user ids and expiry, and writes the pin only after consent. An organization can put its own keyring in the
   policy, so that no keyserver is asked. A lookup tells the server which key a project wants; that is accepted for the default, and the keyring is the way around it.
5. **A signature by a key that was expired when it signed does not count as valid.** The refresh command first fetches the newest key data (the keyserver can hold an old copy);
   if the key stays expired, an exception with an end date can allow it (the case of `hamcrest 3.0`). The check must read the binding signature of the subkey: the crude check of the trial is not enough.

Not decided here: revocation (how a revoked key is learned of when the build is offline), and the format of the pins in `nabu.lock`; both belong to step 2.
