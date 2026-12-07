package com.reaream.app.streaming.ingest

import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    /** Size of the received picture; 0 until it is known. */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val audioDescription: String? = null,
    val receivedFps: Int = 0,
    val error: String? = null,
) {
    enum class Phase { STOPPED, WAITING, CONNECTED, RECEIVING, ERROR }
}

/**
 * Glue between the RTMP server, the MediaCodec decoders and the existing streaming
 * pipeline. Video is rendered into [videoSink]; audio PCM (44.1 kHz stereo) goes to [onPcm].
 *
 * While no video arrives (source not connected yet, Wi-Fi hiccup) the last picture is
 * re-rendered at a low rate so the outgoing YouTube stream does not stall.
 */
class RtmpIngestController internal constructor(
    private val videoSink: IngestVideoSink,
    private val onPcm: (ByteArray) -> Unit,
    private val addressProvider: () -> List<IngestAddresses.InterfaceAddress>,
    private val decoderFactory: IngestDecoderFactory,
    private val serverFactory: (port: Int, RtmpPublishListener, RtmpIngestServer.Callbacks) -> RtmpIngestServerHandle,
    private val logger: IngestLogger,
    private val nanoTime: () -> Long,
    /** When false, [tick] is driven by the caller (unit tests) instead of a background thread. */
    private val autoTick: Boolean,
) : RtmpPublishListener, RtmpIngestServer.Callbacks {

    constructor(
        videoSink: IngestVideoSink,
        onPcm: (ByteArray) -> Unit,
        addressProvider: () -> List<IngestAddresses.InterfaceAddress>,
    ) : this(
        videoSink = videoSink,
        onPcm = onPcm,
        addressProvider = addressProvider,
        decoderFactory = MediaCodecDecoderFactory,
        serverFactory = { port, listener, callbacks ->
            RtmpIngestServer(port, listener, callbacks) { AndroidIngestLogger.debug(it) }
        },
        logger = AndroidIngestLogger,
        nanoTime = System::nanoTime,
        autoTick = true,
    )

    private val _status = MutableStateFlow(RtmpIngestStatus())
    val status: StateFlow<RtmpIngestStatus> = _status.asStateFlow()

    private var server: RtmpIngestServerHandle? = null
    /** Bumped by [stop]; calls from an older server are dropped. */
    private var generation = 0
    private var ticker: ScheduledExecutorService? = null
    private var port = IngestAddresses.DEFAULT_PORT
    private var decodeVideo = false
    private var decodeAudio = false

    private var metadata: StreamMetadata? = null
    private var videoDecoder: IngestDecoder? = null
    private var videoConfig: FlvVideoPacket.Config? = null
    /** Config with no decoder yet: creation failed (e.g. camera still owned the Surface) or video decode is off. */
    private var pendingVideoConfig: FlvVideoPacket.Config? = null
    private var audioDecoder: IngestDecoder? = null
    private var audioConfig: FlvAudioPacket.AacConfig? = null
    /** AAC config with no decoder yet: creation failed or audio decode is off. Publishers send it only once. */
    private var pendingAudioConfig: FlvAudioPacket.AacConfig? = null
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
        // A server in ERROR is not listening (e.g. the port was taken), so it is started again below.
        if (server != null && clamped == this.port && _status.value.phase != RtmpIngestStatus.Phase.ERROR) {
            // Publishers send each config once, so it is kept for when decoding is turned back on.
            if (this.decodeVideo && !decodeVideo) {
                val config = videoConfig ?: pendingVideoConfig
                releaseVideoDecoder()
                pendingVideoConfig = config
            }
            if (this.decodeAudio && !decodeAudio) {
                val config = audioConfig ?: pendingAudioConfig
                releaseAudioDecoder()
                pendingAudioConfig = config
            }
            this.decodeVideo = decodeVideo
            this.decodeAudio = decodeAudio
            if (decodeVideo && videoDecoder == null) pendingVideoConfig?.let { configureVideo(it) }
            if (decodeAudio && audioDecoder == null) pendingAudioConfig?.let { configureAudio(it) }
            return
        }
        stop()
        this.port = clamped
        this.decodeVideo = decodeVideo
        this.decodeAudio = decodeAudio
        _status.value = RtmpIngestStatus(phase = RtmpIngestStatus.Phase.WAITING, port = clamped, urls = currentUrls())
        val scope = ServerScope(generation)
        val newServer = serverFactory(clamped, scope, scope)
        server = newServer
        newServer.start()
        if (autoTick) {
            ticker = Executors.newSingleThreadScheduledExecutor { Thread(it, "RtmpIngestTicker") }.also {
                it.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    @Synchronized
    fun stop() {
        generation++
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
        logger.info("RTMP ingest listening on $port")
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
                videoWidth = 0,
                videoHeight = 0,
                audioDescription = null,
                receivedFps = 0,
                error = error?.let { message -> "配信元との接続が切れました: $message" },
            )
        }
    }

    @Synchronized
    override fun onServerError(message: String) {
        logger.error(message)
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
        logger.info("Publisher metadata: $metadata")
    }

    @Synchronized
    override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {
        if (!decodeVideo) {
            if (packet is FlvVideoPacket.Config) pendingVideoConfig = packet
            return
        }
        when (packet) {
            is FlvVideoPacket.Config -> configureVideo(packet)
            is FlvVideoPacket.Frame -> {
                val decoder = videoDecoder ?: return
                if (videoConfig?.codec != packet.codec) return
                decoder.submit(
                    EncodedSample(
                        data = packet.annexB,
                        presentationTimeUs = (timestampMs + packet.compositionTimeMs) * 1000L,
                        isKeyFrame = packet.isKeyFrame,
                    ),
                )
            }
            is FlvVideoPacket.EndOfSequence, FlvVideoPacket.Ignored -> Unit
            is FlvVideoPacket.Unsupported -> reportUnsupported("映像", packet.reason)
        }
    }

    @Synchronized
    override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {
        if (!decodeAudio) {
            if (packet is FlvAudioPacket.AacConfig) pendingAudioConfig = packet
            return
        }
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
                videoWidth = 0,
                videoHeight = 0,
                audioDescription = null,
                receivedFps = 0,
            )
        }
    }

    /** A stopped server's session thread can still be waiting on this lock with a callback in hand. */
    private inner class ServerScope(private val generation: Int) : RtmpPublishListener, RtmpIngestServer.Callbacks {
        private val controller get() = this@RtmpIngestController

        private inline fun ifCurrent(call: RtmpIngestController.() -> Unit) {
            synchronized(controller) {
                if (generation == controller.generation) controller.call()
            }
        }

        override fun onListening(port: Int) = ifCurrent { onListening(port) }
        override fun onClientConnected(remoteAddress: String) = ifCurrent { onClientConnected(remoteAddress) }
        override fun onClientDisconnected(remoteAddress: String, error: String?) =
            ifCurrent { onClientDisconnected(remoteAddress, error) }
        override fun onServerError(message: String) = ifCurrent { onServerError(message) }
        override fun onPublishStart(app: String, streamName: String) = ifCurrent { onPublishStart(app, streamName) }
        override fun onMetadata(metadata: StreamMetadata) = ifCurrent { onMetadata(metadata) }
        override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) = ifCurrent { onVideo(packet, timestampMs) }
        override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) = ifCurrent { onAudio(packet, timestampMs) }
        override fun onPublishStop() = ifCurrent { onPublishStop() }
    }

    // --- internals ---

    private fun configureVideo(config: FlvVideoPacket.Config) {
        if (videoDecoder != null && config.sameAs(videoConfig)) return
        releaseVideoDecoder()
        pendingVideoConfig = config
        val width = metadata?.width ?: sourceWidth.takeIf { it > 0 } ?: DEFAULT_WIDTH
        val height = metadata?.height ?: sourceHeight.takeIf { it > 0 } ?: DEFAULT_HEIGHT
        try {
            val decoder = decoderFactory.createVideo(
                config = config,
                widthHint = width,
                heightHint = height,
                sink = videoSink,
                onSourceSize = { w, h ->
                    sourceWidth = w
                    sourceHeight = h
                    videoSink.onIngestSourceSize(w, h)
                    _status.update {
                        it.copy(
                            videoDescription = describeVideo(config.codec, w, h, videoDecoder?.codecLabel),
                            videoWidth = w,
                            videoHeight = h,
                        )
                    }
                },
                onFrameRendered = {
                    lastVideoFrameNs = nanoTime()
                    framesThisSecond.incrementAndGet()
                },
            )
            if (decoder == null) {
                setError("映像の描画先を用意できませんでした")
                return
            }
            videoDecoder = decoder
            videoConfig = config
            pendingVideoConfig = null
            _status.update {
                it.copy(
                    videoDescription = describeVideo(config.codec, width, height, decoder.codecLabel),
                    videoWidth = width,
                    videoHeight = height,
                    error = null,
                )
            }
        } catch (e: Exception) {
            logger.error("Video decoder setup failed", e)
            setError("映像デコーダを起動できません (${config.codec.name}): ${e.message}")
        }
    }

    private fun configureAudio(config: FlvAudioPacket.AacConfig) {
        if (audioDecoder != null && config.sameAs(audioConfig)) return
        releaseAudioDecoder()
        pendingAudioConfig = config
        try {
            audioDecoder = decoderFactory.createAudio(config, onPcm)
            audioConfig = config
            pendingAudioConfig = null
            _status.update {
                it.copy(audioDescription = "AAC ${config.sampleRate / 1000.0}kHz ${config.channelCount}ch")
            }
        } catch (e: Exception) {
            logger.error("Audio decoder setup failed", e)
            setError("音声デコーダを起動できません: ${e.message}")
        }
    }

    private fun releaseVideoDecoder() {
        videoDecoder?.release()
        videoDecoder = null
        videoConfig = null
        pendingVideoConfig = null
    }

    private fun releaseAudioDecoder() {
        audioDecoder?.release()
        audioDecoder = null
        audioConfig = null
        pendingAudioConfig = null
    }

    private fun reportUnsupported(kind: String, reason: String) {
        // Reasons can carry bytes chosen by the publisher (FourCC), so the set is capped.
        if (reportedUnsupported.size < MAX_REPORTED_UNSUPPORTED && reportedUnsupported.add("$kind:$reason")) {
            logger.warn("Unsupported $kind: $reason")
            setError("未対応の${kind}形式です: $reason")
        }
    }

    private fun setError(message: String) {
        _status.update { it.copy(error = message) }
    }

    /** Runs every [TICK_MS]: held-frame rendering, fps, URL refresh and decoder recovery. */
    internal fun tick() {
        try {
            val now = nanoTime()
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
            logger.warn("Ingest tick failed", e)
        }
    }

    /** Recreates a decoder that hit a codec error; video resumes at the next key frame. */
    private fun recoverFailedDecoders() {
        if (decodeVideo && videoDecoder == null) {
            pendingVideoConfig?.let { configureVideo(it) }
        }
        if (decodeAudio && audioDecoder == null) {
            pendingAudioConfig?.let { configureAudio(it) }
        }
        val failedVideoConfig = videoConfig?.takeIf { videoDecoder?.failure != null }
        if (failedVideoConfig != null) {
            logger.warn("Video decoder failed, restarting", videoDecoder?.failure)
            releaseVideoDecoder()
            configureVideo(failedVideoConfig)
        }
        val failedAudioConfig = audioConfig?.takeIf { audioDecoder?.failure != null }
        if (failedAudioConfig != null) {
            logger.warn("Audio decoder failed, restarting", audioDecoder?.failure)
            releaseAudioDecoder()
            configureAudio(failedAudioConfig)
        }
    }

    private fun currentUrls(): List<String> =
        try {
            IngestAddresses.rankReceiveAddresses(addressProvider()).map { IngestAddresses.buildUrl(it, port) }
        } catch (e: Exception) {
            logger.warn("Could not list network interfaces", e)
            emptyList()
        }

    private fun describeVideo(codec: IngestVideoCodec, width: Int, height: Int, decoderLabel: String?): String {
        val name = if (codec == IngestVideoCodec.H264) "H.264" else "H.265"
        return listOfNotNull("$name ${width}x$height", decoderLabel?.let { "($it decode)" }).joinToString(" ")
    }

    companion object {
        private const val TICK_MS = 100L
        private const val TICKS_PER_SECOND = 10
        private const val HOLD_AFTER_NS = 500_000_000L
        private const val HOLD_INTERVAL_NS = 100_000_000L
        private const val DEFAULT_WIDTH = 1920
        private const val DEFAULT_HEIGHT = 1080
        private const val MAX_REPORTED_UNSUPPORTED = 32
    }
}

