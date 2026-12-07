package com.reaream.app.streaming.ingest

import java.io.ByteArrayOutputStream
import java.io.IOException

enum class IngestVideoCodec(val mimeType: String) {
    H264("video/avc"),
    H265("video/hevc"),
}

/** Parsed body of an RTMP video message (FLV video tag body). */
sealed class FlvVideoPacket {
    /** Decoder configuration. [csd] entries are Annex-B (start code prefixed) NAL units. */
    data class Config(
        val codec: IngestVideoCodec,
        /** For H.264: [SPS..., PPS...] as csd-0/csd-1. For H.265: single csd-0 with VPS+SPS+PPS. */
        val csd: List<ByteArray>,
        val nalLengthSize: Int,
    ) : FlvVideoPacket() {
        /** Content comparison (data class equality compares the csd arrays by reference). */
        fun sameAs(other: Config?): Boolean =
            other != null &&
                codec == other.codec &&
                nalLengthSize == other.nalLengthSize &&
                csd.size == other.csd.size &&
                csd.indices.all { csd[it].contentEquals(other.csd[it]) }
    }

    /** One access unit converted to Annex-B. */
    class Frame(
        val codec: IngestVideoCodec,
        val annexB: ByteArray,
        val isKeyFrame: Boolean,
        val compositionTimeMs: Int,
    ) : FlvVideoPacket()

    data class EndOfSequence(val codec: IngestVideoCodec) : FlvVideoPacket()

    data class Unsupported(val reason: String) : FlvVideoPacket()

    /** A packet that carries nothing the decoder needs, e.g. Enhanced RTMP HDR metadata. */
    data object Ignored : FlvVideoPacket()
}

/** Parsed body of an RTMP audio message (FLV audio tag body). */
sealed class FlvAudioPacket {
    data class AacConfig(
        val audioSpecificConfig: ByteArray,
        val sampleRate: Int,
        val channelCount: Int,
        val objectType: Int,
    ) : FlvAudioPacket() {
        fun sameAs(other: AacConfig?): Boolean =
            other != null && audioSpecificConfig.contentEquals(other.audioSpecificConfig)
    }

    class AacFrame(val data: ByteArray) : FlvAudioPacket()

    data class Unsupported(val reason: String) : FlvAudioPacket()
}

object FlvTags {

    private const val CODEC_ID_AVC = 7
    private const val CODEC_ID_HEVC_LEGACY = 12
    private const val SOUND_FORMAT_AAC = 10
    private const val FRAME_TYPE_KEY = 1
    private const val FRAME_TYPE_COMMAND = 5

    private const val EX_PACKET_SEQUENCE_START = 0
    private const val EX_PACKET_CODED_FRAMES = 1
    private const val EX_PACKET_SEQUENCE_END = 2
    private const val EX_PACKET_CODED_FRAMES_X = 3
    private const val EX_PACKET_METADATA = 4
    private const val EX_PACKET_MOD_EX = 7

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    private val AAC_SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    /**
     * Parses a video message body.
     *
     * @param nalLengthSize NAL length prefix size from the last [FlvVideoPacket.Config]
     */
    fun parseVideo(body: ByteArray, nalLengthSize: Int = 4): FlvVideoPacket {
        if (body.isEmpty()) return FlvVideoPacket.Unsupported("empty video tag")
        val b0 = body[0].toInt() and 0xFF

        if (b0 and 0x80 != 0) {
            return parseEnhancedVideo(body, nalLengthSize)
        }

        val frameType = (b0 shr 4) and 0x0F
        val codec = when (b0 and 0x0F) {
            CODEC_ID_AVC -> IngestVideoCodec.H264
            CODEC_ID_HEVC_LEGACY -> IngestVideoCodec.H265
            else -> return FlvVideoPacket.Unsupported("video codec id ${b0 and 0x0F}")
        }
        if (frameType == FRAME_TYPE_COMMAND) return FlvVideoPacket.Unsupported("video command frame")
        if (body.size < 5) return FlvVideoPacket.Unsupported("truncated video tag")
        val packetType = body[1].toInt() and 0xFF
        val cts = si24(body, 2)
        return when (packetType) {
            0 -> parseConfigRecord(codec, body, 5)
            1 -> FlvVideoPacket.Frame(
                codec = codec,
                annexB = lengthPrefixedToAnnexB(body, 5, body.size, nalLengthSize),
                isKeyFrame = frameType == FRAME_TYPE_KEY,
                compositionTimeMs = cts,
            )
            2 -> FlvVideoPacket.EndOfSequence(codec)
            else -> FlvVideoPacket.Unsupported("video packet type $packetType")
        }
    }

