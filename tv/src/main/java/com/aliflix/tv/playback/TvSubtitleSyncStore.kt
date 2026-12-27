package com.aliflix.tv.playback

import android.content.Context
import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.TimingRegion
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists verified subtitle sync offsets per (mediaKey, season, episode, optionId, audioLang)
 * so reopening an episode or movie restores its exact alignment immediately. Bounded to 64 entries.
 */
internal class TvSubtitleSyncStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun key(mediaKey: String, season: Int, episode: Int, optionId: String, audioLang: String): String =
        "$mediaKey|s$season|e$episode|${optionId.take(80)}|${audioLang.lowercase()}"

    fun get(cacheKey: String): AudioSubtitleCorrection? = synchronized(lock) {
        val map = readAll()
        val entry = map.optJSONObject(cacheKey) ?: return null
        val offset = entry.optDouble("offset", Double.NaN)
        val rate = entry.optDouble("rate", 1.0)
        val confidence = entry.optDouble("confidence", 0.85)
        if (!offset.isFinite() || !rate.isFinite() || offset !in -600.0..600.0 || rate !in 0.90..1.10) {
            return null
        }
        val regionsArr = entry.optJSONArray("regions")
        val regions = buildList {
            if (regionsArr != null) {
                for (i in 0 until regionsArr.length()) {
                    val r = regionsArr.optJSONObject(i) ?: continue
                    val idx = r.optInt("firstCue", -1)
                    val ro = r.optDouble("offset", Double.NaN)
                    if (idx >= 0 && ro.isFinite() && ro in -600.0..600.0) {
                        add(TimingRegion(idx, ro))
                    }
                }
            }
        }
        AudioSubtitleCorrection(
            offset = offset,
            rate = rate,
            confidence = confidence.coerceIn(0.5, 1.0),
            regions = regions,
            model = entry.optString("model", "cached"),
        )
    }

    fun put(cacheKey: String, correction: AudioSubtitleCorrection) {
        if (!correction.offset.isFinite() || !correction.rate.isFinite()) return
        if (correction.offset !in -600.0..600.0 || correction.rate !in 0.90..1.10) return
        synchronized(lock) {
            val map = readAll()
            val regions = JSONArray().apply {
                for (r in correction.regions) {
                    put(JSONObject().put("firstCue", r.firstCue).put("offset", r.offset))
                }
            }
            map.put(
                cacheKey,
                JSONObject()
                    .put("offset", correction.offset)
                    .put("rate", correction.rate)
                    .put("confidence", correction.confidence)
                    .put("model", correction.model)
                    .put("regions", regions)
                    .put("savedAt", System.currentTimeMillis()),
            )
            // Keep at most MAX_ENTRIES newest entries.
            val keys = map.keys().asSequence().toList()
            if (keys.size > MAX_ENTRIES) {
                val sortedOldestFirst = keys.sortedBy { map.optJSONObject(it)?.optLong("savedAt", 0L) ?: 0L }
                for (k in sortedOldestFirst.take(keys.size - MAX_ENTRIES)) {
                    map.remove(k)
                }
            }
            prefs.edit().putString(KEY_MAP, map.toString()).apply()
        }
    }

    private fun readAll(): JSONObject = runCatching {
        val raw = prefs.getString(KEY_MAP, null)
        if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
    }.getOrElse { JSONObject() }

    private companion object {
        const val PREFS_NAME = "tv-subtitle-sync"
        const val KEY_MAP = "entries"
        const val MAX_ENTRIES = 64
    }
}
