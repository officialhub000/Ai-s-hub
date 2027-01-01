#!/usr/bin/env python3
"""Verify the built-in Windows engine is actually inside every APK, the way the phone will see it.

CI being green only proves compilation. This checks, per APK in the given dist folder, that the engine
libraries for the right ABI(s) are packaged (with the right ELF machine), the guest Windows files are in
assets, the engine's screens are in the dex, and — where the SDK tools exist, as on GitHub's runners —
that the manifest extracts native libraries at install and that the engine's own classes (com.pocketnt)
use nothing past API 29 unguarded (upstream's check_api.py rules, scoped to those classes). Findings are
printed as GitHub annotations (::error::/::notice::); exits 1 on any error, which blocks publication.
"""
from __future__ import annotations

import glob
import importlib.util
import os
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

LIBS = ["libpocketnt.so", "libpntgpu.so", "libpntvk.so", "libpntsound.so", "libpntsetup.so"]
GUEST = ["pntshell.exe", "pntd3d.dll", "pntvk.json"]
MACHINE = {"arm64-v8a": 183, "x86_64": 62}
errors = 0


def err(msg: str) -> None:
    global errors
    errors += 1
    print(f"::error title=Windows engine::{msg}")


def note(msg: str) -> None:
    print(f"::notice title=Windows engine::{msg}")


def expected_abis(name: str) -> set[str]:
    if "universal" in name:
        return {"arm64-v8a", "x86_64"}
    if "x86_64" in name:
        return {"x86_64"}
    return {"arm64-v8a"}


def tool_path(tool: str) -> str | None:
    roots = [os.environ.get("ANDROID_HOME", ""), os.environ.get("ANDROID_SDK_ROOT", ""),
             "/usr/local/lib/android/sdk", str(Path.home() / "Android/Sdk")]
    hits = []
    for root in roots:
        if root:
            hits += glob.glob(os.path.join(root, "build-tools", "*", tool))
    return sorted(hits)[-1] if hits else None


