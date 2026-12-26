package com.aliflix.tv

import com.aliflix.app.player.applyCaptionDirectionText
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
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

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
}
