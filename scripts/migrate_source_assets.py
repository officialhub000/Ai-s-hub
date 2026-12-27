#!/usr/bin/env python3
"""Migrate source release assets with size and SHA-256 verification.

Run in a network-enabled environment with Python 3, curl, and GitHub CLI. The
source is public by default; set SOURCE_GH_TOKEN only if the source requires a
separate read token. GH_TOKEN/GITHUB_TOKEN is used only for the destination.

A batch is intentionally small and resumable. Existing destination assets are
skipped only when both size and digest match. A same-named asset with different
content is a hard error; it is never overwritten.

Examples:
    python3 scripts/migrate_source_assets.py --release ai-models --limit 2 --dry-run
    python3 scripts/migrate_source_assets.py --release ai-models --offset 2 --limit 2 \
        --target-commitish arena/21c3c965-ai-s-hub

No source download URL or credential value is written to the report.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from typing import Any
from urllib.parse import quote

SOURCE = "official-hub-000/Ai-s-Hub"
DESTINATION = "officialhub000/Ai-s-hub"
API = "https://api.github.com"
UPLOAD_API = "https://uploads.github.com"
DIGEST_RE = re.compile(r"^sha256:([0-9a-fA-F]{64})$")


class MigrationError(RuntimeError):
    pass


def now() -> str:
    return datetime.now(timezone.utc).isoformat()


def gh_json(endpoint: str, *, method: str = "GET", fields: list[str] | None = None,
            paginate: bool = False) -> Any:
    command = ["gh", "api", endpoint]
    if method != "GET":
        command += ["-X", method]
    for field in fields or []:
        command += ["-f", field]
    if paginate:
        command.append("--paginate")
    result = subprocess.run(command, text=True, capture_output=True)
    if result.returncode:
        # Keep authentication and response details out of the report. The
        # caller can add a safe, operation-specific error message.
        raise MigrationError(f"GitHub API request failed for {endpoint} (exit {result.returncode})")
    raw = result.stdout
    if not paginate:
        try:
            return json.loads(raw)
        except json.JSONDecodeError as error:
            raise MigrationError(f"GitHub API returned invalid JSON for {endpoint}") from error
    decoder = json.JSONDecoder()
    values: list[Any] = []
    offset = 0
    while offset < len(raw):
        while offset < len(raw) and raw[offset].isspace():
            offset += 1
        if offset == len(raw):
            break
        try:
            value, offset = decoder.raw_decode(raw, offset)
        except json.JSONDecodeError as error:
            raise MigrationError(f"GitHub API returned invalid paginated JSON for {endpoint}") from error
        if not isinstance(value, list):
            raise MigrationError(f"Expected a JSON array from {endpoint}")
        values.extend(value)
    return values


def gh_optional_json(endpoint: str) -> Any | None:
    """Return None only for a missing resource, not for an auth failure."""
    result = subprocess.run(["gh", "api", endpoint], text=True, capture_output=True)
    if result.returncode == 0:
        try:
            return json.loads(result.stdout)
        except json.JSONDecodeError as error:
            raise MigrationError(f"GitHub API returned invalid JSON for {endpoint}") from error
    error = result.stderr.lower()
    if "http 404" in error or "not found" in error:
        return None
    raise MigrationError(f"GitHub API request failed for {endpoint} (exit {result.returncode})")


def source_token() -> str | None:
    return os.environ.get("SOURCE_GH_TOKEN") or None


def destination_token() -> str:
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if not token:
        raise MigrationError("Set GH_TOKEN or GITHUB_TOKEN for destination writes")
    return token


def curl_request(url: str, *, output: Path, token: str | None = None,
                 accept: str, method: str = "GET", content_type: str | None = None,
                 data_file: Path | None = None) -> None:
    command = [
        "curl", "-q", "--fail", "--location", "--silent", "--show-error",
        "--connect-timeout", "30", "--output", str(output),
        "--write-out", "%{http_code}\\n%header{x-ratelimit-remaining}\\n%header{x-ratelimit-reset}\\n%header{retry-after}",
        "--header", f"Accept: {accept}", "--header", "X-GitHub-Api-Version: 2022-11-28",
    ]
    # Do not automatically retry a POST: a retry could duplicate an upload.
    if method == "GET":
        command += ["--retry", "3"]
    if token:
        command += ["--header", f"Authorization: Bearer {token}"]
    if method != "GET":
        command += ["--request", method]
    if content_type:
        command += ["--header", f"Content-Type: {content_type}"]
    if data_file is not None:
        command += ["--data-binary", f"@{data_file}"]
    command.append(url)
    result = subprocess.run(command, capture_output=True)
    if result.returncode:
        # curl errors can include a URL, but never include the authorization
        # header, signed redirect URL, or response body. Report only the numeric
        # status and public rate-limit/retry headers.
        lines = result.stdout.decode("ascii", "replace").splitlines()
        status = lines[0].strip() if lines else ""
        details = [f"HTTP status {status}"] if status else []
        for label, value in zip(
            ("rate-limit-remaining", "rate-limit-reset", "retry-after"), lines[1:4]
        ):
            if value.strip():
                details.append(f"{label} {value.strip()}")
        status_detail = ", ".join(details)
        if status_detail:
            status_detail = ", " + status_detail
        raise MigrationError(
            f"HTTP transfer failed for {url.split('?')[0]} "
            f"(curl exit {result.returncode}{status_detail})"
        )


def download_source_asset(asset: dict, directory: Path) -> Path:
    destination = directory / "asset.bin"
    url = f"{API}/repos/{SOURCE}/releases/assets/{asset['id']}"
    curl_request(
        url,
        output=destination,
        token=source_token(),
        accept="application/octet-stream",
    )
    return destination


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def expected_digest(asset: dict) -> str:
    value = asset.get("digest")
    if not isinstance(value, str):
        raise MigrationError(f"Asset {asset.get('name')!r} has no SHA-256 digest metadata")
    match = DIGEST_RE.fullmatch(value)
    if not match:
        raise MigrationError(f"Asset {asset.get('name')!r} has an unsupported digest format")
    return match.group(1).lower()


def safe_asset_name(asset: dict) -> str:
    name = asset.get("name")
    if not isinstance(name, str) or not name or name in {".", ".."} or "/" in name or "\\" in name:
        raise MigrationError(f"Unsafe release asset name: {name!r}")
    return name


def destination_release(tag: str) -> dict | None:
    return gh_optional_json(f"repos/{DESTINATION}/releases/tags/{quote(tag, safe='')}")


def destination_assets(release_id: int) -> list[dict]:
    return gh_json(
        f"repos/{DESTINATION}/releases/{release_id}/assets?per_page=100",
        paginate=True,
    )


def destination_tag_exists(tag: str) -> bool:
    return gh_optional_json(f"repos/{DESTINATION}/git/ref/tags/{quote(tag, safe='')}") is not None


def create_destination_release(release: dict, target_commitish: str) -> dict:
    tag = release["tag_name"]
    target = tag if destination_tag_exists(tag) else target_commitish
    fields = [
        f"tag_name={tag}",
        f"target_commitish={target}",
        f"name={release.get('name') or tag}",
        f"body={release.get('body') or ''}",
        f"draft={'true' if release.get('draft') else 'false'}",
        f"prerelease={'true' if release.get('prerelease') else 'false'}",
    ]
    # -F is needed for booleans; -f for the remaining strings.
    command = ["gh", "api", f"repos/{DESTINATION}/releases", "-X", "POST"]
    for field in fields:
        if field.startswith(("draft=", "prerelease=")):
            command += ["-F", field]
        else:
            command += ["-f", field]
    result = subprocess.run(command, text=True, capture_output=True)
    if result.returncode:
        raise MigrationError(f"Could not create destination release for tag {tag!r}")
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as error:
        raise MigrationError(f"Destination release creation returned invalid JSON for {tag!r}") from error


def upload_asset(release_id: int, asset: dict, file: Path, token: str) -> dict:
    name = safe_asset_name(asset)
    url = (
        f"{UPLOAD_API}/repos/{DESTINATION}/releases/{release_id}/assets"
        f"?name={quote(name, safe='')}"
    )
    response = file.parent / "upload-response.json"
    curl_request(
        url,
        output=response,
        token=token,
        accept="application/vnd.github+json",
        method="POST",
        content_type=asset.get("content_type") or "application/octet-stream",
        data_file=file,
    )
    try:
        return json.loads(response.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise MigrationError(f"Destination upload returned invalid JSON for {name!r}") from error


def wait_for_destination_asset(asset_id: int, size: int, digest: str) -> dict:
    last: dict | None = None
    for attempt in range(12):
        value = gh_json(f"repos/{DESTINATION}/releases/assets/{asset_id}")
        last = value
        if value.get("size") == size and value.get("digest") == f"sha256:{digest}":
            return value
        if attempt < 11:
            time.sleep(5)
    raise MigrationError(
        f"Destination asset {asset_id} did not report the expected size and SHA-256 digest"
    )


def live_source_release(tag: str) -> dict:
    value = gh_json(f"repos/{SOURCE}/releases/tags/{quote(tag, safe='')}")
    if not isinstance(value, dict):
        raise MigrationError(f"Source release metadata for {tag!r} is invalid")
    return value


def inventory_release(inventory: dict, tag: str) -> dict:
    for release in inventory.get("releases", []):
        if release.get("tag") == tag:
            return release
    raise MigrationError(f"Release {tag!r} is not present in the inventory")


def normalized_source_release(inventory: dict, tag: str, refresh: bool) -> dict:
    if refresh:
        value = live_source_release(tag)
        return {
            "tag_name": value["tag_name"],
            "name": value.get("name"),
            "body": value.get("body") or "",
            "draft": value.get("draft", False),
            "prerelease": value.get("prerelease", False),
            "assets": value.get("assets", []),
        }
    old = inventory_release(inventory, tag)
    return {
        "tag_name": old["tag"],
        "name": old.get("name"),
        "body": "",
        "draft": old.get("draft", False),
        "prerelease": old.get("prerelease", False),
        "assets": old.get("assets", []),
    }


def write_report(path: Path, report: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    temporary.replace(path)


def select_assets(inventory: dict, args: argparse.Namespace) -> list[tuple[dict, dict]]:
    if args.offset < 0:
        raise MigrationError("offset must be non-negative")
    if args.limit < 1:
        raise MigrationError("limit must be at least 1")

    # Smallest-first ordering makes the default batches safe for a runner with
    # limited disk. Offset/limit always apply to this deterministic ordering.
    if not args.all and args.refresh:
        release = normalized_source_release(inventory, args.release, True)
        candidates = [(args.release, release, asset) for asset in release.get("assets", [])]
    else:
        releases = inventory.get("releases", []) if args.all else [inventory_release(inventory, args.release)]
        candidates = []
        for old in releases:
            tag = old["tag"]
            for asset in old.get("assets", []):
                candidates.append((tag, old, asset))

    def order(item: tuple[str, dict, dict]) -> tuple:
        tag, _old, asset = item
        size = asset.get("size")
        return (size if isinstance(size, int) else -1, tag, asset.get("name", ""))

    candidates.sort(key=order)
    chosen = candidates[args.offset:args.offset + args.limit]
    if not args.refresh:
        releases: dict[str, dict] = {}
        result = []
        for tag, _old, asset in chosen:
            if tag not in releases:
                releases[tag] = normalized_source_release(inventory, tag, False)
            result.append((releases[tag], asset))
        return result

    # For --all, avoid refreshing all 125 releases just to select a small
    # batch. Refresh only releases represented in the selected slice.
    live: dict[str, dict] = {}
    result = []
    for tag, _old, selected_asset in chosen:
        if tag not in live:
            live[tag] = normalized_source_release(inventory, tag, True)
        assets = live[tag].get("assets", [])
        match = next((asset for asset in assets if asset.get("id") == selected_asset.get("id")), None)
        if match is None:
            match = next((asset for asset in assets if asset.get("name") == selected_asset.get("name")), None)
        if match is None:
            raise MigrationError(f"Selected asset disappeared from source release {tag!r}")
        result.append((live[tag], match))
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", default="docs/source-migration-inventory.json")
    parser.add_argument("--release", help="Exact source release tag")
    parser.add_argument("--all", action="store_true", help="Select every inventoried release")
    parser.add_argument("--offset", type=int, default=0)
    parser.add_argument("--limit", type=int, default=5)
    parser.add_argument("--target-commitish", default="arena/21c3c965-ai-s-hub")
    parser.add_argument("--report", default="/tmp/aishub-source-asset-migration-report.json")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument(
        "--allow-release-create",
        action="store_true",
        help="Allow creating missing destination releases/tags; without this, real runs refuse them",
    )
    parser.add_argument("--refresh", action="store_true", help="Refresh selected release metadata from the source API")
    args = parser.parse_args()
    if not args.all and not args.release:
        parser.error("choose --release TAG or --all")
    if args.all and args.release:
        parser.error("--all and --release are mutually exclusive")

    report_path = Path(args.report)
    report: dict[str, Any] = {
        "format": "aishub-source-asset-migration-report",
        "format_version": 1,
        "started_at": now(),
        "source": SOURCE,
        "destination": DESTINATION,
        "dry_run": args.dry_run,
        "allow_release_create": args.allow_release_create,
        "selection": {"release": None if args.all else args.release, "all": args.all,
                      "offset": args.offset, "limit": args.limit, "ordering": "smallest_first"},
        "results": [],
        "summary": {"planned": 0, "skipped": 0, "uploaded": 0, "errors": 0},
    }
    try:
        inventory = json.loads(Path(args.inventory).read_text(encoding="utf-8"))
        selected = select_assets(inventory, args)
        report["selection"]["selected_assets"] = len(selected)
        if not selected:
            write_report(report_path, report)
            print("No assets selected; nothing to do.")
            return 0
        token = None if args.dry_run else destination_token()
        release_cache: dict[str, dict | None] = {}
        asset_cache: dict[int, list[dict]] = {}

        with tempfile.TemporaryDirectory(prefix="aishub-asset-migration-") as temporary:
            work = Path(temporary)
            for index, (release, asset) in enumerate(selected, 1):
                tag = release["tag_name"]
                name = safe_asset_name(asset)
                size = asset.get("size")
                if not isinstance(size, int) or size < 0:
                    raise MigrationError(f"Asset {name!r} has invalid size metadata")
                digest = expected_digest(asset)
                result: dict[str, Any] = {
                    "index": index,
                    "tag": tag,
                    "source_asset_id": asset.get("id"),
                    "name": name,
                    "size": size,
                    "sha256": digest,
                }
                try:
                    if tag not in release_cache:
                        release_cache[tag] = destination_release(tag)
                    dest_release = release_cache[tag]
                    if dest_release is not None:
                        release_id = int(dest_release["id"])
                        if release_id not in asset_cache:
                            asset_cache[release_id] = destination_assets(release_id)
                        existing = next(
                            (item for item in asset_cache[release_id] if item.get("name") == name),
                            None,
                        )
                    else:
                        existing = None
                    if existing is not None:
                        existing_digest = existing.get("digest")
                        if existing.get("size") == size and existing_digest == f"sha256:{digest}":
                            result.update(action="skipped", destination_asset_id=existing.get("id"))
                            report["summary"]["skipped"] += 1
                            report["results"].append(result)
                            write_report(report_path, report)
                            continue
                        raise MigrationError(
                            f"Destination asset name conflict for {tag}/{name}; refusing to overwrite"
                        )
                    if args.dry_run:
                        result.update(
                            action="planned",
                            destination_release="existing" if dest_release else "would_create",
                            release_create_requires_approval=(
                                dest_release is None and not args.allow_release_create
                            ),
                        )
                        report["summary"]["planned"] += 1
                        report["results"].append(result)
                        write_report(report_path, report)
                        continue

                    if dest_release is None and not args.allow_release_create:
                        raise MigrationError(
                            f"Destination release for {tag!r} is missing; refusing to create or re-base it "
                            "without --allow-release-create"
                        )
                    # Download and verify before creating a missing release, so
                    # a bad source asset does not leave a new empty release.
                    file = download_source_asset(asset, work)
                    actual_size = file.stat().st_size
                    actual_digest = sha256_file(file)
                    if actual_size != size or actual_digest != digest:
                        raise MigrationError(f"Source verification failed for {tag}/{name}")
                    if dest_release is None:
                        dest_release = create_destination_release(release, args.target_commitish)
                        release_cache[tag] = dest_release
                        release_id = int(dest_release["id"])
                        asset_cache[release_id] = []
                    else:
                        release_id = int(dest_release["id"])
                    uploaded = upload_asset(release_id, asset, file, token or "")
                    uploaded_id = uploaded.get("id")
                    if not isinstance(uploaded_id, int):
                        raise MigrationError(f"Destination upload for {tag}/{name} returned no asset ID")
                    verified = wait_for_destination_asset(uploaded_id, size, digest)
                    result.update(
                        action="uploaded",
                        destination_release_id=release_id,
                        destination_asset_id=uploaded_id,
                        destination_digest=verified.get("digest"),
                    )
                    asset_cache.setdefault(release_id, []).append(verified)
                    report["summary"]["uploaded"] += 1
                    report["results"].append(result)
                    write_report(report_path, report)
                    print(f"[{index}/{len(selected)}] verified {tag}/{name}", file=sys.stderr)
                except MigrationError as error:
                    result.update(action="error", error=str(error))
                    report["summary"]["errors"] += 1
                    report["results"].append(result)
                    report["finished_at"] = now()
                    write_report(report_path, report)
                    print(str(error), file=sys.stderr)
                    return 1
        report["finished_at"] = now()
        write_report(report_path, report)
        print(json.dumps(report["summary"], sort_keys=True))
        print(f"Report: {report_path}")
        return 0
    except (OSError, KeyError, TypeError, ValueError, json.JSONDecodeError, MigrationError) as error:
        report["finished_at"] = now()
        report.setdefault("summary", {})["errors"] = report.get("summary", {}).get("errors", 0) + 1
        try:
            write_report(report_path, report)
        except OSError:
            pass
        print(f"Migration failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
