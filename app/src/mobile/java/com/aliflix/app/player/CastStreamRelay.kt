package com.aliflix.app.player

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A session-scoped LAN relay. The receiver never needs browser cookies or special headers.
 * Only registered resource IDs are routable; this is not an arbitrary URL proxy. HLS playlists,
 * variants, audio, subtitles, keys and byte ranges all use the same authenticated upstream path,
 * including Atlantic AES-128 `#EXT-X-MAP` normalization, Punkflix broken-subtitle stripping,
 * CineJoy fragment 502 retry & audio playlist repair, and dynamic `403`/`429` header fallback.
 */
internal class CastStreamRelay(
    @Volatile private var request: NativePlaybackRequest,
    private val address: String,
    bindAddress: InetAddress? = null,
    private val onUpstreamAuthFailure: (() -> NativePlaybackRequest?)? = null,
    private val onNonMasterAuthRefreshed: ((NativePlaybackRequest) -> Unit)? = null,
) : Closeable {
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val server = ServerSocket(0, 16, bindAddress)
    private val routeLock = Any()
    private val targets = LinkedHashMap<String, String>(256, 0.75f, true)
    private val ids = LinkedHashMap<String, String>(256, 0.75f, true)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val permits = Semaphore(8)
    private val workers = Executors.newCachedThreadPool { task -> Thread(task, "AliflixCastRelay").apply { isDaemon = true } }
    private val masterRouteId: String
    private val lastAuthRefreshAt = AtomicLong(0L)
    val streamUrl: String
    val subtitleUrl: String get() = "http://$address:${server.localPort}/$token/subtitles.vtt"

    init {
        val registered = registerUrlAndId(request.url)
        masterRouteId = registered.first
        streamUrl = registered.second
        thread(name = "AliflixCastAccept", isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                if (!permits.tryAcquire()) { socket.close(); continue }
                clients.add(socket)
                runCatching {
                    workers.execute {
                        try { socket.use(::serve) } catch (_: Exception) {
                            // A receiver can abandon a segment during seek/quality changes.
                        } finally { clients.remove(socket); permits.release() }
                    }
                }.onFailure { clients.remove(socket); socket.close(); permits.release() }
            }
        }
    }

    fun updateSubtitles(subtitlesVtt: String) {
        request = request.copy(subtitlesVtt = subtitlesVtt)
    }

    fun updateRequest(updated: NativePlaybackRequest) {
        require(isNativeStreamUrl(updated.url))
        request = updated
        synchronized(routeLock) {
            targets[masterRouteId] = updated.url
            ids[updated.url] = masterRouteId
        }
    }

    private fun registerUrlAndId(url: String): Pair<String, String> {
        require(isNativeStreamUrl(url))
        val id = synchronized(routeLock) {
            ids[url] ?: UUID.randomUUID().toString().also { newId ->
                targets[newId] = url
                ids[url] = newId
                while (targets.size > MAX_REGISTERED_URLS) {
                    val oldest = targets.entries.firstOrNull { it.key != masterRouteId } ?: break
                    targets.remove(oldest.key)
                    ids.remove(oldest.value)
                }
            }
        }
        return id to "http://$address:${server.localPort}/$token/$id"
    }

    private fun register(url: String): String = registerUrlAndId(url).second

    internal fun transformPlaylist(text: String, req: NativePlaybackRequest): String {
        val normalized = normalizeHlsMediaPlaylist(text)
        return if (needsPunkflixSubtitleSanitizer(req.url, req.referer)) stripPunkflixBrokenSubtitles(normalized) else normalized
    }

    internal fun rewritePlaylist(text: String, baseUrl: String): String = text.lineSequence().joinToString("\n") { line ->
        if (line.isBlank()) line
        else if (!line.startsWith("#")) register(URI(baseUrl).resolve(line.trim()).toString())
        else URI_ATTR_REGEX.replace(line) { match ->
            val rawUri = match.groupValues[1].trim()
            if (rawUri.startsWith("data:", ignoreCase = true)) {
                match.value
            } else {
                "URI=\"${register(URI(baseUrl).resolve(rawUri).toString())}\""
            }
        }
    }

    private data class UpstreamResult(val connection: HttpURLConnection, val finalUrl: String, val statusCode: Int)

    private fun openWithMode(
        req: NativePlaybackRequest,
        initialUrl: String,
        head: Boolean,
        rangeHeader: String?,
        mode: StreamHeaderMode,
        noCache: Boolean,
    ): UpstreamResult {
        var connection: HttpURLConnection? = null
        var url = req.resolveStreamUrl(initialUrl)
        try {
            for (redirect in 0..5) {
                connection = URL(url).openConnection() as HttpURLConnection
                val effectiveMode = if (PlaybackNavigationPolicy.omitsRefererForStreamUrl(url)) {
                    StreamHeaderMode.NO_REFERER
                } else mode
                connection.apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    requestMethod = if (head) "HEAD" else "GET"
                    setRequestProperty("User-Agent", req.userAgent.ifBlank { DIRECT_BROWSER_UA })
                    PlaybackNavigationPolicy.streamRequestHeadersForMode(req.referer, effectiveMode).forEach { (k, v) ->
                        setRequestProperty(k, v)
                    }
                    setRequestProperty("Accept-Encoding", "identity")
                    if (noCache) setRequestProperty("Cache-Control", "no-cache")
                    if (URI(url).host.equals(URI(req.url).host, ignoreCase = true) && req.cookie.isNotBlank()) {
                        setRequestProperty("Cookie", req.cookie)
                    }
                    val looksLikePlaylist = URI(url).rawPath.orEmpty().endsWith(".m3u8", ignoreCase = true)
                    if (!looksLikePlaylist) {
                        rangeHeader?.takeIf { RANGE_REGEX.matches(it) }?.let { setRequestProperty("Range", it) }
                    }
                }
                val code = connection.responseCode
                if (code !in REDIRECT_CODES) {
                    return UpstreamResult(connection, url, code)
                }
                val location = connection.getHeaderField("Location") ?: error("Redirect without location")
                val next = URI(url).resolve(location).toString()
                require(isNativeStreamUrl(next))
                connection.disconnect()
                connection = null
                url = next
            }
            throw java.io.IOException("Too many redirects")
        } catch (error: Throwable) {
            connection?.disconnect()
            throw error
        }
    }

    private fun openAdaptiveUpstream(
        req: NativePlaybackRequest,
        targetUrl: String,
        head: Boolean,
        rangeHeader: String?,
    ): UpstreamResult {
        val isCineJoy = req.referer == CineJoyNativeCatalog.REFERER
        val isCineJoyFragment = isCineJoy && runCatching {
            val u = URI(targetUrl)
            u.host.equals(URI(req.url).host, ignoreCase = true) && u.path.orEmpty().endsWith(".html")
        }.getOrDefault(false)

        fun tryHeaderModes(urlToFetch: String, noCache: Boolean): UpstreamResult {
            val modes = PlaybackNavigationPolicy.fallbackStreamHeaderModes(urlToFetch, req.referer)
            var lastResult: UpstreamResult? = null
            for ((index, mode) in modes.withIndex()) {
                val res = openWithMode(req, urlToFetch, head, rangeHeader, mode, noCache)
                val hasRetryAfter = !res.connection.getHeaderField("Retry-After").isNullOrBlank()
                val retryable = res.statusCode == 403 || (res.statusCode == 429 && !hasRetryAfter)
                if (!retryable || index == modes.lastIndex) {
                    lastResult?.connection?.disconnect()
                    if (index > 0 && res.statusCode in 200..299) {
                        PlaybackNavigationPolicy.rememberStreamHeaderMode(urlToFetch, mode, req.referer)
                        if (res.finalUrl != urlToFetch) {
                            PlaybackNavigationPolicy.rememberStreamHeaderMode(res.finalUrl, mode, req.referer)
                        }
                    }
                    return res
                }
                lastResult?.connection?.disconnect()
                lastResult = res
            }
            return checkNotNull(lastResult)
        }

        var result = tryHeaderModes(targetUrl, noCache = false)
        if (isCineJoyFragment && result.statusCode == 502) {
            for (attempt in 1..4) {
                result.connection.disconnect()
                val sep = if ('?' in targetUrl) '&' else '?'
                val retryUrl = "$targetUrl${sep}_aliflix_retry=${System.currentTimeMillis()}-${retrySeq.incrementAndGet()}"
                result = tryHeaderModes(retryUrl, noCache = true)
                if (result.statusCode != 502) break
            }
        }
        return result
    }

    private fun fetchSmallBytes(req: NativePlaybackRequest, url: String, maxBytes: Int = 1_048_576): ByteArray {
        val result = openAdaptiveUpstream(req, url, head = false, rangeHeader = null)
        try {
            require(result.statusCode in 200..299) { "HTTP ${result.statusCode}" }
            return readBounded(result.connection.inputStream, maxBytes)
        } finally {
            result.connection.disconnect()
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray = stream.use { input ->
        val buffer = ByteArray(8192)
        val body = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(body.size() + count <= maxBytes) { "Response too large" }
            body.write(buffer, 0, count)
        }
        body.toByteArray()
    }

    private fun tryRefreshExpiredRequest(routeId: String): NativePlaybackRequest? {
        val callback = onUpstreamAuthFailure ?: return null
        val now = System.currentTimeMillis()
        val prev = lastAuthRefreshAt.get()
        if (now - prev < AUTH_REFRESH_COOLDOWN_MS || !lastAuthRefreshAt.compareAndSet(prev, now)) return null
        val refreshed = runCatching { callback() }.getOrNull()?.also(::updateRequest) ?: return null
        return if (routeId == masterRouteId) {
            refreshed
        } else {
            // Never substitute master playlist bytes into a variant/segment response;
            // notify the service so it reloads the Cast media item with the refreshed URL.
            runCatching { onNonMasterAuthRefreshed?.invoke(refreshed) }
            null
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 15_000
        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val first = input.readLine()?.takeIf { it.length < 4096 }?.split(' ') ?: return
        if (first.size != 3) return
        val headers = mutableMapOf<String, String>()
        var headerBytes = 0
        while (true) {
            val line = input.readLine() ?: return
            headerBytes += line.length
            if (headerBytes > 16_384) return
            if (line.isEmpty()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val output = BufferedOutputStream(socket.getOutputStream())
        val path = first[1].substringBefore('?')
        val prefix = "/$token/"
        if (!path.startsWith(prefix)) { send(output, 404, "text/plain", byteArrayOf()); return }
        if (first[0] == "OPTIONS") { send(output, 204, "text/plain", byteArrayOf()); return }
        if (first[0] !in setOf("GET", "HEAD")) { send(output, 405, "text/plain", byteArrayOf()); return }
        val head = first[0] == "HEAD"
        val activeReq = request
        if (path == "${prefix}subtitles.vtt") {
            send(output, 200, "text/vtt; charset=utf-8", activeReq.subtitlesVtt.toByteArray(), head)
            return
        }
        val routeId = path.removePrefix(prefix)
        val upstream = synchronized(routeLock) { targets[routeId] }
        if (upstream == null) { send(output, 404, "text/plain", byteArrayOf()); return }

        var reqForFetch = activeReq
        var targetUrl = upstream
        val cachedManifest = if (!head) InMemoryManifestCache.shared.get(targetUrl) else null
        if (cachedManifest != null) {
            val cachedText = cachedManifest.bytes.toString(Charsets.UTF_8)
            if (cachedText.trimStart().removePrefix("\uFEFF").startsWith("#EXTM3U")) {
                val transformed = transformPlaylist(cachedText, reqForFetch)
                send(output, 200, "application/vnd.apple.mpegurl", rewritePlaylist(transformed, cachedManifest.finalUrl).toByteArray())
                return
            }
        }
        var result = openAdaptiveUpstream(reqForFetch, targetUrl, head, headers["range"])
        var keepAliveReusable = false
        try {
            if (result.statusCode in setOf(401, 403, 410)) {
                val refreshed = tryRefreshExpiredRequest(routeId)
                if (refreshed != null) {
                    result.connection.disconnect()
                    reqForFetch = refreshed
                    targetUrl = refreshed.url
                    result = openAdaptiveUpstream(reqForFetch, targetUrl, head, headers["range"])
                }
            }
            val response = result.connection
            val url = result.finalUrl
            val code = result.statusCode
            val type = response.contentType ?: if (targetUrl == reqForFetch.url) reqForFetch.mimeType else "application/octet-stream"
            val playlist = type.contains("mpegurl", true) || URI(url).path.orEmpty().endsWith(".m3u8", true)

            if (!head && code == 502 && playlist && reqForFetch.referer == CineJoyNativeCatalog.REFERER &&
                CINEJOY_AUDIO_PLAYLIST_REGEX.matches(URI(url).path.orEmpty())
            ) {
                val repaired = runCatching {
                    CineJoyAudioPlaylistRepair.repair(reqForFetch.url, url) { fetchUrl ->
                        fetchSmallBytes(reqForFetch, fetchUrl)
                    }
                }.getOrNull()
                if (repaired != null) {
                    val transformed = transformPlaylist(repaired, reqForFetch)
                    send(output, 200, "application/vnd.apple.mpegurl", rewritePlaylist(transformed, url).toByteArray())
                    return
                }
            }

            if (!head && code in setOf(200, 206) && playlist) {
                val bytes = readBounded(response.inputStream, 2_097_152)
                keepAliveReusable = true
                val transformed = transformPlaylist(bytes.toString(Charsets.UTF_8), reqForFetch)
                send(output, 200, "application/vnd.apple.mpegurl", rewritePlaylist(transformed, url).toByteArray())
            } else {
                val responseHeaders = buildString {
                    append("HTTP/1.1 $code Response\r\nContent-Type: $type\r\n")
                    listOf("Content-Length", "Content-Range", "Accept-Ranges").forEach { name ->
                        response.getHeaderField(name)?.let { append("$name: $it\r\n") }
                    }
                    append(corsHeaders)
                }
                output.write(responseHeaders.toByteArray(Charsets.US_ASCII))
                if (!head) {
                    (if (code < 400) response.inputStream else response.errorStream)?.use { it.copyTo(output) }
                    keepAliveReusable = code in 200..299
                }
                output.flush()
            }
        } finally {
            if (!keepAliveReusable) result.connection.disconnect()
        }
    }

    private fun send(output: BufferedOutputStream, status: Int, type: String, bytes: ByteArray, head: Boolean = false) {
        output.write("HTTP/1.1 $status Response\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n$corsHeaders".toByteArray(Charsets.US_ASCII))
        if (!head) output.write(bytes)
        output.flush()
    }

    override fun close() {
        server.close()
        clients.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        synchronized(routeLock) {
            targets.clear()
            ids.clear()
        }
    }

    private companion object {
        const val MAX_REGISTERED_URLS = 8_192
        const val AUTH_REFRESH_COOLDOWN_MS = 30_000L
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val RANGE_REGEX = Regex("bytes=\\d*-\\d*(,\\d*-\\d*)*")
        val URI_ATTR_REGEX = Regex("URI=\"([^\"]+)\"")
        val CINEJOY_AUDIO_PLAYLIST_REGEX = Regex("/hls/[^/]+/audio_\\d+\\.m3u8")
        val retrySeq = AtomicLong()
        const val corsHeaders = "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Range\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
    }
}
