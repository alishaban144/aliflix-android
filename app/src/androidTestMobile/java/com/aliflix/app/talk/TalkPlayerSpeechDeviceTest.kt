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
            val answer = lines.last { it.role == "assistant" }.text
            assertTrue(lines.any { it.role == "user" && it.text.isNotBlank() })
            assertFalse(Regex("(?i)^(?:the (?:frame|image)|this (?:scene|image|frame) shows|in this (?:image|frame))").containsMatchIn(answer))
            receipt.put("firstAudioAfterSpeechMs",(voice.debugFirstAudioAt - end).coerceAtLeast(0))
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
                .put("storyState",voice.debugSceneContext?.optString("storyState"))
                .put("cues", voice.debugSceneContext?.optJSONObject("episodeRecall")?.optJSONObject("storyThroughAnchor")?.optInt("includedCues"))
                .put("wire",JSONArray(voice.debugWireEvents.toList()))
            save()
            assertEquals(-1,voice.debugAudioSnapshot().getInt("recordSource"))
        }
    }

    private fun save() {
        File(context.getExternalFilesDir(null),"player-speech.json").writeText(report.toString(2))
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
            }
        } finally { device.runOnMainSync { voice.suspendSession();TalkPlayerConnection.detach(host);activity.finish() } }
    }

    @Test fun realNativePlaybackAnswersSpeechWithoutRecording() {
        assumeTrue(args.getString("digitalPlayer") == "true")
        val tv = args.getString("episode") == "true"
        val activity = launchFreshTalkActivity(localAudio = true)
        var active: NativePlayerActivity? = null
        try {
            runBlocking {
                val native = TalkNativeActions(activity,TalkCatalogue { TalkCardContext() }) {}
                val play = JSONObject().put("action","play").put("title",if(tv)"Breaking Bad" else "Inception")
                    .put("tmdbId",if(tv)1396 else 27205).put("kind",if(tv)"tv" else "movie")
                if (tv) play.put("season",1).put("episode",1)
                val started = withContext(Dispatchers.Main) { native.execute(play).value }
                val done = withTimeout(180_000) { TalkTaskWork.get(context).await(started.getString("taskId")) }
                assertTrue(done.optString("status"),done.optString("status") in setOf("completed","partial"))
                val player = withContext(Dispatchers.Main) {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<NativePlayerActivity>().single()
                }
                active = player
                val position = args.getString("seconds")?.toDouble() ?: if(tv) 1920.0 else {
                    val reveal = withContext(Dispatchers.Main) {
                        NativePlaybackService.episodeCaptionCues().firstOrNull { it.text.contains("polyester",true) }
                    }
                    reveal?.endSeconds?.plus(32) ?: 670.0
                }
                player.talkCommand(JSONObject().put("action","seek").put("numberValue",position-12))
                player.talkCommand(JSONObject().put("action","resume"))
                withTimeout(90_000) {
                    while (withContext(Dispatchers.Main) { player.playbackController!!.currentPosition < position*1000 }) delay(100)
                }
                player.talkCommand(JSONObject().put("action","pause"))
                val voice = withContext(Dispatchers.Main) {
                    player.talkVoice.debugEnableDigitalSpeech()
                    player.openTalk()
                    player.talkVoice
                }
                withTimeout(20_000) {
                    while (withContext(Dispatchers.Main) { player.talkAttentionFrame()==null }) delay(100)
                }
                val first = ask(voice,if(tv)"pilot" else "inception")
                if (tv) {
                    val spoken = voice.state.value.lines.last { it.role == "user" }.text
                    assertTrue(spoken, spoken.contains("Walter",true) && spoken.contains("earlier",true))
                }
                val follow = ask(voice,if(tv)"pilot2" else "followup")
                if (args.getString("roles") == "true") {
                    assertFalse(follow, Regex("(?i)(?:Arthur|Cobb) (?:is|was|gets) (?:the architect|blamed|responsible)").containsMatchIn(follow))
                    assertTrue(follow, Regex("(?i)Nash|architect|not (?:yet )?(?:clear|established|revealed)|hasn't|has not|unclear").containsMatchIn(follow))
                }
                if (!tv) assertFalse(first, Regex("(?i)Cobb (?:points out|realizes|notices|recognizes|discovers)").containsMatchIn(first))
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
