#!/usr/bin/env python3
"""Tests of verify_provenance.py with answers of their own: nothing is downloaded and gh is not run."""
import hashlib
import shutil
import subprocess
import sys
import tempfile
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

    def test_pgp_status(self):
        fpr, other = "A" * 40, "B" * 40
        good = f"[GNUPG:] GOODSIG 1 x\n[GNUPG:] VALIDSIG {other} d t 0 4 0 1 10 00 {fpr}\n"
        self.assertTrue(v.signed_by(good, fpr))
        for status in ("", good.replace(fpr, other), good.replace("GOODSIG", "EXPKEYSIG"), good.replace("GOODSIG", "REVKEYSIG"),
                       good + "[GNUPG:] BADSIG 2 y\n", good + good.replace(fpr, other)):
            self.assertFalse(v.signed_by(status, fpr), status)

    @unittest.skipUnless(shutil.which("gpg"), "needs gpg")
    def test_pgp_with_gpg(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            gpg = ["gpg", "--batch", "--homedir", tmp, "--pinentry-mode", "loopback", "--passphrase", ""]

            def out(*arguments):
                return subprocess.run(gpg + list(arguments), capture_output=True, check=True).stdout

            try:
                out("--quick-generate-key", "test <test@example.invalid>", "ed25519", "sign", "never")
                fpr = next(line.split(":")[9] for line in out("--with-colons", "--list-keys").decode().splitlines() if line.startswith("fpr:"))
                key = out("--armor", "--export", fpr)
                (d / "a").write_bytes(BYTES)
                signature = out("--armor", "--detach-sign", "--output", "-", str(d / "a"))
            finally:
                subprocess.run(["gpgconf", "--homedir", tmp, "--kill", "all"], capture_output=True)

        def files(artifact, served_key=key):
            def fetch(url, target):
                data = served_key if url.startswith(v.KEYSERVER) else signature if url.endswith(".asc") else artifact
                target.write_bytes(data)
                return hashlib.sha256(data).hexdigest()
            return fetch

        self.assertEqual(([], ["t: pgp: verified"]), v.verify(catalog("pgp", fpr), None, files(BYTES), v.run))
        changed = b"another artifact"
        for case, fetch in ((catalog("pgp", fpr, sha=hashlib.sha256(changed).hexdigest()), files(changed)),
                            (catalog("pgp", "0" * 40), files(BYTES)), (catalog("pgp", fpr[-16:]), files(BYTES)),
                            (catalog("pgp", fpr), files(BYTES, b"no key"))):
            self.assertTrue(v.verify(case, None, fetch, v.run)[0], case)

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
                self.assertIn(declared["method"], ("checksums", "digest", "github-attestation", "slsa", "pgp"), tool["id"])


if __name__ == "__main__":
    unittest.main()
