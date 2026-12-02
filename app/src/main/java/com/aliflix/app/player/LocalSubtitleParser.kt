package com.aliflix.app.player

import com.aliflix.app.model.SubtitleLanguage
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale

internal const val MAX_LOCAL_SUBTITLE_BYTES = 8 * 1024 * 1024

internal val SUPPORTED_LOCAL_SUBTITLE_EXTENSIONS = setOf(
    "srt", "vtt", "ass", "ssa", "sub", "ttml", "dfxp", "xml",
)

internal data class ParsedLocalSubtitle(
    val cues: List<SubtitleCue>,
    val format: String,
    val languageCode: String,
    val languageName: String,
    val canonicalVtt: String,
)

internal fun parseLocalSubtitleBytes(
    bytes: ByteArray,
    fileName: String,
    defaultFrameRate: Float = 23.976f,
): ParsedLocalSubtitle {
    if (bytes.isEmpty()) throw SubtitleException("Unsupported file")
    if (bytes.size > MAX_LOCAL_SUBTITLE_BYTES) throw SubtitleException("File too large")
    if (looksLikeBinarySubtitle(bytes)) throw SubtitleException("Unsupported file")

    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val filenameLanguage = detectFilenameSubtitleLanguage(fileName)
    val text = decodeUploadedSubtitleText(bytes, filenameLanguage)
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")

    val format: String
    val cues: List<SubtitleCue>
    when {
        ext in setOf("ass", "ssa") || looksLikeAss(normalized) -> {
            format = if (ext == "ssa") "ssa" else "ass"
            cues = parseAssSubtitleCues(normalized)
        }
        ext in setOf("ttml", "dfxp", "xml") || looksLikeTtml(normalized) -> {
            format = "ttml"
            cues = parseTtmlSubtitleCues(normalized, defaultFrameRate)
        }
        ext == "sub" || looksLikeMicroDvd(normalized) || looksLikeSubViewer(normalized) -> {
            format = "sub"
            val microDvd = parseMicroDvdSubtitleCues(normalized, defaultFrameRate)
            cues = if (microDvd.isNotEmpty()) microDvd else parseSubViewerSubtitleCues(normalized)
        }
        else -> {
            format = if (ext == "vtt" || normalized.trimStart().startsWith("WEBVTT")) "vtt" else "srt"
            cues = parseTimedTextSubtitleCues(normalized)
        }
    }

    if (cues.isEmpty()) throw SubtitleException("No cues found")

    val (languageCode, languageName) = detectUploadedSubtitleLanguage(fileName, cues)
    return ParsedLocalSubtitle(
        cues = cues,
        format = format,
        languageCode = languageCode,
        languageName = languageName,
        canonicalVtt = formatCanonicalWebVtt(cues),
    )
}

internal fun formatCanonicalWebVtt(cues: List<SubtitleCue>): String = buildString {
    append("WEBVTT\n\n")
    cues.forEach { cue ->
        if (cue.endSeconds <= cue.startSeconds || cue.text.isBlank()) return@forEach
        append(formatVttTimestamp(cue.startSeconds))
        append(" --> ")
        append(formatVttTimestamp(cue.endSeconds))
        append('\n')
        append(cue.text.replace("\r", "").replace("\n\n", "\n").trim())
        append("\n\n")
    }
}

private fun formatVttTimestamp(seconds: Double): String {
    val ms = (seconds.coerceAtLeast(0.0) * 1000.0).toLong()
    val hours = ms / 3_600_000L
    val minutes = (ms / 60_000L) % 60L
    val secs = (ms / 1_000L) % 60L
    val millis = ms % 1_000L
    return "%02d:%02d:%02d.%03d".format(Locale.ROOT, hours, minutes, secs, millis)
}

