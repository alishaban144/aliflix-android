package com.aliflix.app.talk

import org.json.JSONArray
import org.json.JSONObject

internal fun TalkSceneContext.pauseKey() = "$identity:$revision:" + (anchorSeconds * 1000).toLong()

/** Retain the previous utterance even if Live answered without a tool call. */
internal class TalkPauseQuestions {
    private data class Question(val pause: String, val turn: Long, val text: String)
    private var current: Question? = null
    private var previous: Question? = null
    fun remember(pause: String, turn: Long, text: String) {
        val last = current
        if (last == null || last.pause != pause) previous = null
        else if (last.turn != turn) previous = last
        current = Question(pause,turn,text)
    }
    fun preceding(pause: String, turn: Long): String? =
        (current.takeIf { it?.turn != turn } ?: previous)?.takeIf { it.pause == pause }?.text
    fun clear() { current = null; previous = null }
}

internal fun sameTalkPause(before: JSONObject, now: JSONObject): Boolean {
    val start = before.optDouble("positionSeconds", before.optDouble("position"))
    val end = now.optDouble("positionSeconds", now.optDouble("position"))
    return listOf("requestId", "contentKey", "id", "type", "season", "episode", "subtitleEdition")
        .all { before.optString(it) == now.optString(it) } && start.isFinite() && end.isFinite() &&
        end - start in 0.0..0.1
}

/** Search adjacent exchanges for the referent behind "why that one?" without
 * importing a previous timestamp, playback instruction or answer as evidence. */
internal fun talkSceneLookup(question: String, clues: String, previous: String?): String {
    if (parseTalkRecallRequest(question, Double.MAX_VALUE).mode in
        setOf(TalkRecallMode.TIMESTAMP, TalkRecallMode.RECAP, TalkRecallMode.PREVIOUS)) return question
    val followUp = question.trim().split(Regex("\\s+")).size <= 8 ||
        Regex("(?i)\\b(he|she|they|him|her|it|that|those|these|so|then)\\b").containsMatchIn(question)
    val prior = previous.takeIf { followUp }.orEmpty()
    val clueText = when {
        talkRecordedEvidenceQuestion(question) -> "footage video recording screen displayed pictures $prior $clues"
        asksAboutStagedMotive.containsMatchIn(question) -> "pretend plan help represent staging $prior $clues"
        else -> "$prior $clues"
    }
    val extra = clueText
        .split(Regex("[^\\p{L}]+")).filter { it.length >= 4 &&
            it.lowercase() !in setOf("earlier","previous","before","recap","beginning","seconds","minutes") }
        .distinct().take(12).joinToString(" ")
    return if (extra.isBlank()) question else "$question $extra".take(1500)
}

internal fun talkSupplementalFrames(scene: TalkSceneContext, earlier: List<TalkSceneFrame>, sent: Set<Double>) =
    (earlier + scene.frames).filter { frame -> frame.jpeg.isNotEmpty() &&
        frame.seconds in 0.0..scene.anchorSeconds && sent.none { kotlin.math.abs(it - frame.seconds) < .1 } }
        .distinctBy { (it.seconds * 10).toLong() }.take(4).sortedBy { it.seconds }

/** The full narrative and current images were sent before speech. Send only
 * the question-specific passages and their surrounding context on the blocking
 * path. Preserve the full selection for recaps and explicit time requests. */
