# Source migration inventory and verification

The machine-readable inventories are:

- [`source-migration-inventory.json`](source-migration-inventory.json) — source refs and release metadata.
- [`source-history-sanitization.json`](source-history-sanitization.json) — original-to-sanitized ref mapping and audit summary.

Both were generated on 2026-12-26. The first contains asset IDs, names, sizes, and digest metadata, but no
release-asset download URLs or asset bytes. The second contains commit/object IDs only, never credential values.

## Inventory

- Source: `official-hub-000/Ai-s-Hub`
- Destination: `officialhub000/Ai-s-hub`
- Source `main` before rewriting: `7c70b1997fc91b500ecba6a2403f24cc70b9ec37`
- Source refs recorded: 206 (3 branches, 125 tags, 77 pull-request refs, and HEAD)
- Source history audited: 1,095 commits and 9,795 blobs
- Releases recorded: 125
- Assets recorded: 1,649, totaling 2,149,778,550,127 bytes (about 2.15 TB)
- Small-batch eligibility: 153 assets no larger than 25,000,000 bytes each, totaling
  2,130,918,401 bytes (about 2.13 GB)

The destination branch contains the main-branch source snapshot and vendored `termux-am` sources from
`termux/TermuxAm` commit `fdc83ef1f3c70b04a19c04e5acd159609a7e5a1d`. X11 native sources remain pinned in
`companions/termux-x11/submodules.lock` and are fetched by CI. The source's `termux-am` gitlink is retained in
historical commits; the current destination tree deliberately keeps the vendored sources rather than replacing
them with an unpopulated submodule.

To regenerate the metadata inventory in an authenticated environment with Git and GitHub CLI:

```bash
python3 scripts/export_source_inventory.py
```

## Sanitized full-history import

A separate full source mirror was audited before import. Three paths contained historical private keystores:

- `app/release.jks`
- `companions/termux-api/app/testkey_untrusted.jks`
- `companions/termux-x11/lorie-app/testkey_untrusted.jks`

The rewrite removed those paths from every source ref. The two unique keystore blobs are absent from the
sanitized object database. An object-wide audit of the sanitized mirror found 1,095 commits and 9,793 blobs,
with zero confirmed sensitive paths, zero keystore-magic candidates, zero complete private-key blocks, and zero
sensitive `.env` variable names. Sixteen token-like candidate groups (22 matches) were reviewed across five paths:
redaction tests, constructed Go test data, and `scripts/offline_probe.py`, whose provider key is explicitly
documented as publicly published. They are reported without values by `scripts/audit_source_history.py`; a separate
camelCase literal scan found only ordinary identifiers. Public certificates and the site-URL-only `website/.env`
were not treated as private credentials.

