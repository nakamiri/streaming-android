package com.reaream.app.streaming.ingest

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Server side of the RTMP handshake.
 *
 * Supports both the "simple" handshake (S2 echoes C1) used by librtmp/FFmpeg style
 * publishers and the digest ("complex") handshake used by Flash-compatible encoders.
 * When C1 carries a valid client digest, S1/S2 are built with the matching server
 * digests the same way nginx-rtmp does; otherwise the simple handshake is used.
 */
object RtmpServerHandshake {

    const val RTMP_VERSION = 3
    const val PACKET_SIZE = 1536

    private const val DIGEST_LENGTH = 32

    private val GENUINE_KEY_TAIL = byteArrayOf(
        0xF0.toByte(), 0xEE.toByte(), 0xC2.toByte(), 0x4A.toByte(),
        0x80.toByte(), 0x68.toByte(), 0xBE.toByte(), 0xE8.toByte(),
        0x2E.toByte(), 0x00.toByte(), 0xD0.toByte(), 0xD1.toByte(),
        0x02.toByte(), 0x9E.toByte(), 0x7E.toByte(), 0x57.toByte(),
        0x6E.toByte(), 0xEC.toByte(), 0x5D.toByte(), 0x2D.toByte(),
        0x29.toByte(), 0x80.toByte(), 0x6F.toByte(), 0xAB.toByte(),
        0x93.toByte(), 0xB8.toByte(), 0xE6.toByte(), 0x36.toByte(),
        0xCF.toByte(), 0xEB.toByte(), 0x31.toByte(), 0xAE.toByte(),
    )

    /** "Genuine Adobe Flash Player 001" — the partial key clients sign C1 with. */
    internal val CLIENT_PARTIAL_KEY = "Genuine Adobe Flash Player 001".toByteArray(Charsets.US_ASCII)

    /** "Genuine Adobe Flash Media Server 001" — the partial key servers sign S1 with. */
    internal val SERVER_PARTIAL_KEY = "Genuine Adobe Flash Media Server 001".toByteArray(Charsets.US_ASCII)
    internal val SERVER_FULL_KEY = SERVER_PARTIAL_KEY + GENUINE_KEY_TAIL

    private val SERVER_VERSION = byteArrayOf(0x0D, 0x0E, 0x0A, 0x0D)

    data class Response(
        /** S0 + S1 + S2, ready to be written to the socket. */
        val bytes: ByteArray,
        /** True when the client used the digest handshake and S1/S2 carry server digests. */
        val usedDigest: Boolean,
    )

    /**
     * Builds S0+S1+S2 for the given C1.
     *
     * @param c1 the 1536-byte C1 packet sent by the client
     * @param epochMillis value written as the S1 time field
     */
    fun createResponse(
        c1: ByteArray,
        epochMillis: Int = 0,
        random: java.util.Random = SecureRandom(),
    ): Response {
        require(c1.size == PACKET_SIZE) { "C1 must be $PACKET_SIZE bytes" }

        val s1 = ByteArray(PACKET_SIZE)
        random.nextBytes(s1)
        s1[0] = (epochMillis ushr 24).toByte()
        s1[1] = (epochMillis ushr 16).toByte()
        s1[2] = (epochMillis ushr 8).toByte()
        s1[3] = epochMillis.toByte()

        val clientDigest = if (c1.copyOfRange(4, 8).any { it != 0.toByte() }) findClientDigest(c1) else null

        val s2: ByteArray
        if (clientDigest != null) {
            SERVER_VERSION.copyInto(s1, destinationOffset = 4)
            val offset = digestOffset(s1, schema = 0)
            val digest = hmacSha256(SERVER_PARTIAL_KEY, joinAround(s1, offset))
            digest.copyInto(s1, destinationOffset = offset)

            s2 = ByteArray(PACKET_SIZE)
            random.nextBytes(s2)
            val key = hmacSha256(SERVER_FULL_KEY, clientDigest)
            val signature = hmacSha256(key, s2.copyOfRange(0, PACKET_SIZE - DIGEST_LENGTH))
            signature.copyInto(s2, destinationOffset = PACKET_SIZE - DIGEST_LENGTH)
        } else {
            // Simple handshake: version field zero, S2 echoes C1.
            s1[4] = 0
            s1[5] = 0
            s1[6] = 0
            s1[7] = 0
            s2 = c1.copyOf()
        }

        val bytes = ByteArray(1 + PACKET_SIZE * 2)
        bytes[0] = RTMP_VERSION.toByte()
        s1.copyInto(bytes, destinationOffset = 1)
        s2.copyInto(bytes, destinationOffset = 1 + PACKET_SIZE)
        return Response(bytes, usedDigest = clientDigest != null)
    }

    /** Returns the 32-byte client digest embedded in C1, or null when none validates. */
    internal fun findClientDigest(c1: ByteArray): ByteArray? {
        for (schema in 0..1) {
            val offset = digestOffset(c1, schema)
            val expected = hmacSha256(CLIENT_PARTIAL_KEY, joinAround(c1, offset))
            val actual = c1.copyOfRange(offset, offset + DIGEST_LENGTH)
            if (expected.contentEquals(actual)) return actual
        }
        return null
    }

    /**
     * Digest position for the two C1/S1 layouts:
     * schema 0 keeps the digest block at bytes 8..771, schema 1 at 772..1535.
     */
    internal fun digestOffset(packet: ByteArray, schema: Int): Int {
        val base = if (schema == 0) 8 else 772
        var sum = 0
        for (i in 0 until 4) sum += packet[base + i].toInt() and 0xFF
        return (sum % 728) + base + 4
    }

    /** Packet bytes with the 32-byte digest at [offset] removed. */
    internal fun joinAround(packet: ByteArray, offset: Int): ByteArray =
        packet.copyOfRange(0, offset) + packet.copyOfRange(offset + DIGEST_LENGTH, packet.size)

    internal fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }
}