    /** Enhanced RTMP (veovera) video tag: [IsExHeader|FrameType|PacketType][ModEx...][FourCC]... */
    private fun parseEnhancedVideo(body: ByteArray, nalLengthSize: Int): FlvVideoPacket {
        val b0 = body[0].toInt() and 0xFF
        val frameType = (b0 shr 4) and 0x07
        var packetType = b0 and 0x0F
        var pos = 1
        // ModEx wraps the real packet type with extra data (e.g. a nanosecond timestamp offset) we don't use.
        while (packetType == EX_PACKET_MOD_EX) {
            if (pos >= body.size) return FlvVideoPacket.Unsupported("truncated enhanced video tag")
            var dataSize = (body[pos].toInt() and 0xFF) + 1
            pos++
            if (dataSize == 256) {
                if (pos + 2 > body.size) return FlvVideoPacket.Unsupported("truncated enhanced video tag")
                dataSize = (((body[pos].toInt() and 0xFF) shl 8) or (body[pos + 1].toInt() and 0xFF)) + 1
                pos += 2
            }
            pos += dataSize
            if (pos >= body.size) return FlvVideoPacket.Unsupported("truncated enhanced video tag")
            packetType = body[pos].toInt() and 0x0F
            pos++
        }
        if (packetType == EX_PACKET_METADATA) return FlvVideoPacket.Ignored
        if (frameType == FRAME_TYPE_COMMAND) return FlvVideoPacket.Unsupported("video command frame")
        if (pos + 4 > body.size) return FlvVideoPacket.Unsupported("truncated enhanced video tag")
        val fourCc = String(body, pos, 4, Charsets.US_ASCII)
        pos += 4
        val codec = when (fourCc) {
            "avc1" -> IngestVideoCodec.H264
            "hvc1" -> IngestVideoCodec.H265
            else -> return FlvVideoPacket.Unsupported("enhanced video codec $fourCc")
        }
        return when (packetType) {
            EX_PACKET_SEQUENCE_START -> parseConfigRecord(codec, body, pos)
            EX_PACKET_CODED_FRAMES -> {
                if (body.size < pos + 3) return FlvVideoPacket.Unsupported("truncated coded frame")
                FlvVideoPacket.Frame(
                    codec = codec,
                    annexB = lengthPrefixedToAnnexB(body, pos + 3, body.size, nalLengthSize),
                    isKeyFrame = frameType == FRAME_TYPE_KEY,
                    compositionTimeMs = si24(body, pos),
                )
            }
            EX_PACKET_CODED_FRAMES_X -> FlvVideoPacket.Frame(
                codec = codec,
                annexB = lengthPrefixedToAnnexB(body, pos, body.size, nalLengthSize),
                isKeyFrame = frameType == FRAME_TYPE_KEY,
                compositionTimeMs = 0,
            )
            EX_PACKET_SEQUENCE_END -> FlvVideoPacket.EndOfSequence(codec)
            else -> FlvVideoPacket.Unsupported("enhanced video packet type $packetType")
        }
    }

    private fun parseConfigRecord(codec: IngestVideoCodec, body: ByteArray, offset: Int): FlvVideoPacket =
        when (codec) {
            IngestVideoCodec.H264 -> parseAvcDecoderConfigurationRecord(body, offset)
            IngestVideoCodec.H265 -> parseHevcDecoderConfigurationRecord(body, offset)
        }

