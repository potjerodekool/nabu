"""Tests of verify_slsa.py with provenance that is written here: nothing is downloaded and gh is not run. Run: python -I security-catalog/tools/test_verify_slsa.py"""
import base64
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_slsa as v  # noqa: E402

H1, H2 = "a" * 64, "b" * 64


def result(subjects, repo=v.REPO, ref="refs/tags/v2.8.1", san=v.GENERATOR + "refs/tags/v2.1.0"):
    payload = {"subject": [{"name": n, "digest": {"sha256": h}} for n, h in subjects.items()]}
    return [{"verificationResult": {"signature": {"certificate": {"subjectAlternativeName": san, "sourceRepositoryURI": repo, "sourceRepositoryRef": ref}}},
             "attestation": {"bundle": {"dsseEnvelope": {"payload": base64.b64encode(json.dumps(payload).encode()).decode()}}}}]


def catalog(name, sha, tag="v2.8.1"):
    return {"tool": [{"id": "osv-scanner", "version": [{"artifact": [{"url": f"{v.REPO}/releases/download/{tag}/{name}", "sha256": sha}]}]}]}


class SlsaTest(unittest.TestCase):
    def test_subjects_of_the_right_repository_and_tag(self):
        self.assertEqual({"x": H1}, v.subjects(result({"x": H1}), "v2.8.1"))

    def test_another_repository_tag_or_signer_is_refused(self):
        with self.assertRaises(ValueError):
            v.subjects(result({"x": H1}, repo="https://github.com/evil/osv-scanner"), "v2.8.1")
        with self.assertRaises(ValueError):
            v.subjects(result({"x": H1}, ref="refs/heads/main"), "v2.8.1")
        with self.assertRaises(ValueError):
            v.subjects(result({"x": H1}), "v2.8.2")
        with self.assertRaises(ValueError):
            v.subjects(result({"x": H1}, san="https://github.com/evil/repo/.github/workflows/x.yml@refs/heads/main"), "v2.8.1")
        with self.assertRaises(ValueError):
            v.subjects(result({}), "v2.8.1")

    def test_the_hashes_of_the_catalog_are_compared_with_the_subjects(self):
        self.assertEqual([], v.compare(catalog("x", H1), {"x": H1}, "v2.8.1"))
        self.assertEqual(1, len(v.compare(catalog("x", H2), {"x": H1}, "v2.8.1")))
        self.assertEqual(1, len(v.compare(catalog("y", H1), {"x": H1}, "v2.8.1")), "an artifact that is not a subject")
        self.assertEqual(1, len(v.compare(catalog("x", H1, tag="v1.0.0"), {"x": H1}, "v2.8.1")), "no artifact of this tag is a problem too")


if __name__ == "__main__":
    unittest.main()
