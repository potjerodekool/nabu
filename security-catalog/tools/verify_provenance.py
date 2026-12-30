#!/usr/bin/env python3
"""Verifies every tool of security-catalog/catalog.toml by the method that the catalog declares for it ([tool.provenance]).

    verify_provenance.py [catalog.toml] [--previous <directory with the catalog.toml and wheel-publishers.toml of the version it replaces>]

checksums           the hash of the catalog against the checksums file of the release (check_provenance.py)
digest              the same against the digest that GitHub shows for the asset
github-attestation  every artifact is downloaded, compared with the catalog and verified with `gh attestation verify`: signed by the declared workflow, of the repository of the download
slsa                the SLSA provenance file of the release (verify_slsa.py)
pgp                 every artifact is downloaded with its .asc and verified with gpg: signed by the key with the declared fingerprint

The tools that are Python packages have no method of their own: their wheels and their Python are verified with verify_wheels.py (wheel-publishers.toml).
With --previous, a tool or package may not be verified by a weaker method, or by another signer, than before, unless provenance-exceptions.toml says so.

A tool without a declaration and without wheels is listed and not verified. A declared method that does not verify is an error. Needs gh on the PATH
for github-attestation and slsa, gpg for pgp and pypi-attestations for the wheels. Downloads are data: nothing in them is run. Exit code 0 if everything that is declared verifies.
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import tomllib
import urllib.parse
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))  # python -I leaves the directory of the script out
import check_provenance  # noqa: E402
import verify_slsa  # noqa: E402
import verify_wheels  # noqa: E402

WORKFLOW_PREFIX = "https://github.com/"
SLSA_FILE = "multiple.intoto.jsonl"
KEYSERVER = "hkps://keyserver.ubuntu.com"
FINGERPRINT = re.compile(r"[0-9A-F]{40}")
BAD_SIGNATURE = {"BADSIG", "ERRSIG", "EXPSIG", "EXPKEYSIG", "REVKEYSIG"}
STRENGTH = {"slsa": 3, "github-attestation": 3, "pgp": 3, "checksums": 2, "digest": 1}


def repository(url: str):
    """'owner/name' and the tag of a GitHub release download, or None."""
    p = urllib.parse.urlparse(url)
    if p.scheme != "https" or p.netloc != "github.com" or "/releases/download/" not in p.path:
        return None
    repo, rest = p.path.split("/releases/download/", 1)
    return repo.strip("/"), urllib.parse.unquote(rest.split("/", 1)[0])


def artifacts(tool: dict) -> list:
    return [a for v in tool.get("version", []) for a in v.get("artifact", [])]


def download(url: str, target: Path, limit: int = 400_000_000) -> str:
    """Writes url to target and returns its SHA-256."""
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


def verify_checksums(tool: dict, method: str, fetch) -> list:
    found = [check_provenance.checksums_url(a.get("url", "")) for a in artifacts(tool)]
    wanted = "https://api.github.com/" if method == "digest" else "https://github.com/"
    bad = [a.get("url") for a, f in zip(artifacts(tool), found) if f is None or not f[0].startswith(wanted)]
    if bad:
        return [f"{tool.get('id')}: method {method} is not possible for {url}" for url in bad]
    return check_provenance.check({"tool": [tool]}, fetch)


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


def verify_pgp(tool: dict, fingerprint: str, work: Path, fetch_file, gpg) -> list:
    """Each distinct file with the signature next to it (.asc). The key is asked for by its full fingerprint, and only a signature of that key counts."""
    name = tool.get("id")
    if not FINGERPRINT.fullmatch(fingerprint):
        return [f"{name}: signer must be the fingerprint of the key: 40 hexadecimal characters in capitals"]
    home = work / "gnupg"
    home.mkdir(mode=0o700)
    received = gpg(["gpg", "--homedir", str(home), "--batch", "--keyserver", KEYSERVER, "--recv-keys", fingerprint])
    if received.returncode != 0:
        return [f"{name}: the key {fingerprint} cannot be had from {KEYSERVER}: {received.stderr.strip()[-400:]}"]
    problems = []
    for url, pinned in sorted({(a.get("url", ""), str(a.get("sha256", "")).lower()) for a in artifacts(tool)}):
        file, signature = work / "artifact", work / "artifact.asc"
        try:
            actual = fetch_file(url, file)
            fetch_file(url + ".asc", signature)
        except Exception as e:  # what cannot be fetched is not a pass
            problems.append(f"{name}: cannot download {url} and its signature: {e}")
            continue
        if actual != pinned:
            problems.append(f"{name}: the download has sha256 {actual}, the catalog {pinned}")
            continue
        result = gpg(["gpg", "--homedir", str(home), "--batch", "--status-fd", "1", "--verify", str(signature), str(file)])
        status = [line.split()[1:] for line in result.stdout.splitlines() if line.startswith("[GNUPG:] ")]
        signed = any(s[0] == "VALIDSIG" and fingerprint in (s[1], s[-1]) for s in status if len(s) > 1)
        bad = sorted({s[0] for s in status if s} & BAD_SIGNATURE)
        if result.returncode != 0 or not signed or bad:
            problems.append(f"{name}: {url} has no good signature of {fingerprint} ({', '.join(bad) or result.stderr.strip()[-400:]})")
    return problems


def verify_python(tool: dict, publishers: dict, work: Path, fetch_file, gh, wheel_fetch, run_wheel):
    """(problems, line) for a tool that is a Python distribution with wheels."""
    name = tool.get("id")
    distribution = {a.get("url"): a for a in artifacts(tool) if a.get("kind") != "wheel"}
    python = {"id": name, "version": [{"artifact": list(distribution.values())}]}
    problems = verify_attestation(python, publishers.get("python-signer", ""), work, fetch_file, gh)
    found, attested, compared = verify_wheels.verify(tool, publishers.get("packages", {}), wheel_fetch, fetch_file, run_wheel, work, publishers.get("unattested", {}))
    problems += found
    return problems, (f"{name}: {'FAILED' if problems else 'verified'}: the Python by GitHub attestation, {attested} wheels by PyPI attestation, "
                      f"{compared} without one by the digest of PyPI")


def step_back(previous: dict, catalog: dict, previous_publishers: dict, publishers: dict, exceptions: list) -> list:
    """What is verified more weakly, or by someone else, than in the version before."""
    accepted = {(e.get("id"), e.get("version")) for e in exceptions if e.get("reason")}
    old = {t.get("id"): t for t in previous.get("tool", [])}
    problems = []
    for tool in catalog.get("tool", []):
        name = tool.get("id")
        if name not in old:
            continue
        versions = [v.get("version") for v in tool.get("version", [])]
        if any((name, v) in accepted for v in versions):
            continue
        before, now = old[name].get("provenance") or {}, tool.get("provenance") or {}
        was, is_ = STRENGTH.get(before.get("method"), 0), STRENGTH.get(now.get("method"), 0)
        if is_ < was:
            problems.append(f"{name}: verified by {now.get('method', 'nothing')}, before by {before.get('method')}")
        elif was == 3 and before.get("signer") != now.get("signer"):
            problems.append(f"{name}: the signer is now {now.get('signer')}, before {before.get('signer')}")
    if previous_publishers.get("python-signer") not in (None, publishers.get("python-signer")):
        problems.append(f"python: the signer is now {publishers.get('python-signer')}, before {previous_publishers.get('python-signer')}")
    used = {}
    for tool in catalog.get("tool", []):
        for a in verify_wheels.wheels(tool):
            parsed = verify_wheels.parse_wheel(a.get("url", ""))
            if parsed:
                used.setdefault(parsed[1], set()).add(parsed[2])
    for package, repository in previous_publishers.get("packages", {}).items():
        now = publishers.get("packages", {}).get(package)
        for version in sorted(used.get(package, ())):
            if (package, version) in accepted:
                continue
            if now != repository:
                problems.append(f"{package} {version}: attested by {now or 'nothing'}, before by {repository}")
            elif (version in publishers.get("unattested", {}).get(package, [])
                  and version not in previous_publishers.get("unattested", {}).get(package, [])):
                problems.append(f"{package} {version}: has no attestation, the package had one before")
    return problems


def verify(catalog: dict, fetch_text, fetch_file, gh, publishers: dict = None, wheel_fetch=None):
    """(problems, lines about what was verified or not)."""
    problems, lines = [], []
    for tool in catalog.get("tool", []):
        declared = tool.get("provenance")
        name = tool.get("id")
        if declared is None and verify_wheels.wheels(tool):
            with tempfile.TemporaryDirectory() as tmp:
                found, line = verify_python(tool, publishers or {}, Path(tmp), fetch_file, gh, wheel_fetch, gh)
            problems += found
            lines.append(line)
            continue
        if declared is None:
            lines.append(f"{name}: no method declared, not verified")
            continue
        method, signer = declared.get("method"), declared.get("signer", "")
        with tempfile.TemporaryDirectory() as tmp:
            if method in ("checksums", "digest"):
                found = verify_checksums(tool, method, fetch_text)
            elif method == "github-attestation":
                found = verify_attestation(tool, signer, Path(tmp), fetch_file, gh)
            elif method == "slsa":
                found = verify_slsa_tool(tool, signer, Path(tmp), fetch_file, gh)
            elif method == "pgp":
                found = verify_pgp(tool, signer, Path(tmp), fetch_file, gh)
            else:
                found = [f"{name}: unknown method {method}"]
        problems += found
        lines.append(f"{name}: {method}: {'FAILED' if found else 'verified'}")
    return problems, lines


def read(path: Path) -> dict:
    return tomllib.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}


def main() -> int:
    args = sys.argv[1:]
    previous = None
    if "--previous" in args:
        at = args.index("--previous")
        previous = Path(args[at + 1])
        del args[at:at + 2]
    path = Path(args[0]) if args else Path(__file__).resolve().parents[1] / "catalog.toml"
    catalog = tomllib.loads(path.read_text(encoding="utf-8"))
    publishers = read(path.parent / "wheel-publishers.toml")
    problems = []
    if previous is not None:
        exceptions = read(path.parent / "provenance-exceptions.toml").get("exception", [])
        before = tomllib.loads((previous / "catalog.toml").read_text(encoding="utf-8"))
        problems = step_back(before, catalog, read(previous / "wheel-publishers.toml"), publishers, exceptions)
    found, lines = verify(catalog, check_provenance.http, download, run, publishers, verify_wheels.fetch_json)
    problems += found
    for line in lines:
        print(line)
    for p in problems:
        print(p, file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
