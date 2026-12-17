package com.aliflix.app.talk

import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Source-bound retrieval for a single Live answer, with optional deeper analysis. */
internal class TalkStoryContext(private val scope:CoroutineScope,
    private val post:suspend(JSONObject)->JSONObject) {
    private val jobs=linkedMapOf<String,Deferred<JSONObject?>>()
    private var newestQuestion: String? = null
    private val ready=linkedMapOf<String,JSONObject>()
    private val baseSourcesReady=linkedMapOf<String,JSONObject>()
    private val questionSourcesReady=linkedMapOf<String,JSONObject>()
    private val analysedFrames=linkedMapOf<String,String>()
    private val preparedQuestions=linkedMapOf<String,String>()
    private val retryAfter=linkedMapOf<String,Long>()
    internal var issue="";private set
    internal var elapsedMs=0L;private set
    private var analysisDiagnostic: Pair<String,JSONObject>? = null
    fun analysisFor(question: String?): JSONObject? =
        analysisDiagnostic?.takeIf { it.first == question }?.second
    private fun pauseId(scene:TalkSceneContext)="${scene.identity}:${scene.revision}:${(scene.anchorSeconds*10).toLong()}"
    private fun memoryKey(scene:TalkSceneContext)="${pauseId(scene)}:${scene.metadata.optString("subtitleEdition")}:${scene.metadata.optJSONArray("dialogue")?.toString()?.hashCode()}"
    private fun frameKey(scene:TalkSceneContext)=scene.frames.joinToString{(it.seconds*10).toLong().toString()}
    private fun samePause(scene:TalkSceneContext):Boolean {
        val current = TalkPlayerConnection.current()?.talkScene()
        if (current != null) return current.identity == scene.identity && current.revision == scene.revision &&
            current.anchorSeconds - scene.anchorSeconds in 0.0..0.1 &&
            current.metadata.optString("subtitleEdition") == scene.metadata.optString("subtitleEdition")
        val snap = TalkPlayerConnection.current()?.talkSnapshot() ?: return false
        val pos = snap.optDouble("positionSeconds", snap.optDouble("position", Double.NaN))
        return pos.isFinite() && pos - scene.anchorSeconds in 0.0..0.1 && sameTalkPause(scene.metadata, snap)
    }
    fun clear(){newestQuestion=null;analysisDiagnostic=null;jobs.values.forEach{it.cancel()};jobs.clear();ready.clear();baseSourcesReady.clear();questionSourcesReady.clear();analysedFrames.clear();preparedQuestions.clear();retryAfter.clear()}
    fun cachedSources(scene:TalkSceneContext, question:String=""):JSONObject? =
        if (question.isNotBlank()) questionSourcesReady["${pauseId(scene)}:$question"] else baseSourcesReady[pauseId(scene)]
    fun attach(scene:TalkSceneContext, question:String = ""){
        val key = memoryKey(scene)
        val pid = pauseId(scene)
        val stored = ready[key]?.takeIf { preparedQuestions[key].isNullOrBlank() || preparedQuestions[key] == question }
            ?: cachedSources(scene, question)
        scene.metadata.remove("storyResearch")
        scene.metadata.remove("storyUnderstanding")
        stored?.let { scene.metadata.put(if(it.optString("status")=="research_ready") "storyResearch" else "storyUnderstanding", it) }
        scene.metadata.put("storyState", stored?.optString("status") ?:
            if (jobs.any { (id, job) -> id.startsWith("$pid:") && job.isActive }) "preparing" else "limited")
    }
    fun recallQuery(scene:TalkSceneContext,question:String):String = expandedTalkStoryQuery(question,
        scene.metadata.optJSONArray("dialogue")?.toString().orEmpty(),ready[memoryKey(scene)])
    fun prepare(scene:TalkSceneContext,host:TalkPlayerHost,question:String="",refresh:Boolean=false,
                evidence: JSONObject? = null, earlierFrames: List<TalkSceneFrame> = emptyList()):Deferred<JSONObject?> {
        if(!refresh)ready[memoryKey(scene)]?.takeIf{reusableTalkStoryMemory(it.optString("status"),it.optBoolean("deferred"),question.isNotBlank())&&
            (question.isBlank() || preparedQuestions[memoryKey(scene)]==question)&&
            (!talkCurrentIdentityQuestion(question)||analysedFrames[memoryKey(scene)]==frameKey(scene))}?.let{return CompletableDeferred(it)}
        if(SystemClock.elapsedRealtime()<(retryAfter[memoryKey(scene)]?:0L))return CompletableDeferred(null)
        val recall=evidence?:host.talkStoryEvidence()?:return CompletableDeferred(null)
        val prefix=recall.optJSONObject("storyThroughAnchor")?:return CompletableDeferred(null)
        val rawRows=prefix.optJSONArray("dialogue")?:JSONArray()
        val pid = pauseId(scene)
        val sceneKey = memoryKey(scene)
        val key=sceneKey+":"+rawRows.toString().hashCode()+":"+refresh+":"+question+":"+earlierFrames.joinToString { it.seconds.toString() }
        if (question.isNotBlank()) newestQuestion = "$pid:$question"
        else if (newestQuestion?.startsWith("$pid:") == true && jobs.any { (id, job) -> id.startsWith("$pid:") && job.isActive }) return CompletableDeferred(null)
        jobs[key]?.takeIf{it.isActive}?.let{return it}
        jobs.remove(key)
        val packet = buildTalkStoryPacket(scene, recall, question, refresh, earlierFrames)
        val began=SystemClock.elapsedRealtime()
        if (refresh) analysisDiagnostic = null
        return scope.async {
            val result=try{post(JSONObject().put("story",packet))}
            catch(cancelled:CancellationException){throw cancelled}
            catch(error:Exception){issue=error.message.orEmpty().take(180);null}
            if (!samePause(scene)) return@async null
            if (result?.optString("status") == "research_ready") {
                if (question.isBlank()) {
                    baseSourcesReady[pid] = result
                    while (baseSourcesReady.size > 4) baseSourcesReady.remove(baseSourcesReady.keys.first())
                } else {
                    questionSourcesReady["$pid:$question"] = result
                    while (questionSourcesReady.size > 4) questionSourcesReady.remove(questionSourcesReady.keys.first())
                }
            }
            // Opening research can finish after a more specific request or a seek.
            if (question.isNotBlank() && newestQuestion != "$pid:$question" ||
                question.isBlank() && newestQuestion?.startsWith("$pid:") == true) return@async null
            elapsedMs=SystemClock.elapsedRealtime()-began
            if (refresh && com.aliflix.app.BuildConfig.DEBUG && result != null) {
                analysisDiagnostic = question to JSONObject().put("status", result.optString("status"))
                    .put("failure",result.optString("preferredFailure")).put("code",result.optString("preferredMessage").take(150))
                    .put("ms",elapsedMs)
            }
            if(result?.optString("status") in setOf("grounded","research_ready"))issue=""
            if (result?.optString("status") !in setOf("grounded", "research_ready")) {
                if (issue != "No session for story context") {
                    retryAfter[sceneKey] = SystemClock.elapsedRealtime() + if (question.isBlank()) 2_000 else 10_000
                    while(retryAfter.size>8)retryAfter.remove(retryAfter.keys.first())
                }
            } else if (result != null) {
                val keepGrounded = result.optString("status") != "grounded" &&
                    ready[sceneKey]?.optString("status") == "grounded" &&
                    preparedQuestions[sceneKey] == question
                if (!keepGrounded) {
                    ready[sceneKey]=result
                    preparedQuestions[sceneKey]=question
                    analysedFrames[sceneKey]=frameKey(scene)
                    while(ready.size>4){val oldest=ready.keys.first();ready.remove(oldest);analysedFrames.remove(oldest);preparedQuestions.remove(oldest)}
                }
                retryAfter.remove(sceneKey)
            }
            result
        }.also{deferred->jobs[key]=deferred;while(jobs.size>4){jobs.remove(jobs.keys.first())?.cancel()}}
    }
    suspend fun await(scene:TalkSceneContext,host:TalkPlayerHost,question:String="",refresh:Boolean=false):JSONObject? {
        val work=prepare(scene,host,question,refresh)
        val result=withTimeoutOrNull(if(refresh||question.isNotBlank())20000 else 9500){work.await()}
        if (!samePause(scene)) return null
        val key = memoryKey(scene)
        return result?.takeIf { it.optString("status") in setOf("grounded", "research_ready") }
            ?: ready[key]?.takeIf { preparedQuestions[key] == question }
            ?: cachedSources(scene, question)
    }
}

