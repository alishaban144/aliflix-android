package com.aliflix.app.player

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class IndianPlaybackCatalogueTest {
    @Test fun matchesExactTitleTypeAndYear() {
        val search = Jsoup.parse("""
            <div class="item-film"><div class="film-name"><a href="/movie/the-family-man-1/">The Family Man</a></div><div class="film-info"><span class="item">2019</span></div></div>
            <div class="item-film"><div class="film-name"><a href="/series/the-family-man-2/">The Family Man</a></div><div class="film-info"><span class="item">2019</span></div></div>
            <div class="item-film"><div class="film-name"><a href="/series/the-family-man-3/">The Family Man</a></div><div class="film-info"><span class="item">2025</span></div></div>
        """.trimIndent())
        val title = Media(1, MediaType.TV, "The Family Man", year = "2019")
        assertEquals("https://cinego.ws/series/the-family-man-2/", IndianPlaybackCatalogue.findTitle(search, "https://cinego.ws", title, false))
        assertNull(IndianPlaybackCatalogue.findTitle(search, "https://cinego.ws", title.copy(year = "2000"), false))

        // Duplicate entries for the same title+year must pick the first valid match instead of returning null.
        val dup = Jsoup.parse("""
            <div class="flw-item"><div class="film-name"><a href="/movie/raise-your-voice-a">Raise Your Voice</a></div><span class="fdi-item">2004</span></div>
            <div class="flw-item"><div class="film-name"><a href="/movie/raise-your-voice-b">Raise Your Voice</a></div><span class="fdi-item">2004</span></div>
        """.trimIndent())
        assertEquals(
            "https://himovies.bz/movie/raise-your-voice-a",
            IndianPlaybackCatalogue.findTitle(dup, "https://himovies.bz", Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004"), true),
        )
    }

    @Test fun prioritizesAkCloudUpCloudThenMegaCloudAndSelectsExactEpisodeNumber() {
        val servers = Jsoup.parse("""
            <a class="link-item" data-id="first">UpCloud</a>
            <a class="link-item" data-id="backup">AKCloud</a>
            <a class="link-item" data-id="best">MegaCloud</a>
            <a class="eps-item" data-id="episode10" title="Eps 10: Finale"></a>
            <a class="eps-item" data-id="episode1" title="Eps 1: Pilot"></a>
        """.trimIndent())
        val links = IndianPlaybackCatalogue.parseHiMoviesServers(servers, "https://himovies.bz", "https://himovies.bz/movie/test")
        assertEquals(listOf("AKCloud", "UpCloud", "MegaCloud"), links.map { it.server })
        assertEquals("episode1", IndianPlaybackCatalogue.hiMoviesNumberedId(servers, ".eps-item", "Eps", 1))
        assertNull(IndianPlaybackCatalogue.hiMoviesNumberedId(servers, ".eps-item", "Eps", 2))
    }

    @Test fun defaultsIndianMoviesAndEnglishLanguageIndianSeriesToSpecialistSources() {
        val preferences = PlaybackPreferences()
        val titles = listOf(Media(1, MediaType.MOVIE, "Rana Vikrama", originalLanguage = "kn"),
            Media(2, MediaType.TV, "An Indian series", originalLanguage = "en", originCountries = listOf("IN")))
        for (media in titles) {
            val selection = PlaybackSelection(media, source = preferences.sourceFor(media))
            assertEquals(listOf(MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO),
                initialPlaybackRace(playbackSourceFallbacks(selection, preferences)).take(2).map { it.source.identity })
        }
    }

    @Test fun checksIndianFilmRuntimeAgainstPreviewsAndMismatchedMovies() {
        val movie = Media(691633, MediaType.MOVIE, "Rana Vikrama", originalLanguage = "kn", runtime = "147 min")
        val selection = PlaybackSelection(movie, source = PlaybackPreferences().sourceFor(movie))
        val expected = nativeDurationRange(selection)
        assertThrows(IllegalStateException::class.java) { verifyNativeDuration(5_042L, expected) }
        assertThrows(IllegalStateException::class.java) { verifyNativeDuration(10_261_875L, expected) }
        verifyNativeDuration(141 * 60_000L, expected)
    }

    @Test fun stalledCatalogueDoesNotDelayNativeAlternatives() = runTest {
        val preferences = PlaybackPreferences()
        val media = Media(691633, MediaType.MOVIE, "Rana Vikrama", originalLanguage = "kn")
        val selection = PlaybackSelection(media, source = preferences.sourceFor(media))
        val candidates = initialPlaybackRace(playbackSourceFallbacks(selection, preferences))
        assertEquals(listOf(MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO, MobilePlaybackProvider.PUNKFLIX),
            candidates.take(3).map { it.source.identity })
        val winner = withTimeout(500) {
            racePlaybackSources(candidates) { candidate ->
                if (candidate.source.identity == MobilePlaybackProvider.PUNKFLIX) candidate else awaitCancellation()
            }
        }
        assertEquals(media, winner.media)
        assertEquals(MobilePlaybackProvider.PUNKFLIX, winner.source.identity)
    }

    @Test fun cinegoPrioritizesVidfastThenVixSrcBeforeVidsrcShAndRejectsUnapprovedEmbeds() {
        val doc = Jsoup.parse(
            """<div class="sv-item" data-id="https://megacloudx.net/e/456" data-srv="MegaCloud"></div>
               <div class="sv-item" data-id="https://vidsrc.sh/embed/movie/123" data-srv="Vidsrc"></div>
               <div class="sv-item" data-id="https://vixsrc.to/movie/123" data-srv="VixSrc"></div>
               <div class="sv-item" data-id="https://vidfast.pro/movie/123" data-srv="VidFast"></div>
               <div class="sv-item" data-id="https://untrusted.example/e/789" data-srv="Bad"></div>""",
            "https://cinego.ws/movie/test/",
        )
        val links = IndianPlaybackCatalogue.parseCinegoServers(doc)
        assertEquals(
            listOf(
                "https://vidfast.vc/movie/123?autoPlay=true",
                "https://vixsrc.to/movie/123",
                "https://vidsrc.sh/embed/movie/123",
                "https://megacloudx.net/e/456",
            ),
            links.map { it.url },
        )

        val englishMovie = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"), source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        val fallbacks = playbackSourceFallbacks(englishMovie, PlaybackPreferences()).map { it.source.identity }
        assertTrue(MobilePlaybackProvider.HIMOVIES in fallbacks)
        assertTrue(MobilePlaybackProvider.CINEGO in fallbacks)
    }

    @Test fun matchesFestivalPremiereMovieWithinTwoYearsWhenRuntimeMatchesAndRejectsAmbiguousOrWrongCards() {
        val theFall = Media(14784, MediaType.MOVIE, "The Fall", year = "2006", runtime = "117 min")

        // Matches 2008 theatrical release with matching 117m runtime under maxYearDelta = 2.
        val valid = Jsoup.parse("""
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-Ln3pHmeVY7w">The Fall</a></div>
              <span class="fdi-item">2008</span>
              <span class="fdi-item fdi-duration">117m</span>
            </div>
        """.trimIndent())
        assertNull(IndianPlaybackCatalogue.findTitle(valid, "https://himovies.bz", theFall, hiMovies = true))
        assertEquals(
            "https://himovies.bz/movie/the-fall-Ln3pHmeVY7w",
            IndianPlaybackCatalogue.findTitle(valid, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2),
        )

        // Rejects mismatched runtime (90m vs 117 min).
        val wrongRuntime = Jsoup.parse("""
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-wrong">The Fall</a></div>
              <span class="fdi-item">2008</span>
              <span class="fdi-item fdi-duration">90m</span>
            </div>
        """.trimIndent())
        assertNull(IndianPlaybackCatalogue.findTitle(wrongRuntime, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2))

        // Rejects > 2 year delta (2011).
        val tooFar = Jsoup.parse("""
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-far">The Fall</a></div>
              <span class="fdi-item">2011</span>
              <span class="fdi-item fdi-duration">117m</span>
            </div>
        """.trimIndent())
        assertNull(IndianPlaybackCatalogue.findTitle(tooFar, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2))

        // Rejects uncorroborated 2-year offset with no duration on card.
        val noDuration = Jsoup.parse("""
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-nodur">The Fall</a></div>
              <span class="fdi-item">2008</span>
            </div>
        """.trimIndent())
        assertNull(IndianPlaybackCatalogue.findTitle(noDuration, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2))

        // Rejects ambiguous multiple near-year cards.
        val ambiguous = Jsoup.parse("""
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-a">The Fall</a></div>
              <span class="fdi-item">2007</span>
              <span class="fdi-item fdi-duration">117m</span>
            </div>
            <div class="flw-item">
              <div class="film-name"><a href="/movie/the-fall-b">The Fall</a></div>
              <span class="fdi-item">2008</span>
              <span class="fdi-item fdi-duration">117m</span>
            </div>
        """.trimIndent())
        assertNull(IndianPlaybackCatalogue.findTitle(ambiguous, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2))
    }
}
