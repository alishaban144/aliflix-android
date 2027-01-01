package com.aliflix.app.player

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Root-up multilingual transcript + cross-lingual reference sync engine:
 * - Engine W1 (`alignWordsToCues`): IDF-weighted unbounded Hough offset voting +
 *   ordered DP sequence alignment across flattened dialogue words, tolerating split/merged
 *   cues, Whisper proper-noun typos, Arabic harakat/clitics, and German umlauts/compounds.
 * - Engine W2 (`alignSubtitleToReference`): Noise-free cadence + gap alignment from any
 *   target subtitle (e.g. Arabic/German/English 25fps PAL) onto a Whisper-verified spoken
 *   reference subtitle, then composing target -> reference -> audio.
 * - Engine W3 (`whisperSpeechWindows`): Pure speech-only SpeechWindows rasterized from
 *   Whisper word timestamps, stripping background score/choir from acoustic sync.
 */
object FuzzyTranscriptAligner {
    private val tokenRegex = Regex("[\\p{L}\\p{N}']+")
    private val arabicDiacritics = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")
    private val bidiRegex = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
    private val fillers = setOf("um", "uh", "erm", "äh", "ähm", "hm", "يعني", "آه", "اه", "امم")
    private val commonStopwords = setOf(
        "the", "and", "that", "have", "for", "not", "with", "you", "this", "but", "his", "from", "they",
        "say", "her", "she", "will", "one", "all", "would", "there", "their", "what", "out", "about", "who",
        "get", "which", "when", "make", "can", "like", "time", "just", "him", "know", "take", "into", "year",
        "your", "good", "some", "could", "them", "see", "other", "than", "then", "now", "look", "only", "come",
        "its", "over", "think", "also", "back", "after", "use", "two", "how", "our", "work", "first", "well",
        "way", "even", "new", "want", "because", "any", "these", "give", "day", "most", "here", "doing", "wait",
        "are", "was", "were", "been", "being", "has", "had", "did", "does", "don", "ain",
        "der", "die", "das", "und", "ein", "eine", "einen", "einem", "einer", "nicht", "ich", "du", "wir", "ihr",
        "sie", "ist", "sind", "war", "waren", "wird", "werden", "hat", "haben", "hab", "mit", "auf", "für", "fur",
        "von", "zu", "zum", "zur", "aus", "bei", "nach", "über", "ueber", "noch", "auch", "aber", "oder", "wenn",
        "wie", "was", "wer", "wo", "hier", "dort", "mal", "nur", "schon", "jetzt", "dann", "doch", "denn", "mein",
        "dein", "sein", "euch", "uns", "mich", "dich", "sich", "machst", "eigentlich", "gestern",
        "من", "في", "على", "إلى", "الى", "عن", "أن", "ان", "إن", "لا", "ما", "هذا", "هذه", "ذلك", "تلك", "هو",
        "هي", "هم", "هن", "أنا", "انا", "أنت", "انت", "نحن", "كان", "كانت", "يكون", "تكون", "قد", "لقد", "هل",
        "كيف", "أين", "اين", "لماذا", "ماذا", "متى", "كل", "بعض", "غير", "هنا", "هناك", "تفعل", "علينا", "اليوم",
    )

    private val whisperLangMap = mapOf(
        "english" to "en", "en" to "en", "eng" to "en",
        "arabic" to "ar", "ar" to "ar", "ara" to "ar",
        "german" to "de", "de" to "de", "deu" to "de", "ger" to "de",
        "french" to "fr", "fr" to "fr", "fra" to "fr", "fre" to "fr",
        "spanish" to "es", "es" to "es", "spa" to "es",
        "italian" to "it", "it" to "it", "ita" to "it",
        "portuguese" to "pt", "pt" to "pt", "por" to "pt", "pob" to "pt",
        "japanese" to "ja", "ja" to "ja", "jpn" to "ja",
        "korean" to "ko", "ko" to "ko", "kor" to "ko",
        "russian" to "ru", "ru" to "ru", "rus" to "ru",
        "ukrainian" to "uk", "uk" to "uk", "ukr" to "uk",
        "turkish" to "tr", "tr" to "tr", "tur" to "tr",
        "hindi" to "hi", "hi" to "hi", "hin" to "hi",
        "chinese" to "zh", "zh" to "zh", "zho" to "zh", "chi" to "zh",
        "dutch" to "nl", "nl" to "nl", "nld" to "nl", "dut" to "nl",
        "polish" to "pl", "pl" to "pl", "pol" to "pl",
        "swedish" to "sv", "sv" to "sv", "swe" to "sv",
        "danish" to "da", "da" to "da", "dan" to "da",
        "norwegian" to "no", "no" to "no", "nor" to "no",
        "finnish" to "fi", "fi" to "fi", "fin" to "fi",
        "romanian" to "ro", "ro" to "ro", "ron" to "ro", "rum" to "ro",
        "czech" to "cs", "cs" to "cs", "ces" to "cs", "cze" to "cs",
        "hungarian" to "hu", "hu" to "hu", "hun" to "hu",
        "greek" to "el", "el" to "el", "ell" to "el", "gre" to "el",
        "hebrew" to "he", "he" to "he", "heb" to "he",
        "persian" to "fa", "fa" to "fa", "fas" to "fa", "per" to "fa",
        "indonesian" to "id", "id" to "id", "ind" to "id",
        "thai" to "th", "th" to "th", "tha" to "th",
        "vietnamese" to "vi", "vi" to "vi", "vie" to "vi",
    )

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u3040'..'\u30FF' || ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

