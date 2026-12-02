package com.aliflix.app.player

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PreferredVideoQuality(val label: String) { AUTO("Auto"), LOW("Low") }

data class PlayerSettings(
    val subtitleFontSizeSp: Float = DEFAULT_SUBTITLE_FONT_SIZE_SP,
    val subtitleBackgroundOpacity: Float = DEFAULT_SUBTITLE_BACKGROUND_OPACITY,
    val subtitleDelayTenths: Int = 0,
    val subtitleVerticalOffsetDp: Int = 0,
    val playbackSpeed: Float = 1.0f,
    val resizeModeZoom: Boolean = false,
    val preferredVideoQuality: PreferredVideoQuality = PreferredVideoQuality.AUTO,
    val playNextEpisode: Boolean = true,
    val boostAudio: Boolean = false,
) {
    val subtitleDelaySeconds: Double get() = subtitleDelayTenths / 10.0

    companion object {
        const val MIN_SUBTITLE_FONT_SIZE_SP = SUBTITLE_SIZE_MIN_SP
        const val DEFAULT_SUBTITLE_FONT_SIZE_SP = SUBTITLE_SIZE_DEFAULT_SP
        const val MAX_SUBTITLE_FONT_SIZE_SP = SUBTITLE_SIZE_MAX_SP
        const val DEFAULT_SUBTITLE_BACKGROUND_OPACITY = 0f
    }
}

class PlayerSettingsStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    init {
        migrateSubtitleFontSizeScaleIfNeeded()
    }

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<PlayerSettings> = _settings.asStateFlow()

    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = readSettings()
    }
    init { preferences.registerOnSharedPreferenceChangeListener(preferenceListener) }

    fun updateSubtitleFontSize(sizeSp: Float) {
        val clamped = clampSubtitleFontSizeSp(sizeSp)
        update { it.copy(subtitleFontSizeSp = clamped) }
        preferences.edit {
            putFloat(KEY_SUBTITLE_FONT_SIZE, clamped)
            putInt(KEY_SUBTITLE_FONT_SIZE_SCALE_VERSION, SUBTITLE_FONT_SIZE_SCALE_VERSION)
        }
    }

    fun updateSubtitleBackgroundOpacity(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        update { it.copy(subtitleBackgroundOpacity = clamped) }
        preferences.edit { putFloat(KEY_SUBTITLE_BG_OPACITY, clamped) }
    }

    fun updateSubtitleDelayTenths(tenths: Int) {
        val clamped = tenths.coerceIn(-600, 600)
        update { it.copy(subtitleDelayTenths = clamped) }
        preferences.edit { putInt(KEY_SUBTITLE_DELAY_TENTHS, clamped) }
    }

    fun updateSubtitleVerticalOffsetDp(offsetDp: Int) {
        val clamped = offsetDp.coerceIn(-200, 200)
        update { it.copy(subtitleVerticalOffsetDp = clamped) }
        preferences.edit { putInt(KEY_SUBTITLE_VERTICAL_OFFSET, clamped) }
    }

    fun updatePlaybackSpeed(speed: Float) {
        val safeSpeed = if (speed in listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)) speed else 1.0f
        update { it.copy(playbackSpeed = safeSpeed) }
        preferences.edit { putFloat(KEY_PLAYBACK_SPEED, safeSpeed) }
    }

    fun updateResizeModeZoom(zoom: Boolean) {
        update { it.copy(resizeModeZoom = zoom) }
        preferences.edit { putBoolean(KEY_RESIZE_MODE_ZOOM, zoom) }
    }

    fun updatePreferredVideoQuality(quality: PreferredVideoQuality) {
        update { it.copy(preferredVideoQuality = quality) }
        preferences.edit { putString(KEY_VIDEO_QUALITY, quality.name) }
    }

    fun updatePlayNextEpisode(enabled: Boolean) {
        update { it.copy(playNextEpisode = enabled) }
        preferences.edit { putBoolean("play_next_episode", enabled) }
    }

    fun updateBoostAudio(enabled: Boolean) {
        update { it.copy(boostAudio = enabled) }
        preferences.edit { putBoolean("boost_audio", enabled) }
    }

    private inline fun update(transform: (PlayerSettings) -> PlayerSettings) {
        _settings.value = transform(_settings.value)
    }

    private fun migrateSubtitleFontSizeScaleIfNeeded() {
        if (preferences.getInt(KEY_SUBTITLE_FONT_SIZE_SCALE_VERSION, 1) >= SUBTITLE_FONT_SIZE_SCALE_VERSION) return
        preferences.edit {
            if (preferences.contains(KEY_SUBTITLE_FONT_SIZE)) {
                val legacy = preferences.getFloat(KEY_SUBTITLE_FONT_SIZE, PlayerSettings.DEFAULT_SUBTITLE_FONT_SIZE_SP)
                putFloat(KEY_SUBTITLE_FONT_SIZE, migrateLegacySubtitleFontSizeSp(legacy))
            }
            putInt(KEY_SUBTITLE_FONT_SIZE_SCALE_VERSION, SUBTITLE_FONT_SIZE_SCALE_VERSION)
        }
    }

    private fun readSettings(): PlayerSettings = PlayerSettings(
        boostAudio = preferences.getBoolean("boost_audio", false),
        playNextEpisode = preferences.getBoolean("play_next_episode", true),
        subtitleFontSizeSp = clampSubtitleFontSizeSp(
            preferences.getFloat(KEY_SUBTITLE_FONT_SIZE, PlayerSettings.DEFAULT_SUBTITLE_FONT_SIZE_SP),
        ),
        subtitleBackgroundOpacity = preferences.getFloat(KEY_SUBTITLE_BG_OPACITY, PlayerSettings.DEFAULT_SUBTITLE_BACKGROUND_OPACITY)
            .coerceIn(0f, 1f),
        subtitleDelayTenths = preferences.getInt(KEY_SUBTITLE_DELAY_TENTHS, 0)
            .coerceIn(-600, 600),
        subtitleVerticalOffsetDp = preferences.getInt(KEY_SUBTITLE_VERTICAL_OFFSET, 0)
            .coerceIn(-200, 200),
        playbackSpeed = preferences.getFloat(KEY_PLAYBACK_SPEED, 1.0f).let {
            if (it in listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)) it else 1.0f
        },
        resizeModeZoom = preferences.getBoolean(KEY_RESIZE_MODE_ZOOM, false),
        preferredVideoQuality = PreferredVideoQuality.entries.firstOrNull {
            it.name == preferences.getString(KEY_VIDEO_QUALITY, null)
        } ?: PreferredVideoQuality.AUTO,
    )

    companion object {
        private const val PREFERENCES_NAME = "aliflix_player_settings"
        private const val KEY_SUBTITLE_FONT_SIZE = "subtitle_font_size_sp"
        private const val KEY_SUBTITLE_FONT_SIZE_SCALE_VERSION = "subtitle_font_size_scale_v"
        private const val SUBTITLE_FONT_SIZE_SCALE_VERSION = 2
        private const val KEY_SUBTITLE_BG_OPACITY = "subtitle_bg_opacity"
        private const val KEY_SUBTITLE_DELAY_TENTHS = "subtitle_delay_tenths"
        private const val KEY_SUBTITLE_VERTICAL_OFFSET = "subtitle_vertical_offset_dp"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_RESIZE_MODE_ZOOM = "resize_mode_zoom"
        private const val KEY_VIDEO_QUALITY = "preferred_video_quality"
    }
}
