package com.swiftrec.recorder.model

import android.content.Context
import android.net.Uri

enum class AudioMode(val label: String) {
    NONE("Mute"),
    MIC("Microphone"),
    SYSTEM("System Audio"),
    BOTH("System + Mic");

    fun needsRecordAudioPermission(): Boolean = this != NONE
}

enum class QualityPreset(
    val label: String,
    val shortEdgePx: Int, // 0 = Native screen resolution
    val baseBitrateMbps: Int
) {
    SD_480("480p SD", 480, 3),
    HD_720("720p HD", 720, 6),
    FHD_1080("1080p FHD", 1080, 12),
    NATIVE("Native Max", 0, 16);

    fun bitrateBps(fps: Int): Int {
        val multiplier = if (fps >= 60) 1.4f else 1.0f
        return (baseBitrateMbps * 1_000_000 * multiplier).toInt()
    }
}

data class RecordingSettings(
    val audioMode: AudioMode,
    val quality: QualityPreset,
    val fps: Int,
    val customTreeUri: String?,
    val customLocationLabel: String?
)

object RecorderPrefs {
    private const val PREF_NAME = "swiftrec_prefs"
    private const val KEY_AUDIO = "audio_mode"
    private const val KEY_QUALITY = "quality_preset"
    private const val KEY_FPS = "fps"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_TREE_LABEL = "tree_label"

    fun load(context: Context): RecordingSettings {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val audio = runCatching {
            AudioMode.valueOf(p.getString(KEY_AUDIO, AudioMode.SYSTEM.name) ?: AudioMode.SYSTEM.name)
        }.getOrDefault(AudioMode.SYSTEM)

        val quality = runCatching {
            QualityPreset.valueOf(p.getString(KEY_QUALITY, QualityPreset.FHD_1080.name) ?: QualityPreset.FHD_1080.name)
        }.getOrDefault(QualityPreset.FHD_1080)

        val fps = p.getInt(KEY_FPS, 60).let { if (it == 30) 30 else 60 }
        return RecordingSettings(
            audioMode = audio,
            quality = quality,
            fps = fps,
            customTreeUri = p.getString(KEY_TREE_URI, null),
            customLocationLabel = p.getString(KEY_TREE_LABEL, null)
        )
    }

    fun setAudioMode(context: Context, mode: AudioMode) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_AUDIO, mode.name).apply()
    }

    fun setQuality(context: Context, preset: QualityPreset) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_QUALITY, preset.name).apply()
    }

    fun setFps(context: Context, fps: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_FPS, fps).apply()
    }

    fun setSaveLocation(context: Context, treeUri: Uri?, label: String?) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().apply {
            if (treeUri == null) {
                remove(KEY_TREE_URI)
                remove(KEY_TREE_LABEL)
            } else {
                putString(KEY_TREE_URI, treeUri.toString())
                putString(KEY_TREE_LABEL, label)
            }
        }.apply()
    }
}
