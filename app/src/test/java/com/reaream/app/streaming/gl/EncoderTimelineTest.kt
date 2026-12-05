package com.reaream.app.streaming.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderTimelineTest {

    private val gap = 33_000_000L
    private val ms = 1_000_000L

    @Test
    fun `first frame starts at zero and later frames follow the input clock`() {
        val timeline = EncoderTimeline(gap)

        assertEquals(0L, timeline.presentationTimeNs(5_000 * ms))
        assertEquals(33 * ms, timeline.presentationTimeNs(5_033 * ms))
        assertEquals(66 * ms, timeline.presentationTimeNs(5_066 * ms))
    }

    @Test
    fun `switching to a source with an earlier clock continues right after the last frame`() {
        val timeline = EncoderTimeline(gap)
        timeline.presentationTimeNs(90_000 * ms) // camera clock
        val beforeSwitch = timeline.presentationTimeNs(90_100 * ms)

        timeline.requestRebase()
        // Decoder clock starts near zero, so the new base is negative.
        val first = timeline.presentationTimeNs(10 * ms)
        val second = timeline.presentationTimeNs(43 * ms)

        assertEquals(beforeSwitch + gap, first)
        assertEquals(first + 33 * ms, second)
    }

    @Test
    fun `switching to a source with a later clock does not jump ahead`() {
        val timeline = EncoderTimeline(gap)
        timeline.presentationTimeNs(0)
        val beforeSwitch = timeline.presentationTimeNs(100 * ms)

        timeline.requestRebase()

        assertEquals(beforeSwitch + gap, timeline.presentationTimeNs(3_600_000 * ms))
    }

    @Test
    fun `rebase applies only to the next frame`() {
        val timeline = EncoderTimeline(gap)
        timeline.presentationTimeNs(0)
        timeline.requestRebase()
        val afterSwitch = timeline.presentationTimeNs(1_000 * ms)

        assertEquals(afterSwitch + 20 * ms, timeline.presentationTimeNs(1_020 * ms))
    }

    @Test
    fun `presentation time never goes backwards when the input clock steps back`() {
        val timeline = EncoderTimeline(gap)
        val inputs = longArrayOf(0, 33, 66, 50, 50, 10, 100, 99).map { it * ms }

        val outputs = inputs.map { timeline.presentationTimeNs(it) }

        outputs.zipWithNext().forEach { (a, b) -> assertTrue("$outputs", b > a) }
        assertEquals(100 * ms, outputs[6])
    }

    @Test
    fun `reset starts a new encoder at zero and drops a pending rebase`() {
        val timeline = EncoderTimeline(gap)
        timeline.presentationTimeNs(0)
        timeline.presentationTimeNs(500 * ms)
        timeline.requestRebase()

        timeline.reset()

        assertEquals(0L, timeline.presentationTimeNs(7_000 * ms))
        assertEquals(33 * ms, timeline.presentationTimeNs(7_033 * ms))
    }
}
