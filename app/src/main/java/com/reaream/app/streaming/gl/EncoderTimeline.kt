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
    private var lastNowNs = 0L
    private var lateShiftNs = 0L
    private var lateAtNs = 0L

    /** Starts over at 0 (new encoder surface). */
    fun reset() {
        started = false
        baseTimestampNs = 0L
        lastPresentationNs = -1L
        rebasePending = false
        lateShiftNs = 0L
    }

    /** The next frame comes from a different clock. */
    fun requestRebase() {
        rebasePending = true
    }

    /** [nowNs] is the wall clock (System.nanoTime) at this frame; it tells a pause from a change of clock. */
    fun presentationTimeNs(frameTimestampNs: Long, nowNs: Long): Long {
        if (!started) {
            started = true
            baseTimestampNs = frameTimestampNs
        } else {
            val wallStepNs = nowNs - lastNowNs
            val frameStepNs = frameTimestampNs - baseTimestampNs - lastPresentationNs
            val driftNs = frameStepNs - wallStepNs
            val afterLateFrame = lateShiftNs > 0L && nowNs - lateAtNs < CLOCK_STEP_NS && driftNs > lateShiftNs / 2
            if (rebasePending || isClockStep(driftNs) || afterLateFrame) {
                // The base can be negative (camera boot-time clock -> decoder clock near zero).
                baseTimestampNs = frameTimestampNs - lastPresentationNs - maxOf(rebaseGapNs, wallStepNs)
                lateShiftNs = 0L
                // A frame a stalled renderer held up lands at "now"; the fresh one after it adds the stall again.
                if (!rebasePending && driftNs < 0L && frameStepNs >= 0L) {
                    lateShiftNs = -driftNs
                    lateAtNs = nowNs
                }
            }
        }
        rebasePending = false
        lastNowNs = nowNs
        val presentationNs = nextPresentationTimeNs(frameTimestampNs - baseTimestampNs, lastPresentationNs)
        lastPresentationNs = presentationNs
        return presentationNs
    }
}

/**
 * A frame whose timestamp moved this much more or less than the wall clock is on another clock. A frame the old
 * source left behind can take the requested rebase, and the new source's first frame then lands off by the
 * distance between the two clocks (hours from a decoder clock near zero to a camera clock at boot time).
 */
private fun isClockStep(driftNs: Long): Boolean = driftNs > CLOCK_STEP_NS || driftNs < -CLOCK_STEP_NS

private const val CLOCK_STEP_NS = 1_000_000_000L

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
