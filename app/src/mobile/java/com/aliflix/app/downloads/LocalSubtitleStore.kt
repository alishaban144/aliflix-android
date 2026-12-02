package com.aliflix.app.downloads

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.player.MAX_LOCAL_SUBTITLE_BYTES
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SubtitleException
import com.aliflix.app.player.SubtitleTrack
import com.aliflix.app.player.parseLocalSubtitleBytes
import com.aliflix.app.player.parseTimedTextSubtitleCues
import com.aliflix.app.player.subtitleContentKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

internal class LocalSubtitleStore internal constructor(
    private val directory: File,
) {
    private val indexFile = File(directory, "index.json")
    private val lock = Any()
    private val _entries = MutableStateFlow(readIndex())
    val entries: StateFlow<List<UploadedSubtitleEntry>> = _entries.asStateFlow()

    fun subtitlesFor(targetKeys: Collection<String>): List<UploadedSubtitleEntry> {
        if (targetKeys.isEmpty()) return emptyList()
        val keySet = targetKeys.filter(String::isNotBlank).toSet()
        return _entries.value
            .asSequence()
            .filter { it.targetKey in keySet && File(it.vttFilePath).isFile }
            .sortedByDescending(UploadedSubtitleEntry::addedAtMs)
            .distinctBy { it.contentHash.ifBlank { it.id } }
            .toList()
    }

    fun subtitlesFor(selection: PlaybackSelection?, localMediaId: String? = null): List<UploadedSubtitleEntry> =
        subtitlesFor(targetKeysFor(selection, localMediaId))

    fun tracksFor(selection: PlaybackSelection?, localMediaId: String? = null): List<SubtitleTrack> =
        subtitlesFor(selection, localMediaId).map(UploadedSubtitleEntry::toSubtitleTrack)

    fun hasSubtitlesFor(targetKeys: Collection<String>): Boolean = subtitlesFor(targetKeys).isNotEmpty()

    fun findByTrackId(trackIdOrEntryId: String): UploadedSubtitleEntry? {
        val rawId = trackIdOrEntryId.removePrefix(LOCAL_UPLOAD_TRACK_PREFIX)
        return _entries.value.firstOrNull { it.id == rawId }
    }

    fun readVtt(entryIdOrTrackId: String): String? {
        val entry = findByTrackId(entryIdOrTrackId) ?: return null
        val file = File(entry.vttFilePath)
        return if (file.isFile) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    fun readCues(entryIdOrTrackId: String): List<SubtitleCue> {
        val vtt = readVtt(entryIdOrTrackId) ?: return emptyList()
        return parseTimedTextSubtitleCues(vtt)
    }

    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        targetKeys: List<String>,
        defaultFrameRate: Float = 23.976f,
    ): Result<UploadedSubtitleEntry> = runCatching {
        withContext(Dispatchers.IO) {
            val fileName = queryDisplayName(context, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "subtitle.srt"
            val bytes = readBoundedBytes(context, uri)
            importBytesInternal(bytes, fileName, targetKeys, defaultFrameRate)
        }
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun importBytes(
        bytes: ByteArray,
        fileName: String,
        targetKeys: List<String>,
        defaultFrameRate: Float = 23.976f,
    ): Result<UploadedSubtitleEntry> = runCatching {
        withContext(Dispatchers.IO) {
            importBytesInternal(bytes, fileName, targetKeys, defaultFrameRate)
        }
    }.onFailure { if (it is CancellationException) throw it }

    private fun importBytesInternal(
        bytes: ByteArray,
        fileName: String,
        targetKeys: List<String>,
        defaultFrameRate: Float,
    ): UploadedSubtitleEntry {
        val cleanKeys = targetKeys.map(String::trim).filter(String::isNotBlank).distinct()
        require(cleanKeys.isNotEmpty()) { "Missing subtitle target" }
        val parsed = parseLocalSubtitleBytes(bytes, fileName, defaultFrameRate)
        val contentHash = sha256Hex(parsed.canonicalVtt)
        val displayName = cleanSubtitleDisplayName(fileName)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            directory.mkdirs()
            val existingVttPath = _entries.value.firstOrNull { it.contentHash == contentHash && File(it.vttFilePath).isFile }?.vttFilePath
            val vttFile = if (existingVttPath != null) {
                File(existingVttPath)
            } else {
                val target = File(directory, "${UUID.randomUUID()}.vtt")
                writeAtomically(target, parsed.canonicalVtt)
                target
            }

            val updated = _entries.value.toMutableList()
            var primary: UploadedSubtitleEntry? = null
            for (targetKey in cleanKeys) {
                val duplicateIndex = updated.indexOfFirst { it.targetKey == targetKey && it.contentHash == contentHash }
                val entry = if (duplicateIndex >= 0) {
                    updated[duplicateIndex].copy(
                        fileName = fileName,
                        displayName = displayName,
                        languageCode = parsed.languageCode,
                        languageName = parsed.languageName,
                        format = parsed.format,
                        vttFilePath = vttFile.absolutePath,
                        cueCount = parsed.cues.size,
                        addedAtMs = now,
                    ).also { updated[duplicateIndex] = it }
                } else {
                    UploadedSubtitleEntry(
                        id = UUID.randomUUID().toString(),
                        targetKey = targetKey,
                        fileName = fileName,
                        displayName = displayName,
                        languageCode = parsed.languageCode,
                        languageName = parsed.languageName,
                        format = parsed.format,
                        vttFilePath = vttFile.absolutePath,
                        contentHash = contentHash,
                        cueCount = parsed.cues.size,
                        addedAtMs = now,
                    ).also { updated.add(0, it) }
                }
                if (primary == null) primary = entry
            }
            val pruned = updated.sortedByDescending(UploadedSubtitleEntry::addedAtMs)
            _entries.value = pruned
            writeIndex(pruned)
            return requireNotNull(primary)
        }
    }

    fun remove(entryIdOrTrackId: String) {
        val rawId = entryIdOrEntryHash(entryIdOrTrackId)
        synchronized(lock) {
            val target = _entries.value.firstOrNull { it.id == rawId } ?: return
            // Remove sibling entries sharing the same content hash across linked keys (e.g. local:id + movie:id).
            val remaining = _entries.value.filterNot {
                it.id == target.id || (target.contentHash.isNotBlank() && it.contentHash == target.contentHash && it.vttFilePath == target.vttFilePath)
            }
            val stillReferenced = remaining.any { it.vttFilePath == target.vttFilePath }
            if (!stillReferenced) {
                runCatching { File(target.vttFilePath).delete() }
            }
            _entries.value = remaining
            writeIndex(remaining)
        }
    }

    fun removeForTargetKey(targetKey: String) {
        synchronized(lock) {
            val removed = _entries.value.filter { it.targetKey == targetKey }
            if (removed.isEmpty()) return
            val remaining = _entries.value.filterNot { it.targetKey == targetKey }
            val remainingPaths = remaining.map(UploadedSubtitleEntry::vttFilePath).toSet()
            removed.forEach { entry ->
                if (entry.vttFilePath !in remainingPaths) {
                    runCatching { File(entry.vttFilePath).delete() }
                }
            }
            _entries.value = remaining
            writeIndex(remaining)
        }
    }

    private fun entryIdOrEntryHash(raw: String): String = raw.removePrefix(LOCAL_UPLOAD_TRACK_PREFIX)

    private fun readIndex(): List<UploadedSubtitleEntry> = runCatching {
        if (!indexFile.isFile) return emptyList()
        val array = JSONArray(indexFile.readText(Charsets.UTF_8))
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let(UploadedSubtitleEntry::fromJson)
        }.filter { File(it.vttFilePath).isFile }
    }.getOrDefault(emptyList())

    private fun writeIndex(items: List<UploadedSubtitleEntry>) {
        val array = JSONArray()
        items.forEach { array.put(it.toJson()) }
        writeAtomically(indexFile, array.toString())
    }

    private fun writeAtomically(file: File, text: String) {
        writeTextAtomically(file, text)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
        }
    }.getOrNull()

    private fun readBoundedBytes(context: Context, uri: Uri): ByteArray {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw SubtitleException("File unavailable")
        return stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_LOCAL_SUBTITLE_BYTES) throw SubtitleException("File too large")
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
    }

    private fun cleanSubtitleDisplayName(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').trim()
        return stem.ifBlank { fileName.trim() }.ifBlank { "Subtitle" }
    }

    companion object {
        @Volatile
        private var instance: LocalSubtitleStore? = null

        fun get(context: Context): LocalSubtitleStore = instance ?: synchronized(this) {
            instance ?: LocalSubtitleStore(
                File(context.applicationContext.noBackupFilesDir, "uploaded-subtitles"),
            ).also { instance = it }
        }

        fun targetKeysFor(selection: PlaybackSelection?, localMediaId: String? = null): List<String> = buildList {
            localMediaId?.takeIf(String::isNotBlank)?.let { add(localVideoTargetKey(it)) }
            selection?.takeIf { it.media.id > 0 }?.let { add(subtitleContentKey(it)) }
        }.distinct()
    }
}
