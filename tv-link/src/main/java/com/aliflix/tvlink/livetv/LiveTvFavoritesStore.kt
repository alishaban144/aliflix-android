package com.aliflix.tvlink.livetv

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Shared persistent store for favorite Famelack Live TV channels.
 * Works identically on both Phone and Android TV, with bidirectional LAN sync support.
 */
class LiveTvFavoritesStore(private val storageFile: File) {
    constructor(context: Context) : this(context.filesDir.resolve("live-tv-favorites.json"))

    private val file = AtomicFile(storageFile)
    private val _favorites = MutableStateFlow(load())
    val favorites: StateFlow<List<LiveTvFavorite>> = _favorites.asStateFlow()

    private fun load(): List<LiveTvFavorite> = runCatching {
        if (!storageFile.exists()) return@runCatching emptyList()
        val arr = JSONArray(file.readFully().toString(Charsets.UTF_8))
        parseArray(arr)
    }.getOrDefault(emptyList())

    private fun persist(next: List<LiveTvFavorite>) {
        val sorted = next.distinctBy { it.channel.id }
            .sortedByDescending { it.savedAt }
            .take(MAX_FAVORITES)
        _favorites.value = sorted
        runCatching {
            storageFile.parentFile?.mkdirs()
            val out = file.startWrite()
            try {
                out.write(JSONArray().apply { sorted.forEach { put(it.json()) } }.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }

    fun isFavorite(channelId: String): Boolean =
        _favorites.value.any { it.channel.id == channelId }

    fun toggle(channel: LiveTvChannel, countryName: String): Boolean {
        val cur = _favorites.value
        return if (cur.any { it.channel.id == channel.id }) {
            persist(cur.filterNot { it.channel.id == channel.id })
            false
        } else {
            val fav = LiveTvFavorite(
                channel = channel,
                countryName = countryName.ifBlank { channel.countryCode.uppercase() },
                savedAt = System.currentTimeMillis(),
            )
            persist(listOf(fav) + cur)
            true
        }
    }

    fun remove(channelId: String) {
        val cur = _favorites.value
        if (cur.any { it.channel.id == channelId }) {
            persist(cur.filterNot { it.channel.id == channelId })
        }
    }

    fun exportJson(): List<JSONObject> = _favorites.value.map { it.json() }

    fun mergeJson(incoming: List<JSONObject>) {
        if (incoming.isEmpty()) return
        val parsed = incoming.mapNotNull(LiveTvFavorite::parse)
        if (parsed.isEmpty()) return
        val byId = LinkedHashMap<String, LiveTvFavorite>()
        for (fav in _favorites.value) {
            byId[fav.channel.id] = fav
        }
        var changed = false
        for (fav in parsed) {
            val existing = byId[fav.channel.id]
            if (existing == null || fav.savedAt > existing.savedAt) {
                byId[fav.channel.id] = fav
                changed = true
            }
        }
        if (changed) persist(byId.values.toList())
    }

    companion object {
        private const val MAX_FAVORITES = 250

        @Volatile private var instance: LiveTvFavoritesStore? = null

        fun get(context: Context): LiveTvFavoritesStore =
            instance ?: synchronized(this) {
                instance ?: LiveTvFavoritesStore(context.applicationContext).also { instance = it }
            }

        private fun parseArray(arr: JSONArray): List<LiveTvFavorite> {
            val out = ArrayList<LiveTvFavorite>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(LiveTvFavorite::parse)?.let(out::add)
            }
            return out.sortedByDescending { it.savedAt }
        }
    }
}
