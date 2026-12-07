package com.reaream.app.dji

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DjiProtocolTest {

    private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Frames captured between a camera and DJI's app.
    private val capturedFrames = listOf(
        "551204c70402f6010004270000080000299d",
        "550d04330207ea94400707242b",
        "551f044e0702ea94c0070700104f736d6f506f636b6574332d36303934ccc8",
        "55110492021bfd944007450000000031d7",
    )

    @Test
    fun `captured frames decode and encode back to the same bytes`() {
        for (frame in capturedFrames) {
            val message = DjiMessage.decode(hex(frame))
            assertNotNull(frame, message)
            assertEquals(frame, message!!.encode().toHex())
        }
    }

    @Test
    fun `decode rejects a frame with a broken checksum`() {
        val frame = hex(capturedFrames[1])
        frame[frame.size - 1] = (frame.last() + 1).toByte()
        assertNull(DjiMessage.decode(frame))
        val header = hex(capturedFrames[1])
        header[3] = (header[3] + 1).toByte()
        assertNull(DjiMessage.decode(header))
    }

    @Test
    fun `decode rejects a frame whose length byte does not match`() {
        assertNull(DjiMessage.decode(hex(capturedFrames[1]).copyOf(12)))
        assertNull(DjiMessage.decode(hex(capturedFrames[1]) + 0))
    }

    @Test
    fun `osmo action 4 start payload matches moblin`() {
        val payload = DjiPayloads.start("rtmp://110.144.9.240:1935/publish/live", DjiResolution.R1080P, 30, 6000)
        assertEquals(
            "0031000a7017020003000000260072746d703a2f2f3131302e3134342e392e3234303a313933352f7075626c6973682f6c697665",
            payload.toHex(),
        )
    }

    @Test
    fun `osmo pocket 4 start payload matches moblin`() {
        val payload = DjiPayloads.start2(
            "rtmp://192.168.1.59/live/1", DjiResolution.R1080P, 30, 5000, DjiVideoCodec.H265,
            DjiPayloads.OSMO_POCKET_4_MIDDLE,
        )
        assertEquals(161, payload.size)
        assertEquals("019e00", payload.copyOfRange(0, 3).toHex())
        assertEquals("0a88130201030000009300", payload.copyOfRange(3, 14).toHex())
        assertEquals(
            "{\"codec\":\"HEVC\",\"EnhancedRTMP\":true,\"supportStopLive\":false,\"watermark\":0," +
                "\"rtmpAddress\":\"rtmp:\\/\\/192.168.1.59\\/live\\/1\",\"orientation\":\"landscape\"}",
            String(payload.copyOfRange(14, payload.size)),
        )
    }

    @Test
    fun `osmo action 6 start payload matches moblin`() {
        val payload = DjiPayloads.start2(
            "rtmp://192.168.1.59/live/123456789", DjiResolution.R720P, 30, 7000, DjiVideoCodec.H264,
            DjiPayloads.OSMO_ACTION_6_MIDDLE,
        )
        assertEquals(169, payload.size)
        assertEquals("01a600", payload.copyOfRange(0, 3).toHex())
        assertEquals("04581bfe00030000009b00", payload.copyOfRange(3, 14).toHex())
    }

    @Test
    fun `configure payload carries the stabilization and the model byte`() {
        assertEquals("010108000101", DjiPayloads.configure(DjiImageStabilization.ROCK_STEADY, false).toHex())
        assertEquals("01011a000103", DjiPayloads.configure(DjiImageStabilization.ROCK_STEADY_PLUS, true).toHex())
        assertEquals("010108000102", DjiPayloads.configure(DjiImageStabilization.HORIZON_STEADY, false).toHex())
    }

    @Test
    fun `wifi payload packs each string with its length`() {
        assertEquals("0261620378797a", DjiPayloads.wifi("ab", "xyz").toHex())
    }

    @Test
    fun `model comes from the manufacturer data after the company id`() {
        // Moblin's samples, without the two company ID bytes that Android strips.
        assertEquals(
            DjiModel.OSMO_ACTION_6,
            DjiModel.fromManufacturerData(hex("1800fa0c9ae6a0975600")),
        )
        assertEquals(
            DjiModel.OSMO_POCKET_4_PRO,
            DjiModel.fromManufacturerData(hex("000000cf000476ea8b20da000010")),
        )
        assertEquals(DjiModel.OSMO_ACTION_4, DjiModel.fromManufacturerData(hex("1400")))
        assertEquals(DjiModel.UNKNOWN, DjiModel.fromManufacturerData(hex("0000")))
        assertEquals(DjiModel.UNKNOWN, DjiModel.fromManufacturerData(hex("14")))
    }

    @Test
    fun `battery is read from the status payload`() {
        assertEquals(87, DjiPayloads.batteryPercentage(ByteArray(21).also { it[20] = 87 }))
        assertNull(DjiPayloads.batteryPercentage(ByteArray(20)))
        assertNull(DjiPayloads.batteryPercentage(ByteArray(34)))
    }

    @Test
    fun `pack url puts a zero after the length`() {
        assertArrayEquals(byteArrayOf(3, 0, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte()), djiPackUrl("abc"))
    }
}
