# Review of a community publisher

A publisher in the keyring (`security-core/src/main/resources/io/github/potjerodekool/nabu/security/tools/community-keyring.txt`) may sign a
catalog whose tools count as **verified**: they install without `--accept-unverified` and run on the machine of the user without isolation.
An entry is therefore made only after a review that can be looked up, and only for a publisher who asked for it. A key in the keyring never makes
a tool *official*.

## What the publisher sends

Open an issue with the template *Community publisher*, with:

1. **Name**: one word, as it will stand in the keyring.
2. **Public key**: `ed25519:...`, from `nabu security keygen --private <file or keychain:NAME> --public <file>`. The private key stays with the
   publisher, outside any repository.
3. **The catalog**: its https address, the signature file next to it, and the source repository of the catalog.
4. **Per tool**: the source repository, how the released files are built (and whether that build can be reproduced), what proves that they come from
   that source (checksums, SLSA, attestations, PGP), the permissions the entry asks for (network, write access, environment) and why, and the license.
5. **Contact** for a security report, and how fast a key or tool is revoked when something is wrong.

## What the reviewer checks

Each point gets "yes", "no" or "not applicable" with a sentence of what was looked at, in the pull request that adds the entry.

- **Identity and key**
  - The publisher controls the source repository: the public key is in it, added by its own commit.
  - The publisher has the private key: the catalog verifies with `nabu security verify <catalog> --key <public key>`.
- **Source and build**
  - The source of every tool is public and is the one that the release comes from.
  - Every download is https, has a SHA-256 and matches what the publisher of the tool published (`security-catalog/tools/check_provenance.py`
    and `verify_provenance.py` can be run on the catalog).
  - How the files are built is written down; a reproducible build is preferred, and its absence is said.
- **Permissions**
  - `network`, write access and every environment variable that an entry asks for is needed for what the tool does. A credential is only a reference
    (`env:`), never a value.
  - The command has no script and no argument that loads code from the project that is scanned.
- **License**: named per tool and allows the use that the catalog makes of it.
- **Revocation**
  - The catalog has `issued`, and the publisher signs a fresh one at least every 30 days: an older list makes a gate with a verified tool of it
    INCOMPLETE (`tools.revocation-max-age-days`).
  - The publisher knows that `[[revoked]]` takes a tool back, and that a leaked key goes to Nabu's revoked keys.
- **It works**: with the key in `tools.publisher-keys` of a test project, `nabu security tools list --catalog <file>` calls the tools verified, and
  each tool installs and passes its health check.
  Do **not** put the key in `signing.trusted-keys`, although `keygen` suggests that for a key of your own: a catalog signed by such a key
  counts as *official*.

A "no" ends the review until it is solved. What was *not* looked at (for example the source code of a tool) is written down too: the review says
where a tool comes from and what it may do, not that it is free of faults. Signing proves origin and integrity, not safety.

## Adding and removing

A pull request adds one line to the keyring, with the address of that same pull request as the review:

```
<name> ed25519:<key> https://github.com/potjerodekool/nabu/pull/<number>
```

It reaches users with the next release of Nabu. A publisher is removed, and its key added to the revoked keys, when the key leaks, when the catalog
does something that the review did not allow, or when the publisher asks.
