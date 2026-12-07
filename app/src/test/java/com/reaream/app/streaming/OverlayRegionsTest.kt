package com.reaream.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayRegionsTest {

    private val clockRect = PixelRect(10, 10, 110, 40)
    private val mapRect = PixelRect(500, 300, 700, 500)

    @Test
    fun `unchanged widgets need no upload`() {
        val patches = mapOf(
            "clock" to WidgetPatch(clockRect, "12:00:00"),
            "map" to WidgetPatch(mapRect, 1 to 1),
        )
        assertTrue(changedOverlayRegions(patches, patches.toMap(), pad = 0, width = 1280, height = 720).isEmpty())
    }

    @Test
    fun `clock tick uploads only the clock`() {
        val before = mapOf("clock" to WidgetPatch(clockRect, "12:00:00"), "map" to WidgetPatch(mapRect, 1 to 1))
        val after = mapOf("clock" to WidgetPatch(clockRect, "12:00:01"), "map" to WidgetPatch(mapRect, 1 to 1))
        assertEquals(listOf(clockRect), changedOverlayRegions(before, after, pad = 0, width = 1280, height = 720))
    }

    @Test
    fun `moved widget uploads its old and new place`() {
        val moved = PixelRect(300, 200, 400, 230)
        val regions = changedOverlayRegions(
            mapOf("clock" to WidgetPatch(clockRect, "12:00:00")),
            mapOf("clock" to WidgetPatch(moved, "12:00:00")),
            pad = 0,
            width = 1280,
            height = 720,
        )
        assertEquals(setOf(clockRect, moved), regions.toSet())
    }

    @Test
    fun `removed widget uploads the place it left`() {
        val regions = changedOverlayRegions(
            mapOf("clock" to WidgetPatch(clockRect, "12:00:00")),
            emptyMap(),
            pad = 0,
            width = 1280,
            height = 720,
        )
        assertEquals(listOf(clockRect), regions)
    }

    @Test
    fun `padding is clipped to the bitmap`() {
        val atCorner = PixelRect(0, 690, 1281, 721)
        val regions = changedOverlayRegions(
            emptyMap(),
            mapOf("speed" to WidgetPatch(atCorner, "5 km/h")),
            pad = 8,
            width = 1280,
            height = 720,
        )
        assertEquals(listOf(PixelRect(0, 682, 1280, 720)), regions)
    }

    @Test
    fun `area entirely outside the bitmap is dropped`() {
        val outside = PixelRect(2000, 2000, 2100, 2100)
        val regions = changedOverlayRegions(
            emptyMap(),
            mapOf("clock" to WidgetPatch(outside, "")),
            pad = 0,
            width = 1280,
            height = 720,
        )
        assertTrue(regions.isEmpty())
    }
}
