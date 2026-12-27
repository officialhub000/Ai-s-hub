#!/usr/bin/env python3
"""Audit every Git blob without printing possible credential values.

This is deliberately a triage tool, not a replacement for a secret-scanning
service. It reports confirmed keystore paths/magic and complete private-key
blocks, and separately lists token-like strings for manual classification.

Example:
    python3 scripts/audit_source_history.py --repo /path/to/repo --require-clean

The JSON report contains object IDs, paths, sizes, and match lengths only.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import subprocess
import sys
from typing import Iterator

SENSITIVE_PATHS = (
    "app/release.jks",
    "companions/termux-api/app/testkey_untrusted.jks",
    "companions/termux-x11/lorie-app/testkey_untrusted.jks",
)
ENV_PATHS = ("website/.env",)

# These patterns are used only to locate candidates. No match text is written
# to the report or to stdout.
TOKEN_PATTERNS = {
    "github_token": re.compile(rb"(?<![A-Za-z0-9_])(?:ghp|github_pat|gho|ghs|ghr)_[A-Za-z0-9_]{20,}"),
    "aws_access_key": re.compile(rb"(?<![A-Z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}"),
    "slack_token": re.compile(rb"xox[baprs]-[A-Za-z0-9-]{10,}"),
    "google_api_key": re.compile(rb"AIza[0-9A-Za-z_-]{35}"),
    "openai_api_key": re.compile(rb"(?<![A-Za-z0-9])sk-(?!ant-)(?:proj-)?[A-Za-z0-9_-]{20,}"),
    "anthropic_api_key": re.compile(rb"sk-ant-[A-Za-z0-9_-]{20,}"),
    "huggingface_token": re.compile(rb"(?<![A-Za-z0-9])hf_[A-Za-z0-9]{20,}"),
    "jwt": re.compile(rb"eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"),
}
PRIVATE_KEY_BLOCK = re.compile(
    rb"-----BEGIN ([A-Z0-9 ]*PRIVATE KEY)-----\r?\n(.*?)\r?\n-----END \1-----",
    re.DOTALL,
)
JKS_MAGIC = (b"\xfe\xed\xfa\xce", b"\xfe\xed\xfe\xed")
# PKCS#7 signedData OID used by PKCS#12 files. This is a triage hint, not a
# claim that every matching DER blob is a keystore.
PKCS12_OID = b"\x2a\x86\x48\x86\xf7\x0d\x01\x07\x02"


def git(repo: str, *args: str, input_bytes: bytes | None = None) -> bytes:
    return subprocess.check_output(["git", "-C", repo, *args], input=input_bytes)


def object_inventory(repo: str) -> tuple[dict[str, str], list[str]]:
    raw = git(
        repo,
        "cat-file",
        "--batch-all-objects",
        "--batch-check=%(objectname) %(objecttype) %(objectsize)",
    ).decode()
    types: dict[str, str] = {}
    blobs: list[str] = []
    for line in raw.splitlines():
        fields = line.split()
        if len(fields) < 2:
            continue
        types[fields[0]] = fields[1]
        if fields[1] == "blob":
            blobs.append(fields[0])
    return types, blobs


def path_inventory(repo: str) -> dict[str, list[str]]:
    paths: dict[str, list[str]] = defaultdict(list)
    raw = git(repo, "rev-list", "--objects", "--all").decode("utf-8", "replace")
    for line in raw.splitlines():
        fields = line.split(" ", 1)
        if len(fields) == 2:
            paths[fields[0]].append(fields[1])
    return paths


def blobs_in_batches(repo: str, blobs: list[str]) -> Iterator[tuple[str, bytes]]:
    """Read blobs sequentially through one cat-file process.

    Writing one request and reading its response avoids pipe deadlock and keeps
    memory use bounded to one blob at a time.
    """
    process = subprocess.Popen(
        ["git", "-C", repo, "cat-file", "--batch"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    assert process.stdin is not None and process.stdout is not None
    try:
        for oid in blobs:
            process.stdin.write(oid.encode() + b"\n")
            process.stdin.flush()
            header = process.stdout.readline().decode("ascii", "replace").split()
            if len(header) < 3 or header[1] != "blob":
                raise RuntimeError(f"Could not read blob {oid}")
            size = int(header[2])
            data = process.stdout.read(size)
            if len(data) != size or process.stdout.read(1) != b"\n":
                raise RuntimeError(f"Truncated blob response for {oid}")
            yield oid, data
    finally:
        process.stdin.close()
        process.stdout.close()
        process.wait()
        if process.returncode != 0:
            error = process.stderr.read().decode("utf-8", "replace") if process.stderr else ""
            raise RuntimeError(f"git cat-file failed: {error.strip()}")


def sensitive_path_objects(repo: str) -> dict[str, list[str]]:
    result: dict[str, list[str]] = {}
    for path in SENSITIVE_PATHS + ENV_PATHS:
        raw = git(repo, "rev-list", "--objects", "--all", "--", path).decode(
            "utf-8", "replace"
        )
        found: list[str] = []
        for line in raw.splitlines():
            fields = line.split(" ", 1)
            if len(fields) == 2 and fields[1] == path:
                found.append(fields[0])
        result[path] = sorted(set(found))
    return result


def audit(repo: str) -> dict:
    types, blobs = object_inventory(repo)
    paths = path_inventory(repo)
    sensitive = sensitive_path_objects(repo)
    token_counts: Counter[str] = Counter()
    token_candidates: list[dict] = []
    private_keys: list[dict] = []
    keystore_magic: list[dict] = []
    env_sensitive: list[dict] = []

    for oid, data in blobs_in_batches(repo, blobs):
        names = paths.get(oid) or ["<no-path>"]
        path = names[0]
        for category, pattern in TOKEN_PATTERNS.items():
            matches = list(pattern.finditer(data))
            if matches:
                token_counts[category] += len(matches)
                token_candidates.append(
                    {
                        "blob": oid,
                        "path": path,
                        "category": category,
                        "match_count": len(matches),
                        "match_lengths": [len(match.group(0)) for match in matches],
                        "classification": "review_required",
                    }
                )
        for match in PRIVATE_KEY_BLOCK.finditer(data):
            body = re.sub(rb"\s", b"", match.group(2))
            private_keys.append(
                {
                    "blob": oid,
                    "path": path,
                    "key_type": match.group(1).decode("ascii", "replace"),
                    "body_bytes": len(body),
                    "base64_shape": bool(re.fullmatch(rb"[A-Za-z0-9+/=]+", body)),
                }
            )
        if path.endswith(".env"):
            names = set()
            for line in data.splitlines():
                match = re.match(rb"\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=", line)
                if match and re.search(rb"PASS|SECRET|TOKEN|KEY|CREDENTIAL", match.group(1), re.IGNORECASE):
                    names.add(match.group(1).decode("ascii", "replace"))
            if names:
                env_sensitive.append({"blob": oid, "path": path, "variable_names": sorted(names)})
        if data.startswith(JKS_MAGIC) or (data.startswith(b"\x30") and PKCS12_OID in data[:256]):
            keystore_magic.append({"blob": oid, "path": path, "size": len(data)})

    confirmed_paths = {
        path: [oid for oid in ids if types.get(oid) == "blob"]
        for path, ids in sensitive.items()
        if path in SENSITIVE_PATHS and any(types.get(oid) == "blob" for oid in ids)
    }
    report = {
        "format": "aishub-redacted-history-audit",
        "format_version": 1,
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "repo": repo,
        "object_counts": {
            "all_objects": len(types),
            "blobs": len(blobs),
            "commits": sum(value == "commit" for value in types.values()),
            "trees": sum(value == "tree" for value in types.values()),
        },
        "confirmed_sensitive_paths": confirmed_paths,
        "env_files_present": [path for path in ENV_PATHS if sensitive.get(path)],
        "env_sensitive_variable_names": env_sensitive,
        "complete_private_key_blocks": private_keys,
        "keystore_magic_candidates": keystore_magic,
        "token_like_candidates": token_candidates,
        "summary": {
            "confirmed_sensitive_path_count": len(confirmed_paths),
            "complete_private_key_block_count": len(private_keys),
            "keystore_magic_candidate_count": len(keystore_magic),
            "env_sensitive_file_count": len(env_sensitive),
            "token_like_candidate_count": len(token_candidates),
            "token_like_match_counts": dict(token_counts),
            "note": "Token-like strings are candidates, not confirmed secrets. Review test fixtures and documentation before import; values are intentionally omitted.",
        },
    }
    report["clean"] = not (
        confirmed_paths or private_keys or keystore_magic
    )
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, help="Git repository or bare repository to audit")
    parser.add_argument("--output", help="Write the redacted JSON report to this path")
    parser.add_argument(
        "--require-clean",
        action="store_true",
        help="Exit 1 when confirmed keystore material or a complete private key is found",
    )
    args = parser.parse_args()
    try:
        report = audit(args.repo)
    except (OSError, subprocess.CalledProcessError, RuntimeError) as error:
        print(f"audit failed: {error}", file=sys.stderr)
        return 2
    encoded = json.dumps(report, indent=2, ensure_ascii=False) + "\n"
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(encoded, encoding="utf-8")
    else:
        sys.stdout.write(encoded)
    if args.require_clean and not report["clean"]:
        print("Confirmed sensitive history remains; see the redacted report.", file=sys.stderr)
        return 1
    print(
        f"Audit complete: {report['object_counts']['blobs']} blobs; "
        f"clean={report['clean']}; token-like candidates require review.",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
