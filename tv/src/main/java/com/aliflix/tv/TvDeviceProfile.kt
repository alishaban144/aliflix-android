package com.aliflix.tv

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Hardware-aware rendering and decoding profile tuned for slow/low-RAM Android TV devices
 * (1–1.5 GB RAM sticks, weak Mali GPUs, Cortex-A53/A35) as well as modern 4K boxes.
 */
data class TvDeviceProfile(
    val isConstrainedTv: Boolean,
    val coilMemoryPercent: Double,
    val coilDiskBytes: Long,
    val posterTmdbSize: String,
    val landscapeTmdbSize: String,
    val heroTmdbSize: String,
    val heroDebounceMs: Long,
    val webViewConcurrency: Int,
) {
    companion object {
        @Volatile private var cached: TvDeviceProfile? = null

        fun get(context: Context): TvDeviceProfile = cached ?: synchronized(this) {
            cached ?: compute(context.applicationContext).also { cached = it }
        }

        private fun compute(context: Context): TvDeviceProfile {
            val am = context.getSystemService(ActivityManager::class.java)
            val lowRam = am?.isLowRamDevice == true
            val memoryClass = am?.memoryClass ?: 128
            val cores = Runtime.getRuntime().availableProcessors()
            val constrained = lowRam || memoryClass <= 192 || cores <= 4 || Build.VERSION.SDK_INT <= 30
            val singleWebView = lowRam || memoryClass <= 128 || (am?.let { info ->
                val memory = ActivityManager.MemoryInfo()
                info.getMemoryInfo(memory)
                memory.totalMem < 1_300L * 1024 * 1024
            } == true)
            return if (constrained) {
                TvDeviceProfile(
                    isConstrainedTv = true,
                    coilMemoryPercent = if (singleWebView) 0.08 else 0.12,
                    coilDiskBytes = 50L * 1024L * 1024L,
                    posterTmdbSize = "w185",
                    landscapeTmdbSize = "w300",
                    heroTmdbSize = "w780",
                    heroDebounceMs = 300L,
                    webViewConcurrency = if (singleWebView) 1 else 2,
                )
            } else {
                TvDeviceProfile(
                    isConstrainedTv = false,
                    coilMemoryPercent = 0.20,
                    coilDiskBytes = 80L * 1024L * 1024L,
                    posterTmdbSize = "w342",
                    landscapeTmdbSize = "w500",
                    heroTmdbSize = "w1280",
                    heroDebounceMs = 220L,
                    webViewConcurrency = 2,
                )
            }
        }
    }
}