    fun whisperLanguageToIso(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().lowercase().substringBefore('-').substringBefore('_')
        return whisperLangMap[cleaned]
            ?: cleaned.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
    }

    fun normalizeTokens(raw: String): List<String> {
        val cleaned = raw
            .replace(bidiRegex, "")
            .replace(arabicDiacritics, "")
            .lowercase()
        if (cleaned.isBlank()) return emptyList()
        return tokenRegex.findAll(cleaned).flatMap { match ->
            val token = match.value
            if (token.length >= 3 && token.any(::isCjkChar)) {
                val cjk = token.filter(::isCjkChar)
                if (cjk.length >= 2) {
                    (0 until cjk.length - 1).asSequence().map { cjk.substring(it, it + 2) }
                } else sequenceOf(cjk)
            } else {
                expandAndNormalizeToken(token).asSequence()
            }
        }.filter { it.isNotEmpty() && it !in fillers }.toList()
    }

    private fun expandAndNormalizeToken(word: String): List<String> = when (word) {
        "i'm" -> listOf("i", "am")
        "it's" -> listOf("it", "is")
        "he's" -> listOf("he", "is")
        "she's" -> listOf("she", "is")
        "that's" -> listOf("that", "is")
        "what's" -> listOf("what", "is")
        "there's" -> listOf("there", "is")
        "here's" -> listOf("here", "is")
        "don't" -> listOf("do", "not")
        "can't" -> listOf("can", "not")
        "won't" -> listOf("will", "not")
        "didn't" -> listOf("did", "not")
        "doesn't" -> listOf("does", "not")
        "isn't" -> listOf("is", "not")
        "aren't" -> listOf("are", "not")
        "wasn't" -> listOf("was", "not")
        "weren't" -> listOf("were", "not")
        "we're" -> listOf("we", "are")
        "you're" -> listOf("you", "are")
        "they're" -> listOf("they", "are")
        "i'll" -> listOf("i", "will")
        "you'll" -> listOf("you", "will")
        "we'll" -> listOf("we", "will")
        "i've" -> listOf("i", "have")
        "you've" -> listOf("you", "have")
        "we've" -> listOf("we", "have")
        "ich's" -> listOf("ich", "es")
        "geht's" -> listOf("geht", "es")
        "gibt's" -> listOf("gibt", "es")
        "war's" -> listOf("war", "es")
        "ist's" -> listOf("ist", "es")
        "hab's" -> listOf("habe", "es")
        else -> {
            val folded = word
                .replace(arabicDiacritics, "")
                .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
                .replace('ى', 'ي').replace('ة', 'ه')
                .replace("ß", "ss")
                .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
                .replace("'", "")
            if (folded.isEmpty()) emptyList() else {
                val deAl = if (folded.startsWith("ال") && folded.length >= 5) folded.removePrefix("ال") else folded
                val canonical = if (deAl.length > 5 && deAl.endsWith("s") && !deAl.endsWith("ss")) deAl.dropLast(1) else deAl
                listOf(canonical)
            }
        }
    }

    private fun umlautPlain(word: String): String =
        word.replace("ae", "a").replace("oe", "o").replace("ue", "u")

    private fun stripArabicClitic(word: String): String {
        if (word.length < 4) return word
        var w = word
        for (prefix in arrayOf("وال", "فال", "بال", "كال", "لل")) {
            if (w.startsWith(prefix) && w.length - prefix.length >= 3) {
                w = w.removePrefix(prefix)
                break
            }
        }
        if (w == word && w.length >= 5 && w[0] in charArrayOf('و', 'ف', 'ب', 'ل')) {
            w = w.substring(1)
        }
        for (suffix in arrayOf("ها", "هم", "كم", "نا", "هن")) {
            if (w.endsWith(suffix) && w.length - suffix.length >= 3) {
                w = w.removeSuffix(suffix)
                break
            }
        }
        return w
    }

