package com.reaream.app.streaming.ingest

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.reaream.app.streaming.HardwareCodecs
import com.reaream.app.streaming.SelectedCodec
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One compressed access unit waiting for a decoder input buffer. */
internal class EncodedSample(
    val data: ByteArray,
    val presentationTimeUs: Long,
    val isKeyFrame: Boolean,
)

/** What [RtmpIngestController] needs from a running decoder. */
internal interface IngestDecoder {
    /** Set when the codec hit an error; the controller then recreates the decoder. */
    val failure: Throwable?
    /** "HW" or "SW" for the on-screen status; null when unknown. */
    val codecLabel: String? get() = null
    fun submit(sample: EncodedSample)
    fun release()
}

/** Creates decoders; replaced by fakes in unit tests. */
internal interface IngestDecoderFactory {
    /** Returns null when [sink] has no Surface to render into yet. Throws when the codec cannot start. */
    fun createVideo(
        config: FlvVideoPacket.Config,
        widthHint: Int,
        heightHint: Int,
        sink: IngestVideoSink,
        onSourceSize: (width: Int, height: Int) -> Unit,
        onFrameRendered: () -> Unit,
    ): IngestDecoder?

    /** Throws when the codec cannot start. */
    fun createAudio(config: FlvAudioPacket.AacConfig, onPcm: (ByteArray) -> Unit): IngestDecoder
}

internal object MediaCodecDecoderFactory : IngestDecoderFactory {
    override fun createVideo(
        config: FlvVideoPacket.Config,
        widthHint: Int,
        heightHint: Int,
        sink: IngestVideoSink,
        onSourceSize: (width: Int, height: Int) -> Unit,
        onFrameRendered: () -> Unit,
    ): IngestDecoder? {
        val surface = sink.acquireIngestSurface(widthHint, heightHint) ?: return null
        return IngestVideoDecoder.create(config, widthHint, heightHint, surface, onSourceSize, onFrameRendered)
    }

    override fun createAudio(config: FlvAudioPacket.AacConfig, onPcm: (ByteArray) -> Unit): IngestDecoder =
        IngestAudioDecoder.create(config, onPcm)
}

/**
 * Base for a MediaCodec decoder fed from a bounded queue with dedicated
 * input/output threads. When the queue overflows, it is cleared and video resumes
 * at a key frame (the overflowing one if it is) so the decoder never sees broken references.
 */
internal abstract class QueuedDecoder(
    private val name: String,
    private val codec: MediaCodec,
    private val requireKeyFrame: Boolean,
    private val selected: SelectedCodec?,
    private val log: IngestLogger = AndroidIngestLogger,
) : IngestDecoder {
    override val codecLabel: String? get() = selected?.label

    private val queue = LinkedBlockingQueue<EncodedSample>(QUEUE_CAPACITY)
    @Volatile private var running = true
    @Volatile private var waitingForKeyFrame = requireKeyFrame
    @Volatile final override var failure: Throwable? = null
        private set

    private val inputThread = Thread({ inputLoop() }, "$name-in")
    private val outputThread = Thread({ outputLoop() }, "$name-out")

    protected fun startThreads() {
        inputThread.start()
        outputThread.start()
    }

    val isRunning: Boolean get() = running && failure == null

    override fun submit(sample: EncodedSample) {
        if (!isRunning) return
        if (waitingForKeyFrame) {
            if (!sample.isKeyFrame) return
            waitingForKeyFrame = false
        }
        if (!queue.offer(sample)) {
            queue.clear()
            if (sample.isKeyFrame || !requireKeyFrame) {
                log.warn("$name queue overflow, dropped queued samples")
                queue.offer(sample)
            } else {
                log.warn("$name queue overflow, dropping until next key frame")
                waitingForKeyFrame = true
            }
        }
    }

    override fun release() {
        running = false
        inputThread.interrupt()
        outputThread.interrupt()
        try {
            inputThread.join(500)
            outputThread.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
        queue.clear()
    }

    private fun inputLoop() {
        // Frames after a dropped one refer to it, so they are skipped up to the next key frame.
        var skipToKeyFrame = false
        try {
            while (running) {
                val sample = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (skipToKeyFrame && !sample.isKeyFrame) continue
                skipToKeyFrame = false
                var index = -1
                while (running && index < 0) {
                    index = codec.dequeueInputBuffer(10_000)
                }
                if (index < 0) break
                val buffer = codec.getInputBuffer(index) ?: continue
                buffer.clear()
                if (sample.data.size > buffer.capacity()) {
                    log.warn("$name sample ${sample.data.size}B exceeds input buffer ${buffer.capacity()}B")
                    codec.queueInputBuffer(index, 0, 0, sample.presentationTimeUs, 0)
                    skipToKeyFrame = requireKeyFrame
                    continue
                }
                buffer.put(sample.data)
                val flags = if (sample.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                codec.queueInputBuffer(index, 0, sample.data.size, sample.presentationTimeUs, flags)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (running) fail(e)
        }
    }

    private fun outputLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onOutputFormatChanged(codec.outputFormat)
                    index >= 0 -> onOutputBuffer(codec, index, info)
                }
            }
        } catch (e: Exception) {
            if (running) fail(e)
        }
    }

    private fun fail(e: Throwable) {
        log.error("$name decoder failed", e)
        failure = e
    }

    protected abstract fun onOutputFormatChanged(format: MediaFormat)

    protected abstract fun onOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo)

    companion object {
        internal const val QUEUE_CAPACITY = 90
        const val MAX_INPUT_SIZE = 4 * 1024 * 1024
    }
}

