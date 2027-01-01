package com.aliflix.app.player

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToLong

internal enum class ReleaseConfidence(val weight: Int) {
    STREAM_DETECTED(1),
    EDITION_MATCHED(2),
    EXACT_SOURCE(3),
}

internal data class VideoReleaseInfo(
    val rawReleaseName: String = "",
    val title: String = "",
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val resolution: String = "",
    val bitDepth: String = "",
    val dynamicRange: String = "",
    val sourceType: String = "",
    val edition: String = "",
    val sizeTag: String = "",
    val audioCodec: String = "",
    val audioChannels: String = "",
    val audioObjectTag: String = "",
    val videoCodec: String = "",
    val releaseGroup: String = "",
    val frameRate: String = "",
    val confidence: ReleaseConfidence = ReleaseConfidence.STREAM_DETECTED,
    val sourceSignal: String = "",
) {
    fun hasTechnicalSignals(): Boolean = listOf(
        rawReleaseName,
        resolution,
        bitDepth,
        dynamicRange,
        sourceType,
        edition,
        sizeTag,
        audioCodec,
        audioChannels,
        audioObjectTag,
        videoCodec,
        releaseGroup,
    ).any { it.isNotBlank() }

    fun digitalTags(): List<String> = buildList {
        fun addUnique(tag: String) {
            val clean = tag.trim()
            if (clean.isNotBlank() && none { it.equals(clean, ignoreCase = true) }) {
                add(clean)
            }
        }
        addUnique(resolution)
        addUnique(bitDepth)
        addUnique(dynamicRange)
        addUnique(edition)
        addUnique(sourceType)
        addUnique(sizeTag)
        val audioCombined = buildString {
            if (audioCodec.isNotBlank()) append(audioCodec)
            if (audioChannels.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(audioChannels)
            }
            if (audioObjectTag.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(audioObjectTag)
            }
        }.trim()
        addUnique(audioCombined)
        addUnique(videoCodec)
        addUnique(releaseGroup)
    }

    fun displayReleaseName(): String {
        val cleanedRaw = VideoReleaseParser.cleanWrapperNoise(rawReleaseName)
        if (confidence == ReleaseConfidence.EXACT_SOURCE && cleanedRaw.isNotBlank()) {
            val baseStem = if (VideoReleaseParser.startsWithTechnicalTag(cleanedRaw) && title.isNotBlank()) {
                val head = buildTitlePrefix()
                val spaceStyled = cleanedRaw.count { it == ' ' } > cleanedRaw.count { it == '.' }
                if (spaceStyled) "$head $cleanedRaw" else "$head.$cleanedRaw"
            } else {
                cleanedRaw
            }
            // Append only verified binary/track tags missing from the source name (never duplicate).
            val missing = buildList {
                if (bitDepth.isNotBlank() && !containsToken(baseStem, bitDepth)) add(bitDepth)
                if (dynamicRange.isNotBlank() && !containsToken(baseStem, dynamicRange)) add(dynamicRange)
                if (audioObjectTag.isNotBlank() && !containsToken(baseStem, audioObjectTag)) add(audioObjectTag)
                if (sizeTag.isNotBlank() && !containsToken(baseStem, sizeTag)) add(sizeTag)
            }
            if (missing.isEmpty() || baseStem.length > 140) return baseStem
            val joiner = if (baseStem.contains(' ') && !baseStem.contains('.')) " " else "."
            val suffix = missing.joinToString(joiner)
            return if (releaseGroup.isNotBlank() && baseStem.endsWith("-$releaseGroup")) {
                val withoutGroup = baseStem.removeSuffix("-$releaseGroup").trimEnd('.', ' ')
                "$withoutGroup$joiner$suffix-$releaseGroup"
            } else {
                "$baseStem$joiner$suffix"
            }
        }
        return buildSynthesizedReleaseName()
    }

    fun sanitizedFileName(extension: String = "mp4"): String {
        val ext = extension.trim().trimStart('.').ifBlank { "mp4" }
        val raw = displayReleaseName().ifBlank { buildTitlePrefix() }.ifBlank { "Aliflix-video" }
        val clean = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.', '-', '_')
            .take(180)
            .trimEnd('.', ' ')
            .ifBlank { "Aliflix-video" }
        return "$clean.$ext"
    }

    fun toJson(): String = JSONObject().apply {
        put("rawReleaseName", rawReleaseName)
        put("title", title)
        year?.let { put("year", it) }
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
        put("resolution", resolution)
        put("bitDepth", bitDepth)
        put("dynamicRange", dynamicRange)
        put("sourceType", sourceType)
        put("edition", edition)
        put("sizeTag", sizeTag)
        put("audioCodec", audioCodec)
        put("audioChannels", audioChannels)
        put("audioObjectTag", audioObjectTag)
        put("videoCodec", videoCodec)
        put("releaseGroup", releaseGroup)
        put("frameRate", frameRate)
        put("confidence", confidence.name)
        put("sourceSignal", sourceSignal)
    }.toString()

    private fun buildTitlePrefix(): String {
        val cleanTitle = title
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), ".")
            .replace("..", ".")
        return buildString {
            if (cleanTitle.isNotBlank()) append(cleanTitle)
            if (season != null && episode != null) {
                if (isNotEmpty()) append('.')
                append("S%02dE%02d".format(Locale.ROOT, season, episode))
            } else if (year != null && year in 1900..2099) {
                if (isNotEmpty()) append('.')
                append(year)
            }
        }
    }

    private fun buildSynthesizedReleaseName(): String {
        val prefix = buildTitlePrefix()
        val parts = mutableListOf<String>()
        if (prefix.isNotBlank()) parts += prefix
        if (edition.isNotBlank()) parts += edition.replace(' ', '.')
        if (resolution.isNotBlank()) parts += resolution
        if (bitDepth.isNotBlank()) parts += bitDepth
        if (dynamicRange.isNotBlank()) parts += dynamicRange
        if (sourceType.isNotBlank()) parts += sourceType
        if (sizeTag.isNotBlank()) parts += sizeTag
        val compactAudio = buildString {
            if (audioCodec.isNotBlank()) {
                val normalizedCodec = when (audioCodec.uppercase(Locale.ROOT)) {
                    "DD+" -> "DDP"
                    else -> audioCodec.replace(" ", ".")
                }
                append(normalizedCodec)
            }
            if (audioChannels.isNotBlank()) {
                if (isNotEmpty() && !audioChannels.equals("5.1", true) && !audioChannels.equals("7.1", true) && !audioChannels.equals("2.0", true)) {
                    append('.')
                }
                append(audioChannels)
            }
            if (audioObjectTag.isNotBlank()) {
                if (isNotEmpty()) append('.')
                append(audioObjectTag)
            }
        }
        if (compactAudio.isNotBlank()) parts += compactAudio
        if (videoCodec.isNotBlank()) parts += videoCodec.replace(' ', '.')
        val joined = parts.joinToString(".")
        return if (releaseGroup.isNotBlank() && joined.isNotBlank()) "$joined-$releaseGroup" else joined
    }

    private fun containsToken(haystack: String, token: String): Boolean {
        val normHaystack = haystack.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9+]+"), "")
        val normToken = token.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9+]+"), "")
        return normToken.isNotBlank() && normToken in normHaystack
    }

    companion object {
        fun fromJson(raw: String?): VideoReleaseInfo? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(raw)
                val confidence = runCatching {
                    ReleaseConfidence.valueOf(o.optString("confidence", ReleaseConfidence.STREAM_DETECTED.name))
                }.getOrDefault(ReleaseConfidence.STREAM_DETECTED)
                VideoReleaseInfo(
                    rawReleaseName = o.optString("rawReleaseName"),
                    title = o.optString("title"),
                    year = o.optInt("year").takeIf { o.has("year") && it in 1900..2099 },
                    season = o.optInt("season").takeIf { o.has("season") && it >= 0 },
                    episode = o.optInt("episode").takeIf { o.has("episode") && it > 0 },
                    resolution = o.optString("resolution"),
                    bitDepth = o.optString("bitDepth"),
                    dynamicRange = o.optString("dynamicRange"),
                    sourceType = o.optString("sourceType"),
                    edition = o.optString("edition"),
                    sizeTag = o.optString("sizeTag"),
                    audioCodec = o.optString("audioCodec"),
                    audioChannels = o.optString("audioChannels"),
                    audioObjectTag = o.optString("audioObjectTag"),
                    videoCodec = o.optString("videoCodec"),
                    releaseGroup = o.optString("releaseGroup"),
                    frameRate = o.optString("frameRate"),
                    confidence = confidence,
                    sourceSignal = o.optString("sourceSignal"),
                ).takeIf { it.hasTechnicalSignals() || it.title.isNotBlank() }
            }.getOrNull()
        }
    }
}

