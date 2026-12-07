// Ported from Moblin (https://github.com/eerimoq/moblin), Copyright (c) 2023 Erik Moqvist, MIT License.
package com.reaream.app.dji

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream

@Serializable
enum class DjiModel(
    val displayName: String,
    val hasImageStabilization: Boolean,
    /** Wants a confirmation after the start command. */
    val hasNewProtocol: Boolean,
    val hasVideoCodec: Boolean,
    val hasFps: Boolean,
) {
    OSMO_ACTION_2("Osmo Action 2", false, false, false, false),
    OSMO_ACTION_3("Osmo Action 3", false, false, false, false),
    OSMO_ACTION_4("Osmo Action 4", true, false, false, false),
    OSMO_ACTION_5_PRO("Osmo Action 5 Pro", true, true, false, false),
    OSMO_ACTION_6("Osmo Action 6", true, true, true, false),
    OSMO_POCKET_3("Osmo Pocket 3", false, false, false, true),
    OSMO_POCKET_4("Osmo Pocket 4", false, true, true, true),
    OSMO_POCKET_4_PRO("Osmo Pocket 4 Pro", false, true, true, true),
    OSMO_360("Osmo 360", true, true, false, false),
    UNKNOWN("DJI カメラ", false, false, false, false),
    ;

    companion object {
        /** Bluetooth company IDs that DJI cameras advertise with. */
        val COMPANY_IDS = listOf(0x08AA, 0xF7AA)

        /** [data] is the manufacturer data after the company ID, as Android's ScanRecord returns it. */
        fun fromManufacturerData(data: ByteArray): DjiModel {
            if (data.size < 2) return UNKNOWN
            return when (data[0].u8() to data[1].u8()) {
                0x10 to 0x00 -> OSMO_ACTION_2
                0x12 to 0x00 -> OSMO_ACTION_3
                0x14 to 0x00 -> OSMO_ACTION_4
                0x15 to 0x00 -> OSMO_ACTION_5_PRO
                0x17 to 0x00 -> OSMO_360
                0x18 to 0x00 -> OSMO_ACTION_6
                0x20 to 0x00 -> OSMO_POCKET_3
                0x21 to 0x00 -> OSMO_POCKET_4
                0x00 to 0x00 -> if (data.size >= 12 && data[10].u8() == 0xDA && data[11].u8() == 0x00) {
                    OSMO_POCKET_4_PRO
                } else {
                    UNKNOWN
                }
                else -> UNKNOWN
            }
        }
    }
}

@Serializable
enum class DjiResolution(val displayName: String, internal val code: Int) {
    R1080P("1080p", 0x0A),
    R720P("720p", 0x04),
    R480P("480p", 0x47),
}

@Serializable
enum class DjiImageStabilization(val displayName: String, internal val code: Int) {
    OFF("Off", 0),
    ROCK_STEADY("RockSteady", 1),
    ROCK_STEADY_PLUS("RockSteady+", 3),
    HORIZON_BALANCING("HorizonBalancing", 4),
    HORIZON_STEADY("HorizonSteady", 2),
}

@Serializable
enum class DjiVideoCodec(val displayName: String, internal val djiName: String, internal val enhancedRtmp: Boolean) {
    H265("H.265/HEVC", "HEVC", true),
    H264("H.264/AVC", "AVC", false),
}

object DjiChoices {
    val bitratesKbps = listOf(20_000, 16_000, 12_000, 10_000, 8_000, 6_000, 4_000, 2_000)
    val fpsValues = listOf(25, 30)

    /** Enough for the phone's second encode to lose little, without stalling on a weak hotspot. */
    fun autoBitrateKbps(resolution: DjiResolution): Int = when (resolution) {
        DjiResolution.R1080P -> 10_000
        DjiResolution.R720P -> 6_000
        DjiResolution.R480P -> 4_000
    }
    const val DEFAULT_FPS = 30
}

internal object DjiPayloads {
    private val PAIR_PREFIX = byteArrayOf(
        0x20, 0x32, 0x38, 0x34, 0x61, 0x65, 0x35, 0x62,
        0x38, 0x64, 0x37, 0x36, 0x62, 0x33, 0x33, 0x37,
        0x35, 0x61, 0x30, 0x34, 0x61, 0x36, 0x34, 0x31,
        0x37, 0x61, 0x64, 0x37, 0x31, 0x62, 0x65, 0x61,
        0x33,
    )
    val PREPARE = byteArrayOf(0x1A)
    val STOP = byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, 0x02)

    /** The stop command with its last byte 1; new-protocol cameras start only after it. */
    val CONFIRM_START = byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, 0x01)
    val OSMO_ACTION_6_MIDDLE = byteArrayOf(0xFE.toByte(), 0x00)
    val OSMO_POCKET_4_MIDDLE = byteArrayOf(0x02, 0x01)

    fun pair(pinCode: String): ByteArray = PAIR_PREFIX + djiPackString(pinCode)

    fun wifi(ssid: String, password: String): ByteArray = djiPackString(ssid) + djiPackString(password)

    /** [osmoAction5] selects the byte the Osmo Action 5 Pro and Osmo 360 use; the Osmo Action 4 and 6 use the other. */
    fun configure(stabilization: DjiImageStabilization, osmoAction5: Boolean): ByteArray =
        byteArrayOf(0x01, 0x01, if (osmoAction5) 0x1A else 0x08, 0x00, 0x01, stabilization.code.toByte())

    fun start(url: String, resolution: DjiResolution, fps: Int, bitrateKbps: Int): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(resolution.code)
        body.writeLe(bitrateKbps, 2)
        body.write(byteArrayOf(0x02, 0x00))
        body.write(fpsCode(fps))
        body.write(byteArrayOf(0x00, 0x00, 0x00))
        body.write(djiPackUrl(url))
        return withLength(0x00, body.toByteArray())
    }

    fun start2(
        url: String,
        resolution: DjiResolution,
        fps: Int,
        bitrateKbps: Int,
        codec: DjiVideoCodec,
        middle: ByteArray,
    ): ByteArray {
        val json = startJson(codec, url).toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        body.write(resolution.code)
        body.writeLe(bitrateKbps, 2)
        body.write(middle)
        body.write(fpsCode(fps))
        body.write(byteArrayOf(0x00, 0x00, 0x00))
        body.writeLe(json.size, 2)
        body.write(json)
        return withLength(0x01, body.toByteArray())
    }

    /** Null when the status does not hold it; a camera running without its battery sends 0. */
    fun batteryPercentage(statusPayload: ByteArray): Int? = statusPayload.getOrNull(20)?.u8()?.takeIf { it in 1..100 }

    // The same text Moblin's JSONEncoder sends: this key order, and "/" escaped.
    private fun startJson(codec: DjiVideoCodec, url: String): String =
        "{\"codec\":${jsonString(codec.djiName)},\"EnhancedRTMP\":${codec.enhancedRtmp}," +
            "\"supportStopLive\":false,\"watermark\":0,\"rtmpAddress\":${jsonString(url)}," +
            "\"orientation\":\"landscape\"}"

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '/' -> append("\\/")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    private fun fpsCode(fps: Int): Int = when (fps) {
        25 -> 2
        30 -> 3
        else -> 0
    }

    private fun withLength(kind: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(kind)
        out.writeLe(body.size, 2)
        out.write(body)
        return out.toByteArray()
    }
}
