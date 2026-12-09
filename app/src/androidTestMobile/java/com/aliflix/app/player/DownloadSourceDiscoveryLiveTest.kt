@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.player

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.MainActivity
import com.aliflix.app.data.PlaybackProviderRepository
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.downloads.DownloadDiscovery
import com.aliflix.app.downloads.DownloadSession
import com.aliflix.app.downloads.OfflineDownloads
import com.aliflix.app.downloads.downloadRequest
import com.aliflix.app.downloads.prepareDownload
import com.aliflix.app.model.Episode
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in network check. CI exercises deterministic discovery separately. */
class DownloadSourceDiscoveryLiveTest {
    @Test fun movieAndEpisodeStartTransferringFromProgressiveResults() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveDownloadSources") == "true")
        val context = instrumentation.targetContext
        grantNativeFixtureNetworkPermission()
        val selections = listOf(
            PlaybackSelection(Media(497828, MediaType.MOVIE, "Triangle of Sadness", year = "2022",
                imdbId = "tt7322224", originalLanguage = "en", runtime = "147 min")),
            PlaybackSelection(Media(1396, MediaType.TV, "Breaking Bad", year = "2008", imdbId = "tt0903747",
                originalLanguage = "en"), 1, 1, "Pilot", availableEpisodes = listOf(Episode(1, 1, "Pilot", runtime = "58 min"))),
        )
        val output = java.io.File(context.getExternalFilesDir(null), "download-sources.txt")
        output.writeText("")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var activity: MainActivity
            scenario.onActivity { activity = it }
            val store = withContext(Dispatchers.Main) { OfflineDownloads.get(context) }
            val preferences = PlaybackProviderRepository(context).preferences.value
            for (selection in selections) {
                val target = selection.copy(source = preferences.sourceFor(selection.media))
                val id = playbackProgressKey(target)
                try {
                    val start = SystemClock.elapsedRealtime()
                    val first = CompletableDeferred<DownloadDiscovery>()
                    val final = CompletableDeferred<DownloadDiscovery>()
                    val job = async(Dispatchers.Main) {
                        prepareDownload(activity, DownloadSession.get(activity).host, target, "en", { update ->
                            if (update.options.isNotEmpty()) first.complete(update)
                            if (update.finished) final.complete(update)
                        }, browseSources = true)
                    }
                    val early = withTimeout(60_000) { first.await() }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    assertTrue("The first option must be published before discovery finishes", !early.finished)
                    val option = early.options.minBy { it.quality.bytes.takeIf { size -> size > 0 } ?: Long.MAX_VALUE }
                    val request = option.source.downloadRequest(option.quality, "", false)
                    withContext(Dispatchers.Main) { store.enqueue(listOf(request)) }
                    val queuedAfterMs = SystemClock.elapsedRealtime() - start
                    val queuedWhileSearching = !final.isCompleted
                    output.appendText("${selection.media.title}: first=${elapsed}ms queued=${queuedAfterMs}ms whileSearching=$queuedWhileSearching\n")
                    withTimeout(30_000) {
                        while ((store.manager.downloadIndex.getDownload(id)?.bytesDownloaded ?: 0) <= 0) delay(200)
                    }
                    val transferred = requireNotNull(store.manager.downloadIndex.getDownload(id)).bytesDownloaded
                    job.await()
                    val all = final.await().options
                    val routes = all.map { it.sourceLabel }.distinct()
                    output.appendText("transferred=$transferred routes=${routes.size} options=${all.size}\n")
                    all.forEach { output.appendText("${it.sourceLabel} ${it.quality.label} ${it.quality.sizeLabel}\n") }
                    assertTrue("Expected independent providers or servers for ${selection.media.title}: $routes", routes.size > 1)
                    assertTrue("Queue start must precede discovery completion", queuedWhileSearching)
                } finally {
                    withContext(Dispatchers.Main) { store.remove(id) }
                }
            }
        }
    }
}
