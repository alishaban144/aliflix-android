@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import com.aliflix.app.player.resolveStreamSpec

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.*
import androidx.media3.exoplayer.scheduler.Requirements
import com.aliflix.app.player.*
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.data.playbackProgressKey
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

internal data class SavedDownload(
    val download: Download,
    val playback: NativePlaybackRequest,
    val quality: String,
    val estimate: Long,
    val downloadedBytes: Long = download.bytesDownloaded,
    val percent: Float = download.percentDownloaded,
    val releaseInfo: VideoReleaseInfo? = VideoReleaseInfo.fromJson(playback.releaseInfoJson)
        ?: playback.detectedReleaseName.takeIf { VideoReleaseParser.looksInformativeReleaseName(it) }?.let {
            VideoReleaseParser.parseReleaseString(
                raw = it,
                fallbackTitle = playback.title,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "provider-title",
            )
        },
    val server: String = "",
) {
    val id get() = download.request.id
    val selection get() = nativeSelection(playback.selectionJson)
}

internal class OfflineDownloads private constructor(val context: Context) {
    val preferences = context.getSharedPreferences("offline-downloads", Context.MODE_PRIVATE)
    val directory = File(context.noBackupFilesDir, "downloads").apply { mkdirs() }
    private val database = StandaloneDatabaseProvider(context)
    val cache = SimpleCache(directory, NoOpCacheEvictor(), database)
    private val executor = Executors.newFixedThreadPool(3)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    val entries = MutableStateFlow<List<SavedDownload>>(emptyList())
    val loaded = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    private val lock = Any()
    private var pendingBytes = 0L
    private val refreshLock = kotlinx.coroutines.sync.Mutex()
    private val enqueueLock = kotlinx.coroutines.sync.Mutex()
    private var progressTicker: Job? = null
    internal val isProgressTickerActive: Boolean get() = progressTicker?.isActive == true
    private val index = DefaultDownloadIndex(database)
    val manager: DownloadManager = DownloadManager(context, index, DownloaderFactory { request ->
        val native = NativePlaybackRequest.fromJson(JSONObject(String(request.data, Charsets.UTF_8)).getString("playback"))
        DefaultDownloaderFactory(cacheFactory(native), executor).createDownloader(request)
    })
    val limitBytes get() = preferences.getInt("limitGb", 50).coerceIn(1, 200) * DOWNLOAD_GB
    val preferredTier get() = readDownloadQualityTier(preferences)

