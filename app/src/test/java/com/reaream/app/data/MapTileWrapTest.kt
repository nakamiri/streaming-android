package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapTileWrapTest {

    @Test
    fun `column west of 0 wraps to the last column`() {
        assertEquals(1023, wrapTileX(-1, 10))
    }

    @Test
    fun `column past the last wraps to 0`() {
        assertEquals(0, wrapTileX(1024, 10))
        assertEquals(1, wrapTileX(1025, 10))
    }

    @Test
    fun `column inside the map is unchanged`() {
        assertEquals(512, wrapTileX(512, 10))
    }

    @Test
    fun `longitude 180 lands on column 0 after wrapping`() {
        assertEquals(0, wrapTileX(MapTileProvider.lngToTileX(180.0, 5), 5))
    }

    @Test
    fun `zoom 0 has a single column`() {
        assertEquals(0, wrapTileX(-1, 0))
        assertEquals(0, wrapTileX(1, 0))
    }

    @Test
    fun `rows outside the map are out of range`() {
        assertFalse(isTileYInRange(-1, 10))
        assertFalse(isTileYInRange(1024, 10))
        assertTrue(isTileYInRange(0, 10))
        assertTrue(isTileYInRange(1023, 10))
    }

    @Test
    fun `row next to the top edge at high latitude is out of range`() {
        val top = MapTileProvider.latToTileY(85.0, 3)
        assertEquals(0, top)
        assertFalse(isTileYInRange(top - 1, 3))
    }
}
