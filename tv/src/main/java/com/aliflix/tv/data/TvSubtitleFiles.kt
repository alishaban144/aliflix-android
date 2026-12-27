package com.aliflix.tv.data

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream

private val isoLanguages by lazy {
    Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).getISO3Language() } +
        mapOf("ger" to "de", "fre" to "fr", "chi" to "zh", "dut" to "nl", "per" to "fa",
            "gre" to "el", "cze" to "cs", "rum" to "ro", "iw" to "he", "in" to "id")
}

internal fun subtitleLanguage(value: String): String {
    val code = value.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    return isoLanguages[code] ?: code
}

private val episodeTag = Regex("""(?i)(?:s(\d{1,2})[ ._-]*e(\d{1,3})|(\d{1,2})x(\d{1,3}))(?!\d)""")
private val partialTag = Regex("""(?i)\b(forced|foreign[ ._-]*parts|signs[ ._-]*only|commentary)\b""")
private val hearingImpairedTag = Regex("""(?i)\b(hi|sdh|hearing[ ._-]*impaired)\b""")

internal fun matchesEpisode(name: String, season: Int, episode: Int): Boolean {
    if (season <= 0 || episode <= 0) return true
    val tag = episodeTag.find(name) ?: return true
    return tag.groupValues[1].ifEmpty { tag.groupValues[3] }.toInt() == season &&
        tag.groupValues[2].ifEmpty { tag.groupValues[4] }.toInt() == episode
}

internal fun rankSubtitles(
    options: List<TvSubtitleOption>,
    language: String,
    season: Int,
    episode: Int,
): List<TvSubtitleOption> {
    val preferred = subtitleLanguage(language)
    return options.filter {
        subtitleLanguage(it.languageCode) == preferred &&
            matchesEpisode(it.fileName, season, episode) && matchesEpisode(it.releaseName, season, episode) &&
            !partialTag.containsMatchIn("${it.fileName} ${it.releaseName}")
    }.distinctBy { it.downloadToken }.distinctBy { it.id }
        .sortedWith(compareByDescending<TvSubtitleOption> { it.hashMatched }.thenBy { it.hearingImpaired })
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
                if (name.substringAfterLast('.').lowercase() in setOf("srt", "vtt") &&
                    matchesEpisode(name, season, episode) && !partialTag.containsMatchIn(name)) {
                    members += name to contents
                }
            }
        }
        val exact = members.filter { episodeTag.containsMatchIn(it.first) }
        if (season > 0 && exact.isEmpty() && members.size > 1) return ""
        val eligible = if (season > 0 && exact.isNotEmpty()) exact else members
        val fileName = option.fileName.substringAfterLast('/').substringAfterLast('\\')
        val member = eligible.firstOrNull { it.first.equals(fileName, true) }
            ?: eligible.firstOrNull { !hearingImpairedTag.containsMatchIn(it.first) }
            ?: eligible.firstOrNull()
        member?.second ?: return ""
    } else bytes
    if (data.size >= 2 && (data[0] == 0xff.toByte() && data[1] == 0xfe.toByte() ||
            data[0] == 0xfe.toByte() && data[1] == 0xff.toByte())) {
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
