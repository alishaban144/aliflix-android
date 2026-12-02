package com.aliflix.app.downloads

import android.app.Activity
import android.content.Context
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.Episode
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.player.NativePlaybackLauncher
import com.aliflix.app.player.NativePlaybackRequest
import com.aliflix.app.player.nativeJson

internal object LocalMediaPlaybackBridge {
    fun buildPlaybackRequest(
        context: Context,
        entry: LocalVideoEntry,
        startFromBeginning: Boolean = false,
    ): NativePlaybackRequest {
        val appContext = context.applicationContext
        val media = entry.resolvedMedia()
        val videoStore = LocalVideoStore.get(appContext)
        val siblings = if (entry.effectiveMediaType == MediaType.TV) {
            videoStore.siblingEpisodesFor(entry.id).mapNotNull { sibling ->
                val season = sibling.seasonNumber ?: return@mapNotNull null
                val number = sibling.episodeNumber ?: return@mapNotNull null
                Episode(
                    seasonNumber = season,
                    number = number,
                    title = sibling.episodeTitleHint.ifBlank { "Episode $number" },
                    runtime = formatLocalDuration(sibling.durationMs),
                )
            }
        } else {
            emptyList()
        }

        val selection = PlaybackSelection(
            media = media,
            seasonNumber = if (media.type == MediaType.TV) entry.seasonNumber ?: 1 else null,
            episodeNumber = if (media.type == MediaType.TV) entry.episodeNumber ?: 1 else null,
            episodeTitle = entry.episodeTitleHint.takeIf(String::isNotBlank),
            availableEpisodes = siblings,
            source = PlaybackSource.ramoflix(),
        )

        val resumeMs = if (startFromBeginning) {
            0L
        } else {
            resolveResumePositionMs(appContext, entry, selection)
        }

        val subtitleStore = LocalSubtitleStore.get(appContext)
        val uploaded = subtitleStore.subtitlesFor(selection, entry.id).firstOrNull()
        val uploadedVtt = uploaded?.let { subtitleStore.readVtt(it.id) }.orEmpty()

        return NativePlaybackRequest(
            url = entry.uri,
            mimeType = entry.mimeType,
            referer = "",
            userAgent = "",
            cookie = "",
            title = entry.displayTitle,
            positionMs = resumeMs,
            playing = true,
            subtitlesVtt = uploadedVtt,
            selectionJson = selection.nativeJson(),
            subtitleLanguage = uploaded?.languageCode?.lowercase() ?: "en",
            subtitleLabel = uploaded?.displayName ?: "Aliflix subtitles",
            preferEmbeddedSubtitles = uploadedVtt.isBlank(),
            localMediaId = entry.id,
            localThumbnailPath = entry.thumbnailPath.orEmpty(),
            localFileName = entry.displayName,
            localFileSize = entry.sizeBytes,
        )
    }

    fun launchLocalVideo(
        activity: Activity,
        entry: LocalVideoEntry,
        startFromBeginning: Boolean = false,
    ): Boolean {
        if (!LocalVideoStore.isLocalUriReadable(activity, entry.uri)) {
            return false
        }
        val app = activity.application as? AliflixApplication
        if (startFromBeginning) {
            LocalVideoStore.get(activity).startOver(entry.id)
        }
        val matched = entry.matchedMedia?.takeIf { it.id > 0 }
        if (matched != null) {
            app?.libraryStore?.markPlayed(matched)
        }
        val request = buildPlaybackRequest(activity, entry, startFromBeginning)
        NativePlaybackLauncher.launch(activity, request)
        return true
    }

    fun buildNextEpisodeRequest(
        context: Context,
        currentLocalMediaId: String,
        seasonNumber: Int,
        episodeNumber: Int,
    ): NativePlaybackRequest? {
        val next = LocalVideoStore.get(context).findSiblingEpisode(currentLocalMediaId, seasonNumber, episodeNumber)
            ?: return null
        if (!LocalVideoStore.isLocalUriReadable(context, next.uri)) return null
        return buildPlaybackRequest(context, next, startFromBeginning = false)
    }

    private fun resolveResumePositionMs(
        appContext: Context,
        entry: LocalVideoEntry,
        selection: PlaybackSelection,
    ): Long {
        val localProgress = entry.progress?.takeIf { it.resumeEligible }
        val appProgress = (appContext as? AliflixApplication)
            ?.takeIf { selection.media.id > 0 }
            ?.playbackProgressStore
            ?.progressFor(selection)
            ?.takeIf { it.resumeEligible }

        return when {
            localProgress != null && appProgress != null -> {
                if (appProgress.updatedAtMillis > localProgress.updatedAtMs) {
                    (appProgress.positionSeconds * 1000.0).toLong()
                } else {
                    localProgress.positionMs
                }
            }
            localProgress != null -> localProgress.positionMs
            appProgress != null -> (appProgress.positionSeconds * 1000.0).toLong()
            else -> 0L
        }.coerceAtLeast(0L)
    }
}
