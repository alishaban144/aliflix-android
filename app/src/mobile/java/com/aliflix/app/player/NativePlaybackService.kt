package com.aliflix.app.player

import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

import android.app.PendingIntent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Presentation
import android.view.Display
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.MediaRouter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.core.app.ServiceCompat
import androidx.media3.ui.PlayerView
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.Media
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import com.google.android.gms.cast.MediaQueueItem
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject
import java.net.Inet4Address

/** Owns decoding, session, notification and TV surface. No Activity/WebView references. */
@androidx.annotation.OptIn(UnstableApi::class)
class NativePlaybackService : MediaSessionService() {
    private var partyBridge: com.aliflix.app.party.PartyPlaybackBridge? = null
    private val boost = LocalAudioBoost()
    private val embeddedLanguageSample = ArrayDeque<SubtitleCue>()
    private val subtitlePreferences by lazy {
        getSharedPreferences(com.aliflix.app.data.PlaybackProviderRepository.PREFS_NAME, MODE_PRIVATE)
    }
    private val subtitlePreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == com.aliflix.app.data.PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES ||
            key == com.aliflix.app.data.PlaybackProviderRepository.KEY_PREFERRED_SUBTITLE_LANGUAGE) {
            handler.post { applyAutomaticSubtitlePreferences() }
        }
    }
    private fun applyAutomaticSubtitlePreferences() {
        val current = request ?: return
        val choices = getSharedPreferences("native-subtitle-choice", MODE_PRIVATE)
        val manual = scopedManualSubtitleChoice(choices.getString("manual-owner", null), choices.getString("manual-content", null),
            if (choices.contains("enabled")) choices.getBoolean("enabled", false) else null, selection) != null
        if (manual) return
        val enabled = subtitlePreferences.getBoolean(com.aliflix.app.data.PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES, true)
        val language = canonicalSubtitleLanguageCode(subtitlePreferences.getString(
            com.aliflix.app.data.PlaybackProviderRepository.KEY_PREFERRED_SUBTITLE_LANGUAGE, "EN").orEmpty()).lowercase()
        externalCaptionCues = emptyList()
        originalCaptionJson = null
        embeddedSubtitlesActive = false
        embeddedLanguageSample.clear()
        request = current.copy(preferEmbeddedSubtitles = enabled, subtitleLanguage = language, subtitlesVtt = "")
        activeRequest = request
        relay?.updateSubtitles("")
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setPreferredTextLanguage(language)
            .setSelectUndeterminedTextLanguage(false).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        if (enabled) {
            val match = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
                (0 until group.length).map { group to it }
            }.firstOrNull { (group, index) ->
                val format = group.getTrackFormat(index)
                group.isTrackSupported(index) && !format.id.orEmpty().contains("aliflix-external") &&
                    !isForcedEmbeddedTextFormat(format) &&
                    canonicalSubtitleLanguageCode(format.language.orEmpty()) == language.uppercase()
            }
            if (match != null) {
                embeddedSubtitlesActive = true
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            }
        }
    }
    private val preferenceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val audioRoutes by lazy { getSystemService(android.media.AudioManager::class.java) }
    private val routeCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(devices: Array<android.media.AudioDeviceInfo>) = updateBoost(true)
        override fun onAudioDevicesRemoved(devices: Array<android.media.AudioDeviceInfo>) = updateBoost(true)
    }
    private fun updateBoost(routeChanged: Boolean = false) {
        if (releasing || !::localPlayer.isInitialized || !::player.isInitialized) return
        boost.update((application as AliflixApplication).playerSettingsStore.settings.value.boostAudio,
            localPlayer.audioSessionId, player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE, routeChanged)
    }
    private var session: MediaSession? = null
    private var startupVolume: Float? = null
    private var pendingResumeMs: Long? = null
    private lateinit var localPlayer: ExoPlayer
    private lateinit var player: Player
    @Volatile private var activeHttpFactory: HttpDataSource.Factory =
        OkHttpDataSource.Factory(SharedCatalogueHttp.streamingClient)
            .setTransferListener(NetworkPlaybackProfile.transferListener())
    private val httpFactory: HttpDataSource.Factory = object : HttpDataSource.Factory {
        override fun createDataSource(): HttpDataSource = activeHttpFactory.createDataSource()
        override fun setDefaultRequestProperties(defaultRequestProperties: MutableMap<String, String>): HttpDataSource.Factory {
            activeHttpFactory.setDefaultRequestProperties(defaultRequestProperties)
            return this
        }
    }
    private var relay: CastStreamRelay? = null
    @Volatile private var request: NativePlaybackRequest? = null
    private val movieAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()
    private var companionAudio: NativePlaybackRequest? = null
    private var preferredQualityApplied = false
    private var preferredAudioLabelApplied = false
    private lateinit var cineJoyRecovery: CineJoyPlayerRecovery
    private var originalItem: MediaItem? = null
    private var externalCaptionCues: List<SubtitleCue> = emptyList()
    private var appliedCaptionDelaySeconds = 0.0
    private var originalCaptionJson: String? = null
    private val speechCapture = PlaybackSpeechBuffer(enableSpectralFallback = true)
    private val videoClock = PlaybackVideoClock()
    private var dialogueRecognition: RecentDialogueRecognition? = null
    private var dialogueRecognitionIdentity: String? = null
    private val embeddedSyncReference = EmbeddedSyncReference()
    private var playedUntil = 0.0
    private var lastAudioFingerprint = ""
    private var lastAudioFormat: androidx.media3.common.Format? = null
    private val subtitleFiles = mutableListOf<java.io.File>()
    private var selection: PlaybackSelection? = null
    private var presentation: Presentation? = null
    private var presentationPlayerView: PlayerView? = null
    private var phoneSurface: Surface? = null
    private var tvSurface: Surface? = null
    private var tvSurfaceOwner: String? = null
    private var castActivityDisplay: Int? = null
    private var displayWasOff = false
    private var phoneSurfaceOwner: String? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var relayWakeLock: PowerManager.WakeLock? = null
    private var releasing = false
    private var promotedForeground = false
    private val handler = Handler(Looper.getMainLooper())
    private var sceneEndMessage: androidx.media3.exoplayer.PlayerMessage? = null
    private var sceneEndArmed = false
    private var sceneAtEnd = false
    private val audioSelection by lazy { NativeAudioSelection(player, { choice ->
        preferredAudioLabelApplied = true
        if (player.deviceInfo.playbackType != DeviceInfo.PLAYBACK_TYPE_LOCAL ||
            !cineJoyRecovery.select(choice.mediaTrackGroup, choice.trackIndices.first())) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO).setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setOverrideForType(choice).build()
        }
    }, { speechCapture.generation to speechCapture.decodedFrameCount }, { localPlayer.audioFormat }, persist = ::saveAudioChoice) }
    private val captionTask = object : Runnable {
        override fun run() {
            if (releasing) return
            enforceSceneRange()
            cineJoyRecovery.tick()
            audioSelection.tick()
            if (player.deviceInfo.playbackType != DeviceInfo.PLAYBACK_TYPE_REMOTE)
                playedUntil = maxOf(playedUntil, player.currentPosition / 1000.0)
            if (android.os.Build.VERSION.SDK_INT >= 34 && player.isPlaying &&
                player.deviceInfo.playbackType != DeviceInfo.PLAYBACK_TYPE_REMOTE)
                dialogueRecognition?.recordPlayed(player.currentPosition / 1000.0, speechCapture.generation, speechCapture.continuityEpoch())
            val cues = currentCaptionCues()
            presentationPlayerView?.subtitleView?.setCues(cues)
            NativeCastActivity.renderCaptions(cues)
            handler.postDelayed(this, 100)
        }
    }
    private val progressTask = object : Runnable {
        override fun run() { saveProgress(false); handler.postDelayed(this, 5000) }
    }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { castingSuppressed = false; updateDisplay() }
        override fun onDisplayChanged(displayId: Int) = updateDisplay()
        override fun onDisplayRemoved(displayId: Int) { castingSuppressed = false; updateDisplay() }
    }
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            updateWifiLock(); updateDisplay()
        }
    }

    override fun onCreate() {
        super.onCreate()
        speechCapture.enableNeural(applicationContext)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Video playback", NotificationManager.IMPORTANCE_LOW),
        )
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID).setChannelId(CHANNEL_ID).build())
        val adaptiveHttp = AdaptiveHeaderHttpDataSource.Factory(httpFactory) { request?.referer.orEmpty() }
        val scopedHttp = ResolvingDataSource.Factory(adaptiveHttp) { spec ->
            val current = request
            current?.resolveStreamSpec(spec) ?: spec
        }
        val bandwidthMeter = StartupStreamCache.bandwidthMeter(this)
        localPlayer = ExoPlayer.Builder(this)
            .setBandwidthMeter(bandwidthMeter)
            .setRenderersFactory(SpeechCaptureRenderers(this, speechCapture).setEnableDecoderFallback(true))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(30_000, 60_000, 500, 2_500).build())
            .setMediaSourceFactory(DefaultMediaSourceFactory(androidx.media3.datasource.DataSource.Factory {
                when {
                    request?.isLocalMedia == true -> DefaultDataSource.Factory(this).createDataSource()
                    request?.offlineDownloadId?.isNotBlank() == true -> {
                        val current = checkNotNull(request)
                        DefaultDataSource(this, com.aliflix.app.downloads.OfflineDownloads.get(this).offlinePlaybackFactory(current).createDataSource())
                    }
                    else -> {
                val fragments = androidx.media3.datasource.DataSource.Factory {
                    val source = scopedHttp.createDataSource()
                    val current = request
                    if (current?.referer == CineJoyNativeCatalog.REFERER)
                        CineJoyFragmentDataSource(source, current.url) else source
                }
                val playlists = androidx.media3.datasource.DataSource.Factory {
                    val source = fragments.createDataSource()
                    val current = request
                    if (current?.referer == CineJoyNativeCatalog.REFERER)
                        CineJoyAudioPlaylistDataSource(source, current.url, fragments) else source
                }
                val rawUpstream = StartupStreamCache.factory(this, DefaultDataSource.Factory(this, playlists)).createDataSource()
                    val cachedUpstream = CachedPlaylistDataSource(rawUpstream, InMemoryManifestCache.shared)
                    val compatUpstream = HlsPlaylistCompatDataSource(cachedUpstream)
                    val current = request
                    val isPunkflix = current != null && needsPunkflixSubtitleSanitizer(current.url, current.referer)
                    val sanitizedUpstream = if (isPunkflix) PunkflixPlaylistSanitizerDataSource(compatUpstream) else compatUpstream
                    if (current != null && current.referer == CineJoyNativeCatalog.REFERER)
                        CineJoyManifestDataSource(sanitizedUpstream, current.url, current.preferredVideoWidth, current.preferredVideoHeight,
                            adaptiveVideo = (application as AliflixApplication).playerSettingsStore.settings.value.preferredVideoQuality != PreferredVideoQuality.LOW,
                        ) else sanitizedUpstream
                    }
                }
            }, ReferenceExtractorsFactory(embeddedSyncReference)).setLoadErrorHandlingPolicy(UniversalLoadErrorPolicy()))
            .setAudioAttributes(movieAudioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        localPlayer.setVideoFrameMetadataListener { timeUs, releaseNs, _, _ -> videoClock.frame(timeUs, releaseNs) }
        localPlayer.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) { updateBoost() }
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                if (!embeddedSubtitlesActive || request?.preferEmbeddedSubtitles != true) return
                val text = cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString(" ").trim()
                if (text.isEmpty()) return
                embeddedLanguageSample.addLast(SubtitleCue(0.0, 1.0, text))
                while (embeddedLanguageSample.size > 80) embeddedLanguageSample.removeFirst()
                if (!subtitleLanguageIsPlausible(embeddedLanguageSample.toList(), request?.subtitleLanguage.orEmpty())) {
                    embeddedSubtitlesActive = false
                    embeddedSubtitleRejectedRevision++
                    request = request?.copy(preferEmbeddedSubtitles = false)
                    localPlayer.trackSelectionParameters = localPlayer.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
            }
            override fun onRenderedFirstFrame() {
                if (!restorePendingResume()) return
                renderedStreamUrl = activeStreamUrl
                releaseStartupMute()
                PlaybackStartupTiming.mark("first_frame")
            }
        })
        player = runCatching {
            CastPlayer.Builder(this).setLocalPlayer(localPlayer)
                .setRemotePlayer(RemoteCastPlayer.Builder(this).setMediaItemConverter(relayConverter()).build())
                .build()
        }.onFailure { android.util.Log.e("AliflixCast", "Google Cast initialization failed", it) }
            .getOrDefault(localPlayer)
        cineJoyRecovery = CineJoyPlayerRecovery(player, handler, ::saveAudioChoice)
        subtitlePreferences.registerOnSharedPreferenceChangeListener(subtitlePreferenceListener)
        audioRoutes.registerAudioDeviceCallback(routeCallback, handler)
        preferenceScope.launch {
            (application as AliflixApplication).playerSettingsStore.settings.collect { updateBoost() }
        }
        partyBridge = com.aliflix.app.party.PartyPlaybackBridge(player,
            com.aliflix.app.party.WatchPartyClient.get(this), preferenceScope) { selection }
        player.addListener(cineJoyRecovery)
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                val fingerprint = selectedAudioFingerprint()
                val currentAudioFormat = selectedAudioFormat()
                if (fingerprint.isNotBlank() && !sameAudioTrackIdentity(lastAudioFingerprint, fingerprint, lastAudioFormat, currentAudioFormat)) {
                    speechCapture.reset(); playedUntil = player.currentPosition / 1000.0
                    lastAudioFingerprint = fingerprint
                    lastAudioFormat = currentAudioFormat
                } else if (fingerprint.isNotBlank()) {
                    lastAudioFingerprint = fingerprint
                    if (currentAudioFormat != null) lastAudioFormat = currentAudioFormat
                }
                if (!preferredQualityApplied && (application as AliflixApplication).playerSettingsStore.settings.value.preferredVideoQuality == PreferredVideoQuality.LOW && lowestVideoTrack(tracks) != null) {
                    preferredQualityApplied = true
                    applyLowestVideoTrack(player, tracks)
                }
                applySavedAudioChoice(tracks)
                val preferences = getSharedPreferences(com.aliflix.app.data.PlaybackProviderRepository.PREFS_NAME, MODE_PRIVATE)
                val automaticEnabled = preferences.getBoolean(com.aliflix.app.data.PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES, true)
                val choices = getSharedPreferences("native-subtitle-choice", MODE_PRIVATE)
                val manual = scopedManualSubtitleChoice(choices.getString("manual-owner", null), choices.getString("manual-content", null),
                    if (choices.contains("enabled")) choices.getBoolean("enabled", false) else null, selection) != null
                if (request?.preferEmbeddedSubtitles != true || embeddedSubtitlesActive || !automaticEnabled || manual) return
                val language = canonicalSubtitleLanguageCode(request?.subtitleLanguage.orEmpty())
                val match = tracks.groups.asSequence().filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
                    (0 until group.length).asSequence().map { group to it }
                }.firstOrNull { (group, index) ->
                    val format = group.getTrackFormat(index)
                    group.isTrackSupported(index) && !format.id.orEmpty().contains("aliflix-external") &&
                        !isForcedEmbeddedTextFormat(format) &&
                        canonicalSubtitleLanguageCode(format.language.orEmpty()) == language
                } ?: return
                embeddedSubtitlesActive = true
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            }
            override fun onEvents(player: Player, events: Player.Events) {
                if (releasing) return
                enforceSceneRange()
                updateBoost()
                playbackReady = player.playbackState == Player.STATE_READY
                if (playbackReady) {
                    PlaybackStartupTiming.mark("ready")
                    applySavedAudioChoice(player.currentTracks)
                }
                playbackFailure = player.playerError
                hasSelectedAudio = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                val audioOnly = playbackReady && hasSelectedAudio && player.currentTracks.groups.none { it.type == C.TRACK_TYPE_VIDEO }
                // Cast receivers and audio-only media do not emit a local first
                // video frame. Confirm their resumed media clock before saving.
                if (playbackReady && (audioOnly || player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) && restorePendingResume()) {
                    if (audioOnly) {
                        renderedStreamUrl = activeStreamUrl
                        releaseStartupMute()
                    }
                }
                updateWifiLock()
                updateDisplay()
                if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) || events.contains(Player.EVENT_IS_PLAYING_CHANGED) || events.contains(Player.EVENT_POSITION_DISCONTINUITY) || events.contains(Player.EVENT_DEVICE_INFO_CHANGED)) saveProgress(true)
            }
        })
        val activity = PendingIntent.getActivity(this, 0, Intent(this, NativePlayerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, nativePhoneLaunchOptions())
        session = MediaSession.Builder(this, player).setSessionActivity(activity)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    if (controller.packageName == packageName) return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                            .add(SessionCommand(ACTION_STOP_CAST, Bundle.EMPTY))
                            .add(SessionCommand(ACTION_SET_CAST_SUBTITLES, Bundle.EMPTY))
                            .build()).build()
                    return if (controller.isTrusted) super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()
                }
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                    if (command.customAction == ACTION_STOP_CAST && controller.packageName == packageName) {
                        saveProgress(true)
                        castingSuppressed = true
                        if (player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) {
                            runCatching { com.google.android.gms.cast.framework.CastContext.getSharedInstance(this@NativePlaybackService).sessionManager.endCurrentSession(true) }
                        }
                        NativeCastActivity.closeOutput(); tvSurface = null; tvSurfaceOwner = null; castActivityDisplay = null
                        // Selecting the system's default route disconnects wireless display without stopping decoding.
                        val router = getSystemService(MediaRouter::class.java)
                        router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO or MediaRouter.ROUTE_TYPE_LIVE_AUDIO, router.defaultRoute)
                        updateDisplay()
                        localPlayer.setVideoSurface(phoneSurface?.takeIf { it.isValid })
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (command.customAction == ACTION_SET_CAST_SUBTITLES && controller.packageName == packageName) {
                        val enabled = args.getBoolean("enabled", true)
                        runCatching {
                            val castSession = com.google.android.gms.cast.framework.CastContext.getSharedInstance(this@NativePlaybackService).sessionManager.currentCastSession
                            castSession?.remoteMediaClient?.setActiveMediaTracks(if (enabled) longArrayOf(1L) else longArrayOf())
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
            }).build()
        displays.registerDisplayListener(displayListener, handler)
        androidx.core.content.ContextCompat.registerReceiver(this, screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        activeService = this
        handler.post(progressTask)
        handler.post(captionTask)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    private fun ensureForegroundNotification(title: String) {
        if (promotedForeground) return
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(com.aliflix.app.R.drawable.ic_cast_notification)
                .setContentTitle(title.ifBlank { "Aliflix" })
                .setContentText("Preparing video")
                .setOnlyAlertOnce(true)
                .build(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        promotedForeground = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            saveProgress(true)
            player.stop(); player.clearMediaItems(); stopSelf()
            return START_NOT_STICKY
        }
        val foregroundStart = intent?.getBooleanExtra("foregroundStart", false) == true
        if (foregroundStart || (intent != null && !intent.hasExtra("requestFile") && !promotedForeground)) {
            ensureForegroundNotification(request?.title.orEmpty())
        }
        intent?.let { nativeRequestPayload(this, it, consume = true) }?.let { raw ->
            runCatching {
                val next = NativePlaybackRequest.fromJson(raw)
                if (next.playing) {
                    // Android 15+ can reject audio focus before Media3's first playing event.
                    // Promote first; Media3 then replaces this with its real media notification.
                    ensureForegroundNotification(next.title)
                }
                activeRequestId = intent.getStringExtra("requestFile")
                load(next, SharedSceneRange.from(intent))
            }.onFailure {
                android.util.Log.e("AliflixPlayback", "Unable to start native playback", it)
                playbackFailure = androidx.media3.common.PlaybackException("Unable to start native playback", it,
                    androidx.media3.common.PlaybackException.ERROR_CODE_UNSPECIFIED)
                player.stop(); player.clearMediaItems(); stopSelf()
            }
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    private fun load(next: NativePlaybackRequest, scene: SharedSceneRange?) {
        audioSelection.reset()
        cineJoyRecovery.reset(false)
        speechCapture.reset()
        embeddedSyncReference.reset(); playedUntil = 0.0
        lastAudioFingerprint = ""
        lastAudioFormat = null
        val restartingLocalVideo = next.isLocalMedia && next.localMediaId == request?.localMediaId && next.positionMs == 0L
        if (!restartingLocalVideo) saveProgress(true)
        sceneEndMessage?.cancel()
        sceneEndMessage = null
        sceneEndArmed = false
        sceneAtEnd = false
        activeScene = scene
        pendingResumeMs = next.positionMs.takeIf { it > 0 }
        player.stop(); player.clearMediaItems()
        relay?.close(); relay = null
        subtitleFiles.forEach { runCatching { it.delete() } }
        subtitleFiles.clear()
        request = next
        val incomingSelection = runCatching {
            val json = JSONObject(next.selectionJson)
            PlaybackSelection(Media.fromJson(json.getJSONObject("media")),
                seasonNumber = json.optInt("season", 1), episodeNumber = json.optInt("episode", 1),
                episodeTitle = json.optString("episodeTitle").takeIf { it.isNotBlank() },
                source = PlaybackSource(
                    PlaybackProvider.fromStoredValue(json.getString("provider"))
                        ?: com.aliflix.app.model.defaultGeneralPlaybackProvider(),
                    json.getString("baseUrl"),
                ))
        }.getOrNull()
        selection = incomingSelection
        companionAudio = next.companionAudio().takeIf { player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_LOCAL }
        preferredQualityApplied = false
        preferredAudioLabelApplied = false
        val audioChoicePrefs = getSharedPreferences("native-audio-choice", MODE_PRIVATE)
        val scopedSavedAudio = incomingSelection?.media?.key?.let { mediaKey ->
            audioChoicePrefs.getString("language:$mediaKey", null)
        }
        val preferredAudio = (companionAudio?.sourceAudioLanguage ?: next.sourceAudioLanguage)
            .takeIf { it.isNotBlank() }?.substringBefore('-')
            ?: scopedSavedAudio
            ?: next.startupAudioLanguage.takeIf { it.isNotBlank() }?.substringBefore('-')
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setPreferredAudioLanguage(preferredAudio)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .build()
        player.trackSelectionParameters = preferredQualityParameters(player.trackSelectionParameters,
            (application as AliflixApplication).playerSettingsStore.settings.value.preferredVideoQuality)
        // CineJoy can mislabel dimensions (Dark's 1080p decodes to 2160x1080).
        // Keep its AVC quality ladder for Auto rather than forcing that heavy rendition.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMinVideoSize(0, 0)
            .build()
        val attachExternalSubtitles = next.subtitlesVtt.isNotBlank() &&
            (next.offlineDownloadId.isBlank() || next.offlineAutoSubtitles)
        externalCaptionCues = if (!attachExternalSubtitles) emptyList()
            else parseTimedTextSubtitleCues(next.subtitlesVtt)
        originalCaptionJson = externalCaptionCues.takeIf { it.isNotEmpty() }?.let(::subtitleCuesJson)
        val delay = (application as AliflixApplication).playerSettingsStore.settings.value.subtitleDelaySeconds
        appliedCaptionDelaySeconds = delay
        val initialVtt = when {
            !attachExternalSubtitles -> ""
            externalCaptionCues.isEmpty() -> next.subtitlesVtt
            else -> correctedMobileVtt(externalCaptionCues, null, delay)
        }
        val prepared = next.copy(subtitlesVtt = initialVtt)
        request = prepared
        externalCaptionCues = if (attachExternalSubtitles) parseTimedTextSubtitleCues(initialVtt) else emptyList()
        embeddedSubtitlesActive = false
        embeddedLanguageSample.clear()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setPreferredTextLanguage(next.subtitleLanguage)
            .setSelectUndeterminedTextLanguage(false)
            // Enable embedded text only after onTracksChanged finds this exact language.
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !attachExternalSubtitles).build()
        // CastStreamRelay is created lazily inside relayConverter() only when a Cast device connects.
        relay = null
        playbackReady = false; playbackFailure = null; hasSelectedAudio = false
        activeRequest = prepared
        activeStreamUrl = next.url
        activeServerLabel = ""
        activeAvailableServers = emptyList()
        activeSubtitleTrack = null
        activeSubtitleTracks = emptyList()
        activeVideoReleaseInfo = null
        renderedStreamUrl = null
        val networkConfig = NetworkPlaybackProfile.current(this)
        // Referer/Origin are applied dynamically per host by AdaptiveHeaderHttpDataSource over pooled OkHttp.
        val okStreaming = SharedCatalogueHttp.streamingClientWithTimeouts(
            connectTimeoutMs = networkConfig.httpConnectTimeoutMs,
            readTimeoutMs = networkConfig.httpReadTimeoutMs.coerceAtLeast(12_000),
        )
        activeHttpFactory = OkHttpDataSource.Factory(okStreaming)
            .setUserAgent(next.userAgent.ifBlank { DIRECT_BROWSER_UA })
            .setTransferListener(NetworkPlaybackProfile.transferListener())
        val saved = if (next.offlineDownloadId.isNotBlank()) {
            val store = com.aliflix.app.downloads.OfflineDownloads.get(this)
            store.entries.value.firstOrNull { it.id == next.offlineDownloadId }?.download
                ?: store.manager.downloadIndex.getDownload(next.offlineDownloadId)
        } else null
        require(next.offlineDownloadId.isBlank() || saved?.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED) { "Download unavailable" }
        val artworkUri = selection?.media?.backdropUrl?.let(android.net.Uri::parse)
            ?: next.localThumbnailPath
                .takeIf { com.aliflix.app.downloads.isSafeLocalThumbnailPath(this, it) }
                ?.let { android.net.Uri.fromFile(java.io.File(it)) }
        val itemBuilder = (saved?.request?.toMediaItem()?.buildUpon() ?: MediaItem.Builder()).setMediaId(selection?.key ?: next.title).setUri(next.url)
            .setMimeType(next.mimeType.takeIf { it.isNotBlank() }).setMediaMetadata(MediaMetadata.Builder().setTitle(next.title)
                .setSubtitle(selection?.episodeTitle)
                .setArtworkUri(artworkUri).build())
        if (attachExternalSubtitles) {
            val file = java.io.File(cacheDir, "native-playback-subtitles.vtt").apply { writeText(initialVtt) }
            val lang = next.subtitleLanguage.ifBlank { "en" }
            itemBuilder.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(android.net.Uri.fromFile(file))
                .setId("aliflix-external").setMimeType("text/vtt").setLanguage(lang).setLabel(next.subtitleLabel)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED).build()))
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setPreferredTextLanguage(lang)
                .setSelectUndeterminedTextLanguage(true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
        }
        if (next.offlineDownloadId.isNotBlank() && !next.offlineAutoSubtitles) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        }
        originalItem = itemBuilder.build()
        cineJoyRecovery.reset(next.offlineDownloadId.isBlank() && next.referer == CineJoyNativeCatalog.REFERER)
        // Even direct/offline requests cannot emit local sound ahead of the first video frame.
        startupVolume = startupVolume ?: localPlayer.volume
        localPlayer.volume = 0f
        videoClock.reset()
        val localItem = localCaptionItem(checkNotNull(originalItem))
        val companion = companionAudio
        if (companion == null) player.setMediaItem(localItem, next.positionMs)
        else {
            val adaptive = (application as AliflixApplication).playerSettingsStore.settings.value.preferredVideoQuality != PreferredVideoQuality.LOW
            val video = DefaultMediaSourceFactory(StartupStreamCache.mediaFactory(this, next, adaptive), ReferenceExtractorsFactory(embeddedSyncReference))
                .setLoadErrorHandlingPolicy(UniversalLoadErrorPolicy())
                .createMediaSource(localItem)
            val audioItem = MediaItem.Builder().setUri(companion.url).setMimeType(companion.mimeType)
            if (next.companionAudioOffsetMs > 0) audioItem.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(next.companionAudioOffsetMs).build())
            val donor = DefaultMediaSourceFactory(StartupStreamCache.mediaFactory(this, companion))
                .setLoadErrorHandlingPolicy(UniversalLoadErrorPolicy())
                .createMediaSource(audioItem.build())
            localPlayer.setMediaSource(MergingMediaSource(true, false,
                FilteringMediaSource(video, setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_TEXT)),
                FilteringMediaSource(donor, C.TRACK_TYPE_AUDIO)), next.positionMs)
        }
        PlaybackStartupTiming.mark("media3_prepare")
        player.prepare()
        player.playWhenReady = next.playing
        updateDisplay()
    }

    private fun restorePendingResume(): Boolean {
        val pending = pendingResumeMs ?: return true
        val duration = player.duration
        if (duration <= 0) return false
        val target = if (activeScene != null) pending.coerceAtMost((duration - 1).coerceAtLeast(0))
            else pending.coerceAtMost((duration - 1_000).coerceAtLeast(0))
        if (kotlin.math.abs(player.currentPosition - target) > 3_000) {
            player.seekTo(target)
            return false
        }
        pendingResumeMs = null
        return true
    }

    private fun releaseStartupMute() {
        startupVolume?.let { localPlayer.volume = it }
        startupVolume = null
    }

    private fun applySavedAudioChoice(tracks: androidx.media3.common.Tracks) {
        if (preferredAudioLabelApplied || companionAudio != null) return
        val savedLabel = selection?.let {
            getSharedPreferences("native-audio-choice", MODE_PRIVATE).getString("label:${it.source.identity.name}:${it.key}", null)
        }
        if (savedLabel.isNullOrBlank()) { preferredAudioLabelApplied = true; return }
        val match = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).map { group to it }
        }.firstOrNull { (group, index) -> group.isTrackSupported(index, true) && group.getTrackFormat(index).label == savedLabel } ?: return
        // v142 could persist a failed choice. Establish default audio first, then
        // restore the preference transactionally so a bad saved track cannot trap startup.
        if (cineJoyRecovery.enabled && player.playbackState != Player.STATE_READY) return
        preferredAudioLabelApplied = true
        if (cineJoyRecovery.enabled) cineJoyRecovery.select(match.first.mediaTrackGroup, match.second)
        else player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(match.first.mediaTrackGroup, match.second)).build()
    }

    private fun saveAudioChoice(language: String?, label: String?) {
        val prefs = getSharedPreferences("native-audio-choice", MODE_PRIVATE).edit()
        val mediaKey = selection?.media?.key
        val labelKey = selection?.let { "label:${it.source.identity.name}:${it.key}" }
        val langKey = mediaKey?.let { "language:$it" }
        if (!language.isNullOrBlank() && language != "und") {
            langKey?.let { prefs.putString(it, language) }
            labelKey?.let(prefs::remove)
        } else if (!label.isNullOrBlank()) {
            langKey?.let(prefs::remove)
            labelKey?.let { prefs.putString(it, label) }
        }
        prefs.remove("language").remove("label").apply()
    }

    private fun refreshCastStreamRequest(): NativePlaybackRequest? {
        val current = request ?: return null
        val sel = selection ?: return null
        val posMs = runCatching {
            runBlocking(Dispatchers.Main.immediate) { player.currentPosition.coerceAtLeast(0L) }
        }.getOrDefault(current.positionMs)
        val refreshed = runCatching {
            runBlocking {
                val direct = withTimeoutOrNull(12_000L) {
                    when (sel.source.identity) {
                        MobilePlaybackProvider.VIXSRC ->
                            VixSrcNativeCatalog.resolve(sel, posMs, requireOriginalAudio = false)
                        MobilePlaybackProvider.PUNKFLIX ->
                            PunkflixNativeCatalog.resolve(sel, posMs, requireOriginalAudio = false)
                        PlaybackProviderId.CINEJOY ->
                            CineJoyNativeCatalog.resolve(
                                sel, posMs, emptySet(), null, {}, false,
                                lowQuality = false, validate = {}, onServer = {},
                            )
                        MobilePlaybackProvider.SERIENSTREAM ->
                            SerienstreamNativeCatalog.resolve(
                                sel, posMs, emptySet(), null, false, {}, {},
                                audioLanguage = current.sourceAudioLanguage.takeIf { it.isNotBlank() },
                            )
                        else -> null
                    }
                }
                direct ?: withTimeoutOrNull(18_000L) {
                    castRefreshProvider?.invoke(sel, posMs)
                }
            }
        }.getOrNull() ?: return null
        val merged = refreshed.copy(
            subtitlesVtt = current.subtitlesVtt,
            subtitleLanguage = current.subtitleLanguage,
            subtitleLabel = current.subtitleLabel,
            positionMs = posMs,
            playing = true,
        )
        handler.post {
            if (!releasing) {
                request = merged
                activeRequest = merged
                activeStreamUrl = merged.url
                val networkConfig = NetworkPlaybackProfile.current(this)
                activeHttpFactory = OkHttpDataSource.Factory(
                    SharedCatalogueHttp.streamingClientWithTimeouts(
                        connectTimeoutMs = networkConfig.httpConnectTimeoutMs,
                        readTimeoutMs = networkConfig.httpReadTimeoutMs.coerceAtLeast(12_000),
                    ),
                ).setUserAgent(merged.userAgent.ifBlank { DIRECT_BROWSER_UA })
                    .setTransferListener(NetworkPlaybackProfile.transferListener())
            }
        }
        return merged
    }

    private fun reloadCastMediaWithRefreshedRequest(refreshed: NativePlaybackRequest) {
        handler.post {
            if (releasing || player.deviceInfo.playbackType != DeviceInfo.PLAYBACK_TYPE_REMOTE) return@post
            val pos = player.currentPosition.coerceAtLeast(refreshed.positionMs)
            request = refreshed
            activeRequest = refreshed
            activeStreamUrl = refreshed.url
            val rebuiltItem = originalItem?.buildUpon()?.setUri(refreshed.url)?.build()
                ?.also { originalItem = it } ?: return@post
            player.setMediaItem(localCaptionItem(rebuiltItem), pos)
            player.prepare()
            player.playWhenReady = true
        }
    }

    private fun relayConverter(): MediaItemConverter = object : MediaItemConverter {
        private val delegate = DefaultMediaItemConverter()
        override fun toMediaItem(item: MediaQueueItem): MediaItem = localCaptionItem(originalItem ?: delegate.toMediaItem(item))
        override fun toMediaQueueItem(item: MediaItem): MediaQueueItem {
            val current = checkNotNull(request)
            val currentRelay = relay ?: CastStreamRelay(
                request = current,
                address = lanAddress(),
                onUpstreamAuthFailure = ::refreshCastStreamRequest,
                onNonMasterAuthRefreshed = ::reloadCastMediaWithRefreshedRequest,
            ).also { relay = it }
            val builder = item.buildUpon().setUri(currentRelay.streamUrl)
            if (current.subtitlesVtt.isNotBlank()) builder.setSubtitleConfigurations(listOf(
                MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(currentRelay.subtitleUrl))
                    .setMimeType("text/vtt").setLanguage(current.subtitleLanguage).setLabel(current.subtitleLabel).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()))
            val queueItem = delegate.toMediaQueueItem(builder.build())
            return withCastSubtitles(queueItem, current, currentRelay.subtitleUrl)
        }
    }

    private fun localCaptionItem(item: MediaItem): MediaItem {
        // Local external captions already render from the owned cue timeline.
        // Keep their configuration in originalItem and the Cast converter, but
        // do not merge a redundant text source into local audio/video: its
        // renderer can prevent EOS after seeking past its final short cue.
        val configs = item.localConfiguration?.subtitleConfigurations ?: return item
        return if (configs.none { it.id == "aliflix-external" }) item else item.buildUpon()
            .setSubtitleConfigurations(configs.filterNot { it.id == "aliflix-external" }).build()
    }

    private fun lanAddress(): String {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val wifi = connectivity.allNetworks.firstOrNull { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        val network = wifi ?: connectivity.activeNetwork
        return connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
            ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress }?.hostAddress
            ?: error("Connect the phone and TV to the same Wi-Fi network")
    }

    @Suppress("DEPRECATION")
    private fun updateDisplay() {
        if (releasing) return
        val display = if (castingSuppressed || player.mediaItemCount == 0 || player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE) null else
            getSystemService(MediaRouter::class.java).getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO).presentationDisplay
                ?: displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()
        // Reattaching an unchanged phone surface can emit another player event indefinitely.
        // Phone attachments are handled by the surface command; this method handles TV transitions.
        if (display == null && presentation == null) {
            if (castActivityDisplay != null || tvSurface != null) {
                NativeCastActivity.closeOutput(); tvSurface = null; tvSurfaceOwner = null; castActivityDisplay = null
                localPlayer.setAudioAttributes(movieAudioAttributes, true)
                localPlayer.setVideoSurface(phoneSurface?.takeIf { it.isValid })
            }
            return
        }
        if (display != null && !castingSuppressed && castActivityDisplay != display.displayId) {
            castActivityDisplay = display.displayId
            val options = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
            val intent = Intent(this, NativeCastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (getSystemService(android.app.ActivityManager::class.java).isActivityStartAllowedOnDisplay(this, display.displayId, intent)) {
                runCatching { startActivity(intent, options.toBundle()) }
            }
        }
        if (display != null && tvSurface?.isValid == true) return
        // Some system routes suspend their compositor on lock. Recreate the fallback surface
        // after that power cycle: a valid Surface can still refer to the abandoned producer.
        if (display?.state == Display.STATE_OFF) displayWasOff = true
        if (displayWasOff && display?.state == Display.STATE_ON) {
            displayWasOff = false
            presentationPlayerView?.player = null
            runCatching { presentation?.dismiss() }; presentation = null; presentationPlayerView = null
        }
        if (presentation?.display?.displayId == display?.displayId && presentation?.isShowing == true) return
        presentationPlayerView?.player = null
        runCatching { presentation?.dismiss() }
        presentation = null; presentationPlayerView = null
        if (display == null || player.mediaItemCount == 0) {
            NativeCastActivity.closeOutput(); tvSurface = null; tvSurfaceOwner = null; castActivityDisplay = null
            localPlayer.setAudioAttributes(movieAudioAttributes, true)
            localPlayer.setVideoSurface(phoneSurface?.takeIf { it.isValid })
            return
        }
        runCatching {
            val output = Presentation(this, display)
            val view = PlayerView(output.context).apply { useController = false; this.player = localPlayer; setBackgroundColor(android.graphics.Color.BLACK) }
            output.setContentView(view, FrameLayout.LayoutParams(-1, -1))
            // Apply only to the TV window. Never dismiss the phone's secure lock or wake its screen.
            output.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            output.show()
            output.window?.setLayout(-1, -1)
            presentation = output; presentationPlayerView = view
            // The selected external output must not be paused by focus changes in phone apps.
            localPlayer.setAudioAttributes(movieAudioAttributes, false)
        }.onFailure {
            presentationPlayerView?.player = null
            android.util.Log.e("AliflixPlayback", "Unable to attach external display", it)
        }
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("WakelockTimeout")
    private fun updateWifiLock() {
        val current = request
        val needsNetwork = (current != null && !current.isLocalMedia && current.offlineDownloadId.isBlank()) ||
            player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE ||
            relay != null
        val activeState = player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY
        val needed = needsNetwork && player.playWhenReady && activeState && player.mediaItemCount > 0 && player.playerError == null
        if (needed && wifiLock?.isHeld != true) {
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Aliflix:NativeCastWifi")
                .apply { setReferenceCounted(false); acquire() }
        } else if (!needed) { wifiLock?.takeIf { it.isHeld }?.release(); wifiLock = null }
        val relaying = needed && (relay != null || player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE ||
            presentation != null || tvSurface != null)
        if (relaying && relayWakeLock?.isHeld != true) {
            relayWakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Aliflix:CastRelay")
                .apply { setReferenceCounted(false); acquire() }
        } else if (!relaying) { relayWakeLock?.takeIf { it.isHeld }?.release(); relayWakeLock = null }
    }

    private fun saveProgress(urgent: Boolean) {
        val current = selection ?: return
        if (activeScene != null || !canRecordProgress || player.currentMediaItem?.mediaId != current.key ||
            player.playbackState !in setOf(Player.STATE_READY, Player.STATE_BUFFERING, Player.STATE_ENDED)) return
        val duration = player.duration
        if (duration <= 0) return
        val ended = player.playbackState == Player.STATE_ENDED
        val active = request
        if (active?.isLocalMedia == true) {
            com.aliflix.app.downloads.LocalVideoStore.get(this)
                .saveProgress(active.localMediaId, player.currentPosition, duration, ended = ended)
            if (current.media.id <= 0) return
        }
        (application as AliflixApplication).playbackProgressStore.savePlayerProgress(current, player.currentPosition / 1000.0, duration / 1000.0, urgent, ended = ended)
    }

    private fun enforceSceneRange() {
        val scene = activeScene ?: return
        val duration = player.duration
        if (duration <= 0 || player.playbackState == Player.STATE_IDLE) return
        val end = scene.endMs.coerceAtMost(duration)
        if (scene.startMs >= end) {
            if (player.playWhenReady) player.pause()
            return
        }
        if (!sceneEndArmed && end < duration && !localPlayer.currentTimeline.isEmpty) {
            sceneEndArmed = true
            sceneEndMessage = localPlayer.createMessage { _, _ ->
                if (activeScene == scene && !releasing && player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_LOCAL &&
                    player.currentPosition >= end - 100) {
                    sceneAtEnd = true
                    player.pause()
                }
            }.setLooper(Looper.getMainLooper()).setPosition(end).setDeleteAfterDelivery(false).send()
        }
        val position = player.currentPosition
        if (position < scene.startMs - 60) {
            player.seekTo(scene.startMs)
        } else if (position >= end) {
            if (player.playWhenReady) {
                if (sceneAtEnd && player.playbackState != Player.STATE_ENDED) {
                    sceneAtEnd = false
                    player.seekTo(scene.startMs)
                }
                else player.pause()
            } else if (position > end + 100) {
                player.seekTo(end)
            }
            sceneAtEnd = !player.playWhenReady
        } else if (position < end - 200) {
            sceneAtEnd = false
        }
    }

    override fun onDestroy() {
        partyBridge?.close(); partyBridge = null
        releasing = true
        subtitlePreferences.unregisterOnSharedPreferenceChangeListener(subtitlePreferenceListener)
        preferenceScope.cancel()
        audioRoutes.unregisterAudioDeviceCallback(routeCallback)
        boost.close()
        AudioBoostStatus.update(AudioBoostAvailability.OFF)
        speechCapture.dialogueFrameObserver = null
        if (android.os.Build.VERSION.SDK_INT >= 34) dialogueRecognition?.close()
        dialogueRecognition = null
        saveProgress(true)
        releasing = true
        sceneEndMessage?.cancel()
        activeScene = null
        if (activeService === this) activeService = null
        NativeCastActivity.closeOutput()
        activeStreamUrl = null
        activeRequest = null
        activeServerLabel = ""
        activeAvailableServers = emptyList()
        activeSubtitleTrack = null
        activeSubtitleTracks = emptyList()
        activeVideoReleaseInfo = null
        playbackReady = false; playbackFailure = null; hasSelectedAudio = false
        renderedStreamUrl = null
        handler.removeCallbacksAndMessages(null)
        displays.unregisterDisplayListener(displayListener)
        unregisterReceiver(screenReceiver)
        castingSuppressed = false
        presentationPlayerView?.player = null
        runCatching { presentation?.dismiss() }
        session?.release(); session = null
        player.release()
        subtitleFiles.forEach { it.delete() }; subtitleFiles.clear()
        relay?.close(); relay = null
        wifiLock?.takeIf { it.isHeld }?.release(); wifiLock = null
        relayWakeLock?.takeIf { it.isHeld }?.release(); relayWakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        promotedForeground = false
        super.onDestroy()
    }

    companion object {
        private var activeService: NativePlaybackService? = null

        internal val handlesCineJoyRecovery get() = activeService?.let {
            it.cineJoyRecovery.enabled && it.cineJoyRecovery.hasPlayed && !it.cineJoyRecovery.exhausted &&
                it.player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_LOCAL
        } == true
        internal val cineJoyRecoveryExhausted get() = activeService?.cineJoyRecovery?.let { it.enabled && it.exhausted } == true
        internal val cineJoyRecoveryMessage get() = activeService?.cineJoyRecovery?.message

        internal fun retryCineJoyPlayback(manual: Boolean = false): Boolean {
            check(Looper.myLooper() == Looper.getMainLooper())
            if (!handlesCineJoyRecovery) return false
            activeService?.cineJoyRecovery?.recover(manual)
            return true
        }

        internal fun saveAudioPreference(language: String?, label: String?) {
            check(Looper.myLooper() == Looper.getMainLooper())
            activeService?.saveAudioChoice(language, label)
        }

        internal fun selectAudio(group: androidx.media3.common.TrackGroup, index: Int) {
            check(Looper.myLooper() == Looper.getMainLooper())
            val service = activeService ?: return
            service.audioSelection.select(group, index)
        }

        internal fun selectEmbeddedSubtitle(group: androidx.media3.common.TrackGroup, index: Int) {
            check(Looper.myLooper() == Looper.getMainLooper())
            val service = activeService ?: return
            service.externalCaptionCues = emptyList()
            service.originalCaptionJson = null
            embeddedSubtitlesActive = true
            service.embeddedLanguageSample.clear()
            service.request = service.request?.copy(subtitlesVtt = "", preferEmbeddedSubtitles = false)
            activeRequest = service.request
            service.relay?.updateSubtitles("")
            service.player.trackSelectionParameters = service.player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group, index))
                .build()
        }

        internal val audioSelectionState get() = activeService?.audioSelection?.state

        internal val isPlaybackRequested get() = activeService?.player?.playWhenReady == true

        internal val decodedAudioEvidence get() = activeService?.speechCapture?.let {
            it.generation to it.decodedFrameCount
        }

        /** Main-thread diagnostic for device acceptance; never exposes media bytes. */
        internal fun playbackEvidence(): String {
            check(Looper.myLooper() == Looper.getMainLooper())
            val service = activeService ?: return "Service absent"
            return listOf("local" to service.localPlayer, "session" to service.player).joinToString("\n") { (name, player) ->
                "$name state=${player.playbackState},position=${player.currentPosition},buffer=${player.totalBufferedDuration},playing=${player.isPlaying},requested=${player.playWhenReady},error=${player.playerError?.stackTraceToString()}"
            } + "\nrecovery=${service.cineJoyRecovery.message},enabled=${service.cineJoyRecovery.enabled},hasPlayed=${service.cineJoyRecovery.hasPlayed}"
        }

        internal fun positionForParty(current: PlaybackSelection): Long? = activeService
            ?.takeIf { mobileSameContent(it.selection, current) }?.player?.currentPosition

        internal fun pauseFromBack() {
            check(Looper.myLooper() == Looper.getMainLooper())
            activeService?.player?.pause()
        }

        /** Same-process main-thread handoff must finish before SurfaceHolder.surfaceDestroyed returns. */
        internal fun attachSurface(owner: String, surface: Surface?, tv: Boolean) {
            check(Looper.myLooper() == Looper.getMainLooper())
            val service = activeService ?: return
            if (service.releasing) return
            if (tv) {
                if (surface == null && service.tvSurfaceOwner != owner) return
                val previous = service.tvSurface
                service.tvSurface = surface; service.tvSurfaceOwner = if (surface != null) owner else null
                if (surface != null && !castingSuppressed) {
                    service.presentationPlayerView?.player = null
                    runCatching { service.presentation?.dismiss() }
                    service.presentation = null; service.presentationPlayerView = null
                    service.localPlayer.setVideoSurface(surface)
                    service.localPlayer.setAudioAttributes(service.movieAudioAttributes, false)
                } else if (previous != null) {
                    service.localPlayer.clearVideoSurface(previous)
                    service.handler.post { service.updateDisplay() }
                }
            } else {
                if (surface == null && service.phoneSurfaceOwner != owner) return
                service.phoneSurface = surface; service.phoneSurfaceOwner = if (surface != null) owner else null
                if (service.presentation == null && service.tvSurface == null) service.localPlayer.setVideoSurface(surface)
            }
        }

        internal fun currentCaptionCues(): List<androidx.media3.common.text.Cue> {
            val service = activeService ?: return emptyList()
            if (embeddedSubtitlesActive || service.externalCaptionCues.isEmpty()) return service.localPlayer.currentCues.cues.map(::mobileCaptionCue)
            val requestedDelay = (service.application as AliflixApplication).playerSettingsStore.settings.value.subtitleDelaySeconds
            val seconds = service.player.currentPosition / 1000.0 - (requestedDelay - service.appliedCaptionDelaySeconds)
            return service.externalCaptionCues.asSequence().filter { seconds >= it.startSeconds && seconds < it.endSeconds }
                .map { androidx.media3.common.text.Cue.Builder().setText(mobileCaptionText(it.text)).build() }.toList()
        }

        /** The complete selected timed edition already held by the decoder. Seeking never truncates it. */
        internal fun episodeCaptionCues(): List<SubtitleCue> {
            val service = activeService ?: return emptyList()
            if (embeddedSubtitlesActive) return emptyList()
            return service.externalCaptionCues
        }

        /** Already selected/corrected captions, bounded to what has reached the playhead. */
        internal fun sceneCaptionEvidence(position: Double): List<SubtitleCue> {
            val service = activeService ?: return emptyList()
            if (embeddedSubtitlesActive) return emptyList()
            return service.externalCaptionCues.filter { it.startSeconds <= position && it.endSeconds >= position - 45 }.takeLast(12)
        }

        internal fun speechEvidence(): List<SpeechWindow> = activeService?.let { it.speechCapture.windows(it.playedUntil) }.orEmpty()
        internal fun softSpeechEvidence(): List<SpeechWindow> = activeService?.let { it.speechCapture.softSpeechWindows(it.playedUntil) }.orEmpty()
        internal fun selectedAudioFormat(): androidx.media3.common.Format? {
            val service = activeService ?: return null
            return service.localPlayer.currentTracks.groups
                .asSequence()
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { group -> (0 until group.length).asSequence().filter { group.isTrackSelected(it) }.map { group.getTrackFormat(it) } }
                .firstOrNull()
                ?: service.localPlayer.audioFormat
        }
        internal fun activeCompanionAudio(): NativePlaybackRequest? = activeService?.companionAudio
        internal fun mediaDurationSeconds(): Double = activeService?.localPlayer?.duration
            ?.takeIf { it > 0L && it != C.TIME_UNSET }
            ?.div(1000.0)
            ?: Double.NaN
        internal val sceneFrameReleaseNs: Long get() = activeService?.videoClock?.releaseTimeNs ?: 0L
        internal val canRecordProgress: Boolean get() = activeService?.let {
            it.pendingResumeMs == null && (renderedStreamUrl == activeStreamUrl ||
                it.player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE)
        } == true
        internal fun quickSpeechEvidence(): List<SpeechWindow> = activeService?.let { it.speechCapture.quickWindows(it.playedUntil) }.orEmpty()
        internal fun recentSpeechWindow(positionSeconds: Double): SpeechWindow? = activeService?.speechCapture?.recentWindow(positionSeconds)
        internal fun configureDialogueRecognition(identity: String?, captionLanguage: String, originalLanguage: String = "") {
            val service = activeService ?: return
            if (android.os.Build.VERSION.SDK_INT < 34) return
            val language = dialogueRecognitionLanguage(selectedAudioLanguage(), captionLanguage, originalLanguage)
            val enabledIdentity = identity?.takeIf { language != null && localSpeechPermissionGranted(service) }
            if (enabledIdentity == service.dialogueRecognitionIdentity) return
            service.speechCapture.dialogueFrameObserver = null
            service.dialogueRecognition?.close(); service.dialogueRecognition = null
            service.dialogueRecognitionIdentity = enabledIdentity
            if (enabledIdentity != null && android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(service)) {
                val recognition = RecentDialogueRecognition(service.applicationContext, requireNotNull(language))
                service.dialogueRecognition = recognition
                service.speechCapture.dialogueFrameObserver = recognition::offer
            }
        }
        internal fun playedDialoguePcm(position: Double, minFrames: Int = 400): PlayedDialoguePcm? =
            activeService?.speechCapture?.playedDialoguePcm(position, minFrames)
        /** Short scene clips are bounded by the actual playhead, independently of the longer sync window. */
        internal fun sceneDialoguePcm(position: Double): PlayedDialoguePcm? = activeService?.speechCapture
            ?.decodedDialoguePcm((position - 12).coerceAtLeast(0.0), position)
        internal fun pauseContinuousRecognition(paused: Boolean) {
            if (android.os.Build.VERSION.SDK_INT >= 34) activeService?.dialogueRecognition?.pauseForFiniteRecognition(paused)
        }
        internal fun recentDialogueWords(position: Double): List<HeardWord> {
            val service = activeService ?: return emptyList()
            if (android.os.Build.VERSION.SDK_INT < 34) return emptyList()
            return service.dialogueRecognition?.current(position, service.speechCapture.generation,
                service.speechCapture.continuityEpoch()).orEmpty()
        }
        internal fun dialogueWordHistory(position: Double): List<HeardWord> {
            val service = activeService ?: return emptyList()
            if (android.os.Build.VERSION.SDK_INT < 34) return emptyList()
            return service.dialogueRecognition?.observedHistory(position, service.speechCapture.generation).orEmpty()
        }
        internal fun speechDiagnostics(): String = activeService?.let { it.speechCapture.diagnostics() +
            if (android.os.Build.VERSION.SDK_INT >= 34) ";${it.dialogueRecognition?.diagnostics()}" else "" } ?: "service_absent"
        internal fun debugObserveSpeech(observer: ((Double, ShortArray) -> Unit)?) {
            if (com.aliflix.app.BuildConfig.DEBUG) activeService?.speechCapture?.debugFrameObserver = observer
        }
        internal fun embeddedReference(): EmbeddedSyncReference.Reference? = activeService?.embeddedSyncReference?.observed()
        internal fun originalSubtitles(): String? = activeService?.originalCaptionJson
        internal fun rememberOriginalSubtitles(json: String?) { activeService?.originalCaptionJson = json }
        internal val speechGeneration: Long get() = activeService?.speechCapture?.generation ?: -1L
        internal val speechContinuity: Long get() = activeService?.speechCapture?.continuityEpoch() ?: -1L
        internal val speechCaptureUnavailable: Boolean get() = activeService?.speechCapture?.unavailable == true

        internal fun selectedAudioFingerprint(): String {
            val service = activeService ?: return ""
            val selected = service.localPlayer.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
                (0 until group.length).filter { group.isTrackSelected(it) }.map { index ->
                    val f = group.getTrackFormat(index)
                    audioSyncFingerprint(f, service.localPlayer.currentMediaItem?.localConfiguration?.subtitleConfigurations?.isNotEmpty() == true)
                }
            }.joinToString(";")
            // HLS duration changes as its timeline loads; it is not an audio-track
            // identity. Exact source/rendition/content are already in the cache key.
            return selected.ifBlank { service.lastAudioFingerprint }
        }

        internal fun selectedVideoFrameRate(): Float = activeService?.let { service ->
            service.videoClock.frameRate.takeIf { it > 0 } ?: service.localPlayer.videoFormat?.frameRate
        } ?: -1f

        internal fun selectedAudioLanguage(): String = activeService?.let { service ->
            val metadata = service.localPlayer.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                .flatMap { group -> (0 until group.length).filter { group.isTrackSelected(it) }
                    .map { group.getTrackFormat(it).language.orEmpty() } }
                .firstOrNull { it.isNotBlank() && it != "und" }.orEmpty()
            // VOE often exposes an unlabeled single soundtrack. The resolved
            // episode edition is authoritative before a show's original language.
            resolvedDialogueLanguage(metadata, (service.companionAudio?.sourceAudioLanguage
                ?: service.request?.sourceAudioLanguage).orEmpty())
        }.orEmpty()

        internal fun refreshAutomaticSubtitlePreferences() { activeService?.applyAutomaticSubtitlePreferences() }

        internal fun updateSubtitles(vtt: String, language: String = "", label: String = "", automatic: Boolean = false) {
            val service = activeService ?: return
            if (automatic) {
                val preferences = service.subtitlePreferences
                val choices = service.getSharedPreferences("native-subtitle-choice", MODE_PRIVATE)
                val manual = scopedManualSubtitleChoice(choices.getString("manual-owner", null), choices.getString("manual-content", null),
                    if (choices.contains("enabled")) choices.getBoolean("enabled", false) else null, service.selection) != null
                if (!automaticSubtitleMayActivate(
                    preferences.getBoolean(com.aliflix.app.data.PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES, true),
                    manual, language, preferences.getString(com.aliflix.app.data.PlaybackProviderRepository.KEY_PREFERRED_SUBTITLE_LANGUAGE, "EN").orEmpty(),
                    embeddedSubtitlesActive)) return
            }
            if (!automatic) {
                embeddedSubtitlesActive = false
                service.request = service.request?.copy(preferEmbeddedSubtitles = false)
            }
            val current = service.request ?: return
            val updated = current.copy(
                subtitlesVtt = vtt,
                subtitleLanguage = language.ifBlank { current.subtitleLanguage },
                subtitleLabel = label.ifBlank { current.subtitleLabel }
            )
            service.request = updated
            activeRequest = updated
            service.externalCaptionCues = parseTimedTextSubtitleCues(vtt)
            service.appliedCaptionDelaySeconds =
                (service.application as AliflixApplication).playerSettingsStore.settings.value.subtitleDelaySeconds
            service.relay?.updateSubtitles(vtt)
            val lang = updated.subtitleLanguage.ifBlank { "en" }
            val configs = if (vtt.isBlank()) emptyList() else {
                // A new URI prevents a previously parsed track from retaining old text/timing.
                val file = java.io.File(service.cacheDir, "native-subtitles-${java.util.UUID.randomUUID()}.vtt").apply { writeText(vtt) }
                service.subtitleFiles.add(file)
                listOf(MediaItem.SubtitleConfiguration.Builder(android.net.Uri.fromFile(file))
                    .setId("aliflix-external").setMimeType("text/vtt").setLanguage(lang).setLabel(updated.subtitleLabel)
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build())
            }
            service.player.trackSelectionParameters = service.player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setPreferredTextLanguage(lang).setSelectUndeterminedTextLanguage(false)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            val item = service.originalItem?.buildUpon()?.setSubtitleConfigurations(configs)?.build() ?: return
            service.originalItem = item
            // The Activity renders local external cues against currentPosition. Keep
            // the updated item for Cast handoff, without interrupting native decoding.

        }

        internal fun activeSelection(): PlaybackSelection? =
            activeRequest?.selectionJson?.let { runCatching { nativeSelection(it) }.getOrNull() }

        internal fun canReuseSession(
            incoming: PlaybackSelection,
            incomingScene: SharedSceneRange? = null,
            explicitProvider: Boolean = false,
        ): Boolean {
            val service = activeService
            return shouldReusePlaybackSession(
                serviceActive = service != null,
                releasing = service?.releasing == true,
                hasStreamUrl = activeStreamUrl != null,
                hasRequest = activeRequest != null,
                activeSelection = activeSelection(),
                incomingSelection = incoming,
                hasActiveScene = activeScene != null,
                hasIncomingScene = incomingScene != null,
                explicitProvider = explicitProvider,
                hasPlayerError = service?.player?.playerError != null,
                playbackState = service?.player?.playbackState ?: Player.STATE_IDLE,
            )
        }

        internal var castRefreshProvider: (suspend (PlaybackSelection, Long) -> NativePlaybackRequest?)? = null
        internal var activeServerLabel: String = ""
        internal var activeAvailableServers: List<String> = emptyList()
        internal var activeSubtitleTrack: SubtitleTrack? = null
        internal var activeSubtitleTracks: List<SubtitleTrack> = emptyList()
        internal var activeVideoReleaseInfo: VideoReleaseInfo? = null

        internal var embeddedSubtitlesActive = false
            private set
        @Volatile
        internal var embeddedSubtitleRejectedRevision: Long = 0L
            private set
        private val FORCED_EMBEDDED_TEXT_PATTERN =
            Regex("(?i)\\b(forced|foreign[ ._-]*parts?|signs[ ._-]*only|songs[ ._-]*only)\\b")

        private fun isForcedEmbeddedTextFormat(format: androidx.media3.common.Format): Boolean =
            (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
                FORCED_EMBEDDED_TEXT_PATTERN.containsMatchIn(format.label.orEmpty()) ||
                FORCED_EMBEDDED_TEXT_PATTERN.containsMatchIn(format.id.orEmpty())
        internal var playbackReady = false
            private set
        internal var activeRequestId: String? = null
        internal var playbackFailure: androidx.media3.common.PlaybackException? = null
            private set
        internal var hasSelectedAudio = false
            private set
        internal var castingSuppressed: Boolean = false
            private set
        internal var renderedStreamUrl: String? = null
            private set
        internal var activeRequest: NativePlaybackRequest? = null
            private set
        internal var activeScene: SharedSceneRange? = null
            private set
        internal var activeStreamUrl: String? = null
            private set
        const val ACTION_STOP = "com.aliflix.app.STOP_NATIVE_PLAYBACK"

        const val ACTION_STOP_CAST = "com.aliflix.app.STOP_CAST"

        const val ACTION_SET_CAST_SUBTITLES = "com.aliflix.app.SET_CAST_SUBTITLES"

        private const val NOTIFICATION_ID = 4103
        private const val CHANNEL_ID = "aliflix_native_playback"
    }
}
