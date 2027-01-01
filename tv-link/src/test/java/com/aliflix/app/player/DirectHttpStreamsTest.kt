package com.aliflix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectHttpStreamsTest {
    @Test
    fun videoPlaylistFilterRejectsSubtitlesAudioOnlyAndPreviews() {
        assertTrue(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/master.m3u8?token=abc"))
        assertTrue(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/hls/master"))
        assertTrue(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/stream?format=m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/subtitles/en.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/subs/ar.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/audio_only.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/video_only.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/storyboard.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("https://cdn.test/preview/index.m3u8"))
        assertFalse(PlaybackNavigationPolicy.isVideoPlaylistUrl("file:///local/video.m3u8"))
        assertTrue(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://www.movy.sc/videos/intro-mobile.mp4"))
        assertTrue(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://www.movy.sc/videos/intro.mp4"))
        assertTrue(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://cdn.plyr.io/static/blank.mp4"))
        assertTrue(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://artplayer.org/assets/sample/video.mp4"))
        assertFalse(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://cdn.test/movies/raise-your-voice-1080p.mp4"))
        assertFalse(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://cdn.test/hls/master.m3u8"))
        assertTrue(PlaybackNavigationPolicy.shouldLoadEmbedDirectly("https://atlantic.st/embed/movie/14024"))
        assertTrue(PlaybackNavigationPolicy.shouldLoadEmbedDirectly("https://www.2embed.stream/embed/movie/14024"))
        assertTrue(PlaybackNavigationPolicy.shouldLoadEmbedDirectly("https://vidsrc.sh/embed/movie/tt0361696"))
        assertFalse(PlaybackNavigationPolicy.shouldLoadEmbedDirectly("https://player.cinezo.live/embed/movie/14024"))
        assertTrue(PlaybackNavigationPolicy.omitsRefererForStreamUrl("https://bcdnt.hakunaymatata.com/resource/abc.mp4?sign=1"))
        assertTrue(PlaybackNavigationPolicy.streamRequestHeaders("https://bcdnt.hakunaymatata.com/resource/abc.mp4", "https://atlantic.bz/").isEmpty())
        assertEquals(
            mapOf("Referer" to "https://flixer.gd/watch", "Origin" to "https://flixer.gd"),
            PlaybackNavigationPolicy.streamRequestHeaders("https://cdn.example/master.m3u8", "https://flixer.gd/watch"),
        )
    }

    @Test
    fun vixSrcParserAndAudioDetectionHandleDualAndSingleAudioMasters() {
        val html = """
            <script>
              window.masterPlaylist = {
                params: { 'token': 'tok1', 'expires': '999999' },
                url: 'https://vixsrc.to/playlist/112430',
              }
              window.canPlayFHD = false
            </script>
        """.trimIndent()
        assertEquals(
            "https://vixsrc.to/playlist/112430?token=tok1&expires=999999",
            parseVixSrcMasterUrl(html),
        )

        val singleAudio = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2150000,RESOLUTION=1280x720
            https://vixsrc.to/playlist/112430?type=video&rendition=720p
        """.trimIndent()
        assertFalse(hasVixSrcAudioTracks(singleAudio))
        val (_, singleMatchesEn) = rewriteVixSrcMasterAudio(singleAudio, "en")
        assertFalse(singleMatchesEn)
        val (_, singleMatchesIt) = rewriteVixSrcMasterAudio(singleAudio, "it")
        assertTrue(singleMatchesIt)

        val dualAudio = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Italian",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="ita",URI="https://vixsrc.to/a/ita"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=NO,AUTOSELECT=NO,LANGUAGE="eng",URI="https://vixsrc.to/a/eng"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio"
            https://vixsrc.to/v/720p
        """.trimIndent()
        assertTrue(hasVixSrcAudioTracks(dualAudio))
        val (rewritten, matchesEn) = rewriteVixSrcMasterAudio(dualAudio, "en")
        assertTrue(matchesEn)
        assertTrue(rewritten.contains("NAME=\"English\",DEFAULT=YES,AUTOSELECT=YES"))
        assertTrue(rewritten.contains("NAME=\"Italian\",DEFAULT=NO"))
    }

    @Test
    fun punkflixParserAndSanitizerExtractCaptionsAndStripBrokenTracks() {
        val json = """
            {
              "stream": {"hls": "https://media.punkflix.net/s/abc/index.m3u8"},
              "audio": [{"language": "eng"}],
              "duration_ms": 6420000,
              "subtitles": [
                {"url": "https://media.punkflix.net/s/abc/en.vtt", "language": "eng", "label": "English"},
                {"url": "https://media.punkflix.net/s/abc/en_forced.vtt", "language": "eng", "label": "English Forced"}
              ]
            }
        """.trimIndent()
        val parsed = requireNotNull(parsePunkflixJson(json, "en"))
        assertTrue(parsed.matchesOriginalAudio)
        assertTrue(parsed.hasExplicitAudioMetadata)
        assertEquals(6_420_000L, parsed.durationMs)
        assertEquals(1, parsed.subtitles.size)
        assertEquals("eng", parsed.subtitles.single().rawLanguage)

        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",URI="sub.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,SUBTITLES="subs"
            v.m3u8
        """.trimIndent()
        val clean = stripPunkflixBrokenSubtitles(master)
        assertFalse(clean.contains("SUBTITLES"))

        // Non-English original with untagged "und" Punkflix audio must not claim original-audio match.
        val undJson = """{"stream":{"original":"https://cdn.example/video.mp4"},"audio":[{"language":"und"}],"duration_ms":1584000}"""
        val undDe = requireNotNull(parsePunkflixJson(undJson, "de"))
        assertFalse(undDe.matchesOriginalAudio)
        assertEquals("video/mp4", undDe.mimeType)
        val undEn = requireNotNull(parsePunkflixJson(undJson, "en"))
        assertTrue(undEn.matchesOriginalAudio)
        assertEquals("video/mp4", undEn.mimeType)
    }

    @Test
    fun vixSrcRewriterPromotesItalianOnMultiAudioAndHandlesMultipleGroups() {
        val multiGroup = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="low",NAME="English",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="eng",URI="https://vixsrc.to/a/low/en"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="low",NAME="Italian",DEFAULT=NO,AUTOSELECT=NO,LANGUAGE="ita",URI="https://vixsrc.to/a/low/it"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="high",NAME="English",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="eng",URI="https://vixsrc.to/a/high/en"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="high",NAME="Italian",DEFAULT=NO,AUTOSELECT=NO,LANGUAGE="ita",URI="https://vixsrc.to/a/high/it"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="high"
            https://vixsrc.to/v/1080p
        """.trimIndent()
        val (rewrittenIt, matchedIt) = rewriteVixSrcMasterAudio(multiGroup, "it")
        assertTrue(matchedIt)
        assertEquals(2, Regex("""NAME="Italian",DEFAULT=YES,AUTOSELECT=YES""").findAll(rewrittenIt).count())
        assertEquals(2, Regex("""NAME="English",DEFAULT=NO""").findAll(rewrittenIt).count())
    }

    @Test
    fun manifestCacheHonorsLruAndTtl() {
        var now = 0L
        val cache = InMemoryManifestCache(maxEntries = 2, maxTotalBytes = 100, ttlMs = 1_000L, nowMs = { now })
        cache.put("https://a.test/1", "https://a.test/1", ByteArray(20))
        cache.put("https://a.test/2", "https://a.test/2", ByteArray(20))
        assertNotNull(cache.get("https://a.test/1"))
        cache.put("https://a.test/3", "https://a.test/3", ByteArray(20))
        assertNotNull(cache.get("https://a.test/1"))
        assertNull(cache.get("https://a.test/2"))
        now = 1_000L
        assertNull(cache.get("https://a.test/1"))
    }

    @Test
    fun adaptiveHeaderModesDeduplicateRememberPerHostAndRejectFurniturebeastPlp() {
        PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
        try {
            val url = "https://cdn-adaptive.example/hls/master.m3u8"
            assertEquals(
                listOf(StreamHeaderMode.FULL_REFERER, StreamHeaderMode.ORIGIN_ONLY_REFERER, StreamHeaderMode.NO_REFERER),
                PlaybackNavigationPolicy.fallbackStreamHeaderModes(url, "https://player.example/watch/14024"),
            )
            // When referer is already root, ORIGIN_ONLY_REFERER yields identical headers and must be deduplicated.
            assertEquals(
                listOf(StreamHeaderMode.FULL_REFERER, StreamHeaderMode.NO_REFERER),
                PlaybackNavigationPolicy.fallbackStreamHeaderModes(url, "https://player.example/"),
            )
            PlaybackNavigationPolicy.rememberStreamHeaderMode(url, StreamHeaderMode.NO_REFERER)
            assertEquals(StreamHeaderMode.NO_REFERER, PlaybackNavigationPolicy.preferredStreamHeaderMode(url))
            assertEquals(
                listOf(StreamHeaderMode.NO_REFERER, StreamHeaderMode.FULL_REFERER, StreamHeaderMode.ORIGIN_ONLY_REFERER),
                PlaybackNavigationPolicy.fallbackStreamHeaderModes(url, "https://player.example/watch/14024"),
            )
            assertTrue(PlaybackNavigationPolicy.streamRequestHeaders(url, "https://player.example/watch/14024").isEmpty())
            assertTrue(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://cdn.furniturebeast.nl/plp/abc123/master.m3u8"))
            assertFalse(PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl("https://cdn.example.net/plp/abc123/master.m3u8"))
        } finally {
            PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
        }
    }

    @Test
    fun normalizedStreamIdentityCollapsesRotatedTokensAndProxyWrappers() {
        val a = "https://cdn.example.com/hls/movie14024/master.m3u8?sign=aaa111&t=1700000001&token=xyz"
        val b = "https://CDN.EXAMPLE.COM/hls/movie14024/master.m3u8/?token=different&expires=1700099999&_aliflix_retry=2"
        val proxied = "https://proxy.provider.net/m3u8?url=https%3A%2F%2Fcdn.example.com%2Fhls%2Fmovie14024%2Fmaster.m3u8%3Fsign%3Dzzz"
        assertEquals("cdn.example.com/hls/movie14024/master.m3u8", PlaybackNavigationPolicy.normalizedStreamIdentity(a))
        assertEquals(PlaybackNavigationPolicy.normalizedStreamIdentity(a), PlaybackNavigationPolicy.normalizedStreamIdentity(b))
        assertEquals(PlaybackNavigationPolicy.normalizedStreamIdentity(a), PlaybackNavigationPolicy.normalizedStreamIdentity(proxied))
        // Non-ephemeral content-identifying query params must remain distinct.
        val ep1 = "https://cdn.example.com/play?id=101&token=abc"
        val ep2 = "https://cdn.example.com/play?id=102&token=abc"
        assertEquals("cdn.example.com/play?id=101", PlaybackNavigationPolicy.normalizedStreamIdentity(ep1))
        assertEquals("cdn.example.com/play?id=102", PlaybackNavigationPolicy.normalizedStreamIdentity(ep2))
        assertEquals("https://vidfast.vc/movie/14024?autoPlay=true", normalizeNativeEmbedUrl("https://vidfast.pro/movie/14024"))
        assertEquals("https://vidfast.vc/movie/14024?theme=1&autoPlay=true", normalizeNativeEmbedUrl("https://vidfast.vc/movie/14024?theme=1"))
        assertEquals("https://vidfast.vc/movie/14024?autoPlay=true", normalizeNativeEmbedUrl("https://vidfast.vc/movie/14024?autoPlay=true"))
        assertEquals("https://vidsrc.sh/embed/movie/14024", normalizeNativeEmbedUrl("https://vidsrc.sh/embed/movie/14024"))
    }
}
