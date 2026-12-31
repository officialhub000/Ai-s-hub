package com.aishub.data.windows

import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File

/**
 * Ai'sHub's built-in Windows engine: PocketNT's engine (kernel, GPU/Vulkan/sound drivers, guest shell —
 * vendored in `pocketnt/` from github.com/everettjf/PocketNT, GPL-3.0 with its additional terms, see
 * `pocketnt/NOTICE.md`), built into the arm64 APKs by `scripts/build_pocketnt.sh` and run from inside
 * Ai'sHub like the X11 desktops. Its screens are the ported `com.pocketnt.app` activities in this app;
 * its first launch downloads Windows 11 itself (about 14 GB) and sets it up. Both ABI builds carry the
 * engine (built per-ABI by scripts/build_pocketnt.sh); like upstream it needs Android 10 (API 29)+.
 */
object PocketNt {
    /** The engine's desktop screen (its ported main activity, launched in-process — no separate app). */
    const val ENGINE_ACTIVITY = "com.pocketnt.app.MainActivity"

    /** The kernel executable, staged as a library file so Android keeps it executable (as upstream packs it). */
    private fun kernel(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libpocketnt.so")

    /** Whether this build carries the Windows engine and this Android can run it (API 29+, as upstream). */
    fun isInstalled(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 29 && kernel(context).exists()

    /** Opens the built-in Windows: its setup screen the first time, then the desktop. False when this build has no engine. */
    fun open(context: Context): Boolean {
        if (!isInstalled(context)) return false
        val intent = Intent().setClassName(context, ENGINE_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** The Windows the engine downloaded, unpacked (its root filesystem in this app's files). */
    fun windowsRoot(context: Context): File = File(context.filesDir, "rootfs")

    /** Whether Windows is already set up (the engine's ntdll is in place): opening it goes straight to the desktop. */
    fun windowsReady(context: Context): Boolean =
        File(windowsRoot(context), "Windows/System32/ntdll.dll").isFile
}
