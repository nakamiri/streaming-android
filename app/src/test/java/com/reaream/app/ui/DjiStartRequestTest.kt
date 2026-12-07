package com.reaream.app.ui

import com.reaream.app.data.model.DjiSettings
import com.reaream.app.dji.DjiImageStabilization
import com.reaream.app.dji.DjiModel
import com.reaream.app.dji.DjiResolution
import com.reaream.app.dji.DjiVideoCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class DjiStartRequestTest {

    private val chosen = DjiSettings(
        deviceAddress = "00:11:22:33:44:55",
        wifiSsid = "ssid",
        fps = 25,
        videoCodec = DjiVideoCodec.H264,
        imageStabilization = DjiImageStabilization.ROCK_STEADY,
    )

    @Test
    fun `choices the model lacks are sent as defaults`() {
        val request = djiStartRequest(chosen.copy(model = DjiModel.OSMO_POCKET_3), "pw", "rtmp://h/live/stream")
        assertEquals(25, request.fps)
        assertEquals(DjiVideoCodec.H265, request.videoCodec)
        assertEquals(DjiImageStabilization.OFF, request.imageStabilization)
    }

    @Test
    fun `osmo action 4 keeps its stabilization and streams at 30 fps`() {
        val request = djiStartRequest(chosen.copy(model = DjiModel.OSMO_ACTION_4), "pw", "rtmp://h/live/stream")
        assertEquals(30, request.fps)
        assertEquals(DjiImageStabilization.ROCK_STEADY, request.imageStabilization)
        assertEquals("pw", request.wifiPassword)
    }

    @Test
    fun `automatic bitrate follows the resolution and a chosen one is kept`() {
        val auto = chosen.copy(model = DjiModel.OSMO_ACTION_4)
        assertEquals(10_000, djiStartRequest(auto, "pw", "rtmp://h/a/b").bitrateKbps)
        assertEquals(
            6_000,
            djiStartRequest(auto.copy(resolution = DjiResolution.R720P), "pw", "rtmp://h/a/b").bitrateKbps,
        )
        assertEquals(16_000, djiStartRequest(auto.copy(bitrateKbps = 16_000), "pw", "rtmp://h/a/b").bitrateKbps)
    }
}
