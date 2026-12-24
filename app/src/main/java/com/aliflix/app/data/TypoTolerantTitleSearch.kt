package com.aliflix.app.data

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

data class TitleSearchResult(val items: List<Media>, val correctedTitle: String? = null)

/**
 * Typo-tolerant title search used for Ask "Similar" autocomplete and offline
 * fallback recovery. Avoids global mutex serialization, allows plurals and
 * franchise subtitles, ranks with SearchRanker, and keeps top tied matches
 * instead of discarding ambiguous corrections.
 */
class TypoTolerantTitleSearch(
    private val knownTitles: () -> List<Media> = { emptyList() },
    private val retrieve: suspend (String) -> List<Media>,
) {
    private data class Cached(val at: Long, val result: TitleSearchResult)
    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, Cached>(64, .75f, true)
    private val rawCache = LinkedHashMap<String, Cached>(64, .75f, true)

    suspend fun search(query: String, initialResults: List<Media>? = null, cacheScope: String = ""): TitleSearchResult {
        val normalizedQuery = normalize(query)
        val key = "$cacheScope:$normalizedQuery"
        if (normalizedQuery.isBlank()) return TitleSearchResult(emptyList())
        fun inScope(item: Media) = when (cacheScope) {
            "Movies" -> item.type == MediaType.MOVIE
            "Series" -> item.type == MediaType.TV
            else -> true
        }
        synchronized(cacheLock) {
            cache[key]?.takeIf {
                System.currentTimeMillis() - it.at < 900_000 &&
                    (initialResults.isNullOrEmpty() || initialResults == it.result.items)
            }?.let { return it.result }
        }
        val original = (initialResults ?: retrieveCached(query.trim())).filter(::inScope).distinctBy(Media::key)
        val queryTitleKey = titleKey(query)
        if (original.any {
                normalize(it.title) == normalizedQuery ||
                    titleKey(it.title) == queryTitleKey ||
                    titleKey(it.title).contains(queryTitleKey) ||
                    titleKey(it.originalTitle).contains(queryTitleKey)
            } || normalizedQuery.length < 4 || normalizedQuery.length > 160
        ) {
            return remember(key, TitleSearchResult(SearchRanker.rank(query, original)))
        }
        val known = knownTitles().filter { inScope(it) && isCorrection(query, it.title) }.distinctBy { titleKey(it.title) }
        val nearestKnown = known.groupBy { correctionDistance(query, it.title) }.minByOrNull { it.key }?.value.orEmpty()
        val correctionQueries = if (nearestKnown.isNotEmpty()) nearestKnown.sortedByDescending { it.tmdbVoteCount ?: 0 }.take(2).map { it.title } else emptyList()
        val recovered = mutableListOf<Media>()
        withTimeoutOrNull(4_500) {
            for (fallback in (correctionQueries + fallbackQueries(query)).distinct().take(3)) {
                val batch = try {
                    retrieveCached(fallback)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
                recovered += batch.filter { inScope(it) && isCorrection(query, it.title) }
                if (recovered.isNotEmpty()) break
            }
        }
        val candidates = (original.filter { isCorrection(query, it.title) } + recovered).distinctBy(Media::key)
        val nearest = candidates.groupBy { correctionDistance(query, it.title) }.minByOrNull { it.key }?.value.orEmpty()
        val accepted = if (nearest.isNotEmpty()) nearest else candidates
        val ranked = SearchRanker.rank(query, (if (accepted.isNotEmpty()) accepted else original).distinctBy(Media::key))
            .sortedBy { if (normalize(it.title) == normalizedQuery) 0 else if (it in accepted) 1 else 2 }
        val distinctNearest = nearest.map { titleKey(it.title) }.distinct()
        val label = if (distinctNearest.size == 1) nearest.firstOrNull()?.title else null
        return remember(key, TitleSearchResult(ranked, label))
    }

    private suspend fun retrieveCached(query: String): List<Media> {
        val key = normalize(query)
        synchronized(cacheLock) {
            rawCache[key]?.takeIf { System.currentTimeMillis() - it.at < 900_000 }?.let { return it.result.items }
        }
        val items = retrieve(query)
        if (items.isEmpty()) return items
        synchronized(cacheLock) {
            if (rawCache.size >= 80) rawCache.remove(rawCache.keys.first())
            rawCache[key] = Cached(System.currentTimeMillis(), TitleSearchResult(items))
        }
        return items
    }

    private fun remember(key: String, result: TitleSearchResult): TitleSearchResult {
        if (result.items.isEmpty()) return result
        synchronized(cacheLock) {
            if (cache.size >= 80) cache.remove(cache.keys.first())
            cache[key] = Cached(System.currentTimeMillis(), result)
        }
        return result
    }

    companion object {
        fun normalize(raw: String): String = Normalizer.normalize(raw, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
            .replace(Regex("['’‘`]"), "")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().replace(Regex("\\s+"), " ")

        private fun titleKey(raw: String): String = normalize(raw).replace(Regex("^(the|an|a|der|die|das|le|la|les|el|los|las) "), "")

        private fun baseKey(raw: String): String = titleKey(raw.substringBefore(':').substringBefore(" - "))

        fun isCorrection(query: String, title: String): Boolean {
            val a = titleKey(query)
            val b = titleKey(title)
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b || b.startsWith(a)) return true
            if (minOf(a.length, b.length) < 4) return false
            // Accept singular/plural queries ("Avenger" -> "Avengers", "Stranger Thing" -> "Stranger Things").
            if (a == b + "s" || b == a + "s" || a == b + "es" || b == a + "es") return true
            val budget = when {
                maxOf(a.length, b.length) >= 12 -> 3
                maxOf(a.length, b.length) >= 7 -> 2
                else -> 1
            }
            val bBase = baseKey(title)
            if (minOf(
                    kotlin.math.abs(a.length - b.length),
                    kotlin.math.abs(a.length - bBase.length),
                    kotlin.math.abs(normalize(query).length - normalize(title).length),
                ) <= budget
            ) {
                val edits = minOf(correctionDistance(query, title), distance(a, bBase))
                val denom = maxOf(a.length, minOf(b.length, bBase.length))
                if (edits <= budget && edits.toDouble() / denom <= 0.34) return true
            }
            // Token-level match for subtitle-heavy franchises ("harry poter" -> "Harry Potter and the ...").
            val qTokens = a.split(' ').filter { it.isNotEmpty() }
            val bTokens = b.split(' ').filter { it.isNotEmpty() }
            if (qTokens.size >= 2 && bTokens.size > qTokens.size) {
                val matched = qTokens.count { qt ->
                    bTokens.any { bt ->
                        qt == bt || (qt.length >= 4 && bt.length >= 4 && distance(qt, bt) <= if (qt.length >= 7) 2 else 1)
                    }
                }
                if (matched == qTokens.size) return true
            }
            return false
        }

        private fun correctionDistance(query: String, title: String): Int =
            minOf(
                distance(titleKey(query), titleKey(title)),
                distance(titleKey(query), baseKey(title)),
                distance(normalize(query), normalize(title)),
            )

        fun fallbackQueries(query: String): List<String> {
            val words = titleKey(query).split(' ').filter { it.length > 1 }
            if (words.isEmpty()) return emptyList()
            val queries = mutableListOf<String>()
            val first = words.first()
            if (first.length <= 3 && words.size > 1) queries += words.drop(1).joinToString(" ")
            if (words.last().length >= 5) queries += (words.dropLast(1) + words.last().dropLast(2)).joinToString(" ")
            if (words.size > 1) queries += words.dropLast(1).joinToString(" ")
            val prefixLength = if (words.size == 1 && first.length >= 9) first.length * 2 / 3 else first.length / 2
            queries += first.take(maxOf(3, prefixLength))
            if (words.size > 1) queries += words.drop(1).joinToString(" ")
            if (words.size == 1) queries += words.first().takeLast(maxOf(3, (words.first().length + 1) / 2))
            return queries.filter { it.length >= 3 && it != titleKey(query) }.distinct().take(3)
        }

        /** Full Damerau-Levenshtein permits insertion/deletion beside transposed letters. */
        fun distance(a: String, b: String): Int {
            val maximum = a.length + b.length
            val matrix = Array(a.length + 2) { IntArray(b.length + 2) }
            matrix[0][0] = maximum
            for (i in 0..a.length) { matrix[i + 1][0] = maximum; matrix[i + 1][1] = i }
            for (j in 0..b.length) { matrix[0][j + 1] = maximum; matrix[1][j + 1] = j }
            val seen = mutableMapOf<Char, Int>()
            for (i in 1..a.length) {
                var lastMatch = 0
                for (j in 1..b.length) {
                    val previousRow = seen[b[j - 1]] ?: 0
                    val previousColumn = lastMatch
                    val cost = if (a[i - 1] == b[j - 1]) { lastMatch = j; 0 } else 1
                    matrix[i + 1][j + 1] = minOf(
                        matrix[i][j] + cost,
                        matrix[i + 1][j] + 1,
                        matrix[i][j + 1] + 1,
                        matrix[previousRow][previousColumn] + (i - previousRow - 1) + 1 + (j - previousColumn - 1),
                    )
                }
                seen[a[i - 1]] = i
            }
            return matrix[a.length + 1][b.length + 1]
        }

        fun correctionLabel(query: String, items: List<Media>): String? = items.firstOrNull()?.title
            ?.takeIf {
                normalize(it) != normalize(query) && isCorrection(query, it) &&
                    correctionDistance(query, it) > 0 &&
                    items.none { item -> titleKey(item.title).contains(titleKey(query)) }
            }
    }
}
