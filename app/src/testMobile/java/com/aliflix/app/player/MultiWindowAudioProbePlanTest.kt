package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MultiWindowAudioProbePlanTest {
    private fun baseRequest(
        url: String = "https://cdn.example.com/movie/master.m3u8",
        mime: String = "application/x-mpegURL",
        offlineId: String = "",
        companionJson: String = "",
        companionOffsetMs: Long = 0L,
    ) = NativePlaybackRequest(
        url = url,
        mimeType = mime,
        referer = if (url.startsWith("http")) "https://provider.example.com/" else "",
        userAgent = "Aliflix",
        cookie = "",
        title = "Sample Movie",
        positionMs = 0L,
        playing = true,
        offlineDownloadId = offlineId,
        companionAudioJson = companionJson,
        companionAudioOffsetMs = companionOffsetMs,
    )

    @Test fun classifiesAllFourMediaSourcesAndResolvesCompanionAudioTarget() {
        assertEquals(
            ProbeSourceKind.LOCAL_URI,
            MultiWindowProbePlanner.classifySource(baseRequest(url = "content://com.android.providers.downloads.documents/document/42", mime = "")),
        )
        assertEquals(
            ProbeSourceKind.LOCAL_URI,
            MultiWindowProbePlanner.classifySource(baseRequest(url = "file:///storage/emulated/0/Movies/film.mkv", mime = "video/x-matroska")),
        )
        assertEquals(
            ProbeSourceKind.OFFLINE_DOWNLOAD,
            MultiWindowProbePlanner.classifySource(baseRequest(offlineId = "movie:218")),
        )
        val donor = baseRequest(url = "https://audio.example.com/de/master.m3u8").copy(sourceAudioLanguage = "de")
        val withCompanion = baseRequest(companionJson = donor.toJson(), companionOffsetMs = 2_080L)
        assertEquals(ProbeSourceKind.COMPANION_AUDIO, MultiWindowProbePlanner.classifySource(withCompanion))
        val (effective, offsetMs) = MultiWindowProbePlanner.effectiveAudioTarget(withCompanion)
        assertEquals(donor.url, effective.url)
        assertEquals(2_080L, offsetMs)

        assertEquals(ProbeSourceKind.ONLINE_STREAM, MultiWindowProbePlanner.classifySource(baseRequest()))
    }

    @Test fun plansDistributedAnchorsForColdStartWarmPlaybackShortClipsAndSilenceSkips() {
        // Cold start at t=5s on a 2-hour movie -> local anchor + spread anchors spanning >= 50% of film
        val cold = MultiWindowProbePlanner.planAnchors(
            positionSeconds = 5.0,
            durationSeconds = 7200.0,
            existingWindows = emptyList(),
            isLocalOrOffline = true,
        )
        assertTrue("Expected >= 4 anchors for cold local movie, got $cold", cold.size >= 4)
        assertEquals(0.0, cold.first().startSeconds, 0.01)
        val span = cold.maxOf { it.startSeconds } - cold.minOf { it.startSeconds }
        assertTrue("Spread anchors should span >= 50% of 2h movie, got $span s", span >= 3600.0)

        // Warm playback already has rich local coverage around playhead -> skips redundant local anchor!
        val rich = DoubleArray(24 * SPEECH_HZ) { i -> if ((i / 60) % 2 == 0) 0.9 else 0.05 }
        val existing = listOf(SpeechWindow(1180.0, rich))
        val warm = MultiWindowProbePlanner.planAnchors(
            positionSeconds = 1200.0,
            durationSeconds = 7200.0,
            existingWindows = existing,
            isLocalOrOffline = false,
        )
        assertTrue("Warm playback should skip already-covered playhead window", warm.none { it.startSeconds in 1170.0..1210.0 })
        assertTrue("Should still schedule distant anchors for FPS verification", warm.size >= 2)

        // Short clip (< 90s) -> single full-clip scan
        val shortPlan = MultiWindowProbePlanner.planAnchors(
            positionSeconds = 10.0,
            durationSeconds = 48.0,
            existingWindows = emptyList(),
            isLocalOrOffline = true,
        )
        assertEquals(1, shortPlan.size)
        assertEquals(0.0, shortPlan.single().startSeconds, 0.01)
        assertEquals(48.0, shortPlan.single().durationSeconds, 0.01)

        // Unknown duration -> sequential forward anchors
        val unknownPlan = MultiWindowProbePlanner.planAnchors(
            positionSeconds = 30.0,
            durationSeconds = Double.NaN,
            existingWindows = emptyList(),
            isLocalOrOffline = false,
        )
        assertTrue(unknownPlan.size >= 3)

        // Silence-skip fallback moves +35s (or -35s near end) without revisiting visited anchors
        val silentIntro = ProbeAnchor(0.0, 24.0)
        val shifted = requireNotNull(MultiWindowProbePlanner.nextFallbackAnchor(silentIntro, 3600.0, listOf(silentIntro)))
        assertEquals(35.0, shifted.startSeconds, 0.01)

        val nearEnd = ProbeAnchor(3570.0, 24.0)
        val backShift = requireNotNull(MultiWindowProbePlanner.nextFallbackAnchor(nearEnd, 3600.0, listOf(nearEnd)))
        assertEquals(3535.0, backShift.startSeconds, 0.01)
    }

    @Test fun resilientAudioTrackMatcherHandlesHlsEnrichmentMultiTrackAndRejectsWrongIdentity() {
        // 1. Manifest format (sr=-1, ch=-1, codecs=null) matches live decoded format!
        val liveDecoded = Format.Builder()
            .setId("0:audio-en")
            .setLanguage("en")
            .setCodecs("mp4a.40.2")
            .setSampleRate(48000)
            .setChannelCount(2)
            .setLabel("English")
            .build()
        val manifestEn = Format.Builder()
            .setId("audio-en")
            .setLanguage("eng")
            .setLabel("English")
            .build()
        val manifestJa = Format.Builder()
            .setId("audio-ja")
            .setLanguage("ja")
            .setLabel("Japanese")
            .build()
        val liveFp = audioSyncFingerprint(liveDecoded)
        assertTrue(sameAudioTrackIdentity(liveFp, audioSyncFingerprint(manifestEn), liveDecoded, manifestEn))
        assertFalse(sameAudioTrackIdentity(liveFp, audioSyncFingerprint(manifestJa), liveDecoded, manifestJa))
        assertEquals(stableAudioTrackKey(liveFp), stableAudioTrackKey(audioSyncFingerprint(manifestEn)))

        // Multi-track selection picks English (idx 0), NOT Japanese (idx 1)
        val picked = MultiWindowProbePlanner.selectMatchingAudioTrack(
            candidates = listOf(0 to manifestEn, 1 to manifestJa),
            expectedFingerprint = liveFp,
            expectedFormat = liveDecoded,
        )
        assertEquals(0, picked)

        // Switching to Japanese selects idx 1
        val pickedJa = MultiWindowProbePlanner.selectMatchingAudioTrack(
            candidates = listOf(0 to manifestEn, 1 to manifestJa),
            expectedFingerprint = audioSyncFingerprint(manifestJa.buildUpon().setSampleRate(48000).setChannelCount(6).build()),
        )
        assertEquals(1, pickedJa)

        // Single-track unlabeled MKV with differing container track IDs still matches
        val mkvLive = Format.Builder().setId("0:1").setLanguage("und").setSampleRate(48000).setChannelCount(6).build()
        val mkvScan = Format.Builder().setId("track0").setLanguage("und").build()
        assertEquals(
            0,
            MultiWindowProbePlanner.selectMatchingAudioTrack(
                candidates = listOf(0 to mkvScan),
                expectedFingerprint = audioSyncFingerprint(mkvLive),
            ),
        )

        // Explicit wrong-identity string MUST be rejected (contract verified by BufferedDialogueDeviceTest!)
        assertNull(
            MultiWindowProbePlanner.selectMatchingAudioTrack(
                candidates = listOf(0 to manifestEn),
                expectedFingerprint = "wrong-audio-identity",
            ),
        )
        // Explicit French fingerprint against English-only stream MUST be rejected!
        val frenchFp = audioSyncFingerprint(Format.Builder().setId("fr").setLanguage("fr").setLabel("French").build())
        assertNull(
            MultiWindowProbePlanner.selectMatchingAudioTrack(
                candidates = listOf(0 to manifestEn),
                expectedFingerprint = frenchFp,
            ),
        )
    }

    @Test fun stableKeyOverrideKeepsLocalVideoCorrectionConsistentAcrossSafUris() {
        val uriA = baseRequest(url = "content://com.android.providers.downloads.documents/document/101", mime = "video/x-matroska")
        val uriB = baseRequest(url = "content://media/external/video/media/9999", mime = "video/x-matroska")
        val keyA = subtitleCorrectionKey(uriA, "local:abc123", "cues-v1", "en", stableKeyOverride = "local:abc123")
        val keyB = subtitleCorrectionKey(uriB, "local:abc123", "cues-v1", "en", stableKeyOverride = "local:abc123")
        assertEquals("Same localMediaId must share correction key across URIs", keyA, keyB)
        assertNotEquals(keyA, subtitleCorrectionKey(uriA, "local:abc123", "cues-v2", "en", stableKeyOverride = "local:abc123"))
        assertNotEquals(keyA, subtitleCorrectionKey(uriA, "local:abc123", "cues-v1", "ja", stableKeyOverride = "local:abc123"))
    }

    @Test fun surroundDownmixPreservesDialogueAcrossMonoStereo21Quad51And71() {
        // 1 ch mono
        assertEquals(0.75, downmixSpeechMono(doubleArrayOf(0.75), 1), 1e-9)
        // 2 ch stereo
        assertEquals(0.50, downmixSpeechMono(doubleArrayOf(0.8, 0.2), 2), 1e-9)
        // 2.1 (3 ch): FL=0.6, FR=0.6, LFE=0.0 -> MUST NOT grab silent LFE on ch2!
        assertEquals(0.60, downmixSpeechMono(doubleArrayOf(0.6, 0.6, 0.0), 3), 1e-9)
        // 4.0 quad (4 ch): FL=0.7, FR=0.5, BL=0.0, BR=0.0 -> MUST NOT grab rear-left on ch2!
        assertEquals(0.60, downmixSpeechMono(doubleArrayOf(0.7, 0.5, 0.0, 0.0), 4), 1e-9)
        // 5.1 (6 ch): center dialogue on ch2 dominates, stereo-panned dialogue still survives!
        assertEquals(0.60, downmixSpeechMono(doubleArrayOf(0.0, 0.0, 1.0, 0.0, 0.0, 0.0), 6), 1e-9)
        assertEquals(0.40, downmixSpeechMono(doubleArrayOf(1.0, 1.0, 0.0, 0.0, 0.0, 0.0), 6), 1e-9)
        // 7.1 (8 ch): same center-dominant + front-stereo blend
        assertEquals(0.80, downmixSpeechMono(doubleArrayOf(0.5, 0.5, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0), 8), 1e-9)
    }

    @Test fun softSpeechWindowsPreserveProbabilitiesBridgeIsolatedDropsAndSeparateSeekGaps() {
        val capture = PlaybackSpeechBuffer(retainDecodedNeuralHistory = true) {
            object : PlaybackSpeechDetector {
                override fun speech(frame: ShortArray) = false
                override fun close() = Unit
            }
        }
        val gen = capture.generation
        val boundary = capture.continuityEpoch()

        // Feed 10 seconds of soft Silero probabilities at 32ms steps, deliberately skipping ONE 32ms
        // inference around t=5.0s (simulating a transient queue drop of 1-2 bins).
        var t = 100.0
        while (t < 110.0) {
            if (kotlin.math.abs(t - 105.0) > 0.025) {
                val p = if (((t - 100.0) % 2.0) < 1.0) 0.82f else 0.14f
                capture.acceptNeural(t, p, gen, boundary)
            }
            t += 0.032
        }
        // Now feed a second run after a real 50-second seek gap!
        t = 160.0
        while (t < 168.0) {
            capture.acceptNeural(t, 0.76f, gen, boundary)
            t += 0.032
        }

        val runs = capture.softSpeechWindows(minRunSeconds = 5.0)
        capture.close()
        assertEquals("Isolated 32ms drop must bridge into 1 run while 50s gap stays 2 runs", 2, runs.size)
        assertEquals(100.0, runs[0].start, 0.05)
        assertTrue("First run should span full ~10s, got ${runs[0].speech.size / 50.0}s", runs[0].speech.size >= 490)
        assertTrue("Soft probabilities should preserve 0.14/0.82 values (not binary 0/1)", runs[0].speech.any { it in 0.10..0.20 } && runs[0].speech.any { it in 0.78..0.86 })
        assertEquals(160.0, runs[1].start, 0.05)
    }

    @Test fun playbackSpeechBuffer21SurroundDoesNotLoseFrontDialogueToSilentLfe() {
        val capture = PlaybackSpeechBuffer {
            object : PlaybackSpeechDetector {
                override fun speech(frame: ShortArray) = frame.any { kotlin.math.abs(it.toInt()) > 500 }
                override fun close() = Unit
            }
        }
        val format21 = Format.Builder().setSampleRate(8000).setChannelCount(3).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val buf = ByteBuffer.allocate(8 * 8000 * 3 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(8 * 8000) {
            // FL=3000, FR=3000, LFE=0 (silent subwoofer on channel 2!)
            buf.putShort(3000).putShort(3000).putShort(0)
        }
        buf.flip()
        capture.pcm(buf, format21, 0L, 0L)
        val runs = capture.softSpeechWindows(minRunSeconds = 5.0)
        capture.close()
        assertEquals(1, runs.size)
        assertTrue("2.1 front dialogue must survive downmix", runs[0].speech.average() > 0.95)
    }
}
