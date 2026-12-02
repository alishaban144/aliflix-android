package com.aliflix.app.player

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerSettingsSubtitleSizeMigrationTest {

    private fun clearPrefs(): android.content.SharedPreferences {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("aliflix_player_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return prefs
    }

    @Test
    fun freshInstallUsesPhoneCalibratedDefaultWithoutPollutingFontKey() {
        val prefs = clearPrefs()
        val store = PlayerSettingsStore(RuntimeEnvironment.getApplication())
        assertEquals(24f, store.settings.value.subtitleFontSizeSp, 0.01f)
        assertFalse(prefs.contains("subtitle_font_size_sp"))
        assertEquals(2, prefs.getInt("subtitle_font_size_scale_v", 0))
    }

    @Test
    fun legacyPresetsMigrateOnceAndRemainIdempotent() {
        val expected = listOf(13f to 18f, 16f to 24f, 19f to 27.6f, 23f to 30f, 28f to 28f)
        expected.forEach { (legacy, migrated) ->
            val prefs = clearPrefs()
            prefs.edit().putFloat("subtitle_font_size_sp", legacy).commit()
            val first = PlayerSettingsStore(RuntimeEnvironment.getApplication())
            assertEquals("Legacy $legacy should migrate to $migrated", migrated, first.settings.value.subtitleFontSizeSp, 0.01f)
            assertEquals(2, prefs.getInt("subtitle_font_size_scale_v", 0))
            // Second instantiation must not re-migrate.
            val second = PlayerSettingsStore(RuntimeEnvironment.getApplication())
            assertEquals(migrated, second.settings.value.subtitleFontSizeSp, 0.01f)
        }
    }

    @Test
    fun explicitWritesPersistVerbatimAcrossStoreInstancesAndClampToNewRange() {
        clearPrefs()
        val context = RuntimeEnvironment.getApplication()
        val store = PlayerSettingsStore(context)
        store.updateSubtitleFontSize(22f)
        assertEquals(22f, PlayerSettingsStore(context).settings.value.subtitleFontSizeSp, 0.01f)

        store.updateSubtitleFontSize(48f)
        assertEquals(48f, PlayerSettingsStore(context).settings.value.subtitleFontSizeSp, 0.01f)

        store.updateSubtitleFontSize(100f)
        assertEquals(48f, PlayerSettingsStore(context).settings.value.subtitleFontSizeSp, 0.01f)

        store.updateSubtitleFontSize(5f)
        assertEquals(12f, PlayerSettingsStore(context).settings.value.subtitleFontSizeSp, 0.01f)
    }
}
