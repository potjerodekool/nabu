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
import urllib.error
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

    def bundle(self, publishers, attested=(), pypi_sha=SHA, sha=SHA, code=0, commands=None):
        wheel = "https://files.pythonhosted.org/packages/x/Typing_Extensions-1.0-py3-none-any.whl"
        tool = {"id": "t", "provenance": {"method": "pypi-attestation", "signer": SIGNER, "publishers": publishers},
                "version": [{"version": "1", "artifact": [{"platform": "any", "url": wheel, "sha256": sha, "kind": "wheel"}]}]}

        def fetch(url, target):
            if url.endswith("/provenance"):
                if "typing-extensions" not in attested:
                    raise urllib.error.HTTPError(url, 404, "no", None, None)
                target.write_text("{}")
                return ""
            if url.endswith("/json"):
                target.write_text('{"urls": [{"filename": "Typing_Extensions-1.0-py3-none-any.whl", "digests": {"sha256": "%s"}}]}' % pypi_sha)
                return ""
            return fetch_file(url, target)
        return v.verify({"tool": [tool]}, None, fetch, gh(code, commands))[0]

    def test_a_wheel_with_a_publisher_is_verified_against_it(self):
        seen = []
        repo = "https://github.com/python/typing_extensions"
        self.assertEqual([], self.bundle({"typing-extensions": repo}, attested=("typing-extensions",), commands=seen))
        self.assertEqual(["pypi-attestations", "verify", "pypi", "--repository", repo], seen[0][:5])
        seen.clear()
        self.assertEqual([], self.bundle({"typing-extensions": "a@b.example"}, attested=("typing-extensions",), commands=seen))
        self.assertEqual("--gcp-service-account", seen[0][3])

    def test_a_wheel_without_attestation_has_the_hash_of_pypi(self):
        self.assertEqual([], self.bundle({}))
        self.assertTrue(self.bundle({}, pypi_sha="0" * 64))

    def test_what_is_wrong_with_a_wheel(self):
        repo = {"typing-extensions": "https://github.com/o/r"}
        self.assertTrue(self.bundle(repo), "declared, but PyPI has none")
        self.assertTrue(self.bundle({}, attested=("typing-extensions",)), "attested, but not declared")
        self.assertTrue(self.bundle(repo, attested=("typing-extensions",), code=1), "does not verify")
        self.assertTrue(self.bundle(repo, attested=("typing-extensions",), sha="0" * 64), "other bytes")
        self.assertTrue(self.bundle({"other": "https://github.com/o/r"}), "publisher without a wheel")

    def test_a_maven_add_on_is_compared_with_the_catalog_and_the_sha1_of_central(self):
        url = v.MAVEN_CENTRAL + "g/a/1/a-1.jar"
        sha, sha1 = hashlib.sha256(b"jar").hexdigest(), hashlib.sha1(b"jar").hexdigest()

        def get(_, target):
            target.write_bytes(b"jar")
            return sha

        with tempfile.TemporaryDirectory() as tmp:
            good = {"url": url, "sha256": sha}
            self.assertEqual([], v.verify_maven_add_on(good, Path(tmp), lambda u: sha1 + "\n", get))
            self.assertIn("SHA-1", v.verify_maven_add_on(good, Path(tmp), lambda u: "0" * 40, get)[0])
            self.assertIn("pins", v.verify_maven_add_on({"url": url, "sha256": "0" * 64}, Path(tmp), lambda u: sha1, get)[0])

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
                self.assertIn(declared["method"], ("checksums", "digest", "github-attestation", "slsa", "pgp", "pypi-attestation"), tool["id"])


if __name__ == "__main__":
    unittest.main()
