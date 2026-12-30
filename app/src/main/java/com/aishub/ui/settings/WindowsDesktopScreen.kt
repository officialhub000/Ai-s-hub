package com.aishub.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aishub.data.local.StorageSpace
import com.aishub.data.updater.AppUpdateManager
import com.aishub.data.homescreen.HomeShortcuts
import com.aishub.data.windows.PocketNt
import com.aishub.data.x11.AndroidAppsBridge
import com.aishub.theme.QuotaGreen
import com.aishub.ui.components.bouncyVerticalScroll
import com.aishub.i18n.L
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings → Windows desktop: PocketNT (a user-mode NT kernel) runs Windows programs on the phone itself —
 * no virtual machine. Step 1 downloads the official PocketNT APK from its GitHub releases (SHA-256 checked
 * against the release) and installs it; PocketNT then sets Windows 11 up on first launch (its own download,
 * about 14 GB). Once installed it is also in the X11 desktop's "Android apps" menu and can be pinned there.
 */
@Composable
fun WindowsDesktopScreen(cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var installed by remember { mutableStateOf(PocketNt.installedVersion(context)) }
    var latest by remember { mutableStateOf<PocketNt.Release?>(null) }
    var pinned by remember { mutableStateOf(AndroidAppsBridge.pinned(context).contains(PocketNt.PACKAGE)) }
    var freeBytes by remember { mutableStateOf(StorageSpace.freeBytes(context.cacheDir)) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }

    val arm64 = remember { PocketNt.isArm64() }
    val updateAvailable = installed != null && latest != null && latest!!.version != installed

    LaunchedEffect(Unit) {
        PocketNt.latestRelease().onSuccess { latest = it }
        // the installer runs in Android's own app while we are away; keep the state live
        while (true) {
            installed = PocketNt.installedVersion(context)
            pinned = AndroidAppsBridge.pinned(context).contains(PocketNt.PACKAGE)
            freeBytes = StorageSpace.freeBytes(context.cacheDir)
            delay(1500)
        }
    }

    fun say(text: String, error: Boolean = false) {
        message = text
        messageError = error
    }

    fun downloadAndInstall() {
        busy = true
        progress = 0f
        scope.launch {
            try {
                val release = latest ?: PocketNt.latestRelease().getOrThrow().also { latest = it }
                val file = PocketNt.downloadApk(context, release) { p ->
                    scope.launch(Dispatchers.Main) { progress = p }
                }.getOrThrow()
                withContext(Dispatchers.Main) {
                    progress = null
                    if (AppUpdateManager(context).installApk(file)) {
                        say(L.settings.windows.installerOpened)
                    } else {
                        say(L.settings.windows.allowInstalls, error = true)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progress = null
                    val why = e.message.orEmpty()
                    say(
                        if (why.startsWith("SHA-256 mismatch")) L.settings.windows.checksumMismatch
                        else L.settings.windows.downloadFailed(why.ifBlank { e.javaClass.simpleName }),
                        error = true
                    )
                }
            }
            busy = false
        }
    }

    fun pinToDesktop() {
        val current = AndroidAppsBridge.pinned(context)
        if (PocketNt.PACKAGE in current) {
            pinned = true
            return
        }
        if (current.size >= AndroidAppsBridge.MAX_PINNED) {
            say(L.settings.windows.dockFull(AndroidAppsBridge.MAX_PINNED.toString()), error = true)
            return
        }
        AndroidAppsBridge.setPinned(context, current + PocketNt.PACKAGE)
        pinned = true
        say(L.settings.windows.pinnedNote)
    }

    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Intro card, like the X11 desktop's
        Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = cardBg), border = cardBorder) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.DesktopWindows, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(L.settings.dialog.windowsDesktop, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).semantics { heading() })
                    installed?.let { WinPill(it, QuotaGreen) }
                }
                WinHint(L.settings.windows.introBody)
                Text(L.settings.windows.noVirtualMachine, fontSize = 12.sp, color = QuotaGreen)
                if (installed != null) {
                    Button(enabled = !busy, onClick = { if (!PocketNt.open(context)) say(L.settings.windows.installFirst, error = true) }) {
                        Icon(Icons.Outlined.DesktopWindows, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(L.settings.windows.openWindows)
                    }
                }
                // Windows on the home screen / app-icon menu / Quick Settings tile: opens PocketNT itself
                OutlinedButton(enabled = !busy, onClick = { HomeShortcuts.pinWindows(context) }) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(L.settings.windows.addHomeShortcut)
                }
                WinHint(L.settings.windows.homeShortcutHint)
            }
        }

        message?.let { msg ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = (if (messageError) MaterialTheme.colorScheme.error else QuotaGreen).copy(alpha = 0.1f)
            ) {
                Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        msg, fontSize = 12.5.sp,
                        color = if (messageError) MaterialTheme.colorScheme.error else QuotaGreen,
                        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    IconButton(onClick = { message = null }) { Icon(Icons.Default.Close, L.common.dismiss, Modifier.size(18.dp)) }
                }
            }
        }

        // Step 1: the PocketNT app itself
        WinStepCard(
            1, L.settings.windows.pocketntApp,
            when {
                installed == null -> null
                updateAvailable -> L.settings.windows.updateAvailable(latest!!.version)
                else -> L.common.installed
            },
            cardBg, cardBorder,
            badgeColor = if (updateAvailable) Color(0xFFD97706) else QuotaGreen
        ) {
            WinHint(L.settings.windows.step1Body)
            if (busy && progress != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                WinHint(L.settings.windows.downloadingPercent("${(progress!! * 100).toInt()}%"))
            }
            when {
                installed == null -> {
                    Button(enabled = !busy && arm64, onClick = ::downloadAndInstall) {
                        Icon(Icons.Outlined.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(
                            if (busy) L.settings.windows.downloading
                            else L.settings.windows.downloadInstall
                        )
                    }
                }
                updateAvailable -> {
                    WinMono("PocketNT $installed\n→ ${latest!!.version}")
                    Button(enabled = !busy, onClick = ::downloadAndInstall) {
                        Icon(Icons.Outlined.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                        Text(
                            if (busy) L.settings.windows.downloading
                            else L.settings.windows.updateTo(latest!!.version)
                        )
                    }
                }
                else -> {
                    WinMono(
                        "PocketNT $installed" + (latest?.let { "\n${L.settings.windows.latestIs(it.version)}" } ?: "")
                    )
                    OutlinedButton(enabled = !busy, onClick = ::downloadAndInstall) {
                        Text(L.settings.windows.reinstallLatest)
                    }
                }
            }
            TextButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/everettjf/PocketNT/releases"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                contentPadding = PaddingValues(0.dp)
            ) { Text(L.settings.x11Desktop.openTheDownloadPage, fontSize = 12.5.sp) }
        }

        // Step 2: what happens the first time PocketNT opens (it sets Windows itself up)
        WinStepCard(2, L.settings.windows.firstLaunch, null, cardBg, cardBorder) {
            WinHint(L.settings.windows.step2Body)
            if (!arm64) {
                Text(L.settings.windows.armWarning, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
            }
            if (freeBytes in 1 until 14_000_000_000L) {
                Text(
                    L.settings.windows.spaceWarning(StorageSpace.format(freeBytes)),
                    fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error
                )
            }
        }

        // Step 3: put Windows on the Linux desktop too
        WinStepCard(
            3, L.settings.windows.onX11Desktop,
            if (pinned) L.settings.windows.pinnedBadge else null,
            cardBg, cardBorder,
            badgeColor = QuotaGreen
        ) {
            WinHint(L.settings.windows.step3Body)
            if (installed == null) {
                WinHint(L.settings.windows.installFirst)
            } else if (!pinned) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = ::pinToDesktop,
                    modifier = Modifier.semantics { contentDescription = L.settings.windows.pinButton }
                ) { Text(L.settings.windows.pinButton) }
            }
        }
    }
}

@Composable
private fun WinHint(text: String) {
    Text(text, fontSize = 12.5.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f))
}

@Composable
private fun WinMono(text: String) {
    Text(text, fontSize = 12.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f))
}

@Composable
private fun WinPill(text: String, color: Color) {
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.14f)) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = color, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
    }
}

@Composable
private fun WinStepCard(
    number: Int,
    title: String,
    badge: String?,
    cardBg: Color,
    cardBorder: BorderStroke,
    badgeColor: Color = QuotaGreen,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = cardBg), border = cardBorder) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), modifier = Modifier.size(26.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("$number", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).semantics { heading() })
                if (badge != null) WinPill(badge, badgeColor)
            }
            content()
        }
    }
}
