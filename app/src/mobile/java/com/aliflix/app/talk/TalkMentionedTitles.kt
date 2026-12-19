package com.aliflix.app.talk

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** Publish identities as they arrive and retain successful work when one title
 * times out. Catalogue queries are bounded independently of answer generation. */
internal suspend fun resolveTalkNamedCards(names:List<String>,budgetMillis:Long=7500,
    onResolved:(List<TalkTitleCard>)->Unit={},lookup:suspend(String)->List<TalkTitleCard>):List<TalkTitleCard> {
    val slots=arrayOfNulls<List<TalkTitleCard>>(names.size)
    val lock=Mutex();val gate=Semaphore(3)
    fun snapshot()=slots.filterNotNull().flatten().distinctBy{it.key}
    withTimeoutOrNull(budgetMillis){coroutineScope {
        names.mapIndexed { index,name -> async {
            val result=gate.withPermit {
                try{lookup(name)}catch(timeout:TimeoutCancellationException){currentCoroutineContext().ensureActive();emptyList()}
                catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){emptyList()}
            }
            lock.withLock { slots[index]=result;onResolved(snapshot()) }
        }}.awaitAll()
    }}
    return lock.withLock { snapshot() }
}

/** Keep title markup machine-readable in history while rendering normal elegant
 * emphasis, rather than exposing literal asterisks in the conversation. */
internal fun talkFormattedAnswer(text:String):androidx.compose.ui.text.AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    var end=0
    Regex("\\*{1,2}([^*\\n]+)\\*{1,2}").findAll(text).forEach { match ->
        append(text.substring(end,match.range.first))
        pushStyle(androidx.compose.ui.text.SpanStyle(fontStyle=androidx.compose.ui.text.font.FontStyle.Italic))
        append(match.groupValues[1]);pop();end=match.range.last+1
    }
    append(text.substring(end))
}

