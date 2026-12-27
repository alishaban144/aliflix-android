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
        assertTrue(subtitleBottomPadding(-30, false) < subtitleBottomPadding(0, false))
        assertTrue(subtitleBottomPadding(180, false) > .70f)
        assertTrue(subtitleBottomPadding(0, true) >= .35f)
        assertEquals(subtitleBottomPadding(180, false), subtitleBottomPadding(180, true), .001f)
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
            <script id="servers-js-extra">var Servers = {"id":"129","dead":"https://cinesrc.st/embed/movie/129","vidlink":"https://www.vidy.st/movie/129","movieclub":"https://embed.vidrift.net/embed/movie/129"};</script>
            <div id="servers">
              <button class="server" onclick="loadServer(dead)">Cinesrc</button>
              <button class="server" onclick="loadServer(vidlink)">Videasy</button>
              <button class="server" onclick="loadServer(movieclub)">111movies</button>
            </div>
        """.trimIndent(), "https://ramoflix.org/spirited-away/")
        val movieMatches = tvRamoflixEmbeds(moviePage, TvMedia(129, TvMediaType.MOVIE, "Spirited Away"), 0, 0)
        assertEquals(listOf("Ramoflix / 111movies", "Ramoflix / Videasy"), movieMatches.map { it.label })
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
        assertTrue(requireNotNull(parsePunkflixResponse(undJson, "ko")).matchesOriginalAudio)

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
}
