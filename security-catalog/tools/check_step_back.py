#!/usr/bin/env python3
"""Refuses a catalog that checks a tool less than the catalog it replaces (docs/tool-provenance-design.md, proposal 4).

    check_step_back.py <previous catalog> [<catalog> [--exceptions <list>] [--previous-exceptions <list>]]

A tool of both catalogs may not declare a weaker method in [tool.provenance] than before (slsa, github-attestation and pgp are signed; then
checksums, then digest, then nothing), and a signed tool may not get another signer. A step back is accepted by a line that is added to
provenance-exceptions.txt, so that a reviewer sees it:

    <tool> <new method or none> <new signer or -> <reason>

A line that the previous list already had accepts nothing: it was for an earlier step. A tool that is new or gone is not compared.
Exit code 0 if there is no step back that is not accepted.
"""
import argparse
import sys
import tomllib
from pathlib import Path

RANK = {"slsa": 3, "github-attestation": 3, "pgp": 3, "checksums": 2, "digest": 1, "none": 0}
SIGNED = 3


def declarations(catalog: dict) -> dict:
    """tool id -> (method, signer or '-')."""
    found = {}
    for tool in catalog.get("tool", []):
        declared = tool.get("provenance") or {}
        found[tool.get("id")] = (declared.get("method") or "none", declared.get("signer") or "-")
    return found


def exceptions(text: str) -> set:
    found = set()
    for number, line in enumerate(text.splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 3)
        if len(parts) < 4 or parts[1] not in RANK:
            raise ValueError(f"line {number} of the exceptions is not '<tool> <method> <signer or -> <reason>': {line}")
        found.add((parts[0], parts[1], parts[2]))
    return found


def check(previous: dict, catalog: dict, accepted: set) -> list:
    before, after = declarations(previous), declarations(catalog)
    problems = []
    for name, (method, signer) in after.items():
        if name not in before:
            continue
        old_method, old_signer = before[name]
        if method not in RANK:
            problems.append(f"{name}: unknown method {method}")
            continue
        old_rank = RANK.get(old_method, 0)
        if RANK[method] < old_rank:
            what = f"the method goes from {old_method} to {method}"
        elif old_rank == SIGNED and signer != old_signer:
            what = f"the signer goes from {old_signer} to {signer}"
        else:
            continue
        if (name, method, signer) not in accepted:
            problems.append(f"{name}: {what}. To accept this, add to provenance-exceptions.txt: {name} {method} {signer} <reason>")
    return problems


def read(path) -> str:
    return Path(path).read_text(encoding="utf-8") if path and Path(path).is_file() else ""


def main(arguments=None) -> int:
    here = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description="Refuses a catalog that checks a tool less than the one it replaces.")
    parser.add_argument("previous", type=Path)
    parser.add_argument("catalog", type=Path, nargs="?", default=here / "catalog.toml")
    parser.add_argument("--exceptions", type=Path, default=here / "provenance-exceptions.txt")
    parser.add_argument("--previous-exceptions", type=Path, help="the list that belongs to the previous catalog; a missing file is an empty list")
    a = parser.parse_args(arguments)
    try:
        accepted = exceptions(read(a.exceptions)) - exceptions(read(a.previous_exceptions))
        problems = check(tomllib.loads(a.previous.read_text(encoding="utf-8")), tomllib.loads(a.catalog.read_text(encoding="utf-8")), accepted)
    except (OSError, ValueError) as e:
        print(e, file=sys.stderr)
        return 1
    for p in problems:
        print(p, file=sys.stderr)
    if not problems:
        print("no step back in the provenance of the tools")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
