package com.reaream.app.streaming.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class WithoutStreamKeyTest {

    @Test
    fun `app and key are both masked`() {
        assertEquals("rtmp://a.example:1935/***", withoutStreamKey("rtmp://a.example:1935/live2/abcd-1234"))
    }

    @Test
    fun `key directly under the host is masked`() {
        assertEquals("rtmp://a.example:1935/***", withoutStreamKey("rtmp://a.example:1935/secret"))
    }

    @Test
    fun `query and credentials are dropped`() {
        assertEquals("rtmps://a.example/***", withoutStreamKey("rtmps://user:pass@a.example/app/key?token=secret"))
    }

    @Test
    fun `text without a scheme is not logged at all`() {
        assertEquals("***", withoutStreamKey("a/key"))
    }
}
