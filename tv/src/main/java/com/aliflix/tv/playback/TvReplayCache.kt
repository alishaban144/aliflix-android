package com.aliflix.tv.playback

import com.aliflix.tvlink.TvStream

internal data class TvPlaybackKey(
    val mediaKey: String,
    val season: Int,
    val episode: Int,
    val lowQuality: Boolean,
)

/** Only the last decoded stream, held in memory. Fresh discovery continues during replay. */
internal class TvReplayCache(private val nowMs: () -> Long) {
    private data class Entry(
        val key: TvPlaybackKey,
        val source: Pair<String, TvStream>,
        val expiresAt: Long,
    )

    private var entry: Entry? = null

    fun remember(key: TvPlaybackKey, source: Pair<String, TvStream>) {
        entry = Entry(key, source, nowMs() + 120_000L)
    }

    fun contains(key: TvPlaybackKey): Boolean =
        entry?.let { it.key == key && nowMs() < it.expiresAt } == true

    fun take(key: TvPlaybackKey): Pair<String, TvStream>? {
        val saved = entry ?: return null
        entry = null
        return saved.source.takeIf { saved.key == key && nowMs() < saved.expiresAt }
    }

    fun clear() {
        entry = null
    }
}
