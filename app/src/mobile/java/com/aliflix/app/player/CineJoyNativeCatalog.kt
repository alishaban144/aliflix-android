package com.aliflix.app.player

import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder

/**
 * CineJoy serves every title through its own encrypted catalogue API instead of a
 * server-rendered watch page. The site at cinejoy.pk boots its bundle, lists its
 * servers from api.wing.st/servers, then for the chosen server encrypts a catalogue
 * URL via enc-cinejoy, posts the decoded bytes to api.wing.st/g, and decrypts the
 * reply via dec-cinejoy. The reply carries a multivariant HLS master that retains
 * every alternate audio rendition (for Dark S1E1: Track 1-4, including German).
 *
 * The previous WebView-only path loaded a single watch route and kept whichever
 * variant the embedded player fetched first. A per-title server can be missing
 * (Dark S1E1 404s on Nebula/Athens and errors on Scout/Riga) while another carries
 * it (Lisbon), and a video-only variant (video_1080p.m3u8) has no audio at all, so
 * validation failed with "No playable audio" and German never appeared. Racing the
 * catalogue servers and handing off the master fixes both, for CineJoy and as the
 * reference for every other source.
 */
internal class CineJoyApiUnavailableException(cause: Throwable? = null) :
    Exception("CineJoy API unavailable", cause)

internal object CineJoyNativeCatalog {
    const val ENTRY_BASE = "https://cinejoy.pk/"
    const val API_BASE = "https://api.wing.st"
    const val ENC_ENDPOINT = "https://enc-dec.app/api/enc-cinejoy"
    const val DEC_ENDPOINT = "https://enc-dec.app/api/dec-cinejoy"
    const val REFERER = "https://cinejoy.pk/"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private const val ENC_DEC_COOLDOWN_MS = 90_000L
    private val encDecLock = Any()
    private var encDecConsecutiveFailures = 0
    private var encDecOpenUntilMs = 0L

    private fun isEncDecCircuitOpen(): Boolean = synchronized(encDecLock) {
        val now = System.currentTimeMillis()
        if (encDecOpenUntilMs > now) true else {
            if (encDecOpenUntilMs > 0L) {
                encDecOpenUntilMs = 0L
                encDecConsecutiveFailures = 0
            }
            false
        }
    }

    private fun recordEncDecSuccess() = synchronized(encDecLock) {
        encDecConsecutiveFailures = 0
        encDecOpenUntilMs = 0L
    }

    private fun recordEncDecFailure(error: Throwable) {
        if (error is kotlinx.coroutines.CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) return
        val isOutage = error is java.net.SocketTimeoutException ||
            error is kotlinx.coroutines.TimeoutCancellationException ||
            error is java.io.IOException ||
            error.message.orEmpty().contains(Regex("HTTP\\s+5\\d\\d"))
        if (!isOutage) return
        synchronized(encDecLock) {
            encDecConsecutiveFailures++
            if (encDecConsecutiveFailures >= 2) {
                encDecOpenUntilMs = System.currentTimeMillis() + ENC_DEC_COOLDOWN_MS
            }
        }
    }

    internal fun resetCircuitBreaker() = synchronized(encDecLock) {
        encDecConsecutiveFailures = 0
        encDecOpenUntilMs = 0L
    }

    /** Live order from /servers; used when the catalogue is unreachable. */
    val FALLBACK_SERVERS = listOf("Light", "Lisbon", "Nebula", "Sirius", "Polaris")

    fun serverLabel(server: String): String = "CineJoy / $server"

    fun serverFromLabel(label: String?): String? =
        label?.takeIf { it.startsWith("CineJoy / ") }?.removePrefix("CineJoy / ")?.takeIf { it.isNotBlank() }

