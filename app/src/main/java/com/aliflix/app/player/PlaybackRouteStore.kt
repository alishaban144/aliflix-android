package com.aliflix.app.player

import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.PlaybackSelection
import org.json.JSONObject
import java.io.File

internal data class SavedPlaybackRoute(val selection: PlaybackSelection, val server: String, val request: NativePlaybackRequest?, val savedAt: Long)

/** App-private, excluded from backup. Successful routes outlive process restarts. */
internal class PlaybackRouteStore(private val directory: File, private val now: () -> Long = System::currentTimeMillis) {
    private val ioLock = Any()
    private fun file(selection: PlaybackSelection) = File(directory, playbackProgressKey(selection).replace(':', '_') + ".json")

    fun load(selection: PlaybackSelection): SavedPlaybackRoute? = synchronized(ioLock) {
        runCatching {
            val json = JSONObject(file(selection).readText())
            val saved = nativeSelection(json.getString("selection"))
            require(playbackProgressKey(saved) == playbackProgressKey(selection))
            val savedAt = json.getLong("savedAt")
            val currentNow = now()
            val request = json.optString("request")
                .takeIf { it.isNotBlank() && currentNow - savedAt in 0..DIRECT_STREAM_MAX_AGE_MS }
                ?.let { runCatching { NativePlaybackRequest.fromJson(it) }.getOrNull() }
                ?.takeIf { req ->
                    val tokenExpiry = extractTokenExpiryMillis(req.url)
                    tokenExpiry == null || currentNow < tokenExpiry - TOKEN_EXPIRY_SAFETY_MARGIN_MS
                }
            SavedPlaybackRoute(
                saved.copy(media = selection.media, availableEpisodes = selection.availableEpisodes),
                json.getString("server"),
                request,
                savedAt,
            )
        }.getOrNull()
    }

    fun save(selection: PlaybackSelection, server: String, request: NativePlaybackRequest) = synchronized(ioLock) {
        directory.mkdirs()
        val target = file(selection)
        val temp = File(directory, target.name + ".tmp")
        temp.writeText(JSONObject().put("selection", selection.nativeJson()).put("server", server)
            .put("savedAt", now()).put("request", request.copy(subtitlesVtt = "").toJson()).toString())
        java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        directory.listFiles()?.filter { it.extension == "json" }?.sortedByDescending { it.lastModified() }
            ?.drop(150)?.forEach { it.delete() }
    }

    fun invalidateStream(selection: PlaybackSelection) = synchronized(ioLock) {
        val target = file(selection)
        if (!target.isFile) return@synchronized
        runCatching {
            val json = JSONObject(target.readText()).put("request", "")
            val temp = File(directory, target.name + ".tmp")
            temp.writeText(json.toString())
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DIRECT_STREAM_MAX_AGE_MS = 20L * 60 * 1000
        const val TOKEN_EXPIRY_SAFETY_MARGIN_MS = 60L * 1000
        private val EXPIRY_PARAM_NAMES = setOf("exp", "expires", "expire", "e", "validto", "token_expires")

        internal fun extractTokenExpiryMillis(url: String): Long? {
            val query = runCatching { java.net.URI(url).rawQuery }.getOrNull().orEmpty()
            if (query.isBlank()) return null
            var earliest: Long? = null
            for (part in query.split('&')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx).lowercase(java.util.Locale.ROOT)
                if (key !in EXPIRY_PARAM_NAMES) continue
                val raw = part.substring(idx + 1).trim()
                val numeric = raw.toLongOrNull() ?: continue
                val millis = when (numeric) {
                    in 1_700_000_000L..4_102_444_800L -> numeric * 1_000L
                    in 1_700_000_000_000L..4_102_444_800_000L -> numeric
                    else -> continue
                }
                if (earliest == null || millis < earliest) earliest = millis
            }
            return earliest
        }
    }
}
