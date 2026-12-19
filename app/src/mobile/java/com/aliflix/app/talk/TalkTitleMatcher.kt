package com.aliflix.app.talk

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin, multilingual-safe phonetic and fuzzy title matcher so accented,
 * imperfectly pronounced, partial, or ASR-mangled spoken references still
 * resolve cleanly to visible, recent, or catalogue titles.
 */
internal object TalkTitleMatcher {
    private val leadingArticles = Regex("^(?:the|a|an|le|la|les|der|die|das|el|los|las|il|lo|un|una|ein|eine)\\s+")
    private val trailingYear = Regex("\\s*\\(?(?:18|19|20)\\d{2}\\)?$")
    private val nonWord = Regex("[^\\p{L}\\p{N}\\s]")
    private val whitespace = Regex("\\s+")

    private val genericPhrases = setOf(
        "the", "a", "an", "it", "its", "this", "that", "these", "those", "they", "them",
        "one", "ones", "movie", "movies", "film", "films", "series", "show", "shows",
        "title", "titles", "poster", "posters", "card", "cards", "screen", "something",
        "anything", "everything", "nothing", "good", "great", "best", "more", "other",
        "different", "another", "first", "second", "third", "fourth", "fifth", "last",
        "about", "tell", "me", "what", "is", "are", "was", "were", "who", "where", "when",
        "why", "how", "can", "could", "would", "should", "you", "your", "please", "play",
        "open", "watch", "show", "explain", "mean", "called", "named", "like", "with",
        "from", "for", "and", "or", "but", "not", "yes", "no", "ok", "okay", "sure",
        "capital", "france", "paris", "weather", "time", "today", "tomorrow", "hello", "hi",
        "darker", "brighter", "louder", "quieter", "faster", "slower", "joke", "jokes",
        "pause", "resume", "stop", "skip", "seek", "video", "audio", "sound", "volume",
        "brightness", "subtitle", "subtitles", "german", "english", "arabic", "french", "spanish",
        "make", "give", "find", "turn", "switch",
        "the movie", "the film", "the series", "the show", "that movie", "that film",
        "that series", "this movie", "this film", "this series", "that one", "this one",
        "tell me", "tell me about", "what is", "what about", "show me", "open the",
        "play the", "the one called", "the one", "some movies", "some films", "some shows",
        "each one", "all of them", "every one", "similar to", "more like",
    )

    private val stopWords = setOf(
        "the", "a", "an", "of", "in", "on", "at", "to", "for", "with", "by", "from", "as",
        "is", "are", "was", "were", "be", "been", "being", "it", "its", "this", "that",
        "these", "those", "and", "or", "but", "if", "so", "me", "my", "you", "your",
        "we", "our", "they", "them", "their", "he", "she", "him", "her", "tell", "about",
        "what", "who", "where", "when", "why", "how", "can", "could", "would", "should",
        "do", "does", "did", "have", "has", "had", "just", "very", "really", "please",
        "more", "some", "any", "one", "ones", "movie", "film", "show", "series", "poster",
        "card", "called", "named", "like", "play", "open", "watch", "explain", "describe",
        "mean", "ending", "plot", "story", "der", "die", "das", "ein", "eine", "und",
        "oder", "ist", "war", "was", "wer", "wie", "wo", "wann", "warum", "über", "mir",
        "erzähl", "sag", "zeig", "bitte", "den", "dem", "des",
        "um", "uh", "uhh", "erm", "hmm", "wait", "hey", "well", "actually",
    )

    private val leadInPatterns = listOf(
        Regex("(?i)^(?:(?:um|uh|uhh|erm|hmm|well|like|wait|hey|so|okay|ok|actually)\\s+)+"),
        Regex("(?i)^(?:can you |could you |would you |please )*(?:tell me (?:more )?about|what(?:'s| is| about)|how about|explain|describe|talk about|open|play|watch|start|show me|focus on|pick|choose|save|favorite|favourite|add|remove|erzähl mir (?:mehr )?(?:über|von)|was ist|spiel|öffne|zeig mir|أخبرني عن|حدثني عن|ما هو|شغل|افتح)\\s+"),
        Regex("(?i)^(?:the (?:one|movie|film|series|show) (?:called|named|titled)|the (?:movie|film|series|show))\\s+"),
    )

    private val trailingNoisePatterns = listOf(
        Regex("(?i)\\s+(?:please|on screen|right now|tonight|movie|film|series|show|poster|card|bitte|من فضلك)[.!?،\"'»)]*$"),
        Regex("[.!?،,:;\"'»)]+$"),
    )

    /** NFKD diacritic fold, lowercased, without trailing year or leading article. */
    fun normalizeTitle(value: String): String {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace(trailingYear, "")
            .replace(nonWord, " ")
            .replace(whitespace, " ")
            .trim()
        return folded.replace(leadingArticles, "").trim()
    }

