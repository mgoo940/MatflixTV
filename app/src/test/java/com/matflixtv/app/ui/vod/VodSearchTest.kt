package com.matflixtv.app.ui.vod

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.Section
import com.matflixtv.app.data.search.StremioSearchResults
import com.matflixtv.app.ui.search.StremioSearchState
import com.matflixtv.app.ui.search.stremioSearchFlow
import java.util.concurrent.atomic.AtomicInteger

class VodSearchTest {
    private fun item(id: Long, cat: Long) = VodItem(id, Kind.MOVIE, "r$id", "Minecraft $id", null, null, null, cat, null, 1)

    /** A fake in-category search over two categories: A (1) holds item 1, B (2) holds item 2. */
    private val calls = mutableListOf<Triple<Kind, Long?, String>>()
    private val search: suspend (Kind, Long?, String) -> List<VodItem> = { k, cat, q ->
        calls += Triple(k, cat, q)
        listOf(item(1, 1), item(2, 2)).filter { cat == null || it.categoryId == cat }
    }

    @Test fun scopedToCategory() = runTest {
        val query = MutableStateFlow("minecraft")
        var last: List<VodItem>? = null
        val job = launch { vodMatches(query, MutableStateFlow(Kind.MOVIE to 1L), search = search).collect { last = it } }
        advanceUntilIdle()
        assertEquals(listOf(1L), last!!.map { it.id })
        assertEquals(Triple(Kind.MOVIE, 1L, "minecraft"), calls.single())
        job.cancel()
    }

