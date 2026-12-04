package com.aliflix.app.downloads

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.aliflix.app.data.playbackProgressCompleted
import com.aliflix.app.model.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal data class ScannedMediaStoreVideo(
    val uri: String,
    val displayName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val dateModifiedSeconds: Long,
    val dateAddedSeconds: Long = 0L,
    val bitrateBps: Long = 0L,
)

internal fun interface MediaStoreVideoScanner {
    suspend fun scan(): List<ScannedMediaStoreVideo>
}

internal class LocalVideoStore internal constructor(
    private val appContext: Context?,
    private val storageDirectory: File,
    private val scanner: MediaStoreVideoScanner,
    private val matcher: LocalMediaMatcher?,
    private val uriAvailabilityChecker: (String) -> Boolean,
    private val permissionProvider: () -> LocalMediaPermissionState,
    private val autoEnrich: Boolean = true,
) {
    private val libraryFile = File(storageDirectory, "library.json")
    private val lock = Any()
    private val diskWriteLock = Any()
    private val refreshMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val hiddenIds = linkedSetOf<String>()
    private val savedMetadataById = linkedMapOf<String, LocalVideoEntry>()

    private val _entries = MutableStateFlow<List<LocalVideoEntry>>(emptyList())
    val entries: StateFlow<List<LocalVideoEntry>> = _entries.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    init {
        val initial = readPersistedState()
        synchronized(lock) {
            hiddenIds.addAll(initial.hiddenIds)
            initial.entries.forEach { savedMetadataById[it.id] = it }
            _entries.value = initial.entries
                .filter { it.id !in hiddenIds }
                .sortedByDescending(::defaultRecencyScore)
        }
    }

    fun permissionState(): LocalMediaPermissionState = permissionProvider()

    fun findById(localMediaId: String): LocalVideoEntry? =
        _entries.value.firstOrNull { it.id == localMediaId } ?: synchronized(lock) { savedMetadataById[localMediaId] }

    fun siblingEpisodesFor(localMediaId: String): List<LocalVideoEntry> {
        val current = findById(localMediaId) ?: return emptyList()
        val key = current.seriesGroupKey ?: return emptyList()
        return _entries.value
            .filter { it.seriesGroupKey == key && it.seasonNumber != null && it.episodeNumber != null }
            .sortedWith(compareBy<LocalVideoEntry>({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }, { it.displayName }))
    }

    fun findSiblingEpisode(localMediaId: String, seasonNumber: Int, episodeNumber: Int): LocalVideoEntry? =
        siblingEpisodesFor(localMediaId).firstOrNull { it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber }

    suspend fun refresh() = refreshMutex.withLock {
        _scanning.value = true
        try {
            val permission = permissionProvider()
            val scanned = if (permission != LocalMediaPermissionState.DENIED) {
                try {
                    scanner.scan()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val merged = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val byId = linkedMapOf<String, LocalVideoEntry>()

                synchronized(lock) {
                    // 1. Add MediaStore entries first (skip hidden).
                    for (item in scanned) {
                        val id = computeLocalMediaId(item.displayName, item.sizeBytes, item.uri)
                        if (id in hiddenIds) continue
                        val existing = savedMetadataById[id]
                        val parsed = LocalMediaFilenameParser.parse(item.displayName, item.relativePath)
                        val entry = buildMergedEntry(
                            id = id,
                            uri = item.uri,
                            displayName = item.displayName,
                            relativePath = item.relativePath,
                            mimeType = item.mimeType,
                            sizeBytes = item.sizeBytes,
                            durationMs = item.durationMs,
                            width = item.width,
                            height = item.height,
                            dateModifiedSeconds = item.dateModifiedSeconds,
                            dateAddedSeconds = item.dateAddedSeconds,
                            bitrateBps = item.bitrateBps,
                            addedAtMs = existing?.addedAtMs?.takeIf { it > 0L } ?: now,
                            source = LocalMediaSource.MEDIA_STORE,
                            parsed = parsed,
                            existing = existing,
                            available = true,
                        )
                        byId[id] = entry
                    }

                    // 2. Retain SAF-imported entries (deduplicated against MediaStore by deterministic id).
                    val safEntries = savedMetadataById.values.filter { it.source == LocalMediaSource.SAF_IMPORTED }
                    for (saved in safEntries) {
                        if (saved.id in hiddenIds) continue
                        if (saved.id in byId) continue // Already accessible via MediaStore with same deterministic ID.
                        val stillReadable = uriAvailabilityChecker(saved.uri)
                        byId[saved.id] = saved.copy(available = stillReadable)
                    }

                    byId.values.forEach { savedMetadataById[it.id] = it }
                }

                val sorted = byId.values.sortedByDescending(::defaultRecencyScore)
                persistLocked()
                sorted
            }

            _entries.value = merged
            if (autoEnrich && matcher != null) {
                scheduleEnrichment(merged.filter { needsEnrichment(it) })
            }
        } finally {
            _scanning.value = false
        }
    }

    suspend fun importSafUris(context: Context, uris: List<Uri>): List<LocalVideoEntry> = refreshMutex.withLock {
        if (uris.isEmpty()) return@withLock emptyList()
        val imported = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val added = mutableListOf<LocalVideoEntry>()
            for (uri in uris) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val meta = querySafVideoMeta(context, uri)
                val id = computeLocalMediaId(meta.displayName, meta.sizeBytes, uri.toString())
                val parsed = LocalMediaFilenameParser.parse(meta.displayName)
                val entry = synchronized(lock) {
                    hiddenIds.remove(id)
                    val existing = savedMetadataById[id]
                    val merged = buildMergedEntry(
                        id = id,
                        uri = uri.toString(),
                        displayName = meta.displayName,
                        relativePath = existing?.relativePath.orEmpty(),
                        mimeType = meta.mimeType.ifBlank { existing?.mimeType.orEmpty() },
                        sizeBytes = if (meta.sizeBytes > 0L) meta.sizeBytes else existing?.sizeBytes ?: 0L,
                        durationMs = existing?.durationMs ?: 0L,
                        width = existing?.width ?: 0,
                        height = existing?.height ?: 0,
                        dateModifiedSeconds = if (meta.lastModifiedMs > 0L) meta.lastModifiedMs / 1000L else (now / 1000L),
                        dateAddedSeconds = existing?.dateAddedSeconds?.takeIf { it > 0L } ?: (now / 1000L),
                        bitrateBps = existing?.bitrateBps ?: 0L,
                        addedAtMs = now,
                        source = LocalMediaSource.SAF_IMPORTED,
                        parsed = parsed,
                        existing = existing,
                        available = true,
                    )
                    savedMetadataById[id] = merged
                    merged
                }
                added += entry
            }
            val visible = synchronized(lock) {
                val map = _entries.value.associateBy(LocalVideoEntry::id).toMutableMap()
                added.forEach { map[it.id] = it }
                map.values.filter { it.id !in hiddenIds }.sortedByDescending(::defaultRecencyScore)
            }
            persistLocked()
            _entries.value = visible
            added
        }
        if (autoEnrich && matcher != null) {
            scheduleEnrichment(imported)
        }
        imported
    }

    suspend fun importEntryForTesting(entry: LocalVideoEntry) {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                hiddenIds.remove(entry.id)
                savedMetadataById[entry.id] = entry
                val map = _entries.value.associateBy(LocalVideoEntry::id).toMutableMap()
                map[entry.id] = entry
                _entries.value = map.values.filter { it.id !in hiddenIds }.sortedByDescending(::defaultRecencyScore)
            }
            persistLocked()
        }
    }

    fun saveProgress(
        localMediaId: String,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (localMediaId.isBlank() || durationMs <= 0L || positionMs < 0L) return
        val safePosition = positionMs.coerceAtMost(durationMs)
        val changed = synchronized(lock) {
            val current = savedMetadataById[localMediaId] ?: _entries.value.firstOrNull { it.id == localMediaId } ?: return@synchronized false
            val previous = current.progress
            if (previous != null && nowMs < previous.updatedAtMs) return@synchronized false
            val completed = playbackProgressCompleted(
                previousCompleted = previous?.completed == true,
                positionSeconds = safePosition / 1000.0,
                durationSeconds = durationMs / 1000.0,
                ended = ended,
            )
            val nextProgress = LocalVideoProgress(
                positionMs = safePosition,
                durationMs = durationMs,
                updatedAtMs = nowMs,
                completed = completed,
            )
            if (previous == nextProgress) return@synchronized false
            val updatedEntry = current.copy(
                durationMs = if (current.durationMs <= 0L) durationMs else current.durationMs,
                progress = nextProgress,
            )
            savedMetadataById[localMediaId] = updatedEntry
            _entries.value = _entries.value.map { if (it.id == localMediaId) updatedEntry else it }
            true
        }
        if (changed) {
            scope.launch { persistLocked() }
        }
    }

    fun startOver(localMediaId: String) {
        val changed = synchronized(lock) {
            val current = savedMetadataById[localMediaId] ?: return@synchronized false
            val updated = current.copy(
                progress = LocalVideoProgress(
                    positionMs = 0L,
                    durationMs = current.durationMs,
                    updatedAtMs = System.currentTimeMillis(),
                    completed = false,
                ),
            )
            savedMetadataById[localMediaId] = updated
            _entries.value = _entries.value.map { if (it.id == localMediaId) updated else it }
            true
        }
        if (changed) scope.launch { persistLocked() }
    }

    fun remove(context: Context?, localMediaId: String) {
        val removed = synchronized(lock) {
            val entry = savedMetadataById[localMediaId] ?: _entries.value.firstOrNull { it.id == localMediaId }
            if (entry?.source == LocalMediaSource.MEDIA_STORE) {
                hiddenIds.add(localMediaId)
            }
            savedMetadataById.remove(localMediaId)
            _entries.value = _entries.value.filterNot { it.id == localMediaId }
            entry
        }
        if (removed != null) {
            if (removed.source == LocalMediaSource.SAF_IMPORTED && context != null) {
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(
                        Uri.parse(removed.uri),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            removed.thumbnailPath?.let { path ->
                if (context == null || isSafeLocalThumbnailPath(context, path)) {
                    runCatching { File(path).delete() }
                }
            }
            context?.let { LocalSubtitleStore.get(it).removeForTargetKey(localVideoTargetKey(localMediaId)) }
            scope.launch { persistLocked() }
        }
    }

    fun requestRematch(localMediaId: String) {
        val target = synchronized(lock) {
            val current = savedMetadataById[localMediaId] ?: return
            val reset = current.copy(matchState = LocalMatchState.PENDING)
            savedMetadataById[localMediaId] = reset
            _entries.value = _entries.value.map { if (it.id == localMediaId) reset else it }
            reset
        }
        matcher?.let { activeMatcher ->
            scope.launch {
                val enriched = activeMatcher.enrich(target, forceRematch = true)
                applyEnrichment(target.id, enriched)
            }
        }
    }

    internal fun applyEnrichment(localMediaId: String, result: LocalVideoEnrichmentResult) {
        val changed = synchronized(lock) {
            val current = savedMetadataById[localMediaId] ?: return@synchronized false
            val updated = current.copy(
                durationMs = if (result.durationMs > 0L) result.durationMs else current.durationMs,
                width = if (result.width > 0) result.width else current.width,
                height = if (result.height > 0) result.height else current.height,
                thumbnailPath = result.thumbnailPath ?: current.thumbnailPath,
                matchedMedia = result.matchedMedia ?: current.matchedMedia.takeIf { result.matchState == LocalMatchState.MATCHED },
                matchState = result.matchState,
                metadataProbed = current.metadataProbed || result.metadataProbed,
            )
            if (updated == current) return@synchronized false
            savedMetadataById[localMediaId] = updated
            _entries.value = _entries.value.map { if (it.id == localMediaId) updated else it }
            true
        }
        if (changed) {
            persistLocked()
        }
    }

    private fun scheduleEnrichment(targets: List<LocalVideoEntry>) {
        val activeMatcher = matcher ?: return
        targets.forEach { entry ->
            scope.launch {
                val result = activeMatcher.enrich(entry)
                applyEnrichment(entry.id, result)
            }
        }
    }

    private fun needsEnrichment(entry: LocalVideoEntry): Boolean =
        entry.matchState == LocalMatchState.PENDING ||
            !entry.metadataProbed ||
            entry.durationMs <= 0L ||
            (entry.matchedMedia?.backdropUrl == null && entry.matchedMedia?.posterUrl == null &&
                (entry.thumbnailPath == null || !File(entry.thumbnailPath).isFile))

    private fun buildMergedEntry(
        id: String,
        uri: String,
        displayName: String,
        relativePath: String,
        mimeType: String,
        sizeBytes: Long,
        durationMs: Long,
        width: Int,
        height: Int,
        dateModifiedSeconds: Long,
        dateAddedSeconds: Long,
        bitrateBps: Long,
        addedAtMs: Long,
        source: LocalMediaSource,
        parsed: ParsedLocalFilename,
        existing: LocalVideoEntry?,
        available: Boolean,
    ): LocalVideoEntry = LocalVideoEntry(
        id = id,
        uri = uri,
        displayName = displayName,
        relativePath = relativePath.ifBlank { existing?.relativePath.orEmpty() },
        mimeType = mimeType.ifBlank { existing?.mimeType.orEmpty() },
        sizeBytes = if (sizeBytes > 0L) sizeBytes else existing?.sizeBytes ?: 0L,
        durationMs = if (durationMs > 0L) durationMs else existing?.durationMs ?: 0L,
        width = if (width > 0) width else existing?.width ?: 0,
        height = if (height > 0) height else existing?.height ?: 0,
        dateModifiedSeconds = maxOf(dateModifiedSeconds, existing?.dateModifiedSeconds ?: 0L),
        dateAddedSeconds = if (dateAddedSeconds > 0L) dateAddedSeconds else existing?.dateAddedSeconds ?: 0L,
        bitrateBps = if (bitrateBps > 0L) bitrateBps else existing?.bitrateBps ?: 0L,
        addedAtMs = addedAtMs,
        source = source,
        cleanTitle = parsed.cleanTitle,
        mediaType = parsed.mediaType,
        year = parsed.year,
        seasonNumber = parsed.seasonNumber,
        episodeNumber = parsed.episodeNumber,
        episodeTitleHint = parsed.episodeTitleHint,
        qualityTag = parsed.qualityTag,
        matchedMedia = existing?.matchedMedia,
        matchState = existing?.matchState ?: LocalMatchState.PENDING,
        thumbnailPath = existing?.thumbnailPath?.takeIf { File(it).isFile },
        metadataProbed = existing?.metadataProbed == true,
        progress = existing?.progress,
        available = available,
    )

    private data class SafVideoMeta(val displayName: String, val sizeBytes: Long, val mimeType: String, val lastModifiedMs: Long = 0L)

    private fun querySafVideoMeta(context: Context, uri: Uri): SafVideoMeta {
        var displayName: String? = null
        var sizeBytes = 0L
        var lastModifiedMs = 0L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    OpenableColumns.DISPLAY_NAME,
                    OpenableColumns.SIZE,
                    android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val modIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    if (modIdx >= 0 && !cursor.isNull(modIdx)) lastModifiedMs = cursor.getLong(modIdx).coerceAtLeast(0L)
                }
            }
        }
        val mimeType = runCatching { context.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
        val cleanName = displayName?.takeIf(String::isNotBlank)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.takeIf(String::isNotBlank)
            ?: "Video"
        return SafVideoMeta(cleanName, sizeBytes, mimeType, lastModifiedMs)
    }

    private data class PersistedState(
        val entries: List<LocalVideoEntry>,
        val hiddenIds: Set<String>,
    )

    private fun readPersistedState(): PersistedState = runCatching {
        if (!libraryFile.isFile) return PersistedState(emptyList(), emptySet())
        val root = JSONObject(libraryFile.readText(Charsets.UTF_8))
        val entriesArray = root.optJSONArray("entries") ?: JSONArray()
        val entries = (0 until entriesArray.length()).mapNotNull { i ->
            entriesArray.optJSONObject(i)?.let(LocalVideoEntry::fromJson)
        }
        val hiddenArray = root.optJSONArray("hiddenIds") ?: JSONArray()
        val hidden = (0 until hiddenArray.length()).mapNotNull { i ->
            hiddenArray.optString(i).takeIf(String::isNotBlank)
        }.toSet()
        PersistedState(entries, hidden)
    }.getOrDefault(PersistedState(emptyList(), emptySet()))

    private fun persistLocked() {
        synchronized(diskWriteLock) {
            val snapshotJson = synchronized(lock) {
                JSONObject().apply {
                    put("version", 1)
                    put("entries", JSONArray().apply {
                        savedMetadataById.values.forEach { put(it.toJson()) }
                    })
                    put("hiddenIds", JSONArray().apply {
                        hiddenIds.forEach { put(it) }
                    })
                }.toString()
            }
            runCatching {
                writeTextAtomically(libraryFile, snapshotJson)
            }
        }
    }

    companion object {
        @Volatile
        private var instance: LocalVideoStore? = null

        fun get(context: Context): LocalVideoStore = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: LocalVideoStore(
                appContext = app,
                storageDirectory = File(app.noBackupFilesDir, "local-media"),
                scanner = AndroidMediaStoreVideoScanner(app),
                matcher = LocalMediaMatcher(app),
                uriAvailabilityChecker = { uri -> isLocalUriReadable(app, uri) },
                permissionProvider = { mediaPermissionState(app) },
                autoEnrich = true,
            ).also { instance = it }
        }

        fun mediaPermissionState(context: Context): LocalMediaPermissionState {
            return when {
                Build.VERSION.SDK_INT >= 34 -> {
                    val full = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                    val partial = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
                    when {
                        full -> LocalMediaPermissionState.GRANTED
                        partial -> LocalMediaPermissionState.PARTIAL
                        else -> LocalMediaPermissionState.DENIED
                    }
                }
                Build.VERSION.SDK_INT >= 33 -> {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED) {
                        LocalMediaPermissionState.GRANTED
                    } else {
                        LocalMediaPermissionState.DENIED
                    }
                }
                else -> {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                        LocalMediaPermissionState.GRANTED
                    } else {
                        LocalMediaPermissionState.DENIED
                    }
                }
            }
        }

        fun requiredPermissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            )
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun isLocalUriReadable(context: Context, rawUri: String): Boolean = runCatching {
            val uri = Uri.parse(rawUri)
            when (uri.scheme?.lowercase(Locale.ROOT)) {
                "file" -> uri.path?.let { File(it).isFile } == true
                "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
                else -> false
            }
        }.getOrDefault(false)

        fun groupedCatalog(
            entries: List<LocalVideoEntry>,
            filter: LocalMediaFilter = LocalMediaFilter.ALL,
            sort: LocalMediaSort = LocalMediaSort.RECENT,
        ): List<LocalCatalogDisplayItem> {
            val filtered = when (filter) {
                LocalMediaFilter.ALL -> entries
                LocalMediaFilter.MOVIES -> entries.filter { it.effectiveMediaType == MediaType.MOVIE }
                LocalMediaFilter.SERIES -> entries.filter { it.effectiveMediaType == MediaType.TV }
            }
            val seriesBuckets = linkedMapOf<String, MutableList<LocalVideoEntry>>()
            val singles = mutableListOf<LocalVideoEntry>()

            for (entry in filtered) {
                val key = entry.seriesGroupKey
                if (key != null) {
                    seriesBuckets.getOrPut(key) { mutableListOf() }.add(entry)
                } else {
                    singles += entry
                }
            }

            val items = mutableListOf<LocalCatalogDisplayItem>()
            for ((groupKey, eps) in seriesBuckets) {
                if (eps.size >= 2) {
                    val sortedEpisodes = eps.sortedWith(
                        compareBy<LocalVideoEntry>({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 }, { it.displayName }),
                    )
                    val lead = sortedEpisodes.firstOrNull { it.matchedMedia != null } ?: sortedEpisodes.first()
                    items += LocalCatalogDisplayItem.Series(
                        LocalSeriesGroup(
                            groupKey = groupKey,
                            title = lead.displayTitle,
                            year = lead.effectiveYear,
                            posterUrl = lead.matchedMedia?.posterUrl,
                            backdropUrl = lead.matchedMedia?.backdropUrl,
                            thumbnailPath = sortedEpisodes.firstNotNullOfOrNull { it.thumbnailPath },
                            episodes = sortedEpisodes,
                        ),
                    )
                } else {
                    singles += eps
                }
            }
            singles.forEach { items += LocalCatalogDisplayItem.Single(it) }

            return when (sort) {
                LocalMediaSort.RECENT -> items.sortedByDescending { item ->
                    when (item) {
                        is LocalCatalogDisplayItem.Single -> defaultRecencyScore(item.entry)
                        is LocalCatalogDisplayItem.Series -> item.group.latestActivityMs
                    }
                }
                LocalMediaSort.TITLE -> items.sortedBy { item ->
                    when (item) {
                        is LocalCatalogDisplayItem.Single -> item.entry.displayTitle.lowercase(Locale.ROOT)
                        is LocalCatalogDisplayItem.Series -> item.group.title.lowercase(Locale.ROOT)
                    }
                }
                LocalMediaSort.SIZE -> items.sortedByDescending { item ->
                    when (item) {
                        is LocalCatalogDisplayItem.Single -> item.entry.sizeBytes
                        is LocalCatalogDisplayItem.Series -> item.group.totalSizeBytes
                    }
                }
            }
        }

        private fun defaultRecencyScore(entry: LocalVideoEntry): Long =
            maxOf(entry.progress?.updatedAtMs ?: 0L, entry.dateModifiedSeconds * 1000L, entry.addedAtMs)
    }
}

