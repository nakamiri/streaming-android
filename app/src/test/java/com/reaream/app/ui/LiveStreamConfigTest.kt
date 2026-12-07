package com.reaream.app.ui

import com.reaream.app.data.model.Resolution
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.StreamProtocol
import com.reaream.app.data.model.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStreamConfigTest {
    private val active = StreamConfig(
        url = "rtmp://example.invalid/live",
        streamKey = "started",
        protocol = StreamProtocol.RTMP,
        resolution = Resolution.HD_1080,
        fps = 60,
        videoCodec = VideoCodec.H264,
        videoBitrate = 8000,
    )

    @Test
    fun `an edit while live changes the bitrate but not what the stream was started with`() {
        val edited = active.copy(
            url = "rtmp://example.invalid/other",
            streamKey = "edited",
            protocol = StreamProtocol.SRT,
            srtLatency = 500,
            resolution = Resolution.HD_720,
            fps = 30,
            videoCodec = VideoCodec.H265,
            videoBitrate = 4000,
        )

        val live = liveStreamConfig(edited, active)

        assertEquals(active.copy(videoBitrate = 4000), live)
    }

    @Test
    fun `the saved config is used as is when nothing is running`() {
        val saved = active.copy(fps = 30)
        assertEquals(saved, liveStreamConfig(saved, active = null))
    }
}
