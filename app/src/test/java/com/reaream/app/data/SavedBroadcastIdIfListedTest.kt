package com.reaream.app.data

import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.reaream.app.data.model.StreamConfig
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

    @Test
    fun `an unusable saved broadcast is removed from the streams that name it`() {
        val streams = listOf(
            StreamConfig(name = "a", youtubeBroadcastId = "gone"),
            StreamConfig(name = "b", youtubeBroadcastId = "other"),
            StreamConfig(name = "c"),
        )

        val cleared = withoutSavedBroadcast(streams, "gone")

        assertEquals(listOf("", "other", ""), cleared.map { it.youtubeBroadcastId })
        assertEquals(streams.map { it.name }, cleared.map { it.name })
    }

    @Test
    fun `a blank broadcast id clears nothing`() {
        val streams = listOf(StreamConfig(name = "a", youtubeBroadcastId = "kept"), StreamConfig(name = "b"))
        assertEquals(streams, withoutSavedBroadcast(streams, ""))
    }
}