private fun looksLikeBinarySubtitle(bytes: ByteArray): Boolean {
    if (bytes.size >= 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // MPEG-PS VobSub .sub, EBML/MKV, ZIP, PNG, PDF, RAR, GZIP
        if (b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && (b3 == 0xBA || b3 == 0xB3)) return true
        if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true
        if (b0 == 0x50 && b1 == 0x4B && (b2 == 0x03 || b2 == 0x05)) return true
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        if (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) return true
        if (b0 == 0x52 && b1 == 0x61 && b2 == 0x72 && b3 == 0x21) return true
        if (b0 == 0x1F && b1 == 0x8B) return true
    }
    if (bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) return true

    // Allow UTF-16 BOM or BOM-less UTF-16 text which naturally contains NUL bytes.
    if (hasUtf16Bom(bytes) || detectBomlessUtf16(bytes) != null) return false

    val sampleSize = minOf(bytes.size, 4096)
    var suspicious = 0
    for (i in 0 until sampleSize) {
        val v = bytes[i].toInt() and 0xFF
        if (v == 0 || (v < 0x09) || (v in 0x0E..0x1F)) suspicious++
    }
    return suspicious > sampleSize * 0.05
}

private fun hasUtf16Bom(bytes: ByteArray): Boolean = bytes.size >= 2 && (
    (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
        (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
    )

private fun detectBomlessUtf16(bytes: ByteArray): Charset? {
    if (bytes.size < 16 || bytes.size % 2 != 0) return null
    val samplePairs = minOf(bytes.size / 2, 128)
    var evenNuls = 0
    var oddNuls = 0
    for (i in 0 until samplePairs) {
        if (bytes[i * 2] == 0.toByte()) evenNuls++
        if (bytes[i * 2 + 1] == 0.toByte()) oddNuls++
    }
    return when {
        oddNuls >= samplePairs * 0.45 && evenNuls < samplePairs * 0.1 -> Charsets.UTF_16LE
        evenNuls >= samplePairs * 0.45 && oddNuls < samplePairs * 0.1 -> Charsets.UTF_16BE
        else -> null
    }
}

internal fun decodeUploadedSubtitleText(bytes: ByteArray, languageHint: String? = null): String {
    if (bytes.size >= 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) {
            return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32LE")).removePrefix("\uFEFF")
        }
        if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
            return String(bytes, 4, bytes.size - 4, Charset.forName("UTF-32BE")).removePrefix("\uFEFF")
        }
    }
    if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE).removePrefix("\uFEFF")
    }
    if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
        return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE).removePrefix("\uFEFF")
    }
    detectBomlessUtf16(bytes)?.let { charset ->
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    val utf8Offset = if (
        bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() &&
        bytes[1] == 0xBB.toByte() &&
        bytes[2] == 0xBF.toByte()
    ) 3 else 0

    val strictUtf8 = decodeStrict(bytes, utf8Offset, Charsets.UTF_8)
    if (strictUtf8 != null) {
        return repairUploadedUtf8Mojibake(strictUtf8.removePrefix("\uFEFF"))
    }

    val hintedCharset = languageHint?.let(::legacyCharsetForLanguage)
    if (hintedCharset != null) {
        decodeStrict(bytes, 0, Charset.forName(hintedCharset))?.let { return it.removePrefix("\uFEFF") }
    }

    // Score Arabic Windows-1256 vs Cyrillic Windows-1251 vs Western Windows-1252.
    val cp1252 = decodeLenient(bytes, Charset.forName("windows-1252"))
    val cp1256 = decodeStrict(bytes, 0, Charset.forName("windows-1256"))
    if (cp1256 != null && looksLikeLegacyArabic(cp1252, cp1256)) {
        return cp1256.removePrefix("\uFEFF")
    }
    val cp1251 = decodeStrict(bytes, 0, Charset.forName("windows-1251"))
    if (cp1251 != null && looksLikeLegacyCyrillic(cp1252, cp1251)) {
        return cp1251.removePrefix("\uFEFF")
    }
    return cp1252.removePrefix("\uFEFF")
}

