#!/usr/bin/env python3
"""
Makes the [[tool.version]] block of a tool that is a Python package, for security-catalog/catalog.toml.

A tool like Semgrep is not one binary: it is a Python package with about 70 dependencies. The catalog of Nabu Secure has no script and installs nothing with pip,
so every part is a pinned artifact: a distribution of Python (python-build-standalone, the main artifact of a platform) and a wheel for every package
(kind = "wheel"; a wheel is a zip that Nabu unpacks into the site-packages of that Python). This script finds the parts and prints the block, with the
URL, the SHA-256 and the size of every part from the index that publishes them (PyPI, and GitHub for the Python). Nothing is downloaded but metadata.

    python security-catalog/tools/python_bundle.py --package semgrep --version 1.190.0 --python 3.13 \
        --platforms linux-x86_64,linux-aarch64,macos-aarch64,windows-x86_64 --cache <directory> > block.toml

It needs the package `packaging` (pip install packaging). The result is NOT trusted by being printed: it is a proposal that a person reads (the diff of the catalog
shows every URL and hash) before it is signed with the release. Run it again for a new version of the package, and check the diff.
"""
import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

try:
    from packaging.requirements import Requirement
    from packaging.specifiers import SpecifierSet
    from packaging.utils import canonicalize_name, parse_wheel_filename
    from packaging.version import Version
except ImportError:
    sys.exit("python_bundle.py needs the package 'packaging' (pip install packaging)")

PYPI = "https://pypi.org/pypi/%s/json"
PBS_API = "https://api.github.com/repos/astral-sh/python-build-standalone/releases/%s"

# What a platform of the catalog means for a wheel, a marker and the Python of python-build-standalone.
PLATFORMS = {
    "linux-x86_64": {"wheel": ("manylinux", "x86_64"), "glibc": (2, 34), "triple": "x86_64-unknown-linux-gnu",
                     "env": {"sys_platform": "linux", "platform_system": "Linux", "os_name": "posix", "platform_machine": "x86_64"},
                     "python": "python/bin/python{major}.{minor}", "site": "python/lib/python{major}.{minor}/site-packages"},
    "linux-aarch64": {"wheel": ("manylinux", "aarch64"), "glibc": (2, 34), "triple": "aarch64-unknown-linux-gnu",
                      "env": {"sys_platform": "linux", "platform_system": "Linux", "os_name": "posix", "platform_machine": "aarch64"},
                      "python": "python/bin/python{major}.{minor}", "site": "python/lib/python{major}.{minor}/site-packages"},
    "macos-aarch64": {"wheel": ("macosx", "arm64"), "macos": (14, 0), "triple": "aarch64-apple-darwin",
                      "env": {"sys_platform": "darwin", "platform_system": "Darwin", "os_name": "posix", "platform_machine": "arm64"},
                      "python": "python/bin/python{major}.{minor}", "site": "python/lib/python{major}.{minor}/site-packages"},
    "windows-x86_64": {"wheel": ("win", "amd64"), "triple": "x86_64-pc-windows-msvc",
                       "env": {"sys_platform": "win32", "platform_system": "Windows", "os_name": "nt", "platform_machine": "AMD64"},
                       "python": "python/python.exe", "site": "python/Lib/site-packages"},
}


class Index:
    """The JSON of PyPI and GitHub, kept in a directory so that a second run does not ask again (PyPI answers 429 to a busy client)."""

    def __init__(self, cache):
        self.cache = Path(cache) if cache else None
        if self.cache:
            self.cache.mkdir(parents=True, exist_ok=True)

    def get(self, url):
        path = self.cache / re.sub(r"[^A-Za-z0-9._-]", "_", url) if self.cache else None
        if path and path.exists():
            return json.loads(path.read_text(encoding="utf-8"))
        for attempt in range(6):
            try:
                request = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "nabu-python-bundle"})
                with urllib.request.urlopen(request, timeout=60) as response:
                    text = response.read().decode("utf-8")
                if path:
                    path.write_text(text, encoding="utf-8")
                return json.loads(text)
            except urllib.error.HTTPError as e:
                if e.code in (429, 502, 503) and attempt < 5:
                    time.sleep(2 ** attempt * 2)
                    continue
                raise SystemExit("%s: HTTP %d" % (url, e.code))
        raise SystemExit("%s: no answer" % url)

    def package(self, name, version=None):
        return self.get((PYPI % (name + "/" + version)) if version else (PYPI % name))


