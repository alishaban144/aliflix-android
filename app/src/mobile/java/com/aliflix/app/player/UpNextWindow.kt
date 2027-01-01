package com.aliflix.app.player

/** Outro metadata is optional. A finite episode always has a final offer window. */
internal fun upNextWindowStart(durationMs: Long, segments: List<IntroSegment>): Long? {
    if (durationMs <= 0) return null
    val tail = (durationMs / 10).coerceIn(1_000, 30_000)
    // Up Next needs the verified credit START. A rip may end a few seconds
    // before the database end timestamp; that must not discard its valid start.
    // On full-length episodes (>= 2 min), reject corrupt crowdsourced outro markers
    // starting in the first half of the episode.
    val minPlausibleStart = if (durationMs >= 120_000L) durationMs * 3 / 4 else 0L
    val marker = segments.filter {
        it.kind == IntroSegmentKind.OUTRO &&
            it.startMs >= minPlausibleStart &&
            it.startMs < durationMs &&
            it.endMs > it.startMs
    }.minOfOrNull { it.startMs }
    return minOf(marker ?: durationMs, durationMs - tail)
}
