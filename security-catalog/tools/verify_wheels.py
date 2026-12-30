#!/usr/bin/env python3
"""The Python packages of the catalog (Semgrep, Checkov): every wheel against what PyPI says about it, and the Python that runs them.

    verify_wheels.py --write [catalog.toml]     proposes security-catalog/wheel-publishers.toml from the attestations that PyPI has now

wheel-publishers.toml names, per package that PyPI has a provenance attestation for, the repository that may have published it. A listed package is verified with pypi-attestations (PEP 740):
the bytes that the catalog pins, the attestation, and the repository. A package that is not listed has no attestation: its hash is compared with the one PyPI shows. A package that has
an attestation and is not listed is an error, so that nothing is skipped without anyone seeing it. A version of a listed package
that was published without an attestation is named under [unattested], and is compared with the digest like the others. The file is a proposal that a person reads in the diff, not trusted by being written.
Reads metadata from pypi.org and downloads the attested wheels; nothing in them is run.
"""
import json
import re
import sys
import tempfile
import tomllib
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HOSTS = {"GitHub": "https://github.com/", "GitLab": "https://gitlab.com/"}


def wheels(tool: dict) -> list:
    return [a for v in tool.get("version", []) for a in v.get("artifact", []) if a.get("kind") == "wheel"]


def parse_wheel(url: str):
    """(file name, normalized package name, version) of a wheel of files.pythonhosted.org, or None."""
    p = urllib.parse.urlparse(url)
    file = urllib.parse.unquote(p.path.rsplit("/", 1)[-1])
    parts = file.split("-")
    if p.scheme != "https" or p.netloc != "files.pythonhosted.org" or not file.endswith(".whl") or len(parts) < 5:
        return None
    return file, re.sub(r"[-_.]+", "-", parts[0]).lower(), parts[1]


def fetch_json(url: str):
    """The JSON at url, or None if there is nothing there (404). Any other answer is an exception: it is not a pass."""
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.pypi.integrity.v1+json, application/json", "User-Agent": "nabu-verify-wheels"})
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def provenance_of(name: str, version: str, file: str, fetch):
    return fetch(f"https://pypi.org/integrity/{name}/{version}/{urllib.parse.quote(file)}/provenance")


def repositories(provenance) -> list:
    """The repositories of the publishers in a provenance answer of PyPI."""
    found = []
    for bundle in (provenance or {}).get("attestation_bundles", []):
        publisher = bundle.get("publisher", {})
        if publisher.get("kind") in HOSTS and publisher.get("repository"):
            found.append(HOSTS[publisher["kind"]] + publisher["repository"])
    return found


def pypi_digest(name: str, version: str, file: str, fetch):
    answer = fetch(f"https://pypi.org/pypi/{name}/{version}/json") or {}
    for entry in answer.get("urls", []):
        if entry.get("filename") == file:
            return entry.get("digests", {}).get("sha256")
    return None


def verify(tool: dict, publishers: dict, fetch, fetch_file, run, work: Path, unattested: dict = None):
    """(problems, number verified by attestation, number compared with the digest of PyPI)."""
    problems, attested, compared, seen = [], 0, 0, set()
    for a in wheels(tool):
        url, pinned = a.get("url", ""), str(a.get("sha256", "")).lower()
        if url in seen:
            continue
        seen.add(url)
        parsed = parse_wheel(url)
        if parsed is None:
            problems.append(f"{tool.get('id')}: {url} is not a wheel of files.pythonhosted.org")
            continue
        file, name, version = parsed
        label = f"{tool.get('id')} {name} {version}"
        repository = publishers.get(name)
        if version in (unattested or {}).get(name, []):
            repository = None
        try:
            provenance = provenance_of(name, version, file, fetch)
            if repository is None:
                if repositories(provenance):
                    problems.append(f"{label}: PyPI has an attestation of {repositories(provenance)[0]}: list it in wheel-publishers.toml")
                elif pypi_digest(name, version, file, fetch) != pinned:
                    problems.append(f"{label}: PyPI shows another sha256 than the catalog, or none")
                else:
                    compared += 1
                continue
            if provenance is None:
                problems.append(f"{label}: listed with {repository}, and PyPI has no attestation for it")
                continue
            target = work / file
            actual = fetch_file(url, target)
            if actual != pinned:
                problems.append(f"{label}: the download has sha256 {actual}, the catalog {pinned}")
                continue
            statement = work / (file + ".provenance")
            statement.write_text(json.dumps(provenance), encoding="utf-8")
            result = run(["pypi-attestations", "verify", "pypi", "--repository", repository, "--provenance-file", str(statement), str(target)])
            if result.returncode != 0:
                problems.append(f"{label}: the attestation is not verified: {result.stderr.strip()[-400:]}")
            else:
                attested += 1
        except Exception as e:  # what cannot be fetched is not a pass
            problems.append(f"{label}: {e}")
    return problems, attested, compared


def propose(catalog: dict, fetch):
    """(package to repository, package to the versions without an attestation) for the packages that have one for some version."""
    found, without, seen = {}, {}, set()
    for tool in catalog.get("tool", []):
        for a in wheels(tool):
            parsed = parse_wheel(a.get("url", ""))
            if parsed is None or parsed[1:] in seen:
                continue
            file, name, version = parsed
            seen.add((name, version))
            repository = repositories(provenance_of(name, version, file, fetch))
            if repository:
                found[name] = repository[0]
            else:
                without.setdefault(name, []).append(version)
    return found, {name: sorted(versions) for name, versions in without.items() if name in found}


def main() -> int:
    args = [a for a in sys.argv[1:] if a != "--write"]
    path = Path(args[0]) if args else Path(__file__).resolve().parents[1] / "catalog.toml"
    found, without = propose(tomllib.loads(path.read_text(encoding="utf-8")), fetch_json)
    lines = ["# The repository that may have published each Python package of the catalog that PyPI has an attestation for (verify_wheels.py, #228).",
             "# Made by verify_wheels.py --write: check every line of a diff before it is merged.", "",
             "# who signs the attestation of the Python distribution (python-build-standalone)",
             'python-signer = "https://github.com/astral-sh/python-build-standalone/.github/workflows/release.yml"', "", "[packages]"]
    lines += [f'"{name}" = "{repository}"' for name, repository in sorted(found.items())]
    lines += ["", "# versions of those packages that were published without an attestation", "[unattested]"]
    lines += [f'"{name}" = {json.dumps(versions)}' for name, versions in sorted(without.items())]
    (path.parent / "wheel-publishers.toml").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"{len(found)} packages with an attestation")
    return 0


if __name__ == "__main__":
    sys.exit(main())