/** Candidates require a real catalogue identity before becoming a card. */
internal fun talkAnswerTitleNames(text:String,known:List<TalkTitleCard>):List<String> {
    val found=mutableListOf<Pair<Int,String>>()
    known.distinctBy{it.key}.forEach { card ->
        listOfNotNull(card.title,card.originalTitle).distinct().forEach { name ->
            Regex("(?<![\\p{L}\\p{N}])"+Regex.escape(name)+"(?![\\p{L}\\p{N}])",
                if(name.length<4)emptySet()else setOf(RegexOption.IGNORE_CASE)).find(text)?.let{found+=it.range.first to card.title}
        }
    }
    Regex("\\*{1,2}([^*\\n]{1,160})\\*{1,2}|[\"“]([^\"”\\n]{1,160})[\"”]").findAll(text).forEach { match ->
        val name=match.groupValues.drop(1).firstOrNull{it.isNotBlank()}.orEmpty().trim()
        if(name.any{it.isLetter()}&&!name.endsWith('?')&&!name.endsWith('!'))found+=match.range.first to name
    }
    val rejectedSingleWords = setOf(
        "so", "well", "here", "there", "also", "next", "first", "then", "yes", "no",
        "sure", "okay", "ok", "alright", "great", "good", "nice", "right", "now", "just", "look",
        "yeah", "that", "this", "these", "those", "them", "they", "it", "one", "more", "some", "any",
        "page", "pages", "detail", "details", "screen", "tab", "section", "view",
        "favorites", "favorite", "likes", "liked", "history", "downloads", "download", "offline",
        "settings", "account", "profile", "catalog", "catalogue", "fixture", "list", "watchlist",
        "cards", "card", "posters", "poster", "titles", "title", "movies", "movie", "films", "film",
        "shows", "show", "series", "episodes", "episode",
    )
    val rejectedUiPhrases = setOf(
        "for you page", "detail page", "details page", "title page", "info page",
        "movie page", "show page", "my list", "watch history", "recently watched",
        "offline fixture", "recent chats", "agent tasks", "talk voices", "talk privacy",
        "ask aliflix", "on screen", "page for", "detail page for", "details page for",
    )
    fun isGenericUiCandidate(raw: String): Boolean {
        val lower = raw.trim().lowercase(java.util.Locale.ROOT).replace(Regex("\\s+"), " ")
        return lower in rejectedSingleWords || lower in rejectedUiPhrases
    }
    Regex("(?i)(?:like|including|such as|try|watch|recommend|suggest|seen|watched|between|check out) +((?:[A-Z0-9][\\p{L}\\p{N}'’:-]*|(?:The|A|An))(?: +(?:[A-Z0-9][\\p{L}\\p{N}'’:-]*|and|of|the|a|in|to)){0,8})").findAll(text).forEach{
        val candidate = it.groups[1]!!.value.trim()
        if (candidate.firstOrNull()?.let { ch -> ch.isUpperCase() || ch.isDigit() } == true &&
            !isGenericUiCandidate(candidate)) {
            found += it.groups[1]!!.range.first to candidate
        }
    }
    Regex("""([\p{Lu}\p{N}][\p{L}\p{N}'’:-]*(?: +(?:[\p{Lu}\p{N}][\p{L}\p{N}'’:-]*|and|of|the|a|in|to|on|for|und|der|die|das)){0,7}) +\(((?:18|19|20)\d{2})\)""").findAll(text).forEach { match ->
        found += match.groups[1]!!.range.first to "${match.groupValues[1].trim()} (${match.groupValues[2]})"
    }
    // Spoken transcripts have no reliable emphasis markup. A film as the
    // subject of a synopsis or a title followed by its year is still a candidate.
    val proper = """[\p{Lu}\p{N}][\p{L}\p{N}'’:-]*"""
    val title = """$proper(?: +(?:$proper|and|of|the|a|in|to|on|for|und|der|die|das)){0,8}?"""
    Regex("""(?:^|[.!?]\s+|\n)(?:[-•] +)?($title)(?: +\(((?:18|19|20)\d{2})\))? +(?=(?i:follows|stars|is about|tells the story|chronicles|handelt|erzählt)\b)""")
        .findAll(text).forEach { match ->
            val name = match.groupValues[1]
            val year = match.groupValues[2]
            found += match.groups[1]!!.range.first to if (year.isEmpty()) name else "$name ($year)"
        }
    // Pattern 6: Natural spoken comma/and-separated Title-Case lists without markup or years.
    val listLeadIn = Regex(
        """(?i)(?:^|[.!?]\s+|\n)(?:(?:so|well|alright|okay|ok|right|now|sure|yeah|yes|also|actually|honestly|personally)[,\s]+){0,3}(?:i['’]ve\s+got|i['’]d\s+(?:recommend|suggest|go\s+with|pick)|i\s+have|we['’]ve\s+got|here\s+are|here['’]s|there['’]s|there\s+are|check\s+out|try|watch|i\s+recommend|i\s+suggest|recommend|suggest|top\s+(?:five|four|three|picks)|standouts\s+are|top\s+picks\s+are|picks\s+are|picks\s+like|titles\s+like|starting\s+with|first\s+up\s+is|first\s+up|you\s+might\s+like|you\s+could\s+try)\s+([^.!?\n]{3,280})""",
    )
    val trailingFiller = Regex(
        """(?i)\s+(?:up\s+there|on\s+screen|on\s+the\s+screen|right\s+now|for\s+you|waiting\s+for\s+you|at\s+the\s+top|in\s+the\s+list|here|ready|loaded|too|as\s+well)[.!?,]*$""",
    )
    val listItemConnector = setOf("of", "the", "a", "an", "in", "to", "on", "for", "at", "by", "from", "with", "into", "and", "or", "und", "der", "die", "das")
    fun validSpokenListTitle(raw: String): String? {
        val cleaned = raw.trim().trim('"', '“', '”', '*', '\'', ' ')
            .replace(Regex("^(?i)(?:and|or)\\s+"), "")
            .trim()
        if (cleaned.length < 2 || cleaned.length > 80) return null
        val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 6) return null
        val first = words.first()
        if (!first.first().isUpperCase() && !first.first().isDigit()) return null
        if (isGenericUiCandidate(cleaned)) return null
        val allTitleLike = words.all { w ->
            val ch = w.first()
            ch.isUpperCase() || ch.isDigit() || w.lowercase(java.util.Locale.ROOT) in listItemConnector
        }
        return if (allTitleLike) cleaned else null
    }
    fun extractListCandidates(segmentText: String, baseOffset: Int, requireLeadIn: Boolean) {
        val trimmedSegment = segmentText.trim().replace(trailingFiller, "").trim().trimEnd('.', '!', '?', ',', ';')
        if (!trimmedSegment.contains(',')) return
        val rawParts = trimmedSegment.split(Regex("\\s*,\\s*"))
        if (rawParts.size < 2) return
        val expandedParts = mutableListOf<String>()
        rawParts.forEachIndexed { idx, part ->
            val p = part.trim()
            if (p.isEmpty()) return@forEachIndexed
            if (idx == rawParts.lastIndex && !p.startsWith("and ", ignoreCase = true) && !p.startsWith("or ", ignoreCase = true)) {
                val splitAnd = p.split(Regex("\\s+and\\s+(?=[\\p{Lu}\\p{N}])"), limit = 2)
                if (splitAnd.size == 2 && validSpokenListTitle(splitAnd[0]) != null && validSpokenListTitle(splitAnd[1]) != null) {
                    expandedParts += splitAnd[0]
                    expandedParts += splitAnd[1]
                    return@forEachIndexed
                }
            }
            expandedParts += p
        }
        val accepted = expandedParts.mapNotNull(::validSpokenListTitle)
        if (accepted.size >= if (requireLeadIn) 2 else 3) {
            var searchFrom = 0
            accepted.forEach { candidate ->
                val rel = segmentText.indexOf(candidate, searchFrom, ignoreCase = true)
                val pos = if (rel >= 0) baseOffset + rel else baseOffset + searchFrom
                if (rel >= 0) searchFrom = rel + candidate.length
                found += pos to candidate
            }
        }
    }
    val leadInRanges = mutableListOf<IntRange>()
    listLeadIn.findAll(text).forEach { match ->
        val group = match.groups[1] ?: return@forEach
        leadInRanges += group.range
        extractListCandidates(group.value, group.range.first, requireLeadIn = true)
    }
    // Also detect standalone comma-separated Title-Case runs of 3+ items anywhere in spoken replies.
    if (leadInRanges.isEmpty()) {
        val listItem = """$proper(?: +(?:$proper|of|the|a|an|in|to|on|for|at|by|from|with|into|und|der|die|das)){0,5}"""
        Regex("""($listItem(?:\s*,\s*$listItem){1,}(?:\s*,?\s+(?:and|or)\s+$listItem)?)""")
            .findAll(text).forEach { match ->
                extractListCandidates(match.groupValues[1], match.groups[1]!!.range.first, requireLeadIn = false)
            }
    }
    return found.sortedBy{it.first}.map{it.second}.distinctBy{it.lowercase(java.util.Locale.ROOT)}.take(24)
}

internal fun talkUsesGroundedCardReferences(names:List<String>,grounded:List<TalkTitleCard>,decision:Boolean):Boolean {
    if(grounded.isEmpty())return false
    if(decision)return names.size<=grounded.size
    fun normal(value:String)=value.lowercase(java.util.Locale.ROOT).filter{it.isLetterOrDigit()}
    val references=setOf("it","that","this","themovie","thefilm","theseries","thattitle","thistitle")
    return names.all { name -> normal(name) in references||grounded.any{card->
        name==card.key||listOfNotNull(card.title,card.originalTitle).any{normal(it)==normal(name)}
    } }
}
