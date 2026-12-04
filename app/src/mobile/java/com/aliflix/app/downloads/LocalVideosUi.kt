@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.aliflix.app.downloads

import android.app.Activity
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.aliflix.app.model.MediaType
import com.aliflix.app.ui.common.AliflixChip
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixIconButton
import com.aliflix.app.ui.common.AliflixSpacing
import com.aliflix.app.ui.common.AliflixSurface
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.AliflixAccentPrimary
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import com.aliflix.app.ui.theme.AliflixBorderSubtle
import com.aliflix.app.ui.theme.AliflixContentPrimary
import com.aliflix.app.ui.theme.AliflixContentSecondary
import com.aliflix.app.ui.theme.AliflixContentTertiary
import com.aliflix.app.ui.theme.AliflixError
import com.aliflix.app.ui.theme.AliflixSurfacePrimary
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun rememberLocalVideos(): LocalVideoStore {
    val context = LocalContext.current
    return remember(context) { LocalVideoStore.get(context) }
}

@Composable
internal fun rememberLocalSubtitles(): LocalSubtitleStore {
    val context = LocalContext.current
    return remember(context) { LocalSubtitleStore.get(context) }
}

@Composable
internal fun LocalVideosTab(
    activity: Activity,
    videoStore: LocalVideoStore,
    subtitleStore: LocalSubtitleStore,
    onAddVideos: () -> Unit,
    onStatusMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val entries by videoStore.entries.collectAsState()
    val scanning by videoStore.scanning.collectAsState()
    val allSubtitles by subtitleStore.entries.collectAsState()

    var permissionState by remember { mutableStateOf(videoStore.permissionState()) }
    var filterName by rememberSaveable { mutableStateOf(LocalMediaFilter.ALL.name) }
    var sortName by rememberSaveable { mutableStateOf(LocalMediaSort.RECENT.name) }
    val filter = remember(filterName) { runCatching { LocalMediaFilter.valueOf(filterName) }.getOrDefault(LocalMediaFilter.ALL) }
    val sort = remember(sortName) { runCatching { LocalMediaSort.valueOf(sortName) }.getOrDefault(LocalMediaSort.RECENT) }

    val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
    var activeMenuEntry by remember { mutableStateOf<LocalVideoEntry?>(null) }
    var propertiesEntry by remember { mutableStateOf<LocalVideoEntry?>(null) }
    var pendingSubtitleEntry by remember { mutableStateOf<LocalVideoEntry?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionState = videoStore.permissionState()
        scope.launch { videoStore.refresh() }
    }

    val subtitlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val target = pendingSubtitleEntry
        pendingSubtitleEntry = null
        if (uri != null && target != null) {
            scope.launch {
                val result = subtitleStore.importFromUri(context, uri, target.subtitleTargetKeys())
                result.onSuccess {
                    onStatusMessage("Subtitle added")
                }.onFailure { error ->
                    onStatusMessage(error.message?.takeIf(String::isNotBlank) ?: "Unsupported file")
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        permissionState = videoStore.permissionState()
        videoStore.refresh()
    }

    DisposableEffect(lifecycleOwner, videoStore) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionState = videoStore.permissionState()
                scope.launch { videoStore.refresh() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        var debounceJob: Job? = null
        val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                debounceJob?.cancel()
                debounceJob = scope.launch {
                    delay(450)
                    videoStore.refresh()
                }
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                contentObserver,
            )
        }
        onDispose {
            debounceJob?.cancel()
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { context.contentResolver.unregisterContentObserver(contentObserver) }
        }
    }

    val displayItems = remember(entries, filter, sort) {
        LocalVideoStore.groupedCatalog(entries, filter, sort)
    }
    val hasBothTypes = remember(entries) {
        entries.any { it.effectiveMediaType == MediaType.MOVIE } &&
            entries.any { it.effectiveMediaType == MediaType.TV }
    }

    val listState = rememberLazyListState()

    fun launchEntry(entry: LocalVideoEntry, startFromBeginning: Boolean = false) {
        val launched = LocalMediaPlaybackBridge.launchLocalVideo(activity, entry, startFromBeginning)
        if (!launched) onStatusMessage("File unavailable")
    }

    fun shareEntry(entry: LocalVideoEntry) {
        scope.launch {
            DownloadShareHelper.shareLocalVideo(activity, entry).onFailure {
                onStatusMessage(it.message?.takeIf(String::isNotBlank) ?: "Unavailable")
            }
        }
    }

    propertiesEntry?.let { target ->
        val freshTarget = entries.firstOrNull { it.id == target.id } ?: target
        val attached = remember(allSubtitles, freshTarget) {
            subtitleStore.subtitlesFor(freshTarget.subtitleTargetKeys())
        }
        var model by remember(freshTarget.id) {
            mutableStateOf(MediaPropertiesInspector.initialLocalProperties(freshTarget, attached))
        }
        LaunchedEffect(freshTarget.id, attached) {
            model = MediaPropertiesInspector.inspectLocalVideo(context, freshTarget, attached)
        }
        MediaPropertiesSheet(
            model = model,
            onDismiss = { propertiesEntry = null },
        )
    }

    activeMenuEntry?.let { target ->
        val freshTarget = entries.firstOrNull { it.id == target.id } ?: target
        val attached = remember(allSubtitles, freshTarget) {
            subtitleStore.subtitlesFor(freshTarget.subtitleTargetKeys())
        }
        LocalVideoActionSheet(
            entry = freshTarget,
            attachedSubtitles = attached,
            onPlay = {
                activeMenuEntry = null
                launchEntry(freshTarget, startFromBeginning = false)
            },
            onStartOver = {
                activeMenuEntry = null
                launchEntry(freshTarget, startFromBeginning = true)
            },
            onShare = {
                activeMenuEntry = null
                shareEntry(freshTarget)
            },
            onProperties = {
                activeMenuEntry = null
                propertiesEntry = freshTarget
            },
            onAddSubtitle = {
                activeMenuEntry = null
                pendingSubtitleEntry = freshTarget
                subtitlePicker.launch(arrayOf("*/*"))
            },
            onRemoveSubtitle = { sub ->
                subtitleStore.remove(sub.id)
            },
            onRefreshInfo = {
                activeMenuEntry = null
                videoStore.requestRematch(freshTarget.id)
            },
            onRemove = {
                activeMenuEntry = null
                videoStore.remove(context, freshTarget.id)
            },
            onDismiss = { activeMenuEntry = null },
        )
    }

    Column(modifier = modifier.fillMaxSize().testTag("local-videos-section")) {
        if (scanning && entries.isEmpty()) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AliflixSpacing.Content),
                color = AliflixAccentPrimary,
                trackColor = Color.White.copy(alpha = 0.08f),
            )
        }

        if (entries.isEmpty() && !scanning) {
            LocalEmptyState(
                permissionState = permissionState,
                onRequestPermission = { permissionLauncher.launch(LocalVideoStore.requiredPermissions()) },
                onAddFiles = onAddVideos,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            if (permissionState != LocalMediaPermissionState.GRANTED) {
                LocalPermissionRow(
                    permissionState = permissionState,
                    onAllow = { permissionLauncher.launch(LocalVideoStore.requiredPermissions()) },
                    onAddFiles = onAddVideos,
                    modifier = Modifier.padding(horizontal = AliflixSpacing.Content, vertical = 6.dp),
                )
            }

            if (entries.size >= 2) {
                LocalFilterSortBar(
                    showTypeFilters = hasBothTypes,
                    selectedFilter = filter,
                    onSelectFilter = { filterName = it.name },
                    sort = sort,
                    onCycleSort = {
                        val next = when (sort) {
                            LocalMediaSort.RECENT -> LocalMediaSort.TITLE
                            LocalMediaSort.TITLE -> LocalMediaSort.SIZE
                            LocalMediaSort.SIZE -> LocalMediaSort.RECENT
                        }
                        sortName = next.name
                    },
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = AliflixSpacing.Content,
                    end = AliflixSpacing.Content,
                    top = 6.dp,
                    bottom = 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(AliflixSpacing.Medium),
            ) {
                items(displayItems, key = { it.stableKey }) { item ->
                    when (item) {
                        is LocalCatalogDisplayItem.Single -> {
                            val hasSub = remember(allSubtitles, item.entry) {
                                subtitleStore.hasSubtitlesFor(item.entry.subtitleTargetKeys())
                            }
                            LocalVideoCard(
                                entry = item.entry,
                                hasSubtitles = hasSub,
                                onPlay = { launchEntry(item.entry) },
                                onShare = { shareEntry(item.entry) },
                                onRemove = { videoStore.remove(context, item.entry.id) },
                                onOpenMenu = { activeMenuEntry = item.entry },
                            )
                        }
                        is LocalCatalogDisplayItem.Series -> {
                            val expanded = expandedGroups[item.group.groupKey] == true
                            LocalSeriesCard(
                                group = item.group,
                                expanded = expanded,
                                hasSubtitlesFor = { ep -> subtitleStore.hasSubtitlesFor(ep.subtitleTargetKeys()) },
                                onToggleExpanded = {
                                    expandedGroups[item.group.groupKey] = !expanded
                                },
                                onPlayEpisode = { ep -> launchEntry(ep) },
                                onShareEpisode = { ep -> shareEntry(ep) },
                                onOpenEpisodeMenu = { ep -> activeMenuEntry = ep },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalPermissionRow(
    permissionState: LocalMediaPermissionState,
    onAllow: () -> Unit,
    onAddFiles: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AliflixSurface(
        modifier = modifier.fillMaxWidth(),
        shape = AliflixCorners.Card,
        level = AliflixSurfaceLevel.Content,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.FolderOpen,
                contentDescription = null,
                tint = AliflixAccentSecondary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Device videos",
                color = AliflixContentPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (permissionState == LocalMediaPermissionState.PARTIAL) {
                TextButton(
                    onClick = onAllow,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("Select more", color = AliflixAccentSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                TextButton(
                    onClick = onAddFiles,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("Add files", color = AliflixContentPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                FilledTonalButton(
                    onClick = onAllow,
                    shape = AliflixCorners.Small,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = AliflixAccentPrimary.copy(alpha = 0.22f),
                        contentColor = AliflixAccentSecondary,
                    ),
                ) {
                    Text("Allow", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun LocalFilterSortBar(
    showTypeFilters: Boolean,
    selectedFilter: LocalMediaFilter,
    onSelectFilter: (LocalMediaFilter) -> Unit,
    sort: LocalMediaSort,
    onCycleSort: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AliflixSpacing.Content, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showTypeFilters) {
            LocalMediaFilter.entries.forEach { option ->
                val active = option == selectedFilter
                AliflixChip(
                    selected = active,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                    modifier = Modifier.clickable { onSelectFilter(option) },
                ) {
                    Text(
                        text = option.label,
                        color = if (active) AliflixAccentSecondary else AliflixContentSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        AliflixChip(
            selected = sort != LocalMediaSort.RECENT,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
            modifier = Modifier.clickable(onClick = onCycleSort),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.AutoMirrored.Rounded.Sort, null, tint = AliflixAccentSecondary, modifier = Modifier.size(13.dp))
                Text(sort.label, color = AliflixContentPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun LocalEmptyState(
    permissionState: LocalMediaPermissionState,
    onRequestPermission: () -> Unit,
    onAddFiles: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(AliflixSpacing.Large),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Rounded.VideoLibrary,
            contentDescription = null,
            tint = AliflixContentTertiary,
            modifier = Modifier.size(38.dp),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "No videos",
            color = AliflixContentSecondary,
            style = MaterialTheme.typography.titleSmall,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (permissionState == LocalMediaPermissionState.DENIED) {
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = AliflixCorners.Card,
                    colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                ) {
                    Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Allow access", fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = onAddFiles,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = AliflixCorners.Card,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated),
                        contentColor = AliflixContentPrimary,
                    ),
                ) {
                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add files", fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = onAddFiles,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = AliflixCorners.Card,
                    colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                ) {
                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add files", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun LocalVideoCard(
    entry: LocalVideoEntry,
    hasSubtitles: Boolean,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onRemove: () -> Unit,
    onOpenMenu: () -> Unit,
) {
    val thumbModel: Any? = remember(entry.matchedMedia, entry.thumbnailPath) {
        entry.matchedMedia?.backdropUrl
            ?: entry.matchedMedia?.posterUrl
            ?: entry.thumbnailPath?.let(::File)?.takeIf(File::isFile)
    }
    val dateLabel = remember(entry.dateModifiedSeconds, entry.dateAddedSeconds, entry.addedAtMs) {
        formatCompactFileDate(entry.bestDateMs)
    }
    val metaLine = remember(entry) {
        buildList {
            if (entry.effectiveMediaType == MediaType.TV && entry.seasonNumber != null && entry.episodeNumber != null) {
                add("S${entry.seasonNumber} E${entry.episodeNumber}")
            }
            if (entry.effectiveYear.isNotBlank()) add(entry.effectiveYear)
            if (entry.resolutionLabel.isNotBlank()) add(entry.resolutionLabel)
            if (entry.sizeBytes > 0L) add(downloadSize(entry.sizeBytes))
        }.joinToString(" · ")
    }
    val durationLabel = remember(entry.durationMs) { formatLocalDuration(entry.durationMs) }
    val progress = entry.progress

    AliflixSurface(
        onClick = onPlay,
        shape = AliflixCorners.Panel,
        modifier = Modifier.fillMaxWidth().testTag("local-video-card-${entry.id}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AliflixSpacing.Medium),
            ) {
                LocalThumbnailBox(
                    model = thumbModel,
                    badge = durationLabel,
                    progressFraction = progress?.progressFraction ?: 0f,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = entry.displayTitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = AliflixContentPrimary,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (metaLine.isNotBlank()) {
                        Text(
                            text = metaLine,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = AliflixContentSecondary,
                            fontSize = 12.sp,
                        )
                    }
                    val statusLabel = when {
                        !entry.available -> "Unavailable"
                        progress?.completed == true -> "Watched"
                        progress?.resumeEligible == true && progress.remainingMinutes >= 1 -> "${progress.remainingMinutes}m left"
                        progress?.resumeEligible == true -> "${(progress.progressFraction * 100).toInt().coerceIn(1, 99)}%"
                        else -> ""
                    }
                    if (hasSubtitles || statusLabel.isNotBlank()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (hasSubtitles) {
                                Text(
                                    text = "SUB",
                                    color = AliflixAccentSecondary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(AliflixCorners.Small)
                                        .background(AliflixAccentPrimary.copy(alpha = 0.20f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            if (statusLabel.isNotBlank()) {
                                Text(
                                    text = statusLabel,
                                    color = if (!entry.available) AliflixError else AliflixAccentSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                AliflixIconButton(
                    onClick = onOpenMenu,
                    modifier = Modifier.size(36.dp).testTag("local-menu-${entry.id}"),
                ) {
                    Icon(Icons.Rounded.MoreVert, "Options", tint = AliflixContentSecondary, modifier = Modifier.size(20.dp))
                }
            }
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
                    if (entry.available) {
                        AliflixIconButton(
                            onClick = onShare,
                            modifier = Modifier.size(38.dp).testTag("local-share-${entry.id}"),
                        ) {
                            Icon(Icons.Rounded.Share, "Share", tint = AliflixContentSecondary, modifier = Modifier.size(19.dp))
                        }
                    }
                    FilledIconButton(
                        modifier = Modifier.size(40.dp),
                        shape = AliflixCorners.Card,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = AliflixAccentPrimary,
                            contentColor = Color.White,
                        ),
                        onClick = onPlay,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, "Play", modifier = Modifier.size(24.dp))
                    }
                    AliflixIconButton(
                        onClick = onRemove,
                        modifier = Modifier.size(38.dp).testTag("local-delete-${entry.id}"),
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, "Remove", tint = AliflixContentSecondary, modifier = Modifier.size(19.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalSeriesCard(
    group: LocalSeriesGroup,
    expanded: Boolean,
    hasSubtitlesFor: (LocalVideoEntry) -> Boolean,
    onToggleExpanded: () -> Unit,
    onPlayEpisode: (LocalVideoEntry) -> Unit,
    onShareEpisode: (LocalVideoEntry) -> Unit,
    onOpenEpisodeMenu: (LocalVideoEntry) -> Unit,
) {
    val thumbModel: Any? = remember(group) {
        group.backdropUrl
            ?: group.posterUrl
            ?: group.thumbnailPath?.let(::File)?.takeIf(File::isFile)
    }
    val nextEpisode = remember(group) { group.nextResumeEpisode }
    val seasonSummary = remember(group) {
        val seasons = group.seasonNumbers
        val seasonText = when {
            seasons.isEmpty() -> ""
            seasons.size == 1 -> "S${seasons.first()}"
            else -> "S${seasons.first()}–S${seasons.last()}"
        }
        listOfNotNull(
            seasonText.takeIf(String::isNotBlank),
            "${group.episodes.size} episodes",
        ).joinToString(" · ")
    }

    AliflixSurface(
        shape = AliflixCorners.Panel,
        modifier = Modifier.fillMaxWidth().testTag("local-series-card-${group.groupKey}"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AliflixSpacing.Medium),
            ) {
                LocalThumbnailBox(
                    model = thumbModel,
                    badge = "${group.episodes.size} ep",
                    progressFraction = nextEpisode.progress?.progressFraction ?: 0f,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = group.title,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = AliflixContentPrimary,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = seasonSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = AliflixContentSecondary,
                        fontSize = 12.sp,
                    )
                    nextEpisode.seasonNumber?.let { s ->
                        nextEpisode.episodeNumber?.let { e ->
                            Text(
                                text = "S$s E$e",
                                color = AliflixAccentSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                FilledIconButton(
                    modifier = Modifier.size(48.dp),
                    shape = AliflixCorners.Card,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = AliflixAccentPrimary,
                        contentColor = Color.White,
                    ),
                    onClick = { onPlayEpisode(nextEpisode) },
                ) {
                    Icon(Icons.Rounded.PlayArrow, "Play", modifier = Modifier.size(28.dp))
                }
                AliflixIconButton(onClick = onToggleExpanded) {
                    Icon(
                        if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        if (expanded) "Collapse" else "Expand",
                        tint = AliflixContentSecondary,
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    group.episodes.forEach { ep ->
                        val hasSub = hasSubtitlesFor(ep)
                        val epDate = formatCompactFileDate(ep.bestDateMs)
                        val epMeta = buildList {
                            val dur = formatLocalDuration(ep.durationMs)
                            if (dur.isNotBlank()) add(dur)
                            if (ep.resolutionLabel.isNotBlank()) add(ep.resolutionLabel)
                            if (ep.sizeBytes > 0L) add(downloadSize(ep.sizeBytes))
                            if (epDate.isNotBlank()) add(epDate)
                        }.joinToString(" · ")
                        AliflixSurface(
                            onClick = { onPlayEpisode(ep) },
                            shape = AliflixCorners.Card,
                            level = AliflixSurfaceLevel.Elevated,
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "S${ep.seasonNumber ?: 1} E${ep.episodeNumber ?: 1}",
                                        color = AliflixAccentSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = ep.episodeTitleHint.ifBlank { "Episode ${ep.episodeNumber ?: 1}" },
                                            color = AliflixContentPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (epMeta.isNotBlank()) {
                                            Text(
                                                text = epMeta,
                                                color = AliflixContentSecondary,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (hasSub) {
                                        Text(
                                            text = "SUB",
                                            color = AliflixAccentSecondary,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clip(AliflixCorners.Small)
                                                .background(AliflixAccentPrimary.copy(alpha = 0.20f))
                                                .padding(horizontal = 5.dp, vertical = 2.dp),
                                        )
                                    }
                                    if (ep.available) {
                                        AliflixIconButton(
                                            onClick = { onShareEpisode(ep) },
                                            modifier = Modifier.size(34.dp).testTag("local-share-${ep.id}"),
                                        ) {
                                            Icon(Icons.Rounded.Share, "Share", tint = AliflixContentSecondary, modifier = Modifier.size(17.dp))
                                        }
                                    }
                                    AliflixIconButton(
                                        onClick = { onOpenEpisodeMenu(ep) },
                                        modifier = Modifier.size(34.dp).testTag("local-menu-${ep.id}"),
                                    ) {
                                        Icon(Icons.Rounded.MoreVert, "Options", tint = AliflixContentSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                                val fraction = ep.progress?.progressFraction ?: 0f
                                if (fraction > 0f) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(2.5.dp)
                                            .background(Color.White.copy(alpha = 0.12f)),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(fraction.coerceIn(0.03f, 1f))
                                                .height(2.5.dp)
                                                .background(AliflixAccentSecondary),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalThumbnailBox(
    model: Any?,
    badge: String,
    progressFraction: Float,
) {
    Box(
        modifier = Modifier
            .size(width = 112.dp, height = 64.dp)
            .clip(AliflixCorners.Card)
            .background(AliflixSurfacePrimary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Movie,
            contentDescription = null,
            tint = AliflixContentTertiary,
            modifier = Modifier.size(24.dp),
        )
        if (model != null) {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (badge.isNotBlank()) {
            Text(
                text = badge,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .clip(AliflixCorners.Small)
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        if (progressFraction > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color.White.copy(alpha = 0.18f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progressFraction.coerceIn(0.03f, 1f))
                        .height(3.dp)
                        .background(AliflixAccentSecondary),
                )
            }
        }
    }
}

@Composable
private fun LocalVideoActionSheet(
    entry: LocalVideoEntry,
    attachedSubtitles: List<UploadedSubtitleEntry>,
    onPlay: () -> Unit,
    onStartOver: () -> Unit,
    onShare: () -> Unit,
    onProperties: () -> Unit,
    onAddSubtitle: () -> Unit,
    onRemoveSubtitle: (UploadedSubtitleEntry) -> Unit,
    onRefreshInfo: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val thumbModel: Any? = remember(entry.matchedMedia, entry.thumbnailPath) {
        entry.matchedMedia?.backdropUrl
            ?: entry.matchedMedia?.posterUrl
            ?: entry.thumbnailPath?.let(::File)?.takeIf(File::isFile)
    }
    val metaLine = remember(entry) {
        buildList {
            if (entry.effectiveMediaType == MediaType.TV && entry.seasonNumber != null && entry.episodeNumber != null) {
                add("S${entry.seasonNumber} E${entry.episodeNumber}")
            }
            val dur = formatLocalDuration(entry.durationMs)
            if (dur.isNotBlank()) add(dur)
            if (entry.resolutionLabel.isNotBlank()) add(entry.resolutionLabel)
            if (entry.sizeBytes > 0L) add(downloadSize(entry.sizeBytes))
        }.joinToString(" · ")
    }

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
                LocalThumbnailBox(model = thumbModel, badge = "", progressFraction = 0f)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = entry.displayTitle,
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

            SheetActionRow(
                icon = Icons.Rounded.PlayArrow,
                label = if (entry.progress?.resumeEligible == true) "Resume" else "Play",
                accent = true,
                onClick = onPlay,
            )
            if (entry.progress != null && entry.progress.positionMs > 0L) {
                SheetActionRow(
                    icon = Icons.Rounded.Replay,
                    label = "Start over",
                    onClick = onStartOver,
                )
            }
            SheetActionRow(
                icon = Icons.Rounded.Subtitles,
                label = "Add subtitle",
                onClick = onAddSubtitle,
            )

            if (attachedSubtitles.isNotEmpty()) {
                Text(
                    text = "SUBTITLES",
                    color = AliflixAccentSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                )
                attachedSubtitles.forEach { sub ->
                    AliflixSurface(shape = AliflixCorners.Card, level = AliflixSurfaceLevel.Content) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Rounded.Subtitles, null, tint = AliflixAccentSecondary, modifier = Modifier.size(18.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = sub.displayName,
                                    color = AliflixContentPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = sub.languageName,
                                    color = AliflixContentSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                            AliflixIconButton(onClick = { onRemoveSubtitle(sub) }) {
                                Icon(Icons.Rounded.Close, "Remove subtitle", tint = AliflixContentSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            if (entry.available) {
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
                icon = Icons.Rounded.Refresh,
                label = "Refresh info",
                onClick = onRefreshInfo,
            )
            SheetActionRow(
                icon = Icons.Rounded.DeleteOutline,
                label = "Remove",
                destructive = true,
                onClick = onRemove,
            )
        }
    }
}

@Composable
internal fun SheetActionRow(
    icon: ImageVector,
    label: String,
    accent: Boolean = false,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = when {
        destructive -> AliflixError
        accent -> AliflixAccentSecondary
        else -> AliflixContentPrimary
    }
    AliflixSurface(
        onClick = onClick,
        shape = AliflixCorners.Card,
        level = if (accent) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Content,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
            Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
