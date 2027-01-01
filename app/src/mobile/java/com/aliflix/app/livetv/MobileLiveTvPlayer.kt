@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.livetv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
import com.aliflix.app.tv.TvLinkDialog
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixSurface
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.*
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvStream
import com.aliflix.tvlink.livetv.LiveTvChannel
import com.aliflix.tvlink.livetv.youtubeEmbedHtml
import kotlinx.coroutines.delay

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MobileLiveTvPlayer(
    channel: LiveTvChannel,
    countryName: String,
    channels: List<LiveTvChannel>,
    favoriteIds: Set<String>,
    onToggleFavorite: (LiveTvChannel, String) -> Unit,
    onSelectChannel: (LiveTvChannel) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    var streamIndex by remember(channel.id) { mutableIntStateOf(0) }
    var useYoutube by remember(channel.id) { mutableStateOf(!channel.hasDirectStream && channel.primaryYoutubeUrl != null) }
    var buffering by remember(channel.id, streamIndex) { mutableStateOf(true) }
    var failed by remember(channel.id, streamIndex, useYoutube) { mutableStateOf(false) }
    var isPlaying by remember(channel.id) { mutableStateOf(true) }
    var muted by remember { mutableStateOf(false) }
    var controlsVisible by remember(channel.id) { mutableStateOf(true) }
    var tvLinkVisible by remember { mutableStateOf(false) }
    var retryTick by remember(channel.id) { mutableIntStateOf(0) }

    val activeStreamUrl = channel.streamUrls.getOrNull(streamIndex)
    val isFav = channel.id in favoriteIds
    val currentIndex = channels.indexOfFirst { it.id == channel.id }

    fun leavePlayer() {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onBack()
    }

    BackHandler { leavePlayer() }
    DisposableEffect(Unit) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Auto-hide HUD after 4 s when playing native video
    LaunchedEffect(controlsVisible, isPlaying, useYoutube, failed) {
        if (controlsVisible && isPlaying && !useYoutube && !failed) {
            delay(4_000L)
            controlsVisible = false
        }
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

    LaunchedEffect(activeStreamUrl, useYoutube, retryTick) {
        if (useYoutube || activeStreamUrl == null) {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            return@LaunchedEffect
        }
        failed = false
        buffering = true
        exoPlayer.setMediaItem(MediaItem.fromUri(activeStreamUrl))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    LaunchedEffect(muted) {
        exoPlayer.volume = if (muted) 0f else 1f
    }

    if (tvLinkVisible) {
        TvLinkDialog(
            onDismiss = { tvLinkVisible = false },
            playback = {
                val url = activeStreamUrl ?: return@TvLinkDialog null
                TvPlayback(
                    stream = TvStream(url = url),
                    title = "${channel.flagEmoji} ${channel.name}",
                    positionMs = 0L,
                )
            },
            onStarted = { exoPlayer.pause() },
        )
    }

    fun zap(delta: Int) {
        if (channels.size <= 1) return
        val base = if (currentIndex >= 0) currentIndex else 0
        val next = channels[(base + delta + channels.size) % channels.size]
        onSelectChannel(next)
    }

    val videoBox: @Composable (Modifier) -> Unit = { boxMod ->
        Box(
            modifier = boxMod
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    if (!useYoutube) controlsVisible = !controlsVisible
                },
        ) {
            if (useYoutube && channel.primaryYoutubeUrl != null) {
                val ytUrl = channel.primaryYoutubeUrl!!
                val webViewDestroyed = remember(ytUrl) { java.util.concurrent.atomic.AtomicBoolean(false) }
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(-1, -1)
                            setBackgroundColor(android.graphics.Color.BLACK)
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
                    color = AliflixAccentSecondary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.align(Alignment.Center).size(38.dp),
                )
            }

            if (failed) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Unavailable", color = AliflixContentPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { streamIndex = 0; retryTick++ },
                            colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                        ) { Text("Retry", fontWeight = FontWeight.Bold) }
                        if (channels.size > 1) {
                            FilledTonalButton(onClick = { zap(1) }) { Text("Next") }
                        }
                    }
                }
            }

            // Sleek HUD overlay (always show slim top bar for YouTube fallback so user can exit/favorite)
            AnimatedVisibility(
                visible = controlsVisible || useYoutube || failed,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize()) {
                    // Top bar
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.88f), Color.Black.copy(alpha = 0.42f), Color.Transparent)))
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        IconButton(onClick = ::leavePlayer) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White)
                        }
                        Text(channel.flagEmoji, fontSize = 18.sp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                channel.name,
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(6.dp).clip(CircleShape).background(if (useYoutube) Color(0xFFFF5252) else AliflixSuccess))
                                Text(
                                    if (useYoutube) "YOUTUBE" else "LIVE",
                                    color = Color.White.copy(alpha = 0.85f),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 1.sp,
                                )
                            }
                        }
                        IconButton(
                            onClick = { onToggleFavorite(channel, countryName) },
                            modifier = Modifier.testTag("live-tv-player-favorite"),
                        ) {
                            Icon(
                                if (isFav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                "Favorite",
                                tint = if (isFav) Color(0xFFFF5C8A) else Color.White,
                            )
                        }
                        if (!useYoutube && activeStreamUrl != null) {
                            IconButton(onClick = { tvLinkVisible = true }) {
                                Icon(Icons.Rounded.Tv, "Play on TV", tint = Color.White)
                            }
                        }
                        IconButton(
                            onClick = {
                                activity?.requestedOrientation = if (isLandscape) {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                                } else {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                }
                            },
                        ) {
                            Icon(
                                if (isLandscape) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                "Fullscreen",
                                tint = Color.White,
                            )
                        }
                    }

                    // Bottom bar (native IPTV controls)
                    if (!useYoutube) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.80f))))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (channels.size > 1) {
                                IconButton(onClick = { zap(-1) }) {
                                    Icon(Icons.Rounded.SkipPrevious, "Previous", tint = Color.White)
                                }
                            }
                            IconButton(onClick = { if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play() }) {
                                Icon(
                                    if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    "Play or pause",
                                    tint = Color.White,
                                )
                            }
                            if (channels.size > 1) {
                                IconButton(onClick = { zap(1) }) {
                                    Icon(Icons.Rounded.SkipNext, "Next", tint = Color.White)
                                }
                            }
                            IconButton(onClick = { muted = !muted }) {
                                Icon(
                                    if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                    "Mute",
                                    tint = Color.White,
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (channel.streamUrls.size > 1) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color.White.copy(alpha = 0.16f))
                                        .clickable { streamIndex = (streamIndex + 1) % channel.streamUrls.size }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        "${streamIndex + 1}/${channel.streamUrls.size}",
                                        color = Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (isLandscape) {
        videoBox(Modifier.fillMaxSize())
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(AliflixBackgroundBase)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            videoBox(Modifier.fillMaxWidth().aspectRatio(16f / 9f))

            // Quick Zapper list right beneath portrait player
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(countryName, color = AliflixContentPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("${channels.size}", color = AliflixAccentSecondary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(channels, key = { it.id }) { item ->
                    val active = item.id == channel.id
                    val itemFav = item.id in favoriteIds
                    AliflixSurface(
                        onClick = { onSelectChannel(item) },
                        level = if (active) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Content,
                        shape = AliflixCorners.Card,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                Modifier.size(8.dp).clip(CircleShape)
                                    .background(if (active) AliflixSuccess else Color.White.copy(alpha = 0.22f)),
                            )
                            Text(
                                item.name,
                                color = AliflixContentPrimary,
                                fontSize = 14.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (item.languageBadge.isNotBlank()) {
                                Text(item.languageBadge, color = AliflixContentTertiary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                            IconButton(onClick = { onToggleFavorite(item, countryName) }, modifier = Modifier.size(38.dp)) {
                                Icon(
                                    if (itemFav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                    "Favorite",
                                    tint = if (itemFav) Color(0xFFFF5C8A) else AliflixContentTertiary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