internal fun focusedTalkSceneReply(metadata: JSONObject, question: String = ""): JSONObject {
    val recall = metadata.optJSONObject("episodeRecall") ?: return compactTalkSceneMetadata(metadata)
    if (recall.optString("mode") !in setOf("search","context")) return compactTalkSceneMetadata(metadata)
    val result = JSONObject()
    for (field in listOf("title","type","season","episode","anchorSeconds","storyState","heardDialogue"))
        result.put(field,metadata.opt(field))
    val focused = JSONObject()
    for (field in listOf("anchorSeconds","roleEvidence","matchingExchanges","earlierRecordingCues","mode","captionEdition"))
        focused.put(field,recall.opt(field))
    val transcript = recall.optJSONObject("storyThroughAnchor")?.optString("timedTranscript").orEmpty()
    focused.put("recentDialogue",transcript.trim().lines().takeLast(18).joinToString("\n").takeLast(2200))
    result.put("episodeRecall",focused)
    val roles = recall.optJSONObject("roleEvidence")
    val addresses = roles?.optJSONArray("directAddresses") ?: JSONArray()
    val linked = (addresses.length()-1 downTo 0).map { addresses.getJSONObject(it) }
        .firstOrNull { it.optString("inferredSpeaker").isNotBlank() }
    if (linked != null) {
        val speaker = linked.getString("inferredSpeaker")
        val claims = linked.getJSONArray("nearbyFirstPerson")
        result.put("speakerPerspective",JSONObject().put("speaker",speaker)
            .put("listener",linked.getString("addressedTo"))
            .put("basis","Reciprocal addresses and the viewer's reference agree with the first-person exchange.")
            .put("speakerLines",JSONArray((0 until claims.length()).map { "$speaker — ${claims.getString(it)}" })))
    }
    val missingMaker = roles?.has("makerExchangeFound") == true && !roles.getBoolean("makerExchangeFound")
    val missingBlame = roles?.has("responsibilityExchangeFound") == true && !roles.getBoolean("responsibilityExchangeFound")
    val needsExactWords = talkExactDialogueQuestion(question)
    metadata.optJSONObject("storyUnderstanding")?.let { analysis ->
        // A compiler citation can point to the right exchange without proving
        // who created something or who is at fault. Keep its references but
        // suppress speculative assignments when the dialogue is silent.
        val safe = JSONObject().put("supportingDialogue",analysis.opt("supportingDialogue"))
        if (!missingMaker && !missingBlame && !needsExactWords) {
            for (field in listOf("characters","facts","explanation","premiseChecks","unknowns"))
                safe.put(field,analysis.opt(field))
        }
        result.put("storyUnderstanding",safe)
    }
    metadata.optJSONObject("storyResearch")?.let { research ->
        val selected = JSONObject()
        for (field in listOf("currentCallback","callbackSpeakerEvidence","earlierEncounter","earlierIntentExchanges",
            "corroboratedBackground","mentionedCharacters")) {
            if (!needsExactWords || field != "corroboratedBackground") selected.put(field,research.opt(field))
        }
        val localMatches = focused.optJSONArray("matchingExchanges") ?: JSONArray()
        if (localMatches.length() == 0) {
            selected.put("supportingDialogue",research.opt("supportingDialogue"))
        } else if (talkDiscoveryEvidenceQuestion(question)) {
            // A match for the person or object can still omit what they actually
            // found. Keep the independent retrieval pass's additional timed cues.
            val localTimes = buildSet {
                for (i in 0 until localMatches.length()) {
                    val exchange = localMatches.optJSONObject(i)?.optJSONArray("exchange") ?: continue
                    for (j in 0 until exchange.length()) {
                        exchange.optJSONArray(j)?.optDouble(0)?.takeIf(Double::isFinite)?.let { add((it * 100).toLong()) }
                    }
                }
            }
            research.optJSONArray("supportingDialogue")?.let { cues ->
                selected.put("supportingDialogue",JSONArray((0 until cues.length()).asSequence().mapNotNull { cues.optJSONArray(it) }
                    .filter { it.optDouble(0).isFinite() && (it.optDouble(0) * 100).toLong() !in localTimes }
                    .take(20).toList()))
            }
        }
        result.put("storyResearch",selected)
    }
    return result
}

/** Place the task's epistemic distinction next to the question, after evidence. */
private val asksAboutWording = Regex("""(?iu)\b(?:the (?:word|phrase|term)|translat\w*|what .{0,55} mean here|was (?:that|it) a threat)\b""")
private val asksAboutDirection = Regex("""(?iu)\b(?:direction|the other way around|who (?:is|was) (?:offering|asking|giving)|asking .{1,35} to (?:give|offer|send))\b""")
internal fun talkExactDialogueQuestion(question: String): Boolean =
    asksAboutWording.containsMatchIn(question) || asksAboutDirection.containsMatchIn(question)
private val asksAboutDiscovery = Regex("""(?iu)\b(?:evidence|clue|proof|recording|footage)\b.{0,90}\b(?:doubt|question|realiz\w*|suspect\w*|find|found|discover\w*)\b""")
private val asksAboutStagedMotive = Regex("""(?iu)\b(?:trying to get out of|why .{0,55} (?:want|wanted) .{1,40} to call|why .{0,45} stag(?:e|ed|ing)|why .{0,45} pretend\w*)\b""")
private val asksAboutWrongTarget = Regex("""(?iu)\b(?:wrong (?:person|car|woman|man|target|house)|mistaken identity|confus\w+ .{0,45} with)\b""")
internal fun talkDiscoveryEvidenceQuestion(question: String): Boolean = asksAboutDiscovery.containsMatchIn(question)
internal fun talkRecordedEvidenceQuestion(question: String): Boolean = talkDiscoveryEvidenceQuestion(question) &&
    Regex("""(?iu)\b(?:screen|display|image|picture|video|recording|footage|photo\w*)\b""").containsMatchIn(question)

