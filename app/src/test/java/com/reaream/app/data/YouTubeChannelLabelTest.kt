package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class YouTubeChannelLabelTest {

    @Test
    fun `signed out shows that no account is linked`() {
        assertEquals("アカウント未連携", youtubeChannelLabel(null))
    }

    @Test
    fun `signed in shows the channel name of the account`() {
        assertEquals("My Channel", youtubeChannelLabel(YouTubeAccount(channelName = "My Channel")))
    }

    @Test
    fun `signed in before the channel name is known shows a generic label`() {
        assertEquals("YouTube", youtubeChannelLabel(YouTubeAccount(channelName = "")))
        assertEquals("YouTube", youtubeChannelLabel(YouTubeAccount(channelName = " ")))
    }
}