private class AndroidMediaStoreVideoScanner(private val context: Context) : MediaStoreVideoScanner {
    override suspend fun scan(): List<ScannedMediaStoreVideo> = withContext(Dispatchers.IO) {
        val projection = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.DURATION)
            add(MediaStore.Video.Media.SIZE)
            add(MediaStore.Video.Media.WIDTH)
            add(MediaStore.Video.Media.HEIGHT)
            add(MediaStore.Video.Media.MIME_TYPE)
            add(MediaStore.Video.Media.DATE_MODIFIED)
            add(MediaStore.Video.Media.DATE_ADDED)
            add(MediaStore.Video.Media.RELATIVE_PATH)
            add(MediaStore.Video.Media.IS_PENDING)
            if (Build.VERSION.SDK_INT >= 30) {
                add(MediaStore.Video.Media.IS_TRASHED)
                add(MediaStore.Video.Media.BITRATE)
            }
        }.toTypedArray()

        val results = mutableListOf<ScannedMediaStoreVideo>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Video.Media.SIZE} > 0",
            null,
            "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val widthIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
            val heightIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
            val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
            val modIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
            val addIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
            val relIdx = cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
            val pendingIdx = cursor.getColumnIndex(MediaStore.Video.Media.IS_PENDING)
            val trashedIdx = if (Build.VERSION.SDK_INT >= 30) cursor.getColumnIndex(MediaStore.Video.Media.IS_TRASHED) else -1
            val bitrateIdx = if (Build.VERSION.SDK_INT >= 30) cursor.getColumnIndex(MediaStore.Video.Media.BITRATE) else -1

            while (cursor.moveToNext()) {
                if (pendingIdx >= 0 && cursor.getInt(pendingIdx) != 0) continue
                if (trashedIdx >= 0 && cursor.getInt(trashedIdx) != 0) continue
                val size = cursor.getLong(sizeIdx)
                val duration = cursor.getLong(durIdx).coerceAtLeast(0L)
                // Keep duration == 0 (MediaStore often omits duration for MKV/AVI), drop tiny placeholder clips.
                if (size <= 0L || (duration in 1L..1_999L && size < 256_000L)) continue
                val contentId = cursor.getLong(idIdx)
                val contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentId).toString()
                val displayName = cursor.getString(nameIdx)?.takeIf(String::isNotBlank) ?: continue
                results += ScannedMediaStoreVideo(
                    uri = contentUri,
                    displayName = displayName,
                    relativePath = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else "",
                    mimeType = cursor.getString(mimeIdx).orEmpty(),
                    sizeBytes = size,
                    durationMs = duration,
                    width = cursor.getInt(widthIdx).coerceAtLeast(0),
                    height = cursor.getInt(heightIdx).coerceAtLeast(0),
                    dateModifiedSeconds = cursor.getLong(modIdx).coerceAtLeast(0L),
                    dateAddedSeconds = if (addIdx >= 0 && !cursor.isNull(addIdx)) cursor.getLong(addIdx).coerceAtLeast(0L) else 0L,
                    bitrateBps = if (bitrateIdx >= 0 && !cursor.isNull(bitrateIdx)) cursor.getLong(bitrateIdx).coerceAtLeast(0L) else 0L,
                )
            }
        }
        results
    }
}
