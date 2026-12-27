package com.aliflix.app.livetv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.account.AccountState
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.SubtitleLanguage
import com.aliflix.app.recommendation.RecommendationAiModel
import com.aliflix.app.tv.TvCompanionInstallSheet
import com.aliflix.app.tv.TvLinkDialog
import com.aliflix.app.ui.MobileUpdateUiState
import com.aliflix.app.ui.MySpaceScreen
import com.aliflix.app.ui.theme.AliflixMobileTheme
import com.aliflix.tvlink.livetv.LiveTvChannel
import com.aliflix.tvlink.livetv.LiveTvFavoritesStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class LiveTvAndCompanionDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun mySpaceTvButtonSitsUnderSettingsAndAlignsWithAccountName() {
        var tvOpened = false
        compose.setContent {
            AliflixMobileTheme {
                MySpaceScreen(
                    myList = emptyList(),
                    likes = emptyList(),
                    recent = emptyList(),
                    accountState = AccountState(user = com.aliflix.app.account.AccountUser(uid = "u1", email = "ali@aliflix.test", displayName = "Ali", photoUrl = null, providerIds = setOf("password"))),
                    onOpenEmailAccount = {},
                    onManageAccount = {},
                    onOpen = {},
                    onRemoveRecent = {},
                    onClearRecent = {},
                    listGridState = rememberLazyGridState(),
                    favoritesGridState = rememberLazyGridState(),
                    historyGridState = rememberLazyGridState(),
                    page = 0,
                    onPageChange = {},
                    generalProvider = PlaybackProviderId.MOVIEPIRE,
                    onSelectProvider = {},
                    onEditProviderUrl = {},
                    aiRecommendationsEnabled = true,
                    onSetAiRecommendationsEnabled = {},
                    recommendationAiModel = RecommendationAiModel.entries.first(),
                    onSetRecommendationAiModel = {},
                    preferredSubtitleLanguage = SubtitleLanguage.ENGLISH,
                    onSelectPreferredSubtitleLanguage = {},
                    autoDisplaySubtitles = true,
                    onSetAutoDisplaySubtitles = {},
                    updateUi = MobileUpdateUiState(),
                    onCheckForUpdates = {},
                    onDownloadUpdate = {},
                    onInstallUpdate = {},
                    onOpenLiveTv = { tvOpened = true },
                )
            }
        }
        val settingsBounds = compose.onNodeWithText("Settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val accountBounds = compose.onNodeWithText("Ali").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val tvBounds = compose.onNodeWithTag("my-space-live-tv-button").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertTrue("TV button must sit strictly below Settings (${tvBounds.top} vs ${settingsBounds.bottom})", tvBounds.top >= settingsBounds.bottom)
        assertTrue(
            "TV button must be vertically aligned with account name (${tvBounds.center.y} vs ${accountBounds.center.y})",
            abs(tvBounds.center.y - accountBounds.center.y) <= 24f,
        )
        assertTrue(
            "TV button must align on the right edge under Settings (${tvBounds.right} vs ${settingsBounds.right})",
            abs(tvBounds.right - settingsBounds.right) <= 48f,
        )
        compose.onNodeWithTag("my-space-live-tv-button").performClick()
        compose.runOnIdle { assertTrue(tvOpened) }
    }

    @Test fun liveTvFavoritesStorePersistsAndPlayOnTvIncludesInstallCompanion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LiveTvFavoritesStore.get(context)
        val ch = LiveTvChannel(
            id = "test-fav-de",
            name = "Test Channel DE",
            countryCode = "de",
            streamUrls = listOf("https://example.test/live.m3u8"),
            languages = listOf("deu"),
        )
        store.remove(ch.id)
        try {
            assertTrue(store.toggle(ch, "Germany"))
            assertTrue(store.isFavorite(ch.id))
            compose.setContent {
                AliflixMobileTheme {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                        Box(Modifier.fillMaxSize()) {
                            TvLinkDialog(onDismiss = {})
                        }
                    }
                }
            }
            compose.onNodeWithTag("tv-link-install-companion").assertIsDisplayed()
            compose.onNodeWithText("Install TV companion").assertIsDisplayed()
            listOf(
                "Make sure your phone",
                "Keep both devices",
                "Open Aliflix on your TV",
            ).forEach { prose ->
                val hit = runCatching {
                    compose.onNodeWithText(prose, substring = true, ignoreCase = true).assertIsDisplayed()
                    true
                }.getOrDefault(false)
                assertFalse("No descriptive prose allowed: $prose", hit)
            }
        } finally {
            store.remove(ch.id)
        }
    }

    @Test fun installTvCompanionSheetRendersCleanlyWithZeroProse() {
        compose.setContent {
            AliflixMobileTheme {
                TvCompanionInstallSheet(onDismiss = {})
            }
        }
        compose.onNodeWithText("Install TV companion").assertIsDisplayed()
        compose.onNodeWithText("ON THIS NETWORK").assertIsDisplayed()
        compose.onNodeWithText("IP push").assertIsDisplayed()
    }
}