The sanitized mirror has 205 stored refs (the remote inventory's 206 includes HEAD). All source tag and
pull-request commits are reachable from source `main`; the other two source branch tips were added as additional
parents. Local merge commit `873d2ccda181694d1a3405b04df49cb1e00bbc50` therefore makes every source commit
reachable from the destination branch while retaining the destination tree byte-for-byte. The original and
sanitized IDs for every ref are in `source-history-sanitization.json`. The sanitized history merge and initial
migration tooling were successfully pushed to `arena/21c3c965-ai-s-hub`; destination `main` remains at
`9e7087b67f1657b0a7495def6dd84d402b8b8b31`.

This is not a claim that GitHub ref names were copied. GitHub pull refs are server-managed, and source branch/tag
ref pushes require separate owner authorization. No source branch, tag, or pull ref was pushed by the history
merge. The source repository itself still contains its original keystores because the connected integration cannot
write to that repository.

To reproduce the rewrite without touching the checkout or pushing:

```bash
# Clone the source with all refs, make a separate mirror copy, then run:
FILTER_REPO=/path/to/git-filter-repo \
  scripts/sanitize_source_history.sh /path/source-full.git /path/sanitized.git
```

The script requires explicit, different source and target repositories and runs the redacted audit with
`--require-clean`.

## Release assets

No source release-asset bytes have been migrated yet. The inventory's 1,649 assets remain pending; a partial
release must not be treated as a complete migration.

`scripts/migrate_source_assets.py` provides a resumable, network-enabled transfer path for CI or another
machine with sufficient storage. It processes smallest assets first, keeps one temporary download at a time,
verifies source size and SHA-256, skips identical destination assets, and refuses same-name/digest conflicts.
It writes a progress report after every asset and never prints credential values.

Examples:

```bash
# Read-only metadata/conflict check; does not download or write.
python3 scripts/migrate_source_assets.py --release ai-models --limit 3 --dry-run

# A verified batch against an existing destination release.
python3 scripts/migrate_source_assets.py \
  --release ai-models --offset 0 --limit 3 \
  --target-commitish arena/21c3c965-ai-s-hub \
  --report /tmp/source-asset-migration-report.json
```

A real run refuses to create a missing destination release unless `--allow-release-create` is explicitly supplied.
That flag can create a source-named tag on the supplied `target_commitish`, so it must only be used after reviewing
the intended tag provenance. Dry runs identify this approval requirement without writing anything.

The manual-only workflow `.github/workflows/migrate-source-assets.yml` exposes the same operation as **Migrate
source release assets → Run workflow**. Keep `dry_run` enabled for the first check and leave
`allow_release_create` off unless tag creation/re-basing is intentionally approved. Use small batches for large
model/rootfs files; the full 2.15 TB transfer needs a long-running storage and time plan. Set `SOURCE_GH_TOKEN`
only if the source requires a separate read token; the destination token is never sent to the source.

## Destination APK verification

On 2026-12-26, workflow run `51934513211` completed successfully for destination commit
`c1d335bec8ac0c4569d37616bd01635331ccb4c6`. Its normal arm64, chroot arm64, and x86_64 release and debug builds,
unit tests, and exact-six-file collection check all passed. It uploaded workflow artifacts `aishub-all-apk-variants`
(ID `17907273918`) and `aishub-gradle-log` (ID `17908121573`).

The resulting prerelease is `v2.0.5-beta.12` (release ID `498314852`). Its six published assets are:

- `Ai-s-Hub-v2.0.5-beta.12.apk`
- `Ai-s-Hub-v2.0.5-beta.12-chroot.apk`
- `Ai-s-Hub-v2.0.5-beta.12-x86_64.apk`
- `Ai-s-Hub-v2.0.5-beta.12-debug.apk`
- `Ai-s-Hub-v2.0.5-beta.12-chroot-debug.apk`
- `Ai-s-Hub-v2.0.5-beta.12-x86_64-debug.apk`

These are newly built destination APKs, not migrations of the source repository's 1,649 release assets. This check
does not establish on-device installation, update compatibility, or certificate compatibility with an existing
installation.

## Signing, Pages, submodules, and pack ownership

The APK workflow used a temporary release key because the connected GitHub integration cannot manage Actions
secrets. No keystore or password is committed. Persistent signing requires the repository owner to configure the
signing secrets and rerun the build. Companion jobs intentionally do not generate independent keys: separate keys
would break shared-signature compatibility. The original source key was not copied into the destination history;
the owner must supply it securely if updates to existing source-signed installations are required.

The website run still fails at `Configure Pages` with HTTP 403. The repository owner must enable **Settings →
Pages → Build and deployment → Source: GitHub Actions** (or grant the integration Pages permission) before the
deploy job can succeed. No Pages setting was changed by this migration.

The pirate pack owner in `translations/.github/pack-owners.json` is changed to `officialhub000` on this branch,
and the translation index check passes. Publication/effectiveness outside this branch is not verified until the
change is merged or the separate language repository is updated. The references to `aishub_languages` in
`translations/README.md` were not blanket-rewritten.
