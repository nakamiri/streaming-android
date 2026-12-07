package com.reaream.app.ui.stream

import com.reaream.app.data.model.ClockWidgetConfig
import com.reaream.app.data.model.MapWidgetConfig
import com.reaream.app.data.model.WidgetSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.streaming.StreamingEngine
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

    @Test
    fun `a 1920 wide frame shown 1080 wide shrinks the widgets by the same ratio`() {
        assertEquals(0.5625f, previewWidgetScale(boxWidthPx = 1080, frameWidthPx = 1920), 0.0001f)
    }

    @Test
    fun `a frame shown at its own width keeps the widgets as they are`() {
        assertEquals(1f, previewWidgetScale(boxWidthPx = 1080, frameWidthPx = 1080), 0.0001f)
    }

    @Test
    fun `the widgets are not scaled before the preview has a size`() {
        assertEquals(1f, previewWidgetScale(boxWidthPx = 0, frameWidthPx = 1920), 0.0001f)
        assertEquals(1f, previewWidgetScale(boxWidthPx = 1080, frameWidthPx = 0), 0.0001f)
    }

    @Test
    fun `the scale stays within a usable range`() {
        assertEquals(0.25f, previewWidgetScale(boxWidthPx = 100, frameWidthPx = 3840), 0.0001f)
        assertEquals(2f, previewWidgetScale(boxWidthPx = 2400, frameWidthPx = 640), 0.0001f)
    }

    @Test
    fun `the camera keeps the frame rate the stream started with while live`() {
        val started = StreamConfig(fps = 60)
        val saved = StreamConfig(fps = 30)
        val live = StreamingEngine.StreamState(isStreaming = true)

        assertEquals(started, streamForCamera(saved, started, live))
        assertEquals(started, streamForCamera(saved, started, StreamingEngine.StreamState(isConnecting = true)))
    }

    @Test
    fun `the camera follows the saved stream when nothing is live`() {
        val saved = StreamConfig(fps = 30)

        assertEquals(saved, streamForCamera(saved, StreamConfig(fps = 60), StreamingEngine.StreamState()))
        assertEquals(saved, streamForCamera(saved, null, StreamingEngine.StreamState(isStreaming = true)))
    }
}
