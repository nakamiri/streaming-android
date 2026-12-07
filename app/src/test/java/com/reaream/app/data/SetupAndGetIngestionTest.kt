package com.reaream.app.data

import io.mockk.coEvery
import io.mockk.mockk
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A new broadcast whose setup fails part-way leaves nothing behind on YouTube. */
@RunWith(RobolectricTestRunner::class)
class SetupAndGetIngestionTest {

    private val calls = mutableListOf<String>()

    private fun client(answer: (method: String, path: String) -> Pair<Int, String>): YouTubeApiClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.removePrefix("/youtube/v3")
            calls += "${request.method} $path"
            val (code, body) = answer(request.method, path)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val auth = mockk<YouTubeAuthManager> { coEvery { getValidAccessToken() } returns "dummy-token" }
        return YouTubeApiClient(auth, http)
    }

    private val broadcastCreated = 200 to """{"id": "b1"}"""
    private val streamCreated = 200 to
        """{"id": "s1", "cdn": {"ingestionInfo": {"ingestionAddress": "rtmp://example.invalid/live", "streamName": "dummy"}}}"""
    private val refused = 403 to """{"error": {"message": "refused"}}"""
    private val deleted = 204 to ""

    private fun setup(api: YouTubeApiClient) = runBlocking {
        api.setupAndGetIngestion(title = "t", privacyStatus = "unlisted", resolution = "720p")
    }

    @Test
    fun `a stream that cannot be created takes the new broadcast with it`() {
        val api = client { method, path ->
            when ("$method $path") {
                "POST /liveBroadcasts" -> broadcastCreated
                "POST /liveStreams" -> refused
                else -> deleted
            }
        }

        assertTrue(setup(api).isFailure)
        assertEquals(listOf("POST /liveBroadcasts", "POST /liveStreams", "DELETE /liveBroadcasts"), calls)
    }

    @Test
    fun `a bind that fails deletes the new stream and broadcast`() {
        val api = client { method, path ->
            when ("$method $path") {
                "POST /liveBroadcasts" -> broadcastCreated
                "POST /liveStreams" -> streamCreated
                "POST /liveBroadcasts/bind" -> refused
                else -> deleted
            }
        }

        val result = setup(api)

        assertEquals("YouTube API error 403: refused", result.exceptionOrNull()?.message)
        assertEquals(
            listOf(
                "POST /liveBroadcasts", "POST /liveStreams", "POST /liveBroadcasts/bind",
                "DELETE /liveStreams", "DELETE /liveBroadcasts",
            ),
            calls,
        )
    }
}
