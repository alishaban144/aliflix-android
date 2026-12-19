package com.aliflix.app.data

import android.content.Context
import androidx.core.content.edit
import com.aliflix.app.account.AccountMergePolicy
import com.aliflix.app.account.LibrarySnapshot
import com.aliflix.app.account.RecentMediaEntry
import com.aliflix.app.model.Media
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

sealed interface LibraryMutation {
    data class MyListChanged(val media: Media, val added: Boolean, val metadataOnly:Boolean=false) : LibraryMutation
    data class FavoriteChanged(val media: Media, val added: Boolean, val metadataOnly:Boolean=false) : LibraryMutation
    data class RecentPlayed(val entry: RecentMediaEntry, val metadataOnly: Boolean = false) : LibraryMutation
    data class RecentRemoved(val mediaKey: String) : LibraryMutation
    data class RecentCleared(val mediaKeys:Set<String>) : LibraryMutation
}

class LibraryStore(context: Context) {
    private val preferences =
        context.getSharedPreferences("aliflix_library", Context.MODE_PRIVATE)

    private val myListAddedAt = mutableMapOf<String, Long>()
    private val likesAddedAt = mutableMapOf<String, Long>()

    private val _myList = MutableStateFlow(read("my_list", myListAddedAt))
    val myList: StateFlow<List<Media>> = _myList.asStateFlow()

    private val initialRecentEntries = readRecent()
    private val _recent = MutableStateFlow(initialRecentEntries.map(RecentMediaEntry::media))
    val recent: StateFlow<List<Media>> = _recent.asStateFlow()
    private val _recentEntries = MutableStateFlow(initialRecentEntries)
    val recentEntries: StateFlow<List<RecentMediaEntry>> = _recentEntries.asStateFlow()

    private val _likes = MutableStateFlow(read("liked_titles", likesAddedAt))
    val likes: StateFlow<List<Media>> = _likes.asStateFlow()

    private val _mutations = MutableSharedFlow<LibraryMutation>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val mutations: SharedFlow<LibraryMutation> = _mutations

    fun toggleMyList(item: Media) {
        val current = _myList.value.toMutableList()
        val index = current.indexOfFirst { it.key == item.key }
        val added = index < 0
        if (index >= 0) {
            current.removeAt(index)
            myListAddedAt.remove(item.key)
        } else {
            myListAddedAt[item.key] = maxOf(System.currentTimeMillis(), (myListAddedAt.values.maxOrNull() ?: 0L) + 1L)
            current.add(0, item)
        }
        _myList.value = current
        write("my_list", current, myListAddedAt)
        _mutations.tryEmit(LibraryMutation.MyListChanged(item, added))
    }

    fun isInMyList(item: Media): Boolean = _myList.value.any { it.key == item.key }

    fun toggleLike(item: Media) {
        val current = _likes.value.toMutableList()
        val index = current.indexOfFirst { it.key == item.key }
        val added = index < 0
        if (index >= 0) {
            current.removeAt(index)
            likesAddedAt.remove(item.key)
        } else {
            likesAddedAt[item.key] = maxOf(System.currentTimeMillis(), (likesAddedAt.values.maxOrNull() ?: 0L) + 1L)
            current.add(0, item)
        }
        _likes.value = current
        write("liked_titles", current, likesAddedAt)
        _mutations.tryEmit(LibraryMutation.FavoriteChanged(item, added))
    }

    fun isLiked(item: Media): Boolean = _likes.value.any { it.key == item.key }

    fun markPlayed(item: Media) {
        val entry = RecentMediaEntry(item, System.currentTimeMillis())
        val updated = listOf(entry) + _recentEntries.value.filterNot { it.media.key == item.key }
        applyRecent(updated.take(AccountMergePolicy.MAX_RECENT))
        _mutations.tryEmit(LibraryMutation.RecentPlayed(entry))
    }

    fun removeRecent(item: Media) {
        applyRecent(_recentEntries.value.filterNot { it.media.key == item.key })
        _mutations.tryEmit(LibraryMutation.RecentRemoved(item.key))
    }

    fun clearRecent() {
        val keys=_recentEntries.value.map { it.media.key }.toSet()
        applyRecent(emptyList())
        _mutations.tryEmit(LibraryMutation.RecentCleared(keys))
    }

    fun refreshMetadata(item: Media) {
        val updatedList = _myList.value.map { saved ->
            if (saved.key == item.key) item else saved
        }
        if (updatedList != _myList.value) {
            _myList.value = updatedList
            write("my_list", updatedList, myListAddedAt)
            _mutations.tryEmit(LibraryMutation.MyListChanged(item, added = true, metadataOnly=true))
        }

        val updatedRecent = _recentEntries.value.map { played ->
            if (played.media.key == item.key) played.copy(media = item) else played
        }
        if (updatedRecent != _recentEntries.value) {
            applyRecent(updatedRecent)
            updatedRecent.firstOrNull { played -> played.media.key == item.key }
                ?.let { played -> _mutations.tryEmit(LibraryMutation.RecentPlayed(played, metadataOnly = true)) }
        }

        val updatedLikes = _likes.value.map { liked ->
            if (liked.key == item.key) item else liked
        }
        if (updatedLikes != _likes.value) {
            _likes.value = updatedLikes
            write("liked_titles", updatedLikes, likesAddedAt)
            _mutations.tryEmit(LibraryMutation.FavoriteChanged(item, added = true, metadataOnly=true))
        }
    }

