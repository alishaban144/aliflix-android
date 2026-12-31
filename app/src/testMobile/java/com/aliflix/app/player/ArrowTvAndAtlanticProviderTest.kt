package com.aliflix.app.player

import com.aliflix.app.data.RamoflixConfig
import com.aliflix.app.downloads.downloadProviderOrder
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.model.mobileGeneralPlaybackProviders
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrowTvAndAtlanticProviderTest {
    @After
    fun tearDown() {
        NetworkPlaybackProfile.forcedTier = null
        NetworkPlaybackProfile.resetObservations()
        ProviderHealthTracker.clearAll()
    }

    @Test
    fun arrowTvAndAtlanticBuildMovieAndEpisodeUrlsAndConfigureEmbeds() {
        val movie = Media(id = 550, type = MediaType.MOVIE, title = "Fight Club")
        val series = Media(id = 1396, type = MediaType.TV, title = "Breaking Bad")

        val arrowMovie = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.ARROWTV))
        val arrowTv = PlaybackSelection(series, seasonNumber = 2, episodeNumber = 3, source = PlaybackSource(MobilePlaybackProvider.ARROWTV))
        val arrowDefaultTv = PlaybackSelection(series, source = PlaybackSource(MobilePlaybackProvider.ARROWTV))

        assertEquals("https://arrowtv.net/watch/movie/550", arrowMovie.entryUrl)
        assertEquals("https://arrowtv.net/watch/tv/1396?season=2&episode=3", arrowTv.entryUrl)
        assertEquals("https://arrowtv.net/watch/tv/1396?season=1&episode=1", arrowDefaultTv.entryUrl)

        val arrowEmbeds = preferredNativeEmbeds(arrowTv)
        assertEquals(listOf("Cinezo", "VidRift", "VidCine", "VidLink", "Direct"), arrowEmbeds.map { it.first })
        assertEquals("https://player.cinezo.live/embed/tv/1396/2/3", arrowEmbeds[0].second)
        assertEquals("https://embed.vidrift.net/embed/tv/1396/2/3", arrowEmbeds[1].second)
        assertEquals("https://player.vidcine.net/embed/tv/1396/2/3", arrowEmbeds[2].second)
        assertEquals("https://vidlink.pro/tv/1396/2/3", arrowEmbeds[3].second)
        assertEquals(arrowTv.entryUrl, arrowEmbeds[4].second)

        val atlanticMovie = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC))
        val atlanticTv = PlaybackSelection(series, seasonNumber = 2, episodeNumber = 3, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC))
        val atlanticDefaultTv = PlaybackSelection(series, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC))

        assertEquals("https://atlantic.bz/embed/movie/550", atlanticMovie.entryUrl)
        assertEquals("https://atlantic.bz/embed/tv/1396/2/3", atlanticTv.entryUrl)
        assertEquals("https://atlantic.bz/embed/tv/1396/1/1", atlanticDefaultTv.entryUrl)
        assertTrue(preferredNativeEmbeds(atlanticMovie).isEmpty())
    }

    @Test
    fun atlanticUsesSingleRouteAndBothJoinFallbacksAndDownloads() {
        assertTrue(MobilePlaybackProvider.ATLANTIC in SINGLE_ROUTE_PROVIDERS)
        assertFalse(MobilePlaybackProvider.ARROWTV in SINGLE_ROUTE_PROVIDERS)

        val providers = mobileGeneralPlaybackProviders()
        assertTrue(MobilePlaybackProvider.ARROWTV in providers)
        assertTrue(MobilePlaybackProvider.ATLANTIC in providers)

        val movie = Media(id = 550, type = MediaType.MOVIE, title = "Fight Club")
        val selection = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        val fallbacks = playbackSourceFallbacks(selection, PlaybackPreferences()).map { it.source.identity }
        assertTrue(MobilePlaybackProvider.ARROWTV in fallbacks)
        assertTrue(MobilePlaybackProvider.ATLANTIC in fallbacks)

        val downloads = downloadProviderOrder(selection)
        assertTrue(MobilePlaybackProvider.ARROWTV in downloads)
        assertTrue(MobilePlaybackProvider.ATLANTIC in downloads)
    }

    @Test
    fun detectsLegacyRamoflixUrlWithoutFlaggingCurrentOrigin() {
        assertTrue(RamoflixConfig.isLegacyRamoflixUrl("https://ramoflix.net/"))
        assertTrue(RamoflixConfig.isLegacyRamoflixUrl("http://www.ramoflix.net"))
        assertFalse(RamoflixConfig.isLegacyRamoflixUrl("https://ramoflix.org/"))
        assertFalse(RamoflixConfig.isLegacyRamoflixUrl(""))
        assertFalse(RamoflixConfig.isLegacyRamoflixUrl(null))
    }
}
