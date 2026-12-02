@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.aliflix.app.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.FormatSize
import androidx.compose.material.icons.rounded.Opacity
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.theme.*
import kotlin.math.abs

enum class SubtitleHeaderStyle { SECTION, SETTINGS }

private val PreviewFrameTop = Color(0xFF0A0D16)
private val PreviewFrameMid = Color(0xFF1A2033)
private val PreviewFrameBottom = Color(0xFF0F131F)
private val PreviewFrameGlow = Color(0xFF6E59D9)
private val PreviewFrameSheen = Color(0xFF34405A)

@Composable
fun AliflixSubtitlePreview(
    fontSizeSp: Float,
    backgroundOpacity: Float,
    modifier: Modifier = Modifier,
) {
    val clampedSp = clampSubtitleFontSizeSp(fontSizeSp)
    val clampedOpacity = backgroundOpacity.coerceIn(0f, 1f)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("subtitle-preview"),
        shape = AliflixCorners.Card,
        color = PreviewFrameTop,
        border = BorderStroke(AliflixBorder.Width, AliflixBorder.Subtle),
        tonalElevation = AliflixElevation.None,
        shadowElevation = AliflixElevation.None,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 112.dp)
                .animateContentSize(AliflixMotion.content())
                .drawBehind {
                    drawRect(
                        Brush.verticalGradient(
                            0.0f to PreviewFrameTop,
                            0.48f to PreviewFrameMid,
                            1.0f to PreviewFrameBottom,
                        ),
                    )
                    drawRect(
                        Brush.radialGradient(
                            colors = listOf(PreviewFrameGlow.copy(alpha = 0.16f), Color.Transparent),
                            center = Offset(size.width * 0.24f, size.height * 0.18f),
                            radius = size.maxDimension * 0.72f,
                        ),
                    )
                    drawRect(
                        Brush.radialGradient(
                            colors = listOf(PreviewFrameSheen.copy(alpha = 0.26f), Color.Transparent),
                            center = Offset(size.width * 0.68f, size.height * 0.76f),
                            radius = size.maxDimension * 0.65f,
                        ),
                    )
                }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = clampedOpacity))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Aliflix Subtitle Preview",
                    color = Color.White,
                    fontSize = clampedSp.sp,
                    lineHeight = (clampedSp * 1.22f).sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.92f),
                            offset = Offset(0f, 2f),
                            blurRadius = 4f,
                        ),
                    ),
                )
            }
        }
    }
}