private fun repairUploadedUtf8Mojibake(initial: String): String {
    var text = initial
    repeat(2) {
        val bad = UPLOAD_MOJIBAKE_REGEX.findAll(text).count()
        if (bad > 0) {
            val repaired = listOf("windows-1252", "ISO-8859-1").mapNotNull { name ->
                val charset = Charset.forName(name)
                if (!charset.newEncoder().canEncode(text)) null
                else decodeStrict(text.toByteArray(charset), 0, Charsets.UTF_8)
            }.minByOrNull { UPLOAD_MOJIBAKE_REGEX.findAll(it).count() }
            if (repaired != null && UPLOAD_MOJIBAKE_REGEX.findAll(repaired).count() < bad) {
                text = repaired
            }
        }
    }
    // Repair Arabic Windows-1256 accidentally decoded as Windows-1252 and re-saved as UTF-8.
    val letters = text.count(Char::isLetter).coerceAtLeast(1)
    val suspiciousLatin = text.count { it in '\u00C0'..'\u00FF' }
    if (suspiciousLatin >= 6 && suspiciousLatin.toDouble() / letters > 0.32) {
        val cp1252 = Charset.forName("windows-1252")
        if (cp1252.newEncoder().canEncode(text)) {
            val arabic = decodeStrict(text.toByteArray(cp1252), 0, Charset.forName("windows-1256"))
            if (arabic != null && arabic.count(::isArabicScriptChar).toDouble() / letters > 0.5) {
                text = arabic
            }
        }
    }
    return text
}

private fun looksLikeLegacyArabic(cp1252: String, cp1256: String): Boolean {
    val letters = cp1252.count(Char::isLetter).coerceAtLeast(1)
    val highLatin = cp1252.count { it in '\u00C0'..'\u00FF' }
    val arabicLetters = cp1256.count(::isArabicScriptChar)
    return highLatin >= 6 && highLatin.toDouble() / letters > 0.30 && arabicLetters.toDouble() / letters > 0.50
}

private fun looksLikeLegacyCyrillic(cp1252: String, cp1251: String): Boolean {
    val letters = cp1252.count(Char::isLetter).coerceAtLeast(1)
    val highLatin = cp1252.count { it in '\u00C0'..'\u00FF' }
    val cyrillic = cp1251.count { it in '\u0400'..'\u04FF' }
    return highLatin >= 10 && highLatin.toDouble() / letters > 0.45 && cyrillic.toDouble() / letters > 0.65
}

private fun decodeStrict(bytes: ByteArray, offset: Int, charset: Charset): String? = runCatching {
    charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
        .toString()
}.getOrNull()

private fun decodeLenient(bytes: ByteArray, charset: Charset): String =
    String(bytes, charset)

private fun legacyCharsetForLanguage(language: String): String? = when (canonicalSubtitleLanguageCode(language)) {
    "AR", "FA", "UR" -> "windows-1256"
    "RU", "UK", "BG" -> "windows-1251"
    "EL" -> "windows-1253"
    "HE" -> "windows-1255"
    "TR" -> "windows-1254"
    "PL", "CS", "RO", "HU" -> "windows-1250"
    "TH" -> "windows-874"
    "JA" -> "Shift_JIS"
    "ZH" -> "GB18030"
    "KO" -> "EUC-KR"
    else -> null
}

private fun looksLikeAss(text: String): Boolean =
    text.lineSequence().take(120).any { it.trim().equals("[Events]", ignoreCase = true) }

private fun looksLikeTtml(text: String): Boolean {
    val head = text.take(1024).lowercase(Locale.ROOT)
    return "<tt" in head && ("ttml" in head || "<body" in head || "<p " in head)
}

private fun looksLikeMicroDvd(text: String): Boolean =
    text.lineSequence().filter(String::isNotBlank).take(10).any { MICRODVD_LINE_REGEX.matches(it.trim()) }

private fun looksLikeSubViewer(text: String): Boolean =
    text.lineSequence().filter(String::isNotBlank).take(20).any { SUBVIEWER_TIME_REGEX.matches(it.trim()) }

