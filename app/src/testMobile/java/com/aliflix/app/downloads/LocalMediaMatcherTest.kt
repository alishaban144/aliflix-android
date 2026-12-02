package com.aliflix.app.downloads

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalMediaMatcherTest {
    @Test
    fun selectsExactTitleAndYearMatchAndRejectsYearMismatchOrWrongType() {
        val parsed = LocalMediaFilenameParser.parse("Blade.Runner.2049.2017.1080p.BluRay.mkv")
        val candidates = listOf(
            Media(78, MediaType.MOVIE, "Blade Runner", year = "1982", tmdbVoteCount = 14000, rating = 7.9),
            Media(335984, MediaType.MOVIE, "Blade Runner 2049", year = "2017", posterPath = "/p.jpg", tmdbVoteCount = 13000, rating = 7.6),
            Media(999, MediaType.TV, "Blade Runner 2049", year = "2017"),
        )
        val match = LocalMediaMatcher.selectBestTmdbMatch(parsed, candidates)
        assertEquals(335984, match?.id)

        // Year explicitly 1995 should reject a 2017 film.
        val wrongYear = LocalMediaFilenameParser.parse("Blade.Runner.2049.1995.1080p.mkv")
        assertNull(LocalMediaMatcher.selectBestTmdbMatch(wrongYear, candidates))

        // TV filename should never match a movie-only result.
        val tvParsed = LocalMediaFilenameParser.parse("Inception.S01E01.1080p.mkv")
        val movieOnly = listOf(Media(27205, MediaType.MOVIE, "Inception", year = "2010"))
        assertNull(LocalMediaMatcher.selectBestTmdbMatch(tvParsed, movieOnly))
    }

    @Test
    fun matchesOriginalTitleAndAllowsOneYearTolerance() {
        val parsed = LocalMediaFilenameParser.parse("La.Casa.de.Papel.2018.S01E01.1080p.mkv")
        val candidates = listOf(
            Media(
                id = 71446,
                type = MediaType.TV,
                title = "Money Heist",
                originalTitle = "La Casa de Papel",
                year = "2017",
                posterPath = "/mh.jpg",
            ),
        )
        assertEquals(71446, LocalMediaMatcher.selectBestTmdbMatch(parsed, candidates)?.id)
    }

    @Test
    fun enrichWorksOfflineWithProbeFallbackAndSkipsSearchForPersonalClips() = runTest {
        var searchCalls = 0
        val offlineMatcher = LocalMediaMatcher(
            context = null,
            searchGateway = {
                searchCalls++
                listOf(Media(27205, MediaType.MOVIE, "Inception", year = "2010"))
            },
            probeGateway = { _, _, _ ->
                ProbedVideoMetadata(durationMs = 8_880_000L, width = 1920, height = 1080, thumbnailPath = "/tmp/thumb.jpg")
            },
            isOnline = { false },
        )
        val entry = LocalVideoEntry(
            id = "abc123",
            uri = "content://media/external/video/media/9",
            displayName = "Inception.2010.1080p.mkv",
            cleanTitle = "Inception",
            mediaType = MediaType.MOVIE,
            year = "2010",
        )
        val offlineResult = offlineMatcher.enrich(entry)
        assertEquals(0, searchCalls)
        assertEquals(LocalMatchState.PENDING, offlineResult.matchState)
        assertEquals(8_880_000L, offlineResult.durationMs)
        assertEquals(1080, offlineResult.height)
        assertTrue(offlineResult.metadataProbed)

        val onlineMatcher = LocalMediaMatcher(
            context = null,
            searchGateway = {
                searchCalls++
                listOf(Media(27205, MediaType.MOVIE, "Inception", year = "2010", posterPath = "/inc.jpg"))
            },
            probeGateway = { _, _, _ ->
                ProbedVideoMetadata(durationMs = 8_880_000L, width = 1920, height = 1080, thumbnailPath = null)
            },
            isOnline = { true },
        )
        val onlineResult = onlineMatcher.enrich(entry)
        assertEquals(1, searchCalls)
        assertEquals(LocalMatchState.MATCHED, onlineResult.matchState)
        assertEquals(27205, onlineResult.matchedMedia?.id)

        // Personal camera clip must mark UNMATCHED without hitting TMDB search.
        val personal = LocalVideoEntry(
            id = "cam1",
            uri = "content://media/external/video/media/10",
            displayName = "IMG_20250412_183022.mp4",
            cleanTitle = "IMG 20250412 183022",
        )
        val personalResult = onlineMatcher.enrich(personal)
        assertEquals(1, searchCalls)
        assertEquals(LocalMatchState.UNMATCHED, personalResult.matchState)
        assertNull(personalResult.matchedMedia)
    }
}
