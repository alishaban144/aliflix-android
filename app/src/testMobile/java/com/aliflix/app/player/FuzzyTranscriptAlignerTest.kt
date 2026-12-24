package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import com.aliflix.app.downloads.LocalMediaFilenameParser
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class FuzzyTranscriptAlignerTest {
    @Test
    fun silentOpeningRetryRequiresNewDialogue() {
        val dialogue = SpeechWindow(0.0, DoubleArray(8 * SPEECH_HZ) { if (it < 4 * SPEECH_HZ) 0.9 else 0.0 })
        assertFalse(listOf(dialogue).hasDialogueAfter(4.0))
        val newScene = SpeechWindow(8.0, DoubleArray(6 * SPEECH_HZ) { if (it < SPEECH_HZ) 0.9 else 0.0 })
        assertTrue(listOf(dialogue, newScene).hasDialogueAfter(8.0))
        assertFalse(listOf(newScene).hasDialogueAfter(8.1))
    }


    private fun coralineEnglishCues(rate: Double = 1.0, offsetSeconds: Double = 0.0): List<SubtitleCue> {
        val scenes = listOf(
            148.0 to "Pink Palace Apartments",
            260.0 to "No offense, but I don't chase wildcats around Ashland, Caroline.",
            264.2 to "It is Coraline! And I wasn't chasing wildcats, I found a little door.",
            269.0 to "Mrs. Lovat never lets kids near the old well in the orchard.",
            920.0 to "Bobinsky says the jumping mice in the attic refuse to rehearse tonight.",
            925.0 to "Tell your other mother the garden looks brighter from the drawing room window.",
            930.0 to "Buttons look shiny until you realize the thread stitches your eyelids forever.",
            2580.0 to "Spink and Forcible warned me about the green seeing stone inside that jar.",
            2585.0 to "Every ghost child behind the mirror lost their true name in this corridor.",
            2590.0 to "Count three lost eyes before the beldam locks the tunnel door behind you.",
            4820.0 to "Throw the rusty black key down the bottomless well before sunrise arrives.",
            4825.0 to "Mr. Bobinsky promised the Russian mouse circus performs again on Sunday morning.",
        )
        return scenes.map { (audioT, text) ->
            val subStart = (audioT - offsetSeconds) / rate
            SubtitleCue(subStart, subStart + 3.6, text)
        }
    }

    private fun coralineGermanCues(offsetSeconds: Double = 0.0): List<SubtitleCue> {
        val scenes = listOf(
            260.0 to "Sei nicht beleidigt, aber hinter der kleinen Tapetentür lauert Gefahr, Straße frei.",
            265.0 to "Ich heiße Coraline und die Nachbarn im Rosa Palast verschweigen etwas Großes.",
            920.0 to "Herr Bobinsky trainiert seine Springmäuse oben auf dem kalten Dachboden.",
            926.0 to "Die Knöpfe glänzen verlockend, doch ihre Nadel wartet hinter dem Spiegel.",
            2580.0 to "Fräulein Spink schenkte mir den grünen Lochstein gegen unsichtbare Geisterkinder.",
            4820.0 to "Wirf den schwarzen Schlüssel tief in den alten Obstgartenbrunnen hinunter.",
        )
        return scenes.map { (t, text) -> SubtitleCue(t - offsetSeconds, t - offsetSeconds + 3.8, text) }
    }

    private fun coralineArabicCues(rate: Double = 1.0, offsetSeconds: Double = 0.0): List<SubtitleCue> {
        val scenes = listOf(
            260.0 to "لا تغضبي يا كورالاين لكنني لا أطارد القطط البرية في هذا الضباب الكثيف.",
            265.0 to "اسمي كورالاين وجدت بابا صغيرا خلف ورق الجدران في الصالون القديم.",
            920.0 to "السيد بوبينسكي يدرب الفئران القافزة داخل السيرك في العلية المظلمة.",
            925.5 to "الأم الأخرى تبتسم دائما ولكن أزرارها تخفي فخا خطيرا خلف المرآة.",
            2580.0 to "أعطتني الآنسة سبينك الحجر الأخضر المثقوب للعثور على أرواح الأطفال الضائعة.",
            4820.0 to "ألقينا المفتاح الأسود الصدئ داخل البئر العميقة قبل شروق الشمس.",
        )
        return scenes.map { (audioT, text) ->
            val subStart = (audioT - offsetSeconds) / rate
            SubtitleCue(subStart, subStart + 3.7, text)
        }
    }

    private fun wordsFromLine(startTime: Double, line: String, stepSec: Double = 0.32): List<HeardWord> {
        val rawTokens = line.split(Regex("\\s+")).filter { it.isNotBlank() }
        return rawTokens.mapIndexed { idx, tok ->
            val wStart = startTime + idx * stepSec
            HeardWord(tok, wStart, wStart + stepSec * 0.85)
        }
    }

    @Test
    fun coralineChoirAndSilentIntroIsSkippedByDialogueAwareAnchorPlanner() {
        val sparseCues = coralineEnglishCues()
        // Add dense filler dialogue throughout acts 1..3 while leaving 0..254s sparse/music-only.
        val fullMovieCues = mutableListOf<SubtitleCue>()
        fullMovieCues.addAll(sparseCues.take(1)) // t=148 sign caption only
        var t = 256.0
        while (t <= 5600.0) {
            fullMovieCues.add(SubtitleCue(t, t + 2.8, "Coraline explores another secret corridor inside Pink Palace."))
            t += 6.5
        }
        val anchors = MultiWindowProbePlanner.planDialogueAwareAnchors(
            cues = fullMovieCues,
            positionSeconds = 110.0,
            durationSeconds = 6036.0,
            existingWindows = emptyList(),
            isLocalOrOffline = false,
        )
        assertTrue("Expected at least 3 anchors, got ${anchors.size}", anchors.size >= 3)
        assertTrue(
            "Every anchor should start inside actual dialogue after the 4m15s choir/credits opening: $anchors",
            anchors.count { it.startSeconds >= 245.0 } >= 3,
        )
    }

    @Test
    fun directEnglishAlignmentHandlesWhisperProperNounTyposAndLargeUnboundedOffset() {
        val shiftedCues = coralineEnglishCues(offsetSeconds = 312.5)
        val clip1 = wordsFromLine(
            260.0,
            "No offense but I don't chase wildcats around Ashland Caroline It is Coraline and I found a little door",
        )
        val clip2 = wordsFromLine(
            2580.0,
            "Spink and Forcible warned me about the green seeing stone inside that jar Every ghost child lost their true name",
        )
        val result = FuzzyTranscriptAligner.alignWordsToCues(
            cues = shiftedCues,
            clips = listOf(clip1, clip2),
            currentPositionSeconds = 262.0,
            requireWideClock = true,
        )
        val res = requireNotNull(result) { "Expected alignment across 312.5s offset & Caroline/Coraline typos" }
        assertEquals(SyncStatus.SYNCED, res.status)
        val corr = requireNotNull(res.correction)
        assertEquals(1.0, corr.rate, 0.001)
        assertEquals(312.5, corr.offset, 1.5)
    }

    @Test
    fun germanAlignmentFoldsUmlautsSharpSAndHandlesSplitPhrases() {
        val shiftedDe = coralineGermanCues(offsetSeconds = -9.2)
        val clip1 = wordsFromLine(
            260.0,
            "Sei nicht beleidigt aber hinter der kleinen Tapetentuer lauert Gefahr Strasse frei Ich heisse Coraline",
        )
        val clip2 = wordsFromLine(
            2580.0,
            "Fraeulein Spink schenkte mir den gruenen Lochstein gegen unsichtbare Geisterkinder",
        )
        val result = FuzzyTranscriptAligner.alignWordsToCues(
            cues = shiftedDe,
            clips = listOf(clip1, clip2),
            currentPositionSeconds = 262.0,
            requireWideClock = true,
        )
        assertNotNull("Expected German umlaut/ss alignment to succeed", result)
        assertEquals(SyncStatus.SYNCED, result!!.status)
        assertEquals(-9.2, result.correction!!.offset, 1.5)
    }

    @Test
    fun arabicAlignmentHandlesDiacriticsAlefNormalizationAndClitics() {
        val shiftedAr = coralineArabicCues(offsetSeconds = 14.7)
        val clip1 = wordsFromLine(
            260.0,
            "لا تغضبي يا كورالاين لكنني لا اطارد القطط البرية في الضباب اسمي كورالاين وجدت بابا صغيرا خلف الجدران",
        )
        val clip2 = wordsFromLine(
            4820.0,
            "ألقينا المفتاح الأسود الصدئ داخل البئر العميقة قبل شروق الشمس",
        )
        val result = FuzzyTranscriptAligner.alignWordsToCues(
            cues = shiftedAr,
            clips = listOf(clip1, clip2),
            currentPositionSeconds = 265.0,
            requireWideClock = true,
        )
        assertNotNull("Expected Arabic normalized alignment to succeed", result)
        assertEquals(SyncStatus.SYNCED, result!!.status)
        assertEquals(14.7, result.correction!!.offset, 1.6)
    }

    @Test
    fun pal25FpsSubtitleDriftRecoveredByMultiClipWhisperAndCrossLingualReferenceBridge() {
        val palRate = 23.976 / 25.0 // 0.95904
        val audioOffset = 8.4
        val palEnglishCues = coralineEnglishCues(rate = palRate, offsetSeconds = audioOffset)
        val clips = listOf(
            wordsFromLine(260.0, "No offense but I don't chase wildcats around Ashland Coraline and I found a little door"),
            wordsFromLine(920.0, "Bobinsky says the jumping mice in the attic refuse to rehearse tonight in the garden"),
            wordsFromLine(2580.0, "Spink and Forcible warned me about the green seeing stone inside that jar ghost child"),
            wordsFromLine(4820.0, "Throw the rusty black key down the bottomless well before sunrise arrives Bobinsky promised"),
        )
        val wideEn = FuzzyTranscriptAligner.alignWordsToCues(
            cues = palEnglishCues,
            clips = clips,
            currentPositionSeconds = 925.0,
            requireWideClock = true,
        )
        val wide = requireNotNull(wideEn) { "Expected wide multi-clip 25fps PAL drift detection" }
        val wideCorr = requireNotNull(wide.correction)
        assertEquals(palRate, wideCorr.rate, 0.0012)
        // Verify prediction accuracy at end of movie (4825.0s cue) is within ~1.5 seconds (without drift fix error would exceed 200 seconds!)
        val testCueAt4825 = palEnglishCues.last().startSeconds
        val predictedAudio = testCueAt4825 * wideCorr.rate + wideCorr.offset
        assertTrue("Expected <1.5s error at end of movie, got ${abs(predictedAudio - 4825.0)}", abs(predictedAudio - 4825.0) < 1.5)

        // Now verify cross-lingual Engine W2: realistic non-periodic Arabic 25fps target aligned via Verified English reference.
        val audioTimes = mutableListOf<Double>()
        var cursor = 250.0
        repeat(220) { idx ->
            audioTimes.add(cursor)
            cursor += when {
                idx % 9 == 0 -> 26.0
                idx % 4 == 0 -> 11.5
                idx % 2 == 0 -> 4.3
                else -> 6.1
            }
        }
        val denseEnRef = audioTimes.mapIndexed { idx, t ->
            val dur = when {
                idx % 5 == 0 -> 3.6
                idx % 3 == 0 -> 1.8
                else -> 2.5
            }
            SubtitleCue(t - audioOffset, t - audioOffset + dur, "English verified line $idx in Coraline")
        }
        val denseAr25fpsTarget = audioTimes.mapIndexed { idx, tAudio ->
            val dur = when {
                idx % 5 == 0 -> 3.6 / palRate
                idx % 3 == 0 -> 1.8 / palRate
                else -> 2.5 / palRate
            }
            val subStart = (tAudio - 15.0) / palRate
            SubtitleCue(subStart, subStart + dur, "ترجمة عربية رقم $idx في فيلم كورالاين")
        }
        val bridged = FuzzyTranscriptAligner.alignSubtitleToReference(
            targetCues = denseAr25fpsTarget,
            referenceCues = denseEnRef,
            refToAudio = AudioSubtitleCorrection(offset = audioOffset, rate = 1.0, confidence = 0.92),
        )
        val br = requireNotNull(bridged) { "Expected cross-lingual 25fps Arabic-to-English reference bridge to succeed" }
        val brCorr = requireNotNull(br.correction)
        assertEquals(palRate, brCorr.rate, 0.002)
        val arTestCue = denseAr25fpsTarget.last().startSeconds
        val expectedLastAudio = denseAr25fpsTarget.last().startSeconds * palRate + 15.0
        val bridgedLastAudio = arTestCue * brCorr.rate + brCorr.offset
        assertTrue(
            "Cross-lingual 25fps bridge drifted at movie end: expected=$expectedLastAudio actual=$bridgedLastAudio",
            abs(bridgedLastAudio - expectedLastAudio) < 2.0,
        )
    }

    @Test
    fun cachedCleanCandidateRecoversEvenWhenCatalogueAndHigherRankedDownloadStall() = runBlocking {
        // Broken 19-cue German forced track (only signs, fails global sync)
        val brokenForcedCues = (1..12).map { i ->
            SubtitleCue(i * 400.0, i * 400.0 + 1.5, "Schild $i")
        }
        val cleanFullDe = coralineGermanCues(offsetSeconds = -12.3) + (0..40).map { idx ->
            val t = 1200.0 + idx * 75.0
            SubtitleCue(t + 12.3, t + 15.3, "Zusätzlicher deutscher Dialog Satz $idx im Palast")
        }
        val wrongCutDe = (0..45).map { idx ->
            val t = 1200.0 + idx * 75.0
            SubtitleCue(t, t + 2.5, "Völlig anderer Film mit fremdem Text Nummer $idx")
        }
        val forcedTrack = SubtitleTrack("t-forced", "de", "German", "Coraline.2009.FORCED.srt", "coraline.forced.srt", false, "srt", null, "tok-forced")
        val wrongTrack = SubtitleTrack("t-wrong", "de", "German", "Coraline.WrongCut", "coraline.wrong.srt", false, "srt", null, "tok-wrong")
        val cleanTrack = SubtitleTrack("t-clean", "de", "German", "Coraline.2009.1080p.BluRay.DE", "coraline.de.srt", false, "srt", null, "tok-clean")

        val selection = PlaybackSelection(Media(14836, MediaType.MOVIE, "Coraline", year = "2009"))
        val resolution = SubtitleCandidateSyncResolver.resolveWithCandidateSwitching(
            activeCues = brokenForcedCues,
            activeTrackToken = forcedTrack.downloadToken,
            captionLanguage = "de",
            spokenLanguage = "de",
            mediaDurationSeconds = 6036.0,
            selection = selection,
            whisperClips = listOf(
                wordsFromLine(260.0, "Sei nicht beleidigt aber hinter der kleinen Tapetentür lauert Gefahr Straße frei Coraline"),
                wordsFromLine(2580.0, "Fräulein Spink schenkte mir den grünen Lochstein gegen unsichtbare Geisterkinder"),
            ),
            whisperWindows = emptyList(),
            acousticWindows = emptyList(),
            verifiedRefs = emptyList(),
            existingReferences = emptyList(),
            positionSeconds = 265.0,
            knownCandidates = listOf(forcedTrack, wrongTrack, cleanTrack),
            candidateBudgetMs = { 2_000L },
            fetchSameLanguageCandidates = { awaitCancellation() },
            downloadTrack = { candidate ->
                when (candidate.downloadToken) {
                    "tok-wrong" -> { delay(3_000); wrongCutDe }
                    "tok-clean" -> cleanFullDe
                    else -> brokenForcedCues
                }
            },
        )
        assertNotNull("Expected candidate resolver to rescue forced/broken active subtitle", resolution)
        assertEquals(cleanTrack.id, resolution!!.switchedTrack?.id)
        assertEquals(-12.3, resolution.result.correction!!.offset, 1.5)
    }

    @Test
    fun emptyPlayerUsesVerifiedProviderCaptionWhenCatalogueAndOtherFilesFail() = runBlocking {
        fun track(token: String, language: String = "de") =
            SubtitleTrack(token, language, "", "", "$token.srt", false, "srt", null, token)

        val missing = track("missing")
        val mislabeled = track("mislabeled")
        val english = track("english", "en")
        val verified = track("verified")
        val germanCues = coralineGermanCues(offsetSeconds = 12.3) + (0..40).map { index ->
            val start = 1200.0 + index * 75.0
            SubtitleCue(start, start + 3.0, "Zusätzlicher deutscher Dialog im Palast")
        }
        val resolution = SubtitleCandidateSyncResolver.resolveWithCandidateSwitching(
            activeCues = emptyList(),
            activeTrackToken = null,
            captionLanguage = "de",
            spokenLanguage = "de",
            mediaDurationSeconds = 6036.0,
            selection = PlaybackSelection(Media(14836, MediaType.MOVIE, "Coraline", year = "2009")),
            whisperClips = listOf(
                wordsFromLine(260.0, "Sei nicht beleidigt aber hinter der kleinen Tapetentür lauert Gefahr Straße frei Coraline"),
                wordsFromLine(2580.0, "Fräulein Spink schenkte mir den grünen Lochstein gegen unsichtbare Geisterkinder"),
            ),
            whisperWindows = emptyList(),
            acousticWindows = emptyList(),
            verifiedRefs = emptyList(),
            existingReferences = emptyList(),
            positionSeconds = 265.0,
            knownCandidates = listOf(missing, mislabeled, english),
            fetchSameLanguageCandidates = { awaitCancellation() },
            fetchProviderCandidates = { listOf(missing, verified) },
            downloadTrack = { candidate ->
                when (candidate) {
                    missing -> error("HTTP 404")
                    mislabeled -> coralineEnglishCues()
                    english -> throw AssertionError("Wrong-language listing was downloaded")
                    else -> germanCues
                }
            },
        )
        assertEquals(verified, resolution?.switchedTrack)
        assertEquals(germanCues, resolution?.switchedCues)
        assertEquals(12.3, requireNotNull(resolution?.result?.correction).offset, 1.5)
    }

    @Test
    fun wrongMovieAndCommonFillerTranscriptsHaveZeroFalsePositives() {
        val coralineEn = coralineEnglishCues()
        val coralineDe = coralineGermanCues()
        val coralineAr = coralineArabicCues()

        val wrongEnClips = listOf(
            wordsFromLine(260.0, "What are you doing here I don't think we have time to wait in this station anymore"),
            wordsFromLine(920.0, "Look at the screen and tell me why the reactor containment field is collapsing right now"),
        )
        val wrongDeClips = listOf(
            wordsFromLine(260.0, "Was machst du eigentlich hier wir müssen sofort zum Bahnhof laufen"),
            wordsFromLine(920.0, "Hast du gehört was der Kommissar gestern im Büro gesagt hat"),
        )
        val wrongArClips = listOf(
            wordsFromLine(260.0, "ماذا تفعل هنا علينا أن نذهب إلى المحطة قبل أن يتأخر الوقت"),
            wordsFromLine(920.0, "هل سمعت ما قاله المدير في الاجتماع الصباحي اليوم"),
        )

        assertNull("Wrong English film must return null (single)", FuzzyTranscriptAligner.alignWordsToCues(coralineEn, wrongEnClips.take(1), 262.0, requireWideClock = false))
        assertNull("Wrong English film must return null (wide)", FuzzyTranscriptAligner.alignWordsToCues(coralineEn, wrongEnClips, 262.0, requireWideClock = true))
        assertNull("Wrong German film must return null", FuzzyTranscriptAligner.alignWordsToCues(coralineDe, wrongDeClips, 262.0, requireWideClock = false))
        assertNull("Wrong Arabic film must return null", FuzzyTranscriptAligner.alignWordsToCues(coralineAr, wrongArClips, 262.0, requireWideClock = false))
    }

    @Test
    fun playbackSpeechBufferHandlesHlsCodecPtsJitterAndEmits16kHzAudioWhileRespectingMinFrames() {
        val capture = PlaybackSpeechBuffer {
            object : PlaybackSpeechDetector {
                override fun speech(frame: ShortArray) = frame.any { abs(it.toInt()) > 200 }
                override fun close() = Unit
            }
        }
        // 48kHz stereo feed with +/- 12ms HLS packet jitter across 14 seconds
        val format48k = Format.Builder().setSampleRate(48000).setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val jitterMs = longArrayOf(0, 8, -7, 11, -10, 6, 0, -9, 12, -5, 4, 0, -6, 9)
        for (sec in 0 until 14) {
            val packet = ByteBuffer.allocate(48_000 * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(48_000) {
                val sample = 1100.toShort()
                packet.putShort(sample).putShort(sample)
            }
            packet.flip()
            val ptsUs = (200L + sec) * 1_000_000L + jitterMs[sec] * 1_000L
            capture.pcm(packet, format48k, ptsUs, 0)
        }
        val resilientClip = capture.playedDialoguePcm(213.8, minFrames = 200)
        assertNotNull("Expected 16kHz PCM capture to tolerate realistic HLS codec PTS jitter", resilientClip)
        assertTrue(resilientClip!!.frames.size >= 400)

        // Default strict 8-second contract remains untouched when only 5 seconds exist
        val shortCapture = PlaybackSpeechBuffer {
            object : PlaybackSpeechDetector {
                override fun speech(frame: ShortArray) = true
                override fun close() = Unit
            }
        }
        val fmt16k = Format.Builder().setSampleRate(16000).setChannelCount(1).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        val fiveSec = ByteBuffer.allocate(5 * 16_000 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(5 * 16_000) { fiveSec.putShort(900) }
        fiveSec.flip()
        shortCapture.pcm(fiveSec, fmt16k, 100_000_000L, 0)
        assertNull("Default minFrames=400 must still reject 5s buffers", shortCapture.playedDialoguePcm(105.0))
        assertNotNull("Lower layer-2 threshold minFrames=200 recovers 5s buffers", shortCapture.playedDialoguePcm(105.0, minFrames = 200))
    }

    @Test
    fun localSubtitleQueryParsingExtractsTitleAndEpisodeForLocalOnlineSearch() {
        val tv = LocalMediaFilenameParser.parse("Dark S01E02")
        assertEquals("Dark", tv.cleanTitle)
        assertEquals(MediaType.TV, tv.mediaType)
        assertEquals(1, tv.seasonNumber)
        assertEquals(2, tv.episodeNumber)

        val movie = LocalMediaFilenameParser.parse("Coraline.2009.1080p.BluRay.x264.mkv")
        assertEquals("Coraline", movie.cleanTitle)
        assertEquals(MediaType.MOVIE, movie.mediaType)
        assertEquals("2009", movie.year)
    }

    @Test
    fun dubbedAcousticVerifiedReferenceBridgesEnglishHiSubtitleWithoutFalsePositive() = runBlocking {
        // Dubbed German audio cadence (distinct phrase pattern every cue so ref cues align acoustically cleanly)
        val audioLines = listOf(
            260.0 to 2.1, 263.4 to 1.4, 266.8 to 2.7, 271.2 to 1.2, 274.8 to 3.1,
            280.1 to 1.8, 283.6 to 2.4, 288.0 to 1.5, 291.7 to 2.9, 296.4 to 1.6,
            920.0 to 2.3, 924.0 to 1.5, 927.2 to 3.2, 932.1 to 1.3, 935.5 to 2.6,
            940.0 to 1.7, 943.4 to 2.5, 948.0 to 1.4, 951.2 to 2.8, 956.0 to 1.9,
            2580.0 to 2.6, 2584.2 to 1.3, 2587.1 to 2.9, 2591.8 to 1.7, 2595.4 to 2.2,
            2600.0 to 1.4, 2603.2 to 3.0, 2608.0 to 1.8, 2611.6 to 2.4, 2616.0 to 1.5,
        )
        // Paraphrased German fan-sub shifted +1.25s relative to dubbed audio (audio = sub + 1.25)
        val deRef = audioLines.mapIndexed { idx, (audioStart, dur) ->
            val subStart = audioStart - 1.25
            SubtitleCue(subStart, subStart + dur, "Deutsche Uebersetzung Zeile Nummer $idx im Haus")
        }
        // Paraphrased Whisper German words from dub (lexically disjoint from deRef!)
        val paraphrasedDubWords = listOf(
            wordsFromLine(260.0, "Glaubst du wirklich dass das kleine Mädchen das Tor öffnen wird"),
            wordsFromLine(920.0, "Die Katzen im Garten verschwinden immer vor Mitternacht im Nebel"),
        )
        assertNull(
            "Lexically paraphrased dub words must not match deRef lexically",
            FuzzyTranscriptAligner.alignWordsToCues(deRef, paraphrasedDubWords, 265.0),
        )

        // Build clean speech windows around all 3 scenes on the dubbed audio timeline
        val acousticWindows = listOf(256.0, 916.0, 2576.0).map { winStart ->
            val bins = 46 * SPEECH_HZ
            val arr = DoubleArray(bins)
            for ((aStart, dur) in audioLines) {
                if (aStart + dur <= winStart || aStart >= winStart + 46.0) continue
                val f = ((aStart - winStart) * SPEECH_HZ).toInt().coerceIn(0, bins)
                val t = ((aStart + dur - winStart) * SPEECH_HZ).toInt().coerceIn(0, bins)
                for (b in f until t) arr[b] = 1.0
            }
            SpeechWindow(winStart, arr)
        }
        val refSync = SubtitleAudioSyncEngine.align(
            SyncRequest(
                cues = deRef,
                windows = acousticWindows,
                currentPositionSeconds = 265.0,
                mediaDurationSeconds = 5200.0,
                allowLocalSceneFallback = false,
                requireWideSpan = false,
            ),
        )
        assertEquals(SyncStatus.SYNCED, refSync.status)
        assertNotNull(refSync.correction)
        val refCorr = refSync.correction!!
        assertEquals(1.25, refCorr.offset, 0.25)

        // English HI target shifted +2.65s relative to dubbed audio (has HI cues filtered by cleaner)
        val enHiTarget = buildList {
            add(SubtitleCue(12.0, 16.0, "[EERIE CHOIR SINGING]"))
            audioLines.forEachIndexed { idx, (audioStart, dur) ->
                val subStart = audioStart - 2.65
                if (idx % 6 == 0) add(SubtitleCue(subStart - 1.2, subStart - 0.3, "(door creaks softly)"))
                add(SubtitleCue(subStart, subStart + dur, "English translated dialogue cue number $idx"))
            }
            add(SubtitleCue(4200.0, 4204.0, "♪ eerie music playing ♪"))
        }

        val bridged = SubtitleCandidateSyncResolver.evaluateCues(
            cues = enHiTarget,
            sameLanguageAsSpoken = false,
            whisperClips = paraphrasedDubWords,
            whisperWindows = emptyList(),
            acousticWindows = acousticWindows,
            verifiedRefs = listOf(SubtitleCandidateSyncResolver.VerifiedSpokenReference(deRef, refCorr)),
            existingReferences = emptyList(),
            positionSeconds = 265.0,
            mediaDurationSeconds = 5200.0,
            allowLocalScene = false,
        )
        assertNotNull("Expected acoustic verified German ref to bridge English HI subtitle", bridged)
        assertEquals(SyncStatus.SYNCED, bridged!!.status)
        assertEquals(2.65, bridged.correction!!.offset, 0.45)

        // Unrelated film with completely different dialogue timings must NOT bridge cleanly
        val unrelatedTarget = (0..35).map { idx ->
            val t = 150.0 + idx * 120.0
            SubtitleCue(t, t + 1.9, "Unrelated thriller dialogue line $idx")
        }
        val falseHit = SubtitleCandidateSyncResolver.evaluateCues(
            cues = unrelatedTarget,
            sameLanguageAsSpoken = false,
            whisperClips = paraphrasedDubWords,
            whisperWindows = emptyList(),
            acousticWindows = acousticWindows,
            verifiedRefs = listOf(SubtitleCandidateSyncResolver.VerifiedSpokenReference(deRef, refCorr)),
            existingReferences = emptyList(),
            positionSeconds = 265.0,
            mediaDurationSeconds = 5200.0,
            allowLocalScene = false,
        )
        assertNull("Unrelated movie timing must be rejected by bridged reference verification", falseHit)
    }
}
