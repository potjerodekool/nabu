#!/usr/bin/env python3
"""Tests of verify_provenance.py with answers of their own: nothing is downloaded and gh is not run."""
import hashlib
import sys
import tomllib
import types
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_provenance as v  # noqa: E402

BYTES = b"the artifact"
SHA = hashlib.sha256(BYTES).hexdigest()
SIGNER = "https://github.com/o/r/.github/workflows/release.yml"


def catalog(method, signer=SIGNER, sha=SHA, url="https://github.com/o/r/releases/download/v1/a.zip"):
    return {"tool": [{"id": "t", "provenance": {"method": method, "signer": signer}, "version": [{"version": "1", "artifact": [{"platform": "p", "url": url, "sha256": sha}]}]}]}


def fetch_file(url, target):
    target.write_bytes(BYTES)
    return SHA


def gh(code, seen=None):
    def run(command):
        if seen is not None:
            seen.append(command)
        return types.SimpleNamespace(returncode=code, stdout="", stderr="no")
    return run


class VerifyProvenanceTest(unittest.TestCase):

    def test_attestation_names_repository_and_workflow(self):
        seen = []
        problems, lines = v.verify(catalog("github-attestation"), None, fetch_file, gh(0, seen))
        self.assertEqual([], problems)
        self.assertEqual(["t: github-attestation: verified"], lines)
        self.assertEqual("o/r", seen[0][seen[0].index("--repo") + 1])
        self.assertEqual("o/r/.github/workflows/release.yml", seen[0][seen[0].index("--signer-workflow") + 1])

    def test_what_does_not_verify_is_an_error(self):
        for case, run in ((catalog("github-attestation"), gh(1)), (catalog("github-attestation", sha="0" * 64), gh(0)),
                          (catalog("github-attestation", signer=""), gh(0)), (catalog("magic"), gh(0)), (catalog("slsa"), gh(0)),
                          (catalog("checksums"), gh(0))):
            problems, lines = v.verify(case, lambda url: "", fetch_file, run)
            self.assertTrue(problems, case)
            self.assertTrue(lines[0].endswith("FAILED"), lines)

    def test_a_download_that_fails_is_not_a_pass(self):
        def fail(url, target):
            raise OSError("404")
        self.assertTrue(v.verify(catalog("github-attestation"), None, fail, gh(0))[0])

    def test_checksums(self):
        url = "https://github.com/gitleaks/gitleaks/releases/download/v1/a.zip"
        self.assertEqual([], v.verify(catalog("checksums", url=url), lambda u: f"{SHA}  a.zip\n", None, None)[0])
        self.assertTrue(v.verify(catalog("checksums", url=url), lambda u: f"{'0' * 64}  a.zip\n", None, None)[0])
        self.assertTrue(v.verify(catalog("digest", url=url), lambda u: f"{SHA}  a.zip\n", None, None)[0])

    def test_the_catalog_of_the_repository_declares_what_the_script_knows(self):
        path = Path(__file__).resolve().parents[1] / "catalog.toml"
        for tool in tomllib.loads(path.read_text(encoding="utf-8"))["tool"]:
            declared = tool.get("provenance")
            if declared is not None:
                self.assertIn(declared["method"], ("checksums", "digest", "github-attestation", "slsa"), tool["id"])


if __name__ == "__main__":
    unittest.main()