internal fun parseMicroDvdSubtitleCues(raw: String, defaultFrameRate: Float = 23.976f): List<SubtitleCue> {
    var fps = defaultFrameRate.takeIf { it.isFinite() && it in 10f..120f }?.toDouble() ?: 23.976
    val cues = mutableListOf<SubtitleCue>()
    raw.lineSequence().forEach { line ->
        val match = MICRODVD_LINE_REGEX.matchEntire(line.trim()) ?: return@forEach
        val startFrame = match.groupValues[1].toLongOrNull() ?: return@forEach
        val endFrame = match.groupValues[2].toLongOrNull() ?: return@forEach
        val rawBody = match.groupValues[3].trim()
        // Optional MicroDVD FPS declaration cue: {1}{1}25.000
        if (cues.isEmpty() && startFrame <= 1 && endFrame <= 1) {
            val declaredFps = rawBody.replace(',', '.').toDoubleOrNull()
            if (declaredFps != null && declaredFps in 10.0..120.0) {
                fps = declaredFps
                return@forEach
            }
        }
        if (endFrame <= startFrame) return@forEach
        val cleaned = sanitizeSubtitleText(
            MICRODVD_TAG_REGEX.replace(rawBody, "").replace('|', '\n'),
        )
        if (cleaned.isNotBlank()) {
            cues += SubtitleCue(startFrame / fps, endFrame / fps, cleaned)
        }
    }
    return cues.sortedBy(SubtitleCue::startSeconds).take(MAX_SUBTITLE_CUES)
}

internal fun parseSubViewerSubtitleCues(raw: String): List<SubtitleCue> {
    val lines = raw.lines()
    val cues = mutableListOf<SubtitleCue>()
    var index = 0
    while (index < lines.size) {
        val match = SUBVIEWER_TIME_REGEX.matchEntire(lines[index].trim())
        if (match == null) {
            index++
            continue
        }
        val start = parseSubtitleTimestamp(match.groupValues[1])
        val end = parseSubtitleTimestamp(match.groupValues[2])
        index++
        val textLines = mutableListOf<String>()
        while (index < lines.size && lines[index].isNotBlank() && !SUBVIEWER_TIME_REGEX.matches(lines[index].trim())) {
            textLines += lines[index]
            index++
        }
        if (start != null && end != null && end > start) {
            val cleaned = sanitizeSubtitleText(
                textLines.joinToString("\n").replace("[br]", "\n", ignoreCase = true),
            )
            if (cleaned.isNotBlank()) cues += SubtitleCue(start, end, cleaned)
        }
    }
    return cues.sortedBy(SubtitleCue::startSeconds).take(MAX_SUBTITLE_CUES)
}

internal fun parseTtmlSubtitleCues(raw: String, defaultFrameRate: Float = 23.976f): List<SubtitleCue> {
    val doc = runCatching { Jsoup.parse(raw, "", Parser.xmlParser()) }.getOrNull() ?: return emptyList()
    val tt = doc.selectFirst("tt")
    val tickRate = tt?.attr("ttp:tickRate")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        ?: tt?.attr("tickRate")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        ?: 10_000_000.0
    val frameRate = tt?.attr("ttp:frameRate")?.toDoubleOrNull()?.takeIf { it in 10.0..120.0 }
        ?: tt?.attr("frameRate")?.toDoubleOrNull()?.takeIf { it in 10.0..120.0 }
        ?: defaultFrameRate.takeIf { it.isFinite() && it in 10f..120f }?.toDouble()
        ?: 23.976

    val cues = mutableListOf<SubtitleCue>()
    doc.select("p").forEach { paragraph ->
        val start = parseTtmlTime(paragraph.attr("begin"), tickRate, frameRate) ?: return@forEach
        val end = parseTtmlTime(paragraph.attr("end"), tickRate, frameRate)
            ?: parseTtmlTime(paragraph.attr("dur"), tickRate, frameRate)?.let { start + it }
            ?: return@forEach
        if (end <= start) return@forEach
        val text = sanitizeSubtitleText(extractTtmlText(paragraph))
        if (text.isNotBlank()) cues += SubtitleCue(start, end, text)
    }
    return cues.sortedBy(SubtitleCue::startSeconds).take(MAX_SUBTITLE_CUES)
}

