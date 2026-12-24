package com.aliflix.tv.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex

/**
 * Smart GPU-only TV focus/press animation primitives.
 * Uses graphicsLayer scale + crisp luminous focus ring + subtle elevation — zero
 * RenderEffect blur so even low-end Android TV sticks & API 30 SwiftShader run at 60 fps.
 */
@Composable
fun TvFocusableSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(14.dp),
    focusedScale: Float = 1.07f,
    focusedRingWidth: Dp = 2.5.dp,
    focusedRingColor: Color = TvPalette.AccentFocus,
    containerColor: Color = Color.Transparent,
    onFocused: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> 0.96f
            focused -> focusedScale
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 430f),
        label = "tv-focus-scale",
    )
    val ringAlpha by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "tv-focus-ring",
    )
    val shadowElevation by animateDpAsState(
        targetValue = if (focused) 14.dp else 0.dp,
        animationSpec = tween(durationMillis = 180),
        label = "tv-focus-elev",
    )

    Box(
        modifier = modifier
            .zIndex(if (focused) 2f else 0f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.shadowElevation = shadowElevation.toPx()
                this.shape = shape
                clip = false
            }
            .clip(shape)
            .background(containerColor, shape)
            .border(
                width = focusedRingWidth,
                color = focusedRingColor.copy(alpha = ringAlpha),
                shape = shape,
            )
            .onFocusChanged { state ->
                val gained = state.isFocused && !focused
                focused = state.isFocused
                if (gained) onFocused?.invoke()
            }
            .focusable(interactionSource = interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        content = { content(focused) },
    )
}

@Composable
fun TvPillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    selected: Boolean = false,
    fillProgress: Float? = null,
    onFocused: (() -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> 0.95f
            focused -> 1.06f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 460f),
        label = "tv-pill-scale",
    )
    val bg by animateColorAsState(
        targetValue = when {
            primary && focused -> TvPalette.ContentPrimary
            primary -> TvPalette.AccentPrimary
            focused -> TvPalette.ContentPrimary
            selected -> TvPalette.AccentContainer
            else -> TvPalette.SurfaceElevated.copy(alpha = 0.85f)
        },
        animationSpec = tween(150),
        label = "tv-pill-bg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            focused -> TvPalette.Background
            selected -> TvPalette.AccentFocus
            else -> TvPalette.ContentPrimary
        },
        animationSpec = tween(150),
        label = "tv-pill-fg",
    )
    val shape = RoundedCornerShape(999.dp)

    Box(
        modifier = modifier
            .zIndex(if (focused) 2f else 0f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(if (fillProgress != null) TvPalette.AccentPrimary.copy(alpha = 0.28f) else bg, shape)
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) TvPalette.AccentFocus else Color.Transparent,
                shape = shape,
            )
            .onFocusChanged { state ->
                val gained = state.isFocused && !focused
                focused = state.isFocused
                if (gained) onFocused?.invoke()
            }
            .focusable(interactionSource = interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .height(44.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (fillProgress != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(end = 0.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fillProgress.coerceIn(0f, 1f))
                        .background(if (focused) TvPalette.ContentPrimary else TvPalette.AccentPrimary),
                )
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(19.dp))
            }
            Text(
                text = label,
                color = fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}
