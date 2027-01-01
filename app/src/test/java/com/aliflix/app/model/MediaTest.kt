package com.aliflix.app.model

import com.aliflix.app.data.RamoflixConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTest {
    @Test
    fun ramoflixBuildsTitleSearchEntryUrl() {
        val item = Media(id = 27205, type = MediaType.MOVIE, title = "Inception")

        assertEquals(
            "https://ramoflix.org/?s=Inception",
            PlaybackSelection(item).entryUrl,
        )
    }

    @Test
    fun moviepireBuildsOfficialMovieAndTvWatchUrl() {
        val movie = Media(id = 1275779, type = MediaType.MOVIE, title = "Disclosure Day")
        val movieSelection = PlaybackSelection(
            media = movie,
            source = PlaybackSource.moviepire(),
        )

        val tv = Media(id = 66732, type = MediaType.TV, title = "Stranger Things")
        val tvSelection = PlaybackSelection(
            media = tv,
            seasonNumber = 2,
            episodeNumber = 3,
            source = PlaybackSource.moviepire(),
        )

        assertEquals(
            "https://moviepire.ru/watch/1275779",
            movieSelection.entryUrl,
        )
        assertEquals(
            "https://moviepire.ru/watch/66732?s=2&e=3",
            tvSelection.entryUrl,
        )

        val nativeTvSelection = tvSelection.copy(source = PlaybackSource.moviepire())
        assertEquals(tvSelection.entryUrl, nativeTvSelection.entryUrl)
        assertEquals(2, nativeTvSelection.seasonNumber)
        assertEquals(3, nativeTvSelection.episodeNumber)
    }

    @Test
    fun playbackSelectionKeysAreDistinctAcrossProviders() {
        val item = Media(id = 27205, type = MediaType.MOVIE, title = "Inception")
        val ramoflix = PlaybackSelection(
            media = item,
            source = PlaybackSource.ramoflix(),
        )
        val moviepire = PlaybackSelection(
            media = item,
            source = PlaybackSource.moviepire(),
        )

        assertNotEquals(ramoflix.key, moviepire.key)
        assertEquals("movie:27205:via:ramoflix@ramoflix.org", ramoflix.key)
        assertEquals("movie:27205:via:moviepire@moviepire.ru", moviepire.key)
    }

    @Test
    fun playbackSelectionKeyIncludesCustomRamoflixHost() {
        val item = Media(id = 66732, type = MediaType.TV, title = "Stranger Things")
        val selection = PlaybackSelection(
            media = item,
            seasonNumber = 2,
            episodeNumber = 3,
            source = PlaybackSource.ramoflix(
                RamoflixConfig("https://ramo-mirror.example/"),
            ),
        )

        assertEquals(
            "https://ramo-mirror.example/?s=Stranger+Things",
            selection.entryUrl,
        )
        assertEquals(
            "tv:66732:s2:e3:via:ramoflix@ramo-mirror.example",
            selection.key,
        )
    }

    @Test
    fun customMoviepireDomainBuildsMirrorWatchUrl() {
        val item = Media(id = 66732, type = MediaType.TV, title = "Stranger Things")
        val preferences = PlaybackPreferences(
            generalProvider = PlaybackProviderId.MOVIEPIRE,
            moviepireBaseUrl = "https://moviepire-mirror.example/",
        )
        val selection = PlaybackSelection(
            media = item,
            seasonNumber = 2,
            episodeNumber = 3,
            source = preferences.sourceFor(item, PlaybackProviderId.MOVIEPIRE),
        )

        assertEquals(
            "https://moviepire-mirror.example/watch/66732?s=2&e=3",
            selection.entryUrl,
        )
        assertEquals(
            "tv:66732:s2:e3:via:moviepire@moviepire-mirror.example",
            selection.key,
        )
    }

    @Test
    fun savedMoviepireChoiceIsUsedForPlayback() {
        val item = Media(id = 27205, type = MediaType.MOVIE, title = "Inception")
        val preferences = PlaybackPreferences(
            generalProvider = PlaybackProviderId.MOVIEPIRE,
        )

        assertEquals(
            PlaybackProviderId.MOVIEPIRE,
            preferences.sourceFor(item, PlaybackProviderId.MOVIEPIRE).provider,
        )
    }

    @Test
    fun mobilePlaybackProvidersStartWithFlixer() {
        assertEquals(
            listOf(
                MobilePlaybackProvider.FLIXER,
                MobilePlaybackProvider.VIXSRC,
                MobilePlaybackProvider.PUNKFLIX,
                MobilePlaybackProvider.SERIENSTREAM,
                PlaybackProviderId.CINEJOY,
                PlaybackProviderId.MOVIEPIRE,
                PlaybackProviderId.RAMOFLIX,
                MobilePlaybackProvider.FILMO,
                MobilePlaybackProvider.ARROWTV,
                MobilePlaybackProvider.ATLANTIC,
                MobilePlaybackProvider.MOVY,
                MobilePlaybackProvider.HIMOVIES,
                MobilePlaybackProvider.CINEGO,
            ),
            mobileGeneralPlaybackProviders(),
        )
        org.junit.Assert.assertNull(PlaybackProvider.fromStoredValue("SEVEN_MOVIES"))
        org.junit.Assert.assertNull(PlaybackProvider.fromStoredValue("7Movies"))
    }

    @Test
    fun newInstallDefaultChangesOnlyForMobile() {
        assertEquals(
            MobilePlaybackProvider.FLIXER,
            defaultGeneralPlaybackProvider(),
        )
    }

    @Test
    fun cinejoyBuildsExactTmdbMovieAndEpisodeRoutes() {
        val movie = Media(id = 550, type = MediaType.MOVIE, title = "Fight Club")
        val tv = Media(id = 1396, type = MediaType.TV, title = "Breaking Bad")

        assertEquals(
            "https://cinejoy.pk/watch/movie/550",
            PlaybackSelection(movie, source = PlaybackSource(PlaybackProviderId.CINEJOY)).entryUrl,
        )
        assertEquals(
            "https://cinejoy.pk/watch/tv/1396/2/3",
            PlaybackSelection(
                tv,
                seasonNumber = 2,
                episodeNumber = 3,
                source = PlaybackSource(PlaybackProviderId.CINEJOY),
            ).entryUrl,
        )
        // CineJoy is a mobile source; the TV surface must keep an approved default.
        assertTrue(PlaybackProviderId.CINEJOY.isAvailableFor(movie))
    }

    @Test
    fun moviepireIsTheSingleNonBetaMoviepireProvider() {
        assertEquals("Moviepire", PlaybackProviderId.MOVIEPIRE.displayName)
        assertFalse(PlaybackProviderId.MOVIEPIRE.isBeta)
        assertEquals(emptyList<PlaybackProviderId>(), PlaybackProviderId.entries.filter(PlaybackProviderId::isBeta))
    }

    @Test
    fun moviepireUsesConfiguredMoviepireBaseUrl() {
        val media = Media(id = 27205, type = MediaType.MOVIE, title = "Inception")
        val preferences = PlaybackPreferences(
            generalProvider = PlaybackProviderId.MOVIEPIRE,
            moviepireBaseUrl = "https://moviepire-mirror.example/",
        )

        assertEquals(
            "https://moviepire-mirror.example/watch/27205",
            preferences.sourceFor(media, PlaybackProviderId.MOVIEPIRE).buildEntryUrl(media),
        )
        assertEquals(PlaybackProviderId.MOVIEPIRE, PlaybackSource.moviepire().provider)
    }

    @Test
    fun legacyMoviepireNativePreferenceMigratesToMoviepire() {
        listOf("MOVIEPIRE_NATIVE", "Moviepire Native").forEach { storedValue ->
            assertEquals(
                PlaybackProviderId.MOVIEPIRE,
                PlaybackProviderId.fromStoredValue(storedValue),
            )
        }
    }

    @Test
    fun legacyBcineProviderNamesMigrateToMoviepire() {
        listOf("BCINE", "Bcine", "bcine").forEach { storedValue ->
            assertEquals(
                storedValue,
                PlaybackProviderId.MOVIEPIRE,
                PlaybackProviderId.fromStoredValue(storedValue),
            )
        }
    }

    @Test
    fun tmdbDetailFieldsSurviveSavedStateRoundTrip() {
        val item = Media(
            id = 1396,
            type = MediaType.TV,
            title = "Breaking Bad",
            posterPath = "/poster.jpg",
            backdropPath = "/backdrop.jpg",
            year = "2008",
            rating = 8.9,
            tmdbVoteCount = 15_000,
            genres = listOf("Drama", "Crime"),
            cast = listOf("Bryan Cranston"),
            status = "Ended",
            originalLanguage = "en",
            creators = listOf(
                MediaCreator(
                    tmdbId = 66633,
                    name = "Vince Gilligan",
                    profilePath = "/vince.jpg",
                ),
            ),
        )

        val restored = Media.fromJson(item.toJson())

        assertEquals(item, restored)
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", restored.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w185/vince.jpg", restored.creators.single().profileUrl)
    }

    @Test
    fun arrowTvAndAtlanticBuildExactWatchUrls() {
        val movie = Media(id = 1083381, type = MediaType.MOVIE, title = "Descendants: Wicked Wonderland")
        val tv = Media(id = 66732, type = MediaType.TV, title = "Stranger Things")

        assertEquals(
            "https://arrowtv.net/watch/movie/1083381",
            PlaybackSelection(media = movie, source = PlaybackSource(MobilePlaybackProvider.ARROWTV)).entryUrl,
        )
        assertEquals(
            "https://arrowtv.net/watch/tv/66732?season=2&episode=3",
            PlaybackSelection(media = tv, seasonNumber = 2, episodeNumber = 3, source = PlaybackSource(MobilePlaybackProvider.ARROWTV)).entryUrl,
        )
        assertEquals(
            "https://atlantic.bz/embed/movie/1083381",
            PlaybackSelection(media = movie, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC)).entryUrl,
        )
        assertEquals(
            "https://atlantic.bz/embed/tv/66732/2/3",
            PlaybackSelection(media = tv, seasonNumber = 2, episodeNumber = 3, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC)).entryUrl,
        )
    }
}
