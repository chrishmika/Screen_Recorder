package com.swiftrec.recorder.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.swiftrec.recorder.ui.QuickStartActivity

class RecorderTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi()
    }

    override fun onClick() {
        super.onClick()
        if (RecorderState.isActive) {
            ScreenRecorderService.stopRecording(applicationContext)
            syncTileUi()
        } else {
            launchCapturePrompt()
        }
    }

    private fun launchCapturePrompt() {
        val intent = Intent(this, QuickStartActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                200,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTileUi() {
        val tile = qsTile ?: return
        val status = RecorderState.state.value.status

        tile.state = when (status) {
            CaptureStatus.IDLE -> Tile.STATE_INACTIVE
            CaptureStatus.RECORDING, CaptureStatus.PAUSED -> Tile.STATE_ACTIVE
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (status) {
                CaptureStatus.IDLE -> "Tap to start"
                CaptureStatus.RECORDING -> "Recording"
                CaptureStatus.PAUSED -> "Paused"
            }
        }
        tile.updateTile()
    }
}