    @Test fun allWhenNoCategory() = runTest {
        var last: List<VodItem>? = null
        val job = launch { vodMatches(MutableStateFlow("minecraft"), MutableStateFlow(Kind.SERIES to null), search = search).collect { last = it } }
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L), last!!.map { it.id })
        assertEquals(Triple(Kind.SERIES, null, "minecraft"), calls.single())
        job.cancel()
    }

    @Test fun clearedOnKindAndCategoryChange() = runTest {
        val query = MutableStateFlow("")
        val scope = MutableStateFlow<Pair<Kind, Long?>>(Kind.MOVIE to null)
        val job = launch { clearQueryOnScopeChange(scope, query) }
        advanceUntilIdle()
        query.value = "minecraft"; advanceUntilIdle()
        assertEquals("minecraft", query.value) // the first scope doesn't clear
        scope.value = Kind.MOVIE to 5L; advanceUntilIdle()
        assertEquals("", query.value)
        query.value = "doctor"; advanceUntilIdle()
        scope.value = Kind.SERIES to null; advanceUntilIdle()
        assertEquals("", query.value)
        job.cancel()
    }

    @Test fun catalogueChangeRerunsSameQuery() = runTest {
        val version = MutableStateFlow(0L)
        val job = launch { vodMatches(MutableStateFlow("minecraft"), MutableStateFlow(Kind.MOVIE to 1L), version, search).collect { } }
        advanceUntilIdle()
        version.value = 1; advanceUntilIdle()
        assertEquals(2, calls.size)
        job.cancel()
    }

    @Test fun blankQueryNull() = runTest {
        val query = MutableStateFlow("minecraft")
        var last: List<VodItem>? = emptyList()
        val job = launch { vodMatches(query, MutableStateFlow(Kind.MOVIE to 1L), search = search).collect { last = it } }
        advanceUntilIdle()
        query.value = "  "; advanceUntilIdle()
        assertNull(last)
        assertEquals(1, calls.size)
        job.cancel()
    }

    @Test fun pagedSearchShowsImmediateLoadingClearsStaleResultsAndCancelsOutdatedQueries() = runTest {
        val query = MutableStateFlow("")
        val scope = MutableStateFlow<Pair<Kind, Long?>>(Kind.MOVIE to null)
        val limit = MutableStateFlow(50)
        val executed = mutableListOf<Pair<String, Int>>()
        val cancelled = AtomicInteger(0)
        val states = mutableListOf<VodLocalSearchState?>()

        val job = launch {
            vodPagedSearchFlow(
                query = query,
                scope = scope,
                limit = limit,
                debounceMs = 300L,
            ) { _, _, q, lim ->
                executed += q to lim
                try {
                    delay(120L)
                } catch (e: CancellationException) {
                    cancelled.incrementAndGet()
                    throw e
                }
                Section(listOf(item(q.length.toLong(), 1L)), 1)
            }.collect { states += it }
        }
        runCurrent()
        assertNull(states.last())

        // Typing a query immediately emits loading = true before the 300 ms debounce completes.
        query.value = "bat"
        runCurrent()
        assertTrue(states.last()!!.loading)
        assertEquals("bat", states.last()!!.query)
        assertTrue(states.last()!!.items.isEmpty())
        assertTrue(executed.isEmpty())

        // Rapid typing before 300 ms elapses never triggers the intermediate query.
        advanceTimeBy(150L)
        query.value = "batman"
        advanceTimeBy(299L)
        runCurrent()
        assertTrue(executed.isEmpty())
        assertTrue(states.last()!!.loading)
        assertEquals("batman", states.last()!!.query)

        // At 300 ms, "batman" begins executing; entering a newer query mid-flight cancels it immediately.
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf("batman" to 50), executed)
        advanceTimeBy(50L)
        query.value = "batman begins"
        runCurrent()
        assertEquals(1, cancelled.get())
        assertTrue(states.last()!!.loading)
        assertEquals("batman begins", states.last()!!.query)
        assertTrue(states.last()!!.items.isEmpty())

        // Only the final query completes and publishes results.
        advanceTimeBy(300L + 120L)
        runCurrent()
        val finalState = states.last()!!
        assertFalse(finalState.loading)
        assertEquals("batman begins", finalState.query)
        assertEquals(listOf("batman begins".length.toLong()), finalState.items.map { it.id })
        assertEquals(listOf("batman" to 50, "batman begins" to 50), executed)

        // Clearing back to blank immediately returns null (normal rows/grid view).
        query.value = "   "
        runCurrent()
        assertNull(states.last())

        job.cancel()
    }

    @Test fun pagedSearchExpandsIncrementallyWithoutReDebouncingOrClearingVisibleItems() = runTest {
        val all = (1L..120L).map { item(it, 1L) }
        val query = MutableStateFlow("minecraft")
        val scope = MutableStateFlow<Pair<Kind, Long?>>(Kind.MOVIE to null)
        val limit = MutableStateFlow(50)
        val callsWithLimit = mutableListOf<Int>()
        val states = mutableListOf<VodLocalSearchState?>()

        val job = launch {
            vodPagedSearchFlow(
                query = query,
                scope = scope,
                limit = limit,
                debounceMs = 300L,
            ) { _, _, _, lim ->
                callsWithLimit += lim
                delay(20L)
                Section(all.take(lim), all.size)
            }.collect { states += it }
        }

        // Initial page completes after 300 ms debounce + 20 ms query.
        advanceTimeBy(320L)
        runCurrent()
        val page1 = states.last()!!
        assertFalse(page1.loading)
        assertFalse(page1.loadingMore)
        assertEquals(50, page1.items.size)
        assertEquals(120, page1.total)
        assertTrue(page1.hasMore)

        // Requesting the next batch emits loadingMore = true immediately (no 300 ms debounce) while keeping page 1 visible.
        limit.value = 100
        runCurrent()
        val loadingMoreState = states.last()!!
        assertFalse(loadingMoreState.loading)
        assertTrue(loadingMoreState.loadingMore)
        assertEquals(50, loadingMoreState.items.size)

        advanceTimeBy(20L)
        runCurrent()
        val page2 = states.last()!!
        assertFalse(page2.loadingMore)
        assertEquals(100, page2.items.size)
        assertTrue(page2.hasMore)

        // Requesting the final batch loads all remaining items with no permanent cap.
        limit.value = 150
        advanceTimeBy(20L)
        runCurrent()
        val page3 = states.last()!!
        assertEquals(120, page3.items.size)
        assertFalse(page3.hasMore)
        assertEquals(listOf(50, 100, 150), callsWithLimit)

        job.cancel()
    }

    @Test fun stremioSearchFlowTagsQuerySoLocalResultsNeverWaitForOrReceiveStaleRemoteHits() = runTest {
        val query = MutableStateFlow("batman")
        val providerKey = MutableStateFlow<String?>("MOVIE::1")
        val localStates = mutableListOf<VodLocalSearchState?>()
        val stremioStates = mutableListOf<StremioSearchState>()

        val localJob = launch {
            vodPagedSearchFlow(
                query = query,
                scope = MutableStateFlow(Kind.MOVIE to null),
                limit = MutableStateFlow(50),
                debounceMs = 300L,
            ) { _, _, _, _ ->
                delay(10L)
                Section(listOf(item(1L, 1L)), 1)
            }.collect { localStates += it }
        }
        val stremioJob = launch {
            stremioSearchFlow(
                query = query,
                providerKey = providerKey,
                debounceMs = 500L,
                minChars = 3,
            ) { q ->
                delay(400L)
                StremioSearchResults(
                    movies = Section(listOf(item(-10L, 0L).copy(name = "Stremio $q")), 1),
                    series = Section(emptyList(), 0),
                )
            }.collect { stremioStates += it }
        }

        // At 310 ms local results are already displayed while Stremio has not even finished debouncing.
        advanceTimeBy(310L)
        runCurrent()
        assertFalse(localStates.last()!!.loading)
        assertEquals(1, localStates.last()!!.items.size)
        assertTrue(stremioStates.isEmpty())

        // At 900 ms Stremio results arrive tagged with the exact trimmed query.
        advanceTimeBy(590L)
        runCurrent()
        val done = stremioStates.last()
        assertTrue(done.active)
        assertFalse(done.loading)
        assertEquals("batman", done.query)
        assertEquals(listOf("Stremio batman"), done.movies.items.map { it.name })

        // Changing query immediately means old Stremio state's query ("batman") no longer matches "superman".
        query.value = "superman"
        runCurrent()
        assertEquals("superman", localStates.last()!!.query)
        assertTrue(localStates.last()!!.loading)
        assertEquals("batman", stremioStates.last().query) // tagged with old query so VodViewModel ignores it

        localJob.cancel()
        stremioJob.cancel()
    }
}

