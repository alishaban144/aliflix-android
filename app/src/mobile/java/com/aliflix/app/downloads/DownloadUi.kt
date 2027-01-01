@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.aliflix.app.downloads

import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.common.AliflixSurface

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import kotlinx.coroutines.flow.StateFlow
import com.aliflix.app.AliflixApplication
import com.aliflix.app.BuildConfig
import com.aliflix.app.data.*
import com.aliflix.app.model.*
import com.aliflix.app.player.*
import com.aliflix.app.recommendation.RecommendationAiClient
import com.aliflix.app.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private fun SavedDownload.progressFraction(): Float? =
    percent.takeIf { it >= 0 }?.div(100f)?.coerceIn(0f, 1f)

private fun SavedDownload.statusLabel(): String = when (download.state) {
    Download.STATE_COMPLETED -> "Downloaded"
    Download.STATE_STOPPED -> if (download.stopReason == 2) "Storage full" else "Paused"
    Download.STATE_QUEUED -> "Queued"
    Download.STATE_REMOVING -> "Deleting"
    Download.STATE_RESTARTING -> "Restarting"
    Download.STATE_FAILED -> "Retry"
    else -> "Downloading"
}

private fun List<DownloadQuality>.totalSizeLabel(): String = when {
    isEmpty() || any { it.bytes <= 0 } -> "—"
    any { it.estimated } -> "≈ ${downloadSize(sumOf { it.bytes })}"
    else -> "${downloadSize(sumOf { it.bytes })}"
}

internal interface DownloadUiDependencies {
    val entries: StateFlow<List<SavedDownload>>
    val preferredTier: DownloadQualityTier
    val requestNotifications: Boolean get() = true
    suspend fun seasons(media: Media): List<Season>
    suspend fun episodes(media: Media, season: Int): List<Episode>
    suspend fun prepare(activity: ComponentActivity, host: FrameLayout, selections: List<Pair<String, PlaybackSelection>>,
        language: String, cached: Map<String, PreparedDownload>, onPrepared: (String, PreparedDownload) -> Unit,
        onError: (String, String) -> Unit)
    suspend fun discover(activity: ComponentActivity, host: FrameLayout, selection: PlaybackSelection,
        language: String, onUpdate: (DownloadDiscovery) -> Unit): PreparedDownload {
        var result: PreparedDownload? = null
        prepare(activity, host, listOf("${playbackProgressKey(selection)}:$language" to selection), language, emptyMap(), { _, value -> result = value }, { _, _ -> })
        return requireNotNull(result) { "No downloadable video found. Try again." }.also { item ->
            onUpdate(DownloadDiscovery(item.options.ifEmpty { item.qualities.map { DownloadOption(it, item) } }, true))
        }
    }
    suspend fun prepareTier(activity: ComponentActivity, host: FrameLayout, selections: List<Pair<String, PlaybackSelection>>,
        language: String, cached: Map<String, PreparedDownload>, option: DownloadOption, audio: String,
        onPrepared: (String, PreparedDownload) -> Unit, onError: (String, String) -> Unit, preferredTier: DownloadQualityTier? = null) =
        prepare(activity, host, selections, language, cached, onPrepared, onError)
    fun blockedIds(): Set<String>
    suspend fun enqueue(requests: List<DownloadRequest>)
    fun pause(id: String)
    fun resume(saved: SavedDownload)
    fun needsUrlRefresh(saved: SavedDownload): Boolean = false
    suspend fun refreshAndResume(activity: ComponentActivity, host: FrameLayout, saved: SavedDownload): Boolean = false
}

@Composable private fun rememberDownloadUiDependencies(): DownloadUiDependencies {
    val context = LocalContext.current
    val store = rememberDownloads()
    return remember(context, store) {
        val repository = MobileEpisodeRepository(context, RecommendationAiClient(BuildConfig.RECOMMENDATION_AI_BASE_URL))
        object : DownloadUiDependencies {
            override val entries = store.entries
            override val preferredTier get() = store.preferredTier
            override suspend fun seasons(media: Media) = repository.seasons(media.id)
            override suspend fun episodes(media: Media, season: Int) = repository.episodes(media.id, season)
            override suspend fun prepare(activity: ComponentActivity, host: FrameLayout, selections: List<Pair<String, PlaybackSelection>>,
                language: String, cached: Map<String, PreparedDownload>, onPrepared: (String, PreparedDownload) -> Unit,
                onError: (String, String) -> Unit) =
                prepareDownloadBatch(activity, host, selections, language, cached, onPrepared, onError)
            override suspend fun discover(activity: ComponentActivity, host: FrameLayout, selection: PlaybackSelection,
                language: String, onUpdate: (DownloadDiscovery) -> Unit) =
                prepareDownload(activity, host, selection, language, onUpdate, browseSources = true)
            override suspend fun prepareTier(activity: ComponentActivity, host: FrameLayout, selections: List<Pair<String, PlaybackSelection>>,
                language: String, cached: Map<String, PreparedDownload>, option: DownloadOption, audio: String,
                onPrepared: (String, PreparedDownload) -> Unit, onError: (String, String) -> Unit, preferredTier: DownloadQualityTier?) =
                prepareDownloadBatch(activity, host, selections, language, cached, onPrepared, onError, option, audio, preferredTier)
            override fun blockedIds(): Set<String> = entries.value.filter { it.download.state != Download.STATE_FAILED }.map { it.id }.toSet() +
                store.manager.currentDownloads.filter { it.state != Download.STATE_FAILED }.map { it.request.id }
            override suspend fun enqueue(requests: List<DownloadRequest>) = store.enqueue(requests)
            override fun pause(id: String) = store.pause(id)
            override fun resume(saved: SavedDownload) = store.resume(saved)
            override fun needsUrlRefresh(saved: SavedDownload): Boolean = store.needsUrlRefreshToResume(saved)
            override suspend fun refreshAndResume(activity: ComponentActivity, host: FrameLayout, saved: SavedDownload): Boolean {
                val refreshed = refreshExpiredDownloadRequest(activity, host, saved)
                store.enqueue(listOf(refreshed))
                return true
            }
        }
    }
}

