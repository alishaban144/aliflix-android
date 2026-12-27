package com.aliflix.tvlink.livetv

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class LiveTvRegion(
    val label: String,
    val centerLat: Double,
    val centerLon: Double,
) {
    ALL("All", 22.0, 12.0),
    EUROPE("Europe", 50.0, 12.0),
    AMERICAS("Americas", 18.0, -78.0),
    MENA("MENA", 26.0, 32.0),
    ASIA("Asia", 28.0, 96.0),
    AFRICA("Africa", 2.0, 18.0),
    OCEANIA("Oceania", -24.0, 145.0),
}

private val MENA_CODES = setOf(
    "AE", "BH", "DZ", "EG", "IL", "IQ", "IR", "JO", "KW", "LB",
    "LY", "MA", "OM", "PS", "QA", "SA", "SD", "SY", "TN", "TR", "YE",
)

private val EUROPE_CODES = setOf(
    "AD", "AL", "AT", "AX", "BA", "BE", "BG", "BY", "CH", "CY", "CZ", "DE", "DK",
    "EE", "ES", "FI", "FO", "FR", "GB", "GG", "GI", "GR", "HR", "HU", "IE", "IM",
    "IS", "IT", "JE", "LI", "LT", "LU", "LV", "MC", "MD", "ME", "MK", "MT", "NL",
    "NO", "PL", "PT", "RO", "RS", "RU", "SE", "SI", "SK", "SM", "UA", "UK", "VA",
    "XC", "XK",
)

private val AMERICAS_CODES = setOf(
    "AG", "AI", "AR", "AW", "BB", "BL", "BM", "BO", "BQ", "BR", "BS", "BZ", "CA",
    "CL", "CO", "CR", "CU", "CW", "DM", "DO", "EC", "FK", "GD", "GF", "GL", "GP",
    "GT", "GY", "HN", "HT", "JM", "KN", "KY", "LC", "MF", "MQ", "MS", "MX", "NI",
    "PA", "PE", "PM", "PR", "PY", "SR", "SV", "SX", "TC", "TT", "US", "UY", "VC",
    "VE", "VG", "VI",
)

private val OCEANIA_CODES = setOf(
    "AS", "AU", "CK", "FJ", "FM", "GU", "KI", "MH", "MP", "NC", "NF", "NR", "NU",
    "NZ", "PF", "PG", "PN", "PW", "SB", "TK", "TO", "TV", "VU", "WF", "WS",
)

fun classifyLiveTvRegion(code: String, timeZone: String = ""): LiveTvRegion {
    val upper = code.uppercase(Locale.ROOT)
    return when {
        upper in MENA_CODES -> LiveTvRegion.MENA
        upper in EUROPE_CODES -> LiveTvRegion.EUROPE
        upper in AMERICAS_CODES -> LiveTvRegion.AMERICAS
        upper in OCEANIA_CODES -> LiveTvRegion.OCEANIA
        timeZone.startsWith("Europe/") -> LiveTvRegion.EUROPE
        timeZone.startsWith("America/") -> LiveTvRegion.AMERICAS
        timeZone.startsWith("Africa/") -> LiveTvRegion.AFRICA
        timeZone.startsWith("Australia/") || timeZone.startsWith("Pacific/") -> LiveTvRegion.OCEANIA
        timeZone.startsWith("Asia/") -> LiveTvRegion.ASIA
        else -> LiveTvRegion.AFRICA
    }
}

fun countryFlagEmoji(code: String): String {
    val iso = when (val c = code.uppercase(Locale.ROOT)) {
        "UK" -> "GB"
        "XC" -> "CY"
        "XS" -> "SO"
        else -> c
    }
    if (iso.length != 2 || iso.any { it !in 'A'..'Z' }) return "🌐"
    val first = Character.codePointAt(iso, 0) - 'A'.code + 0x1F1E6
    val second = Character.codePointAt(iso, 1) - 'A'.code + 0x1F1E6
    return String(Character.toChars(first)) + String(Character.toChars(second))
}