def check_apk(apk: Path) -> None:
    z = zipfile.ZipFile(apk)
    names = z.namelist()
    exp = expected_abis(apk.name)
    for abi in sorted(exp):
        for lib in LIBS:
            p = f"lib/{abi}/{lib}"
            if p not in names:
                err(f"{apk.name}: {p} missing")
                continue
            head = z.read(p)[:20]
            if len(head) < 20 or head[:4] != b"\x7fELF":
                err(f"{apk.name}: {p} is not an ELF file")
                continue
            machine = struct.unpack("<H", head[18:20])[0]
            if machine != MACHINE[abi]:
                err(f"{apk.name}: {p} is ELF machine {machine}, expected {MACHINE[abi]} for {abi}")
    for n in names:
        m = re.match(r"lib/([^/]+)/libpocketnt\.so$", n)
        if m and m.group(1) not in exp:
            err(f"{apk.name}: engine library in unexpected ABI folder {m.group(1)}")
    for g in GUEST:
        if f"assets/{g}" not in names:
            err(f"{apk.name}: guest asset {g} missing")
    dexes = [z.read(n) for n in names if re.match(r"classes\d*\.dex$", n)]
    if not any(b"Lcom/pocketnt/app/MainActivity;" in d for d in dexes):
        err(f"{apk.name}: engine MainActivity not in dex")
    guest = [n for n in names if n.startswith("assets/pnt")]
    note(f"{apk.name}: engine {sorted(exp)} OK, {len(guest)} guest files, {apk.stat().st_size // 1024 // 1024} MB")
    aapt2 = tool_path("aapt2")
    if not aapt2:
        note(f"{apk.name}: aapt2 not found, extractNativeLibs not read from the manifest")
    if aapt2:
        out = subprocess.run([aapt2, "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                             capture_output=True, text=True).stdout
        line = next((l for l in out.splitlines() if "extractNativeLibs" in l), "")
        if "0xffffffff" in line:
            note(f"{apk.name}: extractNativeLibs=true (libraries extracted at install)")
        elif "com.pocketnt.app.MainActivity" in out:
            err(f"{apk.name}: engine activity in manifest but extractNativeLibs is not true")


def check_engine_api(dex_files: list[Path]) -> None:
    dexdump = tool_path("dexdump")
    roots = [os.environ.get("ANDROID_HOME", ""), os.environ.get("ANDROID_SDK_ROOT", ""),
             "/usr/local/lib/android/sdk", str(Path.home() / "Android/Sdk")]
    versions = []
    for root in roots:
        if root:
            versions += glob.glob(os.path.join(root, "platforms", "android-*", "data", "api-versions.xml"))
    if not dexdump or not versions:
        note("engine dex API check skipped: dexdump/api-versions not found")
        return
    spec = importlib.util.spec_from_file_location(
        "check_api", Path(__file__).resolve().parent.parent / "pocketnt/scripts/check_api.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    oldest, guarded = mod.OLDEST, mod.GUARDED
    classes = {}
    for c in ET.parse(sorted(versions)[-1]).getroot().iter("class"):
        since = int(c.get("since", "1").split(".")[0])
        members = {m.get("name"): int(m.get("since", str(since)).split(".")[0])
                   for m in c if m.tag in ("method", "field")}
        parents = [p.get("name") for p in c if p.tag in ("extends", "implements")]
        classes[c.get("name")] = (since, members, parents)

    def since(cls: str, member: str, seen=frozenset()):
        if cls not in classes or cls in seen:
            return None
        own, members, parents = classes[cls]
        found = [max(own, members[member])] if member in members else []
        found += [max(own, s) for s in (since(p, member, seen | {cls}) for p in parents) if s]
        return min(found, default=None)

    bad = []
    used = 0
    note(f"engine dex API check: running on {len(dex_files)} dex file(s) with {dexdump}")
    for dex in dex_files:
        try:
            raw = subprocess.run([dexdump, "-d", str(dex)], capture_output=True, timeout=600).stdout
            text = raw.decode("utf-8", "replace")  # dex string constants hold arbitrary bytes; the API names are ASCII
        except Exception as e:
            err(f"engine dex API check: dexdump failed on {dex.name}: {type(e).__name__}: {e}")
            continue
        current = None
        for line in text.splitlines():
            m = re.search(r"Class descriptor\s+:\s+'L([\w/$]+);'", line)
            if m:
                current = m.group(1)
                continue
            if current is None or not current.startswith("com/pocketnt/"):
                continue
            for cls, nm, kind in re.findall(r"L([\w/$]+);\.([\w$<>]+):(\S+)", line):
                used += 1
                if cls not in classes:
                    continue
                s = since(cls, nm + kind if kind.startswith("(") else nm)
                what = f"{cls}.{nm}{kind if kind.startswith('(') else ''}"
                if (s is None or s > oldest) and what not in guarded:
                    bad.append(f"{current} -> {what}: {'unknown' if s is None else f'only from API {s}'}")
    for b in sorted(set(bad))[:25]:
        err(f"engine API use: {b}")
    note(f"engine dex API check: {used} references from pocketnt classes, {len(set(bad))} over API {oldest}")


def main() -> int:
    dist = Path(sys.argv[1] if len(sys.argv) > 1 else "dist")
    apks = sorted(dist.glob("*.apk"))
    if not apks:
        err(f"no APKs in {dist}")
        return 1
    universal = None
    for apk in apks:
        check_apk(apk)
        if "universal" in apk.name:
            universal = apk
    if universal:
        tmp = Path("/tmp/engine-dex")
        tmp.mkdir(exist_ok=True)
        dex_files = []
        with zipfile.ZipFile(universal) as z:
            for n in z.namelist():
                if re.match(r"classes\d*\.dex$", n):
                    (tmp / n).write_bytes(z.read(n))
                    dex_files.append(tmp / n)
        try:
            check_engine_api(sorted(dex_files))
        except Exception as e:
            err(f"engine dex API check crashed: {type(e).__name__}: {e}")
    else:
        note("no universal APK: engine dex API check skipped")
    print(f"engine verification: {'ERRORS' if errors else 'all OK'} ({len(apks)} APKs)")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
