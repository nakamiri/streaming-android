package com.reaream.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioLevelThrottleTest {
    private var nowNs = 1_000_000_000L
    private val throttle = AudioLevelThrottle(intervalNs = 100) { nowNs }
    private val published = mutableListOf<Pair<Float, Float>>()

    private fun offer(input: Float, output: Float) = throttle.offer(input, output) { i, o -> published += i to o }

    @Test
    fun `first levels are published at once`() {
        offer(0.5f, 0.4f)

        assertEquals(listOf(0.5f to 0.4f), published)
    }

    @Test
    fun `levels inside the interval are held back`() {
        offer(0.5f, 0.4f)
        nowNs += 99
        offer(0.9f, 0.8f)

        assertEquals(1, published.size)
    }

    @Test
    fun `the peak since the last publish goes out when the interval has passed`() {
        offer(0.1f, 0.1f)
        nowNs += 50
        offer(0.9f, 0.2f)
        nowNs += 50
        offer(0.3f, 0.7f)

        assertEquals(0.9f to 0.7f, published.last())
    }

    @Test
    fun `a peak is not carried into the next interval`() {
        offer(0.9f, 0.9f)
        nowNs += 100
        offer(0.2f, 0.1f)

        assertEquals(0.2f to 0.1f, published.last())
    }

    @Test
    fun `reset publishes the next levels at once and drops the held peak`() {
        offer(0.1f, 0.1f)
        nowNs += 10
        offer(0.9f, 0.9f)
        throttle.reset()
        nowNs += 10
        offer(0.2f, 0.3f)

        assertEquals(0.2f to 0.3f, published.last())
    }
}
