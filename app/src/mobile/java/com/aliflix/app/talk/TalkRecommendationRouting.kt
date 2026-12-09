package com.aliflix.app.talk

import org.json.JSONArray
import org.json.JSONObject

/** Discovery belongs to the catalogue presentation path even if Live picks its
 * general web tool. Facts, plot discussion, greetings and card controls stay conversational. */
internal fun talkDiscoveryQuestion(question:String,hasRecommendations:Boolean=false):Boolean {
    val text=question.lowercase(java.util.Locale.ROOT).trim()
    if(talkConversationIntent(question,if(hasRecommendations)3 else 0)!=TalkIntent.CONVERSATION)return false
    if(Regex("^(?:(?:i|we) (?:recommend|suggest)|(?:don't|do not|stop) (?:recommend|suggest))\\b").containsMatchIn(text))return false
    if(Regex("\\b(?:recommend|suggest) the (?:movie|film|series|show)\\s+\\p{L}").containsMatchIn(text))return false
    if(Regex("\\b(?:posters?|cards?)\\b[^.?!]{0,36}\\b(?:screen|appearing|shown|visible|above)\\b|\\bon\\s+(?:the\\s+)?screen\\b|\\b(?:appearing|shown|visible|displayed)\\b[^.?!]{0,16}\\bscreen\\b|\\bauf\\s+dem\\s+bildschirm\\b|على\\s+الشاشة|الظاهرة|(?:البوسترات|الملصقات)").containsMatchIn(text))return false
    if(hasRecommendations&&Regex("\\b(?:each|every|all)\\s+(?:one|title|movie|film|series|show|of them|of these|of those)\\b").containsMatchIn(text))return false
    if(hasRecommendations&&(talkCatalogueRefinementQuestion(text)||Regex("^(?:(?:can|could|would) you\\s+)?(?:(?:give|show) me\\s+|suggest\\s+|recommend\\s+)?(?:some\\s+|any\\s+)?(?:more|other|different|alternative|another)(?:[.!?]*$|\\s+(?:(?:different|other|new)\\s+)?(?:ones?|titles?|movies?|films?|series|shows?|choices?|recommendations?))").containsMatchIn(text)))return true
    val media=Regex("\\b(?:movies?|films?|series|shows?|titles?|recommendations?|thrillers?|comedies|dramas?|horror|documentaries|anime|sci.?fi|science fiction|miniseries|sitcoms?)\\b|أفلام|افلام|فيلم|مسلسلات|مسلسل|filme?|serien?").containsMatchIn(text)
    if(media&&Regex("\\b(?:recommend|suggest|empfiehl|empfehle|recomienda|sugiere)\\b|اقترح|رشح").containsMatchIn(text))return true
    if(Regex("\\b(?:cards?|posters?|restore|bring back|release dates?|news|reviews?|cast|trailers?|box office|budget|awards?|who|explain|ending|episode|season|called|named)\\b|بطاق|karte").containsMatchIn(text))return false
    if(Regex("\\b(?:show|display|retrieve)\\b.*\\bagain\\b").containsMatchIn(text))return false
    if(media&&Regex("\\b(?:find|(?:give|show|make|pick|hit) (?:me|us)|looking for|recommendations for|want to watch|in the mood for|what are (?:some|good|the best)|any good|got any|need some|craving)\\b").containsMatchIn(text))return true
    if(media&&Regex("\\b(?:search|look up)\\b").containsMatchIn(text)&&Regex("\\b(?:movies|films|shows|titles|one|two|three|four|five|some|[1-9])\\b").containsMatchIn(text))return true
    if(Regex("^(?:movies?|films?|series|shows?)\\s+(?:about|with|for|like|featuring|set in|starring|directed by)\\b").containsMatchIn(text))return true
    if(Regex("^(?:(?:some|good|great|best|top|recent|hidden gem|underrated|mind[- ]bending|feel[- ]good|cozy|dark|gripping|funny|scary|thoughtful|surreal|weird|trippy|dreamlike|atmospheric|psychological|slow[- ]burn|cyberpunk|dystopian|noir|indie|cult|classic|existential|philosophical|cerebral|bleak|eerie|visually stunning|ended|running|korean|japanese|spanish|french|german|science fiction|sci.?fi|horror|thriller|comedy|drama|action|mystery|crime|romance|documentary|anime)\\s+)+(?:movies?|films?|series|shows?|thrillers?|comedies|dramas?|mysteries|horrors?|gems?)\\b").containsMatchIn(text))return true
    if(Regex("\\b(?:something|anything|movies?|films?|series|shows?)\\s+(?:similar to|like)\\s+\\p{L}").containsMatchIn(text))return true
    if(Regex("\\b(?:what (?:should|can|could) (?:i|we) watch|surprise me|pick something(?: to watch)?|anything good to watch)\\b").containsMatchIn(text))return true
    return hasRecommendations&&Regex("^(?:something|anything|more like those)\\b.*\\b(?:less|more|lighter|darker|similar|like)\\b").containsMatchIn(text)
}

