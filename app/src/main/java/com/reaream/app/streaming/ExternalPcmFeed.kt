package com.reaream.app.streaming

import com.reaream.app.streaming.ingest.ExternalAudioPacer
import com.reaream.app.streaming.ingest.dropFramesEvenly

/**
 * Audio input for RTMP receive mode: 44.1 kHz stereo PCM16 pushed from the ingest decoder,
 * paced against the wall clock so the outgoing stream keeps a steady audio track. Emitted
 * as stereo, or downmixed to mono when the outgoing stream is mono.
 *
 * Timestamps count emitted samples. When the source's audio stalls, [fillSilence] adds
 * silence so the stream doesn't fall behind; input that runs ahead is thinned back to the
 * pacer's target, or dropped whole when it is far ahead.
 * Mute and gain apply to everything emitted, like the microphone path.
 */
internal class ExternalPcmFeed(
    private val sampleRate: Int,
    private val pacer: ExternalAudioPacer,
    private val nanoTime: () -> Long,
    private val isMuted: () -> Boolean,
    private val gain: () -> Float,
    private val onAudioData: (pcm: ByteArray, timestampUs: Long, inputLevel: Float, outputLevel: Float) -> Unit,
    private val maxSilenceFrames: Long = sampleRate.toLong(),
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var active = false
    private var framesEmitted = 0L
    private var startNs = 0L
    private var outputChannels = 2
    // Logged once per run of trimmed input, not once per buffer.
    private var trimming = false

    val isActive: Boolean
        get() = synchronized(lock) { active }

    /** [outputChannels]: 2 keeps the input's stereo, 1 downmixes. */
    fun start(outputChannels: Int = 2) {
        require(outputChannels == 1 || outputChannels == 2) { "Unsupported channel count $outputChannels" }
        synchronized(lock) {
            this.outputChannels = outputChannels
            active = true
            framesEmitted = 0L
            trimming = false
            startNs = nanoTime()
        }
    }

    fun stop() {
        synchronized(lock) {
            active = false
        }
    }

    fun push(pcm: ByteArray) {
        val size = pcm.size - (pcm.size % INPUT_BYTES_PER_FRAME)
        if (size <= 0) return
        synchronized(lock) {
            if (!active) return
            val frames = size / INPUT_BYTES_PER_FRAME
            val elapsedNs = nanoTime() - startNs
            val drop = pacer.framesToDrop(elapsedNs, framesEmitted, frames)
            if (drop > 0 && !trimming) {
                log("Source audio ${(framesEmitted * MICROS_PER_SECOND / sampleRate - elapsedNs / 1000) / 1000} ms ahead: trimming it")
            }
            trimming = drop > 0
            if (drop >= frames) return
            val input = if (drop > 0) dropFramesEvenly(pcm, frames, INPUT_BYTES_PER_FRAME, drop) else pcm
            val inputSize = (frames - drop) * INPUT_BYTES_PER_FRAME
            if (outputChannels == 2) {
                emitLocked(input, inputSize)
            } else {
                val mono = stereoToMonoPcm16(input, inputSize)
                emitLocked(mono, mono.size)
            }
        }
    }

    /** Called periodically: emits silence when the input has fallen behind real time. */
    fun fillSilence() {
        synchronized(lock) {
            if (!active) return
            val frames = pacer.silenceFramesNeeded(nanoTime() - startNs, framesEmitted)
            if (frames > 0) {
                val filled = frames.coerceAtMost(maxSilenceFrames)
                log("Source audio stalled: inserted ${filled * 1000 / sampleRate} ms of silence")
                val bytes = (filled * 2 * outputChannels).toInt()
                emitLocked(ByteArray(bytes), bytes)
            }
        }
    }

    private fun emitLocked(pcm: ByteArray, size: Int) {
        val timestampUs = framesEmitted * MICROS_PER_SECOND / sampleRate
        val inputLevel = calculatePcm16Level(pcm, size)
        if (isMuted()) {
            onAudioData(ByteArray(size), timestampUs, inputLevel, 0f)
        } else {
            val output = applyGain(pcm, size, gain())
            onAudioData(output, timestampUs, inputLevel, calculatePcm16Level(output, size))
        }
        framesEmitted += size / (2 * outputChannels)
    }

    private companion object {
        const val INPUT_BYTES_PER_FRAME = 4
        const val MICROS_PER_SECOND = 1_000_000L
    }
}
