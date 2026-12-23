package com.aliflix.app.talk

import com.aliflix.app.BuildConfig
import com.aliflix.app.toStableMobileMedia
import com.aliflix.app.model.MediaType
import com.aliflix.app.recommendation.RecommendationAiClient
import com.aliflix.app.recommendation.V3CatalogMedia
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

private fun talkSequelCanonical(value: String): String {
    var out = value.lowercase(Locale.ROOT)
    val replacements = listOf(
        Regex("\\bpart\\s+two\\b|\\bpart\\s+ii\\b") to "2",
        Regex("\\bpart\\s+three\\b|\\bpart\\s+iii\\b") to "3",
        Regex("\\bpart\\s+four\\b|\\bpart\\s+iv\\b") to "4",
        Regex("\\bpart\\s+one\\b|\\bpart\\s+i\\b") to "1",
        Regex("\\bii\\b") to "2",
        Regex("\\biii\\b") to "3",
        Regex("\\biv\\b") to "4",
    )
    for ((pattern, digit) in replacements) out = pattern.replace(out, digit)
    return out
}

/** Uses the same catalogue search as the app, including original titles and
 * alternate editions. A mistaken year must not make a real title disappear. */
internal fun talkCatalogueMatches(rows:List<V3CatalogMedia>,title:String,kind:String?,year:Int):List<TalkTitleCard> {
    fun key(value:String)=Normalizer.normalize(value,Normalizer.Form.NFKD).lowercase(Locale.ROOT).replace(Regex("^(the|a|an)\\s+"),"").filter{it.isLetterOrDigit()}
    fun sequelKey(value:String)=key(talkSequelCanonical(value))
    val exactFull=rows.any{listOfNotNull(it.title,it.originalTitle).any{v->key(v)==key(title)||sequelKey(v)==sequelKey(title)}}
    val name=if(exactFull)title else title.replace(Regex("\\s*\\(?(?:18|19|20)\\d{2}\\)?$"),"").trim()
    val exact=rows.filter{(kind==null||it.mediaType==kind)&&listOfNotNull(it.title,it.originalTitle).any{v->key(v)==key(name)||sequelKey(v)==sequelKey(name)}}
    val prefixed=exact.ifEmpty{rows.filter{(kind==null||it.mediaType==kind)&&key(name).length>=3&&listOfNotNull(it.title,it.originalTitle).any{v->key(v).startsWith(key(name))}}}
    val matches=prefixed.ifEmpty {
        val candidates=rows.filter{kind==null||it.mediaType==kind}
        val best=candidates.mapNotNull{item->
            val score=listOfNotNull(item.title,item.originalTitle).maxOfOrNull{
                maxOf(
                    TalkTitleMatcher.scoreTitleSimilarity(name,it),
                    TalkTitleMatcher.scoreTitleSimilarity(talkSequelCanonical(name),talkSequelCanonical(it)),
                )
            }?:0.0
            if(score>=0.76) item to score else null
        }.sortedByDescending{it.second}
        if(best.isEmpty())emptyList()else best.filter{it.second>=best.first().second-0.06}.map{it.first}
    }
    val selected=matches.filter{year>0&&it.releaseDate?.take(4)?.toIntOrNull()==year}.ifEmpty{matches}
    val ranked=selected.sortedByDescending{it.tmdbVoteCount?:0}
    val dominant=ranked.firstOrNull()?.takeIf{(it.tmdbVoteCount?:0)>=50&&(it.tmdbVoteCount?:0)>=10*(ranked.getOrNull(1)?.tmdbVoteCount?:0)}
    val resolved=if(dominant!=null&&(year<=0||ranked.all{it.releaseDate?.take(4)==dominant.releaseDate?.take(4)}))listOf(dominant)else selected
    return resolved.distinctBy{it.mediaType+it.tmdbId}.take(3).map{
        TalkTitleCard(
            id = it.tmdbId,
            type = MediaType.from(it.mediaType),
            title = it.title,
            year = it.releaseDate?.take(4).orEmpty(),
            posterPath = talkPosterPath(it.posterPath),
            originalTitle = it.originalTitle,
            genres = it.genres,
            runtimeMinutes = it.runtimeMinutes,
            originalLanguage = it.originalLanguage,
            rating = it.tmdbRating?.takeIf { r -> r > 0.0 },
        )
    }
}

