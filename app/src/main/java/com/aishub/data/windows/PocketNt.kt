package com.aishub.data.windows

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * PocketNT (github.com/everettjf/PocketNT): a user-mode NT kernel that runs Windows programs on Android —
 * ARM64 natively, x64/32-bit x86 through Windows' own Prism translator, with official Microsoft DLLs.
 * It is its own Android app (package [PACKAGE]); Settings → Windows desktop downloads its current release
 * APK from PocketNT's GitHub releases (never a copy: PocketNT is GPL-3.0 with terms for its name and icon),
 * checks the SHA-256 the release names, and hands the file to Android's installer. Windows itself is set up
 * by PocketNT on its first launch (it downloads Windows 11, about 14 GB).
 */
object PocketNt {
    const val PACKAGE = "com.pocketnt.app"
    const val REPO = "everettjf/PocketNT"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val TAG = "PocketNt"

    /** What the latest release offers: its version ("0.3.3", without the "v") and its APK. */
    data class Release(
        val version: String,
        val apkName: String,
        val apkUrl: String,
        val sha256: String?,
        val size: Long
    )

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    /** The installed PocketNT's version name, or null when it is not installed. */
    fun installedVersion(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(PACKAGE, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() }

    fun isInstalled(context: Context): Boolean = installedVersion(context) != null

    /** PocketNT runs on ARM64 phones and tablets only. */
    fun isArm64(): Boolean = Build.SUPPORTED_ABIS.any { it.contains("arm64", ignoreCase = true) }

    /** Starts PocketNT's app (its Windows setup or desktop); false when it is not installed. */
    fun open(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** PocketNT's launcher icon as a bitmap (for AiShub's Windows shortcut), or null when it is not installed. */
    fun iconBitmap(context: Context): android.graphics.Bitmap? = runCatching {
        val drawable = context.packageManager.getApplicationIcon(PACKAGE)
        val size = 192
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        bmp
    }.getOrNull()

    /** The newest PocketNT release and its APK, from GitHub's API. */
    suspend fun latestRelease(): Result<Release> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(LATEST_API)
                .header("User-Agent", "Ai-s-Hub")
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                check(resp.isSuccessful) { "GitHub answered HTTP ${resp.code}" }
                val obj = JSONObject(body)
                val assets = obj.getJSONArray("assets")
                var apk: JSONObject? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                        apk = a
                        break
                    }
                }
                apk ?: error("the latest release has no APK asset")
                Release(
                    version = obj.optString("tag_name").trimStart('v', 'V').ifBlank { "?" },
                    apkName = apk.optString("name"),
                    apkUrl = apk.optString("browser_download_url"),
                    sha256 = apk.optString("digest").removePrefix("sha256:").lowercase().takeIf { it.length == 64 },
                    size = apk.optLong("size", -1L)
                )
            }
        }
    }

    /**
     * Downloads [release]'s APK into the cache (with progress 0–1) and checks the SHA-256 the release
     * names when it names one; a file that does not match is deleted and reported as an error.
     */
    suspend fun downloadApk(
        context: Context,
        release: Release,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "pocketnt").apply { mkdirs() }
            val target = File(dir, release.apkName.ifBlank { "PocketNT.apk" })
            if (target.exists() && target.length() > 0 && (release.sha256 == null || sha256(target) == release.sha256)) {
                onProgress(1f)
                return@runCatching target
            }
            val req = Request.Builder().url(release.apkUrl).header("User-Agent", "Ai-s-Hub").build()
            client.newCall(req).execute().use { resp ->
                check(resp.isSuccessful) { "download answered HTTP ${resp.code}" }
                val body = resp.body ?: error("empty download")
                val total = body.contentLength().takeIf { it > 0 } ?: release.size
                var done = 0L
                target.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            if (release.sha256 != null) {
                val actual = sha256(target)
                if (actual != release.sha256) {
                    target.delete()
                    error("SHA-256 mismatch (got $actual)")
                }
            }
            Log.i(TAG, "downloaded ${release.apkName} (${target.length()} bytes)")
            target
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
