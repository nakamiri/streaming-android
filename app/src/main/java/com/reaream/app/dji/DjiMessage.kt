// Ported from Moblin (https://github.com/eerimoq/moblin), Copyright (c) 2023 Erik Moqvist, MIT License.
package com.reaream.app.dji

import java.io.ByteArrayOutputStream

/** One frame of the DJI camera's BLE control protocol. */
internal class DjiMessage(
    val target: Int,
    val id: Int,
    val type: Int,
    val payload: ByteArray,
) {
    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(FIRST_BYTE)
        out.write(HEADER_AND_CRC_SIZE + payload.size)
        out.write(VERSION)
        out.write(DjiCrc.crc8(out.toByteArray()))
        out.writeLe(target, 2)
        out.writeLe(id, 2)
        out.writeLe(type, 3)
        out.write(payload)
        out.writeLe(DjiCrc.crc16(out.toByteArray()), 2)
        return out.toByteArray()
    }

    /** For logs; never used for the Wi-Fi frame, whose payload holds the password. */
    fun describe(): String =
        "target=%04x id=%04x type=%06x payload=%s".format(target, id, type, payload.toHex())

    companion object {
        private const val FIRST_BYTE = 0x55
        private const val VERSION = 0x04
        private const val HEADER_AND_CRC_SIZE = 13

        /** The largest frame: its length is one byte. */
        const val MAX_SIZE = 255
        const val MAX_PAYLOAD_SIZE = MAX_SIZE - HEADER_AND_CRC_SIZE

        /** Returns null for anything that is not a whole, intact frame. */
        fun decode(data: ByteArray): DjiMessage? {
            if (data.size < HEADER_AND_CRC_SIZE) return null
            if (data[0].u8() != FIRST_BYTE || data[1].u8() != data.size || data[2].u8() != VERSION) {
                return null
            }
            if (data[3].u8() != DjiCrc.crc8(data.copyOfRange(0, 3))) return null
            val crc = data.readLe(data.size - 2, 2)
            if (crc != DjiCrc.crc16(data.copyOfRange(0, data.size - 2))) return null
            return DjiMessage(
                target = data.readLe(4, 2),
                id = data.readLe(6, 2),
                type = data.readLe(8, 3),
                payload = data.copyOfRange(11, data.size - 2),
            )
        }
    }
}

/** Both are the reflected forms (refIn/refOut) of Moblin's parameters, including the initial value. */
internal object DjiCrc {
    fun crc8(data: ByteArray): Int = reflected(data, init = 0x77, poly = 0x8C)

    fun crc16(data: ByteArray): Int = reflected(data, init = 0x3692, poly = 0x8408)

    private fun reflected(data: ByteArray, init: Int, poly: Int): Int {
        var crc = init
        for (b in data) {
            crc = crc xor b.u8()
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor poly else crc ushr 1 }
        }
        return crc
    }
}

internal fun djiPackString(value: String): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    return byteArrayOf(bytes.size.toByte()) + bytes
}

internal fun djiPackUrl(url: String): ByteArray {
    val bytes = url.toByteArray(Charsets.UTF_8)
    return byteArrayOf(bytes.size.toByte(), 0) + bytes
}

internal fun ByteArrayOutputStream.writeLe(value: Int, size: Int) {
    for (i in 0 until size) write((value ushr (8 * i)) and 0xFF)
}

private fun ByteArray.readLe(offset: Int, size: Int): Int {
    var value = 0
    for (i in 0 until size) value = value or (this[offset + i].u8() shl (8 * i))
    return value
}

internal fun Byte.u8(): Int = toInt() and 0xFF

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.u8()) }
