package com.aliflix.app.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@UnstableApi
@RunWith(RobolectricTestRunner::class)
class HlsPlaylistCompatTest {
    @Test
    fun injectsInitIvAndPreservesPerSegmentImplicitSequenceIvsForMedia3() {
        val atlanticStyle = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:10
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-INDEPENDENT-SEGMENTS
            #EXT-X-KEY:METHOD=AES-128,URI="https://totallyacdn.fun/aws/key/940784.key?sign=abc"
            #EXT-X-MAP:URI="https://totallyacdn.fun/aws/video/940784/init_0001.png?sign=def"
            #EXTINF:10.417,
            https://totallyacdn.fun/aws/video/940784/seg_00001.jpg?sign=1
            #EXTINF:10.417,
            https://totallyacdn.fun/aws/video/940784/seg_00002.jpg?sign=2
            #EXT-X-ENDLIST
        """.trimIndent()

        val normalized = normalizeHlsMediaPlaylist(atlanticStyle)
        val parsed = HlsPlaylistParser().parse(
            Uri.parse("https://totallyacdn.fun/aws/hls/940784/video_2160p.m3u8"),
            normalized.byteInputStream(),
        ) as HlsMediaPlaylist

        assertEquals(2, parsed.segments.size)
        val initSeg = requireNotNull(parsed.segments[0].initializationSegment)
        assertEquals("0x00000000000000000000000000000000", initSeg.encryptionIV)
        assertEquals("https://totallyacdn.fun/aws/key/940784.key?sign=abc", initSeg.fullSegmentEncryptionKeyUri)

        // Subsequent segments receive Media3's incrementing sequence IVs (0, 1, ...) rather than pinned init IV.
        assertEquals("0", parsed.segments[0].encryptionIV)
        assertEquals("https://totallyacdn.fun/aws/key/940784.key?sign=abc", parsed.segments[0].fullSegmentEncryptionKeyUri)
        assertEquals("1", parsed.segments[1].encryptionIV)
        assertEquals("https://totallyacdn.fun/aws/key/940784.key?sign=abc", parsed.segments[1].fullSegmentEncryptionKeyUri)
    }

    @Test
    fun respectsNonZeroMediaSequenceAndDiscontinuityOffsets() {
        val shifted = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:5
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example/k.key"
            #EXT-X-MAP:URI="https://cdn.example/init1.mp4"
            #EXTINF:6.0,
            https://cdn.example/seg5.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-MAP:URI="https://cdn.example/init2.mp4"
            #EXTINF:6.0,
            https://cdn.example/seg6.m4s
            #EXT-X-ENDLIST
        """.trimIndent()

        val normalized = normalizeHlsMediaPlaylist(shifted)
        val parsed = HlsPlaylistParser().parse(
            Uri.parse("https://cdn.example/stream.m3u8"),
            normalized.byteInputStream(),
        ) as HlsMediaPlaylist

        assertEquals("0x00000000000000000000000000000005", parsed.segments[0].initializationSegment?.encryptionIV)
        assertEquals("0x00000000000000000000000000000006", parsed.segments[1].initializationSegment?.encryptionIV)
        assertEquals("5", parsed.segments[0].encryptionIV)
        assertEquals("6", parsed.segments[1].encryptionIV)
    }

    @Test
    fun leavesValidMastersExplicitIvsAndUnencryptedPlaylistsUntouched() {
        val master = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            video.m3u8
        """.trimIndent()
        assertEquals(master, normalizeHlsMediaPlaylist(master))

        val explicitIv = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example/k.key",IV=0x11111111111111111111111111111111
            #EXT-X-MAP:URI="https://cdn.example/init.mp4"
            #EXTINF:6.0,
            seg1.m4s
        """.trimIndent()
        assertEquals(explicitIv, normalizeHlsMediaPlaylist(explicitIv))

        val unencrypted = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="https://cdn.example/init.mp4"
            #EXTINF:6.0,
            seg1.m4s
        """.trimIndent()
        assertEquals(unencrypted, normalizeHlsMediaPlaylist(unencrypted))
        assertTrue(normalizeHlsMediaPlaylist("binary-bytes").startsWith("binary-bytes"))
    }

    @Test
    fun closesUpstreamWhenOpenThrows() {
        var closedCount = 0
        val failingUpstream = object : androidx.media3.datasource.DataSource {
            private var open = false
            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
            override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                open = true
                throw java.io.InterruptedIOException("thread interrupted")
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun getUri(): Uri? = null
            override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
            override fun close() {
                if (open) {
                    open = false
                    closedCount++
                }
            }
        }
        val source = HlsPlaylistCompatDataSource(failingUpstream)
        val spec = androidx.media3.datasource.DataSpec(Uri.parse("http://127.0.0.1/video.mkv"))
        try {
            source.open(spec)
            throw AssertionError("Expected InterruptedIOException")
        } catch (_: java.io.InterruptedIOException) {
            source.close()
        }
        assertEquals(1, closedCount)
    }
}
