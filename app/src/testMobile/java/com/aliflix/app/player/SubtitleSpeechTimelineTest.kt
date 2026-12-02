package com.aliflix.app.player

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SubtitleSpeechTimelineTest {
    @Test fun sanitizesAssTagsHtmlSdhMusicAndCreditsAcrossLanguages() {
        // Pure SDH / music / watermark cues must be rejected.
        val rejected = listOf(
            SubtitleCue(1.0, 3.0, "[sighs]"),
            SubtitleCue(4.0, 6.0, "(music playing)"),
            SubtitleCue(7.0, 9.0, "{\\an8}[موسيقى]"),
            SubtitleCue(10.0, 12.0, "(ضحك)"),
            SubtitleCue(13.0, 15.0, "(Musik)"),
            SubtitleCue(16.0, 18.0, "♪ Never gonna give you up ♪"),
            SubtitleCue(19.0, 21.0, "♫ Instrumental melody ♫"),
            SubtitleCue(22.0, 24.0, "# Singing chorus #"),
            SubtitleCue(25.0, 27.0, "Synced & corrected by OpenSubtitles.org"),
            SubtitleCue(28.0, 30.0, "www.subdl.com"),
            SubtitleCue(31.0, 33.0, "ترجمة: فريق الموقع"),
            SubtitleCue(34.0, 36.0, "HOWLING WIND"),
            SubtitleCue(37.0, 39.0, "INDISTINCT CHATTER"),
            SubtitleCue(40.0, 42.0, "DOOR SLAMS!"),
            SubtitleCue(43.0, 45.0, "<i>(dramatic music)</i>"),
            SubtitleCue(46.0, 48.0, "{\\pos(320,50)\\an8}"),
            SubtitleCue(49.0, 51.0, "MAN:"),
            SubtitleCue(52.0, 75.0, "Static credit sign held for 23 seconds"),
        )
        for (cue in rejected) {
            assertFalse("Should reject non-dialogue cue: ${cue.text}", SubtitleSpeechTimeline.isDialogueCue(cue))
        }

        // Valid multilingual dialogue (including ASS tags, mixed SDH + speech, and speaker labels) must pass.
        val accepted = listOf(
            SubtitleCue(1.0, 3.0, "{\\an8\\i1}We have to leave right now!"),
            SubtitleCue(4.0, 6.0, "(sighs)\nI told you not to open that door."),
            SubtitleCue(7.0, 9.0, "[coughing] Where did everyone go?"),
            SubtitleCue(10.0, 12.0, "JOHN: Wait for me outside."),
            SubtitleCue(13.0, 15.0, "مرحباً، كيف حالك اليوم؟"),
            SubtitleCue(16.0, 18.0, "それは本当ですか？"),
            SubtitleCue(19.0, 21.0, "정말 믿을 수 없어."),
            SubtitleCue(22.0, 24.0, "Мы должны вернуться назад."),
            SubtitleCue(25.0, 27.0, "<i>DON'T MOVE!</i>"),
        )
        for (cue in accepted) {
            assertTrue("Should accept dialogue cue: ${cue.text}", SubtitleSpeechTimeline.isDialogueCue(cue))
        }
    }

    @Test fun mergesOverlappingAssDualSpeakerCuesCleanly() {
        val raw = listOf(
            SubtitleCue(10.0, 13.0, "{\\an8}Speaker A talking"),
            SubtitleCue(11.5, 14.5, "{\\an2}Speaker B interrupting"),
            SubtitleCue(20.0, 22.0, "(applause)"),
            SubtitleCue(16.0, 18.0, "Later single line"),
        )
        val merged = SubtitleSpeechTimeline.sanitizeDialogueIntervals(raw)
        assertEquals(2, merged.size)
        assertEquals(10.0, merged[0].startSeconds, 1e-6)
        assertEquals(14.5, merged[0].endSeconds, 1e-6)
        assertEquals(16.0, merged[1].startSeconds, 1e-6)
        assertEquals(18.0, merged[1].endSeconds, 1e-6)
    }

    @Test fun onsetPulsesRemainAlignedDespiteHeavyReadingSpeedCueHangover() {
        // Real audio turns: 1.0s spoken at t=2.0, 7.0, 12.0
        val audio = DoubleArray(16 * SPEECH_HZ)
        for (start in listOf(2.0, 7.0, 12.0)) {
            val from = (start * SPEECH_HZ).toInt()
            val to = ((start + 1.0) * SPEECH_HZ).toInt()
            for (i in from until to) audio[i] = 0.92
        }
        // Subtitles have +1.4s reading-speed hangover at every cue end, yet exact starts!
        val cues = listOf(2.0, 7.0, 12.0).map { s -> SubtitleCue(s, s + 2.4, "Short phrase") }
        val audioOnsets = SubtitleSpeechTimeline.buildAudioOnsets(audio, SPEECH_HZ)
        val subOnsets = SubtitleSpeechTimeline.buildSubtitleOnsets(cues, 0.0, audio.size, SPEECH_HZ)

        // Compute normalized dot product at 0 lag vs shifted lag (+0.6s)
        fun dot(shift: Int): Double {
            var acc = 0.0
            for (i in audioOnsets.indices) {
                val j = i + shift
                if (j in subOnsets.indices) acc += audioOnsets[i] * subOnsets[j]
            }
            return acc
        }
        val atZero = dot(0)
        val shifted = dot(30) // +0.6s
        assertTrue("Onset pulses should peak sharply at lag 0 ($atZero vs $shifted)", atZero > shifted * 4.0)
        assertTrue("Onset energy must be non-trivial", atZero > 0.5)
    }

    @Test fun correctionSummaryFormatsCleanZeroProseLabels() {
        assertEquals("0.0s", AudioSubtitleCorrection(0.0, 1.0, 0.9).formatSummary())
        assertEquals("0.0s", AudioSubtitleCorrection(-0.03, 1.0, 0.9).formatSummary())
        assertEquals("+2.4s", AudioSubtitleCorrection(2.42, 1.0, 0.9).formatSummary())
        assertEquals("-47.0s", AudioSubtitleCorrection(-47.02, 1.0, 0.9).formatSummary())
        assertEquals("-1.8s · 25→24", AudioSubtitleCorrection(-1.8, 25.0 / 24.0, 0.9).formatSummary())
        assertEquals("+3.5s · 25→23.976", AudioSubtitleCorrection(3.5, 25.0 / 23.976, 0.9).formatSummary())
        assertEquals("24→25", AudioSubtitleCorrection(0.01, 24.0 / 25.0, 0.9).formatSummary())
        assertEquals("+1.2s · 1.012×", AudioSubtitleCorrection(1.2, 1.0123, 0.9).formatSummary())
        assertEquals(
            "+4.0s · 2 cuts",
            AudioSubtitleCorrection(4.0, 1.0, 0.9, listOf(TimingRegion(0, 4.0), TimingRegion(80, 16.0)), "piecewise").formatSummary(),
        )
        assertTrue(abs(AudioSubtitleAlignment.parabolicSubBin(doubleArrayOf(0.5, 1.0, 0.5), 1)) < 1e-9)
        assertTrue(AudioSubtitleAlignment.parabolicSubBin(doubleArrayOf(0.4, 0.9, 0.8), 1) > 0.15)
        assertTrue(AudioSubtitleAlignment.parabolicSubBin(doubleArrayOf(0.8, 0.9, 0.4), 1) < -0.15)
    }
}
