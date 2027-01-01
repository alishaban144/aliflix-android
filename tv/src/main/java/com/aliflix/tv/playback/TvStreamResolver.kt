package com.aliflix.tv.playback

import android.app.Activity
import android.os.SystemClock
import com.aliflix.app.player.CineJoyHlsProbe
import com.aliflix.app.player.EmbedFamily
import com.aliflix.app.player.nativeEmbedRoutes
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.fetch
import com.aliflix.tv.data.fetchWithFinalUrl
import com.aliflix.tv.data.readResponse
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class TvProviderCandidate(
    val label: String,
    val embedUrl: String,
    val referer: String,
    val parentUrl: String? = null,
)

internal fun tvRoutes(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> {
    val series = media.type == TvMediaType.TV
    val id = media.id
    val s = season.coerceAtLeast(1)
    val e = episode.coerceAtLeast(1)
    val route = if (series) "tv/$id/$s/$e" else "movie/$id"
    val arrow = "https://arrowtv.net/"
    val watch = if (series) "tv/$id?season=$s&episode=$e" else route
    fun routes(family: EmbedFamily, name: String, ref: String, entry: String?) =
        nativeEmbedRoutes(family, route, entry).map { (mirror, url) ->
            TvProviderCandidate("$name / $mirror", url, ref, entry?.takeUnless { it == url })
        }
    val arrowRoutes = routes(EmbedFamily.ARROW, "ArrowTV", arrow, "${arrow}watch/$watch")
    val moviepire = routes(EmbedFamily.MOVIEPIRE, "Moviepire", "https://moviepire.ru/",
        "https://moviepire.ru/watch/$id" + if (series) "?s=$s&e=$e" else "")
    val tail = listOfNotNull(
        arrowRoutes.firstOrNull { it.label.endsWith("Direct") },
        moviepire.firstOrNull { it.label.endsWith("2Embed") },
        TvProviderCandidate("Movy", "https://www.movy.sc/$route?play=true", "https://www.movy.sc/"),
    )
    return listOfNotNull(
        TvProviderCandidate("Flixer", "https://flixer.gd/watch/$route", "https://flixer.gd/"),
        TvProviderCandidate("Atlantic", "https://atlantic.bz/embed/$route", "https://atlantic.bz/"),
        moviepire.firstOrNull { it.label.endsWith("Mist") },
        moviepire.firstOrNull { it.label.endsWith("Peach") },
        moviepire.firstOrNull { it.label.endsWith("Nero") },
        moviepire.firstOrNull { it.label.endsWith("VidLink") },
        moviepire.firstOrNull { it.label.endsWith("Mistify") },
        moviepire.firstOrNull { it.label.endsWith("VidZee") },
        arrowRoutes.firstOrNull { it.label.endsWith("Cinezo") },
        arrowRoutes.firstOrNull { it.label.endsWith("VidCine") },
    ).plus(arrowRoutes).plus(moviepire)
        .filterNot { candidate -> tail.any { it.embedUrl == candidate.embedUrl } }
        .plus(tail)
        .distinctBy { it.embedUrl }
}

internal fun isVideoPlaylist(raw: String): Boolean =
    com.aliflix.app.player.PlaybackNavigationPolicy.isVideoPlaylistUrl(raw)

internal fun tvNonOriginalAudioWaitMs(constrained: Boolean): Long =
    if (constrained) 12_000L else 9_000L

/** Waits up to [waitMs] for an original-audio stream; returns true only if fallback should still emit. */
internal suspend fun awaitNonOriginalAudioFallback(
    waitMs: Long,
    isResolved: () -> Boolean,
    pollMs: Long = 200L,
    pause: suspend (Long) -> Unit = { delay(it) },
): Boolean {
    var waited = 0L
    while (!isResolved() && waited < waitMs) {
        val step = minOf(pollMs, waitMs - waited)
        pause(step)
        waited += step
    }
    return !isResolved()
}

internal suspend fun <T> attemptOrNull(block: suspend () -> T): T? = try {
    block()
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

internal fun firstHlsVariantUrl(masterUrl: String, playlistBody: String): String? =
    hlsVariantUrls(masterUrl, playlistBody).firstOrNull()

private val streamInfBandwidthRegex = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
private val streamInfResolutionRegex = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
private val mediaUriAttrRegex = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)
private val mapLineRegex = Regex("""^#EXT-X-MAP:.*URI="([^"]+)"""", RegexOption.IGNORE_CASE)
private val keyLineRegex = Regex("""^#EXT-X-KEY:.*METHOD=AES-128.*URI="([^"]+)"""", RegexOption.IGNORE_CASE)
private val extinfDurationRegex = Regex("""#EXTINF:([0-9]+(?:\.[0-9]+)?)""")

internal fun hlsMediaPlaylistDurationMs(playlistBody: String): Long {
    var totalSeconds = 0.0
    for (match in extinfDurationRegex.findAll(playlistBody)) {
        val sec = match.groupValues[1].toDoubleOrNull() ?: continue
        if (sec > 0.0 && sec < 3_600.0) totalSeconds += sec
    }
    return (totalSeconds * 1_000.0).toLong()
}

internal fun tvExpectedDurationRangeMs(runtimeMinutes: Int): LongRange? {
    if (runtimeMinutes < 15) return null
    val expected = runtimeMinutes * 60_000L
    val tolerance = maxOf(180_000L, expected * 25L / 100L)
    return (expected - tolerance).coerceAtLeast(10_000L)..(expected + tolerance)
}

private fun hlsVariantUrls(
    masterUrl: String,
    playlistBody: String,
    preferLowBitrate: Boolean = false,
): List<String> {
    val base = runCatching { URI(masterUrl) }.getOrNull() ?: return emptyList()
    data class Variant(val url: String, val bandwidth: Long, val height: Int)
    val found = mutableListOf<Variant>()
    var pendingBandwidth = Long.MAX_VALUE
    var pendingHeight = 0
    var expectUri = false
    for (raw in playlistBody.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
            expectUri = true
            pendingBandwidth = streamInfBandwidthRegex.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE
            pendingHeight = streamInfResolutionRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            continue
        }
        if (!expectUri || line.isEmpty() || line.startsWith("#")) continue
        expectUri = false
        val resolved = runCatching { base.resolve(line) }.getOrNull()
            ?.takeIf { it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null }
            ?.toString() ?: continue
        found += Variant(resolved, pendingBandwidth, pendingHeight)
    }
    val distinct = found.distinctBy { it.url }
    val ordered = if (preferLowBitrate) {
        distinct.sortedWith(
            compareBy<Variant>(
                { if (it.height in 1..720) 0 else 1 },
                { it.bandwidth },
            ),
        )
    } else {
        distinct
    }
    return ordered.take(4).map { it.url }
}

private fun defaultHlsAudioUrl(masterUrl: String, playlistBody: String): String? {
    val base = runCatching { URI(masterUrl) }.getOrNull() ?: return null
    val audioLines = playlistBody.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) && it.contains("TYPE=AUDIO", ignoreCase = true) }
        .toList()
    if (audioLines.isEmpty()) return null
    val chosen = audioLines.firstOrNull { it.contains("DEFAULT=YES", ignoreCase = true) }
        ?: audioLines.firstOrNull { it.contains("AUTOSELECT=YES", ignoreCase = true) }
        ?: audioLines.first()
    val rawUri = mediaUriAttrRegex.find(chosen)?.groupValues?.get(1) ?: return null
    return runCatching { base.resolve(rawUri) }.getOrNull()
        ?.takeIf { it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null }
        ?.toString()
}