@Composable internal fun DownloadButton(media: Media, episode: Episode? = null, compact: Boolean = false,
    dependencies: DownloadUiDependencies? = null) {
    val context = LocalContext.current
    val selection = PlaybackSelection(media, seasonNumber = episode?.seasonNumber, episodeNumber = episode?.number)
    val id = playbackProgressKey(selection)
    var open by remember(id) { mutableStateOf(false) }
    val assistantActivity=LocalActivity.current
    var assistantEpisode by remember(id){mutableStateOf<Episode?>(null)}
    LaunchedEffect(id) {
        val intent=assistantActivity?.intent
        if(intent?.getStringExtra("assistantDownloadKey")==media.key&&episode==null) {
            intent.removeExtra("assistantDownloadKey")
            val season=intent.getIntExtra("assistantDownloadSeason",0);val number=intent.getIntExtra("assistantDownloadEpisode",0)
            assistantEpisode=if(season>0&&number>0)Episode(season,number,"Episode $number")else null
            open=true
        }
    }
    var actionPending by remember(id) { mutableStateOf(false) }
    var refreshingLink by remember(id) { mutableStateOf(false) }
    val store = dependencies ?: rememberDownloadUiDependencies()
    val entries by store.entries.collectAsState()
    val seriesPicker = media.type == MediaType.TV && episode == null
    val saved = entries.firstOrNull { it.id == id && !seriesPicker }
    val state = saved?.download?.state
    val active = state in setOf(Download.STATE_DOWNLOADING, Download.STATE_QUEUED, Download.STATE_STOPPED, Download.STATE_RESTARTING)
    val fraction = saved?.progressFraction()
    val animatedFraction by androidx.compose.animation.core.animateFloatAsState(fraction ?: 0f,
        animationSpec = androidx.compose.animation.core.tween(300, easing = androidx.compose.animation.core.LinearEasing), label = "download progress")
    val paused = state == Download.STATE_STOPPED
    val queued = state in setOf(Download.STATE_QUEUED, Download.STATE_RESTARTING)
    val enabled = !actionPending && !refreshingLink && state !in setOf(Download.STATE_COMPLETED, Download.STATE_REMOVING, Download.STATE_RESTARTING)
    val action = when {
        paused -> "Resume download"
        active -> "Pause download"
        state == Download.STATE_COMPLETED -> "Downloaded"
        state == Download.STATE_REMOVING -> "Deleting download"
        state == Download.STATE_FAILED -> "Retry download"
        else -> "Download"
    }
    val title = if (episode == null) media.title else "${media.title}, season ${episode.seasonNumber}, episode ${episode.number}"
    val showLabel = episode != null && !compact
    val status = saved?.statusLabel().orEmpty() + when {
        active && !queued && fraction != null -> " · ${(fraction * 100).toInt()} percent"
        active && !queued && saved != null && saved.downloadedBytes > 0 -> " · ${downloadSize(saved.downloadedBytes)} transferred"
        else -> ""
    }
    LaunchedEffect(state) { actionPending = false; if (active || state == Download.STATE_COMPLETED) open = false }
    LaunchedEffect(actionPending) {
        if (actionPending) { delay(1_000); actionPending = false }
    }
    AliflixSurface(onClick = {
        if (!actionPending && !refreshingLink) {
            val current = store.entries.value.firstOrNull { it.id == id && !seriesPicker }
            when (current?.download?.state) {
                Download.STATE_STOPPED -> {
                    val hostActivity = assistantActivity as? ComponentActivity
                    if (store.needsUrlRefresh(current) && hostActivity != null) {
                        if (!context.hasInternetConnection()) {
                            android.widget.Toast.makeText(context, "Connect to the internet and try again", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            refreshingLink = true
                            val session = DownloadSession.get(hostActivity)
                            session.scope.launch {
                                var storageError: String? = null
                                val ok = try {
                                    store.refreshAndResume(hostActivity, session.host, current)
                                } catch (storage: DownloadStorageException) {
                                    storageError = storage.message ?: "Free space or increase the download limit in Settings."
                                    false
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    if (error.message?.contains("Free space", ignoreCase = true) == true) {
                                        storageError = error.message
                                    }
                                    false
                                } finally {
                                    refreshingLink = false
                                }
                                if (storageError != null) {
                                    android.widget.Toast.makeText(context, storageError, android.widget.Toast.LENGTH_SHORT).show()
                                } else if (!ok) {
                                    open = true
                                }
                            }
                        }
                    } else {
                        actionPending = true; store.resume(current)
                    }
                }
                Download.STATE_FAILED -> {
                    val hostActivity = assistantActivity as? ComponentActivity
                    if (!context.hasInternetConnection()) {
                        android.widget.Toast.makeText(context, "Connect to the internet and try again", android.widget.Toast.LENGTH_SHORT).show()
                    } else if (store.needsUrlRefresh(current) && hostActivity != null) {
                        refreshingLink = true
                        val session = DownloadSession.get(hostActivity)
                        session.scope.launch {
                            var storageError: String? = null
                            val ok = try {
                                store.refreshAndResume(hostActivity, session.host, current)
                            } catch (storage: DownloadStorageException) {
                                storageError = storage.message ?: "Free space or increase the download limit in Settings."
                                false
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                if (error.message?.contains("Free space", ignoreCase = true) == true) {
                                    storageError = error.message
                                }
                                false
                            } finally {
                                refreshingLink = false
                            }
                            if (storageError != null) {
                                android.widget.Toast.makeText(context, storageError, android.widget.Toast.LENGTH_SHORT).show()
                            } else if (!ok) {
                                open = true
                            }
                        }
                    } else {
                        open = true
                    }
                }
                Download.STATE_DOWNLOADING, Download.STATE_QUEUED -> { actionPending = true; store.pause(id) }
                Download.STATE_COMPLETED, Download.STATE_REMOVING, Download.STATE_RESTARTING -> Unit
                else -> if (context.hasInternetConnection()) open = true else
                    android.widget.Toast.makeText(context, "Connect to the internet and try again", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }, enabled = enabled, modifier = (if (showLabel) Modifier.heightIn(min = 48.dp) else Modifier.size(48.dp)).semantics(mergeDescendants = true) {
        contentDescription = "$action, $title"
        stateDescription = status
        role = Role.Button
        if (active) progressBarRangeInfo = if (fraction != null && !queued) ProgressBarRangeInfo(fraction, 0f..1f)
            else ProgressBarRangeInfo.Indeterminate
    }, shape = if (showLabel) androidx.compose.foundation.shape.CircleShape else if (compact) AliflixCorners.Small else androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        level = if (showLabel || compact) AliflixSurfaceLevel.Content else AliflixSurfaceLevel.Elevated,
    ) {
        Row(
            modifier = if (showLabel) {
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            } else {
                Modifier.fillMaxSize()
            },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (showLabel) Arrangement.spacedBy(6.dp) else Arrangement.Center,
        ) {
        Box(contentAlignment = Alignment.Center, modifier = if (showLabel && (active || refreshingLink)) Modifier.size(38.dp) else Modifier) {
            if (active || refreshingLink) {
                val ring = Modifier.size(38.dp).clearAndSetSemantics { }
                if (!queued && !refreshingLink && fraction != null) CircularProgressIndicator(
                    progress = { animatedFraction }, modifier = ring, strokeWidth = 2.dp,
                    color = AliflixAccentSecondary, trackColor = AliflixBorderSubtle)
                else CircularProgressIndicator(modifier = ring, strokeWidth = 2.dp, color = AliflixAccentSecondary)
            }
            androidx.compose.animation.Crossfade(action, label = "download state") { currentAction ->
            Icon(when {
                state == Download.STATE_COMPLETED -> Icons.Rounded.DownloadDone
                currentAction == "Resume download" -> Icons.Rounded.PlayArrow
                active -> Icons.Rounded.Pause
                state == Download.STATE_FAILED -> Icons.Rounded.Refresh
                else -> Icons.Rounded.Download
            }, null, modifier = Modifier.size(if (showLabel) 16.dp else if (compact || active) 20.dp else 21.dp),
                tint = if (state == Download.STATE_COMPLETED) AliflixAccentSecondary else AliflixContentSecondary)
            }
        }
        if (showLabel) Text(action, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = AliflixContentPrimary)
        }
    }
    if (open) DownloadPicker(media, assistantEpisode ?: episode, store, refreshSources = state == Download.STATE_FAILED) { open = false }
}

@Composable private fun rememberDownloads(): OfflineDownloads {
    val context = LocalContext.current
    return remember(context) { OfflineDownloads.get(context) }
}

internal fun aliflixDownloadCount(entries: List<SavedDownload>): Int =
    entries.count { it.download.state != Download.STATE_REMOVING }

@Composable internal fun downloadCount(): Int {
    val entries by rememberDownloads().entries.collectAsState()
    return aliflixDownloadCount(entries)
}

private suspend fun DownloadOption.pickerRequest(
    activity: ComponentActivity,
    host: FrameLayout,
    language: String,
    audioLabel: String,
    autoDisplaySubtitles: Boolean,
): DownloadRequest {
    val audioIndex = when (audioLabel) {
        "Default" -> null
        "All tracks" -> -1
        else -> source.audioTracksFor(quality).firstOrNull { it.label == audioLabel }?.index
            ?: error("Selected audio is unavailable.")
    }
    return source.downloadRequest(quality, language, autoDisplaySubtitles, audioIndex, resolveAudio = { target, audio ->
        NativeStreamResolver(activity, (activity.application as AliflixApplication).playbackProgressStore, host).use {
            it.resolve(target, 0, emptySet(), audioLanguage = audio, respectPlaybackQualityPreference = false) {}
        }
    }) { gate -> SerienstreamBrowserSession.approve(activity, host, gate) }
}

@Composable internal fun DownloadPicker(media: Media, initialEpisode: Episode?,
    dependencies: DownloadUiDependencies? = null, refreshSources: Boolean = false, dismiss: () -> Unit) {
    val activity = LocalActivity.current as ComponentActivity
    val store = dependencies ?: rememberDownloadUiDependencies()
    val prefs = remember(activity, media.key) { PlaybackProviderRepository(activity).preferences.value }
    val session = remember(activity) { DownloadSession.get(activity) }
    val picker = remember(session, media.key, initialEpisode) {
        session.pickers.getOrPut("${media.key}:${initialEpisode?.seasonNumber}:${initialEpisode?.number}") {
            DownloadPickerState(media, initialEpisode, prefs.preferredSubtitleLanguage.code)
        }
    }
    val entries by store.entries.collectAsState()
    var season by picker::season
    var chosen by picker::chosen
    var language by picker::language
    var noSubtitles by picker::noSubtitles
    var saving by picker::saving
    var retry by remember(media.key, season) { mutableIntStateOf(0) }
    var discoveryRetry by remember(media.key, season) { mutableIntStateOf(if (refreshSources) 1 else 0) }
    var error by remember(media.key, season) { mutableStateOf<String?>(null) }
    var expanded by remember(media.key) { mutableStateOf(false) }
    var optionId by picker::optionId
    var chosenAudio by remember(media.key, season) { mutableStateOf("Default") }
    var submitted by remember(media.key, season) { mutableStateOf(emptySet<String>()) }
    val discoveryLanguage = picker.initialLanguage
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(media.key, season) { session.load(picker, media, initialEpisode, store) }
    val raw = if (media.type == MediaType.MOVIE) listOf("movie" to PlaybackSelection(media)) else picker.episodes.map {
        "${it.seasonNumber}:${it.number}" to PlaybackSelection(media, it.seasonNumber, it.number, it.title, availableEpisodes = picker.episodes)
    }.distinctBy { it.first }
    val blocked = entries.filter { it.download.state != Download.STATE_FAILED }.map { it.id }.toSet() + submitted
    val requested = raw.filter { it.first in chosen }
        .map { (_, value) -> session.key(value, discoveryLanguage) to value.copy(source = prefs.sourceFor(media)) }
    val selected = requested.filter { (_, value) -> playbackProgressKey(value) !in blocked }
    val anchor = requested.firstOrNull { (_, value) -> playbackProgressKey(value) in submitted }
        ?: selected.minByOrNull { it.second.episodeNumber ?: 0 }
    val discovery = anchor?.let { session.discoveries[it.first] }
    LaunchedEffect(anchor?.first, discoveryRetry) { anchor?.let { session.discover(store, it.second, discoveryLanguage, discoveryRetry) } }
    val choices = discovery?.options.orEmpty()
    val option = selectedDownloadOption(discovery, store.preferredTier, optionId)
    val defaultTier = store.preferredTier.takeIf { option?.id != optionId }
    val tracks = option?.source?.audioTracksFor(option.quality).orEmpty()
    val audioLabel = chosenAudio.takeIf { label ->
        label == "Default" || (label == "All tracks" && tracks.size > 1 && tracks.none { it.groupId == "serienstream-source" }) ||
            tracks.any { it.label == label }
    } ?: "Default"
    val seasonPicker = media.type == MediaType.TV && initialEpisode == null
    LaunchedEffect(selected, option?.id, retry, audioLabel, defaultTier) {
        val siblings = selected.filterNot { it.first == anchor?.first }
        if (option != null && siblings.isNotEmpty()) session.validateTier(store, siblings, discoveryLanguage, option, retry, audioLabel, defaultTier)
        else session.cancelTierWork(media.key)
    }
    val readyItems = selected.mapNotNull { (key, _) ->
        if (option == null) null
        else if (key == anchor?.first) key to option
        else if (key in session.pending || key in session.errors ||
            !session.validated(key, option, discoveryLanguage, audioLabel, defaultTier)) null
        else session.prepared[key]?.let { item ->
            val quality = if (defaultTier != null) preferredDownloadQuality(item, defaultTier)
                else closestDownloadQuality(item.qualities, option.quality.height)
            quality?.let { key to DownloadOption(it, item.owner(it)) }
        }
    }.toMap()
    val checking = selected.any { it.first in session.pending }
    val exceptions = selected.filter { (key, _) -> key != anchor?.first && (key in session.errors || readyItems[key]?.let { item ->
        option != null && (item.id.source != option.id.source || item.id.server != option.id.server ||
            (defaultTier == null && item.quality.height != option.quality.height))
    } == true)
    }
    fun estimate(item: PreparedDownload, quality: DownloadQuality): DownloadQuality {
        val tracks = item.audioTracksFor(quality)
        val selectedTrack = tracks.firstOrNull { it.label == audioLabel }
        if (selectedTrack?.groupId == "serienstream-source" && selectedTrack.language != item.playback.sourceAudioLanguage) {
            return quality.copy(bytes = 0)
        }
        val index = if (audioLabel == "All tracks") -1 else selectedTrack?.index
        return estimatedDownloadQuality(quality, tracks, index)
    }
    val total = readyItems.values.map { estimate(it.source, it.quality) }.totalSizeLabel()
    var queuedVerification by remember(media.key) { mutableStateOf<Pair<PlaybackSelection, com.aliflix.app.player.SerienstreamVerificationRequired>?>(null) }
    val verification = queuedVerification ?: anchor?.let { session.verifications[it.first] }
    var showVerification by remember(anchor?.first) { mutableStateOf(false) }
    if (showVerification && verification != null) {
        val (verifiedSelection, gate) = verification
        com.aliflix.app.player.SerienstreamVerificationDialog(gate.episodeUrl, gate.language, gate.playUrl, { embed ->
            com.aliflix.app.player.SerienstreamNativeCatalog.recordVerifiedEmbed(activity, verifiedSelection, gate.language, embed)
            showVerification = false
            queuedVerification = null
            error = null
            anchor?.let { session.verifications.remove(it.first) }
            session.cancelTierWork(media.key); discoveryRetry++
        }, { showVerification = false })
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        AliflixSheet(Modifier.fillMaxWidth().windowInsetsPadding(AliflixInsets.Safe)
            .padding(horizontal = AliflixSpacing.Content, vertical = AliflixSpacing.Large)
            .heightIn(max = 680.dp).fillMaxHeight(), contentColor = AliflixContentPrimary) {
            Column(Modifier.downloadAtmosphere().padding(AliflixSpacing.Panel), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Download", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    AliflixIconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, "Close") }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    coil.compose.AsyncImage(media.posterUrl, null, Modifier.size(48.dp, 72.dp).clip(AliflixCorners.Card), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                    Column(Modifier.weight(1f)) {
                        Text(media.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(if (initialEpisode != null) "S${initialEpisode.seasonNumber} · E${initialEpisode.number}"
                            else if (media.type == MediaType.TV) "S$season · ${selected.size} episodes" else media.year,
                            color = AliflixContentSecondary, style = MaterialTheme.typography.labelMedium)
                    }
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(tracks.isNotEmpty()) DownloadAudioMenu(tracks,audioLabel,!saving) { chosenAudio=it }
                    else if (option != null) Row(Modifier.heightIn(min=48.dp).padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Audiotrack,null,Modifier.size(18.dp),tint=AliflixContentTertiary)
                        Text("Source audio",color=AliflixContentSecondary)
                    }
                if (selected.isNotEmpty()) Box {
                    var menu by remember { mutableStateOf(false) }
                    TextButton(onClick = { menu = true }, enabled = !saving) {
                        Icon(Icons.Rounded.Subtitles, null); Spacer(Modifier.width(8.dp))
                        Text(if (noSubtitles) "Subtitles: None" else "Subtitles: ${SubtitleLanguage.entries.firstOrNull { it.code == language }?.displayName ?: language}")
                        Icon(Icons.Rounded.ExpandMore, null)
                    }
                    DropdownMenu(menu, { menu = false }, modifier = Modifier.heightIn(max = 280.dp), containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated)) {
                        DropdownMenuItem(text = { Text("None") }, onClick = { noSubtitles = true; menu = false })
                        SubtitleLanguage.entries.forEach { lang -> DropdownMenuItem(text = { Text(lang.displayName) }, onClick = { language = lang.code; noSubtitles = false; menu = false }) }
                    }
                }
                }
                if (seasonPicker) Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.lazy.LazyRow(Modifier.weight(1f)) {
                        items(picker.seasons.size) { index -> val tab = picker.seasons[index]
                            TextButton(onClick = {
                                if (season != tab.number) {
                                    session.cancelSelectionWork(media.key)
                                    chosen = emptySet()
                                    optionId = null
                                    season = tab.number
                                }
                            }, enabled = !saving) {
                                Text("S${tab.number}", color = if (tab.number == season) AliflixContentPrimary else AliflixContentSecondary)
                            }
                        }
                    }
                    AliflixSurface(shape=AliflixCorners.Card,level=if(expanded) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Elevated) {
                        Row(Modifier.heightIn(min=48.dp).clickable(enabled=!saving) { expanded=!expanded }.padding(horizontal=14.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.VideoLibrary,null,Modifier.size(18.dp),tint=AliflixAccentSecondary)
                            Text("Episodes",fontWeight=FontWeight.SemiBold)
                            if(expanded && picker.loading) CircularProgressIndicator(Modifier.size(14.dp),strokeWidth=1.5.dp,color=AliflixAccentSecondary)
                            else Icon(if(expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,null,Modifier.size(18.dp))
                        }
                    }
                }
                if (picker.loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                if (verification != null) FilledTonalButton(onClick = { showVerification = true }, enabled = !saving,
                    shape = AliflixCorners.Card, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.VerifiedUser, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                    Text("Verify Serienstream")
                }
                if (expanded || exceptions.isNotEmpty() || picker.error != null) LazyColumn(
                    Modifier.heightIn(max = 220.dp).testTag("download-episodes-list"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    picker.error?.let { message -> item { Text(message, color = AliflixError); TextButton(onClick = { session.load(picker, media, initialEpisode, store, true) }) { Text("Retry") } } }
                    if (expanded) item {
                        val eligible = raw.filter { playbackProgressKey(it.second) !in blocked }.map { it.first }.toSet()
                        val allSelected = eligible.isNotEmpty() && chosen.containsAll(eligible)
                        TextButton(onClick = { chosen = if (allSelected) chosen - eligible else chosen + eligible },
                            enabled = !saving && eligible.isNotEmpty()) { Text(if (allSelected) "Clear" else "Select all") }
                    }
                    items(if (expanded && !picker.loading) raw else raw.filter { (_, s) -> exceptions.any { it.second.episodeNumber == s.episodeNumber } }, key = { it.first }) { (rawKey, value) ->
                        val key = session.key(value, discoveryLanguage)
                        Row(Modifier.fillMaxWidth().background(if(rawKey in chosen) AliflixAccentPrimary.copy(alpha=.10f) else AliflixSurfacePrimary,AliflixCorners.Card)
                            .then(if(expanded) Modifier.toggleable(rawKey in chosen,enabled=!saving && playbackProgressKey(value) !in blocked,role=Role.Checkbox) {
                                chosen=if(it) chosen+rawKey else chosen-rawKey
                            } else Modifier).heightIn(min=56.dp).padding(10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            if(expanded) AliflixChoiceMark(rawKey in chosen || playbackProgressKey(value) in blocked)
                            Column(Modifier.weight(1f)) {
                                Text("E${value.episodeNumber} · ${value.episodeTitle.orEmpty()}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (playbackProgressKey(value) in blocked) Text("In Downloads", color = AliflixContentSecondary, fontSize = 12.sp)
                                else if (key in session.errors) Text("Unavailable", color = AliflixError, fontSize = 12.sp)
                                else if (exceptions.any { it.first == key }) readyItems[key]?.let { alternative ->
                                    Text("${alternative.displayTagLine} · ${alternative.quality.label}", color = AliflixContentSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (exceptions.any { it.first == key }) {
                                TextButton(onClick = { session.retryEpisode(key); retry++ }, enabled = !saving && !checking) { Text("Retry") }
                                TextButton(onClick = { chosen = chosen - rawKey }, enabled = !saving) { Text("Remove") }
                            }
                        }
                    }
                }
                if (anchor != null && discovery?.finished != true) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                        Text(if (choices.isEmpty()) "Finding download options…" else "Checking more sources…",
                            color = AliflixContentSecondary, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    if (choices.isEmpty()) DownloadQualitySkeleton()
                }
                if (seasonPicker && choices.isNotEmpty()) Text("Source and quality for this season",
                    color = AliflixContentSecondary, style = MaterialTheme.typography.labelMedium)
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { available -> key(available.id) {
                        val active = available.id == option?.id
                        AliflixSurface(shape = AliflixCorners.Card, level = if (active) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Content) {
                            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                .testTag("download-option:${available.sourceLabel}:${available.quality.label}")
                                .selectable(selected = active, enabled = !saving, role = Role.RadioButton) {
                                    optionId = available.id
                                    if (!active) chosenAudio = "Default"
                                }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(available.quality.label, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text(available.displayTagLine, color = AliflixContentSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val exactName = available.exactReleaseName
                                    if (exactName.isNotBlank()) {
                                        Text(exactName, color = AliflixContentTertiary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                val sized = if (active) estimate(available.source, available.quality) else available.quality
                                Text(sized.sizeLabel, color = AliflixContentSecondary, style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.width(12.dp))
                                AliflixChoiceMark(active)
                            }
                        }
                    } }
                }
                if (checking) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                    Text("Checking episode availability…", color = AliflixContentSecondary, style = MaterialTheme.typography.bodySmall)
                }
                if (selected.size > 1 && readyItems.isNotEmpty()) Text(
                    if (total == "—") "Size unknown for ready episodes"
                    else if (readyItems.size == selected.size) "$total total" else "$total for ${readyItems.size} ready",
                    color = AliflixContentSecondary, style = MaterialTheme.typography.labelMedium)
                anchor?.let { session.errors[it.first]?.takeIf { choices.isEmpty() } }?.let { message ->
                    Text(message, color = AliflixError); TextButton(onClick = { discoveryRetry++ }, enabled = !saving) { Text("Retry") }
                }
                error?.let { Text(it, color = AliflixError, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                }
                Button(enabled = readyItems.isNotEmpty() && !saving, shape = AliflixCorners.Card, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), onClick = {
                    saving = true; error = null
                    val selectedItems = readyItems.values.toList()
                    val requestedLanguage = if (noSubtitles) "" else language
                    if (store.requestNotifications && Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) permissions.launch(Manifest.permission.POST_NOTIFICATIONS)
                    session.scope.launch {
                        try {
                            val (queued, failed) = coroutineScope {
                                val slots = Semaphore(3)
                                val results = Channel<Result<DownloadRequest>>(selectedItems.size)
                                selectedItems.forEach { item ->
                                    launch {
                                        val result = try {
                                            Result.success(slots.withPermit {
                                                item.pickerRequest(activity, session.host, requestedLanguage, audioLabel, prefs.autoDisplaySubtitles)
                                            })
                                        } catch (failure: Exception) {
                                            currentCoroutineContext().ensureActive()
                                            Result.failure(failure)
                                        }
                                        results.send(result)
                                    }
                                }
                                val added = mutableSetOf<String>()
                                val failures = mutableListOf<Throwable>()
                                repeat(selectedItems.size) {
                                    results.receive().fold(onSuccess = { request ->
                                        try {
                                            if (request.id !in store.blockedIds()) store.enqueue(listOf(request))
                                            added += request.id
                                        } catch (failure: Exception) {
                                            currentCoroutineContext().ensureActive()
                                            failures += failure
                                        }
                                    }, onFailure = failures::add)
                                }
                                added to failures
                            }
                            submitted = submitted + queued
                            val gate = failed.filterIsInstance<com.aliflix.app.player.SerienstreamVerificationRequired>().firstOrNull()
                            if (gate != null) queuedVerification = gate.selection to gate
                            error = when {
                                gate != null -> "Verify Serienstream, then retry this download."
                                failed.any { it.message?.startsWith("Free space") == true } -> "Free space or increase the download limit in Settings."
                                failed.isNotEmpty() -> "Could not start ${if (seasonPicker) "${failed.size} episode(s)" else "the download"}. Check audio and subtitles or choose a different source."
                                else -> null
                            }
                            if (failed.isEmpty() && queued.size == selected.size) dismiss()
                        }
                        finally { saving = false }
                    }
                }) {
                    if (saving) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                    Text(when {
                        saving -> if (noSubtitles) "Starting downloads…" else "Preparing download…"
                        selected.size > 1 && readyItems.size in 1 until selected.size -> "Download ${readyItems.size} of ${selected.size}"
                        selected.size > 1 -> "Download ${selected.size} episodes"
                        else -> "Download"
                    })
                }
            }
        }
    }
}

@Composable private fun DownloadQualitySkeleton() {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "quality skeleton")
    val alpha by pulse.animateFloat(initialValue = .35f, targetValue = .7f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(850), androidx.compose.animation.core.RepeatMode.Reverse), label = "skeleton pulse")
    AliflixSurface(shape = AliflixCorners.Card) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.width(88.dp).height(10.dp).clip(AliflixCorners.Small).background(AliflixContentSecondary.copy(alpha = alpha)))
                Box(Modifier.width(44.dp).height(7.dp).clip(AliflixCorners.Small).background(AliflixContentSecondary.copy(alpha = alpha * .6f)))
            }
            Box(Modifier.width(54.dp).height(8.dp).clip(AliflixCorners.Small).background(AliflixContentSecondary.copy(alpha = alpha * .6f)))
        }
    }
}

@Composable internal fun DownloadsSection() {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val store = rememberDownloads()
    val localStore = rememberLocalVideos()
    val localSubtitles = rememberLocalSubtitles()
    val entries by store.entries.collectAsState()
    val localEntries by localStore.entries.collectAsState()
    val message by store.message.collectAsState()
    val activity = LocalActivity.current as ComponentActivity
    val scope = rememberCoroutineScope()
    var localStatus by remember { mutableStateOf<String?>(null) }
    var activeTab by androidx.compose.runtime.saveable.rememberSaveable {
        mutableIntStateOf(if (entries.isEmpty() && localEntries.isNotEmpty()) 1 else 0)
    }
    val addLocalVideos = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val added = localStore.importSafUris(activity, uris)
                if (added.isNotEmpty()) {
                    activeTab = 1
                    localStatus = if (added.size == 1) "Video added" else "${added.size} videos added"
                }
            }
        }
    }
    LaunchedEffect(localStatus) {
        if (localStatus != null) {
            delay(2_600)
            localStatus = null
        }
    }
    var deleting by remember { mutableStateOf<SavedDownload?>(null) }
    var retrying by remember { mutableStateOf<SavedDownload?>(null) }
    var menuSaved by remember { mutableStateOf<SavedDownload?>(null) }
    var propertiesSaved by remember { mutableStateOf<SavedDownload?>(null) }
    val exportingJobs = remember { mutableStateMapOf<String, Job>() }
    val exportingProgress = remember { mutableStateMapOf<String, Float>() }

    fun shareOffline(saved: SavedDownload) {
        val id = saved.id
        val existing = exportingJobs[id]
        if (existing?.isActive == true) {
            existing.cancel()
            exportingJobs.remove(id)
            exportingProgress.remove(id)
            return
        }
        val job = scope.launch {
            try {
                DownloadShareHelper.exportAndShareOfflineDownload(activity, store, saved) { fraction ->
                    if (fraction != null) exportingProgress[id] = fraction
                }.onFailure { err ->
                    localStatus = err.message?.takeIf(String::isNotBlank) ?: "Unavailable"
                }
            } finally {
                exportingJobs.remove(id)
                exportingProgress.remove(id)
            }
        }
        exportingJobs[id] = job
    }

    propertiesSaved?.let { target ->
        val freshTarget = entries.firstOrNull { it.id == target.id } ?: target
        var model by remember(freshTarget.id) {
            mutableStateOf(MediaPropertiesInspector.initialOfflineProperties(freshTarget))
        }
        LaunchedEffect(freshTarget.id) {
            model = MediaPropertiesInspector.inspectOfflineDownload(store, freshTarget)
        }
        MediaPropertiesSheet(
            model = model,
            onDismiss = { propertiesSaved = null },
        )
    }

    menuSaved?.let { target ->
        val freshTarget = entries.firstOrNull { it.id == target.id } ?: target
        AliflixDownloadActionSheet(
            saved = freshTarget,
            onPlay = {
                menuSaved = null
                val app = activity.application as AliflixApplication
                val position = app.playbackProgressStore.progressFor(freshTarget.selection)?.takeIf { it.resumeEligible }?.positionSeconds ?: 0.0
                app.libraryStore.markPlayed(freshTarget.selection.media)
                NativePlaybackLauncher.launch(activity, freshTarget.playback.copy(positionMs = (position * 1000).toLong(), playing = true))
            },
            onShare = {
                menuSaved = null
                shareOffline(freshTarget)
            },
            onProperties = {
                menuSaved = null
                propertiesSaved = freshTarget
            },
            onDelete = {
                menuSaved = null
                deleting = freshTarget
            },
            onDismiss = { menuSaved = null },
        )
    }
    retrying?.let { saved ->
        val s = saved.selection
        DownloadPicker(s.media, if (s.media.type == MediaType.TV) Episode(s.seasonNumber ?: 1, s.episodeNumber ?: 1, s.episodeTitle.orEmpty()) else null,
            refreshSources = true) { retrying = null }
    }
    deleting?.let { saved ->
        Dialog(onDismissRequest = { deleting = null }) {
            AliflixSheet() {
                Column(Modifier.downloadAtmosphere().padding(AliflixSpacing.Large), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        coil.compose.AsyncImage(saved.selection.media.posterUrl, null, Modifier.size(48.dp, 72.dp).clip(AliflixCorners.Small), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Delete download?", style = MaterialTheme.typography.titleLarge)
                            Text(saved.selection.media.title, style = MaterialTheme.typography.bodyMedium, color = AliflixContentSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { deleting = null }, modifier = Modifier.weight(1f).height(48.dp), shape = AliflixCorners.Card, border = null) { Text("Cancel") }
                        Button(onClick = { store.remove(saved.id); deleting = null }, modifier = Modifier.weight(1f).height(48.dp),
                            shape = AliflixCorners.Card, colors = ButtonDefaults.buttonColors(containerColor = AliflixError)) {
                            Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete")
                        }
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().testTag("downloads-section")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AliflixSpacing.Content, vertical = AliflixSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val activeDownloadCount = entries.count { it.download.state != Download.STATE_REMOVING }
            AliflixSegmentedControl(Modifier.weight(1f)) {
                listOf("Aliflix" to activeDownloadCount, "On Device" to localEntries.size).forEachIndexed { index, (label, count) ->
                    val selected = activeTab == index
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp)
                            .aliflixSelection(selected, AliflixCorners.Small)
                            .selectable(selected, role = Role.Tab, onClick = { activeTab = index })
                            .testTag(if (index == 0) "downloads-tab-aliflix" else "downloads-tab-device")
                            .padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label,
                            color = if (selected) AliflixContentPrimary else AliflixContentSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (count > 0) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = count.toString(),
                                color = if (selected) AliflixAccentSecondary else AliflixContentTertiary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
            AliflixSurface(
                onClick = { addLocalVideos.launch(arrayOf("video/*", "application/x-matroska")) },
                shape = AliflixCorners.Card,
                level = AliflixSurfaceLevel.Elevated,
                modifier = Modifier.size(48.dp).testTag("downloads-add-local"),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Add local video",
                        tint = AliflixAccentSecondary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        val bannerMessage = localStatus ?: message
        bannerMessage?.let { text ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = AliflixSpacing.Content, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = text,
                    modifier = Modifier.weight(1f),
                    color = if (localStatus != null && !text.contains("Unavailable", true) && !text.contains("Unsupported", true) && !text.contains("large", true) && !text.contains("No cues", true)) {
                        AliflixAccentSecondary
                    } else {
                        AliflixError
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                AliflixIconButton(onClick = {
                    if (localStatus != null) localStatus = null else store.message.value = null
                }) { Icon(Icons.Rounded.Close, "Dismiss") }
            }
        }
        if (activeTab == 1) {
            LocalVideosTab(
                activity = activity,
                videoStore = localStore,
                subtitleStore = localSubtitles,
                onAddVideos = { addLocalVideos.launch(arrayOf("video/*", "application/x-matroska")) },
                onStatusMessage = { localStatus = it },
                modifier = Modifier.weight(1f),
            )
        } else if (entries.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("No downloads", color = AliflixContentSecondary)
                Spacer(Modifier.height(14.dp))
                FilledTonalButton(
                    onClick = { addLocalVideos.launch(arrayOf("video/*", "application/x-matroska")) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = AliflixCorners.Card,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated),
                        contentColor = AliflixAccentSecondary,
                    ),
                ) {
                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Local video", fontWeight = FontWeight.SemiBold)
                }
            }
        } else LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(AliflixSpacing.Content), verticalArrangement = Arrangement.spacedBy(AliflixSpacing.Medium)) {
            items(entries, key = { it.id }) { saved ->
                val d = saved.download
                val dateLabel = remember(d.updateTimeMs, d.startTimeMs) {
                    formatCompactFileDate(d.updateTimeMs.takeIf { it > 0L } ?: d.startTimeMs)
                }
                val isExporting = exportingJobs[saved.id]?.isActive == true
                AliflixSurface(shape = AliflixCorners.Panel, modifier = Modifier.testTag("offline-download-card-${saved.id}")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AliflixSpacing.Medium)) {
                            coil.compose.AsyncImage(saved.selection.media.posterUrl, null,
                                modifier = Modifier.size(width = 56.dp, height = 84.dp).clip(AliflixCorners.Card),
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AliflixSpacing.Tiny)) {
                                Text(saved.selection.media.title, maxLines = 2, overflow = TextOverflow.Ellipsis, color = AliflixContentPrimary, style = MaterialTheme.typography.titleSmall)
                                if (saved.selection.media.type == MediaType.TV) Text("S${saved.selection.seasonNumber} E${saved.selection.episodeNumber}", color = AliflixContentSecondary, fontSize = 12.sp)
                                Text(
                                    text = "${saved.quality} · ${downloadSize(saved.downloadedBytes)}",
                                    color = AliflixContentSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                saved.releaseInfo?.digitalTags()?.takeIf { it.isNotEmpty() }?.let { tags ->
                                    Text(
                                        text = tags.joinToString(" · "),
                                        color = AliflixContentTertiary,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            AliflixIconButton(
                                onClick = { menuSaved = saved },
                                modifier = Modifier.size(36.dp).testTag("offline-menu-${saved.id}"),
                            ) {
                                Icon(Icons.Rounded.MoreVert, "Options", tint = AliflixContentSecondary, modifier = Modifier.size(20.dp))
                            }
                        }
                        if (d.state == Download.STATE_DOWNLOADING) {
                            val fraction = saved.progressFraction()
                            val smooth by androidx.compose.animation.core.animateFloatAsState((fraction ?: 0f).coerceAtMost(.99f),
                                animationSpec = androidx.compose.animation.core.tween(300, easing = androidx.compose.animation.core.LinearEasing), label = "transfer progress")
                            if (fraction != null) LinearProgressIndicator(progress = { smooth }, modifier = Modifier.fillMaxWidth())
                            else LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        if (d.state != Download.STATE_COMPLETED) Text(when (d.state) {
                            Download.STATE_FAILED -> "Retry"
                            Download.STATE_STOPPED -> if (d.stopReason == 2) "Storage full" else "Paused"
                            Download.STATE_QUEUED -> if (store.manager.notMetRequirements != 0) "Waiting for connection" else "Queued"
                            Download.STATE_REMOVING -> "Deleting"
                            else -> "Downloading"
                        }, color = AliflixContentSecondary, fontSize = 12.sp)
                        HorizontalDivider(color = AliflixBorderSubtle)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (dateLabel.isNotBlank()) {
                                Icon(
                                    imageVector = Icons.Rounded.Schedule,
                                    contentDescription = null,
                                    tint = AliflixContentTertiary,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = dateLabel,
                                    color = AliflixContentTertiary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (d.state == Download.STATE_COMPLETED) {
                                    AliflixIconButton(
                                        onClick = { shareOffline(saved) },
                                        modifier = Modifier.size(38.dp).testTag("offline-share-${saved.id}"),
                                    ) {
                                        if (isExporting) {
                                            val prog = exportingProgress[saved.id]
                                            if (prog != null) {
                                                CircularProgressIndicator(
                                                    progress = { prog.coerceIn(0f, 1f) },
                                                    modifier = Modifier.size(18.dp),
                                                    color = AliflixAccentSecondary,
                                                    strokeWidth = 2.dp,
                                                )
                                            } else {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    color = AliflixAccentSecondary,
                                                    strokeWidth = 2.dp,
                                                )
                                            }
                                        } else {
                                            Icon(Icons.Rounded.Share, "Share download", tint = AliflixContentSecondary, modifier = Modifier.size(19.dp))
                                        }
                                    }
                                    FilledIconButton(
                                        modifier = Modifier.size(40.dp),
                                        shape = AliflixCorners.Card,
                                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = AliflixAccentPrimary, contentColor = Color.White),
                                        onClick = {
                                            val app = activity.application as AliflixApplication
                                            val position = app.playbackProgressStore.progressFor(saved.selection)?.takeIf { it.resumeEligible }?.positionSeconds ?: 0.0
                                            (activity.application as com.aliflix.app.AliflixApplication).libraryStore.markPlayed(saved.selection.media)
                                            NativePlaybackLauncher.launch(activity, saved.playback.copy(positionMs = (position * 1000).toLong(), playing = true))
                                        },
                                    ) { Icon(Icons.Rounded.PlayArrow, "Play download", modifier = Modifier.size(24.dp)) }
                                } else if (d.state !in setOf(Download.STATE_REMOVING, Download.STATE_RESTARTING)) {
                                    DownloadButton(
                                        saved.selection.media,
                                        if (saved.selection.media.type == MediaType.TV)
                                            Episode(saved.selection.seasonNumber ?: 1, saved.selection.episodeNumber ?: 1, saved.selection.episodeTitle.orEmpty())
                                        else null,
                                        compact = true,
                                    )
                                }
                                AliflixIconButton(
                                    onClick = { deleting = saved },
                                    modifier = Modifier.size(38.dp).testTag("offline-delete-${saved.id}"),
                                ) { Icon(Icons.Rounded.DeleteOutline, "Delete download", tint = AliflixContentSecondary, modifier = Modifier.size(19.dp)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AliflixDownloadActionSheet(
    saved: SavedDownload,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onProperties: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val d = saved.download
    val dateLabel = remember(d.updateTimeMs, d.startTimeMs) {
        formatCompactFileDate(d.updateTimeMs.takeIf { it > 0L } ?: d.startTimeMs)
    }
    val metaLine = buildList {
        if (saved.selection.media.type == MediaType.TV && saved.selection.seasonNumber != null && saved.selection.episodeNumber != null) {
            add("S${saved.selection.seasonNumber} E${saved.selection.episodeNumber}")
        }
        if (saved.quality.isNotBlank()) add(saved.quality)
        if (saved.downloadedBytes > 0L) add(downloadSize(saved.downloadedBytes))
        saved.releaseInfo?.let { rel ->
            if (rel.bitDepth.isNotBlank()) add(rel.bitDepth)
            if (rel.dynamicRange.isNotBlank()) add(rel.dynamicRange)
            if (rel.videoCodec.isNotBlank()) add(rel.videoCodec)
        }
        if (dateLabel.isNotBlank()) add(dateLabel)
    }.joinToString(" · ")

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = AliflixCorners.Chrome,
        containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated).copy(alpha = 1f),
        contentColor = AliflixContentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AliflixSpacing.Panel)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(bottom = 6.dp),
            ) {
                coil.compose.AsyncImage(
                    saved.selection.media.posterUrl,
                    null,
                    modifier = Modifier.size(width = 48.dp, height = 72.dp).clip(AliflixCorners.Card),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = saved.selection.media.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metaLine.isNotBlank()) {
                        Text(
                            text = metaLine,
                            color = AliflixContentSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                AliflixIconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, "Close")
                }
            }

            if (d.state == Download.STATE_COMPLETED) {
                SheetActionRow(
                    icon = Icons.Rounded.PlayArrow,
                    label = "Play",
                    accent = true,
                    onClick = onPlay,
                )
                SheetActionRow(
                    icon = Icons.Rounded.Share,
                    label = "Share",
                    onClick = onShare,
                )
            }
            SheetActionRow(
                icon = Icons.Rounded.Info,
                label = "Properties",
                onClick = onProperties,
            )
            SheetActionRow(
                icon = Icons.Rounded.DeleteOutline,
                label = "Delete",
                destructive = true,
                onClick = onDelete,
            )
        }
    }
}

@Composable internal fun DownloadSettings() {
    val store = rememberDownloads()
    val entries by store.entries.collectAsState()
    var preferred by remember { mutableStateOf(store.preferredTier) }
    Column(verticalArrangement = Arrangement.spacedBy(AliflixSpacing.Small)) {
        Text("Downloads", style = MaterialTheme.typography.labelMedium, color = AliflixContentSecondary)
        AliflixSurface(shape = AliflixCorners.Card,
            level = AliflixSurfaceLevel.Content,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(AliflixSpacing.Small)) {
                Text("Preferred quality")
                AliflixSegmentedControl(Modifier.fillMaxWidth()) {
                    listOf(DownloadQualityTier.LOW,DownloadQualityTier.HIGH).forEach { tier ->
                        val selected=if(tier==DownloadQualityTier.HIGH)preferred!=DownloadQualityTier.LOW else preferred==DownloadQualityTier.LOW
                        Box(Modifier.weight(1f).aliflixSelection(selected,AliflixCorners.Card)
                            .selectable(selected,role=androidx.compose.ui.semantics.Role.RadioButton,onClick={
                                preferred=tier;store.preferences.edit().putString("qualityTier",tier.name).apply()
                            }).heightIn(min=48.dp).testTag("download-preferred-${tier.name.lowercase()}"),contentAlignment=Alignment.Center) {
                            Text(if(tier==DownloadQualityTier.HIGH)"Auto" else tier.label,color=if(selected)AliflixAccentSecondary else AliflixContentSecondary)
                        }
                    }
                }
                HorizontalDivider(color = AliflixBorderSubtle)
                DownloadStorageLimit(store, remember(entries) { store.cache.cacheSpace })
            }
        }
    }
}

internal fun Modifier.downloadAtmosphere(): Modifier = background(
    Brush.linearGradient(listOf(AliflixAtmosphere.Start, AliflixAtmosphere.Middle, AliflixAtmosphere.End))
).drawBehind {
    drawCircle(Brush.radialGradient(listOf(AliflixAtmosphere.Glow, Color.Transparent),
        center = androidx.compose.ui.geometry.Offset(size.width, 0f), radius = size.width * .8f),
        radius = size.width * .8f, center = androidx.compose.ui.geometry.Offset(size.width, 0f))
    repeat(3) { index ->
        drawArc(AliflixAtmosphere.Arc.copy(alpha = AliflixAtmosphere.ArcAlpha - index * AliflixAtmosphere.ArcStep), 95f, 130f, false,
            topLeft = androidx.compose.ui.geometry.Offset(size.width * .45f + index * 18.dp.toPx(), -size.width * .38f),
            size = androidx.compose.ui.geometry.Size(size.width * .9f, size.width * .9f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(.8.dp.toPx()))
    }
}

@Composable private fun DownloadAudioMenu(tracks: List<DownloadAudioTrack>, name: String, enabled: Boolean,
    modifier: Modifier = Modifier, onChoice: (String) -> Unit) {
    Box(modifier) {
        var menu by remember { mutableStateOf(false) }
        TextButton(onClick = { menu = true }, enabled = enabled && tracks.size > 1,
            shape = AliflixCorners.Card, colors = ButtonDefaults.textButtonColors(
                contentColor = AliflixContentPrimary, disabledContentColor = AliflixContentSecondary),
            modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Rounded.Audiotrack, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
            Text("Audio: ${if (tracks.size == 1) tracks.single().label else name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (tracks.size == 1 && tracks.single().original) {
                Spacer(Modifier.width(8.dp))
                Text("Original", fontSize = 10.sp, color = AliflixAccentSecondary,
                    modifier = Modifier.background(AliflixAccentPrimary.copy(alpha = .16f), AliflixCorners.Small).padding(horizontal = 7.dp, vertical = 3.dp))
            }
            if (tracks.size > 1) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
        }
        if (menu) ModalBottomSheet(onDismissRequest = { menu = false }, shape = AliflixCorners.Chrome,
            containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated).copy(alpha = 1f), contentColor = AliflixContentPrimary) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Audio language", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(12.dp))
            (listOf("Default") + (if (tracks.none { it.groupId == "serienstream-source" }) listOf("All tracks") else emptyList()) + tracks.map { it.label }).distinct().forEach { label ->
                Row(Modifier.fillMaxWidth().aliflixSelection(name == label, AliflixCorners.Card)
                    .clickable { onChoice(label); menu = false }.heightIn(min = 54.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(label)
                    if (tracks.any { it.label == label && it.original }) Text("Original", fontSize = 10.sp,
                        color = AliflixAccentSecondary, modifier = Modifier.background(AliflixAccentPrimary.copy(alpha = .16f), AliflixCorners.Small).padding(horizontal = 7.dp, vertical = 3.dp))
                    Spacer(Modifier.weight(1f))
                    AliflixChoiceMark(name==label)
                }
            }
            }
        }
    }
}
