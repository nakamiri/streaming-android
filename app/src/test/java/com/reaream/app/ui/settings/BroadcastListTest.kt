package com.reaream.app.ui.settings

import com.reaream.app.data.BroadcastsApi
import com.reaream.app.data.NewBroadcast
import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import com.reaream.app.data.YouTubeApiClient.BroadcastPage
import com.reaream.app.data.model.YouTubePrivacy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class BroadcastListTest {

    private class FakeApi : BroadcastsApi {
        val pages = mutableMapOf<Pair<String, String?>, Result<BroadcastPage>>()
        var actionResult: Result<Unit> = Result.success(Unit)
        var gate: CompletableDeferred<Unit>? = null
        val calls = mutableListOf<String>()

        fun page(status: String, vararg ids: String, token: String? = null, next: String? = null) {
            pages[status to token] = Result.success(BroadcastPage(ids.map { BroadcastInfo(it, "title $it", statusOf(status), "unlisted") }, next))
        }

        private fun statusOf(list: String) = when (list) {
            "active" -> "live"
            "upcoming" -> "ready"
            else -> "complete"
        }

        var listGate: CompletableDeferred<Unit>? = null

        override suspend fun listBroadcastPage(broadcastStatus: String, pageToken: String?): Result<BroadcastPage> {
            calls += "list $broadcastStatus $pageToken"
            listGate?.await()
            return pages[broadcastStatus to pageToken] ?: Result.success(BroadcastPage(emptyList(), null))
        }

        override suspend fun transitionBroadcast(broadcastId: String, status: String): Result<Unit> = action("transition $broadcastId $status")
        override suspend fun deleteBroadcast(broadcastId: String): Result<Unit> = action("delete $broadcastId")
        var created: NewBroadcast? = null
        override suspend fun createBoundBroadcast(new: NewBroadcast): Result<String> {
            created = new
            return action("create ${new.title}").map { "n1" }
        }
        override suspend fun setBroadcastPrivacy(broadcastId: String, privacy: YouTubePrivacy): Result<Unit> =
            action("privacy $broadcastId ${privacy.apiValue}")

        private suspend fun action(call: String): Result<Unit> {
            calls += call
            gate?.await()
            return actionResult
        }
    }

    private val api = FakeApi().apply {
        page("active", "l1")
        page("upcoming", "u1", "u2")
        page("completed", "c1", "c2", next = "p2")
        page("completed", "c2", "c3", token = "p2")
    }
    private val list = BroadcastList(api)

    @Test
    fun `a refresh fills the three lists`() = runTest {
        list.refresh()

        val state = list.state.value
        assertEquals(listOf("l1"), state.live.map { it.id })
        assertEquals(listOf("u1", "u2"), state.upcoming.map { it.id })
        assertEquals(listOf("c1", "c2"), state.completed.map { it.id })
        assertEquals("p2", state.completedNextPage)
        assertFalse(state.loading)
        assertNull(state.loadError)
    }

    @Test
    fun `loading more appends the next page once and stops at the last one`() = runTest {
        list.refresh()

        list.loadMoreCompleted()
        list.loadMoreCompleted()

        assertEquals(listOf("c1", "c2", "c3"), list.state.value.completed.map { it.id })
        assertNull(list.state.value.completedNextPage)
        assertEquals(1, api.calls.count { it == "list completed p2" })
    }

    @Test
    fun `a list that fails to load keeps what it showed and reports the error`() = runTest {
        list.refresh()
        api.pages["upcoming" to null] = Result.failure(Exception("quota"))

        list.refresh()

        assertEquals(listOf("u1", "u2"), list.state.value.upcoming.map { it.id })
        assertEquals("quota", list.state.value.loadError)
    }

    @Test
    fun `ending a live broadcast moves it to the ended ones`() = runTest {
        list.refresh()

        assertTrue(list.end("l1"))

        assertTrue("transition l1 complete" in api.calls)
        assertEquals(emptyList<String>(), list.state.value.live.map { it.id })
        assertEquals(listOf("l1", "c1", "c2"), list.state.value.completed.map { it.id })
        assertEquals("complete", list.state.value.completed.first().status)
        assertTrue(broadcastTimeLabel(list.state.value.completed.first())!!.startsWith("終了 "))
    }

    @Test
    fun `deleting removes the broadcast from the list`() = runTest {
        list.refresh()

        assertTrue(list.delete("u1"))

        assertEquals(listOf("u2"), list.state.value.upcoming.map { it.id })
    }

    @Test
    fun `a privacy change shows on the row`() = runTest {
        list.refresh()

        assertTrue(list.setPrivacy("c1", YouTubePrivacy.PRIVATE))

        assertTrue("privacy c1 private" in api.calls)
        assertEquals("private", list.state.value.completed.first { it.id == "c1" }.privacy)
        assertEquals("unlisted", list.state.value.completed.first { it.id == "c2" }.privacy)
    }

    @Test
    fun `an end refused because the broadcast already ended shows it ended without an error`() = runTest {
        list.refresh()
        api.actionResult = Result.failure(Exception("invalidTransition"))
        api.page("active")
        api.page("completed", "l1", "c1", "c2", next = "p2")

        assertTrue(list.end("l1"))

        assertEquals(emptyList<String>(), list.state.value.live.map { it.id })
        assertEquals("l1", list.state.value.completed.first().id)
        assertNull(list.state.value.actionError)
    }

    @Test
    fun `an end YouTube refuses for a broadcast still live reports the error`() = runTest {
        list.refresh()
        api.actionResult = Result.failure(Exception("forbidden"))

        assertFalse(list.end("l1"))

        assertEquals(listOf("l1"), list.state.value.live.map { it.id })
        assertEquals("forbidden", list.state.value.actionError)
    }

    @Test
    fun `an operation YouTube refuses changes nothing and reports the error`() = runTest {
        list.refresh()
        api.actionResult = Result.failure(Exception("forbidden"))

        assertFalse(list.delete("u1"))

        assertEquals(listOf("u1", "u2"), list.state.value.upcoming.map { it.id })
        assertEquals("forbidden", list.state.value.actionError)
        assertNull(list.state.value.busyId)
        list.clearActionError()
        assertNull(list.state.value.actionError)
    }

    @Test
    fun `a second operation is refused while one runs`() = runTest {
        list.refresh()
        val gate = CompletableDeferred<Unit>().also { api.gate = it }
        val first = launch { list.delete("u1") }
        runCurrent()
        assertEquals("u1", list.state.value.busyId)

        assertFalse(list.delete("u2"))
        assertNotNull(list.state.value.actionError)

        gate.complete(Unit)
        first.join()
        assertEquals(listOf("u2"), list.state.value.upcoming.map { it.id })
        assertFalse("delete u2" in api.calls)
    }

    @Test
    fun `the time shown is the end, else the start, else the schedule`() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val scheduled = BroadcastInfo("a", "T", "ready", scheduledStart = "2026-12-01T10:00:00Z")
        assertEquals("予定 2026/12/01 19:00", broadcastTimeLabel(scheduled, tokyo))
        assertEquals("開始 2026/12/01 19:01", broadcastTimeLabel(scheduled.copy(actualStart = "2026-12-01T10:01:00Z"), tokyo))
        assertEquals(
            "終了 2026/12/01 20:00",
            broadcastTimeLabel(scheduled.copy(actualStart = "2026-12-01T10:01:00Z", actualEnd = "2026-12-01T11:00:00Z"), tokyo),
        )
    }

    @Test
    fun `a broadcast without a schedule shows no time`() {
        assertNull(broadcastTimeLabel(BroadcastInfo("a", "T", "ready", scheduledStart = "1970-01-01T00:00:00Z")))
        assertNull(broadcastTimeLabel(BroadcastInfo("a", "T", "ready")))
        assertNotNull(broadcastTimeLabel(BroadcastInfo("a", "T", "ready", scheduledStart = "2026-12-01T10:00:00Z")))
    }

    @Test
    fun `every page of upcoming broadcasts is read`() = runTest {
        api.page("upcoming", "u1", "u2", next = "q2")
        api.page("upcoming", "u3", token = "q2")

        list.refresh()

        assertEquals(listOf("u1", "u2", "u3"), list.state.value.upcoming.map { it.id })
    }

    @Test
    fun `ending a broadcast that YouTube lists as upcoming moves it to the ended ones`() = runTest {
        list.refresh()

        assertTrue(list.end("u1"))

        assertEquals(listOf("u2"), list.state.value.upcoming.map { it.id })
        assertEquals("u1", list.state.value.completed.first().id)
    }

    @Test
    fun `a refresh is refused while an operation runs`() = runTest {
        list.refresh()
        val gate = CompletableDeferred<Unit>().also { api.gate = it }
        val op = launch { list.delete("u1") }
        runCurrent()

        list.refresh()

        gate.complete(Unit)
        op.join()
        assertEquals(1, api.calls.count { it == "list upcoming null" })
        assertEquals(listOf("u2"), list.state.value.upcoming.map { it.id })
    }

    @Test
    fun `an operation is refused while a list loads`() = runTest {
        list.refresh()
        val gate = CompletableDeferred<Unit>().also { api.listGate = it }
        val load = launch { list.loadMoreCompleted() }
        runCurrent()

        assertFalse(list.delete("u1"))
        list.refresh()

        gate.complete(Unit)
        load.join()
        assertFalse("delete u1" in api.calls)
        assertEquals(1, api.calls.count { it == "list active null" })
        assertEquals(listOf("c1", "c2", "c3"), list.state.value.completed.map { it.id })
    }

    @Test
    fun `loading more is refused while an operation runs`() = runTest {
        list.refresh()
        val gate = CompletableDeferred<Unit>().also { api.gate = it }
        val op = launch { list.delete("u1") }
        runCurrent()

        list.loadMoreCompleted()

        gate.complete(Unit)
        op.join()
        assertFalse("list completed p2" in api.calls)
    }

    @Test
    fun `a load cancelled midway leaves the list usable`() = runTest {
        api.listGate = CompletableDeferred()
        val load = launch { list.refresh() }
        runCurrent()
        assertTrue(list.state.value.loading)

        load.cancel()
        load.join()

        assertFalse(list.state.value.loading)
        api.listGate = null
        list.refresh()
        assertEquals(listOf("u1", "u2"), list.state.value.upcoming.map { it.id })
    }

    private val new = NewBroadcast("Next", YouTubePrivacy.UNLISTED, null, "1080p", 30, "normal", true, true)

    @Test
    fun `a created broadcast shows after the reload that follows`() = runTest {
        list.refresh()
        api.page("upcoming", "u1", "u2", "n1")

        assertTrue(list.create(new))

        assertEquals(new, api.created)
        assertEquals(listOf("u1", "u2", "n1"), list.state.value.upcoming.map { it.id })
        assertNull(list.state.value.busyId)
    }

    @Test
    fun `a creation YouTube refuses still reloads and reports the error`() = runTest {
        list.refresh()
        api.actionResult = Result.failure(Exception("quota"))

        assertFalse(list.create(new))

        assertEquals("quota", list.state.value.actionError)
        assertEquals(2, api.calls.count { it == "list upcoming null" })
    }

    @Test
    fun `a reload clears the message of a failed operation but not the one it follows`() = runTest {
        list.refresh()
        api.actionResult = Result.failure(Exception("forbidden"))
        list.delete("u1")

        assertFalse(list.create(NewBroadcast("N", YouTubePrivacy.UNLISTED, null, "1080p", 30, "normal", true, true)))
        assertEquals("forbidden", list.state.value.actionError)

        list.refresh()
        assertNull(list.state.value.actionError)
    }
}
