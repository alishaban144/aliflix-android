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
import com.aliflix.app.player.applyCaptionDirectionCue
import com.aliflix.tvlink.TvCaptions

/** External captions follow the TV's own playback clock, with RTL BiDi and instant live timing offset. */
internal class TvExternalCaptions(private val view: SubtitleView) {
    private var timeline = emptyList<CuesWithTiming>()
    private var active = emptyList<Cue>()
    private var previousPositionUs = Long.MIN_VALUE
    private var nextBoundaryUs = Long.MIN_VALUE
    private var prefixEnd = LongArray(0)
    var subtitleDelayMs: Long = 0L
        private set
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

    fun applyStyle(sizeSp: Float, opacity: Float, offset: Int, controlsVisible: Boolean) {
        view.setApplyEmbeddedFontSizes(false)
        view.setApplyEmbeddedStyles(false)
        view.setFractionalTextSize(.0533f * sizeSp / 24f)
        view.setStyle(
            CaptionStyleCompat(
                Color.WHITE,
                Color.argb((opacity.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                Color.BLACK,
                Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
        )
        view.setBottomPaddingFraction(((if (controlsVisible) .35f else .08f) + offset / 1200f).coerceIn(0f, .44f))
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
        applyStyle(next.size, next.opacity, next.offset, controlsVisible = false)
    }

    fun setDelayMs(delayMs: Long, currentPositionMs: Long) {
        subtitleDelayMs = delayMs.coerceIn(-60_000L, 60_000L)
        previousPositionUs = Long.MIN_VALUE
        nextBoundaryUs = Long.MIN_VALUE
        render(currentPositionMs)
    }

    fun setControlsVisible(visible: Boolean) {
        val offset = settings?.offset ?: 0
        view.setBottomPaddingFraction(((if (visible) .35f else .08f) + offset / 1200f).coerceIn(0f, .44f))
    }

    fun render(positionMs: Long) {
        val now = (positionMs - subtitleDelayMs).coerceAtLeast(0L) * 1_000L
        if (now >= previousPositionUs && now < nextBoundaryUs) {
            previousPositionUs = now
            return
        }
        previousPositionUs = now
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
                timed.cues.forEach { cues.add(applyCaptionDirectionCue(it)) }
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
