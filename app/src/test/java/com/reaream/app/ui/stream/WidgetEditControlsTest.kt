package com.reaream.app.ui.stream

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetEditControlsTest {
    private val container = IntSize(1080, 608)
    private val controls = IntSize(340, 130)

    @Test
    fun `controls sit centred under the widget`() {
        val offset = editControlsOffset(400, 100, IntSize(140, 50), controls, container, gap = 10)
        assertEquals(IntOffset(300, 160), offset)
    }

    @Test
    fun `controls stay inside the container for a widget at the right edge`() {
        val offset = editControlsOffset(940, 100, IntSize(140, 50), controls, container, gap = 10)
        assertEquals(IntOffset(740, 160), offset)
    }

    @Test
    fun `controls go above a widget at the bottom edge`() {
        val offset = editControlsOffset(10, 430, IntSize(178, 178), controls, container, gap = 10)
        assertEquals(IntOffset(0, 290), offset)
    }

    @Test
    fun `controls go beside a widget that fills the height`() {
        val offset = editControlsOffset(0, 0, IntSize(608, 608), controls, container, gap = 10)
        assertEquals(IntOffset(618, 239), offset)
    }

    @Test
    fun `controls stay inside when the widget fills the container`() {
        val offset = editControlsOffset(0, 0, container, controls, container, gap = 10)
        assertEquals(IntOffset(370, 478), offset)
    }

    @Test
    fun `controls move above when a neighbour sits under the widget`() {
        val neighbour = IntRect(IntOffset(380, 180), IntSize(200, 50))
        val offset = editControlsOffset(400, 150, IntSize(140, 50), controls, container, gap = 10, obstacles = listOf(neighbour))
        assertEquals(IntOffset(300, 10), offset)
    }

    @Test
    fun `controls go beside the widget when neighbours are above and below`() {
        val above = IntRect(IntOffset(900, 20), IntSize(180, 60))
        val below = IntRect(IntOffset(880, 280), IntSize(200, 60))
        val offset = editControlsOffset(930, 150, IntSize(150, 60), controls, container, gap = 10, obstacles = listOf(above, below))
        assertEquals(IntOffset(580, 115), offset)
    }

    @Test
    fun `controls stay under the widget when every side is taken`() {
        val everywhere = IntRect(IntOffset(0, 0), IntSize(1080, 608))
        val offset = editControlsOffset(400, 100, IntSize(140, 50), controls, container, gap = 10, obstacles = listOf(everywhere))
        assertEquals(IntOffset(300, 160), offset)
    }

    @Test
    fun `the side taken before a drag is kept while it has room`() {
        val neighbour = IntRect(IntOffset(380, 180), IntSize(200, 50))
        val before = editControlsPlacement(400, 300, IntSize(140, 50), controls, container, gap = 10)

        val during = editControlsPlacement(
            400, 150, IntSize(140, 50), controls, container, gap = 10, obstacles = listOf(neighbour), keepSide = before.side,
        )

        assertEquals(IntOffset(300, 210), during.offset)
    }

    @Test
    fun `a kept side without room gives way to another`() {
        val under = editControlsPlacement(400, 100, IntSize(140, 50), controls, container, gap = 10)

        val atBottom = editControlsPlacement(400, 540, IntSize(140, 50), controls, container, gap = 10, keepSide = under.side)

        assertEquals(IntOffset(300, 400), atBottom.offset)
    }
}
