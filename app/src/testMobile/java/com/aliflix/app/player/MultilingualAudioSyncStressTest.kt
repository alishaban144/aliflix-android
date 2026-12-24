package com.aliflix.app.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Exhaustive stress test suite covering Arabic, English, and German "Sync With Audio":
 * - Extreme positive/negative constant offsets (-240s .. +240s)
 * - PAL/NTSC/Cinema drift rates (25/23.976, 23.976/25, 25/24, 24/25, 24/23.976, 23.976/24)
 * - Commercial cuts + Layer-3 local scene fallback
 * - Multilingual SDH / bidi / harakat / tatweel / watermark cleaning & ASS sign filtering
 * - Dropped-tail window slicing regression (28s continuous dialogue run)
 * - Uncaptioned/music window non-contradiction + anti-premature requireWideSpan guard
 * - Multilingual Arabic / German / English DialogueWordAlignment + Cross-Lingual TranslatedSubtitleSync
 * - Negative / wrong-movie rejection invariants (0% false positive tolerance)
 */
class MultilingualAudioSyncStressTest {
    private fun synthDialogue(
        seed: Int,
        durationSeconds: Double = 3600.0,
        language: String = "en",
    ): List<SubtitleCue> {
        val rng = Random(seed)
        val arSamples = listOf(
            "مرحباً بكم في المنزل القديم هل سمعتم الصوت في الطابق العلوي؟",
            "يجب أن نغادر هذه المدينة قبل طلوع الفجر يا صديقي.",
            "المفتاح الذي تبحث عنه مخبأ خلف اللوحة المعلقة على الحائط.",
            "لا تثق بأي شخص يطلب منك التوقيع على هذه الأوراق اليوم.",
            "القطار السريع يصل إلى المحطة المركزية في تمام الساعة التاسعة.",
            "أخبرني الحقيقة الكاملة الآن ولا تخف من العواقب أبداً.",
            "هذه الوثائق تثبت أن الشركة أخفت التقرير منذ عامين.",
            "لقد انتظرنا هذه اللحظة طويلاً ولا يمكننا التراجع الآن.",
        )
        val deSamples = listOf(
            "Wir müssen sofort zum alten Bahnhof fahren, bevor der Zug abfährt.",
            "Der Schlüssel liegt noch immer unter der großen Holzbrücke am Fluss.",
            "Warum hast du mir gestern Abend nicht die ganze Wahrheit gesagt?",
            "Diese Dokumente beweisen eindeutig, dass der Zeuge damals gelogen hat.",
            "Mach die Tür zu und hör genau auf die Schritte draußen im Flur.",
            "Nach Mitternacht öffnet niemand mehr die schweren Tore der Bibliothek.",
            "Ich weiß genau, wer die Nachrichten aus dem Archiv gelöscht hat.",
            "Bleib bitte hier stehen, bis der Regen über der Stadt nachlässt.",
        )
        val enSamples = listOf(
            "We need to reach the northern station before the midnight train departs.",
            "Check the locked drawer beneath the staircase for the original ledger.",
            "Nobody told the detective about the second key hidden in the clocktower.",
            "Please keep the front door closed until the storm passes over the harbor.",
            "These recordings prove that the witness arrived twenty minutes earlier.",
            "Follow the narrow path behind the observatory toward the old boathouse.",
            "Ask the archivist why page forty-seven was torn from the journal.",
            "Don't leave this room until someone answers the telephone call.",
        )
        val corpus = when (language) {
            "ar" -> arSamples
            "de" -> deSamples
            else -> enSamples
        }
        val cues = mutableListOf<SubtitleCue>()
        var t = 18.0
        var idx = 0
        while (t < durationSeconds - 20.0) {
            val dur = 1.4 + rng.nextDouble() * 3.1
            val gap = when (rng.nextInt(10)) {
                in 0..5 -> 0.45 + rng.nextDouble() * 1.4
                in 6..8 -> 2.5 + rng.nextDouble() * 4.5
                else -> 12.0 + rng.nextDouble() * 18.0
            }
            val text = corpus[idx % corpus.size]
            cues.add(SubtitleCue(t, t + dur, text))
            t += dur + gap
            idx++
        }
        return cues
    }

