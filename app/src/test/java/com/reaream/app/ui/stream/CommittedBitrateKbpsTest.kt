package com.reaream.app.ui.stream

import com.reaream.app.data.model.AUDIO_BITRATE_KBPS_LIMITS
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.VIDEO_BITRATE_KBPS_LIMITS
import com.reaream.app.data.model.withEncoderLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommittedBitrateKbpsTest {

    @Test
    fun `a value inside the limits is applied as typed`() {
        assertEquals(5000, committedBitrateKbps("5000", VIDEO_BITRATE_KBPS_LIMITS))
        assertEquals(128, committedBitrateKbps("128", AUDIO_BITRATE_KBPS_LIMITS))
    }

    @Test
    fun `a value below the limits is raised to the minimum`() {
        assertEquals(100, committedBitrateKbps("5", VIDEO_BITRATE_KBPS_LIMITS))
        assertEquals(32, committedBitrateKbps("0", AUDIO_BITRATE_KBPS_LIMITS))
    }

    @Test
    fun `a value above the limits is lowered to the maximum`() {
        assertEquals(100_000, committedBitrateKbps("100001", VIDEO_BITRATE_KBPS_LIMITS))
        assertEquals(320, committedBitrateKbps("500", AUDIO_BITRATE_KBPS_LIMITS))
    }

    @Test
    fun `more digits than an Int holds still means the maximum`() {
        assertEquals(100_000, committedBitrateKbps("99999999999999999999", VIDEO_BITRATE_KBPS_LIMITS))
    }

    @Test
    fun `an empty or non numeric field applies nothing`() {
        assertNull(committedBitrateKbps("", VIDEO_BITRATE_KBPS_LIMITS))
        assertNull(committedBitrateKbps("  ", VIDEO_BITRATE_KBPS_LIMITS))
        assertNull(committedBitrateKbps("12a", VIDEO_BITRATE_KBPS_LIMITS))
    }

    @Test
    fun `the limits are the ones the stream form saves with`() {
        val lowest = StreamConfig(videoBitrate = 0, audioBitrate = 0).withEncoderLimits()
        val highest = StreamConfig(videoBitrate = Int.MAX_VALUE, audioBitrate = Int.MAX_VALUE).withEncoderLimits()

        assertEquals(lowest.videoBitrate..highest.videoBitrate, VIDEO_BITRATE_KBPS_LIMITS)
        assertEquals(lowest.audioBitrate..highest.audioBitrate, AUDIO_BITRATE_KBPS_LIMITS)
    }
}
