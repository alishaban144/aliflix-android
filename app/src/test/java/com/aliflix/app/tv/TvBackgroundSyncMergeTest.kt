package com.aliflix.app.tv

import com.aliflix.app.account.RecentMediaEntry
import com.aliflix.app.data.PlaybackProgress
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.tvlink.TvLibraryEntry
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import org.junit.Assert.*
import org.junit.Test

class TvBackgroundSyncMergeTest {
    private val fightClub = Media(
        id = 550,
        type = MediaType.MOVIE,
        title = "Fight Club",
        posterPath = "/p.jpg",
        backdropPath = "/b.jpg",
        year = "1999",
        rating = 8.4,
        genres = listOf("Drama"),
        originalLanguage = "en",
    )

    @Test fun mergesStrictlyNewerTvProgressAndPreservesNewerPhoneProgress() {
        val phoneProgress = listOf(
            PlaybackProgress("movie:550", fightClub, positionSeconds = 100.0, durationSeconds = 1000.0, updatedAtMillis = 2_000L, completed = false),
        )
        val tvOlder = listOf(TvProgressEntry("movie:550", 50_000L, 1_000_000L, updatedAt = 1_500L))
        assertNull(
            TvBackgroundSyncMerge.mergeNewerProgressFromTv(
                phoneProgress, emptyList(), emptyList(), emptyList(), tvOlder, emptyList(),
            ),
        )

        val tvNewer = listOf(
            TvProgressEntry("movie:550", 420_000L, 1_000_000L, updatedAt = 5_000L),
            TvProgressEntry("tv:1399:s1:e2", 600_000L, 3_600_000L, updatedAt = 4_000L, season = 1, episode = 2, episodeTitle = "The Kingsroad"),
        )
        val tvRecent = listOf(TvLibraryEntry(1399, "tv", "Game of Thrones", posterPath = "/got.jpg", lastPlayedAt = 4_000L))
        val merged = TvBackgroundSyncMerge.mergeNewerProgressFromTv(
            phoneProgress, emptyList(), emptyList(), emptyList(), tvNewer, tvRecent,
        )
        assertNotNull(merged)
        assertEquals(2, merged!!.size)
        assertEquals(420.0, merged.first { it.key == "movie:550" }.positionSeconds, 0.01)
        assertEquals(1, merged.first { it.key == "tv:1399:s1:e2" }.seasonNumber)
        assertEquals("The Kingsroad", merged.first { it.key == "tv:1399:s1:e2" }.episodeTitle)
    }

    @Test fun mergesNewerTvRecentAndDedupesFingerprintsAcrossSyncedAt() {
        val phoneRecent = listOf(RecentMediaEntry(fightClub, 1_000L))
        val tvRecent = listOf(
            TvLibraryEntry(550, "movie", "Fight Club", lastPlayedAt = 3_000L),
            TvLibraryEntry(155, "movie", "The Dark Knight", posterPath = "/dk.jpg", lastPlayedAt = 5_000L),
        )
        val merged = TvBackgroundSyncMerge.mergeNewerRecentFromTv(phoneRecent, tvRecent)
        assertNotNull(merged)
        assertEquals(listOf("movie:155", "movie:550"), merged!!.map { it.media.key })
        assertEquals("/p.jpg", merged.last().media.posterPath)

        val p1 = TvSyncPayload(
            recent = listOf(TvBackgroundSyncMerge.mediaToTvEntry(fightClub, 1_000L)),
            preferences = TvSyncedPreferences(subtitleLanguage = "en"),
            syncedAt = 100L,
        )
        val p2 = p1.copy(syncedAt = 999_999L)
        assertEquals(TvBackgroundSyncMerge.payloadFingerprint(p1), TvBackgroundSyncMerge.payloadFingerprint(p2))
        val p3 = p1.copy(preferences = TvSyncedPreferences(subtitleLanguage = "de"))
        assertNotEquals(TvBackgroundSyncMerge.payloadFingerprint(p1), TvBackgroundSyncMerge.payloadFingerprint(p3))
    }
}
