package com.aliflix.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.IdentityHashMap
import kotlin.math.roundToLong

enum class NetworkTier {
    SLOW,
    MODERATE,
    FAST,
}

data class NetworkPlaybackConfig(
    val tier: NetworkTier,
    val maxRaceParallelism: Int,
    val maxWebViewResolvers: Int,
    val staggerDelayMs: Long,
    val httpConnectTimeoutMs: Int,
    val httpReadTimeoutMs: Int,
    val validationTimeoutMs: Long,
    val initialBitrateEstimateBps: Long,
    val detailPreloadMaxSources: Int,
    val detailPreloadAllowWebView: Boolean,
    val deferBackgroundWarmups: Boolean,
    val downloadDiscoveryParallelism: Int,
)

/**
 * Classifies live network quality from Android link capabilities plus observed
 * HTTP TTFB and segment transfer throughput so slow ISPs behind fast Wi-Fi
 * receive slow-connection optimizations without throttling fast connections.
 */
object NetworkPlaybackProfile {
    private val SLOW_CONFIG = NetworkPlaybackConfig(
        tier = NetworkTier.SLOW,
        maxRaceParallelism = 2,
        maxWebViewResolvers = 1,
        staggerDelayMs = 600L,
        httpConnectTimeoutMs = 8_000,
        httpReadTimeoutMs = 12_000,
        validationTimeoutMs = 18_000L,
        initialBitrateEstimateBps = 800_000L,
        detailPreloadMaxSources = 1,
        detailPreloadAllowWebView = false,
        deferBackgroundWarmups = true,
        downloadDiscoveryParallelism = 2,
    )

    private val MODERATE_CONFIG = NetworkPlaybackConfig(
        tier = NetworkTier.MODERATE,
        maxRaceParallelism = 3,
        maxWebViewResolvers = 2,
        staggerDelayMs = 300L,
        httpConnectTimeoutMs = 6_000,
        httpReadTimeoutMs = 8_000,
        validationTimeoutMs = 14_000L,
        initialBitrateEstimateBps = 2_500_000L,
        detailPreloadMaxSources = 2,
        detailPreloadAllowWebView = true,
        deferBackgroundWarmups = false,
        downloadDiscoveryParallelism = 3,
    )

    private val FAST_CONFIG = NetworkPlaybackConfig(
        tier = NetworkTier.FAST,
        maxRaceParallelism = 4,
        maxWebViewResolvers = 3,
        staggerDelayMs = 150L,
        httpConnectTimeoutMs = 4_000,
        httpReadTimeoutMs = 5_000,
        validationTimeoutMs = 10_000L,
        initialBitrateEstimateBps = 8_000_000L,
        detailPreloadMaxSources = 4,
        detailPreloadAllowWebView = true,
        deferBackgroundWarmups = false,
        downloadDiscoveryParallelism = 4,
    )

    @VisibleForTesting
    @Volatile
    internal var forcedTier: NetworkTier? = null

    @Volatile private var observedBandwidthBps: Long? = null
    @Volatile private var observedRttMs: Long? = null
    @Volatile private var lastKnownConfig: NetworkPlaybackConfig = FAST_CONFIG
    @Volatile private var callbackRegistered = false
    private val callbackLock = Any()

    fun configFor(tier: NetworkTier): NetworkPlaybackConfig = when (tier) {
        NetworkTier.SLOW -> SLOW_CONFIG
        NetworkTier.MODERATE -> MODERATE_CONFIG
        NetworkTier.FAST -> FAST_CONFIG
    }

    internal fun classifyTier(
        observedBandwidthBps: Long?,
        observedRttMs: Long?,
        linkDownstreamKbps: Int,
        isMetered: Boolean,
        hasWifiOrEthernet: Boolean,
    ): NetworkTier {
        forcedTier?.let { return it }
        if (observedBandwidthBps != null && observedBandwidthBps < 2_500_000L) return NetworkTier.SLOW
        if (observedRttMs != null && observedRttMs > 900L) return NetworkTier.SLOW
        if (linkDownstreamKbps in 1..2_999) return NetworkTier.SLOW
        if (isMetered && !hasWifiOrEthernet && (observedBandwidthBps == null || observedBandwidthBps < 4_000_000L)) {
            return NetworkTier.SLOW
        }
        val moderateObservedBandwidth = observedBandwidthBps != null && observedBandwidthBps <= 8_000_000L
        val moderateObservedRtt = observedRttMs != null && observedRttMs > 400L
        val moderateLink = linkDownstreamKbps in 3_000..12_000
        val meteredWifiUnproven = isMetered && (observedBandwidthBps == null || observedBandwidthBps < 8_000_000L)
        if (moderateObservedBandwidth || moderateObservedRtt || moderateLink || meteredWifiUnproven) {
            return NetworkTier.MODERATE
        }
        return NetworkTier.FAST
    }

