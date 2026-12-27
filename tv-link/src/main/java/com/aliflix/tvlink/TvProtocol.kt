package com.aliflix.tvlink

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

const val TV_PORT = 47475
const val TV_DISCOVERY_PORT = 47476
const val TV_NSD_SERVICE_TYPE = "_aliflixtv._tcp."
const val TV_PROTOCOL = 1
private const val MAX_FRAME = 8 * 1024 * 1024
private val hexFingerprint = Regex("[0-9a-f]{64}")
private val hexSecret = Regex("(?:[0-9a-f]{32}|[0-9a-f]{64})")
private val pinRegex = Regex("[0-9]{6}")
private val ipv4Regex = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

fun tvSecret(): String = ByteArray(32).also(SecureRandom()::nextBytes).toHex()
fun tvPairingSecret(): String = ByteArray(16).also(SecureRandom()::nextBytes).toHex()
fun tvPairingPin(): String = "%06d".format(java.util.Locale.ROOT, SecureRandom().nextInt(1_000_000))
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
fun secretsEqual(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

internal fun isLanIpv4(address: String): Boolean {
    if (!ipv4Regex.matches(address)) return false
    if (address.split('.').any { it.toIntOrNull() !in 0..255 }) return false
    val ip = runCatching { InetAddress.getByName(address) }.getOrNull() ?: return false
    return ip.isSiteLocalAddress || ip.isLinkLocalAddress
}

private fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0)
    return ByteArray(hex.length / 2) { index ->
        hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

internal fun base32Encode(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val out = StringBuilder((bytes.size * 8 + 4) / 5)
    var buffer = 0
    var bitsLeft = 0
    for (byte in bytes) {
        buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
        bitsLeft += 8
        while (bitsLeft >= 5) {
            bitsLeft -= 5
            out.append(BASE32_ALPHABET[(buffer shr bitsLeft) and 0x1F])
        }
    }
    if (bitsLeft > 0) {
        out.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
    }
    return out.toString()
}

internal fun base32Decode(value: String): ByteArray {
    if (value.isEmpty()) return ByteArray(0)
    val out = ByteArray((value.length * 5) / 8)
    var buffer = 0
    var bitsLeft = 0
    var index = 0
    for (ch in value) {
        val digit = BASE32_ALPHABET.indexOf(ch)
        require(digit >= 0) { "Invalid base32 character" }
        buffer = (buffer shl 5) or digit
        bitsLeft += 5
        if (bitsLeft >= 8) {
            bitsLeft -= 8
            out[index++] = ((buffer shr bitsLeft) and 0xFF).toByte()
        }
    }
    return out
}

data class TvEndpoint(val address: String, val port: Int, val fingerprint: String, val secret: String) {
    init {
        require(isLanIpv4(address))
        require(port in 1024..65535 && hexFingerprint.matches(fingerprint) && hexSecret.matches(secret))
    }

    fun encode(): String = "aliflix-tv:$TV_PROTOCOL:$address:$port:$fingerprint:$secret"

    /** Compact QR Alphanumeric-mode representation (Version 4-L for 16-byte pairing secrets). */
    fun encodeQr(): String {
        val portPart = if (port == TV_PORT) "" else port.toString()
        val fpPart = base32Encode(hexToBytes(fingerprint))
        val secretPart = base32Encode(hexToBytes(secret))
        return "ALIFLIX2:$address:$portPart:$fpPart:$secretPart"
    }

    companion object {
        fun parse(value: String): TvEndpoint {
            val trimmed = value.trim()
            if (trimmed.startsWith("ALIFLIX2:")) {
                val parts = trimmed.split(':')
                require(parts.size == 5 && parts[0] == "ALIFLIX2")
                val port = if (parts[2].isEmpty()) TV_PORT else parts[2].toInt()
                val fpBytes = base32Decode(parts[3])
                require(fpBytes.size == 32)
                val secretBytes = base32Decode(parts[4])
                require(secretBytes.size == 16 || secretBytes.size == 32)
                return TvEndpoint(parts[1], port, fpBytes.toHex(), secretBytes.toHex())
            }
            val parts = trimmed.split(':')
            require(parts.size == 6 && parts[0] == "aliflix-tv" && parts[1] == TV_PROTOCOL.toString())
            return TvEndpoint(parts[2], parts[3].toInt(), parts[4], parts[5])
        }
    }
}

data class TvDiscoveredDevice(
    val name: String,
    val address: String,
    val port: Int,
    val fingerprint: String,
    val pairing: Boolean,
) {
    init {
        require(name.isNotBlank() && name.length <= 64)
        require(isLanIpv4(address))
        require(port in 1024..65535 && hexFingerprint.matches(fingerprint))
    }

    fun json(): JSONObject = JSONObject()
        .put("version", TV_PROTOCOL)
        .put("name", name)
        .put("address", address)
        .put("port", port)
        .put("fingerprint", fingerprint)
        .put("pairing", pairing)

    fun pinEndpoint(pin: String): TvEndpoint {
        require(pinRegex.matches(pin))
        return TvEndpoint(address, port, fingerprint, "0".repeat(32))
    }

    companion object {
        fun parse(j: JSONObject): TvDiscoveredDevice {
            require(j.optInt("version") == TV_PROTOCOL)
            return TvDiscoveredDevice(
                name = j.getString("name").trim().take(64),
                address = j.getString("address"),
                port = j.getInt("port"),
                fingerprint = j.getString("fingerprint").lowercase(),
                pairing = j.optBoolean("pairing", true),
            )
        }
    }
}

data class TvStream(
    val url: String,
    val mime: String = "",
    val referer: String = "",
    val userAgent: String = "",
    val cookie: String = "",
    val urlRules: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
) {
    init {
        require(isWebUrl(url))
        require(referer.isBlank() || isWebUrl(referer))
        require(listOf(referer, userAgent, cookie).none { it.any { c -> c == '\r' || c == '\n' || c == '\u0000' } })
        require(videoWidth >= 0 && videoHeight >= 0)
    }

    fun json() = JSONObject().put("url", url).put("mime", mime).put("referer", referer)
        .put("userAgent", userAgent).put("cookie", cookie).put("urlRules", urlRules)
        .put("width", videoWidth).put("height", videoHeight)

    companion object {
        fun parse(j: JSONObject) = TvStream(j.getString("url"), j.optString("mime"), j.optString("referer"),
            j.optString("userAgent"), j.optString("cookie"), j.optString("urlRules"), j.optInt("width"), j.optInt("height"))
    }
}

private fun isWebUrl(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null
}.getOrDefault(false)

data class TvTrack(val language: String = "", val label: String = "", val id: String = "") {
    fun json() = JSONObject().put("language", language).put("label", label).put("id", id)
    companion object {
        fun parse(j: JSONObject?) = j?.let { TvTrack(it.optString("language"), it.optString("label"), it.optString("id")) }
    }
}

data class TvEpisodeRef(
    val season: Int,
    val episode: Int,
    val title: String,
    val stillUrl: String = "",
) {
    fun json() = JSONObject().put("season", season).put("episode", episode)
        .put("title", title).put("stillUrl", stillUrl)
    companion object {
        fun parse(j: JSONObject?) = j?.takeIf { it.optInt("season") >= 0 && it.optInt("episode") > 0 }?.let {
            TvEpisodeRef(it.optInt("season"), it.optInt("episode"), it.optString("title"), it.optString("stillUrl"))
        }
    }
}

data class TvPlayback(
    val stream: TvStream,
    val title: String,
    val positionMs: Long,
    val audio: TvTrack? = null,
    val embeddedSubtitle: TvTrack? = null,
    val subtitlesVtt: String = "",
    val subtitleLanguage: String = "",
    val companion: TvStream? = null,
    val companionOffsetMs: Long = 0,
    val speed: Float = 1f,
    val lowQuality: Boolean = false,
    val zoom: Boolean = false,
    val subtitleSize: Float = 24f,
    val subtitleOpacity: Float = 0f,
    val subtitleOffset: Int = 0,
    val boostAudio: Boolean = false,
    // Optional metadata for standalone TV Sync With Audio & Next Episode (TV_PROTOCOL=1 compatible)
    val tmdbId: Int = 0,
    val mediaType: String = "",
    val season: Int = 0,
    val episode: Int = 0,
    val originalLanguage: String = "",
    val nextEpisode: TvEpisodeRef? = null,
    val introStartMs: Long = -1L,
    val introEndMs: Long = -1L,
    val outroStartMs: Long = -1L,
) {
    init {
        require(title.isNotBlank() && title.length <= 512 && positionMs >= 0)
        require(speed in setOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f))
        require(subtitleSize in 12f..48f && subtitleOpacity in 0f..1f && subtitleOffset in -200..200)
        require(companionOffsetMs in 0..15_000)
        require(subtitlesVtt.isEmpty() || subtitlesVtt.startsWith("WEBVTT"))
        require(subtitlesVtt.toByteArray(Charsets.UTF_8).size <= MAX_FRAME / 2)
        require(subtitlesVtt.isEmpty() || embeddedSubtitle == null)
    }

    fun json() = JSONObject().put("stream", stream.json()).put("title", title).put("position", positionMs)
        .put("audio", audio?.json()).put("embeddedSubtitle", embeddedSubtitle?.json())
        .put("subtitles", subtitlesVtt).put("subtitleLanguage", subtitleLanguage)
        .put("companion", companion?.json()).put("companionOffset", companionOffsetMs)
        .put("speed", speed.toDouble()).put("lowQuality", lowQuality).put("zoom", zoom)
        .put("subtitleSize", subtitleSize.toDouble()).put("subtitleOpacity", subtitleOpacity.toDouble())
        .put("subtitleOffset", subtitleOffset).put("boostAudio", boostAudio)
        .put("tmdbId", tmdbId).put("mediaType", mediaType).put("season", season).put("episode", episode)
        .put("originalLanguage", originalLanguage).put("nextEpisode", nextEpisode?.json())
        .put("introStartMs", introStartMs).put("introEndMs", introEndMs).put("outroStartMs", outroStartMs)

    companion object {
        fun parse(j: JSONObject) = TvPlayback(TvStream.parse(j.getJSONObject("stream")), j.getString("title"),
            j.getLong("position"), TvTrack.parse(j.optJSONObject("audio")), TvTrack.parse(j.optJSONObject("embeddedSubtitle")),
            j.optString("subtitles"), j.optString("subtitleLanguage"), j.optJSONObject("companion")?.let(TvStream::parse),
            j.optLong("companionOffset"), j.optDouble("speed", 1.0).toFloat(), j.optBoolean("lowQuality"),
            j.optBoolean("zoom"), j.optDouble("subtitleSize", 24.0).toFloat(), j.optDouble("subtitleOpacity", 0.0).toFloat(),
            j.optInt("subtitleOffset"), j.optBoolean("boostAudio"),
            j.optInt("tmdbId"), j.optString("mediaType"), j.optInt("season"), j.optInt("episode"),
            j.optString("originalLanguage"), TvEpisodeRef.parse(j.optJSONObject("nextEpisode")),
            j.optLong("introStartMs", -1L), j.optLong("introEndMs", -1L), j.optLong("outroStartMs", -1L))
    }
}