/** Build a StoryRequest packet strictly clamped to the captured pause boundary. */
internal fun buildTalkStoryPacket(scene: TalkSceneContext, recall: JSONObject, question: String, refresh: Boolean,
    earlierFrames: List<TalkSceneFrame> = emptyList()): JSONObject {
    val anchor = scene.anchorSeconds
    val prefix = recall.optJSONObject("storyThroughAnchor") ?: JSONObject()
    val rawRows = prefix.optJSONArray("dialogue") ?: JSONArray()
    val clamped = JSONArray()
    var totalChars = 0
    for (i in 0 until rawRows.length()) {
        if (clamped.length() >= 5000) break
        val row = rawRows.optJSONArray(i) ?: continue
        val a = row.optDouble(0, Double.NaN)
        val b = row.optDouble(1, Double.NaN)
        val text = row.optString(2).trim().take(320)
        if (!a.isFinite() || !b.isFinite() || a < 0.0 || a > anchor || b < a || text.isEmpty()) continue
        if (totalChars + text.length > 120_000) break
        val end = minOf(b, anchor)
        clamped.put(JSONArray().put(a).put(end).put(text))
        totalChars += text.length
    }
    val chosen = if (!refresh) emptyList() else talkStoryPacketFrames(scene,question,earlierFrames)
    val packet = JSONObject().put("id", scene.metadata.optInt("id")).put("kind", scene.metadata.optString("type"))
        .put("title", scene.metadata.optString("title").take(180)).put("sourceKey", scene.key.take(600))
        .put("anchorSeconds", anchor).put("mode", if (refresh) "analysis" else "sources").put("question", question.take(1600))
        .put("dialogue", clamped)
        .put("transcriptComplete", question.isNotBlank() && prefix.optBoolean("complete") && rawRows.length() == clamped.length())
        .put("captionAlignment", recall.optJSONObject("playbackEvidence")?.optString("captionAlignment").orEmpty().take(80))
        .put("frames", if (!refresh) JSONArray() else JSONArray(chosen.map { JSONObject().put("seconds", it.seconds).put("data", Base64.encodeToString(it.jpeg, Base64.NO_WRAP)) }))
    val duration = recall.optJSONObject("playbackEvidence")?.optDouble("durationSeconds", 0.0)?.takeIf { it.isFinite() && it > 0 }
        ?: scene.metadata.optDouble("durationSeconds", 0.0).takeIf { it.isFinite() && it > 0 }
    duration?.let { packet.put("durationSeconds", it) }
    if (scene.metadata.optString("type") == "tv") {
        packet.put("season", scene.metadata.optInt("season", 1)).put("episode", scene.metadata.optInt("episode", 1))
    }
    val observation = scene.metadata.optJSONObject("groundedObservation")?.toString().orEmpty()
    val earlier = chosen.filter { frame -> earlierFrames.any { it.seconds == frame.seconds } }
    val insertContext = if (earlier.isEmpty()) "" else
        "Earlier insert frames in chronological order at " + earlier.joinToString { it.seconds.toString() } +
            " seconds. Examine this distinct earlier sequence before interpreting the current still. Read any visible file, recording or screen label and check moving imagery, audible cues in nearby dialogue and reflections. Identify the content the characters discovered and the medium when shown. An earlier conversation about obtaining an object does not establish its contents. Distinguish the depiction from the character's interpretation."
    val visualContext = listOf(insertContext,observation).filter { it.isNotBlank() }.joinToString("\n")
    if (visualContext.isNotEmpty()) packet.put("observation",visualContext.take(8000))
    return packet
}