private fun firstSegmentUrl(playlistUrl: String, playlistBody: String): String? {
    val base = runCatching { URI(playlistUrl) }.getOrNull() ?: return null
    val line = playlistBody.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        ?: return null
    return runCatching { base.resolve(line) }.getOrNull()
        ?.takeIf { it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null }
        ?.toString()
}

private fun extractInitAndKeyUrls(playlistUrl: String, playlistBody: String): List<String> {
    val base = runCatching { URI(playlistUrl) }.getOrNull() ?: return emptyList()
    val out = mutableListOf<String>()
    for (raw in playlistBody.lineSequence()) {
        val line = raw.trim()
        val match = mapLineRegex.find(line) ?: keyLineRegex.find(line) ?: continue
        val resolved = runCatching { base.resolve(match.groupValues[1]) }.getOrNull()
            ?.takeIf { it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null }
            ?.toString() ?: continue
        out += resolved
        if (out.size >= 2) break
    }
    return out.distinct()
}

internal suspend fun preProbeStreamWithClient(
    http: OkHttpClient,
    stream: TvStream,
    cache: TvManifestCache? = null,
    preferLowBitrateVariant: Boolean = false,
    expectedDurationRangeMs: LongRange? = null,
): Boolean = withContext(Dispatchers.IO) {
    attemptOrNull {
        val isMp4 = stream.mime == "video/mp4" || stream.url.substringBefore('?').endsWith(".mp4", true)
        val isCineJoy = stream.referer == CINEJOY_REFERER_URL
        fun buildReq(
            url: String,
            mode: com.aliflix.app.player.StreamHeaderMode = com.aliflix.app.player.PlaybackNavigationPolicy.preferredStreamHeaderMode(url, stream.referer),
            rangeHeader: String? = null,
        ): Request {
            val builder = Request.Builder().url(url)
                .header("User-Agent", stream.userAgent.ifBlank {
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
                })
            com.aliflix.app.player.PlaybackNavigationPolicy.streamRequestHeadersForMode(stream.referer, mode)
                .forEach { (k, v) -> builder.header(k, v) }
            if (stream.cookie.isNotBlank() && URI(url).host.equals(URI(stream.url).host, true)) {
                builder.header("Cookie", stream.cookie)
            }
            if (rangeHeader != null) builder.header("Range", rangeHeader)
            return builder.build()
        }

        suspend fun <T> withAdaptiveHeaders(
            url: String,
            finalUrlOf: (T) -> String? = { null },
            block: suspend (com.aliflix.app.player.StreamHeaderMode) -> T,
        ): T {
            val modes = com.aliflix.app.player.PlaybackNavigationPolicy.fallbackStreamHeaderModes(url, stream.referer)
            var firstError: Exception? = null
            for ((index, mode) in modes.withIndex()) {
                try {
                    val value = block(mode)
                    if (index > 0) {
                        com.aliflix.app.player.PlaybackNavigationPolicy.rememberStreamHeaderMode(url, mode, stream.referer)
                        val resolvedFinal = finalUrlOf(value)
                        if (!resolvedFinal.isNullOrBlank() && resolvedFinal != url) {
                            com.aliflix.app.player.PlaybackNavigationPolicy.rememberStreamHeaderMode(resolvedFinal, mode, stream.referer)
                        }
                    }
                    return value
                } catch (error: java.io.IOException) {
                    val retryable = error.message == "HTTP 403" || error.message == "HTTP 429"
                    if (!retryable) throw error
                    if (firstError == null) firstError = error
                    if (index == modes.lastIndex) throw firstError
                }
            }
            throw firstError ?: java.io.IOException("No header mode succeeded")
        }

        suspend fun adaptiveFetch(url: String, limit: Int): Pair<String, ByteArray> =
            withAdaptiveHeaders(url, finalUrlOf = { it.first }) { mode ->
                http.fetchWithFinalUrl(buildReq(url, mode), limit = limit)
            }

        suspend fun prefetchAux(playlistUrl: String, playlistBody: String): Boolean {
            val auxUrls = extractInitAndKeyUrls(playlistUrl, playlistBody)
            var verifiedInit = false
            if (cache != null && auxUrls.isNotEmpty()) {
                withTimeoutOrNull(1_200L) {
                    coroutineScope {
                        auxUrls.map { auxUrl ->
                            async {
                                attemptOrNull {
                                    if (cache.get(auxUrl) == null) {
                                        val (finalAux, auxBytes) = adaptiveFetch(auxUrl, limit = 512 * 1024)
                                        cache.put(auxUrl, finalAux, auxBytes)
                                    }
                                    true
                                } == true
                            }
                        }.awaitAll().any { it }
                    }
                }?.let { verifiedInit = it }
            }
            return verifiedInit
        }

        suspend fun verifyCineJoyFirstSegment(playlistUrl: String, playlistBody: String): Boolean {
            if (!isCineJoy) return true
            val seg = firstSegmentUrl(playlistUrl, playlistBody) ?: return false
            return attemptOrNull {
                withTimeoutOrNull(1_500L) {
                    withAdaptiveHeaders(seg) { mode ->
                        http.readResponse(buildReq(seg, mode, rangeHeader = "bytes=0-63")) { response ->
                            val type = response.header("Content-Type").orEmpty().lowercase()
                            !type.startsWith("text/") && !type.contains("json") && response.body?.contentLength() != 0L
                        }
                    }
                } == true
            } == true
        }

        if (isMp4) {
            withAdaptiveHeaders(stream.url) { mode ->
                http.readResponse(buildReq(stream.url, mode, rangeHeader = "bytes=0-1023")) { response ->
                    val type = response.header("Content-Type").orEmpty().lowercase()
                    !type.startsWith("text/") && !type.contains("json") && response.body?.contentLength() != 0L
                }
            }
        } else {
            val cachedMaster = cache?.get(stream.url)
            val (finalUrl, bytes) = if (cachedMaster != null) {
                cachedMaster.finalUrl to cachedMaster.bytes
            } else {
                val fetched = adaptiveFetch(stream.url, limit = 512 * 1024)
                cache?.put(stream.url, fetched.first, fetched.second, "application/vnd.apple.mpegurl")
                fetched
            }
            val trimmed = bytes.toString(Charsets.UTF_8).trimStart()
            if (!trimmed.startsWith("#EXTM3U")) return@attemptOrNull false
            if (trimmed.contains("#EXTINF:")) {
                if (expectedDurationRangeMs != null && trimmed.contains("#EXT-X-ENDLIST", ignoreCase = true)) {
                    val durMs = hlsMediaPlaylistDurationMs(trimmed)
                    if (durMs > 30_000L && durMs !in expectedDurationRangeMs) return@attemptOrNull false
                }
                val verifiedInit = prefetchAux(finalUrl, trimmed)
                return@attemptOrNull if (isCineJoy && !verifiedInit) {
                    verifyCineJoyFirstSegment(finalUrl, trimmed)
                } else {
                    true
                }
            }
            val variants = hlsVariantUrls(finalUrl, trimmed, preferLowBitrate = preferLowBitrateVariant)
            if (variants.isEmpty()) return@attemptOrNull false
            val audioUrl = defaultHlsAudioUrl(finalUrl, trimmed)
            coroutineScope {
                val audioJob = if (audioUrl != null && cache != null) {
                    async {
                        attemptOrNull {
                            val (finalAudio, audioBytes) = adaptiveFetch(audioUrl, limit = 256 * 1024)
                            val audioText = audioBytes.toString(Charsets.UTF_8).trimStart()
                            if (audioText.startsWith("#EXTM3U")) {
                                cache.put(audioUrl, finalAudio, audioBytes, "application/vnd.apple.mpegurl")
                                prefetchAux(finalAudio, audioText)
                            }
                        }
                    }
                } else null

                suspend fun probeVariant(variant: String): Boolean {
                    val fetched = attemptOrNull {
                        val (finalVar, varBytes) = adaptiveFetch(variant, limit = 256 * 1024)
                        val body = varBytes.toString(Charsets.UTF_8).trimStart()
                        if (!body.startsWith("#EXTM3U") || !body.contains("#EXTINF:")) return@attemptOrNull null
                        if (expectedDurationRangeMs != null && body.contains("#EXT-X-ENDLIST", ignoreCase = true)) {
                            val durMs = hlsMediaPlaylistDurationMs(body)
                            if (durMs > 30_000L && durMs !in expectedDurationRangeMs) return@attemptOrNull null
                        }
                        cache?.put(variant, finalVar, varBytes, "application/vnd.apple.mpegurl")
                        finalVar to body
                    } ?: return false
                    val verifiedInit = prefetchAux(fetched.first, fetched.second)
                    return if (isCineJoy && !verifiedInit) {
                        verifyCineJoyFirstSegment(fetched.first, fetched.second)
                    } else {
                        true
                    }
                }

                val checks = variants.take(2).map { variant -> async { probeVariant(variant) } }
                val remaining = checks.toMutableList()
                var ok = false
                while (remaining.isNotEmpty() && !ok) {
                    val (completed, passed) = kotlinx.coroutines.selects.select<Pair<Deferred<Boolean>, Boolean>> {
                        remaining.forEach { d -> d.onAwait { res -> d to res } }
                    }
                    remaining.remove(completed)
                    ok = passed
                }
                if (ok) {
                    checks.forEach { it.cancel() }
                    audioJob?.let { withTimeoutOrNull(450L) { it.await() }; it.cancel() }
                    true
                } else {
                    val tailOk = variants.drop(2).any { variant -> probeVariant(variant) }
                    audioJob?.cancel()
                    tailOk
                }
            }
        }
    } == true
}