fun readTvFrame(input: DataInputStream): JSONObject {
    val length = input.readInt()
    require(length in 1..MAX_FRAME)
    val bytes = ByteArray(length)
    input.readFully(bytes)
    return JSONObject(bytes.toString(Charsets.UTF_8))
}

fun writeTvFrame(output: DataOutputStream, message: JSONObject) {
    val bytes = message.toString().toByteArray(Charsets.UTF_8)
    require(bytes.size in 1..MAX_FRAME)
    output.writeInt(bytes.size)
    output.write(bytes)
    output.flush()
}

fun tvCommand(command: String, secret: String): JSONObject =
    JSONObject().put("version", TV_PROTOCOL).put("command", command).put("secret", secret)

data class TvLibraryEntry(
    val id: Int,
    val type: String,
    val title: String,
    val posterPath: String = "",
    val backdropPath: String = "",
    val year: String = "",
    val rating: Double = 0.0,
    val originalLanguage: String = "",
    val genres: List<String> = emptyList(),
    val lastPlayedAt: Long = 0L,
) {
    fun json() = JSONObject()
        .put("id", id)
        .put("type", type)
        .put("title", title)
        .put("posterPath", posterPath)
        .put("backdropPath", backdropPath)
        .put("year", year)
        .put("rating", rating)
        .put("originalLanguage", originalLanguage)
        .put("genres", org.json.JSONArray().apply { genres.take(6).forEach(::put) })
        .put("lastPlayedAt", lastPlayedAt.coerceAtLeast(0L))

    companion object {
        fun parse(j: JSONObject): TvLibraryEntry? {
            val id = j.optInt("id")
            val title = j.optString("title").trim()
            if (id <= 0 || title.isEmpty()) return null
            val type = if (j.optString("type").equals("tv", true)) "tv" else "movie"
            val genresArr = j.optJSONArray("genres")
            val genres = (0 until (genresArr?.length() ?: 0)).mapNotNull { i ->
                genresArr?.optString(i)?.trim()?.takeIf { it.isNotEmpty() }
            }.take(6)
            return TvLibraryEntry(
                id = id,
                type = type,
                title = title,
                posterPath = j.optString("posterPath"),
                backdropPath = j.optString("backdropPath"),
                year = j.optString("year"),
                rating = j.optDouble("rating", 0.0).takeIf { it.isFinite() } ?: 0.0,
                originalLanguage = j.optString("originalLanguage"),
                genres = genres,
                lastPlayedAt = j.optLong("lastPlayedAt", 0L).coerceAtLeast(0L),
            )
        }
    }
}

