package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class RtmpServerHandshakeTest {

    @Test
    fun `simple handshake echoes C1 as S2`() {
        val c1 = ByteArray(RtmpServerHandshake.PACKET_SIZE).also { Random(1).nextBytes(it) }
        for (i in 4..7) c1[i] = 0

        val response = RtmpServerHandshake.createResponse(c1, epochMillis = 0, random = Random(2))

        assertFalse(response.usedDigest)
        assertEquals(1 + 2 * RtmpServerHandshake.PACKET_SIZE, response.bytes.size)
        assertEquals(RtmpServerHandshake.RTMP_VERSION.toByte(), response.bytes[0])
        val s2 = response.bytes.copyOfRange(1 + RtmpServerHandshake.PACKET_SIZE, response.bytes.size)
        assertArrayEquals(c1, s2)
    }

    @Test
    fun `digest handshake signs S1 and answers the client digest`() {
        for (schema in 0..1) {
            val c1 = signedC1(schema, seed = 10L + schema)
            val clientDigest = RtmpServerHandshake.findClientDigest(c1)
            assertNotNull("schema $schema digest should validate", clientDigest)

            val response = RtmpServerHandshake.createResponse(c1, epochMillis = 1234, random = Random(3))

            assertTrue(response.usedDigest)
            val s1 = response.bytes.copyOfRange(1, 1 + RtmpServerHandshake.PACKET_SIZE)
            val offset = RtmpServerHandshake.digestOffset(s1, 0)
            val expectedS1Digest = RtmpServerHandshake.hmacSha256(
                RtmpServerHandshake.SERVER_PARTIAL_KEY,
                RtmpServerHandshake.joinAround(s1, offset),
            )
            assertArrayEquals(expectedS1Digest, s1.copyOfRange(offset, offset + 32))

            val s2 = response.bytes.copyOfRange(1 + RtmpServerHandshake.PACKET_SIZE, response.bytes.size)
            val key = RtmpServerHandshake.hmacSha256(RtmpServerHandshake.SERVER_FULL_KEY, clientDigest!!)
            val expectedS2Digest = RtmpServerHandshake.hmacSha256(key, s2.copyOfRange(0, s2.size - 32))
            assertArrayEquals(expectedS2Digest, s2.copyOfRange(s2.size - 32, s2.size))
        }
    }

    @Test
    fun `unsigned C1 with a version falls back to simple handshake`() {
        val c1 = ByteArray(RtmpServerHandshake.PACKET_SIZE).also { Random(5).nextBytes(it) }
        c1[4] = 0x80.toByte()

        val response = RtmpServerHandshake.createResponse(c1, random = Random(6))

        assertFalse(response.usedDigest)
        assertArrayEquals(c1, response.bytes.copyOfRange(1 + RtmpServerHandshake.PACKET_SIZE, response.bytes.size))
    }

    private fun signedC1(schema: Int, seed: Long): ByteArray {
        val c1 = ByteArray(RtmpServerHandshake.PACKET_SIZE).also { Random(seed).nextBytes(it) }
        byteArrayOf(0x80.toByte(), 0x00, 0x07, 0x02).copyInto(c1, 4)
        val offset = RtmpServerHandshake.digestOffset(c1, schema)
        val digest = RtmpServerHandshake.hmacSha256(
            RtmpServerHandshake.CLIENT_PARTIAL_KEY,
            RtmpServerHandshake.joinAround(c1, offset),
        )
        digest.copyInto(c1, offset)
        return c1
    }
}
