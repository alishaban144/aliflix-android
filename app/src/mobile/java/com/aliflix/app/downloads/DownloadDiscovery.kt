@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.downloads

import androidx.media3.common.StreamKey
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.player.PlaybackNavigationPolicy
import com.aliflix.app.player.ReleaseConfidence
import com.aliflix.app.player.VideoReleaseInfo
import com.aliflix.app.player.formatAudioTrackLabel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.Locale
import kotlin.math.abs

/** Stream keys are meaningful only inside this option's original source. */
internal data class DownloadOption(val quality: DownloadQuality, val source: PreparedDownload) {
    val id get() = DownloadOptionId(source.selection.source, source.server, quality.height, quality.keys)
    val sourceLabel: String get() {
        val provider = source.selection.source.identity.displayName
        return source.server.removePrefix("$provider / ").removePrefix("$provider · ")
            .takeUnless { it.isBlank() || it.equals(provider, ignoreCase = true) }
            ?.let { "$provider · $it" } ?: provider
    }

    /** Full human-readable tag line rendered across ALL providers in the download picker. */
    val displayTagLine: String get() = formatDownloadOptionTagLine(this)

    /** Exact detected release name when available (e.g. from VOE / MP4 ©nam / Content-Disposition). */
    val exactReleaseName: String get() {
        val info = quality.releaseInfo ?: VideoReleaseInfo.fromJson(source.playback.releaseInfoJson)
        return if (info != null && info.confidence == ReleaseConfidence.EXACT_SOURCE) {
            info.displayReleaseName()
        } else ""
    }
}

internal fun formatDownloadOptionTagLine(option: DownloadOption): String {
    val provider = option.source.selection.source.identity.displayName
    val cleanServer = option.source.server
        .removePrefix("$provider / ")
        .removePrefix("$provider · ")
        .trim()
        .takeUnless { it.equals(provider, ignoreCase = true) }
        .orEmpty()
    val info = option.quality.releaseInfo ?: VideoReleaseInfo.fromJson(option.source.playback.releaseInfoJson)
    val tokens = mutableListOf<String>()
    val seenLower = mutableSetOf<String>()

    fun addPart(raw: String) {
        val clean = raw.trim()
        if (clean.isBlank()) return
        val norm = clean.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9+.]+"), "")
        if (norm.isBlank()) return
        // Avoid duplicating resolution already shown in the primary quality label.
        val resNorm = option.quality.label.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "")
        if (resNorm.isNotBlank() && norm == resNorm) return
        if (seenLower.add(norm)) tokens += clean
    }

    addPart(provider)
    if (cleanServer.isNotBlank()) {
        cleanServer.split(" · ", " / ").forEach { seg ->
            val trimmed = seg.trim()
            if (trimmed.isNotBlank()) {
                // Strip redundant resolution suffix from site variant chips like "WEB 720p" -> "WEB".
                val stripped = trimmed.replace(Regex("(?i)\\b${Regex.escape(option.quality.label)}\\b"), "").trim()
                addPart(stripped.ifBlank { trimmed })
            }
        }
    }

    val tracks = option.source.audioTracksFor(option.quality)
    val audioLangLabels = buildList<String> {
        tracks.forEach { t ->
            val label = t.language?.takeIf { it.isNotBlank() && !it.equals("und", true) }
                ?.let { formatAudioTrackLabel(it, null) }
                ?: t.label.takeIf { it.isNotBlank() && !it.startsWith("Track ", true) }
            if (!label.isNullOrBlank() && none { it.equals(label, ignoreCase = true) }) add(label)
        }
        if (isEmpty() && option.source.playback.sourceAudioLanguage.isNotBlank()) {
            val lang = option.source.playback.sourceAudioLanguage.substringBefore('-')
            if (!lang.equals("und", true)) {
                add(formatAudioTrackLabel(lang, null))
            }
        }
    }
    when {
        audioLangLabels.size == 1 -> addPart(audioLangLabels[0])
        audioLangLabels.size == 2 -> addPart("${audioLangLabels[0]}, ${audioLangLabels[1]}")
        audioLangLabels.size > 2 -> addPart("Multi (${audioLangLabels.size})")
    }

    if (info != null) {
        if (info.edition.isNotBlank()) addPart(info.edition.replace('.', ' '))
        if (info.sourceType.isNotBlank()) addPart(info.sourceType)
        val videoSpec = buildList {
            if (info.videoCodec.isNotBlank()) add(info.videoCodec)
            if (info.bitDepth.isNotBlank() && !info.videoCodec.contains(info.bitDepth, ignoreCase = true)) {
                add(info.bitDepth)
            }
        }.joinToString(" ")
        addPart(videoSpec)
        if (info.dynamicRange.isNotBlank()) addPart(info.dynamicRange)
        val audioSpec = buildList {
            if (info.audioCodec.isNotBlank()) add(info.audioCodec)
            if (info.audioChannels.isNotBlank()) add(info.audioChannels)
            if (info.audioObjectTag.isNotBlank()) add(info.audioObjectTag)
        }.joinToString(" ")
        addPart(audioSpec)
        if (info.frameRate.isNotBlank()) {
            val fpsVal = info.frameRate.toFloatOrNull()
            if (fpsVal != null && fpsVal > 1f) {
                val formatted = String.format(Locale.ROOT, "%.2f", fpsVal).removeSuffix(".00").removeSuffix("0").removeSuffix(".")
                addPart("${formatted}fps")
            }
        }
        if (info.releaseGroup.isNotBlank()) addPart(info.releaseGroup)
    }

    if (option.quality.containerLabel.isNotBlank() && tokens.size <= 3) {
        addPart(option.quality.containerLabel)
    }
    if (option.quality.bitrateBps > 0L && (info?.releaseGroup.isNullOrBlank() && tokens.size <= 4)) {
        val mbps = option.quality.bitrateBps / 1_000_000.0
        if (mbps >= 0.4) {
            addPart(String.format(Locale.US, "%.1f Mbps", mbps))
        }
    }

    return tokens.joinToString(" · ")
}

