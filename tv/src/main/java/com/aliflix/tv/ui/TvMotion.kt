@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import com.aliflix.tv.TvDeviceProfile
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.request.ImageRequest
import coil.size.Precision

/** Provided once at root in TvActivity so cards never query ActivityManager repeatedly. */
val LocalTvDeviceProfile = staticCompositionLocalOf<TvDeviceProfile?> { null }

@Composable
fun rememberReducedTvMotion(): Boolean =
    (LocalTvDeviceProfile.current ?: TvDeviceProfile.get(LocalContext.current)).isConstrainedTv

/**
 * Explicitly sized RGB_565 Coil request so weak Mali/low-RAM TV GPUs decode
 * at exact card resolution with half the VRAM of ARGB_8888.
 */
@Composable
fun rememberTvImageRequest(
    url: String,
    widthDp: Dp,
    heightDp: Dp,
    crossfade: Boolean = false,
    maxWidthPx: Int = Int.MAX_VALUE,
    maxHeightPx: Int = Int.MAX_VALUE,
): ImageRequest {
    val context = LocalContext.current
    val density = LocalDensity.current
    val wPx = with(density) { widthDp.roundToPx().coerceIn(1, maxWidthPx.coerceAtLeast(1)) }
    val hPx = with(density) { heightDp.roundToPx().coerceIn(1, maxHeightPx.coerceAtLeast(1)) }
    return remember(url, wPx, hPx, crossfade) {
        ImageRequest.Builder(context)
            .data(url.ifBlank { null })
            .size(wPx, hPx)
            .precision(Precision.INEXACT)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowRgb565(true)
            .crossfade(crossfade)
            .build()
    }
}

/**
 * Single-node focusable + clickable TV card surface.
 * CRITICAL INVARIANT: Never stack .focusable() before .clickable() on the same node —
 * .clickable() already registers the single FocusTargetNode and handles DPAD_CENTER/ENTER.
 * Zero shadowElevation so slow TV GPUs stay locked at smooth frame rates.
 */
@Composable
fun TvCardSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    focusedScale: Float = 1.05f,
    focusedRingWidth: Dp = 2.dp,
    focusedRingColor: Color = TvPalette.ContentPrimary,
    containerColor: Color = TvPalette.SurfacePrimary,
    onFocused: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    val reduced = rememberReducedTvMotion()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val targetScale = when {
        pressed -> 0.97f
        focused -> if (reduced) minOf(focusedScale, 1.03f) else focusedScale
        else -> 1f
    }
    val layerModifier = if (reduced) {
        if (focused || pressed) Modifier.graphicsLayer {
            scaleX = targetScale
            scaleY = targetScale
        } else Modifier
    } else {
        val scale by animateFloatAsState(
            targetValue = targetScale,
            animationSpec = tween(durationMillis = 115),
            label = "tv-card-scale",
        )
        Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    }
    LaunchedEffect(focused) {
        if (focused) onFocused?.invoke()
    }
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = null,
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = null,
            onClick = onClick,
        )
    }

    Box(
        modifier = modifier
            .zIndex(if (focused) 2f else 0f)
            .then(layerModifier)
            .clip(shape)
            .background(containerColor, shape)
            .border(
                width = if (focused) focusedRingWidth else 0.dp,
                color = if (focused) focusedRingColor else Color.Transparent,
                shape = shape,
            )
            .then(clickModifier),
        content = { content(focused) },
    )
}

/**
 * Netflix/Max-style sleek rounded-rectangle TV action button (single clickable/focusable node).
 */