private const val CINEJOY_REFERER_URL = "https://cinejoy.pk/"

class TvStreamResolver(private val context: Activity) {
    private val web = TvWebResolver(context)
    private val profile by lazy { TvDeviceProfile.get(context) }
    private val http = TvPlaybackHttp.client
    private val cineJoyHttp = TvPlaybackHttp.cineJoyClient
    private val directCatalogs = TvDirectCatalogs(http)
    private val webGate by lazy { Semaphore(profile.webViewConcurrency) }
    private val preparingState = MutableStateFlow(false)
    private val streamSubtitles = java.util.concurrent.ConcurrentHashMap<String, List<com.aliflix.tv.data.TvSubtitleOption>>()
    @Volatile private var lastSuccess = ""
    @Volatile private var cachedCineJoyServers: Pair<Long, List<String>>? = null
    private val encDecLock = Any()
    private var encDecFailures = 0
    private var encDecOpenUntilMs = 0L

    private fun isEncDecCircuitOpen(): Boolean = synchronized(encDecLock) {
        val now = System.currentTimeMillis()
        if (encDecOpenUntilMs > now) true else {
            if (encDecOpenUntilMs > 0L) {
                encDecOpenUntilMs = 0L
                encDecFailures = 0
            }
            false
        }
    }

    private fun recordEncDecSuccess() = synchronized(encDecLock) {
        encDecFailures = 0
        encDecOpenUntilMs = 0L
    }

