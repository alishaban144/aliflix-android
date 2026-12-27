package com.aliflix.app.data

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

/**
 * In-memory, sub-3 ms as-you-type search corpus seeded from Home rails, Library,
 * and previously returned search results. Surfaces instant hits while the edge
 * Worker call is debouncing or in flight — zero blank-screen flicker.
 */
class LocalInstantSearchIndex(private val maxCachedItems: Int = 400) {
    private val lock = Any()
    private val learned = LinkedHashMap<String, Media>(128, 0.75f, true)

    fun record(items: List<Media>) {
        if (items.isEmpty()) return
        synchronized(lock) {
            for (item in items) {
                if (item.id <= 0 || item.title.isBlank()) continue
                learned[item.key] = item
                if (learned.size > maxCachedItems) {
                    val eldest = learned.keys.firstOrNull()
                    if (eldest != null) learned.remove(eldest)
                }
            }
        }
    }

    fun search(query: String, filter: String, extraCorpus: List<Media> = emptyList(), limit: Int = 24): List<Media> {
        val normQ = normalize(query)
        if (normQ.isEmpty()) return emptyList()
        val strippedQ = stripArticle(normQ)
        val compactQ = strippedQ.replace(" ", "")
        val aliasTarget = ALIASES[normQ] ?: ALIASES[compactQ]
        val qTokens = strippedQ.split(' ').filter { it.isNotEmpty() }

        val snapshot = synchronized(lock) {
            if (extraCorpus.isEmpty()) learned.values.toList()
            else {
                val merged = LinkedHashMap<String, Media>(learned.size + extraCorpus.size)
                for (item in learned.values) merged[item.key] = item
                for (item in extraCorpus) {
                    if (item.id > 0 && item.title.isNotBlank()) merged[item.key] = item
                }
                merged.values.toList()
            }
        }

        val minThreshold = if (normQ.length == 1) 0.90 else 0.68
        val scored = ArrayList<Pair<Media, Double>>()
        for (item in snapshot) {
            if (!matchesFilter(item, filter)) continue
            val tNorm = normalize(item.title)
            val oNorm = normalize(item.originalTitle)
            val primaryScore = scoreTitle(normQ, strippedQ, compactQ, aliasTarget, qTokens, tNorm)
            val origScore = if (oNorm.isNotEmpty() && oNorm != tNorm) {
                scoreTitle(normQ, strippedQ, compactQ, aliasTarget, qTokens, oNorm)
            } else 0.0
            val best = maxOf(primaryScore, origScore)
            if (best >= minThreshold) {
                scored += item to best
            }
        }
        if (scored.isEmpty()) return emptyList()
        val preRanked = scored
            .sortedWith(compareByDescending<Pair<Media, Double>> { it.second }.thenByDescending { it.first.tmdbVoteCount ?: 0 })
            .take(limit)
            .map { it.first }
        return if (normQ.length == 1) preRanked else SearchRanker.rank(aliasTarget ?: query, preRanked)
    }

