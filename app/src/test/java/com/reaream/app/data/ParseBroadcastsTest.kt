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

    @Test
    fun `a page carries the broadcast times and the token of the next page`() {
        val page = parseBroadcastPage(
            Json.parseToJsonElement(
                """{"nextPageToken":"n1","items":[{"id":"a","snippet":{"title":"T","scheduledStartTime":"2026-12-01T10:00:00Z",
                    "actualStartTime":"2026-12-01T10:01:00Z","actualEndTime":"2026-12-01T11:00:00Z"},
                    "status":{"lifeCycleStatus":"complete","privacyStatus":"private"}}]}""",
            ),
        )

        assertEquals("n1", page.nextPageToken)
        val broadcast = page.broadcasts.single()
        assertEquals("2026-12-01T10:00:00Z", broadcast.scheduledStart)
        assertEquals("2026-12-01T10:01:00Z", broadcast.actualStart)
        assertEquals("2026-12-01T11:00:00Z", broadcast.actualEnd)
    }

    @Test
    fun `the last page has no token and a broadcast that never ran has no times`() {
        val page = parseBroadcastPage(
            Json.parseToJsonElement(
                """{"items":[{"id":"a","snippet":{"title":"T","actualStartTime":null},"status":{"lifeCycleStatus":"ready"}}]}""",
            ),
        )

        assertNull(page.nextPageToken)
        assertEquals("", page.broadcasts.single().actualStart)
        assertEquals("", page.broadcasts.single().actualEnd)
    }

    @Test
    fun `a life cycle status the app does not know is shown as YouTube sent it`() {
        assertEquals("配信準備完了", broadcastStatusLabel("ready"))
        assertEquals("終了", broadcastStatusLabel("complete"))
        assertEquals("somethingNew", broadcastStatusLabel("somethingNew"))
    }
}
