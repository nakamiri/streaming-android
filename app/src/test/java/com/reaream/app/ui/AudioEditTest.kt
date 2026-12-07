package com.reaream.app.ui

import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.AudioSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioEditTest {

    @Test
    fun `a gain change sent from a screen that has not seen the mute yet keeps the mute`() {
        val shown = AudioSettings(muted = false, gain = 1f)
        val stored = shown.copy(muted = true)

        val result = withAudioEdit(shown, shown.copy(gain = 2f), stored)

        assertEquals(AudioSettings(muted = true, gain = 2f), result)
    }

    @Test
    fun `the changed field is taken even when the stored value differs`() {
        val shown = AudioSettings(inputMode = AudioInputMode.MICROPHONE, toneFrequencyHz = 440)
        val stored = shown.copy(toneFrequencyHz = 880)

        val result = withAudioEdit(shown, shown.copy(inputMode = AudioInputMode.TEST_TONE), stored)

        assertEquals(AudioSettings(inputMode = AudioInputMode.TEST_TONE, toneFrequencyHz = 880), result)
    }
}
