package com.aliflix.app.talk

import kotlin.math.sqrt

internal data class TalkVoiceProsody(
    val rms: Float = 0f,
    val accent: Float = 0f,
    val phrasePause: Boolean = false,
) {
    companion object {
        val SILENT = TalkVoiceProsody()
    }
}

/** Bounded amplitude landmarks on the actual AudioTrack frame timeline. The
 * face follows rendered syllables, irrespective of microphone read cadence. */
internal class TalkOutputEnvelope {
    private data class Window(val first: Long, val end: Long, val rms: Double)

    private val windows = ArrayDeque<Window>()
    private var baselineRms = 0.0
    private var lowEnergyRun = 0
    private var hadRecentSpeech = false

    @Synchronized
    fun offer(bytes: ByteArray, offset: Int, count: Int, firstFrame: Long) {
        var at = offset
        while (at < offset + count) {
            val end = minOf(at + 960, offset + count)
            var squared = 0.0
            for (i in at until end step 2) {
                val sample = ((bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)).toShort() / 32768.0
                squared += sample * sample
            }
            windows.addLast(Window(firstFrame + (at - offset) / 2, firstFrame + (end - offset) / 2, sqrt(squared / ((end - at) / 2))))
            at = end
        }
        while (windows.size > 1024) windows.removeFirst()
    }

    @Synchronized
    fun at(renderedFrame: Long): Double {
        while (windows.isNotEmpty() && renderedFrame >= windows.first().end) windows.removeFirst()
        return windows.firstOrNull()?.takeIf { renderedFrame >= it.first }?.rms ?: 0.0
    }

    @Synchronized
    fun prosodyAt(renderedFrame: Long): TalkVoiceProsody {
        val currentRms = at(renderedFrame)
        val accent = if (baselineRms > 0.0 && currentRms > baselineRms * 1.15 && currentRms > 0.018) {
            ((currentRms - baselineRms) * 5.2).toFloat().coerceIn(0f, 1f)
        } else 0f
        if (currentRms > 0.014) {
            hadRecentSpeech = true
            lowEnergyRun = 0
            baselineRms = if (baselineRms <= 0.0) currentRms else baselineRms * 0.88 + currentRms * 0.12
        } else if (hadRecentSpeech) {
            lowEnergyRun++
        }
        // Brief 120–320ms inter-phrase pause triggers a natural human conversational blink.
        val phrasePause = hadRecentSpeech && lowEnergyRun in 5..14
        if (lowEnergyRun > 20) hadRecentSpeech = false
        return TalkVoiceProsody(
            rms = currentRms.toFloat().coerceIn(0f, 1f),
            accent = accent,
            phrasePause = phrasePause,
        )
    }

    @Synchronized
    fun clear() {
        windows.clear()
        baselineRms = 0.0
        lowEnergyRun = 0
        hadRecentSpeech = false
    }
}
