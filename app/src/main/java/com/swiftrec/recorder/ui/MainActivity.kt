package com.swiftrec.recorder.ui

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swiftrec.recorder.R
import com.swiftrec.recorder.databinding.ActivityMainBinding
import com.swiftrec.recorder.model.AudioMode
import com.swiftrec.recorder.model.QualityPreset
import com.swiftrec.recorder.model.RecorderPrefs
import com.swiftrec.recorder.service.CaptureStatus
import com.swiftrec.recorder.service.RecorderState
import com.swiftrec.recorder.service.RecorderTileService
import com.swiftrec.recorder.service.ScreenRecorderService
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        launchScreenCaptureConsent()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ScreenRecorderService.startRecording(applicationContext, result.resultCode, data)
            moveTaskToBack(true)
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { contentResolver.takePersistableUriPermission(uri, flags) }

            val doc = DocumentFile.fromTreeUri(this, uri)
            val label = doc?.name ?: uri.lastPathSegment ?: "Custom Folder"
            RecorderPrefs.setSaveLocation(this, uri, label)
            refreshSettingsUi()
            Toast.makeText(this, "Save folder updated: $label", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupListeners()
        refreshSettingsUi()
        observeRecorderState()
    }

    private fun setupListeners() {
        binding.btnRecordToggle.setOnClickListener {
            if (RecorderState.isActive) {
                ScreenRecorderService.stopRecording(applicationContext)
            } else {
                checkPermissionsAndStart()
            }
        }

        binding.btnPauseResume.setOnClickListener {
            ScreenRecorderService.togglePauseResume(applicationContext)
        }

        binding.chipGroupAudio.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val mode = when (id) {
                R.id.chipAudioNone -> AudioMode.NONE
                R.id.chipAudioMic -> AudioMode.MIC
                R.id.chipAudioSystem -> AudioMode.SYSTEM
                R.id.chipAudioBoth -> AudioMode.BOTH
                else -> AudioMode.SYSTEM
            }
            RecorderPrefs.setAudioMode(this, mode)
        }

        binding.chipGroupQuality.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val preset = when (id) {
                R.id.chipQuality480 -> QualityPreset.SD_480
                R.id.chipQuality720 -> QualityPreset.HD_720
                R.id.chipQuality1080 -> QualityPreset.FHD_1080
                R.id.chipQualityNative -> QualityPreset.NATIVE
                else -> QualityPreset.FHD_1080
            }
            RecorderPrefs.setQuality(this, preset)
            updateQualitySummary()
        }

        binding.chipGroupFps.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val fps = if (id == R.id.chipFps30) 30 else 60
            RecorderPrefs.setFps(this, fps)
            updateQualitySummary()
        }

        binding.cardSaveLocation.setOnClickListener {
            folderPickerLauncher.launch(null)
        }

        binding.btnResetLocation.setOnClickListener {
            RecorderPrefs.setSaveLocation(this, null, null)
            refreshSettingsUi()
            Toast.makeText(this, "Reset to Movies/SwiftRec", Toast.LENGTH_SHORT).show()
        }

        binding.btnAddTile.setOnClickListener {
            requestAddQuickSettingsTile()
        }
    }

    private fun refreshSettingsUi() {
        val settings = RecorderPrefs.load(this)

        binding.chipGroupAudio.check(
            when (settings.audioMode) {
                AudioMode.NONE -> R.id.chipAudioNone
                AudioMode.MIC -> R.id.chipAudioMic
                AudioMode.SYSTEM -> R.id.chipAudioSystem
                AudioMode.BOTH -> R.id.chipAudioBoth
            }
        )

        binding.chipGroupQuality.check(
            when (settings.quality) {
                QualityPreset.SD_480 -> R.id.chipQuality480
                QualityPreset.HD_720 -> R.id.chipQuality720
                QualityPreset.FHD_1080 -> R.id.chipQuality1080
                QualityPreset.NATIVE -> R.id.chipQualityNative
            }
        )

        binding.chipGroupFps.check(
            if (settings.fps == 30) R.id.chipFps30 else R.id.chipFps60
        )

        if (settings.customTreeUri != null && !settings.customLocationLabel.isNullOrBlank()) {
            binding.tvSaveLocation.text = "Custom: ${settings.customLocationLabel}"
            binding.btnResetLocation.visibility = View.VISIBLE
        } else {
            binding.tvSaveLocation.text = getString(R.string.default_save_location)
            binding.btnResetLocation.visibility = View.GONE
        }

        updateQualitySummary()
    }

    private fun updateQualitySummary() {
        val settings = RecorderPrefs.load(this)
        val mbps = settings.quality.bitrateBps(settings.fps) / 1_000_000.0
        binding.tvQualityDetails.text = String.format(
            Locale.US,
            "H.264 Hardware Encoder • %.1f Mbps • AAC 128 kbps • MP4",
            mbps
        )
    }

    private fun observeRecorderState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecorderState.state.collect { ui ->
                    binding.tvTimer.text = formatDuration(ui.elapsedMs)

                    val isIdle = ui.status == CaptureStatus.IDLE
                    setConfigControlsEnabled(isIdle)

                    when (ui.status) {
                        CaptureStatus.IDLE -> {
                            binding.tvStatus.text = getString(R.string.status_ready)
                            binding.tvStatus.setTextColor(getColor(R.color.text_secondary))
                            binding.btnRecordToggle.text = getString(R.string.btn_start)
                            binding.btnRecordToggle.setIconResource(R.drawable.ic_lucide_video)
                            binding.btnRecordToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_red))
                            binding.btnPauseResume.visibility = View.GONE
                        }
                        CaptureStatus.RECORDING -> {
                            binding.tvStatus.text = getString(R.string.status_recording)
                            binding.tvStatus.setTextColor(getColor(R.color.accent_red))
                            binding.btnRecordToggle.text = getString(R.string.btn_stop)
                            binding.btnRecordToggle.setIconResource(R.drawable.ic_lucide_square)
                            binding.btnRecordToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_red_dark))
                            binding.btnPauseResume.visibility = View.VISIBLE
                            binding.btnPauseResume.text = getString(R.string.btn_pause)
                            binding.btnPauseResume.setIconResource(R.drawable.ic_lucide_pause)
                        }
                        CaptureStatus.PAUSED -> {
                            binding.tvStatus.text = getString(R.string.status_paused)
                            binding.tvStatus.setTextColor(getColor(R.color.accent_amber))
                            binding.btnRecordToggle.text = getString(R.string.btn_stop)
                            binding.btnRecordToggle.setIconResource(R.drawable.ic_lucide_square)
                            binding.btnRecordToggle.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_red_dark))
                            binding.btnPauseResume.visibility = View.VISIBLE
                            binding.btnPauseResume.text = getString(R.string.btn_resume)
                            binding.btnPauseResume.setIconResource(R.drawable.ic_lucide_play)
                        }
                    }

                    if (!ui.lastError.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, ui.lastError, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun setConfigControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1.0f else 0.5f
        for (i in 0 until binding.chipGroupAudio.childCount) {
            binding.chipGroupAudio.getChildAt(i).isEnabled = enabled
        }
        for (i in 0 until binding.chipGroupQuality.childCount) {
            binding.chipGroupQuality.getChildAt(i).isEnabled = enabled
        }
        for (i in 0 until binding.chipGroupFps.childCount) {
            binding.chipGroupFps.getChildAt(i).isEnabled = enabled
        }
        binding.cardSaveLocation.isEnabled = enabled
        binding.cardSaveLocation.alpha = alpha
    }

    private fun checkPermissionsAndStart() {
        val settings = RecorderPrefs.load(this)
        val needed = mutableListOf<String>()

        if (settings.audioMode.needsRecordAudioPermission() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.RECORD_AUDIO
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            launchScreenCaptureConsent()
        }
    }

    private fun launchScreenCaptureConsent() {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpManager.createScreenCaptureIntent())
    }

    private fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusBarManager = getSystemService(StatusBarManager::class.java)
            statusBarManager.requestAddTileService(
                ComponentName(this, RecorderTileService::class.java),
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_lucide_video),
                mainExecutor
            ) { resultCode ->
                val msg = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Quick Settings tile added!"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Tile is already in Quick Settings"
                    else -> "Swipe down twice -> Edit -> drag 'Screen Record'"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(
                this,
                "Swipe down twice -> tap Edit (pencil) -> drag 'Screen Record' tile",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
