package com.aliflix.app.talk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.aliflix.app.AliflixApplication
import com.aliflix.app.BuildConfig
import com.aliflix.app.account.AccountLocalSnapshotStore
import com.aliflix.app.recommendation.AskTaste
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Silently warms the HTTP/2 Worker connection, short-lived ephemeral token, and Live WebSocket
 * for Discover Talk so opening Talk connects cleanly on first frame without mic/audio focus. */
internal object TalkVoicePrewarm {
    internal val sharedHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .callTimeout(32, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val isInstrumentation: Boolean by lazy {
        runCatching { Class.forName("androidx.test.platform.app.InstrumentationRegistry") }.isSuccess
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var warmJob: Job? = null
    @Volatile private var preparedDiscover: TalkPreparedSocket? = null
    @Volatile private var preparedKey: String? = null
    @Volatile private var lastWarmAt: Long = 0L

    @JvmStatic
    fun warmDiscover(context: Context) {
        if (isInstrumentation) return
        val appContext = context.applicationContext
        if (appContext !is AliflixApplication) return
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val now = SystemClock.elapsedRealtime()
        if (lastWarmAt > 0L && now - lastWarmAt < 15_000L && preparedDiscover != null) return
        if (warmJob?.isActive == true) return
        val hasFirebase = runCatching { FirebaseApp.getApps(appContext).isNotEmpty() }.getOrDefault(false)
        if (!hasFirebase) return

        lastWarmAt = now
        warmJob = scope.launch {
            runCatching {
                runCatching { TalkSpeechMonitor.loadModelBytes(appContext) }

                val prefs = appContext.getSharedPreferences("aliflix-talk", Context.MODE_PRIVATE)
                val voice = prefs.getString("voice", DEFAULT_TALK_VOICE)?.takeIf { it in VOICES } ?: DEFAULT_TALK_VOICE
                val owner = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull() ?: "guest"
                val expectedScope = if (owner == "guest") "guest" else "user:$owner"
                if (AccountLocalSnapshotStore(appContext).activeScope != expectedScope) return@launch
                val key = "$owner|$expectedScope|discover|$voice|en"
                if (preparedKey == key && preparedDiscover != null) return@launch

                val cachedToken = prefs.getString("token", null)
                val token = if (cachedToken != null &&
                    prefs.getString("endpoint", null) == BuildConfig.RECOMMENDATION_AI_BASE_URL &&
                    prefs.getString("owner", null) == owner &&
                    prefs.getLong("expires", 0L) > System.currentTimeMillis() + 60_000L
                ) {
                    cachedToken
                } else {
                    val user = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
                    val firebaseToken = user?.getIdToken(false)?.await()?.token
                    val idReq = Request.Builder()
                        .url(BuildConfig.RECOMMENDATION_AI_BASE_URL.trimEnd('/') + "/v1/party/identity")
                        .post(
                            JSONObject().apply { firebaseToken?.let { put("idToken", it) } }
                                .toString()
                                .toRequestBody("application/json".toMediaType()),
                        )
                        .build()
                    sharedHttp.newCall(idReq).execute().use { resp ->
                        if (!resp.isSuccessful) return@launch
                        val json = JSONObject(resp.body?.string().orEmpty())
                        val t = json.optString("token").takeIf { it.isNotBlank() } ?: return@launch
                        prefs.edit()
                            .putString("endpoint", BuildConfig.RECOMMENDATION_AI_BASE_URL)
                            .putString("owner", owner)
                            .putString("token", t)
                            .putLong("expires", json.optLong("expires"))
                            .apply()
                        t
                    }
                }

                val progress = appContext.playbackProgressStore.entries.value.values.maxByOrNull { it.updatedAtMillis }
                val agent = TalkAgentWorkspace(appContext).also { it.restore() }
                val library = appContext.libraryStore
                val imdbRegex = Regex("tt\\d{1,12}")
                val identities = (library.likes.value.map { it to "favorite" } +
                    library.myList.value.map { it to "saved" } +
                    library.recent.value.map { it to "watched" })
                    .distinctBy { it.first.key }
                    .filter { (item, _) -> item.id > 0 || item.imdbId?.matches(imdbRegex) == true }
                    .take(48)
                val rejected = AskTaste(appContext).rejected().take(16).mapNotNull { rk ->
                    val p = rk.split(':')
                    p.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { id -> JSONObject().put("id", id).put("type", p[0]) }
                }
                val recentSuggestions = if (prefs.getBoolean("keep-history", true)) {
                    runCatching {
                        if (System.currentTimeMillis() - prefs.getLong("suggestions-at", 0L) > 7 * 86_400_000L) emptyList()
                        else {
                            val arr = JSONArray(prefs.getString("suggestions", "[]"))
                            (0 until minOf(arr.length(), 24)).map { arr.getString(it) }
                        }
                    }.getOrDefault(emptyList())
                } else emptyList()
                val recentProgress = JSONArray(
                    appContext.playbackProgressStore.entries.value.values
                        .sortedByDescending { it.updatedAtMillis }
                        .filter { it.media.id > 0 || it.media.imdbId?.matches(imdbRegex) == true }
                        .take(8)
                        .map { p ->
                            talkLibraryIdentity(p.media, "watched").apply { remove("kind") }
                                .put("season", p.seasonNumber ?: 1)
                                .put("episode", p.episodeNumber ?: 1)
                                .put("position", p.positionSeconds)
                                .put("duration", p.durationSeconds)
                                .put("completed", talkPlaybackCompleted(p.positionSeconds, p.durationSeconds, p.completed))
                        },
                )
                val completedEpisodes = if (progress?.media?.type == com.aliflix.app.model.MediaType.TV) {
                    appContext.playbackProgressStore.entries.value.values
                        .filter { it.media.key == progress.media.key && talkPlaybackCompleted(it.positionSeconds, it.durationSeconds, it.completed) }
                        .map { (it.seasonNumber ?: 1) to (it.episodeNumber ?: 1) }
                } else emptyList()

                val customVocab = (library.likes.value.take(12).map { it.title } +
                    library.recent.value.take(10).map { it.title } +
                    library.myList.value.take(6).map { it.title })
                    .map { it.trim().take(120) }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(28)
                val convContext = JSONObject()
                    .put("companionVersion", 24)
                    .put("voiceModelConfig", true)
                    .put("textMode", false)
                    .put("clientDate", java.time.LocalDate.now().toString())
                    .put("locale", Locale.getDefault().toLanguageTag())
                    .put("agentPreferences", agent.preferences())
                    .put("voice", voice)
                    .put("stickyLanguage", true)
                    .put("responseLanguage", "en")
                    .put("season", progress?.seasonNumber ?: 1)
                    .put("episode", progress?.episodeNumber ?: 1)
                    .put("position", progress?.positionSeconds ?: 0)
                    .put("completed", progress?.let { talkPlaybackCompleted(it.positionSeconds, it.durationSeconds, it.completed) } == true)
                    .put("library", JSONArray(identities.map { (item, kind) -> talkLibraryIdentity(item, kind) }))
                    .put("rejected", JSONArray(rejected))
                    .apply {
                        if (customVocab.isNotEmpty()) put("customVocabulary", JSONArray(customVocab))
                        if (prefs.getBoolean("keep-history", true)) {
                            put("recentSuggestions", JSONArray(recentSuggestions))
                        }
                    }
                    .put(
                        "libraryCounts",
                        JSONObject()
                            .put("favorite", library.likes.value.size)
                            .put("saved", library.myList.value.size)
                            .put("watched", library.recent.value.size),
                    )
                    .put("recentProgress", recentProgress)
                    .put(
                        "viewedRanges",
                        JSONArray(compactTalkViewedRanges(completedEpisodes).map { (season, first, last) ->
                            JSONObject().put("season", season).put("first", first).put("last", last)
                        }),
                    )
                progress?.let { p ->
                    if (p.media.id > 0) convContext.put("id", p.media.id)
                    convContext.put("type", p.media.type.routeName)
                    p.media.imdbId?.takeIf { it.matches(imdbRegex) }?.let { convContext.put("imdbId", it) }
                }

                val currentScope = AccountLocalSnapshotStore(appContext).activeScope
                if (currentScope != expectedScope) return@launch

                val sessReq = Request.Builder()
                    .url(BuildConfig.RECOMMENDATION_AI_BASE_URL.trimEnd('/') + "/v1/talk/session")
                    .header("Authorization", "Bearer $token")
                    .post(JSONObject().put("context", convContext).toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val credential = sharedHttp.newCall(sessReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@launch
                    JSONObject(resp.body?.string().orEmpty())
                }
                if (!supportsTalkLiveModel(credential) || credential.optString("inputActivity") != "manual") {
                    return@launch
                }
                val wsRequest = Request.Builder()
                    .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained")
                    .header("Authorization", "Token " + credential.getString("token"))
                    .build()
                clearPrepared()
                val socket = TalkPreparedSocket(sharedHttp, wsRequest, credential, convContext, key, scope)
                preparedKey = key
                preparedDiscover = socket
                scope.launch {
                    delay(32_000L)
                    if (preparedDiscover === socket) {
                        clearPrepared()
                    }
                }
            }
        }
    }

    @Synchronized
    fun takePreparedDiscover(owner: String, scopeName: String, voice: String, responseLanguage: String = "en"): TalkPreparedSocket? {
        val expected = "$owner|$scopeName|discover|$voice|$responseLanguage"
        val sock = preparedDiscover ?: return null
        if (preparedKey != expected) {
            clearPrepared()
            return null
        }
        preparedDiscover = null
        preparedKey = null
        return sock
    }

    @Synchronized
    fun clearPrepared() {
        preparedDiscover?.close()
        preparedDiscover = null
        preparedKey = null
    }
}