private fun extractTtmlText(node: Node): String = buildString {
    node.childNodes().forEach { child ->
        when (child) {
            is TextNode -> append(child.text())
            is Element -> {
                if (child.normalName() == "br") append('\n')
                else append(extractTtmlText(child))
            }
        }
    }
}

private fun parseTtmlTime(raw: String, tickRate: Double, frameRate: Double): Double? {
    val value = raw.trim()
    if (value.isBlank()) return null
    val offsetMatch = TTML_OFFSET_TIME_REGEX.matchEntire(value)
    if (offsetMatch != null) {
        val amount = offsetMatch.groupValues[1].toDoubleOrNull() ?: return null
        return when (offsetMatch.groupValues[2].lowercase(Locale.ROOT)) {
            "h" -> amount * 3600.0
            "m" -> amount * 60.0
            "s" -> amount
            "ms" -> amount / 1000.0
            "f" -> amount / frameRate
            "t" -> amount / tickRate
            else -> null
        }
    }
    val parts = value.split(':')
    if (parts.size == 4) {
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val seconds = parts[2].toLongOrNull() ?: return null
        val frames = parts[3].substringBefore('.').toDoubleOrNull() ?: return null
        return hours * 3600.0 + minutes * 60.0 + seconds + frames / frameRate
    }
    return parseSubtitleTimestamp(value)
}

internal fun detectFilenameSubtitleLanguage(fileName: String): String? {
    val stem = fileName.substringBeforeLast('.')
    val tokens = stem.split(Regex("[\\s._\\-\\[\\]()]+")).filter(String::isNotBlank)
    for (token in tokens.asReversed()) {
        val lower = token.lowercase(Locale.ROOT)
        if (lower in setOf("sdh", "hi", "cc", "forced", "sub", "subs", "srt", "vtt", "ass", "ssa", "ttml")) continue
        SubtitleLanguage.entries.firstOrNull { it.displayName.equals(token, ignoreCase = true) }?.let { return it.code }
        if (token.length in 2..3) {
            val code = canonicalSubtitleLanguageCode(token)
            if (SubtitleLanguage.entries.any { it.code == code }) return code
        }
    }
    return null
}

