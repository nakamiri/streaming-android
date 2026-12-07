package com.reaream.app.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.Resolution
import com.reaream.app.data.model.YouTubePrivacy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The broadcast saved with a stream, or null once YouTube no longer lists it as live or upcoming. */
fun savedBroadcastIdIfListed(savedId: String, listed: List<YouTubeApiClient.BroadcastInfo>): String? =
    savedId.takeIf { id -> id.isNotBlank() && listed.any { it.id == id } }

/** The broadcasts in a liveBroadcasts.list response. */
internal fun parseBroadcasts(body: JsonElement): List<YouTubeApiClient.BroadcastInfo> {
    val items = body.jsonObject["items"]?.jsonArray ?: return emptyList()
    return items.map { item ->
        val obj = item.jsonObject
        val snippet = obj["snippet"]!!.jsonObject
        val status = obj["status"]!!.jsonObject
        fun time(name: String) = snippet[name]?.jsonPrimitive?.contentOrNull.orEmpty()
        YouTubeApiClient.BroadcastInfo(
            id = obj["id"]!!.jsonPrimitive.content,
            title = snippet["title"]!!.jsonPrimitive.content,
            status = status["lifeCycleStatus"]!!.jsonPrimitive.content,
            privacy = status["privacyStatus"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            scheduledStart = time("scheduledStartTime"),
            actualStart = time("actualStartTime"),
            actualEnd = time("actualEndTime"),
        )
    }
}

/** One page of a liveBroadcasts.list response. */
internal fun parseBroadcastPage(body: JsonElement) = YouTubeApiClient.BroadcastPage(
    broadcasts = parseBroadcasts(body),
    nextPageToken = body.jsonObject["nextPageToken"]?.jsonPrimitive?.contentOrNull,
)

/** A broadcast's lifeCycleStatus in the words the app shows; a value the app does not know is shown as sent. */
fun broadcastStatusLabel(status: String): String = when (status) {
    "live" -> "LIVE"
    "ready" -> "配信準備完了"
    "created" -> "設定未完了"
    "testing", "testStarting" -> "テスト中"
    "liveStarting" -> "開始処理中"
    "complete" -> "終了"
    "revoked" -> "取り消し"
    else -> status
}

/** A broadcast to create with a stream bound to it, so the app can start it later. */
data class NewBroadcast(
    val title: String,
    val privacy: YouTubePrivacy,
    /** Null starts the schedule now. */
    val scheduledStart: java.time.Instant?,
    /** "720p", "1080p" or "2160p". */
    val resolution: String,
    val fps: Int,
    val latency: String,
    val autoStart: Boolean,
    val autoStop: Boolean,
    val description: String = "",
    /** Viewers can pause and rewind while it is live. */
    val enableDvr: Boolean = true,
    val enableEmbed: Boolean = true,
    /** YouTube accepts this only when the broadcast is created. */
    val madeForKids: Boolean = false,
)

/** The resolution name YouTube's stream settings use for [resolution]. */
fun youtubeResolution(resolution: Resolution): String = when (resolution) {
    Resolution.HD_720 -> "720p"
    Resolution.HD_1080 -> "1080p"
    Resolution.UHD_4K -> "2160p"
}

/** What the broadcast list screen needs from YouTube. */
interface BroadcastsApi {
    /** Creates the broadcast and binds a new stream to it; the result is the broadcast's id. */
    suspend fun createBoundBroadcast(new: NewBroadcast): Result<String>
    /** [broadcastStatus] is "active", "upcoming" or "completed". */
    suspend fun listBroadcastPage(broadcastStatus: String, pageToken: String? = null): Result<YouTubeApiClient.BroadcastPage>
    suspend fun transitionBroadcast(broadcastId: String, status: String): Result<Unit>
    suspend fun deleteBroadcast(broadcastId: String): Result<Unit>
    suspend fun setBroadcastPrivacy(broadcastId: String, privacy: YouTubePrivacy): Result<Unit>
}

/** The broadcast was created but no stream could be bound to it, so the app cannot start it. */
class BroadcastPartlyCreatedException(val broadcastId: String, cause: Throwable) :
    Exception("配信枠は作成されましたが、ストリームを紐づけられませんでした: ${cause.message}", cause)

/** The broadcast exists but cannot take a stream from this app: it has no stream bound, or that stream is gone. */
class BroadcastNotUsableException(message: String) : Exception(message)

/** [streams] with the saved broadcast [broadcastId] removed from every stream that names it. */
fun withoutSavedBroadcast(streams: List<StreamConfig>, broadcastId: String): List<StreamConfig> =
    streams.map { if (broadcastId.isNotBlank() && it.youtubeBroadcastId == broadcastId) it.copy(youtubeBroadcastId = "") else it }

class YouTubeApiClient(
    private val authManager: YouTubeAuthManager,
    private val httpClient: OkHttpClient = OkHttpClient(),
) : BroadcastsApi {

    companion object {
        private const val TAG = "YouTubeApi"
        private const val BASE_URL = "https://www.googleapis.com/youtube/v3"
        private const val MAX_LIST_PAGES = 10
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    data class ChannelInfo(
        val id: String,
        val title: String,
        val thumbnailUrl: String,
    )

    data class BroadcastInfo(
        val id: String,
        val title: String,
        val status: String,
        /** "public", "unlisted" or "private"; empty when YouTube did not say. */
        val privacy: String = "",
        /** RFC 3339 times, empty when YouTube did not send them. */
        val scheduledStart: String = "",
        val actualStart: String = "",
        val actualEnd: String = "",
    ) {
        /** Who can watch, in the words the stream settings use. */
        val privacyLabel: String?
            get() = YouTubePrivacy.entries.firstOrNull { it.apiValue == privacy }?.displayName ?: privacy.ifBlank { null }
    }

    data class BroadcastPage(val broadcasts: List<BroadcastInfo>, val nextPageToken: String?)

    data class StreamIngestion(
        val rtmpUrl: String,
        val streamKey: String,
        val streamId: String,
    )

    suspend fun listMyChannels(): Result<List<ChannelInfo>> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/channels?part=snippet&mine=true&maxResults=50")
            .addHeader("Authorization", "Bearer $token")
            .build()

        val body = execute(request)
        val items = body.jsonObject["items"]?.jsonArray ?: return@apiCall emptyList()

        items.map { item ->
            val obj = item.jsonObject
            val snippet = obj["snippet"]!!.jsonObject
            val thumbnails = snippet["thumbnails"]?.jsonObject
            val thumbUrl = thumbnails?.get("default")?.jsonObject?.get("url")?.jsonPrimitive?.content ?: ""
            ChannelInfo(
                id = obj["id"]!!.jsonPrimitive.content,
                title = snippet["title"]!!.jsonPrimitive.content,
                thumbnailUrl = thumbUrl,
            )
        }
    }

    /** Fetches the signed-in account's channel and stores its name in the auth manager; null on failure. */
    suspend fun refreshSignedInChannel(): ChannelInfo? =
        listMyChannels().getOrNull()?.firstOrNull()?.also { authManager.setChannelName(it.title) }

    /**
     * List broadcasts by status. Valid statuses: "active", "upcoming", "completed", "all".
     */
    suspend fun listBroadcasts(broadcastStatus: String = "upcoming"): Result<List<BroadcastInfo>> {
        // Every page, so a broadcast made in the list screen shows in the picker however many there are.
        val all = mutableListOf<BroadcastInfo>()
        var token: String? = null
        repeat(MAX_LIST_PAGES) {
            val page = listBroadcastPage(broadcastStatus, token).getOrElse {
                // Pages already read are still worth showing; only a failed first page is a failure.
                return if (all.isEmpty()) Result.failure(it) else Result.success(all)
            }
            all += page.broadcasts
            token = page.nextPageToken ?: return Result.success(all)
        }
        return Result.success(all)
    }

    override suspend fun listBroadcastPage(broadcastStatus: String, pageToken: String?): Result<BroadcastPage> = apiCall {
        val token = getToken()
        val page = pageToken?.let { "&pageToken=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?part=snippet,status&broadcastStatus=$broadcastStatus&maxResults=20$page")
            .addHeader("Authorization", "Bearer $token")
            .build()

        parseBroadcastPage(execute(request))
    }

    override suspend fun createBoundBroadcast(new: NewBroadcast): Result<String> {
        val broadcastId = createBroadcast(
            new.title, new.privacy.apiValue, new.latency, new.autoStart, new.autoStop, new.scheduledStart,
            new.description, new.enableDvr, new.enableEmbed, new.madeForKids,
        ).getOrElse { return Result.failure(it) }
        val stream = createStream(new.title, new.resolution, new.fps).getOrElse {
            return Result.failure(BroadcastPartlyCreatedException(broadcastId, it))
        }
        bindBroadcast(broadcastId, stream.streamId).getOrElse {
            // Nothing else uses the stream made for this broadcast.
            deleteStream(stream.streamId).onFailure { e -> Log.w(TAG, "Unbound stream left: ${e.message}") }
            return Result.failure(BroadcastPartlyCreatedException(broadcastId, it))
        }
        return Result.success(broadcastId)
    }

    override suspend fun deleteBroadcast(broadcastId: String): Result<Unit> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?id=$broadcastId")
            .addHeader("Authorization", "Bearer $token")
            .delete()
            .build()

        executeWithoutBody(request)
    }

    /** Only the privacy status is sent: YouTube keeps the rest of the status part as it is. */
    override suspend fun setBroadcastPrivacy(broadcastId: String, privacy: YouTubePrivacy): Result<Unit> = apiCall {
        val token = getToken()
        val body = buildJsonObject {
            put("id", broadcastId)
            putJsonObject("status") { put("privacyStatus", privacy.apiValue) }
        }
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?part=status")
            .addHeader("Authorization", "Bearer $token")
            .put(body.toString().toRequestBody(jsonMediaType))
            .build()

        execute(request)
    }

    suspend fun createBroadcast(
        title: String,
        privacyStatus: String,
        latencyPreference: String = "normal",
        enableAutoStart: Boolean = true,
        enableAutoStop: Boolean = true,
        scheduledStart: java.time.Instant? = null,
        description: String = "",
        enableDvr: Boolean = true,
        enableEmbed: Boolean = true,
        madeForKids: Boolean = false,
    ): Result<String> = apiCall {
        val token = getToken()
        val requestBody = buildJsonObject {
            put("snippet", buildJsonObject {
                put("title", title)
                if (description.isNotBlank()) put("description", description)
                put("scheduledStartTime", (scheduledStart ?: java.time.Instant.now()).toString())
            })
            put("status", buildJsonObject {
                put("privacyStatus", privacyStatus)
                put("selfDeclaredMadeForKids", JsonPrimitive(madeForKids))
            })
            put("contentDetails", buildJsonObject {
                put("latencyPreference", latencyPreference)
                put("enableAutoStart", JsonPrimitive(enableAutoStart))
                put("enableAutoStop", JsonPrimitive(enableAutoStop))
                put("enableDvr", JsonPrimitive(enableDvr))
                put("enableEmbed", JsonPrimitive(enableEmbed))
            })
        }.toString()

        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?part=snippet,status,contentDetails")
            .addHeader("Authorization", "Bearer $token")
            .post(requestBody.toRequestBody(jsonMediaType))
            .build()

        val body = execute(request)
        body.jsonObject["id"]!!.jsonPrimitive.content
    }

    suspend fun createStream(title: String, resolution: String = "1080p", fps: Int = 30): Result<StreamIngestion> = apiCall {
        val token = getToken()
        val frameRate = if (fps >= 60) "60fps" else "30fps"
        val requestBody = buildJsonObject {
            put("snippet", buildJsonObject {
                put("title", title)
            })
            put("cdn", buildJsonObject {
                put("frameRate", frameRate)
                put("ingestionType", "rtmp")
                put("resolution", resolution)
            })
        }.toString()

        val request = Request.Builder()
            .url("$BASE_URL/liveStreams?part=snippet,cdn")
            .addHeader("Authorization", "Bearer $token")
            .post(requestBody.toRequestBody(jsonMediaType))
            .build()

        val body = execute(request)
        val cdn = body.jsonObject["cdn"]!!.jsonObject
        val ingestion = cdn["ingestionInfo"]!!.jsonObject
        StreamIngestion(
            rtmpUrl = ingestion["ingestionAddress"]!!.jsonPrimitive.content,
            streamKey = ingestion["streamName"]!!.jsonPrimitive.content,
            streamId = body.jsonObject["id"]!!.jsonPrimitive.content,
        )
    }

    suspend fun bindBroadcast(broadcastId: String, streamId: String): Result<Unit> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts/bind?id=$broadcastId&part=id,contentDetails&streamId=$streamId")
            .addHeader("Authorization", "Bearer $token")
            .post("".toRequestBody(jsonMediaType))
            .build()

        execute(request)
    }

    suspend fun deleteStream(streamId: String): Result<Unit> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/liveStreams?id=$streamId")
            .addHeader("Authorization", "Bearer $token")
            .delete()
            .build()

        executeWithoutBody(request)
    }

    override suspend fun transitionBroadcast(broadcastId: String, status: String): Result<Unit> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts/transition?broadcastStatus=$status&id=$broadcastId&part=status")
            .addHeader("Authorization", "Bearer $token")
            .post("".toRequestBody(jsonMediaType))
            .build()

        execute(request)
    }

    /** The broadcast's lifeCycleStatus, or null when YouTube no longer has it. */
    suspend fun broadcastStatus(broadcastId: String): Result<String?> = apiCall {
        val token = getToken()
        val request = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?part=snippet,status&id=$broadcastId")
            .addHeader("Authorization", "Bearer $token")
            .build()
        parseBroadcasts(execute(request)).firstOrNull()?.status
    }

    /**
     * Get the bound stream's ingestion info for an existing broadcast.
     */
    suspend fun getBoundStreamIngestion(broadcastId: String): Result<StreamIngestion> = apiCall {
        val token = getToken()

        // Get broadcast to find bound stream ID
        val bcRequest = Request.Builder()
            .url("$BASE_URL/liveBroadcasts?part=contentDetails&id=$broadcastId")
            .addHeader("Authorization", "Bearer $token")
            .build()
        val bcBody = execute(bcRequest)
        val broadcast = bcBody.jsonObject["items"]?.jsonArray?.firstOrNull()
            ?: throw BroadcastNotUsableException("Broadcast not found: $broadcastId")
        val boundStreamId = broadcast.jsonObject["contentDetails"]!!
            .jsonObject["boundStreamId"]?.jsonPrimitive?.content
            ?: throw BroadcastNotUsableException("No stream bound to broadcast")

        // Get stream ingestion info
        val stRequest = Request.Builder()
            .url("$BASE_URL/liveStreams?part=cdn&id=$boundStreamId")
            .addHeader("Authorization", "Bearer $token")
            .build()
        val stBody = execute(stRequest)
        val stream = stBody.jsonObject["items"]?.jsonArray?.firstOrNull()
            ?: throw BroadcastNotUsableException("Stream not found: $boundStreamId")
        val cdn = stream.jsonObject["cdn"]!!.jsonObject
        val ingestion = cdn["ingestionInfo"]!!.jsonObject

        StreamIngestion(
            rtmpUrl = ingestion["ingestionAddress"]!!.jsonPrimitive.content,
            streamKey = ingestion["streamName"]!!.jsonPrimitive.content,
            streamId = boundStreamId,
        )
    }

    suspend fun setupAndGetIngestion(
        title: String,
        privacyStatus: String,
        resolution: String,
        fps: Int = 30,
        existingBroadcastId: String? = null,
        latencyPreference: String = "normal",
        enableAutoStart: Boolean = true,
        enableAutoStop: Boolean = true,
    ): Result<Pair<String, StreamIngestion>> {
        // For existing broadcasts, get the already-bound stream's ingestion info
        if (existingBroadcastId != null) {
            val ingestion = getBoundStreamIngestion(existingBroadcastId).getOrElse {
                return Result.failure(it)
            }
            return Result.success(existingBroadcastId to ingestion)
        }

        // New broadcast: create broadcast, stream, and bind
        val broadcastId = createBroadcast(
            title, privacyStatus, latencyPreference, enableAutoStart, enableAutoStop
        ).getOrElse {
            return Result.failure(it)
        }

        // The start failed, so nothing will use what was created for it.
        val stream = createStream(title, resolution, fps).getOrElse {
            deleteBroadcast(broadcastId).onFailure { e -> Log.w(TAG, "Unused broadcast left: ${e.message}") }
            return Result.failure(it)
        }

        bindBroadcast(broadcastId, stream.streamId).getOrElse {
            deleteStream(stream.streamId).onFailure { e -> Log.w(TAG, "Unused stream left: ${e.message}") }
            deleteBroadcast(broadcastId).onFailure { e -> Log.w(TAG, "Unused broadcast left: ${e.message}") }
            return Result.failure(it)
        }

        return Result.success(broadcastId to stream)
    }

    private suspend fun getToken(): String {
        return authManager.getValidAccessToken()
            ?: throw IllegalStateException("Not authenticated. Please sign in first.")
    }

    private suspend fun execute(request: Request): JsonElement = withContext(Dispatchers.IO) {
        val response = httpClient.newCall(request).execute()
        val responseBody = response.body?.string() ?: throw Exception("Empty response")

        if (!response.isSuccessful) {
            Log.e(TAG, "API error ${response.code}: $responseBody")
            throw Exception("YouTube API error ${response.code}: ${parseErrorMessage(responseBody)}")
        }

        json.parseToJsonElement(responseBody)
    }

    /** For calls that answer 204 with nothing to parse. */
    private suspend fun executeWithoutBody(request: Request): Unit = withContext(Dispatchers.IO) {
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val responseBody = response.body?.string().orEmpty()
                Log.e(TAG, "API error ${response.code}: $responseBody")
                throw Exception("YouTube API error ${response.code}: ${parseErrorMessage(responseBody)}")
            }
        }
    }

    private fun parseErrorMessage(body: String): String {
        return try {
            val obj = json.parseToJsonElement(body).jsonObject
            val error = obj["error"]?.jsonObject
            error?.get("message")?.jsonPrimitive?.content ?: body
        } catch (e: Exception) {
            body
        }
    }

    private suspend inline fun <T> apiCall(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            // A cancelled caller must stay cancelled: as a failure it would read as "YouTube refused".
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "API call failed", e)
            Result.failure(e)
        }
    }
}
