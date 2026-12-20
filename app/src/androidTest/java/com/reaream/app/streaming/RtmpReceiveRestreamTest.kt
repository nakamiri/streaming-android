package com.reaream.app.streaming

import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.Resolution
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.StreamProtocol
import com.reaream.app.data.model.VideoCodec
import com.reaream.app.streaming.ingest.FlvAudioPacket
import com.reaream.app.streaming.ingest.FlvVideoPacket
import com.reaream.app.streaming.ingest.IngestVideoCodec
import com.reaream.app.streaming.ingest.IngestVideoSink
import com.reaream.app.streaming.ingest.RtmpIngestController
import com.reaream.app.streaming.ingest.RtmpIngestServer
import com.reaream.app.streaming.ingest.RtmpIngestStatus
import com.reaream.app.streaming.ingest.RtmpPublishListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * End to end on a real Android runtime: a synthetic camera publishes H.264 + AAC to the
 * app's receive port, the app decodes it with MediaCodec, composites it in the GL pipeline,
 * re-encodes it and publishes to a local RTMP server standing in for YouTube.
 *
 * The parts are wired exactly like MainViewModel does (without the UI).
 */
@RunWith(AndroidJUnit4::class)
class RtmpReceiveRestreamTest {

    /** What the stand-in for YouTube received. */
    private class Recorder : RtmpPublishListener {
        val published = mutableListOf<String>()
        val video = mutableListOf<Pair<FlvVideoPacket, Long>>()
        val audio = mutableListOf<Pair<FlvAudioPacket, Long>>()

        override fun onPublishStart(app: String, streamName: String) {
            synchronized(this) { published += "$app/$streamName" }
        }

        override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {
            synchronized(this) { video += packet to timestampMs }
        }

        override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {
            synchronized(this) { audio += packet to timestampMs }
        }

        fun videoFrames() = synchronized(this) { video.filter { it.first is FlvVideoPacket.Frame } }
        fun audioFrames() = synchronized(this) { audio.filter { it.first is FlvAudioPacket.AacFrame } }
        fun videoConfig() = synchronized(this) { video.firstNotNullOfOrNull { it.first as? FlvVideoPacket.Config } }
        fun audioConfig() = synchronized(this) { audio.firstNotNullOfOrNull { it.first as? FlvAudioPacket.AacConfig } }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val recorder = Recorder()
    private val engine = StreamingEngine()
    private val audioCapture = AudioCapture { data, timestamp, inputLevel, outputLevel ->
        engine.onAudioData(data, timestamp, inputLevel, outputLevel)
    }
    private val ingest = RtmpIngestController(
        videoSink = object : IngestVideoSink {
            override fun acquireIngestSurface(width: Int, height: Int): Surface? =
                engine.glPipeline.prepareExternalSurface(width, height)

            override fun onIngestSourceSize(width: Int, height: Int) =
                engine.glPipeline.updateSourceSize(width, height)

            override fun renderHeldFrame() = engine.glPipeline.renderHeldFrame()
        },
        onPcm = audioCapture::pushExternalPcm,
        addressProvider = { emptyList() },
    )
    @Volatile private var outputPort = 0
    @Volatile private var outputError: String? = null
    private val youtube = RtmpIngestServer(
        0,
        recorder,
        object : RtmpIngestServer.Callbacks {
            override fun onListening(port: Int) {
                outputPort = port
            }

            override fun onServerError(message: String) {
                outputError = message
            }
        },
    )

    /** Stands in for the preview on the stream screen. */
    private val displayThread = HandlerThread("TestDisplay").also { it.start() }
    private val display = newDisplayReader().also { reader ->
        reader.setOnImageAvailableListener(
            { it.acquireLatestImage()?.close() },
            Handler(displayThread.looper),
        )
    }

    private fun newDisplayReader(): ImageReader =
        if (Build.VERSION.SDK_INT >= 29) {
            ImageReader.newInstance(
                DISPLAY_WIDTH,
                DISPLAY_HEIGHT,
                PixelFormat.RGBA_8888,
                3,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_RARELY,
            )
        } else {
            ImageReader.newInstance(DISPLAY_WIDTH, DISPLAY_HEIGHT, PixelFormat.RGBA_8888, 3)
        }

    @After
    fun tearDown() {
        engine.glPipeline.detachDisplaySurface()
        engine.release()
        display.close()
        displayThread.quitSafely()
        audioCapture.release()
        ingest.stop()
        youtube.stop()
    }

    /** As on the stream screen: the preview is showing while streaming. */
    @Test
    fun receivedCameraStreamIsCompositedAndRestreamed() = restream(withPreview = true)

