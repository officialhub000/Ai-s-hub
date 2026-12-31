# Vendored PocketNT source

The source in this directory (`kernel/`, `driver/`, `setup/`, `shell/`, `macos/` headers, `app/`, `scripts/`) is vendored
from PocketNT — https://github.com/everettjf/PocketNT — at commit
`944bd502a75a348347c70660b0262ba6c1fb329d`, licensed under the GNU General Public License v3 (`LICENSE`)
with additional terms (`ADDITIONAL-TERMS.md`).

Ai'sHub's built-in Windows feature is **based on PocketNT**: a fork integrated into Ai'sHub under Ai'sHub's
own name, icon and application ID, as the additional terms require for changed versions. It is not PocketNT,
and PocketNT's authors do not make, check or support this version. Copyright and authorship notices in the
vendored files are kept unchanged, as the GPL requires.

Local patches (marked in the files): `kernel/CMakeLists.txt` builds the GPU/Vulkan/GL/sound helpers for
x86_64 Android as well as arm64-v8a (upstream guards them to arm64-v8a; their x64 build targets Linux
hosts). The Android app sources and resources ported into Ai'sHub (`app/src/main/java/com/pocketnt/app/`,
`app/src/main/res/`) carry the adaptations Ai'sHub's build requires: Ai'sHub's `R` imported, `app_name`
renamed to `pnt_app_name`, user-facing "PocketNT" strings presented as Windows, the self-update check
disabled (`Updates.java` — built in, it updates with Ai'sHub), its prefs file renamed to
`windows_engine`, and `ic_start` as a layer-list for minSdk 24.
