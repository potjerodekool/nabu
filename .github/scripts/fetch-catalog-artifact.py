#!/usr/bin/env python3
"""Downloads the artifact of a tool of security-catalog/catalog.toml for the platform that this is, and checks it against the hash and the size of the catalog.

    fetch-catalog-artifact.py <tool id> <version> <target directory>

Prints the path of the file. Only https, and only the address that the catalog gives; a download whose SHA-256 or size is not the catalog's is deleted and is an error,
so that the tests of the real tools run with the bytes that the catalog names and nothing else. The catalog is data: nothing in it is run.
"""
import hashlib
import platform
import sys
import tomllib
import urllib.parse
import urllib.request
from pathlib import Path


def current_platform() -> str:
    system = platform.system().lower()
    name = "windows" if system.startswith(("win", "cygwin", "msys")) else "macos" if system == "darwin" else "linux"
    machine = platform.machine().lower()
    cpu = "x86_64" if machine in ("amd64", "x86_64") else "aarch64" if machine in ("arm64", "aarch64") else machine
    return f"{name}-{cpu}"


def main() -> int:
    if len(sys.argv) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    tool_id, version, target = sys.argv[1], sys.argv[2], Path(sys.argv[3])
    catalog = tomllib.loads((Path(__file__).resolve().parents[2] / "security-catalog" / "catalog.toml").read_text(encoding="utf-8"))
    wanted = current_platform()
    for tool in catalog.get("tool", []):
        if tool.get("id") != tool_id:
            continue
        for v in tool.get("version", []):
            if v.get("version") != version:
                continue
            for artifact in v.get("artifact", []):
                if artifact.get("platform") != wanted:
                    continue
                url = artifact["url"]
                if urllib.parse.urlparse(url).scheme != "https":
                    print(f"{url} is not https", file=sys.stderr)
                    return 1
                target.mkdir(parents=True, exist_ok=True)
                file = target / Path(urllib.parse.urlparse(url).path).name
                digest = hashlib.sha256()
                size = 0
                with urllib.request.urlopen(url, timeout=120) as response, open(file, "wb") as out:
                    while chunk := response.read(65536):
                        digest.update(chunk)
                        size += len(chunk)
                        out.write(chunk)
                if digest.hexdigest() != artifact["sha256"] or size != artifact["size"]:
                    file.unlink()
                    print(f"{url}: sha256 {digest.hexdigest()} and {size} bytes are not the {artifact['sha256']} and {artifact['size']} bytes of the catalog", file=sys.stderr)
                    return 1
                print(file)
                return 0
    print(f"the catalog has no {tool_id} {version} for {wanted}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
