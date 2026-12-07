package com.reaream.app.dji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DjiStreamSessionTest {

    private class Sent(val message: DjiMessage, val sensitive: Boolean)

    private fun request(
        model: DjiModel = DjiModel.OSMO_ACTION_4,
        url: String = "rtmp://10.0.0.2:1935/live/stream",
    ) = DjiStartRequest(
        model = model,
        wifiSsid = "ssid",
        wifiPassword = "password",
        rtmpUrl = url,
        resolution = DjiResolution.R1080P,
        fps = 30,
        bitrateKbps = 6000,
        videoCodec = DjiVideoCodec.H264,
        imageStabilization = DjiImageStabilization.ROCK_STEADY,
    )

    private fun session(model: DjiModel = DjiModel.OSMO_ACTION_4): Pair<DjiStreamSession, MutableList<Sent>> {
        val sent = mutableListOf<Sent>()
        return DjiStreamSession(request(model)) { m, s -> sent += Sent(m, s) } to sent
    }

    private fun reply(to: DjiMessage, payload: ByteArray = byteArrayOf()) =
        DjiMessage(to.target, to.id, to.type, payload)

    /** Drives the session to [DjiState.SETTING_UP_WIFI] through an already paired camera. */
    private fun throughWifi(session: DjiStreamSession, sent: MutableList<Sent>) {
        session.onNotificationsReady()
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 1)))
        assertEquals(DjiState.CLEANING_UP, session.state)
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.PREPARING_STREAM, session.state)
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.SETTING_UP_WIFI, session.state)
    }

    @Test
    fun `osmo action 4 configures stabilization before starting`() {
        val (session, sent) = session()
        throughWifi(session, sent)
        assertTrue(sent.last().sensitive)
        assertEquals(1, sent.count { it.sensitive })
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 0)))
        assertEquals(DjiState.CONFIGURING, session.state)
        assertEquals("010108000101", sent.last().message.payload.toHex())
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.STARTING_STREAM, session.state)
        assertEquals(0x00, sent.last().message.payload[0].u8())
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.STREAMING, session.state)
    }

    @Test
    fun `an unpaired camera waits for the user before going on`() {
        val (session, sent) = session()
        session.onNotificationsReady()
        val pair = sent.last().message
        session.onMessage(reply(pair, byteArrayOf(0, 0)))
        assertEquals(DjiState.PAIRING, session.state)
        session.onMessage(DjiMessage(0x0207, 0x1234, 0x450740, byteArrayOf()))
        assertEquals(DjiState.CLEANING_UP, session.state)
    }

    @Test
    fun `answers to other commands are ignored`() {
        val (session, sent) = session()
        session.onNotificationsReady()
        session.onMessage(DjiMessage(0x0207, 0x1111, 0x450740, byteArrayOf(0, 1)))
        assertEquals(DjiState.CHECKING_IF_PAIRED, session.state)
        assertEquals(1, sent.size)
    }

    @Test
    fun `a refused wifi setup ends the session`() {
        val (session, sent) = session()
        throughWifi(session, sent)
        val count = sent.size
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 1)))
        assertEquals(DjiState.WIFI_SETUP_FAILED, session.state)
        assertEquals(count, sent.size)
        session.stop()
        assertEquals(DjiState.WIFI_SETUP_FAILED, session.state)
    }

    @Test
    fun `pocket 3 starts right after wifi`() {
        val (session, sent) = session(DjiModel.OSMO_POCKET_3)
        throughWifi(session, sent)
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 0)))
        assertEquals(DjiState.STARTING_STREAM, session.state)
    }

    @Test
    fun `new protocol models confirm the start`() {
        val (session, sent) = session(DjiModel.OSMO_ACTION_6)
        throughWifi(session, sent)
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 0)))
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.STARTING_STREAM, session.state)
        assertEquals(0x01, sent[sent.size - 2].message.payload[0].u8())
        assertEquals("01011a000101", sent.last().message.payload.toHex())
    }

    @Test
    fun `stop is done when the camera answers it`() {
        val (session, sent) = session()
        throughWifi(session, sent)
        session.stop()
        assertEquals(DjiState.STOPPING_STREAM, session.state)
        assertEquals("01011a000102", sent.last().message.payload.toHex())
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.IDLE, session.state)
    }

    @Test
    fun `status while streaming updates the battery`() {
        val (session, sent) = session(DjiModel.OSMO_POCKET_3)
        throughWifi(session, sent)
        session.onMessage(reply(sent.last().message, byteArrayOf(0, 0)))
        session.onMessage(reply(sent.last().message))
        assertEquals(DjiState.STREAMING, session.state)
        assertNull(session.batteryPercentage)
        session.onMessage(DjiMessage(0x0208, 0x0001, 0x020D00, ByteArray(21).also { it[20] = 64 }))
        assertEquals(64, session.batteryPercentage)
    }

    @Test
    fun `request problems`() {
        assertNull(request().problem())
        assertNotNull(request(url = "http://example.com").problem())
        assertNotNull(request(url = "rtmp://" + "a".repeat(230)).problem())
        assertNull(request(url = "rtmp://" + "a".repeat(200)).problem())
        assertNotNull(
            DjiStartRequest(
                DjiModel.OSMO_ACTION_4, "", "p", "rtmp://h/a/b", DjiResolution.R720P, 30, 6000,
                DjiVideoCodec.H264, DjiImageStabilization.OFF,
            ).problem(),
        )
    }
}
