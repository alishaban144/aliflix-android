package com.aliflix.app.talk

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Second-order Butterworth high-pass filter for the platform-AEC capture path.
 * Attenuates DC bias and 50/60 Hz mains/speaker hum (> 18 dB at 60 Hz) while
 * leaving the vocal band (>= 300 Hz) intact.
 */
internal class TalkAudioHighPass(
    sampleRateHz: Int = 16_000,
    cutoffHz: Double = 180.0,
) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val omega = 2.0 * PI * cutoffHz.coerceIn(20.0, sampleRateHz * 0.45) / sampleRateHz.coerceAtLeast(1)
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / sqrt(2.0)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosW) * 0.5) / a0
        b1 = (-(1.0 + cosW)) / a0
        b2 = ((1.0 + cosW) * 0.5) / a0
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun process(samples: ShortArray, count: Int = samples.size) {
        for (i in 0 until count.coerceAtMost(samples.size)) {
            val x = samples[i].toDouble()
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            samples[i] = y.toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }
}
