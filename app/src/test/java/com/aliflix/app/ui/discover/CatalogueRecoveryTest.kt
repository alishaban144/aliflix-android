package com.aliflix.app.ui.discover

import com.aliflix.app.data.TypoTolerantTitleSearch
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.recommendation.RecommendationAiClient
import com.aliflix.app.recommendation.RecommendationAiClientException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogueRecoveryTest {
    private val client = RecommendationAiClient("https://unused.test")
    private fun page() = JSONObject().put("page", 1).put("hasMore", true)
        .put("results", JSONArray().put(JSONObject()).put(JSONObject()
            .put("tmdbId", 7).put("title", "Arrival").put("mediaType", "movie")))
        .put("people", JSONArray().put(JSONObject().put("tmdbId", 8).put("name", "Amy")))

    @Test fun firstFailureAutomaticallyReopensTheSameQueryAndRecoversPeople() = runTest {
        var calls = 0
        val store = DiscoverCatalogueStore(client, pageRequest = { _,_,_,_,_ ->
            if (++calls == 1) throw RecommendationAiClientException("RATE_LIMITED", message="busy")
            page()
        })
        val session = store.session(null, "Amy", "People")
        store.loadVisibleSearch(null, "Amy", "People")
        assertEquals(2,calls)
        assertEquals(8,session.people.single().tmdbId)
        assertTrue(session.items.isEmpty())
        assertNull(session.error)
        assertFalse(session.loading || session.pendingRecovery)
    }

    @Test fun anIndependentTitleLookupCanServeAFilteredSearchUntilPrimaryRecovery() = runTest {
        val alternate = TypoTolerantTitleSearch { listOf(Media(9,MediaType.MOVIE,"Arrival"),Media(8,MediaType.TV,"Arrival")) }
        var calls = 0
        val store = DiscoverCatalogueStore(client, alternate, pageRequest = { _,_,_,_,_ ->
            if (++calls == 1) error("upstream failure")
            page()
        })
        val session = store.session(null,"Arrival","Movies")
        store.load(null,"Arrival","Movies")
        assertEquals(9, session.items.single().id)
        assertNull(session.error)
        assertTrue(session.pendingRecovery)
        store.loadVisibleSearch(null,"Arrival","Movies")
        assertEquals(7,session.items.single().id)
        assertTrue(session.hasMore)
        assertEquals(2,session.nextPage)
    }

    @Test fun cancellingAnOldQueryNeverLeavesTheSessionStuckOrStartsAFallback() = runTest {
        var calls = 0
        val store = DiscoverCatalogueStore(client, pageRequest = { _,_,_,_,_ ->
            if (++calls == 1) throw CancellationException()
            page()
        })
        val session = store.session(null,"Arrival","All")
        try { store.loadVisibleSearch(null,"Arrival","All"); fail() } catch (_: CancellationException) {}
        assertFalse(session.loading)
        assertNull(session.error)
        store.loadVisibleSearch(null,"Arrival","All")
        assertEquals(7,session.items.single().id)
        assertEquals(2,calls)
    }

    @Test fun tmdbAuthOrHomeDiscoverFailureRecoversAutomaticallyAndOnManualResubmit() = runTest {
        var discoverCalls = 0
        val store = DiscoverCatalogueStore(client, pageRequest = { category,_,_,_,_ ->
            discoverCalls++
            if (discoverCalls == 1) throw RecommendationAiClientException("TMDB_AUTH_FAILED", retryable = false, message = "rejected")
            JSONObject().put("page", 1).put("hasMore", false)
                .put("results", JSONArray().put(JSONObject().put("tmdbId", 11).put("title", "Inception").put("mediaType", "movie")))
        })
        val homeSession = store.session("trending", "", "All")
        store.loadVisibleSearch("trending", "", "All")
        assertEquals(2, discoverCalls)
        assertNull(homeSession.error)
        assertEquals(11, homeSession.items.single().id)

        var searchCalls = 0
        val forcedStore = DiscoverCatalogueStore(client, pageRequest = { _,_,_,_,_ ->
            searchCalls++
            if (searchCalls == 1) throw RecommendationAiClientException("WORKER_ERROR", retryable = false, message = "down")
            page()
        })
        forcedStore.load(null, "Arrival", "All")
        val failed = forcedStore.session(null, "Arrival", "All")
        assertEquals("Catalogue unavailable", failed.error)
        forcedStore.load(null, "Arrival", "All", force = true)
        assertNull(failed.error)
        assertEquals(7, failed.items.single().id)
    }
}
