package com.aliflix.app.ui.discover

import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.common.AliflixSurface

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.launch.AnimatedAliflixHeatmapLogo
import com.aliflix.app.ui.theme.AliflixContentPrimary

@Composable
fun AskAliflixHeader(
    onReset: () -> Unit,
    onBack: () -> Unit,
    showNewSearch: Boolean,
    modifier: Modifier = Modifier,
) {
    val touchTracker = LocalAskTouchTracker.current
    val orbState = LocalAskOrbState.current
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = AliflixSpacing.Small, end = 10.dp, top = AliflixSpacing.Small, bottom = AliflixSpacing.Small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            AliflixIconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back to Search",
                    tint = AliflixContentPrimary,
                )
            }
            if (touchTracker != null) DiscoverLiveOrb(
                touchTracker,
                Modifier.size(38.dp),
                isThinking = orbState.isThinking,
                celebratePulse = orbState.celebratePulse,
            )
            else AnimatedAliflixHeatmapLogo(modifier = Modifier.size(42.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "Ask Aliflix",
                color = AliflixContentPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.2).sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        AliflixIconButton(onClick = {
            context.startActivity(android.content.Intent().setClassName(context, "com.aliflix.app.talk.TalkVoiceActivity"))
        }) {
            AliflixCompanionIcon(Modifier.size(27.dp))
        }

        if (showNewSearch) {
            AliflixSurface(
                onClick = onReset,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = AliflixCorners.Card,
                level = AliflixSurfaceLevel.Content,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AddCircle,
                        contentDescription = null,
                        tint = AliflixContentPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "New",
                        color = AliflixContentPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

internal data class AskOrbState(
    val isThinking: Boolean = false,
    val celebratePulse: Int = 0,
)

internal val LocalAskOrbState = androidx.compose.runtime.staticCompositionLocalOf { AskOrbState() }
internal val LocalAskTouchTracker = androidx.compose.runtime.staticCompositionLocalOf<DiscoverTouchTracker?> { null }
