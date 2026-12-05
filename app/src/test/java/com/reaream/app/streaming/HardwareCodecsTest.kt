package com.reaream.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareCodecsTest {

    @Test
    fun `hardware codecs come before software ones`() {
        val ranked = HardwareCodecs.rank(
            listOf(
                CodecCandidate("c2.android.avc.decoder", hardware = false),
                CodecCandidate("c2.qti.avc.decoder", hardware = true),
                CodecCandidate("OMX.google.h264.decoder", hardware = false),
            ),
        )

        assertEquals(
            listOf("c2.qti.avc.decoder", "c2.android.avc.decoder", "OMX.google.h264.decoder"),
            ranked.map { it.name },
        )
    }

    @Test
    fun `a codec that handles the size beats one that does not`() {
        val ranked = HardwareCodecs.rank(
            listOf(
                CodecCandidate("c2.vendor.hevc.decoder", hardware = true, supportsSize = false),
                CodecCandidate("c2.android.hevc.decoder", hardware = false, supportsSize = true),
                CodecCandidate("c2.other.hevc.decoder", hardware = true, supportsSize = true),
            ),
        )

        assertEquals(
            listOf("c2.other.hevc.decoder", "c2.android.hevc.decoder", "c2.vendor.hevc.decoder"),
            ranked.map { it.name },
        )
    }

    @Test
    fun `platform order is kept among equals`() {
        val names = listOf("c2.exynos.h264.encoder", "OMX.Exynos.AVC.Encoder", "c2.qti.avc.encoder")
        val ranked = HardwareCodecs.rank(names.map { CodecCandidate(it, hardware = true) })

        assertEquals(names, ranked.map { it.name })
    }

    @Test
    fun `software codec names are recognised on old devices`() {
        assertTrue(HardwareCodecs.looksLikeSoftware("OMX.google.h264.decoder"))
        assertTrue(HardwareCodecs.looksLikeSoftware("c2.android.hevc.decoder"))
        assertTrue(HardwareCodecs.looksLikeSoftware("OMX.SEC.avc.sw.dec"))
        assertTrue(HardwareCodecs.looksLikeSoftware("OMX.ffmpeg.h264.decoder"))
        assertFalse(HardwareCodecs.looksLikeSoftware("OMX.qcom.video.decoder.avc"))
        assertFalse(HardwareCodecs.looksLikeSoftware("c2.mtk.avc.decoder"))
        assertFalse(HardwareCodecs.looksLikeSoftware("OMX.Exynos.AVC.Encoder"))
    }

    @Test
    fun `label says HW or SW`() {
        assertEquals("HW", SelectedCodec("c2.qti.avc.decoder", hardware = true).label)
        assertEquals("SW", SelectedCodec("c2.android.avc.decoder", hardware = false).label)
    }
}
