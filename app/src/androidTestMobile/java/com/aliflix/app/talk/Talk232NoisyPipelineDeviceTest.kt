package com.aliflix.app.talk

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/** Zero-microphone noisy-room & delayed-echo DSP stress suite exercising the
 * real on-device Silero ONNX model, native WebRTC AEC3, zero-mean duplex gate,
 * and adaptive SNR input turn gate directly in RAM. */
class Talk232NoisyPipelineDeviceTest {

    private fun readPcmShorts(name: String): ShortArray {
        val bytes = talkValidationFixture(name).readBytes()
        return ShortArray(bytes.size / 2) { i ->
            ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
        }
    }

    private fun activeRms(samples: ShortArray): Double {
        var peakSum = 0.0
        var windows = 0
        for (start in samples.indices step 320) {
            val end = minOf(start + 320, samples.size)
            var sum = 0.0
            for (i in start until end) {
                val v = samples[i] / 32768.0
                sum += v * v
            }
            val rms = sqrt(sum / (end - start).coerceAtLeast(1))
            if (rms > 0.015) {
                peakSum += rms
                windows++
            }
        }
        return if (windows == 0) 0.05 else peakSum / windows
    }

    private fun synthesizeRoomNoise(sampleCount: Int, targetRms: Double, dcBias: Int = 900, seed: Long = 232L): ShortArray {
        var state = seed
        var b0 = 0.0
        var b1 = 0.0
        val raw = DoubleArray(sampleCount)
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val white = ((state shr 33).toInt() / 2147483648.0)
            b0 = 0.90 * b0 + white * 0.10
            b1 = 0.72 * b1 + white * 0.28
            val hum = 0.28 * sin(2.0 * PI * 60.0 * i / 16000.0) + 0.16 * sin(2.0 * PI * 120.0 * i / 16000.0)
            val v = (b0 + b1) * 0.65 + white * 0.25 + hum
            raw[i] = v
            sumSq += v * v
        }
        val rawRms = sqrt(sumSq / sampleCount.coerceAtLeast(1)).coerceAtLeast(1e-6)
        val scale = targetRms / rawRms
        return ShortArray(sampleCount) { i ->
            (raw[i] * scale * 32767.0 + dcBias).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun toBytes(samples: ShortArray, offset: Int, count: Int): ByteArray =
        ByteArray(count * 2).also { out ->
            for (i in 0 until count) {
                val s = samples[offset + i].toInt()
                out[i * 2] = s.toByte()
                out[i * 2 + 1] = (s shr 8).toByte()
            }
        }

    @Test
    fun openRoomNoiseAndDistantSpeechNeverOpenWhileNearSpeechOpensAndSettles() {
        val fixture = talkValidationFixture("surreal-scifi.pcm")
        Assume.assumeTrue("Missing validation fixture surreal-scifi.pcm", fixture.isFile)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nearSource = readPcmShorts("surreal-scifi.pcm")
        val nearSourceRms = activeRms(nearSource)
        val distantGain = 0.016 / nearSourceRms
        val nearGain = 0.16 / nearSourceRms

        val gate = TalkInputTurnGate()
        var startsPhase1 = 0
        var startsPhase2 = 0
        var startsPhase3 = 0
        var endedPhase3 = false
        var active = false

        val phase1Noise = synthesizeRoomNoise(16000 * 3, targetRms = 0.020, dcBias = 800, seed = 11L)
        val phase2Noise = synthesizeRoomNoise(nearSource.size, targetRms = 0.020, dcBias = 800, seed = 100L)
        val phase2Distant = ShortArray(nearSource.size) { i ->
            (phase2Noise[i].toInt() + (nearSource[i] * distantGain).toInt()).coerceIn(-32768, 32767).toShort()
        }
        val phase3Noise = synthesizeRoomNoise(nearSource.size + 16000 * 2, targetRms = 0.020, dcBias = 800, seed = 50000L)
        val phase3NearAndTail = ShortArray(phase3Noise.size) { i ->
            val s = if (i < nearSource.size) (nearSource[i] * nearGain).toInt() else 0
            (phase3Noise[i].toInt() + s).coerceIn(-32768, 32767).toShort()
        }

        var phase = 1
        val monitor = TalkSpeechMonitor(context) { frame, prob, _, _ ->
            val decision = gate.accept(frame, prob, echo = false, outputActive = false, endSilenceMs = 760)
            if (decision.start) {
                active = true
                when (phase) {
                    1 -> startsPhase1++
                    2 -> startsPhase2++
                    3 -> startsPhase3++
                }
            }
            if (decision.end) {
                active = false
                if (phase == 3) endedPhase3 = true
            }
        }
        try {
            phase = 1
            for (at in phase1Noise.indices step 160) {
                val n = minOf(160, phase1Noise.size - at)
                monitor.offer(toBytes(phase1Noise, at, n), 1L)
            }
            phase = 2
            for (at in phase2Distant.indices step 160) {
                val n = minOf(160, phase2Distant.size - at)
                monitor.offer(toBytes(phase2Distant, at, n), 1L)
            }
            assertEquals("Pure room noise must never open a turn", 0, startsPhase1)
            assertEquals("Low-SNR distant background speech must never open a turn", 0, startsPhase2)

            phase = 3
            for (at in phase3NearAndTail.indices step 160) {
                val n = minOf(160, phase3NearAndTail.size - at)
                monitor.offer(toBytes(phase3NearAndTail, at, n), 1L)
            }
            assertTrue("Near speech over room noise must open a turn", startsPhase3 >= 1)
            assertTrue("Near speech turn must close once speech ends despite ongoing noise", endedPhase3 && !active)
        } finally {
            monitor.close()
        }
    }

    @Test
    fun delayedReverbEchoWithDcOffsetIsCancelledWhileSimultaneousNearSpeechBargesIn() {
        val farFile = talkValidationFixture("surreal-scifi.pcm")
        val nearFile = talkValidationFixture("five-thrillers.pcm")
        Assume.assumeTrue("Missing validation fixtures", farFile.isFile && nearFile.isFile)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val far = readPcmShorts("surreal-scifi.pcm")
        val near = readPcmShorts("five-thrillers.pcm")
        val farRms = activeRms(far)
        val nearRms = activeRms(near)
        val farScale = 0.20 / farRms
        val nearScale = 0.22 / nearRms

        val processor = requireNotNull(TalkEchoProcessor.create()) { "WebRTC AEC3 must initialize" }
        val duplex = TalkDuplexGate { 0L }
        val gate = TalkInputTurnGate()

        var falseStartsDuringEcho = 0
        var bargeStartFrame = -1
        var currentFrame = 0
        var firstSpeechFrame = -1

        val monitor = TalkSpeechMonitor(context) { frame, prob, _, _ ->
            val echo = prob >= 0.35f && duplex.isEcho(frame, prob)
            val decision = gate.accept(frame, prob, echo = echo, outputActive = true, endSilenceMs = 760)
            if (decision.start) {
                if (currentFrame < 480) falseStartsDuringEcho++
                else if (bargeStartFrame < 0) bargeStartFrame = currentFrame
            }
        }

        try {
            // 10 ms frames: 0..479 = far-end speaker echo + DC offset + reverb (4.8s), 480..799 = double-talk barge-in (3.2s)
            val noise = synthesizeRoomNoise(800 * 160, targetRms = 0.006, dcBias = 1600, seed = 99L)
            for (frame in 0 until 800) {
                currentFrame = frame
                val at16k = frame * 160
                fun farSample(idx: Int): Double =
                    if (idx < 0 || frame > 750) 0.0 else far[idx % far.size].toDouble() * farScale
                val render = ByteArray(480)
                for (i in 0 until 240) {
                    val p = at16k + i * 2.0 / 3.0
                    val a = p.toInt()
                    val v = (farSample(a) + (farSample(a + 1) - farSample(a)) * (p - a)).toInt().coerceIn(-32768, 32767)
                    render[i * 2] = v.toByte()
                    render[i * 2 + 1] = (v shr 8).toByte()
                }
                processor.render(render, 0, render.size)
                duplex.reference(render, 0, render.size)

                val capture = ShortArray(160) { i ->
                    val n = at16k + i
                    val echoTap = farSample(n - 1920) * 0.55 + farSample(n - 2560) * 0.18
                    val nearSample = if (frame >= 480 && (n - 480 * 160) < near.size) {
                        val s = near[n - 480 * 160] * nearScale
                        if (firstSpeechFrame < 0 && kotlin.math.abs(s) > 32768 * 0.03) firstSpeechFrame = frame
                        s
                    } else 0.0
                    (noise[n] + echoTap + nearSample).toInt().coerceIn(-32768, 32767).toShort()
                }
                val clean = processor.capture(capture, 160, 120, 1L)
                monitor.offer(clean, 1L)
            }
            val bargeMs = if (bargeStartFrame >= 0 && firstSpeechFrame >= 0) (bargeStartFrame - firstSpeechFrame) * 10 else -1
            File(context.getExternalFilesDir(null), "talk-232-noisy-dsp.json").writeText(
                JSONObject()
                    .put("falseStartsDuringEcho", falseStartsDuringEcho)
                    .put("firstSpeechFrame", firstSpeechFrame)
                    .put("bargeStartFrame", bargeStartFrame)
                    .put("bargeLatencyMs", bargeMs)
                    .put("at", SystemClock.elapsedRealtime())
                    .toString(2)
            )
            assertEquals("Delayed speaker echo + DC offset + reverb must never trigger a turn", 0, falseStartsDuringEcho)
            assertTrue("Simultaneous near speech must barge in cleanly (latency=${bargeMs}ms)", bargeStartFrame >= 480 && bargeMs in 0..450)
        } finally {
            monitor.close()
            processor.close()
        }
    }

    @Test
    fun distortedSpeakerEchoWithoutWebRtcAecIsRejectedWhileDoubleTalkBargesIn() {
        val farFile = talkValidationFixture("surreal-scifi.pcm")
        val nearFile = talkValidationFixture("five-thrillers.pcm")
        Assume.assumeTrue("Missing validation fixtures", farFile.isFile && nearFile.isFile)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val far = readPcmShorts("surreal-scifi.pcm")
        val near = readPcmShorts("five-thrillers.pcm")
        val farRms = activeRms(far)
        val nearRms = activeRms(near)
        val farScale = 0.25 / farRms
        val nearScale = 0.26 / nearRms

        val highPass = TalkAudioHighPass()
        val duplex = TalkDuplexGate { 0L }
        val gate = TalkInputTurnGate()

        var falseStartsDuringEcho = 0
        var bargeStartFrame = -1
        var currentFrame = 0
        var firstSpeechFrame = -1
        var currentOutputEnergy = 0.0

        val monitor = TalkSpeechMonitor(context) { frame, prob, _, _ ->
            val echo = prob >= 0.35f && duplex.isEcho(frame, prob)
            val decision = gate.accept(
                frame,
                prob,
                echo = echo,
                outputActive = true,
                endSilenceMs = 760,
                outputEnergy = currentOutputEnergy,
            )
            if (decision.start) {
                if (currentFrame < 480) falseStartsDuringEcho++
                else if (bargeStartFrame < 0) bargeStartFrame = currentFrame
            }
        }

        try {
            // Simulate platform OEM path (no WebRTC AEC3): distorted, high-passed, phase-inverted,
            // soft-clipped 5-tap room echo + DC + hum for 4.8s, followed by simultaneous near speech.
            val noise = synthesizeRoomNoise(800 * 160, targetRms = 0.005, dcBias = 1400, seed = 313L)
            for (frame in 0 until 800) {
                currentFrame = frame
                val at16k = frame * 160
                fun farSample(idx: Int): Double =
                    if (idx < 0 || frame > 750) 0.0 else far[idx % far.size].toDouble() * farScale
                val render = ByteArray(480)
                var renderSq = 0.0
                for (i in 0 until 240) {
                    val p = at16k + i * 2.0 / 3.0
                    val a = p.toInt()
                    val v = (farSample(a) + (farSample(a + 1) - farSample(a)) * (p - a)).toInt().coerceIn(-32768, 32767)
                    renderSq += (v / 32768.0) * (v / 32768.0)
                    render[i * 2] = v.toByte()
                    render[i * 2 + 1] = (v shr 8).toByte()
                }
                currentOutputEnergy = sqrt(renderSq / 240.0)
                duplex.reference(render, 0, render.size)

                val capture = ShortArray(160) { i ->
                    val n = at16k + i
                    val rawEcho =
                        farSample(n - 320) * 0.45 +
                            farSample(n - 640) * 0.25 +
                            farSample(n - 1120) * 0.14 +
                            farSample(n - 1600) * 0.08 +
                            farSample(n - 2080) * 0.05
                    // Nonlinear soft-clipped + phase-inverted speaker coupling at ~0.13x
                    val nonlinearEcho = -(kotlin.math.tanh((rawEcho / 32768.0) * 1.9) * 32768.0) * 0.13
                    val nearSample = if (frame >= 480 && (n - 480 * 160) < near.size) {
                        val s = near[n - 480 * 160] * nearScale
                        if (firstSpeechFrame < 0 && kotlin.math.abs(s) > 32768 * 0.03) firstSpeechFrame = frame
                        s
                    } else 0.0
                    (noise[n] + nonlinearEcho + nearSample).toInt().coerceIn(-32768, 32767).toShort()
                }
                highPass.process(capture, capture.size)
                monitor.offer(toBytes(capture, 0, capture.size), 1L)
            }
            val bargeMs = if (bargeStartFrame >= 0 && firstSpeechFrame >= 0) (bargeStartFrame - firstSpeechFrame) * 10 else -1
            assertEquals("Distorted speaker echo without WebRTC AEC3 must never trigger false barge-in", 0, falseStartsDuringEcho)
            assertTrue("Simultaneous near speech must barge in cleanly (latency=${bargeMs}ms)", bargeStartFrame >= 480 && bargeMs in 0..450)
        } finally {
            monitor.close()
        }
    }
}
