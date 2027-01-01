# Nabu Secure: design

Status: **proposal** (epic #231); the model and the reports of #223 are built in the module `security-api`. Written 2026-12-22 from the architecture design "Nabu Secure" of 2026-12-20 (concept
1.0, in Dutch), with the decisions of the owner of the same day. Nothing of this is built yet. The idea counts; the
implementation may differ from the source document, and where it does, this document says so.

## Summary

Nabu Secure is a security layer for the Nabu ecosystem. A developer should be able to build safer software without
installing, configuring and maintaining a number of separate security products. Nabu gives one way to run security
checks, to set policy, to gate a build and to report, and it covers the supply chain (what goes into a build and what
comes out of it).

Nabu **orchestrates** existing tools and adds its own analyses where that is useful. All results become **one finding
model**. A policy engine judges the findings; a gate engine decides whether a phase of the software lifecycle may go on.

## Decisions

Taken by the owner on 2026-12-22:

| Topic | Decision | Why |
|---|---|---|
| First slice | **A core of our own on top of `nabu.lock`**: SBOM, dependency verification, vulnerability matching against local OSV data, the finding model and the build gate. External scanners come after it, behind a contract that is designed now. | `nabu.lock` already has every resolved artifact with its SHA-256, so the first useful result needs no external tool. |
| Configuration format | **TOML**: a `[security]` section in `project.toml` and an organization policy file in TOML. | The source document uses YAML; Nabu uses TOML for `project.toml`, `module.toml` and `nabu.lock`. One format for the ecosystem. |
| Modules | **Few modules, packages inside**: `security-api`, `security-core`, `security-tools`. Split later where a second user needs it. | The source document lists about 50 submodules; Nabu's modules are coarse (`build`, `tools`, `native-image`). |
| Standalone use | **Later.** The core has no dependency on a Nabu build or on the compiler, so that a CLI or a plugin for other build systems can use it. | First `nabu build` and `nabu.lock`. |

