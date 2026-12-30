#!/usr/bin/env python3
"""Tests of check_step_back.py."""
import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_step_back as c  # noqa: E402

A = "https://github.com/o/r/.github/workflows/a.yml"
B = "https://github.com/o/r/.github/workflows/b.yml"


def catalog(method=None, signer=None, name="t"):
    tool = {"id": name}
    if method:
        tool["provenance"] = {"method": method} | ({"signer": signer} if signer else {})
    return {"tool": [tool]}


class CheckStepBackTest(unittest.TestCase):

    def test_weaker_method_and_other_signer_are_refused(self):
        for before, after in ((catalog("slsa", A), catalog("checksums")), (catalog("checksums"), catalog("digest")),
                              (catalog("digest"), catalog()), (catalog("github-attestation", A), catalog("github-attestation", B)),
                              (catalog("slsa", A), catalog("magic"))):
            self.assertTrue(c.check(before, after, set()), (before, after))

    def test_same_or_stronger_passes(self):
        for before, after in ((catalog("slsa", A), catalog("slsa", A)), (catalog("checksums"), catalog("github-attestation", A)),
                              (catalog(), catalog("digest")), (catalog("slsa", A), catalog(name="other"))):
            self.assertEqual([], c.check(before, after, set()), (before, after))

    def test_an_exception_accepts_exactly_that_step(self):
        accepted = c.exceptions("# x\n\nt checksums - the publisher stopped signing\n")
        self.assertEqual([], c.check(catalog("slsa", A), catalog("checksums"), accepted))
        self.assertTrue(c.check(catalog("slsa", A), catalog("digest"), accepted))

    def test_a_publisher_may_not_go_or_change(self):
        def bundle(publisher=None, wheel="a_b"):
            declared = {"method": "pypi-attestation", "signer": A, "publishers": {"a-b": publisher} if publisher else {}}
            url = f"https://files.pythonhosted.org/packages/{wheel}-1-py3-none-any.whl"
            return {"tool": [{"id": "t", "provenance": declared, "version": [{"artifact": [{"url": url}]}]}]}

        for after in (bundle(), bundle(B)):
            self.assertTrue(c.check(bundle(A), after, set()), after)
        for after in (bundle(A), bundle(wheel="other")):
            self.assertEqual([], c.check(bundle(A), after, set()), after)
        self.assertEqual([], c.check(bundle(), bundle(A), set()))
        self.assertEqual([], c.check(bundle(A), bundle(), c.exceptions("t:a-b none - no longer signed")))

    def test_an_exception_needs_a_reason(self):
        for line in ("t checksums -", "t magic - reason"):
            with self.assertRaises(ValueError):
                c.exceptions(line)

    def test_only_a_new_line_counts(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / "old.toml").write_text('[[tool]]\nid = "t"\n[tool.provenance]\nmethod = "checksums"\n')
            (d / "new.toml").write_text('[[tool]]\nid = "t"\n')
            (d / "list").write_text("t none - gone\n")
            run = [str(d / "old.toml"), str(d / "new.toml"), "--exceptions", str(d / "list")]
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(0, c.main(run))
                self.assertEqual(1, c.main(run + ["--previous-exceptions", str(d / "list")]))


if __name__ == "__main__":
    unittest.main()
