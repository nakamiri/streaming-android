package com.reaream.app.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.reaream.app.streaming.protocol.RtmpConnection
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Stands in for an external RTMP source such as an action cam: encodes a bright test picture (H.264) and a tone (AAC)
 * with the device's MediaCodec encoders, then publishes them in real time over RTMP with
 * the same client library the app uses for YouTube.
 *
 * Audio is stereo: a loud tone on the left and a quiet one on the right, so a receiver
 * that merged or swapped the channels can be told apart.
 */
class SyntheticCamera(
    private val width: Int = 640,
    private val height: Int = 360,
    private val fps: Int = 30,
    private val durationSeconds: Int = 5,
) {
    private val channels = 2

    class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    private lateinit var videoConfig: ByteArray
    private val videoFrames = mutableListOf<Sample>()
    private val audioFrames = mutableListOf<Sample>()

    /** Luma of the test picture; the composited output must be far brighter than the gray shown with no picture. */
    val pictureLuma = 200

    fun encode() {
        encodeVideo()
        encodeAudio()
    }

    /**
     * Connects to [url] and sends everything paced to the wall clock.
     * [whileSending] runs between samples (for sampling state during the stream).
     */
    fun publish(url: String, whileSending: () -> Unit = {}) {
        val connection = RtmpConnection(url, width, height, SAMPLE_RATE, stereo = true)
        runBlocking { connection.connect() }
        try {
            check(connection.sendVideo(videoConfig, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                "camera could not send SPS/PPS"
            }
            val samples = (videoFrames.map { true to it } + audioFrames.map { false to it })
                .sortedBy { it.second.ptsUs }
            val startNs = System.nanoTime()
            for ((isVideo, sample) in samples) {
                val dueNs = startNs + sample.ptsUs * 1000L
                // Also when running behind schedule, so the caller still gets to look.
                whileSending()
                while (System.nanoTime() < dueNs) {
                    Thread.sleep(2)
                    whileSending()
                }
                val sent = if (isVideo) {
                    connection.sendVideo(sample.data, sample.ptsUs, sample.flags)
                } else {
                    connection.sendAudio(sample.data, sample.ptsUs, sample.flags)
                }
                check(sent) { "camera lost the connection" }
            }
        } finally {
            runBlocking { connection.disconnect() }
        }
    }

    private fun encodeVideo() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        var formatConfig: ByteArray? = null
        try {
            val frameCount = fps * durationSeconds
            var queued = 0
            var done = false
            val info = MediaCodec.BufferInfo()
            while (!done) {
                if (queued <= frameCount) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val ptsUs = queued * 1_000_000L / fps
                        if (queued == frameCount) {
                            codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            fillPicture(codec, index, queued)
                            codec.queueInputBuffer(index, 0, width * height * 3 / 2, ptsUs, 0)
                        }
                        queued++
                    }
                }
                when (val out = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> formatConfig = csdOf(codec.outputFormat)
                    else -> if (out >= 0) {
                        val data = copy(codec.getOutputBuffer(out)!!, info)
                        when {
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> videoConfig = data
                            data.isNotEmpty() -> videoFrames += Sample(data, info.presentationTimeUs, info.flags)
                        }
                        done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(out, false)
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        if (!::videoConfig.isInitialized) {
            videoConfig = checkNotNull(formatConfig) { "encoder produced no SPS/PPS" }
        }
        check(videoFrames.size >= fps * durationSeconds / 2) { "only ${videoFrames.size} video frames encoded" }
    }

    /** Bright background with a moving dark bar, so consecutive frames differ. */
    private fun fillPicture(codec: MediaCodec, index: Int, frame: Int) {
        val image = checkNotNull(codec.getInputImage(index)) { "encoder has no flexible YUV input" }
        val barX = (frame * 8) % width
        image.planes.forEachIndexed { plane, p ->
            val w = if (plane == 0) width else width / 2
            val h = if (plane == 0) height else height / 2
            val buffer = p.buffer
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val value = when {
                        plane != 0 -> 128
                        x in barX until barX + 32 -> 40
                        else -> pictureLuma
                    }
                    buffer.put(y * p.rowStride + x * p.pixelStride, value.toByte())
                }
            }
        }
    }

    private fun encodeAudio() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAME_SAMPLES * 2 * channels)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        try {
            val totalSamples = SAMPLE_RATE * durationSeconds
            var written = 0
            var eosQueued = false
            var done = false
            val info = MediaCodec.BufferInfo()
            while (!done) {
                if (!eosQueued) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val ptsUs = written * 1_000_000L / SAMPLE_RATE
                        if (written >= totalSamples) {
                            codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else {
                            val buffer = codec.getInputBuffer(index)!!
                            buffer.clear()
                            val count = minOf(AAC_FRAME_SAMPLES, totalSamples - written, buffer.remaining() / (2 * channels))
                            for (i in 0 until count) {
                                val wave = sin(2 * PI * TONE_HZ * (written + i) / SAMPLE_RATE)
                                for (amplitude in listOf(TONE_AMPLITUDE, RIGHT_TONE_AMPLITUDE)) {
                                    val s = (wave * amplitude).roundToInt()
                                    buffer.put((s and 0xFF).toByte())
                                    buffer.put((s shr 8).toByte())
                                }
                            }
                            codec.queueInputBuffer(index, 0, count * 2 * channels, ptsUs, 0)
                            written += count
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    val data = copy(codec.getOutputBuffer(out)!!, info)
                    // The client builds the AAC sequence header itself from setAudioInfo.
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && data.isNotEmpty()) {
                        audioFrames += Sample(data, info.presentationTimeUs, info.flags)
                    }
                    done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(out, false)
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        check(audioFrames.size >= totalAudioFrames() / 2) { "only ${audioFrames.size} audio frames encoded" }
    }

    private fun totalAudioFrames() = SAMPLE_RATE * durationSeconds / AAC_FRAME_SAMPLES

    private fun csdOf(format: MediaFormat): ByteArray? {
        val parts = listOfNotNull(format.getByteBuffer("csd-0"), format.getByteBuffer("csd-1"))
        if (parts.isEmpty()) return null
        return parts.fold(ByteArray(0)) { acc, b -> acc + ByteArray(b.remaining()).also { b.duplicate().get(it) } }
    }

    private fun copy(buffer: ByteBuffer, info: MediaCodec.BufferInfo): ByteArray {
        val dup = buffer.duplicate()
        dup.position(info.offset)
        dup.limit(info.offset + info.size)
        return ByteArray(info.size).also { dup.get(it) }
    }

    companion object {
        const val SAMPLE_RATE = 44_100
        const val AAC_FRAME_SAMPLES = 1024
        const val TONE_HZ = 1000.0
        /** Left channel, half of full scale: RMS about 0.35. */
        const val TONE_AMPLITUDE = 16_384.0
        /** Right channel, an eighth of full scale: RMS about 0.09. */
        const val RIGHT_TONE_AMPLITUDE = 4_096.0
    }
}
