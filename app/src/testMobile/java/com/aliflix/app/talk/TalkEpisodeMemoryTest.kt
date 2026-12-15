package com.aliflix.app.talk

import com.aliflix.app.player.SubtitleCue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TalkEpisodeMemoryTest {
    @Test fun reciprocalAddressAndSpokenNameDistinguishThePersonsMakingAndHearingAClaim() {
        val cues = listOf(cue(1.0,2.0,"What about it, Ms Linet?"),
            cue(10.0,12.0,"I remember my old watch."),cue(13.0,14.0,"You tried, Dr West."),
            cue(15.0,16.0,"I know that scratch."))
        fun reply(query: String): JSONObject {
            val packet = buildTalkRecallPacket(query,parseTalkRecallRequest(query, 19.0),19.0,
                cues,"timed_captions","cut",emptyList(), emptyList())
            return focusedTalkSceneReply(JSONObject().put("episodeRecall",compactTalkStoryForLive(packet)))
        }
        val speaker = reply("How does Lint recognize it?").getJSONObject("speakerPerspective")
        assertEquals("Linet",speaker.getString("speaker"))
        assertEquals("Dr West",speaker.getString("listener"))
        assertFalse(reply("Why does West ask?").has("speakerPerspective"))
    }
    @Test fun directAddressDistinguishesTheListenerFromFirstPersonDiscovery() {
        val question = "Who built that boat and who recognized the damage?"
        val cues = listOf(cue(10.0,12.0,"I know my boat."),
            cue(13.0,14.0,"You almost fooled me, Mr West."), cue(15.0,16.0,"I see the fresh paint."),
            cue(42.0,44.0,"Nora built it."))
        val roles = buildTalkRecallPacket(question,parseTalkRecallRequest(question, 35.0),35.0,
            cues,"timed_captions","cut",emptyList(), emptyList()).getJSONObject("roleEvidence")
        val address = roles.getJSONArray("directAddresses").getJSONObject(0)
        assertEquals("Mr West",address.getString("addressedTo"))
        assertTrue(address.getJSONArray("nearbyFirstPerson").toString().contains("my boat"))
        assertFalse(roles.getBoolean("makerExchangeFound"))
        assertFalse(roles.toString().contains("Nora"))
    }
    @Test fun rolesPreserveDenialsAndCannotAssignResponsibilityFromALaterArgument() {
        val cues = listOf(cue(10.0,12.0,"LIA: This is my boat."),
            cue(13.0,14.0,"Not your boat. It's mine."), cue(15.0,16.0,"I only borrowed it."),
            cue(42.0,44.0,"It was my fault."))
        val query = "Whose boat was it and who was blamed?"
        fun roles(at: Double) = buildTalkRecallPacket(query,parseTalkRecallRequest(query, at),at,
            cues,"timed_captions","cut",emptyList(), emptyList()).getJSONObject("roleEvidence")
        val before = roles(35.0)
        assertFalse(before.getBoolean("responsibilityExchangeFound"))
        assertEquals(3,before.getJSONArray("chronology").length())
        assertTrue(before.toString().contains("Not your boat."))
        assertFalse(before.toString().contains("my fault"))
        assertTrue(roles(50.0).getBoolean("responsibilityExchangeFound"))
    }

    @Test fun beforeSpeechRecognitionDistinctiveWordsFindEarlierSetupBeyondRecentPage() {
        val cues = (0..1000 step 3).map { time -> cue(time.toDouble(), time + 1.0, when(time) {
            12 -> "There's a second key in the locket."
            945 -> "Who gave you this locket?"
            966 -> "The locket belongs to Nora."
            else -> "Weather station log number $time. Conditions unchanged, report again later."
        }) }
        val packet = buildTalkRecallPacket("current scene", parseTalkRecallRequest("current scene",950.0),
            950.0, cues, "timed_captions", "cut", emptyList(), emptyList())
        val earlier = packet.getJSONArray("matchingExchanges")
        assertEquals(1, earlier.length())
        assertTrue(earlier.toString().contains("second key"))
        assertFalse(packet.toString().contains("Nora"))
    }

    @Test fun rankedExchangeIncludesCorrectionDespiteSmallPageAndExcludesLaterReveal() {
        val query = "Why is the oil important?"
        val packet = buildTalkRecallPacket(query, parseTalkRecallRequest(query, 955.0), 955.0,
            listOf(cue(1.0, 3.0, "Opening scene"), cue(800.0, 801.0, "It's oil."),
                cue(802.0, 804.0, "No, that is tracing dye."), cue(902.0, 903.0, "spoiler"),
                cue(956.0, 959.0, "The oil belongs to Mari.")),
            "timed_captions", "cut", emptyList(), emptyList(), characterBudget = 2)
        val exchanges = compactTalkStoryForLive(packet).getJSONArray("matchingExchanges")
        assertEquals(1, exchanges.length())
        assertTrue(exchanges.toString().contains("tracing dye"))
        assertFalse(exchanges.toString().contains("Mari"))
    }

    @Test fun vagueSceneQuestionRetrievesAnEarlierCauseUsingEstablishedStoryEntities() {
        val research=org.json.JSONObject().put("mentionedCharacters",org.json.JSONArray().put("Jane Blankenship").put("Future Identity"))
            .put("establishedSearchTerms",org.json.JSONArray().put("Wardex").put("Daniel"))
        val query=expandedTalkStoryQuery("Why are they escaping?","Look, Jane, it wasn't you.",research)
        assertTrue(query.contains("Jane"));assertTrue(query.contains("Wardex"));assertFalse(query.contains("Future"))
        val prior=listOf(cue(100.0,103.0,"Wardex wants back the Archive Daniel stole."))+
            (110..2000 step 3).map{cue(it.toDouble(),it+1.0,"Unrelated dialogue with enough words to fill the bounded context page.")}
        val packet=buildTalkRecallPacket(query,parseTalkRecallRequest(query,2000.0),2000.0,prior,"timed_captions","same-cut",emptyList(),emptyList())
        assertTrue(packet.getJSONObject("storyThroughAnchor").getJSONArray("dialogue").toString().contains("Archive Daniel stole"))
    }
    @Test fun compactLiveStoryPreservesEveryEarlierLineAndItsTimestamp() {
        val packet=org.json.JSONObject().put("storyThroughAnchor",org.json.JSONObject()
            .put("includedCues",2).put("complete",true).put("dialogue",org.json.JSONArray()
                .put(org.json.JSONArray().put(12.345).put(14.56).put("Daniel took the files"))
                .put(org.json.JSONArray().put(99.99).put(100.0).put("Look, Jane, it wasn't you."))))
        val compact=compactTalkStoryForLive(packet).getJSONObject("storyThroughAnchor")
        assertEquals(2,compact.getInt("includedCues"));assertTrue(compact.getBoolean("complete"))
        assertFalse(compact.has("dialogue"))
        assertEquals("12.35\tDaniel took the files\n99.99\tLook, Jane, it wasn't you.\n",compact.getString("timedTranscript"))
    }
    @Test fun escapingAndComfortingAreTemporalSceneQuestionsEvenWithoutTheWordScene() {
        assertTrue(talkNeedsCurrentSceneObservation("Why are they escaping? They seem very scared."))
        assertTrue(talkNeedsCurrentSceneObservation("Who is that someone comforting Jane?"))
        assertFalse(talkNeedsCurrentSceneObservation("What did she say at 10:20?"))
    }
    @Test fun independentStoryAnalysisCanReadTheFullEarlierPrefixWithoutChangingLivePagingOrRevealingFutureCues(){
        val long=(0..220).map{n->SubtitleCue(n*4.0,n*4.0+2,"Earlier exchange $n "+"causal evidence ".repeat(8))}
        val request=parseTalkRecallRequest("current scene",800.0)
        val live=buildTalkRecallPacket("current scene",request,800.0,long,"timed_captions","same-source",emptyList(),emptyList(),includeWholeStory=true)
        val analysis=buildTalkRecallPacket("current scene",request,800.0,long,"timed_captions","same-source",emptyList(),emptyList(),includeWholeStory=true,characterBudget=120000)
        assertFalse(live.getJSONObject("storyThroughAnchor").getBoolean("complete"))
        val story=analysis.getJSONObject("storyThroughAnchor")
        assertTrue(story.getBoolean("complete"));assertEquals(200,story.getJSONArray("dialogue").length())
        assertTrue(story.getDouble("throughSeconds")<=800.0)
        assertFalse(story.toString().contains("Earlier exchange 201 "))
    }
    private fun cue(start: Double, end: Double, text: String) = SubtitleCue(start, end, text)

    private val cues = listOf(
        cue(0.0, 2.0, "At the beginning the mother arrives."),
        cue(4.0, 6.0, "The boy asks about his father."),
        cue(8.0, 10.0, "She hides the letter."),
        cue(40.0, 42.0, "A stranger watches the house."),
        cue(44.0, 46.0, "The mother locks the door."),
        cue(48.0, 50.0, "The stranger walks away."),
        cue(80.0, 82.0, "The stranger breaks in."),
        cue(84.0, 86.0, "The mother hides the boy."),
        cue(88.0, 90.0, "The boy runs upstairs."),
        cue(120.0, 122.0, "The ending reveals the stranger."),
    )

    private fun packet(question: String, anchor: Double = 100.0,
        watched:List<ClosedFloatingPointRange<Double>> = listOf(0.0..100.0)):JSONObject {
        val request = parseTalkRecallRequest(question, anchor)
        return buildTalkRecallPacket(question, request, anchor, cues, "timed_captions", "edition-1",
            watched, listOf(10.0, 50.0, 90.0))
    }

    @Test fun previousSceneComesFromTheWholeEpisodeEvenAfterASeek() {
        val request = parseTalkRecallRequest("What happened in the previous scene?", 100.0)
        assertEquals(TalkRecallMode.PREVIOUS, request.mode)
        val result = packet("What happened in the previous scene?")
        val scenes = result.getJSONArray("scenes")
        assertEquals(3, scenes.length())
        assertEquals("earlier", scenes.getJSONObject(0).getString("role"))
        assertEquals(0.0, scenes.getJSONObject(0).getDouble("startSeconds"), .001)
        assertEquals("previous_candidate", scenes.getJSONObject(1).getString("role"))
        assertEquals(40.0, scenes.getJSONObject(1).getDouble("startSeconds"), .001)
        assertFalse(result.has("currentScene"))
        assertEquals("latest_exchange", scenes.getJSONObject(2).getString("role"))
        assertEquals(80.0, scenes.getJSONObject(2).getDouble("startSeconds"), .001)
        assertFalse(result.getBoolean("dialogueWindowsAreSceneBoundaries"))
        assertFalse(result.toString().contains("ending reveals"))
    }

    @Test fun timestampRecallSelectsTheActualEarlierScene() {
        val request = parseTalkRecallRequest("What happened at 0:20?", 100.0)
        assertEquals(TalkRecallMode.TIMESTAMP, request.mode)
        assertEquals(20.0, request.targetSeconds!!, .001)
        val result = packet("What happened at 0:20?")
        val scenes = result.getJSONArray("scenes")
        assertEquals(1, scenes.length())
        assertEquals("target", scenes.getJSONObject(0).getString("role"))
        assertEquals(0.0, scenes.getJSONObject(0).getDouble("startSeconds"), .001)
        assertTrue(scenes.getJSONObject(0).getJSONArray("dialogue").toString().contains("hides the letter"))
        assertFalse(result.toString().contains("ending reveals"))
    }

    @Test fun aTimestampBeyondThePlayheadIsRefusedInsteadOfSpoiled() {
        val request = parseTalkRecallRequest("What happened at 6:20?", 100.0)
        assertEquals(TalkRecallMode.TIMESTAMP, request.mode)
        assertTrue(request.targetBeyondAnchor)
        val result = packet("What happened at 6:20?")
        assertEquals(0, result.getJSONArray("scenes").length())
        assertTrue(result.getJSONArray("evidenceGaps").toString().contains("beyond the current playhead"))
        assertFalse(result.toString().contains("ending reveals"))
    }

    @Test fun recapUsesTheTimelineAndExplicitlyMarksUnwatchedEvidence() {
        val result = packet("Recap the episode from the beginning", watched = listOf(0.0..10.0, 40.0..50.0))
        assertEquals("recap", result.getString("mode"))
        val scenes = result.getJSONArray("scenes")
        assertEquals(3, scenes.length())
        scenes.getJSONObject(0).let {
            assertTrue(it.has("excerpt"))
            assertEquals(1.0, it.getDouble("watchedFraction"), .001)
        }
        scenes.getJSONObject(2).let {
            assertEquals(0.0, it.getDouble("watchedFraction"), .001)
            assertTrue(it.getJSONArray("visualFrameSeconds").length() > 0)
        }
        assertTrue(result.getJSONArray("evidenceGaps").toString().contains("transcript"))
        assertFalse(result.toString().contains("ending reveals"))
    }

    @Test fun scenesNeverCrossThePlayhead() {
        val result = packet("What happened in the previous scene?", 45.0)
        assertTrue(result.getDouble("anchorSeconds") == 45.0)
        assertFalse(result.toString().contains("stranger breaks in"))
        assertFalse(result.toString().contains("ending reveals"))
    }

    @Test fun recallDetectionCoversPreviousTimestampAndRecap() {
        assertEquals(TalkRecallMode.PREVIOUS, parseTalkRecallRequest("ماذا حدث في المشهد السابق؟", 100.0).mode)
        assertEquals(TalkRecallMode.RECAP, parseTalkRecallRequest("لخص الحلقة من البداية", 100.0).mode)
        assertTrue(talkEpisodeRecallQuestion("What happened in the previous scene?"))
        assertTrue(talkEpisodeRecallQuestion("What happened at 6:20?"))
        assertTrue(talkEpisodeRecallQuestion("Recap the episode from the beginning"))
        assertFalse(talkEpisodeRecallQuestion("Lower the volume"))
    }

    @Test fun paraphrasedCausalQuestionStillReceivesTheStoryFromTheBeginning() {
        val result = packet("Why did she fall down?")
        val story = result.getJSONObject("storyThroughAnchor")
        assertTrue(story.getBoolean("complete"))
        val dialogue = story.getJSONArray("dialogue").toString()
        assertTrue(dialogue.contains("mother arrives"))
        assertTrue(dialogue.contains("hides the letter"))
        assertTrue(dialogue.contains("stranger breaks in"))
        assertFalse(dialogue.contains("ending reveals"))
        assertTrue(talkEpisodeRecallQuestion("Why did she fall down?"))
    }

    @Test fun anotherLanguageDoesNotRemoveEarlierDialogueFromEvidence() {
        val result = packet("Warum ist sie gefallen?")
        assertTrue(result.getJSONObject("storyThroughAnchor").getJSONArray("dialogue").toString().contains("hides the letter"))
    }

    @Test fun aRewindRemovesLaterEventsEvenWhenTheyWerePreviouslyWatched() {
        val result = packet("What caused this?", anchor = 45.0, watched = listOf(0.0..150.0))
        val story = result.getJSONObject("storyThroughAnchor").getJSONArray("dialogue")
        for (index in 0 until story.length()) assertTrue(story.getJSONArray(index).getDouble(1) <= 45.0)
        assertFalse(story.toString().contains("stranger breaks in"))
        assertFalse(story.toString().contains("ending reveals"))
    }

    @Test fun anOversizeTranscriptExplicitlyReportsCoverageRatherThanPretendingToKnowEverything() {
        val scenes = buildTalkCueScenes(cues, 100.0)
        val story = talkStoryTranscript(scenes, characterBudget = 65)
        assertFalse(story.getBoolean("complete"))
        assertTrue(story.getInt("includedCues") < story.getInt("eligibleCues"))
        assertTrue(story.getDouble("throughSeconds") < 100.0)
    }
    @Test fun largeQuestionContextKeepsEarlierMatchesAndRecentStoryWithFullRecallAvailable() {
        val longCues=(0..2000 step 2).map { second -> cue(second.toDouble(),second+1.0,
            if(second==200) "The note explains her collapse" else "Unrelated conversation at $second with enough words to fill a long transcript") }
        val query="Why did she collapse?"
        val request=parseTalkRecallRequest(query,2000.0)
        fun recall(full:Boolean)=buildTalkRecallPacket(query,request,2000.0,longCues,"timed_captions","edition",emptyList(),emptyList(),includeWholeStory=full).getJSONObject("storyThroughAnchor")
        val focused=recall(false)
        assertEquals("question_context",focused.getString("coverage"))
        assertTrue(focused.getBoolean("fullPrefixAvailable"))
        assertTrue(focused.getJSONArray("dialogue").toString().contains("note explains"))
        val compact=buildTalkRecallPacket(query,request,2000.0,longCues,"timed_captions","edition",emptyList(),emptyList())
        assertTrue("An earlier causal passage must survive bounded delivery",(focused.getJSONArray("dialogue").toString()+compact.getJSONArray("scenes").toString()).contains("note explains"))
        assertTrue(focused.getDouble("throughSeconds")<=2000.0)
        assertTrue(focused.getInt("includedCues") < longCues.size)
        assertFalse("Full recall must expose the finite page budget",recall(true).getBoolean("complete"))
    }
    @Test fun immediatePreviousSceneUsesFocusedContextWhileDeepRecallCanReadTheWholeStory() {
        val longCues=cues+listOf(cue(1300.0,1302.0,"Later setup"),cue(1900.0,1902.0,"Immediate exchange"))
        val query="What happened immediately before this scene?"
        val request=parseTalkRecallRequest(query,2000.0)
        fun recall(full:Boolean)=buildTalkRecallPacket(query,request,2000.0,longCues,"timed_captions","edition",emptyList(),emptyList(),includeWholeStory=full)
        val focused=recall(false).getJSONObject("storyThroughAnchor")
        assertEquals("recent_context",focused.getString("coverage"))
        assertTrue(focused.getBoolean("fullPrefixAvailable"))
        assertFalse(focused.getJSONArray("dialogue").toString().contains("mother arrives"))
        assertTrue(recall(true).getJSONObject("storyThroughAnchor").getJSONArray("dialogue").toString().contains("mother arrives"))
    }

    @Test fun timestampRecallCanReadAnUnplayedWindowBeyondTheInitialContextPage() {
        val longCues=(0..2000 step 2).map { second -> cue(second.toDouble(),second+1.0,"Earlier dialogue at $second with enough words to exceed the context page") }
        val query="What was said at 25:00?"
        val packet=buildTalkRecallPacket(query,parseTalkRecallRequest(query,2000.0),2000.0,longCues,"timed_captions","same-source-edition",emptyList(),emptyList(),includeWholeStory=true)
        assertFalse(packet.getJSONObject("storyThroughAnchor").getBoolean("complete"))
        assertTrue(packet.getJSONArray("scenes").toString().contains("Earlier dialogue at 1500"))
        assertFalse(packet.getJSONArray("scenes").toString().contains("Earlier dialogue at 2000"))
        assertEquals("same-source-edition",packet.getString("captionEdition"))
    }

    @Test fun morphologicalMatchingFindsInflectedCluesAndCrossLingualCurrentExchangeLinkBack() {
        val longCues = (0..1000 step 3).map { t ->
            cue(t.toDouble(), t + 1.0, when (t) {
                30 -> "She poured fluorescent tracing dyes down the drainage hatch."
                45 -> "A spoiler warning appeared in the log."
                945 -> "Look at the drainage hatch right now!"
                else -> "Weather station log $t."
            })
        }
        val inflected = buildTalkRecallPacket("What did she pour?", parseTalkRecallRequest("What did she pour?", 950.0),
            950.0, longCues, "timed_captions", "cut", emptyList(), emptyList(), characterBudget = 120)
        assertTrue(inflected.getJSONArray("matchingExchanges").toString().contains("tracing dyes"))

        val oilQuery = buildTalkRecallPacket("Where is the oil?", parseTalkRecallRequest("Where is the oil?", 950.0),
            950.0, longCues, "timed_captions", "cut", emptyList(), emptyList(), characterBudget = 120)
        assertFalse(oilQuery.optJSONArray("matchingExchanges")?.toString().orEmpty().contains("spoiler"))

        val arabicQuery = buildTalkRecallPacket("ما المادة التي سكبتها؟", parseTalkRecallRequest("ما المادة التي سكبتها؟", 950.0),
            950.0, longCues, "timed_captions", "cut", emptyList(), emptyList(), characterBudget = 120)
        assertTrue(arabicQuery.getJSONArray("matchingExchanges").toString().contains("tracing dyes"))
    }
}
