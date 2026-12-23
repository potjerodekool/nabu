"""Tests of verify_cosign.py with checksums that are written here: nothing is downloaded and cosign is not run. Run: python -I security-catalog/tools/test_verify_cosign.py"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_cosign as v  # noqa: E402

H1, H2 = "a" * 64, "b" * 64
BASE = f"https://github.com/{v.REPO}/releases/download/v0.77.0/"


def catalog(name, sha, base=BASE):
    return {"tool": [{"id": "trivy", "version": [{"artifact": [{"url": base + name, "sha256": sha}]}]}]}


class CosignTest(unittest.TestCase):
    def test_the_identity_is_the_release_workflow_at_exactly_this_tag(self):
        self.assertEqual("https://github.com/aquasecurity/trivy/.github/workflows/reusable-release.yaml@refs/tags/v0.77.0", v.WORKFLOW.format(tag="v0.77.0"))

    def test_the_catalog_is_compared_with_the_signed_checksums(self):
        self.assertEqual([], v.compare(catalog("x.zip", H1), {"x.zip": H1}, "v0.77.0"))
        self.assertEqual(1, len(v.compare(catalog("x.zip", H2), {"x.zip": H1}, "v0.77.0")))
        self.assertEqual(1, len(v.compare(catalog("y.zip", H1), {"x.zip": H1}, "v0.77.0")), "a file that is not signed")
        self.assertEqual(1, len(v.compare(catalog("x.zip", H1), {"x.zip": H1}, "v0.78.0")), "no artifact of this tag")
        self.assertEqual(1, len(v.compare(catalog("x.zip", H1, base="https://github.com/other/trivy/releases/download/v0.77.0/"), {"x.zip": H1}, "v0.77.0")))


if __name__ == "__main__":
    unittest.main()
