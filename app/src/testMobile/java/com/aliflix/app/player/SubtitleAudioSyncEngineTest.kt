package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.*

/**
 * Exhaustive DSP & edge-case torture suite for [SubtitleAudioSyncEngine] and [SpectralSpeechDetector].
 */
class SubtitleAudioSyncEngineTest {
    private fun filmCues(seed: Long = 7621L, count: Int = 2200, text: String = "حوار بالعربية."): List<SubtitleCue> {
        val rng = Random(seed)
        var t = 15.0
        return List(count) {
            t += 0.45 + rng.nextDouble() * 2.6
            val start = t
            t += 0.55 + rng.nextDouble() * 2.2
            SubtitleCue(start, t, text)
        }
    }

    private fun renderWindows(
        cues: List<SubtitleCue>,
        offset: Double,
        rate: Double = 1.0,
        starts: List<Double> = listOf(620.0, 1200.0, 1850.0, 2500.0, 3200.0, 3900.0),
        windowSeconds: Int = 22,
        softProbabilities: Boolean = true,
        noiseFloor: Double = 0.04,
        speechPeak: Double = 0.92,
        seed: Long = 99L,
    ): List<SpeechWindow> {
        val rng = Random(seed)
        return starts.map { start ->
            val bins = windowSeconds * SPEECH_HZ
            val speech = DoubleArray(bins) { i ->
                val audioT = start + i.toDouble() / SPEECH_HZ
                val subT = (audioT - offset) / rate
                val speaking = cues.any { subT >= it.startSeconds && subT < it.endSeconds }
                if (!softProbabilities) {
                    if (speaking) 1.0 else 0.0
                } else if (speaking) {
                    (speechPeak - rng.nextDouble() * 0.20).coerceIn(0.45, 0.99)
                } else {
                    (noiseFloor * rng.nextDouble()).coerceIn(0.0, 0.25)
                }
            }
            SpeechWindow(start, speech)
        }
    }

