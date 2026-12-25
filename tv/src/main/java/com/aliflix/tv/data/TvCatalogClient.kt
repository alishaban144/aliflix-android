package com.aliflix.tv.data

import android.content.Context
import android.util.AtomicFile
import com.aliflix.app.player.HeardWord
import com.aliflix.app.player.SubtitleCue
import com.aliflix.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Direct HTTPS client for Aliflix's Cloudflare Worker catalogue, instant search, subtitles, and Whisper ASR. */
class TvCatalogClient(private val context: Context) {
    private val baseUrl = BuildConfig.RECOMMENDATION_AI_BASE_URL.trimEnd('/')
    private val snapshotFile = AtomicFile(context.filesDir.resolve("tv-home-snapshot.json"))
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun loadCachedHome(): TvHomeFeed? = runCatching {
        parseHome(JSONObject(snapshotFile.readFully().toString(Charsets.UTF_8)))
    }.getOrNull()

    suspend fun fetchHome(): TvHomeFeed = withContext(Dispatchers.IO) {
        val body = get("$baseUrl/v3/home")
        val json = JSONObject(body)
        runCatching {
            val out = snapshotFile.startWrite()
            try {
                out.write(body.toByteArray(Charsets.UTF_8))
                snapshotFile.finishWrite(out)
            } catch (_: Exception) {
                snapshotFile.failWrite(out)
            }
        }
        parseHome(json)
    }

