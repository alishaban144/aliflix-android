@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import org.json.JSONObject

const val PUNKFLIX_REFERER = "https://player.vidcine.net/"
const val PUNKFLIX_ORIGIN = "https://player.vidcine.net"
const val VIXSRC_BASE = "https://vixsrc.to"
const val DIRECT_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

private val ISO_LANG_GROUPS: List<Set<String>> = listOf(
    setOf("en", "eng"),
    setOf("de", "ger", "deu"),
    setOf("ko", "kor"),
    setOf("ja", "jpn"),
    setOf("fr", "fre", "fra"),
    setOf("es", "spa"),
    setOf("it", "ita"),
    setOf("pt", "por"),
    setOf("ru", "rus"),
    setOf("zh", "zho", "chi"),
    setOf("ar", "ara"),
    setOf("hi", "hin"),
    setOf("te", "tel"),
    setOf("ta", "tam"),
    setOf("tr", "tur"),
    setOf("nl", "dut", "nld"),
    setOf("pl", "pol"),
    setOf("sv", "swe"),
    setOf("da", "dan"),
    setOf("no", "nor"),
    setOf("fi", "fin"),
    setOf("id", "ind"),
    setOf("th", "tha"),
    setOf("vi", "vie"),
)

private val hlsLanguageAttrRegex = Regex("""LANGUAGE="([^"]+)"""", RegexOption.IGNORE_CASE)
private val hlsDefaultAttrRegex = Regex("""DEFAULT=(YES|NO)""", RegexOption.IGNORE_CASE)
private val hlsAutoSelectAttrRegex = Regex("""AUTOSELECT=(YES|NO)""", RegexOption.IGNORE_CASE)
private val vixMasterUrlRegex = Regex("""url\s*:\s*['"]([^'"]+)['"]""")
private val vixTokenRegex = Regex("""['"]token['"]\s*:\s*['"]([^'"]+)['"]""")
private val vixExpiresRegex = Regex("""['"]expires['"]\s*:\s*['"]([^'"]+)['"]""")
private val vixCanPlayFhdRegex = Regex("""window\.canPlayFHD\s*=\s*true\b""")
private val vixSubsAttrRegex = Regex(""",?\s*SUBTITLES="[^"]*"""", RegexOption.IGNORE_CASE)
private val vixStreamInfLeadingCommaRegex = Regex("""#EXT-X-STREAM-INF:\s*,\s*""", RegexOption.IGNORE_CASE)
private val partialSubRegex = Regex("""\b(forced|foreign|non[-_\s]?english|signs|songs|only)\b""", RegexOption.IGNORE_CASE)

fun languageMatches(candidate: String, originalLanguage: String): Boolean {
    val c = candidate.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    val o = originalLanguage.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    if (c.isBlank() || o.isBlank()) return false
    if (c == o) return true
    return ISO_LANG_GROUPS.any { c in it && o in it }
}

data class DirectSubtitleTrack(
    val url: String,
    val rawLanguage: String,
    val title: String,
    val hearingImpaired: Boolean = false,
)

data class DirectStreamResult(
    val url: String,
    val mimeType: String,
    val referer: String,
    val matchesOriginalAudio: Boolean,
    val hasExplicitAudioMetadata: Boolean,
    val audioLanguages: List<String> = emptyList(),
    val subtitles: List<DirectSubtitleTrack> = emptyList(),
    val durationMs: Long = 0L,
)

fun parsePunkflixJson(jsonText: String, originalLanguage: String): DirectStreamResult? {
    val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
    val streamObj = root.optJSONObject("stream") ?: return null
    val url = streamObj.optString("hls").ifBlank { streamObj.optString("original") }.trim()
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val audioArr = root.optJSONArray("audio")
    val langs = if (audioArr != null) {
        (0 until audioArr.length()).mapNotNull { i ->
            audioArr.optJSONObject(i)?.optString("language")?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotBlank() }
        }
    } else emptyList()
    val normOrig = originalLanguage.trim().lowercase(Locale.ROOT)
    val matchesOriginal = normOrig.isBlank() || normOrig == "und" || langs.isEmpty() ||
        langs.any { it == "und" || languageMatches(it, normOrig) }
    val subArr = root.optJSONArray("subtitles")
    val subtitles = if (subArr != null) {
        (0 until subArr.length()).mapNotNull { i ->
            val sub = subArr.optJSONObject(i) ?: return@mapNotNull null
            val subUrl = sub.optString("url").trim()
            val subUri = runCatching { URI(subUrl) }.getOrNull() ?: return@mapNotNull null
            if (subUri.scheme != "https" || subUri.host.isNullOrBlank() || subUri.userInfo != null) return@mapNotNull null
            val rawLang = sub.optString("language").trim()
            if (rawLang.isBlank()) return@mapNotNull null
            val title = sub.optString("title").ifBlank { sub.optString("label") }.trim()
            if (partialSubRegex.containsMatchIn(title) || partialSubRegex.containsMatchIn(subUrl)) return@mapNotNull null
            val hi = Regex("""\b(hi|sdh|cc|hearing\s*impaired)\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)
            DirectSubtitleTrack(subUrl, rawLang, title, hi)
        }.distinctBy { it.url }
    } else emptyList()
    return DirectStreamResult(
        url = url,
        mimeType = "application/x-mpegURL",
        referer = PUNKFLIX_REFERER,
        matchesOriginalAudio = matchesOriginal,
        hasExplicitAudioMetadata = langs.any { it != "und" },
        audioLanguages = langs,
        subtitles = subtitles,
        durationMs = root.optLong("duration_ms", 0L).coerceAtLeast(0L),
    )
}

fun parseVixSrcMasterUrl(embedHtml: String): String? {
    val idx = embedHtml.indexOf("window.masterPlaylist")
    if (idx < 0) return null
    val slice = embedHtml.substring(idx, minOf(embedHtml.length, idx + 800))
    val rawUrl = vixMasterUrlRegex.find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val token = vixTokenRegex.find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val expires = vixExpiresRegex.find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val canPlayFhd = vixCanPlayFhdRegex.containsMatchIn(embedHtml)
    val sep = if ('?' in rawUrl) '&' else '?'
    val encToken = URLEncoder.encode(token, "UTF-8")
    val encExpires = URLEncoder.encode(expires, "UTF-8")
    return "$rawUrl${sep}token=$encToken&expires=$encExpires${if (canPlayFhd) "&h=1" else ""}"
}

/**
 * Rewrites VixSrc's `#EXT-X-MEDIA:TYPE=AUDIO` declarations so the original language is DEFAULT=YES.
 * Returns `(rewrittenPlaylist, matchesOriginalAudio)`.
 *
 * When a VixSrc master contains NO `#EXT-X-MEDIA:TYPE=AUDIO` lines (muxed single-audio copy),
 * VixSrc's default catalog language is Italian unless original matches Italian.
 * Use [hasVixSrcAudioTracks] to distinguish verified matches from muxed untagged copies.
 */
fun hasVixSrcAudioTracks(playlist: String): Boolean =
    playlist.lineSequence().any {
        val clean = it.trimStart()
        clean.startsWith("#EXT-X-MEDIA:", ignoreCase = true) && clean.contains("TYPE=AUDIO", ignoreCase = true)
    }

fun rewriteVixSrcMasterAudio(playlist: String, originalLanguage: String): Pair<String, Boolean> {
    val normOrig = originalLanguage.trim().lowercase(Locale.ROOT)
    if (normOrig.isBlank() || normOrig == "und" || languageMatches("it", normOrig)) {
        return playlist to true
    }
    val lines = playlist.split('\n')
    var matchIdx = -1
    for (i in lines.indices) {
        val clean = lines[i].trim()
        if (!clean.startsWith("#EXT-X-MEDIA:", ignoreCase = true) || !clean.contains("TYPE=AUDIO", ignoreCase = true)) continue
        val lang = hlsLanguageAttrRegex.find(clean)?.groupValues?.get(1).orEmpty()
        if (languageMatches(lang, normOrig)) {
            matchIdx = i
            break
        }
    }
    if (matchIdx < 0) return playlist to false
    val out = ArrayList<String>(lines.size)
    for (i in lines.indices) {
        val line = lines[i]
        val cr = if (line.endsWith('\r')) "\r" else ""
        val clean = line.trimEnd('\r')
        if (!clean.trimStart().startsWith("#EXT-X-MEDIA:", ignoreCase = true) || !clean.contains("TYPE=AUDIO", ignoreCase = true)) {
            out.add(line)
            continue
        }
        val updated = if (i == matchIdx) {
            var next = if (hlsDefaultAttrRegex.containsMatchIn(clean)) {
                hlsDefaultAttrRegex.replace(clean, "DEFAULT=YES")
            } else "$clean,DEFAULT=YES"
            next = if (hlsAutoSelectAttrRegex.containsMatchIn(next)) {
                hlsAutoSelectAttrRegex.replace(next, "AUTOSELECT=YES")
            } else "$next,AUTOSELECT=YES"
            next
        } else {
            hlsDefaultAttrRegex.replace(clean, "DEFAULT=NO")
        }
        out.add(updated + cr)
    }
    return out.joinToString("\n") to true
}

/** Strip broken relative #EXT-X-MEDIA:TYPE=SUBTITLES entries and dangling SUBTITLES= attrs from Punkflix masters. */
fun stripPunkflixBrokenSubtitles(playlist: String): String {
    if (!playlist.contains("SUBTITLES", ignoreCase = true)) return playlist
    val lines = playlist.lines()
    var changed = false
    val filtered = ArrayList<String>(lines.size)
    for (line in lines) {
        val clean = line.trimStart()
        if (clean.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
            clean.contains("TYPE=SUBTITLES", ignoreCase = true)
        ) {
            changed = true
            continue
        }
        if (clean.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) &&
            clean.contains("SUBTITLES=", ignoreCase = true)
        ) {
            val updated = line
                .replace(vixSubsAttrRegex, "")
                .replace(vixStreamInfLeadingCommaRegex, "#EXT-X-STREAM-INF:")
            if (updated != line) changed = true
            filtered += updated
        } else {
            filtered += line
        }
    }
    return if (!changed) playlist else filtered.joinToString("\n")
}

@UnstableApi
class PunkflixPlaylistSanitizerDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var buffered: ByteArrayInputStream? = null
    private var resolvedUri: Uri? = null
    private var resolvedHeaders: Map<String, List<String>> = emptyMap()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        upstreamOpen = true
        val len = upstream.open(dataSpec)
        resolvedUri = upstream.uri ?: dataSpec.uri
        resolvedHeaders = upstream.responseHeaders
        val uriText = (resolvedUri ?: dataSpec.uri).toString()
        val isMaster = dataSpec.position == 0L &&
            (len <= 1_000_000L || len == C.LENGTH_UNSET.toLong()) &&
            (uriText.contains(".m3u8", ignoreCase = true) || resolvedHeaders.entries.any { (k, v) ->
                k.equals("Content-Type", true) && v.any { it.contains("mpegurl", true) }
            })
        if (!isMaster) return len
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = upstream.read(buf, 0, buf.size)
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        upstreamOpen = false
        runCatching { upstream.close() }
        val raw = out.toByteArray()
        val text = raw.toString(Charsets.UTF_8)
        val clean = stripPunkflixBrokenSubtitles(text)
        val finalBytes = if (clean == text) raw else clean.toByteArray(Charsets.UTF_8)
        buffered = ByteArrayInputStream(finalBytes)
        return finalBytes.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        return buffered?.read(buffer, offset, length) ?: upstream.read(buffer, offset, length)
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
}

/**
 * Bounded LRU in-memory manifest/init-segment cache shared by Phone and TV so rewritten
 * VixSrc master playlists and pre-probed HLS manifests start immediately without re-fetching.
 */
class InMemoryManifestCache(
    private val maxEntries: Int = 32,
    private val maxTotalBytes: Int = 4 * 1024 * 1024,
    private val ttlMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Entry(
        val finalUrl: String,
        val bytes: ByteArray,
        val contentType: String,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(maxEntries, 0.75f, true)
    private var totalBytes = 0

    fun put(requestedUrl: String, finalUrl: String, bytes: ByteArray, contentType: String = "") {
        if (requestedUrl.isBlank() || bytes.isEmpty() || bytes.size > maxTotalBytes) return
        val copy = bytes.copyOf()
        val expires = nowMs() + ttlMs
        synchronized(lock) {
            pruneExpiredLocked(nowMs())
            entries.remove(requestedUrl)?.let { old -> totalBytes -= old.bytes.size }
            while ((entries.size >= maxEntries || totalBytes + copy.size > maxTotalBytes) && entries.isNotEmpty()) {
                val it = entries.entries.iterator()
                val oldest = it.next()
                totalBytes -= oldest.value.bytes.size
                it.remove()
            }
            entries[requestedUrl] = Entry(finalUrl.ifBlank { requestedUrl }, copy, contentType, expires)
            totalBytes += copy.size
        }
    }

    fun get(requestedUrl: String): Entry? {
        if (requestedUrl.isBlank()) return null
        val now = nowMs()
        synchronized(lock) {
            val entry = entries[requestedUrl] ?: return null
            if (now >= entry.expiresAtMs) {
                entries.remove(requestedUrl)
                totalBytes -= entry.bytes.size
                return null
            }
            return entry
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            totalBytes = 0
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (now >= entry.expiresAtMs) {
                totalBytes -= entry.bytes.size
                it.remove()
            }
        }
    }

    companion object {
        val shared = InMemoryManifestCache()
    }
}

@UnstableApi
class CachedPlaylistDataSource(
    private val upstream: DataSource,
    private val cache: InMemoryManifestCache = InMemoryManifestCache.shared,
) : DataSource {
    private var buffered: ByteArrayInputStream? = null
    private var resolvedUri: Uri? = null
    private var resolvedHeaders: Map<String, List<String>> = emptyMap()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
            val hit = cache.get(dataSpec.uri.toString())
            if (hit != null) {
                buffered = ByteArrayInputStream(hit.bytes)
                resolvedUri = Uri.parse(hit.finalUrl)
                resolvedHeaders = if (hit.contentType.isNotBlank()) {
                    mapOf("Content-Type" to listOf(hit.contentType))
                } else {
                    emptyMap()
                }
                return hit.bytes.size.toLong()
            }
        }
        upstreamOpen = true
        return upstream.open(dataSpec)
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
}

/**
 * Universal retry policy shared across Phone and TV streaming providers:
 * - Retries transient HTTP (408, 429, 500, 502, 503, 504) and socket/IO drops up to 6x (300ms..2.5s).
 * - Fails fast on expired signed URLs (401, 403, 410) so the player refreshes or fails over quickly.
 * - Marks 502/504 and socket errors eligible for variant fallback.
 */
@UnstableApi
open class UniversalLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    private fun isTransientSocketOrPlaylistError(error: Throwable?): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is EOFException ||
                cur is SocketException ||
                cur is SocketTimeoutException ||
                cur is InterruptedIOException ||
                cur is HlsPlaylistTracker.PlaylistStuckException
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    override fun isEligibleForFallback(exception: IOException): Boolean {
        val code = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return code in setOf(502, 504) || isTransientSocketOrPlaylistError(exception) || super.isEligibleForFallback(exception)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (dataType == C.DATA_TYPE_MEDIA) 6 else 4

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (code in setOf(401, 403, 410)) return C.TIME_UNSET
        if (info.errorCount > 6) return C.TIME_UNSET
        if (isTransientSocketOrPlaylistError(info.exception)) {
            return (300L shl (info.errorCount - 1).coerceIn(0, 3)).coerceAtMost(2_500L)
        }
        if (code != null && code !in setOf(408, 429, 500, 502, 503, 504)) {
            return super.getRetryDelayMsFor(info)
        }
        return (300L shl (info.errorCount - 1).coerceIn(0, 3)).coerceAtMost(2_500L)
    }
}
