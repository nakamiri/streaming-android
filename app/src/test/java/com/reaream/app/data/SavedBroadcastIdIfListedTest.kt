package com.reaream.app.data

import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedBroadcastIdIfListedTest {

    private val listed = listOf(
        BroadcastInfo(id = "live-1", title = "Morning", status = "live"),
        BroadcastInfo(id = "upcoming-1", title = "Evening", status = "ready"),
    )

    @Test
    fun `a saved broadcast that YouTube still lists is used`() {
        assertEquals("upcoming-1", savedBroadcastIdIfListed("upcoming-1", listed))
    }

    @Test
    fun `a saved broadcast that is no longer listed is not used`() {
        assertNull(savedBroadcastIdIfListed("finished-1", listed))
    }

    @Test
    fun `a stream without a saved broadcast uses none`() {
        assertNull(savedBroadcastIdIfListed("", listed))
        assertNull(savedBroadcastIdIfListed("", emptyList()))
    }
}
