package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

class MapLayoutTest {

    private fun columns(layout: MapLayout) = layout.tiles.map { it.left }.distinct().size
    private fun rows(layout: MapLayout) = layout.tiles.map { it.top }.distinct().size

    @Test
    fun `marker sits in the middle of the map`() {
        for (size in listOf(60, 315, 512, 1050, 1400)) {
            val layout = layoutMap(tileX = 29104.37, tileY = 12902.81, zoom = 15, sizePx = size)

            assertEquals(size / 2f, layout.markerX, 1f)
            assertEquals(size / 2f, layout.markerY, 1f)
        }
    }

    @Test
    fun `tile holding the location is drawn under the marker`() {
        val layout = layoutMap(tileX = 29104.37, tileY = 12902.81, zoom = 15, sizePx = 315)

        val under = layout.tiles.single {
            layout.markerX >= it.left && layout.markerX < it.left + TILE_SIZE_PX &&
                layout.markerY >= it.top && layout.markerY < it.top + TILE_SIZE_PX
        }
        assertEquals(TileKey(15, 29104, 12902), under.key)
        assertEquals(0.37f * TILE_SIZE_PX, layout.markerX - under.left, 0.01f)
        assertEquals(0.81f * TILE_SIZE_PX, layout.markerY - under.top, 0.01f)
    }

    @Test
    fun `tiles cover the whole map and nothing more`() {
        for (size in listOf(60, 255, 256, 257, 315, 512, 1050, 1400)) {
            for (fraction in listOf(0.0, 0.1, 0.5, 0.99)) {
                val layout = layoutMap(tileX = 100 + fraction, tileY = 200 + fraction, zoom = 10, sizePx = size)

                assertTrue(layout.tiles.all { it.left > -TILE_SIZE_PX && it.left < size })
                assertTrue(layout.tiles.all { it.top > -TILE_SIZE_PX && it.top < size })
                assertTrue(layout.tiles.minOf { it.left } <= 0 && layout.tiles.maxOf { it.left } + TILE_SIZE_PX >= size)
                assertTrue(layout.tiles.minOf { it.top } <= 0 && layout.tiles.maxOf { it.top } + TILE_SIZE_PX >= size)
                assertTrue(columns(layout) <= ceil(size / TILE_SIZE_PX.toDouble()).toInt() + 1)
                assertEquals(columns(layout) * rows(layout), layout.tiles.size)
            }
        }
    }

    @Test
    fun `map aligned to the tile grid needs only the tiles it shows`() {
        val layout = layoutMap(tileX = 101.0, tileY = 201.0, zoom = 10, sizePx = 512)

        assertEquals(4, layout.tiles.size)
        assertEquals(setOf(0, 256), layout.tiles.map { it.left }.toSet())
    }

    @Test
    fun `largest map at a high density fits the tile cache twice`() {
        val sizePx = (400 * 3.5f).toInt()
        val worst = listOf(0.0, 0.25, 0.5, 0.75, 0.99).maxOf { fraction ->
            layoutMap(tileX = 500 + fraction, tileY = 600 + fraction, zoom = 12, sizePx = sizePx).tiles.size
        }

        assertEquals(49, worst)
        assertTrue(2 * worst <= TileCache.DEFAULT_MAX_TILES)
    }

    @Test
    fun `columns west of the antimeridian wrap to the east edge`() {
        val zoom = 10
        val layout = layoutMap(tileX = 0.1, tileY = 400.5, zoom = zoom, sizePx = 315)

        val xs = layout.tiles.mapNotNull { it.key?.x }.toSet()
        assertEquals(setOf((1 shl zoom) - 1, 0), xs)
    }

    @Test
    fun `columns east of the antimeridian wrap to the west edge`() {
        val zoom = 10
        val layout = layoutMap(tileX = (1 shl zoom) - 0.1, tileY = 400.5, zoom = zoom, sizePx = 315)

        val xs = layout.tiles.mapNotNull { it.key?.x }.toSet()
        assertEquals(setOf((1 shl zoom) - 1, 0), xs)
    }

    @Test
    fun `rows past the pole have no tile to fetch`() {
        val layout = layoutMap(tileX = 300.5, tileY = 0.2, zoom = 10, sizePx = 315)

        val northRows = layout.tiles.filter { it.top < layout.markerY - 0.2f * TILE_SIZE_PX }
        assertTrue(northRows.isNotEmpty())
        northRows.forEach { assertNull(it.key) }
        assertTrue(layout.tiles.filter { it.key != null }.all { it.key!!.y in 0..1 })
    }
}
