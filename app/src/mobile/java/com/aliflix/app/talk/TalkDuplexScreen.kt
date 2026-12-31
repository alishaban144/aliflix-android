package com.aliflix.app.talk

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aliflix.app.BuildConfig
import com.aliflix.app.player.NetworkPlaybackProfile
import com.aliflix.app.player.NetworkTier
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

internal class DuplexToolCoordinator {
    private data class ActiveCall(
        val callId: String,
        val name: String,
        val epoch: Long,
        val job: Job,
        val cancellableOnInterrupt: Boolean,
    )

    private val lock = Any()
    private val active = LinkedHashMap<String, ActiveCall>()
    private val cancelledIds = LinkedHashSet<String>()
    @Volatile var epoch: Long = 0L
        private set

    val activeCount: Int
        get() = synchronized(lock) { active.size }

    fun begin(callId: String, name: String, cancellableOnInterrupt: Boolean, job: Job): Long = synchronized(lock) {
        active[callId] = ActiveCall(callId, name, epoch, job, cancellableOnInterrupt)
        epoch
    }

    fun onInterrupted(): List<String> {
        val toCancel = mutableListOf<ActiveCall>()
        synchronized(lock) {
            epoch++
            val iterator = active.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.cancellableOnInterrupt) {
                    toCancel.add(entry)
                    cancelledIds.add(entry.callId)
                    iterator.remove()
                }
            }
            while (cancelledIds.size > 64) cancelledIds.remove(cancelledIds.first())
        }
        toCancel.forEach { it.job.cancel() }
        return toCancel.map { it.callId }
    }

    fun onToolCancelled(callIds: Collection<String>): List<String> {
        val toCancel = mutableListOf<ActiveCall>()
        synchronized(lock) {
            for (id in callIds) {
                if (id.isBlank()) continue
                cancelledIds.add(id)
                active.remove(id)?.let { toCancel.add(it) }
            }
            while (cancelledIds.size > 64) cancelledIds.remove(cancelledIds.first())
        }
        toCancel.forEach { it.job.cancel() }
        return toCancel.map { it.callId }
    }

    fun shouldDeliverResult(callId: String, callEpoch: Long): Boolean = synchronized(lock) {
        callEpoch == epoch && callId !in cancelledIds
    }

    fun finish(callId: String, job: Job): Int = synchronized(lock) {
        if (active[callId]?.job === job) active.remove(callId)
        active.size
    }

    fun cancelAll() {
        val jobs = synchronized(lock) {
            epoch++
            val copy = active.values.map { it.job }
            active.clear()
            cancelledIds.clear()
            copy
        }
        jobs.forEach { it.cancel() }
    }

    companion object {
        private val READ_ONLY_TOOLS = setOf(
            "recommendations",
            "web_research",
            "film_knowledge",
            "title_facts",
            "show_title_cards",
            "viewing_context",
            "aliflix_app",
            "scene_recall",
        )
        private val READ_ONLY_APP_ACTIONS = setOf(
            "scene_recall",
            "scene_story",
            "title_state",
            "library_state",
            "player_state",
        )

        fun isCancellableOnInterrupt(name: String, args: JSONObject): Boolean =
            name in READ_ONLY_TOOLS ||
                (name == "app_control" && args.optString("action") in READ_ONLY_APP_ACTIONS) ||
                (name == "player_control" && args.optString("action") == "player_state")
    }
}

internal class DuplexNavigationGuard {
    @Volatile var epoch: Long = 0L
        private set
    @Volatile var lastUserText: String = ""
        private set
    @Volatile var lastUserTextAt: Long = 0L
        private set
    @Volatile var lastUserTextEpoch: Long = -1L
        private set
    @Volatile var pending: Pair<Long, () -> Unit>? = null
    @Volatile var spokeAfterQueued: Boolean = false
    var navJob: Job? = null

    fun recordUserText(text: String, nowMs: Long) {
        if (text.isBlank()) return
        lastUserText = text
        lastUserTextAt = nowMs
        lastUserTextEpoch = epoch
    }

    fun freshUserText(nowMs: Long, maxAgeMs: Long = 30_000L): String =
        if (lastUserTextEpoch == epoch && nowMs - lastUserTextAt <= maxAgeMs) lastUserText else ""

    fun onInterrupted() {
        epoch++
        navJob?.cancel()
        navJob = null
        pending = null
        spokeAfterQueued = false
    }

    fun clear() {
        navJob?.cancel()
        navJob = null
        pending = null
        spokeAfterQueued = false
        lastUserText = ""
        lastUserTextAt = 0L
        lastUserTextEpoch = -1L
    }
}

internal data class DuplexFallbackCommand(
    val toolName: String,
    val args: JSONObject,
)

