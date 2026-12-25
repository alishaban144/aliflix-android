package com.aliflix.tv.data

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.Immutable
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class TvLibraryState(
    val myList: List<TvMedia> = emptyList(),
    val favorites: List<TvMedia> = emptyList(),
    val recent: List<TvMedia> = emptyList(),
    val progress: Map<String, TvProgressEntry> = emptyMap(),
    val preferences: TvSyncedPreferences = TvSyncedPreferences(),
    val lastSyncAt: Long = 0L,
)

/**
 * Pure merge helpers so TvLibraryStore behavior is deterministic and directly JVM-testable.
 */
object TvLibraryMerge {
    fun mergeSync(current: TvLibraryState, payload: TvSyncPayload, nowMs: Long): TvLibraryState {
        val knownMetadata = LinkedHashMap<String, TvMedia>()
        (current.myList + current.favorites + current.recent).forEach { m ->
            knownMetadata[m.key] = knownMetadata[m.key]?.enrichWith(m) ?: m
        }
        val incomingMyList = payload.myList.map(TvMedia::fromEntry).distinctBy(TvMedia::key)
            .map { it.enrichWith(knownMetadata[it.key]) }
        val incomingFavorites = payload.favorites.map(TvMedia::fromEntry).distinctBy(TvMedia::key)
            .map { it.enrichWith(knownMetadata[it.key]) }
        (incomingMyList + incomingFavorites).forEach { m ->
            knownMetadata[m.key] = knownMetadata[m.key]?.enrichWith(m) ?: m
        }

        val mergedProgress = LinkedHashMap<String, TvProgressEntry>(current.progress)
        val latestProgressByMedia = mutableMapOf<String, Long>()
        for (incoming in payload.progress) {
            val prev = mergedProgress[incoming.key]
            if (prev == null || incoming.updatedAt >= prev.updatedAt) {
                mergedProgress[incoming.key] = incoming
            }
        }
        for (p in mergedProgress.values) {
            val baseKey = baseMediaKey(p.key)
            latestProgressByMedia[baseKey] = maxOf(latestProgressByMedia[baseKey] ?: 0L, p.updatedAt)
        }

        // Preserve incoming phone order on tie while ensuring newest lastPlayedAt / progress wins.
        val incomingRecentIndexed = payload.recent.map(TvMedia::fromEntry)
        val combinedRecent = LinkedHashMap<String, Pair<Int, TvMedia>>()
        incomingRecentIndexed.forEachIndexed { idx, raw ->
            val enriched = raw.enrichWith(knownMetadata[raw.key])
            val effectivePlayedAt = maxOf(enriched.lastPlayedAt, latestProgressByMedia[raw.key] ?: 0L)
            val entry = enriched.copy(lastPlayedAt = effectivePlayedAt)
            val existing = combinedRecent[entry.key]
            if (existing == null || entry.lastPlayedAt >= existing.second.lastPlayedAt) {
                combinedRecent[entry.key] = idx to entry.enrichWith(existing?.second)
            }
        }
        current.recent.forEachIndexed { idx, raw ->
            val effectivePlayedAt = maxOf(raw.lastPlayedAt, latestProgressByMedia[raw.key] ?: 0L)
            val entry = raw.copy(lastPlayedAt = effectivePlayedAt)
            val existing = combinedRecent[entry.key]
            if (existing == null) {
                combinedRecent[entry.key] = (incomingRecentIndexed.size + idx) to entry
            } else if (entry.lastPlayedAt > existing.second.lastPlayedAt) {
                combinedRecent[entry.key] = existing.first to entry.enrichWith(existing.second)
            } else {
                combinedRecent[entry.key] = existing.first to existing.second.enrichWith(entry)
            }
        }
        val sortedRecent = combinedRecent.values
            .sortedWith(compareByDescending<Pair<Int, TvMedia>> { it.second.lastPlayedAt }.thenBy { it.first })
            .map { it.second }
            .take(100)

        val nextPrefs = if (
            payload.preferences.updatedAt >= current.preferences.updatedAt ||
            current.preferences.updatedAt == 0L
        ) payload.preferences else current.preferences

        return TvLibraryState(
            myList = incomingMyList,
            favorites = incomingFavorites,
            recent = sortedRecent,
            progress = mergedProgress,
            preferences = nextPrefs,
            lastSyncAt = maxOf(payload.syncedAt, nowMs),
        )
    }

    private fun baseMediaKey(progressKey: String): String =
        if (progressKey.startsWith("tv:")) {
            val parts = progressKey.split(':')
            if (parts.size >= 2) "${parts[0]}:${parts[1]}" else progressKey
        } else progressKey
}

/**
 * Persistent standalone library & preferences synced automatically from phone and editable on TV.
 * Disk writes are coalesced onto a single background executor so slow eMMC TV flash never drops frames.
 */
class TvLibraryStore(private val storageFile: File) {
    constructor(context: Context) : this(context.filesDir.resolve("tv-library.json"))