    fun snapshot(): LibrarySnapshot = LibrarySnapshot(
        myList = _myList.value,
        favorites = _likes.value,
        recent = _recentEntries.value,
    )

    /** Applies a cloud/account-scope snapshot without emitting local sync mutations. */
    fun applySyncedSnapshot(snapshot: LibrarySnapshot) {
        val myList = snapshot.myList.distinctBy(Media::key)
        val favorites = snapshot.favorites.distinctBy(Media::key)
        if (_myList.value != myList) {
            _myList.value = myList
            val base = System.currentTimeMillis()
            myListAddedAt.clear()
            myList.forEachIndexed { index, media -> myListAddedAt[media.key] = (base - index).coerceAtLeast(1L) }
            write("my_list", myList, myListAddedAt)
        }
        if (_likes.value != favorites) {
            _likes.value = favorites
            val base = System.currentTimeMillis()
            likesAddedAt.clear()
            favorites.forEachIndexed { index, media -> likesAddedAt[media.key] = (base - index).coerceAtLeast(1L) }
            write("liked_titles", favorites, likesAddedAt)
        }
        applyRecent(
            snapshot.recent
                .distinctBy { it.media.key }
                .sortedByDescending(RecentMediaEntry::lastPlayedAtMillis)
                .take(AccountMergePolicy.MAX_RECENT),
        )
    }

    private fun read(key: String, addedMap: MutableMap<String, Long>): List<Media> = runCatching {
        val array = JSONArray(preferences.getString(key, "[]"))
        val baseKey = "${key}_added_migration_base"
        val migrationBase = preferences.getLong(baseKey, System.currentTimeMillis()).also { base ->
            if (!preferences.contains(baseKey)) {
                preferences.edit { putLong(baseKey, base) }
            }
        }
        addedMap.clear()
        val entries = (0 until array.length()).mapNotNull { index ->
            val json = array.optJSONObject(index) ?: return@mapNotNull null
            runCatching {
                val media = Media.fromJson(json)
                val ts = json.optLong(ADDED_AT_KEY).takeIf { it > 0L } ?: (migrationBase - index)
                Triple(media, ts, index)
            }.getOrNull()
        }.sortedWith(compareByDescending<Triple<Media, Long, Int>> { it.second }.thenBy { it.third })
        entries.forEach { (media, ts, _) -> addedMap.putIfAbsent(media.key, ts) }
        entries.map { it.first }.distinctBy(Media::key)
    }.getOrDefault(emptyList())

    private fun write(key: String, items: List<Media>, addedMap: Map<String, Long>) {
        val array = JSONArray()
        items.forEach { item ->
            val json = item.toJson()
            val ts = addedMap[item.key]
            if (ts != null && ts > 0L) json.put(ADDED_AT_KEY, ts)
            array.put(json)
        }
        preferences.edit {
            putString(key, array.toString())
        }
    }

    private fun readRecent(): List<RecentMediaEntry> = runCatching {
        val array = JSONArray(preferences.getString("recently_played", "[]"))
        val migrationBase = preferences.getLong(
            "recent_timestamp_migration_base",
            System.currentTimeMillis(),
        ).also { base ->
            if (!preferences.contains("recent_timestamp_migration_base")) {
                preferences.edit { putLong("recent_timestamp_migration_base", base) }
            }
        }
        (0 until array.length()).mapNotNull { index ->
            val json = array.optJSONObject(index) ?: return@mapNotNull null
            runCatching {
                RecentMediaEntry(
                    media = Media.fromJson(json),
                    lastPlayedAtMillis = json.optLong(RECENT_TIMESTAMP_KEY)
                        .takeIf { it > 0L }
                        ?: (migrationBase - index),
                )
            }.getOrNull()
        }.take(AccountMergePolicy.MAX_RECENT)
    }.getOrDefault(emptyList())

    private fun applyRecent(entries: List<RecentMediaEntry>) {
        if (_recentEntries.value == entries) return
        _recentEntries.value = entries
        _recent.value = entries.map(RecentMediaEntry::media)
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                entry.media.toJson().put(RECENT_TIMESTAMP_KEY, entry.lastPlayedAtMillis),
            )
        }
        preferences.edit { putString("recently_played", array.toString()) }
    }

    private companion object {
        const val RECENT_TIMESTAMP_KEY = "_lastPlayedAtMillis"
        const val ADDED_AT_KEY = "_addedAtMillis"
    }
}
