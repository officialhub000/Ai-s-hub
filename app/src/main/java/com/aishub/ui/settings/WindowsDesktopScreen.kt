package com.aishub.ui.settings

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aishub.data.local.StorageSpace
import com.aishub.data.windows.PocketNt
import com.aishub.theme.QuotaGreen
import com.aishub.ui.components.bouncyVerticalScroll
import com.aishub.i18n.L
import kotlinx.coroutines.delay

/**
 * Settings → Windows desktop: Windows 11 runs right inside Ai'sHub through the built-in engine (based on
 * PocketNT, vendored in `pocketnt/` — see its NOTICE.md), the same way the X11 desktops run here. The
 * engine ships in the arm64 builds; its first launch downloads Windows itself (about 14 GB) and sets it
 * up. There is nothing to install separately any more.
 */
@Composable
fun WindowsDesktopScreen(cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current

    var engine by remember { mutableStateOf(PocketNt.isInstalled(context)) }
    var ready by remember { mutableStateOf(PocketNt.windowsReady(context)) }
    var freeBytes by remember { mutableStateOf(StorageSpace.freeBytes(context.filesDir)) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }

    val arm64 = remember { PocketNt.isArm64() }

    LaunchedEffect(Unit) {
        // Windows may finish setting itself up (or be removed) while this page is open in the background
        while (true) {
            engine = PocketNt.isInstalled(context)
            ready = PocketNt.windowsReady(context)
            freeBytes = StorageSpace.freeBytes(context.filesDir)
            delay(4000)
        }
    }

    fun say(text: String, error: Boolean = false) {
        message = text
        messageError = error
    }

    fun openWindows() {
        if (!PocketNt.open(context)) say(L.settings.windows.notInBuild, error = true)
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
                    if (engine) WinPill(L.settings.windows.builtInBadge, QuotaGreen)
                }
                WinHint(L.settings.windows.introBody)
                Text(L.settings.windows.noVirtualMachine, fontSize = 12.sp, color = QuotaGreen)
                if (engine) {
                    Button(onClick = ::openWindows) {
                        Icon(Icons.Outlined.DesktopWindows, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(L.settings.windows.openWindows)
                    }
                } else {
                    WinHint(L.settings.windows.notInBuild)
                }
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

        // Step 1: the built-in engine itself (nothing to download or install)
        WinStepCard(
            1, L.settings.windows.pocketntApp,
            if (engine) L.common.installed else null,
            cardBg, cardBorder
        ) {
            WinHint(L.settings.windows.step1Body)
            if (engine) {
                WinMono(L.settings.windows.engineMono)
                Button(onClick = ::openWindows) {
                    Icon(Icons.Outlined.DesktopWindows, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(L.settings.windows.openWindows)
                }
            }
        }

        // Step 2: what happens the first time Windows opens (it sets itself up)
        WinStepCard(2, L.settings.windows.firstLaunch, null, cardBg, cardBorder) {
            WinHint(L.settings.windows.step2Body)
            if (ready) {
                Text(L.settings.windows.windowsReady, fontSize = 12.5.sp, color = QuotaGreen)
            }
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

        // Step 3: Windows is also one of the X11 desktop picker's desktops
        WinStepCard(3, L.settings.windows.onX11Desktop, null, cardBg, cardBorder) {
            WinHint(L.settings.windows.step3Body)
        }

        WinHint(L.settings.windows.basedOn)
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
