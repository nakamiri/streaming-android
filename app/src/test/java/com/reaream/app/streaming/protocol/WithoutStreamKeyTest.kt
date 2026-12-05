package com.reaream.app.streaming.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class WithoutStreamKeyTest {

    @Test
    fun `stream key segment is masked`() {
        assertEquals("rtmp://a.example:1935/live2/***", withoutStreamKey("rtmp://a.example:1935/live2/abcd-1234"))
    }

    @Test
    fun `query is dropped with the key`() {
        assertEquals("rtmps://a.example/app/***", withoutStreamKey("rtmps://a.example/app/key?token=secret"))
    }

    @Test
    fun `url with only an app keeps the app`() {
        assertEquals("rtmp://a.example/live", withoutStreamKey("rtmp://a.example/live"))
    }

    @Test
    fun `url without a path is left alone`() {
        assertEquals("rtmp://a.example:1935", withoutStreamKey("rtmp://a.example:1935"))
    }
}