data class LiveTvCountry(
    val code: String,
    val name: String,
    val capital: String = "",
    val timeZone: String = "",
    val channelCount: Int = 0,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val region: LiveTvRegion = classifyLiveTvRegion(code, timeZone),
) {
    val normalizedCode: String get() = code.uppercase(Locale.ROOT)
    val flagEmoji: String get() = countryFlagEmoji(code)
}

data class LiveTvChannel(
    val id: String,
    val name: String,
    val countryCode: String,
    val streamUrls: List<String> = emptyList(),
    val youtubeUrls: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val isGeoBlocked: Boolean = false,
) {
    val primaryStreamUrl: String? get() = streamUrls.firstOrNull { it.isNotBlank() }
    val primaryYoutubeUrl: String? get() = youtubeUrls.firstOrNull { it.isNotBlank() }
    val hasDirectStream: Boolean get() = primaryStreamUrl != null
    val hasPlayableSource: Boolean get() = hasDirectStream || primaryYoutubeUrl != null
    val languageBadge: String get() = languages.firstOrNull()?.uppercase(Locale.ROOT).orEmpty()
    val flagEmoji: String get() = countryFlagEmoji(countryCode)

    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("countryCode", countryCode.lowercase(Locale.ROOT))
        .put("streamUrls", JSONArray().apply { streamUrls.forEach(::put) })
        .put("youtubeUrls", JSONArray().apply { youtubeUrls.forEach(::put) })
        .put("languages", JSONArray().apply { languages.forEach(::put) })
        .put("isGeoBlocked", isGeoBlocked)

    companion object {
        fun parse(j: JSONObject): LiveTvChannel? {
            val id = j.optString("id").ifBlank { j.optString("nanoid") }.trim()
            val name = j.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val countryCode = j.optString("countryCode").ifBlank { j.optString("country") }
                .trim().lowercase(Locale.ROOT)
            val streams = parseStringArray(j.optJSONArray("streamUrls"))
                .ifEmpty { parseStringArray(j.optJSONObject("sources")?.optJSONArray("streams")) }
                .filter { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
            val youtube = parseStringArray(j.optJSONArray("youtubeUrls"))
                .ifEmpty { parseStringArray(j.optJSONObject("sources")?.optJSONArray("youtube")) }
                .filter { it.startsWith("https://", ignoreCase = true) }
            val langs = parseStringArray(j.optJSONArray("languages"))
            return LiveTvChannel(
                id = id,
                name = name,
                countryCode = countryCode,
                streamUrls = streams,
                youtubeUrls = youtube,
                languages = langs,
                isGeoBlocked = j.optBoolean("isGeoBlocked", false),
            )
        }

        private fun parseStringArray(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(out::add)
            }
            return out
        }
    }
}

data class LiveTvFavorite(
    val channel: LiveTvChannel,
    val countryName: String,
    val savedAt: Long,
) {
    fun json(): JSONObject = JSONObject()
        .put("channel", channel.json())
        .put("countryName", countryName)
        .put("savedAt", savedAt.coerceAtLeast(0L))

    companion object {
        fun parse(j: JSONObject): LiveTvFavorite? {
            val channelObj = j.optJSONObject("channel") ?: return null
            val channel = LiveTvChannel.parse(channelObj) ?: return null
            val countryName = j.optString("countryName").trim().ifBlank { channel.countryCode.uppercase(Locale.ROOT) }
            return LiveTvFavorite(
                channel = channel,
                countryName = countryName,
                savedAt = j.optLong("savedAt", 0L).coerceAtLeast(0L),
            )
        }
    }
}

/** Ensures a YouTube embed URL is safe and configured for inline playback without UI chrome. */
fun youtubeEmbedHtml(rawUrl: String): String {
    val cleanUrl = rawUrl.trim()
    val sep = if ('?' in cleanUrl) "&" else "?"
    val embedSrc = "$cleanUrl${sep}autoplay=1&playsinline=1&rel=0&modestbranding=1&controls=1"
        .replace("\"", "&quot;")
    return """
        <!doctype html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
        <style>
          html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}
          iframe{width:100%;height:100%;border:0;display:block}
        </style>
        </head>
        <body>
        <iframe src="$embedSrc" allow="autoplay; encrypted-media; fullscreen; picture-in-picture" allowfullscreen></iframe>
        </body>
        </html>
    """.trimIndent()
}
