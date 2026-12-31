# Signatures with Cosign, and the SBOM compared with Syft

Design note for #388 and the trial of #389, 2026-12-28. Tried with Cosign 3.1.7 and Syft 1.58.0 from the tool catalog, on Windows.

## Cosign (#388)

### Tried

With the network blocked (a proxy that refuses every connection):

```
cosign generate-key-pair
cosign signing-config create --out offline.json        # no transparency log, no timestamp authority
cosign sign-blob --key cosign.key --signing-config offline.json --bundle sbom.sigstore.json --yes sbom.json
cosign verify-blob --key cosign.pub --bundle sbom.sigstore.json --rekor-threshold=0 sbom.json
```

- Signing with a key and an empty signing configuration needs no network, so nothing is published.
- Without `--rekor-threshold=0` the check fails offline: Cosign fetches the Sigstore trust root and expects a log entry. With it, the check passes and a
  changed file is refused. Cosign calls skipping the log insecure: the signature then proves who holds the key, not when it signed.
- The bundle is small JSON: a hint for the key, the SHA-256 of the file and the signature.

### Proposal

1. Nabu **drives the installed Cosign** (pinned in `nabu.tools.lock`) and does not write the bundle format itself: a second implementation of a format
   that changes (the flags changed in Cosign 3) is a source of signatures that only look right.
2. `nabu security sign --cosign <key reference> <file>` writes `<file>.sigstore.json` next to `.nabu-sig`, which stays. The key is Cosign's own, given by
   reference (`env://NAME` or a file outside the project); Nabu does not read it.
3. **No public log by default**: Nabu passes the empty signing configuration. Logging is a separate, explicit option.
4. The documentation gives the command that a receiver runs, with `--rekor-threshold=0` and what that means.
5. Attestations (the SBOM bound to the artifact, `attest-blob`) come after the blob signature.

### Built (#388, 2026-12-28)

Decided: **a key**. `nabu security sign <file> --cosign <env:NAME | key file> [--cosign-password <env:NAME | keychain:NAME>]` writes
`<file>.sigstore.json` with the installed Cosign (checked like a scanner: not revoked, unchanged, verified, the pinned version). With `--key` as well, both
signatures are made. Nothing is published, and there is no option to log yet. Not built: attestations, and keyless signing of files of users.

### The releases of Nabu itself (#440)

**Decided on 2026-12-31: keyless.** There is no key to leak or to lose, and a public log is no objection for a public project. The release workflow signs
`SHA256SUMS` in a job of its own and publishes `SHA256SUMS.sigstore.json` next to it. It covers the zips; `install.sh` and `install.ps1` are not covered,
and the catalog of tools has its own signature (`catalog.toml.nabu-sig`). To verify a release with `cosign` alone:

```bash
cosign verify-blob --bundle SHA256SUMS.sigstore.json \
  --certificate-identity "https://github.com/potjerodekool/nabu/.github/workflows/release.yml@refs/tags/v<version>" \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com SHA256SUMS
sha256sum -c --ignore-missing SHA256SUMS
```

The install scripts and `nabu self update` do not check this signature. Releases before this change have none.

### Was to decide

- **A key, or keyless?** The proposal is a key: it works offline and publishes nothing. Keyless needs an identity provider and writes the identity (often an
  e-mail address or a CI workflow) into a public log; it fits a release from CI, not a build on a developer machine.

## Syft (#389)

`syft scan dir:<dir>` on:

| What | Syft finds |
|---|---|
| a jar with only our classes (made with `jar`, not with `nabu build`) | the jar itself |
| the same with Guava unpacked into it, its `META-INF/maven` included | the jar and `guava 32.1.3-jre` |
| the same with only the `com/` classes of Guava | the jar only: the copied classes are not seen |
| a native executable of `nabu-native-image` | a binary of unknown version, nothing inside it |

**Decision: the comparison is not built.** Syft knows a library by the metadata that travels with it, not by its classes. In the one case where it adds
something (a fat jar that kept that metadata) the dependency is normally in `nabu.lock` already; in the cases where Nabu's SBOM could be wrong (copied or
shaded classes without metadata, a native executable) Syft sees nothing either. A comparison would suggest a check that it does not make. Syft stays
useful to make the SBOM of what Nabu did not build (`nabu security scan --sbom`, #383). Revisit if Nabu gets a way to build fat jars.