private data class DownloadCdnKey(
    val normalizedUrl: String,
    val height: Int,
    val variantStreamIndex: Int,
)

private fun DownloadOption.cdnDedupKey(): DownloadCdnKey? {
    val norm = PlaybackNavigationPolicy.normalizedStreamIdentity(source.playback.url)
    if (norm.isBlank()) return null
    val variantIdx = quality.keys.firstOrNull { it.groupIndex == 0 }?.streamIndex ?: -1
    return DownloadCdnKey(norm, quality.height, variantIdx)
}

private fun DownloadOption.metadataRichness(): Int {
    val info = quality.releaseInfo ?: VideoReleaseInfo.fromJson(source.playback.releaseInfoJson)
    val confScore = (info?.confidence?.weight ?: 0) * 10
    val tagScore = info?.digitalTags()?.size ?: 0
    val serverScore = if (source.server.isNotBlank() && !source.server.equals(source.selection.source.identity.displayName, true)) 2 else 0
    return confScore + tagScore + serverScore
}

internal data class DownloadOptionId(
    val source: PlaybackSource,
    val server: String,
    val height: Int,
    val keys: List<StreamKey>,
)

internal data class DownloadDiscovery(val options: List<DownloadOption> = emptyList(), val finished: Boolean = false) {
    val choices: List<DownloadOption> get() = relativeDownloadOptions(options)
}

internal fun relativeDownloadOptions(options: List<DownloadOption>): List<DownloadOption> {
    val known = options.filter { it.quality.height > 0 }.distinctBy { it.quality.height }.sortedByDescending { it.quality.height }
    if (known.isEmpty()) return options.take(1)
    if (known.size <= 3) return known
    val midpoint = (known.first().quality.height + known.last().quality.height) / 2.0
    return listOf(known.first(), known.drop(1).dropLast(1).minWith(compareBy<DownloadOption> { abs(it.quality.height - midpoint) }.thenBy { it.quality.height }), known.last())
}

internal fun closestDownloadQuality(qualities: List<DownloadQuality>, height: Int): DownloadQuality =
    qualities.minWith(compareBy<DownloadQuality> { if (it.height > 0 && height > 0) abs(it.height - height) else Int.MAX_VALUE }
        .thenBy { it.height })

