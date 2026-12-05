package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.GeneralSecurityException

class OpenOrResetTest {

    @Test
    fun `readable store is opened without a reset`() {
        var resets = 0

        val store = openOrReset(open = { "store" }, reset = { resets++ })

        assertEquals("store", store)
        assertEquals(0, resets)
    }

    @Test
    fun `store that cannot be decrypted is reset and opened empty`() {
        var resets = 0

        val store = openOrReset(
            open = { if (resets == 0) throw GeneralSecurityException("key not found") else "empty store" },
            reset = { resets++ },
        )

        assertEquals("empty store", store)
        assertEquals(1, resets)
    }

    @Test
    fun `failure that survives the reset is reported`() {
        var resets = 0

        assertThrows(GeneralSecurityException::class.java) {
            openOrReset<String>(open = { throw GeneralSecurityException("keystore unavailable") }, reset = { resets++ })
        }
        assertEquals(1, resets)
    }
}
