package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test

class FlvTagsTest {

    private val startCode = byteArrayOf(0, 0, 0, 1)
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAC.toByte())
    private val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())

    @Test
    fun `AVC sequence header becomes SPS and PPS csd`() {
        val body = byteArrayOf(0x17, 0x00, 0, 0, 0) + avcConfigRecord()

        val packet = FlvTags.parseVideo(body) as FlvVideoPacket.Config

        assertEquals(IngestVideoCodec.H264, packet.codec)
        assertEquals(4, packet.nalLengthSize)
        assertArrayEquals(startCode + sps, packet.csd[0])
        assertArrayEquals(startCode + pps, packet.csd[1])
    }

    @Test
    fun `AVC frame is converted to Annex-B with composition time`() {
        val nal1 = byteArrayOf(0x65, 1, 2, 3)
        val nal2 = byteArrayOf(0x06, 4)
        val body = byteArrayOf(0x17, 0x01, 0x00, 0x00, 0x21) + lengthPrefixed(nal1) + lengthPrefixed(nal2)

        val frame = FlvTags.parseVideo(body) as FlvVideoPacket.Frame

        assertTrue(frame.isKeyFrame)
        assertEquals(33, frame.compositionTimeMs)
        assertArrayEquals(startCode + nal1 + startCode + nal2, frame.annexB)
    }

    @Test
    fun `inter frame with negative composition time`() {
        val body = byteArrayOf(0x27, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            lengthPrefixed(byteArrayOf(0x41, 9))

        val frame = FlvTags.parseVideo(body) as FlvVideoPacket.Frame

        assertFalse(frame.isKeyFrame)
        assertEquals(-32, frame.compositionTimeMs)
    }

    @Test
    fun `two byte NAL length size from the config record is honoured`() {
        val nal = byteArrayOf(0x65, 7, 7)
        val body = byteArrayOf(0x17, 0x01, 0, 0, 0, 0x00, 0x03) + nal

        val frame = FlvTags.parseVideo(body, nalLengthSize = 2) as FlvVideoPacket.Frame

        assertArrayEquals(startCode + nal, frame.annexB)
    }

    @Test
    fun `enhanced RTMP HEVC sequence start and coded frames`() {
        val vps = byteArrayOf(0x40, 0x01, 0x0C)
        val hevcSps = byteArrayOf(0x42, 0x01, 0x01)
        val hevcPps = byteArrayOf(0x44, 0x01, 0xC1.toByte())
        val record = ByteArray(21) + byteArrayOf(0x0F, 3) +
            nalArray(32, vps) + nalArray(33, hevcSps) + nalArray(34, hevcPps)
        val configBody = byteArrayOf(0x90.toByte()) + "hvc1".toByteArray() + record

        val config = FlvTags.parseVideo(configBody) as FlvVideoPacket.Config

        assertEquals(IngestVideoCodec.H265, config.codec)
        assertEquals(1, config.csd.size)
        assertArrayEquals(startCode + vps + startCode + hevcSps + startCode + hevcPps, config.csd[0])

        val idr = byteArrayOf(0x26, 0x01, 0x55)
        val codedFrames = byteArrayOf(0x91.toByte()) + "hvc1".toByteArray() + byteArrayOf(0, 0, 0x10) + lengthPrefixed(idr)
        val frame = FlvTags.parseVideo(codedFrames) as FlvVideoPacket.Frame
        assertTrue(frame.isKeyFrame)
        assertEquals(16, frame.compositionTimeMs)
        assertArrayEquals(startCode + idr, frame.annexB)

        val trail = byteArrayOf(0x02, 0x01, 0x77)
        val codedFramesX = byteArrayOf(0xA3.toByte()) + "hvc1".toByteArray() + lengthPrefixed(trail)
        val frameX = FlvTags.parseVideo(codedFramesX) as FlvVideoPacket.Frame
        assertFalse(frameX.isKeyFrame)
        assertEquals(0, frameX.compositionTimeMs)
        assertArrayEquals(startCode + trail, frameX.annexB)
    }

    @Test
    fun `enhanced RTMP metadata is ignored, not reported as unsupported`() {
        // OBS sends colour info for HEVC HDR as an AMF "colorInfo" object.
        val metadata = byteArrayOf(0x94.toByte()) + "hvc1".toByteArray() + Amf0.encode("colorInfo", mapOf("x" to 1.0))

        assertEquals(FlvVideoPacket.Ignored, FlvTags.parseVideo(metadata))
    }

    @Test
    fun `enhanced RTMP ModEx wrapper is skipped to the packet inside`() {
        val idr = byteArrayOf(0x26, 0x01, 0x55)
        // ModEx with 3 bytes of TimestampOffsetNano, wrapping CodedFrames (modExType 0, packetType 1).
        val modEx = byteArrayOf(0x97.toByte(), 2, 0, 0, 0x10, 0x01)
        val body = modEx + "hvc1".toByteArray() + byteArrayOf(0, 0, 0x21) + lengthPrefixed(idr)

        val frame = FlvTags.parseVideo(body) as FlvVideoPacket.Frame

        assertEquals(IngestVideoCodec.H265, frame.codec)
        assertTrue(frame.isKeyFrame)
        assertEquals(33, frame.compositionTimeMs)
        assertArrayEquals(startCode + idr, frame.annexB)
    }

    @Test
    fun `truncated ModEx wrapper is unsupported`() {
        assertTrue(FlvTags.parseVideo(byteArrayOf(0x97.toByte(), 5, 0, 0)) is FlvVideoPacket.Unsupported)
        assertTrue(FlvTags.parseVideo(byteArrayOf(0x97.toByte(), 0xFF.toByte(), 0)) is FlvVideoPacket.Unsupported)
    }

    @Test
    fun `unknown codecs are reported as unsupported`() {
        assertTrue(FlvTags.parseVideo(byteArrayOf(0x12, 0, 0, 0, 0)) is FlvVideoPacket.Unsupported)
        val av1 = byteArrayOf(0x90.toByte()) + "av01".toByteArray()
        assertTrue(FlvTags.parseVideo(av1) is FlvVideoPacket.Unsupported)
        assertTrue(FlvTags.parseAudio(byteArrayOf(0x2F, 1, 2)) is FlvAudioPacket.Unsupported)
    }

    @Test
    fun `config comparison is by content`() {
        val body = byteArrayOf(0x17, 0x00, 0, 0, 0) + avcConfigRecord()
        val a = FlvTags.parseVideo(body) as FlvVideoPacket.Config
        val b = FlvTags.parseVideo(body.copyOf()) as FlvVideoPacket.Config

        assertTrue(a.sameAs(b))
        assertFalse(a.sameAs(null))
    }

    @Test
    fun `AAC sequence header is parsed from AudioSpecificConfig`() {
        val lc44kStereo = FlvTags.parseAudio(byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10)) as FlvAudioPacket.AacConfig
        assertEquals(2, lc44kStereo.objectType)
        assertEquals(44_100, lc44kStereo.sampleRate)
        assertEquals(2, lc44kStereo.channelCount)

        val lc48kStereo = FlvTags.parseAudio(byteArrayOf(0xAF.toByte(), 0x00, 0x11, 0x90.toByte())) as FlvAudioPacket.AacConfig
        assertEquals(48_000, lc48kStereo.sampleRate)
        assertEquals(2, lc48kStereo.channelCount)
        assertTrue(lc48kStereo.sameAs(FlvTags.parseAudioSpecificConfig(byteArrayOf(0x11, 0x90.toByte()))))
    }

    @Test
    fun `AAC raw frame keeps its payload`() {
        val frame = FlvTags.parseAudio(byteArrayOf(0xAF.toByte(), 0x01, 5, 6, 7)) as FlvAudioPacket.AacFrame

        assertArrayEquals(byteArrayOf(5, 6, 7), frame.data)
    }

    @Test
    fun `metadata accepts enhanced RTMP FourCC numbers`() {
        val metadata = StreamMetadata.fromAmf(
            mapOf(
                "width" to 1920.0,
                "height" to 1080.0,
                "framerate" to 30.0,
                "videocodecid" to 1752589105.0,
                "audiocodecid" to 10.0,
                "audiosamplerate" to 48000.0,
            ),
        )

        assertEquals(1920, metadata.width)
        assertEquals(1080, metadata.height)
        assertEquals("H.265", metadata.videoCodec)
        assertEquals("AAC", metadata.audioCodec)
        assertEquals(48000, metadata.audioSampleRate)
    }

    private fun avcConfigRecord(): ByteArray =
        byteArrayOf(0x01, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte()) +
            u16(sps.size) + sps +
            byteArrayOf(0x01) + u16(pps.size) + pps

    private fun nalArray(type: Int, nal: ByteArray): ByteArray =
        byteArrayOf((0x80 or type).toByte()) + u16(1) + u16(nal.size) + nal

    private fun lengthPrefixed(nal: ByteArray): ByteArray =
        byteArrayOf(0, 0, (nal.size shr 8).toByte(), nal.size.toByte()) + nal

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())
}
