package com.aliflix.app.player

import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.isJapaneseAnime
import com.aliflix.app.model.hasSourceEditions

import com.aliflix.app.data.hasInternetConnection
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.*
import androidx.compose.ui.Modifier
import android.widget.FrameLayout
import androidx.compose.runtime.*
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.updateTransition
import androidx.activity.addCallback
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.*
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.*
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.Episode
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.toMedia
import com.aliflix.app.ui.theme.AliflixMobileTheme
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Disposable UI and preparation; the service retains decoding, the TV surface and media session. */
@androidx.annotation.OptIn(UnstableApi::class)
class NativePlayerActivity : FragmentActivity(), com.aliflix.app.talk.TalkPlayerHost {
    internal var talkVisible by mutableStateOf(false)
        private set
    private var duplexTalk by mutableStateOf(false)
    internal val talkVoice by lazy { com.aliflix.app.talk.TalkVoiceSession(this, lifecycleScope,
        restoreHistory = !(com.aliflix.app.BuildConfig.DEBUG && intent.getBooleanExtra("validationFreshHistory",false))).also { voice ->
        talkCreated = true
        intent.getStringExtra("talkTaskId")?.let { id -> com.aliflix.app.talk.TalkTaskWork.get(this).conversation(id)?.let(voice::restoreHandoff) }
    } }
    internal fun talkHandoff()=if(talkCreated)talkVoice.handoff()else null
    private var talkCreated = false
    private var talkConnectJob: Job? = null
    private var talkConnectTextMode: Boolean? = null
    private var talkSceneJob: Job? = null
    private var talkPreparationJob: Job? = null
    private var releaseInspectionJob: Job? = null
    private var inspectedReleaseRequestId: String? = null
    private var lastTrackReleaseSignature: String? = null
    private var talkVideoBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    private var talkCaptionBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    internal val talkTouches = com.aliflix.app.ui.discover.DiscoverTouchTracker()
    private val sceneMemory by lazy { PlayerSceneMemory({ if (::video.isInitialized) video else null }, ::talkSceneSnapshot) }
    private var sceneCaptureJob: Job? = null
    override fun talkScene() = sceneMemory.current()
    override fun talkAttentionFrame() = sceneMemory.attentionFrame()
    override fun talkRecall(query: String) = sceneMemory.recall(query)
    private val talkTranscript = PlayerTalkTranscript()
    private val talkVideo by lazy { PlayerTalkVideo(this) }
    override suspend fun prepareTalkRecall(query: String, fullStory: Boolean): JSONObject? {
        val current = selection ?: return talkRecall(query)
        val requestId = NativePlaybackService.activeRequestId ?: return talkRecall(query)
        if(com.aliflix.app.BuildConfig.DEBUG)android.util.Log.d("TalkEdition", "prepare duration=${controller?.duration} selectedEnd=${NativePlaybackService.episodeCaptionCues().maxOfOrNull { it.endSeconds }}")
        if (talkShouldCompareCaptionEdition(NativePlaybackService.episodeCaptionCues(), controller?.duration ?: 0L,
                current.media.type == com.aliflix.app.model.MediaType.MOVIE)) {
            val language = canonicalSubtitleLanguageCode(NativePlaybackService.selectedAudioLanguage().orEmpty())
                .takeIf { code -> com.aliflix.app.model.SubtitleLanguage.entries.any { it.code == code } } ?: "en"
            talkTranscript.prepare(requestId, current, language,
                ui.subtitleTracks + NativePlaybackService.activeRequest?.sourceCaptionTracks().orEmpty(),
                controller?.duration ?: 0L,
                { !isDestroyed && selection?.key == current.key && NativePlaybackService.activeRequestId == requestId },
                latestDurationMs={controller?.duration ?: 0L})
                ?.let(sceneMemory::transcript)
        }
        val packet = sceneMemory.recall(query, fullStory) ?: return null
        val needsCurrentVideo = com.aliflix.app.talk.talkNeedsCurrentSceneObservation(query) &&
            packet.optString("mode") !in setOf("previous","timestamp") &&
            com.aliflix.app.talk.sceneNeedsVideoBackfill(sceneMemory.temporalFrames(), packet.optDouble("anchorSeconds"))
        val decodeBudget=if(com.aliflix.app.talk.talkCurrentIdentityQuestion(query))3500L else 12000L
        val decodeStarted=android.os.SystemClock.elapsedRealtime()
        // Opening Talk already decodes this same pause. Consume its progressive
        // frames rather than queueing a second full decode behind its slowest shot.
        val recordedEvidence = com.aliflix.app.talk.talkRecordedEvidenceQuestion(query)
        if(!recordedEvidence && needsCurrentVideo&&talkVideo.extractingAt(requestId,packet.optDouble("anchorSeconds"))) {
            val anchor=packet.optDouble("anchorSeconds")
            withTimeoutOrNull(decodeBudget) {
                while(talkVideo.extractingAt(requestId,anchor)&&com.aliflix.app.talk.sceneNeedsVideoBackfill(sceneMemory.temporalFrames(),anchor))delay(25)
            }
            if(!com.aliflix.app.talk.sceneNeedsVideoBackfill(sceneMemory.temporalFrames(),anchor))return sceneMemory.recall(query,fullStory)
            if(android.os.SystemClock.elapsedRealtime()-decodeStarted>=decodeBudget)return sceneMemory.recall(query,fullStory)
        }
        val exchanges = packet.optJSONArray("matchingExchanges")
        val recordingCues = packet.optJSONArray("earlierRecordingCues") ?: JSONArray()
        val earlyMatches = buildList {
            for (i in 0 until recordingCues.length()) {
                recordingCues.optJSONArray(i)?.optDouble(0)?.takeIf(Double::isFinite)?.let(::add)
            }
            if (exchanges != null) {
                val anchor = packet.optDouble("anchorSeconds")
                for (i in 0 until minOf(exchanges.length(), if (recordedEvidence) 3 else 2)) {
                    val at = exchanges.optJSONObject(i)?.optDouble("matchAt", Double.NaN) ?: Double.NaN
                    if (at.isFinite() && at in 0.0..(anchor - 48.0).coerceAtLeast(0.0)) add(at)
                }
            }
        }
        val actionOrRecallMatch = packet.optString("mode") == "search" &&
            !com.aliflix.app.talk.talkCurrentIdentityQuestion(query) &&
            com.aliflix.app.talk.talkNeedsCurrentSceneObservation(query) &&
            (earlyMatches.isNotEmpty() || Regex("(?i)earlier|previous|before|beginning|first|zuvor|vorher|سابق|قبل").containsMatchIn(query))
        val evidenceFrames = if (recordedEvidence) com.aliflix.app.talk.earlierTalkEvidenceFramePositions(
            earlyMatches, packet.optDouble("anchorSeconds")) else emptyList()
        if (query != "current scene" && (packet.optString("mode") in setOf("previous", "timestamp") || needsCurrentVideo || actionOrRecallMatch || evidenceFrames.isNotEmpty())) {
            val anchor = packet.optDouble("anchorSeconds")
            val windows = packet.optJSONArray("scenes") ?: JSONArray()
            val target = packet.optDouble("targetSeconds", Double.NaN)
            // A question can be both a name search and a current physical action.
            // Decode its temporal window first; older search hits must not consume
            // the eight-frame budget and leave only a paused still.
            val positions = if (evidenceFrames.isNotEmpty()) evidenceFrames
            else if(needsCurrentVideo)
                (listOf(1.5, 4.0, 8.0, 16.0, 32.0).map{(anchor-it).coerceAtLeast(0.0)} + earlyMatches).distinct()
            else if (packet.optString("mode") == "timestamp" && target.isFinite())
                listOf(target - 8.0, target - 3.0, target, target + 3.0).filter { it in 0.0..anchor }
            else if (packet.optString("mode") == "previous") buildList {
                for (index in 0 until windows.length()) {
                    val window = windows.getJSONObject(index)
                    val start = window.getDouble("startSeconds"); val end = window.getDouble("endSeconds")
                    add((start + end) / 2)
                }
            } else if(packet.optString("mode")=="search") buildList {
                addAll(earlyMatches)
                for(index in 0 until minOf(windows.length(),2)) {
                    val window=windows.getJSONObject(index)
                    val start=window.getDouble("startSeconds");val end=window.getDouble("endSeconds")
                    add(start);add((start+end)/2);add(end)
                }
                add((anchor-8).coerceAtLeast(0.0));add(anchor)
            } else listOf(32.0, 16.0, 8.0, 6.0, 4.0, 2.0, 1.0).map { (anchor - it).coerceAtLeast(0.0) }
            NativePlaybackService.activeRequest?.let { request ->
                val decoded = try { withTimeoutOrNull((decodeBudget-(android.os.SystemClock.elapsedRealtime()-decodeStarted)).coerceAtLeast(1L)) {
                    talkVideo.frames(requestId, request, positions, anchor,
                        onFrame={frame->sceneMemory.retrievedFrames(listOf(frame))},
                        stillCurrent={ !isDestroyed && selection?.key == current.key && NativePlaybackService.activeRequestId == requestId &&
                            kotlin.math.abs(talkSnapshot().optDouble("positionSeconds") - anchor) < .8 })
                    }.orEmpty()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
                sceneMemory.retrievedFrames(decoded)
            }
        }
        return sceneMemory.recall(query, fullStory)
    }
    override fun talkRecallFrames(query: String) = sceneMemory.recallFrames(query)
    override fun talkStoryEvidence() = sceneMemory.recall("current scene", fullStory=true, characterBudget=120_000)
    override suspend fun prepareTalkScene() = sceneMemory.current()?.takeIf { controller?.isPlaying != true && it.frames.isNotEmpty() && it.metadata.optBoolean("audioChecked") } ?: sceneMemory.capture(includeAudio = true)
    private var talkPreparationPaused = false
    private val talkPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (talkVisible) {
            if (!granted) talkVoice.setTextMode(true)
            connectPlayerTalk()
        }
    }
    private fun connectPlayerTalk() {
        val typing = talkVoice.state.value.textMode
        if (talkConnectJob?.isActive == true && talkConnectTextMode == typing) return
        talkConnectJob?.cancel()
        talkConnectTextMode = typing
        talkConnectJob = lifecycleScope.launch { talkVoice.connect() }
    }

    private fun preparePlayerTalkFrame() {
        talkSceneJob?.cancel()
        talkSceneJob = lifecycleScope.launch {
            sceneMemory.capture(includeAudio = true)
            if (sceneMemory.attentionFrame() == null && controller?.playWhenReady == false) {
                delay(32)
                sceneMemory.capture(includeAudio = true)
            }
            prepareTalkRecall("What is happening in the current scene?")
            if (talkVisible) talkVoice.inspectPlayerScene()
        }
    }

