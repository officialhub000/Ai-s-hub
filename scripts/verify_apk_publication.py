#!/usr/bin/env python3
"""Protect existing APK release assets from different same-named content.

``plan`` writes a publication decision to GITHUB_OUTPUT. ``verify`` checks the
published assets against the locally built files. Asset names and hashes are
safe metadata; credentials and response bodies are never printed.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys


class PublicationError(RuntimeError):
    pass


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def local_assets(directory: Path) -> dict[str, dict]:
    files = sorted(directory.glob("*.apk"), key=lambda path: path.name)
    if not files:
        raise PublicationError(f"No APK files found in {directory}")
    result = {}
    for path in files:
        result[path.name] = {"size": path.stat().st_size, "sha256": sha256(path)}
    return result


def existing_release(repository: str, tag: str) -> dict | None:
    result = subprocess.run(
        ["gh", "api", f"repos/{repository}/releases/tags/{tag}"],
        text=True,
        capture_output=True,
    )
    if result.returncode:
        error = result.stderr.lower()
        if "http 404" in error or "not found" in error:
            return None
        raise PublicationError("Could not inspect the existing release; publication is blocked")
    try:
        value = json.loads(result.stdout)
    except json.JSONDecodeError as error:
        raise PublicationError("Existing release metadata was invalid") from error
    if not isinstance(value, dict):
        raise PublicationError("Existing release metadata was invalid")
    return value


def emit(name: str, value: str) -> None:
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with Path(output).open("a", encoding="utf-8") as handle:
            handle.write(f"{name}={value}\n")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("plan", "verify"))
    parser.add_argument("--dist", type=Path, required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY"))
    args = parser.parse_args()
    if not args.repository:
        parser.error("--repository or GITHUB_REPOSITORY is required")
    try:
        local = local_assets(args.dist)
        release = existing_release(args.repository, args.tag)
        existing = {} if release is None else {
            asset.get("name"): asset for asset in release.get("assets", [])
        }
        conflicts = []
        identical = 0
        for name, metadata in local.items():
            old = existing.get(name)
            if old is None:
                continue
            expected = f"sha256:{metadata['sha256']}"
            old_digest = old.get("digest")
            old_digest = old_digest.lower() if isinstance(old_digest, str) else None
            if old.get("size") == metadata["size"] and old_digest == expected:
                identical += 1
            else:
                conflicts.append(name)

        if args.mode == "plan":
            if release is not None and conflicts:
                action = "blocked"
                emit("action", action)
                emit("conflict_count", str(len(conflicts)))
                print(f"::warning title=APK publication::Existing release has different same-named APK content; publication blocked ({len(conflicts)} asset(s)). Built artifacts remain available.")
            elif release is not None and identical == len(local):
                action = "skip_existing"
                emit("action", action)
                print("All six built APKs already match the release; no publication needed.")
            else:
                action = "publish"
                emit("action", action)
                print("APK publication safety check passed.")
            return 0

        missing = [name for name in local if name not in existing]
        if missing or conflicts:
            raise PublicationError(
                f"Published APK verification failed: {len(missing)} missing and {len(conflicts)} mismatched asset(s)"
            )
        print(f"Verified {len(local)} published APKs against local sizes and SHA-256 digests.")
        return 0
    except (OSError, PublicationError, KeyError, TypeError, ValueError) as error:
        if args.mode == "plan":
            emit("action", "blocked")
            emit("conflict_count", "0")
            print(f"::warning title=APK publication::{error}; publication blocked. Built artifacts remain available.")
            return 0
        print(f"APK publication verification failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
