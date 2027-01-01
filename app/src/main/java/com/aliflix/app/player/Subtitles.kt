package com.aliflix.app.player

import com.aliflix.app.BuildConfig
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.SubtitleLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

data class SubtitleTrack(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val releaseName: String,
    val fileName: String,
    val hearingImpaired: Boolean,
    val format: String,
    val fps: String?,
    val downloadToken: String,
    val hashMatched: Boolean = false,
    val timingOffsetMs: Long = 0,
    val referer: String? = null,
)

internal fun subtitleContentKey(selection: PlaybackSelection): String = when (selection.media.type) {
    MediaType.MOVIE -> "movie:${selection.media.id}"
    MediaType.TV -> "tv:${selection.media.id}:s${selection.seasonNumber ?: 1}:e${selection.episodeNumber ?: 1}"
}

internal fun preferredSubtitleTrack(
    tracks: List<SubtitleTrack>,
    language: SubtitleLanguage,
): SubtitleTrack? = tracks.asSequence()
    .filter { track ->
        canonicalSubtitleLanguageCode(track.languageCode) == language.code ||
            track.languageName.equals(language.displayName, ignoreCase = true)
    }
    .sortedWith(
        compareBy<SubtitleTrack>(SubtitleTrack::hearingImpaired)
            .thenBy { track -> track.format !in setOf("srt", "vtt") }
            .thenBy(SubtitleTrack::id),
    )
    .firstOrNull()

internal fun canonicalSubtitleLanguageCode(value: String): String {
    val normalized = value.trim().replace('_', '-').substringBefore('-').uppercase(java.util.Locale.ROOT)
    SubtitleLanguage.entries.firstOrNull { it.displayName.equals(value.trim(), true) }?.let { return it.code }
    return SUBTITLE_LANGUAGE_ALIASES[normalized] ?: normalized
}

private val SUBTITLE_LANGUAGE_ALIASES = mapOf(
    "ENG" to "EN", "ARA" to "AR", "GER" to "DE", "DEU" to "DE",
    "SPA" to "ES", "FRE" to "FR", "FRA" to "FR", "ITA" to "IT",
    "POR" to "PT", "POB" to "PT", "TUR" to "TR", "DUT" to "NL", "NLD" to "NL",
    "POL" to "PL", "RUS" to "RU", "UKR" to "UK", "PER" to "FA",
    "FAS" to "FA", "HIN" to "HI", "IND" to "ID", "IN" to "ID", "CHI" to "ZH",
    "ZHO" to "ZH", "JPN" to "JA", "KOR" to "KO", "GRE" to "EL",
    "ELL" to "EL", "SWE" to "SV", "DAN" to "DA", "NOR" to "NO", "NB" to "NO", "NN" to "NO",
    "FIN" to "FI", "RUM" to "RO", "RON" to "RO", "CZE" to "CS",
    "CES" to "CS", "HUN" to "HU", "HEB" to "HE", "IW" to "HE", "VIE" to "VI",
    "THA" to "TH", "BEN" to "BN", "URD" to "UR",
)

