package com.reaream.app.ui.settings

import com.reaream.app.data.BroadcastsApi
import com.reaream.app.data.NewBroadcast
import com.reaream.app.data.YouTubeApiClient
import kotlinx.coroutines.CancellationException
import com.reaream.app.data.YouTubeApiClient.BroadcastInfo
import com.reaream.app.data.model.YouTubePrivacy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The account's broadcasts as the list screen shows them, and the operations on one of them. */
class BroadcastList(private val api: BroadcastsApi) {

    data class State(
        val loading: Boolean = false,
        val live: List<BroadcastInfo> = emptyList(),
        val upcoming: List<BroadcastInfo> = emptyList(),
        val completed: List<BroadcastInfo> = emptyList(),
        /** Set while YouTube has more ended broadcasts than are loaded. */
        val completedNextPage: String? = null,
        val loadingMore: Boolean = false,
        val loadError: String? = null,
        /** The broadcast an operation is running on. */
        val busyId: String? = null,
        val actionError: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** True while a load or an operation runs: a list read before an operation must not overwrite its result. */
    val isBusy: Boolean
        get() = _state.value.let { it.loading || it.loadingMore || it.busyId != null }

    /** [keepActionError] keeps the message of the operation that asked for this reload. */
    suspend fun refresh(keepActionError: Boolean = false) {
        if (isBusy) return
        _state.update { it.copy(loading = true, loadError = null, actionError = if (keepActionError) it.actionError else null) }
        val live: Result<List<BroadcastInfo>>
        val upcoming: Result<List<BroadcastInfo>>
        val completed: Result<YouTubeApiClient.BroadcastPage>
        try {
            live = allPages("active")
            upcoming = allPages("upcoming")
            completed = api.listBroadcastPage("completed")
        } catch (e: CancellationException) {
            _state.update { it.copy(loading = false) }
            throw e
        }
        val error = listOf(live, upcoming, completed).firstNotNullOfOrNull { it.exceptionOrNull() }
        _state.update { old ->
            // A list that failed to load keeps what it showed: an empty one would read as "no broadcasts".
            old.copy(
                loading = false,
                live = live.getOrNull() ?: old.live,
                upcoming = upcoming.getOrNull() ?: old.upcoming,
                completed = completed.getOrNull()?.broadcasts ?: old.completed,
                completedNextPage = completed.fold({ it.nextPageToken }, { old.completedNextPage }),
                loadError = error?.let { it.message ?: "配信枠の一覧を取得できませんでした" },
            )
        }
    }

    /** Live and upcoming broadcasts are few, so all their pages are read; ended ones page on request. */
    private suspend fun allPages(status: String): Result<List<BroadcastInfo>> {
        val all = mutableListOf<BroadcastInfo>()
        var token: String? = null
        repeat(MAX_PAGES) {
            val page = api.listBroadcastPage(status, token).getOrElse { return Result.failure(it) }
            all += page.broadcasts
            token = page.nextPageToken ?: return Result.success(all)
        }
        return Result.success(all)
    }

    suspend fun loadMoreCompleted() {
        val token = _state.value.completedNextPage ?: return
        if (isBusy) return
        _state.update { it.copy(loadingMore = true, loadError = null) }
        val page = try {
            api.listBroadcastPage("completed", token)
        } catch (e: CancellationException) {
            _state.update { it.copy(loadingMore = false) }
            throw e
        }
        _state.update { old ->
            page.fold(
                { p ->
                    val known = old.completed.map { it.id }.toSet()
                    old.copy(
                        loadingMore = false,
                        completed = old.completed + p.broadcasts.filterNot { it.id in known },
                        completedNextPage = p.nextPageToken,
                    )
                },
                { old.copy(loadingMore = false, loadError = it.message ?: "配信枠の一覧を取得できませんでした") },
            )
        }
    }

    /** Creates a broadcast with a stream bound to it, then reloads so it shows where YouTube files it. */
    suspend fun create(new: NewBroadcast): Boolean {
        val done = act(CREATING) { api.createBoundBroadcast(new).map { } }
        // A half-made broadcast exists on YouTube too, so the list is reloaded either way.
        refresh(keepActionError = true)
        return done
    }

    /** Ends a live broadcast. True when it has ended, by this call or otherwise. */
    suspend fun end(id: String): Boolean {
        val ran = !isBusy
        if (act(id) { api.transitionBroadcast(id, "complete") }) {
            _state.update {
                val ended = (it.live + it.upcoming).firstOrNull { b -> b.id == id }
                    ?.copy(status = "complete", actualEnd = Instant.now().toString())
                it.copy(
                    live = it.live.filterNot { b -> b.id == id },
                    upcoming = it.upcoming.filterNot { b -> b.id == id },
                    completed = listOfNotNull(ended) + it.completed,
                )
            }
            return true
        }
        if (!ran) return false
        // Stopping the stream in the app may have ended it meanwhile; YouTube then refuses this transition.
        refresh(keepActionError = true)
        val endedElsewhere = _state.value.let { s ->
            s.loadError == null && (s.live + s.upcoming).none { it.id == id }
        }
        if (endedElsewhere) _state.update { it.copy(actionError = null) }
        return endedElsewhere
    }

    /** Deletes a broadcast. True when YouTube accepted it. */
    suspend fun delete(id: String): Boolean = act(id) { api.deleteBroadcast(id) }.also { done ->
        if (done) {
            _state.update {
                it.copy(
                    live = it.live.filterNot { b -> b.id == id },
                    upcoming = it.upcoming.filterNot { b -> b.id == id },
                    completed = it.completed.filterNot { b -> b.id == id },
                )
            }
        }
    }

    /** Changes who can watch a broadcast. True when YouTube accepted it. */
    suspend fun setPrivacy(id: String, privacy: YouTubePrivacy): Boolean =
        act(id) { api.setBroadcastPrivacy(id, privacy) }.also { done ->
            if (done) {
                fun List<BroadcastInfo>.changed() = map { if (it.id == id) it.copy(privacy = privacy.apiValue) else it }
                _state.update {
                    it.copy(live = it.live.changed(), upcoming = it.upcoming.changed(), completed = it.completed.changed())
                }
            }
        }

    fun clearActionError() = _state.update { it.copy(actionError = null) }

    /** One operation at a time, and none while a list loads: anything started meanwhile is refused. */
    private suspend fun act(id: String, call: suspend () -> Result<Unit>): Boolean {
        if (isBusy) {
            _state.update { it.copy(actionError = "ほかの処理が終わってから、もう一度操作してください") }
            return false
        }
        _state.update { it.copy(busyId = id, actionError = null) }
        val result = call()
        _state.update { it.copy(busyId = null, actionError = result.exceptionOrNull()?.let { e -> e.message ?: "操作に失敗しました" }) }
        return result.isSuccess
    }

    companion object {
        private const val MAX_PAGES = 10
        /** [State.busyId] while a broadcast is being created. */
        const val CREATING = "\u0000creating"
    }
}

private val BROADCAST_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

/** When the broadcast ended, started or is scheduled, whichever applies; null when YouTube gave no usable time. */
fun broadcastTimeLabel(broadcast: BroadcastInfo, zone: ZoneId = ZoneId.systemDefault()): String? {
    fun at(time: String): String? = runCatching { Instant.parse(time) }.getOrNull()
        // A broadcast made without a schedule carries the epoch as its start time.
        ?.takeIf { it.epochSecond > 0 }
        ?.let { BROADCAST_TIME.format(it.atZone(zone)) }
    return at(broadcast.actualEnd)?.let { "終了 $it" }
        ?: at(broadcast.actualStart)?.let { "開始 $it" }
        ?: at(broadcast.scheduledStart)?.let { "予定 $it" }
}
