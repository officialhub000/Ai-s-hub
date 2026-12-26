# Source migration inventory

The machine-readable inventory is [`source-migration-inventory.json`](source-migration-inventory.json).
It was generated from the public source repository metadata on 2026-12-26; it does not contain
release-asset download URLs or asset bytes.

## Inventory

- Source: `official-hub-000/Ai-s-Hub`
- Destination: `officialhub000/Ai-s-hub`
- Source `main`: `7c70b1997fc91b500ecba6a2403f24cc70b9ec37`
- Refs recorded: 206 (3 branches, 125 tags, 77 pull-request refs, and HEAD)
- Releases recorded: 125
- Assets recorded: 1,649, totaling 2,149,778,550,127 bytes (about 2.15 TB)
- Small-batch eligibility: 153 assets no larger than 25,000,000 bytes each, totaling
  2,130,918,401 bytes (about 2.13 GB)

The destination branch currently contains the main-branch source snapshot and the vendored
`termux-am` sources from `termux/TermuxAm` commit
`fdc83ef1f3c70b04a19c04e5acd159609a7e5a1d`. The X11 native sources remain pinned in
`companions/termux-x11/submodules.lock` and are fetched by CI rather than vendored here. Full source
history, pull-request refs, tags, submodule history, and release assets have not been imported. The
inventory records them so they are not silently forgotten.

## Migration status

No release assets have been migrated yet. Direct binary downloads from GitHub's release-asset
host are blocked in this sandbox. The small-batch list in the JSON is an eligibility list, not a
claim of successful uploads. Do not treat a partial destination release as a complete migration.

To regenerate the metadata inventory in an authenticated environment with Git and GitHub CLI:

```bash
python3 scripts/export_source_inventory.py
```

For a later migration, download each selected asset in a network-enabled environment, verify its
size and SHA-256 digest, upload it to the corresponding destination release, and only then change
its `migration_status` from `pending` to `migrated`. Large model and rootfs assets need a separate
storage plan; they must not be silently dropped.

## Destination APK verification

On 2026-12-26, workflow run `51934513211` completed successfully for destination commit
`c1d335bec8ac0c4569d37616bd01635331ccb4c6`. Its normal arm64, chroot arm64, and x86_64
release and debug builds, unit tests, and exact-six-file collection check all passed. It uploaded
workflow artifacts `aishub-all-apk-variants` (ID `17907273918`) and `aishub-gradle-log`
(ID `17908121573`).

The resulting prerelease is `v2.0.5-beta.12` (release ID `498314852`). Its six published assets are:

- `Ai-s-Hub-v2.0.5-beta.12.apk`
- `Ai-s-Hub-v2.0.5-beta.12-chroot.apk`
- `Ai-s-Hub-v2.0.5-beta.12-x86_64.apk`
- `Ai-s-Hub-v2.0.5-beta.12-debug.apk`
- `Ai-s-Hub-v2.0.5-beta.12-chroot-debug.apk`
- `Ai-s-Hub-v2.0.5-beta.12-x86_64-debug.apk`

These are newly built destination APKs, not migrations of the source repository's 1,649 release
assets. The source-asset inventory remains pending. This check does not establish on-device
installation, update compatibility, or certificate compatibility with an existing installation.

## Signing and other unresolved settings

The APK workflow used a temporary release key because the connected GitHub integration cannot
manage Actions secrets. The release note records that warning. No keystore or password is
committed. Persistent signing requires the repository owner to configure the signing secrets and
rerun the build; secret administration endpoints returned HTTP 403 during verification.

Companion-app runs still fail at `Prepare release signing`, and the website run still fails at
`Configure Pages` with HTTP 403. Full source history, pull-request refs, tags, submodule history,
historical credential sanitization, and release-asset migration remain unfinished. The pirate
pack owner is changed to `officialhub000` on this branch, but publication/effectiveness outside
this branch has not been verified.