internal fun talkBriefPremiseQuestion(question: String): Boolean {
    val first = question.substringBefore('?').trim()
    return Regex("(?i)^what (?:is|are|was|were) .{2,160} about$").matches(first) &&
        !Regex("(?i)\\b(?:episode|scene|ending|scene by scene|spoilers?)\\b").containsMatchIn(first)
}

internal fun talkRecommendationArgs(question:String,cards:TalkCardContext=TalkCardContext()):JSONObject {
    val explicitTv=Regex("(?i)\\b(?:series|tv|television|shows?|miniseries|sitcom|k-drama|kdrama)\\b|مسلسلات|مسلسل|serien|serie").containsMatchIn(question)
    val explicitMovie=Regex("(?i)\\b(?:movies?|films?)\\b|أفلام|افلام|فيلم|filme?").containsMatchIn(question)
    val mediaType=when {
        explicitTv->"tv"
        explicitMovie->"movie"
        cards.group.isNotEmpty()&&cards.group.all{it.type==com.aliflix.app.model.MediaType.TV}->"tv"
        else->"movie"
    }
    return JSONObject().put("query",question.take(1600)).put("mediaType",mediaType).put("candidates",JSONArray())
}

/** The caller retains the original tool name/id for the FunctionResponse wire envelope. */
internal fun talkCanonicalLookup(call:JSONObject,question:String,hasRecommendations:Boolean=false,cards:TalkCardContext=TalkCardContext()):JSONObject =
    if(call.optString("name")=="web_research"&&talkDiscoveryQuestion(question,hasRecommendations))
        JSONObject(call.toString()).put("name","recommendations").put("args",talkRecommendationArgs(question,cards).apply{
            call.optJSONObject("args")?.optString("bridge")?.takeIf{it.isNotBlank()}?.let{put("bridge",it)}
        })
    else call

internal fun talkCatalogueRefinementQuestion(question:String):Boolean {
    val q=question.lowercase(java.util.Locale.ROOT).replace(Regex("\\.\\s*(?:keep|preserve|retain)\\s+(?:all\\s+)?(?:the\\s+)?(?:other|remaining|same)\\s+constraints(?:\\s+(?:from|of)\\s+(?:this|the|that|previous)\\s+search)?[.!?\\s]*$"),"").trim().trimEnd('.','!','?')
    return Regex("^(?:(?:only|just|show(?: me)?|give(?: me)?)\\s+)?(?:(?:(?:films?|movies?|titles?|series|shows?)\\s+)?(?:(?:from|since|after|before|until|through)\\s+(?:18|19|20)\\d{2}(?:\\s+(?:onwards?|and later|and newer))?|(?:more\\s+)?(?:recent|newer|latest)|(?:under|less than|at most)\\s+\\d{1,3}\\s+(?:minutes?|mins?))|(?:ended|finished|completed|running|ongoing|returning)\\s+(?:series|shows?))$").matches(q)
}
internal fun talkDiscoveryExclusions(question:String,cards:TalkCardContext):List<String> =
    if(talkCatalogueRefinementQuestion(question))emptyList()else cards.known.map{it.title}.distinct().take(24)
