#!/usr/bin/env bash
# Rewrite a source mirror without touching the current checkout or pushing.
# Usage:
#   FILTER_REPO=/path/to/git-filter-repo \
#     scripts/sanitize_source_history.sh /path/source-full.git /path/sanitized.git
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo "Usage: $0 SOURCE_MIRROR TARGET_MIRROR" >&2
    exit 2
fi
SOURCE_REPO="$1"
TARGET_REPO="$2"
FILTER_REPO="${FILTER_REPO:-git-filter-repo}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ ! -d "$SOURCE_REPO" || ! -d "$TARGET_REPO" ]]; then
    echo "Both SOURCE_MIRROR and TARGET_MIRROR must be existing Git repositories." >&2
    exit 2
fi
if [[ "$(realpath "$SOURCE_REPO")" == "$(realpath "$TARGET_REPO")" ]]; then
    echo "Source and target must be different repositories." >&2
    exit 2
fi
if [[ "$FILTER_REPO" == */* ]]; then
    if [[ ! -f "$FILTER_REPO" && ! -x "$FILTER_REPO" ]]; then
        echo "Set FILTER_REPO to the git-filter-repo Python script or executable." >&2
        exit 2
    fi
    FILTER_COMMAND=(python3 "$FILTER_REPO")
else
    if ! command -v "$FILTER_REPO" >/dev/null 2>&1; then
        echo "Set FILTER_REPO to git-filter-repo or its script path." >&2
        exit 2
    fi
    FILTER_COMMAND=("$FILTER_REPO")
fi

# Keep the source and target explicit. In particular, do not run this command
# from the destination checkout without --source and --target.
"${FILTER_COMMAND[@]}" \
    --force \
    --source "$SOURCE_REPO" \
    --target "$TARGET_REPO" \
    --path app/release.jks \
    --path companions/termux-api/app/testkey_untrusted.jks \
    --path companions/termux-x11/lorie-app/testkey_untrusted.jks \
    --invert-paths

python3 "$ROOT_DIR/scripts/audit_source_history.py" \
    --repo "$TARGET_REPO" \
    --require-clean >/dev/null

echo "Sanitized mirror is ready at $TARGET_REPO; no refs were pushed."