/** Decodes H.264/H.265 into the GL pipeline's input Surface with steady pacing. */
internal class IngestVideoDecoder private constructor(
    codec: MediaCodec,
    selected: SelectedCodec,
    val config: FlvVideoPacket.Config,
    private val onSourceSize: (width: Int, height: Int) -> Unit,
    private val onFrameRendered: () -> Unit,
) : QueuedDecoder("RtmpVideo", codec, requireKeyFrame = true, selected) {

    private val clock = PlayoutClock()

    override fun onOutputFormatChanged(format: MediaFormat) {
        val width = if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else {
            format.getInteger(MediaFormat.KEY_WIDTH)
        }
        val height = if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else {
            format.getInteger(MediaFormat.KEY_HEIGHT)
        }
        Log.i(TAG, "Video output format: ${width}x$height")
        onSourceSize(width, height)
    }

    override fun onOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.size == 0) {
            codec.releaseOutputBuffer(index, false)
            return
        }
        val now = System.nanoTime()
        val target = clock.renderTimeNs(info.presentationTimeUs, now)
        val waitNs = target - now
        if (waitNs > 0) {
            Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
        }
        codec.releaseOutputBuffer(index, target)
        onFrameRendered()
    }

    companion object {
        private const val TAG = "RtmpIngestDecoder"

        fun create(
            config: FlvVideoPacket.Config,
            widthHint: Int,
            heightHint: Int,
            surface: Surface,
            onSourceSize: (width: Int, height: Int) -> Unit,
            onFrameRendered: () -> Unit,
        ): IngestVideoDecoder {
            val mime = config.codec.mimeType
            val format = MediaFormat.createVideoFormat(mime, widthHint, heightHint).apply {
                config.csd.forEachIndexed { index, csd -> setByteBuffer("csd-$index", ByteBuffer.wrap(csd)) }
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                // KEY_LOW_LATENCY (API 30+); ignored by older decoders.
                setInteger("low-latency", 1)
                // Realtime priority: the decoder keeps up with live input before background work.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            val (codec, selected) = HardwareCodecs.create(mime, encoder = false, widthHint, heightHint) { codec ->
                codec.configure(format, surface, null, 0)
                codec.start()
                codec
            }
            Log.i(TAG, "Video decoder started: $mime ${widthHint}x$heightHint (${selected.name}, ${selected.label})")
            return IngestVideoDecoder(codec, selected, config, onSourceSize, onFrameRendered).also { it.startThreads() }
        }
    }
}

/** Decodes AAC and hands 44.1 kHz stereo PCM (mono sources copied to both channels) to [onPcm]. */
internal class IngestAudioDecoder private constructor(
    codec: MediaCodec,
    val config: FlvAudioPacket.AacConfig,
    private val onPcm: (ByteArray) -> Unit,
) : QueuedDecoder("RtmpAudio", codec, requireKeyFrame = false, selected = null) {

    private val resampler = PcmResampler(targetChannels = 2)
    @Volatile private var sampleRate = config.sampleRate
    @Volatile private var channelCount = config.channelCount
    private var scratch = ByteArray(0)

    override fun onOutputFormatChanged(format: MediaFormat) {
        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        Log.i(TAG, "Audio output format: ${sampleRate}Hz ${channelCount}ch")
    }

    override fun onOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val buffer = codec.getOutputBuffer(index)
        if (buffer != null && info.size > 0) {
            if (scratch.size < info.size) scratch = ByteArray(info.size)
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            buffer.get(scratch, 0, info.size)
            val pcm = resampler.convert(scratch, info.size, sampleRate, channelCount)
            if (pcm.isNotEmpty()) onPcm(pcm)
        }
        codec.releaseOutputBuffer(index, false)
    }

    companion object {
        private const val TAG = "RtmpIngestDecoder"

        fun create(config: FlvAudioPacket.AacConfig, onPcm: (ByteArray) -> Unit): IngestAudioDecoder {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                config.sampleRate,
                config.channelCount,
            ).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(config.audioSpecificConfig))
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            // AAC stays on the platform's default (software) decoder: it costs little CPU, and
            // hardware AAC decoders are meant for playback offload, not for handing PCM back.
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                codec.release()
                throw e
            }
            Log.i(TAG, "Audio decoder started: ${config.sampleRate}Hz ${config.channelCount}ch")
            return IngestAudioDecoder(codec, config, onPcm).also { it.startThreads() }
        }
    }
}
