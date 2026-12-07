package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException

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

    @Test
    fun `failure that passes on the second try does not reset the store`() {
        var opens = 0
        var resets = 0

        val store = openOrReset(
            open = { if (++opens == 1) throw IOException("keystore busy") else "store" },
            reset = { resets++ },
        )

        assertEquals("store", store)
        assertEquals(0, resets)
    }

    @Test
    fun `store whose key no longer decrypts it is reset without another try`() {
        var opens = 0
        var resets = 0

        val store = openOrReset(
            open = {
                opens++
                if (resets == 0) throw GeneralSecurityException("keyset", AEADBadTagException()) else "empty store"
            },
            reset = { resets++ },
        )

        assertEquals("empty store", store)
        assertEquals(1, resets)
        assertEquals(2, opens)
    }
}
