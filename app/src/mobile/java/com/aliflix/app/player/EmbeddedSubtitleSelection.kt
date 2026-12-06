package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks

/** Container/adaptive text uses the same presentation clock as the video. */
internal fun matchingEmbeddedSubtitle(tracks: Tracks?, language: String): Pair<TrackGroup, Int>? {
    val preferred = canonicalSubtitleLanguageCode(language)
    if (preferred.isBlank() || preferred in setOf("UND", "UNKNOWN", "SUB")) return null
    for (group in tracks?.groups.orEmpty()) {
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            if (group.isTrackSupported(index) && format.selectionFlags and C.SELECTION_FLAG_FORCED == 0 &&
                !format.id.orEmpty().contains("aliflix-external") &&
                !format.label.orEmpty().contains("forced", ignoreCase = true) &&
                canonicalSubtitleLanguageCode(format.language.orEmpty()) == preferred
            ) return group.mediaTrackGroup to index
        }
    }
    return null
}