    private fun recordEncDecFailure() = synchronized(encDecLock) {
        encDecFailures++
        if (encDecFailures >= 2) {
            encDecOpenUntilMs = System.currentTimeMillis() + 90_000L
        }
    }

    fun streamSubtitlesFor(streamUrl: String): List<com.aliflix.tv.data.TvSubtitleOption> =
        if (streamUrl.isBlank()) emptyList() else streamSubtitles[streamUrl].orEmpty()

    init {
        TvProviderHealth.initialize(context)
    }

    fun setPreparing(active: Boolean) {
        preparingState.value = active
    }

    fun prewarmWebView() {
        web.prewarm()
    }

    fun clearCaches() {
        TvManifestCache.shared.clear()
        streamSubtitles.clear()
        web.clearPrewarmed()
    }

    fun record(label: String, success: Boolean, elapsedMs: Long = 1_500L, embedUrl: String = "", titleKey: String = "") {
        if (success) {
            TvProviderHealth.store.recordSuccess(label, elapsedMs, embedUrl, titleKey)
            lastSuccess = label
        } else {
            TvProviderHealth.store.recordFailure(label, embedUrl = embedUrl, titleKey = titleKey)
        }
    }

    private fun rank(label: String, preferred: String?, embedUrl: String = "", titleKey: String = ""): Long =
        TvProviderHealth.store.rankScore(label, preferred, lastSuccess, embedUrl, titleKey)

    internal suspend fun preProbeStream(
        stream: TvStream,
        preferLowBitrate: Boolean = false,
        expectedDurationRangeMs: LongRange? = null,
    ): Boolean = preProbeStreamWithClient(
        http,
        stream,
        cache = TvManifestCache.shared,
        preferLowBitrateVariant = preferLowBitrate,
        expectedDurationRangeMs = expectedDurationRangeMs,
    )