def wheel_fits(filename, python, platform):
    """Whether a wheel runs on this Python (a (3, 13) tuple) and platform of the catalog; returns a rank (a tuple, lower is better: a wheel for any platform first) or None."""
    try:
        _, _, _, tags = parse_wheel_filename(filename)
    except Exception:
        return None
    cp = "cp%d%d" % python
    best = None
    kind, arch = PLATFORMS[platform]["wheel"]
    for tag in tags:
        interpreter, abi, plat = tag.interpreter, tag.abi, tag.platform
        if plat == "any":
            fits_plat, plat_rank = True, 0
        else:
            fits_plat, plat_rank = plat_fits(plat, kind, arch, platform)
        if not fits_plat:
            continue
        if abi == "none" and (interpreter in ("py3", cp) or (interpreter.startswith("py3") and interpreter[3:].isdigit() and int(interpreter[3:]) <= python[1])):
            rank = 0 if plat == "any" else 1
        elif abi == cp and interpreter == cp:
            rank = 1
        elif abi == "abi3" and interpreter.startswith("cp3") and interpreter[3:].isdigit() and int(interpreter[3:]) <= python[1]:
            rank = 2
        else:
            continue
        rank = (rank, plat_rank)
        best = rank if best is None else min(best, rank)
    return best


def plat_fits(plat, kind, arch, platform):
    if kind == "manylinux":
        m = re.fullmatch(r"manylinux_(\d+)_(\d+)_" + re.escape(arch), plat)
        if m:
            glibc = (int(m.group(1)), int(m.group(2)))
            return (glibc <= PLATFORMS[platform]["glibc"], -(glibc[0] * 100 + glibc[1]))
        legacy = {"manylinux1": (2, 5), "manylinux2010": (2, 12), "manylinux2014": (2, 17)}
        for name, glibc in legacy.items():
            if plat == "%s_%s" % (name, arch):
                return (True, -(glibc[0] * 100 + glibc[1]))
        return (False, 0)
    if kind == "macosx":
        m = re.fullmatch(r"macosx_(\d+)_(\d+)_(\w+)", plat)
        if not m:
            return (False, 0)
        version = (int(m.group(1)), int(m.group(2)))
        machine = m.group(3)
        if version > PLATFORMS[platform]["macos"] or machine not in (arch, "universal2"):
            return (False, 0)
        return (True, (0 if machine == arch else 1) * 10000 - (version[0] * 100 + version[1]))
    if kind == "win":
        return (plat == "%s_%s" % (kind, arch), 0)
    return (False, 0)


def environment(platform, python, extra=""):
    env = dict(PLATFORMS[platform]["env"])
    env.update({"python_version": "%d.%d" % python, "python_full_version": "%d.%d.0" % python, "implementation_name": "cpython",
                "platform_python_implementation": "CPython", "implementation_version": "%d.%d.0" % python, "extra": extra})
    return env


def releases(index, name, specifier, python, platform, ceiling=None):
    """The versions of a package that satisfy the specifier and have a wheel that fits, the highest first, each with its best wheel.
    {@code ceiling}: only versions below it (see resolve: a version that asks too much is given up)."""
    data = index.package(name)
    out = []
    for text, files in data["releases"].items():
        try:
            version = Version(text)
        except Exception:
            continue
        if not files or not specifier.contains(version, prereleases=mentions_prerelease(specifier)):
            continue
        if ceiling is not None and version >= ceiling:
            continue
        candidates = []
        for f in files:
            if f.get("yanked") or f["packagetype"] != "bdist_wheel":
                continue
            rank = wheel_fits(f["filename"], python, platform)
            if rank is not None:
                candidates.append((rank, f["filename"], f))
        if candidates:
            out.append((version, min(candidates, key=lambda c: (c[0], c[1]))[2]))
    out.sort(key=lambda r: r[0], reverse=True)
    return out


