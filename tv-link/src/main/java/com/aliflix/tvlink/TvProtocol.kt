package com.aliflix.tvlink

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

const val TV_PORT = 47475
const val TV_PROTOCOL = 1
private const val MAX_FRAME = 8 * 1024 * 1024
private val hexSecret = Regex("[0-9a-f]{64}")

fun tvSecret(): String = ByteArray(32).also(SecureRandom()::nextBytes).toHex()
fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
fun secretsEqual(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

data class TvEndpoint(val address: String, val port: Int, val fingerprint: String, val secret: String) {
    init {
        require(address.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) &&
            address.split(".").all { it.toInt() in 0..255 })
        val ip = InetAddress.getByName(address)
        require(ip.isSiteLocalAddress || ip.isLinkLocalAddress)
        require(port in 1024..65535 && hexSecret.matches(fingerprint) && hexSecret.matches(secret))
    }

    fun encode(): String = "aliflix-tv:$TV_PROTOCOL:$address:$port:$fingerprint:$secret"

    companion object {
        fun parse(value: String): TvEndpoint {
            val parts = value.split(':')
            require(parts.size == 6 && parts[0] == "aliflix-tv" && parts[1] == TV_PROTOCOL.toString())
            return TvEndpoint(parts[2], parts[3].toInt(), parts[4], parts[5])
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

    companion object {
        fun parse(j: JSONObject) = TvPlayback(TvStream.parse(j.getJSONObject("stream")), j.getString("title"),
            j.getLong("position"), TvTrack.parse(j.optJSONObject("audio")), TvTrack.parse(j.optJSONObject("embeddedSubtitle")),
            j.optString("subtitles"), j.optString("subtitleLanguage"), j.optJSONObject("companion")?.let(TvStream::parse),
            j.optLong("companionOffset"), j.optDouble("speed", 1.0).toFloat(), j.optBoolean("lowQuality"),
            j.optBoolean("zoom"), j.optDouble("subtitleSize", 24.0).toFloat(), j.optDouble("subtitleOpacity", 0.0).toFloat(),
            j.optInt("subtitleOffset"), j.optBoolean("boostAudio"))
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
