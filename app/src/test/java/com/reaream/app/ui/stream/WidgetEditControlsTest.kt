package com.reaream.app.ui.stream

import androidx.compose.ui.unit.IntOffset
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
    fun `controls stay inside when the widget fills the height`() {
        val offset = editControlsOffset(0, 0, IntSize(608, 608), controls, container, gap = 10)
        assertEquals(IntOffset(134, 478), offset)
    }
}