class SubtitleRepository(
    baseUrl: String = BuildConfig.RECOMMENDATION_AI_BASE_URL,
) {
    private val baseUrl = baseUrl.trimEnd('/')

    suspend fun search(
        selection: PlaybackSelection,
        preferredLanguage: String? = null,
        fingerprint: SubtitleVideoFingerprint? = null,
        filenameHint: String? = null,
    ): Result<List<SubtitleTrack>> = runCatching {
        withContext(Dispatchers.IO) {
            val effectiveFileName = fingerprint?.fileName?.trim()?.takeIf(String::isNotBlank)
                ?: filenameHint?.trim()?.takeIf(String::isNotBlank)
            val query = buildString {
                append("$baseUrl/v3/subtitles?type=${selection.media.type.routeName}")
                append("&tmdbId=${selection.media.id}")
                if (preferredLanguage != null || fingerprint != null || effectiveFileName != null) {
                    append("&mode=phone")
                }
                if (preferredLanguage != null) {
                    append("&language=${canonicalSubtitleLanguageCode(preferredLanguage)}")
                }
                fingerprint?.let {
                    append("&videoHash=${it.hash}&videoSize=${it.size}")
                }
                if (effectiveFileName != null) {
                    append("&filename=${java.net.URLEncoder.encode(effectiveFileName.take(220), "UTF-8")}")
                }
                if (selection.media.type == MediaType.TV) {
                    append("&season=${selection.seasonNumber ?: 1}")
                    append("&episode=${selection.episodeNumber ?: 1}")
                }
            }
            val document = JSONObject(readText(query))
            val expectedKey = subtitleContentKey(selection)
            if (document.optString("mediaKey") != expectedKey) {
                throw SubtitleException("Subtitle results did not match this title")
            }
            val tracks = document.optJSONArray("tracks") ?: return@withContext emptyList()
            val preferredCode = preferredLanguage?.let(::canonicalSubtitleLanguageCode)?.takeIf(String::isNotBlank)
            (0 until tracks.length()).mapNotNull { index ->
                val item = tracks.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").trim()
                val token = item.optString("downloadToken").trim()
                if (id.isBlank() || !token.matches(WORKER_SUBTITLE_TOKEN)) return@mapNotNull null
                SubtitleTrack(
                    id = id,
                    languageCode = item.optString("languageCode", "SUB").trim().uppercase(),
                    languageName = item.optString("languageName", "Subtitle").trim(),
                    releaseName = item.optString("releaseName", "Subtitle").trim(),
                    fileName = item.optString("fileName", "subtitle.srt").trim(),
                    hearingImpaired = item.optBoolean("hearingImpaired"),
                    format = item.optString("format").trim().lowercase(),
                    fps = item.optString("fps").trim().takeIf(String::isNotBlank),
                    downloadToken = token,
                    hashMatched = item.optBoolean("hashMatched", false),
                )
            }.distinctBy(SubtitleTrack::id)
             // Stable sort: put preferred language (or English) first while preserving Worker's
             // hashMatched + release-match ranking within each language group.
             .sortedWith(
                 compareBy<SubtitleTrack> { track ->
                     val code = canonicalSubtitleLanguageCode(track.languageCode)
                     when {
                         preferredCode != null && code == preferredCode -> 0
                         code == "EN" || track.languageName.equals("English", ignoreCase = true) -> 1
                         else -> 2
                     }
                 }.thenBy { track ->
                     val code = canonicalSubtitleLanguageCode(track.languageCode)
                     if (preferredCode != null && code == preferredCode) "" else track.languageName
                 },
             )
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun download(track: SubtitleTrack, selection: PlaybackSelection? = null): Result<List<SubtitleCue>> = runCatching {
        withContext(Dispatchers.IO) {
            val directUrl = directSubtitleUrl(track.downloadToken)
            val workerUrl = "$baseUrl/v3/subtitles/download/${track.downloadToken}"
            val isWorkerToken = track.downloadToken.matches(WORKER_SUBTITLE_TOKEN)
            val response = if (!isWorkerToken && directUrl != null) {
                readMobileSubtitleBytes(directUrl, track.referer)
            } else {
                try {
                    readBytes(workerUrl)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if(e is SubtitleException && e.status==429)throw e
                    if (directUrl != null) {
                        try {
                            readMobileSubtitleBytes(directUrl, track.referer)
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            throw e
                        }
                    } else throw e
                }
            }
            val subtitleBytes = if (response.isZip()) {
                extractSubtitleFromZip(response, track.fileName,
                    selection?.seasonNumber,
                    selection?.episodeNumber,
                    requireExactMember = directUrl?.let { url ->
                        runCatching { java.net.URI(url).path.split('/').filter(String::isNotBlank).let { it.size >= 3 && it[0]=="subtitle" } }.getOrDefault(false)
                    } == true)
            } else {
                response
            }
            val decoded = decodeMobileSubtitleText(subtitleBytes, track.languageCode)
            val cues = if (
                track.format in setOf("ass", "ssa") ||
                track.fileName.endsWith(".ass", ignoreCase = true) ||
                track.fileName.endsWith(".ssa", ignoreCase = true) ||
                decoded.lineSequence().any { it.trim().equals("[Events]", ignoreCase = true) }
            ) {
                parseAssSubtitleCues(decoded)
            } else {
                parseTimedTextSubtitleCues(decoded)
            }
            if (cues.isEmpty()) throw SubtitleException("This subtitle file has no readable cues")
            val filtered = if (track.id.startsWith("flixer:"))
                cues.filterNot { it.text.contains("hoofoot.ru", ignoreCase = true) } else cues
            if (track.timingOffsetMs == 0L) filtered else {
                val offset = track.timingOffsetMs / 1000.0
                filtered.filter { it.endSeconds > offset }.map {
                    it.copy(startSeconds = (it.startSeconds - offset).coerceAtLeast(0.0), endSeconds = it.endSeconds - offset)
                }
            }
        }
    }.onFailure { if (it is CancellationException) throw it }

    private suspend fun readText(url: String): String = decodeSubtitleText(readBytes(url))

    private suspend fun readBytes(url: String): ByteArray =
        readMobileSubtitleBytes(url)

}

private val WORKER_SUBTITLE_TOKEN = Regex("[A-Za-z0-9_-]{8,900}")

internal fun directSubtitleUrl(token: String): String? {
    if (token.startsWith("https://") || token.startsWith("http://")) return token
    if (token.startsWith("/subtitle/")) return "https://dl.subdl.com$token"
    return try {
        val normalized = token.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        val decoded = String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8).trim()
        if (decoded.startsWith("/subtitle/") || decoded.startsWith("/")) {
            "https://dl.subdl.com" + if (decoded.startsWith("/")) decoded else "/$decoded"
        } else if (decoded.startsWith("https://") || decoded.startsWith("http://")) {
            decoded
        } else null
    } catch (_: Exception) {
        null
    }
}

internal class SubtitleException(message: String, val status: Int? = null) : Exception(message)

private fun ByteArray.isZip(): Boolean = size >= 4 &&
    this[0] == 0x50.toByte() && this[1] == 0x4b.toByte() &&
    this[2] in listOf(0x03.toByte(), 0x05.toByte(), 0x07.toByte())

internal fun extractSubtitleFromZip(bytes: ByteArray, preferredName: String, season: Int? = null, episode: Int? = null, requireExactMember: Boolean = false): ByteArray {
    data class Entry(val name: String, val bytes: ByteArray)

    val entries = mutableListOf<Entry>()
    var archiveTotal = 0
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        repeat(500) {
            val entry = zip.nextEntry ?: return@use
            val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
            if (!entry.isDirectory && name.substringAfterLast('.', "").lowercase() in SUPPORTED_EXTENSIONS) {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    total += read
                    archiveTotal += read
                    if (season != null && archiveTotal > 16 * 1024 * 1024) throw SubtitleException("Subtitle archive is too large")
                    if (total > MAX_UNPACKED_SUBTITLE_BYTES) {
                        throw SubtitleException("Subtitle file is too large")
                    }
                    output.write(buffer, 0, read)
                }
                entries += Entry(name, output.toByteArray())
            }
            zip.closeEntry()
        }
    }
    if (entries.isEmpty()) throw SubtitleException("The subtitle archive has no supported text file")
    val eligible = if (season != null && episode != null) {
        val pattern = Regex("(?i)(?:s(\\d{1,2})[ ._-]*e(\\d{1,3})|(\\d{1,2})x(\\d{1,3}))")
        val epOnlyPattern = Regex("(?i)(?:^|[ ._\\-\\[(])(?:ep(?:isode)?[ ._-]?|e)(\\d{1,3})(?:$|[ ._\\-\\])])")
        val identified = entries.map { entry -> entry to pattern.find(entry.name) }
        val exact = identified.filter { (_, match) -> match != null &&
            (match.groupValues[1].ifEmpty { match.groupValues[3] }).toInt() == season &&
            (match.groupValues[2].ifEmpty { match.groupValues[4] }).toInt() == episode }.map { it.first }
        exact.ifEmpty {
            val epOnlyMatches = if (season == 1 && identified.all { it.second == null }) {
                entries.filter { entry -> epOnlyPattern.find(entry.name)?.groupValues?.get(1)?.toIntOrNull() == episode }
            } else emptyList()
            epOnlyMatches.ifEmpty {
                if (entries.size == 1 && identified.single().second == null) entries
                else throw SubtitleException("This archive has no exact file for the selected episode")
            }
        }
    } else entries
    val basename=preferredName.substringAfterLast('/').substringAfterLast('\\')
    eligible.singleOrNull { it.name.equals(basename,ignoreCase=true) }?.let { return it.bytes }
    if(requireExactMember) {
        val forced=Regex("(?i)forced|foreign[ ._-]*parts")
        val nonForced = eligible.filterNot { forced.containsMatchIn(it.name) }
        if(eligible.size==1 && (!forced.containsMatchIn(eligible.single().name) || forced.containsMatchIn(basename)))return eligible.single().bytes
        if(!forced.containsMatchIn(basename) && nonForced.size == 1) return nonForced.single().bytes
        throw SubtitleException("This archive has no unambiguous file for the selected subtitle")
    }
    val preferredStem = basename.substringBeforeLast('.').lowercase()
    return eligible.maxByOrNull { entry ->
        val stem = entry.name.substringBeforeLast('.').lowercase()
        commonPrefixLength(stem, preferredStem) + if (entry.name.endsWith(".srt", true)) 10 else 0
    }!!.bytes
}

