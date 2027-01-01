package com.aliflix.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale

private val aes128MethodRegex = Regex("""METHOD\s*=\s*AES-128\b""", RegexOption.IGNORE_CASE)
private val noneMethodRegex = Regex("""METHOD\s*=\s*NONE\b""", RegexOption.IGNORE_CASE)
private val ivAttrRegex = Regex("""(?:^|,)\s*IV\s*=""", RegexOption.IGNORE_CASE)
private val mediaSequenceRegex = Regex("""^#EXT-X-MEDIA-SEQUENCE\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)

/**
 * Normalizes non-standard HLS media playlists where `#EXT-X-KEY:METHOD=AES-128` without an
 * explicit `IV=` precedes `#EXT-X-MAP`. Media3's `HlsPlaylistParser` requires an explicit `IV`
 * on encrypted initialization segments, whereas browser players implicitly derive the init IV from
 * `#EXT-X-MEDIA-SEQUENCE` while continuing to increment per-segment IVs afterwards.
 */
fun normalizeHlsMediaPlaylist(playlist: String): String {
    val withoutBom = playlist.removePrefix("\uFEFF")
    val trimmed = withoutBom.trimStart()
    if (!trimmed.startsWith("#EXTM3U") ||
        trimmed.contains("#EXT-X-STREAM-INF", ignoreCase = true) ||
        !trimmed.contains("#EXT-X-MAP:", ignoreCase = true) ||
        !aes128MethodRegex.containsMatchIn(trimmed)
    ) {
        return withoutBom
    }

    val endsWithNewline = withoutBom.endsWith('\n')
    val lines = withoutBom.split('\n').map { it.trimEnd('\r') }
    val out = ArrayList<String>(lines.size + 4)

    var mediaSequence = 0L
    var segmentOffset = 0L
    var activeAesKeyWithoutIv: String? = null
    var changed = false

    for (line in lines) {
        val clean = line.trim()
        mediaSequenceRegex.find(clean)?.let { match ->
            mediaSequence = match.groupValues[1].toLongOrNull() ?: 0L
            segmentOffset = 0L
        }

        when {
            clean.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                activeAesKeyWithoutIv = when {
                    noneMethodRegex.containsMatchIn(clean) -> null
                    ivAttrRegex.containsMatchIn(clean) -> null
                    aes128MethodRegex.containsMatchIn(clean) -> clean
                    else -> activeAesKeyWithoutIv
                }
                out.add(line)
            }

            clean.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                val activeKey = activeAesKeyWithoutIv
                if (activeKey != null) {
                    changed = true
                    val initIv = "0x%032x".format(Locale.ROOT, mediaSequence + segmentOffset)
                    if (out.lastOrNull()?.trim() == activeKey) {
                        out.removeAt(out.lastIndex)
                    }
                    out.add("$activeKey,IV=$initIv")
                    out.add(line)
                    out.add(activeKey)
                } else {
                    out.add(line)
                }
            }

            else -> {
                out.add(line)
                if (clean.isNotEmpty() && !clean.startsWith('#')) {
                    segmentOffset++
                }
            }
        }
    }

    if (!changed) return withoutBom
    val joined = out.joinToString("\n")
    return if (endsWithNewline && !joined.endsWith('\n')) "$joined\n" else joined
}

@UnstableApi
class HlsPlaylistCompatDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var buffered: ByteArrayInputStream? = null
    private var resolvedUri: Uri? = null
    private var resolvedHeaders: Map<String, List<String>> = emptyMap()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        // Mark open before delegating so close() always releases upstream even if open() throws
        // mid-handshake (for example InterruptedIOException from Loader cancellation during seek).
        upstreamOpen = true
        val upstreamLength = upstream.open(dataSpec)
        resolvedUri = upstream.uri ?: dataSpec.uri
        resolvedHeaders = upstream.responseHeaders

        val candidatePlaylist = dataSpec.position == 0L &&
            (upstreamLength <= 4_000_000L || upstreamLength == C.LENGTH_UNSET.toLong()) &&
            looksLikeHlsPlaylist(dataSpec.uri, resolvedUri, resolvedHeaders)
        if (!candidatePlaylist) return upstreamLength

        val rawBytes = readAllUpstreamBytes()
        upstreamOpen = false
        runCatching { upstream.close() }

        val text = rawBytes.toString(Charsets.UTF_8)
        val normalized = normalizeHlsMediaPlaylist(text)
        val outBytes = if (normalized === text || normalized == text) rawBytes else normalized.toByteArray(Charsets.UTF_8)
        buffered = ByteArrayInputStream(outBytes)
        return outBytes.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val stream = buffered
        if (stream != null) return stream.read(buffer, offset, length)
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = resolvedUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (buffered != null) resolvedHeaders else upstream.responseHeaders

    override fun close() {
        buffered?.close()
        buffered = null
        resolvedUri = null
        resolvedHeaders = emptyMap()
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    private fun readAllUpstreamBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val count = upstream.read(buf, 0, buf.size)
            if (count == C.RESULT_END_OF_INPUT || count < 0) break
            if (count > 0) {
                if (out.size() + count > MAX_PLAYLIST_BYTES) {
                    throw java.io.IOException("HLS playlist exceeds $MAX_PLAYLIST_BYTES byte limit")
                }
                out.write(buf, 0, count)
            }
        }
        return out.toByteArray()
    }

    private fun looksLikeHlsPlaylist(
        requested: Uri,
        finalUri: Uri?,
        headers: Map<String, List<String>>,
    ): Boolean {
        if (requested.encodedPath.orEmpty().contains(".m3u8", ignoreCase = true) ||
            finalUri?.encodedPath.orEmpty().contains(".m3u8", ignoreCase = true)
        ) {
            return true
        }
        return headers.entries.any { (name, values) ->
            name.equals("Content-Type", ignoreCase = true) &&
                values.any { it.contains("mpegurl", ignoreCase = true) }
        }
    }

    private companion object {
        const val MAX_PLAYLIST_BYTES = 4_000_000
    }
}
