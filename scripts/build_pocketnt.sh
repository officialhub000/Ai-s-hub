#!/usr/bin/env bash
# Builds PocketNT's native engine (vendored in pocketnt/ from github.com/everettjf/PocketNT, GPL-3.0 —
# see pocketnt/NOTICE.md) and stages it into the arm64 APK inputs, mirroring upstream's own packaging
# (scripts/build_apk.sh there): the executables (kernel, GPU, Vulkan, sound, setup) go in as
# lib/arm64-v8a/lib*.so — Android preserves their execute permission there and the app runs them as
# processes — and the guest Windows binaries (shell, drivers) go in as per-ABI assets. The arm64
# assets source set is only used by the arm64 builds, and abiFilters keeps the .so files out of the
# x86_64 APKs, so the engine ships in the arm64 variants only. Staged files are generated, never committed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PNT="$ROOT/pocketnt"
NDK="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK" ]]; then
  NDK="$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/* /opt/android-sdk/ndk/* "$HOME/Android/Sdk/ndk"/* 2>/dev/null | sort -V | tail -1 || true)"
fi
[[ -d "$NDK" ]] || { echo "Android NDK not found (set ANDROID_NDK_HOME)" >&2; exit 1; }
command -v zig >/dev/null || { echo "zig not found (the guest binaries need it)" >&2; exit 1; }
command -v ninja >/dev/null || { echo "ninja not found (CMake needs it)" >&2; exit 1; }

echo "[pocketnt] building the kernel and drivers with $NDK"
cmake -S "$PNT/kernel" -B "$PNT/build/android" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DCMAKE_BUILD_TYPE="${BUILD_TYPE:-Release}" >/dev/null
cmake --build "$PNT/build/android"

echo "[pocketnt] building the guest shell and drivers with zig"
(cd "$PNT" && ./scripts/build_shell.sh && ./scripts/build_driver.sh)

LIB="$ROOT/app/src/main/jniLibs/arm64-v8a"
AST="$ROOT/app/src/abi/arm64/assets"
mkdir -p "$LIB" "$AST"
for f in pocketnt pntgpu pntvk pntsound pntsetup; do
  cp "$PNT/build/android/$f" "$LIB/lib$f.so"
done
STRIP="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip 2>/dev/null | head -1 || true)"
if [[ -n "$STRIP" ]]; then "$STRIP" --strip-debug "$LIB"/*.so; fi
for f in "$PNT"/build/guest/*.dll "$PNT"/build/guest/*.exe; do
  [[ -f "$f" ]] && cp "$f" "$AST/"
done
[[ -f "$PNT/driver/vulkan/pntvk.json" ]] && cp "$PNT/driver/vulkan/pntvk.json" "$AST/"
echo "[pocketnt] staged:"
ls -la "$LIB" "$AST" | grep -E "libpocketnt|libpnt|pnt.*\.(dll|exe|json)" || true
