package com.swiftrec.recorder.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.swiftrec.recorder.R
import com.swiftrec.recorder.engine.OutputHandle
import com.swiftrec.recorder.engine.ScreenCaptureEngine
import com.swiftrec.recorder.model.RecorderPrefs
import com.swiftrec.recorder.ui.MainActivity

class ScreenRecorderService : Service() {

    companion object {
        const val ACTION_START = "com.swiftrec.recorder.ACTION_START"
        const val ACTION_PAUSE_RESUME = "com.swiftrec.recorder.ACTION_PAUSE_RESUME"
        const val ACTION_STOP = "com.swiftrec.recorder.ACTION_STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_RECORDING = "swiftrec_recording"
        private const val CHANNEL_SAVED = "swiftrec_saved"
        private const val NOTIF_ID_RECORDING = 1001
        private const val NOTIF_ID_SAVED = 1002

        fun startRecording(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenRecorderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun togglePauseResume(context: Context) {
            val intent = Intent(context, ScreenRecorderService::class.java).apply {
                action = ACTION_PAUSE_RESUME
            }
            context.startService(intent)
        }

        fun stopRecording(context: Context) {
            val intent = Intent(context, ScreenRecorderService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var engine: ScreenCaptureEngine? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recordingStartClockMs = 0L
    private var accumulatedElapsedMs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (RecorderState.state.value.status == CaptureStatus.RECORDING) {
                val now = SystemClock.elapsedRealtime()
                val elapsed = accumulatedElapsedMs + (now - recordingStartClockMs)
                RecorderState.update(CaptureStatus.RECORDING, elapsedMs = elapsed)
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_PAUSE_RESUME -> handlePauseResume()
            ACTION_STOP -> handleStop()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (engine != null) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultData == null) {
            stopSelf()
            return
        }

        val settings = RecorderPrefs.load(this)
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val effectiveSettings = if (settings.audioMode.needsRecordAudioPermission() && !hasMicPerm) {
            settings.copy(audioMode = com.swiftrec.recorder.model.AudioMode.NONE)
        } else {
            settings
        }

        // Start foreground BEFORE calling getMediaProjection (required on Android 14+)
        val fgsType = computeForegroundServiceType(effectiveSettings.audioMode.needsRecordAudioPermission())
        val notification = buildRecordingNotification(
            isPaused = false,
            audioLabel = effectiveSettings.audioMode.label,
            qualityLabel = "${effectiveSettings.quality.label} · ${effectiveSettings.fps}fps"
        )
        startForeground(NOTIF_ID_RECORDING, notification, fgsType)

        try {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                abortWithError("Screen capture permission denied")
                return
            }

            val captureEngine = ScreenCaptureEngine(
                context = applicationContext,
                mediaProjection = projection,
                settings = effectiveSettings,
                onUnexpectedStop = { err ->
                    mainHandler.post { handleStop(err) }
                }
            )
            captureEngine.start()
            engine = captureEngine

            accumulatedElapsedMs = 0L
            recordingStartClockMs = SystemClock.elapsedRealtime()
            RecorderState.update(CaptureStatus.RECORDING, elapsedMs = 0L)
            mainHandler.removeCallbacks(timerRunnable)
            mainHandler.postDelayed(timerRunnable, 500L)
            refreshQuickSettingsTile()
        } catch (t: Throwable) {
            abortWithError(t.message ?: "Failed to start recording")
        }
    }

    private fun handlePauseResume() {
        val currentEngine = engine ?: return
        val settings = RecorderPrefs.load(this)
        val qualityLabel = "${settings.quality.label} · ${settings.fps}fps"

        if (!RecorderState.isPaused) {
            currentEngine.pause()
            accumulatedElapsedMs += (SystemClock.elapsedRealtime() - recordingStartClockMs)
            mainHandler.removeCallbacks(timerRunnable)
            RecorderState.update(CaptureStatus.PAUSED, elapsedMs = accumulatedElapsedMs)

            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                NOTIF_ID_RECORDING,
                buildRecordingNotification(true, settings.audioMode.label, qualityLabel)
            )
        } else {
            currentEngine.resume()
            recordingStartClockMs = SystemClock.elapsedRealtime()
            RecorderState.update(CaptureStatus.RECORDING, elapsedMs = accumulatedElapsedMs)
            mainHandler.postDelayed(timerRunnable, 500L)

            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                NOTIF_ID_RECORDING,
                buildRecordingNotification(false, settings.audioMode.label, qualityLabel)
            )
        }
        refreshQuickSettingsTile()
    }

    private fun handleStop(errorMessage: String? = null) {
        mainHandler.removeCallbacks(timerRunnable)
        val savedHandle = engine?.stop()
        engine = null

        RecorderState.update(CaptureStatus.IDLE, elapsedMs = 0L, error = errorMessage)
        refreshQuickSettingsTile()

        if (savedHandle != null) {
            postSavedNotification(savedHandle)
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun abortWithError(msg: String) {
        mainHandler.removeCallbacks(timerRunnable)
        engine?.stop(deleteOnFailure = true)
        engine = null
        RecorderState.update(CaptureStatus.IDLE, elapsedMs = 0L, error = msg)
        refreshQuickSettingsTile()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun computeForegroundServiceType(needsMicrophone: Boolean): Int {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && needsMicrophone) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return type
    }

    private fun buildRecordingNotification(
        isPaused: Boolean,
        audioLabel: String,
        qualityLabel: String
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pauseResumeIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_PAUSE_RESUME },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (isPaused) "Recording Paused" else "Recording Screen"
        val pauseLabel = if (isPaused) getString(R.string.btn_resume) else getString(R.string.btn_pause)
        val pauseIcon = if (isPaused) R.drawable.ic_lucide_play else R.drawable.ic_lucide_pause

        return NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_lucide_video)
            .setContentTitle(title)
            .setContentText("$qualityLabel • $audioLabel")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(!isPaused)
            .setWhen(System.currentTimeMillis() - accumulatedElapsedMs)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(pauseIcon, pauseLabel, pauseResumeIntent)
            .addAction(R.drawable.ic_lucide_square, "Stop", stopIntent)
            .build()
    }

    private fun postSavedNotification(handle: OutputHandle) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(handle.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, handle.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val sharePending = PendingIntent.getActivity(
            this,
            11,
            Intent.createChooser(shareIntent, "Share recording"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_SAVED)
            .setSmallIcon(R.drawable.ic_lucide_video)
            .setContentTitle("Recording Saved")
            .setContentText(handle.displayName)
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .addAction(R.drawable.ic_lucide_play, "Play", openPending)
            .addAction(R.drawable.ic_lucide_share, "Share", sharePending)
            .build()

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID_SAVED, notification)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)

        val recChannel = NotificationChannel(
            CHANNEL_RECORDING,
            getString(R.string.notif_channel_recording),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent recording timer and pause/stop controls"
            setShowBadge(false)
        }

        val savedChannel = NotificationChannel(
            CHANNEL_SAVED,
            getString(R.string.notif_channel_saved),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications when screen recordings finish saving"
        }

        nm.createNotificationChannel(recChannel)
        nm.createNotificationChannel(savedChannel)
    }

    private fun refreshQuickSettingsTile() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, RecorderTileService::class.java)
            )
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(timerRunnable)
        engine?.stop()
        engine = null
        super.onDestroy()
    }
}