internal fun talkStoryPacketFrames(scene: TalkSceneContext, question: String, earlier: List<TalkSceneFrame>): List<TalkSceneFrame> {
    val valid = { frame: TalkSceneFrame ->
        frame.jpeg.size in 1..160_500 && frame.seconds.isFinite() && frame.seconds in 0.0..scene.anchorSeconds
    }
    val earlierFrames = earlier.filter(valid).distinctBy { it.seconds }.take(3)
    val current = talkSceneSequence(scene,question,null).filter(valid)
        .filterNot { frame -> earlierFrames.any { it.seconds == frame.seconds } }
        .takeLast(4 - earlierFrames.size)
    return (earlierFrames + current).sortedBy { it.seconds }
}

/** Keep the slow compiler off the critical path when local evidence is sufficient. */
internal fun storyAnalysisWaitMs(investigate: Boolean, recall: JSONObject?, frameCount: Int): Long {
    val hasDialogue = (recall?.optJSONObject("storyThroughAnchor")?.optInt("includedCues") ?: 0) > 0
    val hasMatch = (recall?.optJSONArray("matchingExchanges")?.length() ?: 0) > 0
    val roles = recall?.optJSONObject("roleEvidence")
    val missingRole = roles?.has("makerExchangeFound") == true && !roles.getBoolean("makerExchangeFound")
    return when {
        missingRole || (!hasDialogue && !hasMatch) -> 4_200L
        investigate && (!hasMatch || frameCount < 2) -> 3_000L
        else -> 100L
    }
}

internal fun reusableTalkStoryMemory(status:String,deferred:Boolean,hasQuestion:Boolean)=
    status=="grounded" || status=="research_ready" && (!deferred || !hasQuestion)

/** Research expands retrieval terms, not factual assertions. The full earlier
 * transcript remains local and searchable rather than filling each Live turn. */
internal fun expandedTalkStoryQuery(question:String,currentDialogue:String,research:JSONObject?):String {
    val names=research?.optJSONArray("mentionedCharacters")?:JSONArray()
    val current=buildList { for(i in 0 until names.length()) {
        val name=if(names.opt(i) is String)names.getString(i)else names.optJSONObject(i)?.optString("name").orEmpty()
        val terms=name.split(Regex("[^\\p{L}]+" )).filter{it.length>=3}
        if(terms.any{Regex("(?iu)\\b"+Regex.escape(it)+"\\b").containsMatchIn(currentDialogue)})addAll(terms)
    } }
    val safe=research?.optJSONArray("establishedSearchTerms")?:JSONArray()
    val entities=(0 until minOf(safe.length(),8)).map{safe.getString(it)}
    return (question+" "+(current+entities).distinct().joinToString(" ")).trim().take(1600)
}
