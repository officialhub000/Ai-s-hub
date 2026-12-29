#!/usr/bin/env bash
# Prepare an ignored app/release.jks for Android release builds.
# Existing keys are read from RELEASE_KEYSTORE_BASE64 or the workspace. To generate a new key in CI,
# set GENERATE_RELEASE_KEY=true and GITHUB_ENV; no key or password is printed or committed.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KEYSTORE="$ROOT_DIR/app/release.jks"
ALIAS="${RELEASE_KEY_ALIAS:-aishub}"

if [[ -n "${RELEASE_KEYSTORE_BASE64:-}" ]]; then
    printf '%s' "$RELEASE_KEYSTORE_BASE64" | base64 -d > "$KEYSTORE"
fi

SIGNING_ENV="$ROOT_DIR/app/release-signing.env"

# A keystore restored from the CI cache (.github/workflows/signing-key-seed.yml) travels with its passwords
# in release-signing.env (gitignored, cache-only): load them when no secret supplied passwords.
if [[ -z "${RELEASE_KEYSTORE_BASE64:-}" && -f "$KEYSTORE" && -f "$SIGNING_ENV" && -z "${RELEASE_KEYSTORE_PASSWORD:-}" ]]; then
    set -a; . "$SIGNING_ENV"; set +a
    ALIAS="${RELEASE_KEY_ALIAS:-$ALIAS}"
fi

if [[ ! -f "$KEYSTORE" && "${GENERATE_RELEASE_KEY:-false}" == "true" ]]; then
    if [[ -z "${GITHUB_ENV:-}" ]]; then
        echo "GENERATE_RELEASE_KEY=true requires GITHUB_ENV so the generated passwords can be passed to later steps."
        exit 1
    fi
    if ! command -v keytool >/dev/null 2>&1 || ! command -v openssl >/dev/null 2>&1; then
        echo "Generating a key requires keytool (JDK) and openssl."
        exit 1
    fi
    STORE_PASSWORD="$(openssl rand -hex 24)"
    KEY_PASSWORD="$(openssl rand -hex 24)"
    keytool -genkeypair \
        -keystore "$KEYSTORE" -storetype JKS \
        -storepass "$STORE_PASSWORD" -keypass "$KEY_PASSWORD" \
        -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Ai'sHub Owner, OU=Personal Build" >/dev/null 2>&1
    {
        printf 'RELEASE_KEYSTORE_PASSWORD=%s\n' "$STORE_PASSWORD"
        printf 'RELEASE_KEY_PASSWORD=%s\n' "$KEY_PASSWORD"
        printf 'RELEASE_KEY_ALIAS=%s\n' "$ALIAS"
    } >> "$GITHUB_ENV"
    # Same passwords next to the keystore, so the CI cache can carry both (see signing-key-seed.yml).
    {
        printf 'RELEASE_KEYSTORE_PASSWORD=%s\n' "$STORE_PASSWORD"
        printf 'RELEASE_KEY_PASSWORD=%s\n' "$KEY_PASSWORD"
        printf 'RELEASE_KEY_ALIAS=%s\n' "$ALIAS"
    } > "$SIGNING_ENV"
    RELEASE_KEYSTORE_PASSWORD="$STORE_PASSWORD"
    RELEASE_KEY_PASSWORD="$KEY_PASSWORD"
fi

if [[ ! -f "$KEYSTORE" ]]; then
    echo "No release keystore found. Set RELEASE_KEYSTORE_BASE64, place app/release.jks locally, or set GENERATE_RELEASE_KEY=true in CI."
    exit 1
fi

STORE_PASSWORD="${RELEASE_KEYSTORE_PASSWORD:-}"
KEY_PASSWORD="${RELEASE_KEY_PASSWORD:-$STORE_PASSWORD}"
if [[ -z "$STORE_PASSWORD" || -z "$KEY_PASSWORD" ]]; then
    echo "RELEASE_KEYSTORE_PASSWORD and RELEASE_KEY_PASSWORD (or a matching store password) are required."
    exit 1
fi

if ! command -v keytool >/dev/null 2>&1; then
    echo "keytool is required to read the release certificate fingerprint."
    exit 1
fi
FINGERPRINT="$(keytool -list -v -keystore "$KEYSTORE" -storepass "$STORE_PASSWORD" -alias "$ALIAS" 2>/dev/null | awk -F': ' '/SHA256:/{print $2; exit}' | tr -d ' :' | tr '[:lower:]' '[:upper:]')"
if [[ -z "$FINGERPRINT" ]]; then
    echo "Could not read the release certificate fingerprint; check the keystore password and alias."
    exit 1
fi

if [[ -n "${GITHUB_ENV:-}" ]]; then
    {
        printf 'RELEASE_KEYSTORE_PASSWORD=%s\n' "$STORE_PASSWORD"
        printf 'RELEASE_KEY_PASSWORD=%s\n' "$KEY_PASSWORD"
        printf 'RELEASE_KEY_ALIAS=%s\n' "$ALIAS"
        printf 'RELEASE_CERT_SHA256=%s\n' "$FINGERPRINT"
    } >> "$GITHUB_ENV"
fi
printf 'Release signing key ready. Certificate SHA-256: %s\n' "$FINGERPRINT"
