package com.aliflix.tvlink

import org.json.JSONObject

/** Dynamic subtitle data is a separate command, so the TV can update cues without seeking or rebuffering video. */
data class TvCaptions(
    val vtt: String,
    val language: String,
    val size: Float,
    val opacity: Float,
    val offset: Int,
) {
    init {
        require(vtt.isEmpty() || vtt.startsWith("WEBVTT"))
        require(vtt.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        require(size in 12f..48f && opacity in 0f..1f && offset in -200..200)
    }

    fun json() = JSONObject().put("vtt", vtt).put("language", language)
        .put("size", size.toDouble()).put("opacity", opacity.toDouble()).put("offset", offset)

    companion object {
        fun parse(json: JSONObject) = TvCaptions(json.getString("vtt"), json.optString("language"),
            json.getDouble("size").toFloat(), json.getDouble("opacity").toFloat(), json.getInt("offset"))
    }
}

fun TvPlayback.captions() = TvCaptions(subtitlesVtt, subtitleLanguage, subtitleSize, subtitleOpacity, subtitleOffset)
