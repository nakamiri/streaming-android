package com.reaream.app.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.DEFAULT_AUTO_RECONNECT_ATTEMPTS
import com.reaream.app.data.model.DEFAULT_AUTO_RECONNECT_DELAY_SECONDS
import com.reaream.app.data.model.StreamProtocol
import com.reaream.app.data.model.VideoCodec
import com.reaream.app.data.model.WidgetSettings
import com.reaream.app.data.model.clampAutoReconnectAttempts
import com.reaream.app.data.model.clampAutoReconnectDelaySeconds
import com.reaream.app.data.model.startValidationError
import com.reaream.app.streaming.gl.GlStreamPipeline
import com.reaream.app.streaming.protocol.RtmpConnection
import com.reaream.app.streaming.protocol.SrtConnection
import com.reaream.app.streaming.protocol.StreamConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class StreamingEngine {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val shutdownMutex = Mutex()

    private val _state = MutableStateFlow(StreamState())
    val state: StateFlow<StreamState> = _state.asStateFlow()

    val widgetRenderer = WidgetRenderer()
    val widgetSettingsRef = AtomicReference(WidgetSettings())

    /** GL pipeline — created at construction, alive for the app lifetime. */
    val glPipeline = GlStreamPipeline(widgetRenderer, widgetSettingsRef)

    @Volatile private var videoEncoder: MediaCodec? = null
    @Volatile private var videoEncoderSurface: Surface? = null
    private var audioEncoder: MediaCodec? = null
    @Volatile private var connection: StreamConnection? = null
    private var currentConfig: StreamConfig? = null
    private var videoOutputJob: Job? = null
    private var statsJob: Job? = null
    private var reconnectJob: Job? = null
    private var pendingAudioPcm = PcmFrameBuffer(AUDIO_AAC_FRAME_BYTES)

    /**
     * Channels of the PCM passed to [onAudioData] and of the outgoing AAC (1 or 2).
     * Read when a stream starts; set it to match AudioCapture.outputChannels first.
     */
    @Volatile
    var audioChannelCount: Int = 1
        set(value) {
            require(value == 1 || value == 2) { "Unsupported channel count $value" }
            field = value
        }
    private var sessionAudioChannels = 1
    private var latestVideoCodecConfig: ByteArray? = null

    private var startTimeNanos: Long = 0L
    private val audioClock = StreamClockAligner()
    private val videoClock = StreamClockAligner()
    // Guards the audio encoder and its PCM buffer: the audio thread encodes while the UI thread can replace it.
    private val audioEncoderLock = Any()
    private var videoNeedsKeyFrame = false
    private var lastSyncFrameRequestNanos = 0L
    private var pendingAudioPresentationTimeUs: Long = 0L
    private val totalBytesSent = AtomicLong(0L)

    private var configuredBitrateKbps: Int = 0
    private val adaptiveBitrate = AdaptiveBitrateController()
    private var manualThermalMitigation: Boolean = false
    private val thermalPolicy = ThermalPolicy(THERMAL_RELEASE_HOLD_NS)
    private var secondsSinceThermalKeyFrame = 0

    /** PowerManager.THERMAL_STATUS_* of the device; the owner keeps it current. */
    @Volatile
    var deviceThermalStatus: Int = 0
    private val thermalMitigationEnabled: Boolean
        get() = manualThermalMitigation || thermalPolicy.level != ThermalLevel.NORMAL

    private val videoFramesSentThisSecond = AtomicInteger(0)
    private val audioLevels = AudioLevelThrottle(AUDIO_LEVEL_INTERVAL_NS)
    private val videoFramesDroppedThisSecond = AtomicInteger(0)
    private val sessionVersion = AtomicInteger(0)

    data class StreamState(
        val isStreaming: Boolean = false,
        val isConnecting: Boolean = false,
        val bitrateKbps: Int = 0,
        val fps: Int = 0,
        val uptime: Long = 0L,
        val error: String? = null,
        val connectionQuality: ConnectionQuality = ConnectionQuality.UNKNOWN,
        val videoWidth: Int = 0,
        val videoHeight: Int = 0,
        val adaptiveBitrateKbps: Int = 0,
        val droppedFramesPerSec: Int = 0,
        val thermalMitigationEnabled: Boolean = false,
        /** The mitigation is on because the device is hot, whatever the user chose. */
        val thermalMitigationAutomatic: Boolean = false,
        /** Highest capture frame rate allowed while the device is too hot; 0 when there is no limit. */
        val captureFpsLimit: Int = 0,
        val inputAudioLevel: Float = 0f,
        val outputAudioLevel: Float = 0f,
        val reconnectAttempt: Int = 0,
        val reconnectMaxAttempts: Int = 0,
        /** "HW" or "SW": whether the video encoder runs on the media hardware. */
        val videoEncoderLabel: String? = null,
    )

    enum class ConnectionQuality { UNKNOWN, GOOD, FAIR, POOR }

    fun startStreaming(config: StreamConfig) {
        if (_state.value.isStreaming || _state.value.isConnecting) {
            Log.w(TAG, "Start ignored: streaming=${_state.value.isStreaming} connecting=${_state.value.isConnecting}")
            return
        }

        config.startValidationError()?.let {
            Log.w(TAG, "Start refused: $it")
            showError(it)
            return
        }

        val session = sessionVersion.incrementAndGet()
        Log.i(TAG, "Start: session=$session ${config.protocol} ${config.resolution} ${config.fps}fps")
        currentConfig = config
        sessionAudioChannels = audioChannelCount
        pendingAudioPcm = PcmFrameBuffer(AUDIO_AAC_FRAME_BYTES * sessionAudioChannels)
        configuredBitrateKbps = config.videoBitrate
        adaptiveBitrate.reset()
        manualThermalMitigation = false
        thermalPolicy.reset()
        totalBytesSent.set(0L)
        audioClock.reset()
        videoClock.reset()
        videoNeedsKeyFrame = false
        audioLevels.reset()
        videoFramesSentThisSecond.set(0)
        videoFramesDroppedThisSecond.set(0)
        latestVideoCodecConfig = null
        glPipeline.framesRendered.set(0)
        glPipeline.framesDropped.set(0)
        glPipeline.setDisplayPreviewFpsCapWhileEncoding(NORMAL_PREVIEW_FPS_WHILE_ENCODING)
        // Before the encoder can start: resetting the state afterwards would erase its size.
        _state.value = StreamState(isConnecting = true)
        glPipeline.onFirstFrameReady = { rotationDegrees ->
            if (isSessionActive(session)) {
                scope.launch { setupVideoEncoderForSurface(session, config, rotationDegrees) }
            }
        }

        scope.launch {
            try {
                setupAudioEncoder(config)
                // The encoder's orientation comes from the first camera frame, and onMetaData goes out once, at publish.
                val encoderStarted = withTimeoutOrNull(ENCODER_START_WAIT_MS) {
                    _state.first { it.videoWidth > 0 || !isSessionActive(session) }
                }
                if (!isSessionActive(session)) return@launch
                if (encoderStarted == null) {
                    // Without it the published size would be a guess the viewer keeps for the whole stream.
                    handleStartFailure(session, "映像の準備ができませんでした", null)
                    return@launch
                }
                val createdConnection = createConnection(config)
                connection = createdConnection
                announceEncoderSize(createdConnection, config.videoCodec)
                withTimeout(10_000L) { createdConnection.connect() }

                if (!isSessionActive(session)) {
                    Log.w(TAG, "Session $session was stopped while connecting")
                    try {
                        createdConnection.disconnect()
                    } catch (_: Exception) {
                    }
                    return@launch
                }

                Log.i(TAG, "Connected: session=$session")
                startTimeNanos = System.nanoTime()
                audioClock.reset()
                videoClock.reset()
                totalBytesSent.set(0L)
                _state.update { it.copy(isStreaming = true, isConnecting = false, error = null) }
                // The output loop already consumed the encoder's format while connecting.
                latestVideoCodecConfig?.let {
                    createdConnection.sendVideo(it, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                }

                ensureVideoOutputLoop(session)
                launchStatsUpdater(session)
            } catch (e: TimeoutCancellationException) {
                handleStartFailure(session, "接続がタイムアウトしました", e)
            } catch (e: Exception) {
                handleStartFailure(
                    session,
                    e.message?.takeIf { it.isNotBlank() }
                        ?: "接続に失敗しました: ${e.javaClass.simpleName}",
                    e,
                )
            }
        }
    }

    fun showError(message: String) {
        _state.update {
            if (it.isStreaming || it.isConnecting) it.copy(isConnecting = false, error = message) else StreamState(error = message)
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun toggleThermalMitigation() {
        // While the device is hot the mitigation stays on, so a tap must not flip the hidden manual choice.
        if (thermalPolicy.level != ThermalLevel.NORMAL) return
        setThermalMitigationEnabled(!manualThermalMitigation)
    }

    fun setThermalMitigationEnabled(enabled: Boolean) {
        manualThermalMitigation = enabled
        applyThermalMitigation()
    }

    /** Kept here, not read from the pipeline: the pipeline switches later, on its own thread. */
    @Volatile private var externalVideoSource = false

    /** The capture limit only applies to the camera, so it is worked out again when the video source changes. */
    fun onVideoSourceChanged(external: Boolean) {
        if (externalVideoSource == external) return
        externalVideoSource = external
        applyThermalMitigation()
    }

    private fun applyThermalMitigation() {
        val enabled = thermalMitigationEnabled
        val level = thermalPolicy.level
        glPipeline.setDisplayPreviewFpsCapWhileEncoding(
            if (enabled) THERMAL_PREVIEW_FPS_WHILE_ENCODING else NORMAL_PREVIEW_FPS_WHILE_ENCODING,
        )
        applyRequestedVideoBitrate(computeRequestedVideoBitrateKbps())
        _state.update { it.copy(
            adaptiveBitrateKbps = adaptiveBitrate.loweredKbps,
            thermalMitigationEnabled = enabled,
            thermalMitigationAutomatic = level != ThermalLevel.NORMAL,
            captureFpsLimit = thermalCaptureFpsLimit(level, externalVideoSource, currentConfig?.fps ?: 0),
        ) }
        Log.i(TAG, "Thermal mitigation ${if (enabled) "enabled" else "disabled"} (manual=$manualThermalMitigation level=$level)")
    }

    /** Only the camera can be slowed down: video received over RTMP arrives at the sender's rate. */
    private fun isCaptureFpsLimited(level: ThermalLevel): Boolean =
        thermalCaptureFpsLimit(level, externalVideoSource, currentConfig?.fps ?: 0) > 0

    private fun updateThermalLevel() {
        val status = deviceThermalStatus
        val before = thermalPolicy.level
        val after = thermalPolicy.update(status, System.nanoTime())
        if (after != before) {
            Log.w(TAG, "Thermal level $before -> $after at device thermal status $status")
            applyThermalMitigation()
        }
        // The encoder counts its key-frame interval in frames of the configured rate: at half the rate it doubles.
        if (isCaptureFpsLimited(after)) {
            if (++secondsSinceThermalKeyFrame >= KEY_FRAME_INTERVAL_SECONDS) {
                secondsSinceThermalKeyFrame = 0
                videoEncoder?.let(::requestVideoSyncFrame)
            }
        } else {
            secondsSinceThermalKeyFrame = 0
        }
    }

    fun stopStreaming() {
        if (!_state.value.isStreaming && !_state.value.isConnecting && currentConfig == null) return
        scope.launch { shutdownStreaming(null) }
    }

    fun getCurrentConfig(): StreamConfig? = currentConfig

    fun updateLiveStreamConfig(config: StreamConfig) {
        val previous = currentConfig
        currentConfig = config

        if (!_state.value.isStreaming && !_state.value.isConnecting) return

        configuredBitrateKbps = config.videoBitrate
        if (!config.adaptiveBitrate) {
            adaptiveBitrate.reset()
        }
        applyRequestedVideoBitrate(computeRequestedVideoBitrateKbps())

        if (previous?.audioBitrate != config.audioBitrate) {
            try {
                recreateAudioEncoder(config)
            } catch (e: Exception) {
                failStreaming(sessionVersion.get(), "音声ビットレートの更新に失敗しました", e)
            }
        }
    }

    fun onAudioData(buffer: ByteArray, presentationTimeUs: Long, inputLevel: Float, outputLevel: Float) {
        if (!_state.value.isStreaming) return
        // Every state change recomposes the stream screen, so levels are not published per audio buffer.
        audioLevels.offer(inputLevel, outputLevel) { input, output ->
            _state.update { if (it.isStreaming) it.copy(inputAudioLevel = input, outputAudioLevel = output) else it }
        }
        val relativeUs = audioClock.align(presentationTimeUs, streamTimeUs())
        try {
            synchronized(audioEncoderLock) {
                audioEncoder?.let { encoder ->
                    bufferAudioPcm(buffer, relativeUs)
                    drainAudioEncoderInput(encoder)
                    drainAudioEncoderOutput(encoder)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error encoding audio", e)
            if (_state.value.isStreaming) {
                failStreaming(sessionVersion.get(), "音声送信中にエラーが発生しました", e)
            }
        }
    }

    fun release() {
        runBlocking {
            shutdownStreaming(null)
        }
        glPipeline.release()
        widgetRenderer.release()
        scope.cancel()
    }

    private fun isSessionActive(session: Int): Boolean = sessionVersion.get() == session

    /** Microseconds since the connection was ready; video and audio timestamps both count from here. */
    private fun streamTimeUs(): Long = (System.nanoTime() - startTimeNanos) / 1000L

    private fun handleStartFailure(session: Int, message: String, cause: Throwable? = null) {
        if (!isSessionActive(session)) return
        if (cause != null) {
            Log.e(TAG, message, cause)
        } else {
            Log.e(TAG, message)
        }
        scope.launch { shutdownStreaming(message) }
    }

    private fun failStreaming(session: Int, message: String, cause: Throwable? = null) {
        if (!isSessionActive(session)) return
        if (cause != null) {
            Log.e(TAG, message, cause)
        } else {
            Log.e(TAG, message)
        }
        scope.launch { shutdownStreaming(message) }
    }

    private suspend fun setupVideoEncoderForSurface(
        session: Int,
        config: StreamConfig,
        rotationDegrees: Int,
    ) {
        if (!isSessionActive(session) || videoEncoder != null) return

        val isPortrait = rotationDegrees == 90 || rotationDegrees == 270
        val encW = if (isPortrait) {
            minOf(config.resolution.width, config.resolution.height)
        } else {
            maxOf(config.resolution.width, config.resolution.height)
        }
        val encH = if (isPortrait) {
            maxOf(config.resolution.width, config.resolution.height)
        } else {
            minOf(config.resolution.width, config.resolution.height)
        }

        val videoMime = when (config.videoCodec) {
            VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            VideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        }

        val videoFormat = MediaFormat.createVideoFormat(videoMime, encW, encH).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, computeRequestedVideoBitrateKbps() * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SECONDS)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(config.fps, 30))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }

        try {
            val (created, selected) = HardwareCodecs.create(videoMime, encoder = true, encW, encH) { codec ->
                codec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                try {
                    codec.start()
                } catch (e: Exception) {
                    surface.release()
                    throw e
                }
                codec to surface
            }
            val (encoder, encSurface) = created

            if (!isSessionActive(session)) {
                try {
                    encoder.stop()
                } catch (_: Exception) {
                }
                try {
                    encoder.release()
                } catch (_: Exception) {
                }
                try {
                    encSurface.release()
                } catch (_: Exception) {
                }
                return
            }

            videoEncoder = encoder
            videoEncoderSurface = encSurface
            glPipeline.attachEncoderSurfaceSync(encSurface, encW, encH)
            // State first: the start path reads it right after publishing its connection.
            _state.update { it.copy(videoWidth = encW, videoHeight = encH, videoEncoderLabel = selected.label) }
            connection?.updateVideoParameters(encW, encH, config.videoCodec)

            Log.i(
                TAG,
                "Video encoder started (Surface input): ${encW}x${encH}, ${config.videoBitrate}kbps " +
                    "(${selected.name}, ${selected.label})",
            )

            ensureVideoOutputLoop(session)
        } catch (e: Exception) {
            if (_state.value.isConnecting) {
                handleStartFailure(session, "映像エンコーダの初期化に失敗しました", e)
            } else {
                failStreaming(session, "映像エンコーダの初期化に失敗しました", e)
            }
        }
    }

    private fun ensureVideoOutputLoop(session: Int) {
        if (!isSessionActive(session) || videoEncoder == null) return
        if (videoOutputJob?.isActive == true) return

        // Runs while connecting and reconnecting too: an encoder nobody drains blocks the GL thread.
        videoOutputJob = scope.launch {
            val info = MediaCodec.BufferInfo()
            while (isSessionActive(session) && _state.value.let { it.isStreaming || it.isConnecting }) {
                val encoder = videoEncoder ?: break
                try {
                    when (val outputIndex = encoder.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            sendVideoCodecConfigFromFormat(encoder.outputFormat)
                        }
                        else -> if (outputIndex >= 0) {
                            val outputBuffer = encoder.getOutputBuffer(outputIndex)
                            if (outputBuffer != null && info.size > 0) {
                                val data = copyOutputBuffer(outputBuffer, info)
                                val isCodecConfig =
                                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                val target = connection?.takeIf { _state.value.isStreaming && it.isConnected }
                                val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                if (isCodecConfig) {
                                    latestVideoCodecConfig = data.copyOf()
                                    target?.sendVideo(data, 0L, info.flags)
                                } else if (target == null) {
                                    // Nothing to send to yet; the receiver must restart on a key frame.
                                    videoNeedsKeyFrame = true
                                } else if (videoNeedsKeyFrame && !isKeyFrame) {
                                    requestVideoSyncFrame(encoder)
                                } else {
                                    val timeUs = videoClock.align(info.presentationTimeUs, streamTimeUs())
                                    if (target.sendVideo(data, timeUs, info.flags)) {
                                        videoNeedsKeyFrame = false
                                        totalBytesSent.addAndGet(data.size.toLong())
                                        videoFramesSentThisSecond.incrementAndGet()
                                    } else {
                                        videoFramesDroppedThisSecond.incrementAndGet()
                                        // Frames after a lost one cannot be decoded, so hold them back until a key frame.
                                        videoNeedsKeyFrame = true
                                        requestVideoSyncFrame(encoder)
                                    }
                                }
                            }
                            encoder.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isSessionActive(session) && _state.value.isStreaming) {
                        failStreaming(session, "映像送信中にエラーが発生しました", e)
                    }
                    break
                }
            }
        }
    }

    private fun requestVideoSyncFrame(encoder: MediaCodec) {
        val now = System.nanoTime()
        if (now - lastSyncFrameRequestNanos < SYNC_FRAME_REQUEST_INTERVAL_NS) return
        lastSyncFrameRequestNanos = now
        try {
            encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            Log.w(TAG, "Sync frame request failed", e)
        }
    }

    private fun sendVideoCodecConfigFromFormat(format: MediaFormat) {
        val codecConfig = buildCodecConfigBuffer(format) ?: run {
            Log.w(TAG, "Encoder output format did not expose codec config buffers")
            return
        }
        latestVideoCodecConfig = codecConfig.copyOf()
        // While connecting there is nothing to send to; the start path sends the stored config.
        val target = connection?.takeIf { it.isConnected } ?: return
        if (!target.sendVideo(codecConfig, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
            Log.w(TAG, "Failed to send codec config from output format")
        }
    }

    private fun buildCodecConfigBuffer(format: MediaFormat): ByteArray? {
        val csdBuffers = listOfNotNull(
            format.getByteBuffer("csd-0")?.duplicate(),
            format.getByteBuffer("csd-1")?.duplicate(),
            format.getByteBuffer("csd-2")?.duplicate(),
        )
        if (csdBuffers.isEmpty()) return null

        val totalSize = csdBuffers.sumOf { 4 + it.remaining() }
        val out = ByteArray(totalSize)
        var offset = 0
        for (buffer in csdBuffers) {
            out[offset++] = 0
            out[offset++] = 0
            out[offset++] = 0
            out[offset++] = 1
            val size = buffer.remaining()
            buffer.get(out, offset, size)
            offset += size
        }
        return out
    }

    private fun copyOutputBuffer(buffer: ByteBuffer, info: MediaCodec.BufferInfo): ByteArray {
        val dup = buffer.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        return ByteArray(info.size).also { dup.get(it) }
    }

    private fun bufferAudioPcm(buffer: ByteArray, relativeUs: Long) {
        if (pendingAudioPcm.isEmpty()) {
            pendingAudioPresentationTimeUs = relativeUs
        }
        pendingAudioPcm.append(buffer)
    }

    private fun drainAudioEncoderInput(encoder: MediaCodec) {
        while (pendingAudioPcm.hasCompleteFrame()) {
            val inputIndex = encoder.dequeueInputBuffer(0)
            if (inputIndex < 0) break

            val inputBuffer = encoder.getInputBuffer(inputIndex) ?: break
            val frame = pendingAudioPcm.takeFrame() ?: break
            inputBuffer.clear()
            inputBuffer.put(frame)
            encoder.queueInputBuffer(
                inputIndex,
                0,
                frame.size,
                pendingAudioPresentationTimeUs,
                0,
            )
            pendingAudioPresentationTimeUs += audioSamplesToDurationUs(AUDIO_AAC_SAMPLES_PER_FRAME)
        }
    }

    private fun drainAudioEncoderOutput(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var outputIndex = encoder.dequeueOutputBuffer(info, 0)
        while (outputIndex >= 0) {
            val outputBuffer = encoder.getOutputBuffer(outputIndex)
            // RtmpClient builds the AudioSpecificConfig from setAudioInfo; this buffer would go out as an AAC frame.
            val isCodecConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (outputBuffer != null && info.size > 0 && !isCodecConfig) {
                val data = copyOutputBuffer(outputBuffer, info)
                if (connection?.sendAudio(data, info.presentationTimeUs, info.flags) == true) {
                    totalBytesSent.addAndGet(data.size.toLong())
                }
            }
            encoder.releaseOutputBuffer(outputIndex, false)
            outputIndex = encoder.dequeueOutputBuffer(info, 0)
        }
    }

    private fun setupAudioEncoder(config: StreamConfig) {
        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, sessionAudioChannels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, config.audioBitrate * 1000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun recreateAudioEncoder(config: StreamConfig) {
        synchronized(audioEncoderLock) {
            try {
                audioEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                audioEncoder?.release()
            } catch (_: Exception) {
            }
            audioEncoder = null
            pendingAudioPcm.clear()
            setupAudioEncoder(config)
        }
        Log.i(TAG, "Audio encoder updated: ${config.audioBitrate}kbps")
    }

    private fun createConnection(config: StreamConfig): StreamConnection {
        val url = buildStreamUrl(config)
        return when (config.protocol) {
            StreamProtocol.RTMP, StreamProtocol.RTMPS -> RtmpConnection(
                url = url,
                videoWidth = config.resolution.width,
                videoHeight = config.resolution.height,
                sampleRate = 44100,
                stereo = sessionAudioChannels == 2,
                fps = config.fps,
            )
            StreamProtocol.SRT -> SrtConnection(url, config.srtLatency)
            StreamProtocol.RIST -> throw UnsupportedOperationException("RIST 配信はまだ実装されていません。")
        }
    }

    /** RTMP announces the size in onMetaData once, at publish, so it must be set before connecting. */
    private fun announceEncoderSize(target: StreamConnection, codec: VideoCodec) {
        val current = _state.value
        if (current.videoWidth > 0 && current.videoHeight > 0) {
            target.updateVideoParameters(current.videoWidth, current.videoHeight, codec)
        }
    }

    private fun buildStreamUrl(config: StreamConfig): String {
        val base = config.url.trimEnd('/')
        return if (config.streamKey.isNotEmpty()) "$base/${config.streamKey}" else base
    }

    private fun releaseEncoders() {
        try {
            glPipeline.detachEncoderSurfaceSync()
        } catch (e: Exception) {
            // The encoders below must still be released and the state reset.
            Log.w(TAG, "Detaching the encoder surface failed", e)
        }

        try {
            videoEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Exception) {
        }
        videoEncoder = null

        try {
            videoEncoderSurface?.release()
        } catch (_: Exception) {
        }
        videoEncoderSurface = null

        synchronized(audioEncoderLock) {
            try {
                audioEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                audioEncoder?.release()
            } catch (_: Exception) {
            }
            audioEncoder = null
            pendingAudioPresentationTimeUs = 0L
            pendingAudioPcm.clear()
        }

        audioClock.reset()
        videoClock.reset()
        latestVideoCodecConfig = null
        configuredBitrateKbps = 0
        adaptiveBitrate.reset()
        manualThermalMitigation = false
        thermalPolicy.reset()
        videoFramesSentThisSecond.set(0)
        videoFramesDroppedThisSecond.set(0)
        glPipeline.framesRendered.set(0)
        glPipeline.framesDropped.set(0)
        glPipeline.setDisplayPreviewFpsCapWhileEncoding(NORMAL_PREVIEW_FPS_WHILE_ENCODING)
    }

    private fun launchStatsUpdater(session: Int) {
        statsJob?.cancel()
        statsJob = scope.launch {
            // A new connection counts from zero, and this loop is relaunched for each one.
            val initialStats = connection?.sendStats()
            var lastBytes = initialStats?.bytesSent ?: totalBytesSent.get()
            var lastQueueDrops = initialStats?.droppedFrames ?: 0L
            var secondsWithoutVideo = 0

            while (isSessionActive(session) && _state.value.isStreaming) {
                delay(1000)

                if (!isSessionActive(session) || !_state.value.isStreaming) break

                val currentConnection = connection
                if (currentConnection != null && !currentConnection.isConnected) {
                    if (currentConfig?.autoReconnect == true) {
                        beginReconnect(session)
                    } else {
                        failStreaming(session, "接続が切断されました")
                    }
                    break
                }

                secondsWithoutVideo = if (videoEncoder == null) secondsWithoutVideo + 1 else 0
                if (secondsWithoutVideo >= 5) {
                    failStreaming(session, "カメラ映像の開始に失敗しました")
                    break
                }

                val elapsed = (System.nanoTime() - startTimeNanos) / 1_000_000_000L
                val stats = currentConnection?.sendStats()
                val bytesNow = stats?.bytesSent ?: totalBytesSent.get()
                val bytesDelta = (bytesNow - lastBytes).coerceAtLeast(0L)
                lastBytes = bytesNow
                val bitrateKbps = ((bytesDelta * 8) / 1000).toInt()
                val queueDrops = stats?.let { (it.droppedFrames - lastQueueDrops).coerceAtLeast(0L).toInt() } ?: 0
                stats?.let { lastQueueDrops = it.droppedFrames }
                val fps = videoFramesSentThisSecond.getAndSet(0)
                val sendDropped = videoFramesDroppedThisSecond.getAndSet(0)
                val renderDropped = glPipeline.framesDropped.getAndSet(0)
                val dropped = sendDropped + renderDropped
                if (dropped > 0) {
                    Log.w(
                        TAG,
                        "Dropped frames in the last second: send=$sendDropped render=$renderDropped (sent $fps)" +
                            (stats?.let { " queue=${it.queuedFrames}/${it.queueCapacity}" } ?: ""),
                    )
                }
                updateThermalLevel()

                val quality = judgeConnectionQuality(
                    connected = currentConnection != null && currentConnection.isConnected,
                    sentKbps = bitrateKbps,
                    requestedKbps = computeRequestedVideoBitrateKbps(),
                    queueDrops = queueDrops,
                    queueUsage = stats?.takeIf { it.queueCapacity > 0 }?.let { it.queuedFrames.toFloat() / it.queueCapacity },
                )

                _state.update { it.copy(
                    bitrateKbps = bitrateKbps,
                    fps = fps,
                    droppedFramesPerSec = dropped,
                    uptime = elapsed,
                    connectionQuality = quality,
                    thermalMitigationEnabled = thermalMitigationEnabled,
                ) }

                val config = currentConfig
                if (config != null && config.adaptiveBitrate && configuredBitrateKbps > 0 && videoEncoder != null &&
                    adaptiveBitrate.onSecond(quality, configuredBitrateKbps)
                ) {
                    applyRequestedVideoBitrate(computeRequestedVideoBitrateKbps())
                    _state.update { it.copy(adaptiveBitrateKbps = adaptiveBitrate.loweredKbps) }
                }
            }
        }
    }

    private fun computeRequestedVideoBitrateKbps(): Int {
        return resolveRequestedVideoBitrateKbps(
            configuredBitrateKbps = configuredBitrateKbps,
            adaptiveBitrateKbps = adaptiveBitrate.loweredKbps,
            thermalMitigationEnabled = thermalMitigationEnabled,
        )
    }

    private fun applyRequestedVideoBitrate(targetKbps: Int) {
        if (targetKbps <= 0) return
        try {
            videoEncoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetKbps * 1000)
            })
            Log.i(TAG, "Video bitrate target set to ${targetKbps}kbps")
        } catch (e: Exception) {
            Log.w(TAG, "Video bitrate update failed", e)
        }
    }

    private fun beginReconnect(session: Int) {
        if (!isSessionActive(session) || reconnectJob?.isActive == true) return
        if (!_state.value.isStreaming) return

        reconnectJob = scope.launch {
            adaptiveBitrate.resetStreaks()
            var lastError = "接続が切断されました"
            val maxAttempts = currentConfig?.autoReconnectAttempts
                ?.clampAutoReconnectAttempts()
                ?: DEFAULT_AUTO_RECONNECT_ATTEMPTS
            val reconnectDelayMs = (currentConfig?.autoReconnectDelaySeconds
                ?.clampAutoReconnectDelaySeconds()
                ?: DEFAULT_AUTO_RECONNECT_DELAY_SECONDS) * 1000L

            val previousConnection = connection
            connection = null
            try {
                previousConnection?.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Error disconnecting before reconnect", e)
            }

            repeat(maxAttempts) { index ->
                if (!isSessionActive(session) || !_state.value.isStreaming) return@launch

                val attempt = index + 1
                _state.update { it.copy(
                    isConnecting = true,
                    error = null,
                    connectionQuality = ConnectionQuality.UNKNOWN,
                    reconnectAttempt = attempt,
                    reconnectMaxAttempts = maxAttempts,
                ) }

                if (attempt > 1) {
                    delay(reconnectDelayMs)
                }

                val reconnectConfig = currentConfig
                if (reconnectConfig == null) {
                    lastError = "再接続する配信設定が見つかりません"
                    return@repeat
                }

                try {
                    val createdConnection = createConnection(reconnectConfig)
                    announceEncoderSize(createdConnection, reconnectConfig.videoCodec)
                    withTimeout(10_000L) { createdConnection.connect() }

                    if (!isSessionActive(session) || !_state.value.isStreaming) {
                        try {
                            createdConnection.disconnect()
                        } catch (_: Exception) {
                        }
                        return@launch
                    }

                    connection = createdConnection
                    latestVideoCodecConfig?.let {
                        createdConnection.sendVideo(it, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    }
                    _state.update { it.copy(
                        isConnecting = false,
                        error = null,
                        connectionQuality = ConnectionQuality.UNKNOWN,
                        reconnectAttempt = 0,
                        reconnectMaxAttempts = 0,
                    ) }
                    launchStatsUpdater(session)
                    reconnectJob = null
                    Log.i(TAG, "Stream reconnected on attempt $attempt")
                    return@launch
                } catch (e: TimeoutCancellationException) {
                    lastError = "再接続がタイムアウトしました"
                    Log.w(TAG, "Reconnect attempt $attempt timed out", e)
                } catch (e: Exception) {
                    lastError = e.message?.takeIf { it.isNotBlank() }
                        ?: "再接続に失敗しました: ${e.javaClass.simpleName}"
                    Log.w(TAG, "Reconnect attempt $attempt failed", e)
                }
            }

            reconnectJob = null
            failStreaming(session, lastError)
        }
    }

    private suspend fun shutdownStreaming(error: String?) {
        Log.i(TAG, "Shutdown: error=$error")
        shutdownMutex.withLock {
            sessionVersion.incrementAndGet()

            val currentReconnectJob = reconnectJob
            reconnectJob = null
            if (currentReconnectJob != null) {
                currentReconnectJob.cancelAndJoin()
            }

            val outputJob = videoOutputJob
            videoOutputJob = null
            if (outputJob != null) {
                outputJob.cancelAndJoin()
            }

            val updaterJob = statsJob
            statsJob = null
            if (updaterJob != null) {
                updaterJob.cancelAndJoin()
            }

            val currentConnection = connection
            connection = null
            try {
                currentConnection?.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Error disconnecting stream connection", e)
            }

            releaseEncoders()
            currentConfig = null
            glPipeline.onFirstFrameReady = null
            _state.value = StreamState(error = error)
        }
    }

    companion object {
        private const val TAG = "StreamingEngine"
        private const val NORMAL_PREVIEW_FPS_WHILE_ENCODING = 30
        private const val THERMAL_PREVIEW_FPS_WHILE_ENCODING = 15
        private const val KEY_FRAME_INTERVAL_SECONDS = 2
        private const val ENCODER_START_WAIT_MS = 10_000L
        private const val THERMAL_RELEASE_HOLD_NS = 60_000_000_000L
        // Key frames are large; asking for them faster would add to the congestion that dropped the frame.
        private const val SYNC_FRAME_REQUEST_INTERVAL_NS = 1_000_000_000L
        private const val AUDIO_LEVEL_INTERVAL_NS = 100_000_000L
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_PCM_BYTES_PER_SAMPLE = 2
        private const val AUDIO_AAC_SAMPLES_PER_FRAME = 1024
        private const val AUDIO_AAC_FRAME_BYTES = AUDIO_AAC_SAMPLES_PER_FRAME * AUDIO_PCM_BYTES_PER_SAMPLE
    }
}

internal class PcmFrameBuffer(
    private val frameSize: Int,
) {
    private var data = ByteArray(frameSize * 4)
    private var start = 0
    private var size = 0

    fun isEmpty(): Boolean = size == 0

    fun hasCompleteFrame(): Boolean = size >= frameSize

    fun append(bytes: ByteArray) {
        ensureCapacity(size + bytes.size)
        bytes.copyInto(data, start + size)
        size += bytes.size
    }

    fun takeFrame(): ByteArray? {
        if (!hasCompleteFrame()) return null
        val frame = ByteArray(frameSize)
        if (start + frameSize <= data.size) {
            data.copyInto(frame, 0, start, start + frameSize)
        }
        start += frameSize
        size -= frameSize
        if (size == 0) {
            start = 0
        } else if (start >= data.size / 2) {
            data.copyInto(data, 0, start, start + size)
            start = 0
        }
        return frame
    }

    fun clear() {
        start = 0
        size = 0
    }

    private fun ensureCapacity(required: Int) {
        if (start > 0 && start + required > data.size) {
            data.copyInto(data, 0, start, start + size)
            start = 0
        }
        if (start + required <= data.size) return

        val newData = ByteArray(maxOf(required, data.size * 2))
        if (size > 0) data.copyInto(newData, 0, start, start + size)
        data = newData
        start = 0
    }
}

internal fun audioSamplesToDurationUs(samples: Int): Long {
    return samples * 1_000_000L / 44_100L
}

internal const val THERMAL_CAPTURE_FPS = 30

/** Capture frame rate to hold the camera to at [level], or 0 for no limit. */
internal fun thermalCaptureFpsLimit(level: ThermalLevel, externalSource: Boolean, configuredFps: Int): Int =
    if (level == ThermalLevel.LOW_FPS && !externalSource && configuredFps > THERMAL_CAPTURE_FPS) THERMAL_CAPTURE_FPS else 0

/**
 * [queueUsage] is the filled share of the connection's send queue, null when it has none.
 * [requestedKbps] is the encoder's current target, so a stream already lowered can still be judged GOOD.
 */
internal fun judgeConnectionQuality(
    connected: Boolean,
    sentKbps: Int,
    requestedKbps: Int,
    queueDrops: Int = 0,
    queueUsage: Float? = null,
): StreamingEngine.ConnectionQuality {
    if (!connected || sentKbps <= 0) return StreamingEngine.ConnectionQuality.POOR
    if (queueUsage != null) {
        // A VBR encoder undershoots on still scenes, so the sent bitrate says nothing while the queue is empty.
        return when {
            queueDrops > 0 || queueUsage >= QUEUE_USAGE_POOR -> StreamingEngine.ConnectionQuality.POOR
            queueUsage >= QUEUE_USAGE_FAIR -> StreamingEngine.ConnectionQuality.FAIR
            else -> StreamingEngine.ConnectionQuality.GOOD
        }
    }
    val ratio = if (requestedKbps > 0) sentKbps.toFloat() / requestedKbps else 1f
    return when {
        ratio < 0.4f -> StreamingEngine.ConnectionQuality.POOR
        ratio < 0.75f -> StreamingEngine.ConnectionQuality.FAIR
        else -> StreamingEngine.ConnectionQuality.GOOD
    }
}

/** RootEncoder's own hasCongestion() threshold. */
private const val QUEUE_USAGE_POOR = 0.2f
private const val QUEUE_USAGE_FAIR = 0.05f

/** Lowers the video bitrate after 3 POOR seconds in a row and raises it again after 10 GOOD ones. */
internal class AdaptiveBitrateController {
    /** The lowered bitrate in kbps; 0 while the configured bitrate applies. */
    var loweredKbps: Int = 0
        private set
    private var poorStreak = 0
    private var goodStreak = 0

    fun reset() {
        loweredKbps = 0
        resetStreaks()
    }

    fun resetStreaks() {
        poorStreak = 0
        goodStreak = 0
    }

    /** Feeds one second's quality; returns true when [loweredKbps] changed. */
    fun onSecond(quality: StreamingEngine.ConnectionQuality, configuredKbps: Int): Boolean {
        when (quality) {
            StreamingEngine.ConnectionQuality.POOR -> {
                poorStreak++
                goodStreak = 0
            }
            StreamingEngine.ConnectionQuality.GOOD -> {
                goodStreak++
                poorStreak = 0
            }
            else -> resetStreaks()
        }

        if (poorStreak >= POOR_SECONDS_TO_LOWER) {
            poorStreak = 0
            val current = if (loweredKbps > 0) loweredKbps else configuredKbps
            val reduced = maxOf((current * 0.75f).toInt(), (configuredKbps * 0.4f).toInt())
            if (reduced < current) {
                loweredKbps = reduced
                return true
            }
        }

        if (goodStreak >= GOOD_SECONDS_TO_RAISE && loweredKbps > 0) {
            goodStreak = 0
            val raised = minOf(configuredKbps, (loweredKbps * 1.5f).toInt())
            loweredKbps = if (raised >= configuredKbps) 0 else raised
            return true
        }
        return false
    }

    private companion object {
        const val POOR_SECONDS_TO_LOWER = 3
        const val GOOD_SECONDS_TO_RAISE = 10
    }
}

internal fun resolveRequestedVideoBitrateKbps(
    configuredBitrateKbps: Int,
    adaptiveBitrateKbps: Int = 0,
    thermalMitigationEnabled: Boolean,
): Int {
    if (configuredBitrateKbps <= 0) return 0

    var target = if (adaptiveBitrateKbps > 0) {
        adaptiveBitrateKbps.coerceAtMost(configuredBitrateKbps)
    } else {
        configuredBitrateKbps
    }

    if (thermalMitigationEnabled) {
        val thermalCap = maxOf((configuredBitrateKbps * 0.7f).toInt(), 2_500)
        target = minOf(target, thermalCap)
    }

    return target
}
