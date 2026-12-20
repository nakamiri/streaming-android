package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapRequestGateTest {

    private val gate = MapRequestGate()

    private fun request(
        northM: Double = 0.0,
        zoom: Int = 15,
        showMarker: Boolean = true,
        sizePx: Int = 315,
    ) = MapRequest(
        latitude = 35.6814 + northM / 111_194.93,
        longitude = 139.7670,
        zoom = zoom,
        showMarker = showMarker,
        sizePx = sizePx,
    )

    @Test
    fun `first request is fetched`() {
        assertEquals(request(), gate.offer(request()))
    }

    @Test
    fun `request already shown is not fetched again`() {
        gate.offer(request())
        gate.finished(complete = true)

        assertNull(gate.offer(request()))
        assertNull(gate.offer(request(northM = 29.0)))
    }

    @Test
    fun `move of 30 m, zoom change and marker toggle are each fetched`() {
        gate.offer(request())
        gate.finished(complete = true)
        assertEquals(request(northM = 31.0), gate.offer(request(northM = 31.0)))
        gate.finished(complete = true)
        assertEquals(request(northM = 31.0, zoom = 16), gate.offer(request(northM = 31.0, zoom = 16)))
        gate.finished(complete = true)

        val markerOff = request(northM = 31.0, zoom = 16, showMarker = false)
        assertEquals(markerOff, gate.offer(markerOff))
    }

    @Test
    fun `size change is fetched`() {
        gate.offer(request())
        gate.finished(complete = true)

        assertEquals(request(sizePx = 420), gate.offer(request(sizePx = 420)))
    }

    @Test
    fun `zoom change during a fetch is fetched when that fetch ends`() {
        gate.offer(request(zoom = 15))

        assertNull(gate.offer(request(zoom = 16)))

        assertEquals(MapNext.Fetch(request(zoom = 16)), gate.finished(complete = true))
    }

    @Test
    fun `only the newest request made during a fetch is kept`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.offer(request(zoom = 17))

        assertEquals(MapNext.Fetch(request(zoom = 17)), gate.finished(complete = true))
        assertNull(gate.finished(complete = true))
    }

    @Test
    fun `request made during a fetch that asks for the same map is not fetched again`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.offer(request(zoom = 15))

        assertNull(gate.finished(complete = true))
    }

    @Test
    fun `only one fetch runs at a time`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.finished(complete = true)

        assertNull(gate.offer(request(zoom = 17)))
    }

    @Test
    fun `map with missing tiles is fetched again after a delay`() {
        gate.offer(request())

        val next = gate.finished(complete = false) as MapNext.RetryAfter

        assertEquals(5_000L, next.delayMs)
        assertEquals(request(), gate.retryDue(next.ticket))
    }

    @Test
    fun `retry delay grows while tiles keep failing and resets after a complete map`() {
        gate.offer(request())
        val delays = (1..4).map {
            val next = gate.finished(complete = false) as MapNext.RetryAfter
            gate.retryDue(next.ticket)
            next.delayMs
        }
        gate.finished(complete = true)
        gate.offer(request(zoom = 16))
        val afterSuccess = gate.finished(complete = false) as MapNext.RetryAfter

        assertEquals(listOf(5_000L, 15_000L, 60_000L, 60_000L), delays)
        assertEquals(5_000L, afterSuccess.delayMs)
    }

    @Test
    fun `complete map is not retried`() {
        gate.offer(request())

        assertNull(gate.finished(complete = true))
    }

    @Test
    fun `same map requested while a retry is waiting is left to the retry`() {
        gate.offer(request())
        val next = gate.finished(complete = false) as MapNext.RetryAfter

        assertNull(gate.offer(request(northM = 5.0)))
        assertEquals(request(), gate.retryDue(next.ticket))
    }

    @Test
    fun `different map requested while a retry is waiting is fetched at once and replaces the retry`() {
        gate.offer(request(zoom = 15))
        val next = gate.finished(complete = false) as MapNext.RetryAfter

        assertEquals(request(zoom = 16), gate.offer(request(zoom = 16)))
        assertNull(gate.retryDue(next.ticket))
        gate.finished(complete = true)
        assertNull(gate.retryDue(next.ticket))
    }

    @Test
    fun `request made during a fetch is fetched at once even when that fetch missed tiles`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))

        assertEquals(MapNext.Fetch(request(zoom = 16)), gate.finished(complete = false))
    }

    @Test
    fun `same map requested during a fetch that missed tiles waits for the retry`() {
        gate.offer(request())
        gate.offer(request())

        val next = gate.finished(complete = false) as MapNext.RetryAfter

        assertEquals(request(), gate.retryDue(next.ticket))
    }

    @Test
    fun `retry is announced once per ticket`() {
        gate.offer(request())
        val next = gate.finished(complete = false) as MapNext.RetryAfter
        gate.retryDue(next.ticket)

        assertNull(gate.retryDue(next.ticket))
    }
}
