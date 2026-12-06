package com.reaream.app.streaming

/**
 * Moves one source's timestamps (encoder frames, captured audio) onto the stream clock, which
 * counts from the moment the connection was ready, so video and audio share one zero.
 *
 * The source is aligned once and then follows its own clock. If its timestamps step back
 * (audio capture restarted on a source switch) it is aligned again at the current stream time.
 */
internal class StreamClockAligner {
    private var aligned = false
    private var offsetUs = 0L
    private var lastUs = -1L

    fun reset() {
        aligned = false
        offsetUs = 0L
        lastUs = -1L
    }

    fun align(sourceTimeUs: Long, streamTimeUs: Long): Long {
        if (!aligned || sourceTimeUs + offsetUs <= lastUs) {
            offsetUs = maxOf(streamTimeUs, lastUs + 1) - sourceTimeUs
            aligned = true
        }
        lastUs = sourceTimeUs + offsetUs
        return lastUs
    }
}