internal fun detectUploadedSubtitleLanguage(fileName: String, cues: List<SubtitleCue>): Pair<String, String> {
    val sample = cues.take(80).joinToString(" ") { it.text }.take(12_000)
    val letters = sample.filter(Char::isLetter)
    if (letters.isNotEmpty()) {
        fun fraction(predicate: (Char) -> Boolean) = letters.count(predicate).toDouble() / letters.length
        when {
            fraction(::isArabicScriptChar) > 0.5 -> {
                val code = detectArabicScriptLanguage(sample)
                return code to displayNameForLanguageCode(code)
            }
            fraction { it in '\u0400'..'\u052F' } > 0.5 -> {
                val hint = detectFilenameSubtitleLanguage(fileName)?.takeIf { it in setOf("RU", "UK") } ?: "RU"
                return hint to displayNameForLanguageCode(hint)
            }
            fraction { it in '\u0370'..'\u03FF' } > 0.5 -> return "EL" to displayNameForLanguageCode("EL")
            fraction { it in '\u0590'..'\u05FF' } > 0.5 -> return "HE" to displayNameForLanguageCode("HE")
            fraction { it in '\u0900'..'\u097F' } > 0.5 -> return "HI" to displayNameForLanguageCode("HI")
            fraction { it in '\u0980'..'\u09FF' } > 0.5 -> return "BN" to displayNameForLanguageCode("BN")
            fraction { it in '\u0E00'..'\u0E7F' } > 0.5 -> return "TH" to displayNameForLanguageCode("TH")
            fraction { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' } > 0.5 -> return "KO" to displayNameForLanguageCode("KO")
            sample.any { it in '\u3040'..'\u30FF' } && fraction { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' } > 0.4 ->
                return "JA" to displayNameForLanguageCode("JA")
            fraction { it in '\u4E00'..'\u9FFF' } > 0.5 -> return "ZH" to displayNameForLanguageCode("ZH")
        }
    }

    detectFilenameSubtitleLanguage(fileName)?.let { code ->
        return code to displayNameForLanguageCode(code)
    }

    detectLatinWordsLanguage(sample)?.let { code ->
        return code to displayNameForLanguageCode(code)
    }

    return "UND" to "Custom"
}

private fun detectArabicScriptLanguage(sample: String): String {
    val normalized = Normalizer.normalize(sample, Normalizer.Form.NFKC)
    val words = normalized.split(Regex("[^\\p{L}]+"))
    val urduMarkers = setOf("ہے", "ہیں", "اور", "کیا", "نہیں", "تھا", "میں")
    val persianMarkers = setOf("است", "هست", "هستم", "نیست", "برای", "این", "شما", "منو", "میشه", "بود")
    return when {
        words.count { it in urduMarkers } >= 3 || words.count { w -> w.any { it in "ںےٹڈڑ" } } >= 4 -> "UR"
        words.count { it in persianMarkers } >= 3 || words.count { w -> w.any { it in "پچژگ" } } >= 4 -> "FA"
        else -> "AR"
    }
}

private fun detectLatinWordsLanguage(sample: String): String? {
    val words = sample.lowercase(Locale.ROOT).split(Regex("[^\\p{L}]+")).toSet()
    val markers = mapOf(
        "EN" to setOf("the", "you", "your", "are", "what", "with", "have", "this", "that", "we"),
        "ES" to setOf("estás", "estoy", "quiero", "tienes", "pero", "aquí", "gracias", "usted", "porque"),
        "FR" to setOf("vous", "nous", "avec", "pour", "cette", "être", "suis", "mais", "bonjour", "merci"),
        "DE" to setOf("ich", "nicht", "dich", "wir", "ist", "sind", "haben", "hier", "aber", "danke"),
        "IT" to setOf("sono", "siamo", "questo", "voglio", "grazie", "perché", "cosa", "della", "anche"),
        "PT" to setOf("você", "vocês", "não", "estou", "obrigado", "obrigada", "isso", "então"),
        "TR" to setOf("ben", "sen", "için", "değil", "evet", "hayır", "neden", "teşekkür"),
        "NL" to setOf("jij", "jouw", "niet", "zijn", "hebben", "maar", "dank", "waarom"),
    )
    val scores = markers.mapValues { (_, values) -> values.count { it in words } }
        .entries.sortedByDescending { it.value }
    return scores.firstOrNull()
        ?.takeIf { it.value >= 3 && it.value - (scores.getOrNull(1)?.value ?: 0) >= 2 }
        ?.key
}

private fun displayNameForLanguageCode(code: String): String =
    SubtitleLanguage.entries.firstOrNull { it.code == code }?.displayName ?: "Custom"

private fun isArabicScriptChar(ch: Char): Boolean =
    ch.isLetter() && (ch in '\u0600'..'\u06FF' || ch in '\uFB50'..'\uFEFF')

private val UPLOAD_MOJIBAKE_REGEX = Regex("[ÃÂØÙÐÑ][\\u0080-\\u00BF]|â[€™œ]|ï»¿")
private val MICRODVD_LINE_REGEX = Regex("^\\{(\\d+)\\}\\{(\\d+)\\}(.+)$")
private val MICRODVD_TAG_REGEX = Regex("\\{[^}]+\\}")
private val SUBVIEWER_TIME_REGEX = Regex("^(\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3})\\s*,\\s*(\\d{1,2}:\\d{2}:\\d{2}[.,]\\d{1,3})$")
private val TTML_OFFSET_TIME_REGEX = Regex("^(\\d+(?:\\.\\d+)?)(h|m|s|ms|f|t)$", RegexOption.IGNORE_CASE)
