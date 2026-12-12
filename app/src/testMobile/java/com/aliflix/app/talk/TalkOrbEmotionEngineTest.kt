package com.aliflix.app.talk

import androidx.compose.ui.geometry.Offset
import com.aliflix.app.ui.discover.OrbExpression
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TalkOrbEmotionEngineTest {

    @Test
    fun analyzerDetectsMultilingualEmotionsAccurately() {
        val delight = TalkOrbEmotionAnalyzer.classify(
            activity = TalkOrbActivity.SPEAK,
            userSpeaking = false,
            userText = "Great!",
            assistantText = "This masterpiece is brilliant!",
            cardCount = 4,
            idleSeconds = 0f,
        )
        assertEquals(TalkOrbEmotion.DELIGHTED, delight.emotion)

        val suspenseDe = TalkOrbEmotionAnalyzer.classify(
            activity = TalkOrbActivity.SPEAK,
            userSpeaking = false,
            userText = "Suche einen Grusel Thriller",
            assistantText = "Viel Spannung und ein unheimlicher Twist.",
            cardCount = 2,
            idleSeconds = 0f,
        )
        assertEquals(TalkOrbEmotion.SUSPENSE, suspenseDe.emotion)

        val empathyAr = TalkOrbEmotionAnalyzer.classify(
            activity = TalkOrbActivity.SPEAK,
            userSpeaking = false,
            userText = "أريد فيلما حزينا ومؤثرا",
            assistantText = "قصة مؤثرة عن الفقدان.",
            cardCount = 1,
            idleSeconds = 0f,
        )
        assertEquals(TalkOrbEmotion.EMPATHETIC, empathyAr.emotion)

        val curiousEn = TalkOrbEmotionAnalyzer.classify(
            activity = TalkOrbActivity.LISTEN,
            userSpeaking = true,
            userText = "Why did he open the door?",
            assistantText = "",
            cardCount = 0,
            idleSeconds = 0f,
        )
        assertEquals(TalkOrbEmotion.CURIOUS, curiousEn.emotion)

        val sleepy = TalkOrbEmotionAnalyzer.classify(
            activity = TalkOrbActivity.LISTEN,
            userSpeaking = false,
            userText = "",
            assistantText = "",
            cardCount = 0,
            idleSeconds = 18f,
        )
        assertEquals(TalkOrbEmotion.SLEEPY, sleepy.emotion)
    }

    @Test
    fun composeExpressionKeepsBoundsAndDrivesBeats() {
        val base = OrbExpression(Offset(0f, .06f), 1f)
        val composed = TalkOrbEmotionAnalyzer.composeExpression(
            base = base,
            emotionState = OrbEmotionState(TalkOrbEmotion.DELIGHTED, 0.9f),
            userSpeaking = false,
            speaking = true,
            prosody = TalkVoiceProsody(rms = 0.08f, accent = 0.7f, phrasePause = false),
            seconds = 2.5f,
            activeBeat = TalkOrbBeat.CARD_REVEAL,
            beatAgeSeconds = 0.25f,
            isPetted = false,
            motion = true,
        )
        assertTrue(composed.smileCurve > 0.5f)
        assertTrue(composed.warmth > 0.3f)
        assertTrue(composed.bodySquashX in 0.91f..1.10f)
        assertTrue(composed.bodySquashY in 0.91f..1.10f)

        val petted = TalkOrbEmotionAnalyzer.composeExpression(
            base = base,
            emotionState = OrbEmotionState(TalkOrbEmotion.NEUTRAL, 0.5f),
            userSpeaking = false,
            speaking = false,
            prosody = TalkVoiceProsody.SILENT,
            seconds = 1f,
            activeBeat = TalkOrbBeat.NONE,
            beatAgeSeconds = 0f,
            isPetted = true,
            motion = true,
        )
        assertEquals(0.95f, petted.smileCurve, 0.001f)
        assertTrue(petted.upperLidDroop >= 0.58f)

        // Reduced motion returns base expression untouched.
        assertEquals(
            base,
            TalkOrbEmotionAnalyzer.composeExpression(
                base, OrbEmotionState(TalkOrbEmotion.DELIGHTED, 1f),
                true, true, TalkVoiceProsody(0.1f, 1f, true), 5f,
                TalkOrbBeat.POKED, 0.1f, true, motion = false,
            ),
        )
    }

    @Test
    fun outputEnvelopeProsodyDetectsSyllableAccentsAndPhrasePauses() {
        val envelope = TalkOutputEnvelope()
        fun pcm(amp: Int, samples: Int = 480): ByteArray = ByteArray(samples * 2).also { b ->
            for (i in 0 until samples) {
                b[i * 2] = amp.toByte()
                b[i * 2 + 1] = (amp shr 8).toByte()
            }
        }
        // Build steady conversational level, then accented syllable, then pause windows.
        envelope.offer(pcm(900), 0, 960, 0)
        envelope.offer(pcm(950), 0, 960, 480)
        envelope.offer(pcm(4200), 0, 960, 960)
        envelope.prosodyAt(0)
        envelope.prosodyAt(480)
        val stressed = envelope.prosodyAt(960)
        assertTrue(stressed.rms > 0.05f)
        assertTrue("Expected accent spike on stressed syllable: ${stressed.accent}", stressed.accent > 0.25f)

        var seenPause = false
        for (idx in 0 until 8) {
            val frameStart = 1440L + idx * 480L
            envelope.offer(pcm(10), 0, 960, frameStart)
            if (envelope.prosodyAt(frameStart).phrasePause) seenPause = true
        }
        assertTrue("Expected phrase pause blink signal after speech burst", seenPause)
    }
}
