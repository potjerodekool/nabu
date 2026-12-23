#!/usr/bin/env python3
"""Checks the hashes of security-catalog/catalog.toml against what the publisher of each tool itself published.

    check_provenance.py [catalog.toml]

The catalog pins every artifact by SHA-256, but whoever writes the catalog could have pinned the wrong bytes (a mirror, a build of their own, a file that was swapped on the day they
looked). A release of Gitleaks, OSV-Scanner, Trivy, Hadolint and python-build-standalone lists the SHA-256 of its files in a checksums file of its own, next to the files: this compares the two. A hash
that differs, a file the checksums file does not list, or a checksums file that cannot be read is an error. Wheels are not checked here: their hashes come from PyPI, which is where
python_bundle.py got them.

This reads text files from github.com (one per release). The catalog and what is downloaded are data: nothing in them is run. Exit code 0 if every artifact that has a checksums file matches.
"""
import sys
import tomllib
import urllib.parse
import urllib.request
from pathlib import Path

# the name of the checksums file of a release, by the part of the path before /releases/download/<tag>/; {tag} and {version} (the tag without a leading v)
CHECKSUMS = {
    "/gitleaks/gitleaks": "gitleaks_{version}_checksums.txt",
    "/google/osv-scanner": "osv-scanner_SHA256SUMS",
    "/aquasecurity/trivy": "trivy_{version}_checksums.txt",
    "/hadolint/hadolint": "checksums.sha256",
    "/astral-sh/python-build-standalone": "SHA256SUMS",
}


def parse_checksums(text: str) -> dict:
    """Lines of '<sha256>  <file>' (or '<sha256> *<file>'): file name to hash. A line that is not that is ignored."""
    out = {}
    for line in text.splitlines():
        parts = line.strip().split(None, 1)
        if len(parts) == 2 and len(parts[0]) == 64 and all(c in "0123456789abcdefABCDEF" for c in parts[0]):
            out[parts[1].lstrip("*").strip()] = parts[0].lower()
    return out


def checksums_url(url: str):
    """The address of the checksums file of the release that url is in, or None if this publisher is not known; also the file name inside the release."""
    p = urllib.parse.urlparse(url)
    if p.scheme != "https" or p.netloc != "github.com" or "/releases/download/" not in p.path:
        return None
    repo, rest = p.path.split("/releases/download/", 1)
    tag, _, name = rest.partition("/")
    pattern = CHECKSUMS.get(repo)
    if pattern is None or not name:
        return None
    file = pattern.format(tag=tag, version=tag.lstrip("v"))
    return f"https://github.com{repo}/releases/download/{tag}/{file}", urllib.parse.unquote(name)


def check(catalog: dict, fetch) -> list:
    """The problems found: a list of texts (empty if all is as published). fetch(url) returns the text of a checksums file."""
    problems = []
    cache = {}
    for tool in catalog.get("tool", []):
        for version in tool.get("version", []):
            for artifact in version.get("artifact", []):
                found = checksums_url(artifact.get("url", ""))
                if found is None:
                    continue
                url, name = found
                if url not in cache:
                    try:
                        cache[url] = parse_checksums(fetch(url))
                    except Exception as e:  # a checksums file that cannot be read is not a pass
                        cache[url] = e
                published = cache[url]
                label = f"{tool.get('id')} {version.get('version')} {artifact.get('platform')}"
                if isinstance(published, Exception):
                    problems.append(f"{label}: cannot read {url}: {published}")
                elif name not in published:
                    problems.append(f"{label}: {name} is not in {url}")
                elif published[name] != str(artifact.get("sha256", "")).lower():
                    problems.append(f"{label}: the catalog has {artifact.get('sha256')} and the publisher published {published[name]} for {name}")
    return problems


def http(url: str) -> str:
    with urllib.request.urlopen(url, timeout=60) as response:
        return response.read(8_000_000).decode("utf-8", "replace")


def main() -> int:
    path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[1] / "catalog.toml"
    catalog = tomllib.loads(path.read_text(encoding="utf-8"))
    problems = check(catalog, http)
    for p in problems:
        print(p, file=sys.stderr)
    checked = sum(1 for t in catalog.get("tool", []) for v in t.get("version", []) for a in v.get("artifact", []) if checksums_url(a.get("url", "")))
    print(f"{checked} artifacts have a checksums file of their publisher; {len(problems)} problems")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
