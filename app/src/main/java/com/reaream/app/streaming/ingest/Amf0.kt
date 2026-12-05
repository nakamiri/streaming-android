package com.reaream.app.streaming.ingest

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Minimal AMF0 encoder/decoder for RTMP command and data messages.
 *
 * Values are mapped to Kotlin types:
 * - Number -> Double
 * - Boolean -> Boolean
 * - String / Long String -> String
 * - Object / ECMA Array -> Map<String, Any?> (insertion ordered)
 * - Strict Array -> List<Any?>
 * - Null -> null
 * - Undefined -> [Amf0.Undefined]
 * - Date -> Double (milliseconds since epoch)
 */
object Amf0 {

    object Undefined {
        override fun toString(): String = "undefined"
    }

    private const val NUMBER = 0x00
    private const val BOOLEAN = 0x01
    private const val STRING = 0x02
    private const val OBJECT = 0x03
    private const val NULL = 0x05
    private const val UNDEFINED = 0x06
    private const val REFERENCE = 0x07
    private const val ECMA_ARRAY = 0x08
    private const val OBJECT_END = 0x09
    private const val STRICT_ARRAY = 0x0A
    private const val DATE = 0x0B
    private const val LONG_STRING = 0x0C
    private const val UNSUPPORTED = 0x0D
    private const val XML_DOCUMENT = 0x0F
    private const val TYPED_OBJECT = 0x10
    private const val AVMPLUS_OBJECT = 0x11

    // The reader recurses per nesting level; RTMP commands and onMetaData nest two or three deep.
    private const val MAX_DEPTH = 32

    class Reader(private val data: ByteArray, offset: Int = 0, private val end: Int = data.size) {
        var position: Int = offset
            private set

        private var depth = 0

        fun hasRemaining(): Boolean = position < end

        fun readValue(): Any? {
            val marker = u8()
            return when (marker) {
                NUMBER -> java.lang.Double.longBitsToDouble(u64())
                BOOLEAN -> u8() != 0
                STRING -> utf8(u16())
                LONG_STRING -> utf8(u32().toInt())
                OBJECT -> nested { readProperties() }
                TYPED_OBJECT -> {
                    utf8(u16()) // class name, ignored
                    nested { readProperties() }
                }
                ECMA_ARRAY -> {
                    u32() // associative count hint, unreliable in practice
                    nested { readProperties() }
                }
                STRICT_ARRAY -> {
                    val count = u32()
                    if (count > end - position) throw IOException("AMF0 strict array too large: $count")
                    nested {
                        // Grows as elements arrive, so a large count costs nothing until the data is there.
                        val list = ArrayList<Any?>()
                        repeat(count.toInt()) { list.add(readValue()) }
                        list
                    }
                }
                DATE -> {
                    val millis = java.lang.Double.longBitsToDouble(u64())
                    u16() // time zone, ignored
                    millis
                }
                NULL -> null
                UNDEFINED, UNSUPPORTED -> Undefined
                REFERENCE -> {
                    u16()
                    Undefined
                }
                XML_DOCUMENT -> utf8(u32().toInt())
                AVMPLUS_OBJECT -> throw IOException("AMF3 payloads are not supported")
                else -> throw IOException("Unknown AMF0 marker: 0x${marker.toString(16)}")
            }
        }

        fun readAll(): List<Any?> {
            val values = mutableListOf<Any?>()
            while (hasRemaining()) {
                values.add(readValue())
            }
            return values
        }

        private fun readProperties(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            while (true) {
                if (position + 3 <= end &&
                    data[position] == 0.toByte() &&
                    data[position + 1] == 0.toByte() &&
                    data[position + 2] == OBJECT_END.toByte()
                ) {
                    position += 3
                    return map
                }
                // Some encoders end ECMA arrays at the end of the payload without the end marker.
                if (position >= end) return map
                val key = utf8(u16())
                map[key] = readValue()
            }
        }

        private inline fun <T> nested(read: () -> T): T {
            if (depth >= MAX_DEPTH) throw IOException("AMF0 value nested deeper than $MAX_DEPTH")
            depth++
            try {
                return read()
            } finally {
                depth--
            }
        }

        private fun need(count: Int) {
            if (count < 0 || count > end - position) throw IOException("AMF0 payload truncated")
        }

        private fun u8(): Int {
            need(1)
            return data[position++].toInt() and 0xFF
        }

        private fun u16(): Int {
            need(2)
            val value = ((data[position].toInt() and 0xFF) shl 8) or (data[position + 1].toInt() and 0xFF)
            position += 2
            return value
        }

        private fun u32(): Long {
            need(4)
            var value = 0L
            repeat(4) { value = (value shl 8) or (data[position++].toLong() and 0xFF) }
            return value
        }

        private fun u64(): Long {
            need(8)
            var value = 0L
            repeat(8) { value = (value shl 8) or (data[position++].toLong() and 0xFF) }
            return value
        }

        private fun utf8(length: Int): String {
            need(length)
            val value = String(data, position, length, Charsets.UTF_8)
            position += length
            return value
        }
    }

    fun decodeAll(data: ByteArray, offset: Int = 0, end: Int = data.size): List<Any?> =
        Reader(data, offset, end).readAll()

    fun encode(vararg values: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        values.forEach { writeValue(out, it) }
        return out.toByteArray()
    }

    private fun writeValue(out: ByteArrayOutputStream, value: Any?) {
        when (value) {
            null -> out.write(NULL)
            Undefined -> out.write(UNDEFINED)
            is Boolean -> {
                out.write(BOOLEAN)
                out.write(if (value) 1 else 0)
            }
            is Number -> {
                out.write(NUMBER)
                val bits = java.lang.Double.doubleToLongBits(value.toDouble())
                for (shift in 56 downTo 0 step 8) out.write((bits shr shift).toInt() and 0xFF)
            }
            is String -> {
                val bytes = value.toByteArray(Charsets.UTF_8)
                if (bytes.size > 0xFFFF) {
                    out.write(LONG_STRING)
                    writeU32(out, bytes.size.toLong())
                } else {
                    out.write(STRING)
                    writeU16(out, bytes.size)
                }
                out.write(bytes)
            }
            is Map<*, *> -> {
                out.write(OBJECT)
                value.forEach { (key, v) ->
                    val keyBytes = key.toString().toByteArray(Charsets.UTF_8)
                    writeU16(out, keyBytes.size)
                    out.write(keyBytes)
                    writeValue(out, v)
                }
                out.write(0)
                out.write(0)
                out.write(OBJECT_END)
            }
            is List<*> -> {
                out.write(STRICT_ARRAY)
                writeU32(out, value.size.toLong())
                value.forEach { writeValue(out, it) }
            }
            else -> throw IllegalArgumentException("Unsupported AMF0 value: ${value::class.java.name}")
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value shr 24) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }
}
