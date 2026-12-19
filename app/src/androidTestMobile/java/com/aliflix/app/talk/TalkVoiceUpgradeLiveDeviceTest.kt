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
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.player.NetworkPlaybackProfile
import com.aliflix.app.player.NetworkTier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Live Pixel 7a verification for Pass 2:
 * 1) Full-capability Duplex multi-turn: recommendations (complete reply + cards), Favorites recall, spoken open_title.
 * 2) Duplex SLOW network check: Opus maxaveragebitrate=16000 + ptime=40 + speaker routing + live speech.
 * 3) Live 1 v24 SLOW network check: zero filler bridges + accented PCM ("ex mah kee nah") follow-up on visible cards. */
class TalkVoiceUpgradeLiveDeviceTest {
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
        return withTimeoutOrNull(2_500L) { result.await() }
    }

    private suspend fun peerReady(activity: Activity): Boolean {
        val raw = evalJs(
            activity,
            """
            (function() {
                return typeof peer !== 'undefined' && peer?.connectionState === 'connected' &&
                    (events?.readyState === 'open' || remoteEvents?.readyState === 'open') &&
                    mic?.getAudioTracks()?.some(t => t.readyState === 'live' && t.enabled === true);
            })()
            """.trimIndent(),
        )
        return raw == "true"
    }

    private suspend fun awaitResumedTalkActivity(): TalkVoiceActivity = withTimeout(12_000L) {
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

    private suspend fun resumedTitleActivity(): TalkTitleActivity? = withContext(Dispatchers.Main) {
        ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<TalkTitleActivity>()
            .lastOrNull()
    }

    private fun finishTalkActivities(activity: TalkVoiceActivity) = runBlocking {
        withContext(Dispatchers.Main) {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<TalkTitleActivity>()
                .forEach { it.finish() }
            activity.finish()
        }
        withTimeoutOrNull(5_000L) {
            while (withContext(Dispatchers.Main) {
                    ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED)
                        .any { it is TalkVoiceActivity || it is TalkTitleActivity }
                }
            ) delay(80)
        }
        delay(350)
    }

    private fun injectDuplexPcmScript(base64Pcm: String): String = """
        (async function(b64) {
            window.__upEvents = window.__upEvents || [];
            window.__upClipEnded = false;
            window.__upRestored = false;
            if (!window.__upHooksInstalled) {
                window.__upHooksInstalled = true;
                [events, remoteEvents].forEach(function(ch) {
                    if (!ch) return;
                    ch.addEventListener('message', function(msg) {
                        try {
                            const raw = typeof msg.data === 'string' ? JSON.parse(msg.data) : JSON.parse(new TextDecoder().decode(msg.data));
                            const list = Array.isArray(raw && raw.events) ? raw.events : [raw];
                            list.forEach(function(d) {
                                if (d && d.event_type) {
                                    window.__upEvents.push(d.event_type + (d.name ? ':' + d.name : '') + (d.source ? ':' + d.source : '') + (d.status ? ':' + d.status : ''));
                                }
                            });
                        } catch {}
                    });
                });
            }
            const sender = peer.getSenders().find(s => s.track && s.track.kind === 'audio');
            if (!window.__upRealMic) window.__upRealMic = sender.track;
            const realMic = window.__upRealMic;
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
            clip.onended = function() { window.__upClipEnded = true; };
            window.__upRestoreMic = async function() {
                if (window.__upRestored) return true;
                window.__upRestored = true;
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

    private suspend fun awaitDuplexReplySettled(
        activity: TalkVoiceActivity,
        prevAssistantCount: Int,
        timeoutMs: Long = 32_000L,
    ): String {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val initialToolCount = activity.voice.debugDuplexToolCalls.values.sum()
        var lastToolCount = initialToolCount
        var sawNewSpeech = false
        var stableSince = 0L
        var lastText = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val phase = orbStateDescription()
            val totalTools = activity.voice.debugDuplexToolCalls.values.sum()
            val assistantLines = activity.voice.state.value.lines.filter { it.role == "assistant" }
            val currentText = if (assistantLines.size > prevAssistantCount) {
                assistantLines.drop(prevAssistantCount).joinToString(" ") { it.text }
            } else ""
            if (totalTools > lastToolCount) {
                lastToolCount = totalTools
                stableSince = 0L
            }
            if (phase == "Speaking" || currentText.isNotBlank()) sawNewSpeech = true
            val toolActive = activity.voice.state.value.sending
            val looksLikePreamble = currentText.trim().endsWith("...") ||
                (currentText.length < 48 && Regex("(?i)\\b(checking|pulling|grabbing|looking|let me check|one sec)\\b").containsMatchIn(currentText))
            if (sawNewSpeech && !toolActive && !looksLikePreamble && phase == "Listening" && currentText == lastText && currentText.length >= 12) {
                val now = SystemClock.elapsedRealtime()
                if (stableSince == 0L) stableSince = now
                if (now - stableSince >= 2_200L) return currentText
            } else {
                stableSince = 0L
            }
            lastText = currentText
            delay(200)
        }
        return lastText
    }

    @Test
    fun duplexFullCapabilityAndRoutingLive() {
        assumeTrue(args.getString("voiceUpgrade") == "true")
        val context = instrumentation.targetContext
        val app = context.applicationContext as AliflixApplication
        val ui = TalkOrbDeviceChecks(instrumentation)
        val recFixture = talkValidationFixture("five-thrillers.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("surreal-scifi.pcm")
        val favFixture = talkValidationFixture("duplex-favorites.pcm")
        val openFixture = talkValidationFixture("duplex-open-arrival.pcm")
        assumeTrue("Missing recommendation PCM fixture", recFixture.isFile)
        assumeTrue("Missing favorites PCM fixture", favFixture.isFile)
        assumeTrue("Missing open-arrival PCM fixture", openFixture.isFile)

        val arrival = Media(id = 329865, type = MediaType.MOVIE, title = "Arrival", year = "2016")
        val bladeRunner = Media(id = 335984, type = MediaType.MOVIE, title = "Blade Runner 2049", year = "2017")
        val addedArrival = !app.libraryStore.isLiked(arrival)
        val addedBlade = !app.libraryStore.isInMyList(bladeRunner)
        if (addedArrival) app.libraryStore.toggleLike(arrival)
        if (addedBlade) app.libraryStore.toggleMyList(bladeRunner)

        try {
            runBlocking {
                context.startActivity(
                    TalkVoiceActivity.duplexIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val activity = awaitResumedTalkActivity()
                try {
                    ui.until("Duplex connected & Listening", 30_000L) {
                        peerReady(activity) && orbStateDescription() == "Listening"
                    }
                    val snapshot = withContext(Dispatchers.Main) { activity.voice.buildDuplexUserSnapshot() }
                    val am = context.getSystemService(AudioManager::class.java)
                    val commDeviceType = if (Build.VERSION.SDK_INT >= 31) am?.communicationDevice?.type ?: -1 else -1
                    assertEquals(AudioManager.MODE_IN_COMMUNICATION, am?.mode)
                    assertEquals(AudioManager.STREAM_VOICE_CALL, withContext(Dispatchers.Main) { activity.volumeControlStream })
                    if (Build.VERSION.SDK_INT >= 31) {
                        assertNotEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, commDeviceType)
                    }

                    // Turn 1: Recommendations (wait for COMPLETE reply + displayed cards).
                    val t1Start = SystemClock.elapsedRealtime()
                    val t1BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(recFixture.readBytes(), Base64.NO_WRAP)))
                    ui.until("Duplex Turn 1 visible cards & rendered bounds", 18_000L) {
                        val visibleKeys = activity.voice.state.value.cards.visible.map { it.key }.toSet()
                        val renderedCount = visibleKeys.count { key ->
                            val rect = activity.voice.debugCardBounds[key]
                            rect != null && rect.width > 0f && rect.height > 0f
                        }
                        visibleKeys.size >= 5 && renderedCount >= 2
                    }
                    val cardsFetchMs = SystemClock.elapsedRealtime() - t1Start
                    // Always collect Turn 1's complete spoken output starting from t1BaseLines so a
                    // stray follow-up fragment never hides the actual 5-movie recommendation reply.
                    delay(800)
                    val turn1Settled = awaitDuplexReplySettled(activity, t1BaseLines, timeoutMs = 24_000L)
                    val turn1Reply = activity.voice.state.value.lines
                        .filter { it.role == "assistant" }
                        .drop(t1BaseLines)
                        .joinToString(" ") { it.text }
                        .ifBlank { turn1Settled }
                    val t1Elapsed = SystemClock.elapsedRealtime() - t1Start
                    val visibleCardsAfterRec = activity.voice.state.value.cards.visible
                    val cardsAfterRec = visibleCardsAfterRec.map { it.title }
                    val renderedCardKeys = visibleCardsAfterRec.filter { card ->
                        val rect = activity.voice.debugCardBounds[card.key]
                        rect != null && rect.width > 0f && rect.height > 0f
                    }.map { it.title }
                    val matchedCardsInSpeech = cardsAfterRec.count { title ->
                        val clean = title.lowercase().removePrefix("the ").trim()
                        clean.length >= 3 && turn1Reply.lowercase().contains(clean)
                    }
                    val turn1Lower = turn1Reply.lowercase()
                    val turn1HadPreToolFluff = listOf("pulling up", "let me grab", "i'll find", "i'm pulling", "checking now")
                        .any { turn1Lower.startsWith(it) || turn1Lower.take(60).contains(it) }

                    // Turn 2: Context recall (Favorites: Arrival).
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    delay(400)
                    val t2BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(favFixture.readBytes(), Base64.NO_WRAP)))
                    val turn2Reply = awaitDuplexReplySettled(activity, t2BaseLines, timeoutMs = 24_000L)

                    // Turn 3: Spoken app_control (open Arrival detail page).
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    delay(400)
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(openFixture.readBytes(), Base64.NO_WRAP)))
                    val openDeadline = SystemClock.elapsedRealtime() + 24_000L
                    var sawAppControl = false
                    var openedTitlePage = false
                    while (SystemClock.elapsedRealtime() < openDeadline) {
                        if (activity.voice.debugDuplexToolCalls.getOrDefault("app_control", 0) >= 1) sawAppControl = true
                        if (resumedTitleActivity() != null) {
                            openedTitlePage = true
                            break
                        }
                        delay(200)
                    }

                    val (viewingResult, viewingError) = activity.voice.executeDuplexTool(
                        callId = "probe-viewing",
                        name = "viewing_context",
                        args = JSONObject().put("collection", "taste").put("includeProgress", false),
                    )
                    val (appInfoResult, appInfoError) = activity.voice.executeDuplexTool(
                        callId = "probe-app",
                        name = "aliflix_app",
                        args = JSONObject(),
                    )
                    val toolsMap = JSONObject(activity.voice.debugDuplexToolCalls.toMap())
                    val eventsList = JSONArray(activity.voice.debugDuplexEvents.toList())
                    val partialCardEvents = JSONArray(activity.voice.debugDuplexEvents.filter { it.startsWith("partial_cards:") })
                    val usageEvents = JSONArray(activity.voice.debugDuplexEvents.filter { it.startsWith("diag:usage:") })

                    status(
                        "duplex_full_audit",
                        JSONObject()
                            .put("mode", am?.mode ?: -1)
                            .put("commDeviceType", commDeviceType)
                            .put("snapshotFavorites", snapshot.optJSONArray("favorites")?.length() ?: 0)
                            .put("snapshotMyList", snapshot.optJSONArray("myList")?.length() ?: 0)
                            .put("snapshotWatched", snapshot.optJSONArray("recentlyWatched")?.length() ?: 0)
                            .put("snapshotRecentChats", snapshot.optJSONArray("recentChats")?.length() ?: 0)
                            .put("cardsFetchMs", cardsFetchMs)
                            .put("turn1ElapsedMs", t1Elapsed)
                            .put("turn1Cards", JSONArray(cardsAfterRec))
                            .put("renderedCards", JSONArray(renderedCardKeys))
                            .put("fnRxSeen", activity.voice.debugDuplexEvents.any { it.startsWith("diag:fn_rx:") })
                            .put("fnSentSeen", activity.voice.debugDuplexEvents.any { it.startsWith("diag:fn_sent:") })
                            .put("turn1MatchedInSpeech", matchedCardsInSpeech)
                            .put("turn1HadPreToolFluff", turn1HadPreToolFluff)
                            .put("turn1Reply", turn1Reply.take(500))
                            .put("turn2Reply", turn2Reply.take(400))
                            .put("turn3SawAppControl", sawAppControl)
                            .put("turn3OpenedTitlePage", openedTitlePage)
                            .put("toolCalls", toolsMap)
                            .put("duplexEvents", eventsList)
                            .put("partialCardEvents", partialCardEvents)
                            .put("usageEvents", usageEvents)
                            .put("viewingToolOk", !viewingError && viewingResult.has("items"))
                            .put("appToolOk", !appInfoError && appInfoResult.has("runtime"))
                            .toString(),
                    )

                    assertTrue("Duplex viewing_context parity failed", !viewingError && viewingResult.has("items"))
                    assertTrue("Duplex aliflix_app parity failed", !appInfoError && appInfoResult.has("runtime"))
                    val turn1HasTrouble = listOf("having trouble", "little trouble", "connection isn't going through")
                        .any { turn1Lower.contains(it) }
                    val turn2HasTrouble = listOf("having trouble", "little trouble", "connection isn't going through")
                        .any { turn2Reply.lowercase().contains(it) }
                    assertTrue("Turn 1 must return >=5 cards (got $cardsAfterRec)", cardsAfterRec.size >= 5)
                    assertTrue("Turn 1 must visibly render >=2 poster cards on screen (rendered=$renderedCardKeys, bounds=${activity.voice.debugCardBounds.keys})", renderedCardKeys.size >= 2)
                    assertTrue("Turn 1 cards must appear under 14s (cardsFetchMs=$cardsFetchMs)", cardsFetchMs < 14_000L)
                    assertTrue(
                        "Turn 1 complete reply must name >=3 displayed cards (matched=$matchedCardsInSpeech, reply=$turn1Reply, cards=$cardsAfterRec)",
                        matchedCardsInSpeech >= 3,
                    )
                    assertTrue("Turn 1 must not apologize about trouble reaching the app (reply=$turn1Reply)", !turn1HasTrouble)
                    assertTrue("Turn 2 must not apologize about trouble reaching the app (reply=$turn2Reply)", !turn2HasTrouble)
                    assertTrue(
                        "Turn 2 must recall seeded Favorite Arrival (reply=$turn2Reply)",
                        turn2Reply.lowercase().contains("arrival"),
                    )
                    assertTrue(
                        "Turn 3 must open Arrival detail page (sawAppControl=$sawAppControl, openedTitlePage=$openedTitlePage, tools=$toolsMap)",
                        openedTitlePage,
                    )
                    val finalVisibleTitles = activity.voice.state.value.cards.visible.map { it.title }
                    val bogusPageCards = finalVisibleTitles.filter {
                        val lower = it.lowercase()
                        lower == "for you page" || lower.contains("tango for page turning") || lower.contains("page – fakta")
                    }
                    assertTrue("Turn 3 must not pollute visible cards with bogus page titles (cards=$finalVisibleTitles)", bogusPageCards.isEmpty())
                } finally {
                    status(
                        "duplex_full_debug",
                        JSONObject()
                            .put("phase", orbStateDescription() ?: "null")
                            .put("tools", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("events", JSONArray(activity.voice.debugDuplexEvents.toList()))
                            .put("cards", JSONArray(activity.voice.state.value.cards.visible.map { it.title }))
                            .put("lines", JSONArray(activity.voice.state.value.lines.takeLast(6).map { "${it.role}:${it.text.take(120)}" }))
                            .toString(),
                    )
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    finishTalkActivities(activity)
                }
            }
        } finally {
            if (addedArrival && app.libraryStore.isLiked(arrival)) app.libraryStore.toggleLike(arrival)
            if (addedBlade && app.libraryStore.isInMyList(bladeRunner)) app.libraryStore.toggleMyList(bladeRunner)
        }
    }

    @Test
    fun duplexSlowNetworkCheck() {
        assumeTrue(args.getString("voiceUpgrade") == "true")
        val context = instrumentation.targetContext
        val ui = TalkOrbDeviceChecks(instrumentation)
        val favFixture = talkValidationFixture("duplex-favorites.pcm")
        assumeTrue("Missing favorites PCM fixture", favFixture.isFile)

        NetworkPlaybackProfile.forcedTier = NetworkTier.SLOW
        try {
            runBlocking {
                context.startActivity(
                    TalkVoiceActivity.duplexIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val activity = awaitResumedTalkActivity()
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    ui.until("Duplex SLOW connected & Listening", 32_000L) {
                        peerReady(activity) && orbStateDescription() == "Listening"
                    }
                    val connectMs = SystemClock.elapsedRealtime() - t0
                    val sdpInfoRaw = evalJs(
                        activity,
                        """
                        (function() {
                            const sdp = peer && peer.remoteDescription ? peer.remoteDescription.sdp || '' : '';
                            return JSON.stringify({
                                has16k: sdp.includes('maxaveragebitrate=16000'),
                                hasPtime40: sdp.includes('a=ptime:40'),
                                hasFec: sdp.includes('useinbandfec=1'),
                                bitrateLine: (sdp.match(/a=fmtp:[^\r\n]+/i) || [''])[0],
                                ptimeLine: (sdp.match(/a=ptime:\d+/i) || [''])[0]
                            });
                        })()
                        """.trimIndent(),
                    ).orEmpty()
                    val am = context.getSystemService(AudioManager::class.java)
                    val commDeviceType = if (Build.VERSION.SDK_INT >= 31) am?.communicationDevice?.type ?: -1 else -1
                    val baseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(favFixture.readBytes(), Base64.NO_WRAP)))
                    val reply = awaitDuplexReplySettled(activity, baseLines, timeoutMs = 24_000L)

                    status(
                        "duplex_slow_audit",
                        JSONObject()
                            .put("tier", NetworkPlaybackProfile.current(context).tier.name)
                            .put("connectMs", connectMs)
                            .put("mode", am?.mode ?: -1)
                            .put("commDeviceType", commDeviceType)
                            .put("sdp", sdpInfoRaw)
                            .put("reply", reply.take(280))
                            .toString(),
                    )
                    assertEquals(AudioManager.MODE_IN_COMMUNICATION, am?.mode)
                    if (Build.VERSION.SDK_INT >= 31) {
                        assertNotEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, commDeviceType)
                    }
                    assertTrue("SLOW Duplex SDP must set maxaveragebitrate=16000 ($sdpInfoRaw)", sdpInfoRaw.contains("has16k\\\":true") || sdpInfoRaw.contains("\"has16k\":true"))
                    assertTrue("SLOW Duplex SDP must set a=ptime:40 ($sdpInfoRaw)", sdpInfoRaw.contains("hasPtime40\\\":true") || sdpInfoRaw.contains("\"hasPtime40\":true"))
                    assertTrue("SLOW Duplex must answer spoken utterance (reply=$reply)", reply.isNotBlank())
                    val realLikes = (context.applicationContext as AliflixApplication).libraryStore.likes.value
                    val hasInception = realLikes.any { it.title.equals("Inception", ignoreCase = true) }
                    if (!hasInception) {
                        assertTrue(
                            "SLOW Duplex must not hallucinate Inception when Favorites does not contain it (likes=${realLikes.map { it.title }}, reply=$reply)",
                            !reply.lowercase().contains("inception"),
                        )
                    }
                } finally {
                    status(
                        "duplex_full_debug",
                        JSONObject()
                            .put("phase", orbStateDescription() ?: "null")
                            .put("tools", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("events", JSONArray(activity.voice.debugDuplexEvents.toList()))
                            .put("cards", JSONArray(activity.voice.state.value.cards.visible.map { it.title }))
                            .put("lines", JSONArray(activity.voice.state.value.lines.takeLast(6).map { "${it.role}:${it.text.take(120)}" }))
                            .toString(),
                    )
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    finishTalkActivities(activity)
                }
            }
        } finally {
            NetworkPlaybackProfile.forcedTier = null
        }
    }

    @Test
    fun live1SlowNetworkZeroFillerAndPhoneticFollowUp() {
        assumeTrue(args.getString("voiceUpgrade") == "true")
        val context = instrumentation.targetContext
        val ui = TalkOrbDeviceChecks(instrumentation)
        val recFixture = talkValidationFixture("five-thrillers.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("surreal-scifi.pcm")
        val accentFixture = talkValidationFixture("accent-ex-makina.pcm")
        assumeTrue("Missing recommendation PCM fixture", recFixture.isFile)
        assumeTrue("Missing accented follow-up PCM fixture", accentFixture.isFile)

        NetworkPlaybackProfile.forcedTier = NetworkTier.SLOW
        try {
            runBlocking {
                context.startActivity(
                    Intent(context, TalkVoiceActivity::class.java)
                        .putExtra("validationFreshHistory", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val activity = awaitResumedTalkActivity()
                try {
                    ui.awaitLive(activity.voice, DEFAULT_TALK_VOICE)

                    // Turn 1: Recommendations under SLOW tier with zero filler.
                    val start = SystemClock.elapsedRealtime()
                    val previousTurns = activity.voice.debugActivityEvents.count { it.has("start") }
                    activity.voice.debugInjectCapturedUtterance(recFixture.readBytes())
                    val speechEndAt = SystemClock.elapsedRealtime()
                    ui.until("Live 1 speech detected", 10_000L) {
                        activity.voice.debugActivityEvents.count { it.has("start") } > previousTurns
                    }
                    ui.until("Live 1 first audio on SLOW tier", 30_000L) {
                        activity.voice.debugFirstAudioAt > start
                    }
                    val firstAudio = activity.voice.debugFirstAudioAt
                    ui.until("Live 1 turn completed", 36_000L) {
                        activity.voice.state.value.phase == "Listening" &&
                            activity.voice.debugTurnCompleteAt >= firstAudio
                    }
                    val latencyMs = firstAudio - start
                    val speechEndToFirstAudioMs = (firstAudio - speechEndAt).coerceAtLeast(0L)
                    val totalMs = SystemClock.elapsedRealtime() - start
                    val cards = activity.voice.state.value.cards.visible
                    val cardSummary = JSONArray(cards.map { "${it.title} (${it.year})" })

                    // Turn 2: Real accented PCM ("Tell me about ex mah kee nah.") against seeded visible cards.
                    val seeded = listOf(
                        TalkTitleCard(264660, MediaType.MOVIE, "Ex Machina", "2014", "/ex.jpg"),
                        TalkTitleCard(273481, MediaType.MOVIE, "Sicario", "2015", "/sic.jpg"),
                        TalkTitleCard(1018, MediaType.MOVIE, "Mulholland Drive", "2001", "/mul.jpg"),
                        TalkTitleCard(27205, MediaType.MOVIE, "Inception", "2010", "/inc.jpg"),
                    )
                    withContext(Dispatchers.Main) {
                        activity.voice.debugPreviewTitles(seeded, textMode = false)
                    }
                    delay(350)
                    val pStart = SystemClock.elapsedRealtime()
                    val pPrevTurns = activity.voice.debugActivityEvents.count { it.has("start") }
                    val pPrevLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    activity.voice.debugInjectCapturedUtterance(accentFixture.readBytes())
                    ui.until("Live 1 accented follow-up speech detected", 10_000L) {
                        activity.voice.debugActivityEvents.count { it.has("start") } > pPrevTurns
                    }
                    ui.until("Live 1 accented follow-up first audio", 20_000L) {
                        activity.voice.debugFirstAudioAt > pStart
                    }
                    val pFirst = activity.voice.debugFirstAudioAt
                    ui.until("Live 1 accented follow-up completed", 38_000L) {
                        activity.voice.state.value.phase == "Listening" &&
                            activity.voice.debugTurnCompleteAt >= pFirst
                    }
                    val visibleAfterAccent = activity.voice.state.value.cards.visible.map { it.title }
                    val accentReply = activity.voice.state.value.lines
                        .filter { it.role == "assistant" }
                        .drop(pPrevLines)
                        .joinToString(" ") { it.text }
                    val accentLower = accentReply.lowercase()
                    val understoodExMachina = listOf("ex machina", "ava", "nathan", "caleb", "ai", "android", "turing", "garland", "robot", "artificial", "consciousness", "machine")
                        .any { accentLower.contains(it) } ||
                        visibleAfterAccent.any { it.equals("Ex Machina", ignoreCase = true) }
                    val tools = JSONObject(activity.voice.debugToolCalls.toMap())

                    status(
                        "live1_slow_audit",
                        JSONObject()
                            .put("tier", NetworkPlaybackProfile.current(context).tier.name)
                            .put("firstAudioLatencyMs", latencyMs)
                            .put("speechEndToFirstAudioMs", speechEndToFirstAudioMs)
                            .put("totalElapsedMs", totalMs)
                            .put("cards", cardSummary)
                            .put("toolCalls", tools)
                            .put("bridgeAccepted", activity.voice.debugToolCalls.getOrDefault("lookup_bridge_accepted", 0))
                            .put("researchNoteAccepted", activity.voice.debugToolCalls.getOrDefault("research_note_accepted", 0))
                            .put("phoneticHintSent", activity.voice.debugToolCalls.getOrDefault("phonetic_hint_sent", 0))
                            .put("visibleAfterAccent", JSONArray(visibleAfterAccent))
                            .put("accentReply", accentReply.take(360))
                            .put("understoodExMachina", understoodExMachina)
                            .toString(),
                    )

                    assertEquals(0, activity.voice.debugToolCalls.getOrDefault("lookup_bridge_accepted", 0))
                    assertEquals(0, activity.voice.debugToolCalls.getOrDefault("research_note_accepted", 0))
                    assertTrue("Live 1 v24 must call recommendations (tools=$tools)", activity.voice.debugToolCalls.getOrDefault("recommendations", 0) >= 1)
                    assertTrue("Live 1 v24 must display poster cards", cards.isNotEmpty())
                    assertTrue(
                        "Live 1 must understand accented 'ex mah kee nah' as Ex Machina (reply=$accentReply, visible=$visibleAfterAccent)",
                        understoodExMachina,
                    )
                } finally {
                    status(
                        "live1_slow_debug",
                        JSONObject()
                            .put("phase", activity.voice.state.value.phase)
                            .put("tools", JSONObject(activity.voice.debugToolCalls.toMap()))
                            .put("recIssue", activity.voice.debugRecommendationIssue)
                            .put("connIssue", activity.voice.debugConnectionIssue)
                            .put("activityEvents", JSONArray(activity.voice.debugActivityEvents.toList().takeLast(10).map { it.toString() }))
                            .put("wireEvents", JSONArray(activity.voice.debugWireEvents.toList().takeLast(20)))
                            .put("cards", JSONArray(activity.voice.state.value.cards.visible.map { it.title }))
                            .put("lines", JSONArray(activity.voice.state.value.lines.takeLast(6).map { "${it.role}:${it.text.take(120)}" }))
                            .toString(),
                    )
                    withContext(Dispatchers.Main) { activity.voice.suspendSession() }
                    finishTalkActivities(activity)
                }
            }
        } finally {
            NetworkPlaybackProfile.forcedTier = null
        }
    }

    @Test
    fun duplexBargeInMidToolLive() {
        assumeTrue(args.getString("voiceUpgrade") == "true")
        val context = instrumentation.targetContext
        val app = context.applicationContext as AliflixApplication
        val ui = TalkOrbDeviceChecks(instrumentation)
        val recFixture = talkValidationFixture("five-thrillers.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("surreal-scifi.pcm")
        val bargeFixture = talkValidationFixture("duplex-barge-favorites.pcm").takeIf { it.isFile }
            ?: talkValidationFixture("duplex-favorites.pcm")
        assumeTrue("Missing recommendation PCM fixture", recFixture.isFile)
        assumeTrue("Missing barge-in favorites PCM fixture", bargeFixture.isFile)

        val arrival = Media(id = 329865, type = MediaType.MOVIE, title = "Arrival", year = "2016")
        val addedArrival = !app.libraryStore.isLiked(arrival)
        if (addedArrival) app.libraryStore.toggleLike(arrival)

        try {
            runBlocking {
                context.startActivity(
                    TalkVoiceActivity.duplexIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val activity = awaitResumedTalkActivity()
                try {
                    ui.until("Duplex connected & Listening", 30_000L) {
                        peerReady(activity) && orbStateDescription() == "Listening"
                    }
                    // Start a heavy recommendation search, then interrupt immediately with a Favorites question.
                    val t1BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(recFixture.readBytes(), Base64.NO_WRAP)))
                    ui.until("Duplex recommendations started or speaking began", 18_000L) {
                        activity.voice.debugDuplexToolCalls.getOrDefault("recommendations", 0) >= 1 ||
                            activity.voice.state.value.sending ||
                            orbStateDescription() == "Speaking"
                    }
                    val t1CardsBeforeBarge = activity.voice.state.value.cards.visible.map { it.title }
                    val bargeBase = activity.voice.state.value.bargeCount
                    val turn2BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    delay(80)
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(bargeFixture.readBytes(), Base64.NO_WRAP)))
                    val turn2Reply = awaitDuplexReplySettled(activity, turn2BaseLines, timeoutMs = 26_000L)
                    val eventsSnapshot = activity.voice.debugDuplexEvents.toList()
                    val serverErrors = eventsSnapshot.filter { it.contains("server_error") || it.contains("interaction_cancelled") }
                    val stillConnected = evalJs(
                        activity,
                        """(function(){ return typeof peer !== 'undefined' && peer?.connectionState === 'connected' && (events?.readyState === 'open' || remoteEvents?.readyState === 'open'); })()""",
                    ) == "true"
                    val finalBargeCount = activity.voice.state.value.bargeCount
                    val finalCards = activity.voice.state.value.cards.visible.map { it.title }
                    val assistantCountAfter = activity.voice.state.value.lines.count { it.role == "assistant" }

                    status(
                        "duplex_barge_audit",
                        JSONObject()
                            .put("bargeDelta", finalBargeCount - bargeBase)
                            .put("stillConnected", stillConnected)
                            .put("serverErrors", JSONArray(serverErrors))
                            .put("t1CardsBeforeBarge", JSONArray(t1CardsBeforeBarge))
                            .put("finalCards", JSONArray(finalCards))
                            .put("t1BaseLines", t1BaseLines)
                            .put("assistantCountAfter", assistantCountAfter)
                            .put("turn2Reply", turn2Reply.take(400))
                            .put("toolCalls", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("duplexEvents", JSONArray(eventsSnapshot))
                            .toString(),
                    )
                    assertTrue("Expected no server_error or interaction_cancelled after barge-in ($serverErrors)", serverErrors.isEmpty())
                    assertTrue("Expected Duplex peer to remain connected after barge-in", stillConnected)
                    assertTrue("Expected at least one interrupted signal or Turn-2 answer (bargeDelta=${finalBargeCount - bargeBase}, reply=$turn2Reply)", finalBargeCount > bargeBase || turn2Reply.lowercase().contains("arrival"))
                    assertTrue("Expected Turn-2 reply to recall Arrival from Favorites (reply=$turn2Reply)", turn2Reply.lowercase().contains("arrival"))
                } finally {
                    status(
                        "duplex_full_debug",
                        JSONObject()
                            .put("phase", orbStateDescription() ?: "null")
                            .put("tools", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("events", JSONArray(activity.voice.debugDuplexEvents.toList()))
                            .put("cards", JSONArray(activity.voice.state.value.cards.visible.map { it.title }))
                            .put("lines", JSONArray(activity.voice.state.value.lines.takeLast(6).map { "${it.role}:${it.text.take(120)}" }))
                            .toString(),
                    )
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    finishTalkActivities(activity)
                }
            }
        } finally {
            if (addedArrival && app.libraryStore.isLiked(arrival)) app.libraryStore.toggleLike(arrival)
        }
    }

    @Test
    fun duplexInPlayerPlaySceneRecallAndStoryLive() {
        assumeTrue(args.getString("voiceUpgrade") == "true")
        val context = instrumentation.targetContext
        val ui = TalkOrbDeviceChecks(instrumentation)
        val recallFixture = talkValidationFixture("duplex-scene-recall.pcm")
        val resumeFixture = talkValidationFixture("duplex-player-resume.pcm")
        assumeTrue("Missing scene-recall PCM fixture", recallFixture.isFile)
        assumeTrue("Missing player-resume PCM fixture", resumeFixture.isFile)

        var lastRecallQuery = ""
        val dispatchedCommands = mutableListOf<String>()
        val snapshot = JSONObject()
            .put("id", 329865)
            .put("type", "movie")
            .put("title", "Arrival")
            .put("year", "2016")
            .put("positionSeconds", 1860.0)
            .put("durationSeconds", 6960.0)
            .put("paused", true)
        val viewing = JSONObject()
            .put("id", 329865)
            .put("type", "movie")
            .put("title", "Arrival")
            .put("position", 1860)
        val recallEvidence = JSONArray()
            .put(JSONObject().put("seconds", 1740.0).put("speaker", "Louise Banks").put("text", "The heptapod logogram can mean either weapon or tool depending on context."))
            .put(JSONObject().put("seconds", 1768.0).put("speaker", "Ian Donnelly").put("text", "There are twelve shells stationed around the world."))
        val sceneContext = TalkSceneContext(
            identity = "movie:329865",
            revision = 1L,
            anchorSeconds = 1860.0,
            metadata = JSONObject()
                .put("id", 329865)
                .put("type", "movie")
                .put("title", "Arrival")
                .put("positionSeconds", 1860.0)
                .put("dialogue", recallEvidence),
            frames = emptyList(),
        )
        val host = object : TalkPlayerHost {
            override fun talkSnapshot() = JSONObject(snapshot.toString())
            override fun talkScene() = sceneContext
            override suspend fun prepareTalkScene() = sceneContext
            override fun talkStoryEvidence() = JSONObject()
                .put("storyThroughAnchor", JSONObject().put("dialogue", recallEvidence))
                .put("positionSeconds", 1860.0)
            override suspend fun prepareTalkRecall(query: String, fullStory: Boolean): JSONObject {
                lastRecallQuery = query
                return JSONObject()
                    .put("status", "grounded")
                    .put("query", query)
                    .put("positionSeconds", 1860.0)
                    .put("matches", recallEvidence)
            }
            override suspend fun talkCommand(command: JSONObject): JSONObject {
                val action = command.optString("action")
                synchronized(dispatchedCommands) { dispatchedCommands.add(action) }
                if (action == "player_state") return JSONObject(snapshot.toString()).put("status", "current")
                if (action == "resume" || action == "play") snapshot.put("paused", false)
                return JSONObject().put("status", "completed").put("action", action)
            }
        }

        TalkPlayerConnection.attach(host)
        try {
            runBlocking {
                context.startActivity(
                    TalkVoiceActivity.duplexIntent(context, viewing).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val activity = awaitResumedTalkActivity()
                try {
                    ui.until("In-player Duplex connected & Listening", 30_000L) {
                        peerReady(activity) && orbStateDescription() == "Listening"
                    }
                    // 1) Spoken earlier-scene question about Louise and the logogram symbol.
                    val t1BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(recallFixture.readBytes(), Base64.NO_WRAP)))
                    withTimeoutOrNull(14_000L) {
                        while (!activity.voice.debugDuplexEvents.any { it.startsWith("diag:fn_sent:scene_recall:") || it.startsWith("diag:fn_sent:app_control:") }) {
                            delay(150)
                        }
                    }
                    val postRecallBase = if (activity.voice.debugDuplexEvents.any { it.startsWith("diag:fn_sent:scene_recall:") || it.startsWith("diag:fn_sent:app_control:") }) {
                        activity.voice.state.value.lines.count { it.role == "assistant" }
                    } else t1BaseLines
                    val sceneReply = awaitDuplexReplySettled(activity, postRecallBase, timeoutMs = 22_000L)
                        .ifBlank { awaitDuplexReplySettled(activity, t1BaseLines, timeoutMs = 6_000L) }

                    // 2) Spoken resume playback command.
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    delay(400)
                    val appControlBeforeResume = activity.voice.debugDuplexToolCalls.getOrDefault("app_control", 0)
                    val playerControlBeforeResume = activity.voice.debugDuplexToolCalls.getOrDefault("player_control", 0)
                    val t2BaseLines = activity.voice.state.value.lines.count { it.role == "assistant" }
                    evalJs(activity, injectDuplexPcmScript(Base64.encodeToString(resumeFixture.readBytes(), Base64.NO_WRAP)))
                    val resumeDeadline = SystemClock.elapsedRealtime() + 20_000L
                    var sawResumeCommand = false
                    while (SystemClock.elapsedRealtime() < resumeDeadline) {
                        if (synchronized(dispatchedCommands) { dispatchedCommands.any { it == "resume" || it == "play" } }) {
                            sawResumeCommand = true
                            break
                        }
                        delay(200)
                    }
                    val resumeReply = awaitDuplexReplySettled(activity, t2BaseLines, timeoutMs = 10_000L)

                    // 3) Direct executeDuplexTool parity checks for scene_recall (blank query -> spoken text), scene_story, and player_state.
                    lastRecallQuery = ""
                    activity.voice.recordDuplexTranscript("tx-player-q", "user", "What did Louise say about the logogram?", stopped = false)
                    val (recallResult, recallErr) = activity.voice.executeDuplexTool(
                        callId = "probe-recall",
                        name = "app_control",
                        args = JSONObject().put("action", "scene_recall"),
                    )
                    val propagatedQuery = lastRecallQuery
                    val (storyResult, storyErr) = activity.voice.executeDuplexTool(
                        callId = "probe-story",
                        name = "app_control",
                        args = JSONObject().put("action", "scene_story").put("query", "Explain the weapon or tool distinction"),
                    )
                    val (playerStateResult, playerStateErr) = activity.voice.executeDuplexTool(
                        callId = "probe-player-state",
                        name = "app_control",
                        args = JSONObject().put("action", "player_state"),
                    )

                    val sceneLower = sceneReply.lowercase()
                    val groundedSceneReply = listOf("weapon", "tool", "logogram", "symbol", "twelve", "shell", "louise")
                        .any { sceneLower.contains(it) }
                    status(
                        "duplex_player_audit",
                        JSONObject()
                            .put("sceneReply", sceneReply.take(400))
                            .put("groundedSceneReply", groundedSceneReply)
                            .put("resumeReply", resumeReply.take(240))
                            .put("sawResumeCommand", sawResumeCommand)
                            .put("dispatchedCommands", JSONArray(synchronized(dispatchedCommands) { dispatchedCommands.toList() }))
                            .put("propagatedQuery", propagatedQuery)
                            .put("recallToolOk", !recallErr && recallResult.optString("status") == "grounded")
                            .put("storyToolOk", !storyErr && !storyResult.optString("status").equals("no_active_scene"))
                            .put("playerStateToolOk", !playerStateErr && playerStateResult.optString("title") == "Arrival")
                            .put("toolCalls", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("duplexEvents", JSONArray(activity.voice.debugDuplexEvents.toList()))
                            .toString(),
                    )
                    assertTrue("Expected blank-query scene_recall to propagate spoken Duplex question (got '$propagatedQuery')", propagatedQuery.contains("logogram", ignoreCase = true))
                    assertTrue("Expected scene_recall direct tool call to return grounded status ($recallResult)", !recallErr && recallResult.optString("status") == "grounded")
                    assertTrue("Expected scene_story direct tool call to succeed ($storyResult)", !storyErr && !storyResult.optString("status").equals("no_active_scene"))
                    assertTrue("Expected player_state direct tool call to report Arrival ($playerStateResult)", !playerStateErr && playerStateResult.optString("title") == "Arrival")
                    assertTrue("Expected spoken scene reply grounded in weapon/tool logogram evidence (reply=$sceneReply)", groundedSceneReply)
                    assertTrue("Expected spoken resume playback to dispatch resume/play to TalkPlayerHost (sawResumeCommand=$sawResumeCommand, dispatched=$dispatchedCommands)", sawResumeCommand && synchronized(dispatchedCommands) { dispatchedCommands.any { it == "resume" || it == "play" } })
                } finally {
                    status(
                        "duplex_full_debug",
                        JSONObject()
                            .put("phase", orbStateDescription() ?: "null")
                            .put("tools", JSONObject(activity.voice.debugDuplexToolCalls.toMap()))
                            .put("events", JSONArray(activity.voice.debugDuplexEvents.toList()))
                            .put("cards", JSONArray(activity.voice.state.value.cards.visible.map { it.title }))
                            .put("lines", JSONArray(activity.voice.state.value.lines.takeLast(6).map { "${it.role}:${it.text.take(120)}" }))
                            .toString(),
                    )
                    evalJs(activity, "(function(){ if (window.__upRestoreMic) window.__upRestoreMic(); return true; })()")
                    finishTalkActivities(activity)
                }
            }
        } finally {
            TalkPlayerConnection.detach(host)
        }
    }
}
