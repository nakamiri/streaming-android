package com.reaream.app.ui

import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.VideoSourceMode
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoSourceAudioModeTest {

    @Test
    fun `switching to RTMP takes audio from the camera stream instead of the microphone`() {
        assertEquals(
            AudioInputMode.RTMP_RECEIVE,
            audioModeAfterVideoSourceChange(VideoSourceMode.CAMERA, VideoSourceMode.RTMP_RECEIVE, AudioInputMode.MICROPHONE),
        )
    }

    @Test
    fun `switching back to the camera returns to the microphone`() {
        assertEquals(
            AudioInputMode.MICROPHONE,
            audioModeAfterVideoSourceChange(VideoSourceMode.RTMP_RECEIVE, VideoSourceMode.CAMERA, AudioInputMode.RTMP_RECEIVE),
        )
    }

    @Test
    fun `test tone and unchanged sources keep the audio mode`() {
        assertEquals(
            AudioInputMode.TEST_TONE,
            audioModeAfterVideoSourceChange(VideoSourceMode.CAMERA, VideoSourceMode.RTMP_RECEIVE, AudioInputMode.TEST_TONE),
        )
        assertEquals(
            AudioInputMode.MICROPHONE,
            audioModeAfterVideoSourceChange(
                VideoSourceMode.RTMP_RECEIVE,
                VideoSourceMode.RTMP_RECEIVE,
                AudioInputMode.MICROPHONE,
            ),
        )
    }
}
