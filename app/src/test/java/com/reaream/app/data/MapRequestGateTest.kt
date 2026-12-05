package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapRequestGateTest {

    private val gate = MapRequestGate()

    private fun request(northM: Double = 0.0, zoom: Int = 15, showMarker: Boolean = true) = MapRequest(
        latitude = 35.6814 + northM / 111_194.93,
        longitude = 139.7670,
        zoom = zoom,
        showMarker = showMarker,
    )

    @Test
    fun `first request is fetched`() {
        assertEquals(request(), gate.offer(request()))
    }

    @Test
    fun `request already shown is not fetched again`() {
        gate.offer(request())
        gate.finished(published = true)

        assertNull(gate.offer(request()))
        assertNull(gate.offer(request(northM = 29.0)))
    }

    @Test
    fun `move of 30 m, zoom change and marker toggle are each fetched`() {
        gate.offer(request())
        gate.finished(published = true)
        assertEquals(request(northM = 31.0), gate.offer(request(northM = 31.0)))
        gate.finished(published = true)
        assertEquals(request(northM = 31.0, zoom = 16), gate.offer(request(northM = 31.0, zoom = 16)))
        gate.finished(published = true)

        val markerOff = request(northM = 31.0, zoom = 16, showMarker = false)
        assertEquals(markerOff, gate.offer(markerOff))
    }

    @Test
    fun `zoom change during a fetch is fetched when that fetch ends`() {
        gate.offer(request(zoom = 15))

        assertNull(gate.offer(request(zoom = 16)))

        assertEquals(request(zoom = 16), gate.finished(published = true))
    }

    @Test
    fun `only the newest request made during a fetch is kept`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.offer(request(zoom = 17))

        assertEquals(request(zoom = 17), gate.finished(published = true))
        assertNull(gate.finished(published = true))
    }

    @Test
    fun `request made during a fetch that asks for the same map is not fetched again`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.offer(request(zoom = 15))

        assertNull(gate.finished(published = true))
    }

    @Test
    fun `only one fetch runs at a time`() {
        gate.offer(request(zoom = 15))
        gate.offer(request(zoom = 16))
        gate.finished(published = true)

        assertNull(gate.offer(request(zoom = 17)))
    }
}
