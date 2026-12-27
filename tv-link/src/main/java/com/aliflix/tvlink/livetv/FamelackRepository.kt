package com.aliflix.tvlink.livetv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Shared Famelack Live TV catalog repository (https://famelack.com/).
 * Uses ordered public mirrors + local 24-hour disk cache + graceful stale offline fallback.
 */
class FamelackRepository(
    private val cacheDir: File,
    private val atlasProvider: () -> GlobeAtlas,
    private val fetcher: ((String) -> String?)? = null,
) {
    constructor(context: Context) : this(
        cacheDir = File(context.cacheDir, "famelack-tv"),
        atlasProvider = { GlobeAtlas.load(context.applicationContext) },
    )

    private val countriesFile get() = File(cacheDir, "countries_metadata.json")
    private val languagesFile get() = File(cacheDir, "languages_metadata.json")
    private fun countryChannelsFile(code: String) =
        File(cacheDir, "countries/${code.lowercase(Locale.ROOT)}.json")

    @Volatile private var cachedCountries: List<LiveTvCountry>? = null
    @Volatile private var cachedLanguages: Map<String, String>? = null
    private val cachedChannels = ConcurrentHashMap<String, List<LiveTvChannel>>()

    suspend fun loadCountries(forceRefresh: Boolean = false): List<LiveTvCountry> =
        withContext(Dispatchers.IO) {
            if (!forceRefresh) cachedCountries?.takeIf { it.isNotEmpty() }?.let { return@withContext it }

            val atlas = atlasProvider()
            val file = countriesFile
            val isFresh = file.isFile && (System.currentTimeMillis() - file.lastModified()) < FRESH_TTL_MS

            if (!forceRefresh && isFresh) {
                parseSafe(file)?.let { raw ->
                    val parsed = parseCountriesMetadata(raw, atlas)
                    if (parsed.isNotEmpty()) {
                        cachedCountries = parsed
                        return@withContext parsed
                    }
                }
            }

            val fetched = fetchFromMirrors("countries_metadata.json")
            if (fetched != null) {
                val parsed = parseCountriesMetadata(fetched, atlas)
                if (parsed.isNotEmpty()) {
                    writeCache(file, fetched)
                    cachedCountries = parsed
                    return@withContext parsed
                }
            }

            // Fallback to stale disk cache on offline/transient error
            parseSafe(file)?.let { raw ->
                val parsed = parseCountriesMetadata(raw, atlas)
                if (parsed.isNotEmpty()) {
                    cachedCountries = parsed
                    return@withContext parsed
                }
            }
            emptyList()
        }

    suspend fun loadCountryChannels(
        countryCode: String,
        forceRefresh: Boolean = false,
    ): List<LiveTvChannel> = withContext(Dispatchers.IO) {
        val code = countryCode.trim().lowercase(Locale.ROOT)
        if (code.isEmpty() || !COUNTRY_CODE_REGEX.matches(code)) return@withContext emptyList()
        if (!forceRefresh) cachedChannels[code]?.let { return@withContext it }

        val file = countryChannelsFile(code)
        val isFresh = file.isFile && (System.currentTimeMillis() - file.lastModified()) < FRESH_TTL_MS
        if (!forceRefresh && isFresh) {
            parseSafe(file)?.let { raw ->
                val parsed = parseCountryChannels(raw, code)
                if (parsed.isNotEmpty()) {
                    cachedChannels[code] = parsed
                    return@withContext parsed
                }
            }
        }

        val fetched = fetchFromMirrors("countries/$code.json")
        if (fetched != null) {
            val parsed = parseCountryChannels(fetched, code)
            if (parsed.isNotEmpty()) {
                writeCache(file, fetched)
                cachedChannels[code] = parsed
                return@withContext parsed
            }
        }

        parseSafe(file)?.let { raw ->
            val parsed = parseCountryChannels(raw, code)
            cachedChannels[code] = parsed
            return@withContext parsed
        }
        emptyList()
    }

    suspend fun loadLanguages(): Map<String, String> = withContext(Dispatchers.IO) {
        cachedLanguages?.let { return@withContext it }
        val file = languagesFile
        val raw = if (file.isFile && (System.currentTimeMillis() - file.lastModified()) < FRESH_TTL_MS) {
            parseSafe(file)
        } else {
            fetchFromMirrors("languages_metadata.json")?.also { writeCache(file, it) } ?: parseSafe(file)
        }
        val parsed = raw?.let(::parseLanguagesMetadata).orEmpty()
        if (parsed.isNotEmpty()) cachedLanguages = parsed
        parsed
    }

    suspend fun pickRandomChannel(countries: List<LiveTvCountry>): Pair<LiveTvCountry, LiveTvChannel>? {
        val pool = countries.filter { it.channelCount > 0 }.ifEmpty { return null }
        repeat(4) {
            val country = pool[Random.nextInt(pool.size)]
            val channels = loadCountryChannels(country.code).filter { it.hasPlayableSource }
            if (channels.isNotEmpty()) {
                val direct = channels.filter { it.hasDirectStream }
                val pickFrom = direct.ifEmpty { channels }
                return country to pickFrom[Random.nextInt(pickFrom.size)]
            }
        }
        return null
    }

    private fun fetchFromMirrors(relativePath: String): String? {
        for (base in MIRRORS) {
            val url = "$base$relativePath"
            val customFetcher = fetcher
            val body = if (customFetcher != null) {
                runCatching { customFetcher(url) }.getOrNull()
            } else {
                httpGet(url)
            }
            if (!body.isNullOrBlank()) return body
        }
        return null
    }

    private fun httpGet(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Aliflix/1.0 (LiveTV)")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_JSON_BYTES) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun parseSafe(file: File): String? =
        if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null

    private fun writeCache(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        private const val FRESH_TTL_MS = 24L * 60L * 60L * 1_000L
        private const val MAX_JSON_BYTES = 4 * 1024 * 1024
        private val COUNTRY_CODE_REGEX = Regex("[a-z]{2}")

        val MIRRORS = listOf(
            "https://data.famelack.com/tv/",
            "https://cdn.jsdelivr.net/gh/famelack/famelack-data@main/tv/",
            "https://raw.githubusercontent.com/famelack/famelack-data/main/tv/",
        )

        fun parseCountriesMetadata(rawJson: String, atlas: GlobeAtlas): List<LiveTvCountry> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
            val out = ArrayList<LiveTvCountry>(200)
            val keys = root.keys()
            while (keys.hasNext()) {
                val code = keys.next().uppercase(Locale.ROOT)
                val obj = root.optJSONObject(code) ?: continue
                val count = obj.optInt("channelCount", 0)
                val hasChannels = obj.optBoolean("hasChannels", count > 0)
                if (!hasChannels || count <= 0) continue
                val name = obj.optString("country").trim().ifBlank { code }
                val capital = obj.optString("capital").trim()
                val timeZone = obj.optString("timeZone").trim()
                val coords = atlas.centroidFor(code) ?: (0.0 to 0.0)
                out.add(
                    LiveTvCountry(
                        code = code,
                        name = name,
                        capital = capital,
                        timeZone = timeZone,
                        channelCount = count,
                        lat = coords.first,
                        lon = coords.second,
                        region = classifyLiveTvRegion(code, timeZone),
                    ),
                )
            }
            return out.sortedBy { it.name.lowercase(Locale.ROOT) }
        }

        fun parseCountryChannels(rawJson: String, fallbackCountryCode: String): List<LiveTvChannel> {
            val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
            val out = ArrayList<LiveTvChannel>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val parsed = LiveTvChannel.parse(obj) ?: continue
                if (!parsed.hasPlayableSource) continue
                val normalized = if (parsed.countryCode.isBlank()) {
                    parsed.copy(countryCode = fallbackCountryCode.lowercase(Locale.ROOT))
                } else parsed
                out.add(normalized)
            }
            // Prefer channels with direct HTTPS IPTV streams first, then alphabetically
            return out.sortedWith(
                compareByDescending<LiveTvChannel> { it.hasDirectStream }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
        }

        fun parseLanguagesMetadata(rawJson: String): Map<String, String> {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyMap()
            val out = HashMap<String, String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val code = keys.next().lowercase(Locale.ROOT)
                val obj = root.optJSONObject(code) ?: continue
                val name = obj.optString("name").trim()
                if (name.isNotEmpty()) out[code] = name
            }
            return out
        }
    }
}