    /** ISO/IEC 14496-15 AVCDecoderConfigurationRecord -> csd-0 (SPS) and csd-1 (PPS). */
    fun parseAvcDecoderConfigurationRecord(data: ByteArray, offset: Int = 0): FlvVideoPacket.Config {
        var pos = offset
        fun need(count: Int) {
            if (pos + count > data.size) throw IOException("AVCDecoderConfigurationRecord truncated")
        }
        need(6)
        val nalLengthSize = (data[pos + 4].toInt() and 0x03) + 1
        val spsCount = data[pos + 5].toInt() and 0x1F
        pos += 6
        val sps = ByteArrayOutputStream()
        repeat(spsCount) {
            need(2)
            val len = u16(data, pos)
            pos += 2
            need(len)
            sps.write(START_CODE)
            sps.write(data, pos, len)
            pos += len
        }
        need(1)
        val ppsCount = data[pos].toInt() and 0xFF
        pos += 1
        val pps = ByteArrayOutputStream()
        repeat(ppsCount) {
            need(2)
            val len = u16(data, pos)
            pos += 2
            need(len)
            pps.write(START_CODE)
            pps.write(data, pos, len)
            pos += len
        }
        if (sps.size() == 0 || pps.size() == 0) throw IOException("AVC config without SPS/PPS")
        return FlvVideoPacket.Config(IngestVideoCodec.H264, listOf(sps.toByteArray(), pps.toByteArray()), nalLengthSize)
    }

    /** ISO/IEC 14496-15 HEVCDecoderConfigurationRecord -> csd-0 (VPS+SPS+PPS). */
    fun parseHevcDecoderConfigurationRecord(data: ByteArray, offset: Int = 0): FlvVideoPacket.Config {
        var pos = offset
        fun need(count: Int) {
            if (pos + count > data.size) throw IOException("HEVCDecoderConfigurationRecord truncated")
        }
        need(23)
        val nalLengthSize = (data[pos + 21].toInt() and 0x03) + 1
        val arrayCount = data[pos + 22].toInt() and 0xFF
        pos += 23
        val csd = ByteArrayOutputStream()
        repeat(arrayCount) {
            need(3)
            val nalCount = u16(data, pos + 1)
            pos += 3
            repeat(nalCount) {
                need(2)
                val len = u16(data, pos)
                pos += 2
                need(len)
                csd.write(START_CODE)
                csd.write(data, pos, len)
                pos += len
            }
        }
        if (csd.size() == 0) throw IOException("HEVC config without parameter sets")
        return FlvVideoPacket.Config(IngestVideoCodec.H265, listOf(csd.toByteArray()), nalLengthSize)
    }

    /** Converts length-prefixed NAL units (AVCC/HVCC sample format) to Annex-B. */
    fun lengthPrefixedToAnnexB(data: ByteArray, start: Int, end: Int, nalLengthSize: Int): ByteArray {
        require(nalLengthSize in 1..4) { "Invalid NAL length size: $nalLengthSize" }
        val out = ByteArrayOutputStream(end - start + 16)
        var pos = start
        while (pos + nalLengthSize <= end) {
            var len = 0L
            for (i in 0 until nalLengthSize) {
                len = (len shl 8) or (data[pos + i].toLong() and 0xFF)
            }
            pos += nalLengthSize
            if (len <= 0 || pos + len > end) {
                if (len == 0L) continue
                throw IOException("NAL unit length $len exceeds tag size")
            }
            out.write(START_CODE)
            out.write(data, pos, len.toInt())
            pos += len.toInt()
        }
        return out.toByteArray()
    }

    fun parseAudio(body: ByteArray): FlvAudioPacket {
        if (body.isEmpty()) return FlvAudioPacket.Unsupported("empty audio tag")
        val soundFormat = (body[0].toInt() and 0xFF) shr 4
        if (soundFormat != SOUND_FORMAT_AAC) {
            return FlvAudioPacket.Unsupported("sound format $soundFormat")
        }
        if (body.size < 2) return FlvAudioPacket.Unsupported("truncated AAC tag")
        return when (val packetType = body[1].toInt() and 0xFF) {
            0 -> parseAudioSpecificConfig(body.copyOfRange(2, body.size))
            1 -> FlvAudioPacket.AacFrame(body.copyOfRange(2, body.size))
            else -> FlvAudioPacket.Unsupported("AAC packet type $packetType")
        }
    }

