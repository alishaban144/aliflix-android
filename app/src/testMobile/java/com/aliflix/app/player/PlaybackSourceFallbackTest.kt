package com.aliflix.app.player

import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

class PlaybackSourceFallbackTest {
    @Test fun onlyTransientConnectionsQualifyForProviderRefresh() {
        assertTrue(refreshablePlaybackFailure(java.net.SocketTimeoutException(), resolvedStream = false))
        assertTrue(refreshablePlaybackFailure(IllegalStateException(java.net.UnknownHostException()), resolvedStream = true))
        assertFalse(refreshablePlaybackFailure(java.net.UnknownHostException(), resolvedStream = false))
        assertFalse(refreshablePlaybackFailure(NoNativeServersException(), resolvedStream = false))
        assertFalse(refreshablePlaybackFailure(IllegalArgumentException("Video identity mismatch"), resolvedStream = true))
    }

    @Test fun officialWatchPageBelongsToTheCorrectArrival() {
        val arrival = Media(247620, MediaType.MOVIE, "Arrival", year = "2013")
        assertEquals("https://www.anthillfilms.com/watch/arrival", officialPlaybackLink(PlaybackSelection(arrival))?.url)
        assertNull(officialPlaybackLink(PlaybackSelection(arrival.copy(id = 329865, year = "2016"))))
        assertNull(officialPlaybackLink(PlaybackSelection(arrival.copy(type = MediaType.TV))))
    }

    @Test fun officialWatchPageForTheExchangeUsesTheSeriesIdentity() {
        val exchange = Media(218184, MediaType.TV, "The Exchange", year = "2023")
        val official = OfficialPlaybackLink("Netflix", "https://www.netflix.com/title/81455844")
        assertEquals(official, officialPlaybackLink(PlaybackSelection(exchange, 1, 1)))
        assertNull(officialPlaybackLink(PlaybackSelection(exchange.copy(type = MediaType.MOVIE))))
        assertNull(officialPlaybackLink(PlaybackSelection(exchange.copy(id = 1))))
    }

    @Test fun shorterSameNamedFilmRejectsAFeatureLengthStream() {
        val selected = PlaybackSelection(Media(247620, MediaType.MOVIE, "Arrival", year = "2013", runtime = "35 min"))
        val range = requireNotNull(nativeDurationRange(selected))
        verifyNativeDuration(2_100_000, range)
        assertThrows(IllegalStateException::class.java) { verifyNativeDuration(6_982_976, range) }
        assertNull(nativeDurationRange(selected.copy(media = selected.media.copy(runtime = ""))))
        val tvEp = PlaybackSelection(Media(66840, MediaType.TV, "Babylon Berlin", year = "2017", runtime = "45 min"), 1, 2)
        val tvRange = requireNotNull(nativeDurationRange(tvEp))
        verifyNativeDuration(45 * 60_000L, tvRange)
        assertThrows(IllegalStateException::class.java) { verifyNativeDuration(26 * 60_000L, tvRange) }
        assertEquals(105L, parseRuntimeMinutes("1h 45m"))
        assertEquals(45L, parseRuntimeMinutes("45m"))
    }
    @Test fun alternateSourcesPreferTheRightCatalogueAndPreserveContent() {
        val movie = Media(550, MediaType.MOVIE, "Fight Club")
        val series = Media(1396, MediaType.TV, "Breaking Bad")
        val anime = Media(21, MediaType.TV, "One Piece", genres = listOf("Animation"), originalLanguage = "ja")
        val active = PlaybackSource(MobilePlaybackProvider.FLIXER)
        val preferred = PlaybackPreferences(generalProvider = PlaybackProviderId.CINEJOY)
        val cases = listOf(
            PlaybackSelection(movie, source = active) to MobilePlaybackProvider.FILMO,
            PlaybackSelection(series, 2, 3, source = active) to MobilePlaybackProvider.SERIENSTREAM,
            PlaybackSelection(anime, 4, 8, source = active) to MobilePlaybackProvider.ANIWORLD,
        )
        cases.forEach { (current, firstProvider) ->
            val candidates = alternativePlaybackSources(current, preferred)
            assertEquals(firstProvider, candidates.first().source.identity)
            assertTrue(candidates.none { it.source.identity == active.identity })
            assertTrue(candidates.all { it.copy(source = active) == current && it.source.identity.isAvailableFor(current.media) })
            if (current.media == anime) assertTrue(candidates.take(2).all { it.source.identity.isAnimeNative })
        }
    }

