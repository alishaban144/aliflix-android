package com.aliflix.app.player

import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedCatalogueParsersAndHttpTest {
    @Test
    fun sharedHttpExecutesTracksMetricsHonorsNoRedirectAndCancelsStalledSocketPromptly() {
        val holdLatch = CountDownLatch(1)
        val stallConnected = CountDownLatch(1)
        ServerSocket(0).use { server ->
            val port = server.localPort
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        runCatching {
                            sock.use { s ->
                                val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                                val path = reqLine.split(' ').getOrNull(1).orEmpty()
                                when (path) {
                                    "/ok" -> {
                                        val body = "hello-aliflix".toByteArray(Charsets.UTF_8)
                                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                        s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                                        s.getOutputStream().write(body)
                                        s.getOutputStream().flush()
                                    }
                                    "/redirect" -> {
                                        val resp = "HTTP/1.1 302 Found\r\nLocation: https://voe.sx/e/abc123\r\nSet-Cookie: sid=xyz; Path=/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                                        s.getOutputStream().flush()
                                    }
                                    "/forbidden" -> {
                                        val resp = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                                        s.getOutputStream().flush()
                                    }
                                    "/stall" -> {
                                        stallConnected.countDown()
                                        holdLatch.await(10, TimeUnit.SECONDS)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            try {
                runBlocking {
                    val rttRecorded = AtomicLong(-1L)
                    val bytesRecorded = AtomicLong(-1L)
                    val ok = SharedCatalogueHttp.execute(
                        request = Request.Builder().url("http://127.0.0.1:$port/ok").build(),
                        onRttMs = { rttRecorded.set(it) },
                        onTransfer = { bytes, _ -> bytesRecorded.set(bytes) },
                    )
                    assertEquals(200, ok.status)
                    assertEquals("hello-aliflix", ok.bytes.toString(Charsets.UTF_8))
                    assertTrue(rttRecorded.get() >= 0L)
                    assertEquals(13L, bytesRecorded.get())

                    val redir = SharedCatalogueHttp.execute(
                        request = Request.Builder().url("http://127.0.0.1:$port/redirect").build(),
                        okHttpClient = SharedCatalogueHttp.noRedirectClient,
                        allowRedirectStatus = true,
                    )
                    assertEquals(302, redir.status)
                    assertEquals("https://voe.sx/e/abc123", redir.locationHeader)
                    assertTrue(redir.setCookies.any { it.startsWith("sid=xyz") })

                    var caughtStatus = 0
                    try {
                        SharedCatalogueHttp.execute(Request.Builder().url("http://127.0.0.1:$port/forbidden").build())
                    } catch (err: SharedHttpStatusException) {
                        caughtStatus = err.status
                    }
                    assertEquals(403, caughtStatus)

                    // Cooperative cancellation must tear down a stalled socket immediately (< 1.5s, not 10s read timeout).
                    val stalledClient = SharedCatalogueHttp.clientWithTimeouts(connectTimeoutMs = 5_000, readTimeoutMs = 15_000)
                    val cancelledFlag = AtomicBoolean(false)
                    val startNs = System.nanoTime()
                    val job = async(Dispatchers.IO) {
                        try {
                            SharedCatalogueHttp.execute(
                                request = Request.Builder().url("http://127.0.0.1:$port/stall").build(),
                                okHttpClient = stalledClient,
                            )
                        } catch (c: CancellationException) {
                            cancelledFlag.set(true)
                            throw c
                        }
                    }
                    assertTrue(stallConnected.await(3, TimeUnit.SECONDS))
                    delay(50)
                    job.cancel()
                    runCatching { job.await() }
                    val cancelElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    assertTrue("Expected fast cancellation, took ${cancelElapsedMs}ms", cancelElapsedMs < 2_500L)
                    assertTrue(cancelledFlag.get())
                }
            } finally {
                holdLatch.countDown()
                server.close()
                worker.join(1_000)
            }
        }
    }

    @Test
    fun inMemoryCookieJarRespectsScopeAndLruCap() {
        val jar = InMemorySessionCookieJar(maxCookies = 2)
        val u1 = "https://filmo.to/movies/a".toHttpUrl()
        val c1 = Cookie.Builder().name("a").value("1").domain("filmo.to").path("/").build()
        val c2 = Cookie.Builder().name("b").value("2").domain("filmo.to").path("/").build()
        val c3 = Cookie.Builder().name("c").value("3").domain("filmo.to").path("/").build()
        jar.saveFromResponse(u1, listOf(c1, c2, c3))
        val loaded = jar.loadForRequest("https://filmo.to/n".toHttpUrl())
        assertEquals(listOf("b", "c"), loaded.map { it.name })
        assertTrue(jar.loadForRequest("https://other.example/n".toHttpUrl()).isEmpty())
    }

    @Test
    fun filmoSupportsHindiAndInternationalLanguagesAndOriginalTitle() {
        assertEquals("hi", filmoLanguageCode("HIN"))
        assertEquals("hi", filmoLanguageCode("Hindi"))
        assertEquals("fr", filmoLanguageCode("Français"))
        assertEquals("ja", filmoLanguageCode("Japanisch"))
        assertEquals("de", filmoLanguageCode("Deutsch"))
        assertEquals("en", filmoLanguageCode("English"))

        val html = """
            <html><body>
              <h1>Das Leben der Anderen</h1>
              <span class="ft-meta-label">2006</span>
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
        val doc = Jsoup.parse(html, "https://filmo.to/movies/the-lives-of-others")
        assertTrue(sharedFilmoTitleMatches(doc, title = "The Lives of Others", originalTitle = "Das Leben der Anderen", year = "2006"))
        assertFalse(sharedFilmoTitleMatches(doc, title = "The Lives of Others", originalTitle = "", year = "2006"))

        val links = sharedFilmoPlaybackLinks(doc)
        assertEquals(setOf("de", "hi"), links.map { it.language }.toSet())
        val hiFirst = selectFilmoVoeLinksByLanguage(links, originalLanguage = "hi")
        assertEquals("hi", hiFirst.first().first.language)
        assertTrue(hiFirst.first().second)
    }

    @Test
    fun serienstreamAndAniworldLanguageRankingAndTitleVerification() {
        val serHtml = """
            <html><body>
              <h1>Dark</h1>
              <a href="/jahr/2017">2017</a>
              <a href="https://www.imdb.com/title/tt5753856/">IMDb</a>
              <div id="episode-links">
                <button data-provider-name="VOE" data-language-id="2" data-play-url="/r?t=en1"></button>
                <button data-provider-name="VOE" data-language-id="1" data-play-url="/r?t=de1"></button>
              </div>
            </body></html>
        """.trimIndent()
        val serDoc = Jsoup.parse(serHtml, "https://serienstream.to/serie/dark/staffel-1/episode-1")
        assertTrue(sharedSerienstreamTitleMatches(serDoc, "Dark", "2017", "tt5753856"))
        val serLinks = sharedSerienstreamLinks(serDoc)
        assertEquals(2, serLinks.size)
        val rankedForDe = selectSerienstreamLinksByLanguage(serLinks, "de")
        assertEquals("de", rankedForDe.first().first.language)
        assertTrue(rankedForDe.first().second)
        val rankedForEn = selectSerienstreamLinksByLanguage(serLinks, "en")
        assertEquals("en", rankedForEn.first().first.language)
        assertTrue(rankedForEn.first().second)

        val aniHtml = """
            <html><body>
              <div id="episode-links">
                <button data-provider-name="VOE" data-track-key="de" data-play-url="/r?t=de"></button>
                <button data-provider-name="Filemoon" data-track-key="ja+en" data-play-url="/r?t=fm"></button>
                <button data-provider-name="VOE" data-track-key="ja+de" data-play-url="/r?t=jade"></button>
                <button data-provider-name="VOE" data-track-key="ja+en" data-play-url="/r?t=jaen"></button>
              </div>
            </body></html>
        """.trimIndent()
        val aniDoc = Jsoup.parse(aniHtml, "https://aniworld.to/anime/frieren/staffel-1/episode-1")
        val orderedAni = orderAniworldLinksByLanguage(sharedAniworldPlaybackLinks(aniDoc), desiredLanguage = "ja")
        assertEquals("ja-en", orderedAni[0].language)
        assertEquals("VOE", orderedAni[0].server)
        assertEquals("ja-en", orderedAni[1].language)
        assertEquals("Filemoon", orderedAni[1].server)
        assertEquals("ja-de", orderedAni[2].language)
        assertEquals("de", orderedAni[3].language)
    }

    @Test
    fun catalogueMatchingSupportsFestivalYearDeltaAndPrioritizesFastServers() {
        val searchHtml = """
            <html><body>
              <div class="flw-item">
                <h2 class="film-name"><a href="/movie/the-fall-12345">The Fall</a></h2>
                <span class="fdi-item">2008</span>
                <span class="fdi-duration">117m</span>
              </div>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(searchHtml, "https://himovies.bz/search/the-fall")
        assertNull(sharedFindCatalogueTitle(doc, "https://himovies.bz", "The Fall", "2006", 117, isMovie = true, hiMovies = true))
        assertEquals(
            "https://himovies.bz/movie/the-fall-12345",
            sharedFindCatalogueTitle(doc, "https://himovies.bz", "The Fall", "2006", 117, isMovie = true, hiMovies = true, maxYearDelta = 2),
        )
        // Wrong runtime rejects a different edition/remake even within ±2 years.
        assertNull(
            sharedFindCatalogueTitle(doc, "https://himovies.bz", "The Fall", "2006", 85, isMovie = true, hiMovies = true, maxYearDelta = 2),
        )

        val serversDoc = Jsoup.parse(
            """
            <a class="link-item" data-id="abc111">MegaCloud</a>
            <a class="link-item" data-id="abc222">UpCloud</a>
            <a class="link-item" data-id="abc333">AKCloud</a>
            """.trimIndent(),
            "https://himovies.bz/movie/the-fall-12345",
        )
        assertEquals(
            listOf("AKCloud", "UpCloud", "MegaCloud"),
            sharedParseHiMoviesServers(serversDoc, "https://himovies.bz", "https://himovies.bz/movie/the-fall-12345").map { it.server },
        )

        val cinegoDoc = Jsoup.parse(
            """
            <div class="sv-item" data-srv="Mega" data-id="https://megacloudx.net/e/1"></div>
            <div class="sv-item" data-srv="Fast" data-id="https://vidfast.vc/movie/1"></div>
            <div class="sv-item" data-srv="Vix" data-id="https://vixsrc.to/movie/1"></div>
            """.trimIndent(),
            "https://cinego.ws/movie/the-fall-1/",
        )
        assertEquals(
            listOf("Fast", "Vix", "Mega"),
            sharedParseCinegoServers(cinegoDoc).map { it.server },
        )
    }

    @Test
    fun voeDecoderAndRelayValidationAndRamoflixPriorityModes() {
        val innerJson = JSONObject().put("source", "https://cdn.example.test/hls/master.m3u8").toString()
        val b1 = Base64.getEncoder().encodeToString(innerJson.toByteArray(Charsets.UTF_8))
        val rev = b1.reversed()
        val shifted = buildString { for (c in rev) append((c.code + 3).toChar()) }
        val b2 = Base64.getEncoder().encodeToString(shifted.toByteArray(Charsets.UTF_8))
        val rot = buildString {
            for (c in b2) {
                append(
                    when (c) {
                        in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                        in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                        else -> c
                    },
                )
            }
        }
        val voeDoc = Jsoup.parse("""<html><script type="application/json">["$rot"]</script></html>""")
        assertEquals("https://cdn.example.test/hls/master.m3u8", decodeSharedVoeConfig(voeDoc).optString("source"))

        val validRelay = Jsoup.parse(
            """<script>window.location.href = 'https://mirror.voe.test/e/xyz99';</script>""",
            "https://voe.sx/e/xyz99",
        )
        assertEquals("https://mirror.voe.test/e/xyz99", extractSharedVoeRelayUrl(validRelay))
        val mismatchPathRelay = Jsoup.parse(
            """<script>window.location.href = 'https://ads.test/other/path';</script>""",
            "https://voe.sx/e/xyz99",
        )
        assertNull(extractSharedVoeRelayUrl(mismatchPathRelay))

        assertTrue(isAllowedCatalogueRedirect(URI("https://voe.sx/e/abc")))
        assertFalse(isAllowedCatalogueRedirect(URI("https://evil.example/e/abc")))

        val ramoPage = Jsoup.parse(
            """
            <script id="servers-js-extra">var Servers = {"id":"129","vidlink":"https://www.vidy.st/movie/129","superembed":"https://vidfast.pro/movie/129","movieclub":"https://embed.vidrift.net/embed/movie/129"};</script>
            <div id="servers">
              <button class="server" onclick="loadServer(vidlink)">Videasy</button>
              <button class="server" onclick="loadServer(movieclub)">111movies</button>
            </div>
            """.trimIndent(),
            "https://ramoflix.org/spirited-away/",
        )
        val phoneOrder = sharedRamoflixPageEmbeds(ramoPage, 129, isTv = false, season = 0, episode = 0, preferVidFastFirst = true).map { it.first }
        val tvOrder = sharedRamoflixPageEmbeds(ramoPage, 129, isTv = false, season = 0, episode = 0, preferVidFastFirst = false).map { it.first }
        assertEquals(listOf("VidFast", "Videasy", "111movies"), phoneOrder)
        assertEquals(listOf("111movies", "Videasy", "VidFast"), tvOrder)
    }

    @Test
    fun sharedStreamingClientPreservesZeroCallTimeoutHttp11PoolSharingAndEviction() {
        val base = SharedCatalogueHttp.streamingClient
        assertEquals(0, base.callTimeoutMillis)
        assertEquals(listOf(okhttp3.Protocol.HTTP_1_1), base.protocols)
        assertEquals(0, base.pingIntervalMillis)
        val tuned = SharedCatalogueHttp.streamingClientWithTimeouts(connectTimeoutMs = 4_500, readTimeoutMs = 12_000)
        assertEquals(4_500, tuned.connectTimeoutMillis)
        assertEquals(12_000, tuned.readTimeoutMillis)
        assertEquals(0, tuned.callTimeoutMillis)
        assertEquals(base.connectionPool, tuned.connectionPool)
        assertEquals(base.dispatcher, tuned.dispatcher)
        SharedCatalogueHttp.evictStreamingConnections()
    }

    @Test
    fun miruroSitemapParses32CharAlphanumericIdsAndPunkflixSanitizerCoversVidcineAndCinezo() {
        val id = "0123456789abcdefABCDEF_-01234567"
        val xml = "<urlset><url><loc>https://www.miruro.tv/info/$id/sousou-no-frieren</loc></url><url><loc>https://www.miruro.tv/info/123/short</loc></url></urlset>"
        val parsed = sharedParseMiruroSitemapEntries(xml)
        assertEquals(listOf(id to "sousou-no-frieren"), parsed)
        assertTrue(needsPunkflixSubtitleSanitizer("https://q.vidgold.vip/pk/abc/index.m3u8", "https://player.cinezo.live/"))
        assertTrue(needsPunkflixSubtitleSanitizer("https://cdn.example/index.m3u8", "https://player.vidcine.net/embed/movie/550"))
        assertFalse(needsPunkflixSubtitleSanitizer("https://cdn.example/index.m3u8", "https://flixer.gd/"))
    }
}
