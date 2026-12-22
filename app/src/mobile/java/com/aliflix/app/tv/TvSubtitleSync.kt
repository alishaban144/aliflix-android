package com.aliflix.app.tv

import android.content.Context
import com.aliflix.tvlink.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest

internal data class TvPlaybackConnection(val endpoint: TvEndpoint, val id: String, val mediaKey: String) {
    fun json() = JSONObject().put("endpoint", endpoint.encode()).put("id", id).put("mediaKey", mediaKey)

    companion object {
        fun parse(json: JSONObject) = TvPlaybackConnection(TvEndpoint.parse(json.getString("endpoint")),
            json.getString("id"), json.getString("mediaKey"))
    }
}

internal fun TvPlayback.tvMediaKey(): String = MessageDigest.getInstance("SHA-256").digest(
    listOf(stream.url, companion?.url.orEmpty(), audio?.language.orEmpty(), audio?.label.orEmpty(),
        audio?.id.orEmpty()).joinToString("\u0000").toByteArray(Charsets.UTF_8)
).toHex()

/** Optional phone-side caption channel. There is deliberately no playback heartbeat or stop command. */
internal suspend fun watchTvCaptions(
    context: Context,
    current: () -> TvPlayback?,
    synchronize: (suspend (Long) -> TvPlayback?)? = null,
) {
    val store = TvLinkStore(context)
    var lastSession = ""
    var lastCaptions: TvCaptions? = null
    while (currentCoroutineContext().isActive) {
        try {
            val connection = withContext(Dispatchers.IO) { store.activeSession() }
            val payload = if (connection != null) current() else null
            if (connection != null && payload != null && connection.mediaKey == payload.tvMediaKey()) {
                suspend fun exchange(command: String, captions: TvCaptions? = null,
                    nonce: String = "", result: String = "") = withContext(Dispatchers.IO) {
                    TvClient.exchange(connection.endpoint, tvCommand(command, connection.endpoint.secret)
                        .put("id", connection.id).put("syncRequest", nonce).put("result", result)
                        .put("captions", captions?.json()))
                }
                if (lastSession != connection.id) {
                    lastSession = connection.id
                    lastCaptions = null
                }
                val status = exchange("caption-status")
                if (status.optString("state") in setOf("playing", "ended")) {
                    val request = status.optString("syncRequest")
                    if (request.isNotBlank()) {
                        exchange("captions", nonce = request, result = "syncing")
                        val synced = if (synchronize == null) current() else synchronize(status.optLong("position"))
                        val valid = synced?.takeIf { it.tvMediaKey() == connection.mediaKey && it.subtitlesVtt.isNotBlank() }
                        val reply = exchange("captions", valid?.captions(), request,
                            if (valid == null) "unavailable" else if (synchronize == null) "updated" else "synced")
                        if (reply.optString("state") == "accepted" && valid != null) lastCaptions = valid.captions()
                    } else if (payload.captions() != lastCaptions) {
                        val reply = exchange("captions", payload.captions())
                        if (reply.optString("state") == "accepted") lastCaptions = payload.captions()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The TV keeps playing even if this channel is unavailable or the phone leaves the network.
        }
        delay(2_000)
    }
}
