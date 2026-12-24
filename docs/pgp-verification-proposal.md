# Proposal: verifying the PGP signatures of dependencies (part 1 of #289)

Status: proposal, nothing built. Written 2026-12-24 from the code of `nabu build` and `docs/security-design.md`. The facts about Maven Central,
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

## Decisions for the owner

1. Library (Bouncy Castle) or our own verifier; the external verifier is dropped (above). Needs a try-out: does it fit the native executable, and how much does it add to it?
2. Default of `require-signature` (recommended: `off`, then `warn` for new projects once step 1 shows how much is signed).
3. Granularity of a pin: per group (fewer pins, wider trust) or per artifact.
4. Which keyserver(s), and whether asking one reveals too much about a project's dependencies (a lookup by fingerprint tells the server which key
   we want; a cache or a mirror of the organization could answer instead).
5. Whether step 1 alone is enough for now.
