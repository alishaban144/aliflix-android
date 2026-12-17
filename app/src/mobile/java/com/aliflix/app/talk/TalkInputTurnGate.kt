package com.aliflix.app.talk

// Keep a natural breath inside a question. ASR may lag the audio, so the
// minimum pause does not depend on receiving a transcript in time.
internal const val PLAYER_END_SILENCE_MS = 1_152
internal const val DISCOVER_END_SILENCE_MS = 1_056
internal const val DISCOVER_NOISY_END_SILENCE_MS = 832

/** The sole microphone turn owner. Only confirmed near-end speech opens an
 * activity; transcripts and model/tool events never create microphone turns.
 * Each decision receives the exact 32 ms frame that Silero evaluated. */
internal class TalkInputTurnGate {
    data class Decision(
        val start: Boolean = false,
        val end: Boolean = false,
        val frames: List<ByteArray> = emptyList(),
        val holdTail: Boolean = false,
    )

    private val prefix = ArrayDeque<ByteArray>()
    private var prefixBytes = 0
    private var voicedMs = 0
    private var quietMs = 0
    private var activeMs = 0
    private var interruptedOutput = false
    private var echoCooldownMs = 0
    private var noiseFloor = 0.0015
    private var turnSpeechRms = 0.0
    private var resumeVoicedFrames = 0
    var active = false
        private set

    val currentNoiseFloor: Double
        get() = noiseFloor

    val isNoisyEnvironment: Boolean
        get() = noiseFloor > 0.008