internal fun DownloadDiscovery.prepared(): PreparedDownload {
    val representatives = choices
    val first = requireNotNull(representatives.firstOrNull()) { "No downloadable video found. Try again." }
    return first.source.copy(qualities = representatives.map { it.quality }, options = representatives)
}

/** Keep the initial provider queue moving, then probe additional named servers as slots free up. */
internal suspend fun <T> discoverDownloadOptions(
    providers: List<T>, attempt: suspend (T) -> PreparedDownload,
    onUpdate: (DownloadDiscovery) -> Unit = {}, budgetMs: Long = 55_000,
    alternates: (T) -> List<T> = { emptyList() }, stopAtFirst: Boolean = false,
    parallelism: Int = 4,
): DownloadDiscovery {
    val options = linkedMapOf<DownloadOptionId, DownloadOption>()
    val seenCdn = mutableMapOf<DownloadCdnKey, DownloadOptionId>()
    withTimeoutOrNull(budgetMs) {
        coroutineScope {
            val queue = ArrayDeque(providers.distinct())
            val scheduled = providers.toMutableSet()
            val results = Channel<Pair<T, PreparedDownload?>>(4)
            val jobs = mutableSetOf<Job>()
            var active = 0
            fun start(provider: T) {
                active++
                val job = launch(start = CoroutineStart.LAZY) {
                    val result = try { attempt(provider) }
                    catch (_: CancellationException) { currentCoroutineContext().ensureActive(); null }
                    catch (_: Exception) { null }
                    results.send(provider to result)
                }
                jobs += job
                job.start()
            }
            try {
                while (queue.isNotEmpty() || active > 0) {
                    jobs.removeAll { it.isCompleted }
                    while (active < parallelism.coerceAtLeast(1) && queue.isNotEmpty()) start(queue.removeFirst())
                    val (provider, source) = results.receive()
                    active--
                    var changed = false
                    source?.qualities?.forEach { quality ->
                        val option = DownloadOption(quality, source)
                        if (options.containsKey(option.id)) return@forEach
                        val cdnKey = option.cdnDedupKey()
                        val existingId = cdnKey?.let { seenCdn[it] }
                        if (existingId != null) {
                            val existing = options[existingId]
                            if (existing != null && option.metadataRichness() > existing.metadataRichness()) {
                                options.remove(existingId)
                                options[option.id] = option
                                seenCdn[cdnKey] = option.id
                                changed = true
                            }
                            return@forEach
                        }
                        options[option.id] = option
                        if (cdnKey != null) seenCdn[cdnKey] = option.id
                        changed = true
                    }
                    if (changed) onUpdate(DownloadDiscovery(options.values.toList()))
                    if (stopAtFirst && options.isNotEmpty()) break
                    val extra = alternates(provider).filter(scheduled::add)
                    extra.firstOrNull()?.let(queue::addFirst)
                    extra.drop(1).forEach(queue::addLast)
                }
            } finally {
                jobs.forEach { it.cancel() }
                results.cancel()
            }
        }
    }
    currentCoroutineContext().ensureActive()
    return DownloadDiscovery(options.values.toList(), true).also(onUpdate)
}

private val inspectionExecutor = java.util.concurrent.Executors.newFixedThreadPool(12) { task ->
    Thread(task, "download-inspection").apply { isDaemon = true }
}

/** Interrupting the worker cancels blocked OkHttp calls cleanly; closing stays on the owning thread. */
internal suspend fun <T> inspectDownloadSource(source: androidx.media3.datasource.DataSource,
    read: () -> T): T = suspendCancellableCoroutine { continuation ->
    val future = inspectionExecutor.submit {
        if (continuation.isActive) {
            val result = try {
                Result.success(read())
            } catch (error: Throwable) {
                Result.failure(error)
            } finally {
                runCatching { source.close() }
            }
            if (continuation.isActive) continuation.resumeWith(result)
        }
    }
    continuation.invokeOnCancellation { future.cancel(true) }
}