internal fun earlierTalkEvidenceFramePositions(matches: List<Double>, anchor: Double): List<Double> =
    matches.filter { it.isFinite() && it >= 0.0 && it < anchor - 12.0 }.take(3)
        .flatMap { listOf(it, it + 5.0) }.distinct()

internal fun talkRecordingFrames(frames: List<TalkSceneFrame>, cues: List<Double>, anchor: Double): List<TalkSceneFrame> =
    cues.flatMap { at ->
        val candidate = frames.filter { it.seconds <= anchor && it.seconds in (at-18.0)..(at+8.0) }
        listOf(at,at-13.0,at+5.0).mapNotNull { target -> candidate.minByOrNull { kotlin.math.abs(it.seconds - target) } }
    }.distinctBy { it.seconds }.take(4)
private val quoteBeforeInterpretation = Regex("""(?iu)\b(?:take|read|interpret)\s+([^?.!]{4,60}?)\s+as\b""")
private val quoteWord = Regex("""[\p{L}\p{N}]+""")

/** Match an unquoted, nearly identical phrase only against the played cue.
 * The last word has to agree and the cue must be unambiguous. */
internal fun clarifyTalkHeardQuote(question: String, recall: JSONObject?): String {
    if (recall == null || !asksAboutWording.containsMatchIn(question)) return question
    val quote = quoteBeforeInterpretation.find(question)?.groups?.get(1) ?: return question
    val heardWords = quoteWord.findAll(quote.value.lowercase()).map { it.value }.toList()
    val heard = heardWords.joinToString("")
    if (heardWords.size < 2 || heard.length < 8) return question
    val transcript = recall.optJSONObject("storyThroughAnchor")?.optString("timedTranscript").orEmpty()
    val candidates = transcript.lineSequence().filter { it.substringBefore('\t').toDoubleOrNull() != null }
        .map { it.substringAfter('\t').trim() }.filter { it.isNotBlank() }.distinct().filter { cue ->
            val words = quoteWord.findAll(cue.lowercase()).map { it.value }.toList()
            if (words.size !in 2..6 || words.last() != heardWords.last()) return@filter false
            val actual = words.joinToString("")
            when {
                heard.length == actual.length -> heard.indices.count { heard[it] != actual[it] } <= 1
                heard.length == actual.length + 1 -> heard.indices.any { heard.removeRange(it,it+1) == actual }
                actual.length == heard.length + 1 -> actual.indices.any { actual.removeRange(it,it+1) == heard }
                else -> false
            }
        }.take(2).toList()
    val canonical = candidates.singleOrNull()?.trimEnd('.', '?', '!') ?: return question
    return question.replaceRange(quote.range, "\"$canonical\"")
}

internal fun talkSceneQuestionFocus(question:String):String =
    (if (asksAboutWording.containsMatchIn(question))
        "Check the relevant quoted line in the played dialogue. Speech recognition can split or substitute sounds. If the rest of the question clearly refers to a line in the scene, answer that line directly instead of explaining a literal mishearing. Distinguish the possible readings and what the characters can establish at this pause. "
    else "") +
    (if (asksAboutDirection.containsMatchIn(question))
        "Answer from what the specific message itself states or leaves unstated. Identify the directions explicitly. Who might offer something and who might be asking the other side to provide it? If the words lack a giver or recipient, that omission explains the ambiguity. Leave out theories or general explanations of the language, its structure, technology or later events unless the viewer specifically asks for them. "
    else "") +
    (if (talkDiscoveryEvidenceQuestion(question))
        "Identify the specific discovery that changed the character's belief. If they found a document, file or recording, say what was written, shown or heard in it and how that differed from what they previously believed. Identify the medium when the earlier story establishes it. Finding a hidden object or file is not enough to explain why it changed their mind. Report what the evidence showed and what the character concluded separately. Do not treat either depiction as objective proof. "
    else "") +
    (if (asksAboutStagedMotive.containsMatchIn(question))
        "Distinguish the role the planner pretends to play during the setup from the actual goal they explained before it. Say what the call or staged intervention was meant to achieve. Use the named intended target from the preceding exchange when supported. Keep that target separate from whoever became involved by mistake. Do not invent a payment or motive. "
    else "") +
    (if (asksAboutWrongTarget.containsMatchIn(question))
        "State directly whether they reached the intended target. Identify the other person only as far as the immediate scene and earlier dialogue establish. A name from the question belongs to the intended person unless the footage establishes otherwise. Do not assign the other person a job, name or relationship from background knowledge or a later scene. "
    else "") +
    (if (Regex("""(?iu)\b(?:why|warum|لماذا)\b.{0,70}\b(?:have to|has to|needs? to|must|keep|keeps|muss|immer wieder|يجب|يضطر)\b""").containsMatchIn(question))
        "Give the concrete reason the action is necessary. For a recurring decision, identify the underlying condition explicitly, what would happen if the character stopped, and who would notice or be affected, when established. Distinguish that practical reason from how they feel about it. Keep it to two short sentences. "
    else "") +
    (if(Regex("(?i)\\b(?:nervous|worried|afraid|scared|guilty|anxious|panicked|worry|fear)\\b").containsMatchIn(question))
        "This asks about a character's worry or guilt. Lead with what that named character BELIEVES happened or FEARS may be discovered, then connect the specific earlier action to the present risk in two or three clear sentences. A character's account alone does not prove that event actually occurred. Do not assert that the feared event was objectively fatal, or that evidence will prove it. Do not invent records, documents or other evidence items absent from the supplied scene. Preserve this belief-versus-fact distinction explicitly in the answer."
    else "")+(if(Regex("(?i)\\b(?:but|instead|whereas|while)\\b").containsMatchIn(question))
        " Explain BOTH sides of the requested contrast, including what remains possible and what does not, before giving the reason. Do not answer just one side." else "")+
    (if(question.count{it=='?'}>1)" Answer every question separately in the order asked. Resolve the helper or visitor against the specific current exchange and earlier dialogue. If more than one person helped at that location, distinguish who helped with each action rather than silently choosing a generic occupational role." else "")