private fun commonPrefixLength(left: String, right: String): Int =
    left.zip(right).takeWhile { (a, b) -> a == b }.size

private fun decodeSubtitleText(bytes: ByteArray): String {
    if (bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) {
        return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
    }
    if (bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) {
        return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
    }
    val offset = if (
        bytes.size >= 3 && bytes[0] == 0xef.toByte() &&
        bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte()
    ) 3 else 0
    val utf8 = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { utf8.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString() }
        .getOrElse { String(bytes, offset, bytes.size - offset, CharsetForSubtitles.windows1252) }
}

private object CharsetForSubtitles {
    val windows1252 = java.nio.charset.Charset.forName("windows-1252")
}

internal fun parseTimedTextSubtitleCues(raw: String): List<SubtitleCue> {
    val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
    return normalized.split(Regex("\n[ \t]*\n+"))
        .asSequence()
        .mapNotNull { block ->
            val lines = block.lines()
            val timeIndex = lines.indexOfFirst { "-->" in it }
            if (timeIndex < 0) return@mapNotNull null
            val halves = lines[timeIndex].split("-->", limit = 2)
            val start = parseSubtitleTimestamp(halves.getOrNull(0)?.trim().orEmpty()) ?: return@mapNotNull null
            val endToken = halves.getOrNull(1)?.trim()?.substringBefore(' ').orEmpty()
            val end = parseSubtitleTimestamp(endToken) ?: return@mapNotNull null
            val text = sanitizeSubtitleText(lines.drop(timeIndex + 1).joinToString("\n"))
            if (end <= start || text.isBlank()) null else SubtitleCue(start, end, text)
        }
        .sortedBy(SubtitleCue::startSeconds)
        .take(MAX_SUBTITLE_CUES)
        .toList()
}

