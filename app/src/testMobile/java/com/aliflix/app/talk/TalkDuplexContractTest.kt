package com.aliflix.app.talk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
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
}
