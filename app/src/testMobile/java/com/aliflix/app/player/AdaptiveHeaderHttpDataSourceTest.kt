@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.net.Uri
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AdaptiveHeaderHttpDataSourceTest {
    @Before
    fun resetBefore() {
        PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
    }

    @After
    fun resetAfter() {
        PlaybackNavigationPolicy.clearLearnedStreamHeaderModes()
    }

    private class StubUpstreamFactory(
        private val handler: (DataSpec) -> ByteArray,
    ) : DataSource.Factory {
        val seenHeaders = mutableListOf<Map<String, String>>()

        override fun createDataSource(): DataSource = object : BaseDataSource(true) {
            private var payload: ByteArray = ByteArray(0)
            private var offset = 0
            private var openUri: Uri? = null

            override fun open(dataSpec: DataSpec): Long {
                seenHeaders += dataSpec.httpRequestHeaders
                payload = handler(dataSpec)
                offset = 0
                openUri = dataSpec.uri
                return payload.size.toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (this.offset >= payload.size) return -1
                val count = minOf(length, payload.size - this.offset)
                System.arraycopy(payload, this.offset, buffer, offset, count)
                this.offset += count
                return count
            }

            override fun getUri(): Uri? = openUri

            override fun close() {
                openUri = null
            }
        }
    }

    private fun httpError(code: Int, spec: DataSpec) =
        HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            IOException("HTTP $code"),
            emptyMap(),
            spec,
            ByteArray(0),
        )

    @Test
    fun fallsBackFromFullRefererToOriginOnlyToNoRefererAndCachesWinningMode() {
        val upstream = StubUpstreamFactory { spec ->
            val referer = spec.httpRequestHeaders["Referer"]
            when (referer) {
                "https://embed.example/watch/14024" -> throw httpError(429, spec)
                "https://embed.example/" -> throw httpError(403, spec)
                null -> "ok-bytes".toByteArray()
                else -> error("Unexpected referer: $referer")
            }
        }
        val factory = AdaptiveHeaderHttpDataSource.Factory(upstream) { "https://embed.example/watch/14024" }
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("https://strict-cdn.example/hls/master.m3u8"))
            .setHttpRequestHeaders(mapOf("Cookie" to "sid=123", "Range" to "bytes=0-7"))
            .build()

        val ds1 = factory.createDataSource()
        val len = ds1.open(spec)
        assertEquals(8L, len)
        val out = ByteArray(8)
        assertEquals(8, ds1.read(out, 0, 8))
        assertEquals("ok-bytes", String(out))
        ds1.close()

        assertEquals(3, upstream.seenHeaders.size)
        assertEquals("https://embed.example/watch/14024", upstream.seenHeaders[0]["Referer"])
        assertEquals("https://embed.example", upstream.seenHeaders[0]["Origin"])
        assertEquals("https://embed.example/", upstream.seenHeaders[1]["Referer"])
        assertEquals("https://embed.example", upstream.seenHeaders[1]["Origin"])
        assertNull(upstream.seenHeaders[2]["Referer"])
        assertNull(upstream.seenHeaders[2]["Origin"])
        // Non-Referer headers must survive every retry untouched.
        upstream.seenHeaders.forEach { headers ->
            assertEquals("sid=123", headers["Cookie"])
            assertEquals("bytes=0-7", headers["Range"])
        }
        assertEquals(
            StreamHeaderMode.NO_REFERER,
            PlaybackNavigationPolicy.preferredStreamHeaderMode("https://strict-cdn.example/hls/seg0.ts"),
        )

        // Second open on same host must go directly to NO_REFERER in 1 attempt.
        upstream.seenHeaders.clear()
        val ds2 = factory.createDataSource()
        assertEquals(8L, ds2.open(spec.withUri(Uri.parse("https://strict-cdn.example/hls/seg0.ts"))))
        ds2.close()
        assertEquals(1, upstream.seenHeaders.size)
        assertNull(upstream.seenHeaders.single()["Referer"])
    }

    @Test
    fun doesNotRetryNonAuthErrorsAndRethrowsWhenAllModesFail() {
        val notFoundUpstream = StubUpstreamFactory { spec -> throw httpError(404, spec) }
        val notFoundDs = AdaptiveHeaderHttpDataSource.Factory(notFoundUpstream) { "https://embed.example/watch" }
            .createDataSource()
        val spec = DataSpec.Builder().setUri(Uri.parse("https://missing.example/video.m3u8")).build()
        val ex404 = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { notFoundDs.open(spec) }
        assertEquals(404, ex404.responseCode)
        assertEquals(1, notFoundUpstream.seenHeaders.size)

        val always403Upstream = StubUpstreamFactory { spec403 -> throw httpError(403, spec403) }
        val always403Ds = AdaptiveHeaderHttpDataSource.Factory(always403Upstream) { "https://embed.example/watch" }
            .createDataSource()
        val ex403 = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { always403Ds.open(spec) }
        assertEquals(403, ex403.responseCode)
        assertEquals(3, always403Upstream.seenHeaders.size)
    }

    @Test
    fun expiredDownloadExceptionMatchesAuthAndGoneCodesOnly() {
        val spec = DataSpec.Builder().setUri(Uri.parse("https://cdn.example/video.m3u8")).build()
        org.junit.Assert.assertTrue(com.aliflix.app.downloads.isExpiredDownloadException(httpError(401, spec)))
        org.junit.Assert.assertTrue(com.aliflix.app.downloads.isExpiredDownloadException(RuntimeException(httpError(403, spec))))
        org.junit.Assert.assertTrue(com.aliflix.app.downloads.isExpiredDownloadException(httpError(410, spec)))
        org.junit.Assert.assertFalse(com.aliflix.app.downloads.isExpiredDownloadException(httpError(404, spec)))
        org.junit.Assert.assertFalse(com.aliflix.app.downloads.isExpiredDownloadException(httpError(500, spec)))
        org.junit.Assert.assertFalse(com.aliflix.app.downloads.isExpiredDownloadException(IOException("connection reset")))
    }

    @Test
    fun remembersWinningHeaderModeOnPostRedirectFinalHost() {
        val redirectingUpstream = object : DataSource.Factory {
            override fun createDataSource(): DataSource = object : BaseDataSource(true) {
                private var finalUri: Uri? = null
                private var sent = false

                override fun open(dataSpec: DataSpec): Long {
                    if (dataSpec.httpRequestHeaders["Referer"] != null) {
                        throw httpError(403, dataSpec)
                    }
                    finalUri = Uri.parse("https://cdn-redirected.example/hls/seg0.ts")
                    sent = false
                    return 2L
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (sent) return -1
                    sent = true
                    buffer[offset] = 'O'.code.toByte()
                    buffer[offset + 1] = 'K'.code.toByte()
                    return 2
                }

                override fun getUri(): Uri? = finalUri
                override fun close() { finalUri = null }
            }
        }
        val ds = AdaptiveHeaderHttpDataSource.Factory(redirectingUpstream) { "https://embed.example/watch" }
            .createDataSource()
        val entrySpec = DataSpec.Builder().setUri(Uri.parse("https://cdn-entry.example/hls/master.m3u8")).build()
        assertEquals(2L, ds.open(entrySpec))
        ds.close()
        assertEquals(
            StreamHeaderMode.NO_REFERER,
            PlaybackNavigationPolicy.preferredStreamHeaderMode("https://cdn-entry.example/hls/other.m3u8"),
        )
        assertEquals(
            StreamHeaderMode.NO_REFERER,
            PlaybackNavigationPolicy.preferredStreamHeaderMode("https://cdn-redirected.example/hls/seg1.ts"),
        )
    }

    @Test
    fun preservesDownstreamServerErrorAfterPassing403AndScopesModesByRefererOrigin() {
        val upstream = StubUpstreamFactory { spec ->
            when (spec.httpRequestHeaders["Referer"]) {
                "https://embed-a.example/watch/1" -> throw httpError(403, spec)
                "https://embed-a.example/" -> throw httpError(502, spec)
                "https://embed-b.example/watch/2" -> "ok".toByteArray()
                else -> "ok".toByteArray()
            }
        }
        val dsA = AdaptiveHeaderHttpDataSource.Factory(upstream) { "https://embed-a.example/watch/1" }.createDataSource()
        val spec = DataSpec.Builder().setUri(Uri.parse("https://shared-cdn.example/hls/seg.ts")).build()
        val thrown = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { dsA.open(spec) }
        assertEquals(502, thrown.responseCode)

        // Learn NO_REFERER for embed-a origin; embed-b origin must still start with FULL_REFERER.
        PlaybackNavigationPolicy.rememberStreamHeaderMode(
            "https://shared-cdn.example/hls/seg.ts",
            StreamHeaderMode.NO_REFERER,
            "https://embed-a.example/watch/1",
        )
        assertEquals(
            StreamHeaderMode.FULL_REFERER,
            PlaybackNavigationPolicy.preferredStreamHeaderMode("https://shared-cdn.example/hls/seg.ts", "https://embed-b.example/watch/2"),
        )
        assertEquals(
            StreamHeaderMode.NO_REFERER,
            PlaybackNavigationPolicy.preferredStreamHeaderMode("https://shared-cdn.example/hls/seg.ts", "https://embed-a.example/watch/1"),
        )
    }
}