private fun resolveDuplexOrdinalCard(rawTarget: String, candidates: List<TalkTitleCard>): TalkTitleCard? {
    val clean = rawTarget.lowercase(Locale.ROOT)
        .replace(Regex("^(?:the\\s+)?"), "")
        .replace(Regex("\\s+(?:one|movie|film|show|series|title|card|pick|result)[?.!,]*$"), "")
        .trim()
    val index = when (clean) {
        "first", "1st", "number one", "number 1" -> 0
        "second", "2nd", "number two", "number 2" -> 1
        "third", "3rd", "number three", "number 3" -> 2
        "fourth", "4th", "number four", "number 4" -> 3
        "fifth", "5th", "number five", "number 5" -> 4
        else -> return null
    }
    return candidates.getOrNull(index)
}

private fun resolveDuplexScreenName(rawTarget: String): String? = when (
    rawTarget.lowercase(Locale.ROOT)
        .replace(Regex("^(?:my|the)\\s+"), "")
        .replace(Regex("\\s+(?:screen|page|tab|section|view)[?.!,]*$"), "")
        .trimEnd('.', '?', '!', ',', ' ')
        .trim()
) {
    "home" -> "home"
    "discover", "browse" -> "discover"
    "ask", "ask aliflix" -> "ask"
    "my list", "list", "watchlist" -> "my_list"
    "favorites", "favorite", "likes", "liked" -> "favorites"
    "history", "watch history", "recently watched" -> "history"
    "downloads", "download", "offline" -> "downloads"
    "settings", "preferences" -> "settings"
    "account", "profile" -> "account"
    "voices", "voice", "talk voices" -> "talk_voices"
    "privacy", "talk privacy" -> "talk_privacy"
    "recent chats", "chats" -> "recent_chats"
    "agent tasks", "tasks" -> "agent_tasks"
    else -> null
}

private fun isGenericDuplexTarget(raw: String): Boolean {
    val clean = raw.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
    if (clean.isEmpty()) return true
    if (clean in setOf(
            "it", "that", "this", "them", "they", "again", "playback", "something", "anything",
            "the movie", "the film", "the show", "the series", "the episode", "the video", "one", "a movie", "a show",
            "me", "up", "now", "here", "there", "more", "options", "picks", "recommendations", "titles",
            "for", "of", "to", "the", "a", "an", "in", "on", "at", "by", "with", "about", "from",
            "page", "pages", "detail", "details", "info", "title",
            "detail page", "details page", "title page", "info page", "movie page", "show page",
            "page for", "page of", "detail page for", "details page for", "title page for", "info page for",
            "movie page for", "show page for", "for you page",
        )
    ) return true
    return Regex("^(?:the\\s+)?(?:(?:detail|details|title|info|movie|show|series)\\s+)?pages?(?:\\s+(?:for|of))?$").matches(clean)
}

