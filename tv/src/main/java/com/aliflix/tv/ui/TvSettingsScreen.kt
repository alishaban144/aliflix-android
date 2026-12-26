package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tv.BuildConfig
import com.aliflix.tv.TvUpdateUi
import com.aliflix.tvlink.TvSyncedPreferences

internal val SUBTITLE_LANGUAGES = listOf(
    "en" to "English",
    "ar" to "Arabic",
    "de" to "German",
    "fr" to "French",
    "es" to "Spanish",
    "tr" to "Turkish",
)

internal val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

internal val SUBTITLE_SIZES = listOf(
    18f to "Small",
    24f to "Medium",
    30f to "Large",
    36f to "Extra Large",
)

internal val SUBTITLE_OPACITIES = listOf(0f, 0.25f, 0.5f, 0.75f)

/**
 * Dedicated 10-foot TV Settings screen with Update permanently placed as Section 1.
 * Zero descriptive text — crisp section titles, labels, and bold values only.
 */
@Composable
internal fun TvSettingsScreen(
    preferences: TvSyncedPreferences,
    updateUi: TvUpdateUi,
    isLinked: Boolean,
    deviceIp: String,
    cacheCleared: Boolean,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onActivateUpdate: () -> Unit,
    onCheckUpdate: () -> Unit,
    onUpdatePrefs: ((TvSyncedPreferences) -> TvSyncedPreferences) -> Unit,
    onOpenPairing: () -> Unit,
    onRequestUnlink: () -> Unit,
    onClearImageCache: () -> Unit,
    onRequestClearHistory: () -> Unit,
) {
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { contentFocusRequester.requestFocus() }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background),
        contentPadding = PaddingValues(
            start = TvPalette.SafeMargin,
            end = TvPalette.SafeMargin,
            top = 14.dp,
            bottom = 56.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Section 1: UPDATE (always first & immediately actionable!)
        item(key = "sec_update") {
            TvSettingsSectionHeader("Update")
        }
        item(key = "update_primary") {
            val cleanedDetail = updateUi.detail
                .replace(" · ${BuildConfig.VERSION_NAME}", "")
                .replace("${BuildConfig.VERSION_NAME} · ", "")
                .replace(BuildConfig.VERSION_NAME, "")
                .trim()
            val statusText = when {
                updateUi.busy && cleanedDetail.isNotBlank() -> "${updateUi.action}  ·  $cleanedDetail"
                updateUi.busy -> updateUi.action
                cleanedDetail.isNotBlank() -> "v${BuildConfig.VERSION_NAME}  ·  $cleanedDetail"
                else -> "v${BuildConfig.VERSION_NAME}  ·  ${updateUi.action}"
            }
            val updateAvailable = updateUi.action.startsWith("Update") || updateUi.action.startsWith("Install")
            TvSettingRow(
                label = "App Update",
                value = statusText,
                icon = Icons.Rounded.SystemUpdate,
                accentValue = updateAvailable || updateUi.busy,
                enabled = true,
                onClick = { if (!updateUi.busy) onActivateUpdate() },
                modifier = Modifier
                    .widthIn(max = 780.dp)
                    .focusRequester(contentFocusRequester)
                    .focusProperties { up = navFocusRequester },
            )
        }
        if (!updateUi.busy) {
            item(key = "update_check_now") {
                TvSettingRow(
                    label = "Check Now",
                    value = "GitHub",
                    icon = Icons.Rounded.Refresh,
                    onClick = onCheckUpdate,
                    modifier = Modifier.widthIn(max = 780.dp),
                )
            }
        }

        // Section 2: PLAYBACK
        item(key = "sec_playback") {
            TvSettingsSectionHeader("Playback", topGap = true)
        }
        item(key = "pref_autoplay") {
            TvSettingRow(
                label = "Auto-Play Next",
                value = if (preferences.playNextEpisode) "On" else "Off",
                icon = Icons.Rounded.SkipNext,
                accentValue = preferences.playNextEpisode,
                onClick = { onUpdatePrefs { it.copy(playNextEpisode = !it.playNextEpisode) } },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_quality") {
            TvSettingRow(
                label = "Video Quality",
                value = if (preferences.lowQuality) "Data Saver" else "Auto",
                icon = Icons.Rounded.HighQuality,
                onClick = { onUpdatePrefs { it.copy(lowQuality = !it.lowQuality) } },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_speed") {
            TvSettingRow(
                label = "Playback Speed",
                value = "${preferences.playbackSpeed}×",
                icon = Icons.Rounded.Speed,
                onClick = {
                    val idx = PLAYBACK_SPEEDS.indexOfFirst { it == preferences.playbackSpeed }
                    val next = PLAYBACK_SPEEDS[(idx + 1) % PLAYBACK_SPEEDS.size]
                    onUpdatePrefs { it.copy(playbackSpeed = next) }
                },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_boost") {
            TvSettingRow(
                label = "Audio Boost",
                value = if (preferences.boostAudio) "On" else "Off",
                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                accentValue = preferences.boostAudio,
                onClick = { onUpdatePrefs { it.copy(boostAudio = !it.boostAudio) } },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }

        // Section 3: SUBTITLES
        item(key = "sec_subs") {
            TvSettingsSectionHeader("Subtitles", topGap = true)
        }
        item(key = "pref_auto_subs") {
            TvSettingRow(
                label = "Auto Subtitles",
                value = if (preferences.autoSubtitles) "On" else "Off",
                icon = Icons.Rounded.Subtitles,
                accentValue = preferences.autoSubtitles,
                onClick = { onUpdatePrefs { it.copy(autoSubtitles = !it.autoSubtitles) } },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_sub_lang") {
            val currentName = SUBTITLE_LANGUAGES.firstOrNull {
                it.first.equals(preferences.subtitleLanguage, true)
            }?.second ?: preferences.subtitleLanguage.uppercase()
            TvSettingRow(
                label = "Language",
                value = currentName,
                icon = Icons.Rounded.Language,
                onClick = {
                    val idx = SUBTITLE_LANGUAGES.indexOfFirst { it.first.equals(preferences.subtitleLanguage, true) }
                    val next = SUBTITLE_LANGUAGES[(idx + 1) % SUBTITLE_LANGUAGES.size].first
                    onUpdatePrefs { it.copy(subtitleLanguage = next) }
                },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_sub_size") {
            val currentSize = SUBTITLE_SIZES.minByOrNull { kotlin.math.abs(it.first - preferences.subtitleSize) } ?: SUBTITLE_SIZES[1]
            TvSettingRow(
                label = "Text Size",
                value = currentSize.second,
                icon = Icons.Rounded.FormatSize,
                onClick = {
                    val idx = SUBTITLE_SIZES.indexOf(currentSize)
                    val next = SUBTITLE_SIZES[(idx + 1) % SUBTITLE_SIZES.size].first
                    onUpdatePrefs { it.copy(subtitleSize = next) }
                },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "pref_sub_bg") {
            val currentOp = SUBTITLE_OPACITIES.minByOrNull { kotlin.math.abs(it - preferences.subtitleOpacity) } ?: 0f
            TvSettingRow(
                label = "Background",
                value = "${(currentOp * 100).toInt()}%",
                icon = Icons.Rounded.Opacity,
                onClick = {
                    val idx = SUBTITLE_OPACITIES.indexOf(currentOp)
                    val next = SUBTITLE_OPACITIES[(idx + 1) % SUBTITLE_OPACITIES.size]
                    onUpdatePrefs { it.copy(subtitleOpacity = next) }
                },
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }

        // Section 4: PHONE LINK
        item(key = "sec_link") {
            TvSettingsSectionHeader("Phone Link", topGap = true)
        }
        if (isLinked) {
            item(key = "link_unlink") {
                TvSettingRow(
                    label = "Unlink TV",
                    value = if (deviceIp.isNotBlank()) "Linked · $deviceIp" else "Linked",
                    icon = Icons.Rounded.LinkOff,
                    destructive = true,
                    onClick = onRequestUnlink,
                    modifier = Modifier.widthIn(max = 780.dp),
                )
            }
        } else {
            item(key = "link_pair") {
                TvSettingRow(
                    label = "Link Phone",
                    value = if (deviceIp.isNotBlank()) "Guest · $deviceIp" else "Guest",
                    icon = Icons.Rounded.Smartphone,
                    accentValue = true,
                    onClick = onOpenPairing,
                    modifier = Modifier.widthIn(max = 780.dp),
                )
            }
        }

        // Section 5: STORAGE
        item(key = "sec_storage") {
            TvSettingsSectionHeader("Storage", topGap = true)
        }
        item(key = "storage_cache") {
            TvSettingRow(
                label = "Clear Image Cache",
                value = if (cacheCleared) "Cleared" else "",
                icon = Icons.Rounded.CleaningServices,
                accentValue = cacheCleared,
                onClick = onClearImageCache,
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
        item(key = "storage_history") {
            TvSettingRow(
                label = "Clear Watch History",
                value = "",
                icon = Icons.Rounded.DeleteOutline,
                destructive = true,
                onClick = onRequestClearHistory,
                modifier = Modifier.widthIn(max = 780.dp),
            )
        }
    }
}

@Composable
private fun TvSettingsSectionHeader(title: String, topGap: Boolean = false) {
    Text(
        text = title.uppercase(),
        color = TvPalette.AccentFocus,
        fontSize = 12.sp,
        fontWeight = FontWeight.Black,
        letterSpacing = 1.6.sp,
        modifier = Modifier.padding(top = if (topGap) 14.dp else 4.dp, bottom = 2.dp, start = 4.dp),
    )
}