    suspend fun search(query: String, type: String = "all"): Triple<List<TvMedia>, List<TvPerson>, String?> =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
            val json = JSONObject(get("$baseUrl/v3/search/catalogue?query=$encoded&type=$type&page=1"))
            val items = json.optJSONArray("results").mapObjects(::parseMedia)
            val people = json.optJSONArray("people").mapObjects { o ->
                val id = o.optInt("tmdbId")
                val name = o.optString("name").trim()
                if (id > 0 && name.isNotEmpty()) TvPerson(id, name, o.optString("profilePath")) else null
            }
            val corrected = json.optString("correctedQuery").takeIf { it.isNotBlank() }
            Triple(items, people, corrected)
        }

    suspend fun details(media: TvMedia): TvTitleDetail = withContext(Dispatchers.IO) {
        val json = JSONObject(get("$baseUrl/v3/titles/${media.type.route}/${media.id}"))
        val resolved = parseMedia(json) ?: media
        val seasons = if (resolved.type == TvMediaType.TV) {
            runCatching {
                val arr = JSONObject(get("$baseUrl/v3/tv/${resolved.id}/seasons")).optJSONArray("seasons")
                (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    val o = arr!!.optJSONObject(i) ?: return@mapNotNull null
                    o.optInt("number", o.optInt("season_number", -1)).takeIf { it >= 1 }
                }.sorted()
            }.getOrDefault(listOf(1))
        } else emptyList()
        TvTitleDetail(
            media = resolved,
            imdbId = json.optString("imdbId"),
            imdbRating = json.optDouble("imdbRating", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
            rottenTomatoesRating = json.optInt("rottenTomatoesRating", -1),
            runtimeMinutes = json.optInt("runtimeMinutes"),
            seasons = seasons.ifEmpty { if (resolved.type == TvMediaType.TV) listOf(1) else emptyList() },
            cast = json.optJSONArray("cast").mapObjects { o ->
                val id = o.optInt("tmdbId")
                val name = o.optString("name").trim()
                if (id > 0 && name.isNotEmpty()) TvPerson(id, name, o.optString("profilePath")) else null
            },
            recommendations = json.optJSONArray("recommendations").mapObjects(::parseMedia),
        )
    }

    suspend fun personCredits(personId: Int): TvPersonCredits = withContext(Dispatchers.IO) {
        val json = JSONObject(get("$baseUrl/v3/people/$personId/credits"))
        val p = json.optJSONObject("person")
        val person = TvPerson(
            id = p?.optInt("tmdbId", personId) ?: personId,
            name = p?.optString("name").orEmpty(),
            profilePath = p?.optString("profilePath").orEmpty(),
        )
        val results = json.optJSONArray("results").mapObjects(::parseMedia)
        TvPersonCredits(person, results)
    }

    suspend fun episodes(tvId: Int, season: Int): List<TvEpisode> = withContext(Dispatchers.IO) {
        val json = JSONObject(get("$baseUrl/v3/tv/$tvId/seasons/$season"))
        val arr = json.optJSONArray("episodes") ?: return@withContext emptyList()
        arr.mapObjects { o ->
            val num = o.optInt("number", o.optInt("episode_number", 0))
            if (num <= 0) return@mapObjects null
            TvEpisode(
                season = o.optInt("seasonNumber", o.optInt("season_number", season)),
                number = num,
                title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { "Episode $num" },
                stillPath = o.optString("stillPath").ifBlank { o.optString("still_path") },
                runtimeMinutes = o.optInt("runtime"),
            )
        }
    }

    suspend fun searchSubtitles(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        language: String,
    ): List<TvSubtitleOption> = withContext(Dispatchers.IO) {
        if (tmdbId <= 0 || type !in setOf("movie", "tv")) return@withContext emptyList()
        val langParam = language.trim().lowercase().take(2)
        val url = buildString {
            append("$baseUrl/v3/subtitles?mode=phone&type=$type&tmdbId=$tmdbId")
            if (type == "tv") append("&season=${season.coerceAtLeast(0)}&episode=${episode.coerceAtLeast(1)}")
            if (langParam.matches(Regex("[a-z]{2}"))) append("&language=${langParam.uppercase()}")
        }
        val json = JSONObject(get(url))
        json.optJSONArray("tracks").mapObjects { o ->
            val token = o.optString("downloadToken").trim()
            if (token.isEmpty()) return@mapObjects null
            TvSubtitleOption(
                id = o.optString("id", token),
                languageCode = o.optString("languageCode", "EN").uppercase(),
                languageName = o.optString("languageName", "English"),
                releaseName = o.optString("releaseName"),
                fileName = o.optString("fileName"),
                hearingImpaired = o.optBoolean("hearingImpaired"),
                downloadToken = token,
            )
        }.sortedBy { opt ->
            val name = "${opt.releaseName} ${opt.fileName}".lowercase()
            val editionPenalty = when {
                listOf("web-dl", "webdl", "webrip", "amzn", "nf", "dsnp").any { it in name } -> 0
                listOf("bluray", "bdrip", "remux").any { it in name } -> 1
                "hdtv" in name -> 3
                else -> 2
            }
            editionPenalty * 2 + if (opt.hearingImpaired) 1 else 0
        }
    }

    suspend fun downloadSubtitleVtt(option: TvSubtitleOption): String = withContext(Dispatchers.IO) {
        val bytes = getBytes("$baseUrl/v3/subtitles/download/${URLEncoder.encode(option.downloadToken, "UTF-8")}")
        val text = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
            extractSubtitleTextFromZip(bytes)
        } else {
            bytes.toString(Charsets.UTF_8)
        }
        toWebVtt(text)
    }

    suspend fun transcribeAudioTimingWav(wavBytes: ByteArray, language: String = ""): List<HeardWord>? =
        withContext(Dispatchers.IO) {
            val langParam = language.trim().lowercase().take(2).takeIf { it.matches(Regex("[a-z]{2}")) }
            val url = if (langParam != null) "$baseUrl/v3/subtitles/audio-timing?language=$langParam"
            else "$baseUrl/v3/subtitles/audio-timing"
            val req = Request.Builder()
                .url(url)
                .post(wavBytes.toRequestBody("audio/wav".toMediaType()))
                .build()
            runCatching {
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@runCatching null
                    val raw = res.body?.string() ?: return@runCatching null
                    val json = JSONObject(raw)
                    val words = json.optJSONArray("words") ?: return@runCatching emptyList()
                    (0 until words.length()).mapNotNull { i ->
                        val o = words.optJSONObject(i) ?: return@mapNotNull null
                        val text = o.optString("word").trim()
                        val start = o.optDouble("start", Double.NaN)
                        val end = o.optDouble("end", Double.NaN)
                        if (text.isEmpty() || !start.isFinite() || !end.isFinite() || end <= start) null
                        else HeardWord(text, start, end, endReliable = true, measuredEnd = true)
                    }
                }
            }.getOrNull()
        }

    suspend fun fetchSkipMarkers(imdbId: String, season: Int, episode: Int): List<TvSkipSegment> =
        withContext(Dispatchers.IO) {
            if (!imdbId.startsWith("tt") || season < 1 || episode < 1) return@withContext emptyList()
            runCatching {
                val json = JSONObject(get("https://api.introdb.app/segments?imdb_id=$imdbId&season=$season&episode=$episode"))
                buildList {
                    json.optJSONObject("intro")?.let {
                        val s = it.optLong("start_ms", -1L)
                        val e = it.optLong("end_ms", -1L)
                        if (s >= 0 && e > s) add(TvSkipSegment(false, s, e))
                    }
                    json.optJSONObject("outro")?.let {
                        val s = it.optLong("start_ms", -1L)
                        val e = it.optLong("end_ms", -1L)
                        if (s >= 0 && e > s) add(TvSkipSegment(true, s, e))
                    }
                }
            }.getOrDefault(emptyList())
        }

    private fun get(url: String): String =
        http.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { res ->
            if (!res.isSuccessful) error("HTTP ${res.code}")
            res.body?.string().orEmpty()
        }

    private fun getBytes(url: String): ByteArray =
        http.newCall(Request.Builder().url(url).build()).execute().use { res ->
            if (!res.isSuccessful) error("HTTP ${res.code}")
            res.body?.bytes() ?: ByteArray(0)
        }

    private fun parseHome(json: JSONObject): TvHomeFeed {
        val heroList = buildList {
            json.optJSONObject("hero")?.let { parseMedia(it)?.let(::add) }
            json.optJSONArray("heroItems").mapObjects(::parseMedia).forEach(::add)
        }.distinctBy(TvMedia::key)
        val rails = json.optJSONArray("rails").mapObjects { o ->
            val id = o.optString("id", o.optString("title"))
            val title = o.optString("title").ifBlank { return@mapObjects null }
            val items = o.optJSONArray("items").mapObjects(::parseMedia)
            if (items.isEmpty()) return@mapObjects null
            TvRail(id, title, items, ranked = id.contains("trending", true))
        }
        val effectiveHero = heroList.ifEmpty { rails.firstOrNull()?.items?.take(6).orEmpty() }
        return TvHomeFeed(effectiveHero, rails)
    }

    private fun parseMedia(o: JSONObject): TvMedia? {
        val id = o.optInt("tmdbId").takeIf { it > 0 } ?: o.optInt("id").takeIf { it > 0 } ?: return null
        val title = o.optString("title").ifBlank { o.optString("name") }.trim()
        if (title.isEmpty()) return null
        val type = TvMediaType.from(o.optString("mediaType").ifBlank { o.optString("type", "movie") })
        val releaseDate = o.optString("releaseDate").ifBlank { o.optString("first_air_date") }
        val genresArr = o.optJSONArray("genres")
        val genres = (0 until (genresArr?.length() ?: 0)).mapNotNull { i ->
            genresArr!!.optString(i).takeIf { it.isNotBlank() }
        }
        return TvMedia(
            id = id,
            type = type,
            title = title,
            posterPath = o.optString("posterPath").ifBlank { o.optString("poster_path") },
            backdropPath = o.optString("backdropPath").ifBlank { o.optString("backdrop_path") },
            year = releaseDate.take(4).ifBlank { o.optString("year") },
            rating = o.optDouble("tmdbRating", o.optDouble("rating", 0.0)).takeIf { it.isFinite() } ?: 0.0,
            genres = genres,
            originalLanguage = o.optString("originalLanguage"),
        )
    }

    private fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T?): List<T> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { i -> optJSONObject(i)?.let(transform) }
    }

    private fun extractSubtitleTextFromZip(bytes: ByteArray): String {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.lowercase()
                if (!entry.isDirectory && (name.endsWith(".srt") || name.endsWith(".vtt"))) {
                    return zip.readBytes().toString(Charsets.UTF_8)
                }
            }
        }
        return ""
    }

    companion object {
        fun toWebVtt(raw: String): String {
            val cleaned = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n").trim()
            if (cleaned.isBlank()) return ""
            if (cleaned.startsWith("WEBVTT")) return cleaned
            val body = cleaned.replace(Regex("(\\d{2}:\\d{2}:\\d{2}),(\\d{3})"), "$1.$2")
            return "WEBVTT\n\n$body\n"
        }

        fun parseVttCues(vtt: String): List<SubtitleCue> {
            val normalized = vtt.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
            val timeRe = Regex("(\\d{2}:\\d{2}:\\d{2}[.,]\\d{3})\\s*-->\\s*(\\d{2}:\\d{2}:\\d{2}[.,]\\d{3})")
            val cues = mutableListOf<SubtitleCue>()
            val blocks = normalized.split(Regex("\n{2,}"))
            for (block in blocks) {
                val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val tIdx = lines.indexOfFirst { timeRe.containsMatchIn(it) }
                if (tIdx < 0) continue
                val m = timeRe.find(lines[tIdx]) ?: continue
                val s = parseTimeSec(m.groupValues[1])
                val e = parseTimeSec(m.groupValues[2])
                val text = lines.drop(tIdx + 1).joinToString("\n")
                    .replace(Regex("<[^>]+>"), "").trim()
                if (e > s && text.isNotEmpty()) cues += SubtitleCue(s, e, text)
            }
            return cues
        }

        fun cuesToVtt(cues: List<SubtitleCue>): String {
            val sb = StringBuilder("WEBVTT\n\n")
            for (c in cues) {
                if (c.endSeconds <= c.startSeconds) continue
                sb.append(formatTime(c.startSeconds)).append(" --> ").append(formatTime(c.endSeconds)).append('\n')
                sb.append(c.text).append("\n\n")
            }
            return sb.toString()
        }

        private fun parseTimeSec(s: String): Double {
            val parts = s.replace(',', '.').split(':')
            if (parts.size != 3) return 0.0
            return parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
        }

        private fun formatTime(sec: Double): String {
            val ms = (sec.coerceAtLeast(0.0) * 1000.0).toLong()
            val h = ms / 3_600_000L
            val m = (ms % 3_600_000L) / 60_000L
            val s = (ms % 60_000L) / 1000L
            val r = ms % 1000L
            return "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT, h, m, s, r)
        }
    }
}