Open decisions were written up as proposals: see [Decisions of #230](#decisions-of-230).

## Principles

These are decided; every later issue follows them.

- **Secure by default.** A new project gets safe settings; an organization can enforce minimums.
- **Language agnostic.** Universal checks (secrets, dependencies, licenses, containers) need no language support; analyses
  that need a language or the compiler's IR are separate.
- **Tool independence.** The core has no compile-time dependency on a scanner. A tool is a replaceable executor.
- **Uniform findings.** Every tool's output is translated to one model; the original result is kept for audit.
- **Policy separate from tools.** A tool detects; Nabu judges the finding and decides about gates.
- **Fail closed for mandatory checks.** A mandatory check that could not run gives `INCOMPLETE`, never a silent `PASS`.
- **Privacy by design.** No source code and no credentials go to an external service without explicit configuration and
  consent. For each tool it is visible what it sends.
- **Offline-capable.** Local checks and earlier fetched intelligence stay usable without a network; the age of the data is
  always shown, and an offline scan on outdated data is not presented as a current, full check.
- **Extensible but controlled.** Plugins are possible but isolated and run under an explicit trust model.
- **Auditable.** Configuration, tool versions, decisions, exceptions and release evidence can be traced.

## Where it fits in Nabu

```
nabu build / nabu test        nabu security ...  (CLI)          IDE / CI later
        |                              |
        +----------- security-core ----+          orchestrator, policy engine, gate engine,
                          |                        SBOM, intelligence, reports
                    security-api                   contracts and model (no dependency on the build or compiler)
                          |
                    security-tools                 adapters to external scanners, tool manager, runtimes (later)
```

What `nabu build` already gives (`docs/plan-nabu-build.md`) and Nabu Secure uses:

- `nabu.lock` with every resolved artifact and its SHA-256; `--locked` (no resolving, no writing); a changed hash is an error.
- A repository client that accepts only https (localhost excepted) and does not fall through to another repository after a
  checksum mismatch.
- An offline mode and a local cache (`~/.nabu/repository`).

The build calls the gate; the gate and the policy are not part of the compiler. The compiler may later give extra
analysis input (AST, semantic model, NHIR/SSA, bytecode, native binaries), but **must never become a required dependency
of the security core**.

## Model (issue #223)

`SecurityFinding`: id, ruleId, category (vulnerability, code, secret, license, configuration, supply chain), severity
(INFO, LOW, MEDIUM, HIGH, CRITICAL), confidence, title, description, location, componentId, vulnerabilityId,
sourceTool, **fingerprint** (stable between scans, so a finding can be followed and an exception can name it),
references and status. Later: exploitability, reachability and remediation.

`GateOutcome`:

| Outcome | Meaning |
|---|---|
| `PASS` | All mandatory conditions are met. |
| `WARN` | There are findings that do not block. |
| `FAIL` | A mandatory condition is not met. |
| `INCOMPLETE` | A required check could not run completely (a missing scanner, an outdated mandatory database, a failed analysis). **Not a PASS**; policy says how it is treated, and for a mandatory check it fails the gate. |

`AnalysisProvider` (id, capabilities, `analyze(context)`) is the contract for an analysis, whether it is built in or an
adapter to an external tool. Capabilities state languages, file types, phases, needed tools, platforms and offline ability.

Reports: JSON, and SARIF for static-analysis findings. SBOMs (CycloneDX, SPDX) are another kind of document with another
purpose; they are not SARIF.

## Configuration and policy (issue #224)

Layers, from the weakest to the strongest:

| Layer | Role | May it weaken the layer above? |
|---|---|---|
| Nabu defaults | Safe base settings. | n/a |
| Organization policy | Minimum requirements, mandatory checks, central rules. | n/a |
| Project policy (`project.toml`, `[security]`) | Project additions and stricter rules. | No |
| Developer preferences | Local preferences, extra checks. | No |

The resolver computes the **effective security configuration**; every setting can be traced to the file and line it
comes from (`nabu security config effective`). A project cannot switch off or relax an organization requirement.

Exceptions have a reason, an owner, a scope and an **expiry date**; they are traced in the audit information. An exception
for one finding never exempts other findings or later versions. An expired exception is evaluated again and can fail a
gate. Which roles may approve an exception is a policy setting.

Credentials are never in project files or in the repository history: a secret setting is a reference to an environment
variable or the OS keychain, and a literal is refused.

An illustration (not a schema; the formal schema, with types, validation, versioning, merge behaviour and error handling,
is part of #224):

```toml
# project.toml
[security]
profile = "strict"

[security.analysis]
sast = true
secrets = true
dependency-scan = true

[security.gates.build]
block-on = ["CRITICAL", "HIGH", "MEDIUM"]
```

### As built (#224, module `security-core`)

- **Files.** The organization policy is `~/.nabu/org-policy.toml`, or the file named by `NABU_SECURITY_POLICY`; it has `[security]`
  only and `format = 1` (a file without a format, or with another one, is refused). The project policy is the `[security]` table of
  `project.toml` (the build ignores it; it only allows the table). The developer's preferences are `~/.nabu/security.toml`, in the
  form of the organization file. How the organization file gets onto a machine (a Git repository, a download checked against a hash)
  is not part of the resolver, which reads a file.
- **The floor.** Nabu's defaults can be changed by any layer. What the organization, project or developer layer has set is a floor for
  the layers below it: a lower layer can switch on, block more, shorten limits and narrow the approvers, and cannot do the opposite.
  The error names both values and both files (and the line).
- **Settings.** `profile` (basic, standard, strict), `analysis.{sast,secrets,dependency-scan,license-scan,sbom}`,
  `gates.<phase>.{block-on,mandatory,block-exploited}` for development, build, release and deployment, `gates.release.{require-sbom,
  require-signature}`, `vulnerability-data.max-age-days`, `exception-policy.{max-days,approver-roles}`, `credentials.<name>`.
  An unknown key is an error with its line. `nabu security config effective [--project <dir>]` prints every setting with its origin.
- **Exceptions** are `[[security.exceptions]]` with `fingerprint` (the 64 characters of one finding: no wildcard), `reason`, `owner`,
  `scope` (`project` or `module:<name>`), `expires` (a date) and `approved-by`. They are in the organization or the project policy;
  the developer's file may not have them (they would relax the gates of the project). An exception is applied only if it has not
  expired, lasts no longer than `exception-policy.max-days` from today and, when the organization names `approver-roles`, has one of
  them. The ones that are not applied (expired, too long, not approved, or matching no finding) are returned as problems, so that the
  gate (#225) can fail on them; the last day still counts.
- **Credentials** are references (`env:NAME`, `keychain:NAME`); a literal secret is refused and its value is not repeated in the message.
  They are used for one thing: the key that `tools update-data` needs (`credentials.NVD_API_KEY` for Dependency-Check), before the environment variable
  of that name. Only the reference of the developer (`~/.nabu/security.toml`), else of the organization, counts: one in `project.toml` is not used, as a
  checked-out repository must not choose which secret of the machine is sent to a service. `nabu security credential set keychain:NAME` keeps such a secret
  (asked for or piped in, never an argument); a signing key of Nabu is not given to a tool and not replaced by it.

## Gates (issue #225)

*Decided and built on 2026-12-30 (#442): an ordinary build keeps the check of the dependencies and leaves the external tools to `nabu security analyze`, CI and the
release gate; see `docs/code-security-design.md`.*

Four phases: **development** (fast feedback), **build** (full check of the software and its dependencies), **release**
(evidence that the artifact can be trusted) and **deployment** (artifact and target environment). Only the build gate is
in the first slice.

- A mandatory gate cannot be skipped by another command: `nabu build`, `nabu test`, a daemon build and `--locked` all go
  through the same lifecycle step. Switching a gate off is a policy change, not a flag.
- A failed gate fails the build with the reason; `INCOMPLETE` for a mandatory check fails it too, with what could not run.
- The orchestrator uses the cache: an analysis is skipped when its inputs did not change and the stored result is still
  valid (including the age of the vulnerability data).

Lifecycle extension points, from the source document: dependency resolution (verification, vulnerability scan, license
scan), source analysis (secrets, SAST, language analyzers), compilation (compiler security checks, IR analysis, hardening
validation), artifact analysis (binary scan, SBOM), build gate, release (signing, provenance) and deployment (artifact
verification, environment scan, deployment gate). The first slice builds the dependency, SBOM and build-gate steps; the
others are named, not built.

### As built (#225, module `security-core` and `WorkspaceBuilder`)

- **One door.** `WorkspaceBuilder.build` is what `nabu build`, `nabu test`, `nabu run` and `nabu native` all call. The gate is in it, after
  the dependencies are resolved and the lock is complete and checked and **before anything is compiled or packed**, so a blocked build
  leaves no new output. There is no flag that skips it: switching it off is a change of the policy (`gates.build.mandatory = false`,
  or `analysis.dependency-scan = false`, which the build then says in its warnings). A policy that cannot be read stops the build; it is
  never taken for "no policy".
- **Only in a project with a policy.** The gate is active when the project has a `[security]` table, or an organization or developer
  file exists. Without any of them Nabu Secure does nothing, so a build that never asked for it does not start to fail because there is
  no vulnerability data. With a policy the defaults apply: the build gate is mandatory and blocks CRITICAL and HIGH.
- **Judgement** (`GateEngine`): an open finding of a severity in `gates.build.block-on` is FAIL; other open findings, findings with an
  accepted exception, and exceptions that are expired, too long, not approved or unused are WARN; what could not be checked (no data,
  data too old, components that cannot be matched) is INCOMPLETE; the worst wins, and nothing that is not PASS becomes PASS. FAIL and
  INCOMPLETE block when the gate is mandatory. Every reason names the severity, the advisory, the component, the first 12 characters of
  the fingerprint (to write an exception) and the remedy; an accepted finding shows the reason, the owner and the expiry of its exception.
- **Exceptions per module.** With several modules the exceptions are evaluated per module (`scope = "module:<name>"` covers one); one
  is reported as unused only if no module has its finding.
- **The result** is written to `target/nabu/security/last-gate.json` (the JSON report, with the age of the data) and shown by
  `nabu security status`. `nabu security gate build|release [--project] [--module] [--data]` runs a gate without building (exit 1 if it
  blocks). The release gate also writes the SBOM of every module to `target/nabu/security/<module>.cdx.json` when `gates.release.require-sbom`
  is true. With `gates.release.require-signature` it checks the signatures of the jar, the SBOM and the provenance (see "As built (#229)").
- **The deployment gate** (built later): `gate deployment --artifacts <dir>` judges the files that are rolled out, without the project:
  signatures of every file (`gates.deployment.require-signature`, default true), an SBOM that describes every file and is matched against
  today's data (`require-sbom`, true), and the hashes of the provenance (`require-provenance`, false). The defaults are strict: without a
  trusted key nothing is accepted. As the release gate, it leaves out the parts linked into a native executable and says so. **Not done:**
  the environment that is deployed to, and signatures of Cosign.
  **Kubernetes manifests** (`--manifests <dir>`): every container image is pinned to a digest (`require-image-digest`, default true) and the
  tools of `tools.manifests` (Trivy, Checkov; the analysis itself is theirs) run on the manifests, not the tools for source. An admission
  controller is not built: Kyverno and the policy controller of Sigstore do that. **Not done:** the signatures and contents of the images, and
  rendering templates.
- **Native parts.** The build gate leaves out the parts of a native executable that are not in the lock and says so; the check of an
  executable belongs to the release gate.
- **Not done:** the cache of analyses (every build matches again; it is a lookup in memory, not an analysis that costs time); the
  phase development (`gate` accepts build, release and deployment); the other hooks (source analysis, secrets, licenses,
  artifact analysis), which have no code behind them yet; the daemon and the Maven plugin (they do not go through
  `WorkspaceBuilder`; the Maven plugin builds with Maven).

## SBOM (issue #226)

Nabu makes a CycloneDX SBOM itself from `nabu.lock` and the build: every locked artifact with the same hash as the lock,
scopes, the module and the compiler and tool versions. It says **where the inventory is incomplete**: statically linked
or vendored code (the native runtime has vendored components, see `THIRD-PARTY-NOTICES.md`), JDK classes compiled into a
native image, resources copied from elsewhere. A component whose origin cannot be established reliably is marked, not
left out. SPDX comes after CycloneDX.

### As built (#226, module `security-core`)

`nabu security sbom [module] [--project <dir>] [--native] [--format cyclonedx|spdx] [--output <file>]` writes CycloneDX **1.5 JSON** for one module (the module
may be left out when the project has one). Checked on the lock of the petstore demo: 130 components.

- **From the lock.** Every artifact of the module's entry in `nabu.lock` is a component with its SHA-256, a package URL
  (`pkg:maven/...`, with `classifier` and `type` when they are not the default), and a scope (`compile` and `runtime` are `required`,
  `provided` is `optional`, `test` is `excluded`; the original scope is in `nabu:scope`). What the lock keeps under
  `<module>:processors` and `<module>:junit-console` is in the SBOM as `excluded`, with `nabu:purpose`. The modules of the workspace
  that the module depends on are components marked `nabu:origin = workspace`.
- **The graph.** Since format 3 the lock says who asks for each artifact (`by module` or `by <coordinates>` lines), and `dependencies` of the SBOM
  follows it (`nabu:graph = resolved`): the module depends on what it declares, on the modules of the workspace and on the native parts, an artifact on
  what its POM asks for, also when the version it names lost. Of the processors and tools only what is declared and not already used by the module is
  directly under it. A lock of an earlier format has no graph: the SBOM stays flat (`nabu:graph = flat`) until `nabu build --update`, because reading a
  locked build does not read POMs.
- **Supplier and licenses.** `nabu.lock` records per artifact what its POM, or the nearest parent, names (`license`, `supplier` lines); the SBOM gives
  them, with the SPDX id only for names and URLs that can mean one license. What is not there is `unknown` (`nabu:license`, `nabu:supplier`), never guessed.
  The supplier of the product is `sbom.supplier` in the policy.
- **Incomplete is said.** With `--native` (or a `[native]` table in `module.toml`) the SBOM also lists what is in a native executable and
  not in the lock: the C runtime of Nabu (version of Nabu), the JDK classes that are compiled in, `libgc`, `libgcc` and, on Windows,
  `libwinpthread` (from the toolchain of the build machine). The last four have **no version**: it is not recorded anywhere. They
  carry `nabu:incomplete` with the reason and are in a composition with the aggregate `incomplete`; the metadata says how many.
- **Repeatable.** The serial number is derived from the content, and the time is `SOURCE_DATE_EPOCH` when it is set, so that the same
  inputs give the same document.
- **The reader of the lock is Nabu Secure's own** (it may not depend on the build); `LockFormatCrossCheckTest` in the build module
  writes a lock with the build's class and reads it with this reader.
- **SPDX:** `nabu security sbom --format spdx` writes the same inventory as SPDX 2.3 JSON, for who asks for that format. The gates, the scan and the signatures keep to CycloneDX.
- **Not done:** the SBOM is not checked against the module's *current* `module.toml` (a lock that is out of date gives an SBOM of
  the old lock: run `nabu build` first); the per-jar contents of a native image (which classes of which jar are reachable); resources and
  shaded code inside a module's own jar.

## Vulnerability intelligence (issue #227)

A local database (SQLite) of normalized advisories, starting with OSV, which has version ranges per ecosystem. The
source, the download time and the provenance of every record stay next to the normalized data; conflicting version ranges
or CVSS scores stay visible, and no single source is presented as the truth. `nabu security update` fetches the data;
nothing else needs the network. The database age and state are always in the report, and the policy sets how old is too
old (`maxAgeDays`).

Matching is local: no source code and no list of dependencies leaves the machine. An online API lookup is off by default.
Reachability, when it comes, only orders findings: no path found never means safe.

### As built (#227, module `security-core`, package `osv`)

- **`nabu security update [--from <zip|dir|file>] [--url <https url>] [--sha256 <hex>] [--data <dir>]`** puts the OSV records of the
  Maven ecosystem into a local database (default `~/.nabu/security/osv`, or `NABU_SECURITY_DATA`). Without `--from` it downloads
  `https://osv-vulnerabilities.storage.googleapis.com/Maven/all.zip`: only `https` (`http` to the loopback address only, so that the
  downloader itself can be tested), to `<file>.part`, resumed with a `Range` request, the size checked against `Content-Length`, the
  SHA-256 computed and checked against `--sha256` when given. **It is the only command that uses the network**; `scan` never does.
  A source is replaced as a whole and the state is written last, so a failed update leaves the old database in place.
- **`nabu security scan [module] [--project <dir>] [--data <dir>] [--native] [--format json|sarif] [--output <file>]`** makes the SBOM of
  the module (#226), matches it against the database and writes the report (findings, what is incomplete, and under `data` the state of
  the database: the source, the url, when it was fetched, the number of records, the SHA-256 of the archive and the age in days). No gate
  yet (#225): the outcome is PASS only when nothing is incomplete.
- **What is in the database.** One normalized advisory per line (`advisories-osv.jsonl`) and `state.json`; every advisory keeps its
  source, its id and aliases, and the SHA-256 of the record as received, which is also in the finding. Two sources would be two
  records: nothing is merged. Only advisories with a Maven package are kept; ranges of type GIT are not.
- **Matching** follows the OSV rules (`versions`, and the events `introduced`, `fixed`, `last_affected` in order of version) with the
  version order of Maven (a copy of the build's `Version`; `VersionCrossCheckTest` compares the two). Remediation is the lowest `fixed`
  version above the one in use, or the statement that the advisory names none.
- **Severity** is the CVSS v3 base score of the record (computed here, bands of the specification); without a vector that can be scored
  (v2, v4, none) the word that GitHub puts in `database_specific`; without that MEDIUM, and the finding says that this is an assumption.
- **INCOMPLETE and not PASS** when: there is no database; the database is older than `vulnerability-data.max-age-days` of the policy
  (default 7; the findings it does have are still reported); or components cannot be matched because they are not Maven packages with
  a version (the native parts without a version of #226). A database that cannot be read is an error, never an empty database.
- **Deviation from the issue: no SQLite.** It needs a native library for every platform Nabu runs on, and a scan reads and indexes the
  data in memory anyway; so the database is plain files, private to `OsvStore`, which can be replaced later.
- **Extra sources (built):** `update --source <name>` keeps the advisories of a vendor or of the organization, in the OSV format, beside the OSV
  data of an ecosystem; each is replaced on its own, a plain `update` downloads those with an https address again, and the oldest source sets the
  age of the data (so a source that is not refreshed makes a gate INCOMPLETE). Other formats (CSAF) are not read.
- **Not done:** the NVD in the built-in matching (the OSV Maven data has the GitHub advisories; the NVD is matched by Dependency-Check, a tool of the catalog); online lookup (off, nothing is sent); an incremental update (the archive is
  downloaded in full each time, about the size of the OSV Maven bucket); SEMVER ranges are compared in the order of Maven, which is
  the same for the versions that semantic versioning allows; reachability; a signature on the archive (OSV publishes none: the checksum is of what was received, not proof of origin; #229).
- **A stored SBOM (#383, built).** `nabu security scan --sbom <file>` matches a CycloneDX JSON SBOM, of Nabu or of another tool such as Syft, without
  the project. The report names the file, its SHA-256, the tool that made it, its signature and the state of the data. A component that is not a Maven package
  with a version makes the result INCOMPLETE; a signature that does not verify refuses the file. **Where the SBOM of a release is kept:** with the released
  files, signed (`nabu security sign`; the release gate writes `target/nabu/security/<module>.cdx.json`, which `nabu clean` removes, so it has to be copied).
  Nabu keeps no archive of its own. The Cyber Resilience Act asks for the technical documentation to be kept for at least ten years or the support period.
- **Exploited vulnerabilities (#384, built).** `nabu security update --kev` (or `--kev-from <file>` without the network) keeps the CISA Known Exploited
  Vulnerabilities catalog next to the advisories, with its source, time and SHA-256; a plain `update` refreshes one that was downloaded. A finding whose
  CVE, or an alias of it, is in it is marked (`exploited` in the JSON and SARIF report, a note in the reasons of a gate). `gates.<phase>.block-exploited`
  (default false) blocks on it whatever the severity; an accepted exception still counts. With it on, a missing catalog or one older than
  `vulnerability-data.max-age-days` makes the gate INCOMPLETE. **Limits:** a vulnerability that is not on the list may be exploited too, and Nabu
  reports nothing to an authority (the Cyber Resilience Act asks that of the manufacturer).
- **VEX (#385, built).** `nabu security vex` writes CycloneDX 1.5 VEX from the statements of the maintainer in `nabu.vex.toml` (status `not_affected`,
  `affected`, `fixed` or `under_investigation`; `not_affected` needs a justification; owner and date are required). A statement names one version by its
  package URL; one for a version that is not used is left out and said. **Accepted exceptions of the policy are not exported**: accepting a risk says nothing
  about whether the product is affected. The file is signed like any other (`nabu security sign`). **For a stored SBOM**, `vex --sbom <file>` takes the components from it
  instead of from the project (the statements still come from the project or `--statements`); its signature is checked as `scan --sbom`
  does, the document names the file and its SHA-256, and package URLs are compared without their qualifiers.

## Tools and runtimes (issue #228, not in the first slice)

The contract is designed early so that tools can be added without changing the core; the integrations follow the first
slice (candidates: Gitleaks for secrets, OSV-Scanner or Semgrep, then Trivy, Syft, Cosign, Checkov, and for native code
the Clang static analyzer, sanitizers and fuzzers).

- A **catalog** of tool definitions with metadata, versions per platform, download location, **hash and signature**,
  license, permissions, network need, offline ability, capabilities and formats. A definition never runs arbitrary
  scripts with the user's rights.
- **Install steps:** check platform and runtime, resolve an allowed version by policy, download from an allowed source,
  verify checksum, signature and provenance, install into `~/.nabu/tools`, register, health check, activate. Tool versions
  are pinned so that builds use the same tools every time.
- **Runtimes:** a local process first, a container runtime later, behind an abstraction that is not tied to Docker.
  Nabu Secure keeps working without a container runtime. An untrusted community tool runs isolated.
- **Runtime safety:** no root, no privileged containers, no Docker socket; read-only input and a separate output
  directory; secrets by reference, never on a command line or in a log; network off unless the tool needs it; CPU, memory,
  process and time limits; clean-up afterwards; tool output is validated as untrusted input.
- **Trust levels:** Official, Verified Community, Unverified Community (explicit consent, isolation, a clear warning).
  Signing proves origin and integrity, not that a plugin is safe; official plugins also get least privilege.

## Supply chain (issue #229)

On top of what `nabu build` does: allowed repositories per policy, a policy for modules without a checksum file,
verification of repository signatures where published; signing of release artifacts and SBOMs (keys in the OS keychain,
hardware or an external KMS, never a file in the repository) and `nabu security verify`; build attestation (source
revision, builder, tool versions, parameters, dependencies, result); and **reproducibility as a checked property**
(build twice, compare, report the differences). Pinning versions alone is not called reproducible.

### As built (#229)

- **Signing.** `nabu security keygen --private <file> --public <file>`, `sign <file> --key <env:NAME | keychain:NAME | key file>`, `verify <file>
  [--sig <file>] [--key <ed25519:... | file>]...`. Ed25519 (the JDK's own; nothing to install). A signature is `<file>.nabu-sig`, JSON with the
  SHA-256 of the file, the time, the signing public key and the signature over `nabu-signature/1`, hash, file name and time. A valid
  signature of a key that is not trusted is not valid: the keys that count are `signing.trusted-keys` of the policy (or `--key`);
  with none, nothing is trusted. Results: VALID, MISSING, MALFORMED, CHANGED (the file is not what was signed), BAD_SIGNATURE, UNTRUSTED.
- **Keys.** The private key is read only from a reference: `env:NAME` (the variable holds the three-line key text) or the path of a
  file. A file in the project directory or below a directory with `.git` or `project.toml` is refused, and `keygen` will not write one
  there. `keychain:NAME` is the keychain of the operating system: `keygen --private keychain:NAME` keeps the key there and
  `sign --key keychain:NAME` reads it: the Credential Manager of Windows (generic credential `nabu:NAME`), the keychain of
  macOS (`security`, service `nabu`) and the Secret Service of Linux (`secret-tool` of libsecret, with a keyring daemon).
  Nabu never replaces or removes an entry. This keeps the key out of files that are copied or committed; it does not protect
  against a program that runs as the same user, which can ask the keychain for it too. The key is not in an argument (only the
  reference is), a message, an exception or the signature file; a key that cannot be read is reported without any of its content.
- **Provenance.** `nabu security provenance [module]` writes `target/nabu/security/<module>.provenance.json` (`nabu-provenance/1`,
  in the spirit of SLSA): the jar and its SHA-256, the Git revision and whether the tree was dirty, Nabu, JDK and system, `SOURCE_DATE_EPOCH`,
  the hash of `nabu.lock` and every locked dependency with its hash. What cannot be found (no git) is written `unknown`.
- **Reproducibility.** `nabu reproduce [module...]` builds, removes `target/nabu` of every module, builds again, and compares the jars of
  every module byte for byte; when they differ it says which entries (content, time, order). It prints the JDK, the system and
  `SOURCE_DATE_EPOCH` of both builds. The jars of Nabu are written in a fixed order with a fixed time, which the check confirms
  on the test workspace.
- **Native executables (#289, part 3).** `nabu reproduce --native` makes the executable of the main module twice, each in an empty output directory and a JVM
  of its own, and compares them; when they differ it names the PE or ELF sections. Two things made executables differ, and both are handled. The link time that the
  Windows linker writes in the PE header and the debug directory: Nabu links with `--no-insert-timestamp`. The number of partitions of the code generation, which follows the number
  of processors: with `SOURCE_DATE_EPOCH` set it is 4 (`-Dnabu.llvm.partitions` still wins); without it, two machines may give different bytes. A third showed between two machines only: with `-g` the executable named the temporary directory, with a random name, that the bundled C runtime is unpacked into; it is written as `nabu-runtime` now (`-ffile-prefix-map`). On macOS that was not enough (2026-12-29, arm64, Apple clang 21): the temporary directory is behind a symbolic link (`/var` is `/private/var`) and the compiler writes its real path, so two builds that each compiled the runtime anew differed; the real path is mapped too. The path of the runtime objects in the debug map still differed between two caches in other places; with `-g` they are now copied into `nabu-runtime` under the output directory, which `-oso_prefix` leaves out, and `ReproducibleNativeImageIT` gives every build a cache of its own on macOS too (2026-12-30, arm64). Seen on Windows x86-64:
  two builds give the same bytes, in different directories too, with and without `-g`. **Two machines of the same kind** (Linux x86-64 and arm64, macOS arm64, Windows x86-64; `SOURCE_DATE_EPOCH` set, the second Linux one with two processors) give the same bytes, checked by `native-reproducible.yml`: on Linux without and with `-g`, on macOS without (with `-g` the executable names its object files, see below). **Two toolchains give other bytes** (2026-12-27, a small program without `-g`, Ubuntu 22.04 with gcc 11 and glibc 2.35 against Ubuntu 24.04 with
  gcc 13, both with the collector that comes with Nabu): of some 12,700 functions 12,210 had the same name and size; those that differ are by their names mostly the
  collector, the C runtime and the unwinder. Contents were not compared. Ubuntu 22.04 cannot link with its own libgc (8.0.6), which lacks `GC_get_my_stackbottom` and `GC_set_stackbottom`: Nabu
  uses the collector that comes with it there (a libgc older than 8.2 on Linux, unless `nabu.gc.vendored` says otherwise). **The petstore of two machines differed because its input did**
  (2026-12-27): two Linux x86-64 runners gave 203,911,744 and 203,907,648 bytes. Spring AOT does not generate the same code in every run: it processes the Spring Data repositories in another
  order, also within one job on one runner, which changes the numbers in the names it generates (`jpa.named-queries#4`, `JpaRepositoryFactoryBean__Autowiring4`) and the order in which the beans
  are registered. Where two runs had the same classes and AOT output and the same jars, the executables were the same, on an AMD EPYC 7763 and a 9V45 too. The build script of the demo now passes
  `-XX:hashCode=2` to the AOT step, as `nabu build` does (see below): 12 AOT runs on two runners then gave the same sources and classes, and two builds of the petstore on two runners the same
  203,911,744 bytes. **Another JDK** (2026-12-27, Windows x86-64, a small program, its classes compiled once): with each of eight builds of JDK 25 (Temurin 25.0.1 to 25.0.4.1, GraalVM CE 25.0.2
  and 25.4.4.1.1) two builds gave the same bytes, without and with `-g`. Between them the bytes depend on the update of the JDK: 25.0.1, 25.0.2 and 25.0.3 or later each gave another executable,
  while the vendor made no difference at the same version. So a build is replayed with the same version of the JDK; `<module>.build.json` and the provenance of a module name it. **Not
  shown:** another major version of the JDK; another JDK with a large program. On Linux x86-64 two builds give the same bytes too, without and with `-g`: `ReproducibleNativeImageIT` checks that in CI
  (`native-reproducible.yml`, for changes of the compiler, the backend or the runtime). Two builds in one JVM give the same bytes as well: the lambda classes are numbered per compilation (they were numbered per JVM).
  With PGO, two builds with the same `.profdata` file give the same bytes: the same test checks that on Windows where `llvm-profdata` 22 is installed, and in CI on Linux and macOS.
  Two training runs need not count the same, so `--pgo-train`, which trains anew, is **not** reproducible: four trainings of a small program (2026-12-27, Windows x86-64) gave four executables,
  from one and the same instrumented build; 2 to 11 of 11,852 functions had other counts, among them iterators of hash maps and sets. A build with the profile of the first of them gave its bytes again, so
  `--pgo-train` keeps the profile next to the executable (`<name>.profdata`) and the build is repeated with `--pgo`. **Another major version of the JDK** (JDK 21.0.7, the same program): two builds give the same bytes, without and with `-g`. Such an executable stopped at startup until #374; CI now builds and runs executables with JDK 21 too (`native-jdk21.yml`, a selection of the integration tests).
  **A large program (a Spring and JPA application, Windows x86-64).** Five things made its builds differ, and all are fixed: the compiler wrote the values of an annotation
  in the order of a hash map; the native backend kept the annotation values it read from class files, and a list of classes of the JDK, in maps whose order differs
  from run to run; what Spring AOT generates followed the random hash codes of the JVM (the AOT step runs with `-XX:hashCode=2`); and CGLIB numbered the methods of a
  proxied `@Configuration` in the order in which the JVM lists them (for the AOT step Nabu puts a copy of Spring's `FastClassEmitter` that sorts them before the jar; a version of that class that Nabu does not recognize gives a warning).
  Its jar is reproducible, and two native builds gave the same 176 MB.
  On Linux x86-64 two native builds of it from the same classes and AOT output, into two directories, gave the same 202 MB (2026-12-26), and so did two on Linux arm64. Its `petstore-linux` workflow checks that on request (`reproduce`, with `runner` for the machine).
  **On macOS arm64** (2026-12-29, the petstore without `-g`) two builds into two directories gave the same 181,030,264 bytes, and **with one profile (PGO)** two builds gave the same bytes on macOS
  arm64 (175,828,072) and on Linux x86-64 (200,800,376): `reproducepgo` of the same workflow.
  **JDK 21** (2026-12-29, all native integration tests, 167): on Linux arm64 one failed (`OpenWorldInterpreterE2eIT`, a crash that also happens with JDK 25 and on `main`, so it is not of
  JDK 21); on macOS arm64 one failed to link (`FileDispatcherImpl.force0` was missing), which is fixed and that test passed again. On Windows they were run later, with all the others (#439, #464).
  On macOS a build with `-g` only says in the executable where the debug information is (the object files, with their path and time): the linker leaves the output
  directory out of those paths and writes no times, so a debugger must be started from the output directory.
  The result of `--native` is kept in `target/nabu/security/<module>.native-reproducibility.json` with the SHA-256 of the executable; the provenance of a module
  that has an executable says its path, its hash and what that result says about it (another executable than the checked one is "not checked"). The native backend writes what it built an
  executable with to `<module>.build.json` next to it: target, optimization level, debug information, collector, `SOURCE_DATE_EPOCH`, the `nabu.*` properties that
  change the result (of a path only the file name) and the versions of the JDK (with its vendor), LLVM, the compiler, the linker and the headers of libgc. The provenance takes it over as
  `nativeExecutable.build` when the hash in it is that of the executable, else it says "unknown". It is what the build said of itself: nothing checks it. The release gate looks at it with `require-reproducible-native` (see "Second step" below).
- **Release gate** (`nabu security gate release`): with `gates.release.require-sbom` the SBOM is written, and with `gates.release.
  require-provenance` the provenance (a signed file is never rewritten by the gate: it would not be the one that was signed). With
  `gates.release.require-signature` the jar, the SBOM and the provenance each need a VALID signature of a trusted key; anything else
  is a FAIL that no severity set and no exception can turn into a warning (`GateEngine` has a list of failures for conditions of this kind).
- **Allowed repositories.** `dependencies.allowed-repositories` is a list of url prefixes; every repository of the project and of the
  modules that are checked must start with one (empty: any), in every gate. The settings follow the same rule as the approver roles:
  a lower layer may narrow the list, never widen it.
- **Second step (#229).** `nabu reproduce` keeps its result per module in `target/nabu/security/<module>.reproducibility.json` (with the SHA-256 of the
  jar it was made for); the provenance of a jar says what that result is for **that jar** (a result for another jar counts as "not checked"). The release
  gate has `gates.release.require-reproducible` (default false; a lower layer may only turn it on): without a result for this jar that says reproducible,
  it fails. `gates.release.require-reproducible-native` (also off by default) asks the same of every native executable, from `nabu reproduce --native`; if no module has an executable the gate is INCOMPLETE. With `require-signature`, a valid signature is no longer enough: a signed **SBOM** must have the same components (by package URL, the parts of a
  native executable that are not in the lock left out) as the one made from `nabu.lock` now, and a signed **provenance** must be for the `nabu.lock` and
  the jar that are there; otherwise the gate fails and says to make and sign them again. A project with no `[repositories]` has **no default
  repository** (the fetcher says so), so there is nothing to check against `dependencies.allowed-repositories` for it.
- **Signatures of repositories, first step (#289).** When `nabu build` downloads a file it also asks the repository for `<file>.asc`: a detached PGP
  signature (an armored one, `PGP SIGNATURE` or, as picocli and MapStruct publish it, `PGP MESSAGE`; at most 64 KiB) is kept next to the file in the local repository, `<file>.asc.none` says there is none, and nothing is written when
  it could not be asked (a network error; a file that was in the cache already and an offline build do not ask). The download never fails because of it.
  `nabu security signatures [--project] [--repository]` says per artifact of `nabu.lock` whether the repository has a signature, has none, or was not looked at.
  **Nothing is verified:** no key is trusted for any artifact yet, so a signature here only says that one exists.
- **The PGP verifier (#289, part 2a).** The module `security-pgp` holds `PgpVerifier`, which verifies a detached signature against one pinned primary key (the full
  fingerprint) with Bouncy Castle, the only dependency of that kind. Nothing calls it yet: the pins, the key command and the check in the build and the gates are parts 2b to 2e
  of `docs/pgp-verification-proposal.md`.
- **Pins in `nabu.lock` (#289, part 2b).** `pin <groupId> <fingerprint>` lines (the full 40 character fingerprint of a primary key, a group matched exactly, several allowed for one group)
  before the first module; a lock with pins says `format 2`, one without is written as before. The build keeps them when it writes the lock; `LockReader.readPins` reads them.
  Nothing uses them yet.
- **Revocation when offline (#289, part 2e).** `dependencies.key-max-age-days` (default 30; a lower layer may only shorten it) is how old the data of a key in the key store may be: a build
  cannot learn of a revocation, only `deps keys refresh` can. A signature that verifies with older data is `KEY_STALE` (a warning in `warn`; INCOMPLETE, never a pass, in `fail`, with the
  refresh command). The keyring of the organization is not judged by it.
- **A revocation list of the organization (#289).** `dependencies.revoked-keys = ["<40 hexadecimal characters>", ...]` in the organization policy (or a lower one: it only grows) names primary keys that the
  organization no longer trusts. A signature by such a key counts for nothing (`BAD`, a failure in `fail`, a warning in `warn`; an exception of the project can cover it), also when the key data in the key store
  is older than the revocation, and `deps keys pin` refuses the key; `deps keys list` shows it. Only full fingerprints are accepted (a key id would never match a pin). This is the offline answer to a
  revocation that the key data does not show: the organization hears of it and puts it in the policy it distributes.
  `dependencies.revoked-keys-file` names a file with more of them (relative to the policy file that names it; one full fingerprint per line, then perhaps a reason; empty lines and `#` lines are comments),
  so that the list can be kept and updated without editing the policy. The keys of both count. A line that is not a key is an error with its line number (the gate is INCOMPLETE, never a shorter list), and
  a lower layer cannot name another file.
  `dependencies.revoked-keys-url` (https; http only to localhost) with `dependencies.revoked-keys-signer` (the full fingerprint of a key) is a list that Nabu fetches: the same text format, with a detached OpenPGP
  signature at the same address plus `.asc`. `nabu security deps keys revocations` fetches both (it is the only network use, and the server learns that you ask), checks that the signer made the signature,
  and keeps them in `<nabu home>/revoked-keys/`. A build is offline and uses the kept copy, **checked against the signature again each time**, so a copy that was changed on the disk counts for nothing. Three things
  keep it honest. (1) The signature: a list that the key of the policy did not sign is not kept and does not replace what is there; the signer's key comes from the key store (`deps keys fetch`) or the keyring.
  (2) The date in the signature: a validly signed list that is older than the one that is kept is refused, since an old list is the one without the newest revocations. (3) The age:
  `dependencies.revoked-keys-max-age-days` (7 by default; a lower layer may only shorten it) is how long the fetched copy may be used; a copy that is older, or was never fetched, makes the gate INCOMPLETE (never a pass),
  with `run: nabu security deps keys revocations`. The keys of the policy, of the file and of the fetched list all count. The list names keys, not artifacts, and its signature is the only trust it needs: the
  transport (https) is not trusted for it. Not built, on purpose: a list that is signed by more than one key, or that has an expiry of its own. The signature, the refusal of an older list and the maximum age already keep a forged, rolled back or stale list out; a second signer only helps against a stolen signer key, and an expiry of its own would let the publisher decide what `revoked-keys-max-age-days` leaves to the organization.
  A server whose certificate comes from a certificate authority of the organization needs that authority in the trust store
  of the JDK, for example with `-Djavax.net.ssl.trustStore` in `NABU_JAVA_OPTS`; the message of a failed fetch says so.
  keyserver.ubuntu.com answers for some revoked keys with the revocation signature alone. `refresh` and `fetch` add such a
  revocation to the key in the store if the key itself made it; a revocation that the store has is never undone by a later
  answer. Without the key in the store nothing can be checked: nothing is kept and the message says not to trust the key.
- **Pins in the policy (#289).** `[[security.dependencies.signature-keys]]` with `group` (one group id, matched exactly), `fingerprint` (the full 40 hexadecimal characters of the primary key, never a key id) and an
  optional `reason` says once, for every build that the policy covers, which key may sign what a group publishes: the same statement as a `pin` line of `nabu.lock`. The organization and the project may
  have them; the developer preferences may not (what to trust is decided where it is reviewed). A signature counts if a key of the policy or of the lock verifies it; the key data still comes from the key
  store (`deps keys fetch`) or the keyring. `deps keys list` shows them, `suggest` leaves their groups out, `nabu security policy` lists them.
- **The output of the gate.** With many artifacts in one state the gate says one line per state (how many artifacts in how many groups, three of them, what to do, and `nabu security signatures --verify`
  for all), not one per group; a signature that does not hold (`BAD`, a failure) is named per artifact, up to three, then `and N more`.
- **Which key to pin (`deps keys suggest`).** `nabu security deps keys suggest [--project] [--repository]` reads the kept `.asc` files of the groups that have no pin and says which key each
  *claims* to be made with (key id, and the fingerprint if the signature says it), and, for a key that is in the key store, the primary fingerprint and the `pin` command. Offline, writes and fetches
  nothing. The claim comes with the files that it is about, so it only saves looking for the key; the fingerprint must be compared with a source that the person trusts before `--accept`.
- **Settings for the check of signatures (#289, part 2d-1).** `dependencies.require-signature = "off" | "warn" | "fail"` (default `off`; a lower layer may make it stricter, not weaker),
  `dependencies.keyring` (a file with the keys of the organization, relative to the policy file) and `[[security.dependencies.signature-exceptions]]` (`artifact` = `group` or
  `group:artifact`, `reason`, `owner`, `expires`; not allowed in developer preferences). They are read, layered and shown by `nabu security config effective`; **nothing uses them yet**
  (the check is 2d-2, the gate 2d-3).
- **The check of signatures (#289, part 2d-2).** `nabu security signatures --verify [--strict]` checks, offline, the `.asc` files that the build kept against the pin of the group
  in `nabu.lock` and the key of that pin (`~/.nabu/keys`, or `dependencies.keyring`), and tells per artifact: `VERIFIED`, `UNSIGNED`, `NOT_PINNED`, `KEY_MISSING`, `BAD`, `EXCEPTED`
  (a signature exception of the policy that still counts) or `UNKNOWN` (no signature was looked for). Exit code 1 for `BAD`, with `--strict` for anything that is not `VERIFIED` or `EXCEPTED`.
  **The gate (#289, part 2d-3):** with `dependencies.require-signature = "warn"` every state but `VERIFIED` and `EXCEPTED` is a warning; with `"fail"` a `BAD` signature fails the gate and
  `UNSIGNED`, `NOT_PINNED`, `KEY_MISSING` and `UNKNOWN` make it INCOMPLETE (never a pass, each with the command that fixes it). The file must be the one of `nabu.lock` (same SHA-256). An exception
  that has ended, or that ends later than `exception-policy.max-days` from today, does not count (the second one is a warning). The gate reads only what is on disk: it never fetches a key or a signature.
  **With `"off"`, or without a policy (#228):** a pinned key (of `nabu.lock` or of the policy) is still an explicit statement about who may sign, so `nabu build` fails on what
  contradicts it: a signature over other bytes (`BAD_SIGNATURE`), one by another key (`NOT_PINNED`), a revoked key, or a file that is not the one of `nabu.lock`. Only groups with a pin are
  judged, and a signature exception of the policy still counts. Nothing else is said: not a missing signature or key, not "another key" while one of the pinned keys is not there, and not
  `KEY_NOT_VALID_AT_SIGNING` or `MALFORMED`, which old key data or an unknown algorithm can cause.
  **The test launcher:** `nabu test` fetches the JUnit console launcher (lock group `<module>:junit-console`) before the gate looks, so that it is checked like the rest; the files that only
  that group names and that a build without tests did not fetch are `NOT_USED` (a note, not a problem), because nothing of them ran.
  **The report and the SBOM (#289, part 2d-4):** with the setting on, `last-gate.json` and `nabu security status` have `dependency-signatures: 120 VERIFIED, 3 UNSIGNED (of 123)`, and the SBOM
  (`nabu security sbom`, and the one of the release gate) has per component `nabu:signature` (the state), `nabu:signing-key` (the full fingerprint, for `VERIFIED`) and, for `EXCEPTED`,
  `nabu:signature-excepted` and `nabu:signature-exception-until`. With the setting off the SBOM and the report are as they were.
- **The key command (#289, part 2c).** `nabu security deps keys list | fetch <fingerprint> [--keyserver <https url>] [--from <file>] | pin <group> <fingerprint> [--accept <fingerprint>] |
  unpin <group> | refresh`. Keys are kept in `~/.nabu/keys/<fingerprint>.asc` (the module `security-pgp` reads them), only if the answer holds a key with exactly the fingerprint asked and
  that key has a self-signature that verifies; a pin is written to `nabu.lock` only with `--accept` and the full fingerprint again. Only `fetch` and `refresh` use the network.
- **A key in a KMS:** `nabu security sign <file> --cosign <awskms|gcpkms|azurekms|hashivault>://...`. The connection is that of Cosign, not one of
  Nabu; Nabu passes the reference on, with the variables of that service only, and puts the reference in the audit log. The result is a Cosign
  signature: Nabu's own verification and the deployment gate do not read it. Tried against a Vault in development mode (`security-tools.yml`,
  Linux), **not against AWS, Google Cloud or Azure**.
- **Not done:** keyless Sigstore for the signatures of a user (see below).
- **A key on a hardware token (#289, part 4).** `nabu security sign <file> --pkcs11 <provider configuration> --alias <name> --pin <env:NAME |
  keychain:NAME>` signs through the SunPKCS11 provider of the JDK. The provider of JDK 25 (and of 27) has **no Ed25519**, so such a key is ECDSA on
  P-256: the signature file says `"algorithm": "ECDSA-P256"` and the public key is `ecdsa-p256:<base64>`, which `signing.trusted-keys`, `verify --key`
  and the revocations take as they take `ed25519:` keys. An older Nabu reads such a signature as malformed, which is not valid. The configuration file
  names a library that is loaded into the process, so it is refused in the project or a repository; the PIN is only a reference. Tested against SoftHSM
  (`pkcs11.yml`), **not with a hardware token**. **Not built:** making keys on the token
  (`keytool` or the tool of the vendor does that).
- **Keyless signing and Sigstore (#289, part 4): not built, on purpose.** Signing with Cosign and a key of your own is built (#388). Keyless signing
  needs an identity provider and writes the identity (often an e-mail address or a CI workflow) into a public log; that does not fit a build on a
  developer machine or without network. The releases of Nabu are signed keyless (#458): a CI workflow makes them, and that workflow is the identity that the signature records.
- **Algorithm.** Ed25519 was chosen because the JDK has it. A hook of the tooling pointed at an announcement (2 December 2026) that
  names ML-DSA-87 for signatures; the JDK of this build has no ML-DSA, and the format names its algorithm (`"algorithm": "Ed25519"`),
  so another one can be added without breaking the files that exist.

### As built (#228)

The contract, the catalog, the installer, the local runtime and the adapters. The catalog (`security-catalog/catalog.toml`) holds six real tools:
Gitleaks, OSV-Scanner, Semgrep, Trivy, Hadolint and OWASP Dependency-Check; each has a test against the real binary (skipped unless
asked for with a system property of its own) and a job in `security-tools.yml`.

- **Commands.** `nabu security tools [list]`, `search <text>`, `install <id> [--version v] [--accept-unverified <sha256>]`, `uninstall <id>`,
  `update [id]`, `run <id>`; `--catalog <file>` (default `~/.nabu/security/catalog.toml`), `--key` (a key that may sign the catalog; the keys of
  `signing.trusted-keys` count too), `--project`. Tools live in `~/.nabu/tools/<id>/<version>/<platform>/`; `installed.json` says which version is
  active, the hash it was checked against, the trust level and what a run needs, so a run does not need the catalog.
- **Catalog.** A TOML file (`format = 1`, `[[tool]]`, `[[tool.version]]`, `[[tool.version.artifact]]`), read strictly. A tool has: id, name,
  license, category, trust, whether it needs the network or works offline, `command` (the arguments only), `output` (`stdout` or `file`),
  `ok-exit-codes`, `timeout-seconds`, `health-check`, the names of environment variables it may receive, and per version and platform a
  url, a **sha256 (required)**, an optional size, a kind (`file` or `zip`) and the executable. **A definition has no script:** the only
  placeholders in `command` are `{input}` (the project) and `{output}` (a result file in a directory that is removed afterwards); the
  executable comes from the verified artifact, is a relative path without `..`, and no shell is involved.
  **`{files}` (for a tool that reads files, not a directory, such as a Dockerfile linter):** an argument that is exactly `{files}` (once) is replaced by the files of the project whose
  **name** matches a pattern of `file-types` (`["Dockerfile", "Dockerfile.*", "*.dockerfile"]`; letters, digits, `. _ -` and `*`, more than only `*`, never a directory), as absolute
  paths in sorted order. The search never follows a symbolic link (a link to a file or a directory is not a file of the project, so a link cannot make a tool read outside it), does not
  search `.git`, and **more than 200 files or directories deeper than 40 is an error that makes the run INCOMPLETE**, never a silent cut. A project with no such file has nothing to find:
  the run is complete with no findings and the tool is not started. The patterns are kept in the registry with the rest of the definition. A tool in a container sees each file as
  `/in/<n>/<name>`, so its findings name those paths (not mapped back to the project).
  **`{artifacts}` (for a tool that reads the jars of a module, such as Dependency-Check):** an argument that is exactly `{artifacts}` (once, not together with `{files}`) is replaced by the
  files that `nabu.lock` names, found in the local repository (`~/.nabu/repository`, the layout of Maven), as absolute paths in sorted order, each file once, every module and every scope
  (a test dependency is looked at too). It is strict: **a file of the lock that is not in the repository, or whose SHA-256 is not the one of the lock, makes the run INCOMPLETE** and the tool
  is not started (a tool that looks at fewer or other files than the lock has is not a pass), a link is not followed, and more than 5000 files is an error. No `nabu.lock`, or a lock
  without artifacts: complete with no findings and the tool is not started. **`{artifacts-dir}`** is one argument instead: a directory outside the output directory with copies of those files at
  their paths relative to the repository, removed after the run, for a tool that can take a directory and whose command line would become too long (a Windows batch file: 8191 characters).
  The same rules hold, and a finding names the same relative path. **`platform = "any"` for a main artifact** (an archive, `zip` or `tar.gz`, of something that runs on every platform,
  such as a Java program): the tool is installed under the platform of the machine like any other, the hash is the same for every platform; one file (`kind = "file"`) is made for a platform
  and cannot be `any`, and a version has either a main artifact for `any` or per-platform ones, not both.
  **Data that a tool keeps (`data-dir = true`, `{data}`):** a tool such as Dependency-Check has a database that it learns (the NVD) and that is too big and too changeable to be in the
  installation, whose whole content is hashed (`treeSha256`) and read-only for a run. The data is in `~/.nabu/tools-data/<id>`, beside the installation and not in its hash; `{data}` (once, a
  whole argument) is that directory. The entry names its refresh: `data-update` (arguments, with `{data}` and, for a key, `{key}` as whole arguments), `data-update-key-env` (the **name** of
  the environment variable that holds the key: the value is in no file, no registry and no message, and what the tool prints is shown with the value replaced by `***`) and `data-max-age-days`
  (1 to 3650, default 7). **`nabu security tools update-data <id>` is the only step that has the network and the only one that writes the data**; a run never has the network and never writes it.
  The update is refused for a tool that is not verified (it would get a key and the network), for a revoked tool and for one whose installation changed. Only a successful update (exit code 0)
  writes the date (`tools-data/<id>.updated`); a run on data that does not exist, or is older than `data-max-age-days`, is **INCOMPLETE** and the tool is not started. Uninstalling a tool leaves
  its data (it is large; remove `tools-data/<id>` by hand). In a container the data directory is mounted read-only for a run (as any path in the arguments) and read-write for the update
  (as the writable directory). A writable directory was tried against real engines (see below); an update of data in a container was not.
- **Where the catalog is signed.** With the key of #229 (`nabu security sign catalog.toml`); the catalog has the trust it declares only if its
  signature is valid for a trusted key, otherwise **every tool in it is unverified**, whatever it says. The official catalog is meant to
  be published with the Nabu releases and signed with the release key (decision of #230); that publishing is not built.
- **Install.** Platform check, version (the highest with an artifact for the platform, ordered as the versions of the build, so 1.10 is above
  1.9), source (`https` only), download, **hash checked twice** (by the downloader and on the bytes that are used) and the size,
  unpack (an entry outside the directory is an error), the executable, the **health check**, and only then the registry. A failure removes
  what was made; the active version never changes to something half installed. A tool that is not verified needs `--accept-unverified
  <sha256>` with the hash of the catalog (consent for these bytes, not for what the catalog says later), and its health check is **not run**
  while the runtime does not isolate; `update` does not carry that consent over to a new version.
- **Runtime.** `ToolRuntime` has `isolates()`, so that a container or sandbox runtime can be added behind it without a product in the interface.
  `LocalProcessRuntime` enforces: no shell, a clean environment (the system variables a process needs, a work directory as `HOME` and `TEMP`,
  and only the variables the definition names: a secret is passed by name and is never an argument), no standard input, a time limit that
  also stops the child processes, a limit on what is kept of the output without blocking the tool, a work directory that is removed, and a
  refusal to run as root. It **cannot** enforce: network off, a read-only input, memory and CPU limits. It says so (`isolates() == false`), and a tool
  that is not verified is therefore **not run** in it.
- **Analysis.** `ToolAnalysis` is an `AnalysisProvider`. It never throws for the tool: not installed, needs isolation, needs the network while
  the run is offline, an exit code that is not an ok one, a timeout, output over the limit and output that is not SARIF are all `incomplete`
  reasons, so a mandatory gate is INCOMPLETE and never a silent pass. `SarifAdapter` treats the output as untrusted: size and number of
  results limited, control characters removed, texts shortened, paths relative to the project and never outside it, severity from
  `security-severity` or else from the level; the result of the tool is kept in `originalResult`, **except for secrets** (it would hold the secret).
- **Decided here:** a tool that is not installed shows up as INCOMPLETE (with the command that installs it); the first tools are Gitleaks (secrets, needs no
  language support) and OSV-Scanner or Semgrep.
- **Pinning (third step of #228).** `nabu.tools.lock` next to `nabu.lock` (a file of its own, because `nabu build` writes `nabu.lock` again at every
  build; commit it): `tool <id> <version> <platform> <sha256>`, one line per tool and platform, read strictly (a tool has one version in a project).
  `nabu security tools pin [id...]` writes the installed, verified tools (a tool that is not verified is not pinned), `unpin <id>` removes
  them; `install` without `--version` installs the pinned version and refuses a catalog that has other bytes for it than the pin; `update`
  leaves pinned tools alone (install the new version, then `pin`). The gates do not run a tool whose installed version or hash differs from
  its pin, or that is pinned only for other platforms: **INCOMPLETE**, with the command that installs the right one. A file that cannot be read
  is INCOMPLETE too. `tools.require-pinned` (default false; a lower layer may only turn it on) makes a named tool without a pin INCOMPLETE.
  A build without a policy runs no tool, and warns when an installed tool is not the one that `nabu.tools.lock` pins (nothing about a tool that is not
  installed, and never a failure).
- **Gitleaks (the first real tool).** `security-catalog/catalog.toml` is the source of the official catalog (a release signs it with the release key; the
  file in the repository is not signed, so a tool in it counts as unverified until it is). The entry for Gitleaks 8.30.1 has the artifacts for
  `windows-x86_64` (zip), `linux-x86_64`, `linux-aarch64` and `macos-aarch64` (`tar.gz`, a kind the installer now unpacks with the same rules as a
  zip, and without links or devices), each with the SHA-256 from the checksums file of the release. It runs `gitleaks dir <project> --report-format sarif
  --redact --exit-code 2`: 0 is nothing found, 2 is secrets found, 1 is a failure of the tool itself (so a failure is INCOMPLETE and not a finding), and
  `--redact` keeps the secret out of the result. A secret without a level in the SARIF counts as HIGH, so that the default `block-on` of the build gate blocks it.
  To use it: `nabu security tools install gitleaks --catalog security-catalog/catalog.toml` (after signing the catalog, or with `--accept-unverified <sha256>`
  and a runtime that isolates), `nabu security tools pin gitleaks`, and `tools.secrets = ["gitleaks"]` in the policy.
  **Tested** on Windows with the real binary (`GitleaksTest`, skipped unless `-Dnabu.gitleaks.archive=<release archive of this platform>` is given): the hash in the
  catalog equals the real archive, `gitleaks version` passes the health check, a planted token is found at the right file and line and is not in the finding,
  a clean project has no findings, and the build gate blocks and passes accordingly. **Not tested:** the three `tar.gz` entries against the real archives
  (the unpacking is tested with an archive made in the test). Without a configuration of the organization Gitleaks reads a `.gitleaks.toml` in the scanned project, so a project can allow what it likes (see the next point).
- **Configuration of the organization for a tool.** `[security.tools.config]` gives a tool a configuration file (`tools.config.<id>`, with `<id>` of lower
  case letters, digits, `_` and `-`): the path is relative to the policy file that names it and is kept as an absolute path. The tool is then run with the
  `config-args` of its catalog entry (`{config}` is the path) **instead of what it finds in the project**, and the gate says which file was used, with its SHA-256 and the
  layer that named it. A lower layer may not give another file than a higher one (like any weakening); a file that does not exist, or a tool whose entry
  has no `config-args`, makes the gate INCOMPLETE. For Gitleaks the entry is `--config {config} --ignore-gitleaks-allow`, so a `.gitleaks.toml` of the
  project and `gitleaks:allow` comments in the source no longer count: **what is allowed is decided by the organization.** The real Gitleaks test shows
  both sides: with a project that allows its own secret the gate passes, with the configuration of the organization it blocks. The file itself is not
  signed or pinned (its hash is in the report); a policy distributed as in the decisions of #230 carries it with the policy.
- **OSV-Scanner (the second real tool, and the first that needs the network).** The entry for OSV-Scanner 2.8.1 (`kind = "file"`: the release is the binary itself) has
  `windows-x86_64`, `linux-x86_64`, `linux-aarch64` and `macos-aarch64`, with the hashes of the release. It runs `osv-scanner scan source -r <project> --format sarif`:
  exit 0 nothing found, 1 vulnerabilities found, **128 nothing it can read (no lock file) and 127 its own failure are not ok codes, so a project it cannot read is
  INCOMPLETE and never a pass.** It reads lock files and SBOMs of other ecosystems (npm, Cargo, Go, Python, Maven `pom.xml`, ...) and **not `nabu.lock`**: for a Nabu project the
  own check of the build gate is the one that matters, and this tool is for repositories that have more than that. It asks api.osv.dev and deps.dev, so the entry says
  `network = true`, and the gates run it only with `tools.offline = false`; the offline mode of the tool (cached databases) is not used. The severity comes from the
  `security-severity` score in its SARIF, and the fingerprint of a finding includes its message (the package), so an exception for an advisory in one package does not hide
  it in another. The entry has `config-args = ["--config", "{config}"]`: without the configuration of the organization a project can ignore any advisory in its own
  `osv-scanner.toml`, which the real test shows. **Tested** on Windows with the real binary and the network (`OsvScannerTest`, skipped unless `-Dnabu.osvscanner.binary=<release file>` is given): the hash
  equals the real file, `--version` is the health check, a package with known advisories gives findings of category VULNERABILITY with a CRITICAL among them, an offline run and a
  directory without lock files are INCOMPLETE, and the configuration of the organization overrules the project's. **The build gate runs it from the policy** (`tools.dependency-scan = ["osv-scanner"]` and `tools.offline = false`; `dependency-scan` is the analysis of the gate's own check of `nabu.lock`, and a tool is an addition to it): a vulnerable lock file blocks, a lock file without known advisories passes, a project it cannot read (no lock file: exit 128), an offline run and a tool that differs from its pin are INCOMPLETE and never a pass. **Without transitive resolution:** OSV-Scanner asks a repository what the dependencies of a `pom.xml` depend on, which fails for the modules of a multi-module project that are not published (snapshots). `tools.resolve-transitive = false` runs a tool with the `no-resolve-args` of its catalog entry (`--no-resolve`): it then checks only what the build files name, and the result says so. The default is `true`, and a lower layer cannot turn it off where a higher one has set it. `nabu.lock` is not affected: the gate's own check reads all of it. A run in which the resolution failed is INCOMPLETE, also when OSV-Scanner found something and exits with 1 (`incomplete-output` of the catalog entry: what it writes to stderr then); what it found is kept. An installed tool gets both when it is installed again. **Not tested:** the three other platforms.
- **The signed catalog of a release.** Every release publishes `catalog.toml` (from `security-catalog/catalog.toml`) and `catalog.toml.nabu-sig` as files of the
  GitHub release (decision: with every release of Nabu). `nabu security tools catalog` fetches the pair of the version that is running (`--url` for another place, needed in a
  development build) into a directory of its own and puts it at `~/.nabu/security/catalog.toml` **only if the signature is valid for an official key**, a key in
  `official-keys.txt` of this Nabu (the keys of `--key` and of `signing.trusted-keys` count for the check too); a catalog that is not accepted, is changed, has no signature or
  cannot be fetched leaves the one that is there as it was. The commands that read the catalog (`list`, `search`, `install`, `update`) count the official keys
  as trusted, so a tool of the official catalog has the trust it declares. In `release.yml` the job `publish` signs the catalog with the secret
  `NABU_RELEASE_SIGNING_KEY` using the `nabu` of the release it has just built, **checks the signature against `official-keys.txt` (so that a wrong secret is found by the
  release and not by the users), and only then attaches both files**; without the secret the release gets no catalog and the log says so, and an unsigned catalog is never
  published. **The release key** (id `12d497a42e16c578`) was made on 2026-12-22 on the owner's machine (the private key in `~/.nabu/release-signing/`, outside the repository) and its public key is in `official-keys.txt`. **Still needed from the owner:** the secret `NABU_RELEASE_SIGNING_KEY` in the settings of the repository (the three lines of the private key file); until it is set a release has no catalog. The workflow has not run
  (it runs on a tag), so the step is checked by reading and by the tests of the command, not by a release. There is no revocation of a key yet: a key that is lost is removed from
  `official-keys.txt` in the next release.
- **Revoking keys.** A key that leaked or was lost is revoked, and a revocation wins over every list of trusted keys. `revoked-keys.txt` (a resource of this Nabu, next to
  `official-keys.txt`; entries are the public key `ed25519:...` or its 16-digit key id, with a reason after `#`) is shipped with every release, and a policy can add
  more with `signing.revoked-keys` (organization, project, developer: a lower layer may add and never remove, like `tools.*`). A signature of a revoked key has the status `REVOKED`
  in `nabu security verify`, the build and release gates, and the catalog (`Catalog.load`, `nabu security tools catalog`, `install`, ...: a catalog of a revoked key is refused
  by `catalog` and its tools are unverified again when it is read). It holds also for what the key signed **before** the revocation, because a leaked key has signed anything:
  releases signed with it must be signed again. A revoked key is also taken out of `official-keys.txt`; the release workflow checks its signature with the `nabu` it just built,
  so a revoked key stops a release. **Limits:** a revocation reaches a user only through a new release of Nabu (or the policy of their organization or project); there is no list that is
  fetched at run time, no revocation by time (before/after), and no revocation in the signature files themselves.
- **Checking installed tools (`nabu security tools check [id] [--run-unisolated]`).** The registry now records the SHA-256 of the executable **as it was unpacked**
  (`executableSha256`; for an archive that differs from the hash of the download) and the health-check arguments. `check` compares the executable on disk with it
  (`CHANGED` when it differs or is gone, exit code 1) and then starts the health check. **Every run of a tool does the comparison too**: a tool whose executable has changed since the
  install is INCOMPLETE in a gate and is not started. A tool that is not verified is still not started in a runtime that does not isolate (the local one): `check` says
  `NOT_STARTED` for it, after the comparison, and starts it only with `--run-unisolated`, an explicit decision per run, for the bytes the user accepted by hash; a tool that passes is
  registered as health checked. `--run-unisolated` exists only for `check`: **a gate never starts a tool that is not verified**, whatever was checked before. Tools installed before
  these fields existed have no hash to compare and no recorded health check: `check` says so and asks to reinstall. **Limits:** the comparison protects against a change after the install, not
  against a change in the same files by something that also rewrites `installed.json`; what the tool does when it runs is as before limited by the runtime, not by this check.
- **Output formats.** `output-format` in a catalog entry is one of `sarif` (the default), `nabu-findings`, `semgrep-json`, `trivy-json` and `hadolint-json`, kept in the registry, and `OutputFormats` picks the
  adapter; every adapter treats the output as untrusted (limits, cleaned texts, relative paths, no original for secrets) and an output it cannot read is INCOMPLETE and never a pass.
  `nabu-findings/1` is for a tool or a wrapper made for Nabu: `{"format": "nabu-findings/1", "findings": [{"ruleId", "severity", "message", "title"?, "path"?, "line"?, "confidence"?}]}`,
  with **no defaults to hide behind**: a missing `ruleId` or `message`, and a `severity` that is missing or not CRITICAL/HIGH/MEDIUM/LOW/INFO, is an error for the whole output.
  `semgrep-json` reads `semgrep --json` (ERROR is HIGH, WARNING MEDIUM, INFO LOW, the confidence from the metadata); **a run with `errors` (a file it could not parse, a rule that timed out)
  did not look at everything and is INCOMPLETE**, and the matched code (`extra.lines`) is not kept. Semgrep has an entry now (see "Semgrep as the third real tool"); the adapter is tested with a run of it.
  `trivy-json` reads `trivy ... --format json` (SchemaVersion 2): the category of a finding comes from its list (Vulnerabilities, Misconfigurations, Secrets, Licenses), CRITICAL/HIGH/MEDIUM/LOW
  map as they are and **UNKNOWN counts as MEDIUM** so that a finding nobody has judged is not hidden under a threshold; another SchemaVersion, an unknown severity or an entry without its id is
  an error for the whole output, no `Results` is a run that found nothing, and what a secret matched, the code of a cause and the `Match` are not kept. It is written from the documented
  output of Trivy and tested with that; Trivy has an entry now (see its section) and the adapter has read real output of it.
  `hadolint-json` reads `hadolint --format json` (a list of `code`, `level`, `message`, `file`, `line`): every finding is a CONFIGURATION, **error is HIGH, warning MEDIUM, info LOW, style INFO**,
  an empty list is a run that found nothing, and anything that is not that list, a missing `code` or `message` or an unknown level is an error for the whole output. It is written from the
  documented output and tested with that, and with a run of the real Hadolint 2.17.0 (see "Hadolint as the fifth real tool"). Not done: other formats.
- **The real tools in CI.** `.github/workflows/security-tools.yml` runs `GitleaksTest` and `OsvScannerTest` with the real binaries on Linux x86-64 and arm64, macOS (Apple Silicon)
  and Windows, when the catalog or the code of the tools changes (and by hand). `.github/scripts/fetch-catalog-artifact.py` downloads each file from the address in `security-catalog/catalog.toml`
  (https only) and deletes it unless its SHA-256 and size are the catalog's, so the tests run with the bytes that the catalog names; a step then fails the job when a test was skipped, so
  that a missing binary is never a green run. This covers the `tar.gz` entries of Gitleaks on Linux and macOS, which were untested before. OSV-Scanner uses the network (api.osv.dev; the name and version of one
  public npm package). The other workflows have no binaries and skip these tests.
  **macOS runs weekly, not for every pull request:** the hosted macOS arm64 runners are short of capacity (GitHub says so in an annotation), and a job that gets no runner is cancelled after 15
  minutes with no test run: that happened on 3 of the 4 pull requests that ran it (28 macOS jobs since October: 8 cancelled without a runner, several that waited 5 or 10 minutes). A pull request
  runs Linux x86-64, Linux arm64 and Windows; macOS runs by hand and on Mondays at 05:00 UTC, so a change that breaks only macOS shows within a week, and not before a merge.
- **Pinning and signing the configuration of the organization.** `nabu security tools pin <id>` pins, besides the tool, the configuration that the policy gives it
  (`tools.config.<id>`) as a line `config <id> <sha256>` in `nabu.tools.lock`; a pin of a configuration that the policy does not give any more is taken away by the next `pin`, and
  `unpin` takes it with the tool. The build gate does not run a tool whose configuration **differs from the pin** (INCOMPLETE: "has changed since it was pinned", with the command that
  pins the new one), nor one whose pinned configuration **the policy no longer gives** (a weaker setup is not accepted silently); with `tools.require-pinned` a configuration that is not
  pinned is INCOMPLETE too. A change of the organization's rules therefore shows in the commit history of every project and no build changes meaning without one. **Signature:** a configuration
  with a `<file>.nabu-sig` next to it (`nabu security sign <file>`) must have a valid one of a trusted, not revoked key (INCOMPLETE otherwise), and the new policy key
  `tools.require-signed-config = true` (strictness like the other booleans: a lower layer cannot switch it off) requires one. **Limits:** the pin is in the project, so the project's own commit decides
  to take a new configuration (that is the point: it is visible, not that it is prevented); a signature proves which key signed the bytes, not that the rules are good.
- **The keyring of community publishers.** Trust now has a ceiling that comes from the signature of the catalog: a key that is trusted (official keys, `signing.trusted-keys`, `--key`) allows
  OFFICIAL, **a key of the keyring allows VERIFIED at most, and anything else UNVERIFIED**; a tool is never more than its ceiling, whatever it declares, so a community catalog cannot make
  a tool official. The keyring is `community-keyring.txt` of this Nabu (`<name> <ed25519:key>  # the review`; empty: no publisher has been reviewed yet, and an entry is made only in a
  pull request that names the review of #230: repository, build, permissions, license) plus `tools.publisher-keys` of a policy (NAMES: a lower layer may only narrow it). A revoked key
  counts for neither list, and a changed or unsigned catalog is unverified as before. A VERIFIED tool installs without `--accept-unverified`, is health checked, can be pinned and **runs in the local runtime**
  (only UNVERIFIED needs isolation). `nabu security tools keyring` shows which keys count for what (official, publishers, revoked), and `list` says when a catalog counts as verified at most.
  The review process is in `docs/publisher-review.md`. **Not done:** a first publisher. The revocation list inside a catalog is built (next point).
- **The list of revoked tools in a catalog.** A catalog can have `issued = "<time>"` (the release stamps it into the file it signs) and `[[revoked]]` entries (`id`, optional `version` and
  `sha256`, `reason`, `date`; strict like the rest). `Revocations` (`revocations.json` in the store of the tools) keeps the last list of every signing key, **only from a signed catalog**
  (a catalog that is not signed has no say, and `list` says that its revocations are not used), and **never an older one in place of a newer one** (reading an old copy of the catalog does not
  undo a revocation). It is checked **when a tool is installed** (a revoked tool, version or artifact hash is refused, and `update` takes the newest version that is not revoked) and
  **when it is started** (a gate, `tools run` and `check`: INCOMPLETE, never a pass), also offline. A list of a publisher of the keyring **cannot revoke an official tool**. A **verified tool of a
  community catalog** also needs a list of its catalog that is not older than `tools.revocation-max-age-days` (default 30; a lower layer can only make it smaller), or a gate that uses it is INCOMPLETE:
  with no list, no issue date or a list that is too old it says which. The key of the catalog is recorded with the tool (`catalogKey`) for that. An official tool needs no fresh list, and a tool that is
  not verified is not run without isolation anyway. **Limits:** it is as fresh as the last catalog that was read (`nabu security tools catalog` or `list --catalog`); nothing is fetched by itself,
  and a revocation of a key (not of a tool) is still as in "Revoking keys". The release workflow now stamps `issued` when it signs the catalog.
- **A tool that is a bundle (a Python and wheels).** Semgrep is a Python package of about 70 packages, not one binary. A catalog entry can have, besides the **main artifact** of a platform (the one with
  the `executable`: a distribution of Python as `tar.gz`), any number of **wheels** (`kind = "wheel"`, `into = "<directory of the install>"`, `platform` of the platform or `any` for `py3-none-any`): a wheel is a
  zip with a hash like every artifact, and it is unpacked into `into` (the `site-packages` of that Python), so the tool starts as `python -s -m <package>` without pip, without an install script and without
  network at install time other than the downloads of the catalog. Of a wheel only `purelib` and `platlib` of a `.data` directory are used (scripts and headers are left out), a file in a directory called `bin`
  gets the executable bit, and an entry outside `into` refuses the whole install. `skip-links = true` (a `tar.gz` only) leaves symbolic links out instead of refusing the archive: a Python distribution has them.
  **The hash of a bundle** (what `pin`, the consent for a tool that is not verified, and `Installed.sha256` use) is the SHA-256 of the sorted hashes of its parts, one per line; for a tool of one artifact it
  is the hash of that artifact. Every part is downloaded, hashed twice and checked against `size`, and a revocation that names the hash of one part (or of the bundle) stops the install. **Not covered:**
  the integrity check of a run (`executableSha256`) was of the executable only; the hash of the whole installation (below) now covers the rest.
- **The script that makes the block of such a tool.** `security-catalog/tools/python_bundle.py --package semgrep --version 1.190.0 --python 3.13` prints the `[[tool.version]]` block: for every platform
  the Python of python-build-standalone (`install_only`, URL, SHA-256 and size from the release metadata of GitHub) and a wheel for every package that Semgrep needs on that platform (URL, SHA-256 and size
  from PyPI). It resolves the requirements itself (markers per platform, extras, the newest version that everything allows; a package that asks for more than the rest allows is given up for an older
  one, which is what settles the OpenTelemetry packages) and takes a wheel that runs on that Python (`cp313`, `abi3` of an older Python, `py3-none-any`; glibc up to 2.34, macOS up to 14). It reads
  metadata only and downloads no file. **Its output is a proposal:** the diff of the catalog shows every URL and hash, a person reads it, and it counts only when the release signs the catalog. For
  Semgrep 1.190.0 it finds 83 wheels (62 that are the same everywhere, 5 or 6 per platform for `cffi`, `cryptography`, `pydantic-core`, `rpds-py`, Semgrep itself and on Windows `pywin32`).
  Its tests (`python -I security-catalog/tools/test_python_bundle.py`, offline, needs `packaging`) are not run by CI yet.
- **Semgrep as the third real tool.** The entry `semgrep` in `security-catalog/catalog.toml` is a bundle (see above) of the Python 3.13 of python-build-standalone and 83 wheels, made by
  `python_bundle.py` for Linux x86-64, Linux arm64, macOS (Apple Silicon) and Windows. It runs as `python -s -m semgrep.console_scripts.pysemgrep scan --json --metrics=off --disable-version-check --quiet
  --config {config} {input}` (`python -m semgrep` is refused by Semgrep itself; `pysemgrep` is the Python CLI that the `semgrep` command starts) and the output is read by the `semgrep-json` adapter.
  **Semgrep has no rules of its own here and the policy must give a rules file (`tools.config`).** A tool that has `{config}` in its `command` (not in `config-args`) cannot run without one, and a gate run
  without a configuration is INCOMPLETE and does not start it: the real Semgrep, started without `--config`, runs with no rules, exits with 0 and reports nothing, which would be a pass. It is offline
  (`network = false`, metrics off, no version check). `LocalProcessRuntime` now also sets `USERPROFILE` (a Python on Windows cannot find a home directory without it). The installer puts the last lines of
  the standard error of a failed health check in its message. **`SemgrepTest`** installs the real thing from the signed catalog (about 250 MB from GitHub and PyPI; only with `-Dnabu.semgrep.real=true`,
  and `-Dnabu.semgrep.home=<dir>` keeps the install and the downloads) and checks the hashes, the health check, one finding of a rule on `eval`, and the incomplete run without rules. **Run on Windows and on Linux x86-64
  (WSL, Ubuntu 25.10, glibc 2.43) at first**; the job `semgrep` of `security-tools.yml` now runs it on all four platforms by hand and every Monday. The first Linux run found that the
  site-packages of a Python differs per platform (`python/lib/python3.13/site-packages` against `python/Lib/site-packages`): the main artifact now says it (`site-packages`) and a wheel says `into = "{site-packages}"`.
- **The hash of the whole installation.** When a tool is installed, `TreeHash` makes a manifest of every file under its directory (type, size, SHA-256, path, sorted; links and other files
  are in it as what they are and are never followed) before anything is run in it; the SHA-256 of that text is `treeSha256` in `installed.json` and the manifest is kept next to the
  directory (`<id>/<version>/<platform>.manifest`). Every run, and `nabu security tools check`, compares the executable first and then recomputes the manifest: **a changed, added or
  removed file anywhere in the installation** (a `.py` in site-packages, a `.pth` that Python runs at start-up, a `__pycache__` file that it would import) makes the tool INCOMPLETE
  and it is not run; the message names the first three differences if the kept manifest is the recorded one (a manifest that was changed too gives no details, only the change). To keep
  an ordinary run from changing its own installation the local runtime sets `PYTHONDONTWRITEBYTECODE=1`. A tool installed before this was recorded has no `treeSha256` and only the
  executable is compared (reinstall it). **The cost:** about 6,300 to 6,800 files for Semgrep, 1.4 s on Linux (WSL) and 2.4 s on Windows (with a virus scanner) per run. Not covered: permissions
  and dates, and a change by someone who can also rewrite `installed.json` (the registry is the anchor, like the executable hash before).
- **A runtime that isolates (a container).** `NABU_TOOLS_RUNTIME=docker` or `podman` (`NABU_TOOLS_IMAGE`, and `NABU_TOOLS_ENGINE` for the path of the program) makes the gates, `tools run` and
  `tools check` run the tools in a container (`ContainerRuntime`); `local` is the default. `isolates()` is true, so **a tool that is not verified is started and health-checked** (before, a gate never
  started it). The container has no network (only a tool whose definition says `network = true` gets the default one), a read-only root file system, no capabilities, `no-new-privileges`, limits on
  processes (1024) and memory (4 GB), the install directory read-only as `/tool`, every absolute path in the arguments that exists read-only as `/in/<n>` (a file keeps its name), the one writable
  directory of the run as `/out`, a work directory and `/tmp` in memory, and only the variables that the definition names, passed **by name** (never a value on a command line). **The image is
  named by digest** (`name@sha256:...`): a tag is refused. It is only a base: the tool comes from the install directory, which has been checked against its hashes, so a tool built for another
  operating system than the container's (a Windows program) does not start there. A run that takes too long is stopped by asking the engine to kill the container by name. `RunRequest` now
  carries the install directory, the writable directory and whether the tool needs the network. **Tested with a stand-in for the engine** (command line, mounts, environment, exit code, time limit,
  an engine that is not there) and against real engines (see "The container runtime against a real engine"). The sandbox is as good as the engine and the image: a container is not a virtual machine.
- **A review you can look up.** A line of `community-keyring.txt` is `<name> <ed25519:key> <review>`, where the review is the https address of the pull request that names what was reviewed
  (source, build, permissions, license). A line without one is **not an entry** (`Keyring.parse`), and `nabu security tools keyring` shows the review next to each publisher. The list is still
  empty: no publisher has been reviewed, and one is not made up for the sake of the list.
- **Not built, on purpose: revoking a key from a time on.** A signature has no trustworthy time: the `issued` date of a catalog is written by whoever signs, so a leaked key could sign
  a catalog that is dated before the revocation and it would still count. A revoked key therefore stays revoked for everything it ever signed (`revoked-keys.txt`), and a tool is stopped by its own
  entry in `[[revoked]]`, which does have a time (`tools.revocation-max-age-days`). A list of revoked tools that is fetched while a gate runs is not built either: a gate that needs the network is
  a gate that can be stopped by taking the network away; the list that comes with the signed catalog (and its age limit) is what is checked, also offline.
- **Dry run of the signing of the catalog.** Started by hand (`workflow_dispatch`), `release.yml` also runs the job `publish` up to the signing: it signs the catalog with the secret, checks the signature against
  `official-keys.txt` and keeps `catalog.toml` and `catalog.toml.nabu-sig` as the artifact `dry-run-catalog` (7 days). **Only the push of a tag runs the step Publish**, also when a run is started by hand on a tag.
  Without the secret a dry run fails (it has nothing to sign with), while a release goes on without a catalog and a warning. The version of such a run is `0.0.0-dev`, the way the build job names its files. What
  the dry run does not show is the fetch by `nabu security tools catalog` from a published release (that needs one), nor a run on a tag.
- **The hashes of the catalog against the publisher.** `security-catalog/tools/check_provenance.py` compares the SHA-256 of every artifact that comes from a release of Gitleaks, OSV-Scanner or
  python-build-standalone with the checksums file that the publisher put in the same release (`gitleaks_<v>_checksums.txt`, `osv-scanner_SHA256SUMS`, `SHA256SUMS`); a hash that differs, a
  file that is not listed and a checksums file that cannot be read are errors. This finds a catalog that pins other bytes than the release has, not a release that was compromised by its
  publisher (the checksums file is next to the files): for that, see "Provenance of the publishers" below. Wheels are not checked (their hashes come from PyPI). The script is tested with
  checksums files that the test writes (`test_check_provenance.py`); the job `catalog-scripts` runs its tests on a pull request, and the script itself on a run by hand and every Monday.
- **Trivy as the fourth real tool.** `trivy` 0.77.0 is in the catalog for the four platforms (secrets and misconfigurations: `trivy fs --scanners secret,misconfig`, with `--offline-scan`, without which it asks remote Maven repositories about a `pom.xml`, and `--skip-check-update` so that
  it fetches nothing; its vulnerability scan needs a database from the network and is left to OSV-Scanner). `TrivyTest` (with `-Dnabu.trivy.real=true`) installs it from the catalog and runs it on
  Windows: a Dockerfile as root gives DS-0002, a key in a properties file gives two SECRET findings, none of what was matched is kept, a clean project gives nothing, and the installation is as it was
  after the run. So `TrivyJsonAdapter` has now read the output of a real Trivy. A job `trivy` of `security-tools.yml` runs it on all four platforms by hand and every Monday.
- **Provenance of the publishers, what was found.** `check_provenance.py` now also covers Trivy (16 artifacts, 0 problems). Of the four publishers only OSV-Scanner publishes a signed provenance
  (`multiple.intoto.jsonl`, SLSA v0.2 made by slsa-github-generator): `security-catalog/tools/verify_slsa.py` has `gh attestation verify` check its signature against the generator and then requires that the
  provenance is of google/osv-scanner at the tag and that every OSV-Scanner artifact of the catalog is a subject with the same SHA-256 (run on v2.8.1: signature verified, 6 subjects, 0 problems).
  Gitleaks and python-build-standalone publish no attestation or provenance at all. Trivy signs every file with cosign (`*.sigstore.json`, a signature on the file, not an in-toto attestation), which
  `gh attestation verify` cannot read: `security-catalog/tools/verify_cosign.py` runs cosign (v3.1.7, whose hash was checked against the checksums file of its release) to verify the signature of
  the **checksums file** of the release against the identity `https://github.com/aquasecurity/trivy/.github/workflows/reusable-release.yaml@refs/tags/<tag>` (GitHub Actions), and then requires that
  every Trivy artifact of the catalog is in it with the same hash: one small file is verified instead of four archives (run on v0.77.0: verified, 22 files, 0 problems; also the zip of Windows was
  verified on its own). The tests of all the scripts of `security-catalog/tools` run in the job `catalog-scripts` of `security-tools.yml` on every pull request that touches the catalog, and `check_provenance.py` runs there too on a run by hand and every Monday; `verify_slsa.py` runs there as part of `verify_provenance.py`; `verify_cosign.py` is run by hand.
- **The container runtime against a real engine.** `ContainerRealEngineTest` (with `-Dnabu.container.image=<name@sha256:...>`, an image that is already on the machine) was run against Docker 29.1
  (Docker Desktop on Windows) and the Alpine image: the arguments are translated to `/in/<n>` and `/out`, the tool sees `HOME=/work` and no variable of the host that the definition does not name,
  `/tool`, the inputs and the root file system are read-only, `/work` and `/out` are writable and what was written to `/out` is on the host, **there is no network** (no interface but the loopback; with
  `network = true` there is one), a run that takes too long is killed and returns, and the exit code comes through. **It found two flaws that the stand-in could not:** the tool ran as root, and a
  tmpfs is only writable for root; now the container runs as the owner of the output directory or as 65534, and the tmpfs has mode 1777. **Podman and a real tool in a container.** The same tests ran against rootless Podman 5.7 (crun, pasta) in WSL (Ubuntu) and a Debian image
  (stable-slim, by digest), and passed. Two things were different from Docker and are now handled by `ContainerRuntime`: rootless Podman maps the user that starts it to root in the container,
  so a tool owned by that user and run as the same number was a stranger to its own files ("Permission denied" on the tool): for Podman the run gets `--userns=keep-id` (the user keeps its number);
  and `--network bridge` needs nftables, so for Podman a run with `network = true` uses `--network private` (the default of the engine: pasta rootless, a bridge for root). A test with the real
  Semgrep 1.190.0 (the Linux x86-64 install of the catalog, mounted read-only as `/tool`) in the container, without network, read-only, found its one finding and the adapter read it. **That
  needed a CA bundle in the image**: Semgrep's `semgrep-core` stops at start without `/etc/ssl/certs/ca-certificates.crt`, even when it never uses the network, and the Debian slim image has none;
  an image for Semgrep must have `ca-certificates` (the test used the Debian image with the bundle of the host copied in, built locally). The glibc of the image must be one that the Python of
  python-build-standalone runs on (Alpine, with musl, is not). Docker (Docker Desktop 29.1, Windows) was run again after the Podman changes: the three Alpine tests pass. **Name an image by the digest of its platform manifest, not of the index:**
  with the index digest of `alpine` Docker Desktop used a local arm64 variant that cannot run here ("exec format error"); the digest of the linux/amd64 manifest (`docker buildx imagetools inspect <image>`)
  is unambiguous. **Rootless Docker and Podman on macOS and Windows** run the same tests in `container-engines.yml`, on GitHub runners and with Alpine:
  rootless Docker on Ubuntu 24.04, Podman 5.8 on an Intel macOS (the last version with an installer for Intel) and Podman 6.2 on Windows. Two things had to change. Rootless Docker maps the
  user that starts it to user 0 of the container, so a tool that ran under that user's own number could not start its files ("permission denied"): when `docker info` says `name=rootless` the
  run is `--user 0:0`, which is that user on the machine, still without capabilities. Podman on Windows keeps the connection to its machine in `APPDATA`, which the runtime did not pass to the
  engine. The real Semgrep also runs in
  rootless Docker (same workflow, in a Debian based image). Not tested: the real Semgrep with Podman on macOS and Windows, Podman on macOS on Apple silicon, and a tool for another platform than the machine (a Windows tool does not start in a Linux container).
- **OWASP Dependency-Check as the sixth real tool.** Dependency-Check 13.1.0 (Apache-2.0; one zip of 30 MB for every platform, given in the catalog once per platform because the script differs: `.bat` on
  Windows, `.sh` elsewhere) matches the jars of `nabu.lock` against the NVD. Its entry uses `--scan {artifacts-dir}` (one directory: with a `--scan` per file, which it used first, the
  `.bat` of Windows failed with "The command line is too long" on the 130 jars of the petstore; `--scan a b c` silently looks at the first file only), `{data}` with `data-update = ["--updateonly", "--data", "{data}", "--nvdApiKey", "{key}", ...]` and the key from
  `NVD_API_KEY`, `--format SARIF --out {output}` (read by the existing `sarif` adapter: the severity comes from `security-severity`, the CVSS score), no network for a run (the analyzers that ask a
  service are switched off: Maven Central, OSS Index, hosted suppressions, RetireJS, npm audit), `env = ["JAVA_HOME", "OS"]` (a Java must be on the machine; `OS` is what its `.bat` tests to find its own
  directory) and a 3600 seconds limit (the update needs most of it). Two things were found only with the real tool: the health check of an installation and of `tools check` did not pass the variables
  that the entry names (now they do), and the multi-file `--scan`. **Tried on Windows only** (`DependencyCheckTest`, `-Dnabu.dependencycheck.real=true`, `-Dnabu.dependencycheck.home=<dir>`, a
  Maven repository with commons-io 2.6 and jackson-databind 2.11.4): installed from the catalog, health check, the real `update-data` with an NVD key (4 minutes, 193 MB, the key shown nowhere),
  a run on the two jars of a lock: 12 findings (CVE-2021-29425 and CVE-2022-42003 among them, 6 HIGH and 6 MEDIUM), installation unchanged. The location of a finding is the path of the jar
  relative to the local repository (`commons-io/commons-io/2.6/commons-io-2.6.jar`): a tool that has `{artifacts}` gets the repository as a second root after the project, and the `file://C:\...` form
  of the SARIF is understood. (Before this the path was cut at the colon and read like a file of the project; a location is never absolute and never has a drive letter.) `check_provenance.py` covers it with the SHA-256 that GitHub shows for the asset (the release has no checksums file; GitHub computed that digest from the uploaded bytes, so it is not a statement of the publisher and a compromised release would pass; 24 artifacts, 0 problems); the zip has a PGP signature that no script of ours checks). Not in CI (the data needs the key as a secret of the repository and a run without cache takes 6 minutes), not run
  on Linux or macOS, not in a container, and the extra findings were not judged one by one (see `dependency-check-proposal.md`).
- **Hadolint as the fifth real tool.** Hadolint 2.17.0 (GPL-3.0, one executable per platform: Windows, Linux x86-64 and arm64, macOS arm64; each `kind = "file"` with the hash and size of the
  release) checks Dockerfiles, its own rules `DL...` and ShellCheck rules `SC...`. Its entry uses `{files}` with `file-types = ["Dockerfile", "Dockerfile.*", "*.dockerfile", "*.Dockerfile",
  "Containerfile"]`, `--format json` on standard output, `hadolint-json`, exit codes 0 and 1, and with `tools.config.hadolint` a configuration of the policy (`--config`) instead of the
  `.hadolint.yaml` of the project, in which a project can ignore any rule. `check_provenance.py` now covers it (its `checksums.sha256`): 20 artifacts, 0 problems. `HadolintTest`
  (`-Dnabu.hadolint.real=true`, `-Dnabu.hadolint.home=<dir>`) installs the real Windows executable from the catalog and runs it: DL3006, DL3018, DL3007 and DL3002 are read by the adapter
  from the real output (`level` warning is MEDIUM), only the files that match are given to it (`notes.txt` is not), the installation is unchanged afterwards, and a project with no
  Dockerfile is complete with nothing found and Hadolint is not started. It was first tried only on Windows; the `hadolint` job of
  `security-tools.yml` now runs it on Linux (x86-64 and arm64), macOS and Windows (not for a pull request).
- **Syft, Cosign and Checkov.** Syft 1.58.0 and Cosign 3.1.7 report no findings: their entries have `output-format = "none"` and an empty command, so they are
  installed, checked and pinned, and a gate that names one is INCOMPLETE. Checkov 3.4.18 is a Python package like Semgrep (`python_bundle.py`; its releases
  on GitHub have no binaries any more) and writes SARIF, to a file only when two outputs are asked for. It is started from a line of Python: it names files
  relative to the current directory, so that is made the project and scanned as `.` (a path through a symbolic link, as on macOS, would not match;
  `-P` keeps Python from loading code from the project), and it is kept from reading the
  `.checkov.yaml` of the project, which can skip any check and, with `external-checks-dir`, have Python of the project run. A configuration of the policy
  (`tools.config`) is used instead; `checkov:skip` comments in the files still count. `CatalogToolsRealTest` installs the three from the catalog; it has run on
  Windows.
- **Not done:** the review of a first publisher for the keyring (a publisher is not made up); other output formats than
  SARIF, Nabu's own, Semgrep, Trivy and Hadolint.

## Security of Nabu Secure itself

Nabu Secure widens the attack surface: it processes external tools, plugins, credentials and project files.

- Sign catalog metadata and verify tool artifacts; pin versions and use reproducible install manifests.
- Run plugins with minimal rights, in a process separate from the core, with limited file system and network access.
- Prevent secret leakage through process arguments, logs and crash dumps.
- Treat tool output as untrusted input.
- Protect policy and audit data against unauthorized change; audit log append-only with integrity protection.
- Make updates verifiable and recoverable.
- Check Nabu Secure itself with SAST, dependency scanning, secrets scanning and supply-chain checks.

## Phases

| Phase | Scope | Issues |
|---|---|---|
| 1. Foundation (first slice) | API, finding model, JSON/SARIF reports, policy and configuration, gate engine, orchestrator | #223, #224, #225 |
| 2. Our own supply-chain core | SBOM from `nabu.lock`, offline OSV intelligence, matching | #226, #227 |
| 3. Tools and supply chain | tool manager and runtimes, first adapters, dependency verification, signing, provenance, reproducibility | #228, #229 |
| 4. Native and compiler security | AST/IR analysis, dataflow/taint, Clang, sanitizers, fuzzing, binary scanning, hardening | later |
| 5. Organization and governance | organization policy distribution, a central server, a community catalog, plugin signing, audit | later |
| 6. Release and deployment | release/deployment gates, container and Kubernetes integration, continuous monitoring | later |

The phases give a practical order, but the interfaces of later phases are prepared in the first where that costs little
(for instance the plugin contract is designed before community plugins are opened).

## Decisions of #230

Status of every decision below: **proposed on 2026-12-22, to be confirmed by the owner** (merging this change is the confirmation;
a different answer changes the text here). Each one says what is decided, why, what it asks of the issue that depends on it, and
what is deliberately left out. The first slice (#223 to #227) did not need any of them.

### Standalone use (after the first slice)

- **Decision:** `nabu security` can scan a project that is not built by Nabu in two steps, and never runs the other build tool.
  1. **`nabu security scan --sbom <file>`**: any CycloneDX JSON (made by Syft, `cyclonedx-maven-plugin`, `cargo cyclonedx`, ...) is
     matched against the local data and judged by the same policy and gate. This works for every build system that can write an SBOM,
     and costs the least: the matcher takes a list of components, and a Nabu build is just one source of that list.
  2. **Lock files read directly**, in this order: `package-lock.json`, `Cargo.lock`, `gradle.lockfile`, `pom.xml` (only what it
     declares, without the resolution that Maven does: the result is marked incomplete). Files that pin versions come first because
     they need no resolver; CMake and others have no lock file and stay with step 1.
- **Why:** the value is the policy, the gate and the data, not a second resolver for every ecosystem.
- **Asks of the code:** the matcher knows Maven only; it needs the OSV ecosystems (npm, crates.io, PyPI, Go) and, for each, the
  version order (SEMVER for npm and crates.io, PEP 440 for PyPI), and the update step needs to fetch their archives.
- **As built:** `scan --lock` for `package-lock.json` / `npm-shrinkwrap.json` (versions 1 to 3), `Cargo.lock`, `gradle.lockfile`, `pom.xml`,
  `go.mod`, `poetry.lock`, `uv.lock` and `requirements*.txt`; `--sbom` matches the package URLs of npm, Cargo, PyPI and Go too. `update
  --ecosystem` keeps each ecosystem in a directory of its own, so that the build neither reads it nor counts its age (Maven data is where it
  was); a plain `update` refreshes the ones that are there. A scan reads only the advisories of the packages it has. npm, Cargo and Go are
  ordered by SemVer, PyPI by PEP 440 with names normalized as PEP 503 says. INCOMPLETE: a package that is not from the public registry; a
  `pom.xml` (declared dependencies only, versions from its own properties and `dependencyManagement`; no DTD is accepted); a
  `requirements.txt` with a requirement without `--hash` (hash mode is what makes pip require the whole tree); a `go.mod` before Go 1.17.
  A `replace` in `go.mod` is followed. Records about malicious packages (`MAL-`) without a severity count as critical. A vulnerability that two
  databases describe is listed once for each. Not checked: the Go standard library (`go.mod` names a minimum version, not the one used).
  **The gate over lock files** (`gate build --lock`, repeatable) is the build gate with the vulnerability check only: same policy layers,
  exceptions (scope `project`), exploited catalog, data age, report and audit log. Signatures, repositories, external tools and the release
  checks are about a Nabu project and are said to be left out. Unlike for a Nabu project, the gate also runs without any policy, with the
  defaults: it was asked for, and passing without having looked would be worse.
  **Checked against the real tools** by `LockFileRealToolsTest` (`lock-files.yml`, weekly and when the readers change): npm, Cargo, Go,
  Poetry, uv, pip-compile and Gradle write their own file and Syft an SBOM, on Linux, Windows and macOS.
  **The gate over stored SBOMs** (`gate build --sbom`, repeatable, together with `--lock` or alone) is the same gate over the SBOMs of releases,
  which is the continuous monitoring of phase 6: a scheduled CI job runs it (the recipe is on the security page of the site), and no server is
  needed. An SBOM signature that does not verify fails; one that is not there is recorded as "none". Two files with the same name are named by
  their path. **Not built:** notifications and "only what is new": a failing job is the notification, and an accepted finding is an exception.
- **Left out:** running `npm`, `mvn` or `gradle`; an inventory of C/C++ sources.

### Policy distribution (needed by the policy work, which is done in its first form)

- **Not built, for now** (2026-12-31): `policy sync`. CI can put the file in place itself (the recipe is on the security page of the
  site), and fetching it would not stop who can take the step out of a workflow. It becomes useful for developer machines without
  configuration management, when someone asks for it.
- **Decision:** Nabu reads **a file**: `NABU_SECURITY_POLICY` or `~/.nabu/org-policy.toml` (as built in #224). How it gets there is
  the organization's own tooling (a Git checkout, configuration management, a mounted share). A next step, when asked for, is
  `nabu security policy sync <https url> --sha256 <hex>` or a signed file: the policy is signed with the key of #229 and
  Nabu only takes a copy whose signature is valid for a trusted key.
- **Authentication:** none in Nabu. A Git checkout or an HTTPS download uses the credentials of the system (credential helper,
  `~/.netrc`); a credential is only ever a reference (`env:`, `keychain:`).
- **Offline:** the last good copy is kept with the time it was fetched; a copy older than a limit in the policy itself is a
  warning, never a reason to use no policy. **Conflicts do not arise:** the layers (organization, project, developer) have a floor and
  the lower layer may only strengthen it.
- **Left out:** a server that pushes policy; merging two organization files.

### Remediation (after the gate issue; a separate issue when the first real findings are in)

- **Decision:** a separate module (`security-remediation`), **plan first, apply only on request, never automatic by default**.
  `nabu security fix --plan` lists what would change (the lowest fixed version of an advisory above the one in use, from the
  `remediation` field of the finding) as a diff of `module.toml` or the lock; `--apply` writes it, builds and runs the tests, and leaves
  the change uncommitted. Pull requests are made by the user's CI from that diff: Nabu does not hold a token to push.
- **Approval:** the policy gets `remediation.auto = "none"` (default) or `"patch"` (only patch-version updates, only where the
  tests pass); a major update is never applied without a person.
- **Left out:** fixes of source code; updates of transitive dependencies that the module does not declare (the plan says which
  declared dependency pulls it in).
- **As built** (package `security/remediation` of `security-core`, not a module of its own: there is one user of it). The plan is made
  from `nabu.lock` and the local OSV data: the lowest version that an advisory names as fixed and that no other advisory affects. A
  version is changed in `[dependencies]` of a module or in a `[dependency-management]` table; ranges, versions of a BOM, transitive
  dependencies and what the build itself uses are listed to be done by hand. `--apply` writes patch and minor versions, a major one only
  with `--major`; then `nabu test --update` runs, which resolves and writes `nabu.lock` again (a version range elsewhere can move with it) and includes the build gate. That build does not block on the vulnerabilities
  that were there before in artifacts that are not changed (otherwise no patch could be tested while another one is left; it warns about
  each). This is held in memory for that one process; an ordinary build and the release gate block on them as before. `--apply --auto` is for CI: patch versions only, only where
  `remediation.auto = "patch"`, and the files and `nabu.lock` are put back if the build or a test fails. `--restore` puts back by hand.

### Policy language

- **Decision:** declarative TOML with a version (`format = 1`), **no expressions and no policy as code**. A file that is read at the
  start of every build must not run anything. The conditions that exist are the ones in the schema: the phase, the severity, the module
  (`scope = "module:<name>"`) and the exact fingerprint. If a need for more shows up, it is a closed list of predicates (severity,
  component pattern, scope), added to the schema, and not a language.
- **Validation:** the parser is the validation (unknown keys, types, floors, secrets as literals: done in #224). A JSON Schema of
  the file, for editors, can be generated from the same `Settings` class when someone asks for it.
- **Left out:** an expression language, imports between policy files, templates.

### Central server

- **Decision:** not built now; **the local use stays complete**. If it comes: it receives *reports* (the versioned JSON of #223, with
  the state of the data) and serves policy and a mirror of the advisory data; it never receives source code or a list of
  dependencies unless the policy of the organization says so. Authorization through OIDC of the organization, one tenant per
  organization, PostgreSQL for storage.
- **Why wait:** the local reports and the SBOM files already carry what a server would show; a server before two users need one is
  a second product to secure.

### Community trust (needed by #228)

- **Decision:** three levels, as in the design:
  - **Official:** in the catalog of a Nabu release, signed with the release key of Nabu, versions pinned by that release.
  - **Verified community:** signed by a key in the keyring that Nabu maintains, after a review of: the source repository, how it is
    built (reproducibly where the tool allows), the permissions it asks for (network, write access, environment) and its license.
  - **Unverified community:** only with the consent of the user for this tool, this version and this hash; runs isolated; **never in
    a mandatory gate** unless the policy names it.
- **Revocation:** a signed revocation list in the catalog, checked when a tool is installed and when it is started; offline the last list
  is used with its age shown, and past a limit (as for the vulnerability data) a mandatory check that uses a community tool is
  INCOMPLETE.
- **Signing proves origin and integrity, not that the tool is safe:** also official tools get the least privilege they need.

### Taint and dataflow (phase 4)

*Changed on 2026-12-30: the analysis reads class files and does not wait for the IR; see `docs/code-security-design.md`.*

- **Decision:** not before the compiler can give a usable IR to an analysis. What is fixed now is the **contract**: the analysis is an
  `AnalysisProvider` (#223) whose findings have `category = CODE`, a location and `confidence`; a flow found by the compiler's NHIR/SSA is
  at most MEDIUM until its precision is measured; **"no flow found" is never reported as "safe"**.
- **To decide with the first prototype:** the IR contract, whether it goes across method boundaries, which sources and sinks come
  with Nabu. The prototype is one intraprocedural source-to-sink rule for one class of vulnerability (for example SQL built from a
  request parameter), with its false positives counted on the petstore.

### Storage

- **Decided:** configuration in TOML. **Findings** as JSON (the format of #223); **SARIF** for tools. **Caches** as files behind one
  class: SQLite was the direction, and #227 did not use it, because it needs a native library for every platform Nabu runs on and a
  scan reads the data into memory anyway. SQLite can come back behind the same class if the data grows past what memory
  holds. A central store is PostgreSQL (see the server above).

### Audit log

- **Decision:** `~/.nabu/security/audit.jsonl`, append-only and **hash-chained**: every line holds the SHA-256 of the line before it, so
  that a change or a removal in the middle can be seen with `nabu security audit verify`. What is written: every gate run (phase,
  outcome, hash of the effective policy, state of the data), every exception that was used, every tool install and update, every
  signature made, and every time the hash of a policy file differs from the last run.
- **Limit:** the user who owns the file can delete all of it; a chain makes changes visible, it does not prevent them. For a stronger
  guarantee the lines go to a place the user cannot change (a log service of the organization): later, as a sink.
- **Not in it:** secrets, file contents, source code.
- **As built** (package `security/audit`): the events are `gate`, `exception`, `signature-exception`, `policy-file`, `tool-install`,
  `tool-update` and `signature`; a line also has its number and the time. A gate run that cannot be written is INCOMPLETE; after an
  install or a signature that cannot be written there is a warning, as the thing is done by then. `audit verify` also prints the hash of
  the last line: lines cut off at the end are only seen by comparing that with a copy that is kept elsewhere. Not done: a sink outside the
  machine, and limiting the size of the file (every append reads it).

### Telemetry

- **Decision:** none. Nabu Secure sends nothing. The only network use is the commands that say so (`nabu security update`,
  and later the tool manager and policy sync), each of which names the address it uses. Any online lookup stays off by default and
  needs an explicit setting.

### Security of Nabu Secure itself

- **Decision:** the project is checked with what it offers to others, in steps, as the steps exist:
  1. now: CodeQL (SAST, already on every pull request), GitHub secret scanning and dependency review;
  2. with the standalone scan (step 1 above): `nabu security scan --sbom` on the CycloneDX SBOM of the Maven build, as a CI job whose
     INCOMPLETE and FAIL block a merge;
  3. releases of Nabu are signed with the key of #229 and `verify-release.yml` checks the signature, the SBOM and the provenance;
  4. the tool manager (#228) is reviewed against its own safety rules (no scripts from a definition, no secrets on a command line)
     with tests that fail when one is broken.
- **Left out:** a third-party audit; a bug bounty (not before there are users).
