package com.reaream.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeTextProblemTest {

    @Test
    fun `angle brackets are refused`() {
        assertEquals("< と > は使えません", youtubeTextProblem("a<b"))
    }

    @Test
    fun `the byte limit counts Japanese as three bytes a character`() {
        assertNull(youtubeTextProblem("あ".repeat(1666), maxBytes = 5000))
        assertEquals("長すぎます（日本語でおよそ 1666 文字まで）", youtubeTextProblem("あ".repeat(1667), maxBytes = 5000))
    }

    @Test
    fun `the character limit counts a surrogate pair as one character`() {
        assertNull(youtubeTextProblem("a😀", maxChars = 2))
        assertEquals("2 文字までです", youtubeTextProblem("a😀b", maxChars = 2))
    }
}
