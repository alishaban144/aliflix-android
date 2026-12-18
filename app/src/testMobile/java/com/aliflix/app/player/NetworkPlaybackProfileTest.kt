package com.aliflix.app.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPlaybackProfileTest {
    @After
    fun tearDown() {
        NetworkPlaybackProfile.forcedTier = null
        NetworkPlaybackProfile.resetObservations()
        ProviderHealthTracker.clearAll()
    }

    @Test
    fun unmeteredHighLinkWithoutSlowObservationsClassifiesAsFast() {
        val tier = NetworkPlaybackProfile.classifyTier(
            observedBandwidthBps = null,
            observedRttMs = null,
            linkDownstreamKbps = 120_000,
            isMetered = false,
            hasWifiOrEthernet = true,
        )
        assertEquals(NetworkTier.FAST, tier)
    }

    @Test
    fun slowIspBehindFastWifiClassifiesAsSlow() {
        val lowThroughputTier = NetworkPlaybackProfile.classifyTier(
            observedBandwidthBps = 1_200_000L,
            observedRttMs = 120L,
            linkDownstreamKbps = 300_000,
            isMetered = false,
            hasWifiOrEthernet = true,
        )
        assertEquals(NetworkTier.SLOW, lowThroughputTier)

        val highRttTier = NetworkPlaybackProfile.classifyTier(
            observedBandwidthBps = 12_000_000L,
            observedRttMs = 1_200L,
            linkDownstreamKbps = 300_000,
            isMetered = false,
            hasWifiOrEthernet = true,
        )
        assertEquals(NetworkTier.SLOW, highRttTier)
    }

    @Test
    fun moderateThroughputOrMeteredCellularClassifiesExpectedTier() {
        val moderate = NetworkPlaybackProfile.classifyTier(
            observedBandwidthBps = 5_000_000L,
            observedRttMs = 180L,
            linkDownstreamKbps = 80_000,
            isMetered = false,
            hasWifiOrEthernet = true,
        )
        assertEquals(NetworkTier.MODERATE, moderate)

        val unprovenCellular = NetworkPlaybackProfile.classifyTier(
            observedBandwidthBps = null,
            observedRttMs = null,
            linkDownstreamKbps = 25_000,
            isMetered = true,
            hasWifiOrEthernet = false,
        )
        assertEquals(NetworkTier.SLOW, unprovenCellular)
    }

    @Test
    fun liveTransferAndRttObservationsAdaptCurrentConfigAndResetCleanly() {
        assertEquals(NetworkTier.FAST, NetworkPlaybackProfile.current().tier)

        NetworkPlaybackProfile.recordTransfer(bytes = 64_000L, durationMs = 1_000L)
        NetworkPlaybackProfile.recordRtt(1_100L)

        val slow = NetworkPlaybackProfile.current()
        assertEquals(NetworkTier.SLOW, slow.tier)
        assertEquals(1, slow.maxWebViewResolvers)
        assertEquals(2, slow.maxRaceParallelism)
        assertFalse(slow.detailPreloadAllowWebView)
        assertTrue(slow.deferBackgroundWarmups)

        NetworkPlaybackProfile.resetObservations()
        assertEquals(NetworkTier.FAST, NetworkPlaybackProfile.current().tier)
    }

    @Test
    fun forcedTierOverridesConfigAndSlowAdaptsTimeoutsSafely() {
        val fast = NetworkPlaybackProfile.configFor(NetworkTier.FAST)
        val moderate = NetworkPlaybackProfile.configFor(NetworkTier.MODERATE)
        val slow = NetworkPlaybackProfile.configFor(NetworkTier.SLOW)

        assertTrue(slow.httpConnectTimeoutMs > fast.httpConnectTimeoutMs)
        assertTrue(slow.httpReadTimeoutMs > fast.httpReadTimeoutMs)
        assertTrue(slow.validationTimeoutMs > fast.validationTimeoutMs)
        assertTrue(slow.staggerDelayMs > moderate.staggerDelayMs)
        assertEquals(4, fast.maxRaceParallelism)
        assertEquals(3, fast.maxWebViewResolvers)
        assertTrue(fast.detailPreloadAllowWebView)
        assertFalse(fast.deferBackgroundWarmups)

        NetworkPlaybackProfile.forcedTier = NetworkTier.SLOW
        assertEquals(NetworkTier.SLOW, NetworkPlaybackProfile.current().tier)
        NetworkPlaybackProfile.forcedTier = NetworkTier.MODERATE
        assertEquals(NetworkTier.MODERATE, NetworkPlaybackProfile.current().tier)
    }
}