    internal fun openTalk() {
        val opening = !talkVisible
        talkVisible = true
        talkPreparationJob?.cancel()
        controller?.pause()
        if (opening) talkVoice.startPlayerOpening()
        updateTalkCaptionBounds()
        if (talkVoice.state.value.textMode || talkVoice.debugDigitalSpeechActive || ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            connectPlayerTalk()
        else talkPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        if (opening) preparePlayerTalkFrame()
    }
    internal fun closeTalk() = closeTalk(keepTransport = true)

    private fun currentDuplexViewing(): JSONObject? {
        val snapshot = talkSceneSnapshot()
        return snapshot.optString("title").trim().take(180).takeIf { it.isNotBlank() }?.let { title ->
            JSONObject().put("title", title)
                .put("position", snapshot.optDouble("positionSeconds", 0.0).toInt().coerceIn(0, 604800))
                .apply {
                    snapshot.optInt("id", 0).takeIf { it > 0 }?.let { put("id", it) }
                    snapshot.optString("type").takeIf { it in setOf("movie", "tv") }?.let { put("type", it) }
                    snapshot.optInt("season", -1).takeIf { it in 0..1000 }?.let { put("season", it) }
                    snapshot.optInt("episode", 0).takeIf { it in 1..10000 }?.let { put("episode", it) }
                }
        }
    }

    private fun openDuplexTalk() {
        if (duplexTalk) return
        talkPreparationJob?.cancel()
        controller?.pause()
        if (talkCreated) talkVoice.cancelPlayerPreparation()
        closeTalk(keepTransport = false)
        duplexTalk = true
        talkSceneJob?.cancel()
        talkSceneJob = lifecycleScope.launch {
            sceneMemory.capture(includeAudio = true)
            if (sceneMemory.attentionFrame() == null && controller?.playWhenReady == false) {
                delay(32)
                sceneMemory.capture(includeAudio = true)
            }
            prepareTalkRecall("What is happening in the current scene?")
        }
    }

    internal fun closeDuplexTalk() {
        duplexTalk = false
    }

    internal fun resetTalkForMediaChange() {
        duplexTalk = false
        talkVisible = false
        talkConnectJob?.cancel(); talkConnectJob = null
        talkSceneJob?.cancel(); talkSceneJob = null
        talkPreparationJob?.cancel(); talkPreparationJob = null
        if (talkCreated) talkVoice.resetForPlayerMediaChange()
    }

    private fun closeTalk(keepTransport: Boolean) {
        talkVisible = false
        talkConnectJob?.cancel(); talkConnectJob = null
        talkSceneJob?.cancel(); talkSceneJob = null
        if (talkCreated) {
            talkVoice.handoff()
            if (!keepTransport || !talkVoice.parkPlayerTransport())talkVoice.pauseSession()
        }
        if (keepTransport && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) prepareTalkTransport()
    }

    private fun prepareTalkTransport() {
        if (talkVisible || duplexTalk || controller?.playbackState != Player.STATE_READY ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return
        talkCreated = true
        talkVoice.preparePlayerConnection()
    }

    private fun updateTalkVideoBounds() {
        if (!video.isShown || !video.holder.surface.isValid) {
            talkVideoBounds = null
            return
        }
        val location = IntArray(2)
        video.getLocationInWindow(location)
        talkVideoBounds = androidx.compose.ui.geometry.Rect(
            location[0].toFloat(), location[1].toFloat(),
            (location[0] + video.width).toFloat(), (location[1] + video.height).toFloat(),
        ).takeIf { it.width > 0f && it.height > 0f }
    }
    private fun talkSceneSnapshot(): JSONObject {
        val current = selection
        val player = controller
        return JSONObject()
            .put("title", current?.media?.title ?: player?.mediaMetadata?.title?.toString())
            .put("requestId", NativePlaybackService.activeRequestId)
            .put("videoReleaseNs", NativePlaybackService.sceneFrameReleaseNs)
            .put("sceneSurfaceReady", ::video.isInitialized && video.holder.surface.isValid && NativePlaybackService.canRecordProgress && !ui.external && player?.playbackState in setOf(Player.STATE_READY, Player.STATE_ENDED))
            .put("contentKey", current?.key?.substringBefore(":via:") ?: player?.currentMediaItem?.mediaId?.substringBefore(":via:")?.takeIf { it.isNotBlank() } ?: NativePlaybackService.activeRequestId)
            .put("id", current?.media?.id).put("type", current?.media?.type?.routeName).put("season", current?.seasonNumber).put("episode", current?.episodeNumber)
            .put("positionSeconds", (player?.currentPosition ?: 0L) / 1000.0)
            .put("durationSeconds", player?.duration?.takeIf { it > 0 }?.div(1000.0))
            .put("playWhenReady", player?.playWhenReady == true)
            .put("audioLanguage", ui.sourceAudioLanguage)
            .put("subtitles", ui.activeSubtitleTrack?.languageCode).put("subtitleEdition", ui.activeSubtitleTrack?.id)
    }

    override fun talkSnapshot(): JSONObject {
        val current = selection
        val player = controller
        val tracks = player?.currentTracks?.groups.orEmpty().flatMap { group -> (0 until group.length).map { index ->
            val format = group.getTrackFormat(index)
            JSONObject().put("kind", when (group.type) { C.TRACK_TYPE_AUDIO -> "audio"; C.TRACK_TYPE_TEXT -> "subtitle"; else -> "video" })
                .put("language", format.language).put("label", format.label).put("height", format.height).put("selected", group.isTrackSelected(index))
        } }
        return talkSceneSnapshot().put("status", if (player == null) "no_active_playback" else "current")
            .put("launchTaskId",intent.getStringExtra("talkTaskId"))
            .put("position", (player?.currentPosition ?: 0L) / 1000.0).put("playing", player?.isPlaying == true)
            .put("playbackState", player?.playbackState).put("completed", player?.playbackState == Player.STATE_ENDED)
            .put("provider", current?.source?.identity?.name).put("server", ui.server).put("servers", JSONArray(ui.availableServers))
            .put("providers", JSONArray(ui.availableProviders.map { it.name })).put("tracks", JSONArray(tracks))
            .put("sourceAudio", JSONArray(ui.sourceAudioOptions.map { JSONObject().put("language", it.language).put("label", it.label) }))
            .put("subtitleLoading", ui.subtitleLoading).put("syncState", ui.audioSyncState)
            .put("syncAvailable", ui.audioSyncAvailable).put("verificationRequired", ui.verificationRequired).put("error", ui.error ?: player?.playerError?.errorCodeName)
            .put("volume", audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1))
            .put("brightness", window.attributes.screenBrightness).put("speed", player?.playbackParameters?.speed)
            .put("casting", ui.external).put("watchTogether", party.state.value.active)
            .put("segments", JSONArray(ui.segments.map { JSONObject().put("kind", it.kind.name.lowercase()).put("startSeconds", it.startMs / 1000.0).put("endSeconds", it.endMs / 1000.0) }))
    }

    /** Same activity methods as the visible controls; completion is observed, never inferred from dispatch. */
    override suspend fun talkCommand(command: JSONObject): JSONObject = withContext(Dispatchers.Main.immediate) {
        val action = command.getString("action")
        var ownedWork: Job? = null
        var expected = command.optString("expectedContentKey").takeIf { it.isNotBlank() }
            ?: talkSnapshot().optString("contentKey")
        fun owns() = !isDestroyed && !isFinishing && talkSnapshot().optString("contentKey") == expected
        fun result(status: String, reason: String? = null) = talkSnapshot().put("status",
            if(ui.verificationRequired && status !in setOf("completed","current","user_input_required","verification_unavailable","playback_changed")) "verification_required" else status)
            .put("action", action).apply { reason?.let { put("reason", it) } }
        suspend fun until(timeout: Long = 20_000, condition: () -> Boolean): Boolean {
            try {
                val completed = withTimeoutOrNull(timeout) {
                    while (!condition()) { check(owns()) { "Playback changed" }; if (ui.error != null || ui.verificationRequired || controller?.playerError != null) return@withTimeoutOrNull false; delay(80) }
                    owns()
                } == true
                if(!completed)ownedWork?.cancel()
                return completed
            } catch (cancelled: CancellationException) { ownedWork?.cancel(); throw cancelled }
        }
        if (!owns()) return@withContext result("playback_changed")
        if (action == "player_state") return@withContext result("current")
        if (action == "scene_recall") return@withContext (sceneMemory.recall(command.optString("query")) ?: result("scene_unavailable"))
        if (action == "scene_context") return@withContext (sceneMemory.capture()?.metadata ?: result("scene_preparing"))
        when (action) {
            "verify_provider" -> { if (providerVerification == null) return@withContext result("verification_unavailable"); showProviderVerification = true; return@withContext result("user_input_required") }
            "open_cast" -> { if (party.state.value.active) return@withContext result("leave_watch_together_first"); openReceiverPicker(); return@withContext result("user_input_required") }
            "watch_together" -> { if (ui.external) return@withContext result("stop_cast_first"); val current = selection ?: return@withContext result("no_active_playback");
                startActivity(Intent(this@NativePlayerActivity, com.aliflix.app.party.WatchPartyActivity::class.java).putExtra("selection", current.nativeJson())); return@withContext result("user_input_required") }
            "stop_playback" -> { stopPlayback(); return@withContext JSONObject().put("status", "completed").put("action", action).put("playing", false) }
            "retry_playback" -> { prepareSelection(); if (!until(75_000) { ui.ready && controller?.playbackState == Player.STATE_READY }) return@withContext result("not_ready"); return@withContext result("completed") }
            "volume" -> { val value = command.getDouble("numberValue"); require(value.isFinite() && value in 0.0..1.0)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, kotlin.math.round(value * audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).toInt(), 0); return@withContext result("completed") }
            "brightness" -> { val value = command.getDouble("numberValue"); require(value.isFinite() && value in 0.0..1.0)
                window.attributes = window.attributes.apply { screenBrightness = value.toFloat() }; return@withContext result("completed") }
            "rotate" -> { requestedOrientation = when (command.getString("stringValue")) { "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT; "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; "auto" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR; else -> error("Invalid orientation") }; return@withContext result("completed") }
        }
        if (!until(75_000) { controller?.currentMediaItem != null && controller?.playbackState in setOf(Player.STATE_READY, Player.STATE_ENDED) && (selection == null || activeSelectionKey() == selection?.key) })
            return@withContext result(if (ui.verificationRequired) "verification_required" else "not_ready")
        val player = controller ?: return@withContext result("no_active_playback")
        fun sameLanguage(a: String?, b: String) = !a.isNullOrBlank() && canonicalSubtitleLanguageCode(a) == canonicalSubtitleLanguageCode(b)
        when (action) {
            "replay_scene" -> {
                val scene = sceneMemory.current() ?: sceneMemory.capture() ?: return@withContext result("scene_preparing")
                val target = (scene.metadata.getDouble("replayStartSeconds") * 1000).toLong()
                talkPreparationPaused = false; closeTalk()
                com.aliflix.app.talk.TalkAudioLease.awaitOwnRelease(this@NativePlayerActivity)
                if (!owns()) return@withContext result("playback_changed")
                player.seekTo(target); player.play()
                if (!until { player.isPlaying && player.currentPosition in target..(target + 5000) }) return@withContext result("not_playing")
                return@withContext result("playing").put("replayStartSeconds", target / 1000.0).put("sceneAnchorSeconds", scene.anchorSeconds)
            }
            "await_prepared" -> { player.pause();if(!until { !player.playWhenReady && !player.isPlaying })return@withContext result("not_paused");return@withContext result("prepared") }
            "await_playback" -> {
                talkPreparationPaused = false
                closeTalk()
                com.aliflix.app.talk.TalkAudioLease.awaitOwnRelease(this@NativePlayerActivity)
                if(player.playbackState==Player.STATE_ENDED)player.seekTo(0)
                player.play()
                val start = player.currentPosition
                if (!until(25_000) { player.isPlaying && player.currentPosition > start + 120 }) return@withContext result("not_playing")
                return@withContext result("playing")
            }
            "pause" -> { player.pause(); if (!until { !player.playWhenReady && !player.isPlaying }) return@withContext result("not_paused") }
            "resume" -> {
                talkPreparationPaused = false
                closeTalk()
                com.aliflix.app.talk.TalkAudioLease.awaitOwnRelease(this@NativePlayerActivity)
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
                if (!until { player.isPlaying }) return@withContext result("not_playing")
            }
            "seek", "seek_relative" -> {
                require(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) { "This source cannot seek" }
                val seconds = command.getDouble("numberValue"); require(seconds.isFinite() && (action != "seek" || seconds >= 0))
                val target = ((if (action == "seek_relative") player.currentPosition else 0L) + (seconds * 1000).toLong()).coerceIn(0, player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
                player.seekTo(target)
                if (!until { kotlin.math.abs(player.currentPosition - target) < 1000 }) return@withContext result("seek_unconfirmed")
            }
            "audio_language" -> {
                val language = command.getString("stringValue")
                val source = ui.sourceAudioOptions.firstOrNull { sameLanguage(it.language, language) }
                if (source != null) {
                    selectSourceAudio(source.id)
                    ownedWork = audioEditionJob
                    if (!until(75_000) { ui.pendingSourceAudioLanguage == null &&
                        if (source.id.startsWith(COMPANION_AUDIO_PREFIX)) ui.companionAudioId == source.id
                        else sameLanguage(ui.sourceAudioLanguage, language) }) return@withContext result("audio_unavailable")
                } else {
                    val group = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && (0 until it.length).any { n -> sameLanguage(it.getTrackFormat(n).language, language) && it.isTrackSupported(n) } }
                    if (group == null) {
                        if (sameLanguage(language, "de") && germanEdition != null) {
                            useGermanEdition()
                            if (!until(75_000) { ui.ready && sameLanguage(ui.sourceAudioLanguage, language) }) return@withContext result("audio_unavailable")
                        } else return@withContext result("audio_unavailable")
                    } else {
                        val index = (0 until group.length).first { sameLanguage(group.getTrackFormat(it).language, language) && group.isTrackSupported(it) }
                        if (!ui.external) NativePlaybackService.selectAudio(group.mediaTrackGroup, index)
                        else player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
                        if (!until { player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && (0 until it.length).any { n -> it.isTrackSelected(n) && sameLanguage(it.getTrackFormat(n).language, language) } } }) return@withContext result("audio_unconfirmed")
                    }
                }
            }
            "subtitle_language" -> {
                val language = command.getString("stringValue")
                if (language == "off") disableSubtitles()
                else {
                    val current = selection ?: return@withContext result("subtitle_unavailable")
                    rememberManualSubtitle(true, language)
                    val subtitleOwner = subtitleChoiceRevision
                    val saved = ui.subtitleTracks.firstOrNull { it.id in setOf("offline", "account-cache") && sameLanguage(it.languageCode, language) }
                    val requestId = NativePlaybackService.activeRequestId
                    val selected = saved ?: if (NativePlaybackService.activeRequest?.offlineDownloadId.isNullOrBlank()) {
                        ui = ui.copy(subtitleLoading = true)
                        try {
                            val repository = SubtitleRepository()
                            withTimeoutOrNull(28_000) {
                                AutomaticSubtitleLoader(
                                    sourceTracks = { ui.subtitleTracks + NativePlaybackService.activeRequest?.sourceCaptionTracks().orEmpty() },
                                    searchTracks = { repository.search(current, canonicalSubtitleLanguageCode(language)).getOrThrow() },
                                    download = { repository.download(it, current).getOrThrow() },
                                ).load(current, canonicalSubtitleLanguageCode(language), player.duration, NativePlaybackService.selectedVideoFrameRate(),
                                    { owns() && NativePlaybackService.activeRequestId == requestId && subtitleChoiceRevision == subtitleOwner },
                                    { found -> if(owns())ui = ui.copy(subtitleTracks = normalizeMobileSubtitleTracks(ui.subtitleTracks + found)) },
                                    latestFrameRate = NativePlaybackService::selectedVideoFrameRate, latestDurationMs = { player.duration })
                            }?.track
                        } finally { ui = ui.copy(subtitleLoading = false) }
                    } else null
                    if(subtitleChoiceRevision!=subtitleOwner)return@withContext result("changed_since_action")
                    if (selected == null) return@withContext result("subtitle_unavailable")
                    check(owns() && NativePlaybackService.activeRequestId == requestId) { "Playback changed" }
                    applySubtitle(selected)
                    ownedWork = subtitleJob
                    val appliedRevision = subtitleChoiceRevision
                    if (!until(45_000) { subtitleChoiceRevision != appliedRevision || !ui.subtitleLoading } ||
                        subtitleChoiceRevision != appliedRevision || !sameLanguage(ui.activeSubtitleTrack?.languageCode, language)) {
                        return@withContext result("subtitle_unavailable", ui.subtitleError)
                    }
                }
            }
            "sync_subtitles" -> {
                if (ui.activeSubtitleTrack == null) return@withContext result("subtitle_unavailable")
                refreshAudioCorrection()
                if (!ui.audioSyncAvailable && audioSyncJob?.isActive != true) return@withContext result("sync_unavailable")
                if (audioSyncJob?.isActive != true) syncWithAudio(waitForDialogue = false)
                ownedWork = audioSyncJob
                if (!until(25_000) { audioSyncJob?.isActive != true }) return@withContext result("sync_unconfirmed")
                if (ui.audioSyncState != "Synced") return@withContext result("sync_unmatched", ui.audioSyncState)
            }
            "reset_subtitle_sync" -> resetSubtitleSync()
            "stop_cast" -> {
                if (ui.external) player.sendCustomCommand(SessionCommand(NativePlaybackService.ACTION_STOP_CAST, Bundle.EMPTY), Bundle.EMPTY)
                if (!until { !ui.external }) return@withContext result("cast_unconfirmed")
            }
            "skip_intro" -> {
                if (introJob?.isActive == true) until(15_000) { introJob?.isActive != true || ui.segments.any { it.kind == IntroSegmentKind.INTRO } }
                val marker = ui.segments.firstOrNull { it.kind == IntroSegmentKind.INTRO && it.endMs <= player.duration }
                    ?: return@withContext result("intro_unavailable")
                if (player.currentPosition >= marker.endMs) return@withContext result("already_applied")
                player.seekTo(marker.endMs)
                if (!until { player.currentPosition >= marker.endMs - 500 }) return@withContext result("seek_unconfirmed")
            }
            "select_episode", "next_episode" -> {
                val current = selection?.takeIf { it.media.type == com.aliflix.app.model.MediaType.TV } ?: return@withContext result("episode_unavailable")
                val season = if (action == "select_episode") command.getInt("season") else current.seasonNumber ?: 1
                var options = episodeRepository.episodes(current.media.id, season)
                check(owns()) { "Playback changed" }
                var episode = if (action == "select_episode") options.firstOrNull { it.number == command.getInt("episode") }
                    else options.firstOrNull { it.number > (current.episodeNumber ?: 1) }
                if (episode == null && action == "next_episode") {
                    val nextSeason = episodeRepository.seasons(current.media.id).firstOrNull { it.number > season && it.episodeCount > 0 }
                    if (nextSeason != null) { options = episodeRepository.episodes(current.media.id, nextSeason.number); episode = options.firstOrNull() }
                }
                check(owns()) { "Playback changed" }
                val target = episode ?: return@withContext result("episode_unavailable")
                selectEpisode(target, recordPlay = true)
                expected = selection?.key?.substringBefore(":via:").orEmpty()
                if (!until(75_000) { ui.ready && activeSelectionKey() == selection?.key && controller?.playbackState == Player.STATE_READY }) return@withContext result("not_ready")
            }
            "playback_speed" -> { val speed = command.getDouble("numberValue").toFloat(); require(speed in listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)); settingsStore.updatePlaybackSpeed(speed); player.setPlaybackSpeed(speed)
                if (!until { player.playbackParameters.speed == speed }) return@withContext result("speed_unconfirmed") }
            "quality" -> {
                val value = command.getString("stringValue").uppercase(java.util.Locale.ROOT)
                val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                if (value == "AUTO") builder.clearVideoSizeConstraints().setForceLowestBitrate(false)
                else if (value == "LOW") builder.setForceLowestBitrate(true)
                else {
                    val height = value.removeSuffix("P").toInt()
                    require(player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && (0 until it.length).any { n -> it.getTrackFormat(n).height == height && it.isTrackSupported(n) } }) { "Quality unavailable" }
                    val group = player.currentTracks.groups.first { it.type == C.TRACK_TYPE_VIDEO && (0 until it.length).any { n -> it.getTrackFormat(n).height == height && it.isTrackSupported(n) } }
                    val index = (0 until group.length).first { group.getTrackFormat(it).height == height && group.isTrackSupported(it) }
                    builder.clearVideoSizeConstraints().setForceLowestBitrate(false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                }
                player.trackSelectionParameters = builder.build()
            }
            "select_server" -> {
                val server = command.getString("stringValue"); if (server !in ui.availableServers) return@withContext result("server_unavailable")
                selectServer(server)
                if (!until(75_000) { ui.ready && ui.server == server && activeSelectionKey() == selection?.key }) return@withContext result("server_unconfirmed")
            }
            "select_provider" -> {
                val provider = com.aliflix.app.model.PlaybackProvider.fromStoredValue(command.getString("stringValue"))
                if (provider == null || provider !in availableProvidersFor(selection ?: return@withContext result("no_active_playback"))) return@withContext result("provider_unavailable")
                selectProviderServer(provider, "Auto")
                if (!until(75_000) { ui.ready && selection?.source?.identity == provider && activeSelectionKey() == selection?.key }) return@withContext result("provider_unconfirmed")
            }
            "retry_playback" -> { prepareSelection(); if (!until(75_000) { ui.ready && controller?.playbackState == Player.STATE_READY }) return@withContext result("not_ready") }
            else -> return@withContext result("unsupported_action")
        }
        if (!owns()) result("playback_changed") else result("completed")
    }
    private val party by lazy { com.aliflix.app.party.WatchPartyClient.get(this) }
    private var germanEdition by mutableStateOf<String?>(null)
    private var germanWarmup: Job? = null
    private var germanPrepared: Pair<PlaybackSelection, NativePlaybackRequest>? = null
    private var germanWarmKey: String? = null
    private val surfaceOwner = java.util.UUID.randomUUID().toString()
    private var tvHandoffRequestId: String? = null
    private var resumeAfterTvFailure = false
    private var tvCaptionWatch: Job? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller by mutableStateOf<MediaController?>(null)
    private var ui by mutableStateOf(NativePlayerUi())
    private var providerVerification by mutableStateOf<SerienstreamVerificationRequired?>(null)
    private var showProviderVerification by mutableStateOf(false)
    internal val playbackUiState get() = ui
    internal fun openProviderVerification() { showProviderVerification = true }
    internal val playbackController get() = controller
    internal val resolverViewCount get() = if (::resolverHost.isInitialized) resolverHost.childCount else 0
    private var selection: PlaybackSelection? = null
    private var preparation: Job? = null
    private var subtitleJob: Job? = null
    private var subtitleCatalogueJob: Job? = null
    private var subtitleCatalogueKey: String? = null
    private var localSubtitleTitleSearchJob: Job? = null
    private var subtitleDelayCommit: Job? = null
    private var subtitleGeneration = 0L
    private var subtitleChoiceRevision = 0L
    private var automaticAttemptKey: String? = null
    private var automaticAttemptFailures = 0
    private var lastAutomaticAttemptFailedAt = 0L
    private var lastObservedEmbeddedRejectRevision = 0L
    private var prefetchedSubtitleTracks: Pair<String, kotlinx.coroutines.Deferred<List<SubtitleTrack>>>? = null
    private var autoSyncedCorrectionKey: String? = null
    private var autoSyncScheduleJob: Job? = null
    private var audioSyncSilent = false
    private fun automaticSubtitlesEnabled(): Boolean =
        getSharedPreferences(com.aliflix.app.data.PlaybackProviderRepository.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(com.aliflix.app.data.PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES, true)
    private fun selectedSubtitleLanguage(): String = canonicalSubtitleLanguageCode(
        getSharedPreferences(com.aliflix.app.data.PlaybackProviderRepository.PREFS_NAME, MODE_PRIVATE)
            .getString(com.aliflix.app.data.PlaybackProviderRepository.KEY_PREFERRED_SUBTITLE_LANGUAGE, "EN").orEmpty())
    private fun hasManualSubtitleChoice(): Boolean = scopedManualSubtitleChoice(
        subtitleChoices.getString("manual-owner", null), subtitleChoices.getString("manual-content", null),
        if (subtitleChoices.contains("enabled")) subtitleChoices.getBoolean("enabled", false) else null, selection) != null
    private fun allowAutomaticSubtitles(): Boolean = automaticSubtitlesEnabled() && !hasManualSubtitleChoice()
    private fun invalidateSubtitleWork() {
        subtitleGeneration++
        subtitleJob?.cancel()
        subtitleJob = null
    }
    private fun rememberManualSubtitle(enabled: Boolean, language: String? = null) {
        subtitleChoiceRevision++
        invalidateSubtitleWork()
        val editor = subtitleChoices.edit().putString("manual-owner", selection?.media?.key)
            .putString("manual-content", selection?.let(::subtitleContentKey)).putBoolean("enabled", enabled)
        if (language != null) editor.putString("language", canonicalSubtitleLanguageCode(language))
        editor.apply()
    }
    private var providerTrial: Job? = null
    private var audioSyncJob: Job? = null
    private var pendingSpeechSync: Job? = null
    private var referencePreparation: Job? = null
    private var referencePreparationKey: String? = null
    private var syncReferences: List<SubtitleSyncReference> = emptyList()
    private var audioCorrection: AudioSubtitleCorrection? = null
    private data class SceneCorrection(
        val key: String,
        val correction: AudioSubtitleCorrection,
        val startMs: Long,
        val endMs: Long,
    )
    private var inMemorySceneCorrection: SceneCorrection? = null
    private var lastActGuardCheckMs = 0L
    private var actGuardJob: Job? = null
    internal val appliedSubtitleCorrection: AudioSubtitleCorrection? get() = audioCorrection

    // Never expire a local/scene correction back to raw unsynced subtitles after 80 s;
    // keep it active until replaced by a better multi-act/alternate-file fit or user reset.
    private fun currentSceneCorrection(): SceneCorrection? = inMemorySceneCorrection

    /**
     * Silent background act-follow self-healing: when a local/piecewise correction is
     * active and playback crosses into a new unanchored act (>120 s away or seeked >90 s),
     * quietly verify live speech evidence and refine/append a TimingRegion without wiping
     * captions or disrupting playback.
     */
    private fun maybeHealActDrift() {
        if (actGuardJob?.isActive == true || audioSyncJob?.isActive == true) return
        val activeCorr = audioCorrection ?: return
        if (activeCorr.model !in setOf(
                "asr_fuzzy_local",
                "piecewise_act_breaks",
                "local_scene",
                "piecewise_rate_breaks",
                "asr_fuzzy_scene",
                "verified_translation_piecewise",
            )
        ) return
        val posMs = controller?.currentPosition ?: return
        if (kotlin.math.abs(posMs - lastActGuardCheckMs) < 120_000L) return
        val mediaDurationSec = NativePlaybackService.mediaDurationSeconds()
        val liveWindows = NativePlaybackService.softSpeechEvidence()
        if (liveWindows.isEmpty()) return
        val cues = activeSubtitleCues.toList()
        if (cues.size < 8) return
        val key = audioCorrectionKey ?: return
        val manualDelay = settingsStore.settings.value.subtitleDelaySeconds
        val posSec = posMs / 1000.0
        val nearWindows = liveWindows.filter { w ->
            val end = w.start + w.speech.size.toDouble() / SPEECH_HZ
            end >= posSec - 35.0 && w.start <= posSec + 5.0
        }
        if (nearWindows.isEmpty()) return
        lastActGuardCheckMs = posMs
        actGuardJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                SubtitleAudioSyncEngine.align(
                    SyncRequest(
                        cues = cues,
                        windows = nearWindows,
                        currentPositionSeconds = posSec,
                        mediaDurationSeconds = mediaDurationSec,
                        maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                        allowLocalSceneFallback = true,
                        requireWideSpan = false,
                    ),
                )
            }
            val candidate = result.correction ?: return@launch
            if (result.status != SyncStatus.SYNCED || result.score < 0.72) return@launch
            if (key != audioCorrectionKey) return@launch
            val currentShift = activeCorr.regions.lastOrNull {
                val cueIdx = cues.indexOfFirst { c -> c.endSeconds >= posSec - candidate.offset }.coerceAtLeast(0)
                it.firstCue <= cueIdx
            }?.offset ?: activeCorr.offset
            if (kotlin.math.abs(candidate.offset - currentShift) < 0.75) return@launch
            val splitCue = cues.indexOfFirst { it.startSeconds >= posSec - candidate.offset }.coerceAtLeast(1)
            val sceneEndCue = cues.indexOfFirst { it.startSeconds >= posSec + 90.0 - candidate.offset }
                .takeIf { it > splitCue } ?: Int.MAX_VALUE
            val baseRegions = activeCorr.regions.ifEmpty { listOf(TimingRegion(0, activeCorr.offset)) }
            val updatedRegions = (baseRegions.filter { it.firstCue < splitCue || it.firstCue >= sceneEndCue } +
                TimingRegion(splitCue, candidate.offset))
                .sortedBy { it.firstCue }
            val refined = activeCorr.copy(
                regions = updatedRegions,
                model = "piecewise_act_breaks",
            )
            val presentation = refined.compensatingManualDelay(manualDelay) ?: return@launch
            inMemorySceneCorrection = SceneCorrection(key, presentation, posMs, Long.MAX_VALUE)
            correctionStore.put(key, presentation)
            audioCorrection = presentation
            lastCorrectionRefreshKey = null
            NativePlaybackService.updateSubtitles(renderSubtitleVtt(activeSubtitleCuesJson, manualDelay))
            updateSubtitleCues()
            android.util.Log.i("AliflixAudioSync", "act_guard_refined:cue=$splitCue,newOffset=${candidate.offset}")
        }
    }
    private var audioCorrectionKey: String? = null
    private var correctionIdentity: List<String?>? = null
    private var lastCorrectionRefreshKey: List<Any?>? = null
    private var correctionStoreRevision = 0L
    private var subtitleSheetVisible = false
    private val correctionStore by lazy { SubtitleCorrectionStore(this) }
    private val correctionStoreListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        correctionStoreRevision++
    }
    private var subtitleRenderJob: Job? = null
    internal val preparedSyncReferences get() = syncReferences.toList()
    internal var subtitleTimingEvidence: SubtitleTimingMatch? = null
        private set
    private var activeSubtitleCues: List<SubtitleCue> = emptyList()
    private var activeSubtitleCuesJson: String? = null
    private var episodeQueueJob: Job? = null
    private var nextEpisodeWarmup: Job? = null
    private var warmingEpisodeKey: String? = null
    private var warmedEpisode: Triple<PlaybackSelection, String, NativePlaybackRequest>? = null
    private var warmedAt = 0L
    private var introJob: Job? = null
    private var introKey: String? = null
    private var resolver: NativeStreamResolver? = null
    private var requestAccepted = false
    private var resumeReattachedSession = false
    internal var debugPrepareSelectionCount = 0
        private set
    private var sceneRange by mutableStateOf<SharedSceneRange?>(null)
    private lateinit var receiverButton: androidx.mediarouter.app.MediaRouteButton
    private val receiverPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openReceiverPicker() else ui = ui.copy(message = "Allow Nearby devices in app settings to find compatible TVs.")
    }
    private val uploadSubtitleLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importUploadedSubtitle(uri)
    }
    private var recoveryCount = 0
    private var stalledSince = 0L
    private val triedServers = linkedSetOf<String>()
    private val exhaustedSources = linkedSetOf<com.aliflix.app.model.PlaybackProvider>()
    private val providerCycle = MobileProviderCycleState()
    internal val visitedProvidersSnapshot: Set<com.aliflix.app.model.PlaybackProvider>
        get() = providerCycle.visitedSnapshot()
    private var regionalWatchLookup: Job? = null
    private lateinit var resolverHost: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var videoFrame: AspectRatioFrameLayout
    private lateinit var subtitles: SubtitleView
    private lateinit var playerRoot: FrameLayout
    private val progress get() = (application as AliflixApplication).playbackProgressStore
    private val settingsStore get() = (application as AliflixApplication).playerSettingsStore
    private val captionPreferences by lazy { getSharedPreferences("account-caption-files", MODE_PRIVATE) }
    private val subtitleChoices by lazy { getSharedPreferences("native-subtitle-choice", MODE_PRIVATE) }
    private val syncedCaptionListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        reconcileSyncedCaptions()
    }

    private fun reconcileSyncedCaptions() {
        val current = selection ?: return
        if (ui.stage != null || !ui.ready || controller == null) return
        if (NativePlaybackService.activeRequest?.offlineDownloadId?.isNotBlank() == true) return
        val enabled = if (hasManualSubtitleChoice()) subtitleChoices.getBoolean("enabled", false) else automaticSubtitlesEnabled()
        if (!enabled) {
            if (activeSubtitleCuesJson != null) clearSubtitles()
            return
        }
        // The initial Flixer catalogue wins over a previously saved external search result.
        if (current.source.identity == com.aliflix.app.model.MobilePlaybackProvider.FLIXER &&
            (ui.activeSubtitleTrack == null || subtitleJob?.isActive == true)) return
        val language = if (hasManualSubtitleChoice()) subtitleChoices.getString("language", null) ?: selectedSubtitleLanguage() else selectedSubtitleLanguage()
        val raw = captionPreferences.getString(captionKey(current), null) ?: return
        val saved = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return
        if (saved.optString("cues") == activeSubtitleCuesJson) return
        if (restoreCaption(current, language, manual = hasManualSubtitleChoice())) subtitleJob?.cancel()
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = updateOutput()
        override fun onDisplayChanged(displayId: Int) = updateOutput()
        override fun onDisplayRemoved(displayId: Int) = updateOutput()
    }
    private val listener = object : Player.Listener {
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            sceneMemory.invalidate()
            if (talkCreated && talkVoice.abandonPlayerFrame() && talkVisible) connectPlayerTalk()
            lifecycleScope.launch {
                delay(250)
                if (talkVisible && controller?.isPlaying != true) preparePlayerTalkFrame() else sceneMemory.capture()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && talkCreated) talkVoice.clearFrameAttention()
        }
        override fun onEvents(player: Player, events: Player.Events) {
            updateOutput()
            updateSubtitleCues()
        }
        override fun onCues(cueGroup: CueGroup) {
            renderCaptions(NativePlaybackService.currentCaptionCues())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captionPreferences.registerOnSharedPreferenceChangeListener(syncedCaptionListener)
        subtitleChoices.registerOnSharedPreferenceChangeListener(syncedCaptionListener)
        correctionStore.preferences.registerOnSharedPreferenceChangeListener(correctionStoreListener)
        if (savedInstanceState == null) PlaybackStartupTiming.begin(intent.getLongExtra("playTapElapsedMs", android.os.SystemClock.elapsedRealtime()))
        onBackPressedDispatcher.addCallback(this) {
            if (duplexTalk) closeDuplexTalk() else if (talkVisible) closeTalk() else pauseAndLeavePlayer()
        }
        requestAccepted = savedInstanceState?.getBoolean("requestAccepted") == true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        hideSystemBars()
        val root = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        playerRoot = root
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSubtitlePadding() }
        resolverHost = FrameLayout(this).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        root.addView(resolverHost, FrameLayout.LayoutParams(-1, -1))
        NativePlaybackService.castRefreshProvider = castRefreshHandler@{ sel, posMs ->
            withContext(Dispatchers.Main.immediate) {
                if (isFinishing || isDestroyed) return@withContext null
                runCatching {
                    NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost).use { adapter ->
                        adapter.resolve(
                            selection = sel,
                            positionMs = posMs,
                            excluded = emptySet(),
                            validateSingle = false,
                            parallelism = 1,
                            automaticMovieAudio = false,
                            allowVerification = false,
                        ) {}
                    }
                }.getOrNull()
            }
        }
        receiverButton = androidx.mediarouter.app.MediaRouteButton(this).apply {
            visibility = View.INVISIBLE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        runCatching {
            com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(this, receiverButton)
        }
        root.addView(receiverButton, FrameLayout.LayoutParams(1, 1))
        video = SurfaceView(this)
        video.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTalkVideoBounds() }
        video.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { sendSurface(); updateTalkVideoBounds() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { sendSurface(); updateTalkVideoBounds() }
            override fun surfaceDestroyed(holder: SurfaceHolder) { sendSurface(clear = true); talkVideoBounds = null }
        })
        videoFrame = AspectRatioFrameLayout(this).apply {
            resizeMode = if (settingsStore.settings.value.resizeModeZoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            addView(video, FrameLayout.LayoutParams(-1, -1))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateSubtitlePadding(lastControlsVisible)
            }
        }
        root.addView(videoFrame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        videoFrame.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            ui = ui.copy(videoBottomPx = view.bottom)
        }
        subtitles = SubtitleView(this)
        subtitles.setApplyEmbeddedStyles(false)
        subtitles.setApplyEmbeddedFontSizes(false)
        applySubtitleStyle()
        lifecycleScope.launch {
            var previous = settingsStore.settings.value
            settingsStore.settings.collect {
                if (previous.resizeModeZoom != it.resizeModeZoom) {
                    videoFrame.resizeMode = if (it.resizeModeZoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                if (previous.subtitleFontSizeSp != it.subtitleFontSizeSp ||
                    previous.subtitleBackgroundOpacity != it.subtitleBackgroundOpacity) applySubtitleStyle()
                if (previous.subtitleVerticalOffsetDp != it.subtitleVerticalOffsetDp) updateSubtitlePadding(lastControlsVisible)
                if (previous.playbackSpeed != it.playbackSpeed) controller?.setPlaybackSpeed(it.playbackSpeed)
                if (previous.subtitleDelayTenths != it.subtitleDelayTenths) {
                    subtitleDelayCommit?.cancel()
                    val request = NativePlaybackService.activeRequestId
                    subtitleDelayCommit = lifecycleScope.launch {
                        delay(300)
                        if (NativePlaybackService.activeRequestId == request) activeSubtitleCuesJson?.let { json ->
                            NativePlaybackService.updateSubtitles(renderSubtitleVtt(json, it.subtitleDelaySeconds))
                        }
                    }
                }
                previous = it
            }
        }
        root.addView(subtitles, FrameLayout.LayoutParams(-1, -1))
        root.addView(ComposeView(this).apply {
            setContent { AliflixMobileTheme {
                val playerSettings by settingsStore.settings.collectAsState()
                var tvLinkVisible by remember { mutableStateOf(false) }
                if (tvLinkVisible) com.aliflix.app.tv.TvLinkDialog(
                    onDismiss = { tvLinkVisible = false }, playback = ::captureTvPlayback,
                    onPreparing = {
                        resumeAfterTvFailure = controller?.playWhenReady == true
                        controller?.pause()
                    },
                    onTransferFailed = {
                        if (resumeAfterTvFailure && tvHandoffRequestId == NativePlaybackService.activeRequestId)
                            controller?.play()
                        resumeAfterTvFailure = false
                    },
                    onStarted = {
                        if (tvHandoffRequestId == NativePlaybackService.activeRequestId) {
                            controller?.pause()
                            resumeAfterTvFailure = false
                            ui = ui.copy(message = "Playing on Aliflix TV")
                        }
                    },
                )
                if (showProviderVerification) providerVerification?.let { verification ->
                    SerienstreamVerificationDialog(verification.episodeUrl, verification.language, verification.playUrl, { embed ->
                        selection?.let { SerienstreamNativeCatalog.recordVerifiedEmbed(this@NativePlayerActivity, it, verification.language, embed) }
                        showProviderVerification = false; providerVerification = null
                        prepareSelection(preferredServer = "${formatAudioTrackLabel(verification.language, null)} · VOE", strictPreferredServer = true)
                    }, { showProviderVerification = false })
                }
                NativePlayerScreen(
                    sceneRange = sceneRange,
                    previewSurface = video,
                    onTalk = { if (duplexTalk) closeDuplexTalk() else if (talkVisible) closeTalk() else openTalk() },
                    onWatchTogether = {
                        if (isActiveLocalMedia()) return@NativePlayerScreen
                        if (ui.external) ui = ui.copy(message = "Stop casting to start Watch Together")
                        else selection?.let { startActivity(Intent(this@NativePlayerActivity, com.aliflix.app.party.WatchPartyActivity::class.java).putExtra("selection", it.nativeJson())) }
                    },
                    germanEdition = germanEdition,
                    onGermanEdition = ::useGermanEdition,
                    state = ui,
                    player = controller,
                    settings = playerSettings,
                    onBack = ::pauseAndLeavePlayer,
                    onResumeClicked = {
                        talkPreparationPaused = false
                        closeTalk()
                        if (sceneRange == null) selection?.let { (application as AliflixApplication).libraryStore.markPlayed(it.media) }
                    },
                    onResumeRequested = {
                        val target=controller;val content=selection?.key
                        lifecycleScope.launch {
                            com.aliflix.app.talk.TalkAudioLease.awaitOwnRelease(this@NativePlayerActivity)
                            if(!isFinishing&&!isDestroyed&&controller===target&&selection?.key==content) {
                                sceneRange?.let { range ->
                                    if (target != null && target.currentPosition >= minOf(range.endMs, target.duration) - 120)
                                        target.seekTo(range.startMs)
                                }
                                target?.play()
                            }
                        }
                    },
                    onRetry = retry@{
                        if (NativePlaybackService.retryCineJoyPlayback(manual = true)) {
                            ui = ui.copy(error = null, stage = null)
                            return@retry
                        }
                        exhaustedSources.clear(); triedServers.clear(); recoveryCount = 0
                        prepareSelection()
                    },
                    onOpenOfficialPlayback = { url ->
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                        } catch (_: android.content.ActivityNotFoundException) {
                            getSystemService(android.content.ClipboardManager::class.java)
                                ?.setPrimaryClip(android.content.ClipData.newPlainText("Watch link", url))
                        }
                    },
                    onVerifyProvider = { showProviderVerification = true },
                    onServer = { prepareSelection() },
                    onSelectServer = ::selectServer,
                    onBrowseProvider = ::browseProvider,
                    onSelectProviderServer = ::selectProviderServer,
                    onTryAlternativeProvider = ::tryAlternativeProvider,
                    onRetryProviderServers = ::retryProviderDiscovery,
                    onSeasonSelected = ::loadEpisodeSeason,
                    onStop = ::stopPlayback,
                    onStopCast = {
                        controller?.sendCustomCommand(SessionCommand(NativePlaybackService.ACTION_STOP_CAST, Bundle.EMPTY), Bundle.EMPTY)
                    },
                    onPlayOnTv = {
                        if (party.state.value.active) ui = ui.copy(message = "Leave Watch Together to play on TV")
                        else tvLinkVisible = true
                    },
                    onWireless = {
                        if (party.state.value.active) ui = ui.copy(message = "Leave Watch Together to cast")
                        else runCatching { startActivity(Intent(Settings.ACTION_CAST_SETTINGS)) }
                            .onFailure { ui = ui.copy(message = "Wireless display settings are unavailable on this phone.") }
                    },
                    onFit = { fill ->
                        settingsStore.updateResizeModeZoom(fill)
                        videoFrame.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                        videoFrame.post { updateSubtitlePadding(lastControlsVisible) }
                    },
                    onRotate = {
                        requestedOrientation = if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    },
                    onSubtitleSearch = { searchSubtitles() },
                    onOpenSubtitleCatalogue = { searchSubtitles(refresh = false) },
                    onLocalSubtitleSearchToggle = ::toggleLocalSubtitleSearch,
                    onLocalSubtitleQueryChange = { query -> ui = ui.copy(localSubtitleQuery = query) },
                    onLocalSubtitleSearchSubmit = ::searchLocalSubtitleTitles,
                    onSelectLocalSubtitleMedia = ::selectLocalSubtitleMedia,
                    onLocalSubtitleEpisodeChange = ::updateLocalSubtitleEpisode,
                    onSubtitle = ::applySubtitle,
                    onUploadSubtitle = {
                        runCatching { uploadSubtitleLauncher.launch(arrayOf("*/*")) }
                            .onFailure { ui = ui.copy(subtitleError = "File picker unavailable") }
                    },
                    onRemoveUploadedSubtitle = ::removeUploadedSubtitle,
                    onEmbeddedSubtitleSelected = ::selectEmbeddedSubtitle,
                    onSubtitleSheetVisibilityChanged = { subtitleSheetVisible = it },
                    onSourceAudioSelected = ::selectSourceAudio,
                    onAudioSelected = { group, index ->
                        if (!ui.external && controller?.deviceInfo?.playbackType == androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_LOCAL) {
                            NativePlaybackService.selectAudio(group, index)
                        } else {
                            controller?.let { player ->
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                                    .setOverrideForType(TrackSelectionOverride(group, index)).build()
                            }
                            val format = group.getFormat(index)
                            NativePlaybackService.saveAudioPreference(format.language, format.label)
                        }
                    },
                    onSubtitleDisable = ::disableSubtitles,
                    onSubtitleDelayChange = ::updateSubtitleDelay,
                    onSubtitleDelayStep = { step ->
                        updateSubtitleDelay(settingsStore.settings.value.subtitleDelayTenths + step)
                    },
                    onSyncWithAudio = ::syncWithAudio,
                    onResetSubtitleSync = ::resetSubtitleSync,
                    onAudioBoostChange = settingsStore::updateBoostAudio,
                    onSubtitleVerticalOffsetChange = { offsetDp ->
                        settingsStore.updateSubtitleVerticalOffsetDp(offsetDp)
                        updateSubtitlePadding(lastControlsVisible)
                    },
                    onSubtitleFontSizeChange = { sizeSp ->
                        settingsStore.updateSubtitleFontSize(sizeSp)
                        applySubtitleStyle()
                    },
                    onSubtitleOpacityChange = { opacity ->
                        settingsStore.updateSubtitleBackgroundOpacity(opacity)
                        applySubtitleStyle()
                    },
                    onSpeedChange = { speed ->
                        settingsStore.updatePlaybackSpeed(speed)
                        controller?.setPlaybackSpeed(speed)
                    },
                    onEpisode = { selectEpisode(it, recordPlay = true, forceStartFromZero = false) },
                    onAutoEpisode = { selectEpisode(it, recordPlay = true, forceStartFromZero = true) },
                    onReceiver = ::openReceiverPicker,
                    onBrightnessSwipe = ::adjustBrightness,
                    onVolumeSwipe = ::adjustVolume,
                    onVolumeGestureStarted = { volumeAccumulator = 0f },
                    onControlsVisibilityChanged = ::updateSubtitlePadding,
                    onOverlayVisibilityChanged = { captionGestureBlocked = it },
                )
                val talkMotion=com.aliflix.app.ui.common.rememberMobileMotionEnabled()&&com.aliflix.app.ui.common.rememberMobileResumed()
                val showOrb = talkVisible || duplexTalk
                if (showOrb) {
                    val talkVoiceState by com.aliflix.app.talk.rememberTalkPresentation(talkVoice)
                    LaunchedEffect(duplexTalk, talkVisible, talkVoiceState.textMode, talkVoice.usesActiveCommunicationAudio) {
                        volumeControlStream = when {
                            duplexTalk -> AudioManager.STREAM_VOICE_CALL
                            talkVisible -> com.aliflix.app.talk.talkActivityVolumeStream(talkVoiceState.textMode, talkVoice.usesActiveCommunicationAudio)
                            else -> AudioManager.STREAM_MUSIC
                        }
                    }
                    DisposableEffect(Unit) {
                        onDispose { volumeControlStream = AudioManager.STREAM_MUSIC }
                    }
                }
                if (ui.ready || showOrb) {
                    val duplex = if (duplexTalk) {
                        com.aliflix.app.talk.rememberDuplexAudio(
                            answer = { sdp, previous, rotate ->
                                talkVoice.duplexAnswer(sdp, currentDuplexViewing(), previous, rotate)
                            },
                            session = talkVoice,
                        ) {
                            closeDuplexTalk()
                            openTalk()
                        }
                    } else null
                    val flight = updateTransition(
                        if (showOrb) EnterExitState.Visible else EnterExitState.PreEnter,
                        label = "player-talk-visibility",
                    )
                    val settled = flight.currentState == flight.targetState && !flight.isRunning
                    com.aliflix.app.talk.TalkPlayerBubble(talkVoice, onStart=::openTalk,
                        onClose={ if (duplexTalk) closeDuplexTalk() else closeTalk() }, tracker=talkTouches,
                        orbTransition=com.aliflix.app.talk.playerOrbTransition(flight,talkMotion),
                        videoBounds=talkVideoBounds, captionBounds=talkCaptionBounds,
                        opened=showOrb, settledClosed=!showOrb && settled, onDuplex=::openDuplexTalk, duplex=duplex)
                }
            } }
        }, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        acceptRequest(intent)
        lifecycleScope.launch {
            var lastPartyError: String? = null
            party.state.collect { state ->
                if (state.error != null && state.error != lastPartyError) ui = ui.copy(message = state.error)
                lastPartyError = state.error
                val current = selection
                val content = state.content
                if (state.active && content != null && current != null && content.optInt("id") == current.media.id &&
                    content.optString("type") == current.media.type.routeName && !com.aliflix.app.party.PartyProtocol.matches(content, current)) {
                    val target = com.aliflix.app.party.PartyProtocol.selection(content,
                        com.aliflix.app.data.PlaybackProviderRepository(this@NativePlayerActivity).preferences.value)
                    selection = target.copy(source = current.source.takeIf { it.identity.isAvailableFor(target.media) } ?: target.source,
                        availableEpisodes = current.availableEpisodes.takeIf { target.media.key == current.media.key }.orEmpty())
                    intent.putExtra("selection", selection!!.nativeJson())
                    resetTalkForMediaChange()
                    exhaustedSources.clear(); triedServers.clear(); recoveryCount = 0
                    loadEpisodeQueue(); prepareSelection(positionMs = 0)
                }
            }
        }
        lifecycleScope.launch {
            var previous = automaticSubtitlesEnabled() to selectedSubtitleLanguage()
            while (isActive) {
                val current = automaticSubtitlesEnabled() to selectedSubtitleLanguage()
                if (current != previous) {
                    previous = current
                    if (!hasManualSubtitleChoice()) {
                        clearSubtitles()
                        automaticAttemptKey = null
        automaticAttemptFailures = 0
        autoSyncedCorrectionKey = null
        autoSyncScheduleJob?.cancel(); autoSyncScheduleJob = null
                        NativePlaybackService.refreshAutomaticSubtitlePreferences()
                        if (current.first && ui.ready) selection?.let { selected ->
                            NativePlaybackService.activeStreamUrl?.let { url -> loadAutomaticSubtitles(selected, current.second, url) }
                        }
                    }
                }
                delay(300)
            }
        }
        lifecycleScope.launch {
            var lastEpoch = NetworkPlaybackProfile.validatedNetworkEpoch.value
            NetworkPlaybackProfile.validatedNetworkEpoch.collect { epoch ->
                if (epoch == lastEpoch) return@collect
                lastEpoch = epoch
                if (controller?.playbackState == Player.STATE_BUFFERING) {
                    stalledSince = 0
                }
                val currentSel = selection
                val recoverableError = ui.error != null &&
                    !ui.isLocalMedia &&
                    !ui.verificationRequired &&
                    !ui.external &&
                    (ui.error != ONLINE_SOURCES_UNAVAILABLE || officialPlaybackLink(currentSel) == null) &&
                    NativePlaybackService.activeRequest?.offlineDownloadId.isNullOrBlank()
                if (recoverableError && preparation?.isActive != true && audioEditionJob?.isActive != true &&
                    currentSel != null &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                ) {
                    if (NativePlaybackService.retryCineJoyPlayback(manual = true)) return@collect
                    exhaustedSources.clear()
                    triedServers.clear()
                    recoveryCount = 0
                    val resumePos = controller?.currentPosition?.takeIf { it > 0L }
                    prepareSelection(positionMs = resumePos)
                }
            }
        }
        lifecycleScope.launch {
            var lastReadyPos = -1L
            var readyFrozenSince = 0L
            var healthyReadyMs = 0L
            var prematureEndedRecoveries = 0
            while (isActive) {
                updateOutput()
                val current = controller
                val now = android.os.SystemClock.elapsedRealtime()
                if (preparation?.isActive != true && current != null) {
                    if (NativePlaybackService.handlesCineJoyRecovery) {
                        stalledSince = 0
                        readyFrozenSince = 0
                        healthyReadyMs = 0L
                    } else when {
                        current.playWhenReady && current.playbackState == Player.STATE_BUFFERING -> {
                            readyFrozenSince = 0
                            healthyReadyMs = 0L
                            if (stalledSince == 0L) stalledSince = now
                            if (now - stalledSince > 30_000) recover("buffering_stall")
                        }
                        current.playWhenReady && current.isPlaying && current.playbackState == Player.STATE_READY -> {
                            stalledSince = 0
                            val pos = current.currentPosition.coerceAtLeast(0L)
                            if (lastReadyPos >= 0L && kotlin.math.abs(pos - lastReadyPos) < 100L) {
                                healthyReadyMs = 0L
                                if (readyFrozenSince == 0L) readyFrozenSince = now
                                if (now - readyFrozenSince > 12_000L) {
                                    readyFrozenSince = 0L
                                    lastReadyPos = -1L
                                    recover("frozen_ready")
                                }
                            } else {
                                if (lastReadyPos >= 0L) {
                                    healthyReadyMs += 300L
                                    if (healthyReadyMs >= 20_000L) {
                                        recoveryCount = 0
                                        prematureEndedRecoveries = 0
                                        selection?.let { activeSel ->
                                            providerCycle.resetRefreshHistory(com.aliflix.app.data.playbackProgressKey(activeSel))
                                        }
                                        healthyReadyMs = 0L
                                    }
                                }
                                lastReadyPos = pos
                                readyFrozenSince = 0L
                            }
                        }
                        current.playbackState == Player.STATE_ENDED &&
                            current.duration > 120_000L &&
                            current.currentPosition < current.duration - 25_000L &&
                            prematureEndedRecoveries < 2 -> {
                            stalledSince = 0
                            readyFrozenSince = 0
                            healthyReadyMs = 0L
                            prematureEndedRecoveries++
                            recover("premature_ended")
                        }
                        else -> {
                            stalledSince = 0
                            readyFrozenSince = 0
                            healthyReadyMs = 0L
                            if (current.playbackState == Player.STATE_READY && current.currentPosition < 5_000L) {
                                prematureEndedRecoveries = 0
                            }
                        }
                    }
                } else {
                    stalledSince = 0
                    readyFrozenSince = 0
                    healthyReadyMs = 0L
                }
                delay(300)
            }
        }
    }

    private var captionGestureBlocked = false
    private var captionPreviewOffset: Int? = null
    private var renderedCaptions: List<Cue> = emptyList()
    private val captionDrag by lazy {
        CaptionDragGesture(this, ::captionBounds, { settingsStore.settings.value.subtitleVerticalOffsetDp },
            { super.dispatchTouchEvent(it) },
            {
                ui = ui.copy(captionDragging = true)
                subtitles.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            },
            { captionPreviewOffset = it; applySubtitlePadding() },
            { commit ->
                if (commit) captionPreviewOffset?.let(settingsStore::updateSubtitleVerticalOffsetDp)
                captionPreviewOffset = null
                ui = ui.copy(captionDragging = false)
                updateSubtitlePadding()
            })
    }

    internal fun captionBounds(): android.graphics.RectF? {
        if (talkVisible || captionGestureBlocked) return null
        return displayedCaptionBounds()
    }

    private fun updateTalkCaptionBounds() {
        if (!talkVisible) return
        talkCaptionBounds = displayedCaptionBounds()?.let { bounds ->
            val location = IntArray(2)
            subtitles.getLocationInWindow(location)
            androidx.compose.ui.geometry.Rect(bounds.left+location[0],bounds.top+location[1],
                bounds.right+location[0],bounds.bottom+location[1])
        }
    }

    private fun displayedCaptionBounds(): android.graphics.RectF? {
        if (!::subtitles.isInitialized || ui.external || renderedCaptions.isEmpty() || !subtitles.isShown) return null
        val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                settingsStore.settings.value.subtitleFontSizeSp, resources.displayMetrics)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        val available = ((subtitles.width - subtitles.paddingLeft - subtitles.paddingRight) * 0.92f).toInt()
        if (available <= 0) return null
        val layouts = renderedCaptions.mapNotNull { cue -> cue.text?.let {
            android.text.StaticLayout.Builder.obtain(it, 0, it.length, paint, available)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).build()
        } }
        val height = layouts.maxOfOrNull { it.height } ?: return null
        val width = layouts.maxOfOrNull { layout -> (0 until layout.lineCount).maxOf { layout.getLineWidth(it) } } ?: return null
        val bottom = (subtitles.height - subtitles.paddingBottom).toFloat()
        val margin = 12 * resources.displayMetrics.density
        return android.graphics.RectF((subtitles.width - width) / 2 - margin, bottom - height - margin,
            (subtitles.width + width) / 2 + margin, bottom + margin)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if(talkVisible && event.actionMasked in setOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP)) {
            talkTouches.point=androidx.compose.ui.geometry.Offset(event.x,event.y)
            talkTouches.lastTouchMillis=android.os.SystemClock.uptimeMillis()
        }
        if (::subtitles.isInitialized && captionDrag.onTouch(event)) return true
        return super.dispatchTouchEvent(event)
    }

    internal fun pauseAndLeavePlayer() {
        syncSessionUiMetadata()
        cancelProviderTrial()
        preparation?.cancel(); resolver?.close(); resolver = null
        subtitleJob?.cancel()
        controller?.pause()
        NativePlaybackService.pauseFromBack()
        recordCurrentProgress(urgent = true)
        finish()
    }

    private fun syncSessionUiMetadata() {
        if (NativePlaybackService.activeStreamUrl == null) return
        NativePlaybackService.activeServerLabel = ui.server
        NativePlaybackService.activeAvailableServers = ui.availableServers
        NativePlaybackService.activeSubtitleTrack = ui.activeSubtitleTrack
        NativePlaybackService.activeSubtitleTracks = ui.subtitleTracks
        NativePlaybackService.activeVideoReleaseInfo = ui.videoReleaseInfo
    }

    override fun onNewIntent(intent: Intent) {
        recordCurrentProgress(urgent = true)
        super.onNewIntent(intent); setIntent(intent)
        if(talkCreated)intent.getStringExtra("talkTaskId")?.let { id -> com.aliflix.app.talk.TalkTaskWork.get(this).conversation(id)?.let(talkVoice::restoreHandoff) }
        if (intent.hasExtra("selection") || intent.hasExtra("request") || intent.hasExtra("requestFile") || intent.hasExtra("requestId")) {
            cancelProviderTrial()
            discoveryJob?.cancel()
            discoveredServers.clear()
            nextEpisodeWarmup?.cancel()
            warmedEpisode = null
            ui = ui.copy(providerDiscovery = ProviderServerDiscovery())
            requestAccepted = false; exhaustedSources.clear(); triedServers.clear(); recoveryCount = 0; acceptRequest(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requestAccepted", requestAccepted); super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        syncSessionUiMetadata()
        recordCurrentProgress(urgent = true)
        super.onPause()
    }

    private fun isActiveLocalMedia(): Boolean = NativePlaybackService.activeRequest?.isLocalMedia == true

    private fun refreshUploadedSubtitles() {
        val localMediaId = NativePlaybackService.activeRequest?.localMediaId?.takeIf(String::isNotBlank)
        val uploaded = com.aliflix.app.downloads.LocalSubtitleStore.get(this).tracksFor(selection, localMediaId)
        if (ui.uploadedSubtitles != uploaded) ui = ui.copy(uploadedSubtitles = uploaded)
    }

    private fun importUploadedSubtitle(uri: android.net.Uri) {
        val currentRequest = NativePlaybackService.activeRequest
        val targetKeys = com.aliflix.app.downloads.LocalSubtitleStore.targetKeysFor(selection, currentRequest?.localMediaId)
        if (targetKeys.isEmpty()) {
            ui = ui.copy(subtitleError = "Subtitle unavailable")
            return
        }
        val frameRate = NativePlaybackService.selectedVideoFrameRate().takeIf { it > 0f } ?: 23.976f
        lifecycleScope.launch {
            ui = ui.copy(subtitleLoading = true, subtitleError = null)
            val result = com.aliflix.app.downloads.LocalSubtitleStore.get(this@NativePlayerActivity)
                .importFromUri(this@NativePlayerActivity, uri, targetKeys, frameRate)
            result.onSuccess { entry ->
                refreshUploadedSubtitles()
                applySubtitle(entry.toSubtitleTrack())
            }.onFailure { error ->
                ui = ui.copy(subtitleLoading = false, subtitleError = error.message?.takeIf(String::isNotBlank) ?: "Unsupported subtitle file")
            }
        }
    }

    private fun removeUploadedSubtitle(track: SubtitleTrack) {
        com.aliflix.app.downloads.LocalSubtitleStore.get(this).remove(track.id)
        refreshUploadedSubtitles()
        if (ui.activeSubtitleTrack?.id == track.id) {
            disableSubtitles()
        }
    }

    private fun selectEpisode(episode: Episode, recordPlay: Boolean, forceStartFromZero: Boolean = false) {
        val current = selection ?: return
        if (current.seasonNumber==episode.seasonNumber && current.episodeNumber==episode.number) { controller?.play();return }
        val activeLocalId = NativePlaybackService.activeRequest?.takeIf { it.isLocalMedia }?.localMediaId?.takeIf(String::isNotBlank)
        if (activeLocalId != null) {
            val nextRequest = com.aliflix.app.downloads.LocalMediaPlaybackBridge.buildNextEpisodeRequest(
                this, activeLocalId, episode.seasonNumber, episode.number,
            )
            if (nextRequest != null) {
                cancelProviderTrial()
                discoveryJob?.cancel()
                discoveredServers.clear()
                invalidateSubtitleWork()
                activeSubtitleCues = emptyList()
                activeSubtitleCuesJson = null
                renderCaptions(emptyList())
                recordCurrentProgress(urgent = true)
                resetTalkForMediaChange()
                sceneRange = null
                ui = ui.copy(providerDiscovery = ProviderServerDiscovery(), subtitleTracks = emptyList(), activeSubtitleTrack = null)
                startNative(if (forceStartFromZero) nextRequest.copy(positionMs = 0L) else nextRequest)
                return
            }
        }
        if (party.state.value.active) {
            party.episode(current.copy(seasonNumber = episode.seasonNumber, episodeNumber = episode.number, episodeTitle = episode.title))
            return
        }
        if (recordPlay) (application as AliflixApplication).libraryStore.markPlayed(current.media)
        recordCurrentProgress(urgent = true)
        resetTalkForMediaChange()
        sceneRange = null
        selection = current.copy(seasonNumber = episode.seasonNumber, episodeNumber = episode.number, episodeTitle = episode.title)
        intent.removeExtra("sceneStart"); intent.removeExtra("sceneEnd")
        intent.putExtra("selection", selection!!.nativeJson())
        exhaustedSources.clear(); triedServers.clear()
        recoveryCount = 0
        loadEpisodeQueue()
        if (forceStartFromZero) prepareSelection(positionMs = 0L) else prepareSelection()
    }

    private val episodeRepository by lazy { com.aliflix.app.data.MobileEpisodeRepository(this,
        com.aliflix.app.recommendation.RecommendationAiClient(com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL)) }
    private val episodeRatings by lazy { com.aliflix.app.data.CatalogClient(com.aliflix.app.data.AndroidCatalogCacheStore(this)) }
    private var episodeBrowserJob: Job?=null
    private var episodeBrowserMedia:String?=null
    private var currentSeasonReady: CompletableDeferred<Unit>? = null
    private suspend fun awaitEpisodeDurationMetadata(fallback: PlaybackSelection): PlaybackSelection {
        if (fallback.media.type != com.aliflix.app.model.MediaType.TV) return fallback
        fun merged(): PlaybackSelection {
            val hydrated = selection?.takeIf { it.media.key == fallback.media.key }?.availableEpisodes.orEmpty()
            return if (hydrated.isNotEmpty()) fallback.copy(availableEpisodes = hydrated) else fallback
        }
        val current = merged()
        val hasEpisodeRuntime = current.availableEpisodes.any {
            it.seasonNumber == current.seasonNumber && it.number == current.episodeNumber && it.runtime.isNotBlank()
        }
        if (!hasEpisodeRuntime) {
            withTimeoutOrNull(1_500L) { currentSeasonReady?.await() }
        }
        return merged()
    }
    private fun mergeEpisodes(owner:String,additions:List<Episode>) {
        val current=selection?.takeIf { it.media.key==owner } ?: return
        val old=current.availableEpisodes.associateBy { it.seasonNumber to it.number }
        val enriched=additions.map { fresh -> old[fresh.seasonNumber to fresh.number]?.let { previous ->
            fresh.copy(imdbId=fresh.imdbId ?: previous.imdbId,imdbRating=fresh.imdbRating ?: previous.imdbRating,
                imdbVoteCount=fresh.imdbVoteCount ?: previous.imdbVoteCount,imdbRatingState=if(fresh.imdbRating!=null) fresh.imdbRatingState else previous.imdbRatingState ?: fresh.imdbRatingState)
        } ?: fresh }
        selection=current.copy(availableEpisodes=(current.availableEpisodes.filterNot { item -> enriched.any { it.seasonNumber==item.seasonNumber && it.number==item.number } }+enriched)
            .sortedWith(compareBy({it.seasonNumber},{it.number})))
        updateSelectionUi()
    }
    private fun loadEpisodeQueue() {
        val current=selection?.takeIf { it.media.type==com.aliflix.app.model.MediaType.TV } ?: return
        val activeLocalId = NativePlaybackService.activeRequest?.takeIf { it.isLocalMedia }?.localMediaId?.takeIf(String::isNotBlank)
        if (activeLocalId != null) {
            episodeQueueJob?.cancel()
            episodeBrowserJob?.cancel()
            val siblings = com.aliflix.app.downloads.LocalVideoStore.get(this).siblingEpisodesFor(activeLocalId).mapNotNull { sibling ->
                val season = sibling.seasonNumber ?: return@mapNotNull null
                val number = sibling.episodeNumber ?: return@mapNotNull null
                Episode(
                    seasonNumber = season,
                    number = number,
                    title = sibling.episodeTitleHint.ifBlank { "Episode $number" },
                    runtime = com.aliflix.app.downloads.formatLocalDuration(sibling.durationMs),
                )
            }
            val seasons = siblings.groupBy { it.seasonNumber }.keys.sorted().map { seasonNumber ->
                val count = siblings.count { it.seasonNumber == seasonNumber }
                com.aliflix.app.model.Season(seasonNumber, "Season $seasonNumber", count)
            }
            selection = current.copy(availableEpisodes = siblings)
            ui = ui.copy(seasons = seasons, episodes = siblings, loadingSeason = null, seasonError = null)
            return
        }
        if (current.media.id <= 0) return
        episodeQueueJob?.cancel()
        if(episodeBrowserMedia!=current.media.key) {
            episodeBrowserJob?.cancel()
            currentSeasonReady?.complete(Unit)
            currentSeasonReady = null
            episodeBrowserMedia=current.media.key
            ui=ui.copy(seasons=emptyList(),seasonError=null)
        }
        val currentSeason = current.seasonNumber ?: 1
        loadEpisodeSeason(currentSeason)
        episodeQueueJob=lifecycleScope.launch {
            try {
                val seasons=episodeRepository.seasons(current.media.id)
                if(selection?.media?.key!=current.media.key) return@launch
                ui=ui.copy(seasons=seasons)
                val existingSeason = selection?.availableEpisodes?.filter { it.seasonNumber == currentSeason }.orEmpty()
                val expectedCount = seasons.firstOrNull { it.number == currentSeason }?.episodeCount ?: 0
                if (existingSeason.size < expectedCount && !(ui.loadingSeason == currentSeason && episodeBrowserJob?.isActive == true)) {
                    loadEpisodeSeason(currentSeason)
                }
                seasons.firstOrNull { it.number>currentSeason && it.episodeCount>0 }?.let {
                    mergeEpisodes(current.media.key,episodeRepository.episodes(current.media.id,it.number))
                }
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { if(selection?.media?.key==current.media.key) ui=ui.copy(seasonError="Unavailable") }
        }
    }
    private fun loadEpisodeSeason(season:Int) {
        val current=selection?.takeIf { it.media.type==com.aliflix.app.model.MediaType.TV } ?: return
        if (isActiveLocalMedia() || current.media.id <= 0) return
        if(ui.loadingSeason==season && episodeBrowserJob?.isActive==true) return
        episodeBrowserJob?.cancel()
        val existing=current.availableEpisodes.filter { it.seasonNumber==season }
        val expected=ui.seasons.firstOrNull { it.number==season }?.episodeCount ?: 0
        val hasCompleteExisting = existing.isNotEmpty() && (if (expected > 0) existing.size >= expected else existing.any { it.runtime.isNotBlank() })
        val readySignal = if (season == (current.seasonNumber ?: 1)) {
            CompletableDeferred<Unit>().also { currentSeasonReady = it }
        } else null
        ui=ui.copy(loadingSeason=season,seasonError=null)
        episodeBrowserJob=lifecycleScope.launch {
            try {
                val episodes=if(hasCompleteExisting) existing else
                    episodeRepository.episodes(current.media.id,season) { mergeEpisodes(current.media.key,it) }
                mergeEpisodes(current.media.key,episodes)
                readySignal?.complete(Unit)
                if(selection?.media?.key==current.media.key && ui.loadingSeason==season) ui=ui.copy(loadingSeason=null)
                if(episodes.any { it.imdbRating==null }) {
                    val enriched=episodeRatings.mobileEpisodeRatings(current.media,season,episodes)
                    mergeEpisodes(current.media.key,enriched)
                }
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { if(selection?.media?.key==current.media.key) ui=ui.copy(seasonError="Unavailable") }
            finally {
                readySignal?.complete(Unit)
                if(selection?.media?.key==current.media.key && ui.loadingSeason==season) ui=ui.copy(loadingSeason=null)
            }
        }
    }

    private fun activeSelectionKey() = NativePlaybackService.activeRequest?.selectionJson?.let { runCatching { nativeSelection(it).key }.getOrNull() }

    private fun acceptRequest(intent: Intent) {
        talkPreparationPaused = intent.getBooleanExtra("talkPreparePaused",false)
        val incoming = intent.getStringExtra("selection")?.let { runCatching { nativeSelection(it) }.getOrNull() }
            ?: runCatching { nativeRequestPayload(this, intent)?.let { nativeSelection(NativePlaybackRequest.fromJson(it).selectionJson) } }.getOrNull()
        val incomingScene = SharedSceneRange.from(intent)
        if (incoming != null && !intent.getBooleanExtra("partyConsent", false) && party.state.value.active &&
            (incomingScene != null || !com.aliflix.app.party.PartyProtocol.matches(party.state.value.content, incoming))) {
            requestPlaybackRoomConsent(this, incoming, leaveEvenForSameTitle = incomingScene != null) {
                acceptRequest(intent.putExtra("partyConsent", true))
            }
            return
        }
        val explicitProvider = intent.getBooleanExtra("explicitProvider", false)
        val raw = runCatching { nativeRequestPayload(this, intent, consume = true) }.getOrNull()
        intent.removeExtra("request"); intent.removeExtra("requestFile"); intent.removeExtra("requestId")
        val canReuse = raw == null && incoming != null &&
            NativePlaybackService.canReuseSession(incoming, incomingScene, explicitProvider)
        sceneRange = if (incoming != null) incomingScene else NativePlaybackService.activeScene
        selection = if (canReuse) {
            val active = requireNotNull(NativePlaybackService.activeSelection())
            active.copy(
                media = incoming!!.media,
                availableEpisodes = incoming.availableEpisodes.ifEmpty { active.availableEpisodes },
                episodeTitle = incoming.episodeTitle ?: active.episodeTitle,
            ).also { intent.putExtra("selection", it.nativeJson()) }
        } else {
            intent.getStringExtra("selection")?.let { runCatching { nativeSelection(it) }.getOrNull() }
                ?: NativePlaybackService.activeSelection()
        }
        updateSelectionUi()
        loadEpisodeQueue()
        if (canReuse) {
            requestAccepted = true
            if (!NativePlaybackService.embeddedSubtitlesActive) {
                NativePlaybackService.originalSubtitles()?.let {
                    activeSubtitleCuesJson = it
                    activeSubtitleCues = parseTimedTextSubtitleCues(nativeSubtitlesVtt(it, 0.0))
                }
            }
            ui = ui.copy(
                stage = null,
                error = null,
                ready = NativePlaybackService.playbackReady,
                server = NativePlaybackService.activeServerLabel,
                availableServers = NativePlaybackService.activeAvailableServers,
                activeSubtitleTrack = NativePlaybackService.activeSubtitleTrack,
                subtitleTracks = NativePlaybackService.activeSubtitleTracks,
                videoReleaseInfo = NativePlaybackService.activeVideoReleaseInfo,
            )
            resumeReattachedSession = intent.getBooleanExtra("autoResume", true) && !talkPreparationPaused
            if (resumeReattachedSession) {
                controller?.let {
                    if (it.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING)) {
                        resumeReattachedSession = false
                        it.play()
                    }
                }
            }
            closeTalk()
            return
        }
        if (requestAccepted) {
            if (selection != null && (activeSelectionKey() != selection?.key || sceneRange != NativePlaybackService.activeScene)) prepareSelection()
            return
        }
        requestAccepted = true
        if (raw != null) {
            runCatching { NativePlaybackRequest.fromJson(raw) }.onSuccess { request ->
                resetTalkForMediaChange()
                startNative(incomingScene?.let { request.copy(positionMs = it.startMs) } ?: request)
            }
                .onFailure { ui = ui.copy(error = "The saved stream is no longer available. Please choose the title again.") }
        } else if (selection != null && intent.hasExtra("selection") &&
            (incomingScene != null || NativePlaybackService.activeScene != null ||
                activeSelectionKey() != selection?.key || NativePlaybackService.activeStreamUrl == null)) {
            if (activeSelectionKey() != selection?.key) resetTalkForMediaChange() else closeTalk()
            prepareSelection(incomingScene?.startMs)
        }
    }

    private val resolvedServerNames = mutableMapOf<String, List<String>>()
    private val discoveredServers = mutableMapOf<com.aliflix.app.model.PlaybackProvider, List<MoviepireServerOption>>()
    private var discoveryJob: Job? = null

    /** A separate, muted adapter never replaces the active stream or its language. */
    private fun prepareGermanEdition() {
        val current = selection ?: return
        val key = com.aliflix.app.data.playbackProgressKey(current)
        if (isActiveLocalMedia() || current.media.id <= 0 || current.media.type != com.aliflix.app.model.MediaType.TV || current.source.identity == MobilePlaybackProvider.SERIENSTREAM) {
            germanWarmup?.cancel(); germanWarmKey = null; germanPrepared = null; germanEdition = null
            return
        }
        if (germanWarmKey == key && germanWarmup?.isActive == true) return
        germanWarmup?.cancel(); germanPrepared = null; germanWarmKey = key; germanEdition = "Preparing"
        germanWarmup = lifecycleScope.launch {
            if (NetworkPlaybackProfile.current(this@NativePlayerActivity).deferBackgroundWarmups) {
                var waitedMs = 0L
                while (isActive && waitedMs < 12_000L) {
                    val p = controller
                    if (p != null && p.isPlaying && (p.bufferedPosition - p.currentPosition) >= 8_000L) break
                    delay(400L)
                    waitedMs += 400L
                }
            }
            val candidate = current.copy(source = com.aliflix.app.model.PlaybackSource(MobilePlaybackProvider.SERIENSTREAM))
            var attempts = 0
            while (isActive && selection?.let { com.aliflix.app.data.playbackProgressKey(it) } == key) {
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) { delay(5000); continue }
                val adapter = NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost)
                try {
                    val request = withTimeout(45_000) { adapter.resolve(candidate, 0, emptySet(), audioLanguage = "de") {} }
                    if (selection?.let { com.aliflix.app.data.playbackProgressKey(it) } != key) return@launch
                    germanPrepared = candidate to request; germanEdition = "Ready"
                    delay(120_000)
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is CancellationException && error !is TimeoutCancellationException) throw error
                    germanPrepared = null; germanEdition = "Retry"
                    delay(if (attempts++ < 2) 15_000 else 120_000)
                } finally { adapter.close() }
            }
        }
    }

    private fun useGermanEdition() {
        val current = selection ?: return
        getSharedPreferences("serienstream-audio", MODE_PRIVATE).edit().putString(current.media.key, "de").apply()
        val prepared = germanPrepared
        val position = controller?.currentPosition ?: 0
        selection = current.copy(source = com.aliflix.app.model.PlaybackSource(MobilePlaybackProvider.SERIENSTREAM))
        germanWarmup?.cancel(); germanPrepared = null; germanWarmKey = null; germanEdition = null
        exhaustedSources.remove(MobilePlaybackProvider.SERIENSTREAM); triedServers.clear()
        // Preparation goes through the normal native readiness, resume and subtitle transaction.
        if (prepared != null && com.aliflix.app.data.playbackProgressKey(prepared.first) == com.aliflix.app.data.playbackProgressKey(current)) {
            warmedEpisode = Triple(selection!!, "German · VOE", prepared.second.copy(positionMs = position, selectionJson = selection!!.nativeJson()))
            warmedAt = android.os.SystemClock.elapsedRealtime()
        }
        prepareSelection(positionMs = position)
    }

    private fun availableProvidersFor(current: PlaybackSelection): List<com.aliflix.app.model.PlaybackProvider> =
        (com.aliflix.app.model.mobileGeneralPlaybackProviders() + MobilePlaybackProvider.entries.filter { it.isAnimeNative } + PlaybackProviderId.entries.filter { it.isAnimeNative } +
            current.source.identity).filter { it.isAvailableFor(current.media) }.distinct()

    private data class VerifiedProvider(
        val selection: PlaybackSelection,
        val server: String,
        val servers: List<String>,
        val request: NativePlaybackRequest,
    )

    private fun cancelProviderTrial() {
        providerTrial?.cancel()
        providerTrial = null
        if (ui.checkingAlternativeProvider) ui = ui.copy(checkingAlternativeProvider = false)
    }

    internal fun tryAlternativeProvider(allowHandoffRetry: Boolean = true) {
        val current = selection ?: return
        val player = controller ?: return
        val active = NativePlaybackService.activeRequest ?: return
        val requestId = NativePlaybackService.activeRequestId ?: return
        if (!ui.ready || ui.external || active.isLocalMedia || active.offlineDownloadId.isNotBlank() ||
            preparation?.isActive == true || audioEditionJob?.isActive == true || providerTrial?.isActive == true) return

        val cycleKey = com.aliflix.app.data.playbackProgressKey(current)
        val preferences = com.aliflix.app.data.PlaybackProviderRepository(this).preferences.value
        providerCycle.markVisitedIdentity(cycleKey, active.url)
        val activeIdentity = PlaybackNavigationPolicy.normalizedStreamIdentity(active.url)
        val unvisited = providerCycle.unvisitedCandidates(current, preferences, cycleKey)
        if (unvisited.isEmpty() &&
            providerCycle.revisitCandidates(current, preferences, cycleKey).isEmpty() &&
            providerCycle.unavailableSnapshot().isEmpty()
        ) {
            ui = ui.copy(message = "No other provider supports this title")
            return
        }
        val config = NetworkPlaybackProfile.current(this)
        val waveParallelism = config.maxRaceParallelism.coerceIn(2, 3)
        val perCandidateTimeout = if (config.tier == NetworkTier.SLOW) 35_000L else 28_000L
        val frameProbe = kotlinx.coroutines.sync.Semaphore(1)
        val position = player.currentPosition.coerceAtLeast(0)
        // Release any background companion-track or next-episode warmup so they never compete for WebView slots during a switch.
        companionDiscovery?.cancel(); companionOwner = null
        nextEpisodeWarmup?.cancel()
        ui = ui.copy(checkingAlternativeProvider = true, message = null)
        providerTrial = lifecycleScope.launch {
            suspend fun tryWave(
                candidates: List<PlaybackSelection>,
                parallelism: Int,
                rejectVisitedIdentities: Boolean,
            ): VerifiedProvider? {
                for (wave in candidates.chunked(parallelism)) {
                    ensureActive()
                    if (selection?.key != current.key || selection?.source != current.source ||
                        controller !== player || ui.external || NativePlaybackService.activeRequestId != requestId) {
                        return null
                    }
                    val waveWinner = try {
                        firstSuccessful(wave.mapIndexed { index, candidate -> suspend {
                            if (parallelism > 1 && index > 0) delay(250L * index)
                            val adapter = NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost)
                            var server = candidate.source.identity.displayName
                            var servers = emptyList<String>()
                            try {
                                withTimeout(perCandidateTimeout) {
                                    val request = try {
                                        adapter.resolve(
                                            candidate, position, emptySet(),
                                            onServers = { servers = it },
                                            validateSingle = false,
                                            parallelism = 1,
                                            audioLanguage = null,
                                            automaticMovieAudio = true,
                                            allowVerification = false,
                                            onServer = { server = it },
                                        )
                                    } catch (mismatch: DirectAudioLanguageMismatchException) {
                                        adapter.resolve(
                                            candidate, position, emptySet(),
                                            onServers = { servers = it },
                                            validateSingle = false,
                                            parallelism = 1,
                                            audioLanguage = null,
                                            automaticMovieAudio = false,
                                            allowVerification = false,
                                            onServer = { server = it },
                                        )
                                    }
                                    val resolvedIdentity = PlaybackNavigationPolicy.normalizedStreamIdentity(request.url)
                                    check(
                                        resolvedIdentity != activeIdentity &&
                                            (!rejectVisitedIdentities || !providerCycle.isVisitedIdentity(cycleKey, request.url)),
                                    ) { "Duplicate stream URL" }
                                    frameProbe.acquire()
                                    try {
                                        StartupStreamCache.awaitPlayable(
                                            this@NativePlayerActivity,
                                            request.copy(positionMs = position),
                                            audioLanguage = "",
                                            requireVideoFrame = true,
                                        )
                                    } finally { frameProbe.release() }
                                    VerifiedProvider(candidate, server, servers.ifEmpty { listOf(server) }, request)
                                }
                            } catch (error: Exception) {
                                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                                currentCoroutineContext().ensureActive()
                                if (com.aliflix.app.BuildConfig.DEBUG) {
                                    android.util.Log.d(
                                        "AliflixCycle",
                                        "candidate_failed:${candidate.source.identity.name}:${error.javaClass.simpleName}:${error.message?.take(80)}",
                                    )
                                }
                                // Skip a duplicate CDN URL without permanently blacklisting the provider.
                                if (error.message == "Duplicate stream URL") {
                                    providerCycle.markDuplicateCdn(cycleKey, candidate.source.identity)
                                } else {
                                    providerCycle.markUnavailable(cycleKey, candidate.source.identity)
                                }
                                throw error
                            } finally { adapter.close() }
                        } }, parallelism = parallelism)
                    } catch (cancelled: CancellationException) {
                        if (cancelled is TimeoutCancellationException) null else throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (waveWinner != null) return waveWinner
                }
                return null
            }
            try {
                val winner = withTimeoutOrNull(120_000L) {
                    val phase1 = if (unvisited.isNotEmpty()) {
                        tryWave(unvisited, waveParallelism, rejectVisitedIdentities = true)
                    } else null
                    val phase2 = phase1 ?: run {
                        providerCycle.resetDuplicateCdnForWrap(cycleKey, active.url)
                        tryWave(
                            providerCycle.revisitCandidates(current, preferences, cycleKey),
                            parallelism = 1,
                            rejectVisitedIdentities = false,
                        )
                    }
                    if (phase2 == null && unvisited.isEmpty()) {
                        tryWave(
                            providerCycle.resetUnavailableForRetry(current, preferences, cycleKey),
                            waveParallelism,
                            rejectVisitedIdentities = false,
                        )
                    } else phase2
                }
                if (selection?.key != current.key || selection?.source != current.source || controller !== player ||
                    ui.external || NativePlaybackService.activeRequestId != requestId) return@launch
                if (winner != null) handOffToProvider(winner, current, player, allowAutoRetry = allowHandoffRetry)
                else ui = ui.copy(message = "No alternate stream could be verified")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                ui = ui.copy(message = "No alternate stream could be verified")
            } finally {
                if (providerTrial === coroutineContext[Job]) {
                    providerTrial = null
                    ui = ui.copy(checkingAlternativeProvider = false)
                }
            }
        }
    }

    private fun handOffToProvider(winner: VerifiedProvider, current: PlaybackSelection, player: Player, allowAutoRetry: Boolean = true) {
        val previous = NativePlaybackService.activeRequest ?: return
        val position = player.currentPosition.coerceAtLeast(0)
        val wasPlaying = player.playWhenReady
        val previousUi = ui
        val previousCues = activeSubtitleCues
        val previousCuesJson = activeSubtitleCuesJson
        recordCurrentProgress(urgent = true)
        companionDiscovery?.cancel(); companionOwner = null
        companionCaptions.clear(); companionChoices.clear()
        subtitleJob?.cancel()
        activeSubtitleCues = emptyList()
        activeSubtitleCuesJson = null
        subtitleTimingEvidence = null
        renderCaptions(emptyList())
        player.pause()
        ui = ui.copy(stage = "Switching to ${winner.selection.source.identity.displayName}", ready = false,
            server = winner.server, availableServers = winner.servers, subtitleTracks = emptyList(),
            activeSubtitleTrack = null, subtitleError = null, error = null)
        preparation = lifecycleScope.launch {
            val candidate = winner.selection
            val request = winner.request.copy(positionMs = position, playing = false, selectionJson = candidate.nativeJson())
            try {
                withTimeout(12_000) {
                    val attempt = startNative(request)
                    awaitNativeReady(request.url, attempt)
                }
            } catch (error: Exception) {
                ensureActive()
                providerCycle.markUnavailable(com.aliflix.app.data.playbackProgressKey(current), candidate.source.identity)
                selection = current
                ui = ui.copy(server = previousUi.server, availableServers = previousUi.availableServers,
                    subtitleTracks = previousUi.subtitleTracks, activeSubtitleTrack = previousUi.activeSubtitleTrack)
                try {
                    val attempt = startNative(previous.copy(positionMs = position, playing = false, selectionJson = current.nativeJson()))
                    awaitNativeReady(previous.url, attempt)
                    activeSubtitleCues = previousCues
                    activeSubtitleCuesJson = previousCuesJson
                    if (previousCuesJson != null) {
                        NativePlaybackService.rememberOriginalSubtitles(previousCuesJson)
                        val restoredVtt = renderSubtitleVtt(
                            previousCuesJson,
                            settingsStore.settings.value.subtitleDelaySeconds,
                        )
                        NativePlaybackService.updateSubtitles(restoredVtt, previous.subtitleLanguage, previous.subtitleLabel)
                    }
                    ui = ui.copy(stage = null, ready = true, message = "Restored ${current.source.identity.displayName}")
                    if (wasPlaying) resumePreparedPlayback()
                    val cycleKey = com.aliflix.app.data.playbackProgressKey(current)
                    val prefs = com.aliflix.app.data.PlaybackProviderRepository(this@NativePlayerActivity).preferences.value
                    if (allowAutoRetry && providerCycle.unvisitedCandidates(current, prefs, cycleKey).isNotEmpty()) {
                        preparation = null
                        tryAlternativeProvider(allowHandoffRetry = false)
                    } else {
                        warmCompanionTracks(current)
                    }
                } catch (rollbackError: Exception) {
                    ensureActive()
                    ui = ui.copy(stage = null, ready = false, error = "Stream unavailable")
                }
                return@launch
            }

            triedServers.clear()
            exhaustedSources.clear()
            recoveryCount = 0
            providerCycle.markVisited(com.aliflix.app.data.playbackProgressKey(candidate), candidate.source.identity)
            providerCycle.markVisitedIdentity(com.aliflix.app.data.playbackProgressKey(candidate), winner.request.url)
            resolvedServerNames[serverCatalogueKey(candidate)] = winner.servers
            intent.putExtra("selection", candidate.nativeJson())
            rememberSuccessfulRoute(candidate, winner.server, request)
            ui = ui.copy(stage = null, ready = true, message = "Switched to ${candidate.source.identity.displayName}")
            reconcileSyncedCaptions()
            awaitStartupSubtitles(candidate, request, allowAutomaticSubtitles(), selectedSubtitleLanguage())
            if (wasPlaying) resumePreparedPlayback()
            warmNextEpisode(candidate, winner.server)
            warmCompanionTracks(candidate)
        }
    }

    /** Level-one drill-in: lists a source's servers without touching the running stream. */
    private fun browseProvider(provider: com.aliflix.app.model.PlaybackProvider) {
        val current = selection ?: return
        if (provider == current.source.identity) return
        val cached = discoveredServers[provider].orEmpty()
        if (cached.isNotEmpty()) {
            ui = ui.copy(providerDiscovery = ProviderServerDiscovery(provider = provider, servers = cached))
            return
        }
        if (ui.providerDiscovery.provider == provider && ui.providerDiscovery.loading) return
        ui = ui.copy(providerDiscovery = ProviderServerDiscovery(provider = provider, loading = true))
        discoveryJob?.cancel()
        discoveryJob = lifecycleScope.launch {
            val names = try {
                withTimeout(15_000) { discoverServerNames(provider, current) }
            } catch (_:TimeoutCancellationException) {
                ensureActive()
                emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            if (selection?.key != current.key) return@launch
            val options = names.map { name -> MoviepireServerOption(key = name, label = name, selected = false) }
            if (options.isEmpty()) {
                ui = ui.copy(providerDiscovery = ProviderServerDiscovery(provider = provider, failed = true))
            } else {
                discoveredServers[provider] = options
                ui = ui.copy(providerDiscovery = ProviderServerDiscovery(provider = provider, servers = options))
            }
        }
    }

    private fun serverCatalogueKey(value:PlaybackSelection)="${value.source.identity.name}:${value.source.baseUrl}:${value.key}"

    private fun retryProviderDiscovery() {
        ui.providerDiscovery.provider?.let(::browseProvider)
    }

    private suspend fun discoverServerNames(
        provider: com.aliflix.app.model.PlaybackProvider,
        current: PlaybackSelection,
    ): List<String> {
        val preferences = com.aliflix.app.data.PlaybackProviderRepository(this).preferences.value
        val probe = current.copy(source = preferences.sourceFor(current.media, provider))
        return when (provider) {
            com.aliflix.app.model.MobilePlaybackProvider.SERIENSTREAM -> SerienstreamNativeCatalog.links(probe).map { it.label }
            MobilePlaybackProvider.FILMO, MobilePlaybackProvider.ANIWORLD -> LinkedSiteCatalog(this).links(probe).second.map { it.label }
            MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO -> IndianPlaybackCatalogue.resolveServers(probe).map { it.server }
            com.aliflix.app.model.PlaybackProviderId.CINEJOY ->
                CineJoyNativeCatalog.fetchServers().map(CineJoyNativeCatalog::serverLabel)
            com.aliflix.app.model.MobilePlaybackProvider.MOVY,
            com.aliflix.app.model.MobilePlaybackProvider.ATLANTIC,
            com.aliflix.app.model.MobilePlaybackProvider.FLIXER,
            com.aliflix.app.model.MobilePlaybackProvider.VIXSRC,
            com.aliflix.app.model.MobilePlaybackProvider.PUNKFLIX -> listOf(provider.displayName)
            com.aliflix.app.model.PlaybackProviderId.MOVIEPIRE,
            com.aliflix.app.model.MobilePlaybackProvider.ARROWTV -> preferredNativeEmbeds(probe).map { it.first }
            com.aliflix.app.model.PlaybackProviderId.MIRURO -> listOf(provider.displayName)
            else -> FmovieNativeCatalog().embeds(probe).map { it.first }
        }
    }

    /** Level-two pick inside a source that is not playing: move playback onto it. */
    private fun selectProviderServer(
        provider: com.aliflix.app.model.PlaybackProvider,
        serverName: String,
    ) {
        val current = selection ?: return
        if (!provider.isAvailableFor(current.media) || serverName.isBlank()) return
        if(serverName == "Auto") {
            if(provider == current.source.identity && ui.ready && ui.error == null) return
            val preferences = com.aliflix.app.data.PlaybackProviderRepository(this).preferences.value
            exhaustedSources.clear();triedServers.clear();recoveryCount = 0;recordCurrentProgress(urgent=true)
            selection=current.copy(source=preferences.sourceFor(current.media,provider))
            ui=ui.copy(server="Auto",message=null)
            prepareSelection(stageLabel = "Switching to ${provider.displayName}")
            return
        }
        val known = if (provider == current.source.identity) ui.availableServers else discoveredServers[provider].orEmpty().flatMap { listOf(it.label, it.key) }
        if (serverName !in known) return
        if (provider == current.source.identity) {
            selectServer(serverName)
            return
        }
        val preferences = com.aliflix.app.data.PlaybackProviderRepository(this).preferences.value
        exhaustedSources.clear()
        triedServers.remove(serverName)
        recoveryCount = 0
        recordCurrentProgress(urgent = true)
        selection = current.copy(source = preferences.sourceFor(current.media, provider))
        ui = ui.copy(server = serverName, message = null)
        prepareSelection(
            preferredServer = serverName,
            strictPreferredServer = true,
            stageLabel = "Switching to ${provider.displayName} · $serverName",
        )
    }

    private fun resumePreparedPlayback() {
        if(talkPreparationPaused){controller?.pause();return}
        if (sceneRange?.let { it.startMs >= (controller?.duration ?: Long.MAX_VALUE) } == true) {
            ui = ui.copy(ready = false, error = "Scene unavailable")
            return
        }
        if (party.state.value.active) controller?.playWhenReady = party.state.value.data?.optBoolean("playing") == true
        else controller?.play()
    }

    private fun updateSelectionUi() {
        prepareGermanEdition()
        val activeForIntro = NativePlaybackService.activeRequest
        if (introKey != selection?.key) {
            introKey = selection?.key; introJob?.cancel(); ui = ui.copy(segments = emptyList())
            selection?.takeIf { !(activeForIntro?.isLocalMedia == true && it.media.id <= 0) }?.let { current -> introJob = lifecycleScope.launch {
                val waitDeadline = android.os.SystemClock.elapsedRealtime() + 10_000L
                while ((controller?.duration ?: 0L) <= 0L && selection?.key == current.key &&
                    android.os.SystemClock.elapsedRealtime() < waitDeadline) {
                    delay(250)
                }
                if (selection?.key != current.key) return@launch
                MobileSkipMarkers(this@NativePlayerActivity).discover(current, { controller?.duration ?: 0L }) { markers ->
                    if (selection?.key == current.key) ui = ui.copy(segments = markers)
                }
            } }
        }
        selection?.let {
            val active = NativePlaybackService.activeRequest?.takeIf { request ->
                request.isLocalMedia || runCatching { nativeSelection(request.selectionJson).key == it.key }.getOrDefault(false)
            }
            val localMedia = active?.isLocalMedia == true || isActiveLocalMedia()
            val servers = if (localMedia) emptyList() else resolvedServerNames[serverCatalogueKey(it)] ?: when {
                it.source.identity == MobilePlaybackProvider.SERIENSTREAM && active != null ->
                    active.sourceAudioChoices().map { audio -> "${audio.label} · VOE" }
                it.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY ->
                    CineJoyNativeCatalog.FALLBACK_SERVERS.map(CineJoyNativeCatalog::serverLabel)
                it.source.identity.usesMoviepire || it.source.identity == MobilePlaybackProvider.ARROWTV ->
                    preferredNativeEmbeds(it).map { pair -> pair.first }.ifEmpty { listOf("Mist", "Peach", "Nero", "VidLink", "Mistify", "VidZee", "2Embed") }
                else -> listOf(it.source.identity.displayName)
            }
            val artwork = it.media.backdropUrl
                ?: active?.localThumbnailPath?.takeIf { path -> com.aliflix.app.downloads.isSafeLocalThumbnailPath(this, path) }
            val uploaded = com.aliflix.app.downloads.LocalSubtitleStore.get(this).tracksFor(it, active?.localMediaId)
            ui = ui.copy(
                title = it.media.title,
                detail = if (it.media.type == com.aliflix.app.model.MediaType.TV)
                    "S${it.seasonNumber ?: 1} E${it.episodeNumber ?: 1}${it.episodeTitle?.let { title -> " • $title" }.orEmpty()}" else it.media.year,
                artwork = artwork,
                episodes = it.availableEpisodes,
                episodeNumber = it.episodeNumber,
                availableServers = servers,
                availableProviders = if (localMedia) emptyList() else availableProvidersFor(it),
                playbackSelection = it,
                sourceAudioOptions = if (localMedia) emptyList() else active?.let(::mergedAudioChoices) ?: ui.sourceAudioOptions,
                sourceAudioLanguage = active?.sourceAudioLanguage ?: ui.sourceAudioLanguage,
                companionAudioId = active?.companionChoiceId(),
                uploadedSubtitles = uploaded,
                isLocalMedia = localMedia,
            )
        }
    }

    internal fun selectServer(serverName: String) {
        if (serverName.equals(ui.server, ignoreCase = true) && controller?.playbackState == Player.STATE_READY) return
        recordCurrentProgress(urgent = true)
        ui = ui.copy(server = serverName, message = null)
        prepareSelection(
            preferredServer = serverName,
            strictPreferredServer = true,
            stageLabel = "Switching to $serverName",
        )
    }

    private var audioEditionJob: Job? = null
    private var audioEditionRollback: NativePlaybackRequest? = null
    private data class PreparedCompanion(val provider: PlaybackProvider, val request: NativePlaybackRequest, val resolvedAt: Long,
        val offsetMs: Long = 0, val matchedVideo: NativePlaybackRequest? = null, val server: String = "")
    private var companionDiscovery: Job? = null
    private var companionOwner: Pair<String, String>? = null
    private val companionChoices = mutableMapOf<String, PreparedCompanion>()
    private val companionCaptions = mutableListOf<SubtitleTrack>()
    private var primaryBeforeCompanion: Pair<NativePlaybackRequest, String>? = null

    private fun NativePlaybackRequest.companionChoiceId(): String? = companionAudio()?.let { donor ->
        runCatching { nativeSelection(donor.selectionJson).source.identity.name }.getOrNull()?.let { source ->
            "$COMPANION_AUDIO_PREFIX$source:${donor.sourceAudioLanguage}"
        }
    }

    private fun mergedAudioChoices(request: NativePlaybackRequest): List<SourceAudioOption> {
        val current = selection ?: return request.sourceAudioChoices()
        val attached = request.companionAudio()
        val alternatives = if (companionOwner == (current.key to request.url)) companionChoices.map { (id, donor) ->
            val language = donor.request.sourceAudioLanguage
            SourceAudioOption(language, "${formatAudioTrackLabel(language, null)} · ${donor.provider.displayName}", id)
        } else emptyList()
        val attachedId = request.companionChoiceId()
        val attachedChoice = if (attached != null && attachedId != null && alternatives.none { it.id == attachedId }) {
            val provider = runCatching { nativeSelection(attached.selectionJson).source.identity.displayName }.getOrNull()
            SourceAudioOption(attached.sourceAudioLanguage, listOfNotNull(formatAudioTrackLabel(attached.sourceAudioLanguage, null), provider).joinToString(" · "), attachedId)
        } else null
        val restore = attached?.let {
            val previous = primaryBeforeCompanion?.first?.let { saved -> runCatching { nativeSelection(saved.selectionJson).source.identity }.getOrNull() }
            SourceAudioOption("", "Audio from ${(previous ?: current.source.identity).displayName}", PRIMARY_AUDIO_CHOICE)
        }
        return request.sourceAudioChoices() + alternatives + listOfNotNull(attachedChoice, restore)
    }

    private fun warmCompanionTracks(current: PlaybackSelection) {
        val base = NativePlaybackService.activeRequest ?: return
        if (base.isLocalMedia || base.offlineDownloadId.isNotBlank() || ui.external || sceneRange != null) return
        val owner = current.key to base.url
        if (companionOwner == owner) return
        companionDiscovery?.cancel()
        companionOwner = owner
        companionChoices.clear()
        companionCaptions.clear()
        companionDiscovery = lifecycleScope.launch {
            fun ownsPlayback() = selection?.key == current.key && NativePlaybackService.activeStreamUrl == base.url
            if (NetworkPlaybackProfile.current(this@NativePlayerActivity).deferBackgroundWarmups) {
                var waitedMs = 0L
                while (isActive && ownsPlayback() && waitedMs < 12_000L) {
                    val p = controller
                    if (p != null && p.isPlaying && (p.bufferedPosition - p.currentPosition) >= 8_000L) break
                    delay(400L)
                    waitedMs += 400L
                }
                if (!ownsPlayback()) return@launch
            }
            // Brief grace window so rapid manual Next Provider switches never fight background WebViews.
            delay(4_000L)
            if (!ownsPlayback()) return@launch
            launch {
                val captions = FlixerSubtitleRepository.tracks(current)
                if (ownsPlayback()) publishCompanionCaptions(captions)
            }
            val duration = controller?.duration ?: 0L
            if (duration <= 0) return@launch
            val preferences = com.aliflix.app.data.PlaybackProviderRepository(this@NativePlayerActivity).preferences.value
            val catalogue = if (current.media.type == com.aliflix.app.model.MediaType.MOVIE) MobilePlaybackProvider.FILMO else null
            val baseFrames = async(start = CoroutineStart.LAZY) {
                try { companionFrames(this@NativePlayerActivity, base, duration) }
                catch (error: Exception) {
                    ensureActive()
                    if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Primary frames: ${error.javaClass.simpleName}")
                    emptyList()
                }
            }
            val specialist = if (catalogue != null && catalogue != current.source.identity) launch {
                try {
                    val donor = resolveCompanion(current.copy(source = preferences.sourceFor(current.media, catalogue)), "de")
                    if (donor != null) {
                        val matched = try {
                            withTimeoutOrNull(10_000) { verifyCompanion(current, donor, duration, baseFrames, ownsPlayback = ::ownsPlayback) } == true
                        } catch (error: Exception) {
                            ensureActive()
                            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Primary match: ${error.javaClass.simpleName}")
                            false
                        }
                        if (!matched && ownsPlayback()) matchFilmoToAlternateVideo(current, donor, ::ownsPlayback)
                    }
                } catch (error: Exception) {
                    ensureActive()
                    if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Filmo track discovery: ${error.javaClass.simpleName}")
                }
            } else null
            // Give the title-specific catalogue its own slot. Pure-HTTP mirrors can supply additional tracks
            // without spinning up background WebViews during active playback (Flixer subtitles already loaded above).
            val mirrors = launch {
                val general = listOf(PlaybackProviderId.CINEJOY, MobilePlaybackProvider.PUNKFLIX, MobilePlaybackProvider.VIXSRC)
                    .distinct().filter { it != current.source.identity && it != catalogue && it.isAvailableFor(current.media) }
                for (provider in general.take(2)) {
                    if (!ownsPlayback()) break
                    try {
                        val donor = resolveCompanion(current.copy(source = preferences.sourceFor(current.media, provider)), null)
                        if (donor != null && verifyCompanion(current, donor, duration, baseFrames, ownsPlayback = ::ownsPlayback)) break
                    } catch (_: Exception) { ensureActive() }
                }
            }
            specialist?.join()
            mirrors.join()
            baseFrames.cancel()
        }
    }

    private suspend fun resolveCompanion(target: PlaybackSelection, language: String?, movieStartup: Boolean = false): PreparedCompanion? {
        val adapter = NativeStreamResolver(this, progress, resolverHost)
        return try {
            withTimeoutOrNull(24_000) {
                var server = target.source.identity.displayName
                val preferred = "Cinezo".takeIf { movieStartup && target.source.identity == MobilePlaybackProvider.ARROWTV }
                val resolved = adapter.resolve(target, 0, emptySet(), preferredServer = preferred, parallelism = 1,
                    audioLanguage = language, automaticMovieAudio = movieStartup, allowVerification = false) { server = it }
                val request = if (movieStartup) resolved.withMovieStartupAudio(target) else resolved
                PreparedCompanion(target.source.identity, request, android.os.SystemClock.elapsedRealtime(), server = server)
            }
        } finally { adapter.close() }
    }

    private suspend fun verifyCompanion(current: PlaybackSelection, donor: PreparedCompanion, duration: Long,
        baseFrames: Deferred<List<CompanionFrame>>, donorInfo: AudioStreamInspection? = null, ownsPlayback: () -> Boolean): Boolean {
        val info = donorInfo ?: inspectAudioStream(this, donor.request)
        if (!companionDurationsMatch(duration, info.durationMs) || !ownsPlayback()) {
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${donor.provider.name}: incompatible durations $duration / ${info.durationMs}")
            return false
        }
        val frames = baseFrames.await()
        val offset = if (frames.isEmpty()) null else companionOffset(this, donor.request, frames, duration, info.durationMs)
        if (offset == null || offset < 0 || !ownsPlayback()) {
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${donor.provider.name}: no usable clock (samples=${frames.size}, offset=$offset)")
            return false
        }
        return publishVerifiedCompanion(current, donor, info, offset)
    }

    private fun publishVerifiedCompanion(current: PlaybackSelection, donor: PreparedCompanion, info: AudioStreamInspection, offset: Long): Boolean {
        val captions = donor.request.sourceCaptionTracks(donor.provider.displayName).map { it.copy(timingOffsetMs = offset) }
        val languages = info.verifiedLanguages(donor.request.sourceAudioLanguage)
        for (language in languages) {
            val id = "$COMPANION_AUDIO_PREFIX${donor.provider.name}:$language"
            companionChoices[id] = donor.copy(request = donor.request.copy(sourceAudioLanguage = language), offsetMs = offset)
        }
        if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${donor.provider.name}: matched offset=$offset audio=$languages captions=${captions.size}")
        if (donor.matchedVideo == null) publishCompanionCaptions(captions)
        val active = NativePlaybackService.activeRequest ?: return false
        if (selection?.key == current.key) ui = ui.copy(sourceAudioOptions = mergedAudioChoices(active))
        return languages.isNotEmpty() || captions.isNotEmpty()
    }

    private suspend fun matchFilmoToAlternateVideo(current: PlaybackSelection, donor: PreparedCompanion,
        ownsPlayback: () -> Boolean, only: PlaybackProvider? = null): Boolean {
        val info = inspectAudioStream(this, donor.request)
        val preferences = com.aliflix.app.data.PlaybackProviderRepository(this).preferences.value
        val providers = listOf(MobilePlaybackProvider.ARROWTV, PlaybackProviderId.MOVIEPIRE, MobilePlaybackProvider.MOVY)
            .filter { (it != current.source.identity || it == MobilePlaybackProvider.ARROWTV) && (only == null || it == only) }
        for (provider in providers) {
            if (!ownsPlayback()) return false
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Checking ${provider.name} video for Filmo audio")
            val video = withTimeoutOrNull(32_000) {
                try { resolveCompanion(current.copy(source = preferences.sourceFor(current.media, provider)), null, movieStartup = true) }
                catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${provider.name} video: ${error.javaClass.simpleName}")
                    null
                }
            } ?: continue
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${provider.name} video server=${video.server}")
            val matched = withTimeoutOrNull(33_000) {
                try {
                    val duration = inspectAudioStream(this@NativePlayerActivity, video.request).durationMs
                    if (!companionDurationsMatch(duration, info.durationMs)) {
                        if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${provider.name} durations $duration / ${info.durationMs}")
                        return@withTimeoutOrNull false
                    }
                    val paired = donor.copy(matchedVideo = video.request, server = video.server)
                    if (current.media.id == 14836 && provider == MobilePlaybackProvider.ARROWTV) {
                        val knownOffset = try { verifiedCoralineOffset(this@NativePlayerActivity, video.request, donor.request) }
                        catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
                        if (knownOffset != null && ownsPlayback()) return@withTimeoutOrNull publishVerifiedCompanion(current, paired, info, knownOffset)
                    }
                    coroutineScope {
                        val frames = async { companionFrames(this@NativePlayerActivity, video.request, duration) }
                        verifyCompanion(current, paired, duration, frames, info, ownsPlayback)
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${provider.name} clock: ${error.javaClass.simpleName}")
                    false
                }
            }
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "${provider.name} match=$matched")
            if (matched == true) return true
        }
        return false
    }

    private fun publishCompanionCaptions(captions: List<SubtitleTrack>) {
        val new = captions.filterNot { caption -> companionCaptions.any { it.downloadToken == caption.downloadToken } }
        companionCaptions.addAll(new)
        if (new.isNotEmpty()) ui = ui.copy(subtitleTracks = normalizeMobileSubtitleTracks(ui.subtitleTracks + new))
    }

    private fun selectCompanionAudio(id: String) {
        val current = selection ?: return
        val base = NativePlaybackService.activeRequest ?: return
        if (ui.external || sceneRange != null || base.offlineDownloadId.isNotBlank() ||
            audioEditionJob?.isActive == true || preparation?.isActive == true || id == base.companionChoiceId()) return
        val choice = if (id == PRIMARY_AUDIO_CHOICE) null else {
            if (companionOwner != (current.key to base.url)) return
            companionChoices[id] ?: return
        }
        val position = controller?.currentPosition ?: base.positionMs
        var playing = controller?.playWhenReady == true
        val captionJson = activeSubtitleCuesJson
        val cues = activeSubtitleCues
        val originalPrimary = primaryBeforeCompanion
        ui = ui.copy(pendingSourceAudioLanguage = id, message = null)
        audioEditionJob = lifecycleScope.launch {
            var applied = false
            try {
                var prepared = choice
                if (choice != null && android.os.SystemClock.elapsedRealtime() - choice.resolvedAt > 180_000) {
                    val preferences = com.aliflix.app.data.PlaybackProviderRepository(this@NativePlayerActivity).preferences.value
                    val target = current.copy(source = preferences.sourceFor(current.media, choice.provider))
                    val refreshed = checkNotNull(resolveCompanion(target, choice.request.sourceAudioLanguage.takeIf { choice.provider.hasSourceEditions }))
                    fun ownsPlayback() = selection?.key == current.key && NativePlaybackService.activeStreamUrl == base.url
                    val alternate = choice.matchedVideo?.let { nativeSelection(it.selectionJson).source.identity }
                    if (alternate != null) check(matchFilmoToAlternateVideo(current, refreshed, ::ownsPlayback, alternate))
                    else {
                        val duration = controller?.duration ?: 0L
                        val baseFrames = async(start = CoroutineStart.LAZY) { companionFrames(this@NativePlayerActivity, base, duration) }
                        try { check(verifyCompanion(current, refreshed, duration, baseFrames, ownsPlayback = ::ownsPlayback)) }
                        finally { baseFrames.cancel() }
                    }
                    prepared = checkNotNull(companionChoices[id])
                }
                val donor = prepared?.request
                val latestPosition = controller?.currentPosition ?: position
                playing = controller?.playWhenReady == true
                val video = if (id == PRIMARY_AUDIO_CHOICE) originalPrimary?.first ?: base else prepared?.matchedVideo ?: base
                if (video.url != base.url && id != PRIMARY_AUDIO_CHOICE && originalPrimary == null) primaryBeforeCompanion = base to ui.server
                val request = video.copy(positionMs = latestPosition, playing = playing && !party.state.value.active && video.url == base.url,
                    companionAudioJson = donor?.toJson().orEmpty(), companionAudioOffsetMs = prepared?.offsetMs ?: 0)
                if (video.url != base.url) {
                    activeSubtitleCues = emptyList()
                    activeSubtitleCuesJson = null
                }
                val attempt = startNative(request)
                applied = true
                withTimeout(12_000) { awaitNativeReady(request.url, attempt) }
                check(donor == null || (NativePlaybackService.hasSelectedAudio &&
                    normalizedAudioLanguage(NativePlaybackService.selectedAudioLanguage()) == donor.sourceAudioLanguage))
                if (id == PRIMARY_AUDIO_CHOICE) primaryBeforeCompanion = null
                val server = if (id == PRIMARY_AUDIO_CHOICE) originalPrimary?.second else prepared?.server.takeIf { video.url != base.url }
                intent.putExtra("selection", request.selectionJson)
                ui = ui.copy(pendingSourceAudioLanguage = null, stage = null, ready = true, server = server ?: ui.server)
                if (video.url != base.url) {
                    awaitStartupSubtitles(current, request, allowAutomaticSubtitles(), selectedSubtitleLanguage())
                    if (playing && !party.state.value.active) resumePreparedPlayback()
                }
            } catch (error: Exception) {
                ensureActive()
                primaryBeforeCompanion = originalPrimary
                if (applied) {
                    val rollback = startNative(base.copy(positionMs = controller?.currentPosition?.takeIf { it > 0 } ?: position,
                        playing = playing && !party.state.value.active))
                    try { withTimeoutOrNull(12_000) { awaitNativeReady(base.url, rollback) } }
                    catch (_: Exception) { ensureActive() }
                }
                ui = ui.copy(pendingSourceAudioLanguage = null, message = "Audio unavailable")
            } finally {
                if (applied && isActive && NativePlaybackService.activeStreamUrl == base.url) {
                    activeSubtitleCuesJson = captionJson
                    activeSubtitleCues = cues
                    if (captionJson != null) {
                        NativePlaybackService.rememberOriginalSubtitles(captionJson)
                        NativePlaybackService.updateSubtitles(renderSubtitleVtt(captionJson, settingsStore.settings.value.subtitleDelaySeconds),
                            base.subtitleLanguage, base.subtitleLabel)
                    }
                }
                if (applied && isActive && party.state.value.active) resumePreparedPlayback()
            }
        }
    }

    internal fun selectSourceAudio(language: String) {
        if (language == PRIMARY_AUDIO_CHOICE || language.startsWith(COMPANION_AUDIO_PREFIX)) {
            selectCompanionAudio(language)
            return
        }
        val current = selection ?: return
        if (!current.source.identity.hasSourceEditions || ui.external ||
            NativePlaybackService.activeRequest?.offlineDownloadId?.isNotBlank() == true ||
            ui.sourceAudioOptions.none { it.language == language }) return
        if (ui.pendingSourceAudioLanguage == language || (ui.pendingSourceAudioLanguage == null && ui.sourceAudioLanguage == language)) return
        val active = NativePlaybackService.activeRequest ?: return
        cancelProviderTrial()
        val target = current
        if (audioEditionRollback == null) audioEditionRollback = active
        audioEditionJob?.cancel()
        var position = controller?.currentPosition?.takeIf { it > 0L } ?: active.positionMs
        var playing = controller?.playWhenReady == true
        val owner = current.key
        ui = ui.copy(pendingSourceAudioLanguage = language, message = null)
        audioEditionJob = lifecycleScope.launch {
            val adapter = NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost)
            var replaced = false
            try {
                var resolvedServer=ui.server
                val resolved = withTimeout(60_000) { adapter.resolve(target, position, emptySet(), audioLanguage = language) { resolvedServer=it } }
                ensureActive()
                if (selection?.key != owner || selection?.source != current.source) return@launch
                position = controller?.currentPosition?.takeIf { it > 0L } ?: NativePlaybackService.activeRequest?.positionMs ?: position
                playing = controller?.playWhenReady == true
                val captions = NativePlaybackService.activeRequest ?: active
                val originalCaptions = activeSubtitleCuesJson
                val originalCues = activeSubtitleCues
                val attempt = startNative(resolved.copy(positionMs = position, playing = playing && !party.state.value.active, selectionJson = target.nativeJson(), sourceAudioLanguage = language,
                    subtitlesVtt = captions.subtitlesVtt, subtitleLanguage = captions.subtitleLanguage,
                    subtitleLabel = captions.subtitleLabel))
                // The new soundtrack invalidates its old automatic clock, not
                // the user's chosen caption edition or manual delay.
                activeSubtitleCuesJson = originalCaptions
                activeSubtitleCues = originalCues
                replaced = true
                awaitNativeReady(resolved.url, attempt)
                if (originalCaptions != null) {
                    NativePlaybackService.rememberOriginalSubtitles(originalCaptions)
                    NativePlaybackService.updateSubtitles(correctedMobileVtt(originalCues, null,
                        settingsStore.settings.value.subtitleDelaySeconds), captions.subtitleLanguage, captions.subtitleLabel)
                }
                getSharedPreferences("serienstream-audio", MODE_PRIVATE).edit().putString(current.media.key, language).apply()
                ui = ui.copy(sourceAudioLanguage = language, pendingSourceAudioLanguage = null,
                    server = resolvedServer, stage = null, ready = true)
                audioEditionRollback = null
                reconcileSyncedCaptions()
                refreshAudioCorrection()
                maybeHealActDrift()
                if (party.state.value.active) resumePreparedPlayback()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (selection?.key == owner && (selection?.source == current.source || selection?.source == target.source)) {
                    val previous = audioEditionRollback
                    if (replaced && previous != null) {
                        position = controller?.currentPosition?.takeIf { it > 0L } ?: position
                        playing = controller?.playWhenReady == true
                        val attempt = startNative(previous.copy(positionMs = position, playing = playing && !party.state.value.active))
                        runCatching { awaitNativeReady(previous.url, attempt) }
                        ui = ui.copy(sourceAudioLanguage = previous.sourceAudioLanguage)
                        if (party.state.value.active) resumePreparedPlayback()
                    }
                    ui = ui.copy(pendingSourceAudioLanguage = null, message = "Audio unavailable")
                    audioEditionRollback = null
                }
            } finally { adapter.close() }
        }
    }

    private val routeStore by lazy { PlaybackRouteStore(java.io.File(noBackupFilesDir, "playback-routes")) }

    private fun prepareSelection(positionMs: Long? = null, preferredServer: String? = null,
        strictPreferredServer: Boolean = false, refreshProvider: PlaybackProvider? = null,
        stageLabel: String? = null) {
        debugPrepareSelectionCount++
        cancelProviderTrial()
        audioEditionJob?.cancel(); audioEditionRollback = null
        ui = ui.copy(pendingSourceAudioLanguage = null)
        val current = selection ?: return
        if (isActiveLocalMedia()) return
        regionalWatchLookup?.cancel()
        ui = ui.copy(regionalWatchLink = null)
        companionDiscovery?.cancel(); companionOwner = null
        companionCaptions.clear(); companionChoices.clear()
        primaryBeforeCompanion = null
        invalidateSubtitleWork()
        automaticAttemptKey = null
        automaticAttemptFailures = 0
        autoSyncedCorrectionKey = null
        autoSyncScheduleJob?.cancel(); autoSyncScheduleJob = null
        // Server lists are per title and per episode, so never reuse a stale browse result.
        discoveryJob?.cancel()
        discoveredServers.clear()
        ui = ui.copy(providerDiscovery = ProviderServerDiscovery(), videoReleaseInfo = null)
        recordCurrentProgress(urgent = true)
        val startingSource = current.source
        val active = NativePlaybackService.activeRequest?.selectionJson?.let { runCatching { nativeSelection(it) }.getOrNull() }
        val resume = positionMs ?: controller?.takeIf {
            sceneRange == NativePlaybackService.activeScene &&
                mobileSameContent(active, current) && NativePlaybackService.playbackReady && it.currentPosition > 0
        }?.currentPosition ?: sceneRange?.startMs ?: mobileSavedResumeMs(progress.progressFor(current))
        if (warmingEpisodeKey != current.key) nextEpisodeWarmup?.cancel()
        preparation?.cancel(); resolver?.close(); resolver = null; subtitleJob?.cancel()
        val offlineStore = com.aliflix.app.downloads.OfflineDownloads.get(this)
        val offlineKey = com.aliflix.app.data.playbackProgressKey(current)
        val cached = offlineStore.entries.value.firstOrNull {
            it.id == offlineKey && it.download.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED
        }?.download ?: offlineStore.manager.downloadIndex.getDownload(offlineKey)
        if (cached?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) {
            val saved = NativePlaybackRequest.fromJson(org.json.JSONObject(String(cached.request.data, Charsets.UTF_8)).getString("playback"))
            val downloadedEpisodes = offlineStore.entries.value.filter { it.download.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED && it.selection.media.key == current.media.key }
                .mapNotNull { it.selection.let { s -> if (s.media.type == com.aliflix.app.model.MediaType.TV) com.aliflix.app.model.Episode(s.seasonNumber ?: 1, s.episodeNumber ?: 1, s.episodeTitle.orEmpty()) else null } }
            selection = current.copy(availableEpisodes = downloadedEpisodes)
            ui = ui.copy(stage = "Loading download", error = null, ready = false, server = "", availableServers = emptyList())
            activeSubtitleCues = emptyList()
            activeSubtitleCuesJson = null
            renderCaptions(emptyList())
            controller?.pause()
            preparation = lifecycleScope.launch {
                try {
                    val offlineReq = saved.copy(positionMs = resume, playing = false, selectionJson = selection!!.nativeJson())
                    val attempt = startNative(offlineReq)
                    awaitNativeReady(saved.url, attempt)
                    ui = ui.copy(stage = null, ready = true, error = null)
                    if (activeSubtitleCues.isEmpty() && !NativePlaybackService.embeddedSubtitlesActive && hasInternetConnection()) {
                        awaitStartupSubtitles(selection!!, offlineReq, allowAutomaticSubtitles(), selectedSubtitleLanguage())
                    }
                    resumePreparedPlayback()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    controller?.pause()
                    ui = ui.copy(stage = null, ready = false, error = "Download unavailable. Retry.")
                }
            }
            return
        }
        if (!hasInternetConnection()) {
            controller?.pause()
            ui = ui.copy(stage = null, ready = false, error = "Connect to the internet and try again")
            return
        }
        subtitleTimingEvidence = null
        activeSubtitleCues = emptyList()
        activeSubtitleCuesJson = null
        renderCaptions(emptyList())
        controller?.pause()
        if (preferredServer != null) {
            exhaustedSources.remove(current.source.identity)
            triedServers.remove(preferredServer)
        }
        val defaultServers = resolvedServerNames[serverCatalogueKey(current)] ?: when {
            current.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY ->
                CineJoyNativeCatalog.FALLBACK_SERVERS.map(CineJoyNativeCatalog::serverLabel)
            current.source.identity.usesMoviepire || current.source.identity == MobilePlaybackProvider.ARROWTV ->
                preferredNativeEmbeds(current).map { pair -> pair.first }.ifEmpty { listOf("Mist", "Peach", "Nero", "VidLink", "Mistify", "VidZee", "2Embed") }
            else -> listOf(current.source.identity.displayName)
        }
        ui = ui.copy(
            stage = stageLabel ?: "Preparing your video",
            error = null,
            ready = false,
            server = preferredServer ?: ui.server,
            availableServers = defaultServers,
            subtitleTracks = emptyList(),
            activeSubtitleTrack = null,
            message = null,
            verificationRequired = false,
        )
        updateSelectionUi()
        preparation = lifecycleScope.launch {
            val auto = allowAutomaticSubtitles()
            val language = selectedSubtitleLanguage()
            val subtitlesWanted = auto || (hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false))
            val prefetchLang = if (hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false)) {
                canonicalSubtitleLanguageCode(subtitleChoices.getString("language", language) ?: language)
            } else language
            val prefetchKey = "${subtitleContentKey(current)}:$prefetchLang"
            val prefetchedSearch = if (subtitlesWanted && current.media.id > 0) {
                async(Dispatchers.IO) {
                    withTimeoutOrNull(8_000L) {
                        SubtitleRepository().search(current, prefetchLang).getOrDefault(emptyList())
                    }.orEmpty()
                }.also { prefetchedSubtitleTracks = prefetchKey to it }
            } else null
            val originalCaptions = if (subtitlesWanted && current.source.identity == com.aliflix.app.model.MobilePlaybackProvider.FLIXER)
                launch {
                    try { FlixerSubtitleRepository.tracks(current) }
                    catch (_: Exception) { ensureActive() }
                } else null
            try {
                val preferences = com.aliflix.app.data.PlaybackProviderRepository(this@NativePlayerActivity).preferences.value
                val animeSeries = current.media.type == com.aliflix.app.model.MediaType.TV && current.media.isJapaneseAnime
                val history = getSharedPreferences("native-resolver-performance", MODE_PRIVATE)
                val seriesKey = "series:${current.media.key}"
                var detailWarm = if (preferredServer == null) DetailPreloadStore.take(current, resume)
                    else null
                val savedRoute = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (refreshProvider != null) routeStore.invalidateStream(current)
                    routeStore.load(current)
                }
                    ?.takeIf { preferredServer == null &&
                        current.source.identity != com.aliflix.app.model.PlaybackProviderId.CINEJOY &&
                        it.selection.source == current.source &&
                        (!animeSeries || it.selection.source.identity.isAnimeNative) &&
                        it.selection.source.identity !in exhaustedSources &&
                        (!current.source.identity.isAnimeNative || it.selection.source.identity == current.source.identity) }
                    ?.takeIf { route -> route.request?.let { acceptsAutomaticMovieAudio(route.selection, it) } != false }
                val savedProvider = savedRoute?.selection?.source?.identity?.name
                    ?: history.getString("$seriesKey:provider", null)?.takeIf { it == current.source.identity.name }
                val sources = (listOfNotNull(savedRoute?.selection) + playbackSourceFallbacks(current, preferences))
                    .distinctBy { it.source }
                    .filter { it.source.identity !in exhaustedSources || it.source.identity == refreshProvider }
                val orderedSources = sources.sortedBy {
                    (if (animeSeries && preferredServer == null && !it.source.identity.isAnimeNative) 2 else 0) +
                        if (it.source.identity.name == savedProvider) 0 else 1
                }
                val excludedBySource = mutableMapOf<com.aliflix.app.model.PlaybackProvider, MutableSet<String>>()
                excludedBySource[current.source.identity] = triedServers.toMutableSet()
                val attemptsBySource = mutableMapOf<com.aliflix.app.model.PlaybackProvider, Int>()
                val refreshable = listOfNotNull(refreshProvider).toMutableSet()
                val audioMismatchSources = mutableSetOf<com.aliflix.app.model.PlaybackProvider>()
                var refreshPass = false
                var relaxedAudioPass = false
                val cineJoyRetries = mutableMapOf<String, Int>()
                var cineJoyRetryServer: String? = null
                var cineJoyLowQuality = false
                var tryPinnedServer = strictPreferredServer
                if (detailWarm == null && refreshProvider == null && savedRoute?.request != null && triedServers.isEmpty()) {
                    val restored = savedRoute.selection
                    val request = savedRoute.request.withMovieStartupAudio(restored).copy(positionMs = resume, playing = false,
                        selectionJson = restored.nativeJson(), preferEmbeddedSubtitles = auto, subtitleLanguage = language.lowercase())
                    try {
                        ui = ui.copy(server = savedRoute.server)
                        val attempt = startNative(request)
                        withTimeout(4_000) { awaitNativeReady(request.url, attempt, restored.expectsAudio()) }
                        verifyNativeDuration(controller?.duration ?: 0L, nativeDurationRange(awaitEpisodeDurationMetadata(restored)))
                        val restoredCycleKey = com.aliflix.app.data.playbackProgressKey(restored)
                        providerCycle.markVisited(restoredCycleKey, restored.source.identity)
                        providerCycle.markVisitedIdentity(restoredCycleKey, request.url)
                        intent.putExtra("selection", restored.nativeJson())
                        exhaustedSources.clear()
                        ui = ui.copy(stage = null, ready = true, error = null)
                        reconcileSyncedCaptions()
                        awaitStartupSubtitles(restored, request, auto, language)
                        resumePreparedPlayback()
                        warmNextEpisode(restored, savedRoute.server)
                        warmCompanionTracks(restored)
                        return@launch
                    } catch (error: Exception) {
                        ensureActive()
                        controller?.stop()
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { routeStore.invalidateStream(current) }
                        // Refresh this exact server before permitting any other provider.
                    }
                }
                for (attempt in 0 until orderedSources.size + 16) {
                    ensureActive()
                    var candidates = orderedSources.filter { it.source.identity !in exhaustedSources }
                    if (candidates.isEmpty() && !refreshPass && refreshable.isNotEmpty()) {
                        refreshPass = true
                        candidates = orderedSources.filter { it.source.identity in refreshable }.take(4)
                        for (candidate in candidates) {
                            exhaustedSources.remove(candidate.source.identity)
                            excludedBySource.remove(candidate.source.identity)
                        }
                        cineJoyRetryServer = null
                    }
                    if (candidates.isEmpty() && !relaxedAudioPass && !strictPreferredServer && audioMismatchSources.isNotEmpty()) {
                        relaxedAudioPass = true
                        candidates = orderedSources.filter { it.source.identity in audioMismatchSources }
                        for (candidate in candidates) {
                            exhaustedSources.remove(candidate.source.identity)
                            excludedBySource.remove(candidate.source.identity)
                            attemptsBySource.remove(candidate.source.identity)
                        }
                    }
                    if (candidates.isEmpty()) break
                    val pinned = tryPinnedServer && preferredServer != null
                    val batch = if (pinned) listOf(candidates.first { it.source == startingSource }) else initialPlaybackRace(candidates)
                    tryPinnedServer = false
                    if (warmingEpisodeKey == current.key && nextEpisodeWarmup?.isActive == true) {
                        kotlinx.coroutines.withTimeoutOrNull(2_000) { nextEpisodeWarmup?.join() }
                        if (nextEpisodeWarmup?.isActive == true) nextEpisodeWarmup?.cancel()
                    }
                    val warmed = (detailWarm ?: warmedEpisode?.takeIf { it.first.key == current.key && preferredServer == null && android.os.SystemClock.elapsedRealtime() - warmedAt < 120_000 }?.let { it.copy(third = it.third.copy(positionMs = resume)) })
                        ?.takeIf { pinned || relaxedAudioPass || acceptsAutomaticMovieAudio(it.first, it.third) }
                    detailWarm = null
                    warmedEpisode = null
                    val raceQualityGraceMs = if (!pinned &&
                        NetworkPlaybackProfile.current(this@NativePlayerActivity).tier != NetworkTier.SLOW &&
                        settingsStore.settings.value.preferredVideoQuality != PreferredVideoQuality.LOW
                    ) 650L else 0L
                    val winner = try {
                        warmed ?: racePlaybackSources(
                            candidates = batch,
                            qualityGraceMs = raceQualityGraceMs,
                            qualityScore = { (_, _, resolvedRequest) -> cachedStreamHeight(resolvedRequest) },
                        ) { candidate ->
                            val adapter = NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost)
                            var server = ""
                            val attemptStartedAt = android.os.SystemClock.elapsedRealtime()
                            val isSlow = NetworkPlaybackProfile.current(this@NativePlayerActivity).tier == NetworkTier.SLOW
                            val excluded = excludedBySource.getOrPut(candidate.source.identity) { mutableSetOf() }
                            val savedServer = if (candidate.source == savedRoute?.selection?.source) savedRoute.server else if (candidate.source.identity.name == savedProvider) history.getString("$seriesKey:server", null) else null
                            try {
                                val baseBudget: Long = when {
                                    candidate.source.identity == MobilePlaybackProvider.MOVY -> 15_000
                                    batch.size > 1 && !pinned && candidate.source.identity in setOf(
                                        com.aliflix.app.model.MobilePlaybackProvider.SERIENSTREAM,
                                        MobilePlaybackProvider.FILMO,
                                        MobilePlaybackProvider.ANIWORLD,
                                        com.aliflix.app.model.PlaybackProviderId.MIRURO,
                                    ) -> 30_000
                                    batch.size > 1 && !pinned && candidate.source.identity in setOf(
                                        MobilePlaybackProvider.VIXSRC,
                                        MobilePlaybackProvider.PUNKFLIX,
                                    ) -> 12_000
                                    batch.size > 1 && !pinned -> 28_000
                                    candidate.source.identity in setOf(
                                        com.aliflix.app.model.MobilePlaybackProvider.SERIENSTREAM,
                                        MobilePlaybackProvider.FILMO,
                                        MobilePlaybackProvider.ANIWORLD,
                                    ) -> 60_000
                                    candidate.source.identity in setOf(MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO) -> 30_000
                                    candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.MIRURO -> 45_000
                                    candidate.source.identity in setOf(
                                        com.aliflix.app.model.PlaybackProviderId.CINEJOY,
                                        com.aliflix.app.model.MobilePlaybackProvider.FLIXER,
                                        com.aliflix.app.model.MobilePlaybackProvider.ARROWTV,
                                        com.aliflix.app.model.MobilePlaybackProvider.ATLANTIC,
                                    ) -> 35_000
                                    candidate.source.identity in setOf(
                                        com.aliflix.app.model.PlaybackProviderId.MOVIEPIRE,
                                        com.aliflix.app.model.PlaybackProviderId.RAMOFLIX,
                                    ) -> 30_000
                                    else -> 20_000
                                }
                                val budget = if (isSlow) (baseBudget * 4 / 3) else baseBudget
                                val request = withTimeout(if (refreshPass) minOf(budget, 15_000L) else budget) {
                                    adapter.resolve(candidate, resume, excluded, strictPreferredServer = pinned || (candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY && cineJoyRetryServer != null),
                                        validateSingle = true,
                                        parallelism = if (batch.size > 1) 1 else 2,
                                        automaticMovieAudio = !pinned && !relaxedAudioPass,
                                        allowVerification = pinned,
                                        audioLanguage = if (!relaxedAudioPass && candidate.source.identity.hasSourceEditions && preferredServer == null)
                                            getSharedPreferences("serienstream-audio", MODE_PRIVATE).getString(candidate.media.key, null) else null,
                                        forceLowQuality = candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY && cineJoyLowQuality,
                                        preferredServer = (if (candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY) cineJoyRetryServer else null) ?: (if (candidate.source == startingSource) preferredServer?.takeUnless { it in excluded } else null) ?: savedServer?.takeUnless { it in excluded },
                                        onServers = { names -> if (names.isNotEmpty()) resolvedServerNames[serverCatalogueKey(candidate)] = (resolvedServerNames[serverCatalogueKey(candidate)].orEmpty() + names).distinct() }) { server = it }
                                }
                                ProviderHealthTracker.recordSuccess(
                                    candidate.source.identity,
                                    server,
                                    android.os.SystemClock.elapsedRealtime() - attemptStartedAt,
                                )
                                Triple(candidate, server, request)
                            } catch (error: Exception) {
                                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                                currentCoroutineContext().ensureActive()
                                val isAudioMismatch = error is DirectAudioLanguageMismatchException ||
                                    error.message?.contains("Requested soundtrack unavailable", ignoreCase = true) == true
                                if (isAudioMismatch && !relaxedAudioPass) {
                                    audioMismatchSources.add(candidate.source.identity)
                                } else {
                                    ProviderHealthTracker.recordFailure(candidate.source.identity, server = "", error = error)
                                }
                                if (error is SerienstreamVerificationRequired) {
                                    providerVerification = error
                                    throw error
                                }
                                if (candidate.source.identity.isAnimeNative) android.util.Log.d("AliflixAnime",
                                    "source_failed:${candidate.source.identity.name}:${error.javaClass.simpleName}")
                                if (pinned) {
                                    excluded.add(checkNotNull(preferredServer))
                                } else if (candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY && cineJoyRetryServer != null) {
                                    excluded.add(checkNotNull(cineJoyRetryServer))
                                    cineJoyRetryServer = null
                                } else {
                                    if (!refreshPass && !isAudioMismatch &&
                                        refreshablePlaybackFailure(error, resolvedStream = false)) {
                                        refreshable.add(candidate.source.identity)
                                    }
                                    exhaustedSources.add(candidate.source.identity)
                                }
                                throw error
                            } finally {
                                adapter.close()
                            }
                        }
                    } catch (error: Exception) {
                        ensureActive()
                        if (pinned && error is SerienstreamVerificationRequired) {
                            providerVerification = error
                            ui = ui.copy(stage = null, ready = false, error = error.message, verificationRequired = true)
                            return@launch
                        }
                        continue
                    }
                    val (candidate, server, resolved) = winner
                    selection = candidate.copy(availableEpisodes = selection?.availableEpisodes?.takeUnless { it.isEmpty() } ?: candidate.availableEpisodes)
                    triedServers.clear()
                    triedServers.addAll(excludedBySource[candidate.source.identity].orEmpty())
                    ui = ui.copy(server = server, availableServers = resolvedServerNames[serverCatalogueKey(candidate)].orEmpty().ifEmpty { ui.availableServers })
                    updateSelectionUi()
                    hideSystemBars()
                    PlaybackStartupTiming.mark("stream_resolved")
                    try {
                        val request = if (pinned || relaxedAudioPass) resolved else resolved.withMovieStartupAudio(candidate)
                        val attempt = startNative(request.copy(positionMs = resume, playing = false, preferEmbeddedSubtitles = auto, subtitleLanguage = language.lowercase()))
                        awaitNativeReady(resolved.url, attempt, candidate.expectsAudio())
                        verifyNativeDuration(controller?.duration ?: 0L, nativeDurationRange(awaitEpisodeDurationMetadata(candidate)))
                        rememberSuccessfulRoute(candidate, server, resolved)
                        providerCycle.markVisited(com.aliflix.app.data.playbackProgressKey(candidate), candidate.source.identity)
                        providerCycle.markVisitedIdentity(com.aliflix.app.data.playbackProgressKey(candidate), resolved.url)
                        intent.putExtra("selection", candidate.nativeJson())
                        exhaustedSources.clear()
                        ui = ui.copy(stage = null, ready = true, error = null,
                            message = null)
                        reconcileSyncedCaptions()
                        awaitStartupSubtitles(candidate, resolved, auto, language)
                        resumePreparedPlayback()
                        warmNextEpisode(candidate, server)
                        warmCompanionTracks(candidate)
                        return@launch
                    } catch (error: Exception) {
                        ensureActive()
                        ProviderHealthTracker.recordFailure(candidate.source.identity, server, error)
                        android.util.Log.w("AliflixPlayback", "Native preparation failed for $server", error)
                        if (!pinned && !refreshPass && refreshablePlaybackFailure(error, resolvedStream = true)) {
                            refreshable.add(candidate.source.identity)
                        }
                        val decoderError = (error as? PlaybackException)?.errorCode in 4000..4999
                        val sameServerRetry = candidate.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY &&
                            (decoderError || refreshablePlaybackFailure(error, resolvedStream = true)) &&
                            cineJoyRetries.getOrDefault(server, 0) == 0
                        if (sameServerRetry) {
                            cineJoyRetries[server] = 1
                            cineJoyRetryServer = server
                            // A mislabeled high-resolution stream can exceed a phone's decoder.
                            // Retry a smaller rendition on the same server with the same audio.
                            cineJoyLowQuality = cineJoyLowQuality || decoderError
                        } else {
                            cineJoyRetryServer = null
                            excludedBySource.getOrPut(candidate.source.identity) { mutableSetOf() }.add(server)
                            val count = (attemptsBySource[candidate.source.identity] ?: 0) + 1
                            attemptsBySource[candidate.source.identity] = count
                            if (!pinned && (candidate.source.identity in SINGLE_ROUTE_PROVIDERS || count >= 2)) {
                                exhaustedSources.add(candidate.source.identity)
                            }
                        }
                        controller?.stop()
                    }
                }
                showExhaustedPlayback(current)
            } finally {
                originalCaptions?.cancel()
                if (prefetchedSubtitleTracks?.second === prefetchedSearch) {
                    prefetchedSearch?.cancel()
                    prefetchedSubtitleTracks = null
                }
                resolver?.close(); resolver = null
            }
        }
    }

    private suspend fun rememberSuccessfulRoute(candidate: PlaybackSelection, server: String, request: NativePlaybackRequest) {
        withContext(Dispatchers.IO) { runCatching { routeStore.save(candidate, server, request) } }
        if (candidate.media.type == com.aliflix.app.model.MediaType.TV) {
            val seriesKey = "series:${candidate.media.key}"
            getSharedPreferences("native-resolver-performance", MODE_PRIVATE).edit()
                .putString("$seriesKey:provider", candidate.source.identity.name).putString("$seriesKey:server", server).apply()
        }
    }

    private fun applyPreparedCaptions(candidate: PlaybackSelection, request: NativePlaybackRequest, auto: Boolean, language: String) {
        if (hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false)) {
            val chosenLang = canonicalSubtitleLanguageCode(subtitleChoices.getString("language", language) ?: language)
            if (!restoreCaption(candidate, chosenLang, manual = true)) {
                loadAutomaticSubtitles(candidate, chosenLang, request.url, allowWhenManualEnabled = true)
            }
        } else if (auto) {
            loadAutomaticSubtitles(candidate, language, request.url)
        }
    }

    /**
     * When subtitles are ON, never begin playing before the first verified subtitle track is ready
     * (bounded by [maxWaitMs] so playback cannot hang indefinitely if offline or no track exists).
     */
    private suspend fun awaitStartupSubtitles(
        candidate: PlaybackSelection,
        request: NativePlaybackRequest,
        auto: Boolean,
        language: String,
        maxWaitMs: Long = 5_000L,
    ) {
        val subtitlesWanted = auto || (hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false))
        if (!subtitlesWanted) return
        applyPreparedCaptions(candidate, request, auto, language)
        if (activeSubtitleCues.isEmpty() && !NativePlaybackService.embeddedSubtitlesActive) {
            val job = subtitleJob ?: return
            withTimeoutOrNull(maxWaitMs) { job.join() }
        }
    }

    /** Near the end, warm only the next episode on the server that actually worked. */
    private fun warmNextEpisode(current: PlaybackSelection, server: String) {
        nextEpisodeWarmup?.cancel()
        if (current.media.type != com.aliflix.app.model.MediaType.TV) return
        nextEpisodeWarmup = lifecycleScope.launch {
            var failedAttempts = 0
            while (selection?.key == current.key) {
                delay(250)
                val player = controller ?: continue
                val credits = upNextWindowStart(player.duration, ui.segments) ?: continue
                if (player.duration <= 45_000 || player.currentPosition < (credits - 15_000).coerceAtLeast(0) ||
                    player.currentPosition >= player.duration) continue
                // Never starve an active stream on a slow connection; wait for safe buffer headroom.
                if (NetworkPlaybackProfile.current(this@NativePlayerActivity).deferBackgroundWarmups) {
                    val bufferedAheadMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
                    if (!player.isPlaying || bufferedAheadMs < 12_000L) {
                        delay(1_500L)
                        continue
                    }
                }
                val next = selection?.availableEpisodes?.filter {
                    it.seasonNumber > (current.seasonNumber ?: 1) ||
                        (it.seasonNumber == current.seasonNumber && it.number > (current.episodeNumber ?: 1))
                }?.minWithOrNull(compareBy({ it.seasonNumber }, { it.number })) ?: return@launch
                val candidate = current.copy(seasonNumber = next.seasonNumber, episodeNumber = next.number, episodeTitle = next.title)
                warmingEpisodeKey = candidate.key
                val adapter = NativeStreamResolver(this@NativePlayerActivity, progress, resolverHost)
                try {
                    var resolvedServer = server
                    val request = withTimeout(if (candidate.source.identity.isAnimeNative) 45_000 else 25_000) {
                        val resolved = adapter.resolve(candidate, 0, emptySet(), preferredServer = server,
                            validateSingle = true, automaticMovieAudio = true) { resolvedServer = it }
                        val audio = NativePlaybackService.selectedAudioLanguage()
                        StartupStreamCache.awaitPlayable(this@NativePlayerActivity, resolved.copy(playing = false), audio, bufferMs = 3_000)
                        resolved
                    }
                    ensureActive()
                    // A tap can already be handing this job off to this exact next episode.
                    if (selection?.key != current.key && selection?.key != candidate.key) return@launch
                    failedAttempts = 0
                    warmedEpisode = Triple(candidate, resolvedServer, request)
                    warmedAt = android.os.SystemClock.elapsedRealtime()
                    // Re-warm cleanly if playback pauses in credits past the 120 s freshness TTL.
                    delay(120_000L)
                    if (warmedEpisode?.first?.key == candidate.key && selection?.key == current.key) {
                        warmedEpisode = null
                        continue
                    }
                } catch (error: Exception) {
                    ensureActive()
                    if (error is CancellationException && error !is TimeoutCancellationException) throw error
                    failedAttempts++
                    if (failedAttempts >= 2) return@launch
                    delay(if (failedAttempts == 1) 5_000L else 15_000L)
                    continue
                } finally { adapter.close() }
                return@launch
            }
        }
    }

    // Only launched after the first frame. Local captions are rendered against the
    // existing player clock; attaching or changing them never rebuilds its source.
    private fun captionKey(current: PlaybackSelection): String =
        subtitleContentKey(current)

    private fun captionEdition(current:PlaybackSelection):String {
        val edition=listOf(current.source.identity.name,current.source.baseUrl,ui.server,
            NativePlaybackService.selectedAudioFingerprint(),(controller?.duration ?: 0L).coerceAtLeast(0L)/1000).joinToString("|")
        return java.security.MessageDigest.getInstance("SHA-256").digest(edition.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    private fun saveCaption(current: PlaybackSelection, track: SubtitleTrack, json: String, automatic: Boolean = false) {
        val raw = org.json.JSONObject().put("cues", json).put("language", track.languageCode)
            .put("label", track.languageName).put("id", track.id).put("automatic", automatic)
            .put("selectionPolicy", AUTOMATIC_CAPTION_SELECTION_POLICY).put("edition",captionEdition(current)).toString()
        getSharedPreferences("account-caption-files", MODE_PRIVATE).edit().putString(captionKey(current), raw).apply()
    }

    private fun restoreCaption(current: PlaybackSelection, language: String, manual: Boolean = false): Boolean = runCatching {
        val raw = getSharedPreferences("account-caption-files", MODE_PRIVATE).getString(captionKey(current), null) ?: return false
        val saved = org.json.JSONObject(raw)
        if (canonicalSubtitleLanguageCode(saved.getString("language")) != canonicalSubtitleLanguageCode(language)) return false
        val json = saved.getString("cues")
        val restoredCues = parseTimedTextSubtitleCues(nativeSubtitlesVtt(json, 0.0))
        if (!subtitleLanguageIsPlausible(restoredCues, language) || (saved.optBoolean("automatic", true) && !automaticCaptionCoversMovie(restoredCues, current, controller?.duration ?: 0))) return false
        val vtt = renderSubtitleVtt(json, settingsStore.settings.value.subtitleDelaySeconds)
        activeSubtitleCuesJson = json
        activeSubtitleCues = restoredCues
        NativePlaybackService.updateSubtitles(vtt, saved.getString("language"), saved.getString("label"), automatic = !manual)
        val track = SubtitleTrack("account-cache", saved.getString("language"), saved.getString("label"),
            "Saved selection", "", false, "vtt", null, "")
        ui = ui.copy(subtitleLoading = false, subtitleError = null, activeSubtitleTrack = track,
            subtitleTracks = (listOf(track) + ui.subtitleTracks.filterNot { it.id == track.id }))
        updateSubtitleCues()
        true
    }.getOrDefault(false)

    private fun loadAutomaticSubtitles(
        current: PlaybackSelection,
        language: String,
        streamUrl: String,
        allowWhenManualEnabled: Boolean = false,
    ) {
        if (audioSyncJob?.isActive == true) return
        invalidateSubtitleWork()
        val allowed = if (allowWhenManualEnabled) {
            hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false)
        } else {
            allowAutomaticSubtitles()
        }
        if (!allowed) return
        if (NativePlaybackService.embeddedSubtitlesActive) return
        val activeRequest = NativePlaybackService.activeRequest
        if (activeRequest?.isLocalMedia == true && (current.media.id <= 0 || activeSubtitleCues.isNotEmpty())) return
        val canonicalLang = canonicalSubtitleLanguageCode(language)
        automaticAttemptKey = "${subtitleContentKey(current)}:${NativePlaybackService.activeRequestId}:$canonicalLang"
        if (!allowWhenManualEnabled && current.source.identity != MobilePlaybackProvider.FLIXER && restoreCaption(current, canonicalLang)) {
            val saved = runCatching { org.json.JSONObject(captionPreferences.getString(captionKey(current), null).orEmpty()) }.getOrNull()
            val sameEdition = saved?.optString("edition") == captionEdition(current)
            if (!refreshAutomaticCaptionCache(saved?.optBoolean("automatic", true) != false,
                    saved?.optInt("selectionPolicy", 0) ?: 0, hasInternetConnection(),
                    NativePlaybackService.activeRequest?.offlineDownloadId?.isNotBlank() == true,
                    sameEdition = sameEdition)) return
            // Different provider/audio edition: drop mismatched cues immediately instead of flashing wrong timing.
            if (!sameEdition) clearSubtitles()
        }
        val generation = subtitleGeneration
        val requestId = NativePlaybackService.activeRequestId
        val releaseHint = ui.videoReleaseInfo?.displayReleaseName()?.takeIf { it.isNotBlank() }
            ?: activeRequest?.detectedReleaseName?.takeIf { it.isNotBlank() }
            ?: current.media.title
        val prefetchKey = "${subtitleContentKey(current)}:$canonicalLang"
        val warmedSearch = prefetchedSubtitleTracks?.takeIf { it.first == prefetchKey }?.second
        fun stillCurrent(): Boolean {
            val modeOk = if (allowWhenManualEnabled) {
                hasManualSubtitleChoice() && subtitleChoices.getBoolean("enabled", false)
            } else {
                allowAutomaticSubtitles() && selectedSubtitleLanguage() == canonicalLang
            }
            return generation == subtitleGeneration && selection?.key == current.key &&
                NativePlaybackService.activeRequestId == requestId && NativePlaybackService.activeStreamUrl == streamUrl &&
                modeOk && !NativePlaybackService.embeddedSubtitlesActive
        }
        if (!stillCurrent()) return
        subtitleJob = lifecycleScope.launch {
            ui = ui.copy(subtitleLoading = true, subtitleError = null)
            try {
                val repository = SubtitleRepository()
                val isFlixer = current.source.identity == MobilePlaybackProvider.FLIXER
                suspend fun fetchWorkerTracks(): List<SubtitleTrack> = coroutineScope {
                    val activeReq = NativePlaybackService.activeRequest
                    val fpJob = async {
                        activeReq?.let { withTimeoutOrNull(1_800L) { subtitleVideoFingerprint(this@NativePlayerActivity, it) } }
                    }
                    val prefetched = if (warmedSearch != null) {
                        withTimeoutOrNull(4_500L) { warmedSearch.await() }.orEmpty()
                    } else emptyList()
                    val fingerprint = fpJob.await()
                    val needsHintOrHashSearch = prefetched.isEmpty() ||
                        fingerprint != null ||
                        (releaseHint.isNotBlank() && releaseHint != current.media.title)
                    val fresh = if (needsHintOrHashSearch) {
                        withTimeoutOrNull(6_000L) {
                            repository.search(current, canonicalLang, fingerprint, filenameHint = releaseHint).getOrDefault(emptyList())
                        }.orEmpty()
                    } else emptyList()
                    (fresh + prefetched).distinctBy { it.downloadToken.ifBlank { "${it.id}:${it.languageCode}:${it.releaseName}" } }
                }
                val result = withTimeoutOrNull(28_000) {
                    val nativeCaptions: suspend () -> List<SubtitleTrack> = {
                        val native = NativePlaybackService.activeRequest?.sourceCaptionTracks(current.source.identity.displayName).orEmpty() +
                            companionCaptions.toList()
                        if (isFlixer) native + FlixerSubtitleRepository.tracks(current) else native
                    }
                    AutomaticSubtitleLoader(
                        sourceTracks = nativeCaptions,
                        alternateTracks = if (isFlixer) null else ({ fetchWorkerTracks() }),
                        searchTracks = if (isFlixer) ({ fetchWorkerTracks() }) else ({ FlixerSubtitleRepository.tracks(current) }),
                        download = { repository.download(it, current).getOrThrow() },
                    ).load(
                        current, canonicalLang, controller?.duration ?: 0, NativePlaybackService.selectedVideoFrameRate(),
                        ::stillCurrent, { tracks ->
                            if (stillCurrent()) ui = ui.copy(
                                subtitleTracks = (ui.subtitleTracks + tracks).distinctBy { it.downloadToken.ifBlank { it.id } },
                            )
                        },
                        latestFrameRate = NativePlaybackService::selectedVideoFrameRate,
                        latestDurationMs = { controller?.duration ?: 0 },
                        releaseHint = releaseHint,
                    )
                }
                ensureActive()
                if (!stillCurrent()) return@launch
                if (result != null) {
                    automaticAttemptFailures = 0
                    activeSubtitleCues = result.cues
                    val json = subtitleCuesJson(result.cues)
                    activeSubtitleCuesJson = json
                    saveCaption(current, result.track, json, automatic = !allowWhenManualEnabled)
                    NativePlaybackService.updateSubtitles(renderSubtitleVtt(json, settingsStore.settings.value.subtitleDelaySeconds),
                        canonicalLang.lowercase(), result.track.languageName, automatic = !allowWhenManualEnabled)
                    ui = ui.copy(activeSubtitleTrack = result.track, subtitleError = null)
                    updateSubtitleCues()
                } else {
                    automaticAttemptKey = null
                    automaticAttemptFailures++
                    lastAutomaticAttemptFailedAt = android.os.SystemClock.elapsedRealtime()
                }
            } finally {
                if (generation == subtitleGeneration) ui = ui.copy(subtitleLoading = false)
            }
        }
    }

    private suspend fun awaitNativeReady(url: String, attempt: String, expectsAudio: Boolean = false) = withTimeout(
        if (NetworkPlaybackProfile.current(this).tier == NetworkTier.SLOW) 45_000 else 30_000,
    ) {
        while (true) {
            ensureActive()
            if (nativeAttemptMatches(attempt, NativePlaybackService.activeRequestId, url, NativePlaybackService.activeStreamUrl)) {
                NativePlaybackService.playbackFailure?.let { throw it }
                if (controller != null && NativePlaybackService.playbackReady &&
                    (NativePlaybackService.renderedStreamUrl == url || ui.external)) {
                    check(ui.external || NativePlaybackService.hasSelectedAudio || !expectsAudio &&
                        controller?.currentTracks?.groups?.none { it.type == C.TRACK_TYPE_AUDIO } == true) {
                        "The stream has no supported audio track"
                    }
                    return@withTimeout
                }
            }
            delay(25)
        }
    }

    private fun startNative(request: NativePlaybackRequest): String {
        invalidateSubtitleWork()
        releaseInspectionJob?.cancel(); releaseInspectionJob = null
        inspectedReleaseRequestId = null; lastTrackReleaseSignature = null
        subtitleCatalogueJob?.cancel()
        subtitleCatalogueKey = null
        localSubtitleTitleSearchJob?.cancel()
        subtitleDelayCommit?.cancel()
        ui = ui.copy(
            subtitleCatalogueLoading = false,
            videoReleaseInfo = VideoReleaseInspector.initialFromRequest(selection, request),
        )
        automaticAttemptKey = null
        automaticAttemptFailures = 0
        autoSyncedCorrectionKey = null
        autoSyncScheduleJob?.cancel(); autoSyncScheduleJob = null
        selection = runCatching { nativeSelection(request.selectionJson) }.getOrNull() ?: selection
        updateSelectionUi()
        if (request.isLocalMedia) {
            val parsedLocal = com.aliflix.app.downloads.LocalMediaFilenameParser.parse(
                request.localFileName.ifBlank { request.title },
            )
            val resolvedLocal = selection?.media?.takeIf { it.id > 0 }
            ui = ui.copy(
                localSubtitleQuery = parsedLocal.cleanTitle,
                localSubtitleSearching = false,
                localSubtitleMatches = emptyList(),
                localSubtitleSelectedMedia = resolvedLocal,
                localSubtitleSeason = parsedLocal.seasonNumber ?: selection?.seasonNumber ?: 1,
                localSubtitleEpisode = parsedLocal.episodeNumber ?: selection?.episodeNumber ?: 1,
                localSubtitleSearchOpen = resolvedLocal == null,
            )
        } else {
            ui = ui.copy(
                localSubtitleSearchOpen = false,
                localSubtitleQuery = "",
                localSubtitleSearching = false,
                localSubtitleMatches = emptyList(),
                localSubtitleSelectedMedia = null,
                localSubtitleSeason = 1,
                localSubtitleEpisode = 1,
            )
        }
        ui = ui.copy(sourceAudioOptions = if (request.offlineDownloadId.isBlank()) mergedAudioChoices(request)
            else request.sourceAudioChoices().filter { it.language == request.sourceAudioLanguage },
            sourceAudioLanguage = request.sourceAudioLanguage,
            companionAudioId = request.companionChoiceId(),
            subtitleTracks = request.sourceCaptionTracks(selection?.source?.identity?.displayName.orEmpty()) +
                companionCaptions.takeIf { companionOwner == (selection?.key to request.url) }.orEmpty())
        if (request.offlineDownloadId.isNotBlank()) ui = ui.copy(server = "", availableServers = emptyList())
        val language = selectedSubtitleLanguage()
        val canAuto = allowAutomaticSubtitles()
        val uploadedTracks = com.aliflix.app.downloads.LocalSubtitleStore.get(this).tracksFor(selection, request.localMediaId)
        val keepLocalSubtitles = request.isLocalMedia && request.subtitlesVtt.isNotBlank()
        val keepOfflineSubtitles = request.offlineDownloadId.isNotBlank() && request.subtitlesVtt.isNotBlank() && canAuto
        val keepBundledSubtitles = keepLocalSubtitles || keepOfflineSubtitles
        val validated = request.copy(
            playing = request.playing && !talkPreparationPaused,
            preferEmbeddedSubtitles = if (keepBundledSubtitles) false else canAuto,
            subtitleLanguage = if (keepBundledSubtitles) request.subtitleLanguage.ifBlank { language.lowercase() } else language.lowercase(),
            offlineAutoSubtitles = canAuto,
            subtitlesVtt = if (keepBundledSubtitles) request.subtitlesVtt else request.subtitlesVtt.takeIf { canAuto &&
                canonicalSubtitleLanguageCode(request.subtitleLanguage) == language &&
                subtitleLanguageIsPlausible(parseTimedTextSubtitleCues(it), language) }.orEmpty(),
        )
        val playbackRequest = if (validated.subtitlesVtt.isNotBlank()) {
            activeSubtitleCues = parseTimedTextSubtitleCues(validated.subtitlesVtt)
            activeSubtitleCuesJson = JSONArray().apply { activeSubtitleCues.forEach { put(JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) } }.toString()
            validated
        } else {
            activeSubtitleCues = emptyList()
            activeSubtitleCuesJson = null
            validated
        }
        val offlineTrack = if (keepOfflineSubtitles) {
            val lang = validated.subtitleLanguage.ifBlank { language.lowercase() }
            val displayLang = java.util.Locale.forLanguageTag(lang).displayLanguage.ifBlank { lang.uppercase() }
            SubtitleTrack(
                id = "offline",
                languageCode = lang,
                languageName = displayLang,
                releaseName = request.subtitleLabel.ifBlank { displayLang },
                fileName = "",
                hearingImpaired = false,
                format = "vtt",
                fps = null,
                downloadToken = "offline",
            )
        } else null
        ui = ui.copy(
            uploadedSubtitles = uploadedTracks,
            isLocalMedia = request.isLocalMedia,
            activeSubtitleTrack = when {
                keepLocalSubtitles -> uploadedTracks.firstOrNull()
                offlineTrack != null -> offlineTrack
                else -> ui.activeSubtitleTrack
            },
        )
        if (request.isLocalMedia) {
            ui = ui.copy(server = "", availableServers = emptyList(), availableProviders = emptyList(), sourceAudioOptions = emptyList())
        }
        val name = "native-request-${java.util.UUID.randomUUID()}.json"
        java.io.File(cacheDir, name).writeText(playbackRequest.toJson())
        val service = Intent(this, NativePlaybackService::class.java).putExtra("requestFile", name)
        sceneRange?.putInto(service)
        if (playbackRequest.playing) {
            service.putExtra("foregroundStart", true)
            ContextCompat.startForegroundService(this, service)
        } else startService(service)
        return name
    }

    private fun recover(reason: String = "error") {
        if (NativePlaybackService.activeRequest?.isLocalMedia == true) {
            ui = ui.copy(stage = null, ready = false, error = "Local video unavailable"); return
        }
        if (NativePlaybackService.activeRequest?.offlineDownloadId?.isNotBlank() == true) {
            ui = ui.copy(stage = null, ready = false, error = "Download unavailable"); return
        }
        val currentSelection = selection ?: return
        if (preparation?.isActive == true || audioEditionJob?.isActive == true) return
        stalledSince = 0
        if (NativePlaybackService.activeRequest?.companionAudioJson?.isNotBlank() == true && !ui.external) {
            selectCompanionAudio(PRIMARY_AUDIO_CHOICE)
            return
        }
        if (NativePlaybackService.retryCineJoyPlayback()) return
        val source = currentSelection.source.identity
        val cycleKey = com.aliflix.app.data.playbackProgressKey(currentSelection)
        val decision = planMidPlaybackRecovery(
            providerCycle = providerCycle,
            contentKey = cycleKey,
            source = source,
            currentServer = ui.server,
            reason = reason,
            failure = NativePlaybackService.playbackFailure,
            recoveryAttemptIndex = recoveryCount++,
        )
        decision.addTriedServer?.let(triedServers::add)
        if (decision.exhaustSingleRouteProvider) exhaustedSources.add(source)
        val resume = controller?.currentPosition?.takeIf { it > 0 }
        if (decision.shouldPrepare) prepareSelection(positionMs = resume, refreshProvider = decision.refreshProvider)
        else showExhaustedPlayback(currentSelection)
    }

    private fun showExhaustedPlayback(current: PlaybackSelection) {
        ui = ui.copy(stage = null, ready = false, error = ONLINE_SOURCES_UNAVAILABLE, subtitleLoading = false)
        if (officialPlaybackLink(current) != null) return
        val networkRegion = runCatching {
            getSystemService(android.telephony.TelephonyManager::class.java)?.networkCountryIso.orEmpty()
        }.getOrDefault("").uppercase(java.util.Locale.ROOT)
        val region = networkRegion.takeIf { it.matches(Regex("[A-Z]{2}")) } ?: java.util.Locale.getDefault().country
        if (region.isBlank()) return
        regionalWatchLookup?.cancel()
        regionalWatchLookup = lifecycleScope.launch {
            val link = try {
                withTimeoutOrNull(4_000L) {
                    com.aliflix.app.recommendation.RecommendationAiClient(com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL)
                        .getTitleWatchLink(current.media, region)
                }
            } catch (_: Exception) {
                ensureActive()
                null
            }
            if (link != null && selection?.key == current.key && ui.error == ONLINE_SOURCES_UNAVAILABLE) {
                ui = ui.copy(regionalWatchLink = link)
            }
        }
    }

    private fun offlineSubtitleRequest(): NativePlaybackRequest? {
        val id = NativePlaybackService.activeRequest?.offlineDownloadId?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val store = com.aliflix.app.downloads.OfflineDownloads.get(this)
            val saved = store.entries.value.firstOrNull { it.id == id }?.download
                ?: store.manager.downloadIndex.getDownload(id)
                ?: return null
            NativePlaybackRequest.fromJson(org.json.JSONObject(String(saved.request.data, Charsets.UTF_8)).getString("playback"))
        }.getOrNull()
    }

    private fun toggleLocalSubtitleSearch() {
        val nextOpen = !ui.localSubtitleSearchOpen
        val seedQuery = if (ui.localSubtitleQuery.isNotBlank()) {
            ui.localSubtitleQuery
        } else {
            val req = NativePlaybackService.activeRequest
            val rawName = req?.localFileName?.takeIf(String::isNotBlank) ?: req?.title.orEmpty()
            com.aliflix.app.downloads.LocalMediaFilenameParser.parse(rawName).cleanTitle
        }
        ui = ui.copy(localSubtitleSearchOpen = nextOpen, localSubtitleQuery = seedQuery)
        if (nextOpen && seedQuery.isNotBlank() && ui.localSubtitleMatches.isEmpty() && !ui.localSubtitleSearching) {
            searchLocalSubtitleTitles()
        }
    }

    private fun searchLocalSubtitleTitles() {
        val rawQuery = ui.localSubtitleQuery.trim()
        if (rawQuery.isBlank()) return
        val parsed = com.aliflix.app.downloads.LocalMediaFilenameParser.parse(rawQuery)
        val searchTerm = parsed.cleanTitle.ifBlank { rawQuery }
        val ownerRequestId = NativePlaybackService.activeRequestId
        localSubtitleTitleSearchJob?.cancel()
        localSubtitleTitleSearchJob = lifecycleScope.launch {
            ui = ui.copy(
                localSubtitleSearching = true,
                localSubtitleSearchOpen = true,
                subtitleError = null,
                localSubtitleSeason = parsed.seasonNumber ?: ui.localSubtitleSeason,
                localSubtitleEpisode = parsed.episodeNumber ?: ui.localSubtitleEpisode,
            )
            val results = withContext(Dispatchers.IO) {
                val workerResults = runCatching {
                    com.aliflix.app.recommendation.RecommendationAiClient(
                        com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL,
                    ).searchTitles(searchTerm).map { it.toMedia() }
                }.getOrDefault(emptyList())
                workerResults.ifEmpty {
                    runCatching {
                        com.aliflix.app.data.CatalogClient(
                            com.aliflix.app.data.AndroidCatalogCacheStore(this@NativePlayerActivity),
                        ).search(searchTerm)
                    }.getOrDefault(emptyList())
                }
            }
            ensureActive()
            if (NativePlaybackService.activeRequestId != ownerRequestId) return@launch
            val limited = results.take(8)
            ui = ui.copy(localSubtitleSearching = false, localSubtitleMatches = limited)
            if (limited.isNotEmpty()) {
                val preferred = com.aliflix.app.downloads.LocalMediaMatcher.selectBestTmdbMatch(parsed, limited)
                    ?: limited.first()
                selectLocalSubtitleMedia(preferred)
            } else {
                ui = ui.copy(subtitleError = "No matching title")
            }
        }
    }

    private fun selectLocalSubtitleMedia(
        media: com.aliflix.app.model.Media,
        season: Int = ui.localSubtitleSeason,
        episode: Int = ui.localSubtitleEpisode,
    ) {
        val current = selection ?: PlaybackSelection(media = media)
        val updated = current.copy(
            media = media,
            seasonNumber = if (media.type == com.aliflix.app.model.MediaType.TV) season.coerceAtLeast(1) else null,
            episodeNumber = if (media.type == com.aliflix.app.model.MediaType.TV) episode.coerceAtLeast(1) else null,
        )
        selection = updated
        subtitleCatalogueKey = null
        lastCorrectionRefreshKey = null
        ui = ui.copy(
            playbackSelection = updated,
            localSubtitleSelectedMedia = media,
            localSubtitleSeason = season.coerceAtLeast(1),
            localSubtitleEpisode = episode.coerceAtLeast(1),
            subtitleTracks = emptyList(),
            subtitleError = null,
        )
        NativePlaybackService.activeRequest?.localMediaId?.takeIf(String::isNotBlank)?.let { localId ->
            com.aliflix.app.downloads.LocalVideoStore.get(this).applyEnrichment(
                localId,
                com.aliflix.app.downloads.LocalVideoEnrichmentResult(
                    durationMs = 0L,
                    width = 0,
                    height = 0,
                    thumbnailPath = null,
                    matchedMedia = media,
                    matchState = com.aliflix.app.downloads.LocalMatchState.MATCHED,
                    metadataProbed = false,
                ),
            )
        }
        searchSubtitles(refresh = true)
    }

    private fun updateLocalSubtitleEpisode(season: Int, episode: Int) {
        val cleanSeason = season.coerceAtLeast(1)
        val cleanEpisode = episode.coerceAtLeast(1)
        ui = ui.copy(localSubtitleSeason = cleanSeason, localSubtitleEpisode = cleanEpisode)
        val selected = ui.localSubtitleSelectedMedia ?: return
        if (selected.type == com.aliflix.app.model.MediaType.TV) {
            selectLocalSubtitleMedia(selected, cleanSeason, cleanEpisode)
        }
    }

    private fun searchSubtitles(refresh: Boolean = true) {
        refreshUploadedSubtitles()
        val offlineSaved = offlineSubtitleRequest()
        val bundledOfflineTracks = offlineSaved?.let { saved ->
            if (saved.subtitlesVtt.isNotBlank() || saved.preferEmbeddedSubtitles) {
                val displayLang = java.util.Locale.forLanguageTag(saved.subtitleLanguage).displayLanguage
                listOf(
                    SubtitleTrack(
                        id = "offline",
                        languageCode = saved.subtitleLanguage,
                        languageName = displayLang,
                        releaseName = saved.subtitleLabel.ifBlank { displayLang },
                        fileName = "",
                        hearingImpaired = false,
                        format = "vtt",
                        fps = null,
                        downloadToken = "offline",
                    ),
                )
            } else emptyList()
        }.orEmpty()
        if (offlineSaved != null) {
            ui = ui.copy(
                subtitleLoading = false,
                subtitleTracks = normalizeMobileSubtitleTracks(bundledOfflineTracks + ui.subtitleTracks),
                subtitleError = null,
            )
            if (!hasInternetConnection() || (selection?.media?.id ?: 0) <= 0) return
        }
        val current = selection ?: return
        if (isActiveLocalMedia() && current.media.id <= 0) {
            val req = NativePlaybackService.activeRequest
            val seedQuery = ui.localSubtitleQuery.ifBlank {
                com.aliflix.app.downloads.LocalMediaFilenameParser.parse(
                    req?.localFileName?.takeIf(String::isNotBlank) ?: req?.title.orEmpty(),
                ).cleanTitle
            }
            ui = ui.copy(
                subtitleCatalogueLoading = false,
                subtitleError = null,
                localSubtitleSearchOpen = true,
                localSubtitleQuery = seedQuery,
            )
            if (refresh && seedQuery.isNotBlank() && ui.localSubtitleMatches.isEmpty() && !ui.localSubtitleSearching) {
                searchLocalSubtitleTitles()
            }
            return
        }
        val owner = NativePlaybackService.activeRequestId ?: return
        if (!refresh && (subtitleCatalogueKey == owner || subtitleCatalogueJob?.isActive == true)) return
        subtitleCatalogueJob?.cancel()
        subtitleCatalogueJob = lifecycleScope.launch {
            ui = ui.copy(subtitleCatalogueLoading = true, subtitleError = null)
            val activeReq = NativePlaybackService.activeRequest
            val fingerprint = activeReq?.let { subtitleVideoFingerprint(this@NativePlayerActivity, it) }
            val preferredLang = selectedSubtitleLanguage()
            val releaseHint = ui.videoReleaseInfo?.displayReleaseName()?.takeIf { it.isNotBlank() }
                ?: activeReq?.detectedReleaseName?.takeIf { it.isNotBlank() }
                ?: current.media.title
            val repo = SubtitleRepository()
            val (defaultResult, langResult) = coroutineScope {
                val baseJob = async { repo.search(current, fingerprint = fingerprint, filenameHint = releaseHint) }
                val preferredJob = async {
                    if (preferredLang.isNotBlank()) {
                        repo.search(current, preferredLanguage = preferredLang, fingerprint = fingerprint, filenameHint = releaseHint)
                    } else null
                }
                baseJob.await() to preferredJob.await()
            }
            ensureActive()
            if (NativePlaybackService.activeRequestId == owner && selection?.key == current.key) {
                val mergedTracks = (defaultResult.getOrDefault(emptyList()) + langResult?.getOrNull().orEmpty())
                    .distinctBy { it.downloadToken.ifBlank { "${it.id}:${it.languageCode}:${it.releaseName}" } }
                if (defaultResult.isSuccess || langResult?.isSuccess == true) subtitleCatalogueKey = owner
                val hashTrack = mergedTracks.firstOrNull { it.hashMatched && it.releaseName.isNotBlank() }
                val updatedRelease = if (hashTrack != null) {
                    VideoReleaseInspector.corroborateFromVerifiedSubtitle(ui.videoReleaseInfo, current, hashTrack)
                } else ui.videoReleaseInfo
                ui = ui.copy(
                    subtitleCatalogueLoading = false,
                    subtitleTracks = normalizeMobileSubtitleTracks(ui.subtitleTracks + mergedTracks),
                    videoReleaseInfo = updatedRelease,
                )
            }
        }
    }

    internal fun applySubtitle(track: SubtitleTrack) {
        val chosenSelection = selection ?: return
        rememberManualSubtitle(true, track.languageCode)
        val generation = subtitleGeneration
        if (track.id.startsWith(com.aliflix.app.downloads.LOCAL_UPLOAD_TRACK_PREFIX)) {
            subtitleJob?.cancel()
            val cues = com.aliflix.app.downloads.LocalSubtitleStore.get(this).readCues(track.id)
            if (cues.isEmpty()) {
                ui = ui.copy(subtitleLoading = false, subtitleError = "Subtitle unavailable")
                return
            }
            activeSubtitleCues = cues
            val json = subtitleCuesJson(cues)
            activeSubtitleCuesJson = json
            val vtt = renderSubtitleVtt(json, settingsStore.settings.value.subtitleDelaySeconds)
            NativePlaybackService.updateSubtitles(vtt, track.languageCode.lowercase(), track.languageName)
            controller?.sendCustomCommand(
                SessionCommand(NativePlaybackService.ACTION_SET_CAST_SUBTITLES, Bundle.EMPTY),
                Bundle().apply { putBoolean("enabled", true) }
            )
            updateSubtitleCues()
            getSharedPreferences("native-subtitle-choice", MODE_PRIVATE).edit().putBoolean("enabled", true).putString("language", track.languageCode).apply()
            ui = ui.copy(activeSubtitleTrack = track, subtitleLoading = false, subtitleError = null)
            return
        }
        if (track.id == "account-cache") {
            selection?.let { restoreCaption(it, track.languageCode, manual = true) }
            getSharedPreferences("native-subtitle-choice", MODE_PRIVATE).edit().putBoolean("enabled", true).putString("language", track.languageCode).apply()
            return
        }
        if (track.id == "offline") {
            offlineSubtitleRequest()?.let { saved ->
                if (saved.subtitlesVtt.isNotBlank()) {
                    activeSubtitleCues = parseTimedTextSubtitleCues(saved.subtitlesVtt)
                    activeSubtitleCuesJson = JSONArray().apply { activeSubtitleCues.forEach { put(JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) } }.toString()
                    NativePlaybackService.updateSubtitles(renderSubtitleVtt(activeSubtitleCuesJson, settingsStore.settings.value.subtitleDelaySeconds), saved.subtitleLanguage, track.languageName)
                } else {
                    controller?.trackSelectionParameters = controller!!.trackSelectionParameters.buildUpon()
                        .setPreferredTextLanguage(saved.subtitleLanguage).setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, false).build()
                }
                ui = ui.copy(activeSubtitleTrack = track, subtitleError = null)
            }
            return
        }
        subtitleJob?.cancel()
        val requestId = NativePlaybackService.activeRequestId
        val request = NativePlaybackService.activeRequest
        val server = ui.server
        subtitleJob = lifecycleScope.launch {
            ui = ui.copy(subtitleLoading = true, subtitleError = null)
            fun ownsSelection(): Boolean = generation == subtitleGeneration && selection?.key == chosenSelection.key &&
                requestId == NativePlaybackService.activeRequestId && hasManualSubtitleChoice()
            val repository = SubtitleRepository()
            val result = AutomaticSubtitleLoader(
                sourceTracks = { ui.subtitleTracks + request?.sourceCaptionTracks().orEmpty() },
                searchTracks = { repository.search(chosenSelection, track.languageCode).getOrThrow() },
                download = { repository.download(it, chosenSelection).getOrThrow() },
                alternateTracks = {
                    when {
                        track.id.startsWith("flixer:") -> FlixerSubtitleRepository.tracks(chosenSelection, refresh = true)
                        track.id.startsWith("source:") && request != null &&
                            chosenSelection.source.identity == com.aliflix.app.model.PlaybackProviderId.CINEJOY ->
                            CineJoyNativeCatalog.refreshCaptions(chosenSelection, server, request)
                        else -> FlixerSubtitleRepository.tracks(chosenSelection)
                    }
                },
            ).load(chosenSelection, track.languageCode, controller?.duration ?: 0, NativePlaybackService.selectedVideoFrameRate(),
                stillCurrent = ::ownsSelection, preferClosestMovieEdition = false, selectedTrack = track)
            if (!ownsSelection()) return@launch
            if (result != null) {
                val (loaded, cues) = result
                activeSubtitleCues = cues
                val json = JSONArray().apply { cues.forEach { put(JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) } }.toString()
                activeSubtitleCuesJson = json
                saveCaption(chosenSelection, loaded, json)
                if (isActiveLocalMedia()) {
                    val rawVtt = nativeSubtitlesVtt(json, 0.0)
                    val targetKeys = com.aliflix.app.downloads.LocalSubtitleStore.targetKeysFor(
                        chosenSelection,
                        NativePlaybackService.activeRequest?.localMediaId,
                    )
                    if (targetKeys.isNotEmpty() && rawVtt.isNotBlank()) {
                        val safeName = loaded.releaseName.ifBlank { loaded.languageName }
                            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                            .take(64)
                        val fps = NativePlaybackService.selectedVideoFrameRate().takeIf { it > 0f } ?: 23.976f
                        com.aliflix.app.downloads.LocalSubtitleStore.get(this@NativePlayerActivity).importBytes(
                            rawVtt.toByteArray(Charsets.UTF_8),
                            "${loaded.languageCode.lowercase()}_$safeName.vtt",
                            targetKeys,
                            fps,
                        )
                        refreshUploadedSubtitles()
                    }
                }
                val vtt = renderSubtitleVtt(json, settingsStore.settings.value.subtitleDelaySeconds)
                NativePlaybackService.updateSubtitles(vtt, loaded.languageCode.lowercase(), loaded.languageName)
                controller?.sendCustomCommand(
                    SessionCommand(NativePlaybackService.ACTION_SET_CAST_SUBTITLES, Bundle.EMPTY),
                    Bundle().apply { putBoolean("enabled", true) }
                )
                updateSubtitleCues()
                ui = ui.copy(activeSubtitleTrack = loaded,
                    subtitleTracks = normalizeMobileSubtitleTracks(listOf(loaded) + ui.subtitleTracks), subtitleError = null)
                refreshAudioCorrection()
                maybeHealActDrift()
            }
            ui = ui.copy(subtitleLoading = false)
        }
    }

    private fun disableSubtitles() {
        rememberManualSubtitle(false)
        clearSubtitles()
    }

    private fun clearSubtitles() {
        invalidateSubtitleWork()
        subtitleJob?.cancel()
        subtitleTimingEvidence = null
        activeSubtitleCues = emptyList()
        activeSubtitleCuesJson = null
        inMemorySceneCorrection = null
        lastCorrectionRefreshKey = null
        NativePlaybackService.rememberOriginalSubtitles(null)
        renderCaptions(emptyList())
        ui = ui.copy(activeSubtitleTrack = null, subtitleLoading = false)
        NativePlaybackService.updateSubtitles("")
        controller?.sendCustomCommand(
            SessionCommand(NativePlaybackService.ACTION_SET_CAST_SUBTITLES, Bundle.EMPTY),
            Bundle().apply { putBoolean("enabled", false) }
        )
    }

    private fun updateSubtitleDelay(tenths: Int) {
        settingsStore.updateSubtitleDelayTenths(tenths)
        updateSubtitleCues()
    }

    private fun renderSubtitleVtt(json: String?, delay: Double): String {
        NativePlaybackService.rememberOriginalSubtitles(json)
        val request = NativePlaybackService.activeRequest
        val track = stableAudioTrackKey(NativePlaybackService.selectedAudioFingerprint())
        val key = if (request != null && json != null && track.isNotBlank()) subtitleCorrectionKey(
            request = request,
            contentKey = selection?.key.orEmpty(),
            cues = json,
            audioTrack = track,
            stableKeyOverride = request.localMediaId.takeIf(String::isNotBlank).orEmpty(),
        ) else null
        val correction = when {
            key != null && key == audioCorrectionKey -> audioCorrection
            key != null && currentSceneCorrection()?.key == key -> currentSceneCorrection()?.correction
            else -> key?.let(correctionStore::get)
        }
        return correctedMobileVtt(parseTimedTextSubtitleCues(nativeSubtitlesVtt(json, 0.0)), correction, delay)
    }

    private fun refreshAudioCorrection() {
        val request = NativePlaybackService.activeRequest
        if (activeSubtitleCuesJson == null && !NativePlaybackService.embeddedSubtitlesActive) {
            NativePlaybackService.originalSubtitles()?.let {
                activeSubtitleCuesJson = it
                activeSubtitleCues = parseTimedTextSubtitleCues(nativeSubtitlesVtt(it, 0.0))
            }
        }
        val json = activeSubtitleCuesJson
        val rawTrack = NativePlaybackService.selectedAudioFingerprint()
        val stableTrack = stableAudioTrackKey(rawTrack)
        val embedded = NativePlaybackService.embeddedSubtitlesActive
        val isRemote = controller?.deviceInfo?.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE
        val hasController = controller != null
        val preferredLanguage = selectedSubtitleLanguage()
        val hasSelectedAudio = NativePlaybackService.hasSelectedAudio
        val embeddedCandidate = if (!embedded && activeSubtitleCues.size < 4)
            matchingEmbeddedSubtitle(controller?.currentTracks, preferredLanguage) else null
        val hasLocalCandidates = ui.uploadedSubtitles.any {
            canonicalSubtitleLanguageCode(it.languageCode) == preferredLanguage
        }
        val sceneCorrection = currentSceneCorrection()
        val refreshKey = listOf<Any?>(
            request?.url,
            request?.streamUrlRules,
            request?.localMediaId,
            selection?.key,
            json,
            stableTrack,
            embedded,
            isRemote,
            hasController,
            correctionStoreRevision,
            preferredLanguage,
            hasSelectedAudio,
            embeddedCandidate,
            hasLocalCandidates,
            sceneCorrection,
        )
        if (refreshKey == lastCorrectionRefreshKey) return
        lastCorrectionRefreshKey = refreshKey

        val stableAsset = request?.localMediaId?.takeIf(String::isNotBlank) ?: request?.url?.let(::stableSyncUrl)
        val identity = listOf(stableAsset, request?.streamUrlRules?.let(::stableSyncRules), selection?.key, json, stableTrack)
        if (identity != correctionIdentity) {
            val hadCorrection = audioCorrection != null
            audioSyncJob?.cancel(); audioSyncJob = null
            correctionIdentity = identity
            inMemorySceneCorrection = null
            audioCorrectionKey = if (request != null && json != null && stableTrack.isNotBlank() && !embedded)
                subtitleCorrectionKey(
                    request = request,
                    contentKey = selection?.key.orEmpty(),
                    cues = json,
                    audioTrack = stableTrack,
                    stableKeyOverride = request.localMediaId.takeIf(String::isNotBlank).orEmpty(),
                ) else null
            audioCorrection = null
            ui = ui.copy(
                audioSyncState = null,
                audioSyncApplied = false,
                audioSyncDetail = null,
                audioSyncProgress = null,
                audioSyncMessage = null,
                audioSyncRemainingSeconds = null,
            )
            if (hadCorrection && json != null && !embedded)
                NativePlaybackService.updateSubtitles(correctedMobileVtt(activeSubtitleCues, null, settingsStore.settings.value.subtitleDelaySeconds))
        }
        val key = audioCorrectionKey
        val cached = key?.let(correctionStore::get) ?: currentSceneCorrection()?.takeIf { it.key == key }?.correction
        if (cached != audioCorrection) {
            audioCorrection = cached
            NativePlaybackService.updateSubtitles(renderSubtitleVtt(json, settingsStore.settings.value.subtitleDelaySeconds))
            ui = ui.copy(
                audioSyncApplied = cached != null,
                audioSyncState = if (cached != null) "Synced" else null,
                audioSyncDetail = cached?.formatSummary(),
            )
        }
        val hasCaptions = key != null && activeSubtitleCues.size >= 4
        val canFindCaptions = request != null && ((selection?.media?.id ?: 0) > 0 || hasLocalCandidates) &&
            preferredLanguage.isNotBlank() && stableTrack.isNotBlank()
        val available = (embeddedCandidate != null || (hasCaptions || canFindCaptions) && hasSelectedAudio) &&
            hasController && !embedded && !isRemote &&
            (!NativePlaybackService.speechCaptureUnavailable || request != null)
        val captionLanguage = ui.activeSubtitleTrack?.languageCode ?: request?.subtitleLanguage.orEmpty()
        val originalLanguage = selection?.media?.originalLanguage.orEmpty()
        if (request?.isLocalMedia != true || (selection?.media?.id ?: -1) > 0) {
            prepareSyncReferences(key.takeIf { available }, captionLanguage, originalLanguage)
        }
        if (ui.audioSyncAvailable != available) ui = ui.copy(audioSyncAvailable = available)
        if (available) scheduleAutomaticSubtitleSync()
    }

    /**
     * Silently verifies and aligns active external subtitles in the background once playback starts,
     * so every stream/download/local video stays locked to the dialogue without user intervention.
     */
    private fun scheduleAutomaticSubtitleSync() {
        if (!ui.ready || ui.external || !ui.audioSyncAvailable) return
        if (audioCorrection != null || audioSyncJob?.isActive == true || preparation?.isActive == true) return
        if (activeSubtitleCues.size < 4) return
        val key = audioCorrectionKey ?: return
        if (key == autoSyncedCorrectionKey) return
        if (correctionStore.get(key) != null) {
            autoSyncedCorrectionKey = key
            return
        }
        if (autoSyncScheduleJob?.isActive == true) return
        autoSyncScheduleJob = lifecycleScope.launch {
            delay(1_800L)
            if (!ui.ready || ui.external || !ui.audioSyncAvailable) return@launch
            if (audioCorrection != null || audioSyncJob?.isActive == true || preparation?.isActive == true) return@launch
            if (audioCorrectionKey != key || activeSubtitleCues.size < 4) return@launch
            if (correctionStore.get(key) != null) {
                autoSyncedCorrectionKey = key
                return@launch
            }
            autoSyncedCorrectionKey = key
            syncWithAudio(waitForDialogue = true, silent = true)
        }
    }

    private fun prepareSyncReferences(key: String?, captions: String, original: String) {
        val language = dialogueRecognitionLanguage(NativePlaybackService.selectedAudioLanguage(), captions, original)
            ?.substringBefore('-') ?: return
        val preparationKey = key
        if (preparationKey == referencePreparationKey) return
        referencePreparation?.cancel(); referencePreparationKey = preparationKey; syncReferences = emptyList()
        val current = selection ?: return
        if (preparationKey == null) return
        val target = activeSubtitleCues.toList()
        referencePreparation = lifecycleScope.launch {
            try {
                withTimeout(20_000) {
                    val repository = SubtitleRepository()
                    // Catalogue diversity avoids spending the whole background budget
                    // comparing near-identical copies of one mistimed release.
                    val catalogues = coroutineScope {
                        val originals = async { withTimeoutOrNull(6_000) {
                            runCatching { FlixerSubtitleRepository.tracks(current) }.getOrDefault(emptyList())
                        }.orEmpty() }
                        val external = async { withTimeoutOrNull(6_000) {
                            normalizeMobileSubtitleTracks(repository.search(current, language).getOrNull().orEmpty())
                        }.orEmpty() }
                        originals.await() to external.await()
                    }
                    val hintName = ui.videoReleaseInfo?.displayReleaseName()?.ifBlank { current.media.title } ?: current.media.title
                    val originalCandidates = mobileSubtitleCandidates(catalogues.first, language, current.seasonNumber, current.episodeNumber, hintName)
                    val externalCandidates = mobileSubtitleCandidates(catalogues.second, language, current.seasonNumber, current.episodeNumber, hintName)
                    val primary = if (current.source.identity == MobilePlaybackProvider.FLIXER) originalCandidates else externalCandidates
                    val secondary = if (current.source.identity == MobilePlaybackProvider.FLIXER) externalCandidates else originalCandidates
                    val candidates = interleaveSubtitleCandidates(
                        rankCompleteSubtitleCandidates(primary, NativePlaybackService.selectedVideoFrameRate()),
                        rankCompleteSubtitleCandidates(secondary, NativePlaybackService.selectedVideoFrameRate()))
                    android.util.Log.i("AliflixAudioSync", "reference_candidates:count=${candidates.size},language=$language")
                    coroutineScope {
                        val completed = kotlinx.coroutines.channels.Channel<SubtitleSyncReference?>(12)
                        val gate = kotlinx.coroutines.sync.Semaphore(2)
                        val jobs = candidates.take(12).mapIndexed { index, candidate -> launch {
                            gate.acquire()
                            val prepared = try {
                                val cues = withTimeoutOrNull(4_000) { repository.download(candidate, current).getOrNull() }.orEmpty()
                                android.util.Log.i("AliflixAudioSync", "reference_download:index=$index,count=${cues.size},fps=${candidate.fps},direct=${candidate.downloadToken.startsWith("https:")}")
                                android.util.Log.i("AliflixAudioSync", "reference_eligible:index=$index,plausible=${subtitleLanguageIsPlausible(cues, language)},target=${target.size}")
                                if (cues.size < 4 || !subtitleLanguageIsPlausible(cues, language) ||
                                    !automaticCaptionCoversMovie(cues, current, controller?.duration ?: 0)) null
                                else try { withContext(Dispatchers.Default) {
                                    val context = currentCoroutineContext()
                                    val deadline = android.os.SystemClock.elapsedRealtime() + 2_000
                                    TranslatedSubtitleSync.prepare(target, cues) {
                                        context.ensureActive()
                                        if (android.os.SystemClock.elapsedRealtime() >= deadline) throw ReferenceAlignmentTimeout()
                                    }
                                } } catch (_: ReferenceAlignmentTimeout) { null }
                            } finally { gate.release() }
                            completed.send(prepared)
                        } }
                        try {
                            repeat(jobs.size) {
                                val prepared = completed.receive() ?: return@repeat
                                if (referencePreparationKey != preparationKey || audioCorrectionKey != key) return@coroutineScope
                                val diverse = syncReferences.none {
                                    kotlin.math.abs(it.targetToReference.rate - prepared.targetToReference.rate) < .0003 &&
                                        kotlin.math.abs(it.targetToReference.offset - prepared.targetToReference.offset) < .6
                                }
                                if (syncReferences.isEmpty() || diverse) syncReferences = syncReferences + prepared
                                android.util.Log.i("AliflixAudioSync", "translation_reference_ready,count=${syncReferences.size},rate=${prepared.targetToReference.rate},offset=${prepared.targetToReference.offset}")
                                if (syncReferences.size >= 4 || syncReferences.map { (it.targetToReference.rate / .0003).toInt() }.distinct().size >= 2) return@coroutineScope
                            }
                        } finally {
                            jobs.forEach { it.cancel() }
                            completed.close()
                        }
                    }
                }
            } catch (error: Exception) { ensureActive() }
        }
    }

    private fun selectEmbeddedSubtitle(group: TrackGroup, index: Int) {
        rememberManualSubtitle(true, group.getFormat(index).language)
        audioSyncJob?.cancel()
        audioSyncJob = null
        activeSubtitleCues = emptyList()
        activeSubtitleCuesJson = null
        inMemorySceneCorrection = null
        audioCorrection = null
        ui = ui.copy(activeSubtitleTrack = null, subtitleError = null, subtitleLoading = false,
            audioSyncState = null, audioSyncApplied = false, audioSyncDetail = null, audioSyncProgress = null)
        NativePlaybackService.selectEmbeddedSubtitle(group, index)
        updateSubtitleCues()
        refreshAudioCorrection()
    }

    internal fun syncWithAudio() = syncWithAudio(waitForDialogue = true, silent = false)

    private fun syncWithAudio(waitForDialogue: Boolean, silent: Boolean = false) {
        pendingSpeechSync?.cancel()
        pendingSpeechSync = null
        autoSyncScheduleJob?.cancel()
        autoSyncScheduleJob = null
        if (audioSyncJob?.isActive == true) {
            if (silent) return
            val wasSilent = audioSyncSilent
            audioSyncJob?.cancel(); audioSyncJob = null
            if (!wasSilent) {
                ui = ui.copy(
                    audioSyncState = if (audioCorrection != null) "Synced" else null,
                    audioSyncProgress = null,
                    audioSyncMessage = null,
                    audioSyncRemainingSeconds = null,
                )
                return
            }
        }
        audioSyncSilent = silent
        lastCorrectionRefreshKey = null
        refreshAudioCorrection()
        if (!ui.audioSyncAvailable) return
        val key = audioCorrectionKey
        val originals = activeSubtitleCues.toList()
        val preferredLanguage = selectedSubtitleLanguage()
        if (originals.size < 4) {
            matchingEmbeddedSubtitle(controller?.currentTracks, preferredLanguage)?.let { (group, index) ->
                selectEmbeddedSubtitle(group, index)
                return
            }
            invalidateSubtitleWork()
            ui = ui.copy(subtitleLoading = false)
        }
        val originalRevision = key?.let { correctionStore.preferences.getString(it, null) }
        val subtitleOwner = subtitleChoiceRevision
        val requestId = NativePlaybackService.activeRequestId
        val syncSelection = selection
        val captionLanguage = (ui.activeSubtitleTrack?.languageCode ?: NativePlaybackService.activeRequest?.subtitleLanguage.orEmpty())
            .takeIf { originals.isNotEmpty() && canonicalSubtitleLanguageCode(it).isNotBlank() } ?: preferredLanguage
        val scopes = getSharedPreferences("player-account-scopes", MODE_PRIVATE)
        val account = scopes.getString("active", "guest")
        val generation = NativePlaybackService.speechGeneration
        val position = (controller?.currentPosition ?: 0L) / 1000.0
        val knownDuration = NativePlaybackService.mediaDurationSeconds()
        val scanRequest = NativePlaybackService.activeRequest
        val scanAudio = NativePlaybackService.selectedAudioFingerprint()
        val scanAudioFormat = NativePlaybackService.selectedAudioFormat()
        val videoFrameRate = NativePlaybackService.selectedVideoFrameRate()
        val manualDelay = settingsStore.settings.value.subtitleDelaySeconds
        val embeddedRef = NativePlaybackService.embeddedReference()?.takeIf { it.complete }?.cues
        audioSyncLogger = { android.util.Log.i("AliflixAudioSync", it) }
        audioSyncJob = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            fun contextChanged(): Boolean {
                val remotePlayback = if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    controller?.deviceInfo?.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE
                } else {
                    ui.external
                }
                return key != audioCorrectionKey ||
                    requestId != NativePlaybackService.activeRequestId ||
                    subtitleOwner != subtitleChoiceRevision ||
                    (originals.size < 4 && preferredLanguage != selectedSubtitleLanguage()) ||
                    generation != NativePlaybackService.speechGeneration ||
                    key?.let { correctionStore.preferences.getString(it, null) } != originalRevision ||
                    scopes.getString("active", "guest") != account ||
                    settingsStore.settings.value.subtitleDelaySeconds != manualDelay ||
                    remotePlayback
            }
            fun isFencedOut() = audioSyncJob !== owner || contextChanged()

            if (!silent) {
                ui = ui.copy(
                    audioSyncState = "Syncing…",
                    audioSyncProgress = null,
                    audioSyncMessage = null,
                    audioSyncRemainingSeconds = null,
                )
            }
            val canonicalCaption = canonicalSubtitleLanguageCode(captionLanguage)
            val searchStart = if (originals.size < 4) CoroutineStart.DEFAULT else CoroutineStart.LAZY
            val syncHintName = ui.videoReleaseInfo?.displayReleaseName()?.ifBlank { syncSelection?.media?.title.orEmpty() }
                ?: scanRequest?.detectedReleaseName?.ifBlank { syncSelection?.media?.title.orEmpty() }
                ?: syncSelection?.media?.title.orEmpty()
            fun rankedTracks(tracks: List<SubtitleTrack>): List<SubtitleTrack> {
                val current = syncSelection
                return rankCompleteSubtitleCandidates(mobileSubtitleCandidates(
                    normalizeMobileSubtitleTracks(tracks), canonicalCaption, current?.seasonNumber,
                    current?.episodeNumber, syncHintName, preferredFps = videoFrameRate,
                ), videoFrameRate)
            }
            fun findTracks(search: suspend (PlaybackSelection) -> List<SubtitleTrack>) = async(start = searchStart) {
                val current = syncSelection?.takeIf { it.media.id > 0 } ?: return@async emptyList()
                if (canonicalCaption.isBlank()) return@async emptyList()
                try {
                    rankedTracks(withTimeoutOrNull(5_000) { search(current) }.orEmpty())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val catalogue = findTracks { current ->
                val fingerprint = scanRequest?.let { request ->
                    withTimeoutOrNull(1_500) { subtitleVideoFingerprint(this@NativePlayerActivity, request) }
                }
                SubtitleRepository().search(current, canonicalCaption, fingerprint = fingerprint, filenameHint = syncHintName).getOrDefault(emptyList())
            }
            val provider = findTracks { current -> FlixerSubtitleRepository.tracks(current, refresh = true) }
            try {
                val budgetMs = 36_000L
                val deadline = android.os.SystemClock.elapsedRealtime() + budgetMs
                val finalResolution = AudioSyncDeadline.run(
                    clock = android.os.SystemClock::elapsedRealtime,
                    onRemaining = {},
                    onExpired = {
                        if (audioSyncJob === owner) {
                            audioSyncJob = null
                            if (!silent) {
                                ui = ui.copy(
                                    audioSyncState = "Retry",
                                    audioSyncProgress = null,
                                    audioSyncRemainingSeconds = null,
                                )
                            }
                        }
                    },
                    budgetMs = budgetMs,
                ) { deadlineCheck ->
                    val audioLang = NativePlaybackService.selectedAudioLanguage()
                    val captionLang = captionLanguage
                    val originalLang = selection?.media?.originalLanguage.orEmpty()
                    val longMedia = knownDuration.isFinite() && knownDuration >= 180.0

                    // Layer 1a: Instant warm check on already-captured live soft speech.
                    // Require a wide multi-scene span on >= 180 s media so Anchor 0 cannot lock rate = 1.0 over FPS drift or cuts.
                    val liveWindows = NativePlaybackService.softSpeechEvidence()
                    var latestWindows = liveWindows
                    var latestPcmClips: List<PlayedDialoguePcm> = emptyList()
                    var latestResult = if (originals.size >= 4 && liveWindows.isNotEmpty()) {
                        withContext(Dispatchers.Default) {
                            val ctx = currentCoroutineContext()
                            SubtitleAudioSyncEngine.align(
                                SyncRequest(
                                    cues = originals,
                                    windows = liveWindows,
                                    currentPositionSeconds = position,
                                    mediaDurationSeconds = knownDuration,
                                    completeReference = embeddedRef,
                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                    allowLocalSceneFallback = false,
                                    requireWideSpan = longMedia,
                                ),
                                cancelled = { ctx.ensureActive(); deadlineCheck() },
                            )
                        }
                    } else {
                        SyncResult(SyncStatus.NO_DIALOGUE, reason = "no_live_windows")
                    }
                    if (isFencedOut()) throw CancellationException("audio_sync_identity")
                    if (latestResult.status == SyncStatus.SYNCED && latestResult.correction != null) {
                        return@run SubtitleCandidateSyncResolver.Resolution(result = latestResult)
                    }

                    // Layer 1b: Dialogue-aware multi-window acoustic probe across the media.
                    if (scanRequest != null) {
                        var solved: SyncResult? = null
                        MultiWindowAudioProbe.probe(
                            context = this@NativePlayerActivity,
                            request = scanRequest,
                            expectedAudioFingerprint = scanAudio,
                            expectedAudioFormat = scanAudioFormat,
                            positionSeconds = position,
                            knownDurationSeconds = knownDuration,
                            existingWindows = liveWindows,
                            cues = originals,
                            budgetMs = 15_000L,
                        ) { progress ->
                            deadlineCheck()
                            if (isFencedOut()) throw CancellationException("audio_sync_identity")
                            latestWindows = progress.windows
                            if (progress.pcmClips.isNotEmpty()) latestPcmClips = progress.pcmClips
                            val currentPos = (controller?.currentPosition ?: 0L) / 1000.0
                            val effectiveDur = progress.mediaDurationSeconds.takeIf { it.isFinite() && it > 0 } ?: knownDuration
                            val awaitMoreAnchors = effectiveDur.isFinite() && effectiveDur >= 180.0 &&
                                progress.anchorsCompleted < minOf(3, progress.totalAnchors.coerceAtLeast(1))
                            if (originals.size < 4) return@probe false
                            val attempt = withContext(Dispatchers.Default) {
                                val ctx = currentCoroutineContext()
                                SubtitleAudioSyncEngine.align(
                                    SyncRequest(
                                        cues = originals,
                                        windows = progress.windows,
                                        currentPositionSeconds = currentPos,
                                        mediaDurationSeconds = effectiveDur,
                                        completeReference = embeddedRef,
                                        maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                        allowLocalSceneFallback = false,
                                        requireWideSpan = awaitMoreAnchors,
                                    ),
                                    cancelled = { ctx.ensureActive(); deadlineCheck() },
                                )
                            }
                            latestResult = attempt
                            if (attempt.status == SyncStatus.SYNCED && attempt.correction != null) {
                                solved = attempt
                                true
                            } else {
                                false
                            }
                        }
                        solved?.let { return@run SubtitleCandidateSyncResolver.Resolution(result = it) }
                    }

                    // Layer 1c: Post-probe relaxed global VAD check (handles media where only 2 of 4 regions had speech).
                    if (originals.size >= 4 && latestWindows.isNotEmpty()) {
                        val relaxedPos = (controller?.currentPosition ?: 0L) / 1000.0
                        val relaxed = withContext(Dispatchers.Default) {
                            val ctx = currentCoroutineContext()
                            SubtitleAudioSyncEngine.align(
                                SyncRequest(
                                    cues = originals,
                                    windows = latestWindows,
                                    currentPositionSeconds = relaxedPos,
                                    mediaDurationSeconds = knownDuration,
                                    completeReference = embeddedRef,
                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                    allowLocalSceneFallback = false,
                                    requireWideSpan = false,
                                ),
                                cancelled = { ctx.ensureActive(); deadlineCheck() },
                            )
                        }
                        if (relaxed.status == SyncStatus.SYNCED && relaxed.correction != null) {
                            return@run SubtitleCandidateSyncResolver.Resolution(result = relaxed)
                        }
                        latestResult = relaxed
                    }

                    // Search farther only after distant speech outside the fit confirms the clock.
                    // This also covers translated captions, without uploading playback audio.
                    if (originals.size >= 4 && latestWindows.isNotEmpty()) {
                        val wide = withContext(Dispatchers.Default) {
                            val context = currentCoroutineContext()
                            SubtitleAudioSyncEngine.align(
                                SyncRequest(
                                    cues = originals,
                                    windows = latestWindows,
                                    mediaDurationSeconds = knownDuration,
                                    maxOffsetSeconds = SubtitleAudioSyncEngine.VERIFIED_OFFSET_RADIUS_SECONDS,
                                    allowLocalSceneFallback = false,
                                    requireWideSpan = longMedia,
                                    verifyLargeOffset = true,
                                ),
                                cancelled = { context.ensureActive(); deadlineCheck() },
                            )
                        }
                        if (wide.correction != null) return@run SubtitleCandidateSyncResolver.Resolution(result = wide)
                    }

                    // Layer 2: Parallel Whisper ASR + Verified Spoken Reference + Auto Candidate Switching.
                    if (isFencedOut()) throw CancellationException("audio_sync_identity")
                    val currentPos = (controller?.currentPosition ?: 0L) / 1000.0
                    val livePcm = NativePlaybackService.playedDialoguePcm(currentPos, minFrames = 200)
                    val clips = MultilingualSubtitleAsrSync.buildCandidateClips(livePcm, latestPcmClips, latestWindows)
                    android.util.Log.i(
                        "AliflixAudioSync",
                        "layer2_start:clips=${clips.size},livePcm=${livePcm != null},probed=${latestPcmClips.size},windows=${latestWindows.size},audioLang=$audioLang,captionLang=$captionLang",
                    )
                    val localFallbackLang = dialogueRecognitionLanguage(audioLang, captionLang, originalLang)
                    val transcripts = if (clips.isNotEmpty()) {
                        MultilingualSubtitleAsrSync.transcribeParallelClips(
                            context = this@NativePlayerActivity,
                            clips = clips,
                            explicitAudioLanguage = audioLang,
                            fallbackRecognitionLanguage = localFallbackLang,
                            baseUrl = com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL,
                            cancelled = {
                                deadlineCheck()
                                if (isFencedOut()) throw CancellationException("audio_sync_identity")
                            },
                        )
                    } else {
                        emptyList()
                    }
                    val whisperClips = transcripts.map { it.words }.filter { it.size >= 3 }
                    val whisperWindows = FuzzyTranscriptAligner.whisperSpeechWindows(
                        clips = transcripts.map { it.clip },
                        recognizedWords = transcripts.map { it.words },
                    )
                    val detectedSpokenLang = transcripts.mapNotNull { it.detectedLanguage }
                        .groupingBy { it }
                        .eachCount()
                        .maxByOrNull { it.value }
                        ?.key
                        ?: MultilingualSubtitleAsrSync.explicitAudioIso1(audioLang)
                        ?: canonicalSubtitleLanguageCode(originalLang).lowercase().takeIf { it.length == 2 }
                    val canonicalCaptionLang = canonicalSubtitleLanguageCode(captionLang)
                    val currentSel = selection
                    val hasWideWhisperSpan = longMedia && whisperClips.size >= 2 &&
                        ((whisperClips.maxOfOrNull { it.lastOrNull()?.end ?: 0.0 } ?: 0.0) -
                            (whisperClips.minOfOrNull { it.firstOrNull()?.start ?: 0.0 } ?: 0.0)) >= 45.0

                    val verifiedRefs = mutableListOf<SubtitleCandidateSyncResolver.VerifiedSpokenReference>()
                    val directHitOnActive = if (whisperClips.isNotEmpty()) {
                        if (embeddedRef != null && embeddedRef.size >= 8) {
                            val embMatch = withContext(Dispatchers.Default) {
                                val ctx = currentCoroutineContext()
                                FuzzyTranscriptAligner.alignWordsToCues(
                                    cues = embeddedRef,
                                    clips = whisperClips,
                                    currentPositionSeconds = currentPos,
                                    maxOffsetSeconds = 585.0,
                                    requireWideClock = hasWideWhisperSpan,
                                    cancelled = { ctx.ensureActive(); deadlineCheck() },
                                ) ?: if (hasWideWhisperSpan) {
                                    FuzzyTranscriptAligner.alignWordsToCues(
                                        cues = embeddedRef,
                                        clips = whisperClips,
                                        currentPositionSeconds = currentPos,
                                        maxOffsetSeconds = 585.0,
                                        requireWideClock = false,
                                        cancelled = { ctx.ensureActive(); deadlineCheck() },
                                    )
                                } else null
                            }
                            embMatch?.correction?.let { corr ->
                                verifiedRefs.add(SubtitleCandidateSyncResolver.VerifiedSpokenReference(embeddedRef, corr))
                            }
                        }

                        val sameSpokenAndCaption = !detectedSpokenLang.isNullOrBlank() &&
                            canonicalCaptionLang.equals(detectedSpokenLang, ignoreCase = true)
                        if (sameSpokenAndCaption) {
                            withContext(Dispatchers.Default) {
                                val ctx = currentCoroutineContext()
                                FuzzyTranscriptAligner.alignWordsToCues(
                                    cues = originals,
                                    clips = whisperClips,
                                    currentPositionSeconds = currentPos,
                                    maxOffsetSeconds = 585.0,
                                    requireWideClock = hasWideWhisperSpan,
                                    cancelled = { ctx.ensureActive(); deadlineCheck() },
                                )
                            }
                        } else null
                    } else null

                    val directCorr = directHitOnActive?.correction
                    val directIsCleanLinear = directCorr != null &&
                        !directHitOnActive.isLocalSceneOnly &&
                        directCorr.regions.isEmpty() &&
                        kotlin.math.abs(directCorr.rate - 1.0) < 0.0002 &&
                        kotlin.math.abs(directCorr.offset) <= 2.0 &&
                        directHitOnActive.agreeingWindows >= 2
                    if (directIsCleanLinear) {
                        return@run SubtitleCandidateSyncResolver.Resolution(result = directHitOnActive)
                    }
                    val preparedReferences = syncReferences
                    if ((verifiedRefs.isNotEmpty() || preparedReferences.isNotEmpty()) && whisperClips.isNotEmpty()) {
                        val matched = withContext(Dispatchers.Default) {
                            val context = currentCoroutineContext()
                            SubtitleCandidateSyncResolver.evaluateCues(
                                cues = originals,
                                sameLanguageAsSpoken = canonicalCaptionLang.equals(detectedSpokenLang, ignoreCase = true),
                                whisperClips = whisperClips,
                                whisperWindows = whisperWindows,
                                acousticWindows = latestWindows,
                                verifiedRefs = verifiedRefs,
                                existingReferences = preparedReferences,
                                positionSeconds = currentPos,
                                mediaDurationSeconds = knownDuration,
                                allowLocalScene = false,
                                cancelled = { context.ensureActive(); deadlineCheck() },
                                allowAcoustic = false,
                            )
                        }
                        val matchedCorr = matched?.correction
                        val matchedIsClean = matched != null && matchedCorr != null &&
                            !matched.isLocalSceneOnly &&
                            matchedCorr.regions.isEmpty() &&
                            kotlin.math.abs(matchedCorr.rate - 1.0) < 0.0002 &&
                            kotlin.math.abs(matchedCorr.offset) <= 2.0
                        if (matchedIsClean) return@run SubtitleCandidateSyncResolver.Resolution(result = matched)
                    }

                    val refLangPool = listOfNotNull(
                        detectedSpokenLang?.lowercase()?.takeIf { it.length == 2 },
                        canonicalSubtitleLanguageCode(originalLang).lowercase().takeIf { it.length == 2 },
                    ).distinct()
                    if (verifiedRefs.isEmpty() &&
                        currentSel != null &&
                        currentSel.media.id > 0 &&
                        refLangPool.isNotEmpty() &&
                        (whisperClips.isNotEmpty() || latestWindows.isNotEmpty())
                    ) {
                        withTimeoutOrNull(10_000) {
                            val repo = SubtitleRepository()
                            val activeTok = ui.activeSubtitleTrack?.downloadToken?.takeIf { it.isNotBlank() }
                            val spokenCandidates = coroutineScope {
                                val fp = scanRequest?.let { req ->
                                    withTimeoutOrNull(1_500) { subtitleVideoFingerprint(this@NativePlayerActivity, req) }
                                }
                                val flixerJob = async {
                                    withTimeoutOrNull(4_500) {
                                        runCatching { FlixerSubtitleRepository.tracks(currentSel) }.getOrDefault(emptyList())
                                    }.orEmpty()
                                }
                                val remoteJobs = refLangPool.map { langCode ->
                                    async {
                                        withTimeoutOrNull(5_000) {
                                            repo.search(currentSel, preferredLanguage = langCode, fingerprint = fp, filenameHint = syncHintName)
                                                .getOrDefault(emptyList())
                                        }.orEmpty()
                                    }
                                }
                                val combined = normalizeMobileSubtitleTracks(
                                    ui.subtitleTracks + flixerJob.await() + remoteJobs.flatMap { it.await() },
                                )
                                refLangPool.flatMap { langCode ->
                                    val pool = mobileSubtitleCandidates(
                                        combined,
                                        langCode,
                                        currentSel.seasonNumber,
                                        currentSel.episodeNumber,
                                        syncHintName,
                                        preferredFps = videoFrameRate,
                                    )
                                    rankCompleteSubtitleCandidates(pool, videoFrameRate)
                                }
                                    .distinctBy { it.downloadToken.ifBlank { it.id } }
                                    .filterNot {
                                        (activeTok != null && it.downloadToken == activeTok) ||
                                            isForcedOrPartialSubtitleTrack(it)
                                    }
                                    .sortedBy { it.hearingImpaired }
                                    .take(6)
                            }
                            val files = spokenCandidates.map { refTrack ->
                                async { withTimeoutOrNull(3_000) { repo.download(refTrack, currentSel).getOrNull() }.orEmpty() }
                            }
                            try {
                                for ((refTrack, file) in spokenCandidates.zip(files)) {
                                    deadlineCheck()
                                    if (isFencedOut()) throw CancellationException("audio_sync_identity")
                                    val refCues = file.await()
                                    if (refCues.size < 20) continue
                                    if (longMedia && !automaticCaptionCoversMovie(refCues, currentSel, (knownDuration * 1000).toLong())) continue
                                    val refLang = canonicalSubtitleLanguageCode(refTrack.languageCode)
                                    val spokenMatch = !detectedSpokenLang.isNullOrBlank() &&
                                        refLang.equals(detectedSpokenLang, ignoreCase = true)
                                    val matchedRef = withContext(Dispatchers.Default) {
                                        val ctx = currentCoroutineContext()
                                        val can = { ctx.ensureActive(); deadlineCheck() }
                                        var match: SyncResult? = if (whisperClips.isNotEmpty() && spokenMatch) {
                                            FuzzyTranscriptAligner.alignWordsToCues(
                                                cues = refCues,
                                                clips = whisperClips,
                                                currentPositionSeconds = currentPos,
                                                maxOffsetSeconds = 585.0,
                                                requireWideClock = hasWideWhisperSpan,
                                                cancelled = can,
                                            ) ?: if (hasWideWhisperSpan) {
                                                FuzzyTranscriptAligner.alignWordsToCues(
                                                    cues = refCues,
                                                    clips = whisperClips,
                                                    currentPositionSeconds = currentPos,
                                                    maxOffsetSeconds = 585.0,
                                                    requireWideClock = false,
                                                    cancelled = can,
                                                )
                                            } else null
                                        } else null
                                        if (match?.correction == null && whisperWindows.isNotEmpty()) {
                                            match = SubtitleAudioSyncEngine.align(
                                                SyncRequest(
                                                    cues = refCues,
                                                    windows = whisperWindows,
                                                    currentPositionSeconds = currentPos,
                                                    mediaDurationSeconds = knownDuration,
                                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                                    allowLocalSceneFallback = false,
                                                    requireWideSpan = false,
                                                ),
                                                cancelled = can,
                                            ).takeIf { it.status == SyncStatus.SYNCED && it.correction != null }
                                        }
                                        if (match?.correction == null && latestWindows.isNotEmpty()) {
                                            match = SubtitleAudioSyncEngine.align(
                                                SyncRequest(
                                                    cues = refCues,
                                                    windows = latestWindows,
                                                    currentPositionSeconds = currentPos,
                                                    mediaDurationSeconds = knownDuration,
                                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                                    allowLocalSceneFallback = false,
                                                    requireWideSpan = false,
                                                ),
                                                cancelled = can,
                                            ).takeIf { it.status == SyncStatus.SYNCED && it.correction != null }
                                        }
                                        match
                                    }
                                    matchedRef?.correction?.let { corr ->
                                        verifiedRefs.add(SubtitleCandidateSyncResolver.VerifiedSpokenReference(refCues, corr))
                                    }
                                    val strongBreak = matchedRef?.reason?.startsWith("asr_fuzzy") == true && !matchedRef.isLocalSceneOnly
                                    if (verifiedRefs.size >= 2 || strongBreak) break
                                }
                            } finally {
                                files.forEach { it.cancel() }
                            }
                        }
                    }

                    val layer2Resolution = if (whisperClips.isNotEmpty() || whisperWindows.isNotEmpty() || verifiedRefs.isNotEmpty() || latestWindows.isNotEmpty()) {
                        SubtitleCandidateSyncResolver.resolveWithCandidateSwitching(
                            activeCues = originals,
                            activeTrackToken = ui.activeSubtitleTrack?.downloadToken,
                            captionLanguage = captionLang,
                            spokenLanguage = detectedSpokenLang,
                            mediaDurationSeconds = knownDuration,
                            selection = currentSel,
                            whisperClips = whisperClips,
                            whisperWindows = whisperWindows,
                            acousticWindows = latestWindows,
                            verifiedRefs = verifiedRefs,
                            existingReferences = syncReferences,
                            positionSeconds = currentPos,
                            knownCandidates = rankedTracks(ui.uploadedSubtitles + ui.subtitleTracks + scanRequest?.sourceCaptionTracks().orEmpty()),
                            candidateBudgetMs = { deadline - android.os.SystemClock.elapsedRealtime() - 2_000L },
                            fetchSameLanguageCandidates = { catalogue.await() },
                            fetchProviderCandidates = { provider.await() },
                            downloadTrack = { candidate ->
                                if (candidate.id.startsWith(com.aliflix.app.downloads.LOCAL_UPLOAD_TRACK_PREFIX)) {
                                    withContext(Dispatchers.IO) {
                                        com.aliflix.app.downloads.LocalSubtitleStore.get(this@NativePlayerActivity).readCues(candidate.id)
                                    }
                                } else SubtitleRepository().download(candidate, currentSel).getOrDefault(emptyList())
                            },
                            cancelled = { deadlineCheck(); if (isFencedOut()) throw CancellationException("audio_sync_identity") },
                        )
                    } else null

                    android.util.Log.i(
                        "AliflixAudioSync",
                        "layer2:clips=${clips.size},whisperClips=${whisperClips.size},whisperWindows=${whisperWindows.size},spokenLang=$detectedSpokenLang,verifiedRefs=${verifiedRefs.size},resolved=${layer2Resolution?.result?.reason},switched=${layer2Resolution?.switchedTrack?.id}",
                    )
                    if (layer2Resolution != null && layer2Resolution.result.status == SyncStatus.SYNCED &&
                        layer2Resolution.result.correction != null
                    ) {
                        return@run layer2Resolution
                    }

                    // Layer 3: Playhead-local scene fallback when distant broadcast acts diverge (e.g. commercial cuts).
                    val fallbackWindows = if (whisperWindows.isNotEmpty()) whisperWindows else latestWindows
                    if (fallbackWindows.isNotEmpty()) {
                        val localFallbackPos = (controller?.currentPosition ?: 0L) / 1000.0
                        val localFallback = withContext(Dispatchers.Default) {
                            val ctx = currentCoroutineContext()
                            SubtitleAudioSyncEngine.align(
                                SyncRequest(
                                    cues = originals,
                                    windows = fallbackWindows,
                                    currentPositionSeconds = localFallbackPos,
                                    mediaDurationSeconds = knownDuration,
                                    completeReference = embeddedRef,
                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                    allowLocalSceneFallback = true,
                                    requireWideSpan = false,
                                    allowAcousticPiecewise = true,
                                ),
                                cancelled = { ctx.ensureActive(); deadlineCheck() },
                            )
                        }
                        if (localFallback.status == SyncStatus.SYNCED && localFallback.correction != null) {
                            return@run SubtitleCandidateSyncResolver.Resolution(result = localFallback)
                        }
                        latestResult = localFallback
                    }
                    if (whisperWindows.isNotEmpty() && latestWindows.isNotEmpty()) {
                        val acousticFallbackPos = (controller?.currentPosition ?: 0L) / 1000.0
                        val acousticFallback = withContext(Dispatchers.Default) {
                            val ctx = currentCoroutineContext()
                            SubtitleAudioSyncEngine.align(
                                SyncRequest(
                                    cues = originals,
                                    windows = latestWindows,
                                    currentPositionSeconds = acousticFallbackPos,
                                    mediaDurationSeconds = knownDuration,
                                    completeReference = embeddedRef,
                                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                                    allowLocalSceneFallback = true,
                                    requireWideSpan = false,
                                    allowAcousticPiecewise = true,
                                ),
                                cancelled = { ctx.ensureActive(); deadlineCheck() },
                            )
                        }
                        if (acousticFallback.status == SyncStatus.SYNCED && acousticFallback.correction != null) {
                            return@run SubtitleCandidateSyncResolver.Resolution(result = acousticFallback)
                        }
                        latestResult = acousticFallback
                    }
                    SubtitleCandidateSyncResolver.Resolution(result = latestResult)
                }
                ensureActive()
                if (isFencedOut()) return@launch
                val finalResult = finalResolution?.result
                val correction = finalResult?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                val presentation = correction?.compensatingManualDelay(manualDelay)
                if (correction != null && presentation != null) {
                    var effectiveKey = key
                    val switchedTrack = finalResolution.switchedTrack
                    val switchedCues = finalResolution.switchedCues
                    if (switchedTrack != null && !switchedCues.isNullOrEmpty()) {
                        val newJson = subtitleCuesJson(switchedCues)
                        val req = NativePlaybackService.activeRequest
                        val stableTrack = stableAudioTrackKey(NativePlaybackService.selectedAudioFingerprint())
                        val recomputedKey = if (req != null && stableTrack.isNotBlank()) {
                            subtitleCorrectionKey(
                                request = req,
                                contentKey = selection?.key.orEmpty(),
                                cues = newJson,
                                audioTrack = stableTrack,
                                stableKeyOverride = req.localMediaId.takeIf(String::isNotBlank).orEmpty(),
                            )
                        } else null
                        if (recomputedKey.isNullOrBlank()) return@launch
                        activeSubtitleCues = switchedCues
                        activeSubtitleCuesJson = newJson
                        NativePlaybackService.rememberOriginalSubtitles(newJson)
                        if (originals.size < 4) rememberManualSubtitle(true, switchedTrack.languageCode)
                        effectiveKey = recomputedKey
                        audioCorrectionKey = recomputedKey
                        val stableAsset = req?.localMediaId?.takeIf(String::isNotBlank) ?: req?.url?.let(::stableSyncUrl)
                        correctionIdentity = listOf(stableAsset, req?.streamUrlRules?.let(::stableSyncRules), selection?.key, newJson, stableTrack)
                        selection?.let { currentSel ->
                            saveCaption(currentSel, switchedTrack, newJson)
                            if (isActiveLocalMedia() && !switchedTrack.id.startsWith(com.aliflix.app.downloads.LOCAL_UPLOAD_TRACK_PREFIX)) {
                                val rawVtt = nativeSubtitlesVtt(newJson, 0.0)
                                val targetKeys = com.aliflix.app.downloads.LocalSubtitleStore.targetKeysFor(
                                    currentSel,
                                    req?.localMediaId,
                                )
                                if (targetKeys.isNotEmpty() && rawVtt.isNotBlank()) {
                                    val safeName = switchedTrack.releaseName.ifBlank { switchedTrack.languageName }
                                        .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                                        .take(64)
                                    val fps = videoFrameRate.takeIf { it > 0f } ?: 23.976f
                                    com.aliflix.app.downloads.LocalSubtitleStore.get(this@NativePlayerActivity).importBytes(
                                        rawVtt.toByteArray(Charsets.UTF_8),
                                        "${switchedTrack.languageCode.lowercase()}_$safeName.vtt",
                                        targetKeys,
                                        fps,
                                    )
                                    refreshUploadedSubtitles()
                                }
                            }
                        }
                        ui = ui.copy(
                            activeSubtitleTrack = switchedTrack,
                            subtitleTracks = normalizeMobileSubtitleTracks(listOf(switchedTrack) + ui.subtitleTracks),
                            subtitleError = null,
                        )
                    }
                    val committedKey = effectiveKey ?: return@launch
                    if (!finalResult.isLocalSceneOnly) {
                        inMemorySceneCorrection = null
                        correctionStore.put(committedKey, presentation)
                    } else {
                        val anchorMs = (position * 1000).toLong()
                        lastActGuardCheckMs = anchorMs
                        inMemorySceneCorrection = SceneCorrection(committedKey, presentation, anchorMs, Long.MAX_VALUE)
                    }
                    audioCorrection = presentation
                    lastCorrectionRefreshKey = null
                    val syncedText = renderSubtitleVtt(activeSubtitleCuesJson, manualDelay)
                    if (switchedTrack == null) NativePlaybackService.updateSubtitles(syncedText)
                    else NativePlaybackService.updateSubtitles(syncedText, switchedTrack.languageCode.lowercase(), switchedTrack.languageName)
                    updateSubtitleCues()
                    if (audioCorrection == null) return@launch
                    val summary = correction.formatSummary()
                    android.util.Log.i(
                        "AliflixAudioSync",
                        "synced:key=$effectiveKey,reason=${finalResult.reason},offset=${correction.offset},rate=${correction.rate},switched=${switchedTrack != null}",
                    )
                    val matchedTrack = switchedTrack ?: ui.activeSubtitleTrack
                    val corroboratedRelease = if (matchedTrack != null) {
                        VideoReleaseInspector.corroborateFromVerifiedSubtitle(
                            current = ui.videoReleaseInfo,
                            selection = selection,
                            track = matchedTrack,
                            offsetSeconds = correction.offset,
                            rate = correction.rate,
                        )
                    } else ui.videoReleaseInfo
                    autoSyncedCorrectionKey = committedKey
                    ui = ui.copy(
                        audioSyncState = "Synced",
                        audioSyncApplied = true,
                        audioSyncDetail = summary,
                        audioSyncProgress = null,
                        audioSyncMessage = null,
                        audioSyncRemainingSeconds = null,
                        videoReleaseInfo = corroboratedRelease,
                        message = if (!silent && !subtitleSheetVisible) "Synced $summary" else ui.message,
                    )
                } else {
                    val failureState = if (finalResult?.status == SyncStatus.NO_DIALOGUE) "No dialogue" else "Retry"
                    android.util.Log.w(
                        "AliflixAudioSync",
                        "retry:silent=$silent,status=${finalResult?.status},reason=${finalResult?.reason};${NativePlaybackService.speechDiagnostics()}",
                    )
                    if (!silent) {
                        ui = ui.copy(
                            audioSyncState = failureState,
                            audioSyncProgress = null,
                            audioSyncMessage = null,
                            audioSyncRemainingSeconds = null,
                        )
                    }
                    if (waitForDialogue && finalResult?.status == SyncStatus.NO_DIALOGUE) {
                        val retryAfter = (controller?.currentPosition ?: 0L) / 1000.0
                        pendingSpeechSync = lifecycleScope.launch {
                            val ready = withTimeoutOrNull(75_000L) {
                                while (!contextChanged()) {
                                    delay(1_800L)
                                    val played = (controller?.currentPosition ?: 0L) / 1000.0
                                    if (played < retryAfter + 5.0) continue
                                    val heard = withContext(Dispatchers.Default) {
                                        NativePlaybackService.softSpeechEvidence().hasDialogueAfter(retryAfter)
                                    }
                                    if (heard) return@withTimeoutOrNull true
                                }
                                false
                            } == true
                            if (ready && !contextChanged()) {
                                pendingSpeechSync = null
                                syncWithAudio(waitForDialogue = false, silent = silent)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w(
                    "AliflixAudioSync",
                    "sync_failed:silent=$silent,${error.javaClass.simpleName}:${error.message};${NativePlaybackService.speechDiagnostics()}",
                    error,
                )
                if (audioSyncJob === owner && !silent) {
                    ui = ui.copy(audioSyncState = "Retry", audioSyncProgress = null, audioSyncRemainingSeconds = null)
                }
            } finally {
                catalogue.cancel()
                provider.cancel()
                if (audioSyncJob === owner) {
                    audioSyncJob = null
                    audioSyncSilent = false
                    if (ui.audioSyncState == "Syncing…") {
                        ui = ui.copy(
                            audioSyncState = if (audioCorrection != null) "Synced" else null,
                            audioSyncProgress = null,
                        )
                    }
                }
            }
        }
        audioSyncJob?.start()
    }

    internal fun resetSubtitleSync() {
        audioSyncJob?.cancel(); audioSyncJob = null
        audioSyncSilent = false
        autoSyncScheduleJob?.cancel(); autoSyncScheduleJob = null
        pendingSpeechSync?.cancel(); pendingSpeechSync = null
        autoSyncedCorrectionKey = audioCorrectionKey
        audioCorrectionKey?.let { correctionStore.put(it, null) }
        inMemorySceneCorrection = null
        audioCorrection = null
        lastCorrectionRefreshKey = null
        ui = ui.copy(
            audioSyncState = null,
            audioSyncApplied = false,
            audioSyncDetail = null,
            audioSyncProgress = null,
            audioSyncMessage = null,
            audioSyncRemainingSeconds = null,
        )
        NativePlaybackService.updateSubtitles(renderSubtitleVtt(activeSubtitleCuesJson, settingsStore.settings.value.subtitleDelaySeconds))
        updateSubtitleCues()
    }

    private var volumeAccumulator = 0f

    private var lastControlsVisible = true

    private val subtitleLayoutUpdate = Runnable { applySubtitlePadding() }

    private fun updateSubtitlePadding(controlsVisible: Boolean = lastControlsVisible) {
        if (controlsVisible && !lastControlsVisible && !talkVisible) {
            talkPreparationJob?.cancel()
            talkPreparationJob = lifecycleScope.launch {
                delay(120)
                prepareTalkTransport()
            }
        }
        lastControlsVisible = controlsVisible
        if (!::subtitles.isInitialized) return
        // The video frame is laid out before its subtitle sibling. Changing sibling padding
        // during that layout can leave its canvas measured with the previous viewport until
        // another UI action requests layout. Apply only after the complete layout pass.
        subtitles.removeCallbacks(subtitleLayoutUpdate)
        subtitles.post(subtitleLayoutUpdate)
    }

    private fun applySubtitlePadding() {
        if (!::playerRoot.isInitialized || playerRoot.height <= 0 || subtitles.height <= 0) return
        val isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val density = resources.displayMetrics.density
        val offsetPx = ((captionPreviewOffset ?: settingsStore.settings.value.subtitleVerticalOffsetDp) * density).toInt()
        val controlsVisible = lastControlsVisible
        val bottomPx = if (isPortrait) {
            val spaceBelowPx = (playerRoot.height - videoFrame.bottom).coerceAtLeast(0)
            if (spaceBelowPx > (40 * density)) {
                // Directly under the video in portrait letterbox space
                (spaceBelowPx - (32 * density).toInt() + offsetPx).coerceAtLeast((16 * density).toInt())
            } else {
                val baseDp = if (controlsVisible) 100 else 40
                ((baseDp * density).toInt() + offsetPx).coerceAtLeast(0)
            }
        } else {
            val baseDp = if (controlsVisible) 132 else 48
            ((baseDp * density).toInt() + offsetPx).coerceAtLeast(0)
        }
        val horizontalPx = (16 * density).toInt()
        val textHeight = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
            settingsStore.settings.value.subtitleFontSizeSp * 3, resources.displayMetrics).toInt()
        val safeBottom = bottomPx.coerceIn(0, (subtitles.height - textHeight).coerceAtLeast(0))
        subtitles.setBottomPaddingFraction(0f)
        subtitles.setPadding(horizontalPx, 0, horizontalPx, safeBottom)
        updateTalkCaptionBounds()
        val caption = captionBounds()
        ui = ui.copy(captionBottomPx = caption?.bottom?.toInt() ?: 0, captionTopPx = caption?.top?.toInt() ?: 0)
    }

    private fun applySubtitleStyle() {
        val sizeSp = settingsStore.settings.value.subtitleFontSizeSp
        val bgOpacity = settingsStore.settings.value.subtitleBackgroundOpacity
        subtitles.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        val alpha = (bgOpacity * 255).toInt().coerceIn(0, 255)
        val bgColor = android.graphics.Color.argb(alpha, 0, 0, 0)
        val style = CaptionStyleCompat(
            android.graphics.Color.WHITE,
            bgColor,
            android.graphics.Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
            android.graphics.Color.BLACK,
            android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        )
        subtitles.setStyle(style)
        renderCaptions(renderedCaptions)
        subtitles.invalidate()
        updateSubtitlePadding(lastControlsVisible)
    }

    private fun adjustBrightness(delta: Float): Float {
        val lp = window.attributes
        val current = if (lp.screenBrightness < 0f) {
            try {
                Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
            } catch (_: Exception) { 0.5f }
        } else lp.screenBrightness
        val target = (current + delta).coerceIn(0.01f, 1.0f)
        lp.screenBrightness = target
        window.attributes = lp
        return target
    }

    private fun adjustVolume(delta: Float): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        volumeAccumulator += delta * max * 1.2f
        if (kotlin.math.abs(volumeAccumulator) >= 1.0f) {
            val step = volumeAccumulator.toInt()
            volumeAccumulator -= step
            val target = (current + step).coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            return target.toFloat() / max.coerceAtLeast(1)
        }
        return current.toFloat() / max.coerceAtLeast(1)
    }

    private fun recordCurrentProgress(urgent: Boolean = true) {
        val sel = NativePlaybackService.activeRequest?.selectionJson?.let { runCatching { nativeSelection(it) }.getOrNull() } ?: return
        if (sel.media.id <= 0) return
        val c = controller ?: return
        if (NativePlaybackService.activeScene != null || !NativePlaybackService.canRecordProgress || c.currentMediaItem?.mediaId != sel.key ||
            c.playbackState !in setOf(Player.STATE_READY, Player.STATE_BUFFERING, Player.STATE_ENDED)) return
        val dur = c.duration.toDouble() / 1000.0
        val pos = c.currentPosition.toDouble() / 1000.0
        if (dur > 0.0 && pos >= 0.0) {
            progress.savePlayerProgress(sel, pos, dur, urgentCloudSync = urgent, ended = c.playbackState == Player.STATE_ENDED)
        }
    }

    private fun startSubtitleRenderLoop() {
        subtitleRenderJob?.cancel()
        subtitleRenderJob = lifecycleScope.launch {
            while (isActive) {
                updateSubtitleCues()
                delay(100)
            }
        }
    }

    private fun renderCaptions(cues: List<Cue>) {
        sceneMemory.captions(cues.mapNotNull { it.text?.toString() })
        val updated = cues.map { mobileCaptionCue(it).buildUpon().setPosition(0.5f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE).setSize(0.92f)
            .setLine(Cue.DIMEN_UNSET, Cue.LINE_TYPE_FRACTION)
            .clearWindowColor().build() }
        val changed = talkVisible && renderedCaptions.map { it.text } != updated.map { it.text }
        renderedCaptions = updated
        subtitles.setCues(renderedCaptions)
        if (changed) updateTalkCaptionBounds()
    }

    private fun updateSubtitleCues() {
        if (!::subtitles.isInitialized) return
        refreshAudioCorrection()
        maybeHealActDrift()
        val current = controller
        val external = !NativePlaybackService.castingSuppressed && (current?.deviceInfo?.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE || displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).isNotEmpty())
        if (external) {
            subtitles.visibility = View.GONE
            return
        }
        subtitles.visibility = View.VISIBLE
        renderCaptions(NativePlaybackService.currentCaptionCues())
    }

    override fun onStart() {
        super.onStart()
        tvCaptionWatch?.cancel()
        tvCaptionWatch = lifecycleScope.launch {
            com.aliflix.app.tv.watchTvCaptions(this@NativePlayerActivity, ::currentTvPayload, ::syncTvCaptionsAt)
        }
        if(talkCreated)talkVoice.restoreRoutedConversation()
        com.aliflix.app.talk.TalkPlayerConnection.attach(this)
        startSubtitleRenderLoop()
        sceneCaptureJob?.cancel()
        sceneCaptureJob = lifecycleScope.launch {
            var warmedRequest: String? = null
            while (isActive) {
                if (controller?.isPlaying == true || talkVisible &&
                    (sceneMemory.current() == null || sceneMemory.attentionFrame() == null)) sceneMemory.capture()
                val requestId = NativePlaybackService.activeRequestId
                if (controller?.isPlaying == true && selection != null && requestId != null && requestId != warmedRequest) {
                    warmedRequest = requestId
                    launch { prepareTalkRecall("current scene") }
                    prepareTalkTransport()
                }
                delay(2500)
            }
        }
        displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, NativePlaybackService::class.java))).buildAsync()
        controllerFuture = future
        future.addListener({
            if (controllerFuture !== future) return@addListener
            runCatching { future.get() }.onSuccess {
                controller = it
                it.addListener(listener)
                it.setPlaybackSpeed(settingsStore.settings.value.playbackSpeed)
                sendSurface()
                updateOutput()
                updateSubtitleCues()
                if (resumeReattachedSession) {
                    resumeReattachedSession = false
                    if (!talkPreparationPaused && it.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING)) {
                        it.play()
                    }
                }
            }.onFailure { ui = ui.copy(error = "Unable to connect to playback. Please retry.") }
        }, mainExecutor)
    }

    private fun updateOutput() {
        val current = controller ?: return
        val external = !NativePlaybackService.castingSuppressed && (current.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE || displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).isNotEmpty())
        videoFrame.visibility = if (external) View.INVISIBLE else View.VISIBLE
        updateTalkVideoBounds()
        val size = current.videoSize
        if (size.height > 0) videoFrame.setAspectRatio(size.width * size.pixelWidthHeightRatio / size.height)
        updateSubtitleCues()
        ui = ui.copy(external = external, revision = ui.revision + 1,
            ready = ui.ready || (ui.stage == null && current.playbackState == Player.STATE_READY),
            title = selection?.media?.title ?: current.mediaMetadata.title?.toString().orEmpty().ifBlank { "Aliflix" })
        silentlyInspectReleaseMetadata(current)
        val rejectRev = NativePlaybackService.embeddedSubtitleRejectedRevision
        if (rejectRev != lastObservedEmbeddedRejectRevision) {
            lastObservedEmbeddedRejectRevision = rejectRev
            automaticAttemptKey = null
            automaticAttemptFailures = 0
        }
        val activeReq = NativePlaybackService.activeRequest
        val offlineHasBundled = activeReq?.offlineDownloadId?.isNotBlank() == true &&
            (activeReq.subtitlesVtt.isNotBlank() || activeSubtitleCues.isNotEmpty() || NativePlaybackService.embeddedSubtitlesActive)
        if (ui.ready && preparation?.isActive != true && !offlineHasBundled && allowAutomaticSubtitles()) {
            val selected = selection
            val language = selectedSubtitleLanguage()
            val key = selected?.let { "${subtitleContentKey(it)}:${NativePlaybackService.activeRequestId}:$language" }
            val retryReady = automaticAttemptFailures == 0 ||
                (automaticAttemptFailures < 2 &&
                    android.os.SystemClock.elapsedRealtime() - lastAutomaticAttemptFailedAt >= 5_000L)
            if (selected != null && key != automaticAttemptKey && retryReady) NativePlaybackService.activeStreamUrl?.let { url ->
                loadAutomaticSubtitles(selected, language, url)
            }
        }
        scheduleAutomaticSubtitleSync()
        if (NativePlaybackService.handlesCineJoyRecovery) {
            NativePlaybackService.cineJoyRecoveryMessage?.let { if (ui.message != it) ui = ui.copy(message = it) }
        }
        if (!NativePlaybackService.handlesCineJoyRecovery && (current.playerError != null || NativePlaybackService.cineJoyRecoveryExhausted) && preparation?.isActive != true && ui.error == null) {
            if (selection != null) recover() else ui = ui.copy(error = "This stream couldn't play. Choose the title again to get a fresh stream.")
        }
    }

    private fun silentlyInspectReleaseMetadata(current: Player) {
        val activeRequestId = NativePlaybackService.activeRequestId ?: return
        val activeRequest = NativePlaybackService.activeRequest ?: return
        val currentSelection = selection
        val durationMs = current.duration.takeIf { it > 0L } ?: 0L
        val sig = buildString {
            append(activeRequestId).append('|').append(current.videoSize.width).append('x').append(current.videoSize.height)
            current.currentTracks.groups.forEach { group ->
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val f = group.getTrackFormat(i)
                        append('|').append(group.type).append(':').append(f.width).append('x').append(f.height)
                            .append(':').append(f.codecs).append(':').append(f.sampleMimeType)
                            .append(':').append(f.channelCount).append(':').append(f.colorInfo?.colorTransfer)
                    }
                }
            }
        }
        if (sig != lastTrackReleaseSignature) {
            lastTrackReleaseSignature = sig
            val fromTracks = VideoReleaseInspector.fromMedia3Tracks(
                selection = currentSelection,
                request = activeRequest,
                tracks = current.currentTracks,
                mediaMetadata = current.mediaMetadata,
                durationMs = durationMs,
            )
            val merged = VideoReleaseParser.mergeReleaseInfo(ui.videoReleaseInfo, fromTracks)
            if (merged != null && merged != ui.videoReleaseInfo) {
                ui = ui.copy(videoReleaseInfo = merged)
            }
        }
        if (inspectedReleaseRequestId != activeRequestId) {
            inspectedReleaseRequestId = activeRequestId
            releaseInspectionJob?.cancel()
            releaseInspectionJob = lifecycleScope.launch {
                val probed = VideoReleaseInspector.inspectStreamBackground(
                    context = this@NativePlayerActivity,
                    selection = currentSelection,
                    request = activeRequest,
                    current = ui.videoReleaseInfo,
                    durationMs = durationMs,
                )
                if (NativePlaybackService.activeRequestId == activeRequestId && probed != null) {
                    val merged = VideoReleaseParser.mergeReleaseInfo(ui.videoReleaseInfo, probed)
                    if (merged != null && merged != ui.videoReleaseInfo) {
                        ui = ui.copy(videoReleaseInfo = merged)
                    }
                }
            }
        }
    }

    private fun captureTvPlayback(): com.aliflix.tvlink.TvPlayback? {
        val payload = currentTvPayload() ?: return null
        tvHandoffRequestId = NativePlaybackService.activeRequestId
        return payload
    }

    private fun currentTvPayload(): com.aliflix.tvlink.TvPlayback? {
        val request = NativePlaybackService.activeRequest ?: return null
        val player = controller ?: return null
        if (!NativePlaybackService.playbackReady || sceneRange != null || ui.external || party.state.value.active) return null
        val settings = settingsStore.settings.value
        val vtt = activeSubtitleCuesJson?.let { renderSubtitleVtt(it, settings.subtitleDelaySeconds) }
            ?: request.subtitlesVtt
        val title = selection?.let { current ->
            listOfNotNull(current.media.title,
                current.episodeTitle?.takeIf { it.isNotBlank() } ?: if (current.media.type == com.aliflix.app.model.MediaType.TV)
                    "S${current.seasonNumber} E${current.episodeNumber}" else null).joinToString(" · ")
        } ?: request.title
        return request.toTvPlayback(settings, player.currentPosition, title, player, vtt,
            NativePlaybackService.embeddedSubtitlesActive, segments = ui.segments)
    }

    private suspend fun syncTvCaptionsAt(positionMs: Long): com.aliflix.tvlink.TvPlayback? {
        val active = NativePlaybackService.activeRequestId
        val player = controller ?: return null
        if (player.playWhenReady || !ui.audioSyncAvailable || currentTvPayload()?.subtitlesVtt.isNullOrBlank()) return null
        if (audioSyncJob?.isActive != true) {
            player.seekTo(positionMs.coerceAtLeast(0))
            val positioned = withTimeoutOrNull(3_000) {
                while (kotlin.math.abs(player.currentPosition - positionMs) > 1_500) delay(100)
                true
            } == true
            if (!positioned || NativePlaybackService.activeRequestId != active) return null
            syncWithAudio(waitForDialogue = false)
        }
        val job = audioSyncJob ?: return null
        val completed = withTimeoutOrNull(75_000) { job.join(); true } ?: false
        return if (completed && NativePlaybackService.activeRequestId == active && ui.audioSyncState == "Synced")
            currentTvPayload() else null
    }

    private fun openReceiverPicker() {
        if (isActiveLocalMedia()) return
        if (party.state.value.active) { ui = ui.copy(message = "Leave Watch Together to cast"); return }

        ui = ui.copy(message = null)
        val permission = "android.permission.ACCESS_LOCAL_NETWORK"
        if (android.os.Build.VERSION.SDK_INT >= 37 && checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            receiverPermission.launch(permission); return
        }
        runCatching {
            com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(this, receiverButton)
            if (!receiverButton.showDialog()) {
                receiverButton.performClick()
            }
        }.onFailure { ui = ui.copy(message = "Google Cast is unavailable on this phone.") }
    }

    private fun stopPlayback() {
        cancelProviderTrial()
        audioEditionJob?.cancel(); audioEditionRollback = null
        recordCurrentProgress(urgent = true)
        subtitleRenderJob?.cancel()
        preparation?.cancel(); controller?.stop(); controller?.clearMediaItems()
        startService(Intent(this, NativePlaybackService::class.java).setAction(NativePlaybackService.ACTION_STOP)); finish()
    }
    override fun onStop() {
        tvCaptionWatch?.cancel(); tvCaptionWatch = null
        cancelProviderTrial()
        talkPreparationJob?.cancel(); talkPreparationJob=null
        if (talkCreated) talkVoice.cancelPlayerPreparation()
        sceneCaptureJob?.cancel(); sceneCaptureJob = null
        sceneMemory.invalidate()
        duplexTalk = false
        if (talkVisible) closeTalk(keepTransport = false) else if (talkCreated) talkVoice.pauseSession()
        com.aliflix.app.talk.TalkPlayerConnection.detach(this)
        audioSyncJob?.cancel(); audioSyncJob = null
        pendingSpeechSync?.cancel(); pendingSpeechSync = null
        ui = ui.copy(audioSyncState = if (audioCorrection != null) "Synced" else null, audioSyncProgress = null, audioSyncMessage = null)
        recordCurrentProgress(urgent = true)
        subtitleRenderJob?.cancel()
        displays.unregisterDisplayListener(displayListener)
        sendSurface(clear = true); controller?.removeListener(listener); controller = null
        controllerFuture?.let(MediaController::releaseFuture); controllerFuture = null
        super.onStop()
    }
    override fun onDestroy() {
        NativePlaybackService.castRefreshProvider = null
        releaseInspectionJob?.cancel()
        if (talkCreated) talkVoice.close()
        subtitleCatalogueJob?.cancel()
        subtitleDelayCommit?.cancel()
        companionDiscovery?.cancel()
        audioEditionJob?.cancel()
        germanWarmup?.cancel()
        audioSyncJob?.cancel()
        captionPreferences.unregisterOnSharedPreferenceChangeListener(syncedCaptionListener)
        subtitleChoices.unregisterOnSharedPreferenceChangeListener(syncedCaptionListener)
        correctionStore.preferences.unregisterOnSharedPreferenceChangeListener(correctionStoreListener)
        recordCurrentProgress(urgent = true)
        if (::subtitles.isInitialized) subtitles.removeCallbacks(subtitleLayoutUpdate)
        subtitleRenderJob?.cancel()
        nextEpisodeWarmup?.cancel(); referencePreparation?.cancel()
        preparation?.cancel(); resolver?.close(); resolver = null; subtitleJob?.cancel(); episodeQueueJob?.cancel(); introJob?.cancel(); super.onDestroy()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::playerRoot.isInitialized) {
            playerRoot.post { updateSubtitlePadding(lastControlsVisible) }
        }
    }
    private fun sendSurface(clear: Boolean = false) {
        val surface = video.holder.surface.takeIf { !clear && it.isValid }
        NativePlaybackService.attachSurface(surfaceOwner, surface, tv = false)
    }
    private fun hideSystemBars() = WindowInsetsControllerCompat(window, window.decorView).let {
        it.hide(WindowInsetsCompat.Type.systemBars()); it.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
