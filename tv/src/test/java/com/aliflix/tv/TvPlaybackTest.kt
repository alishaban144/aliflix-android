package com.aliflix.tv

import com.aliflix.app.player.applyCaptionDirectionText
import com.aliflix.app.player.SpeechWindow
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SPEECH_HZ
import com.aliflix.tv.data.*
import com.aliflix.tv.playback.*
import com.aliflix.tv.ui.SUBTITLE_OPACITIES
import com.aliflix.tv.ui.SUBTITLE_POSITIONS
import com.aliflix.tv.ui.SUBTITLE_SIZES
import com.aliflix.tv.ui.nextFloatAfterNearest
import com.aliflix.tv.ui.nextIntAfterNearest
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvStream
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class TvPlaybackTest {
    @Test fun automaticAlignmentUsesIndependentDialogueAndRejectsSilence() {
        val rng = kotlin.random.Random(93)
        var time = 0.0
        val cues = List(280) {
            time += .45 + rng.nextDouble() * 2.4
            val start = time
            time += .5 + rng.nextDouble() * 1.8
            SubtitleCue(start, time, "مرحبا بالعالم")
        }
        fun window(start: Double, shift: Double, rate: Double = 1.0): SpeechWindow =
            SpeechWindow(start, DoubleArray(20 * SPEECH_HZ) { sample ->
                val t = (start + sample.toDouble() / SPEECH_HZ - shift) / rate
                if (cues.any { t >= it.startSeconds && t < it.endSeconds }) 1.0 else 0.0
            })
        val starts = listOf(50.0, 100.0, 180.0, 240.0, 320.0, 420.0)
        val windows = starts.map { window(it, 4.2) }
        val correction = requireNotNull(TvStandaloneSubtitleSync.match(cues, windows, 900_000L))
        assertEquals(4.2, correction.offset, .20)
        assertEquals(1.0, correction.rate, .0001)
        val drift = requireNotNull(TvStandaloneSubtitleSync.match(cues, starts.map { window(it, -2.0, 25.0 / 24.0) }, 900_000L))
        assertEquals(25.0 / 24.0, drift.rate, .001)
        assertNull(TvStandaloneSubtitleSync.match(cues, listOf(SpeechWindow(0.0, DoubleArray(3000))), 900_000L))
        assertNull(TvStandaloneSubtitleSync.match(cues, listOf(SpeechWindow(20.0, window(20.0, 5.0).speech.copyOf(300))), 900_000L))
    }

    @Test fun replayIsSingleUseAndScopedToExactEpisodeQualityAndExpiry() {
        var time = 0L
        val cache = TvReplayCache { time }
        val key = TvPlaybackKey("tv:224377", 1, 2, false)
        val source = "Server" to TvStream("https://cdn.test/episode.m3u8")
        cache.remember(key, source)
        assertFalse(cache.contains(key.copy(episode = 1)))
        assertFalse(cache.contains(key.copy(lowQuality = true)))
        assertEquals(source, cache.take(key))
        assertNull(cache.take(key))
        cache.remember(key, source)
        time = 120_000L
        assertNull(cache.take(key))
    }

    @Test fun preferredLanguageAndArchiveSelectionRejectOtherEpisodesAndForcedTracks() {
        fun option(id: String, code: String, name: String, hash: Boolean = false) =
            TvSubtitleOption(id, code, code, name, name, false, id, hash)
        val expected = option("full", "ara", "Show.S01E02.srt", true)
        val choices = listOf(
            option("wrong", "AR", "Show.S01E01.srt"),
            option("forced", "ar", "Show.S01E02.forced.srt"),
            option("english", "en", "Show.S01E02.srt"),
            option("alternate", "ar", "Show.1x02.vtt"),
            expected,
        )
        assertEquals(listOf("full", "alternate"), rankSubtitles(choices, "ar-EG", 1, 2).map { it.id })
        assertEquals("ko", subtitleLanguage("kor"))
        assertEquals("en", subtitleLanguage("ENG"))
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            for (episode in 1..2) {
                zip.putNextEntry(ZipEntry("Show.S01E0$episode.srt"))
                zip.write("مرحبا $episode".toByteArray(charset("windows-1256")))
                zip.closeEntry()
            }
        }
        assertEquals("مرحبا 2", subtitleText(archive.toByteArray(), expected, 1, 2))
        assertEquals("", subtitleText(archive.toByteArray(), expected, 1, 3))
    }

    @Test fun subtitlePositionClearsControlsAndUsesTheFullScreen() {
        assertEquals(0.08f, subtitleBottomPadding(0, false), 0.0001f)
        assertTrue(subtitleBottomPadding(-30, false) < subtitleBottomPadding(0, false))
        assertTrue(subtitleBottomPadding(180, false) > .70f)
        assertTrue(subtitleBottomPadding(0, true) >= .35f)
        assertEquals(subtitleBottomPadding(180, false), subtitleBottomPadding(180, true), .001f)

        val merged = TvLibraryMerge.mergeSync(
            TvLibraryState(),
            TvSyncPayload(preferences = TvSyncedPreferences(subtitleLanguage = "en", subtitleOffset = 120, updatedAt = 5_000L)),
            nowMs = 5_000L,
        )
        assertEquals(0, merged.preferences.subtitleOffset)
    }

    @Test fun ramoflixLookupKeepsExactEpisodeAndRejectsDifferentTitles() {
        val page = Jsoup.parse("""
            <script id="episodes-js-extra">var Episodes = {"tvid":"224377","post_id":"45"};</script>
            <div id="servers">
              <button class="server" data-load-embed-host="Openvid">Cinesrc</button>
              <button class="server" data-load-embed-host="vidlink">Videasy</button>
              <button class="server" data-load-embed-host="movieclub">111movies</button>
            </div>
        """.trimIndent(), "https://ramoflix.org/show/")
        val title = TvMedia(224377, TvMediaType.TV, "Harry Potter")
        val matches = tvRamoflixEmbeds(page, title, 1, 2)
        assertEquals(listOf("Ramoflix / 111movies", "Ramoflix / Videasy", "Ramoflix / Cinesrc"), matches.map { it.label })
        assertTrue(matches.all { it.embedUrl.contains("s=1&e=2") })
        assertTrue(tvRamoflixEmbeds(page, title.copy(id = 123), 1, 2).isEmpty())
        assertTrue(tvRamoflixEmbeds(page, title.copy(type = TvMediaType.MOVIE), 1, 2).isEmpty())

        val moviePage = Jsoup.parse("""
            <script id="servers-js-extra">var Servers = {"id":"129","dead":"https://cinesrc.st/embed/movie/129","vidlink":"https://www.vidy.st/movie/129","superembed":"https://vidfast.pro/movie/129","movieclub":"https://embed.vidrift.net/embed/movie/129"};</script>
            <div id="servers">
              <button class="server" onclick="loadServer(dead)">Cinesrc</button>
              <button class="server" onclick="loadServer(vidlink)">Videasy</button>
              <button class="server" onclick="loadServer(movieclub)">111movies</button>
            </div>
        """.trimIndent(), "https://ramoflix.org/spirited-away/")
        val movieMatches = tvRamoflixEmbeds(moviePage, TvMedia(129, TvMediaType.MOVIE, "Spirited Away"), 0, 0)
        assertEquals(listOf("Ramoflix / 111movies", "Ramoflix / Videasy", "Ramoflix / VidFast"), movieMatches.map { it.label })
    }

    @Test fun multiFileZipArchivePrefersExactOrNonHiAndRejectsUntaggedSeasonPack() {
        val movieOpt = TvSubtitleOption("m1", "en", "en", "Parasite", "other.srt", false, "tok1")
        val multiMovie = ByteArrayOutputStream()
        ZipOutputStream(multiMovie).use { zip ->
            zip.putNextEntry(ZipEntry("Parasite.2019.HI.srt"))
            zip.write("hi track".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("Parasite.2019.srt"))
            zip.write("clean track".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        assertEquals("clean track", subtitleText(multiMovie.toByteArray(), movieOpt, 0, 0))
        assertEquals("hi track", subtitleText(multiMovie.toByteArray(), movieOpt.copy(fileName = "Parasite.2019.HI.srt"), 0, 0))

        val multiEpisode = ByteArrayOutputStream()
        ZipOutputStream(multiEpisode).use { zip ->
            zip.putNextEntry(ZipEntry("Show.S01E02.SDH.srt"))
            zip.write("sdh ep2".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("Show.S01E02.srt"))
            zip.write("clean ep2".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        assertEquals("clean ep2", subtitleText(multiEpisode.toByteArray(), movieOpt.copy(fileName = "ep.srt"), 1, 2))

        val untaggedPack = ByteArrayOutputStream()
        ZipOutputStream(untaggedPack).use { zip ->
            zip.putNextEntry(ZipEntry("part1.srt"))
            zip.write("one".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("part2.srt"))
            zip.write("two".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        assertEquals("", subtitleText(untaggedPack.toByteArray(), movieOpt.copy(fileName = "pack.srt"), 1, 2))
    }

    @Test fun largeOffsetSyncUsesHoldoutVerificationAndLocalSceneHandlesEdits() {
        val rng = kotlin.random.Random(127)
        var time = 0.0
        val cues = List(320) {
            time += 0.4 + rng.nextDouble() * 2.2
            val start = time
            time += 0.5 + rng.nextDouble() * 1.6
            SubtitleCue(start, time, "Dialogue line $it")
        }
        fun window(start: Double, shift: Double): SpeechWindow =
            SpeechWindow(start, DoubleArray(20 * SPEECH_HZ) { sample ->
                val t = start + sample.toDouble() / SPEECH_HZ - shift
                if (cues.any { t >= it.startSeconds && t < it.endSeconds }) 1.0 else 0.0
            })
        val starts = listOf(80.0, 140.0, 210.0, 290.0, 360.0, 440.0)
        val largeShift = requireNotNull(
            TvStandaloneSubtitleSync.match(cues, starts.map { window(it, 45.0) }, 1_200_000L, 450.0),
        )
        assertEquals(45.0, largeShift.offset, 0.25)
        assertEquals(1.0, largeShift.rate, 0.0001)

        // Commercial-break edit: first two windows shifted +2.5s, playhead windows shifted +11.5s.
        val editedWindows = listOf(
            window(80.0, 2.5),
            window(140.0, 2.5),
            window(320.0, 11.5),
            window(350.0, 11.5),
        )
        val local = requireNotNull(
            TvStandaloneSubtitleSync.match(cues, editedWindows, 1_200_000L, currentPositionSeconds = 360.0),
        )
        assertEquals(11.5, local.offset, 0.30)
    }

    @Test fun everySeriesRouteRetainsIdentityAndEpisode() {
        val routes = tvRoutes(TvMedia(1396, TvMediaType.TV, "Breaking Bad"), 2, 3)
        assertTrue(routes.size >= 12)
        assertEquals(routes.size, routes.distinctBy { it.embedUrl }.size)
        for (candidate in routes) {
            val url = candidate.embedUrl
            assertTrue(url, "tv/1396/2/3" in url || ("tv/1396" in url && "season=2&episode=3" in url))
        }
        assertTrue(routes.any { it.embedUrl == "https://www.movy.sc/tv/1396/2/3?play=true" })
        assertTrue(tvRoutes(TvMedia(550, TvMediaType.MOVIE, "Fight Club"), 0, 0).all { "/movie/550" in it.embedUrl })
    }

    @Test fun providerCycleTrackerVisitsEveryFamilyOnceAndPreventsInfiniteRefresh() {
        val tracker = TvProviderCycleTracker()
        val key = "movie:14024"
        assertEquals("CineJoy", tvProviderFamily("CineJoy / Light"))
        assertEquals("Moviepire", tvProviderFamily("Moviepire / Mist"))
        assertEquals("Flixer", tvProviderFamily("Flixer"))

        val ex1 = tracker.nextManualExcludedFamilies(key, "Punkflix")
        assertEquals(setOf("Punkflix"), ex1)
        val ex2 = tracker.nextManualExcludedFamilies(key, "CineJoy / Light")
        assertEquals(setOf("Punkflix", "CineJoy"), ex2)
        val ex3 = tracker.nextManualExcludedFamilies(key, "Moviepire / Mist")
        assertEquals(setOf("Punkflix", "CineJoy", "Moviepire"), ex3)
        assertTrue(tracker.canWrapAround(key, "Moviepire / Mist"))

        val wrapped = tracker.wrapAroundForManualSwitch(key, "Moviepire / Mist")
        assertEquals(setOf("Moviepire"), wrapped)

        // Stage-2 same-provider refresh fires at most once per label for a given title.
        assertTrue(tracker.consumeSameProviderRefresh(key, "Flixer"))
        assertFalse(tracker.consumeSameProviderRefresh(key, "Flixer"))
        // Switching title resets state automatically.
        assertTrue(tracker.consumeSameProviderRefresh("movie:550", "Flixer"))

        // Multi-tap CDN identity tracking blocks rotated duplicate URLs across switches until wrap-around.
        val idKey = "movie:999"
        tracker.markPlaying(idKey, "ArrowTV / VidRift", "https://bcdnt.hakunaymatata.com/res/a.mp4?sign=1&t=10")
        tracker.markPlaying(idKey, "Flixer", "https://cdn.flixer.test/hls/master.m3u8?token=abc")
        assertTrue(tracker.hasVisitedIdentity(idKey, "https://bcdnt.hakunaymatata.com/res/a.mp4?sign=2&t=20"))
        assertTrue(tracker.hasVisitedIdentity(idKey, "https://cdn.flixer.test/hls/master.m3u8?token=def"))
        assertFalse(tracker.hasVisitedIdentity(idKey, "https://cdn.moviepire.test/hls/master.m3u8"))
        tracker.wrapAroundForManualSwitch(idKey, "Flixer", "https://cdn.flixer.test/hls/master.m3u8?token=def")
        assertFalse(tracker.hasVisitedIdentity(idKey, "https://bcdnt.hakunaymatata.com/res/a.mp4?sign=3&t=30"))
        assertTrue(tracker.hasVisitedIdentity(idKey, "https://cdn.flixer.test/hls/master.m3u8?token=ghi"))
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

    @Test fun providerHealthTracksEwmaCooldownsAndEmbedHosts() {
        var now = 10_000L
        val store = TvProviderHealthStore(InMemoryTvHealthStorage(), nowMs = { now })
        store.recordSuccess("Filmo", elapsedMs = 800L)
        store.recordSuccess("Filmo", elapsedMs = 1_200L)
        assertEquals(940L, store.snapshot("Filmo")?.ewmaMs)
        assertFalse(store.isInCooldown("Filmo"))

        store.recordFailure("Flixer", embedUrl = "https://player.cinezo.live/embed/movie/550", titleKey = "movie:550")
        assertFalse(store.isInCooldown("Flixer"))
        assertTrue(store.isEmbedInCooldown("https://player.cinezo.live/embed/movie/550", "movie:550"))
        assertFalse(store.isEmbedInCooldown("https://player.cinezo.live/embed/movie/550", "movie:155"))

        store.recordFailure("Flixer")
        assertTrue(store.isInCooldown("Flixer"))
        assertEquals(now + 30_000L, store.snapshot("Flixer")?.cooldownUntilMs)
        now += 30_000L
        assertFalse(store.isInCooldown("Flixer"))
    }

    @Test fun directCatalogParsersMatchExpectedTitlesLinksAndVoePayload() {
        val movie = TvMedia(550, TvMediaType.MOVIE, "Fight Club", year = "1999", originalLanguage = "en")
        val filmoHtml = """
            <html><body>
              <h1>Fight Club</h1>
              <span class="ft-meta-label">1999</span>
              <div class="provider-row">
                <div class="provider-row__lang">English</div>
                <button data-provider-chip data-p="tok123"><span class="provider-chip__name">VOE</span>HD</button>
              </div>
            </body></html>
        """.trimIndent()
        val filmoDoc = Jsoup.parse(filmoHtml, "https://filmo.to/movies/fight-club")
        assertTrue(tvFilmoTitleMatches(filmoDoc, movie))
        val filmoLinks = tvFilmoLinks(filmoDoc)
        assertEquals(1, filmoLinks.size)
        assertEquals("VOE", filmoLinks.first().server)
        assertEquals("en", filmoLinks.first().language)

        val anime = TvMedia(21, TvMediaType.TV, "One Piece", year = "1999", originalLanguage = "ja", genres = listOf("Animation"))
        assertTrue(anime.isJapaneseAnimeTv())
        assertFalse(movie.isJapaneseAnimeTv())
        assertTrue(TvMedia(1, TvMediaType.MOVIE, "RRR", originalLanguage = "te").isIndianTitle())

        val aniHtml = """
            <html><body>
              <h1>One Piece</h1>
              <a href="/jahr/1999">1999</a>
              <div id="episode-links">
                <button data-provider-name="VOE" data-track-key="ja+en" data-play-url="/r?t=abc"></button>
              </div>
            </body></html>
        """.trimIndent()
        val aniDoc = Jsoup.parse(aniHtml, "https://aniworld.to/anime/one-piece/staffel-1/episode-1")
        assertTrue(tvAniWorldTitleMatches(aniDoc, anime))
        val aniLinks = tvAniWorldLinks(aniDoc)
        assertEquals(1, aniLinks.size)
        assertEquals("ja-en", aniLinks.first().language)

        // Round-trip VOE config encoding (rot13 -> junk -> b64 -> shift+3 -> reverse -> b64)
        val innerJson = JSONObject().put("source", "https://cdn.example.test/master.m3u8").toString()
        val b1 = Base64.getEncoder().encodeToString(innerJson.toByteArray(Charsets.UTF_8))
        val rev = b1.reversed()
        val shifted = buildString { for (c in rev) append((c.code + 3).toChar()) }
        val b2 = Base64.getEncoder().encodeToString(shifted.toByteArray(Charsets.UTF_8))
        val rot = buildString {
            for (c in b2) append(
                when (c) {
                    in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                    in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                    else -> c
                },
            )
        }
        val voeDoc = Jsoup.parse("""<html><script type="application/json">["$rot"]</script></html>""")
        assertEquals("https://cdn.example.test/master.m3u8", decodeTvVoeConfig(voeDoc)?.optString("source"))
    }

    @Test fun preferencesRoundTripSubtitleOffsetNearestSteppingAndRtlDirection() {
        val prefs = TvSyncedPreferences(subtitleLanguage = "ar", subtitleOpacity = 0.2f, subtitleOffset = 30)
        val parsed = TvSyncedPreferences.parse(prefs.json())
        assertEquals(30, parsed.subtitleOffset)
        assertEquals(0.5f, nextFloatAfterNearest(SUBTITLE_OPACITIES, 0.2f), 0.001f)
        assertEquals(30f, nextFloatAfterNearest(SUBTITLE_SIZES.map { it.first }, 24f), 0.001f)
        assertEquals(60, nextIntAfterNearest(SUBTITLE_POSITIONS.map { it.first }, 30))

        val legacy = TvSyncedPreferences.parse(JSONObject().put("subtitleLanguage", "en"))
        assertEquals(0, legacy.subtitleOffset)

        assertTrue(applyCaptionDirectionText("مرحبا بالعالم!").startsWith("\u202b"))
        assertEquals("Hello world", applyCaptionDirectionText("Hello world"))
    }

    @Test fun sessionCookieJarAndFilmoYearRulesAndHlsVariantExtraction() {
        val jar = TvSessionCookieJar()
        val getUrl = "https://filmo.to/movies/fight-club".toHttpUrl()
        val postUrl = "https://filmo.to/n".toHttpUrl()
        val session = Cookie.Builder()
            .name("laravel_session")
            .value("abc123")
            .domain("filmo.to")
            .path("/")
            .httpOnly()
            .build()
        jar.saveFromResponse(getUrl, listOf(session))
        val loaded = jar.loadForRequest(postUrl)
        assertEquals(1, loaded.size)
        assertEquals("laravel_session", loaded.first().name)
        assertEquals("abc123", loaded.first().value)

        val filmoDoc = Jsoup.parse(
            """<html><body><h1>Fight Club</h1><span class="ft-meta-label">1999</span></body></html>""",
            "https://filmo.to/movies/fight-club",
        )
        assertTrue(tvFilmoTitleMatches(filmoDoc, TvMedia(550, TvMediaType.MOVIE, "Fight Club", year = "1999")))
        assertFalse(tvFilmoTitleMatches(filmoDoc, TvMedia(550, TvMediaType.MOVIE, "Fight Club", year = "2024")))
        assertFalse(tvFilmoTitleMatches(filmoDoc, TvMedia(550, TvMediaType.MOVIE, "Fight Club", year = "")))
        assertTrue(tvFilmoTitleMatches(filmoDoc, TvMedia(550, TvMediaType.MOVIE, "Fight Club", year = ""), allowMissingYear = true))

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            720p/index.m3u8?token=xyz
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480
            480p/index.m3u8
        """.trimIndent()
        assertEquals(
            "https://cdn.example.test/hls/720p/index.m3u8?token=xyz",
            firstHlsVariantUrl("https://cdn.example.test/hls/master.m3u8", master),
        )
        assertNull(firstHlsVariantUrl("https://cdn.example.test/hls/master.m3u8", "#EXTM3U\n#EXT-X-ENDLIST"))
        assertEquals("https://cdn.example.test/path/video/index.m3u8",
            firstHlsVariantUrl("https://cdn.example.test/path/master.m3u8",
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200000\nvideo/index.m3u8"))

        ServerSocket(0).use { server ->
            val port = server.localPort
            val deadVariant = AtomicBoolean(true)
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            val (status, type, body) = when {
                                path.startsWith("/master.m3u8") -> Triple(
                                    "200 OK",
                                    "application/vnd.apple.mpegurl",
                                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\n/variant.m3u8\n",
                                )
                                path.startsWith("/variant.m3u8") && deadVariant.get() -> Triple(
                                    "404 Not Found",
                                    "text/html",
                                    "<html>404</html>",
                                )
                                path.startsWith("/variant.m3u8") -> Triple(
                                    "200 OK",
                                    "application/vnd.apple.mpegurl",
                                    "#EXTM3U\n#EXTINF:6.0,\nseg0.ts\n#EXT-X-ENDLIST\n",
                                )
                                else -> Triple("404 Not Found", "text/plain", "missing")
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val resp = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                            s.getOutputStream().write(bytes)
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
            val client = OkHttpClient()
            val stream = TvStream("http://127.0.0.1:$port/master.m3u8", "application/x-mpegURL")
            assertFalse(runBlocking { preProbeStreamWithClient(client, stream) })
            deadVariant.set(false)
            assertTrue(runBlocking { preProbeStreamWithClient(client, stream) })
            server.close()
            worker.join(1_000)
        }

        ServerSocket(0).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            val resp = if (path.startsWith("/n/tok")) {
                                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/e/abc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            } else {
                                val body = "<html><body><h1>VOE</h1></body></html>".toByteArray(Charsets.UTF_8)
                                "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n" +
                                    body.toString(Charsets.UTF_8)
                            }
                            s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
            val catalogs = TvDirectCatalogs(OkHttpClient())
            val doc = runBlocking { catalogs.fetchDoc("http://127.0.0.1:$port/n/tok", "http://127.0.0.1:$port/") }
            assertEquals("http://127.0.0.1:$port/e/abc", doc.location())
            server.close()
            worker.join(1_000)
        }
    }

    @Test fun punkflixParserValidatesHttpsAndMatchesOriginalAudio() {
        val enJson = """
            {"stream":{"hls":"https://media.punkflix.net/s/abc/index.m3u8?t=1&s=2"},"audio":[{"language":"eng"}]}
        """.trimIndent()
        val enHit = requireNotNull(parsePunkflixResponse(enJson, "en"))
        assertEquals("Punkflix", enHit.label)
        assertTrue(enHit.matchesOriginalAudio)
        assertEquals("https://player.vidcine.net/", enHit.stream.referer)

        val deDubHit = requireNotNull(parsePunkflixResponse(enJson, "de"))
        assertFalse(deDubHit.matchesOriginalAudio)

        val undJson = """
            {"stream":{"original":"https://media.punkflix.net/s/xyz/index.m3u8"},"audio":[{"language":"und"}]}
        """.trimIndent()
        // Untagged ("und") Punkflix feeds are accepted for English originals, while non-English originals
        // defer to explicit-language providers first before falling back in relaxed mode.
        assertFalse(requireNotNull(parsePunkflixResponse(undJson, "ko")).matchesOriginalAudio)
        assertTrue(requireNotNull(parsePunkflixResponse(undJson, "en")).matchesOriginalAudio)

        val httpJson = """
            {"stream":{"hls":"http://media.punkflix.net/s/bad/index.m3u8"}}
        """.trimIndent()
        assertNull(parsePunkflixResponse(httpJson, "en"))
    }

    @Test fun vixSrcParserAndAudioRewriterSelectOriginalLanguage() {
        val htmlFhd = """
            <script>
              window.masterPlaylist = {
                params: { 'token': 'abc123', 'expires': '999999' },
                url: 'https://vixsrc.to/playlist/320362',
              }
              window.canPlayFHD = true
            </script>
        """.trimIndent()
        assertEquals(
            "https://vixsrc.to/playlist/320362?token=abc123&expires=999999&h=1",
            parseVixSrcMasterUrl(htmlFhd),
        )
        val htmlSd = htmlFhd.replace("true", "false")
        assertEquals(
            "https://vixsrc.to/playlist/320362?token=abc123&expires=999999",
            parseVixSrcMasterUrl(htmlSd),
        )

        val darkMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Italian",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="ita",URI="https://vixsrc.to/a/ita"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="German",DEFAULT=NO,AUTOSELECT=NO,LANGUAGE="ger",URI="https://vixsrc.to/a/ger"
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480,AUDIO="audio"
            https://vixsrc.to/v/480p
        """.trimIndent()
        val (rewritten, matchesDe) = rewriteVixSrcMasterAudio(darkMaster, "de")
        assertTrue(matchesDe)
        assertTrue(rewritten.contains("NAME=\"Italian\",DEFAULT=NO"))
        assertTrue(rewritten.contains("NAME=\"German\",DEFAULT=YES,AUTOSELECT=YES"))

        val (keptIt, matchesIt) = rewriteVixSrcMasterAudio(darkMaster, "it")
        assertTrue(matchesIt)
        assertEquals(darkMaster, keptIt)

        val (_, matchesJa) = rewriteVixSrcMasterAudio(darkMaster, "ja")
        assertFalse(matchesJa)
    }

    @Test fun manifestCacheTtlEvictionAndPreProbePopulation() {
        var now = 1_000L
        val cache = TvManifestCache(maxEntries = 2, maxTotalBytes = 64, ttlMs = 5_000L, nowMs = { now })
        cache.put("https://a.test/1", "https://a.test/1-final", ByteArray(24), "application/vnd.apple.mpegurl")
        cache.put("https://a.test/2", "https://a.test/2", ByteArray(24))
        assertEquals("https://a.test/1-final", cache.get("https://a.test/1")?.finalUrl)
        // Inserting 3rd evicts LRU ("2" since "1" was just read)
        cache.put("https://a.test/3", "https://a.test/3", ByteArray(24))
        assertNotNull(cache.get("https://a.test/1"))
        assertNull(cache.get("https://a.test/2"))
        assertNotNull(cache.get("https://a.test/3"))
        now += 5_000L
        assertNull(cache.get("https://a.test/1"))

        ServerSocket(0).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                            val path = reqLine.split(' ').getOrNull(1).orEmpty()
                            val (type, body) = when (path) {
                                "/master.m3u8" -> "application/vnd.apple.mpegurl" to """
                                    #EXTM3U
                                    #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Eng",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="en",URI="/audio.m3u8"
                                    #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,AUDIO="a"
                                    /v1080.m3u8
                                    #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480,AUDIO="a"
                                    /v480.m3u8
                                """.trimIndent().toByteArray(Charsets.UTF_8)
                                "/v480.m3u8" -> "application/vnd.apple.mpegurl" to """
                                    #EXTM3U
                                    #EXT-X-KEY:METHOD=AES-128,URI="/enc.key"
                                    #EXT-X-MAP:URI="/init.mp4"
                                    #EXTINF:4.0,
                                    /seg0.ts
                                    #EXT-X-ENDLIST
                                """.trimIndent().toByteArray(Charsets.UTF_8)
                                "/audio.m3u8" -> "application/vnd.apple.mpegurl" to "#EXTM3U\n#EXTINF:4.0,\n/a0.ts\n#EXT-X-ENDLIST".toByteArray(Charsets.UTF_8)
                                "/init.mp4" -> "video/mp4" to byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
                                "/enc.key" -> "application/octet-stream" to ByteArray(16) { it.toByte() }
                                else -> "text/plain" to "missing".toByteArray(Charsets.UTF_8)
                            }
                            val status = if (body.contentEquals("missing".toByteArray(Charsets.UTF_8))) "404 Not Found" else "200 OK"
                            val hdr = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                            s.getOutputStream().write(hdr.toByteArray(Charsets.UTF_8))
                            s.getOutputStream().write(body)
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
            val probeCache = TvManifestCache()
            val stream = TvStream("http://127.0.0.1:$port/master.m3u8", "application/x-mpegURL")
            assertTrue(runBlocking { preProbeStreamWithClient(OkHttpClient(), stream, probeCache, preferLowBitrateVariant = true) })
            assertNotNull(probeCache.get("http://127.0.0.1:$port/master.m3u8"))
            assertNotNull(probeCache.get("http://127.0.0.1:$port/v480.m3u8"))
            assertNotNull(probeCache.get("http://127.0.0.1:$port/audio.m3u8"))
            assertNotNull(probeCache.get("http://127.0.0.1:$port/init.mp4"))
            assertNotNull(probeCache.get("http://127.0.0.1:$port/enc.key"))
            server.close()
            worker.join(1_000)
        }
    }

    @Test fun nativePrepBlocksStylesFontsAndTrackersButAllowsDisguisedSegments() {
        val policy = com.aliflix.app.player.PlaybackNavigationPolicy
        assertTrue(policy.isNonEssentialNativePreparationRequest("https://cdn.example.test/app.css"))
        assertTrue(policy.isNonEssentialNativePreparationRequest("https://cdn.example.test/font.woff2"))
        assertTrue(policy.isNonEssentialNativePreparationRequest("https://cloud.umami.is/script.js"))
        assertTrue(policy.isNonEssentialNativePreparationRequest("https://umommy.cyou/api/script.js"))
        assertTrue(
            policy.isNonEssentialNativePreparationRequest(
                "https://cdn.example.test/theme",
                mapOf("Sec-Fetch-Dest" to "style"),
            ),
        )
        assertFalse(
            policy.isNonEssentialNativePreparationRequest(
                "https://media.punkflix.net/s/abc/f9fabf_00001.jpg",
                mapOf("Sec-Fetch-Dest" to "empty"),
            ),
        )
        assertFalse(policy.isNonEssentialNativePreparationRequest("https://media.punkflix.net/s/abc/index.m3u8"))
    }

    @Test fun punkflixSubtitlesParseAndBrokenMasterSubtitleEntriesAreStripped() {
        val json = """
            {
              "stream": {"hls": "https://media.punkflix.net/s/abc/index.m3u8?k=1"},
              "audio": [{"language": "eng"}],
              "subtitles": [
                {"url": "https://media.punkflix.net/s/abc/en.vtt?k=1", "language": "eng", "label": "English"},
                {"url": "https://media.punkflix.net/s/abc/ar.vtt?k=1", "language": "ara", "label": "Arabic"},
                {"url": "https://media.punkflix.net/s/abc/en_forced.vtt?k=1", "language": "eng", "label": "English Forced"}
              ]
            }
        """.trimIndent()
        val hit = requireNotNull(parsePunkflixResponse(json, "en"))
        assertEquals(2, hit.subtitles.size)
        assertTrue(hit.subtitles.all { it.exactMuxed && it.hashMatched && it.source == "punkflix" })
        assertEquals(listOf("en", "ar"), hit.subtitles.map { it.languageCode })

        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="audio_eng/index.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",URI="subtitles_english/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio",SUBTITLES="subs"
            video_1080/index.m3u8
        """.trimIndent()
        val stripped = stripPunkflixBrokenSubtitles(master)
        assertFalse(stripped.contains("TYPE=SUBTITLES"))
        assertFalse(stripped.contains("SUBTITLES=\"subs\""))
        assertTrue(stripped.contains("TYPE=AUDIO"))
        assertTrue(stripped.contains("video_1080/index.m3u8"))
    }

    @Test fun toWebVttNormalizesTimestampsAndStripsSrtCoordinates() {
        val raw = """
            1
            0:01:02,5 --> 0:01:05,75 X1:10 Y1:20 X2:30 Y2:40
            Hello world

            2
            02:15,3 --> 02:18,450
            Short line
        """.trimIndent()
        val vtt = TvCatalogClient.toWebVtt(raw)
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("00:01:02.500 --> 00:01:05.750\n"))
        assertFalse(vtt.contains("X1:10"))
        assertTrue(vtt.contains("00:02:15.300 --> 00:02:18.450\n"))
    }

    @Test fun subtitleRankingInterleavesEditionsAndChecksCoverageAndScript() {
        fun opt(id: String, lang: String, rel: String, exact: Boolean = false, hi: Boolean = false) =
            TvSubtitleOption(id, lang, lang, rel, "$rel.srt", hi, "tok_$id", hashMatched = exact, exactMuxed = exact, source = "worker")
        val ranked = rankSubtitles(
            listOf(
                opt("hdtv1", "en", "Show.S01E01.HDTV.x264"),
                opt("web1", "en", "Show.S01E01.WEB-DL.DDP5.1"),
                opt("web2", "en", "Show.S01E01.WEB-DL.H264"),
                opt("bluray", "en", "Show.S01E01.BluRay.1080p"),
                opt("dvd", "en", "Show.S01E01.DVDRip.XviD"),
                opt("muxed", "en", "Show.S01E01.Muxed", exact = true),
            ),
            "en", 1, 1,
        )
        assertEquals("muxed", ranked.first().id)
        // Diverse buckets appear ahead of duplicate WEB-DL.
        val firstFour = ranked.take(4).map { subtitleEditionBucket(it) }.toSet()
        assertTrue(firstFour.size >= 3)

        val shortTrailer = buildString {
            append("WEBVTT\n\n")
            repeat(6) { i -> append("00:00:${(i * 5).toString().padStart(2, '0')}.000 --> 00:00:${(i * 5 + 3).toString().padStart(2, '0')}.000\nLine $i\n\n") }
        }
        assertFalse(subtitleCoversMedia(shortTrailer, 3_600_000L))
        assertTrue(subtitleCoversMedia(shortTrailer, 60_000L))

        val arabicVtt = "WEBVTT\n\n00:00:01.000 --> 00:00:05.000\nمرحبا بالعالم هذا اختبار حقيقي للترجمة العربية\n"
        assertTrue(subtitleLanguageIsPlausible(arabicVtt, "ar"))
        assertFalse(subtitleLanguageIsPlausible(arabicVtt, "en"))
        assertTrue(isPartialSubtitleName("English · English [Forced]"))
        assertTrue(isPartialSubtitleName("en_forced.vtt"))
        assertTrue(isHearingImpairedName("English · English [CC]"))
        assertFalse(isPartialSubtitleName("English · English [CC]"))
        // HIMYM S1E2 regression: "HDTV.ReEnc-Max" must classify as HDTV (tier 1), NEVER HBO Max ("STREAM", tier 5).
        val hdtvMax = opt("himym_hdtv", "en", "How.I.Met.Your.Mother.S01E02.720p.HDTV.ReEnc-Max-Eng")
        val amznWeb = opt("himym_amzn", "en", "How.I.Met.Your.Mother.S01E02.AMZN.WEBRip.DDP5.1")
        assertEquals("HDTV", subtitleEditionBucket(hdtvMax))
        assertEquals("AMZN", subtitleEditionBucket(amznWeb))
        assertEquals("himym_amzn", rankSubtitles(listOf(hdtvMax, amznWeb), "en", 1, 2).first().id)
        // Fantastic Beasts regression: CAM / HD-TS / TeleSync must be filtered when clean tracks exist.
        val camTs = opt("fb_ts", "en", "Fantastic.Beasts.2016.HD-TS.CLEAN.avi.mp4")
        val cleanWeb = opt("fb_web", "en", "Fantastic.Beasts.2016.WEBDL-1080p")
        assertTrue(isCamSubtitleName(camTs.releaseName))
        assertFalse(isCamSubtitleName(cleanWeb.releaseName))
        assertEquals(listOf("fb_web"), rankSubtitles(listOf(camTs, cleanWeb), "en", 0, 0).map { it.id })
    }

    @Test fun tvLocalSearchIndexPredictsFromOneCharWithoutNoise() {
        val index = TvLocalSearchIndex()
        val sample = TvMedia(617126, TvMediaType.MOVIE, "The Fantastic 4: First Steps", year = "2025", rating = 7.4)
        index.record(listOf(sample))
        assertTrue(index.suggest("f", "all").any { it.contains("Fantastic") })
        assertEquals(617126, index.search("fanta", "movie").firstOrNull()?.id)
        assertTrue(index.suggest("eben", "all").any { it.equals("Ebenezer", ignoreCase = true) })
        assertTrue(index.suggest("dun", "all").any { it.contains("Dune") })
    }

    @Test fun whisperSyncAlignsDirectSwitchesEditionAndBridgesArabicViaEnglishReference() = runBlocking {
        val dialogueLines = listOf(
            "We need to protect the vault before sunrise arrives",
            "Nobody else knows about the hidden tunnel underneath",
            "Take the blue suitcase and meet me near the harbor",
            "Doctor Vance left three encrypted drives in Berlin",
            "Remember the lighthouse signal flashes twice every minute",
            "Captain Morales ordered everyone back to the deck",
            "Silver keys open the eastern archive room quietly",
            "Wait until the freight train crosses the bridge",
        )
        fun makeTrack(shiftSec: Double, lang: String, texts: List<String> = dialogueLines): TvCaptionTrack {
            val sb = StringBuilder("WEBVTT\n\n")
            val vttLines = texts.mapIndexed { idx, line ->
                val s = 60.0 + idx * 40.0 + shiftSec
                val e = s + 4.0
                val fmt = { sec: Double ->
                    val tot = (sec * 1000.0).toLong().coerceAtLeast(0L)
                    "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT, tot / 3_600_000, (tot / 60_000) % 60, (tot / 1000) % 60, tot % 1000)
                }
                "${fmt(s)} --> ${fmt(e)}\n$line\n"
            }
            sb.append(vttLines.joinToString("\n"))
            val cues = texts.mapIndexed { idx, line ->
                val s = 60.0 + idx * 40.0 + shiftSec
                SubtitleCue(s, s + 4.0, line)
            }
            val parsed = cues.map {
                androidx.media3.extractor.text.CuesWithTiming(
                    listOf(androidx.media3.common.text.Cue.Builder().setText(it.text).build()),
                    (it.startSeconds * 1_000_000.0).toLong(),
                    ((it.endSeconds - it.startSeconds) * 1_000_000.0).toLong(),
                )
            }
            return TvCaptionTrack(com.aliflix.tvlink.TvCaptions(sb.toString(), lang, 24f, 0f, 0), parsed)
        }
        val words = TvStandaloneSubtitleSync.parseWhisperWords(
            JSONObject("""
                {"words":[
                  {"text":"We","start":0.5,"end":0.7},
                  {"text":"need","start":0.7,"end":0.9},
                  {"text":"to","start":0.9,"end":1.0},
                  {"text":"protect","start":1.0,"end":1.4},
                  {"text":"the","start":1.4,"end":1.6},
                  {"text":"vault","start":1.6,"end":2.0},
                  {"text":"before","start":2.0,"end":2.4},
                  {"text":"sunrise","start":2.4,"end":2.9}
                ]}
            """.trimIndent()),
            clipStartSec = 60.0,
            clipDurationSec = 10.0,
        )
        assertEquals(8, words.size)
        val anchors = TvAudioSyncProbe.planDialogueAnchors(makeTrack(0.0, "en").cues, 400.0, 0.0, maxAnchors = 2)
        assertTrue(anchors.isNotEmpty() && anchors.first() >= 15.0)
        val win = TvStandaloneSubtitleSync.buildWhisperWindows(
            listOf(TvStandaloneSubtitleSync.WhisperClipResult(60.0, 10.0, "en", words)),
        )
        assertEquals(1, win.size)
    }

    @Test fun crossLingualBridgeCorrectsPalArabicAndFallsBackToWorkerSearchAndPropagatesCancellation() = runBlocking {
        // Build a synthetic 23.976fps English reference episode with realistic irregular cadence
        // and a 25fps PAL Arabic target track (time scaled by 24/25 = 0.96).
        val rng = kotlin.random.Random(2026)
        var t = 18.0
        val enLines = listOf(
            "Okay where was I telling you about purple giraffe",
            "You were telling us how you met mom in detail",
            "So back in two thousand five when I lived downtown",
            "We decided to throw three separate rooftop parties",
            "Nobody else knew about the secret hallway door",
            "Take the blue jacket and meet near the harbor",
        )
        val enTimes = mutableListOf<Pair<Double, Double>>()
        for (i in 0 until 80) {
            t += 0.6 + rng.nextDouble() * 3.8
            val start = t
            t += 1.2 + rng.nextDouble() * 2.5
            enTimes += start to t
        }
        fun makeTrackFromTimes(times: List<Pair<Double, Double>>, lang: String, texts: (Int) -> String): TvCaptionTrack {
            val cues = times.mapIndexed { idx, (s, e) -> SubtitleCue(s, e, texts(idx)) }
            val parsed = cues.map {
                androidx.media3.extractor.text.CuesWithTiming(
                    listOf(androidx.media3.common.text.Cue.Builder().setText(it.text).build()),
                    (it.startSeconds * 1_000_000.0).toLong(),
                    ((it.endSeconds - it.startSeconds) * 1_000_000.0).toLong(),
                )
            }
            return TvCaptionTrack(com.aliflix.tvlink.TvCaptions("WEBVTT\n\n", lang, 24f, 0f, 0), parsed)
        }
        val refShift = 1.5
        val vocab = listOf("amber", "bridge", "candle", "desert", "engine", "forest", "garden", "harbor", "island", "jacket", "kernel", "lantern", "meadow", "needle", "orange", "pepper", "quartz", "ribbon", "silver", "tunnel", "umbrella", "velvet", "window", "yellow", "zephyr", "anchor", "bottle", "castle", "dragon", "emerald", "falcon", "glacier", "helmet", "icicle", "jungle", "kettle", "lizard", "magnet", "nectar", "orchid")
        val enTrack = makeTrackFromTimes(enTimes, "en") { idx ->
            if (idx in 2..3) enLines[idx]
            else "${vocab[idx % vocab.size]} ${vocab[(idx * 7 + 3) % vocab.size]} ${vocab[(idx * 13 + 5) % vocab.size]} ${vocab[(idx * 17 + 11) % vocab.size]} ${vocab[(idx * 19 + 2) % vocab.size]}"
        }
        val arPalScale = 24.0 / 25.0
        val arPalTrack = makeTrackFromTimes(enTimes.map { (s, e) -> (s * arPalScale) to (e * arPalScale) }, "ar") { "مرحبا بالعالم هذا اختبار عربي" }
        val arCleanTrack = makeTrackFromTimes(enTimes, "ar") { "مرحبا بالعالم هذا اختبار عربي نظيف" }

        // Build 10s of non-silent 16kHz PCM starting 0.6s before cue 2 so Whisper words have start >= 0.6s.
        val clipOrigin = enTimes[2].first + refShift - 0.6
        val speech = com.aliflix.app.player.LightweightSpeechBuffer(maxPcmFrames = 600)
        val fmt = androidx.media3.common.Format.Builder()
            .setSampleRate(16_000)
            .setChannelCount(1)
            .setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_16BIT)
            .build()
        speech.configure(fmt)
        val pcmBuf = java.nio.ByteBuffer.allocate(16_000 * 10 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16_000 * 10) {
            val s = (kotlin.math.sin(i * 0.08) * 6000.0).toInt().toShort()
            pcmBuf.putShort(s)
        }
        pcmBuf.flip()
        speech.onPcm(pcmBuf, (clipOrigin * 1_000_000.0).toLong())

        val spokenWordsJson = JSONObject().apply {
            put("language", "english")
            val arr = org.json.JSONArray()
            val toks = enLines[2].split(' ')
            val cueDur = enTimes[2].second - enTimes[2].first
            toks.forEachIndexed { idx, word ->
                val ws = 0.6 + cueDur * idx / toks.size
                val we = 0.6 + cueDur * (idx + 0.85) / toks.size
                arr.put(JSONObject().put("text", word).put("start", ws).put("end", we))
            }
            val nextGap = enTimes[3].first - enTimes[2].first
            if (0.6 + nextGap < 8.5) {
                val nextToks = enLines[3].split(' ')
                val nextDur = (enTimes[3].second - enTimes[3].first).coerceAtMost(9.2 - nextGap)
                nextToks.forEachIndexed { idx, word ->
                    val ws = 0.6 + nextGap + nextDur * idx / nextToks.size
                    val we = 0.6 + nextGap + nextDur * (idx + 0.85) / nextToks.size
                    if (we < 9.95 && we > ws) {
                        arr.put(JSONObject().put("text", word).put("start", ws).put("end", we))
                    }
                }
            }
            put("words", arr)
        }

        val payload = com.aliflix.tvlink.TvPlayback(
            stream = TvStream("https://example.test/ep.m3u8", "application/x-mpegurl"),
            title = "HIMYM S1E2",
            positionMs = 20_000L,
            originalLanguage = "en",
        )
        val arPalOpt = TvSubtitleOption("ar_pal", "ar", "Arabic", "Show.S01E02.WEBRIP-StarzPlay", "Show.S01E02.WEBRIP-StarzPlay.vtt", false, "t_ar_pal", source = "worker")
        val arCleanOpt = TvSubtitleOption("ar_web", "ar", "Arabic", "Show.S01E02.1080p.WEB-DL", "Show.S01E02.1080p.WEB-DL.vtt", false, "t_ar_web", source = "worker")
        val flixerForcedEn = TvSubtitleOption("fl_en", "en", "English", "Flixer · English Forced", "English Forced.vtt", false, "", directUrl = "https://sub.vdrk.site/en_forced.vtt", source = "flixer")
        val workerEn = TvSubtitleOption("wk_en", "en", "English", "Show.S01E02.AMZN.WEBRip", "Show.S01E02.AMZN.WEBRip.srt", false, "t_en", source = "worker")

        // 1. Only Flixer EN exists initially -> must call searchLanguage("en"), rank worker AMZN ref,
        //    and switch from 25fps PAL Arabic to clean 23.976fps Arabic!
        var searchedLang = ""
        val switchedOutcome = requireNotNull(
            TvStandaloneSubtitleSync.sync(
                context = null,
                payload = payload,
                activeTrack = arPalTrack,
                activeOptionId = arPalOpt.id,
                speech = speech,
                durationMs = 1_320_000L,
                currentPositionSeconds = enTimes[2].first + refShift,
                audioLanguage = "en",
                captionLanguage = "ar",
                allCandidates = listOf(arPalOpt, arCleanOpt, flixerForcedEn),
                downloadOption = { opt ->
                    when (opt.id) {
                        workerEn.id -> enTrack
                        arCleanOpt.id -> arCleanTrack
                        else -> null
                    }
                },
                transcribeWav = { _, _ -> spokenWordsJson },
                store = null,
                mediaKey = "tv:1100",
                season = 1,
                episode = 2,
                allowProbe = false,
                allowCached = false,
                searchLanguage = { lang ->
                    searchedLang = lang
                    listOf(workerEn)
                },
            ),
        )
        assertEquals("en", searchedLang)
        assertEquals("asr_ref_bridge_switched", switchedOutcome.mode)
        assertTrue(switchedOutcome.switched)
        assertEquals(arCleanOpt.id, switchedOutcome.optionId)
        assertEquals(refShift, switchedOutcome.correction.offset, 0.7)
        assertEquals(1.0, switchedOutcome.correction.rate, 0.001)

        // 2. When no 1.0x Arabic alternative exists, keep the PAL track with 25/24 rate correction.
        val palOutcome = requireNotNull(
            TvStandaloneSubtitleSync.sync(
                context = null,
                payload = payload,
                activeTrack = arPalTrack,
                activeOptionId = arPalOpt.id,
                speech = speech,
                durationMs = 1_320_000L,
                currentPositionSeconds = enTimes[2].first + refShift,
                audioLanguage = "en",
                captionLanguage = "ar",
                allCandidates = listOf(arPalOpt, workerEn),
                downloadOption = { opt -> if (opt.id == workerEn.id) enTrack else null },
                transcribeWav = { _, _ -> spokenWordsJson },
                store = null,
                mediaKey = "tv:1100",
                season = 1,
                episode = 2,
                allowProbe = false,
                allowCached = false,
            ),
        )
        assertEquals("asr_ref_bridge", palOutcome.mode)
        assertFalse(palOutcome.switched)
        assertEquals(25.0 / 24.0, palOutcome.correction.rate, 0.003)

        // 3. CancellationException inside downloadOption must propagate instead of being swallowed.
        var cancelled = false
        try {
            TvStandaloneSubtitleSync.sync(
                context = null,
                payload = payload,
                activeTrack = arPalTrack,
                activeOptionId = arPalOpt.id,
                speech = speech,
                durationMs = 1_320_000L,
                currentPositionSeconds = enTimes[2].first + refShift,
                audioLanguage = "en",
                captionLanguage = "ar",
                allCandidates = listOf(arPalOpt, workerEn),
                downloadOption = { throw kotlinx.coroutines.CancellationException("cancelled") },
                transcribeWav = { _, _ -> spokenWordsJson },
                store = null,
                mediaKey = "tv:1100",
                season = 1,
                episode = 2,
                allowProbe = false,
                allowCached = false,
            )
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException from downloadOption must propagate", cancelled)
    }

    @Test fun fuzzyTranscriptAlignerLocksNonStandardThreeClipFeatureSlope() {
        // Regression for Fantastic Beasts (2016) Punkflix encode: rate = 0.95364, offset = +7.2 s
        // across 3 widely separated clips (span = 4320 s) matching within < 0.25 s residual.
        val rate = 0.95364
        val offset = 7.2
        val vocab = listOf("amber", "bridge", "candle", "desert", "engine", "forest", "garden", "harbor", "island", "jacket", "kernel", "lantern", "meadow", "needle", "orange", "pepper", "quartz", "ribbon", "silver", "tunnel", "umbrella", "velvet", "window", "yellow")
        val anchors = listOf(1256.0, 3601.8, 5786.0)
        val anchorLines = listOf(
            "collect your leaflets before you get food children",
            "our american friends have permitted a breach secrecy",
            "you can control it credence listen carefully now",
        )
        val cues = mutableListOf<SubtitleCue>()
        for (i in 0 until 20) {
            val s = 100.0 + i * 35.0
            cues += SubtitleCue(s, s + 3.0, "${vocab[i % vocab.size]} ${vocab[(i + 5) % vocab.size]} ${vocab[(i + 11) % vocab.size]} ${vocab[(i + 17) % vocab.size]}")
        }
        anchors.forEachIndexed { idx, s ->
            cues += SubtitleCue(s, s + 3.6, anchorLines[idx])
        }
        val clips = anchors.mapIndexed { idx, subStart ->
            val words = anchorLines[idx].split(' ')
            val dur = 3.6 * rate
            val audioStart = subStart * rate + offset
            words.mapIndexed { wIdx, word ->
                val ws = audioStart + dur * (wIdx + 0.5) / words.size
                com.aliflix.app.player.HeardWord(word, ws - 0.1, ws + 0.1)
            }
        }
        val res = requireNotNull(com.aliflix.app.player.FuzzyTranscriptAligner.alignWordsToCues(cues, clips))
        assertEquals(com.aliflix.app.player.SyncStatus.SYNCED, res.status)
        val corr = requireNotNull(res.correction)
        assertEquals(rate, corr.rate, 0.0005)
        assertEquals(offset, corr.offset, 0.8)
        assertEquals(3, res.agreeingWindows)

        // Also verify noisy cue-midpoint jitter (+/- 0.45s) across the same 3 clips locks onto 0.9539 via OLS.
        val jitter = listOf(-0.42, 0.45, -0.30)
        val noisyClips = clips.mapIndexed { idx, clip ->
            clip.map { hw -> hw.copy(start = hw.start + jitter[idx], end = hw.end + jitter[idx]) }
        }
        val noisyRes = requireNotNull(com.aliflix.app.player.FuzzyTranscriptAligner.alignWordsToCues(cues, noisyClips))
        assertEquals(com.aliflix.app.player.SyncStatus.SYNCED, noisyRes.status)
        val noisyCorr = requireNotNull(noisyRes.correction)
        assertEquals(rate, noisyCorr.rate, 0.0008)
        assertEquals(3, noisyRes.agreeingWindows)
    }

    @Test fun fantasticBeastsPalPlusSceneCutsAndPunkflixDurationMs() {
        // Exact real-TV measurements from Punkflix movie/259316 (121.4 min PAL + scene cuts vs 133 min 23.976fps WEB-DL).
        val json = """
            {
              "duration_ms": 7284000,
              "stream": {"hls": "https://media.punkflix.net/s/fb/index.m3u8?k=1"},
              "audio": [{"language": "eng"}],
              "subtitles": []
            }
        """.trimIndent()
        val hit = requireNotNull(parsePunkflixResponse(json, "en"))
        assertEquals(7_284_000L, hit.durationMs)

        val points = listOf(
            Triple(1257.7, 1202.2, "collect your leaflets before you get food children"),
            Triple(3607.1, 3436.4, "our american friends have permitted a breach of secrecy"),
            Triple(5795.2, 5529.7, "you can control it credence listen carefully now"),
        )
        val vocab = listOf("amber", "bridge", "candle", "desert", "engine", "forest", "garden", "harbor", "island", "jacket", "kernel", "lantern", "meadow", "needle", "orange", "pepper", "quartz", "ribbon", "silver", "tunnel")
        val cues = mutableListOf<SubtitleCue>()
        for (i in 0 until 24) {
            val s = 80.0 + i * 32.0
            cues += SubtitleCue(s, s + 3.0, "${vocab[i % vocab.size]} ${vocab[(i + 5) % vocab.size]} ${vocab[(i + 11) % vocab.size]} ${vocab[(i + 13) % vocab.size]}")
        }
        for ((subMid, _, line) in points) {
            cues += SubtitleCue(subMid - 1.8, subMid + 1.8, line)
        }
        val clips = points.map { (_, audioMid, line) ->
            val words = line.split(' ')
            words.mapIndexed { idx, word ->
                val ws = audioMid - 1.8 + 3.6 * (idx + 0.5) / words.size
                com.aliflix.app.player.HeardWord(word, ws - 0.08, ws + 0.08)
            }
        }
        val result = requireNotNull(com.aliflix.app.player.FuzzyTranscriptAligner.alignWordsToCues(cues, clips))
        assertEquals(com.aliflix.app.player.SyncStatus.SYNCED, result.status)
        val corr = requireNotNull(result.correction)
        assertEquals("piecewise_rate_breaks", corr.model)
        // Exact OLS rate across the 3 real Punkflix Fantastic Beasts anchors (~0.95364, not 0.95904).
        assertEquals(0.95364, corr.rate, 0.002)
        assertTrue("Expected >= 2 act-break regions for PAL+cut stream, got ${corr.regions}", corr.regions.size >= 2)
    }

    @Test fun alignSubtitleToReferenceComposesPiecewiseRateBreaksAcrossAllThreeActs() {
        val rate = 0.9536
        val refCues = (0 until 60).map { i ->
            val start = 300.0 + i * 95.0
            SubtitleCue(start, start + 3.2, "Reference dialogue cue number $i")
        }
        // Arabic target track has identical cadence with a constant +2.0s offset relative to the English reference.
        val targetShiftVsRef = 2.0
        val targetCues = refCues.mapIndexed { i, c ->
            SubtitleCue(c.startSeconds - targetShiftVsRef, c.endSeconds - targetShiftVsRef, "ترجمة عربية رقم $i")
        }
        val act1Off = 3.0
        val act2Off = -3.5
        val act3Off = 3.2
        val refToAudio = com.aliflix.app.player.AudioSubtitleCorrection(
            offset = act1Off,
            rate = rate,
            confidence = 0.92,
            regions = listOf(
                com.aliflix.app.player.TimingRegion(firstCue = 0, offset = act1Off),
                com.aliflix.app.player.TimingRegion(firstCue = 20, offset = act2Off),
                com.aliflix.app.player.TimingRegion(firstCue = 40, offset = act3Off),
            ),
            model = "piecewise_rate_breaks",
        )
        val res = requireNotNull(
            com.aliflix.app.player.FuzzyTranscriptAligner.alignSubtitleToReference(
                targetCues = targetCues,
                referenceCues = refCues,
                refToAudio = refToAudio,
            ),
        )
        assertEquals(com.aliflix.app.player.SyncStatus.SYNCED, res.status)
        val corr = requireNotNull(res.correction)
        assertEquals("verified_translation_piecewise", corr.model)
        assertEquals(rate, corr.rate, 0.0005)
        assertEquals(3, corr.regions.size)
        for ((idx, expectedOff) in listOf(5 to act1Off, 25 to act2Off, 45 to act3Off)) {
            val offsetAtIdx = corr.regions.lastOrNull { it.firstCue <= idx }?.offset ?: corr.offset
            val mappedStart = targetCues[idx].startSeconds * corr.rate + offsetAtIdx
            val expectedAudio = refCues[idx].startSeconds * rate + expectedOff
            assertEquals("Act cue $idx mismatch", expectedAudio, mappedStart, 0.15)
        }
    }

    @Test fun tvFilmoLinkClassificationAndAdFilterPreventDubLeaksAndIntros() {
        val links = listOf(
            TvDirectLink(server = "VOE", language = "de", url = "https://filmo.to/de", token = "tok-de"),
            TvDirectLink(server = "Streamtape", language = "en", url = "https://filmo.to/st", token = "tok-st"),
            TvDirectLink(server = "VOE", language = "en", url = "https://filmo.to/en", token = "tok-en"),
        )
        val englishSelected = selectTvFilmoLinks(links, "en")
        assertEquals(listOf("en" to true, "de" to false), englishSelected.map { it.first.language to it.second })

        val germanOnly = selectTvFilmoLinks(listOf(links.first()), "en")
        assertEquals(listOf("de" to false), germanOnly.map { it.first.language to it.second })

        val germanMovie = selectTvFilmoLinks(listOf(links.first()), "de")
        assertEquals(listOf("de" to true), germanMovie.map { it.first.language to it.second })

        val japaneseMovie = selectTvFilmoLinks(links, "ja")
        assertEquals(listOf("en" to false, "de" to false), japaneseMovie.map { it.first.language to it.second })

        assertTrue(tvNonOriginalAudioWaitMs(constrained = false) >= 9_000L)
        assertTrue(tvNonOriginalAudioWaitMs(constrained = true) >= 12_000L)

        assertTrue(isAcceptableTvPlaylistUrl("https://cdn.example.com/hls/movie/master.m3u8"))
        assertFalse(isAcceptableTvPlaylistUrl("https://cdn.plyr.io/static/demo/master.m3u8"))
        assertFalse(isAcceptableTvPlaylistUrl("https://cdn.example.com/ads/preroll.m3u8"))
        assertFalse(isAcceptableTvPlaylistUrl("https://doubleclick.net/ad/master.m3u8"))
    }

    @Test fun tvNonOriginalAudioFallbackYieldsToEnglishSourceAndEmitsOnlyAfterWindow() = runBlocking {
        // Case 1: Original-audio WebView source wins at 4s -> dubbed VixSrc/Filmo suppresses itself cleanly.
        val emitted = AtomicBoolean(false)
        var virtualMs = 0L
        val shouldEmitDub = awaitNonOriginalAudioFallback(
            waitMs = tvNonOriginalAudioWaitMs(constrained = false),
            isResolved = emitted::get,
        ) { step ->
            virtualMs += step
            if (virtualMs >= 4_000L) emitted.set(true)
        }
        assertFalse("Dubbed stream must not emit after English provider succeeded", shouldEmitDub)
        assertEquals(4_000L, virtualMs)

        // Case 2: No original-audio source arrives -> dubbed copy emits after full 9s / 12s grace window.
        val noneEmitted = AtomicBoolean(false)
        var waitedNormal = 0L
        assertTrue(awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(constrained = false), noneEmitted::get) { waitedNormal += it })
        assertEquals(9_000L, waitedNormal)

        var waitedConstrained = 0L
        assertTrue(awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(constrained = true), noneEmitted::get) { waitedConstrained += it })
        assertEquals(12_000L, waitedConstrained)

        // Case 3: Real coroutine delay interleaving unblocks cleanly when an English candidate arrives concurrently.
        val liveEmitted = AtomicBoolean(false)
        val winner = async {
            delay(25L)
            liveEmitted.set(true)
        }
        val liveDub = awaitNonOriginalAudioFallback(waitMs = 200L, isResolved = liveEmitted::get, pollMs = 10L)
        winner.await()
        assertFalse(liveDub)
    }

    @Test fun tvPreProbeRecoversFrom429RefererRejectionAndLearnsNoRefererMode() {
        com.aliflix.app.player.PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
        ServerSocket(0).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine().orEmpty()
                            var hasReferer = false
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Referer:", ignoreCase = true)) hasReferer = true
                            }
                            val resp = if (hasReferer) {
                                "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            } else {
                                val body = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
                                "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                            }
                            s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
            try {
                val stream = TvStream(
                    url = "http://127.0.0.1:$port/master.m3u8",
                    mime = "application/x-mpegURL",
                    referer = "https://embed.example/watch/14024",
                )
                assertTrue(runBlocking { preProbeStreamWithClient(OkHttpClient(), stream) })
                assertEquals(
                    com.aliflix.app.player.StreamHeaderMode.NO_REFERER,
                    com.aliflix.app.player.PlaybackNavigationPolicy.preferredStreamHeaderMode(stream.url),
                )
            } finally {
                com.aliflix.app.player.PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
                server.close()
                worker.join(1_000)
            }
        }
    }

    @Test fun tvWave3UnificationCoversSerienstreamFilmoHindiOriginalTitleAndCycleRefreshReset() {
        // 1. Healthy playback reset unlocks Stage-2 refresh after sustained playback.
        val tracker = TvProviderCycleTracker()
        assertTrue(tracker.consumeSameProviderRefresh("movie:14024", "VixSrc"))
        assertFalse(tracker.consumeSameProviderRefresh("movie:14024", "VixSrc"))
        tracker.resetRefreshHistory("movie:14024")
        assertTrue(tracker.consumeSameProviderRefresh("movie:14024", "VixSrc"))

        // 2. TV Filmo matches originalTitle and parses Hindi ("HIN") rows via shared :tv-link parser.
        val foreignMovie = TvMedia(
            id = 20453,
            type = TvMediaType.MOVIE,
            title = "3 Idiots",
            year = "2009",
            originalLanguage = "hi",
            originalTitle = "3 Idiots",
        )
        val filmoHtml = """
            <html><body>
              <h1>3 Idiots</h1>
              <span class="ft-meta-label">2009</span>
              <div class="provider-row">
                <div class="provider-row__lang">Deutsch</div>
                <button data-provider-chip data-p="tok_de"><span class="provider-chip__name">VOE</span>HD</button>
              </div>
              <div class="provider-row">
                <div class="provider-row__lang">HIN</div>
                <button data-provider-chip data-p="tok_hi"><span class="provider-chip__name">VOE</span>HD</button>
              </div>
            </body></html>
        """.trimIndent()
        val filmoDoc = Jsoup.parse(filmoHtml, "https://filmo.to/movies/3-idiots")
        assertTrue(tvFilmoTitleMatches(filmoDoc, foreignMovie))
        val selected = selectTvFilmoLinks(tvFilmoLinks(filmoDoc), "hi")
        assertEquals("hi", selected.first().first.language)
        assertTrue(selected.first().second)

        // 3. TV Serienstream verifies show identity via IMDb / title+year.
        val dark = TvMedia(70523, TvMediaType.TV, "Dark", year = "2017", originalLanguage = "de", imdbId = "tt5753856")
        val serDoc = Jsoup.parse(
            """<html><body><h1>Dark</h1><a href="/jahr/2017">2017</a><a href="https://www.imdb.com/title/tt5753856/">IMDb</a></body></html>""",
            "https://serienstream.to/serie/dark",
        )
        assertTrue(tvSerienstreamTitleMatches(serDoc, dark))

        // 4. TV HiMovies supports festival-premiere ±2 year runtime-corroborated fallback.
        val theFall = TvMedia(14784, TvMediaType.MOVIE, "The Fall", year = "2006", runtimeMinutes = 117)
        val searchDoc = Jsoup.parse(
            """<div class="flw-item"><h2 class="film-name"><a href="/movie/the-fall-abc123">The Fall</a></h2><span class="fdi-item">2008</span><span class="fdi-duration">117m</span></div>""",
            "https://himovies.bz/search/the-fall",
        )
        assertNull(tvFindIndianTitle(searchDoc, "https://himovies.bz", theFall, hiMovies = true))
        assertEquals(
            "https://himovies.bz/movie/the-fall-abc123",
            tvFindIndianTitle(searchDoc, "https://himovies.bz", theFall, hiMovies = true, maxYearDelta = 2),
        )
    }
}
