@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.downloads

import androidx.media3.common.StreamKey
import com.aliflix.app.model.PlaybackSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
                    val before = options.size
                    source?.qualities?.forEach { quality ->
                        val option = DownloadOption(quality, source)
                        options.putIfAbsent(option.id, option)
                    }
                    if (options.size != before) onUpdate(DownloadDiscovery(options.values.toList()))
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
