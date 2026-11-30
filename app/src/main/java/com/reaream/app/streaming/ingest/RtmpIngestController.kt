package com.reaream.app.streaming.ingest

import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Where decoded RTMP video goes (implemented by the GL pipeline). */
interface IngestVideoSink {
    /** Returns the Surface the decoder should render into, sized for the incoming stream. */
    fun acquireIngestSurface(width: Int, height: Int): Surface?

    /** Reports the real decoded picture size (after cropping). */
    fun onIngestSourceSize(width: Int, height: Int)

    /** Re-renders the last received picture so the outgoing stream keeps running. */
    fun renderHeldFrame()
}

data class RtmpIngestStatus(
    val phase: Phase = Phase.STOPPED,
    val port: Int = IngestAddresses.DEFAULT_PORT,
    val urls: List<String> = emptyList(),
    val clientAddress: String? = null,
    val streamName: String? = null,
    val videoDescription: String? = null,
    val audioDescription: String? = null,
    val receivedFps: Int = 0,
    val error: String? = null,
) {
    enum class Phase { STOPPED, WAITING, CONNECTED, RECEIVING, ERROR }
}

/**
 * Glue between the RTMP server, the MediaCodec decoders and the existing streaming
 * pipeline. Video is rendered into [videoSink]; audio PCM (44.1 kHz mono) goes to [onPcm].
 *
 * While no video arrives (camera not connected yet, Wi-Fi hiccup) the last picture is
 * re-rendered at a low rate so the outgoing YouTube stream does not stall.
 */