internal fun duplexFallbackIntent(
    userText: String,
    hasActivePlayer: Boolean,
    candidates: List<TalkTitleCard>,
): DuplexFallbackCommand? {
    val trimmed = userText.trim()
    if (trimmed.length < 3) return null
    val lower = trimmed.lowercase(Locale.ROOT)

    if (hasActivePlayer) {
        val negated = lower.contains("don't") || lower.contains("do not") || lower.contains("never ")
        if (!negated) {
            if (Regex("\\b(resume|unpause|continue watching|play again|start playing|keep playing|play the (movie|film|show|episode|video))\\b").containsMatchIn(lower)) {
                return DuplexFallbackCommand("player_control", JSONObject().put("action", "resume"))
            }
            if (!lower.contains("unpause") && Regex("\\b(pause|pause the (movie|film|show|episode|video)|pause playback)\\b").containsMatchIn(lower)) {
                return DuplexFallbackCommand("player_control", JSONObject().put("action", "pause"))
            }
            if (Regex("\\b(replay (that|the scene|last)|rewind)\\b").containsMatchIn(lower)) {
                return DuplexFallbackCommand("player_control", JSONObject().put("action", "replay_scene"))
            }
            val seekMatch = Regex("\\b(skip|jump|go|fast[\\s-]?forward|forward|back|rewind)\\s+(?:(forward|ahead|back|backward)\\s+)?(\\d{1,3})\\s*(seconds?|secs?|minutes?|mins?)\\b", RegexOption.IGNORE_CASE).find(lower)
            if (seekMatch != null) {
                val backward = seekMatch.groupValues[1].contains("back") || seekMatch.groupValues[1].contains("rewind") || seekMatch.groupValues[2].contains("back")
                val amount = seekMatch.groupValues[3].toDoubleOrNull() ?: 0.0
                val seconds = if (seekMatch.groupValues[4].startsWith("min")) amount * 60.0 else amount
                if (seconds > 0.0) {
                    return DuplexFallbackCommand("player_control", JSONObject().put("action", "seek").put("numberValue", if (backward) -seconds else seconds))
                }
            }
            val subMatch = Regex("\\b(?:turn on|switch|change|set)\\s+(?:the\\s+)?subtitles?\\s+(?:to\\s+)?(english|arabic|german|french|spanish|italian|portuguese|turkish|japanese|korean|off)\\b|\\b(?:turn on|enable|show)\\s+(english|arabic|german|french|spanish|italian|portuguese|turkish|japanese|korean)\\s+subtitles?\\b", RegexOption.IGNORE_CASE).find(lower)
            if (subMatch != null) {
                val lang = subMatch.groupValues[1].ifBlank { subMatch.groupValues[2] }.lowercase(Locale.ROOT)
                return DuplexFallbackCommand("player_control", JSONObject().put("action", "subtitle_language").put("stringValue", lang))
            }
            val audioMatch = Regex("\\b(?:switch|change|set)\\s+(?:the\\s+)?audio\\s+(?:to\\s+)?(english|arabic|german|french|spanish|italian|portuguese|turkish|japanese|korean)\\b", RegexOption.IGNORE_CASE).find(lower)
            if (audioMatch != null) {
                val lang = audioMatch.groupValues[1].lowercase(Locale.ROOT)
                return DuplexFallbackCommand("player_control", JSONObject().put("action", "audio_language").put("stringValue", lang))
            }
        }
    }

    val saveMatch = Regex(
        "^(?:please\\s+|can you\\s+|could you\\s+)?(?:save|add)\\s+(.+?)\\s+to\\s+(?:my\\s+)?(my list|list|watchlist|favorites?|liked)\\s*[?.!,]*$",
        RegexOption.IGNORE_CASE,
    ).find(trimmed)
    if (saveMatch != null) {
        val rawTarget = saveMatch.groupValues[1].trim().trimEnd('.', '?', '!', ',', ' ')
        val isFav = saveMatch.groupValues[2].lowercase(Locale.ROOT).startsWith("fav") || saveMatch.groupValues[2].lowercase(Locale.ROOT).startsWith("lik")
        val action = if (isFav) "favorite" else "save"
        if (rawTarget.length in 2..60 && !isGenericDuplexTarget(rawTarget)) {
            val matched = resolveDuplexOrdinalCard(rawTarget, candidates)
                ?: candidates.firstOrNull { it.title.equals(rawTarget, ignoreCase = true) }
                ?: TalkTitleMatcher.matchBestCard(rawTarget, candidates)
            if (matched != null) {
                return DuplexFallbackCommand(
                    "app_control",
                    JSONObject().put("action", action).put("title", matched.title).put("tmdbId", matched.id).put("kind", matched.type.routeName),
                )
            }
            return DuplexFallbackCommand("app_control", JSONObject().put("action", action).put("title", rawTarget))
        }
    }

    val directLibMatch = Regex(
        "^(?:please\\s+|can you\\s+|could you\\s+)?(save|favorite|bookmark|download)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    ).find(trimmed)
    if (directLibMatch != null) {
        val verb = directLibMatch.groupValues[1].lowercase(Locale.ROOT)
        val rawTarget = directLibMatch.groupValues[2].trim()
            .replace(Regex("(?:\\s+(?:movie|film|show|series|for me|please))+[?.!,]*$", RegexOption.IGNORE_CASE), "")
            .trimEnd('.', '?', '!', ',', ' ')
        val action = when (verb) {
            "favorite" -> "favorite"
            "download" -> "download"
            else -> "save"
        }
        if (rawTarget.length in 2..60 && !isGenericDuplexTarget(rawTarget) && resolveDuplexScreenName(rawTarget) == null) {
            val matched = resolveDuplexOrdinalCard(rawTarget, candidates)
                ?: candidates.firstOrNull { it.title.equals(rawTarget, ignoreCase = true) }
                ?: TalkTitleMatcher.matchBestCard(rawTarget, candidates)
            return if (matched != null) {
                DuplexFallbackCommand(
                    "app_control",
                    JSONObject().put("action", action).put("title", matched.title).put("tmdbId", matched.id).put("kind", matched.type.routeName),
                )
            } else {
                DuplexFallbackCommand("app_control", JSONObject().put("action", action).put("title", rawTarget))
            }
        }
    }

    val playTitleMatch = Regex(
        "^(?:please\\s+|can you\\s+|could you\\s+)?(?:play|start|watch)\\s+(.+)$",
        RegexOption.IGNORE_CASE,
    ).find(trimmed)
    if (playTitleMatch != null) {
        val rawTarget = playTitleMatch.groupValues[1]
            .trim()
            .replace(
                Regex("(?:\\s+(?:movie|film|show|series|for me|please|right now|now))+[?.!,]*$", RegexOption.IGNORE_CASE),
                "",
            )
            .trimEnd('.', '?', '!', ',', ' ')
        if (rawTarget.length in 2..60 && !isGenericDuplexTarget(rawTarget) && (!hasActivePlayer || candidates.any { it.title.equals(rawTarget, ignoreCase = true) })) {
            val matched = resolveDuplexOrdinalCard(playTitleMatch.groupValues[1].trim(), candidates)
                ?: candidates.firstOrNull { it.title.equals(rawTarget, ignoreCase = true) }
                ?: TalkTitleMatcher.matchBestCard(rawTarget, candidates)
            if (matched != null) {
                return DuplexFallbackCommand(
                    "app_control",
                    JSONObject()
                        .put("action", "play")
                        .put("title", matched.title)
                        .put("tmdbId", matched.id)
                        .put("kind", matched.type.routeName),
                )
            }
            if (!hasActivePlayer && resolveDuplexScreenName(rawTarget) == null && !Regex("(?i)\\b(something|anything|good|movie|show|thriller|horror|comedy|drama|sci[\\s-]?fi)\\b").containsMatchIn(rawTarget)) {
                return DuplexFallbackCommand("app_control", JSONObject().put("action", "play").put("title", rawTarget))
            }
        }
    }

    val openMatch = Regex(
        "^(?:please\\s+|can you\\s+|could you\\s+)?(?:open|go to|take me to|show me|pull up)\\s+(?:the\\s+)?(?:(?:detail|details|title|info|movie|show|series)\\s+)?(?:pages?\\s+for\\s+)?(.+)$",
        RegexOption.IGNORE_CASE,
    ).find(trimmed)
    if (openMatch != null) {
        val rawTarget = openMatch.groupValues[1]
            .trim()
            .replace(Regex("^(?:the\\s+)?(?:(?:detail|details|title|info)\\s+)?pages?\\s+(?:of|for)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(
                Regex("(?:['’]s)?(?:\\s+(?:detail\\s+page|details\\s+page|title\\s+page|page|details|movie|film|show|series|for me|please))+[?.!,]*$", RegexOption.IGNORE_CASE),
                "",
            )
            .trimEnd('.', '?', '!', ',', ' ')
            .removeSuffix("'s")
            .removeSuffix("’s")
            .trim()
        if (rawTarget.length in 2..60 && !isGenericDuplexTarget(rawTarget)) {
            val screen = resolveDuplexScreenName(rawTarget)
            if (screen != null) {
                return DuplexFallbackCommand(
                    "app_control",
                    JSONObject().put("action", "open_screen").put("screen", screen),
                )
            }
            val matched = resolveDuplexOrdinalCard(rawTarget, candidates)
                ?: candidates.firstOrNull { it.title.equals(rawTarget, ignoreCase = true) }
                ?: TalkTitleMatcher.matchBestCard(rawTarget, candidates)
            if (matched != null) {
                return DuplexFallbackCommand(
                    "app_control",
                    JSONObject()
                        .put("action", "open_title")
                        .put("title", matched.title)
                        .put("tmdbId", matched.id)
                        .put("kind", matched.type.routeName),
                )
            }
            val looksLikeDiscovery = Regex("(?i)\\b(something|anything|similar|like|best|top|dark|good|great|funny|scary|psychological|movies?|films?|shows?|series|thrillers?|comedies?|horrors?|sci[\\s-]?fi|anime|dramas?|one|two|three|four|five|six|seven|eight|nine|ten|\\d+)\\b").containsMatchIn(rawTarget)
            if (!isGenericDuplexTarget(rawTarget) && !looksLikeDiscovery && rawTarget.split(Regex("\\s+")).size <= 5) {
                return DuplexFallbackCommand(
                    "app_control",
                    JSONObject().put("action", "open_title").put("title", rawTarget),
                )
            }
        }
    }

    val blockedDiscovery = Regex("\\b(favorites?|my list|watchlist|watched|history|earlier|what did|who said|logogram|scene|pause|resume|open|tell me about|explain|plot|ending|who directed|who stars|runtime)\\b")
    if (!blockedDiscovery.containsMatchIn(lower)) {
        val explicitDiscovery =
            Regex("\\b(recommend|suggest|give me|find me|show me|display(?:\\s+again)?)\\b.*\\b(dark|psychological|movies?|films?|shows?|series|thrillers?|comedies?|horrors?|sci[\\s-]?fi|anime|dramas?|documentar(?:y|ies)|mystery|action|romance|something to watch|like\\s+\\w+|from\\s+this\\s+year|from\\s+(?:18|19|20)\\d{2})\\b")
                .containsMatchIn(lower) ||
                Regex("\\b(movies?|films?|shows?|series|something|picks?|titles?)\\s+(like|similar to|from|in|of|about|released\\s+in)\\b").containsMatchIn(lower) ||
                Regex("\\b(?:what should (?:i|we) watch|anything good to watch|surprise me)\\b").containsMatchIn(lower) ||
                Regex("^(?:(?:a\\s+few|some|any|one|two|three|four|five|six|seven|eight|nine|ten|good|great|best|top|dark|light|funny|scary|smart|weird|surreal|psychological|mind[\\s-]?bending|slow|fast|classic|new|recent|latest|this\\s+year(?:'s|’s)?|last\\s+year(?:'s|’s)?|(?:18|19|20)\\d{2}s?|korean|japanese|french|german|arabic|sci[\\s-]?fi|horror|mystery|crime|action|romance|drama|comedy|thriller|documentary|anime|\\d{1,2})\\s+){1,5}(?:movies?|films?|shows?|series|thrillers?|comedies?|horrors?|sci[\\s-]?fi|anime|dramas?|documentar(?:y|ies)|releases?)[?.!,]*$").containsMatchIn(lower)
        if (explicitDiscovery) {
            val mediaType = if (Regex("\\b(tv|show|shows|series|anime|sitcom|season|episode|kdrama)\\b").containsMatchIn(lower)) "tv" else "movie"
            return DuplexFallbackCommand(
                "recommendations",
                JSONObject()
                    .put("query", trimmed)
                    .put("mediaType", mediaType),
            )
        }
    }

    return null
}

private const val DUPLEX_ORIGIN = "https://aliflix-duplex.invalid"
private const val DUPLEX_PAGE = "$DUPLEX_ORIGIN/"

private enum class DuplexState { Ready, Connecting, Connected, Permission, Audio, Network, Reconnect, Service, Ended }

/** WebRTC owns full-duplex audio + tool events. Both surfaces keep their existing orb, cards, and controls. */
internal fun duplexOrbPhase(
    switchingToLive: Boolean,
    connected: Boolean,
    connecting: Boolean,
    autoStarted: Boolean,
    modelSpeaking: Boolean,
    muted: Boolean,
): String = when {
    switchingToLive || connecting -> "Connecting"
    !connected && !autoStarted -> "Connecting"
    !connected -> "Reconnect"
    modelSpeaking -> "Speaking"
    muted -> "Muted"
    else -> "Listening"
}

internal class DuplexAudio(
    val phase: String,
    val muted: Boolean,
    val ready: Boolean,
    val toggleMute: () -> Unit,
    val retry: () -> Unit,
    val switchToLive: () -> Unit,
    val level: () -> Float = { 0f },
    val prosody: () -> TalkVoiceProsody = { TalkVoiceProsody.SILENT },
    val userSpeaking: Boolean = false,
    val toolRunning: Boolean = false,
    val newChat: () -> Unit = {},
) {
    fun presentation(live: TalkVoiceState) = live.copy(
        phase = phase,
        muted = muted,
        microphoneReady = ready,
        userSpeaking = userSpeaking,
        sending = toolRunning,
        answerComplete = !toolRunning,
    )
}

@Composable
internal fun rememberDuplexAudio(
    answer: suspend (offer: String, previous: String?, rotate: Boolean) -> DuplexAnswerResult,
    session: TalkVoiceSession? = null,
    onLiveMode: () -> Unit,
): DuplexAudio {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val page = remember(context) { context.assets.open("talk-duplex.html").bufferedReader().use { it.readText() } }
    var status by remember { mutableStateOf(DuplexState.Ready) }
    var connection by remember { mutableStateOf<DuplexConnection?>(null) }
    var connectingJob by remember { mutableStateOf<Job?>(null) }
    var muted by remember { mutableStateOf(false) }
    var modelSpeaking by remember { mutableStateOf(false) }
    var userSpeaking by remember { mutableStateOf(false) }
    var activeTools by remember { mutableIntStateOf(0) }
    var switchingToLive by remember { mutableStateOf(false) }
    var duplexSessionId by remember { mutableStateOf<String?>(null) }
    var retryRotate by remember { mutableStateOf(false) }
    var seamlessReconnect by remember { mutableStateOf(false) }
    var started by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var autoStarted by remember { mutableStateOf(false) }
    var recoveryAttempts by remember { mutableStateOf(0) }
    val levelRef = remember { AtomicReference(0f) }
    val toolCoordinator = remember { DuplexToolCoordinator() }
    val selectedVoice by (session?.state?.collectAsState() ?: remember { mutableStateOf(TalkVoiceState()) })
    var connectedVoice by remember { mutableStateOf(selectedVoice.voice) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    fun end(next: DuplexState) {
        connectingJob?.cancel()
        connectingJob = null
        toolCoordinator.cancelAll()
        connection?.stop()
        connection = null
        modelSpeaking = false
        userSpeaking = false
        activeTools = 0
        levelRef.set(0f)
        status = next
    }

    fun start() {
        if (switchingToLive || connection != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val previousSession = duplexSessionId
        val rotate = retryRotate && !previousSession.isNullOrBlank()
        retryRotate = false
        seamlessReconnect = false
        modelSpeaking = false
        userSpeaking = false
        activeTools = 0
        connectedVoice = selectedVoice.voice
        status = DuplexState.Connecting
        val view = WebView(context)
        val active = DuplexConnection(view)
        connection = active
        val tier = NetworkPlaybackProfile.current(context).tier
        val bitrate = when (tier) {
            NetworkTier.SLOW -> 16_000
            NetworkTier.MODERATE -> 24_000
            NetworkTier.FAST -> 36_000
        }
        val ptime = if (tier == NetworkTier.SLOW) 40 else 20
        val graceMs = when (tier) {
            NetworkTier.SLOW -> 6_000
            NetworkTier.MODERATE -> 4_500
            NetworkTier.FAST -> 3_500
        }
        active.start(page, object : DuplexBridge(view) {
            override val mutedAtStart = muted
            override val targetBitrate = bitrate
            override val targetPtime = ptime
            override val disconnectGraceMs = graceMs

            override fun onOffer(sdp: String) {
                if (connection !== active || connectingJob != null || sdp.length !in 64..16_384) return
                connectingJob = scope.launch {
                    try {
                        val result = answer(sdp, previousSession, rotate)
                        duplexSessionId = result.session ?: duplexSessionId
                        if (connection === active) view.evaluateJavascript("accept(${JSONObject.quote(result.answer)})", null)
                    } catch (cancelled: CancellationException) {
                        if (connection === active) end(DuplexState.Service)
                        throw cancelled
                    } catch (error: Exception) {
                        if (BuildConfig.DEBUG) {
                            session?.debugDuplexEvents?.add("offer_err:${error.javaClass.simpleName}:${error.message?.take(140)}")
                        }
                        if (connection === active) {
                            duplexSessionId = null
                            end(DuplexState.Service)
                        }
                    }
                }
            }

            override fun onStatus(value: String) {
                if (connection !== active) return
                when (value) {
                    "connected" -> {
                        retryRotate = false
                        recoveryAttempts = 0
                        active.enforceAudioRoute()
                        mainHandler.postDelayed({ if (connection === active) active.enforceAudioRoute() }, 200L)
                        view.evaluateJavascript("mute($muted)", null)
                        status = DuplexState.Connected
                    }
                    "reconnect" -> {
                        seamlessReconnect = true
                        retryRotate = false
                        end(DuplexState.Reconnect)
                    }
                    "permission" -> end(DuplexState.Permission)
                    "audio" -> end(DuplexState.Audio)
                    "network" -> {
                        retryRotate = true
                        end(DuplexState.Network)
                    }
                    "ended" -> {
                        retryRotate = false
                        end(DuplexState.Ended)
                    }
                    "service" -> {
                        retryRotate = true
                        end(DuplexState.Service)
                    }
                }
            }

            override fun onAudioReady() {
                if (connection !== active) return
                active.enforceAudioRoute()
                mainHandler.postDelayed({ if (connection === active) active.enforceAudioRoute() }, 200L)
            }

            override fun onSpeaking(speaking: Boolean) {
                if (connection !== active) return
                modelSpeaking = speaking
                if (!speaking) levelRef.set(0f)
                session?.onDuplexSpeakingChanged(speaking)
            }

            override fun onTurnIdle() {
                if (connection !== active) return
                session?.onDuplexTurnIdle()
            }

            override fun onUserSpeaking(speaking: Boolean) {
                if (connection !== active) return
                userSpeaking = speaking
            }

            override fun onInterrupted() {
                if (connection !== active) return
                toolCoordinator.onInterrupted()
                activeTools = toolCoordinator.activeCount
                modelSpeaking = false
                levelRef.set(0f)
                session?.onDuplexInterrupted()
            }

            override fun onToolCancelled(ids: List<String>) {
                if (connection !== active) return
                toolCoordinator.onToolCancelled(ids)
                activeTools = toolCoordinator.activeCount
            }

            override fun onTranscript(id: String, source: String, delta: String, stopped: Boolean) {
                if (connection !== active) return
                session?.recordDuplexTranscript(id, source, delta, stopped)
            }

            override fun onFunctionCall(callId: String, name: String, argsJson: String) {
                if (connection !== active) return
                val hostSession = session ?: run {
                    val err = JSONObject().put("status", "unavailable").toString()
                    view.evaluateJavascript(
                        "sendFunctionResult(${JSONObject.quote(callId)}, ${JSONObject.quote(name)}, ${JSONObject.quote(err)}, true)",
                        null,
                    )
                    return
                }
                val args = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
                val cancellable = DuplexToolCoordinator.isCancellableOnInterrupt(name, args)
                var callEpoch = toolCoordinator.epoch
                val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        val (result, isError) = hostSession.executeDuplexTool(
                            callId = callId,
                            name = name,
                            args = args,
                            isStale = { connection !== active || !toolCoordinator.shouldDeliverResult(callId, callEpoch) },
                        )
                        if (connection === active && toolCoordinator.shouldDeliverResult(callId, callEpoch)) {
                            view.evaluateJavascript(
                                "sendFunctionResult(${JSONObject.quote(callId)}, ${JSONObject.quote(name)}, ${JSONObject.quote(result.toString())}, $isError)",
                                null,
                            )
                        } else if (BuildConfig.DEBUG && connection === active) {
                            hostSession.debugDuplexEvents.add("fn_drop:$name")
                            while (hostSession.debugDuplexEvents.size > 80) hostSession.debugDuplexEvents.pollFirst()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (connection === active && toolCoordinator.shouldDeliverResult(callId, callEpoch)) {
                            val err = JSONObject().put("status", "failed").put("error", error.javaClass.simpleName).toString()
                            view.evaluateJavascript(
                                "sendFunctionResult(${JSONObject.quote(callId)}, ${JSONObject.quote(name)}, ${JSONObject.quote(err)}, true)",
                                null,
                            )
                        }
                    } finally {
                        val remaining = toolCoordinator.finish(callId, coroutineContext[Job]!!)
                        if (connection === active) activeTools = remaining
                    }
                }
                callEpoch = toolCoordinator.begin(callId, name, cancellable, job)
                activeTools = toolCoordinator.activeCount
                job.start()
            }

            override fun onDiagnostic(message: String) {
                if (BuildConfig.DEBUG && session != null) {
                    session.debugDuplexEvents.add("diag:${message.take(160)}")
                    while (session.debugDuplexEvents.size > 80) session.debugDuplexEvents.pollFirst()
                }
            }

            override fun onLevel(value: Float) {
                if (connection !== active) return
                levelRef.set(if (value.isFinite()) value.coerceIn(0f, 1f) else 0f)
            }
        }, onFocusLoss = {
            if (connection === active) end(DuplexState.Ended)
        })
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else status = DuplexState.Permission
    }

    fun startWithPermission() {
        if (switchingToLive) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun switchToLive() {
        if (switchingToLive) return
        switchingToLive = true
        end(DuplexState.Ready)
        scope.launch {
            delay(160)
            TalkAudioLease.awaitOwnRelease(context, timeoutMs = 1_800L)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) onLiveMode() else switchingToLive = false
        }
    }

    LaunchedEffect(started) {
        if (started && !autoStarted) {
            autoStarted = true
            TalkAudioLease.awaitOwnRelease(context)
            startWithPermission()
        }
    }

    // Reconnect seamlessly if the user switches voice while in Duplex mode.
    LaunchedEffect(selectedVoice.voice, status, started) {
        if (started && session != null && !switchingToLive && autoStarted &&
            selectedVoice.voice != connectedVoice && status in setOf(DuplexState.Connected, DuplexState.Connecting)) {
            delay(180)
            if (selectedVoice.voice != connectedVoice && !switchingToLive) {
                duplexSessionId = null
                retryRotate = false
                end(DuplexState.Reconnect)
                TalkAudioLease.awaitOwnRelease(context)
                startWithPermission()
            }
        }
    }

    DisposableEffect(lifecycle) {
        val auth = FirebaseAuth.getInstance()
        var owner = auth.currentUser?.uid
        val ownerObserver = FirebaseAuth.AuthStateListener {
            val next = it.currentUser?.uid
            if (owner != next) { owner = next; end(DuplexState.Ready) }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> started = true
                Lifecycle.Event.ON_STOP -> {
                    started = false
                    switchingToLive = false
                    retryRotate = false
                    seamlessReconnect = false
                    end(DuplexState.Ready)
                }
                else -> Unit
            }
        }
        auth.addAuthStateListener(ownerObserver)
        lifecycle.addObserver(observer)
        onDispose {
            auth.removeAuthStateListener(ownerObserver)
            lifecycle.removeObserver(observer)
            end(DuplexState.Ready)
        }
    }

    LaunchedEffect(status) {
        when (status) {
            DuplexState.Connecting -> {
                val timeoutMs = if (NetworkPlaybackProfile.current(context).tier == NetworkTier.SLOW) 32_000L else 25_000L
                delay(timeoutMs)
                retryRotate = true
                end(DuplexState.Network)
            }
            DuplexState.Connected -> { delay(20 * 60_000L); end(DuplexState.Ended) }
            else -> Unit
        }
    }

    LaunchedEffect(status, started) {
        if (started && !switchingToLive) {
            if (status == DuplexState.Reconnect && seamlessReconnect) {
                delay(220L)
                TalkAudioLease.awaitOwnRelease(context)
                startWithPermission()
            } else if (retryRotate && recoveryAttempts < 2 &&
                (status == DuplexState.Network || status == DuplexState.Service)) {
                recoveryAttempts++
                delay(300L * recoveryAttempts)
                TalkAudioLease.awaitOwnRelease(context)
                startWithPermission()
            }
        }
    }

    connection?.let { active ->
        androidx.compose.runtime.key(active) {
            // The player root supplies exact full-screen constraints. Keep the
            // transport view out of the picture and outside the touch targets.
            AndroidView(factory = { active.view }, modifier = Modifier.requiredSize(1.dp).alpha(0f))
        }
    }
    val ready = status == DuplexState.Connected
    val phase = when {
        ready && activeTools > 0 && !modelSpeaking -> "Thinking"
        else -> duplexOrbPhase(
            switchingToLive = switchingToLive,
            connected = ready,
            connecting = status == DuplexState.Connecting || status == DuplexState.Reconnect || (status == DuplexState.Ready && !autoStarted),
            autoStarted = autoStarted,
            modelSpeaking = modelSpeaking,
            muted = muted,
        )
    }
    val level: () -> Float = { if (ready) levelRef.get() else 0f }
    val prosody: () -> TalkVoiceProsody = {
        val rms = if (ready && modelSpeaking) levelRef.get() else 0f
        if (rms > 0.01f) TalkVoiceProsody(rms = rms, accent = (rms * 0.7f).coerceIn(0f, 1f)) else TalkVoiceProsody.SILENT
    }
    return DuplexAudio(
        phase = phase,
        muted = muted,
        ready = ready,
        toggleMute = {
            muted = !muted
            connection?.view?.evaluateJavascript("mute($muted)", null)
        },
        retry = {
            recoveryAttempts = 0
            startWithPermission()
        },
        switchToLive = ::switchToLive,
        level = level,
        prosody = prosody,
        userSpeaking = ready && userSpeaking,
        toolRunning = ready && activeTools > 0,
        newChat = {
            session?.clearDuplexChat()
            duplexSessionId = null
            retryRotate = false
            seamlessReconnect = true
            end(DuplexState.Reconnect)
        },
    )
}

private abstract class DuplexBridge(private val view: WebView) {
    abstract val mutedAtStart: Boolean
    abstract val targetBitrate: Int
    abstract val targetPtime: Int
    abstract val disconnectGraceMs: Int
    @JavascriptInterface fun initiallyMuted() = mutedAtStart
    @JavascriptInterface fun targetBitrate(): Int = targetBitrate
    @JavascriptInterface fun targetPtime(): Int = targetPtime
    @JavascriptInterface fun disconnectGraceMs(): Int = disconnectGraceMs
    abstract fun onOffer(sdp: String)
    abstract fun onStatus(value: String)
    abstract fun onAudioReady()
    abstract fun onSpeaking(speaking: Boolean)
    abstract fun onTurnIdle()
    abstract fun onUserSpeaking(speaking: Boolean)
    abstract fun onInterrupted()
    abstract fun onToolCancelled(ids: List<String>)
    abstract fun onTranscript(id: String, source: String, delta: String, stopped: Boolean)
    abstract fun onFunctionCall(callId: String, name: String, argsJson: String)
    abstract fun onDiagnostic(message: String)
    abstract fun onLevel(value: Float)

    @JavascriptInterface fun offer(value: String) { view.post { onOffer(value) } }
    @JavascriptInterface fun status(value: String) { view.post { onStatus(value) } }
    @JavascriptInterface fun audioReady() { view.post { onAudioReady() } }
    @JavascriptInterface fun speaking(speaking: Boolean) { view.post { onSpeaking(speaking) } }
    @JavascriptInterface fun turnIdle() { view.post { onTurnIdle() } }
    @JavascriptInterface fun userSpeaking(speaking: Boolean) { view.post { onUserSpeaking(speaking) } }
    @JavascriptInterface fun interrupted() { view.post { onInterrupted() } }
    @JavascriptInterface fun toolCancelled(idsJson: String) {
        val ids = runCatching {
            val arr = JSONArray(idsJson)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
        if (ids.isNotEmpty()) view.post { onToolCancelled(ids) }
    }
    @JavascriptInterface fun transcript(id: String, source: String, delta: String, stopped: Boolean) {
        view.post { onTranscript(id, source, delta, stopped) }
    }
    @JavascriptInterface fun functionCall(callId: String, name: String, argsJson: String) {
        view.post { onFunctionCall(callId, name, argsJson) }
    }
    @JavascriptInterface fun diagnostic(message: String) { view.post { onDiagnostic(message) } }
    @JavascriptInterface fun level(value: Float) { onLevel(value) }
}

private class DuplexConnection(val view: WebView) {
    private var stopped = false
    private var audioLease: TalkAudioLease? = null

    fun enforceAudioRoute() {
        if (stopped) return
        audioLease?.reassertRoute()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(page: String, bridge: DuplexBridge, onFocusLoss: () -> Unit) {
        val lease = TalkAudioLease(
            context = view.context,
            onFocus = { owner, change ->
                if (!stopped && audioLease === owner &&
                    (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)) {
                    onFocusLoss()
                }
            },
            onRoute = { _, _ -> },
            onUnavailable = { owner ->
                if (!stopped && audioLease === owner) onFocusLoss()
            },
            communication = true,
        )
        if (lease.reserve()) {
            audioLease = lease
            runCatching { lease.activate() }.onFailure {
                lease.close()
                audioLease = null
            }
        } else {
            lease.close()
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        view.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isFocusable = false
        view.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.isForMainFrame && request.url.toString() == DUPLEX_PAGE) {
                    return WebResourceResponse("text/html", "utf-8", page.byteInputStream())
                }
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), null)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (!stopped) {
                    view.post { onFocusLoss() }
                }
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!stopped && request.origin.toString().trimEnd('/') == DUPLEX_ORIGIN &&
                    request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) &&
                    ContextCompat.checkSelfPermission(view.context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) request.grant(request.resources) else request.deny()
            }
        }
        view.addJavascriptInterface(bridge, "AliflixDuplex")
        view.loadUrl(DUPLEX_PAGE)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val lease = audioLease
        audioLease = null
        lease?.close()
        TalkAudioLease.markExternalRelease()
        // Let the page finish its DataChannel close after turning off the mic.
        Handler(Looper.getMainLooper()).postDelayed({
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("AliflixDuplex")
            view.onPause()
            view.destroy()
        }, 220)
        view.evaluateJavascript("stop()", null)
    }
}
