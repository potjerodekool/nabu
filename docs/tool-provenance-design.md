# Provenance of the tools in the catalog (design note, #228)

Status: steps 1 and 2 are built (2026-12-28), proposal 4, step 3 (PGP) and step 4 (PyPI attestations) (2026-12-30): `[tool.provenance]` in the catalog, shown by `tools list` and `search`; `verify_provenance.py` in CI (pull
requests that change the catalog or the tools, and every Monday) and in the release before the catalog is signed. Every tool of the catalog declares a method. The wheels
without an attestation (about half of those of Semgrep and Checkov) have their hash only.

## What exists

- The catalog pins every artifact by SHA-256 and size, and a release signs the catalog. An installation checks the bytes against the catalog, so a download that
  was changed after the catalog was written is refused.
- Scripts in `security-catalog/tools` check, when the catalog is written, that the pinned bytes are those of the publisher:
  - `check_provenance.py`: checksums files of the release (Dependency-Check: the digest GitHub shows). Runs in CI by hand and every Monday.
  - `verify_slsa.py` (OSV-Scanner) and `verify_cosign.py` (Trivy): signed provenance. Run by hand only.

## The gap

Nothing forces these checks. A new version can be added to the catalog, merged and signed without any of them, and a checksums file next to the artifacts
does not help when the release itself was changed.

No check here protects against a publisher whose own build pipeline is compromised: the provenance then describes the bad build correctly.

## What publishers offer

Measured on 2026-12-27 for the versions in the catalog. For GitHub attestations one artifact per tool was asked for, and for none of the methods below
was a signature verified as part of this measurement.

| tool | signed provenance found | checked today |
| --- | --- | --- |
| Gitleaks | none | checksums file |
| OSV-Scanner | SLSA provenance file in the release | checksums; SLSA by hand |
| Trivy | GitHub attestation; cosign bundles | checksums; cosign by hand |
| Hadolint | GitHub attestation | checksums file |
| python-build-standalone (Semgrep) | GitHub attestation | checksums file |
| Semgrep and its 82 other wheels | PyPI attestation for 42 of 83 wheels, none for 41 | not checked |
| Dependency-Check | PGP signature (`.asc`) of the zip | PGP, since step 3 (2026-12-30) |

`security-design.md` says that python-build-standalone publishes no attestation; that is no longer so.

## Proposal

**Verify when the catalog is written and released, not when a tool is installed.** At installation the pinned hash already fixes the bytes. Verifying again
on the user's machine needs a Sigstore client (a large dependency, and a network call for its trust root) and would answer a question the signed catalog has
answered. This changes if community catalogs are used by people who do not trust their writer; that can be added later on the same declarations.

1. **The catalog declares what can be verified**, per tool:

   ```toml
   [tool.provenance]
   method = "github-attestation"   # slsa | github-attestation | pgp | checksums | digest
   signer = "https://github.com/aquasecurity/trivy/.github/workflows/reusable-release.yaml"
   ```

   `signer` is required for the signed methods: the workflow that may have signed, or the fingerprint of the PGP key. A signature by anyone else is an error.
   Wheels have their method per artifact (`pypi-attestation` with the publisher, or `checksums`), because they differ within one tool.
2. **One script, `verify_provenance.py`,** verifies each artifact by its declared method and replaces running the separate ones by hand. It uses `gh
   attestation verify`, the existing SLSA code, `gpg` or Nabu's `PgpVerifier` for Dependency-Check, and a pinned version of `pypi-attestations` for wheels.
3. **CI enforces it.** A pull request that changes the catalog verifies the artifacts it changes; the Monday run verifies all; `release.yml` does not sign
   a catalog in which a declared method does not verify.
4. **No silent step back.** A new version of a tool may not declare a weaker method, or another signer, than the version it replaces, unless the pull
   request changes a list of accepted exceptions, so that a reviewer sees it.
   *As built:* `check_step_back.py` compares the declaration of every tool with that on `main` (pull requests) and in the release before (release). The
   list is `security-catalog/provenance-exceptions.txt`; only a line that the change adds counts. A tool under another id is a new tool.
5. **Users see it.** `nabu security tools list` and `search` show the method. Only a catalog whose signature is valid may be believed about it.

A release then needs the services of the publishers to be reachable. When they are not, the release fails and is run again; it is not signed unverified.

## Compatibility

The catalog is read strictly: an older Nabu rejects a catalog with `[tool.provenance]`. `nabu security tools catalog` fetches the catalog of the running
version, so this affects only someone who copies a newer catalog to an older installation.

## Steps

1. The fields in the catalog and the parser, shown by `tools list`.
2. `verify_provenance.py` for the checksums, SLSA and GitHub attestation methods, in CI and in the release.
3. PGP for Dependency-Check; the fingerprint is taken from the publisher's own documentation and reviewed in the pull request.
   *As built:* `verify_provenance.py` uses `gpg`. The key is fetched from `keyserver.ubuntu.com` at every verification, so that a revocation or an expiry is
   seen; a key that has expired or is revoked fails the verification, also for a signature that was made before.
4. PyPI attestations for the wheels that have them.
   *As built:* method `pypi-attestation` for a bundle. `signer` is the workflow of the Python (GitHub attestation), `[tool.provenance.publishers]` the publisher per
   package (not per wheel, so that it stays for a new version): a GitHub repository, or the e-mail of a Google service account. `pypi-attestations` is installed from
   `requirements-attestations.txt` (every package by hash). A wheel of another package has the hash that PyPI gives, and an attestation that PyPI has and the catalog
   does not declare is an error. The step back check also refuses a publisher that goes or changes. `tools list` says how many wheels are signed. The publisher of
   Semgrep's own wheels is `semgrep/semgrep-proprietary`, not `semgrep/semgrep`.

## Open for the maintainer

- A policy key `tools.require-signed-provenance` (default off; a lower layer may only turn it on) would refuse tools such as Gitleaks. Proposal: not in the
  first version.
- Verification at installation: proposal is not to build it (see above).
