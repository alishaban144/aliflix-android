package com.aliflix.app.talk

import androidx.compose.ui.geometry.Offset
import com.aliflix.app.ui.discover.OrbExpression
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

internal enum class TalkOrbEmotion {
    NEUTRAL,
    WARM,
    CURIOUS,
    DELIGHTED,
    SUSPENSE,
    EMPATHETIC,
    PLAYFUL,
    FOCUSED,
    SLEEPY,
    APOLOGETIC,
}

internal enum class TalkOrbBeat {
    NONE,
    GREET,
    AHA,
    BARGE_IN,
    CARD_REVEAL,
    PLAYFUL_WINK,
    POKED,
    PETTED,
}

internal data class OrbEmotionState(
    val emotion: TalkOrbEmotion = TalkOrbEmotion.NEUTRAL,
    val intensity: Float = 0.5f,
    val beat: TalkOrbBeat = TalkOrbBeat.NONE,
)

internal object TalkOrbEmotionAnalyzer {
    private val CURIOUS_REGEX = Regex("(?i)(?:\\?|؟|\\b(?:why|who|how|when|where|which|what if|wonder|mystery|curious|warum|wer|wie|wieso|woher)\\b|(?:ماذا|لماذا|كيف|مين|ليه|أين))")
    private val DELIGHT_REGEX = Regex("(?i)(?:!|\\b(?:love|great|amazing|brilliant|awesome|masterpiece|perfect|favorite|best|classic|gem|gorgeous|fantastic|genial|wunderbar|großartig|perfekt)\\b|(?:رائع|ممتاز|تحفة|جميل|مذهل|عظيم))")
    private val SUSPENSE_REGEX = Regex("(?i)(?:\\b(?:thriller|horror|mystery|dark|scary|twist|suspense|creepy|killer|murder|haunt|tense|sinister|grusel|spannung|unheimlich|mord|geheimnis)\\b|(?:رعب|غموض|تشويق|مخيف|جريمة|توتر))")
    private val EMPATHY_REGEX = Regex("(?i)(?:\\b(?:sad|cry|grief|tragic|heartbreak|lonely|loss|pain|emotional|miss|sorry|hurt|traurig|verlust|schmerz|herzschmerz)\\b|(?:حزين|مؤثر|بكاء|فقدان|ألم|وحدة))")
    private val PLAYFUL_REGEX = Regex("(?i)(?:\\b(?:comedy|funny|laugh|haha|lol|hilarious|silly|fun|joke|wit|parody|komödie|lustig|witzig|lachen)\\b|(?:كوميدي|مضحك|ضحك|طريف|نكتة))")
    private val APOLOGETIC_REGEX = Regex("(?i)(?:\\b(?:unavailable|sorry|couldn't|unable|failed|offline|no results|entschuldigung|leider|nicht gefunden)\\b|(?:آسف|للأسف|غير متاح|تعذر))")
    private val GREET_REGEX = Regex("(?i)^\\s*(?:hi|hello|hey|good morning|good evening|hallo|guten|moin|servus|مرحبا|أهلا|السلام عليكم|صباح|مساء)")