    private val file = AtomicFile(storageFile)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tv-library-writer").apply { isDaemon = true }
    }
    private val pendingWrite = AtomicReference<TvSyncPayload?>(null)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<TvLibraryState> = _state.asStateFlow()

    private fun load(): TvLibraryState = runCatching {
        if (!storageFile.exists()) return@runCatching TvLibraryState()
        val raw = file.readFully().toString(Charsets.UTF_8)
        val payload = TvSyncPayload.parse(JSONObject(raw))
        TvLibraryState(
            myList = payload.myList.map(TvMedia::fromEntry),
            favorites = payload.favorites.map(TvMedia::fromEntry),
            recent = payload.recent.map(TvMedia::fromEntry)
                .sortedWith(compareByDescending<TvMedia> { it.lastPlayedAt }),
            progress = payload.progress.associateBy { it.key },
            preferences = payload.preferences,
            lastSyncAt = payload.syncedAt,
        )
    }.getOrDefault(TvLibraryState())

    @Synchronized
    private fun persist(next: TvLibraryState, synchronous: Boolean = false) {
        _state.value = next
        val payload = TvSyncPayload(
            myList = next.myList.map(TvMedia::toEntry),
            favorites = next.favorites.map(TvMedia::toEntry),
            recent = next.recent.map(TvMedia::toEntry),
            progress = next.progress.values.toList(),
            preferences = next.preferences,
            syncedAt = next.lastSyncAt,
        )
        if (synchronous) {
            pendingWrite.set(null)
            writePayload(payload)
            return
        }
        val wasEmpty = pendingWrite.getAndSet(payload) == null
        if (wasEmpty) {
            writer.execute {
                val snapshot = pendingWrite.getAndSet(null) ?: return@execute
                writePayload(snapshot)
            }
        }
    }

    private fun writePayload(payload: TvSyncPayload) {
        val out = file.startWrite()
        try {
            out.write(payload.json().toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (_: Exception) {
            file.failWrite(out)
        }
    }

    fun applySync(payload: TvSyncPayload) {
        val merged = TvLibraryMerge.mergeSync(_state.value, payload, System.currentTimeMillis())
        persist(merged)
    }

    fun enrichFromCatalog(items: List<TvMedia>) {
        if (items.isEmpty()) return
        val byKey = items.associateBy(TvMedia::key)
        val cur = _state.value
        var changed = false
        fun List<TvMedia>.enrichAll(): List<TvMedia> = map { m ->
            val match = byKey[m.key] ?: return@map m
            val merged = m.enrichWith(match)
            if (merged != m) {
                changed = true
                merged
            } else m
        }
        val nextMyList = cur.myList.enrichAll()
        val nextFavs = cur.favorites.enrichAll()
        val nextRecent = cur.recent.enrichAll()
        if (changed) {
            persist(cur.copy(myList = nextMyList, favorites = nextFavs, recent = nextRecent))
        }
    }

    fun exportPayload(): TvSyncPayload {
        val current = _state.value
        return TvSyncPayload(
            myList = current.myList.map(TvMedia::toEntry),
            favorites = current.favorites.map(TvMedia::toEntry),
            recent = current.recent.map(TvMedia::toEntry),
            progress = current.progress.values.toList(),
            preferences = current.preferences,
            syncedAt = current.lastSyncAt,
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
        val now = System.currentTimeMillis()
        val cur = _state.value
        val stamped = media.copy(lastPlayedAt = now)
        val next = (listOf(stamped) + cur.recent.filterNot { it.key == media.key }).take(100)
        persist(cur.copy(recent = next))
    }

    fun removeRecent(mediaKey: String) {
        val cur = _state.value
        persist(
            cur.copy(
                recent = cur.recent.filterNot { it.key == mediaKey },
                progress = cur.progress.filterKeys { it != mediaKey && !it.startsWith("$mediaKey:") },
            ),
        )
    }

    fun clearHistory() {
        val cur = _state.value
        persist(cur.copy(recent = emptyList(), progress = emptyMap()))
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
        val now = System.currentTimeMillis()
        val key = if (media.type == TvMediaType.TV) "${media.key}:s${season.coerceAtLeast(1)}:e${episode.coerceAtLeast(1)}" else media.key
        val entry = TvProgressEntry(
            key = key,
            positionMs = positionMs.coerceIn(0L, durationMs),
            durationMs = durationMs,
            updatedAt = now,
            season = season,
            episode = episode,
            episodeTitle = episodeTitle,
        )
        val cur = _state.value
        val nextProgress = LinkedHashMap<String, TvProgressEntry>(cur.progress)
        nextProgress[key] = entry
        val stamped = media.copy(lastPlayedAt = now)
        val nextRecent = (listOf(stamped) + cur.recent.filterNot { it.key == media.key }).take(100)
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
        val updated = transform(cur.preferences).copy(updatedAt = System.currentTimeMillis())
        persist(cur.copy(preferences = updated))
    }

    fun clear() {
        pendingWrite.set(null)
        runCatching { file.delete() }
        _state.value = TvLibraryState()
    }
}
