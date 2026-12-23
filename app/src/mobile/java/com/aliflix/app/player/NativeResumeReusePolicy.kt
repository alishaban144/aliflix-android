package com.aliflix.app.player

import androidx.media3.common.Player
import com.aliflix.app.model.PlaybackSelection

internal fun shouldReusePlaybackSession(
    serviceActive: Boolean,
    releasing: Boolean,
    hasStreamUrl: Boolean,
    hasRequest: Boolean,
    activeSelection: PlaybackSelection?,
    incomingSelection: PlaybackSelection,
    hasActiveScene: Boolean,
    hasIncomingScene: Boolean,
    explicitProvider: Boolean,
    hasPlayerError: Boolean,
    playbackState: Int,
): Boolean {
    if (!serviceActive || releasing || !hasStreamUrl || !hasRequest || activeSelection == null) return false
    if (hasActiveScene || hasIncomingScene || explicitProvider || hasPlayerError) return false
    if (playbackState != Player.STATE_READY && playbackState != Player.STATE_BUFFERING) return false
    return mobileSameContent(activeSelection, incomingSelection)
}
