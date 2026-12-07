package com.reaream.app.dji

import com.reaream.app.data.model.DjiSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JoinedWifiTest {

    @Test
    fun `a quoted name is unquoted and a hidden or hex one is dropped`() {
        assertEquals("Home Wi-Fi", cleanSsid("\"Home Wi-Fi\""))
        assertNull(cleanSsid("<unknown ssid>"))
        assertNull(cleanSsid("e38386e382b9"))
        assertNull(cleanSsid("\"\""))
        assertNull(cleanSsid(null))
    }

    @Test
    fun `recent networks keep the newest first without repeats`() {
        var dji = DjiSettings()
        for (ssid in listOf("a", "b", "c", "d", "e", "f", "b")) dji = dji.withRecentWifiSsid(ssid)
        assertEquals(listOf("b", "f", "e", "d", "c"), dji.recentWifiSsids)
    }
}