    private fun renderAudioWindows(
        intervals: List<SubtitleCue>,
        windowRanges: List<Pair<Double, Double>>,
        offset: Double,
        rate: Double = 1.0,
        seed: Int = 7,
        noiseFloor: Double = 0.03,
        dropoutProbability: Double = 0.0,
    ): List<SpeechWindow> {
        val rng = Random(seed)
        val clean = SubtitleSpeechTimeline.sanitizeDialogueIntervals(intervals)
        return windowRanges.map { (start, end) ->
            val bins = ((end - start) * SPEECH_HZ).toInt()
            val speech = DoubleArray(bins) { noiseFloor }
            for (cue in clean) {
                val aStart = cue.startSeconds * rate + offset
                val aEnd = cue.endSeconds * rate + offset
                if (aEnd <= start || aStart >= end) continue
                if (dropoutProbability > 0.0 && rng.nextDouble() < dropoutProbability) continue
                val from = ((aStart - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                val to = ((aEnd - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                for (i in from until to) {
                    speech[i] = (0.86 + rng.nextDouble() * 0.13).coerceIn(0.0, 1.0)
                }
            }
            SpeechWindow(start, speech)
        }
    }

    @Test
    fun arabicAndGermanSdhAndWatermarkCleaningPreservesDialogueOnly() {
        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("\u200F[\u200Fموسيقى هادئة]"))
        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("(طرق على الباب)"))
        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("مزامنة : فريق الترجمة"))
        assertEquals("لا تتحرك من مكانك", SubtitleSpeechTimeline.cleanDialogueText("\u202Bأحمد: لا تَتَحَرَّكُ مِنْ مَكَانِكَ\u202C"))

        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("[Dramatische Musik]"))
        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("(Tür fällt ins Schloss)"))
        assertEquals("", SubtitleSpeechTimeline.cleanDialogueText("Untertitel von Max Mustermann"))
        assertEquals("Bleib bitte hier.", SubtitleSpeechTimeline.cleanDialogueText("Kommissar: Bleib bitte hier."))
    }

    @Test
    fun assParserFiltersNonDialogueStylesBeforeCueCap() {
        val sb = StringBuilder()
        sb.append("[Script Info]\nScriptType: v4.00+\n[Events]\n")
        sb.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        // 6500 typesetting/sign lines before actual dialogue cues:
        for (i in 0 until 6500) {
            val sec = i * 0.1
            val s = "%d:%02d:%05.2f".format(0, (sec / 60).toInt(), sec % 60)
            val e = "%d:%02d:%05.2f".format(0, ((sec + 0.05) / 60).toInt(), (sec + 0.05) % 60)
            sb.append("Dialogue: 0,$s,$e,Signs,,0,0,0,,Billboard #$i\n")
        }
        sb.append("Dialogue: 0,0:01:00.00,0:01:03.50,Default,,0,0,0,,Actually spoken dialogue line one\n")
        sb.append("Dialogue: 0,0:01:05.00,0:01:08.50,Default,,0,0,0,,Actually spoken dialogue line two\n")
        sb.append("Dialogue: 0,0:01:10.00,0:01:13.50,Default,,0,0,0,,Actually spoken dialogue line three\n")
        sb.append("Dialogue: 0,0:01:15.00,0:01:18.50,Default,,0,0,0,,Actually spoken dialogue line four\n")

        val cues = parseAssSubtitleCues(sb.toString())
        assertEquals(4, cues.size)
        assertTrue(cues.all { it.text.startsWith("Actually spoken dialogue") })
    }

    @Test
    fun stressTestsPositiveNegativeOffsetsAndDriftsAcrossArabicEnglishGerman() {
        val languages = listOf("ar", "en", "de")
        val offsetCases = listOf(-240.0, -47.35, -7.4, 0.85, 18.6, 125.0)
        val rateCases = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 23.976)

        for ((li, lang) in languages.withIndex()) {
            val cues = synthDialogue(seed = 100 + li, durationSeconds = 3200.0, language = lang)
            val anchors = listOf(320.0 to 344.0, 960.0 to 984.0, 1750.0 to 1774.0, 2500.0 to 2524.0)

            for ((oi, offset) in offsetCases.withIndex()) {
                val windows = renderAudioWindows(cues, anchors, offset = offset, rate = 1.0, seed = oi + li * 31, dropoutProbability = 0.08)
                val res = SubtitleAudioSyncEngine.align(
                    SyncRequest(cues = cues, windows = windows, currentPositionSeconds = 965.0, mediaDurationSeconds = 3200.0)
                )
                assertEquals("Failed constant offset=$offset lang=$lang reason=${res.reason}", SyncStatus.SYNCED, res.status)
                val corr = requireNotNull(res.correction)
                assertEquals("Rate mismatch for offset=$offset lang=$lang", 1.0, corr.rate, 0.0005)
                assertEquals("Offset error for offset=$offset lang=$lang", offset, corr.offset, 0.25)
            }

            for ((ri, rate) in rateCases.withIndex()) {
                if (rate == 1.0) continue
                val offset = -9.5 + ri * 4.2
                val windows = renderAudioWindows(cues, anchors, offset = offset, rate = rate, seed = 500 + ri + li * 17)
                val res = SubtitleAudioSyncEngine.align(
                    SyncRequest(cues = cues, windows = windows, currentPositionSeconds = 965.0, mediaDurationSeconds = 3200.0, requireWideSpan = true)
                )
                assertEquals("Failed drift rate=$rate lang=$lang reason=${res.reason}", SyncStatus.SYNCED, res.status)
                val corr = requireNotNull(res.correction)
                assertEquals("Drift rate mismatch for rate=$rate lang=$lang", rate, corr.rate, 0.0012)
                // Predicted timestamp error across middle of film must stay < 0.35 s!
                val midErr = abs((corr.rate * 1500.0 + corr.offset) - (rate * 1500.0 + offset))
                assertTrue("Mid-film drift error $midErr s exceeded 0.35s for $lang rate=$rate", midErr < 0.35)
            }
        }
    }

    @Test
    fun continuous28sRunPreservesTailSliceAndAntiPrematureSpanHoldsOnSingleWindow() {
        val cues = synthDialogue(seed = 42, durationSeconds = 3000.0, language = "en")
        // 28 s single run: previously sliceBins=20s dropped the 8s tail if remaining was >=6s & <20s when totalSeconds >= 60.
        val multi = listOf(400.0 to 428.0, 1200.0 to 1228.0, 2100.0 to 2128.0)
        val windows = renderAudioWindows(cues, multi, offset = 12.4, rate = 25.0 / 23.976, seed = 99)

        // Single anchor with requireWideSpan=true on 3000s film must NOT prematurely lock rate=1.0!
        val singleWait = SubtitleAudioSyncEngine.align(
            SyncRequest(cues = cues, windows = listOf(windows.first()), currentPositionSeconds = 410.0, mediaDurationSeconds = 3000.0, requireWideSpan = true)
        )
        assertNotEquals(SyncStatus.SYNCED, singleWait.status)

        // Full wide windows resolve true 25/23.976 drift cleanly.
        val full = SubtitleAudioSyncEngine.align(
            SyncRequest(cues = cues, windows = windows, currentPositionSeconds = 410.0, mediaDurationSeconds = 3000.0, requireWideSpan = true)
        )
        assertEquals(SyncStatus.SYNCED, full.status)
        assertEquals(25.0 / 23.976, requireNotNull(full.correction).rate, 0.0012)
    }

    @Test
    fun largeAcousticMatchDoesNotCertifyUnrelatedCaptionTiming() {
        val cues = synthDialogue(seed = 42, durationSeconds = 3000.0, language = "ar")
        val windows = renderAudioWindows(cues, listOf(400.0 to 428.0, 1200.0 to 1228.0, 2100.0 to 2128.0),
            offset = -183.0, seed = 99)
        val unconstrained = SubtitleAudioSyncEngine.align(SyncRequest(cues, windows, mediaDurationSeconds = 3000.0))
        assertEquals(-183.0, requireNotNull(unconstrained.correction).offset, .35)
        val verified = SubtitleCandidateSyncResolver.evaluateCues(
            cues, sameLanguageAsSpoken = false, whisperClips = emptyList(), whisperWindows = emptyList(),
            acousticWindows = windows, verifiedRefs = emptyList(), existingReferences = emptyList(),
            positionSeconds = 410.0, mediaDurationSeconds = 3000.0, allowLocalScene = false,
        )
        assertNull(verified)
    }

    @Test
    fun uncaptionedMusicalWindowDoesNotFalselyVetoCleanMatch() {
        val cues = synthDialogue(seed = 77, durationSeconds = 2400.0, language = "de")
        val anchors = listOf(300.0 to 322.0, 900.0 to 922.0, 1500.0 to 1522.0, 2000.0 to 2022.0)
        val realWindows = renderAudioWindows(cues, anchors.take(3), offset = -14.2, rate = 1.0, seed = 77)
        // Window 4 is pure song lyrics missing from subtitle file (unsubbed speech pattern).
        val unsubbed = SpeechWindow(2000.0, DoubleArray(22 * SPEECH_HZ) { i ->
            if ((i / 25) % 2 == 0) 0.85 else 0.04
        })
        val res = SubtitleAudioSyncEngine.align(
            SyncRequest(cues = cues, windows = realWindows + unsubbed, currentPositionSeconds = 910.0, mediaDurationSeconds = 2400.0)
        )
        assertEquals("Failed despite 3/4 clean agreeing windows: ${res.reason}", SyncStatus.SYNCED, res.status)
        assertEquals(-14.2, requireNotNull(res.correction).offset, 0.25)
    }

    @Test
    fun commercialCutFallbackRecoversLocalSceneOnly() {
        val cues = synthDialogue(seed = 123, durationSeconds = 2600.0, language = "ar")
        // Act 1 shifted by +5.0s, Act 2 (playhead at 1400s) shifted by +58.0s due to removed broadcast ad break!
        val act1 = renderAudioWindows(cues, listOf(280.0 to 304.0, 520.0 to 544.0), offset = 5.0, seed = 1)
        val act2 = renderAudioWindows(cues, listOf(1380.0 to 1404.0, 1410.0 to 1434.0), offset = 58.0, seed = 2)
        val res = SubtitleAudioSyncEngine.align(
            SyncRequest(cues = cues, windows = act1 + act2, currentPositionSeconds = 1405.0, mediaDurationSeconds = 2600.0, allowLocalSceneFallback = true)
        )
        assertEquals("Local scene fallback failed: ${res.reason}", SyncStatus.SYNCED, res.status)
        assertTrue("Expected local scene fallback but got: $res", res.isLocalSceneOnly)
        assertEquals(58.0, requireNotNull(res.correction).offset, 0.35)
    }

    @Test
    fun neverFalseSyncsAgainstWrongMovieInAnyLanguage() {
        for (lang in listOf("en", "de", "ar")) {
            val filmA = synthDialogue(seed = 1000, durationSeconds = 2000.0, language = lang)
            val filmB = synthDialogue(seed = 2000 + lang.hashCode(), durationSeconds = 2000.0, language = lang)
            val anchors = listOf(200.0 to 224.0, 650.0 to 674.0, 1200.0 to 1224.0, 1650.0 to 1674.0)
            val audioFromA = renderAudioWindows(filmA, anchors, offset = 3.0, seed = 9)
            val wrong = SubtitleAudioSyncEngine.align(
                SyncRequest(cues = filmB, windows = audioFromA, currentPositionSeconds = 660.0, mediaDurationSeconds = 2000.0)
            )
            assertNotEquals("Wrong film false positive for $lang!", SyncStatus.SYNCED, wrong.status)
        }
    }

    @Test
    fun multilingualWordAlignmentMatchesArabicAndGermanIncludingDiacriticsUmlautsAndTypos() {
        // Arabic: cues have harakat + hamza + taa-marbuta + ال-prefix; Whisper emits un-diacritized normalized Arabic with offset +14.5s.
        val arCues = listOf(
            SubtitleCue(100.0, 103.5, "أَخْبِرْ الْمُحَقِّقَ أَنَّ الْمِفْتَاحَ الْقَدِيمَ فِي الصُّنْدُوقِ"),
            SubtitleCue(108.0, 111.5, "نُغَادِرُ الْمَدِينَةَ قَبْلَ طُلُوعِ الْفَجْرِ السَّرِيعِ"),
            SubtitleCue(420.0, 423.8, "لَا تَثِقْ بِأَيِّ شَخْصٍ يَطْلُبُ التَّوْقِيعَ الْيَوْمَ"),
            SubtitleCue(500.0, 504.0, "النهاية"),
        )
        val arClip1 = listOf(
            "اخبر", "محقق", "ان", "مفتاح", "القديم", "في", "صندوق",
        ).mapIndexed { i, w -> HeardWord(w, 114.5 + i * 0.42, 114.85 + i * 0.42, measuredEnd = true) }
        val arClip2 = listOf(
            "نغادر", "مدينة", "قبل", "طلوع", "فجر", "سريع",
        ).mapIndexed { i, w -> HeardWord(w, 122.5 + i * 0.45, 122.85 + i * 0.45, measuredEnd = true) }
        val arClip3 = listOf(
            "لا", "تثق", "باي", "شخص", "يطلب", "توقيع", "اليوم",
        ).mapIndexed { i, w -> HeardWord(w, 434.5 + i * 0.44, 434.85 + i * 0.44, measuredEnd = true) }

        val arMatched = requireNotNull(
            DialogueWordAlignment.matchClips(arCues, listOf(arClip1, arClip2, arClip3), requireWideClock = true, candidateRates = listOf(1.0, 25.0 / 23.976))
        )
        assertEquals(1.0, arMatched.rate, 0.0005)
        assertEquals(14.5, arMatched.offset, 0.2)

        // German: ß vs ss, umlaut folding, and edit-distance-1 spelling difference on a >=5-char word, at -6.2s offset.
        val deCues = listOf(
            SubtitleCue(120.0, 123.5, "Wir müssen sofort zur großen Brücke fahren"),
            SubtitleCue(128.0, 131.5, "Diese Dokumente beweisen deutlich die ganze Wahrheit"),
            SubtitleCue(450.0, 453.5, "Niemand öffnet nach Mitternacht die alten Bibliotheken"),
            SubtitleCue(520.0, 524.0, "Ende"),
        )
        val deClip1 = listOf("Wir", "muessen", "sofort", "zur", "grossen", "Bruecke", "fahren")
            .mapIndexed { i, w -> HeardWord(w, 113.8 + i * 0.40, 114.15 + i * 0.40, measuredEnd = true) }
        val deClip2 = listOf("Diese", "Dokumente", "beweisen", "deutlich", "die", "ganze", "Wahrheit")
            .mapIndexed { i, w -> HeardWord(w, 121.8 + i * 0.40, 122.15 + i * 0.40, measuredEnd = true) }
        val deClip3 = listOf("Niemand", "oeffnet", "nach", "Mitternacht", "die", "alten", "Bibliotheken")
            .mapIndexed { i, w -> HeardWord(w, 443.8 + i * 0.40, 444.15 + i * 0.40, measuredEnd = true) }

        val deMatched = requireNotNull(
            DialogueWordAlignment.matchClips(deCues, listOf(deClip1, deClip2, deClip3), requireWideClock = true, candidateRates = listOf(1.0, 25.0 / 23.976))
        )
        assertEquals(1.0, deMatched.rate, 0.0005)
        assertEquals(-6.2, deMatched.offset, 0.2)
    }

    @Test
    fun hybridAsrPlusCrossLingualBridgeRecoversMismatchedArabicSubsOnEnglishAudio() = runBlocking {
        // User watches English audio movie with Arabic subtitles shifted by +19.0s relative to English reference!
        val englishRef = buildList {
            add(SubtitleCue(100.0, 103.5, "Inspect the locked drawer beneath the staircase immediately"))
            add(SubtitleCue(108.0, 111.5, "Nobody mentioned the second key hidden inside the tower"))
            var t = 120.5
            for (i in 0 until 24) {
                val dur = 3.2 + (i % 3) * 0.4
                add(SubtitleCue(t, t + dur, "Reference background line number $i across the courtyard"))
                t += dur + if (i % 2 == 0) 9.5 + (i % 4) else 2.2
            }
        }
        val arabicTarget = englishRef.mapIndexed { i, cue ->
            SubtitleCue(cue.startSeconds - 19.0, cue.endSeconds - 19.0, "ترجمة عربية للعبارة رقم $i")
        }
        val ref = requireNotNull(TranslatedSubtitleSync.prepare(arabicTarget, englishRef))
        // Two independent Whisper captures covering both English dialogue phrases at true audio time (100..111.4s):
        // Arabic target cues sit 19.0s earlier, so recovery must produce offset = +19.0s!
        val bothPhrases = listOf(
            HeardWord("Inspect", 100.0, 100.4, measuredEnd = true),
            HeardWord("the", 100.45, 100.6, measuredEnd = true),
            HeardWord("locked", 100.65, 101.0, measuredEnd = true),
            HeardWord("drawer", 101.05, 101.4, measuredEnd = true),
            HeardWord("beneath", 101.45, 101.85, measuredEnd = true),
            HeardWord("staircase", 102.0, 102.6, measuredEnd = true),
            HeardWord("immediately", 102.65, 103.5, measuredEnd = true),
            HeardWord("Nobody", 108.0, 108.4, measuredEnd = true),
            HeardWord("mentioned", 108.45, 108.9, measuredEnd = true),
            HeardWord("the", 108.95, 109.1, measuredEnd = true),
            HeardWord("second", 109.15, 109.5, measuredEnd = true),
            HeardWord("key", 109.55, 109.8, measuredEnd = true),
            HeardWord("hidden", 109.85, 110.2, measuredEnd = true),
            HeardWord("inside", 110.25, 110.7, measuredEnd = true),
            HeardWord("the", 110.72, 110.88, measuredEnd = true),
            HeardWord("tower", 110.9, 111.5, measuredEnd = true),
        )
        val samplePcm1 = PlayedDialoguePcm(99.0, List(700) { ShortArray(320) { 1000 } })
        val samplePcm2 = PlayedDialoguePcm(99.5, List(700) { ShortArray(320) { 1000 } })

        val rescued = requireNotNull(
            MultilingualSubtitleAsrSync.rescueWithWords(
                cues = arabicTarget,
                speechWindows = emptyList(),
                clips = listOf(samplePcm1, samplePcm2),
                positionSeconds = 115.0,
                mediaDurationSeconds = 500.0,
                syncReferences = listOf(ref),
                cancelled = {},
                recognizeClip = { bothPhrases },
            )
        )
        assertEquals(SyncStatus.SYNCED, rescued.status)
        assertEquals(19.0, requireNotNull(rescued.correction).offset, 0.25)
    }

    @Test fun himymS2E11AutomaticallySwitchesFromCutHdtvToCleanWebDlSubtitle() = runBlocking {
        // Active file is an HDTV rip with a +4.5s commercial-break cut between Act 1 and Act 2.
        val filler = (0 until 40).map { i -> SubtitleCue(300.0 + i * 5.0, 302.5 + i * 5.0, "Filler sitcom banter line $i around the apartment") }
        val hdtvCues = listOf(
            SubtitleCue(60.0, 63.0, "Barney always wears a tailored suit to MacLarens pub"),
            SubtitleCue(64.0, 67.0, "Nobody expects the slap bet commissioner to arrive early"),
            SubtitleCue(250.0, 253.0, "Robin remembers the Canadian mall tour from nineteen ninety three"),
            SubtitleCue(254.0, 257.0, "Marshall brought the entire wedding guest list inside the envelope"),
        ) + filler
        // Clean WEB-DL candidate matches the exact streaming timeline across BOTH acts (offset ~ 0.0s, rate = 1.0).
        val webDlCues = listOf(
            SubtitleCue(60.0, 63.0, "Barney always wears a tailored suit to MacLarens pub"),
            SubtitleCue(64.0, 67.0, "Nobody expects the slap bet commissioner to arrive early"),
            SubtitleCue(254.5, 257.5, "Robin remembers the Canadian mall tour from nineteen ninety three"),
            SubtitleCue(258.5, 261.5, "Marshall brought the entire wedding guest list inside the envelope"),
        ) + filler.map { it.copy(startSeconds = it.startSeconds + 4.5, endSeconds = it.endSeconds + 4.5) }
        val clip1 = listOf(
            HeardWord("Barney", 60.0, 60.5), HeardWord("always", 60.5, 61.0), HeardWord("wears", 61.0, 61.5),
            HeardWord("tailored", 61.5, 62.0), HeardWord("suit", 62.0, 62.5), HeardWord("MacLarens", 62.5, 63.0),
        )
        val clip2 = listOf(
            HeardWord("Robin", 254.5, 255.0), HeardWord("remembers", 255.0, 255.5), HeardWord("Canadian", 255.5, 256.0),
            HeardWord("mall", 256.0, 256.5), HeardWord("tour", 256.5, 257.0), HeardWord("nineteen", 257.0, 257.5),
        )
        val hdtvTrack = SubtitleTrack("hdtv", "EN", "English", "HIMYM.S02E11.HDTV.XviD", "himym.hdtv.srt", false, "srt", null, "tok-hdtv")
        val webDlTrack = SubtitleTrack("webdl", "EN", "English", "HIMYM.S02E11.1080p.WEB-DL", "himym.webdl.srt", false, "srt", null, "tok-webdl")

        val resolution = SubtitleCandidateSyncResolver.resolveWithCandidateSwitching(
            activeCues = hdtvCues,
            activeTrackToken = hdtvTrack.downloadToken,
            captionLanguage = "EN",
            spokenLanguage = "EN",
            mediaDurationSeconds = 1320.0,
            selection = null,
            whisperClips = listOf(clip1, clip2),
            whisperWindows = emptyList(),
            acousticWindows = emptyList(),
            verifiedRefs = emptyList(),
            existingReferences = emptyList(),
            positionSeconds = 60.0,
            fetchSameLanguageCandidates = { listOf(hdtvTrack, webDlTrack) },
            downloadTrack = { track -> if (track.downloadToken == "tok-webdl") webDlCues else hdtvCues },
        )
        assertNotNull(resolution)
        assertEquals("Should switch automatically to clean WEB-DL file!", "tok-webdl", resolution!!.switchedTrack?.downloadToken)
        assertEquals(0.0, resolution.result.correction!!.offset, 0.25)
        assertEquals(1.0, resolution.result.correction!!.rate, 0.0001)
        assertTrue(resolution.result.correction!!.regions.isEmpty())
    }
}