    init {
        NetworkPlaybackProfile.ensureInitialized(context)
        manager.maxParallelDownloads = 2
        manager.minRetryCount = 12
        manager.requirements = Requirements(Requirements.NETWORK)
        manager.addListener(object : DownloadManager.Listener {
            override fun onInitialized(downloadManager: DownloadManager) {
                refresh()
                updateProgressTicker()
            }
            override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) {
                if (finalException != null) {
                    val quota = generateSequence(finalException as Throwable?) { it.cause }.any { it is DownloadStorageException }
                    val expired = !quota && isExpiredDownloadException(finalException)
                    val reason = when {
                        quota -> "Free space or increase the download limit in Settings."
                        expired -> "Stream link expired. Tap retry to refresh."
                        else -> "Download interrupted. Retry when connected."
                    }
                    preferences.edit().apply {
                        putString("error:${download.request.id}", reason)
                        if (expired) putBoolean("expired:${download.request.id}", true)
                    }.apply()
                    message.value = reason
                }
                refresh()
                updateProgressTicker()
            }
            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                preferences.edit()
                    .remove("error:${download.request.id}")
                    .remove("expired:${download.request.id}")
                    .remove("release:${download.request.id}")
                    .apply()
                refresh()
                updateProgressTicker()
            }
            override fun onDownloadsPausedChanged(downloadManager: DownloadManager, downloadsPaused: Boolean) {
                updateProgressTicker()
            }
            override fun onIdle(downloadManager: DownloadManager) {
                updateProgressTicker()
            }
        })
    }

    private fun updateProgressTicker() {
        scope.launch(Dispatchers.Main.immediate) {
            val active = shouldRunDownloadProgressTicker(
                manager.downloadsPaused,
                manager.currentDownloads.map { it.state },
            )
            if (!active) {
                progressTicker?.cancel()
                progressTicker = null
                return@launch
            }
            if (progressTicker?.isActive == true) return@launch
            progressTicker = scope.launch {
                try {
                    while (isActive) {
                        val stillActive = withContext(Dispatchers.Main.immediate) {
                            val current = manager.currentDownloads
                            val live = current.associateBy { it.request.id }
                            var changed = false
                            val updated = entries.value.map { saved ->
                                val match = live[saved.id]
                                if (match != null && (match.bytesDownloaded != saved.downloadedBytes ||
                                    match.percentDownloaded != saved.percent ||
                                    match.state != saved.download.state)) {
                                    changed = true
                                    saved.copy(download = match, downloadedBytes = match.bytesDownloaded, percent = match.percentDownloaded)
                                } else saved
                            }
                            if (changed) entries.value = updated
                            shouldRunDownloadProgressTicker(manager.downloadsPaused, current.map { it.state })
                        }
                        if (!stillActive) break
                        delay(250)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (progressTicker === coroutineContext[Job]) progressTicker = null
                    }
                }
            }
        }
    }

    private fun refresh() { scope.launch { refreshLock.withLock {
        val values = runCatching { index.getDownloads().use { cursor -> buildList {
            while (cursor.moveToNext()) {
                val d = cursor.download
                runCatching {
                    val json = JSONObject(String(d.request.data, Charsets.UTF_8))
                    val playback = NativePlaybackRequest.fromJson(json.getString("playback"))
                    val cachedRelease = VideoReleaseInfo.fromJson(preferences.getString("release:${d.request.id}", null))
                    val baseSaved = SavedDownload(
                        download = d,
                        playback = playback,
                        quality = json.optString("quality"),
                        estimate = json.optLong("estimate"),
                        server = json.optString("server"),
                    )
                    val mergedRelease = VideoReleaseParser.mergeReleaseInfo(baseSaved.releaseInfo, cachedRelease)
                    if (mergedRelease != baseSaved.releaseInfo) baseSaved.copy(releaseInfo = mergedRelease) else baseSaved
                }.getOrNull()?.let(::add)
            }
        } } }.getOrDefault(emptyList())
        withContext(Dispatchers.Main.immediate) {
            val live = manager.currentDownloads.associateBy { it.request.id }
            entries.value = values.map { saved -> live[saved.id]?.let {
                saved.copy(download = it, downloadedBytes = it.bytesDownloaded, percent = it.percentDownloaded)
            } ?: saved }.sortedByDescending { it.download.startTimeMs }
            loaded.value = true
        }
        enrichOfflineReleases(values)
    } } }

    private fun enrichOfflineReleases(values: List<SavedDownload>) {
        val candidates = values.filter { saved ->
            saved.download.state == Download.STATE_COMPLETED &&
                (saved.releaseInfo == null || saved.releaseInfo.confidence == ReleaseConfidence.STREAM_DETECTED) &&
                preferences.getString("release:${saved.id}", null) == null
        }
        if (candidates.isEmpty()) return
        scope.launch {
            var anyUpdated = false
            for (saved in candidates) {
                val probed = runCatching {
                    VideoReleaseInspector.inspectOfflineDownload(saved, offlinePlaybackFactory(saved.playback))
                }.getOrNull() ?: continue
                preferences.edit().putString("release:${saved.id}", probed.toJson()).apply()
                anyUpdated = true
            }
            if (anyUpdated) {
                withContext(Dispatchers.Main.immediate) {
                    entries.value = entries.value.map { item ->
                        val cached = VideoReleaseInfo.fromJson(preferences.getString("release:${item.id}", null))
                        val merged = VideoReleaseParser.mergeReleaseInfo(item.releaseInfo, cached)
                        if (merged != null && merged != item.releaseInfo) item.copy(releaseInfo = merged) else item
                    }
                }
            }
        }
    }

    fun completed(selection: PlaybackSelection): SavedDownload? = entries.value.firstOrNull {
        it.id == playbackProgressKey(selection) && it.download.state == Download.STATE_COMPLETED
    }

    fun offlineFactory(): CacheDataSource.Factory = CacheDataSource.Factory().setCache(cache)
        .setUpstreamDataSourceFactory(null).setCacheWriteDataSinkFactory(null)

    fun offlinePlaybackFactory(request: NativePlaybackRequest): DataSource.Factory {
        val base = offlineFactory()
        val referer = request.referer.trim()
        val compat = DataSource.Factory {
            val hlsCompat = HlsPlaylistCompatDataSource(base.createDataSource())
            if (needsPunkflixSubtitleSanitizer(request.url, referer)) {
                PunkflixPlaylistSanitizerDataSource(hlsCompat)
            } else hlsCompat
        }
        if (referer != CineJoyNativeCatalog.REFERER) return compat
        val fragments = DataSource.Factory {
            CineJoyFragmentDataSource(compat.createDataSource(), request.url)
        }
        return DataSource.Factory {
            CineJoyAudioPlaylistDataSource(fragments.createDataSource(), request.url, fragments)
        }
    }

    private fun cacheFactory(request: NativePlaybackRequest): CacheDataSource.Factory = CacheDataSource.Factory().setCache(cache)
        .setUpstreamDataSourceFactory(downloadHttpFactory(request)).setCacheWriteDataSinkFactory {
            val delegate = CacheDataSink(cache, 1_048_576)
            object : DataSink {
                private var outstanding = 0L
                override fun open(dataSpec: DataSpec) = delegate.open(dataSpec)
                override fun write(buffer: ByteArray, offset: Int, length: Int) = synchronized(lock) {
                    if (!downloadFits(cache.cacheSpace, pendingBytes, length.toLong(), limitBytes, directory.usableSpace)) {
                        handler.post { manager.setStopReason(null, 2) }
                        message.value = "Free space or increase the download limit in Settings."
                        throw DownloadStorageException()
                    }
                    val before = cache.cacheSpace
                    pendingBytes += length
                    outstanding += length
                    try { delegate.write(buffer, offset, length) }
                    finally {
                        val committed = (cache.cacheSpace - before).coerceAtLeast(0)
                        pendingBytes = (pendingBytes - committed).coerceAtLeast(0)
                        outstanding = (outstanding - committed).coerceAtLeast(0)
                    }
                }
                override fun close() = synchronized(lock) {
                    try { delegate.close() } finally {
                        pendingBytes = (pendingBytes - outstanding).coerceAtLeast(0)
                        outstanding = 0
                    }
                }
            }
        }

    suspend fun enqueue(requests: List<DownloadRequest>) = enqueueLock.withLock {
        check(requests.isNotEmpty())
        val ids = requests.map { it.id }.toSet()
        for (request in requests) {
            val existing = withContext(Dispatchers.IO) { index.getDownload(request.id) }
            check(existing?.state != Download.STATE_COMPLETED) { "Already downloaded. Delete the saved video to change quality." }
            if (existing != null && (existing.request.uri != request.uri || existing.request.streamKeys != request.streamKeys)) {
                manager.removeDownload(request.id)
                withTimeout(15_000) {
                    while (withContext(Dispatchers.IO) { index.getDownload(request.id) } != null) delay(100)
                }
            }
        }
        val reserved = entries.value.filter { it.id !in ids &&
            it.download.state in setOf(Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_RESTARTING) }
            .sumOf { (it.download.contentLength - it.downloadedBytes).coerceAtLeast(0) }
        val incoming = requests.sumOf { request ->
            val metadata = JSONObject(String(request.data, Charsets.UTF_8))
            if (metadata.optBoolean("sizeEstimated", true)) 0 else metadata.optLong("estimate").coerceAtLeast(0)
        }
        val fits = withContext(Dispatchers.IO) { downloadFits(cache.cacheSpace, reserved, incoming, limitBytes, directory.usableSpace) }
        check(fits) { "Free space or increase the download limit in Settings." }
        requests.forEach {
            preferences.edit().remove("error:${it.id}").remove("expired:${it.id}").apply()
            // Large caption payloads stay in-process instead of crossing Binder's 1 MB limit.
            manager.addDownload(it, 0)
        }
        DownloadService.sendResumeDownloads(context, OfflineDownloadService::class.java, true)
    }

    fun needsUrlRefreshToResume(item: SavedDownload, nowMs: Long = System.currentTimeMillis()): Boolean =
        isDownloadUrlLikelyExpired(
            url = item.playback.url,
            startTimeMs = item.download.startTimeMs,
            flaggedExpired = preferences.getBoolean("expired:${item.id}", false),
            nowMs = nowMs,
        )

    fun pause(id: String) {
        manager.setStopReason(id, 1)
    }
    fun resume(item: SavedDownload) {
        preferences.edit().remove("error:${item.id}").remove("expired:${item.id}").apply()
        manager.setStopReason(item.id, 0)
        DownloadService.sendResumeDownloads(context, OfflineDownloadService::class.java, true)
    }
    fun remove(id: String) = DownloadService.sendRemoveDownload(context, OfflineDownloadService::class.java, id, false)

    companion object {
        @Volatile private var instance: OfflineDownloads? = null
        fun peek(): OfflineDownloads? = instance
        fun hasPotentialDownloadsOnDisk(context: Context): Boolean {
            val dir = File(context.applicationContext.noBackupFilesDir, "downloads")
            return dir.isDirectory && !dir.list().isNullOrEmpty()
        }
        fun get(context: Context): OfflineDownloads = instance ?: synchronized(this) {
            instance ?: OfflineDownloads(context.applicationContext).also { instance = it }
        }
    }
}