    /**
     * No preview at all, as when streaming starts before the screen is shown or with the
     * app in the background. The encoder must still start and the stream must go out.
     */
    @Test
    fun restreamsWithoutPreview() = restream(withPreview = false)

    private fun restream(withPreview: Boolean) {
        val camera = SyntheticCamera(durationSeconds = 5)
        camera.encode()

        // Same order as the app: preview, input settings, audio capture, then streaming.
        youtube.start()
        assertTrue("stand-in for YouTube is not listening: $outputError", outputPort > 0)
        if (withPreview) {
            engine.glPipeline.attachDisplaySurface(display.surface, DISPLAY_WIDTH, DISPLAY_HEIGHT)
        }
        engine.glPipeline.setExternalSourceMode(true)
        val receivePort = startIngest()
        audioCapture.inputMode = AudioInputMode.RTMP_RECEIVE
        // As MainViewModel does in receive mode: stereo end to end.
        audioCapture.outputChannels = 2
        engine.audioChannelCount = 2
        assertTrue(audioCapture.start(context))
        engine.startStreaming(
            StreamConfig(
                url = "rtmp://127.0.0.1:$outputPort/live",
                streamKey = "restream",
                protocol = StreamProtocol.RTMP,
                videoBitrate = 2_000,
                resolution = Resolution.HD_720,
                fps = 30,
                videoCodec = VideoCodec.H264,
            ),
        )

        // Before the camera connects, held (plain gray) frames already start the outgoing stream.
        // The deadlines are generous: a software-GPU emulator starts the encoder slowly.
        waitUntil("outgoing stream before the camera connects", 60_000) {
            engine.state.value.isStreaming && recorder.videoConfig() != null
        }
        assertEquals(listOf("live/restream"), synchronized(recorder) { recorder.published.toList() })

        var receivingSeen = false
        var lastVideoDescription: String? = null
        camera.publish("rtmp://127.0.0.1:$receivePort/live/stream") {
            val status = ingest.status.value
            if (status.phase == RtmpIngestStatus.Phase.RECEIVING && status.videoDescription != null) {
                receivingSeen = true
                lastVideoDescription = status.videoDescription
            }
        }
        assertTrue("receive status never showed incoming video", receivingSeen)
        // Codec choice is reported on screen (HW on phones; the emulator may only have SW).
        assertTrue(
            "decoder kind missing from ${ingest.status.value.videoDescription}",
            lastVideoDescription?.contains(" decode)") == true,
        )
        assertTrue(engine.state.value.videoEncoderLabel in setOf("HW", "SW"))

        waitUntil("camera disconnect", 30_000) { ingest.status.value.phase == RtmpIngestStatus.Phase.WAITING }
        // The outgoing stream keeps running on the held picture after the camera leaves.
        val framesAfterDisconnect = recorder.videoFrames().size
        waitUntil("frames after the camera disconnected", 30_000) {
            recorder.videoFrames().size >= framesAfterDisconnect + 5
        }
        assertNull("engine error: ${engine.state.value.error}", engine.state.value.error)

        // The minimum counts below are low enough for a slow emulator; they only rule out a stalled stream.
        // Outgoing video: H.264, key frames, timestamps never going backwards.
        val videoConfig = checkNotNull(recorder.videoConfig())
        assertEquals(IngestVideoCodec.H264, videoConfig.codec)
        val videoFrames = recorder.videoFrames()
        assertTrue("only ${videoFrames.size} video frames", videoFrames.size >= 30)
        assertTrue(videoFrames.any { (it.first as FlvVideoPacket.Frame).isKeyFrame })
        videoFrames.map { it.second }.zipWithNext().forEach { (a, b) ->
            assertTrue("video timestamp went back: $a -> $b", b >= a)
        }

        // Outgoing audio: AAC 44.1 kHz stereo with the camera's tone in it, not only filled silence.
        val audioConfig = checkNotNull(recorder.audioConfig()) { "no AAC config sent" }
        assertEquals(44_100, audioConfig.sampleRate)
        assertEquals(2, audioConfig.channelCount)
        val audioFrames = recorder.audioFrames()
        assertTrue("only ${audioFrames.size} audio frames", audioFrames.size >= 100)
        audioFrames.map { it.second }.zipWithNext().forEach { (a, b) ->
            assertTrue("audio timestamp went back: $a -> $b", b >= a)
        }

        // The camera's picture made it through decode -> GL -> encode (held frames alone are a darker plain gray).
        val lumas = decodeLuma(videoConfig, videoFrames)
        val bright = lumas.count { it > camera.pictureLuma * 0.6 }
        assertTrue("only $bright of ${lumas.size} decoded frames show the camera picture: $lumas", bright >= 10)

        // Left and right stay apart: loud tone left, quiet tone right (merged would be equal).
        val levels = decodeAudioRms(audioConfig, audioFrames)
        val stereoTone = levels.count { (left, right) -> left > 0.2 && right > 0.04 && right < 0.15 }
        assertTrue(
            "only $stereoTone of ${levels.size} audio frames carry the camera's stereo tone: " +
                levels.take(40).joinToString { (l, r) -> "%.2f/%.2f".format(l, r) },
            stereoTone >= 20,
        )
    }

