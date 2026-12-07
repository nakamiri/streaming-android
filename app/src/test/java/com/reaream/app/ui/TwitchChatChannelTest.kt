package com.reaream.app.ui

import com.reaream.app.data.model.ChatSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TwitchChatChannelTest {

    @Test
    fun `an enabled chat with a channel joins it`() {
        assertEquals("somechannel", twitchChatChannel(ChatSettings(enabled = true, twitchChannelName = " somechannel ")))
    }

    @Test
    fun `a disabled chat or a blank channel joins nothing`() {
        assertNull(twitchChatChannel(ChatSettings(enabled = false, twitchChannelName = "somechannel")))
        assertNull(twitchChatChannel(ChatSettings(enabled = true, twitchChannelName = "  ")))
    }
}