    fun boundedEditDistance(a: String, b: String, maxDist: Int): Int {
        if (abs(a.length - b.length) > maxDist) return maxDist + 1
        var prevPrev = IntArray(b.length + 1)
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = curr[0]
            val ai = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ai == b[j - 1]) 0 else 1
                var best = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == b[j - 1]) {
                    best = min(best, prevPrev[j - 2] + 1)
                }
                curr[j] = best
                if (best < rowMin) rowMin = best
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prevPrev; prevPrev = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    fun tokenSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (umlautPlain(a) == umlautPlain(b)) return 0.98
        val aC = stripArabicClitic(a)
        val bC = stripArabicClitic(b)
        if (aC == bC || aC == b || a == bC) return 0.90
        if (a.length < 4 || b.length < 4) return 0.0
        val maxEdits = if (min(a.length, b.length) >= 7) 2 else 1
        val d = boundedEditDistance(a, b, maxEdits)
        return when {
            d <= 1 -> 0.85
            d == 2 && min(a.length, b.length) >= 7 -> 0.78
            else -> 0.0
        }
    }

    private data class SubTok(
        val word: String,
        val start: Double,
        val end: Double,
        val cueIdx: Int,
        val idf: Double,
        val isContent: Boolean,
    )
    private data class HeardTok(val word: String, val start: Double, val end: Double)
    private data class ClipHypothesis(
        val clipIndex: Int,
        val audioTime: Double,
        val subTime: Double,
        val offset: Double,
        val weight: Double,
        val matchedWords: Int,
        val contentWords: Int,
        val medianAbsErr: Double,
        val uniquenessRatio: Double,
    )

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
    }

    /**
     * Engine W1: Match one or more Whisper word clips against flattened subtitle dialogue.
     * Supports arbitrary constant shifts (±1800s), PAL/NTSC/Cinema FPS ratios, commercial cuts
     * with playhead-local fallback, and single rich-scene rescue.
     */
    fun alignWordsToCues(
        cues: List<SubtitleCue>,
        clips: List<List<HeardWord>>,
        currentPositionSeconds: Double = Double.NaN,
        requireWideClock: Boolean = false,
        maxOffsetSeconds: Double = 1_800.0,
        cancelled: () -> Unit = {},
        onDebug: ((String) -> Unit)? = null,
    ): SyncResult? {
        if (cues.size < 4 || clips.isEmpty()) return null
        cancelled()

        // 1. Tokenize cleaned cues and compute IDF across dialogue cues.
        val cueTokens = ArrayList<Pair<Int, List<String>>>(cues.size)
        val df = HashMap<String, Int>(2048)
        for (i in cues.indices) {
            if (i % 64 == 0) cancelled()
            val cue = cues[i]
            if (!cue.startSeconds.isFinite() || !cue.endSeconds.isFinite() ||
                cue.endSeconds <= cue.startSeconds || cue.endSeconds > SubtitleSpeechTimeline.MAX_TIMELINE_SECONDS) continue
            val clean = SubtitleSpeechTimeline.cleanDialogueText(cue.text)
            if (clean.isEmpty()) continue
            val toks = normalizeTokens(clean)
            if (toks.isEmpty()) continue
            cueTokens.add(i to toks)
            for (t in toks.distinct()) {
                df[t] = (df[t] ?: 0) + 1
            }
        }
        val cueCount = cueTokens.size
        if (cueCount < 3) return null

        val subStream = ArrayList<SubTok>(cueCount * 7)
        val exactIndex = HashMap<String, MutableList<Int>>(2048)
        for ((cueIdx, toks) in cueTokens) {
            val cue = cues[cueIdx]
            val dur = (cue.endSeconds - cue.startSeconds).coerceIn(0.25, 14.0)
            val m = toks.size
            for (k in 0 until m) {
                val w = toks[k]
                val tMid = cue.startSeconds + dur * (k + 0.5) / m
                val docFreq = df[w] ?: 1
                val isContent = (w.length >= 4 || (w.length == 2 && w.any(::isCjkChar))) &&
                    w !in commonStopwords && docFreq.toDouble() / cueCount <= 0.35
                val rawIdf = ln((cueCount + 1.0) / (docFreq + 0.5))
                val idf = (if (isContent) max(2.1, rawIdf) else min(1.3, rawIdf)).coerceIn(0.65, 5.5)
                val sIdx = subStream.size
                subStream.add(SubTok(w, tMid - 0.15, tMid + 0.15, cueIdx, idf, isContent))
                exactIndex.getOrPut(w) { mutableListOf() }.add(sIdx)
            }
        }
        if (subStream.size < 6) return null

        val vocabList = exactIndex.keys.toList()
        val perClipHypotheses = mutableListOf<List<ClipHypothesis>>()

        for ((clipIdx, rawClip) in clips.withIndex()) {
            cancelled()
            if (rawClip.isEmpty()) continue
            val heard = rawClip.flatMap { hw ->
                if (!hw.start.isFinite() || !hw.end.isFinite() || hw.end < hw.start) emptyList()
                else {
                    val toks = normalizeTokens(hw.text)
                    val span = (hw.end - hw.start).coerceAtLeast(0.04)
                    val m = toks.size.coerceAtLeast(1)
                    toks.mapIndexed { k, tok ->
                        val tStart = if (m == 1) hw.start else hw.start + span * k / m
                        val tEnd = if (m == 1) max(hw.start + 0.04, hw.end) else hw.start + span * (k + 1) / m
                        HeardTok(tok, tStart, max(tStart + 0.04, tEnd))
                    }
                }
            }.fold(mutableListOf<HeardTok>()) { acc, tok ->
                if (acc.lastOrNull()?.let { it.word == tok.word && tok.start - it.start < 0.25 } != true) acc.add(tok)
                acc
            }
            if (heard.size < 4) continue

            // Find candidate subtitle positions for each heard token (exact + fuzzy vocab fallback).
            val pairs = ArrayList<Pair<Int, Int>>(heard.size * 12)
            val pairSims = ArrayList<Double>(heard.size * 12)
            val fuzzyCache = HashMap<String, List<Pair<String, Double>>>()

            for (hIdx in heard.indices) {
                val hw = heard[hIdx]
                val exactHits = exactIndex[hw.word]
                exactHits?.forEach { sIdx ->
                    if (abs(hw.start - subStream[sIdx].start) <= maxOffsetSeconds) {
                        pairs.add(hIdx to sIdx)
                        pairSims.add(1.0)
                    }
                }
                // Also run fuzzy lookup when exact hits are absent or rare (<= 2) for longer content words
                // so a Whisper homophone/proper-noun typo isn't blocked by one accidental word match elsewhere.
                if (hw.word.length >= 4 && (exactHits.isNullOrEmpty() || (hw.word.length >= 5 && exactHits.size <= 2))) {
                    val similarWords = fuzzyCache.getOrPut(hw.word) {
                        vocabList.mapNotNull { v ->
                            if (v == hw.word) null else {
                                val s = tokenSimilarity(hw.word, v)
                                if (s >= 0.78) v to s else null
                            }
                        }
                    }
                    for ((vWord, sim) in similarWords) {
                        exactIndex[vWord]?.forEach { sIdx ->
                            if (abs(hw.start - subStream[sIdx].start) <= maxOffsetSeconds) {
                                pairs.add(hIdx to sIdx)
                                pairSims.add(sim)
                            }
                        }
                    }
                }
            }
            if (pairs.size < 4) continue

            // Unbounded Hough binning at 0.5 s resolution with neighbor spill.
            val hist = HashMap<Int, Double>(pairs.size)
            for (pIdx in pairs.indices) {
                val (hIdx, sIdx) = pairs[pIdx]
                val delta = heard[hIdx].start - subStream[sIdx].start
                val bin = (delta * 2.0).roundToInt()
                val weight = pairSims[pIdx] * subStream[sIdx].idf
                hist[bin] = (hist[bin] ?: 0.0) + weight
                hist[bin - 1] = (hist[bin - 1] ?: 0.0) + weight * 0.45
                hist[bin + 1] = (hist[bin + 1] ?: 0.0) + weight * 0.45
            }

            // Extract top 8 distinct peak centers >= 2.5 s apart.
            val centers = mutableListOf<Double>()
            for ((bin, _) in hist.entries.sortedByDescending { it.value }) {
                val off = bin / 2.0
                if (centers.none { abs(it - off) < 2.5 }) {
                    centers.add(off)
                    if (centers.size >= 8) break
                }
            }

            val scoredPeaks = mutableListOf<ClipHypothesis>()
            for (center in centers) {
                // Collect pairs within ±3.2 s of center offset and run ordered monotonic DP.
                val localMatches = ArrayList<Triple<Int, Int, Double>>()
                for (pIdx in pairs.indices) {
                    val (hIdx, sIdx) = pairs[pIdx]
                    val d = heard[hIdx].start - subStream[sIdx].start
                    if (abs(d - center) <= 3.2) {
                        localMatches.add(Triple(hIdx, sIdx, pairSims[pIdx]))
                    }
                }
                if (localMatches.size < 3) continue
                localMatches.sortWith(compareBy<Triple<Int, Int, Double>> { it.first }.thenBy { it.second })

                // Ordered DAG DP: maximize total IDF-weighted score minus time residual penalty.
                val nM = localMatches.size
                val dp = DoubleArray(nM)
                val parent = IntArray(nM) { -1 }
                for (i in 0 until nM) {
                    val (hI, sI, simI) = localMatches[i]
                    val idfI = subStream[sI].idf
                    var bestScore = simI * idfI
                    var bestPrev = -1
                    for (j in i - 1 downTo max(0, i - 48)) {
                        val (hJ, sJ, _) = localMatches[j]
                        if (hJ >= hI || sJ >= sI) continue
                        val dAudio = heard[hI].start - heard[hJ].start
                        val dSub = subStream[sI].start - subStream[sJ].start
                        val driftErr = abs(dAudio - dSub)
                        if (driftErr > 1.8 || dSub > 28.0) continue
                        val cand = dp[j] + simI * idfI - driftErr * 0.4
                        if (cand > bestScore) {
                            bestScore = cand
                            bestPrev = j
                        }
                    }
                    dp[i] = bestScore
                    parent[i] = bestPrev
                }
                var endIdx = 0
                for (i in 1 until nM) if (dp[i] > dp[endIdx]) endIdx = i
                val chain = mutableListOf<Triple<Int, Int, Double>>()
                var cur = endIdx
                while (cur >= 0) {
                    chain.add(localMatches[cur])
                    cur = parent[cur]
                }
                if (chain.size < 3) continue

                val rawDeltas = chain.map { (h, s, _) -> heard[h].start - subStream[s].start }
                val med = median(rawDeltas)
                val residuals = rawDeltas.map { abs(it - med) }
                val cleanChain = chain.filterIndexed { idx, _ -> residuals[idx] <= 1.1 }
                if (cleanChain.size < 3) continue

                val finalDeltas = cleanChain.map { (h, s, _) -> heard[h].start - subStream[s].start }
                val finalOff = median(finalDeltas)
                val medErr = median(finalDeltas.map { abs(it - finalOff) })
                val totalIdf = cleanChain.sumOf { (_, s, sim) -> sim * subStream[s].idf }
                val contentWords = cleanChain.count { (_, s, _) -> subStream[s].isContent }
                val minWordsRequired = if (totalIdf >= 10.5 && contentWords >= 2) 3 else 4
                if (cleanChain.size >= minWordsRequired && contentWords >= 2 && totalIdf >= 7.5 && medErr <= 0.65) {
                    val midAudio = median(cleanChain.map { (h, _, _) -> heard[h].start })
                    val midSub = median(cleanChain.map { (_, s, _) -> subStream[s].start })
                    if (scoredPeaks.none { abs(it.offset - finalOff) < 2.0 }) {
                        scoredPeaks.add(
                            ClipHypothesis(
                                clipIndex = clipIdx,
                                audioTime = midAudio,
                                subTime = midSub,
                                offset = finalOff,
                                weight = totalIdf,
                                matchedWords = cleanChain.size,
                                contentWords = contentWords,
                                medianAbsErr = medErr,
                                uniquenessRatio = 1.0,
                            )
                        )
                    }
                }
            }

            if (scoredPeaks.isEmpty()) continue
            val sorted = scoredPeaks.sortedByDescending { it.weight }
            val top = sorted.first()
            val rival = sorted.drop(1).firstOrNull { abs(it.offset - top.offset) > 2.5 }
            val uniq = if (rival == null || rival.weight <= 0.0) 9.9 else top.weight / rival.weight
            perClipHypotheses.add(
                sorted.take(2).mapIndexed { idx, h ->
                    if (idx == 0) h.copy(uniquenessRatio = uniq) else h
                }
            )
        }

        val strongFirsts = perClipHypotheses.map { it.first() }
        if (strongFirsts.isEmpty()) {
            onDebug?.invoke("no_clip_hypotheses clips=${clips.size} sizes=[${clips.joinToString(",") { it.size.toString() }}]")
            return null
        }

        val allAnchors = perClipHypotheses.flatten()
        onDebug?.invoke(
            "hyps=[${allAnchors.joinToString("; ") { "c${it.clipIndex}:a=${"%.1f".format(it.audioTime)}/s=${"%.1f".format(it.subTime)}/off=${"%.2f".format(it.offset)}/w=${"%.1f".format(it.weight)}/mw=${it.matchedWords}/cw=${it.contentWords}/u=${"%.1f".format(it.uniquenessRatio)}" }}]",
        )
        val strongSyncAnchors = strongFirsts
            .filter { it.matchedWords >= 4 && it.contentWords >= 2 && it.weight >= 10.0 && it.uniquenessRatio >= 1.35 }
            .map {
                PiecewiseActBreakAligner.SyncAnchor(
                    audioTime = it.audioTime,
                    subTime = it.subTime,
                    weight = it.weight,
                    source = "whisper_clip_${it.clipIndex}",
                )
            }
        val hasCutDivergence = PiecewiseActBreakAligner.hasActBreakDivergence(
            strongSyncAnchors,
            minJumpSeconds = 0.75,
            minSpanSeconds = 25.0,
        )

        val timeSpread = if (strongFirsts.size >= 2) {
            strongFirsts.maxOf { it.audioTime } - strongFirsts.minOf { it.audioTime }
        } else 0.0

        // 2. Single-clip fallback ONLY when multi-clip wide spans aren't available AND clips don't diverge.
        if (!requireWideClock && !hasCutDivergence && (strongFirsts.size == 1 || timeSpread < 35.0)) {
            val anchor = if (currentPositionSeconds.isFinite()) {
                strongFirsts.minBy { abs(it.audioTime - currentPositionSeconds) }
            } else {
                strongFirsts.maxBy { it.weight }
            }
            if (anchor.matchedWords >= 5 && anchor.contentWords >= 2 && anchor.weight >= 14.0 && anchor.uniquenessRatio >= 1.55 && anchor.medianAbsErr <= 0.55) {
                val conf = (0.72 + min(0.25, anchor.weight / 80.0)).coerceIn(0.72, 0.97)
                return SyncResult(
                    status = SyncStatus.SYNCED,
                    correction = AudioSubtitleCorrection(anchor.offset, 1.0, conf, model = "asr_fuzzy_scene"),
                    reason = "asr_fuzzy_scene",
                    windowsUsed = clips.size,
                    agreeingWindows = 1,
                    score = min(0.95, anchor.weight / 25.0),
                    psr = 6.5,
                    margin = 0.25,
                )
            }
        }

        // 3. Multi-clip joint model fitting: rate = 1.0 first, strict evidence required for drift rates!
        //    Prevents 2 clips separated by a commercial-break cut (e.g. HIMYM S2E11 HDTV) from
        //    overfitting a bogus 1.026x slope that drifts out of sync after ~5-15 seconds.
        val distinctClipsCount = allAnchors.map { it.clipIndex }.distinct().size
        fun weightedOls(points: List<ClipHypothesis>): Pair<Double, Double>? {
            if (points.size < 2) return null
            var sw = 0.0
            var sx = 0.0
            var sy = 0.0
            for (p in points) {
                val w = p.weight.coerceAtLeast(1.0)
                sw += w
                sx += w * p.subTime
                sy += w * p.audioTime
            }
            if (sw <= 0.0) return null
            val mx = sx / sw
            val my = sy / sw
            var sxx = 0.0
            var sxy = 0.0
            for (p in points) {
                val w = p.weight.coerceAtLeast(1.0)
                val dx = p.subTime - mx
                sxx += w * dx * dx
                sxy += w * dx * (p.audioTime - my)
            }
            if (sxx < 120.0 * 120.0) return null
            val r = sxy / sxx
            if (r !in 0.94..1.06) return null
            return r to (my - r * mx)
        }
        val ratesToTest = buildList {
            add(1.0)
            if (distinctClipsCount >= 3) {
                for (r in SubtitleAudioSyncEngine.STANDARD_RATES) if (r != 1.0) add(r)
                fun addRate(r: Double) {
                    if (r in 0.94..1.06 && abs(r - 1.0) >= 0.0004 && none { abs(it - r) < 0.00025 }) {
                        add(r)
                    }
                }
                weightedOls(strongFirsts)?.first?.let(::addRate)
                if (allAnchors.size <= 12) {
                    for (i in allAnchors.indices) {
                        for (j in i + 1 until allAnchors.size) {
                            if (allAnchors[j].clipIndex == allAnchors[i].clipIndex) continue
                            for (k in j + 1 until allAnchors.size) {
                                if (allAnchors[k].clipIndex == allAnchors[i].clipIndex ||
                                    allAnchors[k].clipIndex == allAnchors[j].clipIndex
                                ) continue
                                weightedOls(listOf(allAnchors[i], allAnchors[j], allAnchors[k]))?.first?.let(::addRate)
                            }
                        }
                    }
                }
                for (i in allAnchors.indices) {
                    for (j in i + 1 until allAnchors.size) {
                        val a1 = allAnchors[i]
                        val a2 = allAnchors[j]
                        if (a1.clipIndex == a2.clipIndex) continue
                        val ds = a2.subTime - a1.subTime
                        if (abs(ds) < 120.0) continue
                        addRate((a2.audioTime - a1.audioTime) / ds)
                    }
                }
            }
        }

        data class JointModel(
            val rate: Double,
            val offset: Double,
            val totalWeight: Double,
            val clipCount: Int,
            val span: Double,
            val maxResidual: Double,
            val score: Double,
        )

        val candidates = mutableListOf<JointModel>()
        for (rate in ratesToTest) {
            val isUnit = abs(rate - 1.0) < 0.0002
            val isStandard = rate in SubtitleAudioSyncEngine.STANDARD_RATES
            for (seed in allAnchors) {
                val seedOff = seed.audioTime - seed.subTime * rate
                val matchedPerClip = HashMap<Int, Pair<ClipHypothesis, Double>>()
                for (hyp in allAnchors) {
                    val residual = hyp.audioTime - (hyp.subTime * rate + seedOff)
                    if (abs(residual) <= if (isUnit) 1.25 else 1.40) {
                        val prev = matchedPerClip[hyp.clipIndex]
                        if (prev == null || hyp.weight > prev.first.weight) {
                            matchedPerClip[hyp.clipIndex] = hyp to (hyp.audioTime - hyp.subTime * rate)
                        }
                    }
                }
                if (matchedPerClip.size < 2) continue
                val matchedHyps = matchedPerClip.values.map { it.first }
                val span = matchedHyps.maxOf { it.audioTime } - matchedHyps.minOf { it.audioTime }
                if (requireWideClock && span < 45.0) continue
                val finalRate: Double
                val refinedOff: Double
                val maxRes: Double
                if (!isUnit && !isStandard) {
                    val ols = weightedOls(matchedHyps) ?: continue
                    finalRate = ols.first
                    refinedOff = ols.second
                    if (abs(finalRate - 1.0) < 0.0004) continue
                    maxRes = matchedHyps.maxOf { abs(it.audioTime - (it.subTime * finalRate + refinedOff)) }
                } else {
                    finalRate = rate
                    refinedOff = median(matchedPerClip.values.map { it.second })
                    maxRes = matchedPerClip.values.maxOf { abs(it.second - refinedOff) }
                }
                val totalW = matchedHyps.sumOf { it.weight }
                if (!isUnit) {
                    if (isStandard) {
                        // Standard FPS conversions (25/24, 24/23.976, etc.) require >= 3 agreeing clips
                        // spanning >= 180 s with tight residual <= 0.65 s.
                        if (matchedPerClip.size < 3 || span < 180.0 || maxRes > 0.65) continue
                    } else {
                        // Non-standard continuous slope requires either >= 4 clips over >= 300 s (<= 0.50 s)
                        // OR >= 3 strong clips spanning >= 600 s (10+ min, e.g. 0.9539 encode across a feature) with <= 0.75 s residual.
                        val threeClipLongSpanOk = matchedPerClip.size >= 3 &&
                            span >= 600.0 &&
                            maxRes <= 0.75 &&
                            totalW >= 28.0
                        val fourClipOk = matchedPerClip.size >= 4 && span >= 300.0 && maxRes <= 0.50
                        if (!threeClipLongSpanOk && !fourClipOk) continue
                    }
                } else {
                    if (maxRes > 0.85) continue
                }

                val ocBonus = when {
                    isUnit -> 4.0
                    isStandard -> 1.5
                    else -> 0.0
                }
                val modelScore = totalW + matchedPerClip.size * 5.0 + ocBonus - maxRes * 4.0
                candidates.add(JointModel(finalRate, refinedOff, totalW, matchedPerClip.size, span, maxRes, modelScore))
            }
        }

        val bestModel = candidates.maxByOrNull { it.score }
        if (bestModel != null) {
            val contradiction = strongFirsts.count { a ->
                abs(a.audioTime - (a.subTime * bestModel.rate + bestModel.offset)) > 1.8 && a.weight >= 14.0
            }
            if (contradiction == 0 || bestModel.clipCount >= contradiction * 2 && !hasCutDivergence) {
                val conf = (0.78 + min(0.20, bestModel.totalWeight / 120.0)).coerceIn(0.78, 0.98)
                return SyncResult(
                    status = SyncStatus.SYNCED,
                    correction = AudioSubtitleCorrection(
                        bestModel.offset,
                        bestModel.rate,
                        conf,
                        model = if (abs(bestModel.rate - 1.0) < 0.0002) "asr_fuzzy" else "asr_fuzzy_drift",
                    ),
                    reason = "asr_fuzzy_${bestModel.clipCount}clips",
                    windowsUsed = clips.size,
                    agreeingWindows = bestModel.clipCount,
                    score = min(0.98, bestModel.totalWeight / 30.0),
                    psr = 7.0,
                    margin = 0.30,
                )
            }
            onDebug?.invoke("best_contradicted r=${"%.5f".format(bestModel.rate)} off=${"%.2f".format(bestModel.offset)} c=${bestModel.clipCount} contra=$contradiction cut=$hasCutDivergence")
        } else {
            onDebug?.invoke("no_joint_model distinct=$distinctClipsCount rates=${ratesToTest.size} cut=$hasCutDivergence")
        }

        // 3b. Piecewise act-break alignment (commercial-break / recap cuts AND PAL/NTSC + scene-cut movies).
        val baseRate = run {
            val span = if (strongFirsts.size >= 2) {
                strongFirsts.maxOf { it.audioTime } - strongFirsts.minOf { it.audioTime }
            } else 0.0
            val ols = if (strongFirsts.size >= 3 && span >= 600.0) weightedOls(strongFirsts)?.first else null
            if (ols != null && abs(ols - 1.0) >= 0.015) {
                fun spreadFor(r: Double): Double {
                    val offs = strongFirsts.map { it.audioTime - it.subTime * r }
                    return offs.max() - offs.min()
                }
                val olsSpread = spreadFor(ols)
                val stdMatch = SubtitleAudioSyncEngine.STANDARD_RATES
                    .filter { it != 1.0 && abs(it - ols) <= 0.012 }
                    .minByOrNull { spreadFor(it) }
                if (stdMatch != null && spreadFor(stdMatch) <= olsSpread + 1.5) stdMatch else ols
            } else 1.0
        }
        val hasRateCutDivergence = baseRate != 1.0 && PiecewiseActBreakAligner.hasActBreakDivergence(
            strongSyncAnchors,
            minJumpSeconds = 0.75,
            minSpanSeconds = 25.0,
            baseRate = baseRate,
        )
        if (hasCutDivergence || hasRateCutDivergence) {
            val piecewise = PiecewiseActBreakAligner.solve(
                cues = cues,
                anchors = strongSyncAnchors,
                speechWindows = clips.mapNotNull { clip ->
                    val start = clip.firstOrNull()?.start ?: return@mapNotNull null
                    val end = clip.lastOrNull()?.end ?: return@mapNotNull null
                    val bins = ((end - start + 0.5) * SPEECH_HZ).toInt().coerceIn(SPEECH_HZ, SPEECH_HZ * 60)
                    val arr = DoubleArray(bins)
                    for (w in clip) {
                        if (!w.start.isFinite() || !w.end.isFinite() || w.end <= w.start) continue
                        val from = floor((w.start - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                        val to = ceil((w.end - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                        for (b in from until to) arr[b] = 1.0
                    }
                    SpeechWindow(start, arr)
                },
                baseRate = baseRate,
            )
            if (piecewise != null) {
                return SyncResult(
                    status = SyncStatus.SYNCED,
                    correction = piecewise,
                    reason = "piecewise_${piecewise.regions.size}acts",
                    windowsUsed = clips.size,
                    agreeingWindows = strongSyncAnchors.size,
                    score = 0.86,
                    psr = 6.8,
                    margin = 0.25,
                )
            }
        }

        // 4. Playhead-local cut rescue (e.g. broadcast cut between distant acts): use unmistakable local anchor.
        val local = if (currentPositionSeconds.isFinite()) {
            strongFirsts.minBy { abs(it.audioTime - currentPositionSeconds) }
        } else strongFirsts.maxBy { it.weight }
        if (local.matchedWords >= 5 && local.contentWords >= 2 && local.weight >= 14.0 && local.uniquenessRatio >= 1.55) {
            return SyncResult(
                status = SyncStatus.SYNCED,
                correction = AudioSubtitleCorrection(local.offset, 1.0, 0.80, model = "asr_fuzzy_local"),
                reason = "asr_fuzzy_local",
                windowsUsed = clips.size,
                agreeingWindows = 1,
                score = 0.85,
                psr = 6.0,
                margin = 0.25,
                isLocalSceneOnly = true,
            )
        }
        return null
    }

    /**
     * Engine W2: Align any target-language subtitle [targetCues] onto a Whisper-verified
     * spoken-language reference [referenceCues] whose own audio alignment is [refToAudio].
     * Handles split/merged translations AND 25fps/24fps/23.976fps differences reliably
     * because reference speech windows have zero music/choir pollution.
     */
    fun alignSubtitleToReference(
        targetCues: List<SubtitleCue>,
        referenceCues: List<SubtitleCue>,
        refToAudio: AudioSubtitleCorrection,
        cancelled: () -> Unit = {},
    ): SyncResult? {
        if (targetCues.size < 4 || referenceCues.size < 8) return null
        cancelled()

        val targetToRef: AudioSubtitleCorrection = TranslatedSubtitleSync.prepare(targetCues, referenceCues, cancelled)
            ?.targetToReference
            ?: run {
                val refIntervals = SubtitleSpeechTimeline.sanitizeDialogueIntervals(referenceCues)
                if (refIntervals.size < 6) return null
                val firstT = refIntervals.first().startSeconds
                val lastT = refIntervals.last().endSeconds
                val refSpan = lastT - firstT
                if (refSpan < 40.0) return null

                // Sample up to 14 noiseless 40 s dialogue windows centered around actual cue clusters in refCues.
                val winSec = 40.0
                val bins = (winSec * SPEECH_HZ).roundToInt()
                val step = max(1, refIntervals.size / 14)
                val refWindows = mutableListOf<SpeechWindow>()
                for (anchorIdx in refIntervals.indices step step) {
                    val start = (refIntervals[anchorIdx].startSeconds - 2.0).coerceAtLeast(firstT)
                    if (refWindows.any { abs(it.start - start) < winSec * 0.75 }) continue
                    val raw = DoubleArray(bins)
                    val end = start + winSec
                    for (c in refIntervals) {
                        if (c.endSeconds <= start) continue
                        if (c.startSeconds >= end) break
                        val f = floor((c.startSeconds - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                        val t = ceil((c.endSeconds - start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                        for (b in f until t) raw[b] = 1.0
                    }
                    val active = raw.count { it > 0.5 }
                    if (active in (2 * SPEECH_HZ)..(bins - 2 * SPEECH_HZ)) {
                        refWindows.add(SpeechWindow(start, raw))
                    }
                    if (refWindows.size >= 14) break
                }
                if (refWindows.size < 3) return null

                val sync = SubtitleAudioSyncEngine.align(
                    SyncRequest(
                        cues = targetCues,
                        windows = refWindows,
                        mediaDurationSeconds = lastT + 10.0,
                        maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                        allowLocalSceneFallback = false,
                        requireWideSpan = refSpan >= 180.0 && refWindows.size >= 4,
                    ),
                    cancelled = cancelled,
                )
                sync.takeIf { it.status == SyncStatus.SYNCED }?.correction ?: return null
            }

        if (refToAudio.regions.isEmpty()) {
            val composed = composeSubtitleClocks(targetToRef, refToAudio) ?: return null
            return SyncResult(
                status = SyncStatus.SYNCED,
                correction = composed.copy(model = "verified_translation"),
                reason = "asr_verified_ref_bridge",
                windowsUsed = 1,
                agreeingWindows = 1,
                score = composed.confidence,
                psr = 7.0,
                margin = 0.30,
            )
        }
        if (targetToRef.regions.isNotEmpty()) return null
        val composedRate = targetToRef.rate * refToAudio.rate
        if (composedRate !in 0.9..1.1) return null
        val mapped = linkedMapOf<Int, Double>()
        for (refReg in refToAudio.regions.sortedBy { it.firstCue }) {
            val composedOff = targetToRef.offset * refToAudio.rate + refReg.offset
            if (composedOff !in -600.0..600.0) return null
            val targetIdx = if (refReg.firstCue <= 0) {
                0
            } else {
                val refCutSec = referenceCues.getOrNull(refReg.firstCue)?.startSeconds ?: continue
                targetCues.indexOfFirst { it.startSeconds * targetToRef.rate + targetToRef.offset >= refCutSec - 0.05 }
                    .takeIf { it >= 0 } ?: continue
            }
            mapped[targetIdx] = composedOff
        }
        if (0 !in mapped) {
            val fallbackOff = targetToRef.offset * refToAudio.rate + refToAudio.offset
            if (fallbackOff !in -600.0..600.0) return null
            mapped[0] = fallbackOff
        }
        val mappedRegions = mapped.entries
            .sortedBy { it.key }
            .map { TimingRegion(it.key, it.value) }
        if (mappedRegions.isEmpty()) return null
        val confidence = min(targetToRef.confidence, refToAudio.confidence)
        return SyncResult(
            status = SyncStatus.SYNCED,
            correction = AudioSubtitleCorrection(
                offset = mappedRegions.first().offset,
                rate = composedRate,
                confidence = confidence,
                regions = if (mappedRegions.size >= 2) mappedRegions else emptyList(),
                model = "verified_translation_piecewise",
            ),
            reason = "asr_verified_ref_bridge",
            windowsUsed = 1,
            agreeingWindows = 1,
            score = confidence,
            psr = 7.0,
            margin = 0.30,
        )
    }

    /**
     * Engine W3: Rasterize clean Whisper spoken word timestamps into pure speech-only [SpeechWindow]s.
     * Strips background music, singing choirs, and score that fool neural VAD.
     */
    fun whisperSpeechWindows(
        clips: List<PlayedDialoguePcm>,
        recognizedWords: List<List<HeardWord>>,
    ): List<SpeechWindow> {
        val result = mutableListOf<SpeechWindow>()
        for (idx in clips.indices) {
            val clip = clips[idx]
            val words = recognizedWords.getOrNull(idx) ?: continue
            if (words.isEmpty() || clip.frames.isEmpty()) continue
            val bins = clip.frames.size
            val speech = DoubleArray(bins)
            for (w in words) {
                if (!w.start.isFinite() || !w.end.isFinite() || w.end <= w.start) continue
                val from = floor((w.start - 0.04 - clip.start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                val to = ceil((w.end + 0.06 - clip.start) * SPEECH_HZ).toInt().coerceIn(0, bins)
                for (b in from until to) speech[b] = 1.0
            }
            val active = speech.count { it > 0.5 }
            if (active in (SPEECH_HZ / 2)..(bins - SPEECH_HZ / 2)) {
                result.add(SpeechWindow(clip.start, speech))
            }
        }
        return result
    }
}