    fun classify(
        activity: TalkOrbActivity,
        userSpeaking: Boolean,
        userText: String,
        assistantText: String,
        cardCount: Int,
        idleSeconds: Float,
    ): OrbEmotionState {
        if (activity == TalkOrbActivity.UNAVAILABLE) {
            return OrbEmotionState(TalkOrbEmotion.APOLOGETIC, 0.72f)
        }
        val combined = "$assistantText $userText".trim()
        if (activity == TalkOrbActivity.CONNECT) {
            return OrbEmotionState(TalkOrbEmotion.WARM, 0.5f, TalkOrbBeat.GREET)
        }
        if (activity in setOf(TalkOrbActivity.RECALL, TalkOrbActivity.OBSERVE, TalkOrbActivity.THINK)) {
            val em = if (CURIOUS_REGEX.containsMatchIn(userText)) TalkOrbEmotion.CURIOUS else TalkOrbEmotion.FOCUSED
            return OrbEmotionState(em, 0.72f)
        }
        if (activity == TalkOrbActivity.MUTED) {
            return OrbEmotionState(TalkOrbEmotion.SLEEPY, 0.4f)
        }
        if (userSpeaking) {
            val em = when {
                EMPATHY_REGEX.containsMatchIn(userText) -> TalkOrbEmotion.EMPATHETIC
                PLAYFUL_REGEX.containsMatchIn(userText) -> TalkOrbEmotion.PLAYFUL
                else -> TalkOrbEmotion.CURIOUS
            }
            return OrbEmotionState(em, 0.68f)
        }
        val text = assistantText.ifBlank { userText }
        val detected = when {
            APOLOGETIC_REGEX.containsMatchIn(assistantText) -> TalkOrbEmotion.APOLOGETIC
            EMPATHY_REGEX.containsMatchIn(combined) -> TalkOrbEmotion.EMPATHETIC
            SUSPENSE_REGEX.containsMatchIn(combined) -> TalkOrbEmotion.SUSPENSE
            PLAYFUL_REGEX.containsMatchIn(combined) -> TalkOrbEmotion.PLAYFUL
            DELIGHT_REGEX.containsMatchIn(text) -> TalkOrbEmotion.DELIGHTED
            CURIOUS_REGEX.containsMatchIn(text) -> TalkOrbEmotion.CURIOUS
            GREET_REGEX.containsMatchIn(text) -> TalkOrbEmotion.WARM
            cardCount > 0 && activity == TalkOrbActivity.SPEAK -> TalkOrbEmotion.DELIGHTED
            activity == TalkOrbActivity.LISTEN && idleSeconds > 14f -> TalkOrbEmotion.SLEEPY
            else -> TalkOrbEmotion.WARM
        }
        val beat = when {
            GREET_REGEX.containsMatchIn(userText) && assistantText.isBlank() -> TalkOrbBeat.GREET
            PLAYFUL_REGEX.containsMatchIn(assistantText) && cardCount > 0 -> TalkOrbBeat.PLAYFUL_WINK
            else -> TalkOrbBeat.NONE
        }
        val intensity = when (detected) {
            TalkOrbEmotion.DELIGHTED, TalkOrbEmotion.PLAYFUL -> 0.80f
            TalkOrbEmotion.SUSPENSE, TalkOrbEmotion.EMPATHETIC, TalkOrbEmotion.CURIOUS -> 0.72f
            TalkOrbEmotion.SLEEPY -> ((idleSeconds - 14f) / 10f).coerceIn(0.35f, 0.85f)
            TalkOrbEmotion.NEUTRAL -> 0.3f
            else -> 0.56f
        }
        return OrbEmotionState(detected, intensity, beat)
    }