internal class DownloadStorageException : IOException("Download storage limit reached")

internal fun shouldRunDownloadProgressTicker(downloadsPaused: Boolean, states: Collection<Int>): Boolean =
    !downloadsPaused && states.any { it == Download.STATE_DOWNLOADING || it == Download.STATE_RESTARTING }

internal fun isExpiredDownloadException(error: Throwable?): Boolean =
    generateSequence(error) { it.cause }.take(8).any { cause ->
        cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode in setOf(401, 403, 410)
    }

internal fun isDownloadUrlLikelyExpired(
    url: String,
    startTimeMs: Long,
    flaggedExpired: Boolean,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    if (flaggedExpired) return true
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
    if (host.isBlank() || host == "localhost" || host == "127.0.0.1" || host == "::1") return false
    val tokenExpiry = PlaybackRouteStore.extractTokenExpiryMillis(url)
    if (tokenExpiry != null && nowMs >= tokenExpiry - PlaybackRouteStore.TOKEN_EXPIRY_SAFETY_MARGIN_MS) {
        return true
    }
    return startTimeMs > 0L && nowMs - startTimeMs > PlaybackRouteStore.DIRECT_STREAM_MAX_AGE_MS
}

internal fun downloadHttpFactory(request: NativePlaybackRequest): DataSource.Factory {
    val config = NetworkPlaybackProfile.current()
    val referer = request.referer.trim()
    val okClient = SharedCatalogueHttp.streamingClientWithTimeouts(
        connectTimeoutMs = config.httpConnectTimeoutMs.coerceAtLeast(10_000),
        readTimeoutMs = config.httpReadTimeoutMs.coerceAtLeast(15_000),
    )
    val http = OkHttpDataSource.Factory(okClient)
        .setUserAgent(request.userAgent.ifBlank { DIRECT_BROWSER_UA })
        .setTransferListener(NetworkPlaybackProfile.transferListener())
    val adaptiveHttp = AdaptiveHeaderHttpDataSource.Factory(http) { referer }
    val scoped = ResolvingDataSource.Factory(adaptiveHttp) { spec ->
        request.resolveStreamSpec(spec)
    }
    // Support inline data: URIs (such as base64 AES-128 HLS decryption keys) alongside HTTP/HTTPS.
    val schemeAware = DataSource.Factory {
        val httpSource = scoped.createDataSource()
        val dataSource = DataSchemeDataSource()
        object : DataSource {
            private var active: DataSource? = null
            private val listeners = linkedSetOf<TransferListener>()
            private val attachedHttp = linkedSetOf<TransferListener>()
            private val attachedData = linkedSetOf<TransferListener>()
            override fun addTransferListener(transferListener: TransferListener) {
                if (listeners.add(transferListener)) {
                    val cur = active
                    if (cur === httpSource && attachedHttp.add(transferListener)) httpSource.addTransferListener(transferListener)
                    else if (cur === dataSource && attachedData.add(transferListener)) dataSource.addTransferListener(transferListener)
                }
            }
            override fun open(dataSpec: DataSpec): Long {
                val isData = "data".equals(dataSpec.uri.scheme, ignoreCase = true)
                val target = if (isData) dataSource else httpSource
                val attached = if (isData) attachedData else attachedHttp
                listeners.forEach { listener ->
                    if (attached.add(listener)) target.addTransferListener(listener)
                }
                active = target
                return target.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                checkNotNull(active) { "DataSource is not open" }.read(buffer, offset, length)
            override fun getUri(): Uri? = active?.uri
            override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
            override fun close() {
                active?.close()
                active = null
            }
        }
    }
    val compat = DataSource.Factory {
        val cached = CachedPlaylistDataSource(schemeAware.createDataSource(), InMemoryManifestCache.shared)
        val hlsCompat = HlsPlaylistCompatDataSource(cached)
        if (needsPunkflixSubtitleSanitizer(request.url, referer)) {
            PunkflixPlaylistSanitizerDataSource(hlsCompat)
        } else hlsCompat
    }
    if (referer != CineJoyNativeCatalog.REFERER) return compat
    val fragments = DataSource.Factory {
        CineJoyFragmentDataSource(compat.createDataSource(), request.url)
    }
    return DataSource.Factory {
        CineJoyAudioPlaylistDataSource(fragments.createDataSource(), request.url, fragments)
    }
}