def mentions_prerelease(specifier):
    return any(Version(s.version).is_prerelease for s in specifier if re.fullmatch(r"[\w.]+", s.version))


def requirements(index, chosen, root, version, python, platform):
    """What the packages that are chosen ask for: ({name: merged SpecifierSet}, {name: [(requirer, SpecifierSet)]})."""
    constraints = {root: SpecifierSet("==" + version)}
    extras = {root: set()}
    asked = {}
    for _ in range(len(chosen) + 2):
        grown = False
        asked = {}
        for name in sorted(chosen):
            meta = index.package(name, str(chosen[name][0]))
            for text in meta["info"].get("requires_dist") or []:
                requirement = Requirement(text)
                wanted = extras.get(name, set()) | {""}
                if requirement.marker and not any(requirement.marker.evaluate(environment(platform, python, e)) for e in wanted):
                    continue
                dep = canonicalize_name(requirement.name)
                asked.setdefault(dep, []).append((name, requirement.specifier))
                merged = constraints.get(dep, SpecifierSet()) & requirement.specifier
                if dep not in constraints or str(merged) != str(constraints[dep]):
                    constraints[dep] = merged
                    grown = True
                if not requirement.extras <= extras.get(dep, set()):
                    extras[dep] = extras.get(dep, set()) | requirement.extras
                    grown = True
        if not grown:
            break
    return constraints, asked


def resolve(index, package, version, python, platform):
    """
    The wheels of the package and everything it needs on this platform: {name: (version, file)}. Every package gets the newest version that what the others ask
    allows. If nothing fits a package, the package that asks too much is given up: the newest version of it goes, and the next older one is tried (this is what makes
    the OpenTelemetry instrumentation packages settle: the newest one wants an API that Semgrep does not allow). There is no more backtracking than that.
    """
    root = canonicalize_name(package)
    chosen = {}
    ceilings = {}
    seen = []
    for _ in range(300):
        constraints, asked = requirements(index, chosen, root, version, python, platform)
        picked = {}
        failure = None
        for name in sorted(constraints):
            options = releases(index, name, constraints[name], python, platform, ceilings.get(name))
            if not options:
                failure = name
                break
            picked[name] = options[0]
        if failure is not None:
            # the packages whose requirement cannot go with that of another: of these the one with the most older versions that still fit what is asked of it is given up,
            # because the packages that are tied to few versions (an exact pin of a package that Semgrep pins itself) are the ones that cannot move
            asking = [(r, spec) for r, spec in asked.get(failure, []) if r != root and r in chosen]
            conflicting = []
            for requirer, specifier in asking:
                for other, other_specifier in asked.get(failure, []):
                    if other != requirer and not releases(index, failure, specifier & other_specifier, python, platform, ceilings.get(failure)):
                        conflicting.append(requirer)
                        break
            culprit = None
            best = -1
            for requirer in sorted(set(conflicting)):
                older = len(releases(index, requirer, constraints.get(requirer, SpecifierSet()), python, platform, chosen[requirer][0]))
                if older > best:
                    culprit, best = requirer, older
            if culprit is None or culprit not in chosen:
                raise SystemExit("no version of %s fits %s with a wheel for %s and Python %d.%d" % (failure, constraints.get(failure), platform, *python))
            ceilings[culprit] = chosen[culprit][0]
            chosen = {n: v for n, v in chosen.items() if n != culprit}
            continue
        state = {n: v[0] for n, v in picked.items()}
        if state == {n: v[0] for n, v in chosen.items()}:
            return chosen
        if state in seen:
            raise SystemExit("the requirements go round in a circle: this script does not backtrack further, so pin the package by hand")
        seen.append(state)
        chosen = picked
    raise SystemExit("the requirements do not settle after 300 rounds")


