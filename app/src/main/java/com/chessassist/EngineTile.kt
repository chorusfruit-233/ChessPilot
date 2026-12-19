package com.chessassist

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/** Optional user-added tile. Only AssistService owns the bridge and the engine. */
class EngineTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        render()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        try {
            AssistService.toggle(this)
        } catch (_: IllegalStateException) {
            // Some system builds restrict starting foreground services from a tile.
            render()
            Toast.makeText(this, R.string.tile_open_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val active = AssistService.active
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = getString(if (active) R.string.tile_running else R.string.tile_stopped)
        }
        tile.updateTile()
    }

    companion object {
        fun refresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, EngineTile::class.java))
            } catch (_: RuntimeException) {
                // A missing or restarting SystemUI should not affect the service.
            }
        }
    }
}
