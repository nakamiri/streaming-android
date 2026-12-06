package com.reaream.app.ui.stream

import com.reaream.app.data.model.ClockWidgetConfig
import com.reaream.app.data.model.MapWidgetConfig
import com.reaream.app.data.model.WidgetSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamScreenTest {

    @Test
    fun `compact widget edit buttons are used on narrow portrait screens`() {
        assertTrue(
            shouldUseCompactWidgetEditButtons(
                isLandscape = false,
                screenWidthDp = 411,
            )
        )
    }

    @Test
    fun `compact widget edit buttons are not used on wide portrait screens`() {
        assertFalse(
            shouldUseCompactWidgetEditButtons(
                isLandscape = false,
                screenWidthDp = 480,
            )
        )
    }

    @Test
    fun `compact widget edit buttons are not used in landscape`() {
        assertFalse(
            shouldUseCompactWidgetEditButtons(
                isLandscape = true,
                screenWidthDp = 411,
            )
        )
    }

    private val saved = WidgetSettings(mapWidget = MapWidgetConfig(enabled = true, zoom = 15))
    private val edited = saved.copy(mapWidget = saved.mapWidget.copy(zoom = 17, sizeDp = 200))

    @Test
    fun `saved widgets are shown outside an edit`() {
        assertEquals(saved, widgetsToShow(saved, editing = null, pendingSave = null))
    }

    @Test
    fun `edit copy is shown while editing`() {
        assertEquals(edited, widgetsToShow(saved, editing = edited, pendingSave = null))
    }

    @Test
    fun `edit result stays shown after Done until the save arrives`() {
        val pending = PendingWidgetSave(widgets = edited, replaces = saved)

        assertEquals(edited, widgetsToShow(saved, editing = null, pendingSave = pending))
        assertEquals(edited, widgetsToShow(edited, editing = null, pendingSave = pending))
    }

    @Test
    fun `saved widgets win once they change after Done`() {
        val pending = PendingWidgetSave(widgets = edited, replaces = saved)
        val toggled = edited.copy(clockWidget = ClockWidgetConfig(enabled = true))

        assertEquals(toggled, widgetsToShow(toggled, editing = null, pendingSave = pending))
    }

    private fun layout(
        screenLandscape: Boolean,
        encoded: Pair<Int, Int> = 0 to 0,
        videoFromRtmp: Boolean = false,
        received: Pair<Int, Int> = 0 to 0,
    ) = widgetLayoutIsLandscape(
        screenLandscape, encoded.first, encoded.second, videoFromRtmp, received.first, received.second,
    )

    @Test
    fun `camera widgets follow the screen before a stream starts`() {
        assertFalse(layout(screenLandscape = false))
        assertTrue(layout(screenLandscape = true))
    }

    @Test
    fun `widgets follow the encoded frame while live`() {
        assertTrue(layout(screenLandscape = false, encoded = 1920 to 1080))
        assertFalse(layout(screenLandscape = true, encoded = 1080 to 1920))
    }

    @Test
    fun `RTMP receive on an upright phone uses the same layout before and after the stream starts`() {
        val before = layout(screenLandscape = false, videoFromRtmp = true, received = 1920 to 1080)
        val live = layout(screenLandscape = false, encoded = 1920 to 1080, videoFromRtmp = true, received = 1920 to 1080)

        assertTrue(before)
        assertEquals(before, live)
    }

    @Test
    fun `RTMP receive is laid out as landscape until a picture arrives`() {
        assertTrue(layout(screenLandscape = false, videoFromRtmp = true))
    }

    @Test
    fun `an upright RTMP picture gets the portrait layout`() {
        assertFalse(layout(screenLandscape = true, videoFromRtmp = true, received = 1080 to 1920))
    }
}
