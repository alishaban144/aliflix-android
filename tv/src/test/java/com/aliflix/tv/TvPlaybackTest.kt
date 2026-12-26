package com.aliflix.tv

import com.aliflix.tv.data.*
import com.aliflix.tv.playback.isVideoPlaylist
import com.aliflix.tv.playback.tvRoutes
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TvPlaybackTest {
    @Test fun everySeriesRouteRetainsIdentityAndEpisode() {
        val routes = tvRoutes(TvMedia(1396, TvMediaType.TV, "Breaking Bad"), 2, 3)
        assertTrue(routes.size >= 12)
        assertEquals(routes.size, routes.distinctBy { it.embedUrl }.size)
        for (candidate in routes) {
            val url = candidate.embedUrl
            assertTrue(url, "tv/1396/2/3" in url || ("tv/1396" in url && "season=2&episode=3" in url))
        }
        assertTrue(routes.any { it.embedUrl == "https://www.movy.sx/tv/1396/2/3?play=true" })
        assertTrue(tvRoutes(TvMedia(550, TvMediaType.MOVIE, "Fight Club"), 0, 0).all { "/movie/550" in it.embedUrl })
    }

    @Test fun rejectsCaptionsPreviewsAndNonMedia() {
        for (path in listOf("storyboard.m3u8", "iframe.m3u8", "audio_only.m3u8", "subtitles/en.m3u8", "index.js?x=.m3u8")) {
            assertFalse(isVideoPlaylist("https://cdn.test/$path"))
        }
        assertTrue(isVideoPlaylist("https://cdn.test/film.m3u8?time=1"))
        assertTrue(isVideoPlaylist("https://cdn.test/master"))
        assertFalse(isVideoPlaylist("file:///video.m3u8"))
        assertEquals("", TvCatalogClient.toWebVtt("<html>error</html>"))
        assertThrows(IOException::class.java) { ByteArray(9).inputStream().readLimited(8) }
    }

    @Test fun newestProgressSurvivesWireLimitAndResumeMatchesUi() {
        val latest = TvProgressEntry("movie:550", 20_000, 120_000, 2000)
        val history = (1..300).map { latest.copy(key = "movie:$it", updatedAt = it.toLong()) }
        val payload = TvSyncPayload.parse(TvSyncPayload(progress = history + latest).json())
        assertEquals(300, payload.progress.size)
        assertEquals(latest, payload.progress.first())
        assertTrue(latest.canResume())
        assertFalse(latest.copy(positionMs = 108_000).canResume())
        assertFalse(latest.copy(positionMs = 1_000).canResume())
    }
}
