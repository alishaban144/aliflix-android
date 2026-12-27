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
import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.SubtitleCue
import com.aliflix.tvlink.TvCaptions
import kotlin.math.roundToLong

internal fun subtitleBottomPadding(offset: Int, controlsVisible: Boolean): Float {
    val padding = (.08f + offset / 260f).coerceIn(.025f, .80f)
    return if (controlsVisible) maxOf(.36f, padding) else padding
}

internal class TvCaptionTrack(val captions: TvCaptions, val timing: List<CuesWithTiming>) {
    val cues = timing.map { group ->
        SubtitleCue(group.startTimeUs / 1_000_000.0, group.endTimeUs / 1_000_000.0,
            group.cues.joinToString("\n") { it.text?.toString().orEmpty() })
    }

    fun corrected(clock: AudioSubtitleCorrection): List<CuesWithTiming> =
        timing.mapIndexedNotNull { index, group ->
            val offset = clock.regions.lastOrNull { it.firstCue <= index }?.offset ?: clock.offset
            val start = (group.startTimeUs * clock.rate + offset * 1_000_000).roundToLong().coerceAtLeast(0)
            val end = (group.endTimeUs * clock.rate + offset * 1_000_000).roundToLong()
            if (end > start) CuesWithTiming(group.cues, start, end - start) else null
        }.sortedBy { it.startTimeUs }
}

/** External captions use the player's media clock, including after seek and speed changes. */
internal class TvExternalCaptions(private val view: SubtitleView) {
    private var timeline = emptyList<CuesWithTiming>()
    private var active = emptyList<Cue>()
    private var previousPositionUs = Long.MIN_VALUE
    private var nextBoundaryUs = Long.MIN_VALUE
    private var prefixEnd = LongArray(0)
    var settings: TvCaptions? = null
        private set

    fun parse(next: TvCaptions): TvCaptionTrack {
        val parsed = mutableListOf<CuesWithTiming>()
        if (next.vtt.isNotBlank()) {
            val bytes = next.vtt.toByteArray(Charsets.UTF_8)
            WebvttParser().parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues()) { parsed.add(it) }
        }
        return TvCaptionTrack(next, parsed.filter { it.startTimeUs >= 0 && it.endTimeUs > it.startTimeUs &&
            it.cues.any { cue -> !cue.text.isNullOrBlank() } }.sortedBy { it.startTimeUs })
    }

    fun applyStyle(sizeSp: Float, opacity: Float, offset: Int, controlsVisible: Boolean) {
        settings = (settings ?: TvCaptions("", "", sizeSp, opacity, offset)).copy(size = sizeSp, opacity = opacity, offset = offset)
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
        setControlsVisible(controlsVisible)
    }

    fun replace(next: TvCaptions, parsed: List<CuesWithTiming> = emptyList(), controlsVisible: Boolean = false) {
        settings = next
        applyStyle(next.size, next.opacity, next.offset, controlsVisible)
        setTimeline(parsed)
        active = emptyList()
        view.setCues(active)
    }

    fun setTimeline(parsed: List<CuesWithTiming>) {
        timeline = parsed
        var latestEnd = Long.MIN_VALUE
        prefixEnd = LongArray(timeline.size) { i ->
            latestEnd = maxOf(latestEnd, timeline[i].endTimeUs)
            latestEnd
        }
        previousPositionUs = Long.MIN_VALUE
        nextBoundaryUs = Long.MIN_VALUE
    }

    fun setControlsVisible(visible: Boolean) {
        val offset = settings?.offset ?: 0
        view.setBottomPaddingFraction(subtitleBottomPadding(offset, visible))
    }

    fun render(positionMs: Long) {
        if (timeline.isEmpty()) return
        val now = positionMs * 1_000L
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
                timed.cues.forEach { cue ->
                    val text = applyCaptionDirectionCue(cue)
                    cues += if (text.line == Cue.DIMEN_UNSET) text else text.buildUpon()
                        .setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET).setLineAnchor(Cue.TYPE_UNSET).build()
                }
                nextBoundaryUs = minOf(nextBoundaryUs, timed.endTimeUs)
            }
        }
        if (cues != active) {
            active = cues
            view.setCues(cues)
        }
    }

    fun visibleText(): List<String> = active.mapNotNull { it.text?.toString() }

    /** Returns the active (post-correction) external cues for ground-truth sync verification. */
    fun snapshotCues(): List<SubtitleCue> = timeline.map { group ->
        SubtitleCue(
            group.startTimeUs / 1_000_000.0,
            group.endTimeUs / 1_000_000.0,
            group.cues.joinToString("\n") { it.text?.toString().orEmpty() },
        )
    }
}
