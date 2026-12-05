package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test

class Amf0Test {

    @Test
    fun `encode and decode round trip keeps command values`() {
        val encoded = Amf0.encode(
            "connect",
            1.0,
            mapOf("app" to "live", "tcUrl" to "rtmp://192.168.43.1:1935/live", "fpad" to false),
            null,
        )

        val values = Amf0.decodeAll(encoded)

        assertEquals(4, values.size)
        assertEquals("connect", values[0])
        assertEquals(1.0, values[1])
        @Suppress("UNCHECKED_CAST")
        val commandObject = values[2] as Map<String, Any?>
        assertEquals("live", commandObject["app"])
        assertEquals("rtmp://192.168.43.1:1935/live", commandObject["tcUrl"])
        assertEquals(false, commandObject["fpad"])
        assertNull(values[3])
    }

    @Test
    fun `decodes ECMA array used by onMetaData`() {
        val bytes = byteArrayOf(0x08, 0, 0, 0, 2) +
            key("width") + number(1920.0) +
            key("encoder") + byteArrayOf(0x02) + shortString("ActionCam") +
            byteArrayOf(0, 0, 0x09)

        val value = Amf0.decodeAll(bytes).single()

        assertEquals(mapOf("width" to 1920.0, "encoder" to "ActionCam"), value)
    }

    @Test
    fun `decodes strict array and undefined`() {
        val bytes = byteArrayOf(0x0A, 0, 0, 0, 2) + number(1.0) + byteArrayOf(0x01, 1) + byteArrayOf(0x06)

        val values = Amf0.decodeAll(bytes)

        assertEquals(listOf(1.0, true), values[0])
        assertSame(Amf0.Undefined, values[1])
    }

    @Test
    fun `encodes undefined as marker 6`() {
        assertArrayEquals(byteArrayOf(0x06), Amf0.encode(Amf0.Undefined))
    }

    private fun shortString(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
    }

    private fun key(name: String): ByteArray = shortString(name)

    private fun number(value: Double): ByteArray {
        val bits = java.lang.Double.doubleToLongBits(value)
        return byteArrayOf(0x00) + ByteArray(8) { index -> (bits shr (56 - index * 8)).toByte() }
    }
}
