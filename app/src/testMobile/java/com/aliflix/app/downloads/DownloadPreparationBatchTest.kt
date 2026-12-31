@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.aliflix.app.downloads

import androidx.media3.common.StreamKey
import com.aliflix.app.model.*
import com.aliflix.app.player.NativePlaybackRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class DownloadPreparationBatchTest {
    @Test fun serienstreamIsTheFirstSeriesDownloadSource() {
        val dark = selection(1)
        val order = downloadProviderOrder(dark)
        assertEquals(MobilePlaybackProvider.SERIENSTREAM, order.first())
        assertEquals(1, order.count { it == PlaybackProviderId.CINEJOY })
    }

    @Test fun selectedAudioKeysRetainVideoAndSubtitlesAndCanKeepEveryTrack() {
        val quality = DownloadQuality("1080p", 1080, 100, true,
            listOf(StreamKey(0, 1), StreamKey(1, 0), StreamKey(2, 2)), "audio")
        val tracks = (0..3).map { DownloadAudioTrack("Track ${it + 1}", null, "audio", it) }
        assertEquals(listOf(StreamKey(0, 1), StreamKey(1, 3), StreamKey(2, 2)),
            downloadStreamKeys(quality, tracks, 3))
        assertEquals(listOf(StreamKey(0, 1)) + tracks.map { StreamKey(1, it.index) } + StreamKey(2, 2),
            downloadStreamKeys(quality, tracks, -1))
        assertEquals(quality.keys, downloadStreamKeys(quality, tracks, null))
    }

    private val source = PlaybackSource(PlaybackProviderId.MOVIEPIRE, "https://selected.example")
    private fun selection(episode: Int, season: Int = 2, id: Int = 1396) =
        PlaybackSelection(Media(id, MediaType.TV, "Series"), season, episode, "Episode $episode")
    private fun items(count: Int) = (1..count).map { "$it" to selection(it) }
    private fun request(selection: PlaybackSelection, language: String = "en") = NativePlaybackRequest(
        "https://media.example/${selection.media.id}/${selection.seasonNumber}/${selection.episodeNumber}.m3u8",
        "application/x-mpegURL", "https://selected.example", "test", "", selection.episodeTitle.orEmpty(), 0, false,
        subtitleLanguage = language)
    private fun prepared(selection: PlaybackSelection, language: String = "en", server: String = "Vid") =
        PreparedDownload(selection, request(selection, language), listOf(DownloadQuality("720p", 720, 100, true,
            listOf(StreamKey(0, selection.episodeNumber ?: 0)))), false, server)
    private fun inspected(selection: PlaybackSelection, request: NativePlaybackRequest, language: String) =
        prepared(selection, language).copy(playback = request)

    @Test fun discoversOnceThenPinsExactSourceAndServerWithFourConcurrentEpisodeInspections() = runTest {
        var discoveries = 0
        var active = 0
        var peak = 0
        val calls = mutableListOf<PlaybackSelection>()
        val inspectedUrls = mutableListOf<String>()
        val results = mutableMapOf<String, PreparedDownload>()
        val gate = CompletableDeferred<Unit>()
        val job = async {
            prepareDownloadBatchInternal(items(10), "en", emptyMap(),
                discover = { discoveries++; prepared(it.copy(source = source)) },
                resolvePinned = { episode, server ->
                    assertEquals(source, episode.source)
                    assertEquals("Vid", server)
                    calls += episode
                    active++
                    peak = maxOf(peak, active)
                    request(episode)
                },
                inspect = { episode, request, language ->
                    inspectedUrls += request.url
                    gate.await()
                    active--
                    inspected(episode, request, language)
                },
                onPrepared = { key, value -> results[key] = value }, onError = { _, error -> fail(error) })
        }
        runCurrent()
        assertEquals(1, discoveries)
        assertEquals(4, calls.size)
        assertEquals(4, active)
        assertEquals(setOf("1"), results.keys)
        gate.complete(Unit)
        job.await()
        assertEquals(4, peak)
        assertEquals((2..10).toList(), calls.map { it.episodeNumber })
        assertEquals(9, inspectedUrls.distinct().size)
        assertEquals(10, results.size)
        assertEquals(10, results.values.map { it.playback.url }.distinct().size)
        assertEquals(10, results.values.map { it.qualities.single().keys }.distinct().size)
        assertTrue(results.values.all { it.server == "Vid" && it.selection.source == source })
    }

    @Test fun discoveryFailureIsReportedForEveryItemWithoutRepeatedDiscovery() = runTest {
        var discoveries = 0
        val errors = mutableMapOf<String, String>()
        prepareDownloadBatchInternal(items(7), "en", emptyMap(),
            discover = { discoveries++; error("No playable provider") },
            resolvePinned = { _, _ -> error("Must not resolve") }, inspect = ::inspected,
            onPrepared = { _, _ -> fail() }, onError = { key, error -> errors[key] = error })
        assertEquals(1, discoveries)
        assertEquals(7, errors.size)
        assertTrue(errors.values.all { it.contains("No playable provider") && it.contains("Retry") })
    }

    @Test fun individualFailuresFallBackWithoutChangingTheBatchAnchorOrStoppingSiblings() = runTest {
        var discoveries = 0
        val resolved = mutableListOf<Int?>()
        val results = mutableMapOf<String, PreparedDownload>()
        val errors = mutableMapOf<String, String>()
        prepareDownloadBatchInternal(items(6), "en", emptyMap(),
            discover = { discoveries++; prepared(it.copy(source = source)) },
            resolvePinned = { episode, server ->
                assertEquals(source, episode.source)
                assertEquals("Vid", server)
                resolved += episode.episodeNumber
                when (episode.episodeNumber) {
                    2 -> error("Server missing")
                    4 -> withTimeout(10) { delay(20) }
                }
                request(episode)
            },
            inspect = { episode, request, language ->
                if (episode.episodeNumber == 3) error("Invalid manifest")
                inspected(episode, request, language)
            },
            onPrepared = { key, value -> results[key] = value }, onError = { key, error -> errors[key] = error })
        assertEquals(4, discoveries)
        assertEquals((2..6).toSet(), resolved.toSet())
        assertEquals((1..6).map { it.toString() }.toSet(), results.keys)
        assertTrue(errors.isEmpty())
        assertTrue(results.values.all { it.server == "Vid" })
    }

    @Test fun cachedUnselectedAnchorIsReusedForRetryWithoutDiscovery() = runTest {
        val anchor = prepared(selection(1).copy(source = source), server = "Mist - HD")
        val results = mutableListOf<PreparedDownload>()
        prepareDownloadBatchInternal(listOf("3" to selection(3)), "en", mapOf("1" to anchor),
            discover = { error("Must reuse anchor") },
            resolvePinned = { episode, server ->
                assertEquals(source, episode.source)
                assertEquals("Mist - HD", server)
                assertEquals(3, episode.episodeNumber)
                request(episode)
            }, inspect = ::inspected,
            onPrepared = { _, value -> results += value }, onError = { _, error -> fail(error) })
        assertEquals("Mist - HD", results.single().server)
        assertNotEquals(anchor.playback.url, results.single().playback.url)
    }

    @Test fun languageChangeReinspectsEachCachedRequestWithoutResolvingOrSharingStreamKeys() = runTest {
        val cached = items(3).associate { (key, episode) ->
            val item = prepared(episode.copy(source = source))
            key to item.copy(playback = item.playback.copy(subtitlesVtt = "old subtitles", preferEmbeddedSubtitles = true))
        }
        val results = mutableMapOf<String, PreparedDownload>()
        var inspections = 0
        prepareDownloadBatchInternal(items(3), "fr", cached,
            discover = { error("Must not discover") }, resolvePinned = { _, _ -> error("Must not resolve") },
            inspect = { episode, request, language ->
                inspections++
                val original = cached.getValue("${episode.episodeNumber}")
                assertEquals(original.playback.url, request.url)
                assertEquals(original.playback.cookie, request.cookie)
                assertEquals(source, episode.source)
                assertEquals("fr", request.subtitleLanguage)
                assertEquals("", request.subtitlesVtt)
                assertFalse(request.preferEmbeddedSubtitles)
                inspected(episode, request, language).copy(qualities = listOf(DownloadQuality("720p", 720, 100, true,
                    listOf(StreamKey(0, episode.episodeNumber!!), StreamKey(2, episode.episodeNumber!!)))))
            }, onPrepared = { key, value -> results[key] = value }, onError = { _, error -> fail(error) })
        assertEquals(3, inspections)
        assertEquals(3, results.values.map { it.qualities.single().keys }.distinct().size)
        assertTrue(results.values.all { it.server == "Vid" && it.playback.subtitleLanguage == "fr" })
        assertTrue(cached.values.all { it.playback.subtitleLanguage == "en" })
    }

    @Test fun unchangedLanguageReturnsCachedSuccessWithoutInspection() = runTest {
        val cached = prepared(selection(1).copy(source = source))
        var result: PreparedDownload? = null
        prepareDownloadBatchInternal(items(1), "EN", mapOf("1" to cached),
            discover = { error("Must not discover") }, resolvePinned = { _, _ -> error("Must not resolve") },
            inspect = { _, _, _ -> error("Must not inspect") },
            onPrepared = { _, value -> result = value }, onError = { _, error -> fail(error) })
        assertSame(cached, result)
    }

    @Test fun rejectsOtherMediaSeasonEpisodeAndStaleSourceCacheEntries() = runTest {
        val stale = source.copy(baseUrl = "https://old.example")
        val cached = mapOf(
            "1" to prepared(selection(9).copy(source = stale)),
            "other-season" to prepared(selection(1, season = 3).copy(source = source)),
            "other-media" to prepared(selection(1, id = 999).copy(source = source)),
            "old-source" to prepared(selection(1).copy(source = stale)))
        var discoveries = 0
        prepareDownloadBatchInternal(items(2), "en", cached,
            discover = { assertEquals(1, it.episodeNumber); discoveries++; prepared(it.copy(source = source)) },
            resolvePinned = { episode, _ -> assertEquals(source, episode.source); request(episode) },
            inspect = ::inspected, sourceIsCurrent = { it.source != stale },
            onPrepared = { _, _ -> }, onError = { _, error -> fail(error) })
        assertEquals(1, discoveries)
    }

    @Test fun mismatchedEpisodeCacheMayAnchorButCannotSupplyAnotherEpisodesRequest() = runTest {
        val cached = prepared(selection(9).copy(source = source))
        var resolved = 0
        prepareDownloadBatchInternal(items(1), "en", mapOf("1" to cached),
            discover = { error("Must reuse same-season anchor") },
            resolvePinned = { episode, _ -> resolved++; assertEquals(1, episode.episodeNumber); request(episode) },
            inspect = ::inspected,
            onPrepared = { _, value -> assertNotEquals(cached.playback.url, value.playback.url) },
            onError = { _, error -> fail(error) })
        assertEquals(1, resolved)
    }

    @Test fun languageInspectionFailureKeepsOtherCachedEpisodesAndDoesNotResolve() = runTest {
        val cached = items(2).associate { (key, episode) -> key to prepared(episode.copy(source = source)) }
        val errors = mutableListOf<String>()
        val successes = mutableListOf<String>()
        prepareDownloadBatchInternal(items(2), "fr", cached,
            discover = { error("Must not discover") }, resolvePinned = { _, _ -> error("Must not resolve") },
            inspect = { episode, request, language ->
                if (episode.episodeNumber == 1) error("Expired manifest")
                inspected(episode, request, language)
            }, onPrepared = { key, _ -> successes += key }, onError = { key, _ -> errors += key })
        assertEquals(listOf("1"), errors)
        assertEquals(listOf("2"), successes)
    }

    @Test fun parentCancellationStopsFourActiveWorkersAndQueuedItemsWithoutErrors() = runTest {
        var active = 0
        var released = 0
        var resolved = 0
        var errors = 0
        val job = launch {
            prepareDownloadBatchInternal(items(10), "en", emptyMap(),
                discover = { prepared(it.copy(source = source)) },
                resolvePinned = { _, _ ->
                    resolved++; active++
                    try { awaitCancellation() } finally { active--; released++ }
                }, inspect = ::inspected, onPrepared = { _, _ -> }, onError = { _, _ -> errors++ })
        }
        runCurrent()
        assertEquals(4, active)
        job.cancelAndJoin()
        assertEquals(4, resolved)
        assertEquals(4, released)
        assertEquals(0, active)
        assertEquals(0, errors)
    }

    @Test fun cancellationDuringDiscoveryPropagatesWithoutPerItemErrors() = runTest {
        var cancelled = false
        try {
            prepareDownloadBatchInternal(items(3), "en", emptyMap(),
                discover = { throw CancellationException("Stopped") },
                resolvePinned = { _, _ -> error("Must not resolve") }, inspect = ::inspected,
                onPrepared = { _, _ -> fail() }, onError = { _, _ -> fail() })
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
    }

    @Test fun workerCancellationPropagatesToBatchRatherThanBeingSilentlyJoined() = runTest {
        var cancelled = false
        try {
            prepareDownloadBatchInternal(items(3), "en", emptyMap(),
                discover = { prepared(it.copy(source = source)) },
                resolvePinned = { _, _ -> throw CancellationException("Stopped") }, inspect = ::inspected,
                onPrepared = { _, _ -> }, onError = { _, _ -> fail() })
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
    }

    @Test fun callerTimeoutRemainsCancellationRatherThanPerItemFailure() = runTest {
        var cancelled = false
        try {
            withTimeout(10) {
                prepareDownloadBatchInternal(items(3), "en", emptyMap(),
                    discover = { delay(20); prepared(it.copy(source = source)) },
                    resolvePinned = { _, _ -> error("Must not resolve") }, inspect = ::inspected,
                    onPrepared = { _, _ -> fail() }, onError = { _, _ -> fail() })
            }
        } catch (_: TimeoutCancellationException) { cancelled = true }
        assertTrue(cancelled)
    }
    @Test fun unavailableFlixerEpisodeAutomaticallyDiscoversAnotherSource() = runTest {
        val first = prepared(selection(1).copy(source = PlaybackSource(MobilePlaybackProvider.FLIXER))).copy(server = "Flixer")
        var discoveryCount = 0
        val results = mutableMapOf<String, PreparedDownload>()
        prepareDownloadBatchInternal(items(2), "en", mapOf("1" to first),
            discover = { discoveryCount++; prepared(it.copy(source = source)) },
            resolvePinned = { _, _ -> error("Episode unavailable on Flixer") },
            inspect = ::inspected, onPrepared = { key, value -> results[key] = value }, onError = { _, error -> fail(error) })
        assertEquals(1, discoveryCount)
        assertEquals(MobilePlaybackProvider.FLIXER, results.getValue("1").selection.source.identity)
        assertEquals(source, results.getValue("2").selection.source)
    }

    @Test fun downloadSubtitleFallbackSkipsBrokenAndWrongLanguageCandidates() = runTest {
        fun track(id: String) = com.aliflix.app.player.SubtitleTrack(
            id = id,
            languageCode = "EN",
            languageName = "English",
            releaseName = "Release $id",
            fileName = "$id.srt",
            hearingImpaired = false,
            format = "srt",
            fps = null,
            downloadToken = id,
        )
        val candidates = listOf(track("fails"), track("wrong-lang"), track("good"), track("unused"))
        val attempted = mutableListOf<String>()
        val vtt = resolveDownloadSubtitleVtt(candidates, "EN", maxCandidates = 5, perCandidateTimeoutMs = 1_000L) { t ->
            attempted += t.id
            when (t.id) {
                "fails" -> error("503 upstream")
                "wrong-lang" -> listOf(
                    com.aliflix.app.player.SubtitleCue(1.0, 3.0, "مرحبا بكم في هذا الفيلم الرائع"),
                    com.aliflix.app.player.SubtitleCue(4.0, 6.0, "هذه ترجمة عربية وليست إنجليزية"),
                )
                "good" -> listOf(
                    com.aliflix.app.player.SubtitleCue(1.0, 3.0, "We have to go right now before it gets dark."),
                    com.aliflix.app.player.SubtitleCue(4.0, 6.0, "Wait for me at the corner of the street."),
                )
                else -> emptyList()
            }
        }
        assertNotNull(vtt)
        assertTrue(vtt!!.contains("We have to go right now"))
        assertEquals(listOf("fails", "wrong-lang", "good"), attempted)

        val none = resolveDownloadSubtitleVtt(listOf(track("fails")), "EN", maxCandidates = 5, perCandidateTimeoutMs = 1_000L) {
            error("unavailable")
        }
        assertNull(none)
    }

    @Test fun strictDownloadDiscoveryDefersFinishedUntilRelaxedAudioFallbackCompletes() = runTest {
        val updates = mutableListOf<DownloadDiscovery>()
        val calls = mutableListOf<Pair<String, Boolean>>()
        val vixSelection = PlaybackSelection(Media(14024, MediaType.MOVIE, "Raise Your Voice", originalLanguage = "en"),
            source = PlaybackSource(MobilePlaybackProvider.VIXSRC))
        val vixPrepared = PreparedDownload(
            selection = vixSelection,
            playback = request(vixSelection),
            qualities = listOf(DownloadQuality("720p", 720, 100, true, listOf(StreamKey(0, 0)))),
            hasOriginalSubtitles = false,
            server = "VixSrc",
        )
        val result = discoverDownloadWithAudioFallback(
            routes = listOf("Flixer", "VixSrc"),
            strictAudio = true,
            stopAtFirst = false,
            budgetMs = 10_000L,
            onUpdate = updates::add,
        ) { route, strict ->
            calls += route to strict
            when (route) {
                "Flixer" -> error("404 unavailable")
                "VixSrc" -> if (strict) {
                    throw com.aliflix.app.player.DirectAudioLanguageMismatchException(MobilePlaybackProvider.VIXSRC, "en")
                } else vixPrepared
                else -> error("unexpected")
            }
        }
        assertEquals(listOf("Flixer" to true, "VixSrc" to true, "VixSrc" to false), calls)
        assertTrue(result.finished)
        assertEquals(1, result.options.size)
        // Must never flash finished=true with empty options while relaxed fallback is pending.
        assertFalse(updates.any { it.finished && it.options.isEmpty() })
        assertTrue(updates.last().finished && updates.last().options.size == 1)

        // When a strict English source succeeds, relaxed pass must NOT run.
        val strictCalls = mutableListOf<Pair<String, Boolean>>()
        val strictWin = discoverDownloadWithAudioFallback(
            routes = listOf("Flixer", "VixSrc"),
            strictAudio = true,
            stopAtFirst = true,
            budgetMs = 10_000L,
        ) { route, strict ->
            strictCalls += route to strict
            when (route) {
                "VixSrc" -> throw com.aliflix.app.player.DirectAudioLanguageMismatchException(MobilePlaybackProvider.VIXSRC, "en")
                "Flixer" -> vixPrepared.copy(server = "Flixer")
                else -> error("unexpected")
            }
        }
        assertEquals("Flixer", strictWin.options.single().source.server)
        assertTrue(strictCalls.none { !it.second })
    }

    @Test fun progressTickerRunsOnlyForUnpausedActiveDownloads() {
        assertFalse(shouldRunDownloadProgressTicker(downloadsPaused = false, states = emptyList()))
        assertFalse(shouldRunDownloadProgressTicker(downloadsPaused = false, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_COMPLETED)))
        assertFalse(shouldRunDownloadProgressTicker(downloadsPaused = false, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_STOPPED)))
        assertFalse(shouldRunDownloadProgressTicker(downloadsPaused = false, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_FAILED)))
        assertFalse(shouldRunDownloadProgressTicker(downloadsPaused = true, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING)))
        assertTrue(shouldRunDownloadProgressTicker(downloadsPaused = false, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING)))
        assertTrue(shouldRunDownloadProgressTicker(downloadsPaused = false, states = listOf(androidx.media3.exoplayer.offline.Download.STATE_RESTARTING)))
    }

    @Test fun expiredDownloadUrlDetectionHandlesFlagsTokenExpiryAgeAndLocalUrls() {
        val now = 1_750_000_000_000L
        val nowSec = now / 1_000L
        // Explicit flaggedExpired always refreshes.
        assertTrue(isDownloadUrlLikelyExpired("https://cdn.example/video.m3u8", now, flaggedExpired = true, nowMs = now))
        // Past or within 60s safety margin of exp= token refreshes immediately.
        assertTrue(isDownloadUrlLikelyExpired("https://cdn.example/video.m3u8?exp=${nowSec + 30}", now, flaggedExpired = false, nowMs = now))
        // Fresh future token + recent startTime does NOT refresh.
        assertFalse(isDownloadUrlLikelyExpired("https://cdn.example/video.m3u8?exp=${nowSec + 3600}", now - 60_000L, flaggedExpired = false, nowMs = now))
        // Age beyond 20m refreshes even without explicit exp= query param.
        assertTrue(isDownloadUrlLikelyExpired("https://cdn.example/video.m3u8", now - 21 * 60_000L, flaggedExpired = false, nowMs = now))
        // Local loopback / non-HTTP URLs never trigger expired-link refresh unless explicitly flagged.
        assertFalse(isDownloadUrlLikelyExpired("http://127.0.0.1:8080/video.m3u8", now - 60 * 60_000L, flaggedExpired = false, nowMs = now))
        assertFalse(isDownloadUrlLikelyExpired("file:///sdcard/video.mp4", now - 60 * 60_000L, flaggedExpired = false, nowMs = now))
        assertEquals(1080, parseDownloadQualityHeight("1080p HD"))
        assertEquals(720, parseDownloadQualityHeight("720p · VOE"))
        assertEquals(0, parseDownloadQualityHeight("Auto"))
    }

}
