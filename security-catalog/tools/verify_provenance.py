#!/usr/bin/env python3
"""Verifies every tool of security-catalog/catalog.toml by the method that the catalog declares for it ([tool.provenance]).

    verify_provenance.py [catalog.toml]

checksums           the hash of the catalog against the checksums file of the release (check_provenance.py)
digest              the same against the digest that GitHub shows for the asset
                    (for both: an add-on from Maven Central is downloaded, compared with the catalog and with the SHA-1 that Central publishes for it)
github-attestation  every artifact is downloaded, compared with the catalog and verified with `gh attestation verify`: signed by the declared workflow, of the repository of the download
slsa                the SLSA provenance file of the release (verify_slsa.py)
pgp                 every artifact is downloaded, compared with the catalog and verified with gpg: its .asc next to it must be a good signature by the key with the declared
                    fingerprint (or a subkey of it). The key is fetched from keyserver.ubuntu.com, so that a revocation or an expiry is seen
pypi-attestation    a bundle of a Python and wheels. The Python: as github-attestation, by the declared signer. A wheel of a package that is in [tool.provenance.publishers]:
                    downloaded and verified with pypi-attestations against that publisher (a GitHub repository, or the e-mail of a Google service account). A wheel of
                    another package: the hash against the one PyPI gives, and PyPI must have no attestation for it

A tool without a declaration is listed and not verified (the tools of which most files are Python wheels). A declared method that does not verify is an error. Needs gh on the PATH
for github-attestation and slsa, gpg for pgp, and pypi-attestations (requirements-attestations.txt) for pypi-attestation. Downloads are data: nothing in them is run. Exit code 0 if everything that is declared verifies.
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import tomllib
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))  # python -I leaves the directory of the script out
import check_provenance  # noqa: E402
import verify_slsa  # noqa: E402

WORKFLOW_PREFIX = "https://github.com/"
SLSA_FILE = "multiple.intoto.jsonl"
KEYSERVER = "https://keyserver.ubuntu.com/pks/lookup?op=get&options=mr&search=0x"
FINGERPRINT = re.compile("[0-9A-F]{40}")
PYPI = "https://pypi.org"
PACKAGE = re.compile("[a-z0-9]+(-[a-z0-9]+)*")
VERSION = re.compile("[A-Za-z0-9._+!-]+")  # nothing that could leave a directory or an address


def repository(url: str):
    """'owner/name' and the tag of a GitHub release download, or None."""
    p = urllib.parse.urlparse(url)
    if p.scheme != "https" or p.netloc != "github.com" or "/releases/download/" not in p.path:
        return None
    repo, rest = p.path.split("/releases/download/", 1)
    return repo.strip("/"), urllib.parse.unquote(rest.split("/", 1)[0])


def artifacts(tool: dict) -> list:
    return [a for v in tool.get("version", []) for a in v.get("artifact", [])]


def download(url: str, target: Path, limit: int = 400_000_000, attempts: int = 6) -> str:
    """Writes url to target and returns its SHA-256. A busy server (429, 502, 503: PyPI does that) is asked again."""
    for attempt in range(1, attempts):
        try:
            return download_once(url, target, limit)
        except urllib.error.HTTPError as e:
            if e.code not in (429, 502, 503):
                raise
            time.sleep(2 ** attempt)
    return download_once(url, target, limit)


def download_once(url: str, target: Path, limit: int) -> str:
    digest = hashlib.sha256()
    size = 0
    with urllib.request.urlopen(url, timeout=120) as response, target.open("wb") as out:
        while chunk := response.read(1 << 20):
            size += len(chunk)
            if size > limit:
                raise ValueError(f"{url} is larger than {limit} bytes")
            digest.update(chunk)
            out.write(chunk)
    return digest.hexdigest()


def run(command: list):
    return subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=300)


MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2/"


def maven_add_on(a: dict) -> bool:
    return a.get("kind") == "add-on" and a.get("url", "").startswith(MAVEN_CENTRAL)


def verify_maven_add_on(a: dict, work: Path, fetch, fetch_file) -> list:
    """An add-on from Maven Central (a plugin of a tool): its bytes are those of the catalog and have the SHA-1 that Central publishes. That is the word of the repository, not of the author."""
    url = a["url"]
    try:
        target = work / "add-on"
        if fetch_file(url, target) != str(a.get("sha256", "")).lower():
            return [f"{url}: the download is not what the catalog pins"]
        published = fetch(url + ".sha1").split()
        if not published or published[0].lower() != hashlib.sha1(target.read_bytes()).hexdigest():
            return [f"{url}: the download does not have the SHA-1 that Maven Central publishes"]
    except Exception as e:  # what cannot be read is not a pass
        return [f"{url}: cannot be checked: {e}"]
    return []


def verify_checksums(tool: dict, method: str, fetch, work: Path = None, fetch_file=None) -> list:
    main = [a for a in artifacts(tool) if not maven_add_on(a)]
    found = [check_provenance.checksums_url(a.get("url", "")) for a in main]
    wanted = "https://api.github.com/" if method == "digest" else "https://github.com/"
    bad = [a.get("url") for a, f in zip(main, found) if f is None or not f[0].startswith(wanted)]
    if bad:
        return [f"{tool.get('id')}: method {method} is not possible for {url}" for url in bad]
    problems = check_provenance.check({"tool": [tool]}, fetch)
    for a in artifacts(tool):
        if maven_add_on(a):
            problems += verify_maven_add_on(a, work, fetch, fetch_file)
    return problems


def verify_attestation(tool: dict, signer: str, work: Path, fetch_file, gh) -> list:
    if not signer.startswith(WORKFLOW_PREFIX) or "/.github/workflows/" not in signer or "@" in signer:
        return [f"{tool.get('id')}: signer must be the address of a workflow, without @ref"]
    problems = []
    for a in artifacts(tool):
        url = a.get("url", "")
        label = f"{tool.get('id')} {a.get('platform')}"
        source = repository(url)
        if source is None:
            problems.append(f"{label}: {url} is not a download of a GitHub release")
            continue
        file = work / "artifact"
        try:
            actual = fetch_file(url, file)
        except Exception as e:  # what cannot be fetched is not a pass
            problems.append(f"{label}: cannot download {url}: {e}")
            continue
        if actual != str(a.get("sha256", "")).lower():
            problems.append(f"{label}: the download has sha256 {actual}, the catalog {a.get('sha256')}")
            continue
        result = gh(["gh", "attestation", "verify", str(file), "--repo", source[0], "--signer-workflow", signer[len(WORKFLOW_PREFIX):],
                     "--cert-oidc-issuer", "https://token.actions.githubusercontent.com"])
        if result.returncode != 0:
            problems.append(f"{label}: the attestation is not verified: {result.stderr.strip()[-400:]}")
    return problems


def verify_slsa_tool(tool: dict, signer: str, work: Path, fetch_file, gh) -> list:
    """verify_slsa.py knows one publisher (OSV-Scanner) and its generator; another one is a change of that script."""
    if not verify_slsa.GENERATOR.startswith(signer + "@"):
        return [f"{tool.get('id')}: the only SLSA signer that is verified is {verify_slsa.GENERATOR[:-1]}"]
    sources = {repository(a.get("url", "")) for a in artifacts(tool)}
    if len(sources) != 1 or None in sources or WORKFLOW_PREFIX + next(iter(sources))[0] != verify_slsa.REPO:
        return [f"{tool.get('id')}: not one release of {verify_slsa.REPO}"]
    repo, tag = next(iter(sources))
    bundle = work / SLSA_FILE
    file = work / "artifact"
    try:
        fetch_file(f"{verify_slsa.REPO}/releases/download/{tag}/{SLSA_FILE}", bundle)
        fetch_file(artifacts(tool)[0]["url"], file)
        result = gh(["gh", "attestation", "verify", str(file), "--bundle", str(bundle), "--repo", repo, "--predicate-type", "https://slsa.dev/provenance/v0.2",
                     "--signer-repo", "slsa-framework/slsa-github-generator", "--cert-oidc-issuer", "https://token.actions.githubusercontent.com", "--format", "json"])
        if result.returncode != 0:
            return [f"{tool.get('id')}: the SLSA provenance is not verified: {result.stderr.strip()[-400:]}"]
        found = verify_slsa.subjects(json.loads(result.stdout), tag)
    except Exception as e:
        return [f"{tool.get('id')}: {e}"]
    return verify_slsa.compare({"tool": [tool]}, found, tag)


def signed_by(status: str, fingerprint: str) -> bool:
    """Whether the status lines of gpg --verify say: every signature is good, and by the key with this primary fingerprint."""
    lines = [line.split()[1:] for line in status.splitlines() if line.startswith("[GNUPG:] ")]
    words = [line[0] for line in lines if line]
    # EXPSIG, EXPKEYSIG and REVKEYSIG come with a VALIDSIG too, so it is not enough to look for that
    if {"BADSIG", "ERRSIG", "EXPSIG", "EXPKEYSIG", "REVKEYSIG"} & set(words):
        return False
    valid = [line for line in lines if line and line[0] == "VALIDSIG"]
    return bool(valid) and words.count("GOODSIG") == len(valid) and all(line[-1] == fingerprint for line in valid)


def verify_pgp(tool: dict, signer: str, work: Path, fetch_file, gpg) -> list:
    if not FINGERPRINT.fullmatch(signer):
        return [f"{tool.get('id')}: signer must be the fingerprint of a key: 40 characters of 0-9 and A-F"]
    home = work / "gnupg"
    home.mkdir(mode=0o700)
    command = ["gpg", "--batch", "--no-autostart", "--homedir", str(home)]
    key = work / "key.asc"
    try:
        fetch_file(KEYSERVER + signer, key)
        result = gpg(command + ["--import", str(key)])
    except Exception as e:
        return [f"{tool.get('id')}: cannot get the key {signer}: {e}"]
    if result.returncode != 0:
        return [f"{tool.get('id')}: the key {signer} cannot be imported: {result.stderr.strip()[-400:]}"]
    problems = []
    checked = {}  # one archive serves every platform: download it once
    for a in artifacts(tool):
        url = a.get("url", "")
        label = f"{tool.get('id')} {a.get('platform')}"
        if url not in checked:
            file, signature = work / "artifact", work / "artifact.asc"
            try:
                actual = fetch_file(url, file)
                fetch_file(url + ".asc", signature)
                result = gpg(command + ["--status-fd", "1", "--verify", str(signature), str(file)])
            except Exception as e:  # what cannot be fetched is not a pass
                problems.append(f"{label}: cannot download or verify {url}: {e}")
                continue
            checked[url] = actual, result.returncode == 0 and signed_by(result.stdout, signer), result.stderr.strip()[-400:]
        actual, good, message = checked[url]
        if actual != str(a.get("sha256", "")).lower():
            problems.append(f"{label}: the download has sha256 {actual}, the catalog {a.get('sha256')}")
        elif not good:
            problems.append(f"{label}: no good signature of {signer}: {message}")
    return problems


def package_of(url: str):
    """(normalized name, version, file name) of the wheel at url, or None if it is not a wheel of PyPI."""
    p = urllib.parse.urlparse(url)
    file = urllib.parse.unquote(p.path.rsplit("/", 1)[-1])
    parts = file.split("-")
    if p.scheme != "https" or p.netloc != "files.pythonhosted.org" or not file.endswith(".whl") or len(parts) < 5:
        return None
    name = re.sub(r"[-_.]+", "-", parts[0]).lower()
    if not PACKAGE.fullmatch(name) or not VERSION.fullmatch(parts[1]) or not VERSION.fullmatch(file):
        return None
    return name, parts[1], file


def verify_wheel(label: str, a: dict, wheel: tuple, publisher, work: Path, fetch_file, command) -> list:
    name, version, file_name = wheel
    url, expected = a.get("url", ""), str(a.get("sha256", "")).lower()
    provenance = work / "provenance.json"
    try:
        fetch_file(f"{PYPI}/integrity/{name}/{version}/{urllib.parse.quote(file_name)}/provenance", provenance)
        attested = True
    except urllib.error.HTTPError as e:
        if e.code != 404:
            return [f"{label}: cannot ask PyPI for the attestation: {e}"]
        attested = False
    except Exception as e:
        return [f"{label}: cannot ask PyPI for the attestation: {e}"]
    if publisher is None:
        if attested:
            return [f"{label}: PyPI has an attestation for {name}: declare its publisher in [tool.provenance.publishers]"]
        try:
            release = work / "release.json"
            fetch_file(f"{PYPI}/pypi/{name}/{version}/json", release)
            found = [f["digests"]["sha256"] for f in json.loads(release.read_text(encoding="utf-8"))["urls"] if f["filename"] == file_name]
        except Exception as e:
            return [f"{label}: cannot read the release of PyPI: {e}"]
        return [] if found == [expected] else [f"{label}: PyPI gives the sha256 {found}, the catalog {a.get('sha256')}"]
    if not attested:
        return [f"{label}: the publisher {publisher} is declared for {name}, but PyPI has no attestation for this file"]
    file = work / file_name
    try:
        actual = fetch_file(url, file)
        if actual != expected:
            return [f"{label}: the download has sha256 {actual}, the catalog {a.get('sha256')}"]
        who = "--repository" if publisher.startswith(WORKFLOW_PREFIX) else "--gcp-service-account"
        result = command(["pypi-attestations", "verify", "pypi", who, publisher, "--provenance-file", str(provenance), str(file)])
    except Exception as e:
        return [f"{label}: cannot download or verify {url}: {e}"]
    finally:
        file.unlink(missing_ok=True)
    return [] if result.returncode == 0 else [f"{label}: the attestation is not verified: {result.stderr.strip()[-400:]}"]


def verify_bundle(tool: dict, signer: str, publishers: dict, work: Path, fetch_file, command) -> list:
    """A Python (main artifacts) with wheels."""
    name = tool.get("id")
    mains = [a for a in artifacts(tool) if a.get("kind") != "wheel"]
    problems = verify_attestation({"id": name, "version": [{"artifact": mains}]}, signer, work, fetch_file, command)
    seen = set()
    for a in artifacts(tool):
        if a.get("kind") != "wheel":
            continue
        wheel = package_of(a.get("url", ""))
        if wheel is None:
            problems.append(f"{name}: {a.get('url')} is not a wheel of files.pythonhosted.org")
            continue
        seen.add(wheel[0])
        problems += verify_wheel(f"{name} {wheel[2]}", a, wheel, publishers.get(wheel[0]), work, fetch_file, command)
    problems += [f"{name}: a publisher is declared for {p}, which no wheel of the tool is" for p in sorted(set(publishers) - seen)]
    return problems


def verify(catalog: dict, fetch_text, fetch_file, gh):
    """(problems, lines about what was verified or not). gh runs a command: gh, gpg or pypi-attestations."""
    problems, lines = [], []
    for tool in catalog.get("tool", []):
        declared = tool.get("provenance")
        name = tool.get("id")
        if declared is None:
            lines.append(f"{name}: no method declared, not verified")
            continue
        method, signer = declared.get("method"), declared.get("signer", "")
        with tempfile.TemporaryDirectory() as tmp:
            if method in ("checksums", "digest"):
                found = verify_checksums(tool, method, fetch_text, Path(tmp), fetch_file)
            elif method == "github-attestation":
                found = verify_attestation(tool, signer, Path(tmp), fetch_file, gh)
            elif method == "slsa":
                found = verify_slsa_tool(tool, signer, Path(tmp), fetch_file, gh)
            elif method == "pgp":
                found = verify_pgp(tool, signer, Path(tmp), fetch_file, gh)
            elif method == "pypi-attestation":
                found = verify_bundle(tool, signer, declared.get("publishers", {}), Path(tmp), fetch_file, gh)
            else:
                found = [f"{name}: unknown method {method}"]
        problems += found
        lines.append(f"{name}: {method}: {'FAILED' if found else 'verified'}")
    return problems, lines


def main() -> int:
    path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[1] / "catalog.toml"
    problems, lines = verify(tomllib.loads(path.read_text(encoding="utf-8")), check_provenance.http, download, run)
    for line in lines:
        print(line)
    for p in problems:
        print(p, file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
