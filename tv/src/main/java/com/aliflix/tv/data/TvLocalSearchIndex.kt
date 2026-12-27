package com.aliflix.tv.data

import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

/**
 * Fast (< 2 ms) on-TV prefix, acronym, alias, and typo-tolerant search & autocomplete index.
 * Seeded from Home rails, user's My Space library, previously returned results, and a compact
 * curated list of iconic movies/series/2025-2027 releases so 1-char and 2-char D-pad input
 * shows genuine title suggestions and poster cards immediately before the Worker responds.
 */
class TvLocalSearchIndex(private val maxCachedItems: Int = 400) {
    private val lock = Any()
    private val learned = LinkedHashMap<String, TvMedia>(128, 0.75f, true)

    fun record(items: List<TvMedia>) {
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

    fun search(
        query: String,
        typeFilter: String,
        extraCorpus: List<TvMedia> = emptyList(),
        limit: Int = 24,
    ): List<TvMedia> {
        val normQ = normalize(query)
        if (normQ.isEmpty()) return emptyList()
        val strippedQ = stripArticle(normQ)
        val compactQ = strippedQ.replace(" ", "")
        val aliasTarget = ALIASES[normQ] ?: ALIASES[compactQ]
        val qTokens = strippedQ.split(' ').filter { it.isNotEmpty() }

        val snapshot = synchronized(lock) {
            val merged = LinkedHashMap<String, TvMedia>(learned.size + extraCorpus.size)
            for (item in extraCorpus) {
                if (item.id > 0 && item.title.isNotBlank()) merged[item.key] = item
            }
            for (item in learned.values) {
                if (item.id > 0 && item.title.isNotBlank()) merged[item.key] = item
            }
            merged.values.toList()
        }

        val scored = ArrayList<Pair<TvMedia, Double>>()
        for (item in snapshot) {
            if (!matchesType(item, typeFilter)) continue
            val tNorm = normalize(item.title)
            val s = scoreTitle(normQ, strippedQ, compactQ, aliasTarget, qTokens, tNorm)
            val minThreshold = if (normQ.length == 1) 0.90 else 0.68
            if (s >= minThreshold) {
                scored += item to (s + item.rating * 0.01)
            }
        }
        return scored
            .sortedWith(compareByDescending<Pair<TvMedia, Double>> { it.second }.thenByDescending { it.first.rating })
            .take(limit)
            .map { it.first }
    }

    fun suggest(
        query: String,
        typeFilter: String,
        extraCorpus: List<TvMedia> = emptyList(),
        limit: Int = 6,
    ): List<String> {
        val normQ = normalize(query)
        if (normQ.isEmpty()) return emptyList()
        val strippedQ = stripArticle(normQ)
        val compactQ = strippedQ.replace(" ", "")
        val aliasTarget = ALIASES[normQ] ?: ALIASES[compactQ]
        val qTokens = strippedQ.split(' ').filter { it.isNotEmpty() }

        val candidates = LinkedHashMap<String, Pair<String, Double>>()
        fun consider(title: String, mediaType: TvMediaType, boost: Double) {
            if (typeFilter == "movie" && mediaType != TvMediaType.MOVIE) return
            if (typeFilter == "tv" && mediaType != TvMediaType.TV) return
            val tNorm = normalize(title)
            if (tNorm.isEmpty()) return
            val key = stripArticle(tNorm)
            if (key == strippedQ) return
            val s = scoreTitle(normQ, strippedQ, compactQ, aliasTarget, qTokens, tNorm)
            val minThreshold = if (normQ.length == 1) 0.90 else 0.70
            if (s < minThreshold) return
            val total = s * 100.0 + boost
            val prev = candidates[key]
            if (prev == null || total > prev.second) {
                candidates[key] = title to total
            }
        }

        val snapshot = synchronized(lock) { extraCorpus + learned.values.toList() }
        for (item in snapshot) {
            consider(item.title, item.type, item.rating * 1.5 + 4.0)
        }
        for ((title, type, prio) in POPULAR_TITLES) {
            consider(title, type, prio.toDouble() * 0.25)
        }
        return candidates.values
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    private fun matchesType(item: TvMedia, filter: String): Boolean = when (filter) {
        "movie" -> item.type == TvMediaType.MOVIE
        "tv" -> item.type == TvMediaType.TV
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
        if (aliasTarget != null && (tStripped == aliasTarget || tStripped.startsWith(aliasTarget))) return 0.97
        if (tStripped.startsWith(qStripped) || tNorm.startsWith(qNorm)) return 0.94
        if (qNorm.length == 1) {
            return if (tStripped.startsWith(qStripped)) 0.92 else 0.0
        }
        if (qCompact.length >= 2 && tCompact.startsWith(qCompact)) return 0.90
        val tTokens = tStripped.split(' ').filter { it.isNotEmpty() }
        if (qCompact.length >= 2 && tTokens.size >= 2) {
            val acr = tTokens.joinToString("") { it.take(1) }
            if (acr == qCompact) return 0.91
        }
        if (qStripped.length >= 3 && tStripped.contains(" $qStripped")) return 0.85

        if (qStripped.length >= 3 && tTokens.isNotEmpty() && qTokens.isNotEmpty()) {
            var sum = 0.0
            var hits = 0
            for (qt in qTokens) {
                val best = bestTokenScore(qt, tTokens)
                sum += best
                if (best >= 0.72) hits++
            }
            if (hits == qTokens.size) return (sum / qTokens.size) * 0.91
        }
        if (qStripped.length >= 4) {
            val d = editDistance(qStripped, tStripped)
            val maxLen = maxOf(qStripped.length, tStripped.length)
            val sim = 1.0 - d.toDouble() / maxLen
            if (d <= 2 && sim >= 0.70) return sim * 0.88
        }
        return 0.0
    }

    private fun bestTokenScore(qt: String, tTokens: List<String>): Double {
        var best = 0.0
        for (tt in tTokens) {
            if (qt == tt) return 1.0
            if (qt.length >= 2 && tt.startsWith(qt)) { best = maxOf(best, 0.89); continue }
            if (qt.length >= 4 && tt.length >= 4) {
                val d = editDistance(qt, tt)
                val maxLen = maxOf(qt.length, tt.length)
                if (d <= 2 && 1.0 - d.toDouble() / maxLen >= 0.62) {
                    best = maxOf(best, 1.0 - d.toDouble() / maxLen)
                }
            }
        }
        return min(1.0, best)
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return prev[b.length]
    }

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
            "hp" to "harry potter",
            "tdk" to "dark knight",
            "spiderman" to "spider man",
            "xmen" to "x men",
        )
        val POPULAR_TITLES = listOf(
            Triple("The Fantastic 4: First Steps", TvMediaType.MOVIE, 100),
            Triple("Fantastic Beasts and Where to Find Them", TvMediaType.MOVIE, 96),
            Triple("The Odyssey", TvMediaType.MOVIE, 100),
            Triple("Ebenezer", TvMediaType.MOVIE, 98),
            Triple("Harry Potter", TvMediaType.TV, 100),
            Triple("Harry Potter and the Philosopher's Stone", TvMediaType.MOVIE, 97),
            Triple("Dune", TvMediaType.MOVIE, 100),
            Triple("Dune: Part Two", TvMediaType.MOVIE, 98),
            Triple("Dune: Part Three", TvMediaType.MOVIE, 96),
            Triple("Game of Thrones", TvMediaType.TV, 100),
            Triple("House of the Dragon", TvMediaType.TV, 95),
            Triple("The Big Bang Theory", TvMediaType.TV, 98),
            Triple("How I Met Your Mother", TvMediaType.TV, 97),
            Triple("Breaking Bad", TvMediaType.TV, 100),
            Triple("Better Call Saul", TvMediaType.TV, 96),
            Triple("Stranger Things", TvMediaType.TV, 99),
            Triple("The Last of Us", TvMediaType.TV, 95),
            Triple("Severance", TvMediaType.TV, 95),
            Triple("Interstellar", TvMediaType.MOVIE, 99),
            Triple("Inception", TvMediaType.MOVIE, 99),
            Triple("Oppenheimer", TvMediaType.MOVIE, 97),
            Triple("The Dark Knight", TvMediaType.MOVIE, 99),
            Triple("Avengers: Doomsday", TvMediaType.MOVIE, 98),
            Triple("Avengers: Endgame", TvMediaType.MOVIE, 97),
            Triple("Spider-Man: Brand New Day", TvMediaType.MOVIE, 97),
            Triple("Spider-Man: No Way Home", TvMediaType.MOVIE, 96),
            Triple("The Lord of the Rings: The Fellowship of the Ring", TvMediaType.MOVIE, 98),
            Triple("Fight Club", TvMediaType.MOVIE, 96),
            Triple("Pulp Fiction", TvMediaType.MOVIE, 96),
            Triple("The Matrix", TvMediaType.MOVIE, 97),
            Triple("The Shawshank Redemption", TvMediaType.MOVIE, 98),
            Triple("The Godfather", TvMediaType.MOVIE, 97),
            Triple("Squid Game", TvMediaType.TV, 96),
            Triple("Dark", TvMediaType.TV, 95),
            Triple("Arcane", TvMediaType.TV, 94),
            Triple("Friends", TvMediaType.TV, 96),
            Triple("The Office", TvMediaType.TV, 96),
            Triple("Prison Break", TvMediaType.TV, 93),
            Triple("Peaky Blinders", TvMediaType.TV, 94),
            Triple("Dexter", TvMediaType.TV, 93),
            Triple("Fallout", TvMediaType.TV, 93),
            Triple("Shogun", TvMediaType.TV, 93),
            Triple("The Boys", TvMediaType.TV, 94),
            Triple("Chernobyl", TvMediaType.TV, 95),
            Triple("Parasite", TvMediaType.MOVIE, 95),
            Triple("Spirited Away", TvMediaType.MOVIE, 95),
            Triple("Attack on Titan", TvMediaType.TV, 96),
            Triple("One Piece", TvMediaType.TV, 96),
            Triple("Jujutsu Kaisen", TvMediaType.TV, 94),
            Triple("Demon Slayer", TvMediaType.TV, 94),
            Triple("Solo Leveling", TvMediaType.TV, 93),
            Triple("Naruto Shippuden", TvMediaType.TV, 93),
            Triple("Superman", TvMediaType.MOVIE, 95),
            Triple("Avatar: Fire and Ash", TvMediaType.MOVIE, 94),
            Triple("Gladiator", TvMediaType.MOVIE, 94),
            Triple("Titanic", TvMediaType.MOVIE, 96),
            Triple("Se7en", TvMediaType.MOVIE, 95),
            Triple("Arrival", TvMediaType.MOVIE, 93),
            Triple("Blade Runner 2049", TvMediaType.MOVIE, 94),
            Triple("Whiplash", TvMediaType.MOVIE, 94),
            Triple("The Sopranos", TvMediaType.TV, 95),
            Triple("The Wire", TvMediaType.TV, 94),
        )
    }
}