internal fun parseAssSubtitleCues(raw: String): List<SubtitleCue> {
    var inEvents = false
    var columns = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
    val dialogueCues = mutableListOf<SubtitleCue>()
    val allCues = mutableListOf<SubtitleCue>()
    raw.lineSequence().forEach { original ->
        val line = original.trim()
        if (line.startsWith('[')) {
            inEvents = line.equals("[Events]", ignoreCase = true)
            return@forEach
        }
        if (!inEvents) return@forEach
        if (line.startsWith("Format:", ignoreCase = true)) {
            columns = line.substringAfter(':').split(',').map { it.trim().lowercase() }
            return@forEach
        }
        if (!line.startsWith("Dialogue:", ignoreCase = true)) return@forEach
        val values = line.substringAfter(':').split(',', limit = columns.size)
        if (values.size < columns.size) return@forEach
        val start = parseAssTimestamp(values.getOrNull(columns.indexOf("start")).orEmpty()) ?: return@forEach
        val end = parseAssTimestamp(values.getOrNull(columns.indexOf("end")).orEmpty()) ?: return@forEach
        val style = values.getOrNull(columns.indexOf("style")).orEmpty().trim().lowercase()
        val textIndex = columns.indexOf("text")
        val rawText = values.getOrNull(textIndex).orEmpty()
        if (ASS_DRAWING_TAG.containsMatchIn(rawText)) return@forEach
        val text = sanitizeSubtitleText(
            rawText.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "),
        )
        if (end > start && text.isNotBlank()) {
            val cue = SubtitleCue(start, end, text)
            allCues += cue
            val isNonDialogueStyle = style in ASS_NON_DIALOGUE_STYLES ||
                style.startsWith("sign") || style.contains("karaoke") || style.contains("credit")
            if (!isNonDialogueStyle) dialogueCues += cue
        }
    }
    val preferred = if (dialogueCues.size >= 4) dialogueCues else allCues
    return preferred.sortedBy(SubtitleCue::startSeconds).take(MAX_SUBTITLE_CUES)
}

