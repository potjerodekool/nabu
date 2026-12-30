#!/usr/bin/env python3
"""Verifies every tool of security-catalog/catalog.toml by the method that the catalog declares for it ([tool.provenance]).

    verify_provenance.py [catalog.toml]

checksums           the hash of the catalog against the checksums file of the release (check_provenance.py)
digest              the same against the digest that GitHub shows for the asset
github-attestation  every artifact is downloaded, compared with the catalog and verified with `gh attestation verify`: signed by the declared workflow, of the repository of the download
slsa                the SLSA provenance file of the release (verify_slsa.py)
pgp                 every artifact is downloaded, compared with the catalog and verified with gpg: its .asc next to it must be a good signature by the key with the declared
                    fingerprint (or a subkey of it). The key is fetched from keyserver.ubuntu.com, so that a revocation or an expiry is seen

A tool without a declaration is listed and not verified (the tools of which most files are Python wheels). A declared method that does not verify is an error. Needs gh on the PATH
for github-attestation and slsa, and gpg for pgp. Downloads are data: nothing in them is run. Exit code 0 if everything that is declared verifies.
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

WORKFLOW_PREFIX = "https://github.com/"
SLSA_FILE = "multiple.intoto.jsonl"
KEYSERVER = "https://keyserver.ubuntu.com/pks/lookup?op=get&options=mr&search=0x"
FINGERPRINT = re.compile("[0-9A-F]{40}")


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


def verify(catalog: dict, fetch_text, fetch_file, gh):
    """(problems, lines about what was verified or not). gh runs a command: gh, or gpg for pgp."""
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
