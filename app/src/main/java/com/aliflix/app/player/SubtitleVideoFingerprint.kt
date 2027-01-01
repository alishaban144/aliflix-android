package com.aliflix.app.player

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class SubtitleVideoFingerprint(val hash: String, val size: Long, val fileName: String)

/** OpenSubtitles content hash: file length plus the first and last 64 KiB, in LE words. */
internal fun subtitleVideoHash(size: Long, first: ByteArray, last: ByteArray): String {
    require(size >= 65536 && first.size == 65536 && last.size == 65536)
    var hash = size
    for (bytes in listOf(first, last)) {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.remaining() >= 8) hash += buffer.long
    }
    return java.lang.Long.toUnsignedString(hash, 16).padStart(16, '0')
}

/** Bounded range requests only; HLS/DASH manifests never masquerade as a whole-file hash. */
internal suspend fun subtitleVideoFingerprint(request: NativePlaybackRequest): SubtitleVideoFingerprint? = withContext(Dispatchers.IO) {
    if (request.mimeType !in setOf("video/mp4", "video/x-matroska", "video/webm")) return@withContext null
    fun range(start: Long, end: Long): Pair<ByteArray, Long>? {
        val initialHost = runCatching { URI(request.url).host?.lowercase() }.getOrNull()
        var currentUrl = request.url
        for (hop in 0..4) {
            val currentUri = runCatching { URI(currentUrl) }.getOrNull() ?: return null
            val scheme = currentUri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 2000; connection.readTimeout = 2000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Range", "bytes=$start-$end")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (request.userAgent.isNotBlank()) connection.setRequestProperty("User-Agent", request.userAgent)
                PlaybackNavigationPolicy.streamRequestHeaders(currentUrl, request.referer).forEach { (k, v) ->
                    connection.setRequestProperty(k, v)
                }
                val curHost = currentUri.host?.lowercase()
                if (request.cookie.isNotBlank() && curHost != null && curHost == initialHost) {
                    connection.setRequestProperty("Cookie", request.cookie)
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val loc = connection.getHeaderField("Location")?.trim().orEmpty()
                    if (loc.isBlank() || hop == 4) return null
                    currentUrl = currentUri.resolve(loc).toString()
                    continue
                }
                if (code != 206) return null
                val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(connection.getHeaderField("Content-Range").orEmpty()) ?: return null
                if (match.groupValues[1].toLong() != start || match.groupValues[2].toLong() != end) return null
                val bytes = ByteArray(65536)
                connection.inputStream.use { input ->
                    var count = 0
                    while (count < bytes.size) {
                        val read = input.read(bytes, count, bytes.size - count)
                        if (read < 0) return null
                        count += read
                    }
                    if (input.read() != -1) return null
                }
                return bytes to match.groupValues[3].toLong()
            } finally { connection.disconnect() }
        }
        return null
    }
    try {
        val first = range(0, 65535) ?: return@withContext null
        ensureActive()
        if (first.second < 65536) return@withContext null
        val last = range(first.second - 65536, first.second - 1) ?: return@withContext null
        if (first.second != last.second) return@withContext null
        SubtitleVideoFingerprint(subtitleVideoHash(first.second, first.first, last.first), first.second,
            URI(request.url).path.substringAfterLast('/').take(240))
    } catch (_: Exception) { ensureActive(); null }
}

/** Local OpenSubtitles content hash via bounded FileChannel reads (first & last 64 KiB). */
internal suspend fun subtitleVideoFingerprint(
    context: Context,
    request: NativePlaybackRequest,
): SubtitleVideoFingerprint? {
    if (!request.isLocalMedia) return subtitleVideoFingerprint(request)
    return withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse(request.url)
            val fileName = request.localFileName
                .ifBlank { uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty() }
                .take(240)
            when (uri.scheme?.lowercase()) {
                "file" -> {
                    val file = uri.path?.let(::File)?.takeIf(File::isFile) ?: return@withContext null
                    FileInputStream(file).use { input ->
                        fingerprintFromChannel(input.channel, file.length(), fileName)
                    }
                }
                "content" -> {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        FileInputStream(afd.fileDescriptor).use { input ->
                            val channel = input.channel
                            val totalSize = afd.length.takeIf { it > 0L } ?: channel.size()
                            val baseOffset = afd.startOffset.coerceAtLeast(0L)
                            fingerprintFromChannel(channel, totalSize, fileName, baseOffset)
                        }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            ensureActive()
            null
        }
    }
}

private fun fingerprintFromChannel(
    channel: FileChannel,
    size: Long,
    fileName: String,
    baseOffset: Long = 0L,
): SubtitleVideoFingerprint? {
    if (size < 65536L) return null
    val first = readExact(channel, baseOffset, 65536) ?: return null
    val last = readExact(channel, baseOffset + size - 65536L, 65536) ?: return null
    return SubtitleVideoFingerprint(subtitleVideoHash(size, first, last), size, fileName)
}

private fun readExact(channel: FileChannel, offset: Long, count: Int): ByteArray? {
    val bytes = ByteArray(count)
    val buffer = ByteBuffer.wrap(bytes)
    var position = offset
    while (buffer.hasRemaining()) {
        val read = channel.read(buffer, position)
        if (read < 0) return null
        position += read
    }
    return bytes
}