    /** Average luma of each decoded output frame. */
    private fun decodeLuma(
        config: FlvVideoPacket.Config,
        frames: List<Pair<FlvVideoPacket, Long>>,
    ): List<Double> {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720).apply {
            config.csd.forEachIndexed { i, csd -> setByteBuffer("csd-$i", ByteBuffer.wrap(csd)) }
        }
        val inputs = frames.map { (packet, ts) ->
            val frame = packet as FlvVideoPacket.Frame
            frame.annexB to (ts + frame.compositionTimeMs) * 1000L
        }
        val lumas = mutableListOf<Double>()
        runDecoder(format, inputs) { codec, index, _ ->
            codec.getOutputImage(index)?.use { image ->
                val plane = image.planes[0]
                var sum = 0L
                var count = 0
                for (y in 0 until image.height step 8) {
                    for (x in 0 until image.width step 8) {
                        sum += plane.buffer.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF
                        count++
                    }
                }
                lumas += sum.toDouble() / count
            }
        }
        return lumas
    }

    /** RMS level (0..1) of the left and right channel of each decoded AAC frame. */
    private fun decodeAudioRms(
        config: FlvAudioPacket.AacConfig,
        frames: List<Pair<FlvAudioPacket, Long>>,
    ): List<Pair<Double, Double>> {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            config.sampleRate,
            config.channelCount,
        ).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(config.audioSpecificConfig))
        }
        val inputs = frames.map { (packet, ts) -> (packet as FlvAudioPacket.AacFrame).data to ts * 1000L }
        val levels = mutableListOf<Pair<Double, Double>>()
        runDecoder(format, inputs) { codec, index, info ->
            val pcm = codec.getOutputBuffer(index)!!.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            pcm.position(info.offset)
            pcm.limit(info.offset + info.size)
            val samples = pcm.asShortBuffer()
            val frameCount = samples.remaining() / 2
            if (frameCount > 0) {
                var left = 0.0
                var right = 0.0
                repeat(frameCount) {
                    val l = samples.get() / 32768.0
                    val r = samples.get() / 32768.0
                    left += l * l
                    right += r * r
                }
                levels += sqrt(left / frameCount) to sqrt(right / frameCount)
            }
        }
        return levels
    }

    private fun runDecoder(
        format: MediaFormat,
        inputs: List<Pair<ByteArray, Long>>,
        onOutput: (MediaCodec, Int, MediaCodec.BufferInfo) -> Unit,
    ) {
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        try {
            var next = 0
            var eosSent = false
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + 120_000
            while (System.currentTimeMillis() < deadline) {
                if (!eosSent) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        if (next < inputs.size) {
                            val (data, ptsUs) = inputs[next++]
                            val buffer = codec.getInputBuffer(index)!!
                            buffer.clear()
                            buffer.put(data)
                            codec.queueInputBuffer(index, 0, data.size, ptsUs, 0)
                        } else {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 5_000)
                if (out >= 0) {
                    if (info.size > 0) onOutput(codec, out, info)
                    codec.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
            fail("decoder did not finish")
        } finally {
            // A codec that already failed throws here too, which would hide the failure above.
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun waitUntil(description: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            // Without auto reconnect an engine error is final, so waiting longer cannot help.
            engine.state.value.error?.let { fail("Engine failed while waiting for $description: $it; ${snapshot()}") }
            if (SystemClock.elapsedRealtime() > deadline) {
                fail("Timed out waiting for $description; ${snapshot()}")
            }
            Thread.sleep(20)
        }
    }

    private fun snapshot(): String = synchronized(recorder) {
        "engine=${engine.state.value}, ingest=${ingest.status.value}, " +
            "published=${recorder.published}, video=${recorder.video.size}, audio=${recorder.audio.size}"
    }

    /** The controller takes no port 0, so a port that was free a moment ago can be taken before it binds: try another. */
    private fun startIngest(): Int {
        repeat(5) {
            val port = ServerSocket(0).use { it.localPort }
            ingest.start(port, decodeVideo = true, decodeAudio = true)
            if (ingest.status.value.phase != RtmpIngestStatus.Phase.ERROR) return port
        }
        throw AssertionError("receive server could not listen: ${ingest.status.value.error}")
    }

    private companion object {
        const val DISPLAY_WIDTH = 640
        const val DISPLAY_HEIGHT = 360
    }
}
