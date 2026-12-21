package com.elveum.store.paged

import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.store.StoreFactory
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.stores.paged.PagedList
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A store observed again after the cache timeout starts from its initial query, even if
 * the first load runs before the coroutine that resets the query of the previous visit.
 *
 * The store asks its scope factory for the scope of the cache first (it runs the query
 * bookkeeping), then for the scope of the value (it runs the loads). Here the loads run
 * eagerly, the bookkeeping runs when the test scheduler gets to it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreObservedAgainQueryTest : AbstractPagedStoreTest() {

    private val keepContentRequest = LoadRequest.builder()
        .keepContentOnLoadAndError()
        .keepContentOnQueryAndError()
        .build()

    @Test
    fun storeObservedAgainAfterCacheTimeout_whenLoadRunsBeforeQueryReset_doesNotUseQueryOfPreviousVisit() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var createdScopes = 0
        val scheduler = scope.testScheduler
        val store = StoreFactory.pagedStoreBuilder<Int, String>(initialKey = 0, itemId = { it })
            .setCoroutineScopeFactory(
                CoroutineScopeFactory {
                    if (createdScopes++ % 2 == 0) {
                        TestScope(StandardTestDispatcher(scheduler)) // scope of the cache
                    } else {
                        TestScope(UnconfinedTestDispatcher(scheduler)) // scope of the value: loads
                    }
                }
            )
            .setFetchDistance(1)
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { query, pageKey ->
                fetchedPages += "$query-$pageKey"
                PagedList(items = listOf("$query-item${pageKey * 2}", "$query-item${pageKey * 2 + 1}"), nextKey = pageKey + 1)
            }

        // first visit: search by "q2"
        val first = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.submitQueryAsync("q2")
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("q2-item0", "q2-item1")), first.lastItem)
        first.cancel()
        advanceTimeBy(10_000) // longer than the cache timeout
        assertEquals(2, createdScopes)
        fetchedPages.clear()

        // second visit
        val second = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        assertEquals("q1", store.queryFlow.value)
        store.onItemRendered(1)
        runCurrent()

        assertEquals(
            "queryFlow=q1 fetched=[q1-0, q1-1] list=[q1-item0, q1-item1, q1-item2, q1-item3]",
            "queryFlow=${store.queryFlow.value} fetched=$fetchedPages list=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }
    // the same for a store without paging: the value of the previous query is shown
    @Test
    fun simpleQueryStoreObservedAgainAfterCacheTimeout_whenLoadRunsBeforeQueryReset_doesNotUseQueryOfPreviousVisit() = runFlowTest {
        val fetched = mutableListOf<String>()
        var createdScopes = 0
        val scheduler = scope.testScheduler
        val store = StoreFactory.simpleStoreBuilder<String>()
            .setCoroutineScopeFactory(
                CoroutineScopeFactory {
                    if (createdScopes++ % 2 == 0) {
                        TestScope(StandardTestDispatcher(scheduler))
                    } else {
                        TestScope(UnconfinedTestDispatcher(scheduler))
                    }
                }
            )
            .setInMemoryCacheTimeout(1.seconds)
            .withQuery(initialQuery = "q1")
            .build { query ->
                fetched += query
                "value of $query"
            }
        val first = store.observe().startCollecting()
        runCurrent()
        store.submitQueryAsync("q2")
        runCurrent()
        assertResult(StoreResult.Loaded("value of q2"), first.lastItem)
        first.cancel()
        advanceTimeBy(10_000)
        fetched.clear()

        val second = store.observe().startCollecting()
        runCurrent()

        assertEquals(
            "queryFlow=q1 fetched=[q1] value=value of q1",
            "queryFlow=${store.queryFlow.value} fetched=$fetched value=${(second.lastItem as? StoreResult.Loaded)?.value}",
        )
    }
}