    fun suggest(query: String, filter: String, extraCorpus: List<Media> = emptyList(), limit: Int = 6): List<String> {
        val normQ = normalize(query)
        if (normQ.isEmpty()) return emptyList()
        val strippedQ = stripArticle(normQ)
        val compactQ = strippedQ.replace(" ", "")
        val aliasTarget = ALIASES[normQ] ?: ALIASES[compactQ]
        val qTokens = strippedQ.split(' ').filter { it.isNotEmpty() }
        val minThreshold = if (normQ.length == 1) 0.90 else 0.70

        val snapshot = synchronized(lock) {
            val merged = LinkedHashMap<String, Media>(learned.size + extraCorpus.size)
            for (item in extraCorpus) if (item.id > 0 && item.title.isNotBlank()) merged[item.key] = item
            for (item in learned.values) if (item.id > 0 && item.title.isNotBlank()) merged[item.key] = item
            merged.values.toList()
        }

        val candidates = LinkedHashMap<String, Pair<String, Double>>()
        for (item in snapshot) {
            if (!matchesFilter(item, filter)) continue
            val tNorm = normalize(item.title)
            val key = stripArticle(tNorm)
            if (key.isEmpty() || key == strippedQ) continue
            val score = scoreTitle(normQ, strippedQ, compactQ, aliasTarget, qTokens, tNorm)
            if (score < minThreshold) continue
            val popBoost = kotlin.math.log10(((item.tmdbVoteCount ?: 0) + 10).toDouble()) * 3.0
            val total = score * 100.0 + popBoost
            val prev = candidates[key]
            if (prev == null || total > prev.second) {
                candidates[key] = item.title to total
            }
        }
        return candidates.values
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    private fun matchesFilter(item: Media, filter: String): Boolean = when (filter) {
        "Movies" -> item.type == MediaType.MOVIE
        "Series" -> item.type == MediaType.TV
        "People" -> false
        else -> true
    }

    private fun scoreTitle(
        qNorm: String,
        qStripped: String,
        qCompact: String,
        aliasTarget: String?,
        qTokens: List<String>,
        tNorm: String,
    ): Double {
        if (tNorm.isEmpty()) return 0.0
        val tStripped = stripArticle(tNorm)
        val tCompact = tStripped.replace(" ", "")
        if (qNorm == tNorm || qStripped == tStripped || qCompact == tCompact) return 1.0
        if (aliasTarget != null && (tStripped == aliasTarget || tStripped.startsWith(aliasTarget))) return 0.96
        if (tStripped.startsWith(qStripped) || tNorm.startsWith(qNorm)) return 0.92
        if (qStripped.length == 1) return 0.0
        if (tCompact.startsWith(qCompact) && qCompact.length >= 3) return 0.89
        if (qStripped.length >= 3 && tStripped.contains(" $qStripped")) return 0.84

        if (qStripped.length >= 4) {
            val tTokens = tStripped.split(' ').filter { it.isNotEmpty() }
            if (tTokens.isNotEmpty() && qTokens.isNotEmpty()) {
                var sum = 0.0
                var hits = 0
                for (qt in qTokens) {
                    val s = bestTokenScore(qt, tTokens)
                    sum += s
                    if (s >= 0.7) hits++
                }
                if (hits == qTokens.size) {
                    return (sum / qTokens.size) * 0.92
                }
            }
            val fullDist = TypoTolerantTitleSearch.distance(qStripped, tStripped)
            val maxLen = maxOf(qStripped.length, tStripped.length)
            val fullSim = 1.0 - fullDist.toDouble() / maxLen
            if (fullDist <= 2 && fullSim >= 0.7) return fullSim * 0.9
        }
        return 0.0
    }

    private fun bestTokenScore(qt: String, tTokens: List<String>): Double {
        var best = 0.0
        val qPhon = phoneticKey(qt)
        for (tt in tTokens) {
            if (qt == tt) return 1.0
            if (qt.length >= 2 && tt.startsWith(qt)) { best = maxOf(best, 0.88); continue }
            if (qt.trimEnd('s') == tt.trimEnd('s') && qt.length >= 3) { best = maxOf(best, 0.95); continue }
            if (qt.length >= 3 && tt.length >= 3 && qPhon.isNotEmpty() && qPhon == phoneticKey(tt)) {
                best = maxOf(best, 0.88)
                continue
            }
            if (qt.length >= 4 && tt.length >= 4) {
                val d = TypoTolerantTitleSearch.distance(qt, tt)
                val maxLen = maxOf(qt.length, tt.length)
                if (d <= 2 && 1.0 - d.toDouble() / maxLen >= 0.6) {
                    best = maxOf(best, 1.0 - d.toDouble() / maxLen)
                } else if (tt.length > qt.length && TypoTolerantTitleSearch.distance(qt, tt.take(qt.length)) <= 1) {
                    best = maxOf(best, 0.80)
                }
            }
        }
        return min(1.0, best)
    }

    private fun phoneticKey(raw: String): String =
        raw.replace("ph", "f")
            .replace("gh", "")
            .replace(Regex("^kn"), "n")
            .replace(Regex("^wr"), "r")
            .replace("ck", "k")
            .replace("qu", "kw")
            .replace("c", "k")
            .replace("y", "i")
            .replace(Regex("e$"), "")
            .replace(Regex("(.)\\1+"), "$1")

    private fun normalize(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKD)
            .replace(DIACRITICS_RE, "")
            .lowercase(Locale.ROOT)
            .replace(APOSTROPHE_RE, "")
            .replace(NON_ALNUM_RE, " ")
            .replace(SPACES_RE, " ")
            .trim()

    private fun stripArticle(norm: String): String = norm.replace(LEADING_ARTICLE_RE, "").trim()

    private companion object {
        val DIACRITICS_RE = Regex("\\p{M}+")
        val APOSTROPHE_RE = Regex("['’‘`]")
        val NON_ALNUM_RE = Regex("[^\\p{L}\\p{N}]+")
        val SPACES_RE = Regex("\\s+")
        val LEADING_ARTICLE_RE = Regex("^(the|an|a|der|die|das|le|la|les|el|los|las)\\s+")
        val ALIASES = mapOf(
            "lotr" to "lord of the rings",
            "got" to "game of thrones",
            "hotd" to "house of the dragon",
            "tlou" to "last of us",
            "himym" to "how i met your mother",
            "tbbt" to "big bang theory",
            "bb" to "breaking bad",
            "bcs" to "better call saul",
            "aot" to "attack on titan",
            "jjk" to "jujutsu kaisen",
            "mha" to "my hero academia",
            "hp" to "harry potter",
            "potc" to "pirates of the caribbean",
            "tdk" to "dark knight",
            "mib" to "men in black",
            "spiderman" to "spider man",
            "fantastic" to "fantastic",
            "spideman" to "spider man",
            "xmen" to "x men",
        )
    }
}
