package com.aliflix.tv.data

import android.content.Context
import android.util.AtomicFile
import com.aliflix.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Direct HTTPS client for Aliflix's Cloudflare Worker catalogue, instant search and subtitles. */
class TvCatalogClient(private val context: Context) {
    private val baseUrl = BuildConfig.CATALOG_BASE_URL.trimEnd('/')
    private val snapshotFile = AtomicFile(context.filesDir.resolve("tv-home-snapshot.json"))
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun loadCachedHome(): TvHomeFeed? = runCatching {
        parseHome(JSONObject(snapshotFile.readFully().toString(Charsets.UTF_8)))
    }.getOrNull()

    suspend fun fetchHome(): TvHomeFeed = withContext(Dispatchers.IO) {
        val body = get("$baseUrl/v3/home")
        val json = JSONObject(body)
        val parsed = parseHome(json)
        check(parsed.hero.isNotEmpty())
        runCatching {
            val out = snapshotFile.startWrite()
            try {
                out.write(body.toByteArray(Charsets.UTF_8))
                snapshotFile.finishWrite(out)
            } catch (_: Exception) {
                snapshotFile.failWrite(out)
            }
        }
        parsed
    }

    suspend fun search(query: String, type: String = "all"): TvSearchResponse =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
            val json = JSONObject(get("$baseUrl/v3/search/catalogue?query=$encoded&type=$type&page=1"))
            val items = json.optJSONArray("results").mapObjects(::parseMedia).distinctBy(TvMedia::key)
            val people = json.optJSONArray("people").mapObjects { o ->
                val id = o.optInt("tmdbId")
                val name = o.optString("name").trim()
                if (id > 0 && name.isNotEmpty()) TvPerson(id, name, o.optString("profilePath")) else null
            }
            val corrected = json.optString("correctedQuery").takeIf { it.isNotBlank() }
            val sugArr = json.optJSONArray("suggestions")
            val suggestions = (0 until (sugArr?.length() ?: 0)).mapNotNull { i ->
                sugArr?.optString(i)?.trim()?.takeIf { it.isNotBlank() }
            }.distinct().take(6)
            TvSearchResponse(items, people.distinctBy(TvPerson::id), corrected, suggestions)
        }

    suspend fun details(media: TvMedia, includeSeasons: Boolean = true): TvTitleDetail = withContext(Dispatchers.IO) {
        val json = JSONObject(get("$baseUrl/v3/titles/${media.type.route}/${media.id}"))
        val resolved = parseMedia(json)?.enrichWith(media) ?: media
        val seasons = if (includeSeasons && resolved.type == TvMediaType.TV) {
            runCatching {
                val arr = JSONObject(get("$baseUrl/v3/tv/${resolved.id}/seasons")).optJSONArray("seasons")
                (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    val o = arr!!.optJSONObject(i) ?: return@mapNotNull null
                    o.optInt("number", o.optInt("season_number", -1)).takeIf { it >= 1 }
                }.distinct().sorted()
            }.getOrDefault(listOf(1))
        } else emptyList()
        val imdbId = json.optString("imdbId").ifBlank { resolved.imdbId }
        var imdbRating = json.optDouble("imdbRating", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        var rtRating = json.optInt("rottenTomatoesRating", -1)
        if ((imdbRating <= 0.0 || rtRating !in 0..100) && imdbId.matches(Regex("tt\\d{5,12}"))) {
            runCatching {
                val body = JSONObject()
                    .put("imdbId", imdbId)
                    .put("mediaType", if (resolved.type == TvMediaType.TV) "series" else "movie")
                    .toString()
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder()
                    .url("$baseUrl/v1/metadata/omdb")
                    .post(body)
                    .header("Accept", "application/json")
                    .build()
                val omdb = JSONObject(http.fetch(req, 256 * 1024).toString(Charsets.UTF_8))
                if (omdb.optBoolean("found")) {
                    if (imdbRating <= 0.0) {
                        imdbRating = omdb.optDouble("imdbRating", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                    }
                    if (rtRating !in 0..100) {
                        val omdbRt = omdb.optInt("rottenTomatoesRating", -1)
                        if (omdbRt in 0..100) rtRating = omdbRt
                    }
                }
            }
        }
        TvTitleDetail(
            media = resolved.copy(imdbId = imdbId),
            imdbId = imdbId,
            imdbRating = imdbRating,
            rottenTomatoesRating = rtRating,
            runtimeMinutes = json.optInt("runtimeMinutes"),
            seasons = seasons.ifEmpty { if (resolved.type == TvMediaType.TV) listOf(1) else emptyList() },
            cast = json.optJSONArray("cast").mapObjects { o ->
                val id = o.optInt("tmdbId")
                val name = o.optString("name").trim()
                if (id > 0 && name.isNotEmpty()) TvPerson(id, name, o.optString("profilePath")) else null
            }.distinctBy(TvPerson::id),
            recommendations = json.optJSONArray("recommendations").mapObjects(::parseMedia).distinctBy(TvMedia::key),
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
        val results = json.optJSONArray("results").mapObjects(::parseMedia).distinctBy(TvMedia::key)
        TvPersonCredits(person, results)
    }

    suspend fun episodes(tvId: Int, season: Int): List<TvEpisode> = withContext(Dispatchers.IO) {
        val json = JSONObject(get("$baseUrl/v3/tv/$tvId/seasons/$season"))
        val arr = json.optJSONArray("episodes") ?: return@withContext emptyList()
        arr.mapObjects { o ->
            val num = o.optInt("number", o.optInt("episode_number", 0))
            if (num <= 0 || o.optInt("seasonNumber", season) != season) return@mapObjects null
            TvEpisode(
                season = o.optInt("seasonNumber", o.optInt("season_number", season)),
                number = num,
                title = o.optString("title").ifBlank { o.optString("name") }.ifBlank { "Episode $num" },
                stillPath = o.optString("stillPath").ifBlank { o.optString("still_path") },
                runtimeMinutes = o.optInt("runtime"),
            )
        }.distinctBy { it.number }.sortedBy { it.number }
    }

    suspend fun searchSubtitles(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
        language: String,
    ): List<TvSubtitleOption> = withContext(Dispatchers.IO) {
        if (tmdbId <= 0 || type !in setOf("movie", "tv")) return@withContext emptyList()
        val langParam = subtitleLanguage(language)
        val url = buildString {
            append("$baseUrl/v3/subtitles?type=$type&tmdbId=$tmdbId&mode=phone")
            if (type == "tv") append("&season=${season.coerceAtLeast(0)}&episode=${episode.coerceAtLeast(1)}")
            if (langParam.matches(Regex("[a-z]{2}"))) append("&language=${langParam.uppercase()}")
        }
        val json = JSONObject(get(url))
        val key = if (type == "tv") "tv:$tmdbId:s$season:e$episode" else "movie:$tmdbId"
        if (json.optString("mediaKey", key) != key) return@withContext emptyList()
        val tracks = json.optJSONArray("tracks").mapObjects { o ->
            val token = o.optString("downloadToken").trim()
            if (token.isEmpty()) return@mapObjects null
            TvSubtitleOption(
                id = o.optString("id", token),
                languageCode = subtitleLanguage(o.optString("languageCode")),
                languageName = o.optString("languageName"),
                releaseName = o.optString("releaseName"),
                fileName = o.optString("fileName"),
                hearingImpaired = o.optBoolean("hearingImpaired"),
                downloadToken = token,
                hashMatched = o.optBoolean("hashMatched"),
                source = "worker",
            )
        }
        tracks
    }

    suspend fun searchFlixerSubtitles(
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
    ): List<TvSubtitleOption> = withContext(Dispatchers.IO) {
        if (tmdbId <= 0 || type !in setOf("movie", "tv")) return@withContext emptyList()
        val route = if (type == "tv") "tv/$tmdbId/${season.coerceAtLeast(1)}/${episode.coerceAtLeast(1)}" else "movie/$tmdbId"
        val out = mutableListOf<TvSubtitleOption>()
        for (version in listOf("v1", "v2")) {
            runCatching {
                val req = Request.Builder()
                    .url("https://sub.vdrk.site/$version/$route")
                    .header("Accept", "application/json")
                    .header("User-Agent", TV_SUB_BROWSER_UA)
                    .build()
                val raw = http.newBuilder()
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(4, TimeUnit.SECONDS)
                    .callTimeout(5, TimeUnit.SECONDS)
                    .build()
                    .fetch(req, 512 * 1024).toString(Charsets.UTF_8)
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val label = o.optString("label").trim()
                    val fileUrl = o.optString("file").trim().replace(" ", "%20")
                    if (!fileUrl.startsWith("https://") || label.isEmpty()) continue
                    val langCode = flixerLabelToCode(label) ?: continue
                    out += TvSubtitleOption(
                        id = "flixer:$fileUrl",
                        languageCode = langCode,
                        languageName = label,
                        releaseName = "Flixer · $label",
                        fileName = "$label.vtt",
                        hearingImpaired = Regex("""\sHi\d*$""", RegexOption.IGNORE_CASE).containsMatchIn(label),
                        downloadToken = "",
                        hashMatched = false,
                        directUrl = fileUrl,
                        referer = "https://flixer.gd/",
                        source = "flixer",
                    )
                }
            }
        }
        out.distinctBy { it.directUrl }
    }

    suspend fun downloadSubtitleVtt(option: TvSubtitleOption, season: Int, episode: Int): String =
        withContext(Dispatchers.IO) {
            val bytes = if (option.directUrl.startsWith("https://")) {
                val req = Request.Builder()
                    .url(option.directUrl)
                    .header("User-Agent", TV_SUB_BROWSER_UA)
                    .apply { if (option.referer.isNotBlank()) header("Referer", option.referer) }
                    .build()
                http.fetch(req, 4 * 1024 * 1024)
            } else {
                getBytes("$baseUrl/v3/subtitles/download/${URLEncoder.encode(option.downloadToken, "UTF-8")}")
            }
            toWebVtt(subtitleText(bytes, option, season, episode))
        }

    suspend fun transcribeAudioTiming(wavBytes: ByteArray, languageHint: String? = null): JSONObject? =
        withContext(Dispatchers.IO) {
            if (wavBytes.size !in 128_044..640_044) return@withContext null
            val hint = languageHint?.let(::subtitleLanguage)?.takeIf { it.length == 2 && it.all { c -> c in 'a'..'z' } }
            val url = "$baseUrl/v3/subtitles/audio-timing" + if (hint != null) "?language=$hint" else ""
            val req = Request.Builder()
                .url(url)
                .post(wavBytes.toRequestBody("audio/wav".toMediaType()))
                .header("Accept", "application/json")
                .build()
            runCatching {
                val client = http.newBuilder()
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .callTimeout(22, TimeUnit.SECONDS)
                    .build()
                val text = client.fetch(req, 131_072).toString(Charsets.UTF_8)
                JSONObject(text)
            }.onFailure { err ->
                android.util.Log.w("AliflixTvSync", "whisper_err=${err.javaClass.simpleName}:${err.message}")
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

    private suspend fun get(url: String): String =
        http.fetch(Request.Builder().url(url).header("Accept", "application/json").build(), 4 * 1024 * 1024)
            .toString(Charsets.UTF_8)

    private suspend fun getBytes(url: String): ByteArray =
        http.fetch(Request.Builder().url(url).build(), 4 * 1024 * 1024)

    private fun parseHome(json: JSONObject): TvHomeFeed {
        val heroList = buildList {
            json.optJSONObject("hero")?.let { parseMedia(it)?.let(::add) }
            json.optJSONArray("heroItems").mapObjects(::parseMedia).distinctBy(TvMedia::key).forEach(::add)
        }.distinctBy(TvMedia::key)
        val rails = json.optJSONArray("rails").mapObjects { o ->
            val id = o.optString("id", o.optString("title"))
            val title = o.optString("title").ifBlank { return@mapObjects null }
            val items = o.optJSONArray("items").mapObjects(::parseMedia).distinctBy(TvMedia::key)
            if (items.isEmpty()) return@mapObjects null
            TvRail(id, title, items, ranked = id.contains("trending", true))
        }.distinctBy { it.id }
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
            (genresArr!!.optJSONObject(i)?.optString("name") ?: genresArr.optString(i)).takeIf { it.isNotBlank() }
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
            runtimeMinutes = o.optInt("runtimeMinutes"),
            imdbId = o.optString("imdbId"),
            originalTitle = o.optString("originalTitle")
                .ifBlank { o.optString("original_title") }
                .ifBlank { o.optString("original_name") }
                .trim(),
        )
    }

    private fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T?): List<T> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { i -> optJSONObject(i)?.let(transform) }
    }

    companion object {
        private const val TV_SUB_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private val FLIXER_LANG_MAP = mapOf(
            "english" to "en", "arabic" to "ar", "german" to "de", "spanish" to "es", "spanish (la)" to "es",
            "french" to "fr", "italian" to "it", "portuguese" to "pt", "portuguese (br)" to "pt",
            "turkish" to "tr", "dutch" to "nl", "polish" to "pl", "russian" to "ru", "ukrainian" to "uk",
            "persian" to "fa", "farsi" to "fa", "hindi" to "hi", "indonesian" to "id",
            "chinese" to "zh", "chinese (simplified)" to "zh", "chinese (traditional)" to "zh",
            "japanese" to "ja", "korean" to "ko", "greek" to "el", "swedish" to "sv",
            "danish" to "da", "norwegian" to "no", "finnish" to "fi", "romanian" to "ro",
            "czech" to "cs", "hungarian" to "hu", "hebrew" to "he", "vietnamese" to "vi",
            "thai" to "th", "bengali" to "bn", "urdu" to "ur",
        )
        private val TIMING_LINE_RE = Regex(
            """^\s*((?:\d{1,2}:)?\d{1,2}:\d{2})[.,](\d{1,3})\s*-->\s*((?:\d{1,2}:)?\d{1,2}:\d{2})[.,](\d{1,3})(.*)$""",
        )

        private fun flixerLabelToCode(label: String): String? {
            val cleaned = label.replace(Regex("\\d+$"), "")
                .replace(Regex("\\s*Hi\\d*$", RegexOption.IGNORE_CASE), "")
                .trim().lowercase(java.util.Locale.ROOT)
            return FLIXER_LANG_MAP[cleaned]
        }

        private fun normalizeStamp(timePart: String, msPart: String): String {
            val ms = msPart.padEnd(3, '0').take(3)
            val segments = timePart.split(':')
            return if (segments.size == 2) {
                "00:%02d:%02d.%s".format(java.util.Locale.ROOT, segments[0].toIntOrNull() ?: 0, segments[1].toIntOrNull() ?: 0, ms)
            } else {
                "%02d:%02d:%02d.%s".format(
                    java.util.Locale.ROOT,
                    segments[0].toIntOrNull() ?: 0,
                    segments[1].toIntOrNull() ?: 0,
                    segments[2].toIntOrNull() ?: 0,
                    ms,
                )
            }
        }

        fun toWebVtt(raw: String): String {
            val cleaned = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n").trim()
            if ("-->" !in cleaned) return ""
            val isVtt = cleaned.startsWith("WEBVTT")
            val lines = cleaned.lines()
            val out = StringBuilder(cleaned.length + 32)
            if (!isVtt) out.append("WEBVTT\n\n")
            for (i in lines.indices) {
                val line = lines[i]
                val m = TIMING_LINE_RE.matchEntire(line)
                if (m != null) {
                    val start = normalizeStamp(m.groupValues[1], m.groupValues[2])
                    val end = normalizeStamp(m.groupValues[3], m.groupValues[4])
                    val rawTail = m.groupValues[5].trim()
                    val tail = if (Regex("""\b[XY][12]:\d+""").containsMatchIn(rawTail)) "" else rawTail
                    out.append(start).append(" --> ").append(end)
                    if (tail.isNotEmpty() && isVtt) out.append(' ').append(tail)
                    out.append('\n')
                } else {
                    out.append(line).append('\n')
                }
            }
            return out.toString()
        }
    }
}
