package com.reaream.app.streaming

import com.reaream.app.streaming.StreamingEngine.ConnectionQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBitrateControllerTest {

    private val configured = 6000

    /** Runs the controller as the stats loop does: judge, then feed, for [seconds] seconds. */
    private fun AdaptiveBitrateController.run(seconds: Int, thermal: Boolean, sentKbps: (requested: Int) -> Int) {
        repeat(seconds) {
            val requested = resolveRequestedVideoBitrateKbps(configured, loweredKbps, thermal)
            onSecond(judgeConnectionQuality(true, sentKbps(requested), requested), configured)
        }
    }

    @Test
    fun `three poor seconds lower the bitrate by a quarter`() {
        val controller = AdaptiveBitrateController()
        assertFalse(controller.onSecond(ConnectionQuality.POOR, configured))
        assertFalse(controller.onSecond(ConnectionQuality.POOR, configured))
        assertTrue(controller.onSecond(ConnectionQuality.POOR, configured))
        assertEquals(4500, controller.loweredKbps)
    }

    @Test
    fun `lowering stops at 40 percent of the configured bitrate`() {
        val controller = AdaptiveBitrateController()
        repeat(30) { controller.onSecond(ConnectionQuality.POOR, configured) }
        assertEquals(2400, controller.loweredKbps)
    }

    @Test
    fun `a fair second breaks the poor streak`() {
        val controller = AdaptiveBitrateController()
        controller.onSecond(ConnectionQuality.POOR, configured)
        controller.onSecond(ConnectionQuality.POOR, configured)
        controller.onSecond(ConnectionQuality.FAIR, configured)
        controller.onSecond(ConnectionQuality.POOR, configured)
        assertEquals(0, controller.loweredKbps)
    }

    @Test
    fun `recovers to the configured bitrate after two step-downs once sending keeps up`() {
        val controller = AdaptiveBitrateController()
        controller.run(6, thermal = false) { 0 }
        assertEquals(3375, controller.loweredKbps)

        controller.run(30, thermal = false) { requested -> requested }

        assertEquals(0, controller.loweredKbps)
    }

    @Test
    fun `recovers while thermal mitigation caps the bitrate`() {
        val controller = AdaptiveBitrateController()
        controller.run(6, thermal = true) { 0 }
        assertTrue(controller.loweredKbps > 0)

        controller.run(30, thermal = true) { requested -> requested }

        assertEquals(0, controller.loweredKbps)
    }

    @Test
    fun `sending at the lowered target is judged good`() {
        assertEquals(ConnectionQuality.GOOD, judgeConnectionQuality(true, sentKbps = 3375, requestedKbps = 3375))
        assertEquals(ConnectionQuality.FAIR, judgeConnectionQuality(true, sentKbps = 2000, requestedKbps = 3375))
        assertEquals(ConnectionQuality.POOR, judgeConnectionQuality(true, sentKbps = 1000, requestedKbps = 3375))
        assertEquals(ConnectionQuality.POOR, judgeConnectionQuality(false, sentKbps = 3375, requestedKbps = 3375))
    }

    @Test
    fun `a filling send queue is poor even when the bitrate looks fine`() {
        assertEquals(
            ConnectionQuality.POOR,
            judgeConnectionQuality(true, sentKbps = 6000, requestedKbps = 6000, queueUsage = 0.25f),
        )
        assertEquals(
            ConnectionQuality.FAIR,
            judgeConnectionQuality(true, sentKbps = 6000, requestedKbps = 6000, queueUsage = 0.1f),
        )
    }

    @Test
    fun `frames dropped from the send queue are poor`() {
        assertEquals(
            ConnectionQuality.POOR,
            judgeConnectionQuality(true, sentKbps = 6000, requestedKbps = 6000, queueDrops = 1, queueUsage = 0f),
        )
    }

    @Test
    fun `an empty send queue is good while a still scene undershoots the target`() {
        assertEquals(
            ConnectionQuality.GOOD,
            judgeConnectionQuality(true, sentKbps = 800, requestedKbps = 6000, queueUsage = 0f),
        )
    }

    @Test
    fun `nothing sent is poor even with an empty queue`() {
        assertEquals(
            ConnectionQuality.POOR,
            judgeConnectionQuality(true, sentKbps = 0, requestedKbps = 6000, queueUsage = 0f),
        )
    }

    @Test
    fun `reset forgets the lowered bitrate`() {
        val controller = AdaptiveBitrateController()
        repeat(3) { controller.onSecond(ConnectionQuality.POOR, configured) }
        controller.reset()
        assertEquals(0, controller.loweredKbps)
    }
}
