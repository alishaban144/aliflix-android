package com.aliflix.app

import android.app.Application
import android.os.StrictMode
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

open class AliflixApplication : Application(), ImageLoaderFactory {
    // Mobile owns these for the process, including direct player/Talk entry.
    // Screen destruction must not detach account listeners or pending writes.
    val startupIoScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )
    val initialHomeSnapshot by lazy {
        startupIoScope.async {
            com.aliflix.app.data.AndroidHomeSnapshotStore(this@AliflixApplication).loadSnapshot()?.also { snapshot ->
                val artworkUrl = snapshot.content.rails.asSequence()
                    .flatMap { it.items.asSequence() }
                    .firstOrNull { it.backdropPath != null }
                    ?.let { it.backdropUrl ?: it.posterUrl }
                    ?: snapshot.content.hero.backdropUrl
                    ?: snapshot.content.hero.posterUrl
                if (!artworkUrl.isNullOrBlank()) {
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                    if (com.aliflix.app.ui.launch.AliflixLaunchGate.isLaunching()) {
                        kotlinx.coroutines.delay(500)
                    }
                    val loader = coil.Coil.imageLoader(this@AliflixApplication)
                    loader.enqueue(
                        com.aliflix.app.ui.ambientArtworkImageRequest(this@AliflixApplication, artworkUrl),
                    )
                    loader.enqueue(
                        coil.request.ImageRequest.Builder(this@AliflixApplication)
                            .data(artworkUrl)
                            .crossfade(false)
                            .build(),
                    )
                }
            }
        }
    }
    val accountScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    val playbackProviderRepository by lazy { com.aliflix.app.data.PlaybackProviderRepository(this) }
    val recommendationStore by lazy { com.aliflix.app.recommendation.RecommendationStore(this) }
    val accountServices by lazy {
        com.aliflix.app.account.createAccountServices(this, libraryStore, playbackProviderRepository,
            playbackProgressStore, recommendationStore, accountScope)
    }
    val libraryStore by lazy { com.aliflix.app.data.LibraryStore(this) }
    val playbackProgressStore by lazy { com.aliflix.app.data.PlaybackProgressStore(this) }
    val playerSettingsStore by lazy { com.aliflix.app.player.PlayerSettingsStore(this) }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .memoryCache {
            MemoryCache.Builder(this)
                .maxSizePercent(0.25)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(cacheDir, "image_cache"))
                .maxSizeBytes(150L * 1024L * 1024L)
                .build()
        }
        .okHttpClient {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
        .respectCacheHeaders(false)
        .crossfade(200)
        .build()
    override fun onCreate() {
        super.onCreate()
        com.aliflix.app.ui.launch.AliflixLaunchGate.armColdLaunch()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                unregisterActivityLifecycleCallbacks(this)
                if (activity !is MainActivity) {
                    com.aliflix.app.ui.launch.AliflixLaunchGate.markComplete()
                }
            }

            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        runCatching {
            System.setProperty("java.net.preferIPv4Stack", "true")
            System.setProperty("java.net.preferIPv6Addresses", "false")
        }
        // Pre-warm logo geometry and home snapshot immediately; defer secondary classloads/stores past 0.85s
        // so active launch frames are never CPU-starved on constrained 2-core devices.
        startupIoScope.launch { runCatching { com.aliflix.app.ui.common.AliflixLogoGeometry.load(resources) } }
        startupIoScope.launch { runCatching { initialHomeSnapshot.start() } }
        startupIoScope.launch {
            runCatching { com.aliflix.app.player.NetworkPlaybackProfile.current(this@AliflixApplication) }
            runCatching { com.aliflix.app.player.ProviderHealthTracker.initialize(this@AliflixApplication) }
        }
        startupIoScope.launch {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            if (com.aliflix.app.ui.launch.AliflixLaunchGate.isLaunching()) {
                kotlinx.coroutines.delay(850)
            }
            for (name in listOf(
                "com.aliflix.app.ui.AliflixAppKt",
                "com.aliflix.app.ui.HomeScreenKt",
                "com.aliflix.app.ui.CinematicBackdropKt",
                "com.aliflix.app.ui.MobilePinnedFiltersKt",
                "androidx.compose.material3.ScaffoldKt",
                "androidx.compose.foundation.lazy.LazyListState",
                "androidx.compose.foundation.lazy.grid.LazyGridState",
                "androidx.compose.foundation.lazy.layout.LazyLayoutItemAnimator",
                "androidx.compose.animation.AnimatedContentKt",
                "androidx.compose.animation.EnterExitTransitionKt",
                "androidx.compose.foundation.pager.PagerKt",
            )) {
                runCatching { Class.forName(name, false, classLoader) }
            }
            runCatching { coil.Coil.imageLoader(this@AliflixApplication) }
            runCatching { playbackProviderRepository }
            runCatching { recommendationStore }
            runCatching { libraryStore }
            runCatching { playbackProgressStore }
        }
        if (!BuildConfig.DEBUG) return

        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .detectCustomSlowCalls()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectLeakedRegistrationObjects()
                .penaltyLog()
                .build(),
        )
    }
}
