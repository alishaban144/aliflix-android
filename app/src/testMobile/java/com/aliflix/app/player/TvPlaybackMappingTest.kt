package com.aliflix.app.player

import org.junit.Assert.*
import com.aliflix.app.tv.tvMediaKey
import org.junit.Test

class TvPlaybackMappingTest {
    @Test fun correctedSubtitlesAndResolvedStreamAreTransferred() {
        val request = NativePlaybackRequest("https://example.test/movie.m3u8", "application/x-mpegURL",
            "https://example.test/", "test-agent", "session=fixture", "Episode", 0, true,
            subtitlesVtt = "WEBVTT\n\n", subtitleLanguage = "de", preferredVideoWidth = 1280,
            preferredVideoHeight = 720, sourceAudioLanguage = "de")
        val vtt = "WEBVTT\n\n00:00:11.350 --> 00:00:14.000\nCorrected timing\n\n"
        val settings = PlayerSettings(subtitleFontSizeSp = 36f, subtitleBackgroundOpacity = .75f,
            subtitleDelayTenths = 20, subtitleVerticalOffsetDp = -15, playbackSpeed = 1.25f,
            resizeModeZoom = true, preferredVideoQuality = PreferredVideoQuality.LOW, boostAudio = true)
        val payload = requireNotNull(request.toTvPlayback(settings, 42_000, externalVtt = vtt))
        assertEquals(vtt, payload.subtitlesVtt)
        assertEquals(42_000L, payload.positionMs)
        assertEquals("session=fixture", payload.stream.cookie)
        assertEquals("de", payload.audio?.language)
        assertEquals(1.25f, payload.speed)
        assertEquals(36f, payload.subtitleSize)
        assertTrue(payload.zoom)
        assertTrue(payload.lowQuality)
        assertTrue(payload.boostAudio)
        assertEquals(payload.tvMediaKey(), payload.copy(positionMs = 92_000, subtitlesVtt = "WEBVTT\n\n").tvMediaKey())
        assertNotEquals(payload.tvMediaKey(), payload.copy(stream = payload.stream.copy(url = "https://example.test/other.m3u8")).tvMediaKey())
        assertNull(request.copy(offlineDownloadId = "download").toTvPlayback(settings, 0))
        assertNull(request.copy(localMediaId = "local").toTvPlayback(settings, 0))
    }
}
