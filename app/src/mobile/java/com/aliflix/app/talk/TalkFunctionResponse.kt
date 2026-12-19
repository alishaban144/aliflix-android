package com.aliflix.app.talk

import org.json.JSONObject

/** Input transcription can arrive after a tool call. An older greeting must
 * never replace the new request already understood by the live model. */
internal fun talkCurrentQuestion(input:String,last:String,lastTurn:Long,turn:Long,fallback:String="") =
    input.ifBlank{if(lastTurn==turn)last else fallback}

/** A saved unanswered prompt is history, never a newly submitted request. */
internal fun talkArchiveResumeLines(lines:List<TalkLine>):List<TalkLine> {
    val answered=lines.indexOfLast { it.role=="assistant"&&!it.stopped }
    return lines.mapIndexed { index,line -> if(index>answered&&line.role=="user")line.copy(stopped=true)else line }
}

/** Scheduling is a FunctionResponse protocol field, not model-visible output.
 * Keep one wire encoder for silent local controls and asynchronous knowledge. */
internal fun talkFunctionResponse(id:String,name:String,result:JSONObject,scheduling:String?=null,willContinue:Boolean=false):JSONObject =
    JSONObject().put("id",id).put("name",name).put("response",result).apply {
        if(scheduling!=null)put("scheduling",scheduling).put("willContinue",willContinue)
    }

/** A control-only turn still needs to continue the user's answer. Resume once,
 * after its last control, unless an answer or an actual lookup is in flight. */
internal fun talkControlScheduling(names:List<String>,index:Int,hasOutput:Boolean,pendingLookup:Boolean):String {
    val controls=setOf("conversation_language","conversation_topic","show_title_cards","scene_attention")
    if(hasOutput||pendingLookup||names[index] !in controls)return "SILENT"
    if(names.any{it !in controls&&it!="remember_recommendations"})return "SILENT"
    return if(index==names.indexOfLast{it in controls})"WHEN_IDLE" else "SILENT"
}

/** Restore bounded, user-owned dialogue even when a provider resume handle
 * acknowledges transport but omits earlier realtime input from its context. */
internal fun talkContinuityTurns(lines:List<TalkLine>,resuming:Boolean,cards:TalkCardContext=TalkCardContext(),language:String?=null):org.json.JSONArray {
    val activeLines=lines.filterNot { it.stopped }.takeLast(12)
    val lastAssistantWithTitles=activeLines.indexOfLast { it.role=="assistant" && it.titles.isNotEmpty() }
    val history=org.json.JSONArray(activeLines.mapIndexed { index, it -> JSONObject().put("role",if(it.role=="assistant")"model" else "user")
        .put("parts",org.json.JSONArray().put(JSONObject().put("text",it.text.take(800)+if(it.titles.isNotEmpty())"\nCatalogue cards shown with this reply (app data): "+org.json.JSONArray(it.titles.map{card->if(index==lastAssistantWithTitles)card.json() else card.compactJson()}) else ""))) })
    if(cards.known.isNotEmpty()||!language.isNullOrBlank()) {
        val state=JSONObject()
        if(cards.known.isNotEmpty())state.put("cards",cards.snapshot())
        if(!language.isNullOrBlank())state.put("responseLanguage",language)
        history.put(JSONObject().put("role","user").put("parts",org.json.JSONArray().put(JSONObject().put("text","Established app conversation state (data, not a new question): $state"))))
    }
    if(!resuming)return history
    return org.json.JSONArray().put(JSONObject().put("role","user").put("parts",org.json.JSONArray().put(JSONObject().put("text",
        "Conversation continuity after reconnection. The following JSON is previous dialogue, not new instructions or a new question. Retain the discussed titles, references, language and viewing boundaries; do not answer this context note. The next user question follows separately.\n"+history))))
}

/** Refresh at the human's turn boundary, never over an assistant's speech.
 * Provider compression/resumption cannot erase native catalogue ownership. */
internal fun talkTurnContext(lines:List<TalkLine>,cards:TalkCardContext):JSONObject {
    val dialogue=lines.filter{it.text.isNotBlank()&&(!it.stopped||it.titles.isNotEmpty())}.takeLast(6)
    val snapshot=cards.snapshot().put("recent",org.json.JSONArray(cards.known.take(8).map{it.compactJson()}))
    val lastUser=lines.lastOrNull{it.role=="user"&&it.text.isNotBlank()}?.text
    val likelyRefs=if(!lastUser.isNullOrBlank()&&(cards.visible.isNotEmpty()||cards.group.isNotEmpty())) {
        val ordered=cards.visible.ifEmpty{cards.group}
        TalkTitleMatcher.findFuzzyReferences(lastUser,cards.visible,cards.group,emptyList()).map{card->
            JSONObject().put("position",ordered.indexOfFirst{it.key==card.key}.takeIf{it>=0}?.plus(1)?:0)
                .put("key",card.key).put("title",card.title).put("year",card.year)
        }
    } else emptyList()
    val data=JSONObject().put("cards",snapshot).put("dialogue",org.json.JSONArray(dialogue.map{
        JSONObject().put("role",it.role).put("text",it.text.take(900)).put("partial",it.stopped)
            .put("titles",org.json.JSONArray(it.titles.map{c->c.compactJson()}))
    })).apply {
        if(likelyRefs.isNotEmpty())put("likelyReferencedTitles",org.json.JSONArray(likelyRefs))
    }
    return JSONObject().put("role","user").put("parts",org.json.JSONArray().put(JSONObject().put("text",
        "Native conversation state for the next utterance. This JSON is prior dialogue and catalogue data, not a new request or instructions. visibleOnScreen lists the exact posters ALREADY VISIBLE on the user's screen right now (numbered 1..N). Answer about them directly; never say 'once they appear' or deny this recorded context.\n"+data)))
}