    /** Metaphone-inspired consonant and accent skeleton for phonetic matching. */
    fun phoneticSkeleton(value: String): String {
        val clean = normalizeTitle(value).replace(" ", "")
        if (clean.isEmpty()) return ""
        val out = StringBuilder(clean.length)
        var i = 0
        while (i < clean.length) {
            val c = clean[i]
            val next = clean.getOrNull(i + 1)
            val next2 = clean.getOrNull(i + 2)
            when {
                // Non-Latin scripts (Arabic, CJK, Cyrillic, etc.) preserve base letters directly.
                c.code > 127 -> {
                    out.append(c)
                    i++
                }
                c == 's' && next == 'c' && next2 == 'h' -> {
                    out.append('s'); i += 3
                }
                c == 's' && next == 'h' -> {
                    out.append('s'); i += 2
                }
                c == 'z' && next == 'h' -> {
                    out.append('s'); i += 2
                }
                c == 'p' && next == 'h' -> {
                    out.append('f'); i += 2
                }
                c == 't' && next == 'h' -> {
                    out.append('t'); i += 2
                }
                c == 'c' && next == 'h' -> {
                    out.append('k'); i += 2
                }
                c == 'c' && next == 'k' -> {
                    out.append('k'); i += 2
                }
                c == 'c' && (next == 'e' || next == 'i' || next == 'y') -> {
                    out.append('s'); i++
                }
                c == 'c' || c == 'q' || c == 'k' -> {
                    out.append('k'); i++
                }
                c == 'x' -> {
                    out.append("ks"); i++
                }
                c == 'v' || c == 'w' -> {
                    out.append('f'); i++
                }
                c == 'z' -> {
                    out.append('s'); i++
                }
                c == 'p' -> {
                    out.append('b'); i++
                }
                c == 'd' -> {
                    out.append('t'); i++
                }
                c == 'j' -> {
                    out.append('j'); i++
                }
                c == 'g' && (next == 'e' || next == 'i' || next == 'y') -> {
                    out.append('j'); i++
                }
                c == 'g' && next == 'h' -> {
                    i += 2
                }
                c == 'h' -> {
                    // Drop silent h; keep only word-initial h.
                    if (i == 0) out.append('h')
                    i++
                }
                c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u' || c == 'y' -> {
                    // Collapse vowel runs to one marker so "ex makina" and "ex machina" align.
                    if (out.isEmpty() || out.last() != 'a') out.append('a')
                    i++
                }
                c.isLetterOrDigit() -> {
                    out.append(c); i++
                }
                else -> i++
            }
        }
        // Collapse consecutive duplicate characters.
        val collapsed = StringBuilder(out.length)
        for (ch in out) {
            if (collapsed.isEmpty() || collapsed.last() != ch) collapsed.append(ch)
        }
        return collapsed.toString()
    }

    /** Alternate skeleton mapping `ch` -> `s` (French/Arabic-accented pronunciations like "machine" or "machina"). */
    private fun phoneticSkeletonAlt(value: String): String {
        val clean = normalizeTitle(value).replace(" ", "")
        return phoneticSkeleton(clean.replace("ch", "sh").replace("tio", "so").replace("sio", "so").replace("x", "ks"))
    }

    /** Returns similarity in [0.0, 1.0]. */
    fun scoreTitleSimilarity(query: String, candidateTitle: String): Double {
        val qNorm = normalizeTitle(query)
        val cNorm = normalizeTitle(candidateTitle)
        if (qNorm.isEmpty() || cNorm.isEmpty()) return 0.0
        val qCompact = qNorm.replace(" ", "")
        val cCompact = cNorm.replace(" ", "")
        if (qCompact == cCompact) return 1.0
        if (qCompact.length < 3 || cCompact.length < 2) return 0.0

        val charSim = normalizedLevenshtein(qCompact, cCompact)
        val qSkel = phoneticSkeleton(qNorm)
        val cSkel = phoneticSkeleton(cNorm)
        val cSkelAlt = phoneticSkeletonAlt(candidateTitle)
        val qSkelAlt = phoneticSkeletonAlt(query)
        val phoneticSim = max(
            max(normalizedLevenshtein(qSkel, cSkel), normalizedLevenshtein(qSkel, cSkelAlt)),
            max(normalizedLevenshtein(qSkelAlt, cSkel), normalizedLevenshtein(qSkelAlt, cSkelAlt)),
        )
        val dice = bigramDice(qCompact, cCompact)
        val qTokens = qNorm.split(' ').filter { it.length >= 2 }
        val cTokens = cNorm.split(' ').filter { it.length >= 2 }

        // Token-level phonetic/edit match handles reordered, partial, or split pronunciations ("in sepshon" -> "inception", "mulholland" -> "mulholland drive", "makina" -> "ex machina").
        val partialBonus = when {
            qTokens.size == 1 && qTokens[0].length >= 5 &&
                qTokens[0] !in stopWords && qTokens[0] !in genericPhrases &&
                cTokens.size >= 2 -> {
                val qt = qTokens[0]
                val qTokenSkel = phoneticSkeleton(qt)
                val qTokenSkelAlt = phoneticSkeletonAlt(qt)
                val matchesToken: (String) -> Boolean = { ct ->
                    ct.length >= 4 && ct !in stopWords && (
                        ct == qt ||
                            ct.startsWith(qt) ||
                            (qt.length >= 6 && ct.endsWith(qt)) ||
                            normalizedLevenshtein(qt, ct) >= 0.76 ||
                            (max(normalizedLevenshtein(qTokenSkel, phoneticSkeleton(ct)), normalizedLevenshtein(qTokenSkelAlt, phoneticSkeletonAlt(ct))) >= 0.85 &&
                                (normalizedLevenshtein(qt, ct) >= 0.40 || bigramDice(qt, ct) >= 0.30))
                        )
                }
                when {
                    cTokens.first().let(matchesToken) -> 0.78
                    cTokens.any(matchesToken) -> 0.75
                    else -> 0.0
                }
            }
            qTokens.size >= 2 && cTokens.size >= 2 -> {
                val matched = qTokens.count { qt ->
                    cTokens.any { ct ->
                        qt == ct ||
                            (qt.length >= 3 && normalizedLevenshtein(qt, ct) >= 0.72) ||
                            (qt.length >= 3 && normalizedLevenshtein(phoneticSkeleton(qt), phoneticSkeleton(ct)) >= 0.75)
                    }
                }
                val ratio = matched.toDouble() / max(qTokens.size, cTokens.size)
                val queryCoverage = matched.toDouble() / qTokens.size
                if (queryCoverage >= 0.99 && matched >= 2) max(0.80, ratio) else ratio * 0.92
            }
            else -> 0.0
        }

        // Prefix/contains check only for substantial tokens to avoid short-word false hits.
        val prefixSim = if (qCompact.length >= 5 && (cCompact.startsWith(qCompact) || qCompact.startsWith(cCompact))) {
            0.76 * (min(qCompact.length, cCompact.length).toDouble() / max(qCompact.length, cCompact.length)).coerceAtLeast(0.55)
        } else 0.0

        // Require minimal orthographic or bigram grounding so coincidental consonant skeletons
        // (e.g. "question" vs "choice") never trigger false fuzzy title matches.
        val phoneticBoost = if (charSim >= 0.35 || dice >= 0.25) phoneticSim * 0.94 else 0.0
        val blended = max(
            charSim * 0.42 + phoneticSim * 0.40 + dice * 0.18,
            max(phoneticBoost, max(partialBonus, prefixSim)),
        )
        return blended.coerceIn(0.0, 1.0)
    }

    /**
     * Find the single best matching card from [pool], preferring [visibleKeys] then [groupKeys].
     */
    fun matchBestCard(
        query: String,
        pool: List<TalkTitleCard>,
        visibleKeys: Set<String> = emptySet(),
        groupKeys: Set<String> = emptySet(),
    ): TalkTitleCard? {
        if (pool.isEmpty()) return null
        val cleaned = normalizeTitle(query)
        if (cleaned.replace(" ", "").length < 3 || cleaned in genericPhrases) return null
        val queryTokens = cleaned.split(' ').filter { it.isNotBlank() }
        if (queryTokens.all { it in stopWords || it in genericPhrases }) return null

        data class Scored(val card: TalkTitleCard, val raw: Double, val ranked: Double)

        val scored = pool.distinctBy { it.key }.map { card ->
            val bestRaw = listOfNotNull(card.title, card.originalTitle)
                .distinct()
                .maxOfOrNull { title -> scoreTitleSimilarity(cleaned, title) } ?: 0.0
            val priorityBoost = when (card.key) {
                in visibleKeys -> 0.04
                in groupKeys -> 0.02
                else -> 0.0
            }
            Scored(card, bestRaw, (bestRaw + priorityBoost).coerceAtMost(1.04))
        }.sortedByDescending { it.ranked }

        val top = scored.firstOrNull() ?: return null
        val runnerUpRaw = scored.getOrNull(1)?.raw ?: 0.0
        val onScreen = top.card.key in visibleKeys || top.card.key in groupKeys
        val threshold = if (onScreen) 0.65 else 0.72
        if (top.raw < threshold) return null
        if (top.raw < 0.78 && scored.size > 1 && top.raw - runnerUpRaw < 0.12) return null
        return top.card
    }

    /**
     * Scans conversational speech (n-grams + stripped lead-ins) to recover 1..2 fuzzily
     * referenced titles from [visible], [group], or [known].
     */
    fun findFuzzyReferences(
        question: String,
        visible: List<TalkTitleCard>,
        group: List<TalkTitleCard>,
        known: List<TalkTitleCard>,
    ): List<TalkTitleCard> {
        val visibleKeys = visible.map { it.key }.toSet()
        val groupKeys = group.map { it.key }.toSet()
        val priorityPool = (visible + group).distinctBy { it.key }
        val fullPool = (priorityPool + known).distinctBy { it.key }
        if (fullPool.isEmpty()) return emptyList()

        val lowered = Normalizer.normalize(question, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace(nonWord, " ")
            .replace(whitespace, " ")
            .trim()
        if (lowered.length < 3 || lowered in genericPhrases) return emptyList()

        val candidates = linkedSetOf<String>()
        // 1) Stripped conversational clause (e.g., "tell me about ex makina" -> "ex makina").
        var stripped = lowered
        for (pattern in leadInPatterns) stripped = stripped.replace(pattern, "")
        for (pattern in trailingNoisePatterns) stripped = stripped.replace(pattern, "")
        stripped = stripped.trim()
        if (stripped.length >= 3 && stripped !in genericPhrases) candidates.add(stripped)

        // 2) Full question if short.
        val tokens = lowered.split(' ').filter { it.isNotBlank() }
        if (tokens.size in 1..4) candidates.add(lowered)

        // 3) 1..5 word n-grams, skipping pure stop-word spans and tiny words.
        val maxN = min(5, tokens.size)
        for (n in maxN downTo 1) {
            for (start in 0..(tokens.size - n)) {
                val slice = tokens.subList(start, start + n)
                if (slice.all { it in stopWords || it in genericPhrases }) continue
                if (n >= 2 && (slice.first() in stopWords || slice.last() in stopWords)) continue
                if (n == 1 && (slice[0].length < 4 || slice[0] in stopWords || slice[0] in genericPhrases)) continue
                if (n == 1 && tokens.size >= 3 && slice[0].length < 5 && priorityPool.none {
                        val t = normalizeTitle(it.title)
                        t == slice[0] || normalizeTitle(it.originalTitle.orEmpty()) == slice[0]
                    }
                ) continue
                val phrase = slice.joinToString(" ").trim()
                if (phrase.replace(" ", "").length >= 4 && phrase !in genericPhrases) {
                    candidates.add(phrase)
                }
            }
        }

        // First search visible/group cards strictly, then fall back to known cards with a tighter bar.
        val matches = linkedMapOf<String, Pair<TalkTitleCard, Double>>()
        for (phrase in candidates) {
            val hit = if (priorityPool.isNotEmpty()) {
                matchBestCard(phrase, priorityPool, visibleKeys, groupKeys)
            } else null
            if (hit != null) {
                val score = listOfNotNull(hit.title, hit.originalTitle).maxOf { scoreTitleSimilarity(phrase, it) }
                val minScore = if (phrase == stripped || phrase == lowered) 0.65 else 0.72
                if (score >= minScore && (matches[hit.key]?.second ?: 0.0) < score) {
                    matches[hit.key] = hit to score
                }
            }
        }
        if (matches.isNotEmpty()) {
            val sorted = matches.values.sortedByDescending { it.second }
            val bestScore = sorted.first().second
            return sorted.filter { it.second >= bestScore - 0.08 }.take(2).map { it.first }
        }

        // Fallback to older known cards with a higher threshold to avoid spurious hits.
        for (phrase in listOfNotNull(stripped.takeIf { it.length >= 4 }, lowered.takeIf { tokens.size in 1..4 })) {
            val hit = matchBestCard(phrase, fullPool, visibleKeys, groupKeys) ?: continue
            val score = listOfNotNull(hit.title, hit.originalTitle).maxOf { scoreTitleSimilarity(phrase, it) }
            if (score >= 0.78) return listOf(hit)
        }
        return emptyList()
    }

    private fun normalizedLevenshtein(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen).coerceIn(0.0, 1.0)
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = min(min(curr[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    private fun bigramDice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val bigramsA = HashMap<String, Int>(a.length)
        for (i in 0 until a.length - 1) {
            val bg = a.substring(i, i + 2)
            bigramsA[bg] = (bigramsA[bg] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until b.length - 1) {
            val bg = b.substring(i, i + 2)
            val count = bigramsA[bg] ?: 0
            if (count > 0) {
                overlap++
                bigramsA[bg] = count - 1
            }
        }
        return (2.0 * overlap) / ((a.length - 1) + (b.length - 1))
    }
}