internal object VideoReleaseParser {
    private val EXT_STRIP_REGEX = Regex("(?i)\\.(?:mp4|m4v|mkv|webm|mov|avi|ts|m2ts|flv|wmv|m3u8)$")
    private val WRAPPER_PREFIX_REGEX = Regex("(?i)^(?:watch\\s+|stream\\s+)")
    private val WRAPPER_SUFFIX_REGEX = Regex("(?i)\\s+-\\s+(?:voe|byse|filemoon|vidmoly|doodstream|streamtape|mixdrop)\\s*(?:\\|.*)?$")
    private val QUALITY_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(2160p|1440p|1080p|1080i|720p|576p|480p|360p|4K|UHD)(?:$|[\\s._\\-\\]\\)])")
    private val BIT_DEPTH_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(12bit|12-bit|10bit|10-bit|Hi10P|8bit)(?:$|[\\s._\\-\\]\\)])")
    private val DYNAMIC_RANGE_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(HDR10\\+|HDR10Plus|HDR10|DoVi|Dolby[.\\s]?Vision|DV|HDR|HLG)(?:$|[\\s._\\-\\]\\)])")
    private val SOURCE_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(WEB-?DL|WEBRip|WEB|BluRay|Blu-?Ray|BDRip|BRRip|REMUX|HDRip|DVDRip|HDTV)(?:$|[\\s._\\-\\]\\)])")
    private val EDITION_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(REMASTERED|EXTENDED|DIRECTOR'?S[.\\s]?CUT|UNRATED|IMAX|THEATRICAL|HYBRID|PROPER|REPACK|rem)(?:$|[\\s._\\-\\]\\)])")
    private val SIZE_TAG_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])(\\d{3,5}MB|\\d+(?:\\.\\d{1,2})?GB)(?:$|[\\s._\\-\\]\\)])")
    private val EPISODE_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[\\](])S(\\d{1,2})[\\s._\\-]*E(\\d{1,3})(?:$|[\\s._\\-\\]\\)])")
    private val YEAR_REGEX = Regex("(?<=^|[\\s._\\-\\[\\](])((?:19\\d{2})|(?:20[0-3]\\d))(?=$|[\\s._\\-\\]\\)])")
    private val GROUP_REGEX = Regex("-([A-Za-z0-9]{2,20}(?:\\[[A-Za-z0-9._-]{2,12}\\])?)$")
    private val NON_GROUP_SUFFIXES = setOf(
        "dl", "rip", "hd", "ma", "x264", "x265", "h264", "h265", "hevc", "avc", "av1",
        "1080p", "2160p", "720p", "480p", "360p", "10bit", "8bit", "dts", "ddp", "aac",
        "ac3", "eac3", "atmos", "web", "webrip", "bluray", "rem", "remastered", "hdr", "hdr10",
    )
    private val NON_NAME_HINTS = setOf(
        "watch", "player", "embed", "video", "stream", "index", "master", "playlist", "chunklist", "segment",
    )
    private val GENERIC_CDN_STEM_REGEX = Regex(
        "(?i)^(?:video|stream|index|master|playlist|hls|chunklist|media|output|source|segment|manifest|file|movie|episode|ep|track|vid|v|hd|sd|uhd)[ ._\\-]*(?:\\d{3,4}[pi]?|4k|uhd|hd|sd|low|med|high)(?:[ ._\\-]*(?:hls|mp4|ts|m3u8|\\d+(?:\\.\\d+)?(?:gb|mb)))?$",
    )

    fun cleanWrapperNoise(raw: String): String {
        var value = raw.trim()
        if (value.isBlank()) return ""
        value = WRAPPER_PREFIX_REGEX.replaceFirst(value, "").trim()
        value = WRAPPER_SUFFIX_REGEX.replaceFirst(value, "").trim()
        value = EXT_STRIP_REGEX.replaceFirst(value, "").trim()
        return value
    }

    fun startsWithTechnicalTag(text: String): Boolean {
        val firstToken = text.trim().split(Regex("[\\s._\\-]+"), limit = 2).firstOrNull().orEmpty()
        return firstToken.matches(Regex("(?i)(?:2160p|1440p|1080p|1080i|720p|576p|480p|4K|UHD|WEBRip|WEB-?DL|WEB|BluRay|REMUX|10bit|x264|x265|HEVC|H\\.?264)"))
    }

    fun looksInformativeReleaseName(raw: String): Boolean {
        val clean = cleanWrapperNoise(raw)
        if (clean.length < 4) return false
        val lower = clean.lowercase(Locale.ROOT)
        if (lower in NON_NAME_HINTS || GENERIC_CDN_STEM_REGEX.matches(clean)) return false
        return QUALITY_REGEX.containsMatchIn(clean) ||
            SOURCE_REGEX.containsMatchIn(clean) ||
            GROUP_REGEX.containsMatchIn(clean) ||
            BIT_DEPTH_REGEX.containsMatchIn(clean) ||
            EDITION_REGEX.containsMatchIn(clean) ||
            Regex("(?i)(?:x264|x265|hevc|h\\.?264|h\\.?265|av1|ddp|dd\\+|dts|atmos|6ch|\\d{3,5}MB)").containsMatchIn(clean)
    }

    fun parseReleaseString(
        raw: String,
        fallbackTitle: String = "",
        fallbackYear: Int? = null,
        season: Int? = null,
        episode: Int? = null,
        confidence: ReleaseConfidence = ReleaseConfidence.EXACT_SOURCE,
        sourceSignal: String = "filename",
    ): VideoReleaseInfo? {
        val cleaned = cleanWrapperNoise(raw)
        if (cleaned.isBlank()) return null

        val res = QUALITY_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { token ->
            when (token.uppercase(Locale.ROOT)) {
                "4K", "UHD" -> "2160p"
                "1080I" -> "1080p"
                else -> token.lowercase(Locale.ROOT)
            }
        }.orEmpty()

        val bitDepth = BIT_DEPTH_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { token ->
            when (token.lowercase(Locale.ROOT)) {
                "10-bit", "10bit", "hi10p" -> "10bit"
                "12-bit", "12bit" -> "12bit"
                else -> "8bit"
            }
        }.orEmpty()

        val dynamicRange = DYNAMIC_RANGE_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { token ->
            when {
                token.equals("DoVi", true) || token.equals("DV", true) || token.contains("Vision", true) -> "DV"
                token.contains("+", ignoreCase = true) || token.equals("HDR10Plus", true) -> "HDR10+"
                token.equals("HDR10", true) -> "HDR10"
                token.equals("HLG", true) -> "HLG"
                else -> "HDR"
            }
        }.orEmpty()

        val sourceType = SOURCE_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { token ->
            when {
                token.equals("WEBDL", true) || token.equals("WEB-DL", true) -> "WEB-DL"
                token.equals("WEBRIP", true) -> "WEBRip"
                token.equals("WEB", true) -> "WEB"
                token.contains("bluray", true) || token.contains("blu-ray", true) -> "BluRay"
                token.equals("BDRIP", true) -> "BDRip"
                token.equals("BRRIP", true) -> "BRRip"
                token.equals("REMUX", true) -> "REMUX"
                token.equals("HDRIP", true) -> "HDRip"
                token.equals("DVDRIP", true) -> "DVDRip"
                else -> "HDTV"
            }
        }.orEmpty()

        val edition = EDITION_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.let { token ->
            when {
                token.equals("rem", true) || token.equals("REMASTERED", true) -> "REMASTERED"
                token.contains("director", true) -> "DIRECTORS.CUT"
                else -> token.uppercase(Locale.ROOT)
            }
        }.orEmpty()

        val sizeTag = SIZE_TAG_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT).orEmpty()

        val audioCodecTokens = mutableListOf<String>()
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])TrueHD(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "TrueHD"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])DTS-?HD[.\\s]?MA(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "DTS-HD.MA"
        else if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])DTS(?:-?HD)?(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "DTS"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])(?:DD\\+|DDP|EAC3)(?:\\s*\\d(?:\\.\\d)?)?(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) {
            val plus = Regex("(?i)(?:^|[\\s._\\-\\[\\](])DD\\+").containsMatchIn(cleaned)
            val ddp = Regex("(?i)(?:^|[\\s._\\-\\[\\](])DDP").containsMatchIn(cleaned)
            audioCodecTokens += if (plus) "DD+" else if (ddp) "DDP" else "EAC3"
        } else if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])(?:DD\\d(?:\\.\\d)?|AC3)(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) {
            audioCodecTokens += "DD"
        }
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])AAC(?:\\s*\\d(?:\\.\\d)?)?(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "AAC"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])FLAC(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "FLAC"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])Opus(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) audioCodecTokens += "Opus"

        val channels = Regex("(?i)(?:7\\.1|5\\.1|2\\.0|6CH|8CH|2CH)").find(cleaned)?.value?.uppercase(Locale.ROOT).orEmpty()
        val objectTag = if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])Atmos(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) "Atmos" else ""

        val videoCodecTokens = mutableListOf<String>()
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])x265(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "x265"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])HEVC(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "HEVC"
        if (videoCodecTokens.isEmpty() && Regex("(?i)(?:^|[\\s._\\-\\[\\](])H\\.?265(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "H265"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])x264(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "x264"
        if (videoCodecTokens.isEmpty() && Regex("(?i)(?:^|[\\s._\\-\\[\\](])(?:H\\.?264|AVC)(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) {
            videoCodecTokens += if (Regex("(?i)H\\.?264").containsMatchIn(cleaned)) "H264" else "AVC"
        }
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])AV1(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "AV1"
        if (Regex("(?i)(?:^|[\\s._\\-\\[\\](])VP9(?:$|[\\s._\\-\\]\\)])").containsMatchIn(cleaned)) videoCodecTokens += "VP9"

        val group = GROUP_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.takeIf { candidate ->
            candidate.lowercase(Locale.ROOT).substringBefore('[') !in NON_GROUP_SUFFIXES &&
                candidate.any(Char::isLetter)
        }.orEmpty()

        val epMatch = EPISODE_REGEX.find(cleaned)
        val parsedSeason = season ?: epMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val parsedEpisode = episode ?: epMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
        val parsedYear = fallbackYear ?: YEAR_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val hasAnyTag = listOf(res, bitDepth, dynamicRange, sourceType, edition, sizeTag, channels, objectTag, group).any { it.isNotBlank() } ||
            audioCodecTokens.isNotEmpty() || videoCodecTokens.isNotEmpty()
        if (!hasAnyTag && fallbackTitle.isBlank()) return null

        val extractedTitle = fallbackTitle.ifBlank {
            val stopIndex = listOfNotNull(
                epMatch?.range?.first,
                QUALITY_REGEX.find(cleaned)?.range?.first,
                SOURCE_REGEX.find(cleaned)?.range?.first,
                YEAR_REGEX.find(cleaned)?.range?.first,
            ).minOrNull() ?: cleaned.length
            cleaned.substring(0, stopIndex)
                .replace(Regex("(?i)^[A-Za-z0-9]{2,12}-"), "")
                .replace('.', ' ')
                .replace('_', ' ')
                .trim(' ', '-', '_', '.')
        }

        return VideoReleaseInfo(
            rawReleaseName = cleaned,
            title = extractedTitle,
            year = parsedYear,
            season = parsedSeason,
            episode = parsedEpisode,
            resolution = res,
            bitDepth = bitDepth,
            dynamicRange = dynamicRange,
            sourceType = sourceType,
            edition = edition,
            sizeTag = sizeTag,
            audioCodec = audioCodecTokens.joinToString(" "),
            audioChannels = channels,
            audioObjectTag = objectTag,
            videoCodec = videoCodecTokens.joinToString("."),
            releaseGroup = group,
            confidence = confidence,
            sourceSignal = sourceSignal,
        )
    }

    fun parseHlsMasterManifest(
        manifest: String,
        preferredHeight: Int? = null,
        title: String = "",
        year: Int? = null,
        season: Int? = null,
        episode: Int? = null,
        durationMs: Long = 0L,
    ): VideoReleaseInfo? {
        if (manifest.isBlank() || !manifest.contains("#EXTM3U")) return null
        val lines = manifest.lines()
        val streams = mutableListOf<Map<String, String>>()
        val audios = mutableListOf<Map<String, String>>()

        lines.forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                streams += parseHlsAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
            } else if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO", ignoreCase = true)) {
                audios += parseHlsAttributes(line.removePrefix("#EXT-X-MEDIA:"))
            }
        }
        if (streams.isEmpty()) return null

        val chosen = streams.maxByOrNull { attrs ->
            val height = attrs["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: 0
            val prefScore = if (preferredHeight != null && preferredHeight > 0) {
                if (height == preferredHeight) 10_000_000 else -kotlin.math.abs(height - preferredHeight) * 100
            } else height * 100
            val bandwidth = (attrs["AVERAGE-BANDWIDTH"] ?: attrs["BANDWIDTH"])?.toIntOrNull() ?: 0
            prefScore + (bandwidth / 10_000)
        } ?: return null

        val resParts = chosen["RESOLUTION"]?.split('x', 'X')
        val width = resParts?.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
        val height = resParts?.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
        val resolution = resolutionFromDimensions(width, height)
        val codecs = chosen["CODECS"].orEmpty()
        val videoRange = chosen["VIDEO-RANGE"].orEmpty().uppercase(Locale.ROOT)
        val fpsRaw = chosen["FRAME-RATE"].orEmpty()
        val avgBandwidth = (chosen["AVERAGE-BANDWIDTH"] ?: chosen["BANDWIDTH"])?.toLongOrNull() ?: 0L
        val audioGroup = chosen["AUDIO"]
        val groupAudios = audios.filter { audioGroup == null || it["GROUP-ID"] == audioGroup }
        val chosenAudio = groupAudios.firstOrNull { it["DEFAULT"].equals("YES", true) }
            ?: groupAudios.maxByOrNull { (it["CHANNELS"] ?: "").substringBefore('/').toIntOrNull() ?: 0 }

        var videoCodec = ""
        var bitDepth = ""
        var dynamicRange = ""
        var audioCodec = ""
        var audioChannels = ""
        var audioObject = ""

        codecs.split(',').map { it.trim().lowercase(Locale.ROOT) }.forEach { token ->
            when {
                token.startsWith("dvh1") || token.startsWith("dvhe") || token.startsWith("dav1") -> {
                    dynamicRange = "DV"
                    bitDepth = "10bit"
                    if (videoCodec.isBlank()) videoCodec = if (token.startsWith("dav1")) "AV1" else "HEVC"
                }
                token.startsWith("hvc1") || token.startsWith("hev1") -> {
                    videoCodec = "HEVC"
                    val profile = token.split('.').getOrNull(1)?.toIntOrNull()
                    if (profile == 2 || profile == 4) bitDepth = "10bit"
                }
                token.startsWith("avc1") -> {
                    if (videoCodec.isBlank()) videoCodec = "H264"
                    if (token.startsWith("avc1.6e")) bitDepth = "10bit"
                }
                token.startsWith("av01") -> {
                    videoCodec = "AV1"
                    val bits = token.split('.').getOrNull(2)?.filter(Char::isDigit)?.toIntOrNull()
                    if (bits != null && bits >= 10) bitDepth = "${bits}bit"
                }
                token.startsWith("vp09") -> {
                    videoCodec = "VP9"
                    val profile = token.split('.').getOrNull(1)?.toIntOrNull()
                    if (profile == 2 || profile == 3) bitDepth = "10bit"
                }
                token.startsWith("ec-3") || token.contains("ec3") -> audioCodec = "DD+"
                token.startsWith("ac-3") -> audioCodec = "DD"
                token.startsWith("dtsc") || token.startsWith("dtse") || token.startsWith("dtsh") || token.startsWith("dtsl") -> audioCodec = "DTS"
                token.startsWith("mp4a") -> if (audioCodec.isBlank()) audioCodec = "AAC"
                token.startsWith("opus") -> if (audioCodec.isBlank()) audioCodec = "Opus"
                token.startsWith("flac") -> audioCodec = "FLAC"
            }
        }

        if (dynamicRange.isBlank()) {
            dynamicRange = when (videoRange) {
                "PQ" -> "HDR10"
                "HLG" -> "HLG"
                else -> ""
            }
        }
        if ((dynamicRange == "HDR10" || dynamicRange == "HDR10+" || dynamicRange == "HLG") && bitDepth.isBlank()) {
            bitDepth = "10bit"
        }

        chosenAudio?.let { audioAttrs ->
            val ch = audioAttrs["CHANNELS"].orEmpty()
            val name = audioAttrs["NAME"].orEmpty()
            val numCh = ch.substringBefore('/').toIntOrNull() ?: 0
            audioChannels = when {
                numCh >= 8 || name.contains("7.1") -> "7.1"
                numCh == 6 || name.contains("5.1") -> "5.1"
                numCh == 2 || name.contains("2.0") -> "2.0"
                else -> ""
            }
            if (ch.contains("JOC", ignoreCase = true) || name.contains("atmos", ignoreCase = true)) {
                audioObject = "Atmos"
                if (audioCodec.isBlank() || audioCodec == "AAC") audioCodec = "DD+"
            }
        }

        val estimatedSize = if (avgBandwidth > 0 && durationMs > 30_000L) {
            formatSizeTag((avgBandwidth.toDouble() * durationMs / 8_000.0).roundToLong())
        } else ""

        return VideoReleaseInfo(
            title = title,
            year = year,
            season = season,
            episode = episode,
            resolution = resolution,
            bitDepth = bitDepth,
            dynamicRange = dynamicRange,
            sourceType = if (resolution.isNotBlank()) "WEB" else "",
            sizeTag = estimatedSize,
            audioCodec = audioCodec,
            audioChannels = audioChannels,
            audioObjectTag = audioObject,
            videoCodec = videoCodec,
            frameRate = fpsRaw,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = "hls-master",
        ).takeIf { it.hasTechnicalSignals() }
    }

    /** Extracts container atoms (MP4 ©nam/©too/dvcC/dec3/hvcC, MKV SegmentInfo.Title, H.264/H.265 SEI). */
    fun parseBinaryStreamBytes(
        bytes: ByteArray,
        title: String = "",
        year: Int? = null,
        season: Int? = null,
        episode: Int? = null,
    ): VideoReleaseInfo? {
        if (bytes.size < 16) return null
        val latin = String(bytes, StandardCharsets.ISO_8859_1)

        var rawTitle = ""
        var videoCodec = ""
        var bitDepth = ""
        var dynamicRange = ""
        var audioCodec = ""
        var audioObject = ""

        // 1. Scan H.264/H.265 SEI User Data Unregistered payloads (present in raw TS, fMP4, and MP4 packets).
        Regex("x264\\s*-\\s*core\\s+\\d{2,4}").find(latin)?.let { videoCodec = "x264" }
        if (Regex("x265\\s*(?:/|core|\\(|\\d\\.\\d)").containsMatchIn(latin)) {
            videoCodec = "x265"
        }

        // 2. Scan MP4/QuickTime ©nam (title) and ©too (encoder tool) boxes.
        findBoxStringPayload(bytes, byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte()))?.let {
            if (looksInformativeReleaseName(it)) rawTitle = it
        }
        findBoxStringPayload(bytes, byteArrayOf(0xA9.toByte(), 't'.code.toByte(), 'o'.code.toByte(), 'o'.code.toByte()))?.let { tool ->
            if (tool.contains("x264", true)) videoCodec = "x264"
            else if (tool.contains("x265", true)) videoCodec = "x265"
        }

        // 3. Scan MP4 Dolby Vision (dvcC / dvvC), HEVC (hvcC), AVC (avcC), AV1 (av1C), VP9 (vpcC),
        // HDR color (colr/mdcv), and audio boxes (dec3/dac3/ddts/mp4a/Opus/fLaC).
        if (indexOfAscii(bytes, "dvcC") >= 0 || indexOfAscii(bytes, "dvvC") >= 0) {
            dynamicRange = "DV"
            bitDepth = "10bit"
        }
        val hvccIdx = indexOfAscii(bytes, "hvcC")
        if (hvccIdx >= 0) {
            if (videoCodec.isBlank()) videoCodec = "HEVC"
            // HEVCDecoderConfigurationRecord starts at hvccIdx + 4: byte +1 low 5 bits = general_profile_idc (2 = Main 10).
            if (hvccIdx + 6 < bytes.size) {
                val profileIdc = bytes[hvccIdx + 5].toInt() and 0x1F
                if (profileIdc == 2 || profileIdc == 4) bitDepth = "10bit"
            }
            if (bitDepth.isBlank() && hvccIdx + 21 < bytes.size) {
                val lumaBits = (bytes[hvccIdx + 20].toInt() and 0x03) + 8
                if (lumaBits >= 10) bitDepth = "${lumaBits}bit"
            }
        }
        val avccIdx = indexOfAscii(bytes, "avcC")
        if (avccIdx >= 0) {
            if (videoCodec.isBlank()) videoCodec = "H264"
            if (avccIdx + 6 < bytes.size && (bytes[avccIdx + 5].toInt() and 0xFF) == 0x6E) {
                bitDepth = "10bit"
            }
        }
        if (videoCodec.isBlank() && indexOfAscii(bytes, "av1C") >= 0) {
            videoCodec = "AV1"
        }
        if (videoCodec.isBlank() && indexOfAscii(bytes, "vpcC") >= 0) {
            videoCodec = "VP9"
        }
        if (dynamicRange.isBlank()) {
            val colrIdx = indexOfAscii(bytes, "colr")
            if (colrIdx >= 0 && colrIdx + 14 < bytes.size &&
                bytes[colrIdx + 4] == 'n'.code.toByte() && bytes[colrIdx + 5] == 'c'.code.toByte() &&
                bytes[colrIdx + 6] == 'l'.code.toByte() && bytes[colrIdx + 7] == 'x'.code.toByte()
            ) {
                val transfer = ((bytes[colrIdx + 10].toInt() and 0xFF) shl 8) or (bytes[colrIdx + 11].toInt() and 0xFF)
                when (transfer) {
                    16 -> {
                        dynamicRange = "HDR10"
                        if (bitDepth.isBlank()) bitDepth = "10bit"
                    }
                    18 -> {
                        dynamicRange = "HLG"
                        if (bitDepth.isBlank()) bitDepth = "10bit"
                    }
                }
            } else if (indexOfAscii(bytes, "mdcv") >= 0) {
                dynamicRange = "HDR10"
                if (bitDepth.isBlank()) bitDepth = "10bit"
            }
        }
        val dec3Idx = indexOfAscii(bytes, "dec3")
        if (dec3Idx >= 0) {
            audioCodec = "DD+"
            // Wait: in EC3SpecificBox, flag_ec3_extension_type_a (Atmos JOC) appears inside trailing bytes if > 5 bytes.
            if (dec3Idx + 12 < bytes.size) {
                val window = latin.substring(dec3Idx, minOf(latin.length, dec3Idx + 64))
                if (window.contains("JOC", ignoreCase = true)) audioObject = "Atmos"
            }
        } else if (indexOfAscii(bytes, "dac3") >= 0) {
            audioCodec = "DD"
        } else if (indexOfAscii(bytes, "ddts") >= 0) {
            audioCodec = "DTS"
        } else if (indexOfAscii(bytes, "dOps") >= 0 || indexOfAscii(bytes, "OpusHead") >= 0) {
            audioCodec = "Opus"
        } else if (indexOfAscii(bytes, "dfLa") >= 0 || indexOfAscii(bytes, "fLaC") >= 0) {
            audioCodec = "FLAC"
        } else if (indexOfAscii(bytes, "mp4a") >= 0) {
            audioCodec = "AAC"
        }

        // 3b. Scan MPEG-TS PMT (188-byte sync 0x47 packets) when container is MPEG-TS.
        if ((videoCodec.isBlank() || audioCodec.isBlank()) && bytes.size >= 376 &&
            bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte()
        ) {
            val (tsVideo, tsAudio) = scanMpegTsPmtCodecs(bytes)
            if (videoCodec.isBlank() && tsVideo.isNotBlank()) videoCodec = tsVideo
            if (audioCodec.isBlank() && tsAudio.isNotBlank()) audioCodec = tsAudio
        }

        // 4. Check MKV EBML SegmentInfo Title element (0x7BA9) if EBML magic header matches.
        if (rawTitle.isBlank() && bytes.size > 32 &&
            bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        ) {
            extractEbmlTitle(bytes)?.takeIf(::looksInformativeReleaseName)?.let { rawTitle = it }
        }

        val parsedRaw = if (rawTitle.isNotBlank()) {
            parseReleaseString(
                rawTitle,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "container-title",
            )
        } else null

        val binarySignals = VideoReleaseInfo(
            title = title,
            year = year,
            season = season,
            episode = episode,
            bitDepth = bitDepth,
            dynamicRange = dynamicRange,
            audioCodec = audioCodec,
            audioObjectTag = audioObject,
            videoCodec = videoCodec,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = "binary-sei-atoms",
        ).takeIf { it.hasTechnicalSignals() }

        return mergeReleaseInfo(parsedRaw, binarySignals)
    }

    fun parseContentDispositionFileName(header: String?): String {
        if (header.isNullOrBlank()) return ""
        Regex("(?i)filename\\*=(?:UTF-8''|utf-8'')([^;\\r\\n]+)").find(header)?.groupValues?.getOrNull(1)?.let { encoded ->
            val decoded = runCatching { java.net.URLDecoder.decode(encoded.trim(), "UTF-8") }.getOrDefault(encoded.trim())
            if (decoded.isNotBlank()) return decoded
        }
        Regex("(?i)filename=\"?([^\";\\r\\n]+)\"?").find(header)?.groupValues?.getOrNull(1)?.trim()?.let {
            if (it.isNotBlank()) return it
        }
        return ""
    }

    fun formatSizeTag(bytes: Long): String {
        if (bytes < 50_000_000L) return ""
        val mb = bytes / (1000L * 1000L)
        return when {
            mb >= 10_000L -> String.format(Locale.US, "%.1fGB", bytes / 1_000_000_000.0)
            mb >= 100L -> "${mb}MB"
            else -> ""
        }
    }

    fun standardResolutionHeight(width: Int, height: Int): Int = when {
        height >= 2000 || width >= 3600 -> 2160
        height >= 1350 || width >= 2450 -> 1440
        height >= 960 || width >= 1750 -> 1080
        height >= 640 || width >= 1180 -> 720
        height >= 430 || width >= 800 -> 480
        height >= 320 || width >= 600 -> 360
        height > 0 -> height
        else -> 0
    }

    fun resolutionFromDimensions(width: Int, height: Int): String = when (val std = standardResolutionHeight(width, height)) {
        2160 -> "2160p"
        1440 -> "1440p"
        1080 -> "1080p"
        720 -> "720p"
        480 -> "480p"
        in 1..Int.MAX_VALUE -> "${std}p"
        else -> ""
    }

    fun mergeReleaseInfo(base: VideoReleaseInfo?, enrichment: VideoReleaseInfo?): VideoReleaseInfo? {
        if (base == null) return enrichment
        if (enrichment == null) return base

        val primary = if (enrichment.confidence.weight > base.confidence.weight) enrichment else base
        val secondary = if (primary === base) enrichment else base

        fun pickVideoCodec(a: String, b: String): String {
            val rank: (String) -> Int = { codec ->
                when {
                    codec.contains("x265", true) || codec.contains("x264", true) -> 3
                    codec.contains("HEVC", true) || codec.contains("AV1", true) -> 2
                    codec.isNotBlank() -> 1
                    else -> 0
                }
            }
            if (a.contains("x265", true) && b.equals("HEVC", true)) return "x265 HEVC"
            if (b.contains("x265", true) && a.equals("HEVC", true)) return "x265 HEVC"
            return if (rank(b) > rank(a)) b else a
        }

        fun pickRange(a: String, b: String): String {
            val rank: (String) -> Int = { r ->
                when (r.uppercase(Locale.ROOT)) {
                    "DV" -> 5; "HDR10+" -> 4; "HDR10" -> 3; "HDR" -> 2; "HLG" -> 2; else -> 0
                }
            }
            return if (rank(b) > rank(a)) b else a
        }

        fun pickSource(a: String, b: String): String {
            if (primary === base && a.isNotBlank() && a != "WEB") return a
            return a.ifBlank { b }
        }

        return VideoReleaseInfo(
            rawReleaseName = primary.rawReleaseName.ifBlank { secondary.rawReleaseName },
            title = primary.title.ifBlank { secondary.title },
            year = primary.year ?: secondary.year,
            season = primary.season ?: secondary.season,
            episode = primary.episode ?: secondary.episode,
            resolution = primary.resolution.ifBlank { secondary.resolution },
            bitDepth = primary.bitDepth.ifBlank { secondary.bitDepth },
            dynamicRange = pickRange(primary.dynamicRange, secondary.dynamicRange),
            sourceType = pickSource(primary.sourceType, secondary.sourceType),
            edition = primary.edition.ifBlank { secondary.edition },
            sizeTag = primary.sizeTag.ifBlank { secondary.sizeTag },
            audioCodec = if (primary.audioCodec.length >= secondary.audioCodec.length) primary.audioCodec.ifBlank { secondary.audioCodec } else secondary.audioCodec,
            audioChannels = primary.audioChannels.ifBlank { secondary.audioChannels },
            audioObjectTag = primary.audioObjectTag.ifBlank { secondary.audioObjectTag },
            videoCodec = pickVideoCodec(primary.videoCodec, secondary.videoCodec),
            releaseGroup = primary.releaseGroup.ifBlank { secondary.releaseGroup },
            frameRate = primary.frameRate.ifBlank { secondary.frameRate },
            confidence = primary.confidence,
            sourceSignal = listOf(primary.sourceSignal, secondary.sourceSignal)
                .filter { it.isNotBlank() }.distinct().joinToString("+"),
        ).takeIf { it.hasTechnicalSignals() || it.title.isNotBlank() }
    }

    private fun parseHlsAttributes(raw: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var i = 0
        while (i < raw.length) {
            while (i < raw.length && (raw[i] == ' ' || raw[i] == ',')) i++
            val eq = raw.indexOf('=', i)
            if (eq < 0) break
            val key = raw.substring(i, eq).trim().uppercase(Locale.ROOT)
            i = eq + 1
            val value = if (i < raw.length && raw[i] == '"') {
                val endQuote = raw.indexOf('"', i + 1)
                if (endQuote < 0) {
                    val rest = raw.substring(i + 1)
                    i = raw.length
                    rest
                } else {
                    val quoted = raw.substring(i + 1, endQuote)
                    i = endQuote + 1
                    quoted
                }
            } else {
                val comma = raw.indexOf(',', i)
                if (comma < 0) {
                    val rest = raw.substring(i)
                    i = raw.length
                    rest
                } else {
                    val unquoted = raw.substring(i, comma)
                    i = comma + 1
                    unquoted
                }
            }
            if (key.isNotBlank()) result[key] = value.trim()
        }
        return result
    }

    private fun indexOfAscii(bytes: ByteArray, ascii: String): Int {
        val needle = ascii.toByteArray(StandardCharsets.ISO_8859_1)
        if (bytes.size < needle.size) return -1
        outer@ for (i in 0..(bytes.size - needle.size)) {
            for (j in needle.indices) {
                if (bytes[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun findBoxStringPayload(bytes: ByteArray, fourcc: ByteArray): String? {
        if (fourcc.size != 4 || bytes.size < 28) return null
        for (i in 4..(bytes.size - 24)) {
            if (bytes[i] == fourcc[0] && bytes[i + 1] == fourcc[1] && bytes[i + 2] == fourcc[2] && bytes[i + 3] == fourcc[3]) {
                // In MP4 iTunes-style ilst atom: fourcc -> child 'data' box -> 8-byte flags+locale -> UTF-8 payload.
                if (i + 16 < bytes.size &&
                    bytes[i + 8] == 'd'.code.toByte() && bytes[i + 9] == 'a'.code.toByte() &&
                    bytes[i + 10] == 't'.code.toByte() && bytes[i + 11] == 'a'.code.toByte()
                ) {
                    val dataSize = ((bytes[i + 4].toInt() and 0xFF) shl 24) or
                        ((bytes[i + 5].toInt() and 0xFF) shl 16) or
                        ((bytes[i + 6].toInt() and 0xFF) shl 8) or
                        (bytes[i + 7].toInt() and 0xFF)
                    val payloadLen = (dataSize - 16).coerceIn(0, 240)
                    val start = i + 20
                    if (payloadLen > 2 && start + payloadLen <= bytes.size) {
                        val text = String(bytes, start, payloadLen, StandardCharsets.UTF_8).trim('\u0000', ' ')
                        if (text.isNotBlank()) return text
                    }
                }
            }
        }
        return null
    }

    private fun scanMpegTsPmtCodecs(bytes: ByteArray): Pair<String, String> {
        var video = ""
        var audio = ""
        val maxPackets = minOf(bytes.size / 188, 128)
        for (pkt in 0 until maxPackets) {
            val base = pkt * 188
            if (bytes[base] != 0x47.toByte()) continue
            val pusi = (bytes[base + 1].toInt() and 0x40) != 0
            if (!pusi) continue
            val afc = (bytes[base + 3].toInt() shr 4) and 0x03
            if (afc == 0 || afc == 2) continue
            var pos = base + 4
            if (afc == 3) {
                val adaptLen = bytes[pos].toInt() and 0xFF
                pos += 1 + adaptLen
            }
            if (pos >= base + 184) continue
            val pointer = bytes[pos].toInt() and 0xFF
            pos += 1 + pointer
            if (pos + 12 >= base + 188) continue
            val tableId = bytes[pos].toInt() and 0xFF
            if (tableId != 0x02) continue // PMT table_id == 0x02
            val sectionLen = ((bytes[pos + 1].toInt() and 0x0F) shl 8) or (bytes[pos + 2].toInt() and 0xFF)
            val sectionEnd = minOf(base + 188, pos + 3 + sectionLen - 4)
            val progInfoLen = ((bytes[pos + 10].toInt() and 0x0F) shl 8) or (bytes[pos + 11].toInt() and 0xFF)
            var cursor = pos + 12 + progInfoLen
            while (cursor + 5 <= sectionEnd) {
                val streamType = bytes[cursor].toInt() and 0xFF
                val esInfoLen = ((bytes[cursor + 3].toInt() and 0x0F) shl 8) or (bytes[cursor + 4].toInt() and 0xFF)
                when (streamType) {
                    0x1B -> if (video.isBlank()) video = "H264"
                    0x24 -> if (video.isBlank()) video = "HEVC"
                    0x0F, 0x11 -> if (audio.isBlank()) audio = "AAC"
                    0x81 -> if (audio.isBlank()) audio = "DD"
                    0x87 -> if (audio.isBlank()) audio = "DD+"
                    0x82, 0x85, 0x86 -> if (audio.isBlank()) audio = "DTS"
                }
                cursor += 5 + esInfoLen
            }
            if (video.isNotBlank() && audio.isNotBlank()) break
        }
        return video to audio
    }

    private fun extractEbmlTitle(bytes: ByteArray): String? {
        // MKV Title element ID is 0x7BA9 followed by a VINT size.
        val limit = minOf(bytes.size - 6, 32 * 1024)
        for (i in 0 until limit) {
            if (bytes[i] == 0x7B.toByte() && bytes[i + 1] == 0xA9.toByte()) {
                val vint = bytes[i + 2].toInt() and 0xFF
                if ((vint and 0x80) != 0) {
                    val len = vint and 0x7F
                    if (len in 4..200 && i + 3 + len <= bytes.size) {
                        val candidate = String(bytes, i + 3, len, StandardCharsets.UTF_8).trim('\u0000', ' ')
                        if (candidate.any(Char::isLetterOrDigit)) return candidate
                    }
                }
            }
        }
        return null
    }
}
