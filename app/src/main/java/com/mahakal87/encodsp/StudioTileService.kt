package com.mahakal87.encodsp

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class StudioTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val preferences = getSharedPreferences(
            LocalPlaybackService.PREFERENCES_NAME,
            MODE_PRIVATE,
        )
        val enabled = !preferences.getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true)
        preferences.edit().putBoolean(LocalPlaybackService.KEY_DSP_ENABLED, enabled).apply()
        NativeAudioEngine.setDspEnabled(enabled)
        updateTileState()
    }

    private fun updateTileState() {
        val preferences = getSharedPreferences(
            LocalPlaybackService.PREFERENCES_NAME,
            MODE_PRIVATE,
        )
        val enabled = preferences.getBoolean(LocalPlaybackService.KEY_DSP_ENABLED, true)
        qsTile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        qsTile.label = "EncoDSP: On/Off"
        qsTile.subtitle = preferences.getString(
            LocalPlaybackService.KEY_ACTIVE_PRESET,
            "₹25K Flagship Reference",
        )
        qsTile.contentDescription = "EncoDSP ${if (enabled) "on" else "off"}"
        qsTile.updateTile()
    }
}
