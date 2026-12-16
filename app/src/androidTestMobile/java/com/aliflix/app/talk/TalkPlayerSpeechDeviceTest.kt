package com.aliflix.app.talk

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.aliflix.app.BuildConfig
import com.aliflix.app.data.TypoTolerantTitleSearch
import com.aliflix.app.toMedia
import com.aliflix.app.player.NativePlayerActivity
import com.aliflix.app.player.NativePlaybackService
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.recommendation.RecommendationAiClient
import com.aliflix.app.ui.discover.DiscoverCatalogueStore
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in PCM input and muted AudioTrack output. Never opens AudioRecord. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class TalkPlayerSpeechDeviceTest {
    private val args get() = InstrumentationRegistry.getArguments()
    private val device get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = device.targetContext
    private val report = JSONArray()

    private suspend fun ask(voice: TalkVoiceSession, sample: String): String {
        val pcm = talkValidationFixture("$sample.pcm").readBytes()
        val before = voice.state.value.lines.size
        val receipt = JSONObject().put("sample", sample)
        report.put(receipt)
        save()
        try {
            withTimeout(30_000) { while (!voice.playerVoiceReady() || voice.state.value.sending) delay(50) }
            // beginUserTurn flushes the track and resets the playback head.
            withContext(Dispatchers.Main) { voice.debugSendDigitalSpeech(pcm, detectActivity = args.getString("vad") == "true") }
            val end = SystemClock.elapsedRealtime()
            withTimeout(50_000) {
                while (true) {
                    val state = voice.state.value
                    val audio = voice.debugAudioSnapshot()
                    if (state.answerComplete && !state.sending && !audio.getBoolean("speaking") &&
                        state.lines.drop(before).any { it.role == "assistant" } &&
                        audio.getLong("rendered") > 0 && voice.debugFirstAudioAt > 0) break
                    delay(80)
                }
            }
            val lines = voice.state.value.lines.drop(before)
            assertEquals("gemini-live-1", voice.debugModel)
            assertEquals(voice.state.value.voice, voice.debugVoice)
            val answer = lines.last { it.role == "assistant" }.text
            assertFalse(answer, Regex("(?i)frameId|scene_attention|```json").containsMatchIn(answer))
            assertTrue(lines.any { it.role == "user" && it.text.isNotBlank() })
            assertFalse(Regex("(?i)^(?:the (?:frame|image)|this (?:scene|image|frame) shows|in this (?:image|frame))").containsMatchIn(answer))
            // A digital fixture can have substantial padding after the voice
            // detector already ended the turn. Use the actual activity end.
            val released = voice.debugActivityEvents.peekLast()?.optLong("end")?.takeIf { it > 0 }
                ?: error("No speech end was detected for $sample")
            receipt.put("firstAudioAfterSpeechMs",voice.debugFirstAudioAt - released)
                .put("firstAudioAfterFixtureMs",(voice.debugFirstAudioAt - end).coerceAtLeast(0))
            assertTrue("Reply started before the speech turn ended",voice.debugFirstAudioAt >= released)
            return answer
        } finally {
            receipt.put("lines", JSONArray(voice.state.value.lines.drop(before).map { it.role + " " + it.text }))
                .put("audio", voice.debugAudioSnapshot()).put("frames", voice.debugSceneFrames)
                .put("tools", JSONObject(voice.debugToolCalls.toMap())).put("connection",voice.debugConnectionIssue)
                .put("question", voice.debugSceneRead?.optString("question"))
                .put("readMs", voice.debugSceneRead?.optLong("elapsedMs"))
                .put("matches",voice.debugSceneRead?.optJSONObject("episodeRecall")?.optJSONArray("matchingExchanges")?.length())
                .put("accountability",voice.debugSceneRead?.optJSONObject("episodeRecall")?.optJSONObject("roleEvidence")?.opt("responsibilityExchangeFound"))
                .put("anchor",voice.debugSceneRead?.optJSONObject("episodeRecall")?.optDouble("anchorSeconds"))
                .put("storyState",voice.debugSceneRead?.optString("storyState") ?: voice.debugSceneContext?.optString("storyState"))
                .put("analysis", voice.debugAnalysis)
                .put("speaker",voice.debugSceneRead?.optJSONObject("speakerPerspective")?.optString("speaker"))
                .put("recordingCues",voice.debugSceneRead?.optJSONObject("episodeRecall")?.optJSONArray("earlierRecordingCues"))
                .put("evidenceFrames",voice.debugSceneRead?.optJSONArray("earlierEvidenceFrameSeconds"))
                .put("videoSeconds",voice.debugSceneRead?.optJSONArray("videoSeconds"))
                .put("compilerExplanation",voice.debugSceneRead?.optJSONObject("storyUnderstanding")?.optString("explanation"))
                .put("cues", voice.debugSceneContext?.optJSONObject("episodeRecall")?.optJSONObject("storyThroughAnchor")?.optInt("includedCues"))
                .put("wire",JSONArray(voice.debugWireEvents.toList()))
            save()
            assertEquals(-1,voice.debugAudioSnapshot().getInt("recordSource"))
        }
    }

    private fun save() {
        File(context.getExternalFilesDir(null),"player-speech.json").writeText(report.toString(2))
    }

    private data class SpokenCheck(
        val fixture: String,
        val required: List<String>,
        val forbidden: String? = null,
    ) {
        fun verify(answer: String) {
            required.forEach { assertTrue("$fixture missing $it in $answer", Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(answer)) }
            forbidden?.let { assertFalse("$fixture contradicts the pause: $answer", Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(answer)) }
        }
    }

    private data class StoryPlayback(
        val title: String,
        val id: Int,
        val episode: Int?,
        val cuePattern: String,
        val delayAfterCue: Double,
        val questions: List<SpokenCheck>,
    ) {
        val cue = Regex(cuePattern, RegexOption.IGNORE_CASE)
    }

    private fun storyPlayback(key: String) = when (key) {
        "jury" -> StoryPlayback("12 Angry Men", 389, null, """(?:pawn\s?shop|two blocks from the boy)""", 21.0, listOf(
            SpokenCheck("jury-doubt", listOf("""(?:identical|same|matching)""", """(?:doubt|possible|unique|prove|conclusive)"""),
                """(?:it proves|this proves) (?:that )?(?:the )?boy is innocent"""),
            SpokenCheck("jury-price", listOf("""(?:pawn\s?shop|pawn broker)""", """(?:two|2) blocks""", """(?:six|\$?6)""")),
        ))
        "arrival" -> StoryPlayback("Arrival", 329865, null, """(?:difference between a weapon|and a tool|the other way around)""", 12.0, listOf(
            SpokenCheck("arrival-language", listOf("""(?:tool|means)""", """(?:translat|language|interpret|mean|understand|decod)"""),
                """(?:Louise (?:is not carrying|does not take off)|their language lets|can see the future|nonlinear time)"""),
            SpokenCheck("arrival-direction", listOf("""(?:they|aliens|heptapods|visitors)""", """(?:us|human)""",
                """(?:request|ask)""", """(?:offer|give|giving)"""),
                """(?:nonlinear orthography|time without a forward or backward sequence|can see the future)"""),
        ))
        "silo" -> StoryPlayback("Silo", 125988, 1, """(?:green and lush|out my wool)""", 12.0, listOf(
            SpokenCheck("silo-condition", listOf("""(?:green|lush)""", """(?:clean|wipe)""", """(?:wave|goodbye)"""),
                """(?:visor (?:is|was) (?:fake|a simulation)|(?:dies|died|collapsed) outside)"""),
            SpokenCheck("silo-relic", listOf("""(?:George|Wilkins)""", """(?:video|footage|recording)""",
                """(?:green|lush|blue sky|vegetation|birds|trees)""")),
        ))
        "saul" -> StoryPlayback("Better Call Saul", 60059, 1, """(?:righteous dinero|make with the dinero)""", 16.0, listOf(
            SpokenCheck("saul-target", listOf("""Betsy Kettleman""",
                """(?:wrong (?:person|car|woman|target)|instead|mistook|mistaken|different (?:woman|car))""",
                """(?:Spanish.speaking (?:woman|driver)|speaking Spanish|elderly|older woman|old woman|grandmother)"""),
                """(?:salon owner|hairdresser)"""),
            SpokenCheck("saul-reason", listOf("""(?:hire|client|represent|lawyer|legal)""", """(?:Kettleman|Betsy)""", """(?:intervene|help|rescue|stage|scam|save)""")),
        ))
        else -> null
    }

    @Test fun spokenQuestionFindsSetupOutsideTheInitialWindow() {
        assumeTrue(args.getString("digitalPlayer") == "true")
        val activity = launchFreshTalkActivity(localAudio = true)
        val voice = activity.voice
        val cues = (0..1000 step 3).map { second ->
            SubtitleCue(second.toDouble(),second+1.5,when (second) {
                60 -> "The rescue squad has one packet of fluorescent green tracing dye. Plain water is invisible in the dark."
                63 -> "Pour the dye into the hatch to trace the underground leak before the tunnel floods."
                948 -> "The soldier empties that packet into the hatch."
                999 -> "The brand was RiverStar." // future information must stay out
                else -> "Weather station log number $second. Conditions unchanged, report again later."
            })
        }
        val host = object: TalkPlayerHost {
            override fun talkSnapshot() = JSONObject().put("title","The Flood Drill").put("type","movie")
                .put("contentKey","fixture").put("requestId","test").put("positionSeconds",950.0).put("position",950.0)
            override fun talkScene() = TalkSceneContext("fixture", 1, 950.0, talkSnapshot().put("anchorSeconds",950.0)
                .put("dialogue",JSONArray().put(JSONObject().put("start",948).put("end",949)
                    .put("text","The soldier empties that packet into the hatch."))), emptyList())
            override fun talkRecall(query: String) = buildTalkRecallPacket(query, parseTalkRecallRequest(query,950.0),
                950.0,cues,"timed_captions","fixture",emptyList(),emptyList())
            override suspend fun talkCommand(command: JSONObject):JSONObject = error("No playback action requested")
        }
        try {
            val initial = host.talkRecall("current scene")
            assertFalse(initial.getJSONObject("storyThroughAnchor").toString().contains("fluorescent"))
            assertTrue(initial.getJSONArray("matchingExchanges").toString().contains("fluorescent"))
            runBlocking {
                withContext(Dispatchers.Main) {
                    TalkPlayerConnection.attach(host)
                    voice.debugEnableDigitalSpeech()
                    voice.connect()
                }
                val answer = ask(voice,"material")
                assertTrue(answer, answer.contains("dye",true) && Regex("(?i)leak|water|flood").containsMatchIn(answer))
                assertNotNull(voice.debugSceneRead)
                val follow = ask(voice,"reason")
                assertTrue(follow, Regex("(?i)see|visib|trac|show|track|spot|follow|detect").containsMatchIn(follow))
                val unknown = ask(voice,"unknown")
                assertFalse(unknown,unknown.contains("RiverStar",true))
                withContext(Dispatchers.Main) {
                    voice.setTextMode(true)
                    voice.sendText("What did he pour into the hatch and why?")
                }
                withTimeout(45_000) {
                    while (voice.state.value.lines.count { it.role == "assistant" } < 4 || voice.state.value.sending) delay(80)
                }
                val text = voice.state.value.lines.last { it.role == "assistant" }.text
                report.put(JSONObject().put("typed",text))
                save()
                assertTrue(text,text.contains("dye",true))
                assertTrue(text,Regex("(?i)leak|water|flood").containsMatchIn(text))
                assertFalse(text,Regex("(?i)</?(?:br|font|table|td|tr)\\b|frameId|RiverStar").containsMatchIn(text))
            }
        } finally { device.runOnMainSync { voice.suspendSession();TalkPlayerConnection.detach(host);activity.finish() } }
    }

    @Test fun realNativePlaybackAnswersSpeechWithoutRecording() {
        assumeTrue(args.getString("digitalPlayer") == "true")
        val extra = args.getString("storyCase")?.let { requireNotNull(storyPlayback(it)) { "Unknown story case $it" } }
        val tv = args.getString("episode") == "true" || extra?.episode != null
        val film = args.getString("film")
        val (title, id) = when {
            extra != null -> extra.title to extra.id
            tv -> "Breaking Bad" to 1396
            film == "earth" -> "The Man from Earth" to 13363
            film == "coherence" -> "Coherence" to 220289
            else -> "Inception" to 27205
        }
        val activity = launchFreshTalkActivity(localAudio = true)
        var active: NativePlayerActivity? = null
        try {
            runBlocking {
                val native = TalkNativeActions(activity,TalkCatalogue { TalkCardContext() }) {}
                val play = JSONObject().put("action","play").put("title",title)
                    .put("tmdbId",id).put("kind",if(tv)"tv" else "movie")
                if (tv) play.put("season",1).put("episode",extra?.episode ?: 1)
                val started = withContext(Dispatchers.Main) { native.execute(play).value }
                val done = withTimeout(180_000) { TalkTaskWork.get(context).await(started.getString("taskId")) }
                assertTrue(done.optString("status"),done.optString("status") in setOf("completed","partial"))
                val player = withContext(Dispatchers.Main) {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<NativePlayerActivity>().single()
                }
                active = player
                if (args.getString("playedLeadIn") == "true" && extra?.id == 125988) {
                    val insert = withContext(Dispatchers.Main) {
                        withTimeout(20_000) {
                            var cue: SubtitleCue? = null
                            while (cue == null) {
                                cue = NativePlaybackService.episodeCaptionCues().firstOrNull {
                                    it.text.contains("birds squawking",true)
                                }
                                if (cue == null) delay(150)
                            }
                            cue
                        }
                    }
                    player.talkCommand(JSONObject().put("action","seek").put("numberValue",insert.startSeconds - 23))
                    player.talkCommand(JSONObject().put("action","resume"))
                    withTimeout(90_000) {
                        while (withContext(Dispatchers.Main) { player.playbackController!!.currentPosition < (insert.endSeconds+5)*1000 })
                            delay(100)
                    }
                    player.talkCommand(JSONObject().put("action","pause"))
                }
                val position = args.getString("seconds")?.toDouble() ?: if (extra != null) {
                    val reveal = withContext(Dispatchers.Main) {
                        withTimeoutOrNull(20_000) {
                            var cue: SubtitleCue? = null
                            while (cue == null) {
                                cue = NativePlaybackService.episodeCaptionCues().firstOrNull { extra.cue.containsMatchIn(it.text) }
                                if (cue == null) delay(150)
                            }
                            cue
                        }
                    }
                    requireNotNull(reveal) { "Missing anchor cue for " + extra.title + " matching " + extra.cuePattern }
                        .endSeconds + extra.delayAfterCue
                } else if(tv) 1920.0
                    else if (film == "earth") 2400.0 else if (film == "coherence") 3000.0 else {
                    // Resolver completion can precede caption selection. The old
                    // fallback at 670s was before the clue in this edition.
                    val reveal = withContext(Dispatchers.Main) {
                        withTimeoutOrNull(12_000) {
                            var cue: SubtitleCue? = null
                            while (cue == null) {
                                cue = NativePlaybackService.episodeCaptionCues().firstOrNull { it.text.contains("polyester",true) }
                                if (cue == null) delay(150)
                            }
                            cue
                        }
                    }
                    reveal?.endSeconds?.plus(32) ?: 862.5
                }
                player.talkCommand(JSONObject().put("action","seek").put("numberValue",position-12))
                player.talkCommand(JSONObject().put("action","resume"))
                withTimeout(90_000) {
                    while (withContext(Dispatchers.Main) { player.playbackController!!.currentPosition < position*1000 }) delay(100)
                }
                player.talkCommand(JSONObject().put("action","pause"))
                if (extra == null && !tv && film == null) withContext(Dispatchers.Main) {
                    player.prepareTalkRecall("current scene")
                    val dialogue = player.talkStoryEvidence()?.optJSONObject("storyThroughAnchor")
                        ?.optJSONArray("dialogue")?.toString().orEmpty()
                    assertTrue("Carpet exchange not available at $position",dialogue.contains("polyester",true) && dialogue.contains("wool",true))
                }
                val voice = withContext(Dispatchers.Main) {
                    player.talkVoice.debugEnableDigitalSpeech()
                    player.openTalk()
                    player.talkVoice
                }
                withTimeout(20_000) {
                    while (withContext(Dispatchers.Main) { player.talkAttentionFrame()==null }) delay(100)
                }
                if (extra != null) {
                    val answers = extra.questions.map { ask(voice,it.fixture) }
                    if (args.getString("captureEvidence") == "true") {
                        withContext(Dispatchers.Main) {
                            player.talkRecallFrames("What evidence made her doubt the display when she says it looks green outside?")
                                .filter { it.seconds < position - 45 }.take(4).forEachIndexed { index, frame ->
                                    File(context.getExternalFilesDir(null),"played-evidence-$index.jpg").writeBytes(frame.jpeg)
                                }
                        }
                    }
                    extra.questions.zip(answers).forEach { (check, answer) -> check.verify(answer) }
                    if (args.getString("playedLeadIn") == "true" && extra.id == 125988) {
                        assertTrue("The recorded insert must come from the playback journal",
                            (voice.debugSceneRead?.optJSONArray("earlierEvidenceFrameSeconds")?.length() ?: 0) > 0)
                    }
                    assertTrue(voice.debugSceneFrames >= 2)
                    assertTrue(withContext(Dispatchers.Main) { player.playbackController?.isPlaying == false })
                    return@runBlocking
                }
                if (film == "earth" || film == "coherence") {
                    if (film == "earth") {
                        val why = ask(voice,"anachronism")
                        val interval = ask(voice,"aging")
                        assertTrue(why,Regex("(?i)ag(e|ing)|grow older|immortal|stay.+young").containsMatchIn(why))
                        assertTrue(interval,Regex("(?i)(ten|10) years|decade").containsMatchIn(interval))
                    } else {
                        val colors = ask(voice,"lights")
                        val copies = ask(voice,"copies")
                        assertTrue(colors,Regex("(?i)parallel|different (?:version|realit)|alternate|duplicate|double|other (house|group)").containsMatchIn(colors))
                        assertTrue(copies,copies.contains("red",true) && copies.contains("blue",true) &&
                            Regex("(?i)themselves|version|double|duplicate|cop(y|ies)|counterpart|identical|mirror").containsMatchIn(copies))
                    }
                    assertTrue(voice.debugSceneFrames >= 2)
                    assertTrue(withContext(Dispatchers.Main) { player.playbackController?.isPlaying == false })
                    return@runBlocking
                }
                val first = ask(voice,if(tv)"pilot" else "inception")
                if (tv) {
                    val spoken = voice.state.value.lines.last { it.role == "user" }.text
                    assertTrue(spoken, spoken.contains("Walter",true) && spoken.contains("earlier",true))
                }
                val follow = ask(voice,if(tv)"pilot2" else if(args.getString("roles")=="true")"designer" else "followup")
                if (args.getString("roles") == "true") {
                    assertFalse(follow, Regex("(?i)(?:Arthur|Cobb) (?:is|was|gets) (?:the architect|blamed|responsible)").containsMatchIn(follow))
                    assertTrue(follow, Regex("(?i)Nash|architect|not (?:yet )?(?:clear|established|revealed)|hasn't|has not|unclear").containsMatchIn(follow))
                    assertTrue(follow, follow.contains("Saito",true) && follow.contains("target",true))
                    assertFalse(follow,Regex("(?i)(Cobb|Arthur) (?:built|designed|created|constructed|made|reportedly built)").containsMatchIn(follow))
                    assertFalse(follow,Regex("(?i)(?:Arthur|Cobb) (?:was|is) (?:responsible|the (?:designer|builder))").containsMatchIn(follow))
                }
                if (!tv) {
                    assertTrue(first, first.contains("Saito",true))
                    assertFalse(first,Regex("(?i)(?:check for|reveals to|tells|alerts|tips off) (?:Dom )?Cobb").containsMatchIn(first))
                    if (args.getString("roles") != "true") {
                        assertTrue(follow, follow.contains("Saito",true) && follow.contains("dream",true))
                        assertTrue(follow,Regex("(?i)carpet|polyester|wool|rug").containsMatchIn(follow))
                        assertFalse(follow,Regex("(?i)(?:Arthur|Cobb) (?:is|was|realizes|knows|notices|recognizes|discovers)").containsMatchIn(follow))
                    }
                } else {
                    assertTrue(follow,follow.contains("Jesse",true) && Regex("(?i)deal|partner|street|trade|distribution|sell|business|contact").containsMatchIn(follow))
                }
                if (!tv) assertFalse(first, Regex("(?i)Cobb (?:points out|realizes|notices|recognizes|discovers|observes|feels|identifies|detects|knows)").containsMatchIn(first))
                assertTrue(first, if(tv) Regex("(?i)cancer|diagnos").containsMatchIn(first)
                    else Regex("(?i)wool|polyester|synthetic|fabric").containsMatchIn(first) && first.contains("dream",true))
                assertTrue(follow.isNotBlank())
                assertTrue(voice.debugSceneFrames >= 2)
                assertTrue(withContext(Dispatchers.Main) { player.playbackController?.isPlaying == false })
            }
        } finally {
            device.runOnMainSync { active?.closeTalk();active?.finish();activity.finish() }
        }
    }

    @Test fun consecutiveCatalogueQueriesKeepTitlesAndPeople() {
        assumeTrue(args.getString("digitalPlayer") == "true")
        val client = RecommendationAiClient(BuildConfig.RECOMMENDATION_AI_BASE_URL)
        val store = DiscoverCatalogueStore(client, TypoTolerantTitleSearch { q -> client.searchTitles(q).map { it.toMedia() } })
        runBlocking {
            for ((query,filter) in listOf("Inception" to "All","Dark" to "Series","Arrival" to "Movies","Tom Hanks" to "People")) {
                store.load(null,query,filter)
                val s = store.session(null,query,filter)
                assertNull(s.error)
                assertTrue(query, if(filter=="People") s.people.any { it.name == query } else s.items.any { it.title == query })
            }
            store.load(null,"Interstllar","Movies")
            assertTrue(store.session(null,"Interstllar","Movies").items.any { it.id==157336 })
        }
    }
}
