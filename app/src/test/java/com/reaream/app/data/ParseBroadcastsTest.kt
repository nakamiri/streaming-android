package com.reaream.app.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParseBroadcastsTest {

    private fun parse(json: String) = parseBroadcasts(Json.parseToJsonElement(json))

    @Test
    fun `a broadcast carries who can watch it`() {
        val broadcasts = parse(
            """{"items":[
                {"id":"a","snippet":{"title":"Morning"},"status":{"lifeCycleStatus":"ready","privacyStatus":"unlisted"}},
                {"id":"b","snippet":{"title":"Evening"},"status":{"lifeCycleStatus":"live","privacyStatus":"public"}}
            ]}""",
        )

        assertEquals(listOf("unlisted", "public"), broadcasts.map { it.privacy })
        assertEquals(listOf("限定公開", "公開"), broadcasts.map { it.privacyLabel })
        assertEquals(listOf("ready", "live"), broadcasts.map { it.status })
    }

    @Test
    fun `a broadcast without a privacy status shows none`() {
        val broadcast = parse("""{"items":[{"id":"a","snippet":{"title":"T"},"status":{"lifeCycleStatus":"ready"}}]}""").single()

        assertNull(broadcast.privacyLabel)
    }

    @Test
    fun `a null privacy status shows none`() {
        val broadcast = parse(
            """{"items":[{"id":"a","snippet":{"title":"T"},"status":{"lifeCycleStatus":"ready","privacyStatus":null}}]}""",
        ).single()

        assertNull(broadcast.privacyLabel)
    }

    @Test
    fun `a privacy status the app does not know is shown as YouTube sent it`() {
        val broadcast = parse(
            """{"items":[{"id":"a","snippet":{"title":"T"},"status":{"lifeCycleStatus":"ready","privacyStatus":"members"}}]}""",
        ).single()

        assertEquals("members", broadcast.privacyLabel)
    }

    @Test
    fun `a response without items is an empty list`() {
        assertEquals(emptyList<YouTubeApiClient.BroadcastInfo>(), parse("{}"))
    }
}
