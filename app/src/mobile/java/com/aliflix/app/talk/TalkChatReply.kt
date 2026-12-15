package com.aliflix.app.talk

// Some Live turns append the pointing arguments as a fenced transcript
// instead of delivering a function call. Never display or execute that text.
private val pointingBlock = Regex("""(?is)```(?:json)?\s*\{\s*"(?:frameId|currentFrameId|targets)"\s*:.*?(?:```|$)""")
private val pointingTail = Regex("""(?is)\{\s*"(?:frameId|currentFrameId|targets)"\s*:""")
private val pendingFence = Regex("""(?i)`{1,3}(?:j(?:s(?:o(?:n)?)?)?)?\s*$""")
private val pointingKeys = listOf("\"frameId\":", "\"currentFrameId\":", "\"targets\":")

private fun withoutPointingPayload(text: String): String {
    if ('`' !in text && '{' !in text) return text
    val stripped = pointingBlock.replace(text, "")
    val complete = pointingTail.find(stripped)?.range?.first
    val brace = stripped.lastIndexOf('{')
    val visible = when {
        complete != null -> stripped.take(complete)
        // Hold an incomplete first key across transcription fragments.
        brace >= 0 && pointingKeys.any { it.startsWith(stripped.substring(brace + 1).trim(), ignoreCase = true) } ->
            stripped.take(brace)
        else -> stripped
    }
    val pending = pendingFence.find(visible) ?: return visible
    // A closing fence belonging to ordinary content stays visible.
    return if (visible.indexOf("```") in 0 until pending.range.first) visible else visible.take(pending.range.first)
}

private val lineBreak = Regex("""(?i)<br\s*/?>""")
private val tableEnd = Regex("""(?i)</(?:table|tr|td|th)\s*>""")
private val layoutTag = Regex("""(?i)</?(?:font|table|tr|td|th|tbody|div|span)\b[^>]*>""")

/** A malformed Live continuation can append part of an unrelated HTML table
 * after the answer. Reject that orphaned fragment before saving conversation
 * history. Preserve normal paragraphs and comparisons containing < or >. */
private fun plainTalkText(text: String): String {
    if ('<' !in text) return text
    val end = tableEnd.find(text)
    val content = if (end != null && !text.take(end.range.first).contains("<table", ignoreCase = true)) {
        val layout = layoutTag.find(text)?.range?.first ?: end.range.first
        val boundary = lineBreak.find(text)?.range?.first ?: layout
        text.take(minOf(layout, boundary))
    } else text
    return layoutTag.replace(lineBreak.replace(content, "\n"), "")
}

/** Provider UI sidebands are not part of the viewer's answer, including when
 * their opening tag arrives across several transcription fragments. */
internal fun talkVisibleAnswer(text:String):String {
    if(talkOnlyStageDirections(text))return ""
    val clean=plainTalkText(withoutPointingPayload(Regex("(?is)<LMDX\\b[^>]*>.*?(?:</LMDX\\s*>|$)").replace(text,"")))
    val start=clean.lastIndexOf('<')
    return (if(start>=0&&"<LMDX>".startsWith(clean.substring(start),ignoreCase=true))clean.substring(0,start)else clean).trimEnd()
}

/** A provider's silence marker is not an answer to the pending question. */
internal fun talkOnlyStageDirections(text:String):Boolean =
    Regex("(?is)^\\s*<no\\s+speech>\\s*(?:\\{pause\\}\\s*)*$").matches(text)

/** One display reply belongs to a user turn, across provider/tool generations. */
internal class TalkChatReply {
    private var prefix=""
    private var segment=""
    private var titles=emptyList<TalkTitleCard>()
    private var sources=emptyList<TalkReference>()
    private var collectionCommitted=false
    fun reset(){prefix="";segment="";titles=emptyList();sources=emptyList();collectionCommitted=false}
    fun reconcileNamedCards(cards:List<TalkTitleCard>,baseline:List<TalkTitleCard> = titles){titles=(baseline+cards).distinctBy{it.key}.take(24)}
    fun attach(cards:List<TalkTitleCard>,evidence:List<TalkReference>) {
        if(!collectionCommitted&&cards.isNotEmpty()){
            titles=cards.toList();sources=evidence.distinctBy{it.url}.take(12);collectionCommitted=true;return
        }
        // A competing late search cannot replace a collection or its evidence.
        if(cards.isEmpty()||titles.map{it.key}==cards.map{it.key})sources=(sources+evidence).distinctBy{it.url}.take(12)
    }
    fun narrate(text:String,newSegment:Boolean,cards:List<TalkTitleCard>,evidence:List<TalkReference>) {
        if(newSegment){prefix=join(prefix,segment).takeLast(6000);segment=""}
        segment=text
        if(collectionCommitted)attach(cards,evidence)else{
            titles=(titles+cards).distinctBy{it.key}.take(24)
            sources=(sources+evidence).distinctBy{it.url}.take(12)
        }
    }
    fun line()=TalkLine("assistant",talkVisibleAnswer(join(prefix,segment)).takeLast(6000),sources,titles=titles)
    fun upsert(lines:List<TalkLine>):List<TalkLine> {
        val boundary=lines.indexOfLast{it.role=="user"}
        val index=(boundary+1 until lines.size).firstOrNull{lines[it].role=="assistant"}
        val reply=line()
        if(reply.text.isBlank()&&reply.titles.isEmpty())return lines
        return if(index==null)(lines+reply).takeLast(64) else
            lines.mapIndexedNotNull{at,value->when{at==index->reply;at>boundary&&value.role=="assistant"->null;else->value}}.takeLast(64)
    }
    private fun join(first:String,next:String):String {
        if(first.isBlank())return next
        if(next.isBlank()||first.endsWith(next))return first
        if(next.startsWith(first))return next
        val overlap=(minOf(first.length,next.length) downTo 1).firstOrNull{first.regionMatches(first.length-it,next,0,it)}?:0
        return if(overlap>0)first+next.drop(overlap)else first.trimEnd()+" "+next.trimStart()
    }
}
