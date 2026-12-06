package com.heshan.tvsraider

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class BikeTile : TileService() {
    companion object {
        fun refresh(context: Context) {
            try {
                TileService.requestListeningState(context, ComponentName(context, BikeTile::class.java))
            } catch (_: SecurityException) {
                // The OS may decline updates when the tile is unavailable.
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val bike = BikeService.instance
        qsTile?.apply {
            state = if (bike?.isActive() == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) subtitle = when {
                bike?.isReady() == true -> "Connected"
                bike?.isActive() == true -> "Connecting"
                else -> "Connect bike"
            }
            updateTile()
        }
    }

    @Suppress("DEPRECATION")
    override fun onClick() {
        val service = Intent(this, BikeService::class.java)
        try {
            if (BikeService.instance?.isActive() == true) {
                startService(service.setAction(BikeService.ACTION_DISCONNECT))
                return
            }
            val adapter = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled == true && !BikeService.prefs(this).getString("mac", "").isNullOrEmpty()) {
                startForegroundService(service.setAction(BikeService.ACTION_CONNECT))
                return
            }
        } catch (_: IllegalStateException) {
            // Open the app so connection can be started in the foreground.
        } catch (_: SecurityException) {
            // The app handles Bluetooth permissions and pairing.
        }
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(open)
        }
    }
}
