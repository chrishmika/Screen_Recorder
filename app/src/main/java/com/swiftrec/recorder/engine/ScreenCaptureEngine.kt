package com.swiftrec.recorder.engine

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import com.swiftrec.recorder.model.AudioMode
import com.swiftrec.recorder.model.RecordingSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.roundToInt

class ScreenCaptureEngine(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val settings: RecordingSettings,
    private val onUnexpectedStop: (String?) -> Unit
) {
    companion object {
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val SAMPLE_RATE = 44100
        private const val AUDIO_BITRATE = 128_000
        private const val AUDIO_CHANNELS = 2
        private const val TIMEOUT_US = 10_000L
    }

    private var outputHandle: OutputHandle? = null
    private var mediaMuxer: MediaMuxer? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var sysAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null

    private val muxerLock = Any()
    @Volatile private var videoTrackIndex = -1
    @Volatile private var audioTrackIndex = -1
    @Volatile private var muxerStarted = false

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)

    @Volatile private var pauseStartUs = 0L
    @Volatile private var totalPausedUs = 0L
    @Volatile private var lastVideoPtsUs = -1L
    @Volatile private var lastAudioPtsUs = -1L

    private var videoDrainThread: Thread? = null
    private var audioCaptureThread: Thread? = null
    private var audioDrainThread: Thread? = null

    private val audioEnabled: Boolean
        get() = settings.audioMode != AudioMode.NONE

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (isRunning.get()) {
                onUnexpectedStop(null)
            }
        }
    }

    fun start(): OutputHandle {
        val (width, height, dpi) = resolveVideoDimensions()
        val handle = OutputTargetFactory.create(context, settings.customTreeUri)
        outputHandle = handle

        try {
            mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val muxer = MediaMuxer(handle.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mediaMuxer = muxer

            // Configure Hardware Video Encoder (H.264)
            val videoFormat = MediaFormat.createVideoFormat(VIDEO_MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, settings.quality.bitrateBps(settings.fps))
                setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            }
            val vCodec = MediaCodec.createEncoderByType(VIDEO_MIME)
            vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = vCodec.createInputSurface()
            vCodec.start()
            videoEncoder = vCodec
            inputSurface = surface

            // Configure AAC Audio Encoder + AudioRecord(s) if requested
            if (audioEnabled) {
                setupAudioPipeline()
            }

            // Create VirtualDisplay feeding directly into hardware encoder surface
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "SwiftRecDisplay",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            isRunning.set(true)
            startWorkerThreads()
            return handle
        } catch (t: Throwable) {
            stop(deleteOnFailure = true)
            throw t
        }
    }

    fun pause() {
        if (!isRunning.get() || isPaused.get()) return
        pauseStartUs = System.nanoTime() / 1000L
        isPaused.set(true)
        // Detach surface so no new video frames render while paused
        runCatching { virtualDisplay?.surface = null }
    }

    fun resume() {
        if (!isRunning.get() || !isPaused.get()) return
        val pausedDelta = (System.nanoTime() / 1000L) - pauseStartUs
        if (pausedDelta > 0) {
            totalPausedUs += pausedDelta
        }
        isPaused.set(false)
        runCatching { virtualDisplay?.surface = inputSurface }
        requestVideoSyncFrame()
    }

    fun stop(deleteOnFailure: Boolean = false): OutputHandle? {
        val wasRunning = isRunning.getAndSet(false)
        isPaused.set(false)

        if (wasRunning) {
            runCatching { videoEncoder?.signalEndOfInputStream() }
        }

        runCatching { audioCaptureThread?.join(1500) }
        runCatching { audioDrainThread?.join(1500) }
        runCatching { videoDrainThread?.join(1500) }

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection.stop() }

        runCatching { sysAudioRecord?.stop(); sysAudioRecord?.release() }
        sysAudioRecord = null
        runCatching { micAudioRecord?.stop(); micAudioRecord?.release() }
        micAudioRecord = null

        runCatching { videoEncoder?.stop(); videoEncoder?.release() }
        videoEncoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { audioEncoder?.stop(); audioEncoder?.release() }
        audioEncoder = null

        var muxSuccess = false
        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching {
                    mediaMuxer?.stop()
                    muxSuccess = true
                }
            }
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
        }

        val handle = outputHandle
        outputHandle = null
        if (handle != null) {
            OutputTargetFactory.finalizeOutput(context, handle, success = muxSuccess && !deleteOnFailure)
        }
        return if (muxSuccess && !deleteOnFailure) handle else null
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline() {
        val audioFormat = MediaFormat.createAudioFormat(AUDIO_MIME, SAMPLE_RATE, AUDIO_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val aCodec = MediaCodec.createEncoderByType(AUDIO_MIME)
        aCodec.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aCodec.start()
        audioEncoder = aCodec

        val stereoMinBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val monoMinBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        if (settings.audioMode == AudioMode.SYSTEM || settings.audioMode == AudioMode.BOTH) {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val sysFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            sysAudioRecord = AudioRecord.Builder()
                .setAudioFormat(sysFormat)
                .setBufferSizeInBytes(stereoMinBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        }

        if (settings.audioMode == AudioMode.MIC || settings.audioMode == AudioMode.BOTH) {
            val micFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            micAudioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(micFormat)
                .setBufferSizeInBytes(monoMinBuf * 2)
                .build()
        }
    }

    private fun startWorkerThreads() {
        videoDrainThread = thread(name = "SwiftRec-VideoDrain", priority = Thread.MAX_PRIORITY) {
            drainVideoEncoder()
        }

        if (audioEnabled) {
            audioDrainThread = thread(name = "SwiftRec-AudioDrain") {
                drainAudioEncoder()
            }
            audioCaptureThread = thread(name = "SwiftRec-AudioCapture", priority = Thread.MAX_PRIORITY) {
                captureAndFeedAudio()
            }
        }
    }

    private fun drainVideoEncoder() {
        val codec = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            } catch (_: Throwable) {
                break
            }

            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRunning.get()) break
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex == -1) {
                            videoTrackIndex = mediaMuxer?.addTrack(codec.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                }
                index >= 0 -> {
                    val encodedData = codec.getOutputBuffer(index)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        if (!isPaused.get()) {
                            synchronized(muxerLock) {
                                if (muxerStarted && videoTrackIndex != -1) {
                                    var pts = bufferInfo.presentationTimeUs - totalPausedUs
                                    if (pts <= lastVideoPtsUs) {
                                        pts = lastVideoPtsUs + 1_000L
                                    }
                                    lastVideoPtsUs = pts
                                    bufferInfo.presentationTimeUs = pts

                                    encodedData.position(bufferInfo.offset)
                                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                    runCatching {
                                        mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                    }
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun captureAndFeedAudio() {
        val codec = audioEncoder ?: return
        val sysRec = sysAudioRecord
        val micRec = micAudioRecord

        // 1024 stereo frames per AAC packet = 2048 shorts (4096 bytes stereo) or 1024 shorts (2048 bytes mono)
        val framesPerChunk = 1024
        val stereoShorts = ShortArray(framesPerChunk * 2)
        val monoShorts = ShortArray(framesPerChunk)
        val outBytes = ByteArray(framesPerChunk * 2 * 2)
        val outByteBuffer = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)

        runCatching { sysRec?.startRecording() }
        runCatching { micRec?.startRecording() }

        var totalSamplesEncoded = 0L

        while (isRunning.get()) {
            var sysCount = 0
            var micCount = 0

            if (micRec != null) {
                micCount = micRec.read(monoShorts, 0, monoShorts.size, AudioRecord.READ_BLOCKING)
            }
            if (sysRec != null) {
                val readMode = if (settings.audioMode == AudioMode.BOTH) {
                    AudioRecord.READ_NON_BLOCKING
                } else {
                    AudioRecord.READ_BLOCKING
                }
                sysCount = sysRec.read(stereoShorts, 0, stereoShorts.size, readMode)
            }

            if (isPaused.get()) {
                continue
            }

            if (sysCount <= 0 && micCount <= 0) continue

            val frames = when (settings.audioMode) {
                AudioMode.SYSTEM -> (sysCount / 2).coerceAtLeast(0)
                AudioMode.MIC -> micCount.coerceAtLeast(0)
                AudioMode.BOTH -> micCount.coerceAtLeast(0)
                AudioMode.NONE -> 0
            }
            if (frames <= 0) continue

            outByteBuffer.clear()
            for (i in 0 until frames) {
                val (left, right) = when (settings.audioMode) {
                    AudioMode.SYSTEM -> {
                        val l = stereoShorts[i * 2].toInt()
                        val r = stereoShorts[i * 2 + 1].toInt()
                        l to r
                    }
                    AudioMode.MIC -> {
                        val m = monoShorts[i].toInt()
                        m to m
                    }
                    AudioMode.BOTH -> {
                        val sL = if (sysCount > i * 2) stereoShorts[i * 2].toInt() else 0
                        val sR = if (sysCount > i * 2 + 1) stereoShorts[i * 2 + 1].toInt() else 0
                        val m = if (micCount > i) monoShorts[i].toInt() else 0
                        // Mix with soft clipping protection
                        val mixedL = (sL + m).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        val mixedR = (sR + m).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        mixedL to mixedR
                    }
                    AudioMode.NONE -> 0 to 0
                }
                outByteBuffer.putShort(left.toShort())
                outByteBuffer.putShort(right.toShort())
            }

            val bytesToWrite = frames * 4
            val inputIndex = try {
                codec.dequeueInputBuffer(TIMEOUT_US)
            } catch (_: Throwable) {
                break
            }
            if (inputIndex >= 0) {
                val inputBuf = codec.getInputBuffer(inputIndex)
                if (inputBuf != null) {
                    inputBuf.clear()
                    val copyLen = min(bytesToWrite, inputBuf.remaining())
                    inputBuf.put(outBytes, 0, copyLen)
                    val ptsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                    totalSamplesEncoded += frames
                    codec.queueInputBuffer(inputIndex, 0, copyLen, ptsUs, 0)
                }
            }
        }

        // Signal Audio EOS
        runCatching {
            val eosIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (eosIndex >= 0) {
                val ptsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                codec.queueInputBuffer(eosIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }
    }

    private fun drainAudioEncoder() {
        val codec = audioEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            } catch (_: Throwable) {
                break
            }

            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRunning.get()) break
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (audioTrackIndex == -1) {
                            audioTrackIndex = mediaMuxer?.addTrack(codec.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                }
                index >= 0 -> {
                    val encodedData = codec.getOutputBuffer(index)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex != -1) {
                                var pts = bufferInfo.presentationTimeUs
                                if (pts <= lastAudioPtsUs) {
                                    pts = lastAudioPtsUs + 1_000L
                                }
                                lastAudioPtsUs = pts
                                bufferInfo.presentationTimeUs = pts

                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                runCatching {
                                    mediaMuxer?.writeSampleData(audioTrackIndex, encodedData, bufferInfo)
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun tryStartMuxerLocked() {
        if (muxerStarted) return
        val ready = if (audioEnabled) {
            videoTrackIndex != -1 && audioTrackIndex != -1
        } else {
            videoTrackIndex != -1
        }
        if (ready) {
            mediaMuxer?.start()
            muxerStarted = true
            requestVideoSyncFrame()
        }
    }

    private fun requestVideoSyncFrame() {
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            videoEncoder?.setParameters(params)
        }
    }

    private fun resolveVideoDimensions(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = context.resources.displayMetrics.densityDpi

        val rawW: Int
        val rawH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
        } else {
            val metrics = context.resources.displayMetrics
            rawW = metrics.widthPixels
            rawH = metrics.heightPixels
        }

        val targetShortEdge = settings.quality.shortEdgePx
        val shortEdge = min(rawW, rawH)
        val scale = if (targetShortEdge == 0 || targetShortEdge >= shortEdge) {
            1.0f
        } else {
            targetShortEdge.toFloat() / shortEdge.toFloat()
        }

        // Align to multiples of 16 for universal hardware H.264 encoder compatibility
        val alignedW = (((rawW * scale).roundToInt() / 16) * 16).coerceAtLeast(320)
        val alignedH = (((rawH * scale).roundToInt() / 16) * 16).coerceAtLeast(320)
        return Triple(alignedW, alignedH, dpi)
    }
}
