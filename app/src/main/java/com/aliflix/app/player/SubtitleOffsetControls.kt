@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.aliflix.app.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.theme.*
import kotlinx.coroutines.delay

@Composable
fun AliflixSubtitleOffsetCard(
    tenths: Int,
    onStep: (Int) -> Unit,
    onReset: () -> Unit,
    onTogglePreview: (() -> Unit)?,
    modifier: Modifier = Modifier,
    preview: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val readoutBg by animateColorAsState(
        targetValue = if (tenths == 0) Color.White.copy(alpha = 0.05f) else AliflixAccentPrimary.copy(alpha = 0.20f),
        animationSpec = AliflixMotion.selection(),
        label = "subtitle-offset-readout-bg",
    )
    AliflixSurface(
        modifier = modifier.testTag("subtitle-offset-card"),
        shape = AliflixCorners.Card,
        level = if (preview) AliflixSurfaceLevel.Chrome else AliflixSurfaceLevel.Content,
        alpha = if (preview) 0.92f else null,
        contentColor = AliflixContentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (preview) 10.dp else 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Time Offset",
                    color = AliflixContentPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    TextButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onReset()
                        },
                        enabled = tenths != 0,
                        shape = AliflixCorners.Small,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = AliflixAccentSecondary,
                            disabledContentColor = AliflixContentTertiary.copy(alpha = 0.40f),
                        ),
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .testTag("subtitle-offset-reset"),
                    ) {
                        Text(
                            text = "Reset",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    onTogglePreview?.let { toggle ->
                        AliflixIconButton(
                            onClick = toggle,
                            modifier = Modifier.size(48.dp),
                            level = AliflixSurfaceLevel.Ambient,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.06f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (preview) Icons.Rounded.Close else Icons.Rounded.PictureInPictureAlt,
                                    contentDescription = if (preview) "Close time offset preview" else "Adjust time offset over video",
                                    tint = if (preview) AliflixContentPrimary else AliflixAccentSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(readoutBg)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatSubtitleOffsetSeconds(tenths),
                        color = if (tenths == 0) AliflixContentSecondary else AliflixAccentSecondary,
                        fontWeight = FontWeight.Bold,
                        fontSize = if (preview) 18.sp else 22.sp,
                        maxLines = 1,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                        modifier = Modifier.testTag("subtitle-offset-value"),
                    )
                }
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = 0.28f))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RepeatingOffsetPillButton(
                        label = "\u22120.5",
                        description = "Show subtitles 0.5 seconds earlier",
                        emphasized = false,
                        modifier = Modifier.weight(1f).testTag("subtitle-offset-minus-5"),
                        onStep = { onStep(-5) },
                    )
                    RepeatingOffsetPillButton(
                        label = "\u22120.1",
                        description = "Show subtitles 0.1 seconds earlier",
                        emphasized = true,
                        modifier = Modifier.weight(1f).testTag("subtitle-offset-minus-1"),
                        onStep = { onStep(-1) },
                    )
                    RepeatingOffsetPillButton(
                        label = "+0.1",
                        description = "Show subtitles 0.1 seconds later",
                        emphasized = true,
                        modifier = Modifier.weight(1f).testTag("subtitle-offset-plus-1"),
                        onStep = { onStep(1) },
                    )
                    RepeatingOffsetPillButton(
                        label = "+0.5",
                        description = "Show subtitles 0.5 seconds later",
                        emphasized = false,
                        modifier = Modifier.weight(1f).testTag("subtitle-offset-plus-5"),
                        onStep = { onStep(5) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RepeatingOffsetPillButton(
    label: String,
    description: String,
    emphasized: Boolean,
    onStep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = AliflixMotion.press(),
        label = "offset-pill-scale",
    )
    val step by rememberUpdatedState(onStep)
    var repeating by remember { mutableStateOf(false) }
    LaunchedEffect(pressed, repeating) {
        if (!pressed) {
            repeating = false
        } else if (repeating) {
            var heldMs = 0L
            while (true) {
                val interval = when {
                    heldMs >= 4_000 -> 55L
                    heldMs >= 2_000 -> 90L
                    else -> 165L
                }
                delay(interval)
                heldMs += interval
                step()
            }
        }
    }
    Box(
        modifier = modifier
            .height(48.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = if (emphasized) 0.09f else 0.04f))
            .combinedClickable(
                interactionSource = interactions,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    step()
                },
                onLongClickLabel = "Repeat adjustment",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    step()
                    if (pressed) repeating = true
                },
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (emphasized) AliflixContentPrimary else AliflixContentSecondary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            maxLines = 1,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}