data class TvProgressEntry(
    val key: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val season: Int = 0,
    val episode: Int = 0,
    val episodeTitle: String = "",
) {
    fun json() = JSONObject()
        .put("key", key)
        .put("positionMs", positionMs.coerceAtLeast(0L))
        .put("durationMs", durationMs.coerceAtLeast(0L))
        .put("updatedAt", updatedAt.coerceAtLeast(0L))
        .put("season", season.coerceAtLeast(0))
        .put("episode", episode.coerceAtLeast(0))
        .put("episodeTitle", episodeTitle)

    companion object {
        fun parse(j: JSONObject): TvProgressEntry? {
            val key = j.optString("key").trim()
            if (key.isEmpty()) return null
            return TvProgressEntry(
                key = key,
                positionMs = j.optLong("positionMs", 0L).coerceAtLeast(0L),
                durationMs = j.optLong("durationMs", 0L).coerceAtLeast(0L),
                updatedAt = j.optLong("updatedAt", 0L).coerceAtLeast(0L),
                season = j.optInt("season", 0).coerceAtLeast(0),
                episode = j.optInt("episode", 0).coerceAtLeast(0),
                episodeTitle = j.optString("episodeTitle"),
            )
        }
    }
}

private val VALID_PLAYBACK_SPEEDS = setOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