    /** Keep the catalogue lookup stable: TMDB year, never a full release date. */
    fun catalogueYear(raw: String?): String? {
        val year = raw.orEmpty().trim().take(4)
        return year.takeIf { it.length == 4 && it.all(Char::isDigit) }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /**
     * Mirrors the site's own lookup:
     * https://api.wing.st/?title={title}&type={movie|series}&year={year}&imdb={imdb}&tmdb={id}
     * &server={server}[&season={s}&episode={e}]
     * imdb and year are omitted when unknown; the backend resolves via TMDB.
     */
    fun innerUrl(selection: PlaybackSelection, server: String): String {
        val media = selection.media
        val type = if (media.type == MediaType.TV) "series" else "movie"
        val params = StringBuilder()
        params.append("title=").append(encode(media.title))
        params.append("&type=").append(type)
        catalogueYear(media.year)?.let { params.append("&year=").append(it) }
        media.imdbId?.takeIf { it.matches(Regex("tt\\d+")) }?.let { params.append("&imdb=").append(it) }
        params.append("&tmdb=").append(media.id)
        params.append("&server=").append(encode(server))
        if (media.type == MediaType.TV) {
            params.append("&season=").append(selection.seasonNumber ?: 1)
            params.append("&episode=").append(selection.episodeNumber ?: 1)
        }
        return "$API_BASE/?$params"
    }

    fun parseServers(payload: String): List<String> = runCatching {
        val root = JSONObject(payload)
        val array = root.optJSONArray("servers") ?: return emptyList()
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
    }.getOrDefault(emptyList())

    /** Only multivariant masters are handed to Media3; video-only variants have no audio. */
    fun isHlsMasterUrl(raw: String): Boolean {
        if (!isNativeStreamUrl(raw)) return false
        val lower = raw.lowercase()
        val path = lower.substringBefore('?').substringBefore('#')
        return path.endsWith(".m3u8")
    }

    /**
     * The decrypted reply is {status, result:{data:{stream:[{type, playlist|url, captions}]}}}.
     * HLS endpoints need not end in .m3u8 (Solara uses /content?v=...). Trust the
     * explicit HLS type here, then validate the response as a playlist in resolve.
     */
    fun parsePlaylists(decrypted: JSONObject): List<String> {
        val data = decrypted.optJSONObject("result")?.optJSONObject("data") ?: return emptyList()
        val streams = data.optJSONArray("stream") ?: return emptyList()
        return (0 until streams.length()).mapNotNull { index ->
            val item = streams.optJSONObject(index) ?: return@mapNotNull null
            val type = item.optString("type").lowercase()
            if (type.isNotBlank() && type != "hls" && type != "m3u8") return@mapNotNull null
            val candidate = item.optString("playlist").takeIf { it.isNotBlank() }
                ?: item.optString("url").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            candidate.takeIf { isNativeStreamUrl(it) && (type == "hls" || type == "m3u8" || isHlsMasterUrl(it)) }
        }.distinct()
    }

    internal fun parseCaptionOptions(decrypted: JSONObject, playlist: String): String {
        val streams=decrypted.optJSONObject("result")?.optJSONObject("data")?.optJSONArray("stream") ?: return "[]"
        val result=org.json.JSONArray()
        for(index in 0 until streams.length()) {
            val stream=streams.optJSONObject(index) ?: continue
            if(stream.optString("playlist").ifBlank { stream.optString("url") }!=playlist)continue
            val captions=stream.optJSONArray("captions") ?: continue
            for(n in 0 until minOf(captions.length(),80)) {
                val caption=captions.optJSONObject(n) ?: continue
                val raw=caption.optString("file").ifBlank { caption.optString("url").ifBlank { caption.optString("src") } }
                val language=canonicalSubtitleLanguageCode(caption.optString("language").ifBlank { caption.optString("lang").ifBlank { caption.optString("label") } })
                if(raw.isBlank() || com.aliflix.app.model.SubtitleLanguage.entries.none { it.code==language })continue
                val uri=runCatching { java.net.URI(playlist).resolve(raw) }.getOrNull() ?: continue
                if(uri.scheme!="https" || uri.host.isNullOrBlank() || uri.userInfo!=null)continue
                result.put(JSONObject().put("language",language).put("label",caption.optString("label",language)).put("file",uri.toString()))
            }
        }
        return result.toString()
    }

    private data class Playlist(val url:String,val captions:String)

    /** Reject child playlists: they omit the site's alternate audio menu. */
    fun audioTracksInMaster(manifest: String): List<String> {
        if (!manifest.lineSequence().firstOrNull()?.trim().orEmpty().startsWith("#EXTM3U") ||
            !manifest.lineSequence().any { it.startsWith("#EXT-X-STREAM-INF:") }) return emptyList()
        val audioGroups = manifest.lineSequence().filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .mapNotNull { Regex("""AUDIO="([^"]+)"""").find(it)?.groupValues?.get(1) }.toSet()
        return manifest.lineSequence().filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
            .mapNotNull { line ->
                val group = Regex("""GROUP-ID="([^"]+)"""").find(line)?.groupValues?.get(1)
                val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1)
                name?.takeIf { group in audioGroups }
            }.distinct().toList()
    }

    private suspend fun httpGet(url: String, userAgent: String): String =
        CineJoyHttp.request(url, userAgent).toString(Charsets.UTF_8)

    private suspend fun httpPostBytes(url: String, body: ByteArray, userAgent: String, json: Boolean): ByteArray =
        CineJoyHttp.request(url, userAgent, body, json)

    private fun base64UrlEncode(bytes: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun base64UrlDecode(raw: String): ByteArray {
        var padded = raw.trim()
        val remainder = padded.length % 4
        if (remainder > 0) padded += "=".repeat(4 - remainder)
        return java.util.Base64.getUrlDecoder().decode(padded)
    }

    @Volatile private var cachedServers: Pair<Long, List<String>>? = null

    suspend fun fetchServers(userAgent: String = USER_AGENT): List<String> = withContext(Dispatchers.IO) {
        cachedServers?.takeIf { System.nanoTime() - it.first < 300_000_000_000L }?.let { return@withContext it.second }
        val live = runCatching { parseServers(httpGet("$API_BASE/servers", userAgent)) }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()
        if (live.isNotEmpty()) cachedServers = System.nanoTime() to live
        live.ifEmpty { FALLBACK_SERVERS }
    }

    private suspend fun playlistsForServer(
        selection: PlaybackSelection,
        server: String,
        userAgent: String,
    ): List<Playlist> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (isEncDecCircuitOpen()) throw CineJoyApiUnavailableException()
        val inner = innerUrl(selection, server)
        val encPayload = try {
            httpGet("$ENC_ENDPOINT?url=${encode(inner)}", userAgent)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            recordEncDecFailure(error)
            throw CineJoyApiUnavailableException(error)
        }
        val enc = JSONObject(encPayload)
        check(enc.optInt("status") == 200) { enc.optString("error").takeIf { it.isNotBlank() } ?: "CineJoy encrypt failed" }
        val result = enc.getJSONObject("result")
        val data = result.getString("data")
        val state = result.getJSONObject("state")
        val raw = base64UrlDecode(data)
        val encrypted = httpPostBytes("$API_BASE/g", raw, userAgent, json = false)
        val decBody = JSONObject().put("text", base64UrlEncode(encrypted)).put("state", state).toString()
            .toByteArray(Charsets.UTF_8)
        val decPayload = try {
            httpPostBytes(DEC_ENDPOINT, decBody, userAgent, json = true)
                .toString(Charsets.UTF_8)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            recordEncDecFailure(error)
            throw CineJoyApiUnavailableException(error)
        }
        val dec = JSONObject(decPayload)
        check(dec.optInt("status") == 200) { dec.optString("error").takeIf { it.isNotBlank() } ?: "CineJoy decrypt failed" }
        recordEncDecSuccess()
        parsePlaylists(dec).map { Playlist(it,parseCaptionOptions(dec,it)) }
    }

    suspend fun refreshCaptions(selection: PlaybackSelection, serverLabel: String, request: NativePlaybackRequest): List<SubtitleTrack> {
        val server = serverFromLabel(serverLabel) ?: return emptyList()
        return playlistsForServer(selection, server, request.userAgent)
            .flatMap { request.copy(sourceSubtitleOptions = it.captions).sourceCaptionTracks(selection.source.identity.displayName) }
    }

    suspend fun resolve(
        selection: PlaybackSelection,
        positionMs: Long,
        excluded: Set<String>,
        preferredServer: String? = null,
        onServers: (List<String>) -> Unit = {},
        strictPreferredServer: Boolean = false,
        lowQuality: Boolean = false,
        userAgent: String = USER_AGENT,
        validate: suspend (NativePlaybackRequest) -> Unit = {},
        onServer: (String) -> Unit,
    ): NativePlaybackRequest = withContext(Dispatchers.IO) {
        if (strictPreferredServer) require(!preferredServer.isNullOrBlank()) { "A server is required for pinned preparation." }
        if (!strictPreferredServer && isEncDecCircuitOpen()) throw CineJoyApiUnavailableException()
        val preferred = serverFromLabel(preferredServer)
            ?: preferredServer?.takeIf { it in FALLBACK_SERVERS }
            ?: FALLBACK_SERVERS.firstOrNull { it.equals(preferredServer, ignoreCase = true) }
        // Recovery already knows the exact working server. Skip discovery so a
        // seek reconnect cannot drift onto a server with different audio.
        val live = if (strictPreferredServer) listOfNotNull(preferred)
            else withTimeoutOrNull(1_800L) { fetchServers(userAgent) } ?: FALLBACK_SERVERS
        val baseOrdered = (listOfNotNull(preferred) + live.sortedBy {
            when (it) {
                "Lisbon", "Light" -> 0
                else -> 1
            }
        }).distinct()
        val orderedServers = if (preferred != null || strictPreferredServer) baseOrdered
        else {
            val rankedLabels = ProviderHealthTracker.rankServers(com.aliflix.app.model.PlaybackProviderId.CINEJOY, baseOrdered.map(::serverLabel))
            rankedLabels.mapNotNull(::serverFromLabel)
        }
        val labels = orderedServers.map(::serverLabel)
        if (labels.isNotEmpty()) withContext(Dispatchers.Main.immediate) { onServers(labels) }
        val candidates = orderedServers.filter { serverLabel(it) !in excluded }
            .let { remaining ->
                if (strictPreferredServer) {
                    val target = requireNotNull(preferred) { "A server is required for pinned preparation." }
                    listOf(target).filter { serverLabel(it) !in excluded }
                        .takeIf { it.isNotEmpty() }
                        ?: throw IllegalStateException("Server '$preferredServer' is unavailable for this episode. Retry this episode.")
                } else if (preferred != null) {
                    remaining.sortedBy { if (it == preferred) 0 else 1 }
                } else remaining.take(6)
            }
        if (candidates.isEmpty()) throw NoNativeServersException()
        val winner = try {
            val probeParallelism = if (NetworkPlaybackProfile.current().tier == NetworkTier.SLOW) 2 else 3
            firstSuccessful(candidates.map { server -> suspend {
                currentCoroutineContext().ensureActive()
                val playlists = playlistsForServer(selection, server, userAgent)
                val entry = playlists.firstOrNull()
                    ?: throw NoNativeServersException()
                val master=entry.url
                val body = httpGet(master, userAgent)
                val manifest = CineJoyHlsProbe.master(master, body)
                // A media playlist can carry muxed audio/video without variants.
                require(manifest.video.isNotEmpty() || body.lineSequence().any { it.startsWith("#EXTINF:") }) {
                    "CineJoy did not return a media playlist"
                }
                // Do not make a single CDN probe a playback gate. Media3 owns media loading,
                // retries and audio selection; a transient 502 must not erase resume progress.
                val video = CineJoyHlsProbe.preferredVideos(manifest.video, lowQuality).firstOrNull()
                val hlsRelease = VideoReleaseParser.parseHlsMasterManifest(
                    manifest = body,
                    preferredHeight = video?.height,
                    title = selection.media.title,
                    year = selection.media.year.take(4).toIntOrNull(),
                    season = if (selection.media.type == MediaType.TV) selection.seasonNumber else null,
                    episode = if (selection.media.type == MediaType.TV) selection.episodeNumber else null,
                )
                val audioLangs = extractHlsAudioLanguages(body)
                val sourceAudio = (audioLangs.firstOrNull { languageMatches(it, selection.media.originalLanguage) }
                    ?: audioLangs.firstOrNull())
                    ?.let(::normalizedAudioLanguage).orEmpty()
                val request = NativePlaybackRequest(
                    url = master,
                    mimeType = "application/x-mpegURL",
                    referer = REFERER,
                    userAgent = userAgent,
                    cookie = "",
                    title = selection.media.title,
                    positionMs = positionMs,
                    playing = true,
                    selectionJson = selection.nativeJson(),
                    preferredVideoWidth = video?.width ?: 0,
                    preferredVideoHeight = video?.height ?: 0,
                    sourceSubtitleOptions = entry.captions,
                    sourceAudioLanguage = sourceAudio,
                    releaseInfoJson = hlsRelease?.toJson().orEmpty(),
                )
                // A foreground/preload race must verify usable media before this server wins.
                // Pinned recovery can still use the catalogue without a speculative gate.
                validate(request)
                server to request
            } }, parallelism = probeParallelism)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (isEncDecCircuitOpen() || generateSequence<Throwable>(error) { it.cause }.any { it is CineJoyApiUnavailableException }) {
                throw CineJoyApiUnavailableException(error)
            }
            throw (error as? NoNativeServersException ?: NoNativeServersException().apply { initCause(error) })
        }
        withContext(Dispatchers.Main.immediate) { onServer(serverLabel(winner.first)) }
        winner.second
    }
}
