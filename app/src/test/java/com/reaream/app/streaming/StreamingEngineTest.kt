package com.reaream.app.streaming

import com.reaream.app.data.model.StreamConfig
import com.reaream.app.streaming.StreamingEngine.ConnectionQuality
import com.reaream.app.streaming.StreamingEngine.StreamState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StreamingEngineTest {

    @Test
    fun `default stream state is not streaming`() {
        val state = StreamState()
        assertFalse(state.isStreaming)
        assertFalse(state.isConnecting)
        assertEquals(0, state.bitrateKbps)
        assertEquals(0, state.fps)
        assertEquals(0L, state.uptime)
        assertNull(state.error)
        assertEquals(ConnectionQuality.UNKNOWN, state.connectionQuality)
    }

    @Test
    fun `stream state copy preserves values`() {
        val state = StreamState(
            isStreaming = true,
            bitrateKbps = 5000,
            uptime = 120L,
            connectionQuality = ConnectionQuality.GOOD,
        )

        val updated = state.copy(bitrateKbps = 6000)

        assertTrue(updated.isStreaming)
        assertEquals(6000, updated.bitrateKbps)
        assertEquals(120L, updated.uptime)
        assertEquals(ConnectionQuality.GOOD, updated.connectionQuality)
    }

    @Test
    fun `initial engine state is idle`() {
        val engine = StreamingEngine()
        val state = engine.state.value
        assertFalse(state.isStreaming)
        assertFalse(state.isConnecting)
        engine.release()
    }

    @Test
    fun `connection quality enum values`() {
        assertEquals(4, ConnectionQuality.entries.size)
        assertNotNull(ConnectionQuality.valueOf("UNKNOWN"))
        assertNotNull(ConnectionQuality.valueOf("GOOD"))
        assertNotNull(ConnectionQuality.valueOf("FAIR"))
        assertNotNull(ConnectionQuality.valueOf("POOR"))
    }

    @Test
    fun `stream state with error`() {
        val state = StreamState(error = "Connection timeout")
        assertEquals("Connection timeout", state.error)
        assertFalse(state.isStreaming)
        assertEquals(0, state.reconnectAttempt)
        assertEquals(0, state.reconnectMaxAttempts)
    }

    @Test
    fun `stopStreaming on idle engine does not crash`() {
        val engine = StreamingEngine()
        engine.stopStreaming()
        assertFalse(engine.state.value.isStreaming)
        engine.release()
    }

    @Test
    fun `release on idle engine does not crash`() {
        val engine = StreamingEngine()
        engine.release()
    }

    @Test
    fun `startStreaming with blank URL sets error`() {
        val engine = StreamingEngine()
        val config = StreamConfig(url = "", streamKey = "key123")

        engine.startStreaming(config)

        val state = engine.state.value
        assertFalse(state.isStreaming)
        assertFalse(state.isConnecting)
        assertNotNull(state.error)
        assertTrue(state.error!!.contains("URL"))
        engine.release()
    }

    @Test
    fun `startStreaming with whitespace-only URL sets error`() {
        val engine = StreamingEngine()
        val config = StreamConfig(url = "   ")

        engine.startStreaming(config)

        assertNotNull(engine.state.value.error)
        engine.release()
    }

    @Test
    fun `clearError removes error from state`() {
        val engine = StreamingEngine()
        val config = StreamConfig(url = "")

        engine.startStreaming(config) // Sets error
        assertNotNull(engine.state.value.error)

        engine.clearError()
        assertNull(engine.state.value.error)
        engine.release()
    }

    @Test
    fun `double startStreaming with blank URL does not duplicate error`() {
        val engine = StreamingEngine()
        val config = StreamConfig(url = "")

        engine.startStreaming(config)
        val error1 = engine.state.value.error

        engine.startStreaming(config)
        val error2 = engine.state.value.error

        assertEquals(error1, error2)
        engine.release()
    }

    @Test
    fun `onAudioData does nothing when not streaming`() {
        val engine = StreamingEngine()
        val data = ByteArray(1024)

        // Should not throw
        engine.onAudioData(data, 0L, 0f, 0f)
        engine.release()
    }

    @Test
    fun `showError updates state without starting stream`() {
        val engine = StreamingEngine()

        engine.showError("boom")

        assertEquals("boom", engine.state.value.error)
        assertFalse(engine.state.value.isStreaming)
        engine.release()
    }

    @Test
    fun `thermal mitigation caps bitrate target`() {
        assertEquals(
            6300,
            resolveRequestedVideoBitrateKbps(
                configuredBitrateKbps = 9000,
                adaptiveBitrateKbps = 0,
                thermalMitigationEnabled = true,
            )
        )
    }

    @Test
    fun `thermal mitigation respects lower adaptive bitrate`() {
        assertEquals(
            4000,
            resolveRequestedVideoBitrateKbps(
                configuredBitrateKbps = 9000,
                adaptiveBitrateKbps = 4000,
                thermalMitigationEnabled = true,
            )
        )
    }

    @Test
    fun `normal mode uses configured bitrate when adaptive is disabled`() {
        assertEquals(
            9000,
            resolveRequestedVideoBitrateKbps(
                configuredBitrateKbps = 9000,
                adaptiveBitrateKbps = 0,
                thermalMitigationEnabled = false,
            )
        )
    }

    @Test
    fun `pcm frame buffer keeps partial data until full frame is available`() {
        val buffer = PcmFrameBuffer(frameSize = 4)

        buffer.append(byteArrayOf(1, 2))
        assertFalse(buffer.hasCompleteFrame())

        buffer.append(byteArrayOf(3, 4, 5, 6))

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), buffer.takeFrame())
        assertFalse(buffer.isEmpty())
        assertFalse(buffer.hasCompleteFrame())
    }

    @Test
    fun `pcm frame buffer preserves order across compaction`() {
        val buffer = PcmFrameBuffer(frameSize = 4)

        buffer.append(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), buffer.takeFrame())

        buffer.append(byteArrayOf(9, 10, 11, 12))

        assertArrayEquals(byteArrayOf(5, 6, 7, 8), buffer.takeFrame())
        assertArrayEquals(byteArrayOf(9, 10, 11, 12), buffer.takeFrame())
        assertTrue(buffer.isEmpty())
    }

    @Test
    fun `audio frame duration matches 1024 samples at 44 point 1khz`() {
        assertEquals(23_219L, audioSamplesToDurationUs(1024))
    }

    @Test
    fun `updateLiveStreamConfig stores latest config when idle`() {
        val engine = StreamingEngine()
        val config = StreamConfig(videoBitrate = 6500, audioBitrate = 160, adaptiveBitrate = true)

        engine.updateLiveStreamConfig(config)

        assertEquals(config, engine.getCurrentConfig())
        engine.release()
    }

    @Test
    fun `stream state copy preserves reconnect attempt`() {
        val state = StreamState(
            isStreaming = true,
            isConnecting = true,
            reconnectAttempt = 2,
            reconnectMaxAttempts = 7,
        )

        val updated = state.copy(error = "retrying")

        assertTrue(updated.isStreaming)
        assertTrue(updated.isConnecting)
        assertEquals(2, updated.reconnectAttempt)
        assertEquals(7, updated.reconnectMaxAttempts)
        assertEquals("retrying", updated.error)
    }

    @Test
    fun `a 60 fps camera stream is held to 30 fps at the low frame rate level`() {
        assertEquals(30, thermalCaptureFpsLimit(ThermalLevel.LOW_FPS, externalSource = false, configuredFps = 60))
    }

    @Test
    fun `the camera is not limited below the low frame rate level`() {
        assertEquals(0, thermalCaptureFpsLimit(ThermalLevel.NORMAL, externalSource = false, configuredFps = 60))
        assertEquals(0, thermalCaptureFpsLimit(ThermalLevel.REDUCED, externalSource = false, configuredFps = 60))
    }

    @Test
    fun `video received over RTMP is never limited`() {
        assertEquals(0, thermalCaptureFpsLimit(ThermalLevel.LOW_FPS, externalSource = true, configuredFps = 60))
    }

    @Test
    fun `a stream at 30 fps or less has nothing to limit`() {
        assertEquals(0, thermalCaptureFpsLimit(ThermalLevel.LOW_FPS, externalSource = false, configuredFps = 30))
    }
}
