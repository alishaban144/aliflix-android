package com.aliflix.app.talk

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*

internal class TalkOrbDeviceChecks(private val instrumentation: Instrumentation) {
    private val args = InstrumentationRegistry.getArguments()
    private val output = File(instrumentation.targetContext.getExternalFilesDir(null), "talk-validation").apply { mkdirs() }
    private val automation get() = instrumentation.uiAutomation

    fun node(label: String): AccessibilityNodeInfo? {
        fun find(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (root == null) return null
            if (root.isVisibleToUser && (root.text?.toString() == label || root.contentDescription?.toString() == label)) return root
            for (index in 0 until root.childCount) find(root.getChild(index))?.let { return it }
            return null
        }
        if (Build.VERSION.SDK_INT >= 33) automation.clearCache()
        return find(automation.rootInActiveWindow)
    }

    fun tap(x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { automation.injectInputEvent(event, true) } finally { event.recycle() }
        }
    }

    suspend fun until(label: String, timeout: Long = 10_000, condition: suspend () -> Boolean) {
        val passed = withTimeoutOrNull(timeout) {
            while (!condition()) delay(60)
            true
        }
        if (passed != true) {
            capture("timeout")
            fail("Timed out waiting for $label")
        }
    }

    suspend fun tap(label: String) {
        until(label) { node(label) != null }
        val bounds = Rect().also(checkNotNull(node(label))::getBoundsInScreen)
        tap(bounds.exactCenterX(), bounds.exactCenterY())
        delay(220)
    }

    private fun capture(name: String) {
        val bitmap = automation.takeScreenshot() ?: error("No screenshot")
        File(output, "orb-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    suspend fun awaitLive(session: TalkVoiceSession, voice: String) {
        until("Live 1 audio", 25_000) {
            withContext(Dispatchers.Main) { session.playerVoiceReady() && session.state.value.phase == "Listening" }
        }
        assertEquals("gemini-live-1", session.debugModel)
        assertEquals(voice, session.debugVoice)
        assertEquals("gemini-live-1 · $voice", session.state.value.provider)
        assertFalse(session.state.value.muted)
        assertNull(node("End call"))
    }

    suspend fun checkOrb(activity: Activity, session: TalkVoiceSession, playerMode: Boolean) {
        val surface = if (playerMode) "player" else "discover"
        val generation = session.debugReadyGeneration
        suspend fun orient(landscape: Boolean) {
            withContext(Dispatchers.Main) {
                activity.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            until("orientation") { (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape }
            delay(950)
            capture("$surface-" + if (landscape) "landscape" else "portrait")
        }
        orient(false)
        orient(true)
        assertEquals(generation, session.debugReadyGeneration)
        if (playerMode) tap("Talk controls")
        tap("Mute microphone")
        until("mute") { session.state.value.muted }
        if (playerMode) {
            tap("Talk controls")
            assertTrue("Collapsing the orb must keep the microphone muted", session.state.value.muted)
            tap("Talk controls")
        }
        tap("Unmute microphone")
        until("unmute") { !session.state.value.muted }
        if (playerMode) tap("Talk controls")
        if (args.getString("speech") != null) conversation(session)
        if (args.getString("switchDuplex") != "true") return
        if (!playerMode) orient(false)
        tap(if (playerMode) "Talk controls" else "Conversation settings")
        tap("Duplex voice")
        if (playerMode) {
            delay(700)
            tap("Talk controls")
        }
        until("Duplex WebRTC connection", 28_000) { peerReady(activity, muted = false) }
        assertNull(node("End call"))
        tap("Mute microphone")
        until("WebRTC microphone disabled") { peerReady(activity, muted = true) }
        tap("Unmute microphone")
        until("WebRTC microphone enabled") { peerReady(activity, muted = false) }
        if (playerMode) tap("Talk controls")
        delay(500)
        capture("$surface-duplex")
        if (playerMode) tap("Talk controls")
        tap("Live 1 & tools")
        awaitLive(session, DEFAULT_TALK_VOICE)
        assertTrue(session.debugReadyGeneration > generation)
    }

    private suspend fun peerReady(activity: Activity, muted: Boolean): Boolean {
        fun find(view: View): WebView? {
            if (view is WebView && view.url == "https://aliflix-duplex.invalid/") return view
            if (view is ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))?.let { return it }
            return null
        }
        val checked = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            val view = find(activity.window.decorView)
            if (view == null) checked.complete(false)
            else view.evaluateJavascript("""
                typeof peer !== 'undefined' && peer?.connectionState === 'connected' &&
                (events?.readyState === 'open' || remoteEvents?.readyState === 'open') &&
                mic.getAudioTracks().some(t => t.readyState === 'live' && t.enabled === ${!muted}) &&
                peer.getSenders().some(s => s.track?.kind === 'audio' && s.track.enabled === ${!muted})
            """.trimIndent()) { checked.complete(it == "true") }
        }
        return withTimeoutOrNull(1_000) { checked.await() } == true
    }

    /** In speaker mode a host reads each cue out loud to the normal, unmuted phone microphone.
     * PCM mode mixes owned speech into AudioRecord for repeatable near-end overlap tests. */
    private suspend fun conversation(session: TalkVoiceSession) {
        val generation = session.debugReadyGeneration
        val before = session.state.value.bargeCount
        suspend fun say(name: String, expected: String? = null, interrupt: Boolean = false) {
            val count = session.state.value.bargeCount
            val start = SystemClock.elapsedRealtime()
            val oldTurns = session.debugActivityEvents.count { it.has("start") }
            if (args.getString("speech") == "speaker") {
                instrumentation.sendStatus(2, Bundle().apply { putString("speak", name) })
            } else {
                withTimeout(12_000) { session.debugInjectCapturedUtterance(File(output, "orb-$name.pcm").readBytes()) }
            }
            until("detected speech for $name", 10_000) { session.debugActivityEvents.count { it.has("start") } > oldTurns }
            if (interrupt) assertEquals("Barge-in $name", count + 1, session.state.value.bargeCount)
            try {
                until("rendered audio for $name", 28_000) {
                    session.debugFirstAudioAt > start && (expected != null ||
                        session.debugOutputPlaying && session.state.value.phase == "Speaking")
                }
            } finally {
                val state = session.state.value
                val countNow = session.debugActivityEvents.count { it.has("start") }
                val ends = session.debugActivityEvents.filter { it.has("end") }
                val wire = session.debugWireEvents.filter { !it.startsWith("OUT:") }.takeLast(10)
                val events = session.debugActivityEvents.toList().takeLast(5).map {
                    val type = if (it.has("start")) "start" else "end"
                    type + (it.optLong(type) - start)
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("turn", "$name phase=${state.phase} starts=${countNow-oldTurns} ends=${ends.size} audio=${session.debugFirstAudioAt > start} " +
                        "lines=${state.lines.takeLast(4).map { it.role + it.text.length }} tools=${session.debugToolCalls.keys} events=$events wire=$wire")
                })
            }
            val first = session.debugFirstAudioAt
            if (expected != null) {
                until("completion of $name", 25_000) { session.state.value.phase == "Listening" && session.debugTurnCompleteAt >= first }
                val lines = session.state.value.lines
                val reply = lines.drop(lines.indexOfLast { it.role == "user" } + 1)
                    .filter { it.role == "assistant" }.joinToString(" ") { it.text }
                val starts = session.debugActivityEvents.count { it.has("start") } - oldTurns
                val question = lines.lastOrNull { it.role == "user" }?.text.orEmpty()
                val cue = listOf("green","blue","comet","comment","stop","color").filter { question.contains(it, true) }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("turn", "$name starts=$starts, prompt cues=$cue, response length=${reply.length}")
                })
                if (!reply.contains(expected, ignoreCase = true) && args.getString("speech") == "pcm") {
                    instrumentation.sendStatus(2, Bundle().apply { putString("turn", "Owned fixture result: ${reply.take(200)}") })
                }
                assertTrue("Missing expected $expected response to $name", reply.contains(expected, ignoreCase = true))
            } else delay(650)
            assertEquals("Unexpected reconnect", generation, session.debugReadyGeneration)
            assertTrue(session.playerVoiceReady())
            instrumentation.sendStatus(2, Bundle().apply { putString("turn", "$name audio after ${first-start} ms including prompt, interruptions=${session.state.value.bargeCount-before}") })
        }
        say("remember", "blue")
        say("long")
        say("stop", "comet", true)
        say("story")
        say("replace", "green", true)
        say("recall", "green")
        assertEquals(2, session.state.value.bargeCount - before)
    }
}
