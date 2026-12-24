package com.audioshare.app.audio

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class AudioShareTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val running = AudioShareService.isRunning
        if (running) {
            val stopIntent = Intent(this, AudioShareService::class.java).apply {
                action = AudioShareService.ACTION_STOP
            }
            startService(stopIntent)
            updateTileState(active = false, subtitle = "已停止")
        } else {
            val startIntent = Intent(this, AudioShareService::class.java).apply {
                action = AudioShareService.ACTION_START_LAST
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(startIntent)
            } else {
                startService(startIntent)
            }
            updateTileState(active = true, subtitle = "正在连接...")
        }
    }

    private fun refreshTile() {
        val active = AudioShareService.isRunning
        val subtitle = when {
            AudioShareService.isPausedByFocus -> "已暂停"
            active && AudioShareService.isMuted -> "已静音"
            active -> AudioShareService.activeSubtitle.ifBlank { "正在收听" }
            else -> "点击开始"
        }
        updateTileState(active = active, subtitle = subtitle)
    }

    private fun updateTileState(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "AudioShare"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }
}