internal class TalkCatalogue(private val known:()->TalkCardContext) {
    private val client=RecommendationAiClient(BuildConfig.RECOMMENDATION_AI_BASE_URL)
    private data class CacheEntry(val rows: List<V3CatalogMedia>, val atMs: Long)
    private val searchCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean = size > 128
    }

    private suspend fun cachedSearch(query: String): List<V3CatalogMedia> {
        val key = Normalizer.normalize(query.trim(), Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        synchronized(searchCache) {
            val hit = searchCache[key]
            if (hit != null && now - hit.atMs < 10 * 60_000L) return hit.rows
        }
        val rows = client.searchTitles(query)
        synchronized(searchCache) { searchCache[key] = CacheEntry(rows, now) }
        return rows
    }

    suspend fun playbackMedia(card:TalkTitleCard)=withTimeout(7000) {
        val details=client.getTitleDetails(card.type.routeName,card.id)
        require(details.media.tmdbId==card.id&&details.media.mediaType==card.type.routeName){"Playback identity changed"}
        details.toStableMobileMedia(card.media())
    }
    suspend fun find(title:String,kind:String?=null,year:Int=0,id:Int=0):List<TalkTitleCard> {
        val established=known().resolve(title,kind,year,id)
        if(established.isNotEmpty())return established
        if(id>0&&kind!=null)return withTimeout(7000){
            val m=client.getTitleDetails(kind,id).media
            listOf(
                TalkTitleCard(
                    id = m.tmdbId,
                    type = MediaType.from(m.mediaType),
                    title = m.title,
                    year = m.releaseDate?.take(4).orEmpty(),
                    posterPath = talkPosterPath(m.posterPath),
                    originalTitle = m.originalTitle,
                    genres = m.genres,
                    runtimeMinutes = m.runtimeMinutes,
                    originalLanguage = m.originalLanguage,
                    rating = m.tmdbRating?.takeIf { r -> r > 0.0 },
                ),
            )
        }
        if(title.lowercase(Locale.ROOT).trim().trim('.','?','!') in setOf("","it","that","this","the movie","the film","the series","that title","this title","mentioned title","the mentioned title","the mentioned movie","that movie","that film","that series"))
            return known().visible.ifEmpty{known().known.take(1)}.filter{kind==null||it.type.routeName==kind}
        val explicitYear=year.takeIf{it>0}?:Regex("\\(((?:18|19|20)\\d{2})\\)$").find(title)?.groupValues?.get(1)?.toIntOrNull()?:0
        val query=title.replace(Regex("\\s*\\((?:18|19|20)\\d{2}\\)$"),"").trim().take(160)
        if(query.isBlank())return known().visible.ifEmpty{known().group}
        return withTimeout(7000){
            val rows=cachedSearch(query)
            val matched=talkCatalogueMatches(rows,query,kind,explicitYear)
            if(matched.isNotEmpty())matched else {
                val suffix=Regex("\\s+((?:18|19|20)\\d{2})$").find(query)
                if(suffix==null)emptyList()else {
                    val stripped=query.substring(0,suffix.range.first).trim()
                    talkCatalogueMatches(cachedSearch(stripped),stripped,kind,explicitYear.takeIf{it>0}?:suffix.groupValues[1].toInt())
                }
            }
        }
    }
    suspend fun findMention(name: String, expectedYear: Int? = null): TalkTitleCard? {
        val cleaned = name.trim()
            .replace(Regex("^\\d{1,2}[.)]\\s+"), "")
            .replace(Regex("(?:'s|’s)$", RegexOption.IGNORE_CASE), "")
            .trim()
        val yearMatch = Regex("\\s*(?:\\(((?:18|19|20)\\d{2})\\)|(?:from|in)\\s+((?:18|19|20)\\d{2}))$", RegexOption.IGNORE_CASE).find(cleaned)
        val explicitYear = yearMatch?.let { it.groupValues[1].ifBlank { it.groupValues[2] }.toIntOrNull() } ?: expectedYear?.takeIf { it > 0 }
        val title = if (yearMatch == null) cleaned else cleaned.substring(0, yearMatch.range.first).trim()
        fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKD)
            .lowercase(Locale.ROOT)
            .replace(Regex("^(?:the|a|an)\\s+"), "")
            .filter(Char::isLetterOrDigit)
        fun sequelNormalize(value: String) = normalize(talkSequelCanonical(value))
        val normalized = normalize(title)
        val seqNorm = sequelNormalize(title)
        if (normalized.isEmpty()) return null
        val candidates = find(title, year = explicitYear ?: 0)
        val exact = candidates.filter { card ->
            (explicitYear == null || card.year == explicitYear.toString()) &&
                listOfNotNull(card.title, card.originalTitle).any { normalize(it) == normalized || sequelNormalize(it) == seqNorm }
        }
        if (exact.isNotEmpty()) return exact.singleOrNull() ?: exact.firstOrNull()
        val anyExact = candidates.filter { card ->
            listOfNotNull(card.title, card.originalTitle).any { normalize(it) == normalized || sequelNormalize(it) == seqNorm }
        }
        if (anyExact.isNotEmpty()) {
            return anyExact.firstOrNull { explicitYear != null && it.year == explicitYear.toString() } ?: anyExact.first()
        }
        val scored = candidates.mapNotNull { card ->
            val sim = listOfNotNull(card.title, card.originalTitle).maxOfOrNull {
                maxOf(
                    TalkTitleMatcher.scoreTitleSimilarity(title, it),
                    TalkTitleMatcher.scoreTitleSimilarity(talkSequelCanonical(title), talkSequelCanonical(it)),
                )
            } ?: 0.0
            val yearMatches = explicitYear != null && card.year == explicitYear.toString()
            if (sim >= 0.84 || (yearMatches && sim >= 0.76)) card to (sim + if (yearMatches) 0.1 else 0.0) else null
        }.sortedByDescending { it.second }
        return scored.firstOrNull()?.first
    }

    suspend fun cards(args:JSONObject):List<TalkTitleCard> {
        if(args.optBoolean("restore"))return known().group
        val names=args.optJSONArray("titles")
        val requested=(0 until minOf(names?.length()?:0,16)).map{names!!.optString(it)}
        if(requested.isEmpty())return known().visible.ifEmpty{known().group}.ifEmpty{known().known.take(16)}
        return resolveTalkNamedCards(requested){name->find(name,args.optString("kind").takeIf{v->v in setOf("movie","tv")},args.optInt("year"))}.take(16)
    }
    suspend fun hydrate(card:TalkTitleCard):TalkTitleCard = withTimeout(7000) {
        val detail=client.getTitleDetails(card.type.routeName,card.id)
        val m=detail.media
        card.copy(
            posterPath=talkPosterPath(m.posterPath)?:card.posterPath,
            originalTitle=card.originalTitle?:m.originalTitle,
            genres=card.genres.ifEmpty{m.genres},
            runtimeMinutes=card.runtimeMinutes?:m.runtimeMinutes,
            originalLanguage=card.originalLanguage?:m.originalLanguage,
            status=card.status?:detail.status,
            rating=card.rating?:m.tmdbRating?.takeIf{it>0.0},
        )
    }
    suspend fun facts(args:JSONObject):JSONObject = coroutineScope {
        val cards=cards(args)
        val facts=cards.map { card->async {
            val detail=withTimeout(7000){client.getTitleDetails(card.type.routeName,card.id)}
            val m=detail.media
            card.json().put("runtimeMinutes",m.runtimeMinutes?:JSONObject.NULL)
                .put("premise",m.overview?.take(1200)?.takeIf{it.isNotBlank()}?:JSONObject.NULL)
                .put("releaseDate",m.releaseDate?:JSONObject.NULL).put("genres",JSONArray(m.genres))
                .put("originalLanguage",m.originalLanguage?:JSONObject.NULL)
                .put("creators",JSONArray(detail.creators.map{JSONObject().put("id",it.tmdbId).put("name",it.name).put("role",it.role)}))
                .put("source","https://www.themoviedb.org/${card.type.routeName}/${card.id}")
        } }.map{it.await()}
        JSONObject().put("facts",JSONArray(facts)).put("titles",JSONArray(cards.map{it.json()}))
            .put("instruction","Use exact catalogue facts for the requested decision or mission planning; creator IDs can seed a verified filmography. Null means unknown. For a closed comparison use only the supplied choices and choose when asked. If none satisfies a hard constraint, say so. No unrelated recommendation search or generic suggestion bridge. These facts authorize no app mutation.")
    }
}
