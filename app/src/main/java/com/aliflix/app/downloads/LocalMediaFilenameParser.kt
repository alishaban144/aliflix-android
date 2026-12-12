package com.aliflix.app.downloads

import com.aliflix.app.model.MediaType
import java.util.Locale

internal data class ParsedLocalFilename(
    val cleanTitle: String,
    val mediaType: MediaType,
    val year: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitleHint: String = "",
    val qualityTag: String = "",
    val rawFileName: String = "",
)

internal object LocalMediaFilenameParser {
    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "webm", "mov", "avi", "ts", "m2ts", "flv", "wmv", "3gp", "ogv", "mpg", "mpeg",
    )

    private val SITE_PREFIX_REGEX = Regex(
        "^(?:www\\.[a-z0-9.-]+\\.[a-z]{2,6}|[a-z0-9-]+\\.(?:org|net|com|to|mx|sx|cc|me|tv|pw|ws))\\s*[-–—:]?\\s*",
        RegexOption.IGNORE_CASE,
    )

    private val LEADING_BRACKET_REGEX = Regex("^(?:\\[[^\\]]+\\]|\\([^)]*(?:1080p|720p|2160p|4k|x264|x265|hevc|web|bluray)[^)]*\\))\\s*", RegexOption.IGNORE_CASE)
    private val TRAILING_BRACKET_REGEX = Regex("\\s*(?:\\[[^\\]]+\\]|\\((?:1080p|720p|480p|2160p|4k|uhd|hdr|hevc|x264|x265|bluray|web-?dl|webrip|aac|dts|flac|dual|multi|sub|dub|[^)]{0,32}(?:p|bit|rip|dl|sub))\\))$", RegexOption.IGNORE_CASE)

    private val QUALITY_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])(2160p|1080p|1080i|720p|576p|480p|360p|4K|UHD)(?:$|[\\s._\\-\\]\\)])",
    )

    // Ordered from most specific to least specific.
    private val STANDARD_EPISODE_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])S(\\d{1,2})[\\s._\\-]*E(\\d{1,3})(?:[\\s._\\-]*(?:E|-)\\d{1,3})*(?:$|[\\s._\\-\\]\\)])",
    )
    private val X_EPISODE_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])(\\d{1,2})x(\\d{1,3})(?:$|[\\s._\\-\\]\\)])",
    )
    private val VERBOSE_EPISODE_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])Season[\\s._\\-]*(\\d{1,2})[\\s._\\-]*(?:Episode|Ep)[\\s._\\-]*(\\d{1,3})(?:$|[\\s._\\-\\]\\)])",
    )
    private val EPISODE_ONLY_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])(?:Episode|Ep|E)[\\s._\\-]*(\\d{1,3})(?:$|[\\s._\\-\\]\\)])",
    )
    private val FANSUB_EPISODE_REGEX = Regex(
        "(?i)^(.+?)\\s+-\\s+(\\d{1,3})(?:v\\d)?(?:\\s|$|[\\[\\](])",
    )

    private val FOLDER_SEASON_REGEX = Regex(
        "(?i)^(?:Season|S)[\\s._\\-]*(\\d{1,2})$",
    )

    private val RELEASE_CUTOFF_REGEX = Regex(
        "(?i)(?:^|[\\s._\\-\\[\\](])(?:" +
            "2160p|1080p|1080i|720p|576p|480p|360p|4K|UHD|" +
            "BluRay|Blu-Ray|BDRip|BRRip|WEB-?DL|WEBRip|WEB|HDRip|DVDRip|HDTV|PDTV|SDTV|CAM|HDTS|TELESYNC|REMUX|" +
            "x264|x265|H[.\\s]?264|H[.\\s]?265|HEVC|AVC|AV1|VP9|XviD|DivX|10bit|8bit|" +
            "HDR10Plus|HDR10\\+|HDR10|HDR|DoVi|DV|Dolby[.\\s]?Vision|SDR|" +
            "AAC\\d*(?:\\.\\d)?|AC3|EAC3|DDP?\\d(?:\\.\\d)?|DD\\+?\\d(?:\\.\\d)?|DTS(?:-HD)?(?:[.\\s]?MA)?|TrueHD|Atmos|FLAC|Opus|MP3|5\\.1|7\\.1|2\\.0|DUAL|MULTI|" +
            "EXTENDED|UNRATED|REMASTERED|DIRECTOR'?S[.\\s]?CUT|THEATRICAL|IMAX|PROPER|REPACK|INTERNAL|HYBRID|COMPLETE|UNCUT|" +
            "NF|AMZN|DSNP|ATVP|HMAX|HULU|PMTP|MAX|CR|FUNI|" +
            "YIFY|YTS(?:\\.MX|\\.LT|\\.AG)?|RARBG|EVO|FGT|SPARKS|PSA|MeGusta|GalaxyRG|TGx|QxR|UTR|ETRG|NTb|NTG|FLUX|CMRG|ION10|DEFLATE|SubsPlease|Erai-raws|Judas|EMBER|ASW" +
            ")(?:$|[\\s._\\-\\]\\)])",
    )

    private val YEAR_REGEX = Regex("(?<=^|[\\s._\\-\\[\\](])((?:19\\d{2})|(?:20[0-3]\\d))(?=$|[\\s._\\-\\]\\)])")

    private val PERSONAL_RECORDING_REGEX = Regex(
        "(?i)^(?:IMG|VID|PXL|MOV|MVI|DSC|DCIM|WA|PTT|AUD|REC|RPReplay|Screen[-_\\s]?Recording|Screenshot|WhatsApp[-_\\s]?Video|Telegram|Snapchat|TikTok|Instagram|InShot|CapCut|KineMaster|YouCut|VN\\d|video)[\\s._\\-]*\\d+",
    )

    private val GENERIC_FOLDERS = setOf(
        "download", "downloads", "movies", "movie", "videos", "video", "tv", "series", "shows",
        "dcim", "camera", "telegram", "whatsapp", "whatsapp video", "adm", "1dm", "idmp",
        "torrent", "torrents", "flud", "qbittorrent", "emulated", "0", "storage", "primary",
        "media", "files", "documents", "films", "anime", "local",
    )

    fun parse(fileName: String, relativePath: String = ""): ParsedLocalFilename {
        val raw = fileName.trim()
        if (raw.isBlank()) {
            return ParsedLocalFilename(cleanTitle = "Untitled", mediaType = MediaType.MOVIE, rawFileName = raw)
        }
        val withoutExt = stripVideoExtension(raw)
        val quality = extractQuality(withoutExt)

        var working = withoutExt.trim()
        working = SITE_PREFIX_REGEX.replaceFirst(working, "").trim()
        while (true) {
            val next = LEADING_BRACKET_REGEX.replaceFirst(working, "").trim()
            if (next == working) break
            working = next
        }
        while (true) {
            val next = TRAILING_BRACKET_REGEX.replaceFirst(working, "").trim()
            if (next == working) break
            working = next
        }

        val folderHints = parseFolderHints(relativePath)

        // 1. Check TV episode patterns.
        val standardMatch = STANDARD_EPISODE_REGEX.find(working)
        val xMatch = if (standardMatch == null) X_EPISODE_REGEX.find(working) else null
        val verboseMatch = if (standardMatch == null && xMatch == null) VERBOSE_EPISODE_REGEX.find(working) else null

        val primaryEpisodeMatch = standardMatch ?: xMatch ?: verboseMatch
        if (primaryEpisodeMatch != null) {
            val season = primaryEpisodeMatch.groupValues[1].toIntOrNull()
            val episode = primaryEpisodeMatch.groupValues[2].toIntOrNull()
            if (season != null && episode != null && season in 0..99 && episode in 1..999) {
                val beforeEpisode = working.substring(0, primaryEpisodeMatch.range.first).trim()
                val afterEpisode = working.substring(primaryEpisodeMatch.range.last + 1).trim()
                val (beforeTitle, year) = splitTitleAndYear(beforeEpisode)
                val cleanTitle = cleanTitleText(beforeTitle)
                    .ifBlank { folderHints.seriesTitle }
                    .ifBlank { cleanTitleText(withoutExt) }
                val episodeHint = extractEpisodeTitleHint(afterEpisode)
                return ParsedLocalFilename(
                    cleanTitle = cleanTitle,
                    mediaType = MediaType.TV,
                    year = year,
                    seasonNumber = season,
                    episodeNumber = episode,
                    episodeTitleHint = episodeHint,
                    qualityTag = quality,
                    rawFileName = raw,
                )
            }
        }

        // 2. Check fansub pattern: "Show Name - 12 [1080p]"
        val fansubMatch = FANSUB_EPISODE_REGEX.find(working)
        if (fansubMatch != null) {
            val rawShow = fansubMatch.groupValues[1].trim()
            val episode = fansubMatch.groupValues[2].toIntOrNull()
            if (episode != null && episode in 1..999 && rawShow.any(Char::isLetter)) {
                val (showWithoutYear, year) = splitTitleAndYear(rawShow)
                val cleanShow = cleanTitleText(showWithoutYear)
                if (cleanShow.isNotBlank() && !isLikelyPersonalRecording(raw, cleanShow)) {
                    val after = working.substring(fansubMatch.range.last + 1).trim()
                    return ParsedLocalFilename(
                        cleanTitle = cleanShow,
                        mediaType = MediaType.TV,
                        year = year,
                        seasonNumber = folderHints.seasonNumber ?: 1,
                        episodeNumber = episode,
                        episodeTitleHint = extractEpisodeTitleHint(after),
                        qualityTag = quality,
                        rawFileName = raw,
                    )
                }
            }
        }

        // 3. Folder-assisted episode-only filename: e.g. "Download/Severance/S01/E04.mkv"
        val epOnlyMatch = EPISODE_ONLY_REGEX.find(working)
        if (epOnlyMatch != null && (folderHints.seasonNumber != null || folderHints.seriesTitle.isNotBlank())) {
            val episode = epOnlyMatch.groupValues[1].toIntOrNull()
            if (episode != null && episode in 1..999) {
                val beforeEp = cleanTitleText(working.substring(0, epOnlyMatch.range.first))
                val afterEp = working.substring(epOnlyMatch.range.last + 1).trim()
                val title = beforeEp.ifBlank { folderHints.seriesTitle }.ifBlank { cleanTitleText(withoutExt) }
                return ParsedLocalFilename(
                    cleanTitle = title,
                    mediaType = MediaType.TV,
                    year = folderHints.year,
                    seasonNumber = folderHints.seasonNumber ?: 1,
                    episodeNumber = episode,
                    episodeTitleHint = extractEpisodeTitleHint(afterEp),
                    qualityTag = quality,
                    rawFileName = raw,
                )
            }
        }

        // 4. Movie / standalone video.
        val cutoff = RELEASE_CUTOFF_REGEX.find(working)
        val beforeTech = if (cutoff != null && cutoff.range.first > 0) {
            working.substring(0, cutoff.range.first)
        } else {
            working
        }
        val (titlePart, year) = splitTitleAndYear(beforeTech)
        val cleanTitle = cleanTitleText(titlePart).ifBlank { cleanTitleText(withoutExt) }.ifBlank { raw }
        return ParsedLocalFilename(
            cleanTitle = cleanTitle,
            mediaType = MediaType.MOVIE,
            year = year,
            qualityTag = quality,
            rawFileName = raw,
        )
    }

    fun isLikelyPersonalRecording(rawFileName: String, cleanTitle: String): Boolean {
        val stem = stripVideoExtension(rawFileName).trim()
        if (PERSONAL_RECORDING_REGEX.containsMatchIn(stem)) return true
        if (cleanTitle.count(Char::isLetter) < 2) return true
        if (Regex("^\\d{6,}(?:[\\s._-]\\d+)*$").matches(stem)) return true
        return false
    }

    fun normalizedSeriesKey(title: String): String = title
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()

    internal fun extractReleaseInfo(
        fileName: String,
        fileSizeBytes: Long = 0L,
        fallbackTitle: String = "",
        fallbackYear: Int? = null,
        season: Int? = null,
        episode: Int? = null,
    ): com.aliflix.app.player.VideoReleaseInfo? {
        val parsed = parse(fileName)
        val info = com.aliflix.app.player.VideoReleaseParser.parseReleaseString(
            raw = fileName,
            fallbackTitle = fallbackTitle.ifBlank { parsed.cleanTitle },
            fallbackYear = fallbackYear ?: parsed.year.toIntOrNull(),
            season = season ?: parsed.seasonNumber,
            episode = episode ?: parsed.episodeNumber,
            confidence = com.aliflix.app.player.ReleaseConfidence.EXACT_SOURCE,
            sourceSignal = "local-filename",
        ) ?: return null
        val sizeTag = info.sizeTag.ifBlank {
            if (fileSizeBytes > 0L) com.aliflix.app.player.VideoReleaseParser.formatSizeTag(fileSizeBytes) else ""
        }
        return if (sizeTag != info.sizeTag) info.copy(sizeTag = sizeTag) else info
    }

    private data class FolderHints(
        val seriesTitle: String = "",
        val seasonNumber: Int? = null,
        val year: String = "",
    )

    private fun parseFolderHints(relativePath: String): FolderHints {
        if (relativePath.isBlank()) return FolderHints()
        val segments = relativePath.replace('\\', '/').split('/').map(String::trim).filter(String::isNotBlank)
        if (segments.isEmpty()) return FolderHints()
        var season: Int? = null
        val nonGeneric = mutableListOf<String>()
        for (segment in segments) {
            val seasonMatch = FOLDER_SEASON_REGEX.matchEntire(segment)
            if (seasonMatch != null) {
                season = seasonMatch.groupValues[1].toIntOrNull()
                continue
            }
            if (segment.lowercase(Locale.ROOT) !in GENERIC_FOLDERS) {
                nonGeneric += segment
            }
        }
        val rawFolderTitle = nonGeneric.lastOrNull().orEmpty()
        if (rawFolderTitle.isBlank()) return FolderHints(seasonNumber = season)
        val (titlePart, year) = splitTitleAndYear(rawFolderTitle)
        return FolderHints(
            seriesTitle = cleanTitleText(titlePart),
            seasonNumber = season,
            year = year,
        )
    }

    private fun stripVideoExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return if (ext in VIDEO_EXTENSIONS) name.substring(0, dot) else name
    }

    private fun extractQuality(text: String): String {
        val raw = QUALITY_REGEX.find(text)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT) ?: return ""
        return when (raw) {
            "2160P", "UHD", "4K" -> "4K"
            "1080I" -> "1080p"
            else -> raw.lowercase(Locale.ROOT)
        }
    }

    private fun splitTitleAndYear(input: String): Pair<String, String> {
        val matches = YEAR_REGEX.findAll(input).toList()
        if (matches.isEmpty()) return input to ""
        // Take the last year that still leaves a non-empty title before it so titles like "1917 2019"
        // or "Blade Runner 2049 2017" keep their leading/embedded title year.
        for (match in matches.asReversed()) {
            val before = input.substring(0, match.range.first).trim(' ', '.', '_', '-', '(', '[')
            if (before.isNotBlank()) {
                return before to match.groupValues[1]
            }
        }
        return input to ""
    }

    private fun extractEpisodeTitleHint(afterEpisode: String): String {
        if (afterEpisode.isBlank()) return ""
        var segment = afterEpisode.trimStart(' ', '.', '_', '-', ':', '–', '—')
        val cutoff = RELEASE_CUTOFF_REGEX.find(segment)
        if (cutoff != null) {
            segment = segment.substring(0, cutoff.range.first)
        }
        val cleaned = cleanTitleText(segment)
        return if (cleaned.count(Char::isLetter) >= 2 && cleaned.length <= 80) cleaned else ""
    }

    private fun cleanTitleText(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw
            .replace(Regex("\\[[^\\]]*\\]"), " ")
            .replace(Regex("\\(\\s*\\)"), " ")
            .replace('_', ' ')
            .replace('.', ' ')
        // Replace spaced dashes/separators but keep intra-word hyphens like "Spider-Man".
        text = text.replace(Regex("\\s+[-–—]+\\s+"), " ")
        text = text.replace(Regex("^[-–—:\\s()]+|[-–—:\\s()]+$"), "")
        text = text.replace(Regex("\\s+"), " ").trim()
        if (text.isBlank()) return ""
        val letters = text.filter(Char::isLetter)
        val shouldTitleCase = letters.isNotEmpty() && (letters.all(Char::isLowerCase) || (letters.length > 4 && letters.all(Char::isUpperCase)))
        if (!shouldTitleCase) return text
        return text.split(' ').joinToString(" ") { word ->
            if (word.isEmpty()) word
            else word.lowercase(Locale.ROOT).replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }
    }
}