/** Keep the selected timed dialogue once. The complete local index is retained
 * by the player; it need not be replayed into every model turn. */
internal fun compactTalkRecall(original:JSONObject):JSONObject {
    val wire=JSONObject(original.toString())
    val prefix=wire.optJSONObject("storyThroughAnchor")?:return wire
    val transcript=prefix.optString("timedTranscript")
    if(transcript.isBlank())return wire
    val entries=linkedSetOf<String>()
    fun retain(text:String){
        Regex("(?m)(?=^\\d+(?:\\.\\d+)?\\t)").split(text).map(String::trim).filter(String::isNotBlank).forEach(entries::add)
    }
    retain(transcript)
    val windows=wire.optJSONArray("scenes")?:JSONArray()
    for(index in 0 until windows.length())windows.optJSONObject(index)?.let { window->
        retain(window.optString("timedTranscript"));window.remove("timedTranscript")
    }
    prefix.put("timedTranscript",entries.sortedBy{it.substringBefore('\t').toDoubleOrNull()?:Double.MAX_VALUE}.joinToString("\n","","\n"))
    prefix.put("includedCues",entries.size)
    prefix.remove("dialogue") // Same selected lines are already timestamped above.
    wire.remove("timelineIndex")
    return wire
}

internal fun compactTalkSceneMetadata(original:JSONObject)=JSONObject(original.toString()).apply{
    optJSONObject("episodeRecall")?.let{put("episodeRecall",compactTalkRecall(it))}
    val research=optJSONObject("storyResearch")
    val prefix=optJSONObject("episodeRecall")?.optJSONObject("storyThroughAnchor")
    if(research?.optString("mode")=="direct_player_evidence"&&prefix!=null){
        val supportingQuotes=linkedSetOf<String>()
        val supporting=research.optJSONArray("supportingDialogue")?:JSONArray()
        for(index in 0 until supporting.length()){
            val row=supporting.optJSONArray(index)?:continue
            supportingQuotes.add(String.format(java.util.Locale.ROOT,"%.2f",row.getDouble(0))+"\t"+row.getString(2).replace('\n',' '))
        }
        val quotes=prefix.optString("timedTranscript").lineSequence().filter{it.isNotBlank()&&it !in supportingQuotes}.toList()
        prefix.put("timedTranscript",quotes.joinToString("\n","","\n")).put("includedCues",quotes.size)
            .put("additionalQuestionEvidence","storyResearch.supportingDialogue")
        research.put("evidenceKind","Actual selected-cut character utterances, not independently certified actions. These passages were selected for this question; read them before the broader recall index.")
        // These invariants already live in the versioned system/scene contract.
        research.remove("instruction");research.remove("scope")
        research.optJSONArray("mentionedCharacters")?.let{names->for(index in 0 until names.length())names.optJSONObject(index)?.remove("scope")}
        remove("captureDiagnostic")
    }
}
