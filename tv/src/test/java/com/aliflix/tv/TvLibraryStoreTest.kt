package com.aliflix.tv

import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvLibraryStore
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tvlink.TvLibraryEntry
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TvLibraryStoreTest {
    @Test fun applySyncSortsRecentNewestFirstEnrichesArtworkAndMergesProgress() {
        val temp = File.createTempFile("tv-lib-test-", ".json")
        temp.deleteOnExit()
        val store = TvLibraryStore(temp)
        store.applySync(
            TvSyncPayload(
                myList = listOf(TvLibraryEntry(550, "movie", "Fight Club", posterPath = "/fc.jpg", backdropPath = "/fc_b.jpg")),
                favorites = listOf(TvLibraryEntry(155, "movie", "The Dark Knight", posterPath = "/dk.jpg")),
                recent = listOf(
                    TvLibraryEntry(550, "movie", "Fight Club", lastPlayedAt = 1_000L),
                    TvLibraryEntry(1399, "tv", "Game of Thrones", posterPath = "/got.jpg", lastPlayedAt = 5_000L),
                ),
                progress = listOf(
                    TvProgressEntry("tv:1399:s2:e3", 120_000L, 3_600_000L, updatedAt = 5_000L, season = 2, episode = 3),
                ),
                preferences = TvSyncedPreferences(subtitleLanguage = "de", updatedAt = 2_000L),
                syncedAt = 5_000L,
            ),
        )
        val state = store.state.value
        assertEquals(listOf("tv:1399", "movie:550"), state.recent.map(TvMedia::key))
        assertEquals("/fc.jpg", state.recent.last().posterPath)
        assertEquals("/fc_b.jpg", state.recent.last().backdropPath)
        assertEquals("de", state.preferences.subtitleLanguage)

        // Older phone progress must not overwrite newer TV progress.
        store.applySync(
            TvSyncPayload(
                myList = listOf(TvLibraryEntry(550, "movie", "Fight Club")),
                recent = listOf(TvLibraryEntry(550, "movie", "Fight Club", lastPlayedAt = 9_000L)),
                progress = listOf(
                    TvProgressEntry("tv:1399:s2:e3", 10_000L, 3_600_000L, updatedAt = 1_000L, season = 2, episode = 3),
                ),
                preferences = TvSyncedPreferences(subtitleLanguage = "fr", updatedAt = 500L),
                syncedAt = 9_000L,
            ),
        )
        val after = store.state.value
        assertEquals(listOf("movie:550", "tv:1399"), after.recent.map(TvMedia::key))
        assertEquals(120_000L, after.progress["tv:1399:s2:e3"]?.positionMs)
        assertEquals("de", after.preferences.subtitleLanguage)
        assertEquals("/fc.jpg", after.myList.single().posterPath)

        // clearHistory removes recent & progress while keeping myList & favorites.
        store.clearHistory()
        assertTrue(store.state.value.recent.isEmpty())
        assertTrue(store.state.value.progress.isEmpty())
        assertEquals(1, store.state.value.myList.size)
        temp.delete()
    }
}
