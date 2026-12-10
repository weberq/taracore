#!/usr/bin/env python3
"""Verify, and optionally refresh, the digests in service/src/main/assets/catalog.json.

Every model in the catalogue is a multi-gigabyte binary that the service mmaps into
the engine process. The only thing standing between a user and a tampered or
truncated file is the pinned sha256, so these digests have to be real and they have
to stay right.

For a file stored in Hugging Face's LFS, the API's `lfs.oid` is that file's SHA-256.
This script reads it straight from the API for the exact file each `url` points at,
so nothing in the catalogue is ever typed by hand.

    scripts/refresh_catalog.py --check     # verify only; non-zero exit on any drift
    scripts/refresh_catalog.py             # rewrite size_bytes and sha256 in place

--check is the CI-shaped mode. A mismatch there is worth looking at rather than
re-pinning blindly: upstream replacing a released GGUF in place is exactly the event
a pinned digest exists to catch.
"""
from __future__ import annotations

import argparse
import json
import pathlib
import re
import sys
import urllib.error
import urllib.request

CATALOG = (
    pathlib.Path(__file__).resolve().parent.parent
    / "service/src/main/assets/catalog.json"
)
RESOLVE = re.compile(r"https://huggingface\.co/([^/]+/[^/]+)/resolve/main/(.+)$")

_trees: dict[str, dict] = {}


def tree(repo: str) -> dict:
    if repo not in _trees:
        url = f"https://huggingface.co/api/models/{repo}/tree/main"
        with urllib.request.urlopen(url, timeout=60) as f:
            _trees[repo] = {e["path"]: e for e in json.load(f)}
    return _trees[repo]


def upstream(url: str) -> tuple[int, str]:
    """(size, sha256) for a Hugging Face resolve URL."""
    m = RESOLVE.match(url)
    if not m:
        raise ValueError("not a huggingface resolve URL")
    repo, path = m.group(1), m.group(2)
    entry = tree(repo).get(path)
    if entry is None:
        raise ValueError(f"{path} is not in {repo}")
    lfs = entry.get("lfs")
    if not lfs:
        # Small files are stored inline and have no LFS digest. No GGUF worth
        # shipping is that small, so this means the URL points at the wrong thing.
        raise ValueError(f"{path} has no LFS record; is it really a GGUF?")
    return lfs["size"], lfs["oid"]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--check", action="store_true",
                    help="verify without writing; non-zero exit on drift")
    args = ap.parse_args()

    catalog = json.loads(CATALOG.read_text())
    drift: list[str] = []
    errors: list[str] = []
    changed = 0

    for model in catalog["models"]:
        mid, url = model["id"], model["url"]
        if not url:
            continue  # side-loaded rows carry no URL
        try:
            size, digest = upstream(url)
        except (urllib.error.URLError, ValueError) as e:
            errors.append(f"{mid}: {e}")
            continue

        if model.get("sha256") and model["sha256"].lower() != digest.lower():
            drift.append(
                f"{mid}: digest changed upstream\n"
                f"    pinned   {model['sha256']}\n"
                f"    upstream {digest}"
            )
        elif not model.get("sha256"):
            drift.append(f"{mid}: no digest pinned (upstream {digest})")
        if model.get("size_bytes") != size:
            drift.append(f"{mid}: size {model.get('size_bytes')} -> {size}")

        if not args.check:
            if model.get("sha256") != digest or model.get("size_bytes") != size:
                changed += 1
            model["size_bytes"], model["sha256"] = size, digest

    total = len(catalog["models"])
    unpinned = [m["id"] for m in catalog["models"] if m["url"] and not m["sha256"]]

    if args.check:
        print(f"checked {total} models")
        for d in drift:
            print(f"DRIFT  {d}")
        for e in errors:
            print(f"ERROR  {e}")
        if unpinned:
            print(f"UNPINNED {len(unpinned)}: {unpinned}")
        ok = not drift and not errors and not unpinned
        print("catalogue matches upstream" if ok else "catalogue needs attention")
        return 0 if ok else 1

    CATALOG.write_text(json.dumps(catalog, indent=2, ensure_ascii=False) + "\n")
    print(f"updated {changed} of {total} models in {CATALOG.name}")
    for e in errors:
        print(f"ERROR  {e}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
