package com.reaream.app.ui.stream

import com.reaream.app.streaming.ingest.RtmpIngestStatus
import com.reaream.app.streaming.ingest.RtmpIngestStatus.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtmpIngestStatusLineTest {

    private val receiving = RtmpIngestStatus(
        phase = Phase.RECEIVING,
        videoDescription = "H.264 1920x1080 HW dec",
        audioDescription = "AAC 48.0kHz 2ch",
        receivedFps = 30,
    )

    @Test
    fun `receiving video shows the summary`() {
        assertEquals(
            RtmpIngestStatusLine("RTMP  H.264 1920x1080 HW dec  30fps  AAC 48.0kHz 2ch", isError = false),
            rtmpIngestStatusLine(receiving, videoFromRtmp = true),
        )
    }

    @Test
    fun `no line while the waiting panel is shown`() {
        assertNull(rtmpIngestStatusLine(RtmpIngestStatus(phase = Phase.WAITING), videoFromRtmp = true))
        assertNull(rtmpIngestStatusLine(receiving.copy(receivedFps = 0), videoFromRtmp = true))
        assertNull(
            rtmpIngestStatusLine(RtmpIngestStatus(phase = Phase.ERROR, error = "port in use"), videoFromRtmp = true),
        )
    }

    @Test
    fun `audio-only receive shows the summary without video fps`() {
        val audioOnly = RtmpIngestStatus(phase = Phase.RECEIVING, audioDescription = "AAC 48.0kHz 2ch")
        assertEquals(
            RtmpIngestStatusLine("RTMP  AAC 48.0kHz 2ch", isError = false),
            rtmpIngestStatusLine(audioOnly, videoFromRtmp = false),
        )
    }

    @Test
    fun `audio-only receive shows errors in the line`() {
        assertEquals(
            RtmpIngestStatusLine("port in use", isError = true),
            rtmpIngestStatusLine(RtmpIngestStatus(phase = Phase.ERROR, error = "port in use"), videoFromRtmp = false),
        )
    }

    @Test
    fun `audio-only receive with nothing to report shows no line`() {
        assertNull(rtmpIngestStatusLine(RtmpIngestStatus(phase = Phase.WAITING), videoFromRtmp = false))
    }
}
