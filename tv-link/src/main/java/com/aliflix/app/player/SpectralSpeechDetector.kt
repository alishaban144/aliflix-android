package com.aliflix.app.player

import kotlin.math.*

interface PlaybackSpeechDetector : AutoCloseable {
    fun speech(frame: ShortArray): Boolean
}

/**
 * Pure-Kotlin speech-band energy, spectral-flatness, and spectral-flux VAD operating on
 * 8 kHz 20 ms PCM frames (160 samples). Serves as a zero-JNI fallback whenever neither
 * Silero ONNX nor WebRTC VAD is available, and provides calibrated continuous probabilities
 * for deterministic JVM testing and offline DSP validation.
 */
class SpectralSpeechDetector : PlaybackSpeechDetector {
    private val real = DoubleArray(FFT_SIZE)
    private val imag = DoubleArray(FFT_SIZE)
    private val prevLogMag = DoubleArray(SPEECH_END_BIN - SPEECH_START_BIN + 1)
    private var hasPrevSpectrum = false
    private var noiseFloorDb = -52.0
    private var smoothedProbability = 0f
    private var framesSeen = 0

    fun reset() {
        prevLogMag.fill(0.0)
        hasPrevSpectrum = false
        noiseFloorDb = -52.0
        smoothedProbability = 0f
        framesSeen = 0
    }

    fun speechProbability(frame: ShortArray): Float {
        if (frame.isEmpty()) return 0f
        val n = minOf(frame.size, FFT_SIZE)
        var mean = 0.0
        for (i in 0 until n) mean += frame[i] / 32768.0
        mean /= n

        real.fill(0.0)
        imag.fill(0.0)
        var timeEnergy = 0.0
        for (i in 0 until n) {
            val centered = frame[i] / 32768.0 - mean
            timeEnergy += centered * centered
            real[i] = centered * HANN[i]
        }
        val rms = sqrt(timeEnergy / n)
        if (rms < 1e-4) {
            noiseFloorDb = (noiseFloorDb * 0.96 + (-72.0) * 0.04).coerceIn(-75.0, -25.0)
            smoothedProbability *= 0.45f
            hasPrevSpectrum = false
            framesSeen++
            return smoothedProbability
        }

        AudioSubtitleAlignment.fftInPlace(real, imag, inverse = false)

        var totalEnergy = 1e-12
        var speechEnergy = 1e-12
        var lowFormantEnergy = 1e-12
        var highFormantEnergy = 1e-12
        var logPowerSum = 0.0
        var speechBins = 0
        var flux = 0.0
        var maxBinPower = 0.0
        var maxBin = SPEECH_START_BIN
        val binPower = DoubleArray(FFT_SIZE / 2)

        for (bin in 1 until FFT_SIZE / 2) {
            val p = real[bin] * real[bin] + imag[bin] * imag[bin]
            binPower[bin] = p
            totalEnergy += p
            if (bin in SPEECH_START_BIN..SPEECH_END_BIN) {
                speechEnergy += p
                if (bin <= 38) lowFormantEnergy += p else highFormantEnergy += p
                if (p > maxBinPower) { maxBinPower = p; maxBin = bin }
                val logP = ln(p + 1e-12)
                logPowerSum += logP
                val idx = bin - SPEECH_START_BIN
                if (hasPrevSpectrum) {
                    val diff = logP - prevLogMag[idx]
                    if (diff > 0.0) flux += diff
                }
                prevLogMag[idx] = logP
                speechBins++
            }
        }
        hasPrevSpectrum = true

        // Hann window spreads a pure sine wave across 3-5 adjacent bins; measure narrowband concentration.
        var peakNeighborhoodPower = 0.0
        for (b in maxOf(SPEECH_START_BIN, maxBin - 2)..minOf(SPEECH_END_BIN, maxBin + 2)) {
            peakNeighborhoodPower += binPower[b]
        }
        val narrowbandRatio = peakNeighborhoodPower / speechEnergy

        val speechDb = 10.0 * log10(speechEnergy / speechBins + 1e-12)
        if (framesSeen < 8) {
            noiseFloorDb = min(noiseFloorDb, speechDb)
        } else {
            val alpha = if (speechDb < noiseFloorDb) 0.15 else 0.015
            noiseFloorDb = (noiseFloorDb * (1.0 - alpha) + speechDb * alpha).coerceIn(-75.0, -18.0)
        }
        framesSeen++

        val snrDb = speechDb - noiseFloorDb
        val bandRatio = speechEnergy / totalEnergy
        val arithMean = speechEnergy / speechBins
        val geomMean = exp(logPowerSum / speechBins)
        val flatness = (geomMean / (arithMean + 1e-12)).coerceIn(0.0, 1.0)
        val avgFlux = flux / speechBins

        // Score four independent speech cues:
        // 1. Speech-band SNR above adaptive noise floor
        val snrScore = sigmoid((snrDb - 6.5) * 0.35)
        // 2. Energy concentrated in 300-3400 Hz speech band (rejects bass/rumble/hiss)
        val bandScore = sigmoid((bandRatio - 0.38) * 7.0)
        // 3. Formant structure: neither flat white noise (flatness > 0.55) nor pure single sine tone
        val notNoiseScore = sigmoid((0.52 - flatness) * 8.0)
        val notPureToneScore = when {
            narrowbandRatio > 0.85 -> 0.08
            narrowbandRatio > 0.72 && avgFlux < 0.35 -> 0.12
            else -> 1.0
        }
        // 4. Harmonic/formant balance or syllabic spectral modulation
        val modulationBoost = (0.70 + 0.30 * sigmoid((avgFlux - 0.35) * 3.0))
            .coerceAtMost(1.0)
        val formantSpread = if (lowFormantEnergy > 1e-11 && highFormantEnergy > 1e-11) 1.0 else 0.75

        val raw = (snrScore * bandScore * notNoiseScore * notPureToneScore * modulationBoost * formantSpread)
            .toFloat()
            .coerceIn(0f, 1f)

        smoothedProbability = if (raw > smoothedProbability) {
            smoothedProbability * 0.30f + raw * 0.70f
        } else {
            smoothedProbability * 0.55f + raw * 0.45f
        }
        return smoothedProbability.coerceIn(0f, 1f)
    }

    override fun speech(frame: ShortArray): Boolean = speechProbability(frame) >= 0.5f

    override fun close() = reset()

    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x.coerceIn(-20.0, 20.0)))

    private companion object {
        const val FFT_SIZE = 256
        // 8000 Hz / 256 = 31.25 Hz per bin -> bins 10..108 cover 312.5 Hz .. 3375 Hz
        const val SPEECH_START_BIN = 10
        const val SPEECH_END_BIN = 108
        val HANN = DoubleArray(160) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / 159.0)) }
    }
}