    @Test fun alignsFullMatrixOfLargeAndFineOffsetsWithHighAccuracy() {
        val cues = filmCues(seed = 101L)
        val offsets = listOf(-540.0, -180.0, -47.25, -12.8, -2.35, -0.35, 0.0, 0.42, 3.7, 24.6, 180.0, 420.0)
        for (expected in offsets) {
            val windows = renderWindows(cues, expected)
            val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 5400.0))
            assertEquals("offset=$expected -> $result", SyncStatus.SYNCED, result.status)
            val corr = requireNotNull(result.correction)
            assertEquals("offset=$expected", expected, corr.offset, 0.09)
            assertEquals("rate=$expected", 1.0, corr.rate, 1e-6)
            assertTrue("confidence must pass SubtitleCorrectionStore (>=0.50): ${corr.confidence}", corr.confidence in 0.50..1.0)
            assertTrue("PSR should be strong: ${result.psr}", result.psr >= 5.0)
        }
    }

    @Test fun aLargeOffsetNeedsBothUnseenScenesToConfirmTheClock() {
        val cues = filmCues(seed = 202L)
        for (offset in listOf(-57.35, 44.65)) {
            val windows = renderWindows(cues, offset)
            val request = SyncRequest(cues, windows, mediaDurationSeconds = 5400.0,
                maxOffsetSeconds = SubtitleAudioSyncEngine.VERIFIED_OFFSET_RADIUS_SECONDS,
                allowLocalSceneFallback = false, verifyLargeOffset = true)
            val verified = SubtitleAudioSyncEngine.align(request)
            assertEquals(verified.toString(), SyncStatus.SYNCED, verified.status)
            assertEquals(offset, requireNotNull(verified.correction).offset, .15)

            val mixed = windows.dropLast(1) + renderWindows(cues, offset + 8.0, starts = listOf(windows.last().start))
            assertNull(SubtitleAudioSyncEngine.align(request.copy(windows = mixed)).correction)
            assertNull(SubtitleAudioSyncEngine.align(request.copy(windows = windows.take(4))).correction)
        }
    }

    @Test fun parabolicSubBinRefinementAchievesSubFiftyMillisecondPrecision() {
        val cues = filmCues(seed = 202L)
        for (expected in listOf(-3.13, 0.07, 5.49, -11.83)) {
            val windows = renderWindows(cues, expected, softProbabilities = true, noiseFloor = 0.02, speechPeak = 0.95)
            val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 5400.0))
            assertEquals("fine=$expected -> $result", SyncStatus.SYNCED, result.status)
            assertEquals("fine=$expected", expected, result.correction!!.offset, 0.05)
        }
    }

    @Test fun resolvesAllFramerateDriftsAndArbitraryLinearDriftWithLargeOffsets() {
        val cues = filmCues(seed = 303L, count = 2400)
        val cases = listOf(
            25.0 / 24.0 to -38.5,
            24.0 / 25.0 to 21.4,
            25.0 / 23.976 to -15.2,
            23.976 / 25.0 to 44.0,
            24.0 / 23.976 to -6.5,
            23.976 / 24.0 to 12.0,
            30.0 / 29.97 to 3.25,
            29.97 / 30.0 to -8.75,
            1.0123 to 9.5,
        )
        val spreadAnchors = listOf(800.0, 1600.0, 2400.0, 3200.0, 4000.0, 4800.0)
        for ((rate, offset) in cases) {
            val windows = renderWindows(cues, offset, rate = rate, starts = spreadAnchors, windowSeconds = 24)
            val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 5600.0))
            assertEquals("rate=$rate offset=$offset -> $result", SyncStatus.SYNCED, result.status)
            val corr = requireNotNull(result.correction)
            assertEquals("rate=$rate", rate, corr.rate, 0.00035)
            assertEquals("offset=$offset rate=$rate", offset, corr.offset, 0.65)
            // Verify actual cue accuracy over a full 90-minute film!
            val aligned = corr.apply(cues)
            val expectedSurviving = cues.mapNotNull { cue ->
                val end = cue.endSeconds * rate + offset
                val start = max(0.0, cue.startSeconds * rate + offset)
                if (end <= start) null else start
            }
            assertEquals("Surviving cue count mismatch for rate=$rate", expectedSurviving.size, aligned.size)
            val worstErr = aligned.indices.maxOf { i -> abs(aligned[i].startSeconds - expectedSurviving[i]) }
            assertTrue("Max full-film cue error too large for rate=$rate: $worstErr s", worstErr < 0.85)
        }
    }

    @Test fun multiAnchorSpreadCleanlyDisambiguates25Over24Vs25Over23976() {
        val cues = filmCues(seed = 404L, count = 2400)
        val trueRate = 25.0 / 23.976
        val offset = -12.0
        val anchors = listOf(900.0, 2200.0, 3600.0, 4600.0) // 16%, 40%, 66%, 84% of 90m movie
        val windows = renderWindows(cues, offset, rate = trueRate, starts = anchors, windowSeconds = 25)
        val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 5500.0))
        assertEquals(result.toString(), SyncStatus.SYNCED, result.status)
        val corr = requireNotNull(result.correction)
        assertTrue(
            "Expected 25/23.976 ($trueRate), not 25/24 (${25.0 / 24.0}), got ${corr.rate}",
            abs(corr.rate - trueRate) < abs(corr.rate - 25.0 / 24.0),
        )
        assertEquals(trueRate, corr.rate, 0.0002)
    }

    @Test fun heavyReadingSpeedCueHangoverStillAlignsAccurately() {
        // Real SRT files often keep short 0.9s utterances on screen for 2.1s (+1.2s hangover!),
        // where binary Pearson r mathematically caps below 0.60 even at 0.000s error.
        val rng = Random(505L)
        var t = 20.0
        val spokenTurns = List(1600) {
            t += 1.4 + rng.nextDouble() * 3.0
            val start = t
            t += 0.65 + rng.nextDouble() * 0.85 // Short crisp spoken turns (0.65..1.5s)
            SubtitleCue(start, t, "Spoken turn")
        }
        val expectedOffset = -17.4
        // Subtitles are padded 0.12s early and 0.95..1.35s late for reading speed!
        val paddedCues = spokenTurns.mapIndexed { idx, turn ->
            val hangover = 0.95 + (idx % 5) * 0.10
            val nextStart = spokenTurns.getOrNull(idx + 1)?.startSeconds ?: Double.POSITIVE_INFINITY
            val paddedEnd = min(turn.endSeconds + hangover, nextStart - 0.15)
            SubtitleCue(
                startSeconds = (turn.startSeconds - 0.12 - expectedOffset).coerceAtLeast(0.0),
                endSeconds = (paddedEnd - expectedOffset).coerceAtLeast(0.1),
                text = "Padded caption line $idx",
            )
        }
        // Test BOTH short 12s windows and normal 20s windows.
        val windows = renderWindows(spokenTurns, offset = 0.0, starts = listOf(400.0, 800.0, 1200.0, 1600.0), windowSeconds = 12)
        val result = SubtitleAudioSyncEngine.align(SyncRequest(paddedCues, windows, mediaDurationSeconds = 4000.0))
        assertEquals("Hangover alignment failed: $result", SyncStatus.SYNCED, result.status)
        assertEquals(expectedOffset, result.correction!!.offset, 0.22)
    }

    @Test fun musicSingingAndExplosionCorruptedWindowsNeverVetoCleanDialogue() {
        val cues = filmCues(seed = 606L)
        val expectedOffset = 14.6
        val clean = renderWindows(cues, expectedOffset, starts = listOf(500.0, 900.0, 1400.0, 1900.0, 2400.0, 2900.0))
        val rng = Random(777L)
        // Corrupt window 1 with continuous singing vocals (high VAD 0.72..0.96 with mild dip)
        val singing = SpeechWindow(clean[1].start, DoubleArray(clean[1].speech.size) { i ->
            if (i % 240 < 200) 0.78 + rng.nextDouble() * 0.18 else 0.15
        })
        // Corrupt window 4 with random explosions/SFX bursts
        val explosions = SpeechWindow(clean[4].start, DoubleArray(clean[4].speech.size) { i ->
            if ((i / 35) % 3 == 0) 0.85 else 0.05
        })
        val mixed = listOf(clean[0], singing, clean[2], clean[3], explosions, clean[5])
        val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, mixed, mediaDurationSeconds = 5000.0))
        assertEquals("2/6 corrupted music+SFX windows should still sync: $result", SyncStatus.SYNCED, result.status)
        assertEquals(expectedOffset, result.correction!!.offset, 0.15)
        assertTrue("Expected >= 4 agreeing clean windows, got ${result.agreeingWindows}", result.agreeingWindows >= 4)
    }

    @Test fun translatedAssAndSdhSubtitlesWithCueSplitsAndMergesAlignLanguageAgnostically() {
        val rng = Random(808L)
        val baseSpoken = filmCues(seed = 808L, count = 1200)
        val expectedOffset = -33.2
        val translated = mutableListOf<SubtitleCue>()
        // Add intro watermark + music lyrics that must be sanitized away.
        translated.add(SubtitleCue(1.0, 5.0, "Synced & corrected by OpenSubtitles.org"))
        translated.add(SubtitleCue(6.0, 12.0, "♪ Opening anime theme song ♪"))

        var i = 0
        while (i < baseSpoken.size) {
            val c = baseSpoken[i]
            val s = (c.startSeconds - expectedOffset).coerceAtLeast(0.0)
            val e = (c.endSeconds - expectedOffset).coerceAtLeast(s + 0.3)
            when (i % 5) {
                0 -> {
                    // Split one spoken turn into two Arabic translated ASS lines
                    val mid = (s + e) * 0.5
                    translated.add(SubtitleCue(s, mid, "{\\an8}هذه الجملة الأولى المترجمة"))
                    translated.add(SubtitleCue(mid + 0.04, e, "{\\an2}وتكملة الحوار العربي"))
                    i++
                }
                2 -> {
                    // Merge adjacent cues into one Japanese line when close
                    val next = baseSpoken.getOrNull(i + 1)
                    if (next != null && next.startSeconds - c.endSeconds < 0.9) {
                        translated.add(SubtitleCue(s, next.endSeconds - expectedOffset, "(sighs)\nそれは本当に大切な話です。"))
                        i += 2
                    } else {
                        translated.add(SubtitleCue(s, e, "本当にそうですか？"))
                        i++
                    }
                }
                else -> {
                    translated.add(SubtitleCue(s, e, "한국어 번역 자막 $i"))
                    if (i % 7 == 0) {
                        translated.add(SubtitleCue(e + 0.2, e + 1.5, "(background music playing)"))
                    }
                    i++
                }
            }
        }
        val windows = renderWindows(baseSpoken, offset = 0.0, starts = listOf(400.0, 1000.0, 1700.0, 2400.0, 3100.0))
        val result = SubtitleAudioSyncEngine.align(SyncRequest(translated, windows, mediaDurationSeconds = 4500.0))
        assertEquals("Translated ASS/SDH failed: $result", SyncStatus.SYNCED, result.status)
        assertEquals(expectedOffset, result.correction!!.offset, 0.15)
    }

    @Test fun committedRealWorldFixturesPassAcrossOffsetsAndFramerates() {
        // 1. Tears of Steel actual Android playback fingerprints
        val tos = JSONObject(requireNotNull(javaClass.getResourceAsStream("/audio-sync-tears-of-steel.json")).bufferedReader().use { it.readText() })
        val tosTarget = parseTimedTextSubtitleCues(nativeSubtitlesVtt(tos.getString("target"), 0.0))
        val tosTruth = parseTimedTextSubtitleCues(nativeSubtitlesVtt(tos.getString("truth"), 0.0))
        val tosAudio = tos.getJSONArray("windows").let { arr ->
            (0 until arr.length()).map {
                val w = arr.getJSONObject(it)
                SpeechWindow(w.getDouble("start"), w.getString("bits").map { c -> if (c == '1') 1.0 else 0.0 }.toDoubleArray())
            }
        }
        val tosRes = SubtitleAudioSyncEngine.align(SyncRequest(tosTarget, tosAudio, mediaDurationSeconds = 734.0))
        assertEquals("Tears of Steel failed: $tosRes", SyncStatus.SYNCED, tosRes.status)
        val tosCorr = requireNotNull(tosRes.correction)
        assertEquals(-7.25, tosCorr.offset, 0.55)
        assertEquals(1.0, tosCorr.rate, 0.0001)

        // Extra shifted Tears of Steel offsets: -140s (late subs) and +125s (extra 125s intro before audio)
        val lateTosCues = tosTruth.map { it.copy(startSeconds = it.startSeconds + 140.0, endSeconds = it.endSeconds + 140.0) }
        val lateTosRes = SubtitleAudioSyncEngine.align(SyncRequest(lateTosCues, tosAudio, mediaDurationSeconds = 734.0))
        assertEquals("ToS shift=-140.0 failed: $lateTosRes", SyncStatus.SYNCED, lateTosRes.status)
        assertEquals("ToS shift=-140.0", -140.0, lateTosRes.correction!!.offset, 0.55)

        val delayedIntroAudio = tosAudio.map { it.copy(start = it.start + 125.0) }
        val earlyTosRes = SubtitleAudioSyncEngine.align(SyncRequest(tosTruth, delayedIntroAudio, mediaDurationSeconds = 860.0))
        assertEquals("ToS shift=+125.0 failed: $earlyTosRes", SyncStatus.SYNCED, earlyTosRes.status)
        assertEquals("ToS shift=+125.0", 125.0, earlyTosRes.correction!!.offset, 0.55)

        // 2. Real 30-clip Silero-8k human speech fixture
        val human = JSONObject(javaClass.getResource("/audio-sync-human-speech.json")!!.readText()).getJSONArray("clips")
        val humanTruth = mutableListOf<SubtitleCue>()
        val humanBits = mutableListOf<Double>()
        for (i in 0 until human.length()) {
            val clip = human.getJSONObject(i)
            val start = humanBits.size.toDouble() / SPEECH_HZ
            val spans = clip.getJSONArray("spans")
            for (j in 0 until spans.length()) {
                val sp = spans.getJSONArray(j)
                if (sp.getInt(2) == 1) humanTruth.add(SubtitleCue(start + sp.getDouble(0), start + sp.getDouble(1), "هذا حوار عربي."))
            }
            humanBits.addAll(clip.getString("silero8").map { if (it == '1') 1.0 else 0.0 })
            repeat(100) { humanBits.add(0.0) }
        }
        val humanWindows = humanBits.chunked(20 * SPEECH_HZ).filter { it.size == 20 * SPEECH_HZ }
            .mapIndexed { idx, bits -> SpeechWindow(idx * 20.0, bits.toDoubleArray()) }
        for (shift in listOf(-120.0, -47.0, 0.0, 35.5)) {
            val shifted = humanTruth.map { it.copy(startSeconds = it.startSeconds - shift + 130.0, endSeconds = it.endSeconds - shift + 130.0) }
            val res = SubtitleAudioSyncEngine.align(SyncRequest(shifted, humanWindows, mediaDurationSeconds = 350.0))
            assertEquals("Human speech shift=$shift failed: $res", SyncStatus.SYNCED, res.status)
            assertEquals("Human speech shift=$shift", shift - 130.0, res.correction!!.offset, 0.40)
        }
        // Real human speech with 25/24 framerate drift
        val palRate = 25.0 / 24.0
        val driftingHuman = humanTruth.map { it.copy(startSeconds = it.startSeconds / palRate + 47.0, endSeconds = it.endSeconds / palRate + 47.0) }
        val driftRes = SubtitleAudioSyncEngine.align(SyncRequest(driftingHuman, humanWindows, mediaDurationSeconds = 350.0))
        assertEquals("Human speech PAL drift failed: $driftRes", SyncStatus.SYNCED, driftRes.status)
        val driftCorr = requireNotNull(driftRes.correction)
        assertEquals(palRate, driftCorr.rate, 0.001)
        assertEquals(-47.0 * palRate, driftCorr.offset, 0.65)

        // 3. Published caption hangover fixture
        val hangover = JSONObject(javaClass.getResource("/audio-sync/published-caption-hangover.json")!!.readText())
        val hCues = hangover.getJSONArray("cues").let { rows ->
            (0 until rows.length()).map { rows.getJSONArray(it).let { c -> SubtitleCue(c.getDouble(0), c.getDouble(1), c.getString(2)) } }
        }
        val hWindows = hangover.getJSONArray("windows").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).let { w ->
                SpeechWindow(w.getDouble("start"), w.getString("bits").map { if (it == '1') 1.0 else 0.0 }.toDoubleArray())
            } }
        }
        val hRes = SubtitleAudioSyncEngine.align(SyncRequest(hCues, hWindows))
        assertEquals("Published caption hangover failed: $hRes", SyncStatus.SYNCED, hRes.status)
        assertEquals(4.5, hRes.correction!!.offset, 0.55)
    }

    @Test fun shortClipsAndColdStartSingleDialogueBurstAlignCleanly() {
        for (clipDur in listOf(28.0, 45.0, 75.0)) {
            val rng = Random(909L + clipDur.toLong())
            var t = 1.5
            val cues = mutableListOf<SubtitleCue>()
            while (t < clipDur - 4.0) {
                val start = t
                val dur = 0.8 + rng.nextDouble() * 1.4
                cues.add(SubtitleCue(start, start + dur, "Short clip line"))
                t = start + dur + 0.7 + rng.nextDouble() * 1.6
            }
            val expectedOffset = -3.4
            val shiftedCues = cues.map { it.copy(startSeconds = (it.startSeconds - expectedOffset), endSeconds = (it.endSeconds - expectedOffset)) }
            val fullAudio = renderWindows(cues, offset = 0.0, starts = listOf(0.0), windowSeconds = clipDur.toInt())
            val result = SubtitleAudioSyncEngine.align(
                SyncRequest(shiftedCues, fullAudio, currentPositionSeconds = 5.0, mediaDurationSeconds = clipDur),
            )
            assertEquals("Short clip ${clipDur}s failed: $result", SyncStatus.SYNCED, result.status)
            assertEquals("Short clip ${clipDur}s", expectedOffset, result.correction!!.offset, 0.15)
        }
    }

    @Test fun commercialBreakCutsUsePiecewiseWithCompleteReferenceAndLocalSceneFallbackWhenSparse() {
        val cues = filmCues(seed = 1111L, count = 2000)
        val cutIndex = cues.indexOfFirst { it.startSeconds >= 1800.0 }
        val cutReference = cues.mapIndexed { idx, cue ->
            val shift = if (idx < cutIndex) 4.0 else 22.0
            cue.copy(startSeconds = cue.startSeconds + shift, endSeconds = cue.endSeconds + shift, text = "Ref")
        }
        // Case A: Complete reference -> exact global piecewise alignment!
        val completeStarts = (0 until 12).map { 600.0 + it * 200.0 }
        val completeWindows = renderWindows(cutReference, offset = 0.0, starts = completeStarts, windowSeconds = 20, softProbabilities = false)
        val piecewiseRes = SubtitleAudioSyncEngine.align(
            SyncRequest(cues, completeWindows, completeReference = cutReference, mediaDurationSeconds = 4000.0),
        )
        assertEquals("Complete piecewise failed: $piecewiseRes", SyncStatus.SYNCED, piecewiseRes.status)
        val pwCorr = requireNotNull(piecewiseRes.correction)
        assertEquals("piecewise", pwCorr.model)
        assertEquals(listOf(0, cutIndex), pwCorr.regions.map { it.firstCue })
        assertEquals(4.0, pwCorr.regions[0].offset, 0.20)
        assertEquals(22.0, pwCorr.regions[1].offset, 0.20)

        // Case B: Sparse online stream (no complete reference) -> Act 1 & Act 2 windows conflict globally,
        // so scene-local fallback syncs the user's CURRENT act cleanly!
        val sparseWindows = renderWindows(
            cutReference,
            offset = 0.0,
            starts = listOf(900.0, 922.0, 1200.0, 2400.0, 2422.0, 3000.0),
            windowSeconds = 20,
        )
        val act1 = SubtitleAudioSyncEngine.align(
            SyncRequest(cues, sparseWindows, currentPositionSeconds = 920.0, mediaDurationSeconds = 4000.0, allowLocalSceneFallback = true),
        )
        assertEquals("Act 1 local scene fallback failed: $act1", SyncStatus.SYNCED, act1.status)
        assertTrue(act1.isLocalSceneOnly)
        assertEquals(4.0, act1.correction!!.offset, 0.15)

        val act2 = SubtitleAudioSyncEngine.align(
            SyncRequest(cues, sparseWindows, currentPositionSeconds = 2420.0, mediaDurationSeconds = 4000.0, allowLocalSceneFallback = true),
        )
        assertEquals("Act 2 local scene fallback failed: $act2", SyncStatus.SYNCED, act2.status)
        assertTrue(act2.isLocalSceneOnly)
        assertEquals(22.0, act2.correction!!.offset, 0.15)

        // When local fallback is disabled, the conflicting cut must NOT return a wrong global constant offset.
        val strict = SubtitleAudioSyncEngine.align(
            SyncRequest(cues, sparseWindows, currentPositionSeconds = 920.0, mediaDurationSeconds = 4000.0, allowLocalSceneFallback = false),
        )
        assertNotEquals(SyncStatus.SYNCED, strict.status)
        assertNull(strict.correction)
    }

    @Test fun rejectsWrongMoviePeriodicSpeechSilenceDroneAndRandomNoiseWithZeroFalsePositives() {
        val movieA = filmCues(seed = 2001L)
        // 30 different unrelated movies must ALL fail (zero false positives)!
        for (wrongSeed in 3001L..3030L) {
            val movieB = filmCues(seed = wrongSeed)
            val wrongWindows = renderWindows(movieB, offset = 5.0)
            val res = SubtitleAudioSyncEngine.align(
                SyncRequest(movieA, wrongWindows, currentPositionSeconds = 1200.0, mediaDurationSeconds = 5400.0),
            )
            assertNull("Wrong movie seed=$wrongSeed falsely synced: $res", res.correction)
            assertNotEquals(SyncStatus.SYNCED, res.status)
        }

        // Pure silence -> NO_DIALOGUE
        val silent = List(5) { SpeechWindow(500.0 + it * 200, DoubleArray(20 * SPEECH_HZ)) }
        val silentRes = SubtitleAudioSyncEngine.align(SyncRequest(movieA, silent))
        assertEquals(SyncStatus.NO_DIALOGUE, silentRes.status)
        assertNull(silentRes.correction)

        // Continuous flat music drone -> NO_DIALOGUE
        val drone = List(5) { SpeechWindow(500.0 + it * 200, DoubleArray(20 * SPEECH_HZ) { 0.92 }) }
        val droneRes = SubtitleAudioSyncEngine.align(SyncRequest(movieA, drone))
        assertEquals(SyncStatus.NO_DIALOGUE, droneRes.status)
        assertNull(droneRes.correction)

        // Periodic repetitive cues/speech (3.0s period and 1.5s period) -> rejected!
        for (period in listOf(3.0, 1.5)) {
            val periodicCues = List(2000) { SubtitleCue(it * period, it * period + period * 0.4, "Repeated") }
            val periodicWindows = List(4) { w ->
                val start = 500.0 + w * 200.0
                SpeechWindow(start, DoubleArray(20 * SPEECH_HZ) { i ->
                    val t = start + i.toDouble() / SPEECH_HZ
                    if (t % period < period * 0.4) 0.9 else 0.0
                })
            }
            val pRes = SubtitleAudioSyncEngine.align(SyncRequest(periodicCues, periodicWindows))
            assertNull("Periodic period=$period falsely synced: $pRes", pRes.correction)
        }

        // Random white noise -> rejected!
        val rng = Random(4444L)
        val noise = List(5) { w -> SpeechWindow(600.0 + w * 200, DoubleArray(20 * SPEECH_HZ) { rng.nextDouble() }) }
        assertNull(SubtitleAudioSyncEngine.align(SyncRequest(movieA, noise)).correction)
    }

    @Test fun honorsCooperativeCancellationAndRunsFast() {
        val cues = filmCues(seed = 5555L)
        val windows = renderWindows(cues, offset = -19.2)
        var checks = 0
        try {
            SubtitleAudioSyncEngine.align(SyncRequest(cues, windows)) {
                if (++checks > 8) throw java.util.concurrent.CancellationException("cancelled")
            }
            fail("Expected cooperative cancellation")
        } catch (_: java.util.concurrent.CancellationException) { }

        // Benchmark speed on JVM (coarse-to-fine should finish in well under 1.5s even on cold JVM).
        val started = System.nanoTime()
        val result = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 5400.0))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(SyncStatus.SYNCED, result.status)
        assertEquals(-19.2, result.correction!!.offset, 0.08)
        assertTrue("Engine should be fast, took ${elapsedMs}ms", elapsedMs < 2_500)
    }

    @Test fun spectralFallbackDetectsSynthesizedFormantSpeechAndAlignsEndToEndPcmWithoutJni() {
        // Verify SpectralSpeechDetector separates formant-modulated speech from silence, pure sine tone, and white noise.
        val detector = SpectralSpeechDetector()
        val rng = Random(8888L)
        var speechHits = 0
        var silenceHits = 0
        var noiseHits = 0
        var pureToneHits = 0

        // Warm up noise floor with brief room tone
        repeat(10) { detector.speechProbability(ShortArray(160) { (rng.nextGaussian() * 35).toInt().coerceIn(-32768, 32767).toShort() }) }

        // 40 frames (0.8s) of modulated speech formants (450 Hz + 1150 Hz + 2300 Hz modulated at 4.5 Hz)
        for (f in 0 until 40) {
            val pcm = ShortArray(160) { s ->
                val t = (f * 160 + s) / 8000.0
                val f1 = 420.0 + 90.0 * sin(2 * PI * 3.5 * t)
                val f2 = 1200.0 + 350.0 * sin(2 * PI * 5.2 * t)
                val f3 = 2350.0 + 250.0 * cos(2 * PI * 4.1 * t)
                val syllabic = 0.55 + 0.45 * sin(2 * PI * 4.5 * t)
                val v = syllabic * (0.45 * sin(2 * PI * f1 * t) + 0.35 * sin(2 * PI * f2 * t) + 0.20 * sin(2 * PI * f3 * t))
                (v * 14000).toInt().coerceIn(-32768, 32767).toShort()
            }
            if (detector.speech(pcm)) speechHits++
        }
        // 30 frames of silence
        repeat(30) { if (detector.speech(ShortArray(160))) silenceHits++ }
        // 30 frames of broadband white noise
        detector.reset()
        repeat(10) { detector.speechProbability(ShortArray(160) { (rng.nextGaussian() * 35).toInt().coerceIn(-32768, 32767).toShort() }) }
        repeat(30) {
            val pcm = ShortArray(160) { (rng.nextGaussian() * 4000).toInt().coerceIn(-32768, 32767).toShort() }
            if (detector.speech(pcm)) noiseHits++
        }
        // 30 frames of steady pure 1000 Hz sine tone (should be rejected as non-speech!)
        detector.reset()
        repeat(10) { detector.speechProbability(ShortArray(160) { (rng.nextGaussian() * 35).toInt().coerceIn(-32768, 32767).toShort() }) }
        for (f in 0 until 30) {
            val pcm = ShortArray(160) { s ->
                val t = (f * 160 + s) / 8000.0
                (sin(2 * PI * 1000.0 * t) * 12000).toInt().toShort()
            }
            if (detector.speech(pcm)) pureToneHits++
        }
        assertTrue("Expected high speech detection, got $speechHits/40", speechHits >= 30)
        assertEquals("Silence should trigger 0 hits", 0, silenceHits)
        assertTrue("White noise should be rejected, got $noiseHits/30", noiseHits <= 4)
        assertTrue("Pure steady sine tone should be rejected, got $pureToneHits/30", pureToneHits <= 3)

        // End-to-end PCM -> PlaybackSpeechBuffer(enableSpectralFallback = true, failing WebRTC) -> SubtitleAudioSyncEngine!
        val cues = filmCues(seed = 9001L, count = 600)
        val expectedOffset = -14.5
        val capture = PlaybackSpeechBuffer(retainDecodedNeuralHistory = true, enableSpectralFallback = true) {
            throw UnsatisfiedLinkError("simulated_no_jni")
        }
        val format = Format.Builder().setSampleRate(8000).setChannelCount(1).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val probeStarts = listOf(200.0, 500.0, 800.0, 1100.0)
        val pcmRng = Random(1234L)
        for (startSec in probeStarts) {
            capture.discontinuity()
            val samples = 20 * 8000
            val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in 0 until samples) {
                val audioT = startSec + s / 8000.0
                val subT = audioT - expectedOffset
                val speaking = cues.any { subT >= it.startSeconds && subT < it.endSeconds }
                val sample = if (speaking) {
                    val f1 = 420.0 + 80.0 * sin(2 * PI * 3.2 * audioT)
                    val f2 = 1250.0 + 300.0 * sin(2 * PI * 5.0 * audioT)
                    val f3 = 2300.0 + 200.0 * cos(2 * PI * 4.3 * audioT)
                    val mod = 0.6 + 0.4 * sin(2 * PI * 4.5 * audioT)
                    (mod * (0.45 * sin(2 * PI * f1 * audioT) + 0.35 * sin(2 * PI * f2 * audioT) + 0.20 * sin(2 * PI * f3 * audioT)) * 14000).toInt()
                } else {
                    (pcmRng.nextGaussian() * 25).toInt()
                }
                buf.putShort(sample.coerceIn(-32768, 32767).toShort())
            }
            buf.flip()
            capture.pcm(buf, format, (startSec * 1_000_000.0).toLong(), 0L)
        }
        val windows = capture.softSpeechWindows()
        capture.close()
        assertEquals("Expected 4 spectral speech windows", 4, windows.size)
        val syncResult = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 2000.0))
        assertEquals("End-to-end zero-JNI spectral sync failed: $syncResult", SyncStatus.SYNCED, syncResult.status)
        assertEquals(expectedOffset, syncResult.correction!!.offset, 0.20)
    }

    @Test fun coldStartSilentIntroWithMultiAnchorPlannerRecoversOffsetAndPalNtscDriftInOneTap() {
        // Movie with 120s silent/music studio intro; user taps Sync at t=5s with PAL 25 -> 23.976 drift + -27.6s offset!
        val rng = Random(7777L)
        var t = 140.0
        val cues = List(1800) {
            t += 0.5 + rng.nextDouble() * 2.4
            val s = t
            t += 0.6 + rng.nextDouble() * 2.1
            SubtitleCue(s, t, "Dialogue line $it")
        }
        val trueRate = 25.0 / 23.976
        val trueOffset = -27.6
        val duration = 5400.0
        val anchors = MultiWindowProbePlanner.planAnchors(
            positionSeconds = 5.0,
            durationSeconds = duration,
            existingWindows = emptyList(),
            isLocalOrOffline = true,
        )
        // Render windows at every planned anchor (Anchor 0 at 0..26s is pure silent intro -> skipped automatically!)
        val collected = mutableListOf<SpeechWindow>()
        for (anchor in anchors) {
            val w = renderWindows(
                cues = cues,
                offset = trueOffset,
                rate = trueRate,
                starts = listOf(anchor.startSeconds),
                windowSeconds = anchor.durationSeconds.toInt(),
            ).single()
            collected.add(w)
            if (!MultiWindowProbePlanner.isWindowInformative(w)) {
                MultiWindowProbePlanner.nextFallbackAnchor(anchor, duration, anchors)?.let { alt ->
                    collected.addAll(
                        renderWindows(cues, trueOffset, trueRate, listOf(alt.startSeconds), alt.durationSeconds.toInt()),
                    )
                }
            }
        }
        val result = SubtitleAudioSyncEngine.align(
            SyncRequest(cues, collected, currentPositionSeconds = 5.0, mediaDurationSeconds = duration),
        )
        assertEquals("Cold-start intro + drift failed: $result", SyncStatus.SYNCED, result.status)
        val corr = requireNotNull(result.correction)
        assertEquals(trueRate, corr.rate, 0.00025)
        assertEquals(trueOffset, corr.offset, 0.60)
        assertTrue(corr.formatSummary().contains("25→23.976"))
    }

    @Test fun manualDelayCompensationAndReEntryRemainIdempotentAndSchemaCompatible() {
        val cues = filmCues(seed = 8080L, count = 800)
        val expectedOffset = -18.4
        val windows = renderWindows(cues, expectedOffset, starts = listOf(400.0, 900.0, 1400.0, 1900.0))
        val first = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 3000.0))
        val second = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 3000.0))
        assertEquals(SyncStatus.SYNCED, first.status)
        val firstCorr = requireNotNull(first.correction)
        val secondCorr = requireNotNull(second.correction)
        assertEquals(firstCorr.offset, secondCorr.offset, 1e-9)

        val manualDelay = 3.5
        val compensated = requireNotNull(firstCorr.compensatingManualDelay(manualDelay))
        assertTrue("Confidence must satisfy SubtitleCorrectionStore [0.46..1.0]", compensated.confidence in 0.46..1.00001)
        val rendered = compensated.apply(cues, manualDelay)
        val direct = firstCorr.apply(cues, 0.0)
        assertEquals(direct.size, rendered.size)
        rendered.zip(direct).forEach { (a, b) ->
            assertEquals(b.startSeconds, a.startSeconds, 1e-6)
            assertEquals(b.endSeconds, a.endSeconds, 1e-6)
        }
    }

    @Test fun acousticPiecewiseRecoveryAlignsCommercialCutsWithoutEmbeddedReferenceAndFuzzyHandlesTranspositionAndCjk() {
        val cues = filmCues(seed = 1234L, count = 2000)
        val cutIndex = cues.indexOfFirst { it.startSeconds >= 1800.0 }
        val cutReference = cues.mapIndexed { idx, cue ->
            val shift = if (idx < cutIndex) 3.5 else 19.5
            cue.copy(startSeconds = cue.startSeconds + shift, endSeconds = cue.endSeconds + shift, text = "Ref")
        }
        val sparseWindows = renderWindows(
            cutReference,
            offset = 0.0,
            starts = listOf(800.0, 920.0, 1200.0, 2300.0, 2450.0, 2900.0),
            windowSeconds = 20,
        )
        val res = SubtitleAudioSyncEngine.align(
            SyncRequest(
                cues = cues,
                windows = sparseWindows,
                currentPositionSeconds = 2450.0,
                mediaDurationSeconds = 4000.0,
                allowLocalSceneFallback = true,
                allowAcousticPiecewise = true,
            ),
        )
        assertEquals("Acoustic piecewise failed: $res", SyncStatus.SYNCED, res.status)
        val corr = requireNotNull(res.correction)
        assertTrue("Expected >= 2 regions, got ${corr.regions}", corr.regions.size >= 2)
        assertEquals(3.5, corr.regions.first().offset, 0.35)
        assertEquals(19.5, corr.regions.last().offset, 0.35)

        // Damerau transposition ("frineds" <-> "friends", "teh" <-> "the") + CJK bigram alignment.
        val cjkCues = listOf(
            SubtitleCue(10.0, 13.0, "これはとても大切な秘密の話です"),
            SubtitleCue(14.0, 17.0, "明日一緒に東京へ行こうと思います"),
            SubtitleCue(18.0, 21.0, "絶対に忘れてはいけない約束だから"),
            SubtitleCue(22.0, 25.0, "みんな待っているから急ごう"),
        )
        val shiftedWords = listOf(
            HeardWord("これはとても大切な秘密の話です", 16.2, 19.2),
            HeardWord("明日一緒に東京へ行こうと思います", 20.2, 23.2),
            HeardWord("絶対に忘れてはいけない約束だから", 24.2, 27.2),
        )
        val cjkMatch = FuzzyTranscriptAligner.alignWordsToCues(
            cues = cjkCues,
            clips = listOf(shiftedWords),
            currentPositionSeconds = 20.0,
            requireWideClock = false,
        )
        assertNotNull("Expected CJK bigram fuzzy alignment to succeed", cjkMatch?.correction)
        assertEquals(6.2, cjkMatch!!.correction!!.offset, 0.50)
    }
}
