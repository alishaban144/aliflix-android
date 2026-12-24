package com.aliflix.tv.data

import android.content.Context
import android.util.AtomicFile
import com.aliflix.tvlink.TvLibraryEntry
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

data class TvLibraryState(
    val myList: List<TvMedia> = emptyList(),
    val favorites: List<TvMedia> = emptyList(),
    val recent: List<TvMedia> = emptyList(),
    val progress: Map<String, TvProgressEntry> = emptyMap(),
    val preferences: TvSyncedPreferences = TvSyncedPreferences(),
)

/** Persistent standalone library & preferences synced once from phone and editable on TV forever after. */
class TvLibraryStore(context: Context) {
    private val file = AtomicFile(context.filesDir.resolve("tv-library.json"))
    private val _state = MutableStateFlow(load())
    val state: StateFlow<TvLibraryState> = _state.asStateFlow()

    private fun load(): TvLibraryState = runCatching {
        val raw = file.readFully().toString(Charsets.UTF_8)
        val payload = TvSyncPayload.parse(JSONObject(raw))
        TvLibraryState(
            myList = payload.myList.map(TvMedia::fromEntry),
            favorites = payload.favorites.map(TvMedia::fromEntry),
            recent = payload.recent.map(TvMedia::fromEntry),
            progress = payload.progress.associateBy { it.key },
            preferences = payload.preferences,
        )
    }.getOrDefault(TvLibraryState())

    @Synchronized
    private fun persist(next: TvLibraryState) {
        _state.value = next
        val payload = TvSyncPayload(
            myList = next.myList.map(TvMedia::toEntry),
            favorites = next.favorites.map(TvMedia::toEntry),
            recent = next.recent.map(TvMedia::toEntry),
            progress = next.progress.values.toList(),
            preferences = next.preferences,
        )
        val out = file.startWrite()
        try {
            out.write(payload.json().toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (error: Exception) {
            file.failWrite(out)
        }
    }

    fun applySync(payload: TvSyncPayload) {
        val current = _state.value
        val mergedProgress = LinkedHashMap<String, TvProgressEntry>(current.progress)
        for (incoming in payload.progress) {
            val prev = mergedProgress[incoming.key]
            if (prev == null || incoming.updatedAt >= prev.updatedAt) {
                mergedProgress[incoming.key] = incoming
            }
        }
        persist(
            TvLibraryState(
                myList = payload.myList.map(TvMedia::fromEntry).distinctBy(TvMedia::key),
                favorites = payload.favorites.map(TvMedia::fromEntry).distinctBy(TvMedia::key),
                recent = (payload.recent.map(TvMedia::fromEntry) + current.recent).distinctBy(TvMedia::key).take(100),
                progress = mergedProgress,
                preferences = payload.preferences,
            ),
        )
    }

    fun exportPayload(): TvSyncPayload {
        val current = _state.value
        return TvSyncPayload(
            myList = current.myList.map(TvMedia::toEntry),
            favorites = current.favorites.map(TvMedia::toEntry),
            recent = current.recent.map(TvMedia::toEntry),
            progress = current.progress.values.toList(),
            preferences = current.preferences,
        )
    }

    fun toggleMyList(media: TvMedia) {
        val cur = _state.value
        val next = if (cur.myList.any { it.key == media.key }) cur.myList.filterNot { it.key == media.key }
        else listOf(media) + cur.myList
        persist(cur.copy(myList = next.take(200)))
    }

    fun toggleFavorite(media: TvMedia) {
        val cur = _state.value
        val next = if (cur.favorites.any { it.key == media.key }) cur.favorites.filterNot { it.key == media.key }
        else listOf(media) + cur.favorites
        persist(cur.copy(favorites = next.take(200)))
    }

    fun markPlayed(media: TvMedia) {
        val cur = _state.value
        val next = (listOf(media) + cur.recent.filterNot { it.key == media.key }).take(100)
        persist(cur.copy(recent = next))
    }

    fun removeRecent(mediaKey: String) {
        val cur = _state.value
        persist(
            cur.copy(
                recent = cur.recent.filterNot { it.key == mediaKey },
                progress = cur.progress.filterKeys { !it.startsWith(mediaKey) },
            ),
        )
    }

    fun saveProgress(
        media: TvMedia,
        season: Int,
        episode: Int,
        episodeTitle: String,
        positionMs: Long,
        durationMs: Long,
    ) {
        if (durationMs <= 0L) return
        val key = if (media.type == TvMediaType.TV) "${media.key}:s${season.coerceAtLeast(1)}:e${episode.coerceAtLeast(1)}" else media.key
        val entry = TvProgressEntry(
            key = key,
            positionMs = positionMs.coerceIn(0L, durationMs),
            durationMs = durationMs,
            updatedAt = System.currentTimeMillis(),
            season = season,
            episode = episode,
            episodeTitle = episodeTitle,
        )
        val cur = _state.value
        val nextProgress = LinkedHashMap<String, TvProgressEntry>(cur.progress)
        nextProgress[key] = entry
        val nextRecent = (listOf(media) + cur.recent.filterNot { it.key == media.key }).take(100)
        persist(cur.copy(recent = nextRecent, progress = nextProgress))
    }

    fun progressFor(media: TvMedia): TvProgressEntry? {
        val map = _state.value.progress
        if (media.type == TvMediaType.MOVIE) return map[media.key]
        return map.values.filter { it.key.startsWith("${media.key}:") }.maxByOrNull { it.updatedAt }
    }

    fun progressForEpisode(media: TvMedia, season: Int, episode: Int): TvProgressEntry? =
        _state.value.progress["${media.key}:s$season:e$episode"]

    fun updatePreferences(transform: (TvSyncedPreferences) -> TvSyncedPreferences) {
        val cur = _state.value
        persist(cur.copy(preferences = transform(cur.preferences)))
    }

    fun clear() {
        file.delete()
        _state.value = TvLibraryState()
    }
}
