package com.aliflix.app.player

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

class CastStreamRelayTest {
    @Test fun receiverCanFetchMasterVariantsKeysAndByteRangesWithRequiredHeaders() {
        val requests = CopyOnWriteArrayList<String>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            requests.add(exchange.requestURI.toString())
            if (exchange.requestHeaders.getFirst("Cookie") != "session=test" || exchange.requestHeaders.getFirst("Referer") != "https://player.example/watch") {
                exchange.sendResponseHeaders(403, -1); exchange.close(); return@createContext
            }
            val path = exchange.requestURI.path
            val text = when (path) {
                "/master.m3u8" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100000\nvideo/list.m3u8?token=a%2Fb\n"
                "/video/list.m3u8" -> "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"../key?k=1\"\n#EXTINF:5,\nsegment.ts\n#EXT-X-ENDLIST\n"
                "/key" -> "secretkey"
                else -> "0123456789"
            }
            exchange.responseHeaders.add("Content-Type", if (path.endsWith("m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream")
            val ranged = exchange.requestHeaders.getFirst("Range") == "bytes=2-5"
            val bytes = (if (ranged) text.substring(2, 6) else text).toByteArray()
            if (ranged) exchange.responseHeaders.add("Content-Range", "bytes 2-5/10")
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Content-Length", bytes.size.toString()); exchange.sendResponseHeaders(200, -1)
            } else { exchange.sendResponseHeaders(if (ranged) 206 else 200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) } }
            exchange.close()
        }
        upstream.start()
        try {
            val request = NativePlaybackRequest("http://127.0.0.1:${upstream.address.port}/master.m3u8", "application/x-mpegURL", "https://player.example/watch", "Aliflix", "session=test", "Test", 0, true)
            CastStreamRelay(request, "127.0.0.1").use { relay ->
                val master = URL(relay.streamUrl).readText()
                assertFalse(master.contains("token=a"))
                val variant = master.lineSequence().first { it.startsWith("http") }
                val playlist = URL(variant).readText()
                val key = Regex("URI=\"([^\"]+)\"").find(playlist)!!.groupValues[1]
                assertEquals("secretkey", URL(key).readText())
                val segment = playlist.lineSequence().first { it.startsWith("http") }
                val range = URL(segment).openConnection() as HttpURLConnection
                range.setRequestProperty("Range", "bytes=2-5")
                assertEquals(206, range.responseCode)
                assertEquals("2345", range.inputStream.bufferedReader().readText())
                assertEquals("bytes 2-5/10", range.getHeaderField("Content-Range"))
                assertEquals("*", range.getHeaderField("Access-Control-Allow-Origin"))
                range.disconnect()
                val invalid = URL(relay.streamUrl.replace(Regex("/[a-f0-9]{32}/"), "/wrong-token/")).openConnection() as HttpURLConnection
                assertEquals(404, invalid.responseCode); invalid.disconnect()
                assertTrue(requests.contains("/video/list.m3u8?token=a%2Fb"))
            }
        } finally { upstream.stop(0) }
    }

    @Test fun receiverCanFetchSubtitlesVttWithCors() {
        val sampleVtt = "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nHello Aliflix\n"
        val request = NativePlaybackRequest(
            url = "http://127.0.0.1:8080/master.m3u8",
            mimeType = "application/x-mpegURL",
            referer = "https://player.example/watch",
            userAgent = "Aliflix",
            cookie = "session=test",
            title = "Test",
            positionMs = 0,
            playing = true,
            subtitlesVtt = sampleVtt
        )
        CastStreamRelay(request, "127.0.0.1").use { relay ->
            val conn = URL(relay.subtitleUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            assertEquals("text/vtt; charset=utf-8", conn.getHeaderField("Content-Type"))
            assertEquals("*", conn.getHeaderField("Access-Control-Allow-Origin"))
            assertEquals(sampleVtt, conn.inputStream.bufferedReader().readText())
            conn.disconnect()
        }
    }

    @Test fun normalizesAtlanticAes128InitMapAndStripsPunkflixBrokenSubtitles() {
        val atlanticPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.atlantic.test/key.bin"
            #EXT-X-MAP:URI="https://cdn.atlantic.test/init.mp4"
            #EXTINF:4.0,
            https://cdn.atlantic.test/seg0.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val atlanticReq = NativePlaybackRequest(
            "http://127.0.0.1:8080/master.m3u8", "application/x-mpegURL", "https://atlantic.bz/", "Aliflix", "", "Test", 0, true,
        )
        CastStreamRelay(atlanticReq, "127.0.0.1").use { relay ->
            val transformed = relay.transformPlaylist(atlanticPlaylist, atlanticReq)
            assertTrue(transformed.contains("IV=0x00000000000000000000000000000000"))
            // Restores keyless AES-128 key after EXT-X-MAP for media segments.
            val mapIdx = transformed.indexOf("#EXT-X-MAP:")
            val restoredKeyIdx = transformed.indexOf("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.atlantic.test/key.bin\"", mapIdx)
            assertTrue("Expected keyless AES-128 restore after EXT-X-MAP", restoredKeyIdx > mapIdx)
        }

        val punkflixMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="audio.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",URI="subs.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio",SUBTITLES="subs"
            video.m3u8
        """.trimIndent()
        val punkflixReq = NativePlaybackRequest(
            "http://127.0.0.1:8080/master.m3u8", "application/x-mpegURL", PUNKFLIX_REFERER, "Aliflix", "", "Test", 0, true,
        )
        CastStreamRelay(punkflixReq, "127.0.0.1").use { relay ->
            val transformed = relay.transformPlaylist(punkflixMaster, punkflixReq)
            assertFalse(transformed.contains("TYPE=SUBTITLES"))
            assertFalse(transformed.contains("SUBTITLES=\"subs\""))
            assertTrue(transformed.contains("TYPE=AUDIO"))
        }
    }

    @Test fun fallsBackHeaderModesOn429RetriesCineJoy502AndRefreshesExpiredMasterOn403() {
        PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
        val cineJoyAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val refreshCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val referer = exchange.requestHeaders.getFirst("Referer")
            when (path) {
                "/adaptive.m3u8" -> {
                    if (referer != null) {
                        exchange.sendResponseHeaders(429, -1)
                    } else {
                        val body = "#EXTM3U\n#EXTINF:4.0,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                }
                "/cj/master.m3u8" -> {
                    val body = "#EXTM3U\n#EXTINF:4.0,\nfrag0.html\n#EXT-X-ENDLIST\n".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "/cj/frag0.html" -> {
                    val attempt = cineJoyAttempts.incrementAndGet()
                    if (attempt <= 2) {
                        exchange.sendResponseHeaders(502, -1)
                    } else {
                        assertTrue(exchange.requestURI.rawQuery.orEmpty().contains("_aliflix_retry="))
                        val body = "frag-payload".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                }
                "/expired.m3u8" -> exchange.sendResponseHeaders(403, -1)
                "/fresh.m3u8" -> {
                    val body = "#EXTM3U\n#EXTINF:4.0,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                else -> exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        upstream.start()
        try {
            val base = "http://127.0.0.1:${upstream.address.port}"
            // 1. Dynamic 429 Referer fallback inside CastStreamRelay.
            val adaptiveReq = NativePlaybackRequest("$base/adaptive.m3u8", "application/x-mpegURL", "https://player.example/watch", "Aliflix", "", "Test", 0, true)
            CastStreamRelay(adaptiveReq, "127.0.0.1").use { relay ->
                val text = URL(relay.streamUrl).readText()
                assertTrue(text.startsWith("#EXTM3U"))
            }
            assertEquals(StreamHeaderMode.NO_REFERER, PlaybackNavigationPolicy.preferredStreamHeaderMode("$base/adaptive.m3u8"))
            PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()

            // 2. CineJoy .html fragment 502 retry with cache-busting query param.
            val cjReq = NativePlaybackRequest("$base/cj/master.m3u8", "application/x-mpegURL", CineJoyNativeCatalog.REFERER, "Aliflix", "", "Test", 0, true)
            CastStreamRelay(cjReq, "127.0.0.1").use { relay ->
                val master = URL(relay.streamUrl).readText()
                val fragUrl = master.lineSequence().first { it.startsWith("http") }
                assertEquals("frag-payload", URL(fragUrl).readText())
                assertEquals(3, cineJoyAttempts.get())
            }

            // 3. Upstream 403 invokes onUpstreamAuthFailure and serves refreshed master transparently.
            val expiredReq = NativePlaybackRequest("$base/expired.m3u8", "application/x-mpegURL", "https://player.example/", "Aliflix", "", "Test", 0, true)
            CastStreamRelay(expiredReq, "127.0.0.1", onUpstreamAuthFailure = {
                refreshCalls.incrementAndGet()
                expiredReq.copy(url = "$base/fresh.m3u8")
            }).use { relay ->
                val text = URL(relay.streamUrl).readText()
                assertTrue(text.startsWith("#EXTM3U"))
                assertEquals(1, refreshCalls.get())
            }
        } finally {
            PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
            upstream.stop(0)
        }
    }

    @Test fun repairsCineJoyAudioPlaylist502ThroughRelay() {
        fun ints(vararg values: Int) = java.nio.ByteBuffer.allocate(values.size * 4).apply { values.forEach(::putInt) }.array()
        fun box(type: String, data: ByteArray) = ints(data.size + 8) + type.toByteArray() + data
        val audioInit = box("moov", box("trak", box("mdia",
            box("hdlr", ints(0, 0) + "soun".toByteArray()) + box("mdhd", ints(0, 0, 0, 1000, 0)))))
        fun audioFrag(time: Int, duration: Int) = box("moof", box("traf",
            box("tfhd", ints(0, 1)) + box("tfdt", ints(0, time)) + box("trun", ints(256, 1, duration))))

        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        fun audioList(n: Int) = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXT-X-MAP:URI="$base/hls/media/audio_${n}_init.html"
            #EXTINF:1.0,
            $base/hls/media/audio_${n}_1.html
            #EXTINF:1.0,
            $base/hls/media/audio_${n}_2.html
            #EXTINF:0.5,
            $base/hls/media/audio_${n}_3.html
            #EXT-X-ENDLIST
        """.trimIndent()
        val masterBody = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Track 1",URI="$base/hls/catalog/audio_1.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Track 3",URI="$base/hls/catalog/audio_3.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Track 4",URI="$base/hls/catalog/audio_4.m3u8"
            #EXT-X-STREAM-INF:AUDIO="a",BANDWIDTH=1000
            $base/hls/catalog/video.m3u8
        """.trimIndent()
        upstream.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val payload: Pair<String, ByteArray>? = when (path) {
                "/master.m3u8" -> "application/vnd.apple.mpegurl" to masterBody.toByteArray()
                "/hls/catalog/audio_1.m3u8" -> "application/vnd.apple.mpegurl" to audioList(1).toByteArray()
                "/hls/catalog/audio_4.m3u8" -> "application/vnd.apple.mpegurl" to audioList(4).toByteArray()
                "/hls/media/audio_3_init.html" -> "application/octet-stream" to audioInit
                "/hls/media/audio_3_1.html" -> "application/octet-stream" to audioFrag(0, 1000)
                "/hls/media/audio_3_3.html" -> "application/octet-stream" to audioFrag(2000, 475)
                else -> null
            }
            if (path == "/hls/catalog/audio_3.m3u8") {
                exchange.sendResponseHeaders(502, -1)
            } else if (payload != null) {
                exchange.responseHeaders.add("Content-Type", payload.first)
                exchange.sendResponseHeaders(200, payload.second.size.toLong())
                exchange.responseBody.use { it.write(payload.second) }
            } else {
                exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        upstream.start()
        try {
            val req = NativePlaybackRequest("$base/master.m3u8", "application/x-mpegURL", CineJoyNativeCatalog.REFERER, "Aliflix", "", "Test", 0, true)
            CastStreamRelay(req, "127.0.0.1").use { relay ->
                val rewrittenMaster = URL(relay.streamUrl).readText()
                val audio3Line = rewrittenMaster.lineSequence().first { it.contains("NAME=\"Track 3\"") }
                val audio3RelayUrl = Regex("URI=\"([^\"]+)\"").find(audio3Line)!!.groupValues[1]
                val repaired = URL(audio3RelayUrl).readText()
                assertTrue(repaired.startsWith("#EXTM3U"))
                assertTrue(repaired.contains("#EXTINF:0.47500,"))
                // Rewritten through relay (no raw upstream audio_3 URLs leaked to Cast receiver).
                assertFalse(repaired.contains("$base/hls/media/audio_3_"))
                assertTrue(repaired.lineSequence().any { it.startsWith("http://127.0.0.1:") })
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test fun nonMasterSegment403TriggersRefreshCallbackWithoutSubstitutingMasterBytesAndMatchesHostCaseInsensitively() {
        val refreshCount = java.util.concurrent.atomic.AtomicInteger(0)
        val callbackReceived = java.util.concurrent.atomic.AtomicReference<NativePlaybackRequest?>(null)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when (path) {
                "/master.m3u8" -> {
                    val cookie = exchange.requestHeaders.getFirst("Cookie")
                    assertEquals("session=case", cookie)
                    val body = "#EXTM3U\n#EXTINF:4.0,\nexpired_seg.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "/expired_seg.ts" -> exchange.sendResponseHeaders(403, -1)
                else -> exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        upstream.start()
        try {
            val req = NativePlaybackRequest("$base/master.m3u8", "application/x-mpegURL", "https://player.example/", "Aliflix", "session=case", "Test", 0, true)
            val refreshedReq = req.copy(url = "$base/fresh_master.m3u8")
            CastStreamRelay(
                request = req,
                address = "127.0.0.1",
                onUpstreamAuthFailure = {
                    refreshCount.incrementAndGet()
                    refreshedReq
                },
                onNonMasterAuthRefreshed = { callbackReceived.set(it) },
            ).use { relay ->
                val master = URL(relay.streamUrl).readText()
                val segUrl = master.lineSequence().first { it.startsWith("http") }
                // Segment 403 must return 403 (never master playlist bytes) while triggering refresh callback once.
                val conn1 = URL(segUrl).openConnection() as HttpURLConnection
                assertEquals(403, conn1.responseCode)
                conn1.disconnect()
                assertEquals(1, refreshCount.get())
                assertEquals(refreshedReq.url, callbackReceived.get()?.url)

                // Rate-limit: immediate second 403 must NOT invoke refresh callback again.
                val conn2 = URL(segUrl).openConnection() as HttpURLConnection
                assertEquals(403, conn2.responseCode)
                conn2.disconnect()
                assertEquals(1, refreshCount.get())
            }
        } finally {
            upstream.stop(0)
        }
    }
}


