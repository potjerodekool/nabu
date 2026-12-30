#!/usr/bin/env python3
"""Tests of verify_wheels.py with answers of their own: nothing is downloaded and pypi-attestations is not run."""
import hashlib
import sys
import tempfile
import types
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_wheels as w  # noqa: E402

BYTES = b"the wheel"
SHA = hashlib.sha256(BYTES).hexdigest()
URL = "https://files.pythonhosted.org/packages/a/b/Demo_pkg-1.0-py3-none-any.whl"
REPOSITORY = "https://github.com/o/r"
TOOL = {"id": "t", "version": [{"artifact": [{"url": URL, "sha256": SHA, "kind": "wheel"}]}]}
ATTESTED = {"attestation_bundles": [{"publisher": {"kind": "GitHub", "repository": "o/r"}}]}


def answers(provenance, digest=SHA):
    def fetch(url):
        if "/integrity/demo-pkg/1.0/" in url:
            return provenance
        return {"urls": [{"filename": "Demo_pkg-1.0-py3-none-any.whl", "digests": {"sha256": digest}}]}
    return fetch


def fetch_file(url, target):
    target.write_bytes(BYTES)
    return SHA


def verify(publishers, fetch, code=0, seen=None):
    def run(command):
        if seen is not None:
            seen.append(command)
        return types.SimpleNamespace(returncode=code, stdout="", stderr="no")
    with tempfile.TemporaryDirectory() as tmp:
        return w.verify(TOOL, publishers, fetch, fetch_file, run, Path(tmp))


class VerifyWheelsTest(unittest.TestCase):

    def test_a_listed_package_is_verified_against_its_repository(self):
        seen = []
        self.assertEqual(([], 1, 0), verify({"demo-pkg": REPOSITORY}, answers(ATTESTED), seen=seen))
        self.assertEqual(REPOSITORY, seen[0][seen[0].index("--repository") + 1])

    def test_a_package_without_attestation_is_compared_with_pypi(self):
        self.assertEqual(([], 0, 1), verify({}, answers(None)))
        self.assertTrue(verify({}, answers(None, "0" * 64))[0])

    def test_what_does_not_hold_is_an_error(self):
        self.assertTrue(verify({"demo-pkg": REPOSITORY}, answers(ATTESTED), code=1)[0])
        self.assertTrue(verify({"demo-pkg": REPOSITORY}, answers(None))[0])
        self.assertTrue(verify({}, answers(ATTESTED))[0])

        def fail(url):
            raise OSError("503")
        self.assertTrue(verify({}, fail)[0])

    def test_the_proposal_lists_what_is_attested(self):
        self.assertEqual(({"demo-pkg": REPOSITORY}, {}), w.propose({"tool": [TOOL]}, answers(ATTESTED)))

    def test_a_version_named_as_unattested_is_compared_with_pypi(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(([], 0, 1), w.verify(TOOL, {"demo-pkg": REPOSITORY}, answers(None), fetch_file, None, Path(tmp), {"demo-pkg": ["1.0"]}))


if __name__ == "__main__":
    unittest.main()
