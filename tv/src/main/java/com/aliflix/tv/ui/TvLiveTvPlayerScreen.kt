@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv.ui

import android.annotation.SuppressLint
import android.view.KeyEvent as AndroidKeyEvent
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.aliflix.tvlink.livetv.LiveTvChannel
import com.aliflix.tvlink.livetv.youtubeEmbedHtml
import kotlinx.coroutines.delay

/**
 * Fullscreen 10-foot Android TV Live TV player with:
 * - Native Media3 ExoPlayer + automatic multi-stream failover
 * - WebView fallback for YouTube-only live channels
 * - Authentic D-pad Up/Down & CH+/CH- zapping + transient channel banner
 * - Side Channels drawer without stopping live video + 1-click Favorite toggle
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TvLiveTvPlayerScreen(
    channel: LiveTvChannel,
    countryName: String,
    channels: List<LiveTvChannel>,
    favoriteIds: Set<String>,
    onToggleFavorite: (LiveTvChannel, String) -> Unit,
    onSelectChannel: (LiveTvChannel) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var streamIndex by remember(channel.id) { mutableIntStateOf(0) }
    var useYoutube by remember(channel.id) { mutableStateOf(!channel.hasDirectStream && channel.primaryYoutubeUrl != null) }
    var buffering by remember(channel.id, streamIndex) { mutableStateOf(true) }
    var failed by remember(channel.id, streamIndex, useYoutube) { mutableStateOf(false) }
    var isPlaying by remember(channel.id) { mutableStateOf(true) }
    var hudVisible by remember { mutableStateOf(true) }
    var drawerOpen by remember { mutableStateOf(false) }
    var retryTick by remember(channel.id) { mutableIntStateOf(0) }
    var lastActivity by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val activeUrl = channel.streamUrls.getOrNull(streamIndex)
    val isFav = channel.id in favoriteIds
    val currentIndex = channels.indexOfFirst { it.id == channel.id }

    val rootFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val drawerFirstFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }

    fun bumpActivity() {
        lastActivity = System.currentTimeMillis()
        hudVisible = true
    }

    fun zap(delta: Int) {
        if (channels.size <= 1) return
        val base = if (currentIndex >= 0) currentIndex else 0
        val next = channels[(base + delta + channels.size) % channels.size]
        onSelectChannel(next)
        bumpActivity()
    }

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(false)
            .build()
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    failed = false
                    buffering = false
                }
            }
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlayerError(error: PlaybackException) {
                if (streamIndex + 1 < channel.streamUrls.size) {
                    streamIndex++
                } else if (channel.primaryYoutubeUrl != null) {
                    useYoutube = true
                    failed = false
                    buffering = false
                } else {
                    failed = true
                    buffering = false
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(activeUrl, useYoutube, retryTick) {
        if (useYoutube || activeUrl == null) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            return@LaunchedEffect
        }
        failed = false
        buffering = true
        exoPlayer.setMediaItem(MediaItem.fromUri(activeUrl))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    LaunchedEffect(hudVisible, lastActivity, drawerOpen, failed, isPlaying) {
        if (hudVisible && !drawerOpen && !failed && isPlaying) {
            delay(4_500L)
            hudVisible = false
            runCatching { rootFocus.requestFocus() }
        }
    }

    LaunchedEffect(drawerOpen, hudVisible, failed) {
        delay(40)
        when {
            failed -> runCatching { retryFocus.requestFocus() }
            drawerOpen -> runCatching { drawerFirstFocus.requestFocus() }
            hudVisible -> runCatching { playPauseFocus.requestFocus() }
            else -> runCatching { rootFocus.requestFocus() }
        }
    }

    BackHandler {
        when {
            drawerOpen -> drawerOpen = false
            hudVisible -> {
                hudVisible = false
                runCatching { rootFocus.requestFocus() }
            }
            else -> onBack()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || drawerOpen) return@onPreviewKeyEvent false
                val code = ev.nativeKeyEvent.keyCode
                when {
                    code == AndroidKeyEvent.KEYCODE_CHANNEL_UP -> { zap(1); true }
                    code == AndroidKeyEvent.KEYCODE_CHANNEL_DOWN -> { zap(-1); true }
                    !hudVisible && (ev.key == Key.DirectionUp || ev.key == Key.DirectionRight) -> { zap(1); true }
                    !hudVisible && (ev.key == Key.DirectionDown || ev.key == Key.DirectionLeft) -> { zap(-1); true }
                    !hudVisible && (ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter) -> {
                        bumpActivity(); true
                    }
                    else -> {
                        lastActivity = System.currentTimeMillis()
                        false
                    }
                }
            }
            .focusable(),
    ) {
        if (useYoutube && channel.primaryYoutubeUrl != null) {
            val ytUrl = channel.primaryYoutubeUrl!!
            val webViewDestroyed = remember(ytUrl) { java.util.concurrent.atomic.AtomicBoolean(false) }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(-1, -1)
                        setBackgroundColor(android.graphics.Color.BLACK)
                        isFocusable = false
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val host = request?.url?.host.orEmpty()
                                return !host.contains("youtube") && !host.contains("googlevideo")
                            }
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                view.post {
                                    if (webViewDestroyed.compareAndSet(false, true)) {
                                        runCatching {
                                            (view.parent as? ViewGroup)?.removeView(view)
                                            view.stopLoading()
                                            view.webChromeClient = null
                                            view.destroy()
                                        }
                                    }
                                    failed = true
                                }
                                return true
                            }
                        }
                        loadDataWithBaseURL("https://www.youtube-nocookie.com", youtubeEmbedHtml(ytUrl), "text/html", "UTF-8", null)
                    }
                },
                update = { wv ->
                    if (!webViewDestroyed.get() && wv.tag != ytUrl) {
                        wv.tag = ytUrl
                        wv.loadDataWithBaseURL("https://www.youtube-nocookie.com", youtubeEmbedHtml(ytUrl), "text/html", "UTF-8", null)
                    }
                },
                onRelease = { wv ->
                    if (webViewDestroyed.compareAndSet(false, true)) {
                        runCatching {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.webChromeClient = null
                            wv.destroy()
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        isFocusable = false
                        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        layoutParams = ViewGroup.LayoutParams(-1, -1)
                        player = exoPlayer
                    }
                },
                update = { pv -> if (pv.player !== exoPlayer) pv.player = exoPlayer },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (buffering && !failed && !useYoutube) {
            CircularProgressIndicator(
                color = TvPalette.AccentFocus,
                modifier = Modifier.align(Alignment.Center).size(44.dp),
            )
        }

        if (failed) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(TvPalette.SurfaceElevated.copy(alpha = 0.96f))
                    .padding(horizontal = 36.dp, vertical = 28.dp)
                    .focusGroup(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Text("Unavailable", color = TvPalette.ContentPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvActionButton(
                        "Retry",
                        icon = Icons.Rounded.Refresh,
                        primary = true,
                        onClick = { streamIndex = 0; retryTick++ },
                        modifier = Modifier.focusRequester(retryFocus),
                    )
                    if (channels.size > 1) {
                        TvActionButton("Next", icon = Icons.Rounded.SkipNext, onClick = { zap(1) })
                    }
                    TvActionButton("Back", icon = Icons.AutoMirrored.Rounded.ArrowBack, onClick = onBack)
                }
            }
        }

        // Clean Live TV HUD
        AnimatedVisibility(
            visible = hudVisible && !drawerOpen && !failed,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.76f), Color.Transparent, Color.Transparent, Color.Black.copy(alpha = 0.86f)),
                        ),
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 30.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(channel.flagEmoji, fontSize = 26.sp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            channel.name,
                            color = Color.White,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (useYoutube) Color(0xFFFF5252) else TvPalette.Success))
                            Text(
                                "${if (useYoutube) "YOUTUBE" else "LIVE"}  ·  $countryName",
                                color = TvPalette.ContentSecondary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 32.dp)
                        .focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!useYoutube) {
                        TvActionButton(
                            label = if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = {
                                if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                bumpActivity()
                            },
                            modifier = Modifier.focusRequester(playPauseFocus),
                        )
                    }
                    if (channels.size > 1) {
                        TvActionButton("Prev", icon = Icons.Rounded.SkipPrevious, onClick = { zap(-1) })
                        TvActionButton("Next", icon = Icons.Rounded.SkipNext, onClick = { zap(1) })
                    }
                    TvActionButton(
                        label = if (isFav) "Saved" else "Favorite",
                        icon = if (isFav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        selected = isFav,
                        onClick = { onToggleFavorite(channel, countryName); bumpActivity() },
                        modifier = if (useYoutube) Modifier.focusRequester(playPauseFocus) else Modifier,
                    )
                    if (channels.size > 1) {
                        TvActionButton("Channels", icon = Icons.AutoMirrored.Rounded.List, onClick = { drawerOpen = true })
                    }
                    if (!useYoutube && channel.streamUrls.size > 1) {
                        TvActionButton(
                            label = "Stream ${streamIndex + 1}/${channel.streamUrls.size}",
                            icon = Icons.Rounded.SwapHoriz,
                            onClick = { streamIndex = (streamIndex + 1) % channel.streamUrls.size; bumpActivity() },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    TvActionButton("Back", icon = Icons.AutoMirrored.Rounded.ArrowBack, onClick = onBack)
                }
            }
        }

        // Fast side Channels drawer
        if (drawerOpen) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(420.dp)
                    .fillMaxHeight()
                    .background(TvPalette.SurfacePrimary.copy(alpha = 0.97f))
                    .padding(24.dp)
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Channels", color = TvPalette.ContentPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TvActionButton("Close", icon = Icons.Rounded.Close, onClick = { drawerOpen = false })
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    itemsIndexed(channels, key = { _, ch -> ch.id }) { idx, item ->
                        val active = item.id == channel.id
                        TvCardSurface(
                            onClick = { onSelectChannel(item); drawerOpen = false; bumpActivity() },
                            containerColor = if (active) TvPalette.AccentContainer else TvPalette.SurfaceSecondary,
                            shape = RoundedCornerShape(10.dp),
                            focusedScale = 1.02f,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (active || (currentIndex < 0 && idx == 0)) Modifier.focusRequester(drawerFirstFocus) else Modifier),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    Modifier.size(8.dp).clip(CircleShape)
                                        .background(if (active) TvPalette.Success else Color.White.copy(alpha = 0.24f)),
                                )
                                Text(
                                    item.name,
                                    color = TvPalette.ContentPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (item.id in favoriteIds) {
                                    Icon(Icons.Rounded.Favorite, null, tint = Color(0xFFFF5C8A), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