@Composable
fun TvActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    destructive: Boolean = false,
    selected: Boolean = false,
    fillProgress: Float? = null,
    onFocused: (() -> Unit)? = null,
) {
    val reduced = rememberReducedTvMotion()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val targetScale = when {
        pressed -> 0.96f
        focused -> if (reduced) 1.03f else 1.04f
        else -> 1f
    }
    val targetBg = when {
        destructive && focused -> TvPalette.Error
        destructive -> TvPalette.Error.copy(alpha = 0.22f)
        primary && focused -> TvPalette.ContentPrimary
        primary -> TvPalette.AccentPrimary
        focused -> TvPalette.ContentPrimary
        selected -> TvPalette.AccentContainer
        else -> Color.White.copy(alpha = 0.13f)
    }
    val targetFg = when {
        destructive && focused -> TvPalette.Background
        destructive -> TvPalette.Error
        focused -> TvPalette.Background
        selected -> TvPalette.AccentFocus
        else -> TvPalette.ContentPrimary
    }
    val layerModifier: Modifier
    val bg: Color
    val fg: Color
    if (reduced) {
        layerModifier = if (focused || pressed) Modifier.graphicsLayer {
            scaleX = targetScale
            scaleY = targetScale
        } else Modifier
        bg = targetBg
        fg = targetFg
    } else {
        val animatedScale by animateFloatAsState(
            targetValue = targetScale,
            animationSpec = tween(durationMillis = 110),
            label = "tv-btn-scale",
        )
        val animatedBg by animateColorAsState(
            targetValue = targetBg,
            animationSpec = tween(110),
            label = "tv-btn-bg",
        )
        val animatedFg by animateColorAsState(
            targetValue = targetFg,
            animationSpec = tween(110),
            label = "tv-btn-fg",
        )
        layerModifier = Modifier.graphicsLayer {
            scaleX = animatedScale
            scaleY = animatedScale
        }
        bg = animatedBg
        fg = animatedFg
    }
    val shape = RoundedCornerShape(8.dp)
    LaunchedEffect(focused) {
        if (focused) onFocused?.invoke()
    }

    Box(
        modifier = modifier
            .zIndex(if (focused) 2f else 0f)
            .then(layerModifier)
            .clip(shape)
            .background(bg, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .height(42.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (fillProgress != null) {
            Box(
                modifier = Modifier.matchParentSize(),
                contentAlignment = Alignment.BottomStart,
            ) {
                Box(
                    Modifier
                        .height(4.dp)
                        .fillMaxWidth(fillProgress.coerceIn(0f, 1f))
                        .background(if (focused) TvPalette.AccentPrimary else TvPalette.ContentPrimary),
                )
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            }
            Text(
                text = label,
                color = fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * Flat borderless Netflix/Max underlined tab — zero pill box clutter.
 */
@Composable
fun TvUnderlineTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    badgeDot: Boolean = false,
    countBadge: Int? = null,
    horizontalPadding: Dp = 14.dp,
    fontSizeSp: Float = 15f,
    onFocused: (() -> Unit)? = null,
) {
    val reduced = rememberReducedTvMotion()
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val targetScale = when {
        pressed -> 0.96f
        focused -> if (reduced) 1.03f else 1.04f
        else -> 1f
    }
    val layerModifier = if (reduced) {
        if (focused || pressed) Modifier.graphicsLayer {
            scaleX = targetScale
            scaleY = targetScale
        } else Modifier
    } else {
        val scale by animateFloatAsState(
            targetValue = targetScale,
            animationSpec = tween(durationMillis = 100),
            label = "tv-tab-scale",
        )
        Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    }
    val bg = if (focused) Color.White.copy(alpha = 0.16f) else Color.Transparent
    val fg = when {
        focused -> TvPalette.ContentPrimary
        selected -> TvPalette.ContentPrimary
        else -> TvPalette.ContentSecondary
    }
    LaunchedEffect(focused) {
        if (focused) onFocused?.invoke()
    }

    Column(
        modifier = modifier
            .zIndex(if (focused) 2f else 0f)
            .then(layerModifier)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            }
            Text(
                text = label,
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
            if (countBadge != null && countBadge > 0) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (focused) Color.White.copy(alpha = 0.22f) else TvPalette.SurfaceSecondary)
                        .padding(horizontal = 7.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = countBadge.toString(),
                        color = if (selected || focused) TvPalette.ContentPrimary else TvPalette.ContentSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            if (badgeDot) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(TvPalette.AccentFocus),
                )
            }
        }
        Box(
            Modifier
                .width(if (selected) 26.dp else 0.dp)
                .height(2.5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (focused) TvPalette.ContentPrimary else TvPalette.AccentFocus),
        )
    }
}

/**
 * Clean full-width focusable TV settings row with optional Left/Right stepping and zero descriptive prose.
 */
@Composable
fun TvSettingRow(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    accentValue: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onStep: ((Int) -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        focused && destructive -> TvPalette.Error.copy(alpha = 0.18f)
        focused -> TvPalette.SurfaceElevated
        else -> TvPalette.SurfacePrimary
    }
    val ring = when {
        !focused -> Color.Transparent
        destructive -> TvPalette.Error
        else -> TvPalette.ContentPrimary
    }
    val labelColor = when {
        destructive -> TvPalette.Error
        focused -> TvPalette.ContentPrimary
        else -> TvPalette.ContentPrimary.copy(alpha = 0.92f)
    }
    val valueColor = when {
        destructive -> TvPalette.Error
        accentValue -> TvPalette.AccentFocus
        focused -> TvPalette.ContentPrimary
        else -> TvPalette.ContentSecondary
    }
    val shape = RoundedCornerShape(10.dp)
    val stepModifier = if (onStep != null && enabled) {
        Modifier.onPreviewKeyEvent { ev ->
            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (ev.key) {
                Key.DirectionLeft -> { onStep(-1); true }
                Key.DirectionRight -> { onStep(1); true }
                else -> false
            }
        }
    } else Modifier

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(stepModifier)
            .clip(shape)
            .background(bg, shape)
            .border(width = if (focused) 2.dp else 0.dp, color = ring, shape = shape)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = labelColor, modifier = Modifier.size(20.dp))
        }
        Text(
            text = label,
            color = labelColor,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (value.isNotBlank()) {
            Text(
                text = if (focused && onStep != null) "◀  $value  ▶" else value,
                color = valueColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

/**
 * Compact inline Netflix/Max/Prime metadata line separated by subtle dots (zero pill clutter).
 */
@Composable
fun TvMetaRow(
    items: List<Pair<String, Color>>,
    modifier: Modifier = Modifier,
) {
    val clean = items.filter { it.first.isNotBlank() }
    if (clean.isEmpty()) return
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        clean.forEachIndexed { idx, (text, color) ->
            if (idx > 0) {
                Text("·", color = TvPalette.ContentTertiary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                text = text,
                color = color,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

/**
 * TV-native full-screen confirm overlay replacing mobile AlertDialog so D-pad focus
 * always lands immediately on Cancel and responds cleanly to DPAD_LEFT/RIGHT/CENTER/BACK.
 */
@Composable
fun TvConfirmOverlay(
    title: String,
    confirmLabel: String,
    destructive: Boolean = true,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(title) {
        runCatching { cancelFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(420.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(TvPalette.SurfaceElevated)
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .padding(28.dp)
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(22.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Text(
                text = title,
                color = TvPalette.ContentPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TvActionButton(
                    label = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).focusRequester(cancelFocus),
                )
                TvActionButton(
                    label = confirmLabel,
                    destructive = destructive,
                    primary = !destructive,
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * Focus-trapped 3-column 10-foot subtitle language picker (31 languages, zero descriptive text).
 */
@Composable
fun TvLanguagePickerOverlay(
    selectedCode: String,
    languages: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val selectedIndex = remember(selectedCode, languages) {
        languages.indexOfFirst { it.first.equals(selectedCode, true) }.coerceAtLeast(0)
    }
    val gridState = rememberLazyGridState()
    val targetFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }

    LaunchedEffect(selectedIndex) {
        runCatching { gridState.scrollToItem(selectedIndex) }
        kotlinx.coroutines.delay(24)
        if (!runCatching { targetFocus.requestFocus() }.getOrDefault(false)) {
            runCatching { closeFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.80f))
            .onPreviewKeyEvent {
                if (it.key == Key.Back && it.type == KeyEventType.KeyDown) {
                    onDismiss()
                    true
                } else false
            }
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(880.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(TvPalette.SurfaceElevated)
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .padding(horizontal = 24.dp, vertical = 20.dp)
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Language",
                    color = TvPalette.ContentPrimary,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                )
                TvActionButton(
                    label = "Close",
                    icon = Icons.Rounded.Close,
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(closeFocus),
                )
            }
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(4),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                itemsIndexed(languages, key = { _, pair -> pair.first }, contentType = { _, _ -> "lang_cell" }) { idx, (code, name) ->
                    val isSelected = code.equals(selectedCode, true)
                    val interaction = remember { MutableInteractionSource() }
                    val focused by interaction.collectIsFocusedAsState()
                    val shape = RoundedCornerShape(8.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(shape)
                            .background(if (focused) TvPalette.SurfacePrimary.copy(alpha = 0.95f) else TvPalette.SurfacePrimary, shape)
                            .border(
                                width = if (focused) 2.dp else 0.dp,
                                color = if (focused) TvPalette.ContentPrimary else Color.Transparent,
                                shape = shape,
                            )
                            .clickable(interactionSource = interaction, indication = null, onClick = { onSelect(code) })
                            .padding(horizontal = 14.dp)
                            .then(if (idx == selectedIndex) Modifier.focusRequester(targetFocus) else Modifier),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = name,
                            color = if (focused || isSelected) TvPalette.ContentPrimary else TvPalette.ContentPrimary.copy(alpha = 0.88f),
                            fontSize = 14.sp,
                            fontWeight = if (focused || isSelected) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isSelected) {
                            Text("✓", color = TvPalette.AccentFocus, fontSize = 13.sp, fontWeight = FontWeight.Black)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact focus-trapped quick action menu for My Space items (zero descriptive text).
 */
@Composable
fun TvItemActionsOverlay(
    title: String,
    removeLabel: String = "Remove",
    onPlay: () -> Unit,
    onOpenDetail: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(title) {
        runCatching { playFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .onPreviewKeyEvent {
                if (it.key == Key.Back && it.type == KeyEventType.KeyDown) {
                    onDismiss()
                    true
                } else false
            }
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(420.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(TvPalette.SurfaceElevated)
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                .padding(24.dp)
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                color = TvPalette.ContentPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            TvSettingRow(
                label = "Play",
                value = "",
                icon = Icons.Rounded.PlayArrow,
                onClick = onPlay,
                modifier = Modifier.focusRequester(playFocus),
            )
            TvSettingRow(
                label = "More Info",
                value = "",
                icon = Icons.Rounded.Info,
                onClick = onOpenDetail,
            )
            TvSettingRow(
                label = removeLabel,
                value = "",
                icon = Icons.Rounded.DeleteOutline,
                destructive = true,
                onClick = onRemove,
            )
            TvSettingRow(
                label = "Cancel",
                value = "",
                icon = Icons.Rounded.Close,
                onClick = onDismiss,
            )
        }
    }
}
