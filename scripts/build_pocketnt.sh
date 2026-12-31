#!/usr/bin/env bash
# Builds PocketNT's native engine (vendored in pocketnt/ from github.com/everettjf/PocketNT, GPL-3.0 —
# see pocketnt/NOTICE.md) and stages it into BOTH ABI APKs, mirroring upstream's own packaging
# (scripts/build_apk.sh there): the executables (kernel, GPU, Vulkan, sound, setup) go in as
# lib/<abi>/lib*.so — Android preserves their execute permission there (extractNativeLibs) and the app
# runs them as processes — and the guest Windows binaries (shell, drivers) go in as per-ABI assets.
# Upstream builds these helpers for arm64-v8a only; the vendored CMakeLists carries an Ai'sHub patch
# (marked there) selecting the matching triple for x86_64 Android too. Staged files are generated,
# never committed.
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
STRIP="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip 2>/dev/null | head -1 || true)"

echo "[pocketnt] building the guest shell and drivers with zig"
(cd "$PNT" && ./scripts/build_shell.sh && ./scripts/build_driver.sh)

for ABI in arm64-v8a x86_64; do
  OUT="$PNT/build/android-$ABI"
  echo "[pocketnt] building the kernel and drivers for $ABI with $NDK"
  cmake -S "$PNT/kernel" -B "$OUT" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-29 \
    -DCMAKE_BUILD_TYPE="${BUILD_TYPE:-Release}" >/dev/null
  cmake --build "$OUT"
  LIB="$ROOT/app/src/main/jniLibs/$ABI"
  mkdir -p "$LIB"
  for f in pocketnt pntgpu pntvk pntsound pntsetup; do
    cp "$OUT/$f" "$LIB/lib$f.so"
  done
  if [[ -n "$STRIP" ]]; then "$STRIP" --strip-debug "$LIB"/*.so; fi
  echo "[pocketnt] staged $ABI engine libraries"
done

for AST in "$ROOT/app/src/abi/arm64/assets" "$ROOT/app/src/abi/x86_64/assets"; do
  mkdir -p "$AST"
  for f in "$PNT"/build/guest/*.dll "$PNT"/build/guest/*.exe; do
    [[ -f "$f" ]] && cp "$f" "$AST/"
  done
  [[ -f "$PNT/driver/vulkan/pntvk.json" ]] && cp "$PNT/driver/vulkan/pntvk.json" "$AST/"
done
echo "[pocketnt] staged:"
ls -la "$ROOT"/app/src/main/jniLibs/*/libpocketnt.so "$ROOT"/app/src/abi/*/assets/pnt*.dll 2>/dev/null | head -20 || true
