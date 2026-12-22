package com.elveum.store.paged

import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.store.StoreFactory
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.onItemRendered
import com.elveum.store.stores.paged.PagedList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A store that has more than one record (two keys, or two load requests) is left for
 * longer than the cache timeout and observed again: every record has left the cache, so
 * the store starts from scratch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreWithSeveralRecordsObservedAgainTest : AbstractPagedStoreTest() {

    private val refreshException = IllegalStateException("refresh failed")
    private val keepContentRequest = LoadRequest.builder()
        .keepContentOnLoadAndError()
        .keepContentOnQueryAndError()
        .build()

    // "Loads run eagerly, the bookkeeping runs when the scheduler gets to it", as in
    // StoreObservedAgainQueryTest. The store asks for the scope of the cache first.
    private var cacheScopeIsNext = true
    private var eagerLoads = true
    private fun com.uandcode.flowtest.FlowTestScope.racingScopeFactory() = CoroutineScopeFactory {
        val scheduler = scope.testScheduler
        if (cacheScopeIsNext || !eagerLoads) {
            cacheScopeIsNext = false
            TestScope(StandardTestDispatcher(scheduler)) // scope of the cache
        } else {
            TestScope(UnconfinedTestDispatcher(scheduler)) // scopes of values: loads
        }
    }

    // keyed query store, two keys on one screen
    @Test
    fun keyedStoreWithTwoKeysObservedAgain_doesNotUseQueryOfPreviousVisit() = runFlowTest {
        val fetched = mutableListOf<String>()
        val store = StoreFactory.simpleStoreBuilder<String>()
            .withKeys<String>()
            .setCoroutineScopeFactory(racingScopeFactory())
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                fetched += "$key-$query"
                "$key-$query"
            }
        val first1 = store.observe("k1").startCollecting()
        val first2 = store.observe("k2").startCollecting()
        runCurrent()
        store.submitQueryAsync("k2", "q2")
        runCurrent()
        assertResult(StoreResult.Loaded("k2-q2"), first2.lastItem)

        // the screen is closed for longer than the cache timeout
        first1.cancel()
        first2.cancel()
        advanceTimeBy(10_000)
        val keysAfterLeave = store.activeKeys.value
        fetched.clear()

        cacheScopeIsNext = true
        val second = store.observe("k2").startCollecting()
        runCurrent()

        assertEquals(
            "keysAfterLeave=[] queryFlow=q1 fetched=[k2-q1] value=k2-q1",
            "keysAfterLeave=$keysAfterLeave queryFlow=${store.observeQueryFlow("k2").value} fetched=$fetched " +
                    "value=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

    // paged query store observed with two load requests (e.g. two screens)
    @Test
    fun pagedStoreWithTwoRequestsObservedAgain_doesNotUseQueryOfPreviousVisit() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = StoreFactory.pagedStoreBuilder<Int, String>(initialKey = 0, itemId = { it })
            .setCoroutineScopeFactory(racingScopeFactory())
            .setFetchDistance(1)
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { query, pageKey ->
                fetchedPages += "$query-$pageKey"
                PagedList(items = listOf("$query-item${pageKey * 2}", "$query-item${pageKey * 2 + 1}"), nextKey = pageKey + 1)
            }
        val first1 = store.observe(keepContentRequest).startCollecting()
        val first2 = store.observe(LoadRequest.Default).startCollecting()
        runCurrent()
        store.submitQueryAsync("q2")
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("q2-item0", "q2-item1")), first1.lastItem)
        first1.cancel()
        first2.cancel()
        advanceTimeBy(10_000)
        fetchedPages.clear()

        // second visit, by the request whose record has left the cache
        cacheScopeIsNext = true
        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        assertEquals("q1", store.queryFlow.value)
        second.lastItem.onItemRendered(1)
        runCurrent()

        assertEquals(
            "queryFlow=q1 fetched=[q1-0, q1-1] list=[q1-item0, q1-item1, q1-item2, q1-item3]",
            "queryFlow=${store.queryFlow.value} fetched=$fetchedPages list=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

    // no race needed (every scope runs on the standard test dispatcher). The record
    // that has stayed in the cache keeps the query of its previous load, so a plain
    // refresh of the list is taken for a change of the query.
    @Test
    fun pagedStoreWithTwoRequestsObservedAgain_whenRefreshFails_nextPageOfKeptItemsIsLoaded() = runFlowTest {
        eagerLoads = false
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = StoreFactory.pagedStoreBuilder<Int, String>(initialKey = 0, itemId = { it })
            .setCoroutineScopeFactory(racingScopeFactory())
            .setFetchDistance(1)
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { query, pageKey ->
                fetchedPages += "$query-$pageKey"
                if (pageKey == 0 && failFirstPage) throw refreshException
                PagedList(items = listOf("$query-item${pageKey * 2}", "$query-item${pageKey * 2 + 1}"), nextKey = pageKey + 1)
            }
        val first1 = store.observe(LoadRequest.Default).startCollecting()
        val first2 = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.submitQueryAsync("q2")
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("q2-item0", "q2-item1")), first2.lastItem)
        first1.cancel()
        first2.cancel()
        advanceTimeBy(10_000)
        fetchedPages.clear()

        // second visit, by the request whose record has stayed in the cache
        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        second.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(
            "queryFlow=q1 fetched=[q1-0, q1-1] list=[q1-item0, q1-item1, q1-item2, q1-item3]",
            "queryFlow=${store.queryFlow.value} fetched=$fetchedPages list=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )

        // pull-to-refresh fails, then the list is scrolled
        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        second.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(
            "fetched=[q1-0, q1-1, q1-0, q1-2] list=[q1-item0, q1-item1, q1-item2, q1-item3, q1-item4, q1-item5]",
            "fetched=$fetchedPages list=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

    // the same with one load request
    @Test
    fun pagedStoreWithOneRequestObservedAgain_whenRefreshFails_nextPageOfKeptItemsIsLoaded() = runFlowTest {
        eagerLoads = false
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = StoreFactory.pagedStoreBuilder<Int, String>(initialKey = 0, itemId = { it })
            .setCoroutineScopeFactory(racingScopeFactory())
            .setFetchDistance(1)
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { query, pageKey ->
                fetchedPages += "$query-$pageKey"
                if (pageKey == 0 && failFirstPage) throw refreshException
                PagedList(items = listOf("$query-item${pageKey * 2}", "$query-item${pageKey * 2 + 1}"), nextKey = pageKey + 1)
            }
        val first2 = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.submitQueryAsync("q2")
        runCurrent()
        first2.cancel()
        advanceTimeBy(10_000)
        fetchedPages.clear()

        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        second.lastItem.onItemRendered(1)
        runCurrent()
        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        second.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(
            "fetched=[q1-0, q1-1, q1-0, q1-2] list=[q1-item0, q1-item1, q1-item2, q1-item3, q1-item4, q1-item5]",
            "fetched=$fetchedPages list=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

    // S6 (main as well): the record that has stayed in the cache is reloaded by
    // invalidate() too, but nobody observes it, so its reload never runs.
    @Test
    fun storeWithTwoRequestsObservedAgain_suspendingInvalidateReturns() = runFlowTest {
        eagerLoads = false
        val store = StoreFactory.simpleStoreBuilder<String>()
            .setCoroutineScopeFactory(racingScopeFactory())
            .setInMemoryCacheTimeout(1.seconds)
            .build { "value" }
        val first1 = store.observe(keepContentRequest).startCollecting()
        val first2 = store.observe(LoadRequest.Default).startCollecting()
        runCurrent()
        first1.cancel()
        first2.cancel()
        advanceTimeBy(10_000)

        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        assertResult(StoreResult.Loaded("value"), second.lastItem)
        var returned = false
        val job = scope.launch {
            store.invalidate()
            returned = true
        }
        advanceTimeBy(60_000)
        job.cancel()

        assertEquals("invalidate() has returned", true, returned)
    }

    // control for S6: one load request
    @Test
    fun storeWithOneRequestObservedAgain_suspendingInvalidateReturns() = runFlowTest {
        eagerLoads = false
        val store = StoreFactory.simpleStoreBuilder<String>()
            .setCoroutineScopeFactory(racingScopeFactory())
            .setInMemoryCacheTimeout(1.seconds)
            .build { "value" }
        val first1 = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        first1.cancel()
        advanceTimeBy(10_000)

        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        var returned = false
        val job = scope.launch {
            store.invalidate()
            returned = true
        }
        advanceTimeBy(60_000)
        job.cancel()

        assertEquals("invalidate() has returned", true, returned)
    }

}
