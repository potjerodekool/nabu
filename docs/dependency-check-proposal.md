# Proposal: OWASP Dependency-Check as an optional tool in Nabu Secure

Status: steps 2 to 4 are built (`{artifacts}` and `platform = "any"`, #281; the data directory and `update-data`, #282; the catalog entry and `DependencyCheckTest`). One deviation: the catalog gives the one zip once per platform, because the script differs per platform, and `{artifacts}` can put a flag before every file (`{artifacts:--scan}`). Not built: CI, other platforms, a container. Written 2026-12-23 after a trial run (see "What was measured").

## Why

Nabu Secure already checks dependencies twice: its own offline scan (`nabu security scan`, OSV data of Maven) and OSV-Scanner (the tool of the catalog, same OSV data). They agree with each other, but they share one data source. OWASP Dependency-Check (DC) uses the NVD and finds components by what is in the jar. In the trial it found real advisories that the OSV data of Maven does not have, and it missed others that OSV has. It is a second opinion with a different source, and many organizations already require it.

It is **not** a replacement: it needs a large database, a key, a writable directory and more time than the two other checks. So: optional, off by default, switched on by an organization that wants it.

## What was measured

Trial on 2026-12-23, DC 13.1.0, five jars from a local Maven repository with known vulnerabilities (jackson-databind 2.11.4 and 2.15.3, commons-io 2.6, commons-compress 1.23.0, tomcat-embed-core 10.1.16), all three tools offline.

| | own scan | OSV-Scanner | Dependency-Check |
| --- | --- | --- | --- |
| unique CVEs | 61 | 61 | 71 |

- Own scan and OSV-Scanner: identical CVE sets for every component (same data).
- DC found 18 CVEs that the OSV data does not have (6 for Tomcat alone, e.g. CVE-2024-23672, CVE-2024-52316, CVE-2024-54677) and missed 8 that OSV has (jackson-databind).
- First database update: 5.7 minutes with an NVD API key (453,314 records, 193 MB on disk); a scan with that database: 5 to 8 seconds.
- A first, different test (15 runtime jars of the `cli` module): no findings, and 3 of 15 jars not identified (the ASM jars). DC identifies a jar by its content; coordinates are not read from the Nabu lock.
- Not done: judging the extra findings one by one (CVE-2023-35116 for jackson-databind is, as far as known, disputed), a larger module, a run in a container, any change to the repository.

## What it needs that the catalog cannot do today

1. **A writable data directory outside the installation.** The NVD database (about 200 MB) is updated by the tool and read on every run. The installation directory is read-only for a run and its whole content is hashed (`treeSha256`); the database must not be in it. Needs a new field in a catalog entry (for example `data-dir = true`) and a directory `~/.nabu/tools-data/<id>/` (or the path from `NABU_TOOLS_DATA`) that is not part of the tree hash. In a container: mounted read-write for the update, read-only for a scan.
2. **An update step that is separate from the scan.** Like `nabu security update` for OSV: `nabu security tools update dependency-check` runs `--updateonly` (network, key), and the gate runs `--noupdate` (no network). A missing or too old database makes the result INCOMPLETE, never a pass (a `max-age-days` as for OSV).
3. **The NVD key as a reference, never as a value.** The key lives in an environment variable named by the policy (for example `tools.dependency-check.nvd-key-env`); only the name is in a file. DC takes the key as a command-line argument (`--nvdApiKey`), which is visible in the process list on the machine for the time of the update; a properties file written to a temporary file with owner-only rights is better. Whether DC 13 also reads an environment variable was not tried. The scan step needs no key and no network.
4. **The input is jar files, not a directory.** DC scans files. The lock names the artifacts and where they are in the local repository; a placeholder like `{artifacts}` (the jars of the module's lock, absolute and sorted, with the same limits and symlink rules as `{files}`) would hand them over. Alternative: DC reads a CycloneDX SBOM? It does not as input, so the jars are the way.
5. **A JVM.** DC is a zip of jars and a script (`bin/dependency-check.sh` or `.bat`). It needs a Java 11+ on the machine (`JAVA_HOME`). Nabu runs on Java, so the host has one for the local runtime; the container image must contain a JRE (not Alpine-slim without one).
6. **Output.** `--format SARIF` is read by the existing `sarif` adapter; the SARIF of DC has rule id, level and a location per finding but the trial had 0 results in SARIF, so the mapping (severity from CVSS, one finding per CVE and jar) is untested. Fallback: a `dependency-check-json` adapter like the other tool formats.

## Catalog entry (sketch, not final)

```toml
[[tool]]
id = "dependency-check"
name = "OWASP Dependency-Check"
description = "Matches the jars of a module against the NVD (second opinion next to the OSV data)."
category = "vulnerability"
license = "Apache-2.0"
trust = "official"
network = false            # the scan; the update step is its own command and needs the network
offline = true
output = "file"
output-format = "sarif"
data-dir = true            # new
files = "artifacts"        # new: {artifacts}
command = ["--noupdate", "--data", "{data}", "--scan", "{artifacts}", "--format", "SARIF", "--out", "{output-dir}", "--disableAssembly"]
health-check = ["--version"]
timeout-seconds = 900

[[tool.version]]
version = "13.1.0"
# kind = "zip" (platform independent), sha256 978733c2db2c55f60638deb2ea35f5dd05873e8417f408493f1e54aa7b4a525d, size 30281545
```

One artifact for all platforms (`platform = "any"` is also new; today every artifact names a platform). The publisher signs the zip with a detached `.asc` (PGP); the catalog pins the SHA-256 from the release (`check_provenance.py` can compare it with the digest the release page gives; the PGP signature is not checked by any script of ours).

## Policy

- `tools.dependency-scan` (exists, names the tool for the dependency check) can name `dependency-check` next to `osv-scanner`.
- `tools.dependency-check.nvd-key-env`: name of the environment variable with the key (update step only).
- `vulnerability-data.max-age-days` applies to the NVD database too.

## Order of work

1. Design review of the five catalog additions above (`data-dir`, `{artifacts}`, `platform = "any"`, update step, key by reference).
2. `{artifacts}` placeholder and `platform = "any"` (small, testable with a stand-in tool).
3. Data directory and the update command, tested with a stand-in.
4. Catalog entry plus `DependencyCheckTest` (`-Dnabu.dependencycheck.real=true`, `-Dnabu.dependencycheck.home=...`): installs the real zip from the catalog, updates with a key from the environment, scans a fixed set of jars, expects named CVEs (for example the Tomcat ones above) and an unchanged installation.
5. Adapter check on real output (SARIF with findings; if it is not enough, `dependency-check-json`).
6. CI job on Linux x86-64 and Windows (not for pull requests; needs the key as a repository secret and downloads about 200 MB of NVD data per run, unless cached: 5.7 minutes without cache). Decision for the owner: a secret in CI and the run time.
7. Documentation (user guide and design).

## Open questions

- Is the extra coverage worth the NVD key and the 200 MB for the organizations that use Nabu? The trial says yes for Tomcat-like components and no for a plain scan of small libraries.
- False positives: DC matches by product name and version ranges (CPE); a larger module must be checked by a person before the output is allowed to block a build (`block-on`). Suppression: the organization's policy, not a file in the project (as for the other tools).
- Rate limits and availability of the NVD API: an update that fails must leave the old database in place and say INCOMPLETE.
- Containers: DC needs the database read-write during an update only; a Podman or Docker run with a read-only mount for scans is expected to work but is untested.
