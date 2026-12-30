package com.aishub.data.windows

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.aishub.R
import com.aishub.data.homescreen.HomeLinks
import com.aishub.i18n.L

/**
 * The "Windows" Quick Settings tile: one tap opens Windows 11 (PocketNT) from anywhere. PocketNT is its own app,
 * so the tap goes through AiShub's signed home link ([HomeLinks.Target.Windows]): PocketNT opens right away, or
 * AiShub shows its Windows desktop page while PocketNT is not installed yet.
 */
class WindowsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (PocketNt.isInstalled(this@WindowsTileService)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "Windows"
            icon = Icon.createWithResource(this@WindowsTileService, R.drawable.ic_home_windows)
            if (Build.VERSION.SDK_INT >= 29) subtitle = L.settings.windows.tileSubtitle
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val intent = HomeLinks.intent(this, HomeLinks.Target.Windows).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 78, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
