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

        val preferredLangCode = com.aliflix.app.data.PlaybackProviderRepository(appContext)
            .preferences.value.preferredSubtitleLanguage.code.lowercase()
        val subtitleStore = LocalSubtitleStore.get(appContext)
        val uploaded = subtitleStore.subtitlesFor(selection, entry.id).firstOrNull {
            com.aliflix.app.player.canonicalSubtitleLanguageCode(it.languageCode).equals(preferredLangCode, ignoreCase = true)
        } ?: subtitleStore.subtitlesFor(selection, entry.id).firstOrNull()
        var resolvedVtt = uploaded?.let { subtitleStore.readVtt(it.id) }.orEmpty()
        var resolvedLang = uploaded?.languageCode?.lowercase().orEmpty()
        var resolvedLabel = uploaded?.displayName.orEmpty()
        if (resolvedVtt.isBlank()) {
            findSiblingSidecarSubtitle(entry.uri, preferredLangCode)?.let { (vtt, lang, label) ->
                resolvedVtt = vtt
                resolvedLang = lang
                resolvedLabel = label
            }
        }

        return NativePlaybackRequest(
            url = entry.uri,
            mimeType = entry.mimeType,
            referer = "",
            userAgent = "",
            cookie = "",
            title = entry.displayTitle,
            positionMs = resumeMs,
            playing = true,
            subtitlesVtt = resolvedVtt,
            selectionJson = selection.nativeJson(),
            subtitleLanguage = resolvedLang.ifBlank { preferredLangCode },
            subtitleLabel = resolvedLabel.ifBlank { "Aliflix subtitles" },
            preferEmbeddedSubtitles = resolvedVtt.isBlank(),
            localMediaId = entry.id,
            localThumbnailPath = entry.thumbnailPath.orEmpty(),
            localFileName = entry.displayName,
            localFileSize = entry.sizeBytes,
        )
    }

    private fun findSiblingSidecarSubtitle(videoUri: String, preferredLangCode: String): Triple<String, String, String>? = runCatching {
        val parsed = android.net.Uri.parse(videoUri)
        if (!parsed.scheme.equals("file", ignoreCase = true)) return null
        val videoFile = parsed.path?.let { java.io.File(it) }?.takeIf(java.io.File::isFile) ?: return null
        val dir = videoFile.parentFile?.takeIf(java.io.File::isDirectory) ?: return null
        val stem = videoFile.nameWithoutExtension
        val exts = setOf("srt", "vtt", "ass", "ssa")
        val candidates = dir.listFiles().orEmpty().filter { file ->
            file.isFile &&
                file.extension.lowercase() in exts &&
                file.length() in 16L..(4 * 1024 * 1024L) &&
                file.nameWithoutExtension.startsWith(stem, ignoreCase = true)
        }
        if (candidates.isEmpty()) return null
        val chosen = candidates.sortedWith(
            compareByDescending<java.io.File> { file ->
                val suffix = file.nameWithoutExtension.removePrefix(stem).trim('.', '_', '-', ' ')
                suffix.isNotBlank() && com.aliflix.app.player.canonicalSubtitleLanguageCode(suffix).equals(preferredLangCode, true)
            }.thenByDescending { it.nameWithoutExtension.equals(stem, ignoreCase = true) }
                .thenBy { it.name.contains("forced", ignoreCase = true) },
        ).first()
        val suffix = chosen.nameWithoutExtension.removePrefix(stem).trim('.', '_', '-', ' ')
        val langCode = suffix.takeIf { it.isNotBlank() }?.let {
            com.aliflix.app.player.canonicalSubtitleLanguageCode(it).takeIf { code -> code.length == 2 }
        } ?: preferredLangCode.uppercase()
        val decoded = com.aliflix.app.player.decodeMobileSubtitleText(chosen.readBytes(), langCode)
        val cues = if (chosen.extension.lowercase() in setOf("ass", "ssa")) {
            com.aliflix.app.player.parseAssSubtitleCues(decoded)
        } else {
            com.aliflix.app.player.parseTimedTextSubtitleCues(decoded)
        }
        if (cues.isEmpty()) return null
        val vtt = com.aliflix.app.player.nativeSubtitlesVtt(
            org.json.JSONArray().apply {
                cues.forEach { put(org.json.JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) }
            }.toString(),
            0.0,
        )
        Triple(vtt, langCode.lowercase(), chosen.name)
    }.getOrNull()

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
