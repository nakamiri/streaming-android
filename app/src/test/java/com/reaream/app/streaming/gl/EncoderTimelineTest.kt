package com.reaream.app.streaming.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderTimelineTest {

    private val gap = 33_000_000L
    private val ms = 1_000_000L
    private var nowNs = 0L

    /** One frame, [wallMs] of wall clock after the one before. */
    private fun EncoderTimeline.frame(timestampNs: Long, wallMs: Long = 33): Long {
        nowNs += wallMs * ms
        return presentationTimeNs(timestampNs, nowNs)
    }

    @Test
    fun `first frame starts at zero and later frames follow the input clock`() {
        val timeline = EncoderTimeline(gap)

        assertEquals(0L, timeline.frame(5_000 * ms))
        assertEquals(33 * ms, timeline.frame(5_033 * ms))
        assertEquals(66 * ms, timeline.frame(5_066 * ms))
    }

    @Test
    fun `switching to a source with an earlier clock continues right after the last frame`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(90_000 * ms) // camera clock
        val beforeSwitch = timeline.frame(90_100 * ms)

        timeline.requestRebase()
        // Decoder clock starts near zero, so the new base is negative.
        val first = timeline.frame(10 * ms)
        val second = timeline.frame(43 * ms)

        assertEquals(beforeSwitch + gap, first)
        assertEquals(first + 33 * ms, second)
    }

    @Test
    fun `switching to a source with a later clock does not jump ahead`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(0)
        val beforeSwitch = timeline.frame(100 * ms)

        timeline.requestRebase()

        assertEquals(beforeSwitch + gap, timeline.frame(3_600_000 * ms))
    }

    @Test
    fun `a frame left over from the old source does not send the new source hours ahead`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(1_000 * ms) // decoder clock
        val beforeSwitch = timeline.frame(1_100 * ms)

        timeline.requestRebase()
        val leftover = timeline.frame(1_133 * ms) // one more decoder frame takes the rebase
        val camera = timeline.frame(7_200_000 * ms) // camera clock, two hours of uptime
        val next = timeline.frame(7_200_033 * ms)

        assertEquals(beforeSwitch + gap, leftover)
        assertEquals(leftover + gap, camera)
        assertEquals(camera + 33 * ms, next)
    }

    @Test
    fun `a pause keeps its length`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(0)

        assertEquals(12_000 * ms, timeline.frame(12_000 * ms, wallMs = 12_000))
    }

    @Test
    fun `frames held up by a stalled renderer do not leave the ones after them ahead`() {
        for (stallMs in 900L..1_200L) for (lateFrames in 1..2) for (latencyMs in 6L..26L step 10) {
            val timeline = EncoderTimeline(gap)
            nowNs = 0L
            timeline.frame(0, wallMs = 0)
            val before = timeline.frame(16 * ms, wallMs = 16)
            val wallBefore = nowNs
            // Frames queued before the stall come out first, then one captured [latencyMs] ago.
            timeline.frame(32 * ms, wallMs = stallMs)
            if (lateFrames == 2) timeline.frame(48 * ms, wallMs = 2)
            nowNs += 16 * ms
            val fresh = timeline.presentationTimeNs(nowNs - latencyMs * ms, nowNs)

            val aheadMs = ((fresh - before) - (nowNs - wallBefore)) / ms
            assertTrue("stall $stallMs ms, $lateFrames late: $aheadMs ms ahead", aheadMs in -100..100)
        }
    }

    @Test
    fun `a clock a few seconds away is still another clock`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(0)

        assertEquals(gap, timeline.frame(3_000 * ms))
    }

    @Test
    fun `a switch after a pause continues by the length of the pause`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(90_000 * ms)
        timeline.requestRebase()

        assertEquals(2_000 * ms, timeline.frame(10 * ms, wallMs = 2_000))
    }

    @Test
    fun `rebase applies only to the next frame`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(0)
        timeline.requestRebase()
        val afterSwitch = timeline.frame(1_000 * ms)

        assertEquals(afterSwitch + 20 * ms, timeline.frame(1_020 * ms))
    }

    @Test
    fun `presentation time never goes backwards when the input clock steps back`() {
        val timeline = EncoderTimeline(gap)
        val inputs = longArrayOf(0, 33, 66, 50, 50, 10, 100, 99).map { it * ms }

        val outputs = inputs.map { timeline.frame(it) }

        outputs.zipWithNext().forEach { (a, b) -> assertTrue("$outputs", b > a) }
        assertEquals(100 * ms, outputs[6])
    }

    @Test
    fun `reset starts a new encoder at zero`() {
        val timeline = EncoderTimeline(gap)
        timeline.frame(0)
        timeline.frame(500 * ms)
        timeline.requestRebase()

        timeline.reset()

        assertEquals(0L, timeline.frame(7_000 * ms))
        assertEquals(33 * ms, timeline.frame(7_033 * ms))
    }
}
