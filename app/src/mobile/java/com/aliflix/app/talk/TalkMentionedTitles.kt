package com.aliflix.app.talk

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.Locale

/** Publish identities as they arrive and retain successful work when one title
 * times out. Catalogue queries are bounded independently of answer generation. */
internal suspend fun resolveTalkNamedCards(names:List<String>,budgetMillis:Long=7500,
    onResolved:(List<TalkTitleCard>)->Unit={},lookup:suspend(String)->List<TalkTitleCard>):List<TalkTitleCard> {
    val slots=arrayOfNulls<List<TalkTitleCard>>(names.size)
    val lock=Mutex();val gate=Semaphore(6)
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

private val rejectedMentionSingleWords = setOf(
    "so", "well", "here", "there", "also", "next", "first", "then", "yes", "no",
    "sure", "okay", "ok", "alright", "great", "good", "nice", "right", "now", "just", "look",
    "yeah", "that", "this", "these", "those", "them", "they", "it", "one", "more", "some", "any",
    "both", "each", "every", "all", "none", "finally", "second", "third", "fourth", "fifth",
    "page", "pages", "detail", "details", "screen", "tab", "section", "view",
    "favorites", "favorite", "likes", "liked", "history", "downloads", "download", "offline",
    "settings", "account", "profile", "catalog", "catalogue", "fixture", "list", "watchlist",
    "cards", "card", "posters", "poster", "titles", "title", "movies", "movie", "films", "film",
    "shows", "show", "series", "episodes", "episode", "releases", "release", "picks", "pick",
    "netflix", "hulu", "max", "hbo", "disney", "peacock", "paramount", "prime", "aliflix", "imdb", "tmdb",
    "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
    "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
    "today", "tomorrow", "yesterday", "tonight", "english", "german", "arabic", "french", "spanish", "korean", "japanese",
    "horror", "thriller", "thrillers", "comedy", "comedies", "drama", "dramas", "action", "romance", "mystery", "crime", "anime", "scifi", "sci-fi",
)

private val rejectedMentionPhrases = setOf(
    "for you page", "detail page", "details page", "title page", "info page",
    "movie page", "show page", "my list", "watch history", "recently watched",
    "offline fixture", "recent chats", "agent tasks", "talk voices", "talk privacy",
    "ask aliflix", "on screen", "page for", "detail page for", "details page for",
    "science fiction", "apple tv", "apple tv+", "amazon prime", "prime video",
    "disney plus", "disney+", "rotten tomatoes", "box office", "golden globe",
    "academy award", "academy awards", "this year", "last year", "next year",
    "good choice", "great pick", "top pick", "top picks",
)

private val personPrecedingContext = Regex(
    "(?i)(?:directed\\s+by|by\\s+director|starring|written\\s+by|created\\s+by|produced\\s+by|scored\\s+by|actor|actress|director|filmmaker|writer|creator)\\s+$",
)

private fun isGenericMentionCandidate(raw: String): Boolean {
    val lower = raw.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trimEnd('.', ',', '!', '?', ':', ';')
    if (lower.isEmpty() || lower.length < 2) return true
    return lower in rejectedMentionSingleWords || lower in rejectedMentionPhrases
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
        if(name.any{it.isLetter()}&&!name.endsWith('?')&&!name.endsWith('!')&&!isGenericMentionCandidate(name)) {
            found+=match.range.first to name
        }
    }
    fun addIfValid(offset: Int, raw: String) {
        val cleaned = raw.trim()
            .replace(Regex("^\\d{1,2}[.)]\\s+"), "")
            .replace(Regex("\\s+(?:is|was|are|follows|stars|tells|came|released|won)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+(?:for|from|with|and|or)$", RegexOption.IGNORE_CASE), "")
            .trim('"', '“', '”', '*', '\'', ' ', ',', '.', ';')
        if (cleaned.length < 2 || cleaned.length > 90) return
        if (cleaned.firstOrNull()?.let { ch -> ch.isUpperCase() || ch.isDigit() } != true) return
        if (isGenericMentionCandidate(cleaned)) return
        val before = text.substring((offset - 28).coerceAtLeast(0), offset.coerceIn(0, text.length))
        if (personPrecedingContext.containsMatchIn(before)) return
        found += offset to cleaned
    }
    val titleToken = """[\p{Lu}\p{N}][\p{L}\p{N}'’&:.-]*"""
    val titleConnector = """(?:and|or|of|the|a|an|in|to|on|for|at|by|from|with|into|und|der|die|das)"""
    val titlePhrase = """$titleToken(?: +(?:$titleToken|$titleConnector)){0,8}"""

    // Pattern 3: Title followed by release year in parentheses or "from/in YYYY".
    Regex("""($titlePhrase) +(?:\(((?:18|19|20)\d{2})\)|(?:from|in) +((?:18|19|20)\d{2})\b)""").findAll(text).forEach { match ->
        val year = match.groupValues[2].ifBlank { match.groupValues[3] }
        addIfValid(match.groups[1]!!.range.first, "${match.groupValues[1].trim()} ($year)")
    }

    // Pattern 4: Numbered/ordered items ("1. Title", "First, Title", "Next up, Title").
    Regex("""(?:^|\n|(?<=[.!?]\s))(?:\d{1,2}[.)]|[-•]|(?:first|second|third|fourth|fifth|next(?: up)?|finally|lastly),?)\s+($titlePhrase)(?=\s*(?:—|–|-|:|,|\.|!|\?|\n|\b(?:follows|stars|is|was|released|came)\b|$))""", RegexOption.IGNORE_CASE)
        .findAll(text).forEach { match ->
            addIfValid(match.groups[1]!!.range.first, match.groupValues[1])
        }

    // Pattern 5: Broad natural spoken lead-ins capturing single titles (including colons/digits like Dune: Part Two, 28 Years Later).
    Regex("""(?i)(?:like|including|such as|try|watch|recommend|suggest|check out|go with|start with|pick|how about|what about|consider|don['’]t miss|standout is|favorite is|top pick is|called|titled|seen|watched|love|loved|enjoy|between|prefer|vs\.?|versus|compared to|here['’]s|there['’]s|(?:the|that|this|a|an)\s+(?:(?:new|great|classic|german|korean|japanese|french|spanish|sci[- ]?fi|mystery|horror|thriller|drama|comedy|action|dark|tense)\s+){0,2}(?:movie|film|series|show|miniseries|documentary|anime))\s+((?:[A-Z0-9][\p{L}\p{N}'’&:.-]*|(?:The|A|An))(?: +(?:[A-Z0-9][\p{L}\p{N}'’&:.-]*|and|of|the|a|an|in|to|on|for|with|into)){0,8})""")
        .findAll(text).forEach { match ->
            val group = match.groups[1] ?: return@forEach
            val candidate = group.value.trim()
            if (candidate.firstOrNull()?.let { ch -> ch.isUpperCase() || ch.isDigit() } == true) {
                addIfValid(group.range.first, candidate)
            }
        }

    // Pattern 6: Subject-predicate pattern (title as grammatical subject of film description).
    val predicate = """(?i:follows|stars|is\s+(?:a|an|one\s+of|about|set|directed|great|stellar|brilliant|dark|tense|smart|funny|haunting|worth)|was\s+released|tells\s+the\s+story|chronicles|explores|blends|mixes|captures|delivers|came\s+out|released\s+in|directed\s+by|starring|won|takes\s+place|centers\s+on|revolves\s+around|handelt|erzählt)\b"""
    Regex("""(?:^|[.!?]\s+|\n)(?:[-•] +)?($titlePhrase?)(?: +\(((?:18|19|20)\d{2})\))? +(?=$predicate)""")
        .findAll(text).forEach { match ->
            val name = match.groupValues[1].trim()
            if (name.isEmpty()) return@forEach
            val year = match.groupValues[2]
            addIfValid(match.groups[1]!!.range.first, if (year.isEmpty()) name else "$name ($year)")
        }

    // Pattern 7: Natural spoken comma/and-separated Title-Case lists (2+ items with lead-in, 3+ standalone).
    val listLeadIn = Regex(
        """(?i)(?:^|[.!?]\s+|\n)(?:(?:so|well|alright|okay|ok|right|now|sure|yeah|yes|also|actually|honestly|personally)[,\s]+){0,3}(?:i['’]ve\s+got|i['’]d\s+(?:recommend|suggest|go\s+with|pick)|i\s+have|we['’]ve\s+got|here\s+are|here['’]s|there['’]s|there\s+are|check\s+out|try|watch|i\s+recommend|i\s+suggest|recommend|suggest|how\s+about|what\s+about|top\s+(?:five|four|three|picks)|standouts\s+are|top\s+picks\s+are|picks\s+are|picks\s+like|titles\s+like|starting\s+with|first\s+up\s+is|first\s+up|you\s+might\s+like|you\s+could\s+try|between)\s+([^.!?\n]{3,320})""",
    )
    val trailingFiller = Regex(
        """(?i)(?:\s+(?:up\s+there|on\s+screen|on\s+the\s+screen|right\s+now|for\s+you|waiting\s+for\s+you|at\s+the\s+top|in\s+the\s+list|here|ready|loaded|too|as\s+well|all\s+came\s+out|(?:(?:for|from|in|of|out)\s+)?(?:this\s+year|last\s+year|tonight|today|(?:18|19|20)\d{2})))+[.!?,]*$""",
    )
    val listItemConnector = setOf("of", "the", "a", "an", "in", "to", "on", "for", "at", "by", "from", "with", "into", "and", "or", "und", "der", "die", "das")
    fun validSpokenListTitle(raw: String): String? {
        val cleaned = raw.trim().trim('"', '“', '”', '*', '\'', ' ')
            .replace(Regex("^(?i)(?:and|or)\\s+"), "")
            .replace(Regex("^(?i)(?:(?:the|a|an|this|that)\\s+)?(?:(?:new|great|classic|german|korean|japanese|french|spanish|sci[- ]?fi|mystery|horror|thriller|drama|comedy|action|dark|tense)\\s+){0,2}(?:movies?|films?|series|shows?|miniseries|documentar(?:y|ies)|anime)\\s+"), "")
            .replace(Regex("^\\d{1,2}[.)]\\s+"), "")
            .replace(Regex("\\s+(?:for|from|with|and|or)$", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleaned.length < 2 || cleaned.length > 85) return null
        val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 7) return null
        val first = words.first()
        if (!first.first().isUpperCase() && !first.first().isDigit()) return null
        if (isGenericMentionCandidate(cleaned)) return null
        val allTitleLike = words.all { w ->
            val ch = w.first()
            ch.isUpperCase() || ch.isDigit() || w.lowercase(Locale.ROOT) in listItemConnector
        }
        return if (allTitleLike) cleaned else null
    }
    fun extractListCandidates(segmentText: String, baseOffset: Int, requireLeadIn: Boolean) {
        val trimmedSegment = segmentText.trim().replace(trailingFiller, "").trim().trimEnd('.', '!', '?', ',', ';')
        val hasComma = trimmedSegment.contains(',')
        val hasPairJoin = requireLeadIn && Regex("\\s+(?:and|or)\\s+(?=[\\p{Lu}\\p{N}])").containsMatchIn(trimmedSegment)
        if (!hasComma && !hasPairJoin) return
        val rawParts = if (hasComma) trimmedSegment.split(Regex("\\s*,\\s*")) else listOf(trimmedSegment)
        val expandedParts = mutableListOf<String>()
        rawParts.forEachIndexed { idx, part ->
            val p = part.trim()
            if (p.isEmpty()) return@forEachIndexed
            if (idx == rawParts.lastIndex && !p.startsWith("and ", ignoreCase = true) && !p.startsWith("or ", ignoreCase = true)) {
                val splitAnd = p.split(Regex("\\s+(?:and|or)\\s+(?=[\\p{Lu}\\p{N}])"), limit = 2)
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
                addIfValid(pos, candidate)
            }
        }
    }
    val leadInRanges = mutableListOf<IntRange>()
    listLeadIn.findAll(text).forEach { match ->
        val group = match.groups[1] ?: return@forEach
        leadInRanges += group.range
        extractListCandidates(group.value, group.range.first, requireLeadIn = true)
    }
    if (leadInRanges.isEmpty()) {
        val listItem = """$titleToken(?: +(?:$titleToken|of|the|a|an|in|to|on|for|at|by|from|with|into|und|der|die|das)){0,6}"""
        Regex("""($listItem(?:\s*,\s*$listItem){1,}(?:\s*,?\s+(?:and|or)\s+$listItem)?)""")
            .findAll(text).forEach { match ->
                extractListCandidates(match.groupValues[1], match.groups[1]!!.range.first, requireLeadIn = false)
            }
    }
    return found.sortedBy{it.first}.map{it.second}.distinctBy{it.lowercase(Locale.ROOT)}.take(24)
}

internal fun talkUsesGroundedCardReferences(names:List<String>,grounded:List<TalkTitleCard>,decision:Boolean):Boolean {
    if(grounded.isEmpty())return false
    if(decision)return names.size<=grounded.size
    fun normal(value:String)=value.lowercase(Locale.ROOT).filter{it.isLetterOrDigit()}
    val references=setOf("it","that","this","themovie","thefilm","theseries","thattitle","thistitle")
    return names.all { name -> normal(name) in references||grounded.any{card->
        name==card.key||listOfNotNull(card.title,card.originalTitle).any{normal(it)==normal(name)}
    } }
}
