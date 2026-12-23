"""Tests of check_provenance.py with checksums files that are written here: nothing is downloaded. Run: python -I security-catalog/tools/test_check_provenance.py"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_provenance as c  # noqa: E402

H1, H2 = "a" * 64, "b" * 64
BASE = "https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/"


def catalog(*artifacts):
    return {"tool": [{"id": "gitleaks", "version": [{"version": "8.30.1", "artifact": list(artifacts)}]}]}


def art(name, sha, base=BASE):
    return {"platform": "linux-x86_64", "url": base + name, "sha256": sha}


class ProvenanceTest(unittest.TestCase):
    def test_parse(self):
        self.assertEqual({"a.zip": H1, "b.zip": H2}, c.parse_checksums(f"{H1}  a.zip\n{H2} *b.zip\nnot a line\n{'z' * 64}  c.zip\n"))

    def test_the_checksums_file_of_a_release(self):
        self.assertEqual((BASE + "gitleaks_8.30.1_checksums.txt", "x.tar.gz"), c.checksums_url(BASE + "x.tar.gz"))
        self.assertEqual("https://github.com/google/osv-scanner/releases/download/v2/osv-scanner_SHA256SUMS",
                         c.checksums_url("https://github.com/google/osv-scanner/releases/download/v2/osv-scanner_linux_amd64")[0])
        self.assertEqual(("https://github.com/astral-sh/python-build-standalone/releases/download/2026/SHA256SUMS", "cpython-3.13+2026.tar.gz"),
                         c.checksums_url("https://github.com/astral-sh/python-build-standalone/releases/download/2026/cpython-3.13%2B2026.tar.gz"))
        self.assertIsNone(c.checksums_url("https://files.pythonhosted.org/packages/x/y/z.whl"))
        self.assertIsNone(c.checksums_url("http://github.com/gitleaks/gitleaks/releases/download/v1/x"), "only https")
        self.assertIsNone(c.checksums_url("https://github.com/someone-else/gitleaks/releases/download/v1/x"), "a publisher that is not known")

    def test_matching_hashes_are_no_problem_and_a_different_one_is(self):
        sums = f"{H1}  x.tar.gz\n"
        self.assertEqual([], c.check(catalog(art("x.tar.gz", H1)), lambda url: sums))
        problems = c.check(catalog(art("x.tar.gz", H2)), lambda url: sums)
        self.assertEqual(1, len(problems))
        self.assertIn("publisher published " + H1, problems[0])

    def test_a_file_that_is_not_listed_and_a_file_that_cannot_be_read_are_problems(self):
        self.assertIn("is not in", c.check(catalog(art("y.tar.gz", H1)), lambda url: f"{H1}  x.tar.gz\n")[0])

        def broken(url):
            raise OSError("404")
        self.assertIn("cannot read", c.check(catalog(art("x.tar.gz", H1)), broken)[0])

    def test_one_checksums_file_is_read_once_and_other_publishers_are_skipped(self):
        calls = []

        def fetch(url):
            calls.append(url)
            return f"{H1}  x.tar.gz\n{H1}  z.tar.gz\n"
        wheel = {"platform": "any", "url": "https://files.pythonhosted.org/x.whl", "sha256": H2}
        self.assertEqual([], c.check(catalog(art("x.tar.gz", H1), art("z.tar.gz", H1), wheel), fetch))
        self.assertEqual(1, len(calls))

    def test_a_publisher_without_a_checksums_file_is_checked_against_the_digests_of_the_assets_of_github(self):
        base = "https://github.com/dependency-check/DependencyCheck/releases/download/v13.1.0/"
        self.assertEqual(("https://api.github.com/repos/dependency-check/DependencyCheck/releases/tags/v13.1.0", "dc.zip"), c.checksums_url(base + "dc.zip"))
        api = '{"assets": [{"name": "dc.zip", "digest": "sha256:' + H1.upper() + '"}, {"name": "dc.zip.asc", "digest": null}, {"name": "x", "digest": "sha1:abc"}]}'
        self.assertEqual({"dc.zip": H1}, c.parse_digests(api), "only a sha256 of 64 hexadecimal characters counts")
        cat = lambda sha: {"tool": [{"id": "dependency-check", "version": [{"version": "13.1.0", "artifact": [{"platform": "linux-x86_64", "url": base + "dc.zip", "sha256": sha}]}]}]}
        self.assertEqual([], c.check(cat(H1), lambda url: api))
        self.assertIn("publisher published " + H1, c.check(cat(H2), lambda url: api)[0])
        self.assertIn("is not in", c.check({"tool": [{"id": "d", "version": [{"version": "1", "artifact": [{"platform": "p", "url": base + "other.zip", "sha256": H1}]}]}]}, lambda url: api)[0])
        self.assertIn("cannot read", c.check(cat(H1), lambda url: "not json")[0], "an answer that is not JSON is not a pass")

    def test_the_real_catalog_is_read_and_its_release_artifacts_are_found(self):
        import tomllib
        path = Path(__file__).resolve().parents[1] / "catalog.toml"
        cat = tomllib.loads(path.read_text(encoding="utf-8"))
        found = [c.checksums_url(a["url"]) for t in cat["tool"] for v in t["version"] for a in v["artifact"]]
        self.assertGreaterEqual(len([f for f in found if f]), 12, "gitleaks 4, osv-scanner 4, python 4")


if __name__ == "__main__":
    unittest.main()