class RtmpIngestController(
    private val videoSink: IngestVideoSink,
    private val onPcm: (ByteArray) -> Unit,
    private val addressProvider: () -> List<IngestAddresses.InterfaceAddress> = ::systemInterfaceAddresses,
) : RtmpPublishListener, RtmpIngestServer.Callbacks {

    private val _status = MutableStateFlow(RtmpIngestStatus())
    val status: StateFlow<RtmpIngestStatus> = _status.asStateFlow()

    private var server: RtmpIngestServer? = null
    private var ticker: ScheduledExecutorService? = null
    private var port = IngestAddresses.DEFAULT_PORT
    private var decodeVideo = false
    private var decodeAudio = false

    private var metadata: StreamMetadata? = null
    private var videoDecoder: IngestVideoDecoder? = null
    /** Config whose decoder could not be created yet (e.g. camera still owned the Surface). */
    private var pendingVideoConfig: FlvVideoPacket.Config? = null
    private var audioDecoder: IngestAudioDecoder? = null
    private var sourceWidth = 0
    private var sourceHeight = 0
    private val reportedUnsupported = HashSet<String>()

    @Volatile private var lastVideoFrameNs = 0L
    @Volatile private var lastHeldFrameNs = 0L
    private val framesThisSecond = AtomicInteger(0)
    private var tickCount = 0

    val isRunning: Boolean
        @Synchronized get() = server != null

    /**
     * Starts (or reconfigures) the server.
     * @param decodeVideo render received video into the pipeline (video source = RTMP)
     * @param decodeAudio decode received audio and pass PCM on (audio input = RTMP)
     */
    @Synchronized
    fun start(port: Int, decodeVideo: Boolean, decodeAudio: Boolean) {
        val clamped = IngestAddresses.clampPort(port)
        if (server != null && clamped == this.port) {
            if (this.decodeVideo && !decodeVideo) releaseVideoDecoder()
            if (this.decodeAudio && !decodeAudio) releaseAudioDecoder()
            this.decodeVideo = decodeVideo
            this.decodeAudio = decodeAudio
            return
        }
        stop()
        this.port = clamped
        this.decodeVideo = decodeVideo
        this.decodeAudio = decodeAudio
        _status.value = RtmpIngestStatus(phase = RtmpIngestStatus.Phase.WAITING, port = clamped, urls = currentUrls())
        val newServer = RtmpIngestServer(clamped, this, this) { Log.d(TAG, it) }
        server = newServer
        newServer.start()
        ticker = Executors.newSingleThreadScheduledExecutor { Thread(it, "RtmpIngestTicker") }.also {
            it.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    fun stop() {
        ticker?.shutdownNow()
        ticker = null
        server?.stop()
        server = null
        releaseVideoDecoder()
        releaseAudioDecoder()
        metadata = null
        _status.value = RtmpIngestStatus(phase = RtmpIngestStatus.Phase.STOPPED, port = port)
    }

    // --- RtmpIngestServer.Callbacks ---

    override fun onListening(port: Int) {
        Log.i(TAG, "RTMP ingest listening on $port")
    }

    @Synchronized
    override fun onClientConnected(remoteAddress: String) {
        _status.update {
            it.copy(phase = RtmpIngestStatus.Phase.CONNECTED, clientAddress = remoteAddress, error = null)
        }
    }

    @Synchronized
    override fun onClientDisconnected(remoteAddress: String, error: String?) {
        releaseVideoDecoder()
        releaseAudioDecoder()
        metadata = null
        if (server == null) return
        _status.update {
            it.copy(
                phase = RtmpIngestStatus.Phase.WAITING,
                clientAddress = null,
                streamName = null,
                videoDescription = null,
                audioDescription = null,
                receivedFps = 0,
                error = error?.let { message -> "カメラとの接続が切れました: $message" },
            )
        }
    }

    @Synchronized
    override fun onServerError(message: String) {
        Log.e(TAG, message)
        _status.update { it.copy(phase = RtmpIngestStatus.Phase.ERROR, error = message) }
    }

    // --- RtmpPublishListener ---

    @Synchronized
    override fun onPublishStart(app: String, streamName: String) {
        releaseVideoDecoder()
        releaseAudioDecoder()
        reportedUnsupported.clear()
        metadata = null
        _status.update {
            it.copy(phase = RtmpIngestStatus.Phase.RECEIVING, streamName = "$app/$streamName", error = null)
        }
    }

    @Synchronized
    override fun onMetadata(metadata: StreamMetadata) {
        this.metadata = metadata
        Log.i(TAG, "Publisher metadata: $metadata")
    }

    @Synchronized
    override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {
        if (!decodeVideo) return
        when (packet) {
            is FlvVideoPacket.Config -> configureVideo(packet)
            is FlvVideoPacket.Frame -> {
                val decoder = videoDecoder ?: return
                if (decoder.config.codec != packet.codec) return
                decoder.submit(
                    EncodedSample(
                        data = packet.annexB,
                        presentationTimeUs = (timestampMs + packet.compositionTimeMs) * 1000L,
                        isKeyFrame = packet.isKeyFrame,
                    ),
                )
            }
            is FlvVideoPacket.EndOfSequence -> Unit
            is FlvVideoPacket.Unsupported -> reportUnsupported("映像", packet.reason)
        }
    }

    @Synchronized
    override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {
        if (!decodeAudio) return
        when (packet) {
            is FlvAudioPacket.AacConfig -> configureAudio(packet)
            is FlvAudioPacket.AacFrame -> audioDecoder?.submit(
                EncodedSample(packet.data, timestampMs * 1000L, isKeyFrame = true),
            )
            is FlvAudioPacket.Unsupported -> reportUnsupported("音声", packet.reason)
        }
    }

    @Synchronized
    override fun onPublishStop() {
        releaseVideoDecoder()
        releaseAudioDecoder()
        _status.update {
            it.copy(
                phase = RtmpIngestStatus.Phase.CONNECTED,
                streamName = null,
                videoDescription = null,
                audioDescription = null,
                receivedFps = 0,
            )
        }
    }

    // --- internals ---

    private fun configureVideo(config: FlvVideoPacket.Config) {
        if (config.sameAs(videoDecoder?.config)) return
        releaseVideoDecoder()
        pendingVideoConfig = config
        val width = metadata?.width ?: sourceWidth.takeIf { it > 0 } ?: DEFAULT_WIDTH
        val height = metadata?.height ?: sourceHeight.takeIf { it > 0 } ?: DEFAULT_HEIGHT
        val surface = videoSink.acquireIngestSurface(width, height)
        if (surface == null) {
            setError("映像の描画先を用意できませんでした")
            return
        }
        try {
            videoDecoder = IngestVideoDecoder.create(
                config = config,
                widthHint = width,
                heightHint = height,
                surface = surface,
                onSourceSize = { w, h ->
                    sourceWidth = w
                    sourceHeight = h
                    videoSink.onIngestSourceSize(w, h)
                    _status.update { it.copy(videoDescription = describeVideo(config.codec, w, h)) }
                },
                onFrameRendered = {
                    lastVideoFrameNs = System.nanoTime()
                    framesThisSecond.incrementAndGet()
                },
            )
            pendingVideoConfig = null
            _status.update { it.copy(videoDescription = describeVideo(config.codec, width, height), error = null) }
        } catch (e: Exception) {
            Log.e(TAG, "Video decoder setup failed", e)
            setError("映像デコーダを起動できません (${config.codec.name}): ${e.message}")
        }
    }

    private fun configureAudio(config: FlvAudioPacket.AacConfig) {
        if (config.sameAs(audioDecoder?.config)) return
        releaseAudioDecoder()
        try {
            audioDecoder = IngestAudioDecoder.create(config, onPcm)
            _status.update {
                it.copy(audioDescription = "AAC ${config.sampleRate / 1000.0}kHz ${config.channelCount}ch")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio decoder setup failed", e)
            setError("音声デコーダを起動できません: ${e.message}")
        }
    }

    private fun releaseVideoDecoder() {
        videoDecoder?.release()
        videoDecoder = null
        pendingVideoConfig = null
    }

    private fun releaseAudioDecoder() {
        audioDecoder?.release()
        audioDecoder = null
    }

    private fun reportUnsupported(kind: String, reason: String) {
        if (reportedUnsupported.add("$kind:$reason")) {
            Log.w(TAG, "Unsupported $kind: $reason")
            setError("未対応の${kind}形式です: $reason")
        }
    }

    private fun setError(message: String) {
        _status.update { it.copy(error = message) }
    }

    private fun tick() {
        try {
            val now = System.nanoTime()
            if (decodeVideo &&
                now - lastVideoFrameNs > HOLD_AFTER_NS &&
                now - lastHeldFrameNs > HOLD_INTERVAL_NS
            ) {
                lastHeldFrameNs = now
                videoSink.renderHeldFrame()
            }
            if (++tickCount % TICKS_PER_SECOND == 0) {
                val fps = framesThisSecond.getAndSet(0)
                synchronized(this) {
                    recoverFailedDecoders()
                    _status.update { it.copy(receivedFps = fps, urls = currentUrls()) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ingest tick failed", e)
        }
    }

    /** Recreates a decoder that hit a codec error; video resumes at the next key frame. */
    private fun recoverFailedDecoders() {
        if (decodeVideo && videoDecoder == null) {
            pendingVideoConfig?.let { configureVideo(it) }
        }
        videoDecoder?.takeIf { it.failure != null }?.let { failed ->
            val config = failed.config
            releaseVideoDecoder()
            configureVideo(config)
        }
        audioDecoder?.takeIf { it.failure != null }?.let { failed ->
            val config = failed.config
            releaseAudioDecoder()
            configureAudio(config)
        }
    }

    private fun currentUrls(): List<String> =
        try {
            IngestAddresses.rankReceiveAddresses(addressProvider()).map { IngestAddresses.buildUrl(it, port) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not list network interfaces", e)
            emptyList()
        }

    private fun describeVideo(codec: IngestVideoCodec, width: Int, height: Int): String {
        val name = if (codec == IngestVideoCodec.H264) "H.264" else "H.265"
        return "$name ${width}x$height"
    }

    companion object {
        private const val TAG = "RtmpIngest"
        private const val TICK_MS = 100L
        private const val TICKS_PER_SECOND = 10
        private const val HOLD_AFTER_NS = 500_000_000L
        private const val HOLD_INTERVAL_NS = 100_000_000L
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 1080
    }
}

fun systemInterfaceAddresses(): List<IngestAddresses.InterfaceAddress> =
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { runCatching { it.isUp }.getOrDefault(false) }
        .flatMap { networkInterface ->
            networkInterface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .mapNotNull { address ->
                    address.hostAddress?.let { IngestAddresses.InterfaceAddress(networkInterface.name, it) }
                }
        }
