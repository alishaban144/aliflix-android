package com.aliflix.app.player

import androidx.media3.common.Player
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeResumeReusePolicyTest {
    private val movie = Media(id = 27205, type = MediaType.MOVIE, title = "Inception", year = "2010")
    private val show = Media(id = 70523, type = MediaType.TV, title = "Dark", year = "2017")
    private val flixerMovie = PlaybackSelection(movie, source = PlaybackSource(MobilePlaybackProvider.FLIXER, "https://flixer.gd"))
    private val cinejoyMovie = PlaybackSelection(movie, source = PlaybackSource(PlaybackProviderId.CINEJOY, "https://cinejoy.pk"))
    private val darkS1E1 = PlaybackSelection(show, seasonNumber = 1, episodeNumber = 1, source = PlaybackSource(MobilePlaybackProvider.FLIXER, "https://flixer.gd"))
    private val darkS1E2 = PlaybackSelection(show, seasonNumber = 1, episodeNumber = 2, source = PlaybackSource(MobilePlaybackProvider.FLIXER, "https://flixer.gd"))

    @Test fun reusesSameMovieAcrossFallbackProvider() {
        assertTrue(
            shouldReusePlaybackSession(
                serviceActive = true,
                releasing = false,
                hasStreamUrl = true,
                hasRequest = true,
                activeSelection = cinejoyMovie,
                incomingSelection = flixerMovie,
                hasActiveScene = false,
                hasIncomingScene = false,
                explicitProvider = false,
                hasPlayerError = false,
                playbackState = Player.STATE_READY,
            ),
        )
    }

    @Test fun rejectsReuseForExplicitProviderDifferentEpisodeSceneOrError() {
        assertFalse(
            shouldReusePlaybackSession(
                true, false, true, true, cinejoyMovie, flixerMovie,
                false, false, explicitProvider = true, hasPlayerError = false, Player.STATE_READY,
            ),
        )
        assertFalse(
            shouldReusePlaybackSession(
                true, false, true, true, darkS1E1, darkS1E2,
                false, false, false, false, Player.STATE_READY,
            ),
        )
        assertFalse(
            shouldReusePlaybackSession(
                true, false, true, true, flixerMovie, flixerMovie,
                false, hasIncomingScene = true, false, false, Player.STATE_READY,
            ),
        )
        assertFalse(
            shouldReusePlaybackSession(
                true, false, true, true, flixerMovie, flixerMovie,
                false, false, false, hasPlayerError = true, Player.STATE_READY,
            ),
        )
        assertFalse(
            shouldReusePlaybackSession(
                true, false, true, true, flixerMovie, flixerMovie,
                false, false, false, false, Player.STATE_IDLE,
            ),
        )
        assertFalse(
            shouldReusePlaybackSession(
                true, releasing = true, true, true, flixerMovie, flixerMovie,
                false, false, false, false, Player.STATE_READY,
            ),
        )
    }
}
