@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.graphics.Color
import android.graphics.Typeface
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.aliflix.tvlink.TvCaptions

/** External captions follow the TV's own playback clock, including after a remote seek. */
internal class TvExternalCaptions(private val view: SubtitleView) {
    private var timeline = emptyList<CuesWithTiming>()
    private var active = emptyList<Cue>()
    private var previousPositionUs = Long.MIN_VALUE
    private var nextBoundaryUs = Long.MIN_VALUE
    private var prefixEnd = LongArray(0)
    var settings: TvCaptions? = null
        private set

    fun parse(next: TvCaptions): List<CuesWithTiming> {
        val parsed = mutableListOf<CuesWithTiming>()
        if (next.vtt.isNotBlank()) {
            val bytes = next.vtt.toByteArray(Charsets.UTF_8)
            WebvttParser().parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues()) { parsed.add(it) }
        }
        return parsed.sortedBy { it.startTimeUs }
    }

    fun replace(next: TvCaptions, parsed: List<CuesWithTiming> = emptyList()) {
        timeline = parsed
        var latestEnd = Long.MIN_VALUE
        prefixEnd = LongArray(timeline.size) { i ->
            latestEnd = maxOf(latestEnd, timeline[i].endTimeUs)
            latestEnd
        }
        previousPositionUs = Long.MIN_VALUE
        nextBoundaryUs = Long.MIN_VALUE
        settings = next
        active = emptyList()
        view.setCues(active)
        view.setApplyEmbeddedFontSizes(false)
        view.setApplyEmbeddedStyles(false)
        view.setFractionalTextSize(.0533f * next.size / 24f)
        view.setStyle(CaptionStyleCompat(Color.WHITE,
            Color.argb((next.opacity * 255).toInt(), 0, 0, 0), Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK,
            Typeface.create("sans-serif-medium", Typeface.NORMAL)))
        setControlsVisible(false)
    }

    fun setControlsVisible(visible: Boolean) {
        val offset = settings?.offset ?: 0
        view.setBottomPaddingFraction(((if (visible) .32f else .08f) + offset / 1200f).coerceIn(0f, .40f))
    }

    fun render(positionMs: Long) {
        val now = positionMs * 1_000
        if (now >= previousPositionUs && now < nextBoundaryUs) {
            previousPositionUs = now
            return
        }
        previousPositionUs = now
        // Search the first prefix that could still contain a visible cue. Overlapping
        // subtitle groups remain supported without scanning the entire movie each tick.
        var left = 0
        var right = prefixEnd.size
        while (left < right) {
            val middle = (left + right) ushr 1
            if (prefixEnd[middle] <= now) left = middle + 1 else right = middle
        }
        val cues = ArrayList<Cue>()
        nextBoundaryUs = Long.MAX_VALUE
        for (index in left until timeline.size) {
            val timed = timeline[index]
            if (timed.startTimeUs > now) {
                nextBoundaryUs = minOf(nextBoundaryUs, timed.startTimeUs)
                break
            }
            if (timed.endTimeUs > now) {
                cues.addAll(timed.cues)
                nextBoundaryUs = minOf(nextBoundaryUs, timed.endTimeUs)
            }
        }
        if (cues != active) {
            active = cues
            view.setCues(cues)
        }
    }

    fun visibleText(): List<String> = active.mapNotNull { it.text?.toString() }
}
