package com.reaream.app.streaming.gl

/**
 * Turns input frame timestamps into encoder presentation times.
 *
 * The first frame starts at 0. When the input switches clocks (camera <-> RTMP decoder,
 * see [requestRebase]) the next frame continues [rebaseGapNs] after the last one instead
 * of jumping, and presentation times never go backwards, so a running encoder and the
 * outgoing stream are not disturbed.
 */
internal class EncoderTimeline(private val rebaseGapNs: Long) {
    private var started = false
    private var baseTimestampNs = 0L
    private var lastPresentationNs = -1L
    private var rebasePending = false

    /** Starts over at 0 (new encoder surface). */
    fun reset() {
        started = false
        baseTimestampNs = 0L
        lastPresentationNs = -1L
        rebasePending = false
    }

    /** The next frame comes from a different clock. */
    fun requestRebase() {
        rebasePending = true
    }

    fun presentationTimeNs(frameTimestampNs: Long): Long {
        if (!started) {
            started = true
            baseTimestampNs = frameTimestampNs
        } else if (rebasePending) {
            // The base can be negative (camera boot-time clock -> decoder clock near zero).
            baseTimestampNs = frameTimestampNs - lastPresentationNs - rebaseGapNs
        }
        rebasePending = false
        val presentationNs = nextPresentationTimeNs(frameTimestampNs - baseTimestampNs, lastPresentationNs)
        lastPresentationNs = presentationNs
        return presentationNs
    }
}

/** Keeps encoder presentation times strictly increasing (input clocks can step back on a source switch). */
internal fun nextPresentationTimeNs(candidateNs: Long, lastPresentationNs: Long): Long {
    val nonNegative = candidateNs.coerceAtLeast(0L)
    return if (lastPresentationNs >= 0L && nonNegative <= lastPresentationNs) {
        lastPresentationNs + MIN_PRESENTATION_STEP_NS
    } else {
        nonNegative
    }
}

private const val MIN_PRESENTATION_STEP_NS = 1_000_000L
