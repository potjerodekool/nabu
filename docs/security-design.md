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

Still open: see [Open decisions](#open-decisions) (#230).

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
  `gates.<phase>.{block-on,mandatory}` for development, build, release and deployment, `gates.release.{require-sbom,
  require-signature}`, `vulnerability-data.max-age-days`, `exception-policy.{max-days,approver-roles}`, `credentials.<name>`.
  An unknown key is an error with its line. `nabu security config effective [--project <dir>]` prints every setting with its origin.
- **Exceptions** are `[[security.exceptions]]` with `fingerprint` (the 64 characters of one finding: no wildcard), `reason`, `owner`,
  `scope` (`project` or `module:<name>`), `expires` (a date) and `approved-by`. They are in the organization or the project policy;
  the developer's file may not have them (they would relax the gates of the project). An exception is applied only if it has not
  expired, lasts no longer than `exception-policy.max-days` from today and, when the organization names `approver-roles`, has one of
  them. The ones that are not applied (expired, too long, not approved, or matching no finding) are returned as problems, so that the
  gate (#225) can fail on them; the last day still counts.
- **Credentials** are references (`env:NAME`, `keychain:NAME`); a literal secret is refused and its value is not repeated in the message.

## Gates (issue #225)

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
  is true, and is INCOMPLETE when `gates.release.require-signature` is true, because Nabu cannot sign or verify yet (#229).
- **Native parts.** The build gate leaves out the parts of a native executable that are not in the lock and says so; the check of an
  executable belongs to the release gate.
- **Not done:** the cache of analyses (every build matches again; it is a lookup in memory, not an analysis that costs time); the
  phases development and deployment (`gate` accepts build and release only); the other hooks (source analysis, secrets, licenses,
  artifact analysis), which have no code behind them yet; the daemon and the Maven plugin (they do not go through
  `WorkspaceBuilder`; the Maven plugin builds with Maven).

## SBOM (issue #226)

Nabu makes a CycloneDX SBOM itself from `nabu.lock` and the build: every locked artifact with the same hash as the lock,
scopes, the module and the compiler and tool versions. It says **where the inventory is incomplete**: statically linked
or vendored code (the native runtime has vendored components, see `THIRD-PARTY-NOTICES.md`), JDK classes compiled into a
native image, resources copied from elsewhere. A component whose origin cannot be established reliably is marked, not
left out. SPDX comes after CycloneDX.

### As built (#226, module `security-core`)

`nabu security sbom [module] [--project <dir>] [--native] [--output <file>]` writes CycloneDX **1.5 JSON** for one module (the module
may be left out when the project has one). Checked on the lock of the petstore demo: 130 components.

- **From the lock.** Every artifact of the module's entry in `nabu.lock` is a component with its SHA-256, a package URL
  (`pkg:maven/...`, with `classifier` and `type` when they are not the default), and a scope (`compile` and `runtime` are `required`,
  `provided` is `optional`, `test` is `excluded`; the original scope is in `nabu:scope`). What the lock keeps under
  `<module>:processors` and `<module>:junit-console` is in the SBOM as `excluded`, with `nabu:purpose`. The modules of the workspace
  that the module depends on are components marked `nabu:origin = workspace`.
- **A flat graph.** The lock is a list in class path order, so the module depends on every component and nothing is said about what
  depends on what (`nabu:graph = flat` in the metadata).
- **Incomplete is said.** With `--native` (or a `[native]` table in `module.toml`) the SBOM also lists what is in a native executable and
  not in the lock: the C runtime of Nabu (version of Nabu), the JDK classes that are compiled in, `libgc`, `libgcc` and, on Windows,
  `libwinpthread` (from the toolchain of the build machine). The last four have **no version**: it is not recorded anywhere. They
  carry `nabu:incomplete` with the reason and are in a composition with the aggregate `incomplete`; the metadata says how many.
- **Repeatable.** The serial number is derived from the content, and the time is `SOURCE_DATE_EPOCH` when it is set, so that the same
  inputs give the same document.
- **The reader of the lock is Nabu Secure's own** (it may not depend on the build); `LockFormatCrossCheckTest` in the build module
  writes a lock with the build's class and reads it with this reader.
- **Not done:** SPDX; the SBOM is not checked against the module's *current* `module.toml` (a lock that is out of date gives an SBOM of
  the old lock: run `nabu build` first); the per-jar contents of a native image (which classes of which jar are reachable); resources and
  shaded code inside a module's own jar; licenses of the locked components (the lock has none).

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
- **Not done:** NVD, GitHub and vendor advisories; online lookup (off, nothing is sent); an incremental update (the archive is
  downloaded in full each time, about the size of the OSV Maven bucket); SEMVER ranges are compared in the order of Maven, which is
  the same for the versions that semantic versioning allows; reachability; storing SBOMs per release and matching them again (a
  separate issue); a signature on the archive (OSV publishes none: the checksum is of what was received, not proof of origin; #229).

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

- **Signing.** `nabu security keygen --private <file> --public <file>`, `sign <file> --key <env:NAME | key file>`, `verify <file>
  [--sig <file>] [--key <ed25519:... | file>]...`. Ed25519 (the JDK's own; nothing to install). A signature is `<file>.nabu-sig`, JSON with the
  SHA-256 of the file, the time, the signing public key and the signature over `nabu-signature/1`, hash, file name and time. A valid
  signature of a key that is not trusted is not valid: the keys that count are `signing.trusted-keys` of the policy (or `--key`);
  with none, nothing is trusted. Results: VALID, MISSING, MALFORMED, CHANGED (the file is not what was signed), BAD_SIGNATURE, UNTRUSTED.
- **Keys.** The private key is read only from a reference: `env:NAME` (the variable holds the three-line key text) or the path of a
  file. A file in the project directory or below a directory with `.git` or `project.toml` is refused, and `keygen` will not write one
  there. `keychain:NAME` is a recognized reference that says it is not supported yet. The key is not in an argument (only the
  reference is), a message, an exception or the signature file; a key that cannot be read is reported without any of its content.
- **Provenance.** `nabu security provenance [module]` writes `target/nabu/security/<module>.provenance.json` (`nabu-provenance/1`,
  in the spirit of SLSA): the jar and its SHA-256, the Git revision and whether the tree was dirty, Nabu, JDK and system, `SOURCE_DATE_EPOCH`,
  the hash of `nabu.lock` and every locked dependency with its hash. What cannot be found (no git) is written `unknown`.
- **Reproducibility.** `nabu reproduce [module...]` builds, removes `target/nabu` of every module, builds again, and compares the jars of
  every module byte for byte; when they differ it says which entries (content, time, order). It prints the JDK, the system and
  `SOURCE_DATE_EPOCH` of both builds. The jars of Nabu are written in a fixed order with a fixed time, which the check confirms
  on the test workspace.
- **Release gate** (`nabu security gate release`): with `gates.release.require-sbom` the SBOM is written, and with `gates.release.
  require-provenance` the provenance (a signed file is never rewritten by the gate: it would not be the one that was signed). With
  `gates.release.require-signature` the jar, the SBOM and the provenance each need a VALID signature of a trusted key; anything else
  is a FAIL that no severity set and no exception can turn into a warning (`GateEngine` has a list of failures for conditions of this kind).
- **Allowed repositories.** `dependencies.allowed-repositories` is a list of url prefixes; every repository of the project and of the
  modules that are checked must start with one (empty: any), in every gate. The settings follow the same rule as the approver roles:
  a lower layer may narrow the list, never widen it.
- **Not done:** verification of repository signatures (`.asc`, PGP) and a policy for artifacts without a checksum file (the build does
  not tell the gate which artifacts had one, and PGP verification is a project of its own); Sigstore/Cosign and keys in the OS keychain,
  a hardware token or a KMS (a file outside the repository or an environment variable for now); a check that a signed SBOM or
  provenance is still current for the lock; the default repository when the project names none is not checked against the allowed list;
  reproducibility of **native executables** (only the jars are compared; what makes two native images differ is not investigated) and
  a check under another working directory or time; recording the parameters of a build beyond `SOURCE_DATE_EPOCH`.
- **Algorithm.** Ed25519 was chosen because the JDK has it. A hook of the tooling pointed at an announcement (2 December 2026) that
  names ML-DSA-87 for signatures; the JDK of this build has no ML-DSA, and the format names its algorithm (`"algorithm": "Ed25519"`),
  so another one can be added without breaking the files that exist.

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

## Open decisions

From section 18 of the source document, tracked in #230.

| Topic | Direction | Still to decide |
|---|---|---|
| Standalone use | `nabu security` for builds that are not Nabu builds | which build systems and how deep (owner: later) |
| Policy distribution | A Git repository and an optional central server | authentication, sync, offline behaviour, conflicts |
| Remediation | A separate module | automatic fixes, dependency updates, pull requests, approval |
| Policy language | Declarative and versioned | expressions, policy as code, validation (the TOML schema is decided in #224) |
| Central server | Optional; local stays complete | API, multi-tenancy, authorization, storage |
| Community trust | Official, Verified Community, Unverified Community | verification criteria, review process, revocation |
| Taint/dataflow | A common model with a language adapter | IR contract, interprocedural analysis, precision |
