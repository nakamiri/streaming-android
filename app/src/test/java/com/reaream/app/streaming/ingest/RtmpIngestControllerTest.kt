package com.reaream.app.streaming.ingest

import android.view.Surface
import com.reaream.app.streaming.ingest.RtmpIngestStatus.Phase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class RtmpIngestControllerTest {

    private class FakeDecoder(val config: Any, override val codecLabel: String? = null) : IngestDecoder {
        val samples = mutableListOf<EncodedSample>()
        var released = false
        override var failure: Throwable? = null

        override fun submit(sample: EncodedSample) {
            samples += sample
        }

        override fun release() {
            released = true
        }
    }

    private class FakeDecoderFactory : IngestDecoderFactory {
        val video = mutableListOf<FakeDecoder>()
        val audio = mutableListOf<FakeDecoder>()
        val videoSizeHints = mutableListOf<Pair<Int, Int>>()
        var videoAttempts = 0
        var videoStartFailures = 0
        var audioStartFailures = 0
        var surfaceAvailable = true
        var onSourceSize: ((Int, Int) -> Unit)? = null
        var onFrameRendered: (() -> Unit)? = null
        var videoCodecLabel: String? = null

        override fun createVideo(
            config: FlvVideoPacket.Config,
            widthHint: Int,
            heightHint: Int,
            sink: IngestVideoSink,
            onSourceSize: (width: Int, height: Int) -> Unit,
            onFrameRendered: () -> Unit,
        ): IngestDecoder? {
            videoAttempts++
            videoSizeHints += widthHint to heightHint
            if (!surfaceAvailable) return null
            if (videoStartFailures > 0) {
                videoStartFailures--
                throw IllegalStateException("codec busy")
            }
            this.onSourceSize = onSourceSize
            this.onFrameRendered = onFrameRendered
            return FakeDecoder(config, videoCodecLabel).also { video += it }
        }

        override fun createAudio(config: FlvAudioPacket.AacConfig, onPcm: (ByteArray) -> Unit): IngestDecoder {
            if (audioStartFailures > 0) {
                audioStartFailures--
                throw IllegalStateException("audio codec busy")
            }
            return FakeDecoder(config).also { audio += it }
        }
    }

    private class FakeSink : IngestVideoSink {
        var heldFrames = 0
        val sourceSizes = mutableListOf<Pair<Int, Int>>()

        override fun acquireIngestSurface(width: Int, height: Int): Surface? = null

        override fun onIngestSourceSize(width: Int, height: Int) {
            sourceSizes += width to height
        }

        override fun renderHeldFrame() {
            heldFrames++
        }
    }

    private class FakeServer(
        val port: Int,
        val listener: RtmpPublishListener,
        val callbacks: RtmpIngestServer.Callbacks,
    ) : RtmpIngestServerHandle {
        var started = false
        var stopped = false

        override fun start() {
            started = true
        }

        override fun stop() {
            stopped = true
        }
    }

    private object SilentLogger : IngestLogger {
        override fun debug(message: String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String, error: Throwable?) = Unit
        override fun error(message: String, error: Throwable?) = Unit
    }

    private lateinit var factory: FakeDecoderFactory
    private lateinit var sink: FakeSink
    private val servers = mutableListOf<FakeServer>()
    private var nowNs = 0L
    private lateinit var controller: RtmpIngestController

    private val h264 = FlvVideoPacket.Config(
        IngestVideoCodec.H264,
        listOf(byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x28), byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte())),
        nalLengthSize = 4,
    )
    private val h265 = FlvVideoPacket.Config(
        IngestVideoCodec.H265,
        listOf(byteArrayOf(0, 0, 0, 1, 0x40, 0x01, 0, 0, 0, 1, 0x42, 0x01, 0, 0, 0, 1, 0x44, 0x01)),
        nalLengthSize = 4,
    )
    private val aac = FlvAudioPacket.AacConfig(byteArrayOf(0x12, 0x10), 44_100, 2, 2)

    @Before
    fun setUp() {
        factory = FakeDecoderFactory()
        sink = FakeSink()
        servers.clear()
        nowNs = 0L
        controller = RtmpIngestController(
            videoSink = sink,
            onPcm = {},
            addressProvider = { listOf(IngestAddresses.InterfaceAddress("wlan0", "192.168.43.1")) },
            decoderFactory = factory,
            serverFactory = { port, listener, callbacks -> FakeServer(port, listener, callbacks).also { servers += it } },
            logger = SilentLogger,
            nanoTime = { nowNs },
            autoTick = false,
        )
    }

    private fun frame(codec: IngestVideoCodec = IngestVideoCodec.H264, key: Boolean = true, cts: Int = 0) =
        FlvVideoPacket.Frame(codec, byteArrayOf(0, 0, 0, 1, 0x65), key, cts)

    private fun publish() {
        controller.onClientConnected("192.168.43.20")
        controller.onPublishStart("live", "stream")
    }

    private fun tickOneSecond() = repeat(10) { controller.tick() }

    private val status get() = controller.status.value

    // --- connection lifecycle ---

    @Test
    fun `start waits for the camera and shows the receive URL`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)

        assertEquals(Phase.WAITING, status.phase)
        assertEquals(listOf("rtmp://192.168.43.1:1935/live/stream"), status.urls)
        assertTrue(servers.single().started)
        assertTrue(controller.isRunning)
    }

    @Test
    fun `camera connects, publishes and its video and audio reach the decoders`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)

        controller.onClientConnected("192.168.43.20")
        assertEquals(Phase.CONNECTED, status.phase)
        assertEquals("192.168.43.20", status.clientAddress)

        controller.onPublishStart("live", "stream")
        assertEquals(Phase.RECEIVING, status.phase)
        assertEquals("live/stream", status.streamName)

        controller.onVideo(h264, 0)
        controller.onVideo(frame(cts = 40), 33)
        controller.onAudio(aac, 0)
        controller.onAudio(FlvAudioPacket.AacFrame(byteArrayOf(1, 2)), 23)

        val video = factory.video.single()
        assertEquals(73_000L, video.samples.single().presentationTimeUs)
        assertTrue(video.samples.single().isKeyFrame)
        assertEquals(23_000L, factory.audio.single().samples.single().presentationTimeUs)
        assertEquals("H.264 1920x1080", status.videoDescription)
        assertEquals("AAC 44.1kHz 2ch", status.audioDescription)
    }

    @Test
    fun `status says whether the video decoder runs on hardware`() {
        factory.videoCodecLabel = "HW"
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()

        controller.onVideo(h264, 0)
        assertEquals("H.264 1920x1080 (HW decode)", status.videoDescription)

        factory.onSourceSize!!(1280, 720)
        assertEquals("H.264 1280x720 (HW decode)", status.videoDescription)
    }

    @Test
    fun `disconnect releases decoders and goes back to waiting with the reason`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        controller.onClientDisconnected("192.168.43.20", "Connection reset")

        assertTrue(factory.video.single().released)
        assertTrue(factory.audio.single().released)
        assertEquals(Phase.WAITING, status.phase)
        assertNull(status.clientAddress)
        assertNull(status.videoDescription)
        assertTrue(status.error!!.contains("Connection reset"))
    }

    @Test
    fun `camera that reconnects gets fresh decoders and frames go to the new one`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onVideo(h264, 0)
        controller.onClientDisconnected("192.168.43.20", null)

        publish()
        controller.onVideo(h264, 0)
        controller.onVideo(frame(), 0)

        assertEquals(2, factory.video.size)
        assertTrue(factory.video[0].released)
        assertTrue(factory.video[0].samples.isEmpty())
        assertEquals(1, factory.video[1].samples.size)
        assertEquals(Phase.RECEIVING, status.phase)
        assertNull(status.error)
    }

    @Test
    fun `publish stop releases decoders but keeps the connection`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)

        controller.onPublishStop()

        assertTrue(factory.video.single().released)
        assertEquals(Phase.CONNECTED, status.phase)
        assertNull(status.streamName)
    }

    @Test
    fun `stop releases everything and late callbacks do not revive the status`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        controller.stop()
        controller.onClientDisconnected("192.168.43.20", "Socket closed")

        assertTrue(servers.single().stopped)
        assertTrue(factory.video.single().released)
        assertTrue(factory.audio.single().released)
        assertEquals(Phase.STOPPED, status.phase)
        assertFalse(controller.isRunning)
    }

    @Test
    fun `server error is shown`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)

        controller.onServerError("ポート 1935 で待ち受けできません: Address already in use")

        assertEquals(Phase.ERROR, status.phase)
        assertTrue(status.error!!.contains("1935"))
    }

    @Test
    fun `starting again on the same port retries a server that failed`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        controller.onServerError("ポート 1935 で待ち受けできません: Address already in use")

        controller.start(1935, decodeVideo = true, decodeAudio = true)

        assertEquals(2, servers.size)
        assertTrue(servers[0].stopped)
        assertTrue(servers[1].started)
        assertEquals(Phase.WAITING, status.phase)
        assertNull(status.error)
    }

    // --- settings changes ---

    @Test
    fun `same port only reconfigures what is decoded`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        controller.start(1935, decodeVideo = false, decodeAudio = true)
        controller.onVideo(h264, 0)

        assertEquals(1, servers.size)
        assertTrue(factory.video.single().released)
        assertFalse(factory.audio.single().released)
        assertEquals(Phase.RECEIVING, status.phase)
    }

    @Test
    fun `new port restarts the server and updates the URL`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)

        controller.start(1940, decodeVideo = true, decodeAudio = true)

        assertEquals(listOf(1935, 1940), servers.map { it.port })
        assertTrue(servers[0].stopped)
        assertTrue(servers[1].started)
        assertTrue(factory.video.single().released)
        assertEquals(Phase.WAITING, status.phase)
        assertEquals(listOf("rtmp://192.168.43.1:1940/live/stream"), status.urls)
    }

    @Test
    fun `audio is ignored when it is not taken from the camera`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()

        controller.onAudio(aac, 0)
        controller.onAudio(FlvAudioPacket.AacFrame(byteArrayOf(1)), 0)

        assertTrue(factory.audio.isEmpty())
    }

    @Test
    fun `turning video decode on mid-publish uses the sequence header that arrived earlier`() {
        controller.start(1935, decodeVideo = false, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        assertTrue(factory.video.isEmpty())

        controller.start(1935, decodeVideo = true, decodeAudio = true)
        controller.onVideo(frame(), 33)

        assertSame(h264, factory.video.single().config)
        assertEquals(1, factory.video.single().samples.size)
    }

    @Test
    fun `turning audio decode on mid-publish uses the AAC config that arrived earlier`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onAudio(aac, 0)

        controller.start(1935, decodeVideo = true, decodeAudio = true)
        controller.onAudio(FlvAudioPacket.AacFrame(byteArrayOf(1)), 23)

        assertSame(aac, factory.audio.single().config)
        assertEquals(1, factory.audio.single().samples.size)
    }

    @Test
    fun `decode turned off and on again restarts from the config already received`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        controller.start(1935, decodeVideo = false, decodeAudio = false)
        controller.start(1935, decodeVideo = true, decodeAudio = true)

        assertEquals(2, factory.video.size)
        assertEquals(2, factory.audio.size)
        assertSame(h264, factory.video.last().config)
        assertSame(aac, factory.audio.last().config)
    }

    // --- decoder recovery ---

    @Test
    fun `video decoder that cannot start is retried every second until it works`() {
        factory.videoStartFailures = 1
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()

        controller.onVideo(h264, 0)
        assertTrue(factory.video.isEmpty())
        assertTrue(status.error!!.contains("映像デコーダを起動できません"))

        repeat(9) { controller.tick() }
        assertEquals(1, factory.videoAttempts)

        controller.tick()
        assertEquals(2, factory.videoAttempts)
        assertEquals(1, factory.video.size)
        assertNull(status.error)
    }

    @Test
    fun `missing render surface is retried until the pipeline has one`() {
        factory.surfaceAvailable = false
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()

        controller.onVideo(h264, 0)
        assertTrue(status.error!!.contains("描画先"))

        factory.surfaceAvailable = true
        tickOneSecond()

        assertEquals(1, factory.video.size)
        controller.onVideo(frame(), 0)
        assertEquals(1, factory.video.single().samples.size)
    }

    @Test
    fun `decoders that fail while running are recreated with the same config`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        factory.video.single().failure = IllegalStateException("codec error")
        factory.audio.single().failure = IllegalStateException("codec error")
        tickOneSecond()

        assertEquals(2, factory.video.size)
        assertTrue(factory.video[0].released)
        assertTrue(h264.sameAs(factory.video[1].config as FlvVideoPacket.Config))
        assertEquals(2, factory.audio.size)
        assertTrue(factory.audio[0].released)
    }

    @Test
    fun `audio decoder that cannot start is retried without a new sequence header`() {
        factory.audioStartFailures = 1
        controller.start(1935, decodeVideo = false, decodeAudio = true)
        publish()

        controller.onAudio(aac, 0)
        assertTrue(factory.audio.isEmpty())
        assertTrue(status.error!!.contains("音声デコーダを起動できません"))

        // Publishers send the AAC config only once, so recovery must not wait for another one.
        tickOneSecond()
        assertEquals(1, factory.audio.size)
        controller.onAudio(FlvAudioPacket.AacFrame(byteArrayOf(1)), 1000)
        assertEquals(1, factory.audio.single().samples.size)
    }

    @Test
    fun `unsupported formats are reported once per publish`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()

        controller.onVideo(FlvVideoPacket.Unsupported("video codec id 2"), 0)
        assertTrue(status.error!!.contains("video codec id 2"))

        controller.onClientConnected("192.168.43.20") // clears the error
        controller.onVideo(FlvVideoPacket.Unsupported("video codec id 2"), 33)
        assertNull(status.error)
    }

    // --- codec settings that change mid-stream ---

    @Test
    fun `new sequence header with other parameters recreates the video decoder`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onVideo(h264, 0)
        controller.onVideo(frame(), 0)

        val resized = FlvVideoPacket.Config(
            IngestVideoCodec.H264,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x1F), byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte())),
            nalLengthSize = 4,
        )
        controller.onVideo(resized, 1000)
        controller.onVideo(frame(), 1000)

        assertEquals(2, factory.video.size)
        assertTrue(factory.video[0].released)
        assertEquals(1, factory.video[0].samples.size)
        assertEquals(1, factory.video[1].samples.size)
    }

    @Test
    fun `identical sequence header sent again keeps the running decoder`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()
        controller.onVideo(h264, 0)
        controller.onAudio(aac, 0)

        controller.onVideo(h264.copy(csd = h264.csd.map { it.copyOf() }), 2000)
        controller.onAudio(aac.copy(audioSpecificConfig = aac.audioSpecificConfig.copyOf()), 2000)

        assertEquals(1, factory.video.size)
        assertFalse(factory.video.single().released)
        assertEquals(1, factory.audio.size)
    }

    @Test
    fun `switching from H264 to H265 recreates the decoder and drops stale frames`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onVideo(h264, 0)

        controller.onVideo(h265, 500)
        controller.onVideo(frame(IngestVideoCodec.H264), 510)
        controller.onVideo(frame(IngestVideoCodec.H265), 520)

        assertEquals(2, factory.video.size)
        assertTrue(factory.video[0].samples.isEmpty())
        assertEquals(1, factory.video[1].samples.size)
        assertTrue(status.videoDescription!!.startsWith("H.265"))
    }

    @Test
    fun `audio config change recreates the audio decoder`() {
        controller.start(1935, decodeVideo = false, decodeAudio = true)
        publish()
        controller.onAudio(aac, 0)

        controller.onAudio(FlvAudioPacket.AacConfig(byteArrayOf(0x11, 0x90.toByte()), 48_000, 2, 2), 500)

        assertEquals(2, factory.audio.size)
        assertTrue(factory.audio[0].released)
        assertEquals("AAC 48.0kHz 2ch", status.audioDescription)
    }

    @Test
    fun `metadata size is the decoder hint and the decoded size is reported`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onMetadata(StreamMetadata(width = 1080, height = 1920))

        controller.onVideo(h264, 0)
        factory.onSourceSize!!(1080, 1920)

        assertEquals(1080 to 1920, factory.videoSizeHints.single())
        assertEquals(listOf(1080 to 1920), sink.sourceSizes)
        assertEquals("H.264 1080x1920", status.videoDescription)
    }

    @Test
    fun `absurd metadata size is ignored and the default hint is used`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onMetadata(StreamMetadata.fromAmf(mapOf("width" to 1e12, "height" to Double.POSITIVE_INFINITY)))

        controller.onVideo(h264, 0)

        assertEquals(1920 to 1080, factory.videoSizeHints.single())
    }

    // --- held frames and fps ---

    @Test
    fun `last picture is re-rendered while no video arrives`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)

        nowNs = 400_000_000L
        controller.tick()
        assertEquals(0, sink.heldFrames)

        nowNs = 600_000_000L
        controller.tick()
        assertEquals(1, sink.heldFrames)

        nowNs = 650_000_000L
        controller.tick()
        assertEquals(1, sink.heldFrames)

        nowNs = 750_000_000L
        controller.tick()
        assertEquals(2, sink.heldFrames)
    }

    @Test
    fun `no held frames while video is flowing or when video is not taken from the camera`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onVideo(h264, 0)

        nowNs = 1_000_000_000L
        factory.onFrameRendered!!()
        nowNs = 1_300_000_000L
        controller.tick()
        assertEquals(0, sink.heldFrames)

        controller.start(1935, decodeVideo = false, decodeAudio = true)
        nowNs = 5_000_000_000L
        controller.tick()
        assertEquals(0, sink.heldFrames)
    }

    @Test
    fun `received fps is updated once per second`() {
        controller.start(1935, decodeVideo = true, decodeAudio = false)
        publish()
        controller.onVideo(h264, 0)

        repeat(30) { factory.onFrameRendered!!() }
        repeat(9) { controller.tick() }
        assertEquals(0, status.receivedFps)

        controller.tick()
        assertEquals(30, status.receivedFps)
    }

    // --- calls that arrive after stop ---

    @Test
    fun `session still delivering after stop configures no decoder`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        val old = servers.single()
        old.callbacks.onClientConnected("192.168.43.20")
        old.listener.onPublishStart("live", "stream")

        controller.stop()
        old.listener.onPublishStart("live", "stream")
        old.listener.onVideo(h264, 0)
        old.listener.onAudio(aac, 0)
        old.callbacks.onClientConnected("192.168.43.20")

        assertTrue(factory.video.isEmpty())
        assertTrue(factory.audio.isEmpty())
        assertEquals(Phase.STOPPED, status.phase)
    }

    @Test
    fun `old server cannot disturb the server started after it`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        val old = servers.single()
        controller.start(1936, decodeVideo = true, decodeAudio = true)
        val current = servers.last()
        current.callbacks.onClientConnected("192.168.43.21")
        current.listener.onPublishStart("live", "stream")
        current.listener.onVideo(h264, 0)

        old.callbacks.onClientDisconnected("192.168.43.20", "reset")
        old.listener.onPublishStop()

        assertFalse(factory.video.single().released)
        assertEquals(Phase.RECEIVING, status.phase)
        assertEquals("192.168.43.21", status.clientAddress)
    }

    @Test
    fun `ignored video packets show no error`() {
        controller.start(1935, decodeVideo = true, decodeAudio = true)
        publish()

        controller.onVideo(FlvVideoPacket.Ignored, 0)

        assertNull(status.error)
    }
}
