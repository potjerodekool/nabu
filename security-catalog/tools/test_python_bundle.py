"""Offline tests of python_bundle.py: run them with  python -I -m unittest security-catalog/tools/test_python_bundle.py  (needs the package 'packaging')."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import python_bundle as pb  # noqa: E402

PY = (3, 13)


class FakeIndex:
    """PyPI and GitHub in a dictionary: package -> version -> (requires_dist, [filenames])."""

    def __init__(self, packages):
        self.packages = packages

    def package(self, name, version=None):
        versions = self.packages[name]
        if version:
            return {"info": {"requires_dist": versions[version][0]}}
        return {"releases": {v: [self.file(name, v, f) for f in versions[v][1]] for v in versions}}

    @staticmethod
    def file(name, version, filename):
        yanked = filename.startswith("YANKED-")
        filename = filename.replace("YANKED-", "")
        return {"filename": filename, "packagetype": "bdist_wheel", "yanked": yanked, "url": "https://files.example/" + filename,
                "digests": {"sha256": (filename.encode().hex() * 4)[:64]}, "size": len(filename)}

    def get(self, url):
        if "latest" in url or "tags/" in url:
            triple = "x86_64-unknown-linux-gnu"
            return {"tag_name": "20261215", "assets": [
                {"name": "cpython-3.13.18+20261215-%s-install_only.tar.gz" % triple, "browser_download_url": "https://gh.example/py.tgz", "digest": "sha256:" + "a" * 64, "size": 7},
                {"name": "cpython-3.13.18+20261215-%s-freethreaded-install_only.tar.gz" % triple, "browser_download_url": "https://gh.example/ft.tgz", "digest": "sha256:" + "b" * 64, "size": 8}]}
        raise AssertionError(url)


class WheelFitTest(unittest.TestCase):
    def test_pure_and_native_wheels(self):
        self.assertEqual((0, 0), pb.wheel_fits("attrs-1-py3-none-any.whl", PY, "linux-x86_64"))
        self.assertLess(pb.wheel_fits("attrs-1-py3-none-any.whl", PY, "macos-aarch64"), pb.wheel_fits("attrs-1-cp313-cp313-macosx_11_0_arm64.whl", PY, "macos-aarch64"),
                        "a wheel for every platform is better than one for this platform")
        self.assertIsNotNone(pb.wheel_fits("x-1-cp313-cp313-manylinux_2_17_x86_64.manylinux2014_x86_64.whl", PY, "linux-x86_64"))
        self.assertIsNone(pb.wheel_fits("x-1-cp312-cp312-manylinux_2_17_x86_64.whl", PY, "linux-x86_64"), "the ABI of another Python")
        self.assertIsNotNone(pb.wheel_fits("x-1-cp311-abi3-manylinux_2_17_x86_64.whl", PY, "linux-x86_64"), "abi3 of an older Python runs on a newer one")
        self.assertIsNone(pb.wheel_fits("x-1-cp314-abi3-manylinux_2_17_x86_64.whl", PY, "linux-x86_64"), "abi3 of a newer Python does not")
        self.assertIsNone(pb.wheel_fits("x-1-cp313-cp313-manylinux_2_17_aarch64.whl", PY, "linux-x86_64"))
        self.assertIsNone(pb.wheel_fits("x-1-cp313-cp313-manylinux_2_39_x86_64.whl", PY, "linux-x86_64"), "needs a newer glibc than the target")
        self.assertIsNone(pb.wheel_fits("x-1-cp313-cp313-musllinux_1_2_x86_64.whl", PY, "linux-x86_64"))
        self.assertIsNotNone(pb.wheel_fits("x-1-cp313-cp313-win_amd64.whl", PY, "windows-x86_64"))
        self.assertIsNotNone(pb.wheel_fits("x-1-cp313-cp313-macosx_11_0_arm64.whl", PY, "macos-aarch64"))
        self.assertIsNotNone(pb.wheel_fits("x-1-cp313-cp313-macosx_10_13_universal2.whl", PY, "macos-aarch64"))
        self.assertIsNone(pb.wheel_fits("x-1-cp313-cp313-macosx_15_0_arm64.whl", PY, "macos-aarch64"), "newer macOS than the target")

    def test_the_long_tag_of_semgrep_and_the_newest_glibc_that_fits_win(self):
        name = "semgrep-1-cp310.cp311.cp312.cp313.cp314.cp315.py310.py311.py312.py313.py314.py315-none-manylinux_2_34_x86_64.whl"
        self.assertIsNotNone(pb.wheel_fits(name, PY, "linux-x86_64"))
        self.assertLess(pb.wheel_fits("x-1-cp313-cp313-manylinux_2_28_x86_64.whl", PY, "linux-x86_64"),
                        pb.wheel_fits("x-1-cp313-cp313-manylinux_2_17_x86_64.whl", PY, "linux-x86_64"))


class ResolveTest(unittest.TestCase):
    def index(self):
        return FakeIndex({
            "app": {"1.0": (["lib>=1,<3", "tomli~=2.0", "winonly; sys_platform == 'win32'", "crypto-pkg[crypto]>=1"], ["app-1.0-cp313-none-manylinux_2_34_x86_64.whl", "app-1.0-cp313-none-win_amd64.whl"])},
            "lib": {"1.0": ([], ["lib-1.0-py3-none-any.whl"]), "2.0": (["helper"], ["lib-2.0-py3-none-any.whl"]), "3.0": ([], ["lib-3.0-py3-none-any.whl"]),
                    },
            "tomli": {"2.0": ([], ["tomli-2.0-py3-none-any.whl"]), "2.4": ([], ["YANKED-tomli-2.4-py3-none-any.whl"]), "2.3": ([], ["tomli-2.3-py3-none-any.whl"])},
            "helper": {"1.0": ([], ["helper-1.0-py3-none-any.whl"]), "1.1b1": ([], ["helper-1.1b1-py3-none-any.whl"])},
            "winonly": {"1.0": ([], ["winonly-1.0-cp313-cp313-win_amd64.whl"])},
            "crypto-pkg": {"1.0": (["cffi; extra == 'crypto'", "other; extra == 'dev'"], ["crypto_pkg-1.0-py3-none-any.whl"])},
            "cffi": {"1.0": ([], ["cffi-1.0-cp313-cp313-manylinux_2_17_x86_64.whl", "cffi-1.0-cp312-cp312-manylinux_2_17_x86_64.whl", "cffi-1.0-cp313-cp313-win_amd64.whl"])},
            "other": {"1.0": ([], ["other-1.0-py3-none-any.whl"])},
        })

    def test_the_newest_version_that_every_requirement_allows_is_chosen_and_markers_and_extras_count(self):
        linux = pb.resolve(self.index(), "app", "1.0", PY, "linux-x86_64")
        self.assertEqual({"app", "lib", "tomli", "helper", "crypto-pkg", "cffi"}, set(linux))
        self.assertEqual("2.0", str(linux["lib"][0]), "3.0 is outside lib<3")
        self.assertEqual("2.3", str(linux["tomli"][0]), "a yanked release is not chosen")
        self.assertEqual("1.0", str(linux["helper"][0]), "a pre-release is not chosen unless a specifier asks for it")
        self.assertEqual("cffi-1.0-cp313-cp313-manylinux_2_17_x86_64.whl", linux["cffi"][1]["filename"], "the wheel of this Python")
        self.assertNotIn("other", linux, "an extra that nobody asked for")
        windows = pb.resolve(self.index(), "app", "1.0", PY, "windows-x86_64")
        self.assertIn("winonly", windows)
        self.assertNotIn("winonly", linux)

    def test_a_package_without_a_wheel_for_the_platform_stops_the_script(self):
        with self.assertRaises(SystemExit) as stop:
            pb.resolve(self.index(), "app", "1.0", PY, "macos-aarch64")
        self.assertIn("no version of app", str(stop.exception))


class BlockTest(unittest.TestCase):
    def test_the_block_has_the_python_first_and_a_wheel_for_every_package(self):
        index = ResolveTest().index()
        text = pb.block(index, "app", "1.0", PY, None, ["linux-x86_64"])
        self.assertIn('[[tool.version]]\nversion = "1.0"', text)
        self.assertIn('url = "https://gh.example/py.tgz"', text)
        self.assertNotIn("ft.tgz", text, "not the free-threaded build")
        self.assertIn('executable = "python/bin/python3.13"', text)
        self.assertIn("skip-links = true", text)
        self.assertIn('site-packages = "python/lib/python3.13/site-packages"', text)
        self.assertIn('kind = "wheel"\ninto = "{site-packages}"', text)
        self.assertEqual(text.index('kind = "tar.gz"') < text.index('kind = "wheel"'), True)
        self.assertEqual(text.count('kind = "wheel"'), 6)
        self.assertIn('platform = "any"', text)
        self.assertIn('sha256 = "' + "a" * 64 + '"', text)


if __name__ == "__main__":
    unittest.main()