    // Only the player can establish success. Discovery hits are provisional.
    fun candidates(
        media: TvMedia,
        season: Int,
        episode: Int,
        preferredProvider: String?,
        lowQuality: Boolean,
        excluded: Set<String>,
        excludedFamilies: Set<String> = emptySet(),
        enrichMedia: (suspend (TvMedia) -> TvMedia)? = null,
    ): Flow<Pair<String, TvStream>> = channelFlow {
        fun isExcluded(label: String): Boolean =
            label in excluded || tvProviderFamily(label) in excludedFamilies
        val titleKey = if (media.type == TvMediaType.TV) "${media.key}:s$season:e$episode" else media.key
        val preferLow = lowQuality || profile.isConstrainedTv
        val emittedAny = AtomicBoolean(false)
        val originalAudioHit = CompletableDeferred<Unit>()
        val fastPhaseDone = CompletableDeferred<Unit>()
        val punkflixMissed = AtomicBoolean(false)
        val fastCount = (if (!isExcluded("Punkflix")) 1 else 0) + (if (!isExcluded("VixSrc")) 1 else 0)
        val fastRemaining = AtomicInteger(fastCount)
        if (fastCount == 0) fastPhaseDone.complete(Unit)

        fun finishFastProvider() {
            if (fastRemaining.decrementAndGet() <= 0) {
                fastPhaseDone.complete(Unit)
            }
        }

        suspend fun awaitWebViewSlotReady() {
            withTimeoutOrNull(if (profile.isConstrainedTv) 5_500L else 1_400L) { fastPhaseDone.await() }
            preparingState.first { !it }
            if (emittedAny.get()) {
                delay(if (profile.isConstrainedTv) 2_500L else 300L)
                preparingState.first { !it }
            }
        }

        // TMDB routes already have their identity. Only metadata-dependent
        // lookups should wait for enrichment.
        val metadata = async(Dispatchers.IO) {
            if ((media.year.isBlank() || media.imdbId.isBlank()) && enrichMedia != null) {
                attemptOrNull { withTimeoutOrNull(1_500L) { enrichMedia(media) } } ?: media
            } else media
        }

        // PHASE 1A: Punkflix pure-HTTP direct HLS (~100-300ms, zero WebView!)
        if (!isExcluded("Punkflix")) {
            launch(Dispatchers.IO) {
                var fastReleased = false
                fun releaseFast() {
                    if (!fastReleased) {
                        fastReleased = true
                        finishFastProvider()
                    }
                }
                try {
                    val started = SystemClock.elapsedRealtime()
                    val hit = attemptOrNull {
                        withTimeoutOrNull(4_500L) { directCatalogs.resolvePunkflix(media, season, episode) }
                    }
                    if (hit != null && preProbeStream(hit.stream, preferLowBitrate = preferLow)) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        val expectedMin = if (media.type == TvMediaType.TV) 0 else {
                            media.runtimeMinutes.takeIf { it > 0 }
                                ?: attemptOrNull { withTimeoutOrNull(800L) { metadata.await().runtimeMinutes } } ?: 0
                        }
                        val expectedRange = tvExpectedDurationRangeMs(expectedMin)
                        val durationMismatch = expectedRange != null && hit.durationMs > 0L && hit.durationMs !in expectedRange
                        if (durationMismatch) {
                            android.util.Log.i(
                                "AliflixTvResolve",
                                "Punkflix duration_mismatch actualMs=${hit.durationMs} expectedRange=$expectedRange — preferring uncut copy",
                            )
                            if (!profile.isConstrainedTv) releaseFast()
                            val waitUntil = SystemClock.elapsedRealtime() + if (profile.isConstrainedTv) 5_000L else 8_000L
                            while (!emittedAny.get() && SystemClock.elapsedRealtime() < waitUntil) {
                                delay(200L)
                            }
                            if (emittedAny.get()) return@launch
                        }
                        if (!hit.matchesOriginalAudio) {
                            // Unblock WebView & parallel original-audio fast providers before falling back to dubbed Punkflix.
                            releaseFast()
                            if (!awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(profile.isConstrainedTv), emittedAny::get)) {
                                return@launch
                            }
                        } else {
                            originalAudioHit.complete(Unit)
                        }
                        emittedAny.set(true)
                        if (hit.subtitles.isNotEmpty()) {
                            streamSubtitles[hit.stream.url] = hit.subtitles
                        }
                        android.util.Log.i("AliflixTvResolve", "Punkflix OK ${elapsed}ms origAudio=${hit.matchesOriginalAudio} subs=${hit.subtitles.size} durMs=${hit.durationMs}")
                        send("Punkflix" to hit.stream)
                    } else {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        punkflixMissed.set(true)
                        android.util.Log.i("AliflixTvResolve", "Punkflix MISS ${elapsed}ms")
                    }
                } finally {
                    releaseFast()
                }
            }
        }

        // PHASE 1B: VixSrc pure-HTTP direct HLS (~550-800ms, multi-bitrate 480p/720p + multi-audio!)
        if (!isExcluded("VixSrc")) {
            launch(Dispatchers.IO) {
                var fastReleased = false
                fun releaseFast() {
                    if (!fastReleased) {
                        fastReleased = true
                        finishFastProvider()
                    }
                }
                try {
                    val started = SystemClock.elapsedRealtime()
                    val hit = attemptOrNull {
                        withTimeoutOrNull(5_000L) {
                            directCatalogs.resolveVixSrc(media, season, episode, TvManifestCache.shared)
                        }
                    }
                    if (hit != null && preProbeStream(hit.stream, preferLowBitrate = preferLow)) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        if (hit.matchesOriginalAudio) {
                            originalAudioHit.complete(Unit)
                            emittedAny.set(true)
                            android.util.Log.i("AliflixTvResolve", "VixSrc OK ${elapsed}ms origAudio=true")
                            send("VixSrc" to hit.stream)
                        } else {
                            // Unblock WebView providers immediately so original-language sources can win
                            // before falling back to an unverified/dubbed VixSrc track.
                            releaseFast()
                            if (awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(profile.isConstrainedTv), emittedAny::get)) {
                                emittedAny.set(true)
                                android.util.Log.i("AliflixTvResolve", "VixSrc OK ${elapsed}ms origAudio=false")
                                send("VixSrc" to hit.stream)
                            }
                        }
                    } else {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        android.util.Log.i("AliflixTvResolve", "VixSrc MISS ${elapsed}ms")
                    }
                } finally {
                    releaseFast()
                }
            }
        }

        // PHASE 1C: Filmo direct HTTP (Movies — zero WebView, fast VOE HLS/MP4!)
        if (media.type == TvMediaType.MOVIE && !isExcluded("Filmo")) {
            launch(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                val hit = attemptOrNull { withTimeoutOrNull(9_000L) { directCatalogs.resolveFilmo(metadata.await()) } }
                val elapsed = SystemClock.elapsedRealtime() - started
                if (hit != null && preProbeStream(hit.stream, preferLowBitrate = preferLow)) {
                    if (hit.matchesOriginalAudio) {
                        originalAudioHit.complete(Unit)
                        emittedAny.set(true)
                        android.util.Log.i("AliflixTvResolve", "Filmo OK ${elapsed}ms origAudio=true")
                        send("Filmo" to hit.stream)
                    } else {
                        if (awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(profile.isConstrainedTv), emittedAny::get)) {
                            emittedAny.set(true)
                            android.util.Log.i("AliflixTvResolve", "Filmo OK ${elapsed}ms origAudio=false")
                            send("Filmo" to hit.stream)
                        }
                    }
                } else {
                    android.util.Log.i("AliflixTvResolve", "Filmo MISS ${elapsed}ms")
                    record("Filmo", false, titleKey = titleKey)
                }
            }
        }

        // PHASE 1C-TV: Serienstream pure-HTTP VOE (TV Series — zero WebView, skips verification gates cleanly!)
        if (media.type == TvMediaType.TV && !isExcluded("Serienstream")) {
            launch(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                val hit = attemptOrNull {
                    withTimeoutOrNull(9_000L) { directCatalogs.resolveSerienstream(metadata.await(), season, episode) }
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                if (hit != null && preProbeStream(hit.stream, preferLowBitrate = preferLow)) {
                    if (hit.matchesOriginalAudio) {
                        originalAudioHit.complete(Unit)
                        emittedAny.set(true)
                        android.util.Log.i("AliflixTvResolve", "Serienstream OK ${elapsed}ms origAudio=true")
                        send("Serienstream" to hit.stream)
                    } else if (awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(profile.isConstrainedTv), emittedAny::get)) {
                        emittedAny.set(true)
                        android.util.Log.i("AliflixTvResolve", "Serienstream OK ${elapsed}ms origAudio=false")
                        send("Serienstream" to hit.stream)
                    }
                } else {
                    android.util.Log.i("AliflixTvResolve", "Serienstream MISS ${elapsed}ms")
                }
            }
        }

        // PHASE 1D: AniWorld direct HTTP & Miruro fallback (Japanese Anime TV)
        if (media.isJapaneseAnimeTv()) {
            if (!isExcluded("AniWorld")) {
                launch(Dispatchers.IO) {
                    val started = SystemClock.elapsedRealtime()
                    val (directStream, fallbackEmbed) = attemptOrNull {
                        withTimeoutOrNull(10_000L) { directCatalogs.resolveAniWorld(metadata.await(), season, episode) }
                    } ?: (null to null)
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (directStream != null && preProbeStream(directStream, preferLowBitrate = preferLow)) {
                        emittedAny.set(true)
                        android.util.Log.i("AliflixTvResolve", "AniWorld OK ${elapsed}ms")
                        send("AniWorld" to directStream)
                    } else if (fallbackEmbed != null && !isExcluded(fallbackEmbed.label)) {
                        android.util.Log.i("AliflixTvResolve", "AniWorld EMBED ${elapsed}ms")
                        awaitWebViewSlotReady()
                        webGate.withPermit {
                            val hit = attemptOrNull { web.resolve(listOf(fallbackEmbed), 6_500L) { preProbeStream(it, preferLow) } }
                            if (hit != null) {
                                emittedAny.set(true)
                                send(hit)
                            }
                        }
                    } else {
                        android.util.Log.i("AliflixTvResolve", "AniWorld MISS ${elapsed}ms")
                        record("AniWorld", false, titleKey = titleKey)
                    }
                }
            }
            if (!isExcluded("Miruro")) {
                launch(Dispatchers.IO) {
                    val miruro = attemptOrNull { withTimeoutOrNull(7_000L) { directCatalogs.resolveMiruroEmbed(media, season, episode) } }
                    if (miruro != null && !isExcluded(miruro.label)) {
                        awaitWebViewSlotReady()
                        webGate.withPermit {
                            val started = SystemClock.elapsedRealtime()
                            val hit = attemptOrNull { web.resolve(listOf(miruro), 6_500L) { preProbeStream(it, preferLow) } }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (hit != null) {
                                emittedAny.set(true)
                                android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                                send(hit)
                            } else {
                                android.util.Log.i("AliflixTvResolve", "Miruro MISS ${elapsed}ms")
                                record("Miruro", false, embedUrl = miruro.embedUrl, titleKey = titleKey)
                            }
                        }
                    }
                }
            }
        }

        // PHASE 2A: HiMovies / CineGo direct HTTP lookup (ALL titles — prioritized early for Indian titles!)
        if (!isExcluded("HiMovies") || !isExcluded("CineGo")) {
            launch(Dispatchers.IO) {
                if (!media.isIndianTitle()) {
                    withTimeoutOrNull(1_800L) { fastPhaseDone.await() }
                }
                val embeds = attemptOrNull { withTimeoutOrNull(9_000L) { directCatalogs.resolveCatalogueEmbeds(metadata.await(), season, episode) } }
                    .orEmpty().filterNot { isExcluded(it.label) }
                for (cand in embeds.take(4)) {
                    launch {
                        val embedHost = runCatching { URI(cand.embedUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
                        if (embedHost == "vixsrc.to") {
                            val started = SystemClock.elapsedRealtime()
                            val directHit = attemptOrNull {
                                withTimeoutOrNull(5_000L) {
                                    directCatalogs.resolveVixSrc(
                                        media = metadata.await(),
                                        season = season,
                                        episode = episode,
                                        manifestCache = TvManifestCache.shared,
                                        embedUrlOverride = cand.embedUrl,
                                        labelOverride = cand.label,
                                    )
                                }
                            }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (directHit != null && preProbeStream(directHit.stream, preferLowBitrate = preferLow)) {
                                if (directHit.matchesOriginalAudio ||
                                    awaitNonOriginalAudioFallback(tvNonOriginalAudioWaitMs(profile.isConstrainedTv), emittedAny::get)
                                ) {
                                    if (directHit.matchesOriginalAudio) originalAudioHit.complete(Unit)
                                    emittedAny.set(true)
                                    android.util.Log.i("AliflixTvResolve", "${directHit.label} DIRECT_VIX OK ${elapsed}ms")
                                    send(directHit.label to directHit.stream)
                                }
                                return@launch
                            }
                        }
                        awaitWebViewSlotReady()
                        webGate.withPermit {
                            val started = SystemClock.elapsedRealtime()
                            val hit = attemptOrNull { web.resolve(listOf(cand), 6_500L) { preProbeStream(it, preferLow) } }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (hit != null) {
                                emittedAny.set(true)
                                android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                                send(hit)
                            } else {
                                android.util.Log.i("AliflixTvResolve", "${cand.label} MISS ${elapsed}ms")
                                record(cand.label, false, embedUrl = cand.embedUrl, titleKey = titleKey)
                            }
                        }
                    }
                }
            }
        }

        // PHASE 1E/2B: CineJoy serialized (Semaphore(1)) with circuit breaker + direct WebView fallback.
        if (!isExcluded("CineJoy")) launch(Dispatchers.IO) {
            withTimeoutOrNull(900L) { fastPhaseDone.await() }
            if (emittedAny.get()) {
                preparingState.first { !it }
                delay(400L)
            }
            if (isEncDecCircuitOpen()) {
                val route = if (media.type == TvMediaType.TV) "tv/${media.id}/${season.coerceAtLeast(1)}/${episode.coerceAtLeast(1)}" else "movie/${media.id}"
                val webCand = TvProviderCandidate("CineJoy", "https://cinejoy.pk/watch/$route", CINEJOY_REFERER)
                awaitWebViewSlotReady()
                webGate.withPermit {
                    preparingState.first { !it }
                    val hit = attemptOrNull { web.resolve(listOf(webCand), 9_000L) { preProbeStream(it, preferLow) } }
                    if (hit != null) {
                        emittedAny.set(true)
                        send(hit)
                    }
                }
                return@launch
            }
            val gate = Semaphore(1)
            val requested = mutableSetOf<String>()
            val webFallbackStarted = AtomicBoolean(false)
            fun orderedServers(names: List<String>) = names.distinct()
                .filterNot { isExcluded("CineJoy / $it") }
                .sortedBy { rank("CineJoy / $it", preferredProvider, titleKey = titleKey) }
            fun enqueue(servers: List<String>) {
                for (server in servers.take(6)) {
                    if (!requested.add(server)) continue
                    val label = "CineJoy / $server"
                    launch {
                        gate.withPermit {
                            if (isEncDecCircuitOpen()) {
                                if (webFallbackStarted.compareAndSet(false, true)) {
                                    val route = if (media.type == TvMediaType.TV) "tv/${media.id}/${season.coerceAtLeast(1)}/${episode.coerceAtLeast(1)}" else "movie/${media.id}"
                                    val webCand = TvProviderCandidate("CineJoy", "https://cinejoy.pk/watch/$route", CINEJOY_REFERER)
                                    awaitWebViewSlotReady()
                                    webGate.withPermit {
                                        preparingState.first { !it }
                                        val hit = attemptOrNull { web.resolve(listOf(webCand), 9_000L) { preProbeStream(it, preferLow) } }
                                        if (hit != null) {
                                            emittedAny.set(true)
                                            send(hit)
                                        }
                                    }
                                }
                                return@withPermit
                            }
                            preparingState.first { !it }
                            val started = SystemClock.elapsedRealtime()
                            val stream = attemptOrNull {
                                withTimeoutOrNull(7_000L) { resolveCineJoyServer(media, season, episode, server, lowQuality) }
                            }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (stream == null || !preProbeStream(stream, preferLowBitrate = preferLow)) {
                                android.util.Log.i("AliflixTvResolve", "$label MISS ${elapsed}ms")
                                record(label, false, titleKey = titleKey)
                            } else {
                                emittedAny.set(true)
                                android.util.Log.i("AliflixTvResolve", "$label OK ${elapsed}ms")
                                send(label to stream)
                            }
                        }
                    }
                }
            }
            val known = CINEJOY_FALLBACK_SERVERS + cachedCineJoyServers?.second.orEmpty()
            enqueue(orderedServers(known))
            val live = withTimeoutOrNull(2_000L) { fetchCineJoyServers() }.orEmpty()
            if (live.isNotEmpty()) enqueue(orderedServers(live + known))
        }

        // PHASE 2C: WebView fallback queue — NEVER spawns Chromium while Phase 1 runs or Media3 prepares.
        val queueLock = Any()
        val queue = tvRoutes(media, season, episode)
            .filterNot { isExcluded(it.label) }
            .sortedBy { rank(it.label, preferredProvider, it.embedUrl, titleKey) }
            .toMutableList()
        val discovery = async(Dispatchers.IO) {
            if (isExcluded("Ramoflix")) emptyList() else attemptOrNull {
                withTimeoutOrNull(8_000L) { directCatalogs.resolveRamoflix(media, season, episode) }
            }.orEmpty().filterNot { isExcluded(it.label) }
                .take(4)
        }
        var addedMirrors = false
        var slot = 0
        fun injectMirrors(mirrors: List<TvProviderCandidate>) = synchronized(queueLock) {
            if (!addedMirrors) {
                addedMirrors = true
                val prioritized = if (punkflixMissed.get()) {
                    mirrors.sortedBy { if ("embed.vidrift.net" in it.embedUrl) 1 else 0 }
                } else {
                    mirrors
                }
                queue.addAll(0, prioritized)
            }
        }
        repeat(profile.webViewConcurrency) { worker ->
            launch {
                awaitWebViewSlotReady()
                if (worker == 1) {
                    val mirrors = withTimeoutOrNull(1_200L) { discovery.await() }
                    if (mirrors != null) injectMirrors(mirrors)
                } else if (worker > 1) {
                    delay(90L * worker)
                }
                while (isActive) {
                    awaitWebViewSlotReady()
                    val shouldWaitForDiscovery = synchronized(queueLock) {
                        !addedMirrors && (discovery.isCompleted || queue.isEmpty())
                    }
                    if (shouldWaitForDiscovery) {
                        injectMirrors(discovery.await())
                    }
                    val (first, currentSlot) = synchronized(queueLock) {
                        val item = queue.removeFirstOrNull() ?: return@synchronized null
                        item to slot++
                    } ?: break
                    val batch = listOf(first)
                    val timeout = when {
                        first.label == "Flixer" -> 9_000L
                        currentSlot < 4 -> 6_500L
                        else -> 5_000L
                    }
                    val started = SystemClock.elapsedRealtime()
                    val hit = webGate.withPermit {
                        preparingState.first { !it }
                        attemptOrNull { web.resolve(batch, timeout) { preProbeStream(it, preferLow) } }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (hit == null) {
                        android.util.Log.i("AliflixTvResolve", "${first.label} MISS ${elapsed}ms")
                        record(first.label, false, embedUrl = first.embedUrl, titleKey = titleKey)
                    } else {
                        emittedAny.set(true)
                        android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                        send(hit)
                    }
                }
            }
        }
    }.buffer(2)

    private suspend fun fetchCineJoyServers(): List<String> {
        cachedCineJoyServers?.takeIf { System.nanoTime() - it.first < 300_000_000_000L }?.let { return it.second }
        val live = attemptOrNull {
            val arr = JSONObject(httpGetText("$CINEJOY_API/servers") ?: return@attemptOrNull null)
                .optJSONArray("servers") ?: return@attemptOrNull null
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.length in 1..64 }
            }.distinct().take(32)
        }.orEmpty()
        if (live.isNotEmpty()) cachedCineJoyServers = System.nanoTime() to live
        return live.ifEmpty { CINEJOY_FALLBACK_SERVERS }
    }

    private suspend fun resolveCineJoyServer(
        media: TvMedia,
        season: Int,
        episode: Int,
        server: String,
        lowQuality: Boolean,
    ): TvStream? {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val type = if (media.type == TvMediaType.TV) "series" else "movie"
        val inner = buildString {
            append("$CINEJOY_API/?title=${enc(media.title)}&type=$type")
            media.year.trim().take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }?.let { append("&year=$it") }
            media.imdbId.takeIf { it.matches(Regex("tt[0-9]+")) }?.let { append("&imdb=$it") }
            append("&tmdb=${media.id}&server=${enc(server)}")
            if (media.type == TvMediaType.TV) append("&season=${season.coerceAtLeast(1)}&episode=${episode.coerceAtLeast(1)}")
        }
        val encPayload = withTimeoutOrNull(4_500L) { httpGetText("$CINEJOY_ENC?url=${enc(inner)}") } ?: run {
            recordEncDecFailure()
            return null
        }
        val encJson = JSONObject(encPayload)
        if (encJson.optInt("status") != 200) return null
        val encResult = encJson.getJSONObject("result")
        val rawBytes = base64UrlDecode(encResult.getString("data"))
        val stateObj = encResult.getJSONObject("state")

        val gReq = Request.Builder().url("$CINEJOY_API/g")
            .post(rawBytes.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val encrypted = cineJoyHttp.fetch(gReq)
        val decBody = JSONObject().put("text", Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted))
            .put("state", stateObj).toString()
        val decReq = Request.Builder().url(CINEJOY_DEC)
            .post(decBody.toRequestBody("application/json".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val decBytes = withTimeoutOrNull(4_500L) { attemptOrNull { cineJoyHttp.fetch(decReq) } } ?: run {
            recordEncDecFailure()
            return null
        }
        val decJson = JSONObject(decBytes.toString(Charsets.UTF_8))
        if (decJson.optInt("status") != 200) return null
        recordEncDecSuccess()
        val streams = decJson.optJSONObject("result")?.optJSONObject("data")?.optJSONArray("stream") ?: return null
        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val stType = item.optString("type").lowercase()
            if (stType.isNotBlank() && stType != "hls" && stType != "m3u8") continue
            val playlistUrl = item.optString("playlist").ifBlank { item.optString("url") }
            if (!playlistUrl.startsWith("https://") && !playlistUrl.startsWith("http://")) continue
            val body = httpGetText(playlistUrl) ?: continue
            if (!body.trimStart().startsWith("#EXTM3U")) continue
            TvManifestCache.shared.put(playlistUrl, playlistUrl, body.toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl")
            val manifest = runCatching { CineJoyHlsProbe.master(playlistUrl, body) }.getOrNull()
            val hasVariants = manifest != null && manifest.video.isNotEmpty()
            val hasSegments = body.lineSequence().any { it.startsWith("#EXTINF:") }
            if (!hasVariants && !hasSegments) continue
            val video = manifest?.let { CineJoyHlsProbe.preferredVideos(it.video, lowQuality).firstOrNull() }
            return TvStream(
                url = playlistUrl,
                mime = "application/x-mpegURL",
                referer = CINEJOY_REFERER,
                userAgent = CINEJOY_UA,
                videoWidth = video?.width ?: 0,
                videoHeight = video?.height ?: 0,
            )
        }
        return null
    }

    private suspend fun httpGetText(url: String): String? = attemptOrNull {
        val req = Request.Builder().url(url)
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        cineJoyHttp.fetch(req).toString(Charsets.UTF_8)
    }

    private fun base64UrlDecode(raw: String): ByteArray {
        var padded = raw.trim()
        val rem = padded.length % 4
        if (rem > 0) padded += "=".repeat(4 - rem)
        return Base64.getUrlDecoder().decode(padded)
    }

    private companion object {
        const val CINEJOY_REFERER = CINEJOY_REFERER_URL
        const val CINEJOY_API = "https://api.wing.st"
        const val CINEJOY_ENC = "https://enc-dec.app/api/enc-cinejoy"
        const val CINEJOY_DEC = "https://enc-dec.app/api/dec-cinejoy"
        const val CINEJOY_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        val CINEJOY_FALLBACK_SERVERS = listOf("Solara", "Nebula", "Light", "Lisbon", "Sirius", "Polaris")
    }
}
