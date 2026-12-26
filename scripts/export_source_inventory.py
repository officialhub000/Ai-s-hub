#!/usr/bin/env python3
"""Export public source refs and release-asset metadata without downloading assets.

The output deliberately contains asset IDs and names, not source download URLs. It is a
migration inventory, not a claim that the assets have been copied. Run with GitHub CLI
authenticated and Git installed:

    python3 scripts/export_source_inventory.py
"""
from __future__ import annotations

import json
from pathlib import Path
import subprocess
from datetime import datetime, timezone

SOURCE = "official-hub-000/Ai-s-Hub"
DESTINATION = "officialhub000/Ai-s-hub"
ROOT = Path(__file__).resolve().parent.parent
OUTPUT = ROOT / "docs" / "source-migration-inventory.json"
SMALL_ASSET_LIMIT = 25_000_000


def command(*args: str) -> str:
    return subprocess.check_output(args, text=True)


def paginated(endpoint: str) -> list[dict]:
    """Decode the concatenated JSON arrays emitted by gh api --paginate."""
    raw = command("gh", "api", endpoint, "--paginate")
    decoder = json.JSONDecoder()
    values: list[dict] = []
    offset = 0
    while offset < len(raw):
        while offset < len(raw) and raw[offset].isspace():
            offset += 1
        if offset == len(raw):
            break
        value, offset = decoder.raw_decode(raw, offset)
        if not isinstance(value, list):
            raise ValueError(f"Expected a JSON array from {endpoint}")
        values.extend(value)
    return values


def ref_kind(ref: str) -> str:
    if ref == "HEAD":
        return "head"
    if ref.startswith("refs/heads/"):
        return "branch"
    if ref.startswith("refs/tags/"):
        return "tag"
    if ref.startswith("refs/pull/"):
        return "pull_request"
    return "other"


def main() -> None:
    refs = []
    for line in command("git", "ls-remote", f"https://github.com/{SOURCE}.git").splitlines():
        sha, ref = line.split("\t", 1)
        refs.append({"ref": ref, "sha": sha, "kind": ref_kind(ref)})
    refs.sort(key=lambda item: (item["kind"], item["ref"]))

    releases = []
    for release in paginated(f"repos/{SOURCE}/releases?per_page=100"):
        assets = []
        for asset in release.get("assets", []):
            assets.append({
                "id": asset["id"],
                "name": asset["name"],
                "size": asset["size"],
                "content_type": asset.get("content_type"),
                "digest": asset.get("digest"),
                "migration_status": "pending",
                "small_batch_eligible": asset["size"] <= SMALL_ASSET_LIMIT,
            })
        releases.append({
            "tag": release["tag_name"],
            "name": release.get("name"),
            "draft": release.get("draft", False),
            "prerelease": release.get("prerelease", False),
            "published_at": release.get("published_at"),
            "assets": assets,
        })
    releases.sort(key=lambda item: item["tag"])

    all_assets = [asset for release in releases for asset in release["assets"]]
    small_assets = [asset for asset in all_assets if asset["small_batch_eligible"]]
    main = next((item["sha"] for item in refs if item["ref"] == "refs/heads/main"), None)
    inventory = {
        "format": "aishub-source-migration-inventory",
        "format_version": 1,
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source_repository": SOURCE,
        "destination_repository": DESTINATION,
        "source_main_commit": main,
        "scope": "metadata inventory; no release asset bytes downloaded",
        "summary": {
            "refs": len(refs),
            "branches": sum(item["kind"] == "branch" for item in refs),
            "tags": sum(item["kind"] == "tag" for item in refs),
            "pull_request_refs": sum(item["kind"] == "pull_request" for item in refs),
            "releases": len(releases),
            "assets": len(all_assets),
            "asset_bytes": sum(asset["size"] for asset in all_assets),
            "small_batch_eligible_assets": len(small_assets),
            "small_batch_eligible_bytes": sum(asset["size"] for asset in small_assets),
            "small_asset_limit_bytes": SMALL_ASSET_LIMIT,
            "assets_migrated": 0,
            "assets_pending": len(all_assets),
        },
        "migration_notes": [
            "The main-branch source snapshot and vendored termux-am are in the destination branch.",
            "Full source history, pull-request refs, tags, submodule history, and release bytes are not imported by this file.",
            "The small batch is an eligibility list only. Direct binary downloads are blocked by the sandbox asset host.",
            "No partial destination release should be treated as a complete migration; update migration_status after verified uploads.",
            "Source download URLs are intentionally omitted so this inventory does not create old-owner download links.",
        ],
        "refs": refs,
        "releases": releases,
    }
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps(inventory, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Wrote {OUTPUT.relative_to(ROOT)}")
    print(json.dumps(inventory["summary"], indent=2))


if __name__ == "__main__":
    main()