def python_distribution(index, python, tag, platform):
    release = index.get(PBS_API % ("latest" if tag is None else "tags/" + tag))
    triple = PLATFORMS[platform]["triple"]
    pattern = re.compile(r"cpython-(%d\.%d\.\d+)\+%s-%s-install_only\.tar\.gz" % (python[0], python[1], re.escape(release["tag_name"]), re.escape(triple)))
    for asset in release["assets"]:
        if pattern.fullmatch(asset["name"]):
            digest = asset.get("digest") or ""
            if not digest.startswith("sha256:"):
                raise SystemExit("%s has no sha256 in the release metadata of GitHub" % asset["name"])
            return release["tag_name"], asset["name"], asset["browser_download_url"], digest[len("sha256:"):], asset["size"], pattern.fullmatch(asset["name"]).group(1)
    raise SystemExit("python-build-standalone %s has no %s for Python %d.%d" % (release["tag_name"], triple, *python))


def quote(text):
    return '"' + text.replace("\\", "\\\\").replace('"', '\\"') + '"'


def block(index, package, version, python, pbs_tag, platforms):
    lines = []
    wheels = {}   # filename -> (platform of the catalog or "any", file)
    out = []
    tag_used = None
    python_patch = None
    for platform in platforms:
        tag_used, name, url, sha, size, patch = python_distribution(index, python, pbs_tag, platform)
        pbs_tag = tag_used
        python_patch = patch
        info = PLATFORMS[platform]
        executable = info["python"].format(major=python[0], minor=python[1])
        out.append((platform, ["[[tool.version.artifact]]", "platform = " + quote(platform), "url = " + quote(url), "sha256 = " + quote(sha), "size = %d" % size,
                               'kind = "tar.gz"', "executable = " + quote(executable), "skip-links = true"]))
        site = info["site"].format(major=python[0], minor=python[1])
        for name_, (v, f) in sorted(resolve(index, package, version, python, platform).items()):
            plat = "any" if f["filename"].endswith("-none-any.whl") else platform
            key = f["filename"]
            if key in wheels and wheels[key][0] != plat:
                wheels[key] = ("any", f, site)
            else:
                wheels[key] = (plat, f, site)
    lines.append("# %s %s for Python %s (python-build-standalone %s). Made by security-catalog/tools/python_bundle.py: check this diff, every URL and hash is in it." % (package, version, python_patch, tag_used))
    lines.append("[[tool.version]]")
    lines.append("version = " + quote(version))
    for platform, artifact in out:
        lines.append("")
        lines.extend(artifact)
    for key in sorted(wheels, key=lambda k: (wheels[k][0] != "any", wheels[k][0], k)):
        plat, f, site = wheels[key]
        lines.extend(["", "[[tool.version.artifact]]", "platform = " + quote(plat), "url = " + quote(f["url"]), "sha256 = " + quote(f["digests"]["sha256"]),
                      "size = %d" % f["size"], 'kind = "wheel"', "into = " + quote(site)])
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--package", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--python", default="3.13", help="the Python of the bundle (default 3.13)")
    parser.add_argument("--pbs-tag", help="a release of python-build-standalone (default: the latest)")
    parser.add_argument("--platforms", default=",".join(PLATFORMS))
    parser.add_argument("--cache", help="a directory where the answers of PyPI and GitHub are kept")
    args = parser.parse_args()
    major, minor = args.python.split(".")
    platforms = args.platforms.split(",")
    for p in platforms:
        if p not in PLATFORMS:
            sys.exit("unknown platform %s (known: %s)" % (p, ", ".join(PLATFORMS)))
    sys.stdout.write(block(Index(args.cache), canonicalize_name(args.package), args.version, (int(major), int(minor)), args.pbs_tag, platforms))


if __name__ == "__main__":
    main()
