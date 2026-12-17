package com.aliflix.app.talk

import android.app.Activity
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.player.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Live discovery and regression checks exercising Duplex orb phase/level reactivity,
 * Android audio focus/routing, local-video Live 1 session setup, and player switching. */
class TalkAuditDiscoveryDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()

    private fun status(key: String, value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString(key, value) })
    }

    private fun findDuplexWebView(view: View): WebView? {
        if (view is WebView && view.url == "https://aliflix-duplex.invalid/") return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findDuplexWebView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun orbStateDescription(): String? {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= 33) automation.clearCache()
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            val desc = node.contentDescription?.toString()
            if (node.isVisibleToUser && desc != null && desc.startsWith("Aliflix voice: ")) return node
            for (index in 0 until node.childCount) {
                find(node.getChild(index))?.let { return it }
            }
            return null
        }
        return find(automation.rootInActiveWindow)?.stateDescription?.toString()
    }

    private suspend fun evalJs(activity: Activity, script: String): String? {
        val result = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            val webView = findDuplexWebView(activity.window.decorView)
            if (webView == null) {
                result.complete(null)
            } else {
                webView.evaluateJavascript(script) { value -> result.complete(value) }
            }
        }
        return withTimeoutOrNull(2_000L) { result.await() }
    }

    private suspend fun peerAudioState(activity: Activity, expectedEnabled: Boolean): Boolean {
        val raw = evalJs(
            activity,
            """
            (function() {
                return typeof peer !== 'undefined' && peer?.connectionState === 'connected' &&
                    (events?.readyState === 'open' || remoteEvents?.readyState === 'open') &&
                    mic?.getAudioTracks()?.some(t => t.readyState === 'live' && t.enabled === $expectedEnabled) &&
                    peer.getSenders().some(s => s.track?.kind === 'audio' && s.track.enabled === $expectedEnabled);
            })()
            """.trimIndent(),
        )
        return raw == "true"
    }

    private fun decodeEvalJson(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val unquoted = if (raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
            JSONObject(unquoted)
        }.getOrNull()
    }

    private suspend fun awaitResumedTalkActivity(): TalkVoiceActivity = withTimeout(10_000L) {
        while (true) {
            val current = withContext(Dispatchers.Main) {
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<TalkVoiceActivity>()
                    .lastOrNull()
            }
            if (current != null) return@withTimeout current
            delay(80)
        }
        error("Unreachable")
    }

    @Test
    fun duplexOrbTransitionsMuteAudioFocusAndRouting() {
        assumeTrue(args.getString("auditDiscovery") == "true")
        val context = instrumentation.targetContext
        val ui = TalkOrbDeviceChecks(instrumentation)
        val fixture = talkValidationFixture("orb-remember.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("question-en.pcm")
        assumeTrue("Missing speech PCM fixture (${fixture.absolutePath})", fixture.isFile)
        val base64Pcm = Base64.encodeToString(fixture.readBytes(), Base64.NO_WRAP)

        runBlocking {
            context.startActivity(
                TalkVoiceActivity.duplexIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            val activity = awaitResumedTalkActivity()
            try {
                    ui.until("Duplex connected & Listening", 28_000L) {
                        peerAudioState(activity, expectedEnabled = true) && orbStateDescription() == "Listening"
                    }
                    val audioStreamDuringDuplex = withContext(Dispatchers.Main) { activity.volumeControlStream }
                    val am = context.getSystemService(AudioManager::class.java)
                    val commDeviceType = if (Build.VERSION.SDK_INT >= 31) am?.communicationDevice?.type ?: -1 else -1
                    val playbackUsages = am?.activePlaybackConfigurations?.map { it.audioAttributes.usage } ?: emptyList()
                    val recordingSources = am?.activeRecordingConfigurations?.map { it.clientAudioSource } ?: emptyList()
                    status(
                        "audio_route_audit",
                        JSONObject()
                            .put("mode", am?.mode ?: -1)
                            .put("communicationDeviceType", commDeviceType)
                            .put("activePlaybackUsages", playbackUsages.toString())
                            .put("activeRecordingSources", recordingSources.toString())
                            .put("volumeControlStream", audioStreamDuringDuplex)
                            .toString(),
                    )
                    assertEquals(AudioManager.MODE_IN_COMMUNICATION, am?.mode)
                    if (Build.VERSION.SDK_INT >= 31) {
                        assertNotEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, commDeviceType)
                    }

                    val startInjectScript = """
                        (async function(b64) {
                            window.__auditEvents = [];
                            window.__auditClipEnded = false;
                            window.__auditRestored = false;
                            window.__auditLastRtp = null;
                            if (!window.__auditHooksInstalled) {
                                window.__auditHooksInstalled = true;
                                [events, remoteEvents].forEach(function(ch) {
                                    if (!ch) return;
                                    ch.addEventListener('message', function(msg) {
                                        try {
                                            const d = typeof msg.data === 'string' ? JSON.parse(msg.data) : JSON.parse(new TextDecoder().decode(msg.data));
                                            if (d && d.event_type) {
                                                window.__auditEvents.push(d.event_type + (d.source ? ':' + d.source : '') + (d.status ? ':' + d.status : ''));
                                            }
                                        } catch {}
                                    });
                                });
                            }
                            const sender = peer.getSenders().find(s => s.track && s.track.kind === 'audio');
                            const realMic = sender.track;
                            const ctx = new AudioContext();
                            const dst = ctx.createMediaStreamDestination();
                            const bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0));
                            const samples = new Int16Array(bytes.buffer);
                            const buf = ctx.createBuffer(1, samples.length, 16000);
                            const ch = buf.getChannelData(0);
                            for (let i = 0; i < samples.length; i++) ch[i] = samples[i] / 32768;
                            const clip = ctx.createBufferSource();
                            clip.buffer = buf;
                            clip.connect(dst);
                            clip.onended = function() { window.__auditClipEnded = true; };
                            window.__auditBeforeStats = null;
                            try {
                                const rows = [...(await peer.getStats()).values()];
                                const inRtp = rows.find(r => r.type === 'inbound-rtp' && r.kind === 'audio');
                                if (inRtp) window.__auditBeforeStats = { packetsReceived: inRtp.packetsReceived || 0, totalAudioEnergy: inRtp.totalAudioEnergy || 0 };
                            } catch {}
                            if (window.__auditStatsTimer) clearInterval(window.__auditStatsTimer);
                            window.__auditStatsTimer = setInterval(async function() {
                                try {
                                    if (!peer || peer.connectionState !== 'connected') return;
                                    const rows = [...(await peer.getStats()).values()];
                                    const inRtp = rows.find(r => r.type === 'inbound-rtp' && r.kind === 'audio');
                                    if (inRtp) {
                                        window.__auditLastRtp = {
                                            audioLevel: inRtp.audioLevel ?? null,
                                            totalAudioEnergy: inRtp.totalAudioEnergy ?? null,
                                            packetsReceived: inRtp.packetsReceived ?? null
                                        };
                                    }
                                } catch {}
                            }, 200);
                            window.__auditRestoreMic = async function() {
                                if (window.__auditRestored) return true;
                                window.__auditRestored = true;
                                if (window.__auditStatsTimer) {
                                    clearInterval(window.__auditStatsTimer);
                                    window.__auditStatsTimer = null;
                                }
                                try {
                                    await sender.replaceTrack(realMic);
                                    realMic.enabled = true;
                                } catch {}
                                try { dst.stream.getTracks().forEach(t => t.stop()); } catch {}
                                try { await ctx.close(); } catch {}
                                return true;
                            };
                            await ctx.resume();
                            await sender.replaceTrack(dst.stream.getAudioTracks()[0]);
                            realMic.enabled = false;
                            clip.start();
                            return JSON.stringify({ started: true, samples: samples.length });
                        })(${JSONObject.quote(base64Pcm)})
                    """.trimIndent()
                    evalJs(activity, startInjectScript)

                    val phaseTransitions = mutableListOf<String>()
                    var lastRecordedPhase: String? = null
                    var sawSpeaking = false
                    var maxLevel = 0f
                    var returnedListeningStartAt = 0L
                    var returnedToListeningAfterSpeaking = false
                    var latestEvents = ""

                    val deadline = SystemClock.elapsedRealtime() + 24_000L
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val orbPhase = orbStateDescription() ?: "unknown"
                        if (orbPhase != lastRecordedPhase) {
                            lastRecordedPhase = orbPhase
                            phaseTransitions.add(orbPhase)
                        }
                        if (orbPhase == "Speaking") {
                            sawSpeaking = true
                            returnedListeningStartAt = 0L
                        }
                        val snap = decodeEvalJson(
                            evalJs(
                                activity,
                                """
                                (function() {
                                    return JSON.stringify({
                                        isSpeaking: typeof isSpeaking !== 'undefined' ? !!isSpeaking : false,
                                        lastSentLevel: typeof lastSentLevel !== 'undefined' ? Number(lastSentLevel) : 0,
                                        activeTranscripts: typeof activeModelTranscripts !== 'undefined' ? activeModelTranscripts.size : -1,
                                        clipEnded: !!window.__auditClipEnded,
                                        events: (window.__auditEvents || []).slice(-30)
                                    });
                                })()
                                """.trimIndent(),
                            ),
                        )
                        if (snap != null) {
                            val lvl = snap.optDouble("lastSentLevel", 0.0).toFloat()
                            if (lvl > maxLevel) maxLevel = lvl
                            latestEvents = snap.optJSONArray("events")?.toString().orEmpty()
                            val clipEnded = snap.optBoolean("clipEnded")
                            if (sawSpeaking && clipEnded && orbPhase == "Listening") {
                                val now = SystemClock.elapsedRealtime()
                                if (returnedListeningStartAt == 0L) returnedListeningStartAt = now
                                if (now - returnedListeningStartAt >= 1_500L) {
                                    returnedToListeningAfterSpeaking = true
                                    break
                                }
                            } else if (orbPhase != "Listening") {
                                returnedListeningStartAt = 0L
                            }
                        }
                        delay(120)
                    }

                    evalJs(activity, "(function(){ if (window.__auditRestoreMic) window.__auditRestoreMic(); return true; })()")
                    delay(200)

                    val finalStats = evalJs(
                        activity,
                        """
                        (function() {
                            return JSON.stringify({
                                lastRtp: window.__auditLastRtp || null,
                                before: window.__auditBeforeStats || null
                            });
                        })()
                        """.trimIndent(),
                    )
                    status(
                        "duplex_audit",
                        JSONObject()
                            .put("volumeControlStream", audioStreamDuringDuplex)
                            .put("phaseTransitions", phaseTransitions.joinToString("->"))
                            .put("sawSpeaking", sawSpeaking)
                            .put("maxLevel", maxLevel.toDouble())
                            .put("returnedToListeningAfterSpeaking", returnedToListeningAfterSpeaking)
                            .put("finalStats", finalStats ?: "null")
                            .put("events", latestEvents)
                            .toString(),
                    )

                    assertEquals(AudioManager.STREAM_VOICE_CALL, audioStreamDuringDuplex)
                    assertTrue("Duplex orb must enter Speaking during answer (transitions=$phaseTransitions)", sawSpeaking)
                    assertTrue("Duplex orb must receive live inbound-rtp level (maxLevel=$maxLevel)", maxLevel > 0.05f)
                    assertTrue(
                        "Duplex orb must return to Listening after Speaking finishes (transitions=$phaseTransitions, events=$latestEvents)",
                        returnedToListeningAfterSpeaking,
                    )

                    ui.tap("Mute microphone")
                    ui.until("Duplex orb Microphone muted", 5_000L) {
                        orbStateDescription() == "Microphone muted" && peerAudioState(activity, expectedEnabled = false)
                    }
                    ui.tap("Unmute microphone")
                    ui.until("Duplex orb Listening after unmute", 5_000L) {
                        orbStateDescription() == "Listening" && peerAudioState(activity, expectedEnabled = true)
                    }
                } finally {
                    evalJs(activity, "(function(){ if (window.__auditRestoreMic) window.__auditRestoreMic(); return true; })()")
                    withContext(Dispatchers.Main) { activity.finish() }
                    withTimeoutOrNull(5_000L) {
                        while (withContext(Dispatchers.Main) {
                            ActivityLifecycleMonitorRegistry.getInstance()
                                .getActivitiesInStage(Stage.RESUMED)
                                .filterIsInstance<TalkVoiceActivity>()
                                .isNotEmpty()
                        }) delay(80)
                    }
                    delay(350)
                }
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun unmatchedLocalVideoPlayerTalkVolumeStreamAndVoiceRecommendations() {
        assumeTrue(args.getString("auditDiscovery") == "true")
        val context = instrumentation.targetContext
        grantNativeFixtureNetworkPermission()
        val ui = TalkOrbDeviceChecks(instrumentation)
        val pcmFixture = talkValidationFixture("surreal-scifi.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("five-thrillers.pcm")
        assumeTrue("Missing recommendation PCM fixture", pcmFixture.isFile)
        val bytes = instrumentation.context.assets.open("cast-test.mp4").use { it.readBytes() }
        val localSelectionJson = PlaybackSelection(
            media = Media(id = -424242, type = MediaType.MOVIE, title = "Home Clip"),
        ).nativeJson()

        NativeBackgroundPlaybackTest.FixtureServer(bytes).use { server ->
            val request = NativePlaybackRequest(
                url = server.url,
                mimeType = "video/mp4",
                referer = "https://fixture.aliflix.test/",
                userAgent = "Aliflix",
                cookie = "",
                title = "Home Clip",
                positionMs = 0L,
                playing = true,
                selectionJson = localSelectionJson,
            )
            val file = File(context.cacheDir, "native-request-${UUID.randomUUID()}.json").apply {
                writeText(request.toJson())
            }
            try {
                ActivityScenario.launch<NativePlayerActivity>(
                    Intent(context, NativePlayerActivity::class.java).putExtra("requestFile", file.name),
                    nativePhoneLaunchOptions(),
                ).use { scenario ->
                    runBlocking {
                        lateinit var player: NativePlayerActivity
                        scenario.onActivity { player = it }
                        try {
                            ui.until("Player playback ready", 20_000L) {
                                withContext(Dispatchers.Main) { player.playbackController?.isPlaying == true }
                            }
                            val streamBeforeTalk = withContext(Dispatchers.Main) { player.volumeControlStream }
                            assertNotEquals(AudioManager.STREAM_VOICE_CALL, streamBeforeTalk)

                            withContext(Dispatchers.Main) { player.openTalk() }
                            ui.awaitLive(player.talkVoice, DEFAULT_TALK_VOICE)
                            ui.until("Player volumeControlStream STREAM_VOICE_CALL", 3_000L) {
                                withContext(Dispatchers.Main) { player.volumeControlStream == AudioManager.STREAM_VOICE_CALL }
                            }
                            val streamDuringTalk = withContext(Dispatchers.Main) { player.volumeControlStream }

                            val start = SystemClock.elapsedRealtime()
                            val previousTurns = player.talkVoice.debugActivityEvents.count { it.has("start") }
                            player.talkVoice.debugInjectCapturedUtterance(pcmFixture.readBytes())
                            ui.until("Player local speech detected", 10_000L) {
                                player.talkVoice.debugActivityEvents.count { it.has("start") } > previousTurns
                            }
                            ui.until("Player voice recommendation first audio", 22_000L) {
                                player.talkVoice.debugFirstAudioAt > start
                            }
                            val first = player.talkVoice.debugFirstAudioAt
                            ui.until("Player voice recommendation completion", 35_000L) {
                                player.talkVoice.state.value.phase == "Listening" && player.talkVoice.debugTurnCompleteAt >= first
                            }
                            val elapsedMs = SystemClock.elapsedRealtime() - start
                            val firstAudioLatencyMs = first - start
                            val lines = player.talkVoice.state.value.lines
                            val assistantReply = lines
                                .drop(lines.indexOfLast { it.role == "user" } + 1)
                                .filter { it.role == "assistant" }
                                .joinToString(" ") { it.text }
                            val tools = player.talkVoice.debugToolCalls.keys.toList()
                            status(
                                "local_player_rec_audit",
                                JSONObject()
                                    .put("streamBeforeTalk", streamBeforeTalk)
                                    .put("streamDuringTalk", streamDuringTalk)
                                    .put("latencyToFirstAudioMs", firstAudioLatencyMs)
                                    .put("elapsedMs", elapsedMs)
                                    .put("tools", tools.toString())
                                    .put("wire", player.talkVoice.debugWireEvents.filter { !it.startsWith("OUT:") }.takeLast(12).toString())
                                    .put("assistantReply", assistantReply.take(280))
                                    .toString(),
                            )

                            assertTrue("Missing spoken audio for Player recommendation", player.talkVoice.debugFirstAudioAt > start)
                            assertTrue("Assistant reply must contain recommendation text", assistantReply.isNotBlank())
                            assertFalse("Undeclared present_recommendations must not be called", player.talkVoice.debugToolCalls.containsKey("present_recommendations"))
                            assertTrue("Player voice recommendation took too long to start speaking (latencyToFirstAudioMs=${firstAudioLatencyMs}ms)", firstAudioLatencyMs < 16_000L)

                            withContext(Dispatchers.Main) { player.closeTalk() }
                            ui.until("Player volumeControlStream restored STREAM_MUSIC", 3_000L) {
                                withContext(Dispatchers.Main) { player.volumeControlStream == AudioManager.STREAM_MUSIC }
                            }
                        } finally {
                            withContext(Dispatchers.Main) {
                                player.closeDuplexTalk()
                                player.closeTalk()
                                player.talkVoice.suspendSession()
                            }
                            delay(300)
                        }
                    }
                }
            } finally {
                context.startService(Intent(context, NativePlaybackService::class.java).setAction(NativePlaybackService.ACTION_STOP))
                file.delete()
            }
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun episodeSwitchResetsPlayerTalkCleanly() {
        assumeTrue(args.getString("auditDiscovery") == "true")
        val context = instrumentation.targetContext
        grantNativeFixtureNetworkPermission()
        val ui = TalkOrbDeviceChecks(instrumentation)
        val bytes = instrumentation.context.assets.open("cast-test.mp4").use { it.readBytes() }
        val tvSelectionJson = PlaybackSelection(
            media = Media(id = 1399, type = MediaType.TV, title = "Game of Thrones"),
            seasonNumber = 1,
            episodeNumber = 1,
            episodeTitle = "Winter Is Coming",
        ).nativeJson()

        NativeBackgroundPlaybackTest.FixtureServer(bytes).use { server ->
            val request = NativePlaybackRequest(
                url = server.url,
                mimeType = "video/mp4",
                referer = "https://fixture.aliflix.test/",
                userAgent = "Aliflix",
                cookie = "",
                title = "Game of Thrones",
                positionMs = 0L,
                playing = true,
                selectionJson = tvSelectionJson,
            )
            val file = File(context.cacheDir, "native-request-${UUID.randomUUID()}.json").apply {
                writeText(request.toJson())
            }
            try {
                ActivityScenario.launch<NativePlayerActivity>(
                    Intent(context, NativePlayerActivity::class.java).putExtra("requestFile", file.name),
                    nativePhoneLaunchOptions(),
                ).use { scenario ->
                    runBlocking {
                        lateinit var player: NativePlayerActivity
                        scenario.onActivity { player = it }
                        try {
                            ui.until("TV fixture playing", 20_000L) {
                                withContext(Dispatchers.Main) { player.playbackController?.isPlaying == true }
                            }
                            withContext(Dispatchers.Main) { player.openTalk() }
                            ui.awaitLive(player.talkVoice, DEFAULT_TALK_VOICE)

                            withContext(Dispatchers.Main) {
                                player.talkVoice.seedTitle(
                                    JSONObject().put("id", 1399).put("type", "tv").put("title", "Game of Thrones"),
                                )
                            }
                            assertTrue(
                                "Seeded card must be visible before reset",
                                player.talkVoice.state.value.cards.visible.isNotEmpty(),
                            )
                            withContext(Dispatchers.Main) { player.resetTalkForMediaChange() }
                            assertTrue(
                                "Lines should clear on media change",
                                player.talkVoice.state.value.lines.isEmpty(),
                            )
                            assertTrue(
                                "Cards should clear on media change",
                                player.talkVoice.state.value.cards.visible.isEmpty(),
                            )

                            withContext(Dispatchers.Main) { player.openTalk() }
                            ui.awaitLive(player.talkVoice, DEFAULT_TALK_VOICE)
                            status("episode_reset_audit", "reopened_cleanly=true")
                        } finally {
                            withContext(Dispatchers.Main) {
                                player.closeDuplexTalk()
                                player.closeTalk()
                                player.talkVoice.suspendSession()
                            }
                            delay(300)
                        }
                    }
                }
            } finally {
                context.startService(Intent(context, NativePlaybackService::class.java).setAction(NativePlaybackService.ACTION_STOP))
                file.delete()
            }
        }
    }
}
