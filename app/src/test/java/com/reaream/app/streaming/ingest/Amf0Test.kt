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

    @Test
    fun `deeply nested strict arrays are rejected instead of overflowing the stack`() {
        val nested = ByteArray(200_000 * 5) { if (it % 5 == 0) 0x0A else if (it % 5 == 4) 1 else 0 }

        assertThrows(java.io.IOException::class.java) { Amf0.decodeAll(nested) }
    }

    @Test
    fun `deeply nested objects are rejected instead of overflowing the stack`() {
        // Each level is an object with one property "a" whose value is the next object.
        val level = byteArrayOf(0x03, 0x00, 0x01, 'a'.code.toByte())
        val nested = ByteArray(200_000 * level.size) { level[it % level.size] }

        assertThrows(java.io.IOException::class.java) { Amf0.decodeAll(nested) }
    }

    @Test
    fun `nesting within the limit still decodes`() {
        var value: Any? = "leaf"
        repeat(16) { value = if (it % 2 == 0) listOf(value) else mapOf("k" to value) }

        assertEquals(listOf(value), Amf0.decodeAll(Amf0.encode(value)))
    }

    @Test
    fun `long string length past the end is reported as truncated`() {
        val payload = byteArrayOf(0x0C, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 'a'.code.toByte())

        assertThrows(java.io.IOException::class.java) { Amf0.decodeAll(payload) }
    }

    @Test
    fun `strict array count larger than the payload is rejected`() {
        val payload = byteArrayOf(0x0A, 0x00, 0x10, 0x00, 0x00, 0x05)

        assertThrows(java.io.IOException::class.java) { Amf0.decodeAll(payload) }
    }
}