    @Synchronized
    fun accept(
        pcm: ByteArray,
        probability: Float,
        echo: Boolean,
        outputActive: Boolean = false,
        endSilenceMs: Int = 1056,
        maxTurnMs: Int = 22_000,
        outputEnergy: Double = 0.0,
        zcr: Float = -1f,
    ): Decision {
        val ms = (pcm.size / 32).coerceAtLeast(1)
        val sampleCount = (pcm.size / 2).coerceAtLeast(1)
        var sum = 0.0
        var sqSum = 0.0
        var signChanges = 0
        var prevPositive = false
        var hasPrev = false
        for (at in pcm.indices step 2) {
            val raw = ((pcm[at].toInt() and 255) or (pcm[at + 1].toInt() shl 8)).toShort()
            val value = raw / 32768.0
            sum += value
            sqSum += value * value
            if (zcr < 0f && kotlin.math.abs(raw.toInt()) > 96) {
                val pos = raw > 0
                if (hasPrev && pos != prevPositive) signChanges++
                prevPositive = pos
                hasPrev = true
            }
        }
        val mean = sum / sampleCount
        val acRms = kotlin.math.sqrt((sqSum / sampleCount - mean * mean).coerceAtLeast(0.0))
        val level = if (acRms > 1e-6) acRms else kotlin.math.sqrt(sqSum / sampleCount)
        val measuredZcr = if (zcr >= 0f) zcr else signChanges.toFloat() / sampleCount.toFloat()

        if (echo) echoCooldownMs = 160
        else if (echoCooldownMs > 0) echoCooldownMs = (echoCooldownMs - ms).coerceAtLeast(0)

        if (!active && !echo && probability < 0.45f) {
            noiseFloor = if (level < noiseFloor) {
                (noiseFloor * 0.85 + level * 0.15).coerceAtLeast(0.0015)
            } else {
                (noiseFloor * 0.94 + level.coerceAtMost(0.22) * 0.06).coerceIn(0.0015, 0.22)
            }
        }

        val noisyRoom = noiseFloor > 0.005
        val highHiss = noisyRoom && measuredZcr > 0.38f
        val inEchoTail = !active && echoCooldownMs > 0
        val minProb = when {
            active && highHiss -> 0.78f
            active -> when {
                noiseFloor > 0.008 -> 0.56f
                noisyRoom -> 0.48f
                else -> 0.35f
            }
            inEchoTail -> 0.82f
            highHiss -> 0.78f
            noisyRoom -> 0.72f
            else -> 0.65f
        }
        val snrMultiplier = when {
            active -> if (noisyRoom) 1.55 else 1.35
            outputActive || inEchoTail -> 2.6
            else -> 2.3
        }
        val echoLeakFloor = if (outputActive && outputEnergy > 0.01) {
            (outputEnergy * 0.14).coerceAtMost(0.06)
        } else {
            0.0
        }
        val baseMinLevel = if (noiseFloor <= 0.0025) 0.0015 else maxOf(0.0015, noiseFloor * snrMultiplier)
        val speakerDropFloor = if (active && noisyRoom && turnSpeechRms > 0.006) {
            val factor = if (probability >= 0.86f) 0.28 else 0.36
            turnSpeechRms * factor
        } else {
            0.0
        }
        val minLevel = maxOf(baseMinLevel, echoLeakFloor, speakerDropFloor)
        val near = probability >= minProb && level > minLevel

        if (!active && !echo && !outputActive && probability >= 0.45f && !near) {
            noiseFloor = (noiseFloor * 0.96 + level.coerceAtMost(0.22) * 0.04).coerceIn(0.0015, 0.22)
        } else if (active && !echo && !near && quietMs >= 192 && level > noiseFloor * 0.70) {
            noiseFloor = (noiseFloor * 0.94 + level.coerceAtMost(0.22) * 0.06).coerceIn(0.0015, 0.22)
        }

        if (!active) {
            prefix.addLast(pcm)
            prefixBytes += pcm.size
            while (prefixBytes > 25_600 && prefix.isNotEmpty()) prefixBytes -= prefix.removeFirst().size
            voicedMs = if (near && !echo) voicedMs + ms else 0
            if (voicedMs < (if (outputActive) 128 else 96)) return Decision()
            active = true
            interruptedOutput = outputActive
            quietMs = 0
            voicedMs = 0
            activeMs = 0
            resumeVoicedFrames = 0
            turnSpeechRms = level
            return Decision(start = true, frames = prefix.toList()).also {
                prefix.clear()
                prefixBytes = 0
            }
        }

        activeMs += ms
        if (near && !echo) {
            turnSpeechRms = if (turnSpeechRms <= 0.0) level else (turnSpeechRms * 0.88 + level * 0.12)
            val strongResume = !noisyRoom || (probability >= 0.78f && level >= maxOf(minLevel * 1.35, turnSpeechRms * 0.55))
            if (quietMs >= 160 && !strongResume) {
                resumeVoicedFrames++
                if (resumeVoicedFrames >= 2) {
                    quietMs = 0
                    resumeVoicedFrames = 0
                } else {
                    quietMs += ms
                }
            } else {
                quietMs = 0
                resumeVoicedFrames = 0
            }
        } else {
            resumeVoicedFrames = 0
            quietMs += ms
        }

        // Yield at speech onset, but allow a breath after a short interruption
        // ("Wait ... change that to green") before requesting a new answer.
        val speechMs = activeMs - quietMs
        val pause = if (interruptedOutput && speechMs < 800) maxOf(endSilenceMs, 1_056) else endSilenceMs
        if (quietMs >= pause || activeMs >= maxTurnMs) {
            val retainLastFrame = near && !echo
            active = false
            quietMs = 0
            activeMs = 0
            resumeVoicedFrames = 0
            turnSpeechRms = 0.0
            return Decision(end = true, frames = if (retainLastFrame) listOf(pcm) else emptyList())
        }
        return Decision(frames = listOf(pcm), holdTail = quietMs >= if (noisyRoom) 192 else 256)
    }

    @Synchronized
    fun finish(): Boolean {
        val was = active
        reset()
        return was
    }

    @Synchronized
    fun reset() {
        active = false
        interruptedOutput = false
        voicedMs = 0
        quietMs = 0
        activeMs = 0
        echoCooldownMs = 0
        noiseFloor = 0.0015
        turnSpeechRms = 0.0
        resumeVoicedFrames = 0
        prefix.clear()
        prefixBytes = 0
    }
}