@Composable
fun AliflixSubtitleSizeControl(
    fontSizeSp: Float,
    backgroundOpacity: Float,
    onFontSizeChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    showPreview: Boolean = true,
    showHeader: Boolean = true,
    headerTitle: String = "SUBTITLE SIZE",
    headerStyle: SubtitleHeaderStyle = SubtitleHeaderStyle.SECTION,
) {
    val haptic = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentPercent = subtitleSizePercent(fontSizeSp)
    val interactions = remember { MutableInteractionSource() }
    val dragged by interactions.collectIsDraggedAsState()
    val pressed by interactions.collectIsPressedAsState()
    var sliderValue by remember { mutableFloatStateOf(currentPercent.toFloat()) }
    LaunchedEffect(currentPercent, dragged) {
        if (!dragged) sliderValue = currentPercent.toFloat()
    }
    val displayedPercent = if (dragged) snapSubtitleSizePercent(sliderValue) else currentPercent
    val displayedSp = if (dragged) subtitleFontSizeSpForPercent(displayedPercent) else clampSubtitleFontSizeSp(fontSizeSp)
    val activePreset = matchingSubtitleSizePreset(displayedSp)
    val thumbSize by animateDpAsState(
        targetValue = if (dragged || pressed) 20.dp else 16.dp,
        animationSpec = AliflixMotion.press(),
        label = "subtitle-size-thumb",
    )
    val isCustomized = displayedPercent != SUBTITLE_SIZE_DEFAULT_PERCENT
    val badgeBg by animateColorAsState(
        targetValue = if (isCustomized) AliflixAccentPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.07f),
        animationSpec = AliflixMotion.selection(),
        label = "subtitle-size-badge-bg",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SubtitleControlHeaderTitle(
                    title = headerTitle,
                    style = headerStyle,
                    icon = Icons.Rounded.FormatSize,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(badgeBg)
                        .then(
                            if (isCustomized) {
                                Modifier.clickable(role = Role.Button) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onFontSizeChange(SUBTITLE_SIZE_DEFAULT_SP)
                                }
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("subtitle-size-value")
                        .semantics {
                            contentDescription = "Subtitle size"
                            stateDescription = "$displayedPercent%"
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "$displayedPercent%",
                        color = if (isCustomized) AliflixAccentSecondary else AliflixContentSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }

        if (showPreview) {
            AliflixSubtitlePreview(
                fontSizeSp = displayedSp,
                backgroundOpacity = backgroundOpacity,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SubtitleSizeStepButton(
                icon = Icons.Rounded.Remove,
                contentDescription = "Decrease subtitle size",
                enabled = currentPercent > SUBTITLE_SIZE_MIN_PERCENT,
                modifier = Modifier.testTag("subtitle-size-decrease"),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onFontSizeChange(stepSubtitleSizeSp(fontSizeSp, -SUBTITLE_SIZE_STEP_PERCENT))
                },
            )

            Slider(
                value = sliderValue,
                onValueChange = { raw ->
                    sliderValue = raw
                    val snapped = snapSubtitleSizePercent(raw)
                    if (snapped != currentPercent) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onFontSizeChange(subtitleFontSizeSpForPercent(snapped))
                    }
                },
                onValueChangeFinished = {
                    val snapped = snapSubtitleSizePercent(sliderValue)
                    sliderValue = snapped.toFloat()
                    onFontSizeChange(subtitleFontSizeSpForPercent(snapped))
                },
                valueRange = SUBTITLE_SIZE_MIN_PERCENT.toFloat()..SUBTITLE_SIZE_MAX_PERCENT.toFloat(),
                steps = ((SUBTITLE_SIZE_MAX_PERCENT - SUBTITLE_SIZE_MIN_PERCENT) / SUBTITLE_SIZE_STEP_PERCENT) - 1,
                interactionSource = interactions,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("subtitle-size-slider")
                    .semantics {
                        contentDescription = "Subtitle size"
                        stateDescription = "$displayedPercent%"
                    },
                thumb = {
                    Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(thumbSize).background(AliflixAccentSecondary, CircleShape))
                    }
                },
                track = { state ->
                    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
                        val span = (SUBTITLE_SIZE_MAX_PERCENT - SUBTITLE_SIZE_MIN_PERCENT).toFloat()
                        val trackHeight = 4.dp.toPx()
                        val startX = if (rtl) size.width else 0f
                        val endX = if (rtl) 0f else size.width
                        val fraction = ((state.value - SUBTITLE_SIZE_MIN_PERCENT) / span).coerceIn(0f, 1f)
                        val activeX = startX + (endX - startX) * fraction
                        drawLine(
                            color = AliflixBorderSubtle,
                            start = Offset(startX, center.y),
                            end = Offset(endX, center.y),
                            strokeWidth = trackHeight,
                            cap = StrokeCap.Round,
                        )
                        if (fraction > 0f) {
                            drawLine(
                                color = AliflixAccentSecondary,
                                start = Offset(startX, center.y),
                                end = Offset(activeX, center.y),
                                strokeWidth = trackHeight,
                                cap = StrokeCap.Round,
                            )
                        }
                        val tickRadius = 1.5.dp.toPx()
                        SubtitleSizePreset.entries.forEach { preset ->
                            val presetFraction = (preset.percent - SUBTITLE_SIZE_MIN_PERCENT) / span
                            val tickX = startX + (endX - startX) * presetFraction
                            val isActive = presetFraction <= fraction
                            drawCircle(
                                color = if (isActive) AliflixBackgroundBase.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.24f),
                                radius = tickRadius,
                                center = Offset(tickX, center.y),
                            )
                        }
                    }
                },
            )

            SubtitleSizeStepButton(
                icon = Icons.Rounded.Add,
                contentDescription = "Increase subtitle size",
                enabled = currentPercent < SUBTITLE_SIZE_MAX_PERCENT,
                modifier = Modifier.testTag("subtitle-size-increase"),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onFontSizeChange(stepSubtitleSizeSp(fontSizeSp, SUBTITLE_SIZE_STEP_PERCENT))
                },
            )
        }

        AliflixSegmentedControl(Modifier.fillMaxWidth()) {
            SubtitleSizePreset.entries.forEach { preset ->
                val selected = activePreset == preset
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aliflixSelection(selected, AliflixCorners.Small)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onFontSizeChange(preset.fontSizeSp)
                            },
                        )
                        .testTag("subtitle-size-preset-${preset.name.lowercase()}")
                        .heightIn(min = 44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = preset.label,
                        color = if (selected) AliflixAccentSecondary else AliflixContentSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
fun AliflixSubtitleOpacityControl(
    opacity: Float,
    onOpacityChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
    headerTitle: String = "BACKGROUND OPACITY",
    headerStyle: SubtitleHeaderStyle = SubtitleHeaderStyle.SECTION,
) {
    val haptic = LocalHapticFeedback.current
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showHeader) {
            SubtitleControlHeaderTitle(
                title = headerTitle,
                style = headerStyle,
                icon = Icons.Rounded.Opacity,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        AliflixSegmentedControl(Modifier.fillMaxWidth()) {
            SUBTITLE_BACKGROUND_OPACITY_OPTIONS.forEach { (value, label) ->
                val selected = abs(opacity - value) < 0.1f
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aliflixSelection(selected, AliflixCorners.Small)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpacityChange(value)
                            },
                        )
                        .testTag("subtitle-opacity-${(value * 100).toInt()}")
                        .heightIn(min = 44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (selected) AliflixAccentSecondary else AliflixContentSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SubtitleControlHeaderTitle(
    title: String,
    style: SubtitleHeaderStyle,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    when (style) {
        SubtitleHeaderStyle.SECTION -> Text(
            text = title,
            color = AliflixAccentSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )

        SubtitleHeaderStyle.SETTINGS -> Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = AliflixContentSecondary)
            Text(
                text = title,
                color = AliflixContentPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SubtitleSizeStepButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.92f else 1f,
        animationSpec = AliflixMotion.press(),
        label = "subtitle-step-scale",
    )
    Box(
        modifier = modifier
            .size(48.dp)
            .clickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(CircleShape)
                .background(Color.White.copy(alpha = if (enabled) 0.08f else 0.03f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) AliflixContentPrimary else AliflixContentTertiary.copy(alpha = 0.45f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