    @Synchronized
    fun recordTransfer(bytes: Long, durationMs: Long) {
        if (bytes < 32_768L || durationMs < 20L) return
        val sampleBps = ((bytes * 8_000L) / durationMs).coerceIn(10_000L, 500_000_000L)
        val previous = observedBandwidthBps
        observedBandwidthBps = if (previous == null) sampleBps else (previous * 0.65 + sampleBps * 0.35).roundToLong()
    }

    @Synchronized
    fun recordRtt(rttMs: Long) {
        if (rttMs !in 1L..30_000L) return
        val previous = observedRttMs
        observedRttMs = if (previous == null) rttMs else (previous * 0.65 + rttMs * 0.35).roundToLong()
    }

    @Synchronized
    fun resetObservations() {
        observedBandwidthBps = null
        observedRttMs = null
        lastKnownConfig = FAST_CONFIG
    }

    fun current(context: Context? = null): NetworkPlaybackConfig {
        forcedTier?.let { return configFor(it) }
        if (context != null) {
            ensureInitialized(context.applicationContext)
            val capabilities = runCatching {
                val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                manager?.getNetworkCapabilities(manager.activeNetwork)
            }.getOrNull()
            if (capabilities != null) {
                val downstream = capabilities.linkDownstreamBandwidthKbps
                val isMetered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val hasWifiOrEthernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val tier = classifyTier(
                    observedBandwidthBps = observedBandwidthBps,
                    observedRttMs = observedRttMs,
                    linkDownstreamKbps = downstream,
                    isMetered = isMetered,
                    hasWifiOrEthernet = hasWifiOrEthernet,
                )
                return configFor(tier).also { lastKnownConfig = it }
            }
        }
        val bw = observedBandwidthBps
        val rtt = observedRttMs
        if (bw != null || rtt != null) {
            val tier = classifyTier(
                observedBandwidthBps = bw,
                observedRttMs = rtt,
                linkDownstreamKbps = 0,
                isMetered = false,
                hasWifiOrEthernet = true,
            )
            return configFor(tier).also { lastKnownConfig = it }
        }
        return lastKnownConfig
    }

    internal fun ensureInitialized(appContext: Context) {
        ProviderHealthTracker.initialize(appContext)
        if (callbackRegistered) return
        synchronized(callbackLock) {
            if (callbackRegistered) return
            callbackRegistered = true
            runCatching {
                val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
                manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        resetObservations()
                        ProviderHealthTracker.resetCooldowns()
                    }

                    override fun onLost(network: Network) {
                        resetObservations()
                    }
                })
            }
        }
    }

    private class TransferSample(val initializingNs: Long, var startNs: Long = 0L, var bytes: Long = 0L)
    private val activeTransfers = IdentityHashMap<DataSpec, TransferSample>(32)

    @androidx.annotation.OptIn(UnstableApi::class)
    fun transferListener(): TransferListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (!isNetwork) return
            synchronized(activeTransfers) {
                if (activeTransfers.size >= 128) activeTransfers.clear()
                activeTransfers[dataSpec] = TransferSample(System.nanoTime())
            }
        }

        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (!isNetwork) return
            val now = System.nanoTime()
            val ttfbMs = synchronized(activeTransfers) {
                val sample = activeTransfers[dataSpec]
                    ?: TransferSample(now).also {
                        if (activeTransfers.size >= 128) activeTransfers.clear()
                        activeTransfers[dataSpec] = it
                    }
                sample.startNs = now
                ((now - sample.initializingNs) / 1_000_000L).takeIf { sample.initializingNs in 1 until now }
            }
            if (ttfbMs != null) recordRtt(ttfbMs)
        }

        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (!isNetwork || bytesTransferred <= 0) return
            synchronized(activeTransfers) {
                activeTransfers[dataSpec]?.let { it.bytes += bytesTransferred }
            }
        }

        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (!isNetwork) return
            val finished = synchronized(activeTransfers) { activeTransfers.remove(dataSpec) } ?: return
            if (finished.startNs <= 0L) return
            val durationMs = (System.nanoTime() - finished.startNs) / 1_000_000L
            recordTransfer(finished.bytes, durationMs)
        }
    }
}