    /** ISO/IEC 14496-3 AudioSpecificConfig (object type, sampling frequency, channels). */
    fun parseAudioSpecificConfig(asc: ByteArray): FlvAudioPacket.AacConfig {
        if (asc.size < 2) throw IOException("AudioSpecificConfig truncated")
        val bits = BitReader(asc)
        var objectType = bits.read(5)
        if (objectType == 31) objectType = 32 + bits.read(6)
        val frequencyIndex = bits.read(4)
        val sampleRate = if (frequencyIndex == 0x0F) {
            bits.read(24)
        } else {
            AAC_SAMPLE_RATES.getOrNull(frequencyIndex)
                ?: throw IOException("Invalid AAC sampling frequency index $frequencyIndex")
        }
        val channelConfig = bits.read(4)
        val channels = when (channelConfig) {
            0 -> 2 // defined in-band (PCE); assume stereo
            7 -> 8
            else -> channelConfig
        }
        return FlvAudioPacket.AacConfig(asc, sampleRate, channels, objectType)
    }

    private fun u16(data: ByteArray, pos: Int): Int =
        ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)

    private fun si24(data: ByteArray, pos: Int): Int {
        val value = ((data[pos].toInt() and 0xFF) shl 16) or
            ((data[pos + 1].toInt() and 0xFF) shl 8) or
            (data[pos + 2].toInt() and 0xFF)
        return if (value and 0x800000 != 0) value or -0x1000000 else value
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0

        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                val byteIndex = bitPos ushr 3
                if (byteIndex >= data.size) throw IOException("Bitstream truncated")
                val bit = (data[byteIndex].toInt() shr (7 - (bitPos and 7))) and 1
                value = (value shl 1) or bit
                bitPos++
            }
            return value
        }
    }
}

/** Selected fields of the publisher's onMetaData. */
data class StreamMetadata(
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Double? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val audioSampleRate: Int? = null,
    val encoder: String? = null,
) {
    companion object {
        // Enhanced RTMP publishers write the FourCC as a number in onMetaData.
        private const val FOURCC_AVC1 = 0x61766331L
        private const val FOURCC_HVC1 = 0x68766331L
        private const val FOURCC_MP4A = 0x6D703461L
        /** Sizes become decoder and Surface size hints; nothing we decode is larger than 8K. */
        private const val MAX_DIMENSION = 8192

        fun fromAmf(values: Map<String, Any?>): StreamMetadata {
            fun number(vararg keys: String): Double? =
                keys.firstNotNullOfOrNull { key -> (values[key] as? Number)?.toDouble() }
            fun codec(key: String): String? = when (val value = values[key]) {
                is Number -> when (value.toLong()) {
                    7L, FOURCC_AVC1 -> "H.264"
                    12L, FOURCC_HVC1 -> "H.265"
                    10L, FOURCC_MP4A -> "AAC"
                    else -> value.toLong().toString()
                }
                is String -> when (value) {
                    "avc1" -> "H.264"
                    "hvc1" -> "H.265"
                    "mp4a" -> "AAC"
                    else -> value
                }
                else -> null
            }
            return StreamMetadata(
                width = number("width")?.toInt()?.takeIf { it in 1..MAX_DIMENSION },
                height = number("height")?.toInt()?.takeIf { it in 1..MAX_DIMENSION },
                frameRate = number("framerate", "videoframerate")?.takeIf { it > 0 },
                videoCodec = codec("videocodecid"),
                audioCodec = codec("audiocodecid"),
                audioSampleRate = number("audiosamplerate")?.toInt()?.takeIf { it > 0 },
                encoder = values["encoder"] as? String,
            )
        }
    }
}
