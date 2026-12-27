package com.aliflix.tv.data

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream

private val isoLanguages by lazy {
    Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).getISO3Language() } +
        mapOf(
            "ger" to "de", "fre" to "fr", "chi" to "zh", "dut" to "nl", "per" to "fa",
            "gre" to "el", "cze" to "cs", "rum" to "ro", "iw" to "he", "in" to "id",
        )
}

internal fun subtitleLanguage(value: String): String {
    val code = value.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    return isoLanguages[code] ?: code
}

private val episodeTag = Regex("""(?i)(?:s(\d{1,2})[ ._-]*e(\d{1,3})|(\d{1,2})x(\d{1,3}))(?!\d)""")
private val partialTag = Regex(
    """(?i)(?:\b(?:forced|foreign[ ._-]*parts?|signs[ ._-]*only|songs[ ._-]*only|commentary|trailer|sample)\b|\b(?:cd|disc)[ ._-]*[123]\b|\bpart[ ._-]*[12][ ._-]*of[ ._-]*[23]\b)""",
)
private val hearingImpairedTag = Regex("""(?i)\b(?:hi|sdh|hearing[ ._-]*impaired|cc)\b""")
private val camOrTelesyncTag = Regex(
    """(?i)\b(?:hd[ ._-]?cam|cam[ ._-]?rip|hd[ ._-]?ts|telesync|telecine|ts[ ._-]?clean|dvd[ ._-]?scr|screener|workprint)\b""",
)
private val vttCueTiming = Regex("""(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")

private val separatorNormalize = Regex("""[._\-/\\\[\]()]+""")

internal fun isPartialSubtitleName(value: String): Boolean =
    partialTag.containsMatchIn(value.replace(separatorNormalize, " "))

internal fun isHearingImpairedName(value: String): Boolean =
    hearingImpairedTag.containsMatchIn(value.replace(separatorNormalize, " "))

internal fun isCamSubtitleName(value: String): Boolean =
    camOrTelesyncTag.containsMatchIn(value.replace(separatorNormalize, " "))

internal fun matchesEpisode(name: String, season: Int, episode: Int): Boolean {
    if (season <= 0 || episode <= 0) return true
    val tag = episodeTag.find(name) ?: return true
    return tag.groupValues[1].ifEmpty { tag.groupValues[3] }.toInt() == season &&
        tag.groupValues[2].ifEmpty { tag.groupValues[4] }.toInt() == episode
}

internal fun subtitleEditionBucket(option: TvSubtitleOption): String {
    val hay = "${option.releaseName} ${option.fileName}".uppercase(Locale.ROOT)
    return when {
        // Check broadcast HDTV cuts BEFORE streaming tags so groups like "HDTV.ReEnc-Max" never masquerade as HBO Max.
        Regex("""\b(HDTV|PDTV|DSR)\b""").containsMatchIn(hay) -> "HDTV"
        Regex("""\b(AMZN|AMAZON)\b""").containsMatchIn(hay) -> "AMZN"
        Regex("""\b(NF|NETFLIX)\b""").containsMatchIn(hay) -> "NF"
        Regex("""\b(DSNP|DISNEY\+?)\b""").containsMatchIn(hay) -> "DSNP"
        Regex("""\b(HMAX|HBOMAX|ATVP|HULU|PCOK|PMTP)\b""").containsMatchIn(hay) -> "STREAM"
        Regex("""\bWEB[.\-_ ]?DL\b""").containsMatchIn(hay) -> "WEBDL"
        Regex("""\bWEB[.\-_ ]?RIP\b""").containsMatchIn(hay) -> "WEBRIP"
        Regex("""\b(BLURAY|BLU[.\-_ ]?RAY|BDRIP|BRRIP)\b""").containsMatchIn(hay) -> "BLURAY"
        Regex("""\b(DVD|DVDRIP)\b""").containsMatchIn(hay) -> "DVD"
        else -> "OTHER"
    }
}

internal fun editionTier(option: TvSubtitleOption): Int = when (subtitleEditionBucket(option)) {
    "AMZN", "NF", "DSNP", "STREAM", "WEBDL" -> 5
    "WEBRIP", "BLURAY" -> 4
    "DVD" -> 3
    "OTHER" -> 2
    "HDTV" -> 1
    else -> 0
}

private fun sourceRank(source: String): Int = when (source.lowercase(Locale.ROOT)) {
    "punkflix" -> 5
    "flixer" -> 4
    "subdl" -> 3
    "wyzie" -> 2
    "opensubtitles" -> 1
    else -> 0
}

/**
 * Ranks subtitle candidates for a target language and episode, keeping exact stream-muxed
 * and hash-matched tracks first, filtering out forced/split/foreign-parts tracks, and
 * interleaving distinct release edition buckets (WEB-DL, BluRay, DVD, HDTV, etc.) early so
 * Sync With Audio can switch to a matching cut quickly.
 */
internal fun rankSubtitles(
    options: List<TvSubtitleOption>,
    language: String,
    season: Int,
    episode: Int,
): List<TvSubtitleOption> {
    val preferred = subtitleLanguage(language)
    val eligible = options.filter {
        subtitleLanguage(it.languageCode) == preferred &&
            matchesEpisode(it.fileName, season, episode) &&
            matchesEpisode(it.releaseName, season, episode) &&
            !isPartialSubtitleName("${it.fileName} ${it.releaseName}") &&
            (it.directUrl.isNotBlank() || it.downloadToken.isNotBlank())
    }
    // Never pick CAM/HD-TS/TeleSync rips when clean retail/WEB/BluRay/DVD tracks exist.
    val nonCam = eligible.filterNot { !it.exactMuxed && isCamSubtitleName("${it.fileName} ${it.releaseName}") }
    val sorted = nonCam.ifEmpty { eligible }
        .distinctBy { it.directUrl.ifBlank { it.downloadToken } }
        .distinctBy { it.id }
        .sortedWith(
            compareByDescending<TvSubtitleOption> { it.exactMuxed }
                .thenByDescending { it.hashMatched }
                .thenByDescending { season > 0 && episode > 0 && (episodeTag.containsMatchIn(it.fileName) || episodeTag.containsMatchIn(it.releaseName)) }
                .thenBy { it.hearingImpaired || isHearingImpairedName("${it.fileName} ${it.releaseName}") }
                .thenByDescending { editionTier(it) }
                .thenByDescending { sourceRank(it.source) },
        )

    if (sorted.size <= 2) return sorted
    val diverseFirst = ArrayList<TvSubtitleOption>(sorted.size)
    val remainder = ArrayList<TvSubtitleOption>(sorted.size)
    val seenBuckets = HashSet<String>()
    // Always keep exact muxed and hash-matched tracks anchored at the very front.
    for (option in sorted) {
        if (option.exactMuxed || option.hashMatched) {
            diverseFirst += option
            seenBuckets += "${subtitleEditionBucket(option)}:${option.hearingImpaired}"
        } else {
            val bucketKey = "${subtitleEditionBucket(option)}:${option.hearingImpaired}"
            if (seenBuckets.add(bucketKey)) diverseFirst += option else remainder += option
        }
    }
    return diverseFirst + remainder
}

/** Checks that a downloaded subtitle actually covers the feature/episode rather than a trailer or sample. */
internal fun subtitleCoversMedia(vtt: String, durationMs: Long): Boolean {
    if (vtt.isBlank()) return false
    var cueCount = 0
    var maxEndMs = 0L
    for (match in vttCueTiming.findAll(vtt)) {
        cueCount++
        val h = match.groupValues[5].toLongOrNull() ?: 0L
        val m = match.groupValues[6].toLongOrNull() ?: 0L
        val s = match.groupValues[7].toLongOrNull() ?: 0L
        val rawMs = match.groupValues[8]
        val ms = when (rawMs.length) {
            1 -> rawMs.toLong() * 100L
            2 -> rawMs.toLong() * 10L
            else -> rawMs.take(3).toLong()
        }
        val endMs = ((h * 60L + m) * 60L + s) * 1000L + ms
        if (endMs > maxEndMs) maxEndMs = endMs
    }
    if (cueCount == 0) return false
    if (durationMs <= 180_000L) return true
    if (cueCount < 4) return false
    if (durationMs >= 600_000L && cueCount < 12) return false
    val minEndMs = minOf(durationMs - 15_000L, (durationMs * 0.45).toLong())
    return maxEndMs >= minEndMs
}

/** Verifies basic script consistency so a mislabeled Arabic/English/etc. track is skipped early. */
internal fun subtitleLanguageIsPlausible(vtt: String, expectedLang: String): Boolean {
    val lang = subtitleLanguage(expectedLang)
    val letters = vtt.lineSequence()
        .drop(1)
        .filterNot { it.contains("-->") || it.startsWith("NOTE") || it.trim().all(Char::isDigit) }
        .joinToString(" ")
        .replace(Regex("<[^>]+>"), "")
        .filter(Char::isLetter)
    if (letters.length < 24) return true
    val total = letters.length.toDouble()
    val arabicCount = letters.count { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' || it in '\u08A0'..'\u08FF' }
    val hebrewCount = letters.count { it in '\u0590'..'\u05FF' }
    val cyrillicCount = letters.count { it in '\u0400'..'\u04FF' }
    val greekCount = letters.count { it in '\u0370'..'\u03FF' }
    val cjkCount = letters.count {
        it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' || it in '\uAC00'..'\uD7AF'
    }
    return when (lang) {
        "ar", "fa", "ur" -> arabicCount / total >= 0.35
        "he" -> hebrewCount / total >= 0.35
        "ru", "uk", "bg" -> cyrillicCount / total >= 0.35
        "el" -> greekCount / total >= 0.35
        "ja", "zh", "ko" -> cjkCount / total >= 0.25
        "en", "de", "fr", "es", "it", "pt", "nl", "sv", "no", "da", "fi", "pl", "tr", "ro", "cs", "hu" ->
            (arabicCount + hebrewCount + cyrillicCount + cjkCount) / total < 0.45
        else -> true
    }
}

internal fun subtitleText(bytes: ByteArray, option: TvSubtitleOption, season: Int, episode: Int): String {
    val data = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
        val members = mutableListOf<Pair<String, ByteArray>>()
        var budget = 8 * 1024 * 1024
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            for (index in 0 until 80) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val contents = zip.readLimited(minOf(budget, 2 * 1024 * 1024))
                budget -= contents.size
                val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                if (name.substringAfterLast('.').lowercase(Locale.ROOT) in setOf("srt", "vtt") &&
                    matchesEpisode(name, season, episode) && !isPartialSubtitleName(name)
                ) {
                    members += name to contents
                }
            }
        }
        val exact = members.filter { episodeTag.containsMatchIn(it.first) }
        if (season > 0 && exact.isEmpty() && members.size > 1) return ""
        val eligible = if (season > 0 && exact.isNotEmpty()) exact else members
        val fileName = option.fileName.substringAfterLast('/').substringAfterLast('\\')
        val member = eligible.firstOrNull { it.first.equals(fileName, true) }
            ?: eligible.firstOrNull { !isHearingImpairedName(it.first) }
            ?: eligible.firstOrNull()
        member?.second ?: return ""
    } else bytes
    if (data.size >= 2 && (data[0] == 0xff.toByte() && data[1] == 0xfe.toByte() ||
            data[0] == 0xfe.toByte() && data[1] == 0xff.toByte())
    ) {
        return data.toString(Charsets.UTF_16)
    }
    return runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString() }.getOrElse {
        val legacy = when (subtitleLanguage(option.languageCode)) {
            "ar", "fa", "ur" -> "windows-1256"
            "ru", "uk" -> "windows-1251"
            "tr" -> "windows-1254"
            "he" -> "windows-1255"
            "ko" -> "EUC-KR"
            "zh" -> "GB18030"
            "ja" -> "Shift_JIS"
            "cs", "pl", "hu", "ro" -> "windows-1250"
            else -> "windows-1252"
        }
        Charset.forName(legacy).newDecoder().decode(ByteBuffer.wrap(data)).toString()
    }
}
