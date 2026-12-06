package com.aliflix.app.player

import kotlin.math.*

internal const val SPEECH_HZ = 50
internal data class SpeechWindow(val start: Double, val speech: DoubleArray)

internal fun List<SpeechWindow>.hasDialogueAfter(positionSeconds: Double): Boolean = any { window ->
    val first = ((positionSeconds - window.start) * SPEECH_HZ).toInt().coerceIn(0, window.speech.size)
    window.speech.asSequence().drop(first).filter { it >= 0.6 }.take(SPEECH_HZ).count() == SPEECH_HZ
}
internal data class TimingRegion(val firstCue: Int, val offset: Double)
internal data class AudioSubtitleCorrection(
    val offset: Double, val rate: Double, val confidence: Double,
    val regions: List<TimingRegion> = emptyList(),
    val model: String = if (rate == 1.0) "offset" else "drift",
) {
    fun apply(cues: List<SubtitleCue>, manualDelay: Double = 0.0): List<SubtitleCue> = cues.mapIndexedNotNull { index, cue ->
        val shift = regions.lastOrNull { it.firstCue <= index }?.offset ?: offset
        val end = cue.endSeconds * rate + shift + manualDelay
        val start = max(0.0, cue.startSeconds * rate + shift + manualDelay)
        if (end <= start) null else cue.copy(startSeconds = start, endSeconds = end)
    }

    /** Compact zero-prose summary for UI badges, e.g. "+2.4s", "-1.8s · 25→24", "+3.0s · 2 cuts". */
    fun formatSummary(): String {
        val tenths = (offset * 10.0).roundToInt()
        val offsetPart = when {
            tenths == 0 -> "0.0s"
            tenths > 0 -> "+${tenths / 10}.${tenths % 10}s"
            else -> "-${(-tenths) / 10}.${(-tenths) % 10}s"
        }
        val ratePart = formatRateLabel(rate)
        val cutsPart = if (regions.size > 1) "${regions.size} cuts" else null
        return listOfNotNull(
            offsetPart.takeUnless { tenths == 0 && (ratePart != null || cutsPart != null) },
            ratePart,
            cutsPart,
        ).joinToString(" · ")
    }

    private companion object {
        fun formatRateLabel(rate: Double): String? {
            if (abs(rate - 1.0) < 0.0003) return null
            val known = listOf(
                25.0 / 24.0 to "25→24",
                24.0 / 25.0 to "24→25",
                25.0 / 23.976 to "25→23.976",
                23.976 / 25.0 to "23.976→25",
                24.0 / 23.976 to "24→23.976",
                23.976 / 24.0 to "23.976→24",
            )
            known.firstOrNull { abs(it.first - rate) < 0.00025 }?.let { return it.second }
            return "%.3f×".format(java.util.Locale.ROOT, rate)
        }
    }
}

/** Cancellable native FFT primitive shared by the adaptive synchroniser.
 * Timing hypotheses and acceptance live in AdaptiveSubtitleSynchronizer and SubtitleAudioSyncEngine.
 */
internal object AudioSubtitleAlignment {
    internal fun convolution(a: DoubleArray, b: DoubleArray, checkCancelled: () -> Unit = {}): DoubleArray {
        var n = 1
        while (n < a.size + b.size - 1) n *= 2
        val ar = a.copyOf(n); val ai = DoubleArray(n)
        val br = b.copyOf(n); val bi = DoubleArray(n)
        fftInPlace(ar, ai, false, checkCancelled); fftInPlace(br, bi, false, checkCancelled)
        for (i in 0 until n) {
            val real = ar[i] * br[i] - ai[i] * bi[i]
            ai[i] = ar[i] * bi[i] + ai[i] * br[i]; ar[i] = real
        }
        fftInPlace(ar, ai, true, checkCancelled)
        return ar.copyOf(a.size + b.size - 1)
    }

    /**
     * Valid cross-correlation: out[shift] = sum_{i=0..needle.lastIndex} needle[i] * haystack[shift + i]
     * for shift in 0..(haystack.size - needle.size).
     */
    internal fun crossCorrelate(
        needle: DoubleArray,
        haystack: DoubleArray,
        checkCancelled: () -> Unit = {},
    ): DoubleArray {
        val m = needle.size
        val len = haystack.size
        if (m == 0 || len < m) return DoubleArray(0)
        val shifts = len - m + 1
        if (m <= 96 && shifts <= 512) {
            // Direct inner product is faster and zero-allocation for small fine-stage windows.
            return DoubleArray(shifts) { shift ->
                if (shift and 63 == 0) checkCancelled()
                var sum = 0.0
                for (i in 0 until m) sum += needle[i] * haystack[shift + i]
                sum
            }
        }
        var n = 1
        while (n < m + len - 1) n *= 2
        val ar = DoubleArray(n); val ai = DoubleArray(n)
        val br = DoubleArray(n); val bi = DoubleArray(n)
        for (i in 0 until m) ar[i] = needle[m - 1 - i]
        haystack.copyInto(br)
        fftInPlace(ar, ai, false, checkCancelled)
        fftInPlace(br, bi, false, checkCancelled)
        for (i in 0 until n) {
            val real = ar[i] * br[i] - ai[i] * bi[i]
            ai[i] = ar[i] * bi[i] + ai[i] * br[i]
            ar[i] = real
        }
        fftInPlace(ar, ai, true, checkCancelled)
        return DoubleArray(shifts) { shift -> ar[shift + m - 1] }
    }

    /** Quadratic sub-bin peak refinement in [-0.5, +0.5] around [peakIndex]. */
    internal fun parabolicSubBin(scores: DoubleArray, peakIndex: Int): Double {
        if (peakIndex <= 0 || peakIndex >= scores.lastIndex) return 0.0
        val left = scores[peakIndex - 1]
        val center = scores[peakIndex]
        val right = scores[peakIndex + 1]
        val denom = left - 2.0 * center + right
        if (!denom.isFinite() || denom >= -1e-12) return 0.0
        return (0.5 * (left - right) / denom).coerceIn(-0.5, 0.5)
    }

    internal fun fftInPlace(real: DoubleArray, imag: DoubleArray, inverse: Boolean, checkCancelled: () -> Unit = {}) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val r = real[i]; real[i] = real[j]; real[j] = r
                val v = imag[i]; imag[i] = imag[j]; imag[j] = v
            }
        }
        var length = 2
        while (length <= n) {
            checkCancelled()
            val angle = (if (inverse) 2 else -2) * PI / length
            val wr = cos(angle); val wi = sin(angle)
            for (base in 0 until n step length) {
                var xr = 1.0; var xi = 0.0
                for (k in 0 until length / 2) {
                    val u = base + k; val v = u + length / 2
                    val r = real[v] * xr - imag[v] * xi; val im = real[v] * xi + imag[v] * xr
                    real[v] = real[u] - r; imag[v] = imag[u] - im
                    real[u] += r; imag[u] += im
                    val next = xr * wr - xi * wi; xi = xr * wi + xi * wr; xr = next
                }
            }
            length *= 2
        }
        if (inverse) for (i in 0 until n) { real[i] /= n; imag[i] /= n }
    }
}
