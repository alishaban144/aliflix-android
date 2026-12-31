package com.aliflix.app.player

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHealthTrackerTest {
    @After
    fun tearDown() {
        NetworkPlaybackProfile.forcedTier = null
        NetworkPlaybackProfile.resetObservations()
        ProviderHealthTracker.clearAll()
    }

    @Test
    fun ewmaLatencyAndExponentialCooldownTrackRealFailuresOnly() {
        var now = 1_000L
        val store = ProviderHealthStore(InMemoryHealthStorage(), nowMs = { now })

        store.recordSuccess(MobilePlaybackProvider.ARROWTV, elapsedMs = 1_000L)
        store.recordSuccess(MobilePlaybackProvider.ARROWTV, elapsedMs = 2_000L)
        val afterSuccess = requireNotNull(store.snapshot(MobilePlaybackProvider.ARROWTV))
        assertEquals(2, afterSuccess.successes)
        assertEquals(1_350L, afterSuccess.ewmaMs)
        assertEquals(0, afterSuccess.consecutiveFailures)
        assertFalse(store.isInCooldown(MobilePlaybackProvider.ARROWTV))

        // First failure keeps provider eligible (no cooldown yet).
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = SocketTimeoutException("slow"))
        assertFalse(store.isInCooldown(MobilePlaybackProvider.ARROWTV))

        // Non-fault errors must not penalize provider health.
        val selection = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"))
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = ProviderItemUnavailable(MobilePlaybackProvider.ARROWTV))
        store.recordFailure(
            MobilePlaybackProvider.ARROWTV,
            error = SerienstreamVerificationRequired(selection, "https://serienstream.to/s", "en", "https://serienstream.to/r"),
        )
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = DirectAudioLanguageMismatchException(MobilePlaybackProvider.VIXSRC, "en"))
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = IllegalStateException("Requested soundtrack unavailable"))
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = CancellationException("race loser"))
        assertEquals(1, store.snapshot(MobilePlaybackProvider.ARROWTV)?.consecutiveFailures)
        assertFalse(store.isInCooldown(MobilePlaybackProvider.ARROWTV))

        // 2nd, 3rd, and 4th real failures apply 30s -> 120s -> 300s backoff.
        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = IllegalStateException("broken"))
        assertTrue(store.isInCooldown(MobilePlaybackProvider.ARROWTV))
        assertEquals(now + 30_000L, store.snapshot(MobilePlaybackProvider.ARROWTV)?.cooldownUntilMs)

        now += 30_000L
        assertFalse(store.isInCooldown(MobilePlaybackProvider.ARROWTV))

        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = IllegalStateException("broken 3"))
        assertEquals(now + 120_000L, store.snapshot(MobilePlaybackProvider.ARROWTV)?.cooldownUntilMs)

        store.recordFailure(MobilePlaybackProvider.ARROWTV, error = IllegalStateException("broken 4"))
        assertEquals(now + 300_000L, store.snapshot(MobilePlaybackProvider.ARROWTV)?.cooldownUntilMs)

        // Resetting cooldowns re-enables provider while keeping latency history.
        store.resetCooldowns()
        assertFalse(store.isInCooldown(MobilePlaybackProvider.ARROWTV))
        assertEquals(2, store.snapshot(MobilePlaybackProvider.ARROWTV)?.successes)
        assertEquals(1_350L, store.snapshot(MobilePlaybackProvider.ARROWTV)?.ewmaMs)
    }

    @Test
    fun slowTierRanksLightweightHttpFirstAndMovesCooledPrimaryDown() {
        var now = 10_000L
        val store = ProviderHealthStore(InMemoryHealthStorage(), nowMs = { now })
        val movie = Media(550, MediaType.MOVIE, "Fight Club")
        val prefs = PlaybackPreferences()
        val raw = playbackSourceFallbacks(
            PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER)),
            prefs,
        )

        val slowRanked = store.rankCandidates(raw, NetworkTier.SLOW)
        assertEquals(MobilePlaybackProvider.FLIXER, slowRanked.first().source.identity)
        val nonPrimaryTiers = slowRanked.drop(1).map { it.source.identity.resolutionTier() }
        assertEquals(nonPrimaryTiers.sortedBy { it.ordinal }, nonPrimaryTiers)

        // Two failures cool down FLIXER and demote it behind healthy alternatives.
        store.recordFailure(MobilePlaybackProvider.FLIXER, error = SocketTimeoutException("down 1"))
        store.recordFailure(MobilePlaybackProvider.FLIXER, error = SocketTimeoutException("down 2"))
        val afterCooldown = store.rankCandidates(raw, NetworkTier.FAST)
        assertFalse(afterCooldown.first().source.identity == MobilePlaybackProvider.FLIXER)
        assertEquals(MobilePlaybackProvider.FLIXER, afterCooldown.last().source.identity)
    }

    @Test
    fun fastTierOrdersAlternativesByObservedLatencyAndRanksServers() {
        val now = 20_000L
        val store = ProviderHealthStore(InMemoryHealthStorage(), nowMs = { now })
        val movie = Media(550, MediaType.MOVIE, "Fight Club")
        val raw = playbackSourceFallbacks(
            PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER)),
            PlaybackPreferences(),
        )

        store.recordSuccess(PlaybackProviderId.RAMOFLIX, elapsedMs = 3_500L)
        store.recordSuccess(MobilePlaybackProvider.ARROWTV, elapsedMs = 400L)

        val ranked = store.rankCandidates(raw, NetworkTier.FAST).map { it.source.identity }
        assertEquals(MobilePlaybackProvider.FLIXER, ranked.first())
        assertTrue(ranked.indexOf(MobilePlaybackProvider.ARROWTV) < ranked.indexOf(PlaybackProviderId.RAMOFLIX))

        // Server ranking inside a provider respects health + latency.
        store.recordSuccess(MobilePlaybackProvider.ARROWTV, server = "VidCine", elapsedMs = 450L)
        store.recordSuccess(MobilePlaybackProvider.ARROWTV, server = "Cinezo", elapsedMs = 2_000L)
        store.recordFailure(MobilePlaybackProvider.ARROWTV, server = "Cinezo", error = SocketTimeoutException("s1"))
        store.recordFailure(MobilePlaybackProvider.ARROWTV, server = "Cinezo", error = SocketTimeoutException("s2"))
        val rankedServers = store.rankServers(MobilePlaybackProvider.ARROWTV, listOf("Cinezo", "VidQueen", "VidCine"))
        assertEquals(listOf("VidCine", "VidQueen", "Cinezo"), rankedServers)
    }

    @Test
    fun cancelledWebViewResolverSlotNeverDeadlocksFutureResolvers() = runBlocking {
        assertEquals(0, WebViewResolverLimiter.activeCount())
        val entered = CompletableDeferred<Unit>()
        val holder = launch {
            WebViewResolverLimiter.withSlot(1) {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        entered.await()
        assertEquals(1, WebViewResolverLimiter.activeCount())

        holder.cancelAndJoin()
        assertEquals(0, WebViewResolverLimiter.activeCount())

        val nextResult = withTimeout(1_000L) {
            WebViewResolverLimiter.withSlot(1) { "acquired-cleanly" }
        }
        assertEquals("acquired-cleanly", nextResult)
        assertEquals(0, WebViewResolverLimiter.activeCount())
    }
}
