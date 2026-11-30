package com.reaream.app.streaming

import com.reaream.app.streaming.ingest.ExternalAudioPacer

/**
 * Audio input for RTMP receive mode: mono PCM16 pushed from the ingest decoder, paced
 * against the wall clock so the outgoing stream keeps a steady audio track.
 *
 * Timestamps count emitted samples. When the camera's audio stalls, [fillSilence] adds
 * silence so the stream doesn't fall behind; input that runs too far ahead is dropped.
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
) {
    private val lock = Any()
    private var active = false
    private var framesEmitted = 0L
    private var startNs = 0L

    val isActive: Boolean
        get() = synchronized(lock) { active }

    fun start() {
        synchronized(lock) {
            active = true
            framesEmitted = 0L
            startNs = nanoTime()
        }
    }

    fun stop() {
        synchronized(lock) {
            active = false
        }
    }

    fun push(pcm: ByteArray) {
        val size = pcm.size - (pcm.size % BYTES_PER_FRAME)
        if (size <= 0) return
        synchronized(lock) {
            if (!active) return
            if (pacer.shouldDrop(nanoTime() - startNs, framesEmitted)) return
            emitLocked(pcm, size)
        }
    }

    /** Called periodically: emits silence when the input has fallen behind real time. */
    fun fillSilence() {
        synchronized(lock) {
            if (!active) return
            val frames = pacer.silenceFramesNeeded(nanoTime() - startNs, framesEmitted)
            if (frames > 0) {
                val bytes = (frames.coerceAtMost(maxSilenceFrames) * BYTES_PER_FRAME).toInt()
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
        framesEmitted += size / BYTES_PER_FRAME
    }

    private companion object {
        const val BYTES_PER_FRAME = 2
        const val MICROS_PER_SECOND = 1_000_000L
    }
}