    @Test fun japaneseSeriesUseDedicatedSourcesEvenWithAGeneralProviderSaved() {
        val anime = Media(21, MediaType.TV, "One Piece", genres = listOf("Animation"), originalLanguage = "ja")
        val preferences = PlaybackPreferences(generalProvider = MobilePlaybackProvider.FLIXER)
        assertEquals(MobilePlaybackProvider.ANIWORLD, preferences.sourceFor(anime).identity)
        val old = PlaybackSelection(anime, 1, 243, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        assertEquals(listOf(MobilePlaybackProvider.ANIWORLD, PlaybackProviderId.MIRURO),
            initialPlaybackRace(playbackSourceFallbacks(old, preferences)).take(2).map { it.source.identity })
        assertEquals(PlaybackProviderId.CINEJOY, preferences.sourceFor(anime, PlaybackProviderId.CINEJOY).identity)
        assertEquals(MobilePlaybackProvider.SERIENSTREAM, preferences.sourceFor(anime.copy(originalLanguage = "en")).identity)
        assertEquals(MobilePlaybackProvider.SERIENSTREAM, preferences.sourceFor(anime.copy(genres = listOf("Drama"))).identity)
    }
    @Test fun otherSourcesFallBackWithoutChangingEpisodeIdentity() {
        val generalProviders = listOf(MobilePlaybackProvider.SERIENSTREAM, MobilePlaybackProvider.FLIXER, MobilePlaybackProvider.VIXSRC, MobilePlaybackProvider.PUNKFLIX, PlaybackProviderId.CINEJOY, PlaybackProviderId.RAMOFLIX, PlaybackProviderId.MOVIEPIRE, MobilePlaybackProvider.ARROWTV, MobilePlaybackProvider.ATLANTIC, MobilePlaybackProvider.MOVY, MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO)
        for (provider in (PlaybackProviderId.entries + MobilePlaybackProvider.entries)) {
            val preferences = PlaybackPreferences(moviepireBaseUrl = "https://moviepire.example")
            val episode = PlaybackSelection(Media(1396, MediaType.TV, "Breaking Bad"), 2, 3, "Bit by a Dead Bee",
                source = PlaybackSource(provider, "https://selected.example"))
            val choices = playbackSourceFallbacks(episode, preferences)
            assertEquals(episode, choices.first())
            // The selected source stays first, and every other general mirror is offered exactly once.
            assertEquals(
                (listOf(provider) + generalProviders.filter { it != provider }).toSet(),
                choices.map { it.source.identity }.toSet(),
            )
            choices.forEach {
                assertEquals(2, it.seasonNumber); assertEquals(3, it.episodeNumber)
                assertEquals(episode.media, it.media)
                assertEquals(playbackProgressKey(episode), playbackProgressKey(it))
                assertEquals("tv:1396:s2:e3", playbackProgressKey(it))
            }
            choices.drop(1).filter { it.source.identity == PlaybackProviderId.MOVIEPIRE }.forEach { assertEquals("https://moviepire.example", it.source.baseUrl) }
        }
    }
    @Test fun moviesShareProgressAcrossSourcesAndMirrors() {
        val movie = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"), source = PlaybackSource.ramoflix())
        assertEquals(setOf("movie:550"), playbackSourceFallbacks(movie, PlaybackPreferences()).map(::playbackProgressKey).toSet())
    }
    @Test fun cinejoyGetsALongerStartupBudgetThanOtherSources() {
        // CineJoy must boot its own bundle and answer its own API before it exposes a manifest.
        assertTrue(resolveBudgetMillis(PlaybackProviderId.CINEJOY) > resolveBudgetMillis(PlaybackProviderId.RAMOFLIX))
        assertTrue(resolveBudgetMillis(PlaybackProviderId.CINEJOY) > resolveBudgetMillis(PlaybackProviderId.MOVIEPIRE))
        // Every other provider keeps the established window.
        assertEquals(18_000, resolveBudgetMillis(PlaybackProviderId.RAMOFLIX))
        assertEquals(30_000, resolveBudgetMillis(MobilePlaybackProvider.ARROWTV))
        assertEquals(18_000, resolveBudgetMillis(PlaybackProviderId.MOVIEPIRE))
        assertEquals(10_000, resolveBudgetMillis(PlaybackProviderId.MIRURO))
        assertEquals(30_000, resolveBudgetMillis(MobilePlaybackProvider.ATLANTIC))
    }
    @Test fun japaneseAnimeRacesBothAnimeNativeSourcesBeforeGeneralMirrors() {
        val anime = Media(21, MediaType.TV, "One Piece", genres = listOf("Animation"), originalLanguage = "ja")
        assertTrue(PlaybackProviderId.MIRURO.isAvailableFor(anime))
        assertTrue(MobilePlaybackProvider.ANIWORLD.isAvailableFor(anime))
        assertFalse(PlaybackProviderId.MIRURO.isAvailableFor(Media(550, MediaType.MOVIE, "Fight Club", originalLanguage = "en")))
        val selection = PlaybackSelection(anime, 1, 243, "Episode 243", source = PlaybackSource(PlaybackProviderId.MIRURO))
        val choices = playbackSourceFallbacks(selection, PlaybackPreferences())
        assertEquals(PlaybackProviderId.MIRURO, choices.first().source.identity)
        assertTrue(choices.any { it.source.identity == MobilePlaybackProvider.FLIXER })
        assertEquals(listOf(PlaybackProviderId.MIRURO, MobilePlaybackProvider.ANIWORLD), initialPlaybackRace(choices).take(2).map { it.source.identity })
        assertEquals("https://www.miruro.tv/", choices.first().source.buildEntryUrl(anime))
        choices.forEach {
            assertEquals(anime, it.media)
            assertEquals("tv:21:s1:e243", playbackProgressKey(it))
        }
    }

    @Test fun cinejoyFailureTriesAllOtherProvidersAutomatically() {
        val selection = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"), source = PlaybackSource(PlaybackProviderId.CINEJOY))
        val candidates = playbackSourceFallbacks(selection, PlaybackPreferences())
        assertEquals(selection, candidates.first())
        assertEquals(MobilePlaybackProvider.FILMO, candidates[1].source.identity)
        assertTrue(candidates.size >= 7)
        assertEquals(candidates, initialPlaybackRace(candidates))
    }

    @Test fun newSourcesPreserveExactEpisodeRoutes() {
        val series = Media(615, MediaType.TV, "Futurama")
        assertEquals("https://www.movy.sc/tv/615/2/3?play=true", PlaybackSource(MobilePlaybackProvider.MOVY).buildEntryUrl(series, 2, 3))
        assertEquals("https://arrowtv.net/watch/tv/615?season=2&episode=3", PlaybackSource(MobilePlaybackProvider.ARROWTV).buildEntryUrl(series, 2, 3))
        val episode = PlaybackSelection(series, 2, 3, source = PlaybackSource(MobilePlaybackProvider.ARROWTV))
        val embeds = preferredNativeEmbeds(episode)
        assertEquals(5, embeds.size)
        assertEquals(episode.entryUrl, embeds.last().second)
        assertTrue(embeds.dropLast(1).all { it.second.contains("/tv/615/2/3") })
        assertTrue(embeds.map { it.second }.distinct().size == embeds.size)
        val movie = Media(550, MediaType.MOVIE, "Fight Club")
        assertEquals("https://www.movy.sc/movie/550?play=true", PlaybackSource(MobilePlaybackProvider.MOVY).buildEntryUrl(movie))
        assertEquals("https://arrowtv.net/watch/movie/550", PlaybackSource(MobilePlaybackProvider.ARROWTV).buildEntryUrl(movie))
    }

    @Test fun mobileSourcesSurviveNativeHandoffAndPreferenceRestore() {
        for (provider in MobilePlaybackProvider.entries) {
            val media = when(provider) {
                MobilePlaybackProvider.FILMO -> Media(550, MediaType.MOVIE, "Fight Club")
                MobilePlaybackProvider.ANIWORLD -> Media(73223, MediaType.TV, "Black Clover", originalLanguage="ja",genres=listOf("Animation"))
                else -> Media(615, MediaType.TV, "Futurama")
            }
            val preferences = PlaybackPreferences(generalProvider = PlaybackProvider.valueOf(provider.name))
            val selection = PlaybackSelection(media, 2, 3, "Episode three", source = preferences.sourceFor(media, provider))
            val restored = nativeSelection(selection.nativeJson())
            if(provider.supportsGeneralPlayback) assertEquals(provider, preferences.effectiveGeneralProvider)
            assertEquals(provider, restored.source.identity)
            assertNull(restored.source.provider)
            assertEquals(selection.key, restored.key)
            assertEquals(selection.entryUrl, restored.entryUrl)
            assertEquals(playbackProgressKey(selection), playbackProgressKey(restored))
        }
    }

    @Test fun providerRaceStartsTwoAttemptsAndCleansUpTheLoser() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var loserClosed = false
        val winner = withTimeout(2_000) {
            firstSuccessful(listOf(
                suspend {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally { loserClosed = true }
                },
                suspend { started.await(); "playable" },
            ), parallelism = 2)
        }
        assertEquals("playable", winner)
        assertTrue(loserClosed)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun failedPrimaryReleasesQueuedMirrorsWithoutAnotherDelay() = runTest {
        val selected = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"),
            source = PlaybackSource(PlaybackProviderId.CINEJOY))
        val sources = playbackSourceFallbacks(selected, PlaybackPreferences())
        val target = sources.last()
        val winner = racePlaybackSources(sources) { source ->
            if (source != target) throw NoNativeServersException()
            source
        }
        assertEquals(target, winner)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun priorityTimeoutCannotHideAFastAvailableMirror() = runTest {
        val selection=PlaybackSelection(Media(180,MediaType.MOVIE,"Minority Report"),source=PlaybackSource(MobilePlaybackProvider.FILMO))
        val candidates=initialPlaybackRace(playbackSourceFallbacks(selection,PlaybackPreferences()))
        assertEquals(selection,candidates.first())
        assertEquals(listOf(MobilePlaybackProvider.PUNKFLIX, MobilePlaybackProvider.VIXSRC, MobilePlaybackProvider.FLIXER),
            candidates.drop(1).take(3).map { it.source.identity })
        assertTrue(candidates.size>1)
        var cleaned=false
        val winner=withTimeout(10_000) {
            racePlaybackSources(candidates) { candidate ->
                if(candidate.source.identity==MobilePlaybackProvider.FILMO)try { awaitCancellation() } finally { cleaned=true }
                else candidate.source.identity.name
            }
        }
        assertNotEquals(MobilePlaybackProvider.FILMO.name,winner)
        assertTrue(cleaned)
    }

    @Test fun eligibleGermanFilmOCanWinWhileTheBackupResolves() = runTest {
        val movie = Media(424694, MediaType.MOVIE, "The Captain", originalLanguage = "de")
        val selection = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FILMO))
        val started = mutableListOf<PlaybackProvider>()
        val winner = racePlaybackSources(playbackSourceFallbacks(selection, PlaybackPreferences())) { candidate ->
            val provider = candidate.source.identity
            started.add(provider)
            if (provider == MobilePlaybackProvider.FILMO) delay(4_000)
            provider
        }
        assertEquals(MobilePlaybackProvider.FILMO, winner)
        assertEquals(MobilePlaybackProvider.FILMO, started.first())
        assertTrue(started.size > 1)
    }

    @Test fun germanOnlyFilmoCannotWinTheAutomaticCoralineRoute() = runTest {
        val coraline = Media(14836, MediaType.MOVIE, "Coraline", year = "2009", originalLanguage = "en")
        val selection = PlaybackSelection(coraline, source = PlaybackSource(MobilePlaybackProvider.FILMO))
        val german = NativePlaybackRequest("https://example.test/german.mp4", "video/mp4",
            "https://example.test/", "Aliflix", "", coraline.title, 0, false, sourceAudioLanguage = "de")
        assertFalse(acceptsAutomaticMovieAudio(selection, german))
        assertTrue(acceptsAutomaticMovieAudio(selection, german.copy(sourceAudioLanguage = "en-US")))
        val winner = withTimeout(1_000) {
            racePlaybackSources(playbackSourceFallbacks(selection, PlaybackPreferences())) { candidate ->
                check(acceptsAutomaticMovieAudio(candidate, german))
                candidate.source.identity
            }
        }
        assertNotEquals(MobilePlaybackProvider.FILMO, winner); val baseLegacy = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"), source = PlaybackSource(MobilePlaybackProvider.FLIXER)); listOf("DORABY", "ANIKURO").forEach { assertEquals(defaultGeneralPlaybackProvider(), nativeSelection(org.json.JSONObject(baseLegacy.nativeJson()).put("provider", it).toString()).source.identity) }
    }


    @Test fun nextProviderCyclesThroughEveryAvailableProviderWithoutPingPong() {
        val movie = Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004", originalLanguage = "en")
        val prefs = PlaybackPreferences()
        val state = MobileProviderCycleState()
        val key = playbackProgressKey(PlaybackSelection(movie))
        val total = playbackSourceFallbacks(PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER)), prefs).size
        val sequence = mutableListOf<PlaybackProvider>()
        var current = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        sequence.add(current.source.identity)
        repeat(total - 1) {
            val next = state.nextCandidates(current, prefs, key).first()
            assertFalse("Ping-pong repeated ${next.source.identity} in $sequence", next.source.identity in sequence)
            sequence.add(next.source.identity)
            current = next
            state.markVisited(key, current.source.identity)
        }
        assertEquals(total, sequence.distinct().size)
        val wrapped = state.nextCandidates(current, prefs, key)
        assertEquals(MobilePlaybackProvider.FLIXER, wrapped.first().source.identity)

        state.markUnavailable(key, MobilePlaybackProvider.FILMO)
        assertFalse(state.nextCandidates(current, prefs, key).any { it.source.identity == MobilePlaybackProvider.FILMO })

        val otherKey = "movie:169813"
        val other = PlaybackSelection(Media(169813, MediaType.MOVIE, "Short Term 12"), source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        assertTrue(state.nextCandidates(other, prefs, otherKey).any { it.source.identity == MobilePlaybackProvider.FILMO })
    }

    @Test fun nextProviderWrapsInStrictLruOrderWhenUnvisitedExhausted() {
        val movie = Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004", originalLanguage = "en")
        val prefs = PlaybackPreferences()
        val state = MobileProviderCycleState()
        val key = playbackProgressKey(PlaybackSelection(movie))
        val providerA = MobilePlaybackProvider.FLIXER
        val providerB = MobilePlaybackProvider.ATLANTIC
        val providerC = MobilePlaybackProvider.ARROWTV
        val selectionC = PlaybackSelection(movie, source = PlaybackSource(providerC))

        // Simulate having visited A -> B -> C in that order.
        state.markVisited(key, providerA)
        state.markVisited(key, providerB)
        state.markVisited(key, providerC)

        // All remaining unvisited providers fail on tap 3 while on C.
        val unvisited = state.unvisitedCandidates(selectionC, prefs, key)
        assertTrue(unvisited.isNotEmpty())
        unvisited.forEach { state.markUnavailable(key, it.source.identity) }

        // Same-tap fallback returns [A, B] in strict oldest-visited-first (LRU) order.
        assertTrue(state.unvisitedCandidates(selectionC, prefs, key).isEmpty())
        assertEquals(
            listOf(providerA, providerB),
            state.revisitCandidates(selectionC, prefs, key).map { it.source.identity },
        )

        // Full round-robin after wrap-around: C -> A -> B -> C -> A (never A <-> B ping-pong).
        val transitions = mutableListOf<PlaybackProvider>()
        var current = selectionC
        repeat(4) {
            val next = state.revisitCandidates(current, prefs, key).first()
            transitions.add(next.source.identity)
            current = next
            state.markVisited(key, current.source.identity)
        }
        assertEquals(listOf(providerA, providerB, providerC, providerA), transitions)
    }

    @Test fun singleRouteProvidersAndSilentStallRecoveryTrackRefreshOncePerProvider() {
        assertTrue(MobilePlaybackProvider.VIXSRC in SINGLE_ROUTE_PROVIDERS)
        assertTrue(MobilePlaybackProvider.PUNKFLIX in SINGLE_ROUTE_PROVIDERS)
        assertTrue(MobilePlaybackProvider.FLIXER in SINGLE_ROUTE_PROVIDERS)
        assertTrue(MobilePlaybackProvider.ATLANTIC in SINGLE_ROUTE_PROVIDERS)
        assertTrue(MobilePlaybackProvider.MOVY in SINGLE_ROUTE_PROVIDERS)

        assertTrue(shouldRefreshOnMidPlaybackRecovery("buffering_stall", null))
        assertTrue(shouldRefreshOnMidPlaybackRecovery("frozen_ready", null))
        assertTrue(shouldRefreshOnMidPlaybackRecovery("premature_ended", null))
        assertFalse(shouldRefreshOnMidPlaybackRecovery("error", null))

        val state = MobileProviderCycleState()
        val key = "movie:14024"
        assertTrue(state.consumeSameProviderRefresh(key, MobilePlaybackProvider.FLIXER))
        assertFalse(state.consumeSameProviderRefresh(key, MobilePlaybackProvider.FLIXER))
        assertTrue(state.consumeSameProviderRefresh(key, MobilePlaybackProvider.VIXSRC))

        // Sustained healthy playback resets refresh history for the same title.
        state.resetRefreshHistory(key)
        assertTrue(state.consumeSameProviderRefresh(key, MobilePlaybackProvider.FLIXER))

        // Switching to a different title resets refresh history automatically.
        assertTrue(state.consumeSameProviderRefresh("movie:550", MobilePlaybackProvider.FLIXER))
    }

    @Test fun midPlaybackRecoveryRefreshesOnceThenFailsOverAndResetsAfterHealthyPlayback() {
        val state = MobileProviderCycleState()
        val key = "movie:14024"

        // 1st silent buffering stall on single-route FLIXER refreshes the same provider once.
        val first = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = MobilePlaybackProvider.FLIXER,
            currentServer = "Flixer",
            reason = "buffering_stall",
            failure = null,
            recoveryAttemptIndex = 0,
        )
        assertEquals(MobilePlaybackProvider.FLIXER, first.refreshProvider)
        assertNull(first.addTriedServer)
        assertFalse(first.exhaustSingleRouteProvider)
        assertTrue(first.shouldPrepare)
        assertFalse(MobilePlaybackProvider.FLIXER in state.unavailableSnapshot())

        // 2nd immediate stall on FLIXER exhausts FLIXER and marks it unavailable so failover advances.
        val second = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = MobilePlaybackProvider.FLIXER,
            currentServer = "Flixer",
            reason = "buffering_stall",
            failure = null,
            recoveryAttemptIndex = 1,
        )
        assertNull(second.refreshProvider)
        assertEquals("Flixer", second.addTriedServer)
        assertTrue(second.exhaustSingleRouteProvider)
        assertTrue(second.shouldPrepare)
        assertTrue(MobilePlaybackProvider.FLIXER in state.unavailableSnapshot())

        // Multi-route provider (MOVIEPIRE) tries next server without exhausting the entire provider.
        val multi1 = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = PlaybackProviderId.MOVIEPIRE,
            currentServer = "Mist",
            reason = "frozen_ready",
            failure = null,
            recoveryAttemptIndex = 2,
        )
        assertEquals(PlaybackProviderId.MOVIEPIRE, multi1.refreshProvider)
        assertFalse(multi1.exhaustSingleRouteProvider)

        val multi2 = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = PlaybackProviderId.MOVIEPIRE,
            currentServer = "Mist",
            reason = "frozen_ready",
            failure = null,
            recoveryAttemptIndex = 3,
        )
        assertNull(multi2.refreshProvider)
        assertEquals("Mist", multi2.addTriedServer)
        assertFalse(multi2.exhaustSingleRouteProvider)
        assertFalse(PlaybackProviderId.MOVIEPIRE in state.unavailableSnapshot())

        // Sustained healthy playback resets refresh history so a later token expiry refreshes cleanly.
        state.resetRefreshHistory(key)
        val afterHealthy = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = PlaybackProviderId.MOVIEPIRE,
            currentServer = "Peach",
            reason = "premature_ended",
            failure = null,
            recoveryAttemptIndex = 0,
        )
        assertEquals(PlaybackProviderId.MOVIEPIRE, afterHealthy.refreshProvider)
        assertTrue(afterHealthy.shouldPrepare)

        // Exceeding the 8-attempt cap cleanly reports exhausted playback.
        val capped = planMidPlaybackRecovery(
            providerCycle = state,
            contentKey = key,
            source = MobilePlaybackProvider.VIXSRC,
            currentServer = "VixSrc",
            reason = "error",
            failure = null,
            recoveryAttemptIndex = 8,
        )
        assertFalse(capped.shouldPrepare)
        assertTrue(capped.exhaustSingleRouteProvider)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun qualityGraceUpgrades720pTo1080pWithinWindowAndReturnsImmediatelyFor1080pOrUnknown() = runTest {
        // 1. 720p wins first, 1080p arrives at +200ms (< 650ms grace) -> upgrades to 1080p at 200ms.
        val t0 = testScheduler.currentTime
        val upgraded = firstSuccessfulWithQualityGrace<Pair<String, Int>>(
            candidates = listOf(
                suspend { delay(100); "fast-720" to 720 },
                suspend { delay(300); "hd-1080" to 1080 },
            ),
            parallelism = 2,
            graceWindowMs = 650L,
            qualityScore = { it.second },
        )
        assertEquals("hd-1080", upgraded.first)
        assertEquals(300L, testScheduler.currentTime - t0)

        // 2. 720p wins first, 1080p is too slow (1500ms > 650ms grace) -> settles on 720p at 750ms.
        val t1 = testScheduler.currentTime
        val settled = firstSuccessfulWithQualityGrace<Pair<String, Int>>(
            candidates = listOf(
                suspend { delay(100); "fast-720" to 720 },
                suspend { delay(1_500); "slow-1080" to 1080 },
            ),
            parallelism = 2,
            graceWindowMs = 650L,
            qualityScore = { it.second },
        )
        assertEquals("fast-720", settled.first)
        assertEquals(750L, testScheduler.currentTime - t1)

        // 3. 1080p wins first -> returns immediately (0ms grace added).
        val t2 = testScheduler.currentTime
        val instantHd = firstSuccessfulWithQualityGrace<Pair<String, Int>>(
            candidates = listOf(
                suspend { delay(100); "instant-1080" to 1080 },
                suspend { delay(1_500); "slow-2160" to 2160 },
            ),
            parallelism = 2,
            graceWindowMs = 650L,
            qualityScore = { it.second },
        )
        assertEquals("instant-1080", instantHd.first)
        assertEquals(100L, testScheduler.currentTime - t2)

        // 4. Unknown height (0) wins first -> returns immediately without waiting.
        val t3 = testScheduler.currentTime
        val instantUnknown = firstSuccessfulWithQualityGrace<Pair<String, Int>>(
            candidates = listOf(
                suspend { delay(100); "mp4-unknown" to 0 },
                suspend { delay(1_500); "slow-1080" to 1080 },
            ),
            parallelism = 2,
            graceWindowMs = 650L,
            qualityScore = { it.second },
        )
        assertEquals("mp4-unknown", instantUnknown.first)
        assertEquals(100L, testScheduler.currentTime - t3)

        // 5. Disabled grace (0ms) -> 720p returns immediately.
        val t4 = testScheduler.currentTime
        val noGrace = firstSuccessfulWithQualityGrace<Pair<String, Int>>(
            candidates = listOf(
                suspend { delay(100); "fast-720" to 720 },
                suspend { delay(200); "hd-1080" to 1080 },
            ),
            parallelism = 2,
            graceWindowMs = 0L,
            qualityScore = { it.second },
        )
        assertEquals("fast-720", noGrace.first)
        assertEquals(100L, testScheduler.currentTime - t4)
    }

    @Test fun cachedStreamHeightReadsObservedTracksRequestHintAndManifestCacheAndMovyBudgetIsCapped() {
        clearObservedStreamHeights()
        try {
            assertEquals(14_000L, resolveBudgetMillis(MobilePlaybackProvider.MOVY))

            val baseReq = NativePlaybackRequest(
                "https://cdn.example/stream/master.m3u8?token=abc", "application/x-mpegURL",
                "https://example.test/", "agent", "", "Test", 0, true,
            )
            assertEquals(0, cachedStreamHeight(baseReq))

            // Manifest cache fallback parses RESOLUTION=WxH.
            val masterBody = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720\nv720.m3u8\n"
            InMemoryManifestCache.shared.put(baseReq.url, baseReq.url, masterBody.toByteArray(), "application/vnd.apple.mpegurl")
            assertEquals(720, cachedStreamHeight(baseReq))

            // Explicit request hint takes precedence over manifest cache.
            assertEquals(1080, cachedStreamHeight(baseReq.copy(preferredVideoHeight = 1080)))

            // Observed Media3 track height matches across rotated tokens via normalized identity.
            rememberObservedStreamHeight("https://cdn.example/stream/master.m3u8?token=rotated", 2160)
            assertEquals(2160, cachedStreamHeight(baseReq))
        } finally {
            clearObservedStreamHeights()
        }
    }

    @Test fun multiTapCycleTracksVisitedCdnIdentitiesAcrossProvidersAndResetsOnWrap() {
        val state = MobileProviderCycleState()
        val movie = Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004", originalLanguage = "en")
        val prefs = PlaybackPreferences()
        val key = playbackProgressKey(PlaybackSelection(movie))
        val fileA1 = "https://bcdnt.hakunaymatata.com/resource/abc.mp4?sign=111&t=100"
        val fileA2 = "https://bcdnt.hakunaymatata.com/resource/abc.mp4?sign=222&t=999"
        val fileB = "https://cdn.flixer.test/hls/master.m3u8?token=xyz"

        // Start on ArrowTV (fileA1), switch to Flixer (fileB).
        state.markVisited(key, MobilePlaybackProvider.ARROWTV)
        state.markVisitedIdentity(key, fileA1)
        state.markVisited(key, MobilePlaybackProvider.FLIXER)
        state.markVisitedIdentity(key, fileB)

        // On tap 2, Atlantic serving rotated fileA2 must still match fileA1 as already visited!
        assertTrue(state.isVisitedIdentity(key, fileA2))
        assertTrue(state.isVisitedIdentity(key, fileB))
        state.markDuplicateCdn(key, MobilePlaybackProvider.ATLANTIC)

        // Atlantic is skipped during unvisited phase WITHOUT being permanently blacklisted as unavailable.
        val flixerSelection = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        assertFalse(state.unvisitedCandidates(flixerSelection, prefs, key).any { it.source.identity == MobilePlaybackProvider.ATLANTIC })
        assertFalse(MobilePlaybackProvider.ATLANTIC in state.unavailableSnapshot())

        // Wrap-around clears old visited identities and duplicate markers while preserving current active stream (fileB).
        state.resetDuplicateCdnForWrap(key, fileB)
        assertTrue(state.isVisitedIdentity(key, fileB))
        assertFalse(state.isVisitedIdentity(key, fileA2))
        assertTrue(state.unvisitedCandidates(flixerSelection, prefs, key).any { it.source.identity == MobilePlaybackProvider.ATLANTIC })
    }

    @Test fun filmoStartupLanguagePreservesForeignOriginalLanguages() {
        assertEquals("hi", filmoStartupLanguage(Media(20453, MediaType.MOVIE, "3 Idiots", year = "2009", originalLanguage = "hi")))
        assertEquals("fa", filmoStartupLanguage(Media(60243, MediaType.MOVIE, "A Separation", year = "2011", originalLanguage = "fa")))
        assertEquals("de", filmoStartupLanguage(Media(582, MediaType.MOVIE, "The Lives of Others", year = "2006", originalLanguage = "de")))
        assertEquals("ja", filmoStartupLanguage(Media(129, MediaType.MOVIE, "Spirited Away", year = "2001", originalLanguage = "ja")))
        assertEquals("en", filmoStartupLanguage(Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004", originalLanguage = "")))
        assertEquals("en", filmoStartupLanguage(Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004", originalLanguage = "und")))
    }
}
