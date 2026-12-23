#!/usr/bin/env python3
"""Verifies the cosign signature of the checksums file of a Trivy release and compares what it signs with security-catalog/catalog.toml.

    verify_cosign.py <cosign program> <tag, for example v0.77.0> [catalog.toml]

Trivy signs every file of a release with cosign (keyless): `trivy_<version>_checksums.txt.sigstore.json` is a Sigstore bundle for the checksums file. cosign verifies it against the
certificate that Sigstore issued to the release workflow of aquasecurity/trivy at that tag (the identity must be exactly that workflow at that tag, issued to GitHub Actions). The checksums file
that was verified lists the SHA-256 of every file of the release, and every Trivy artifact of the catalog for that tag must be among them with the same hash. So one small file is verified, not
four archives of 50 MB. Downloads two small files from github.com; cosign must be a program that the caller trusts (check its hash against the checksums file of its release first).
Exit code 0 if the signature is valid and the catalog agrees.
"""
import subprocess
import sys
import tempfile
import tomllib
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))  # python -I leaves the directory of the script out
import check_provenance as provenance  # noqa: E402

REPO = "aquasecurity/trivy"
WORKFLOW = "https://github.com/aquasecurity/trivy/.github/workflows/reusable-release.yaml@refs/tags/{tag}"
ISSUER = "https://token.actions.githubusercontent.com"


def compare(catalog: dict, signed: dict, tag: str) -> list:
    """Problems between the catalog and the signed checksums (file name to SHA-256)."""
    problems = []
    seen = 0
    prefix = f"https://github.com/{REPO}/releases/download/{tag}/"
    for tool in catalog.get("tool", []):
        for version in tool.get("version", []):
            for artifact in version.get("artifact", []):
                url = artifact.get("url", "")
                if not url.startswith(prefix):
                    continue
                seen += 1
                name = url[len(prefix):]
                if signed.get(name) != str(artifact.get("sha256", "")).lower():
                    problems.append(f"{name}: the catalog has {artifact.get('sha256')} and the signed checksums have {signed.get(name)}")
    if seen == 0:
        problems.append(f"the catalog has no artifact of {REPO} at {tag}")
    return problems


def fetch(url: str, target: Path) -> None:
    with urllib.request.urlopen(url, timeout=60) as response:
        target.write_bytes(response.read(2_000_000))


def main() -> int:
    if len(sys.argv) < 3:
        print(__doc__, file=sys.stderr)
        return 2
    cosign, tag = sys.argv[1], sys.argv[2]
    path = Path(sys.argv[3]) if len(sys.argv) > 3 else Path(__file__).resolve().parents[1] / "catalog.toml"
    name = f"trivy_{tag.lstrip('v')}_checksums.txt"
    base = f"https://github.com/{REPO}/releases/download/{tag}/"
    with tempfile.TemporaryDirectory() as tmp:
        sums, bundle = Path(tmp) / name, Path(tmp) / (name + ".sigstore.json")
        fetch(base + name, sums)
        fetch(base + name + ".sigstore.json", bundle)
        run = subprocess.run([cosign, "verify-blob", str(sums), "--bundle", str(bundle), "--certificate-identity", WORKFLOW.format(tag=tag), "--certificate-oidc-issuer", ISSUER],
                             capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        if run.returncode != 0:
            print("the signature of the checksums is not verified: " + (run.stderr or run.stdout).strip()[-400:], file=sys.stderr)
            return 1
        signed = provenance.parse_checksums(sums.read_text(encoding="utf-8"))
    problems = compare(tomllib.loads(path.read_text(encoding="utf-8")), signed, tag)
    for p in problems:
        print(p, file=sys.stderr)
    print(f"signature verified; {len(signed)} files in the signed checksums; {len(problems)} problems")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
