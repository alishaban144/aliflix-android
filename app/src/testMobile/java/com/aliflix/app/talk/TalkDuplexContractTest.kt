package com.aliflix.app.talk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class TalkDuplexContractTest {
    @Test
    fun folaIsDefaultVoiceAndDuplexIntentCarriesOptionalViewing() {
        assertEquals("Fola", DEFAULT_TALK_VOICE)
        assertEquals(listOf("Fola", "Aoede", "Kore", "Puck", "Charon"), VOICES)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewing = JSONObject().put("title", "Arrival").put("position", 120)
        val intent = TalkVoiceActivity.duplexIntent(context, viewing)
        assertTrue(intent.getBooleanExtra("duplexVoice", false))
        assertEquals(viewing.toString(), intent.getStringExtra("duplexViewing"))
    }

    @Test
    fun duplexOrbPhaseReturnsToListeningDuringSilenceAndHonorsMute() {
        assertEquals("Connecting", duplexOrbPhase(switchingToLive = false, connected = false, connecting = true, autoStarted = false, modelSpeaking = false, muted = false))
        assertEquals("Connecting", duplexOrbPhase(switchingToLive = true, connected = true, connecting = false, autoStarted = true, modelSpeaking = true, muted = false))
        assertEquals("Speaking", duplexOrbPhase(switchingToLive = false, connected = true, connecting = false, autoStarted = true, modelSpeaking = true, muted = false))
        assertEquals("Listening", duplexOrbPhase(switchingToLive = false, connected = true, connecting = false, autoStarted = true, modelSpeaking = false, muted = false))
        assertEquals("Muted", duplexOrbPhase(switchingToLive = false, connected = true, connecting = false, autoStarted = true, modelSpeaking = false, muted = true))
        assertEquals("Reconnect", duplexOrbPhase(switchingToLive = false, connected = false, connecting = false, autoStarted = true, modelSpeaking = false, muted = false))
    }

    @Test
    fun duplexPresentationPreservesCardsLinesVoiceAndToolState() {
        val card = TalkTitleCard(264660, MediaType.MOVIE, "Ex Machina", "2014", "/ex.jpg")
        val live = TalkVoiceState(
            phase = "Ready",
            voice = "Kore",
            conversationId = "conv-123",
            lines = listOf(TalkLine("user", "suggest sci-fi"), TalkLine("assistant", "Ex Machina.", titles = listOf(card))),
            cards = TalkCardContext().show(listOf(card), replaceGroup = true),
            spokenCardKey = card.key,
            bargeCount = 2,
        )
        val audio = DuplexAudio(
            phase = "Thinking",
            muted = false,
            ready = true,
            toggleMute = {},
            retry = {},
            switchToLive = {},
            userSpeaking = true,
            toolRunning = true,
        )
        val presented = audio.presentation(live)
        assertEquals("Thinking", presented.phase)
        assertEquals("Kore", presented.voice)
        assertEquals("conv-123", presented.conversationId)
        assertEquals(2, presented.lines.size)
        assertEquals(listOf(card.key), presented.cards.visible.map { it.key })
        assertEquals(card.key, presented.spokenCardKey)
        assertEquals(2, presented.bargeCount)
        assertTrue(presented.microphoneReady)
        assertTrue(presented.userSpeaking)
        assertTrue(presented.sending)
        assertFalse(presented.answerComplete)
    }

    @Test
    fun sanitizesNegativeLocalIdsFromSnapshotAndLibraryIdentity() {
        val localSnapshot = JSONObject().put("id", -424242).put("type", "movie").put("title", "Home clip").put("positionSeconds", 12.0)
        val sanitizedLocal = sanitizeTalkPlayerSnapshot(localSnapshot)
        assertFalse(sanitizedLocal.has("id"))
        assertEquals("movie", sanitizedLocal.getString("type"))
        assertTrue(localSnapshot.has("id"))

        val tmdbSnapshot = JSONObject().put("id", 550).put("type", "movie").put("title", "Fight Club")
        assertEquals(550, sanitizeTalkPlayerSnapshot(tmdbSnapshot).getInt("id"))

        val localIdentity = talkLibraryIdentity(Media(id = -99, type = MediaType.MOVIE, title = "Local"), "watched")
        assertFalse(localIdentity.has("id"))
        val tmdbIdentity = talkLibraryIdentity(Media(id = 42, type = MediaType.TV, title = "Dark"), "favorite")
        assertEquals(42, tmdbIdentity.getInt("id"))
    }

    @Test
    fun storyContextIsolatesQuestionFilteredSourcesAcrossQuestionsAtSamePause() = runBlocking {
        val meta = JSONObject().put("id", 42).put("type", "movie").put("title", "Test").put("subtitleEdition", "sub-1")
        val scene = TalkSceneContext("movie:42", 1L, 120.0, meta, emptyList())
        val host = object : TalkPlayerHost {
            override fun talkSnapshot() = JSONObject().put("id", 42).put("type", "movie").put("positionSeconds", 120.0)
            override fun talkScene() = scene
            override suspend fun talkCommand(command: JSONObject) = JSONObject()
            override fun talkStoryEvidence() = JSONObject().put("storyThroughAnchor", JSONObject().put("dialogue", JSONArray()))
        }
        TalkPlayerConnection.attach(host)
        try {
            val storyContext = TalkStoryContext(this) { packet ->
                val q = packet.getJSONObject("story").optString("question")
                JSONObject().put("status", "research_ready").put("tag", if (q.isBlank()) "base" else "q1")
            }
            val base = storyContext.prepare(scene, host, question = "").await()
            assertEquals("base", base?.optString("tag"))
            assertEquals("base", storyContext.cachedSources(scene, "")?.optString("tag"))

            val q1 = storyContext.prepare(scene, host, question = "Why did he leave?").await()
            assertEquals("q1", q1?.optString("tag"))
            assertEquals("q1", storyContext.cachedSources(scene, "Why did he leave?")?.optString("tag"))
            assertEquals("base", storyContext.cachedSources(scene, "")?.optString("tag"))
            assertNull(storyContext.cachedSources(scene, "Who opened the door?"))

            val copyForQ2 = scene.copy(metadata = JSONObject(meta.toString()))
            storyContext.attach(copyForQ2, "Who opened the door?")
            assertFalse(copyForQ2.metadata.has("storyResearch"))
        } finally {
            TalkPlayerConnection.detach(host)
        }
    }

    @Test
    fun insertUserTalkLinePlacesUserBeforeInFlightAssistantAndRespectsCap() {
        val base = listOf(TalkLine("user", "prev"), TalkLine("assistant", "Comet reply"))
        val (ordered, shiftedIndex) = insertUserTalkLine(base, "Tell me about comets", assistantLineIndex = 1)
        assertEquals(listOf("user", "user", "assistant"), ordered.map { it.role })
        assertEquals("Tell me about comets", ordered[1].text)
        assertEquals("Comet reply", ordered[2].text)
        assertEquals(2, shiftedIndex)

        val full = (0 until 63).map { TalkLine("assistant", "msg-$it") } + TalkLine("assistant", "latest")
        val (capped, cappedIndex) = insertUserTalkLine(full, "late prompt", assistantLineIndex = 63, maxLines = 64)
        assertEquals(64, capped.size)
        assertEquals("late prompt", capped[62].text)
        assertEquals("latest", capped[63].text)
        assertEquals(63, cappedIndex)

        val (appended, unchangedIndex) = insertUserTalkLine(listOf(TalkLine("assistant", "hi")), "after", assistantLineIndex = -1)
        assertEquals(listOf("assistant", "user"), appended.map { it.role })
        assertEquals(-1, unchangedIndex)
    }

    @Test
    fun duplexToolCoordinatorCancelsReadOnlyToolsOnBargeInAndPreservesMutations() = runBlocking {
        val coordinator = DuplexToolCoordinator()
        val searchGate = CompletableDeferred<Unit>()
        val mutationGate = CompletableDeferred<Unit>()
        val searchJob = launch { searchGate.await() }
        val mutationJob = launch { mutationGate.await() }

        val searchEpoch = coordinator.begin(
            callId = "call-rec-1",
            name = "recommendations",
            cancellableOnInterrupt = DuplexToolCoordinator.isCancellableOnInterrupt("recommendations", JSONObject()),
            job = searchJob,
        )
        val mutationEpoch = coordinator.begin(
            callId = "call-save-1",
            name = "app_control",
            cancellableOnInterrupt = DuplexToolCoordinator.isCancellableOnInterrupt("app_control", JSONObject().put("action", "save")),
            job = mutationJob,
        )
        assertEquals(2, coordinator.activeCount)
        assertTrue(DuplexToolCoordinator.isCancellableOnInterrupt("app_control", JSONObject().put("action", "scene_recall")))
        assertTrue(DuplexToolCoordinator.isCancellableOnInterrupt("app_control", JSONObject().put("action", "scene_story")))
        assertFalse(DuplexToolCoordinator.isCancellableOnInterrupt("app_control", JSONObject().put("action", "play")))

        val cancelled = coordinator.onInterrupted()
        assertEquals(listOf("call-rec-1"), cancelled)
        assertTrue(searchJob.isCancelled)
        assertFalse(mutationJob.isCancelled)
        assertFalse(coordinator.shouldDeliverResult("call-rec-1", searchEpoch))
        assertFalse(coordinator.shouldDeliverResult("call-save-1", mutationEpoch))
        assertEquals(1, coordinator.activeCount)

        // Explicit server-side cancellation cancels targeted call IDs too.
        val recallJob = launch { CompletableDeferred<Unit>().await() }
        val recallEpoch = coordinator.begin("call-recall-2", "app_control", cancellableOnInterrupt = true, job = recallJob)
        assertTrue(coordinator.shouldDeliverResult("call-recall-2", recallEpoch))
        assertEquals(listOf("call-recall-2"), coordinator.onToolCancelled(listOf("call-recall-2")))
        assertTrue(recallJob.isCancelled)
        assertFalse(coordinator.shouldDeliverResult("call-recall-2", recallEpoch))

        // Turn 2 proceeds cleanly under the bumped epoch.
        val turn2Job = launch { CompletableDeferred<Unit>().await() }
        val turn2Epoch = coordinator.begin("call-rec-3", "recommendations", cancellableOnInterrupt = true, job = turn2Job)
        assertTrue(turn2Epoch > searchEpoch)
        assertTrue(coordinator.shouldDeliverResult("call-rec-3", turn2Epoch))

        coordinator.cancelAll()
        assertEquals(0, coordinator.activeCount)
        assertTrue(mutationJob.isCancelled)
        assertTrue(turn2Job.isCancelled)
    }

    @Test
    fun duplexInterruptionCancelsPendingNavigationAndExpiresStaleTranscriptEpoch() {
        val guard = DuplexNavigationGuard()
        guard.recordUserText("find dark sci-fi", nowMs = 1_000L)
        assertEquals("find dark sci-fi", guard.freshUserText(nowMs = 15_000L))
        assertEquals("", guard.freshUserText(nowMs = 35_000L))

        var navigated = false
        guard.pending = 1_000L to { navigated = true }
        guard.spokeAfterQueued = true
        guard.onInterrupted()

        assertEquals(1L, guard.epoch)
        assertNull(guard.pending)
        assertFalse(guard.spokeAfterQueued)
        assertFalse(navigated)
        // Turn-1 transcript is invalidated across the interruption epoch even within 30s.
        assertEquals("", guard.freshUserText(nowMs = 2_000L))

        guard.recordUserText("what is in my favorites", nowMs = 2_500L)
        assertEquals("what is in my favorites", guard.freshUserText(nowMs = 10_000L))
    }

    @Test
    fun duplexWorkerToolsStaySyncedWithKotlinHandlers() {
        val workerFile = File("../recommendation-worker/src/talkDuplex.ts")
            .takeIf { it.isFile } ?: File("recommendation-worker/src/talkDuplex.ts")
        val sessionFile = File("src/mobile/java/com/aliflix/app/talk/TalkVoiceSession.kt")
            .takeIf { it.isFile } ?: File("app/src/mobile/java/com/aliflix/app/talk/TalkVoiceSession.kt")
        val actionsFile = File("src/mobile/java/com/aliflix/app/talk/TalkNativeActions.kt")
            .takeIf { it.isFile } ?: File("app/src/mobile/java/com/aliflix/app/talk/TalkNativeActions.kt")
        val taskPlanFile = File("src/mobile/java/com/aliflix/app/talk/TalkTaskPlan.kt")
            .takeIf { it.isFile } ?: File("app/src/mobile/java/com/aliflix/app/talk/TalkTaskPlan.kt")
        if (!workerFile.isFile || !sessionFile.isFile || !actionsFile.isFile || !taskPlanFile.isFile) return

        val workerSrc = workerFile.readText()
        val sessionSrc = sessionFile.readText()
        val actionsSrc = actionsFile.readText()
        val taskPlanSrc = taskPlanFile.readText()
        val executeBlock = sessionSrc.substringAfter("internal suspend fun executeDuplexTool(")
            .substringBefore("internal fun recordDuplexTranscript(")
        val authorizedBlock = sessionSrc.substringAfter("private suspend fun executeAuthorizedNativeCommand(").take(4_000)

        val expectedTools = listOf(
            "recommendations", "show_title_cards", "app_control", "viewing_context",
            "title_facts", "film_knowledge", "web_research", "aliflix_app", "remember_recommendations",
            "scene_recall", "player_control",
        )
        for (tool in expectedTools) {
            assertTrue("Worker missing Duplex tool '$tool'", workerSrc.contains("name: '$tool'"))
            assertTrue("Kotlin executeDuplexTool missing '$tool'", executeBlock.contains("\"$tool\" ->"))
        }

        val combinedKotlin = "$executeBlock\n$authorizedBlock\n$actionsSrc\n$taskPlanSrc"
        val appControlBlock = workerSrc.substringAfter("name: 'app_control'").substringBefore("parameters:").let {
            workerSrc.substringAfter("name: 'app_control'").substringAfter("enum: [").substringBefore("]")
        }
        val actions = Regex("'([a-z_]+)'").findAll(appControlBlock).map { it.groupValues[1] }.toList()
        assertTrue("Expected non-empty app_control actions from talkDuplex.ts", actions.isNotEmpty())
        for (action in actions) {
            assertTrue("Kotlin missing app_control action '$action'", combinedKotlin.contains("\"$action\""))
        }
    }

    @Test
    fun duplexFallbackIntentHandlesClearPlayerOpenAndDiscoveryCommandsOnly() {
        val candidates = listOf(
            TalkTitleCard(329865, MediaType.MOVIE, "Arrival", "2016", "/arr.jpg"),
            TalkTitleCard(264660, MediaType.MOVIE, "Ex Machina", "2014", "/ex.jpg"),
        )

        val resume = duplexFallbackIntent("Please resume the movie", hasActivePlayer = true, candidates = candidates)
        assertNotNull(resume)
        assertEquals("player_control", resume?.toolName)
        assertEquals("resume", resume?.args?.optString("action"))

        val pause = duplexFallbackIntent("Pause playback", hasActivePlayer = true, candidates = candidates)
        assertEquals("player_control", pause?.toolName)
        assertEquals("pause", pause?.args?.optString("action"))

        val replay = duplexFallbackIntent("Replay that scene", hasActivePlayer = true, candidates = candidates)
        assertEquals("player_control", replay?.toolName)
        assertEquals("replay_scene", replay?.args?.optString("action"))

        assertNull(duplexFallbackIntent("Please resume the movie", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("Don't pause the movie", hasActivePlayer = true, candidates = candidates))

        val openArrival = duplexFallbackIntent("Open Arrival page", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openArrival?.toolName)
        assertEquals("open_title", openArrival?.args?.optString("action"))
        assertEquals(329865, openArrival?.args?.optInt("tmdbId"))

        val openExMachina = duplexFallbackIntent("go to Ex Machina", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openExMachina?.toolName)
        assertEquals("Ex Machina", openExMachina?.args?.optString("title"))

        val recMovie = duplexFallbackIntent("Give me five dark psychological thrillers", hasActivePlayer = false, candidates = candidates)
        assertEquals("recommendations", recMovie?.toolName)
        assertEquals("movie", recMovie?.args?.optString("mediaType"))

        val recTv = duplexFallbackIntent("Recommend TV shows like Dark", hasActivePlayer = false, candidates = candidates)
        assertEquals("recommendations", recTv?.toolName)
        assertEquals("tv", recTv?.args?.optString("mediaType"))

        val recSplit = duplexFallbackIntent("five dark psychological thrillers", hasActivePlayer = false, candidates = candidates)
        assertEquals("recommendations", recSplit?.toolName)
        assertEquals("movie", recSplit?.args?.optString("mediaType"))

        val playArrival = duplexFallbackIntent("Play Arrival", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", playArrival?.toolName)
        assertEquals("play", playArrival?.args?.optString("action"))
        assertEquals(329865, playArrival?.args?.optInt("tmdbId"))

        val openPossessive = duplexFallbackIntent("Open Arrival's page", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openPossessive?.toolName)
        assertEquals("open_title", openPossessive?.args?.optString("action"))
        assertEquals(329865, openPossessive?.args?.optInt("tmdbId"))

        val openDetailFor = duplexFallbackIntent("Open the detail page for Arrival.", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openDetailFor?.toolName)
        assertEquals("open_title", openDetailFor?.args?.optString("action"))
        assertEquals(329865, openDetailFor?.args?.optInt("tmdbId"))

        val openDetailsFor = duplexFallbackIntent("Open the details page for Ex Machina", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openDetailsFor?.toolName)
        assertEquals("open_title", openDetailsFor?.args?.optString("action"))
        assertEquals(264660, openDetailsFor?.args?.optInt("tmdbId"))

        val openSecond = duplexFallbackIntent("Open the second one", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openSecond?.toolName)
        assertEquals("open_title", openSecond?.args?.optString("action"))
        assertEquals("Ex Machina", openSecond?.args?.optString("title"))

        val playFirst = duplexFallbackIntent("Play the first one", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", playFirst?.toolName)
        assertEquals("play", playFirst?.args?.optString("action"))
        assertEquals("Arrival", playFirst?.args?.optString("title"))

        val recTruncated = duplexFallbackIntent("Give me five psychological", hasActivePlayer = false, candidates = candidates)
        assertEquals("recommendations", recTruncated?.toolName)
        assertEquals("movie", recTruncated?.args?.optString("mediaType"))

        val openUnlisted = duplexFallbackIntent("Open Inception", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openUnlisted?.toolName)
        assertEquals("open_title", openUnlisted?.args?.optString("action"))
        assertEquals("Inception", openUnlisted?.args?.optString("title"))

        val openDownloads = duplexFallbackIntent("Open Downloads", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", openDownloads?.toolName)
        assertEquals("open_screen", openDownloads?.args?.optString("action"))
        assertEquals("downloads", openDownloads?.args?.optString("screen"))

        val saveArrival = duplexFallbackIntent("Save Arrival to my list", hasActivePlayer = false, candidates = candidates)
        assertEquals("app_control", saveArrival?.toolName)
        assertEquals("save", saveArrival?.args?.optString("action"))
        assertEquals("Arrival", saveArrival?.args?.optString("title"))

        assertNull(duplexFallbackIntent("Open the detail page for", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("Open the page for", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("Open page", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("Open for", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("What is in my favorites?", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("What did Louise say earlier?", hasActivePlayer = true, candidates = candidates))
        assertNull(duplexFallbackIntent("Hello there", hasActivePlayer = false, candidates = candidates))
        assertNull(duplexFallbackIntent("Tell me about Arrival", hasActivePlayer = false, candidates = candidates))
    }

    @Test
    fun spokenCommaSeparatedListsExtractAllFiveTitlesWithoutMarkup() {
        val spoken = "So, I've got Shutter Island, Perfect Blue, Se7en, The Menu, and Nocturnal Animals up there."
        assertEquals(
            listOf("Shutter Island", "Perfect Blue", "Se7en", "The Menu", "Nocturnal Animals"),
            talkAnswerTitleNames(spoken, emptyList()),
        )
        val recommended = "I'd recommend Prisoners, Nocturnal Animals, The Killing of a Sacred Deer, Saint Maud, and Oldboy."
        assertEquals(
            listOf("Prisoners", "Nocturnal Animals", "The Killing of a Sacred Deer", "Saint Maud", "Oldboy"),
            talkAnswerTitleNames(recommended, emptyList()),
        )
        val arrival = TalkTitleCard(329865, MediaType.MOVIE, "Arrival", "2016", "/arr.jpg")
        val pageOpenNames = talkAnswerTitleNames("And there it is, the page for Arrival is open now.", listOf(arrival))
        assertFalse("Unexpected bogus page candidate in $pageOpenNames", pageOpenNames.any { it.equals("Page", ignoreCase = true) || it.equals("For You Page", ignoreCase = true) })
        assertTrue("Expected Arrival to stay recognized in $pageOpenNames", pageOpenNames.contains("Arrival"))
        val uiWordList = talkAnswerTitleNames("Watch History, Favorites, and For You Page are ready.", emptyList())
        assertTrue("Expected generic UI words to be rejected, got $uiWordList", uiWordList.isEmpty())
    }
}
