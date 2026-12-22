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
    var settings: TvCaptions? = null
        private set

    fun replace(next: TvCaptions) {
        if (next == settings) return
        val parsed = mutableListOf<CuesWithTiming>()
        if (next.vtt.isNotBlank()) {
            val bytes = next.vtt.toByteArray(Charsets.UTF_8)
            WebvttParser().parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues()) { parsed.add(it) }
        }
        timeline = parsed.sortedBy { it.startTimeUs }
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
        val cues = timeline.asSequence().takeWhile { it.startTimeUs <= now }
            .filter { now < it.endTimeUs }.flatMap { it.cues.asSequence() }.toList()
        if (cues != active) {
            active = cues
            view.setCues(cues)
        }
    }

    fun visibleText(): List<String> = active.mapNotNull { it.text?.toString() }
}