    fun composeExpression(
        base: OrbExpression,
        emotionState: OrbEmotionState,
        userSpeaking: Boolean,
        speaking: Boolean,
        prosody: TalkVoiceProsody,
        seconds: Float,
        activeBeat: TalkOrbBeat,
        beatAgeSeconds: Float,
        isPetted: Boolean,
        motion: Boolean,
    ): OrbExpression {
        if (!motion) return base

        var smile = base.smileCurve
        var brow = base.browSlant
        var droop = base.upperLidDroop
        var eyeScale = base.eyeScale
        var eyeSquash = base.eyeSquash
        var wink = base.winkSide
        var warmth = base.warmth
        var sparkle = base.sparkle
        var nod = base.headNod
        var bx = base.bodySquashX
        var by = base.bodySquashY
        var asymmetry = base.asymmetry
        var gaze = base.gaze

        val k = emotionState.intensity
        when (emotionState.emotion) {
            TalkOrbEmotion.WARM -> {
                smile += 0.24f * k
                warmth += 0.28f * k
                sparkle = maxOf(sparkle, 0.68f)
            }
            TalkOrbEmotion.CURIOUS -> {
                brow += 0.45f * k
                asymmetry += 0.045f * k
                eyeScale += 0.05f * k
                gaze += Offset(0f, 0.04f * k)
                sparkle = maxOf(sparkle, 0.78f)
            }
            TalkOrbEmotion.DELIGHTED -> {
                smile += 0.65f * k
                warmth += 0.58f * k
                eyeScale += 0.04f * k
                sparkle = 0.95f
            }
            TalkOrbEmotion.SUSPENSE -> {
                brow += 0.62f * k
                droop += 0.24f * k
                warmth -= 0.55f * k
                sparkle = 0.82f
            }
            TalkOrbEmotion.EMPATHETIC -> {
                brow -= 0.58f * k
                droop += 0.16f * k
                smile -= 0.12f * k
                warmth += 0.18f * k
                sparkle = 0.52f
            }
            TalkOrbEmotion.PLAYFUL -> {
                smile += 0.54f * k
                asymmetry += 0.055f * k
                warmth += 0.44f * k
                sparkle = 0.92f
            }
            TalkOrbEmotion.FOCUSED -> {
                brow += 0.36f * k
                droop += 0.12f * k
                warmth -= 0.24f * k
            }
            TalkOrbEmotion.SLEEPY -> {
                droop += 0.44f * k
                smile += 0.12f * k
                sparkle = 0.32f
            }
            TalkOrbEmotion.APOLOGETIC -> {
                brow -= 0.50f * k
                droop += 0.22f * k
                warmth -= 0.15f * k
            }
            TalkOrbEmotion.NEUTRAL -> Unit
        }

        // Attentive human listening micro-nods when viewer is actively speaking.
        if (userSpeaking && !speaking) {
            val listenNod = sin(seconds * 4.4f).coerceIn(-1f, 1f) * 0.055f +
                0.03f * sin(seconds * 2.1f)
            nod += listenNod
            eyeScale += 0.04f
            sparkle = maxOf(sparkle, 0.84f)
            bx *= 1.014f
            by *= 0.992f
        }

        // Vocal syllable cadence & stressed-syllable bounce while speaking.
        if (speaking) {
            val accent = prosody.accent
            val energy = prosody.rms
            nod += accent * 0.07f + energy * 0.025f * sin(seconds * 11f)
            eyeScale += accent * 0.045f
            smile += accent * 0.16f + energy * 0.12f
            sparkle = (sparkle + accent * 0.18f).coerceAtMost(1f)
            bx *= 1f + energy * 0.024f - accent * 0.015f
            by *= 1f - energy * 0.012f + accent * 0.022f
        }

        // Turn-state beats & tactile impulses (clean damped envelopes).
        if (isPetted) {
            smile = 0.95f
            wink = 0f
            droop = maxOf(droop, 0.58f)
            warmth = 0.72f
            nod += 0.03f * sin(seconds * 5.2f)
            bx *= 1.045f
            by *= 0.955f
        } else if (activeBeat != TalkOrbBeat.NONE && beatAgeSeconds in 0f..1.4f) {
            val env = exp(-beatAgeSeconds * 3.1f)
            when (activeBeat) {
                TalkOrbBeat.GREET -> {
                    val pulse = sin((beatAgeSeconds / 0.55f).coerceIn(0f, 1f) * PI.toFloat())
                    smile += 0.55f * env
                    nod += 0.09f * pulse
                    bx *= 1f + 0.035f * pulse
                    by *= 1f - 0.030f * pulse
                }
                TalkOrbBeat.AHA -> {
                    val lift = sin((beatAgeSeconds / 0.42f).coerceIn(0f, 1f) * PI.toFloat())
                    eyeScale += 0.12f * lift
                    brow -= 0.25f * env
                    smile += 0.45f * env
                    nod -= 0.08f * lift
                    bx *= 1f - 0.035f * lift
                    by *= 1f + 0.045f * lift
                }
                TalkOrbBeat.BARGE_IN -> {
                    val snap = exp(-beatAgeSeconds * 6f)
                    eyeScale += 0.14f * snap
                    gaze = Offset(0f, 0.08f)
                    bx *= 1f - 0.04f * snap
                    by *= 1f + 0.05f * snap
                }
                TalkOrbBeat.CARD_REVEAL -> {
                    val pop = sin((beatAgeSeconds / 0.50f).coerceIn(0f, 1f) * PI.toFloat())
                    smile += 0.65f * env
                    sparkle = 1f
                    nod += 0.07f * pop
                    bx *= 1f + 0.045f * pop
                    by *= 1f - 0.035f * pop
                }
                TalkOrbBeat.PLAYFUL_WINK -> {
                    val winkEnv = sin((beatAgeSeconds / 0.45f).coerceIn(0f, 1f) * PI.toFloat())
                    wink = winkEnv * 0.96f
                    smile += 0.52f * env
                    asymmetry += 0.04f * winkEnv
                }
                TalkOrbBeat.POKED -> {
                    if (beatAgeSeconds < 0.22f) {
                        val pop = sin((beatAgeSeconds / 0.22f) * PI.toFloat())
                        eyeScale += 0.16f * pop
                        bx *= 1f + 0.07f * pop
                        by *= 1f - 0.06f * pop
                    } else {
                        val tWink = ((beatAgeSeconds - 0.22f) / 0.46f).coerceIn(0f, 1f)
                        wink = -sin(tWink * PI.toFloat())
                        smile += 0.62f * env
                    }
                }
                TalkOrbBeat.PETTED, TalkOrbBeat.NONE -> Unit
            }
        }

        return base.copy(
            gaze = gaze,
            asymmetry = asymmetry.coerceIn(-0.08f, 0.08f),
            smileCurve = smile.coerceIn(-0.6f, 1f),
            browSlant = brow.coerceIn(-1f, 1f),
            upperLidDroop = droop.coerceIn(0f, 0.62f),
            eyeScale = eyeScale.coerceIn(0.84f, 1.18f),
            eyeSquash = eyeSquash.coerceIn(-0.2f, 0.25f),
            winkSide = wink.coerceIn(-1f, 1f),
            warmth = warmth.coerceIn(-1f, 1f),
            sparkle = sparkle.coerceIn(0f, 1f),
            headNod = nod.coerceIn(-0.22f, 0.22f),
            bodySquashX = bx.coerceIn(0.91f, 1.10f),
            bodySquashY = by.coerceIn(0.91f, 1.10f),
        )
    }
}
