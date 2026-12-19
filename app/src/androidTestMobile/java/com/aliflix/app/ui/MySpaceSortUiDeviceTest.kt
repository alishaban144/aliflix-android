package com.aliflix.app.ui

import android.content.Context
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.account.AccountState
import com.aliflix.app.data.LibraryStore
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.SubtitleLanguage
import com.aliflix.app.recommendation.RecommendationAiModel
import com.aliflix.app.ui.theme.AliflixMobileTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MySpaceSortUiDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun movie(id: Int, title: String, rating: Double, genre: String) = Media(
        id = id,
        type = MediaType.MOVIE,
        title = title,
        year = "2024",
        rating = rating,
        imdbRating = rating,
        genres = listOf(genre),
    )

    private fun renderMySpace(
        initialPage: Int,
        myList: List<Media>,
        likes: List<Media>,
    ) {
        compose.setContent {
            AliflixMobileTheme {
                var page by remember { mutableIntStateOf(initialPage) }
                MySpaceScreen(
                    myList = myList,
                    likes = likes,
                    recent = emptyList(),
                    accountState = AccountState(),
                    onOpenEmailAccount = {},
                    onManageAccount = {},
                    onOpen = {},
                    onRemoveRecent = {},
                    onClearRecent = {},
                    listGridState = rememberLazyGridState(),
                    favoritesGridState = rememberLazyGridState(),
                    historyGridState = rememberLazyGridState(),
                    page = page,
                    onPageChange = { page = it },
                    generalProvider = PlaybackProviderId.CINEJOY,
                    onSelectProvider = {},
                    onEditProviderUrl = {},
                    aiRecommendationsEnabled = true,
                    onSetAiRecommendationsEnabled = {},
                    recommendationAiModel = RecommendationAiModel.GEMINI_4_LIVE,
                    onSetRecommendationAiModel = {},
                    preferredSubtitleLanguage = SubtitleLanguage.ENGLISH,
                    onSelectPreferredSubtitleLanguage = {},
                    autoDisplaySubtitles = false,
                    onSetAutoDisplaySubtitles = {},
                    updateUi = MobileUpdateUiState(),
                    onCheckForUpdates = {},
                    onDownloadUpdate = {},
                    onInstallUpdate = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private fun cardOrderScore(title: String): Pair<Float, Float> {
        val bounds = compose.onNodeWithContentDescription(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // Group items on the same horizontal row before sorting left-to-right.
        val rowBucket = kotlin.math.floor((bounds.top / 40f).toDouble()).toFloat()
        return rowBucket to bounds.left
    }

    private fun assertBefore(first: String, second: String, context: String) {
        val a = cardOrderScore(first)
        val b = cardOrderScore(second)
        val ordered = a.first < b.first || (a.first == b.first && a.second < b.second)
        assertTrue("$context: expected '$first' ($a) before '$second' ($b)", ordered)
    }

    @Test
    fun myListDefaultSortShowsNewestAddedFirstAndCyclesCleanly() {
        val items = listOf(
            movie(101, "Newest Drama", 6.5, "Drama"),
            movie(102, "Middle Drama", 9.2, "Drama"),
            movie(103, "Oldest Drama", 7.8, "Drama"),
        )
        renderMySpace(initialPage = 0, myList = items, likes = emptyList())

        compose.onNodeWithText("Default").assertIsDisplayed()
        assertBefore("Newest Drama", "Middle Drama", "My List Default")
        assertBefore("Middle Drama", "Oldest Drama", "My List Default")

        compose.onNodeWithText("Default").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Top Rated").assertIsDisplayed()
        assertBefore("Middle Drama", "Oldest Drama", "My List Top Rated")
        assertBefore("Oldest Drama", "Newest Drama", "My List Top Rated")

        compose.onNodeWithText("Top Rated").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("A–Z").assertIsDisplayed()
        assertBefore("Middle Drama", "Newest Drama", "My List A–Z")
        assertBefore("Newest Drama", "Oldest Drama", "My List A–Z")

        compose.onNodeWithText("A–Z").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Default").assertIsDisplayed()
        assertBefore("Newest Drama", "Middle Drama", "My List Default restored")
        assertBefore("Middle Drama", "Oldest Drama", "My List Default restored")
    }

    @Test
    fun favoritesDefaultSortKeepsNewestGenreAndItemFirstAndCyclesCleanly() {
        val items = listOf(
            movie(201, "Newest Sci-Fi", 6.0, "Sci-Fi"),
            movie(202, "Middle Horror", 9.5, "Horror"),
            movie(203, "Oldest Action", 8.1, "Action"),
        )
        renderMySpace(initialPage = 1, myList = emptyList(), likes = items)

        compose.onNodeWithText("Default").assertIsDisplayed()
        assertBefore("Newest Sci-Fi", "Middle Horror", "Favorites Default")
        // Third separate genre row sits below the initial fold; verify genre header order cleanly.
        val sciFiTop = compose.onNodeWithText("Sci-Fi", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        val horrorTop = compose.onNodeWithText("Horror", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        assertTrue("Favorites Default: expected 'Sci-Fi' ($sciFiTop) above 'Horror' ($horrorTop)", sciFiTop < horrorTop)

        compose.onNodeWithText("Default").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Top Rated").assertIsDisplayed()
        val topHorrorTop = compose.onNodeWithText("Horror", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        val topActionTop = compose.onNodeWithText("Action", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        assertTrue("Favorites Top Rated: expected 'Horror' ($topHorrorTop) above 'Action' ($topActionTop)", topHorrorTop < topActionTop)

        compose.onNodeWithText("Top Rated").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("A–Z").assertIsDisplayed()
        assertBefore("Middle Horror", "Newest Sci-Fi", "Favorites A–Z")

        compose.onNodeWithText("A–Z").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Default").assertIsDisplayed()
        assertBefore("Newest Sci-Fi", "Middle Horror", "Favorites Default restored")
        val restoredSciFiTop = compose.onNodeWithText("Sci-Fi", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        val restoredHorrorTop = compose.onNodeWithText("Horror", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        assertTrue("Favorites Default restored: expected 'Sci-Fi' ($restoredSciFiTop) above 'Horror' ($restoredHorrorTop)", restoredSciFiTop < restoredHorrorTop)
    }

    @Test
    fun libraryStorePrependsNewestAddedItemsInMyListAndFavoritesOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("aliflix_library", Context.MODE_PRIVATE)
        val backup = prefs.all.toMap()
        try {
            prefs.edit().clear().commit()
            val store = LibraryStore(context)
            val first = movie(301, "Alpha First", 7.0, "Drama")
            val second = movie(302, "Beta Second", 8.5, "Drama")
            val third = movie(303, "Gamma Third", 6.2, "Drama")

            store.toggleMyList(first)
            store.toggleMyList(second)
            store.toggleMyList(third)
            assertEquals(listOf("Gamma Third", "Beta Second", "Alpha First"), store.myList.value.map(Media::title))

            store.toggleLike(first)
            store.toggleLike(second)
            store.toggleLike(third)
            assertEquals(listOf("Gamma Third", "Beta Second", "Alpha First"), store.likes.value.map(Media::title))

            val reloaded = LibraryStore(context)
            assertEquals(listOf("Gamma Third", "Beta Second", "Alpha First"), reloaded.myList.value.map(Media::title))
            assertEquals(listOf("Gamma Third", "Beta Second", "Alpha First"), reloaded.likes.value.map(Media::title))
        } finally {
            val editor = prefs.edit().clear()
            backup.forEach { (k, v) ->
                when (v) {
                    is String -> editor.putString(k, v)
                    is Boolean -> editor.putBoolean(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is Set<*> -> editor.putStringSet(k, v.filterIsInstance<String>().toSet())
                }
            }
            editor.commit()
        }
    }
}