private val ASS_NON_DIALOGUE_STYLES = setOf(
    "sign", "signs", "title", "titles", "credits", "op", "ed", "karaoke", "romaji", "watermark", "note", "notes", "typeset",
)

internal fun parseSubtitleTimestamp(value: String): Double? {
    val cleaned = value.substringBefore(' ').replace(',', '.')
    val parts = cleaned.split(':')
    if (parts.size !in 2..3) return null
    val seconds = parts.last().toDoubleOrNull() ?: return null
    val minutes = parts[parts.lastIndex - 1].toLongOrNull() ?: return null
    val hours = if (parts.size == 3) parts.first().toLongOrNull() ?: return null else 0L
    return hours * 3600.0 + minutes * 60.0 + seconds
}

private fun parseAssTimestamp(value: String): Double? = parseSubtitleTimestamp(value.trim())

private fun stripAssOverrideTags(value: String): String {
    val sanitized = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        if (value[index] == '{' && index + 1 < value.length && value[index + 1] == '\\') {
            val closingBrace = value.indexOf('}', startIndex = index + 2)
            if (closingBrace >= 0) {
                index = closingBrace + 1
                continue
            }
        }
        sanitized.append(value[index])
        index += 1
    }
    return sanitized.toString()
}

internal fun sanitizeSubtitleText(value: String): String = stripAssOverrideTags(value)
    .replace(Regex("(?i)<br\\s*/?>"), "\n")
    .replace(Regex("<[^>]+>"), "")
    .replace("&nbsp;", " ", ignoreCase = true)
    .replace("&amp;", "&", ignoreCase = true)
    .replace("&lt;", "<", ignoreCase = true)
    .replace("&gt;", ">", ignoreCase = true)
    .replace("&quot;", "\"", ignoreCase = true)
    .replace("&#39;", "'", ignoreCase = true)
    .lineSequence()
    .map(String::trim)
    .filter(String::isNotBlank)
    .joinToString("\n")
    .trim()

private val ASS_DRAWING_TAG = Regex("\\{[^}]*\\\\p[1-9][^}]*\\}")
private val SUPPORTED_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")
private const val MAX_UNPACKED_SUBTITLE_BYTES = 4 * 1024 * 1024
internal const val MAX_SUBTITLE_CUES = 6_000