fun systemInterfaceAddresses(connectivity: ConnectivityManager?): List<IngestAddresses.InterfaceAddress> {
    val wifiClients = wifiClientInterfaces(connectivity)
    return NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { runCatching { it.isUp }.getOrDefault(false) }
        .flatMap { networkInterface ->
            networkInterface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .mapNotNull { address ->
                    address.hostAddress?.let {
                        IngestAddresses.InterfaceAddress(networkInterface.name, it, networkInterface.name in wifiClients)
                    }
                }
        }
}

/** Interfaces of the Wi-Fi networks the phone is connected to, as opposed to the one it hosts. */
@Suppress("DEPRECATION") // allNetworks: the callback API would need a registration for a one-off query.
private fun wifiClientInterfaces(connectivity: ConnectivityManager?): Set<String> =
    runCatching {
        connectivity?.allNetworks.orEmpty()
            .filter { network ->
                val caps = connectivity?.getNetworkCapabilities(network) ?: return@filter false
                // The hosted hotspot is listed as a Wi-Fi network too, but one without internet access.
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            .mapNotNull { connectivity?.getLinkProperties(it)?.interfaceName }
            .toSet()
    }.getOrDefault(emptySet())

/** Logging seam so the controller runs in plain JVM unit tests. */
internal interface IngestLogger {
    fun debug(message: String)
    fun info(message: String)
    fun warn(message: String, error: Throwable? = null)
    fun error(message: String, error: Throwable? = null)
}

internal object AndroidIngestLogger : IngestLogger {
    private const val TAG = "RtmpIngest"

    override fun debug(message: String) {
        Log.d(TAG, message)
    }

    override fun info(message: String) {
        Log.i(TAG, message)
    }

    override fun warn(message: String, error: Throwable?) {
        Log.w(TAG, message, error)
    }

    override fun error(message: String, error: Throwable?) {
        Log.e(TAG, message, error)
    }
}
