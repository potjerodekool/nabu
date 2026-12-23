#!/usr/bin/env python3
"""Verifies the SLSA provenance that a release of OSV-Scanner carries and compares what it says with security-catalog/catalog.toml.

    verify_slsa.py <multiple.intoto.jsonl> <one artifact of that release> <tag, for example v2.8.1> [catalog.toml]

OSV-Scanner publishes `multiple.intoto.jsonl`, a Sigstore bundle with SLSA provenance made by slsa-framework/slsa-github-generator: it says which files (by SHA-256) were built by which
workflow from which repository and tag. `gh attestation verify` checks the signature (against the certificate of the generator, issued to the workflow of the release) with the file
given, and this script then requires that the provenance is of google/osv-scanner at that tag, and that every OSV-Scanner artifact of the catalog for that tag is among the subjects
with the same SHA-256. Gitleaks and python-build-standalone publish no provenance (no attestation on GitHub, no .intoto file), so there is nothing to check for them.
Needs the GitHub CLI (gh) on the PATH; it reads no secret and sends no file. Exit code 0 if all is as the provenance says.
"""
import base64
import json
import subprocess
import sys
import tomllib
from pathlib import Path

REPO = "https://github.com/google/osv-scanner"
GENERATOR = "https://github.com/slsa-framework/slsa-github-generator/.github/workflows/generator_generic_slsa3.yml@"


def subjects(results: list, tag: str) -> dict:
    """File name to SHA-256 of the subjects of the verified provenance; an error text (ValueError) if it is not of this repository and tag, or not of the generator."""
    out = {}
    for r in results:
        cert = r["verificationResult"]["signature"]["certificate"]
        if not str(cert.get("subjectAlternativeName", "")).startswith(GENERATOR):
            raise ValueError("the certificate is not of the SLSA generator: " + str(cert.get("subjectAlternativeName")))
        if cert.get("sourceRepositoryURI") != REPO or cert.get("sourceRepositoryRef") != "refs/tags/" + tag:
            raise ValueError(f"the provenance is of {cert.get('sourceRepositoryURI')} at {cert.get('sourceRepositoryRef')}, not of {REPO} at refs/tags/{tag}")
        payload = json.loads(base64.b64decode(r["attestation"]["bundle"]["dsseEnvelope"]["payload"]))
        for s in payload.get("subject", []):
            out[s["name"]] = s["digest"]["sha256"]
    if not out:
        raise ValueError("the provenance has no subjects")
    return out


def compare(catalog: dict, found: dict, tag: str) -> list:
    problems = []
    seen = 0
    for tool in catalog.get("tool", []):
        for version in tool.get("version", []):
            for a in version.get("artifact", []):
                url = a.get("url", "")
                if not url.startswith(f"{REPO}/releases/download/{tag}/"):
                    continue
                seen += 1
                name = url.rsplit("/", 1)[1]
                if found.get(name) != str(a.get("sha256", "")).lower():
                    problems.append(f"{name}: the catalog has {a.get('sha256')} and the provenance has {found.get(name)}")
    if seen == 0:
        problems.append(f"the catalog has no artifact of {REPO} at {tag}")
    return problems


def main() -> int:
    if len(sys.argv) < 4:
        print(__doc__, file=sys.stderr)
        return 2
    bundle, artifact, tag = sys.argv[1], sys.argv[2], sys.argv[3]
    path = Path(sys.argv[4]) if len(sys.argv) > 4 else Path(__file__).resolve().parents[1] / "catalog.toml"
    run = subprocess.run(["gh", "attestation", "verify", artifact, "--bundle", bundle, "--repo", "google/osv-scanner", "--predicate-type", "https://slsa.dev/provenance/v0.2",
                          "--signer-repo", "slsa-framework/slsa-github-generator", "--cert-oidc-issuer", "https://token.actions.githubusercontent.com", "--format", "json"],
                         capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
    if run.returncode != 0:
        print("the signature of the provenance is not verified: " + run.stderr.strip()[-400:], file=sys.stderr)
        return 1
    try:
        found = subjects(json.loads(run.stdout), tag)
    except (ValueError, KeyError, json.JSONDecodeError) as e:
        print("the provenance is not what is expected: " + str(e), file=sys.stderr)
        return 1
    problems = compare(tomllib.loads(path.read_text(encoding="utf-8")), found, tag)
    for p in problems:
        print(p, file=sys.stderr)
    print(f"signature verified; {len(found)} subjects in the provenance; {len(problems)} problems")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
