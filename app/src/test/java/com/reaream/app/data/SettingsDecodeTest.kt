package com.reaream.app.data

import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.Resolution
import com.reaream.app.data.model.StreamConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsDecodeTest {

    @Test
    fun `enum value from a newer build falls back to the default and keeps the rest`() {
        val stored = encodeSettings(
            AppSettings(streams = listOf(StreamConfig(name = "Main", streamKey = "dummy-key", resolution = Resolution.HD_720))),
        ).replace("\"HD_720\"", "\"HD_8K\"").replace("\"MICROPHONE\"", "\"USB_MIC\"")

        val decoded = decodeSettingsOrNull(stored)!!

        assertEquals("Main", decoded.streams.single().name)
        assertEquals("dummy-key", decoded.streams.single().streamKey)
        assertEquals(StreamConfig().resolution, decoded.streams.single().resolution)
        assertEquals(AudioInputMode.MICROPHONE, decoded.audio.inputMode)
    }

    @Test
    fun `unknown keys are ignored`() {
        val stored = encodeSettings(AppSettings(selectedStreamIndex = 0)).replaceFirst("{", "{\"futureField\":1,")

        assertEquals(AppSettings(), decodeSettingsOrNull(stored))
    }

    @Test
    fun `text that is not settings is reported as unreadable`() {
        assertNull(decodeSettingsOrNull("{\"streams\": 3"))
    }
}