data class TvSyncedPreferences(
    val subtitleLanguage: String = "en",
    val subtitleSize: Float = 24f,
    val subtitleOpacity: Float = 0.2f,
    val subtitleOffset: Int = 0,
    val lowQuality: Boolean = false,
    val playNextEpisode: Boolean = true,
    val autoSubtitles: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val boostAudio: Boolean = false,
    val preferredProvider: String = "",
    val updatedAt: Long = 0L,
) {
    fun json() = JSONObject()
        .put("subtitleLanguage", subtitleLanguage)
        .put("subtitleSize", subtitleSize.toDouble())
        .put("subtitleOpacity", subtitleOpacity.toDouble())
        .put("subtitleOffset", subtitleOffset.coerceIn(-200, 200))
        .put("lowQuality", lowQuality)
        .put("playNextEpisode", playNextEpisode)
        .put("autoSubtitles", autoSubtitles)
        .put("playbackSpeed", (if (playbackSpeed in VALID_PLAYBACK_SPEEDS) playbackSpeed else 1.0f).toDouble())
        .put("boostAudio", boostAudio)
        .put("preferredProvider", preferredProvider)
        .put("updatedAt", updatedAt.coerceAtLeast(0L))

    companion object {
        fun parse(j: JSONObject?): TvSyncedPreferences {
            val rawSpeed = j?.optDouble("playbackSpeed", 1.0)?.toFloat() ?: 1.0f
            val speed = if (rawSpeed in VALID_PLAYBACK_SPEEDS) rawSpeed else 1.0f
            return TvSyncedPreferences(
                subtitleLanguage = j?.optString("subtitleLanguage")?.ifBlank { "en" } ?: "en",
                subtitleSize = j?.optDouble("subtitleSize", 24.0)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(12f, 48f) ?: 24f,
                subtitleOpacity = j?.optDouble("subtitleOpacity", 0.2)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.2f,
                subtitleOffset = j?.optInt("subtitleOffset", 0)?.coerceIn(-200, 200) ?: 0,
                lowQuality = j?.optBoolean("lowQuality", false) ?: false,
                playNextEpisode = j?.optBoolean("playNextEpisode", true) ?: true,
                autoSubtitles = j?.optBoolean("autoSubtitles", true) ?: true,
                playbackSpeed = speed,
                boostAudio = j?.optBoolean("boostAudio", false) ?: false,
                preferredProvider = j?.optString("preferredProvider").orEmpty(),
                updatedAt = j?.optLong("updatedAt", 0L)?.coerceAtLeast(0L) ?: 0L,
            )
        }
    }
}

