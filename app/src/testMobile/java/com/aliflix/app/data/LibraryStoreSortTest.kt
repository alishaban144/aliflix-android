package com.aliflix.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.account.LibrarySnapshot
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LibraryStoreSortTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("aliflix_library", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun movie(id: Int, title: String) = Media(id = id, type = MediaType.MOVIE, title = title)

    @Test
    fun newlyAddedItemsStayFirstAcrossReloadAndMetadataRefresh() {
        val store = LibraryStore(context)
        val alpha = movie(1, "Alpha")
        val beta = movie(2, "Beta")
        val gamma = movie(3, "Gamma")

        store.toggleMyList(alpha)
        store.toggleMyList(beta)
        store.toggleMyList(gamma)
        assertEquals(listOf("Gamma", "Beta", "Alpha"), store.myList.value.map(Media::title))

        store.toggleLike(alpha)
        store.toggleLike(beta)
        store.toggleLike(gamma)
        assertEquals(listOf("Gamma", "Beta", "Alpha"), store.likes.value.map(Media::title))

        // Updating metadata for the oldest title must NOT move it ahead of newer items.
        store.refreshMetadata(alpha.copy(overview = "Updated overview"))
        assertEquals(listOf("Gamma", "Beta", "Alpha"), store.myList.value.map(Media::title))
        assertEquals(listOf("Gamma", "Beta", "Alpha"), store.likes.value.map(Media::title))

        // Reloading from SharedPreferences preserves newest-added-first order.
        val reloaded = LibraryStore(context)
        assertEquals(listOf("Gamma", "Beta", "Alpha"), reloaded.myList.value.map(Media::title))
        assertEquals(listOf("Gamma", "Beta", "Alpha"), reloaded.likes.value.map(Media::title))
    }

    @Test
    fun syncedSnapshotOrderIsPreservedAndNextLocalAddAppearsFirst() {
        val store = LibraryStore(context)
        val newest = movie(10, "Newest Synced")
        val middle = movie(11, "Middle Synced")
        val oldest = movie(12, "Oldest Synced")
        val localNew = movie(13, "Local New")

        store.applySyncedSnapshot(
            LibrarySnapshot(
                myList = listOf(newest, middle, oldest),
                favorites = listOf(newest, middle, oldest),
            ),
        )
        assertEquals(listOf("Newest Synced", "Middle Synced", "Oldest Synced"), store.myList.value.map(Media::title))
        assertEquals(listOf("Newest Synced", "Middle Synced", "Oldest Synced"), store.likes.value.map(Media::title))

        store.toggleMyList(localNew)
        store.toggleLike(localNew)
        val reloaded = LibraryStore(context)
        assertEquals(listOf("Local New", "Newest Synced", "Middle Synced", "Oldest Synced"), reloaded.myList.value.map(Media::title))
        assertEquals(listOf("Local New", "Newest Synced", "Middle Synced", "Oldest Synced"), reloaded.likes.value.map(Media::title))
    }
}