/** Snapshot pushed from phone to TV on link & automatically in background so TV works standalone forever after. */
data class TvSyncPayload(
    val myList: List<TvLibraryEntry> = emptyList(),
    val favorites: List<TvLibraryEntry> = emptyList(),
    val recent: List<TvLibraryEntry> = emptyList(),
    val progress: List<TvProgressEntry> = emptyList(),
    val preferences: TvSyncedPreferences = TvSyncedPreferences(),
    val syncedAt: Long = 0L,
    val liveTvFavorites: List<JSONObject> = emptyList(),
) {
    fun json() = JSONObject()
        .put("myList", org.json.JSONArray().apply { myList.take(200).forEach { put(it.json()) } })
        .put("favorites", org.json.JSONArray().apply { favorites.take(200).forEach { put(it.json()) } })
        .put("recent", org.json.JSONArray().apply { recent.take(100).forEach { put(it.json()) } })
        .put("progress", org.json.JSONArray().apply { progress.sortedByDescending { it.updatedAt }.take(300).forEach { put(it.json()) } })
        .put("preferences", preferences.json())
        .put("syncedAt", syncedAt.coerceAtLeast(0L))
        .apply {
            if (liveTvFavorites.isNotEmpty()) {
                put("liveTvFavorites", org.json.JSONArray().apply { liveTvFavorites.take(250).forEach(::put) })
            }
        }

    companion object {
        private fun parseList(arr: org.json.JSONArray?): List<TvLibraryEntry> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(TvLibraryEntry::parse) }
        }
        private fun parseProgress(arr: org.json.JSONArray?): List<TvProgressEntry> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(TvProgressEntry::parse) }
        }
        private fun parseObjects(arr: org.json.JSONArray?): List<JSONObject> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i) }
        }
        fun parse(j: JSONObject) = TvSyncPayload(
            myList = parseList(j.optJSONArray("myList")),
            favorites = parseList(j.optJSONArray("favorites")),
            recent = parseList(j.optJSONArray("recent")),
            progress = parseProgress(j.optJSONArray("progress")),
            preferences = TvSyncedPreferences.parse(j.optJSONObject("preferences")),
            syncedAt = j.optLong("syncedAt", 0L).coerceAtLeast(0L),
            liveTvFavorites = parseObjects(j.optJSONArray("liveTvFavorites")),
        )
    }
}
