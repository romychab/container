package com.elveum.store.paged

import com.elveum.container.BackgroundLoadState
import com.elveum.container.LoadInputsChangedMetadata
import com.elveum.container.subject.paging.PageState
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.invalidate
import com.elveum.store.load.nextPageState
import com.elveum.store.load.onItemRendered
import com.elveum.store.stores.paged.PagedList
import com.elveum.store.stores.paged.PagedQueryStore
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.JobStatus
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A refresh that fails but keeps the loaded pages on screen must not stop
 * the pagination of those pages.
 */
class PagedStoreFailedRefreshTest : AbstractPagedStoreTest() {

    private val refreshException = IllegalStateException("refresh failed")
    private val keepContentRequest = LoadRequest.builder()
        .keepContentOnLoadAndError()
        .keepContentOnQueryAndError()
        .build()

    @Test
    fun `GIVEN failed refresh that keeps items WHEN last item is rendered THEN next page is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        var failFirstPage = false
        val store = storeBuilder().build { pageKey ->
            fetchedPages += pageKey
            if (pageKey == 0 && failFirstPage) throw refreshException
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.onItemRendered(1) // load the second page
        runCurrent()

        failFirstPage = true
        store.invalidateAsync() // pull-to-refresh
        runCurrent()
        failFirstPage = false

        // items are kept, the failure is reported as a background error
        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")),
            collector.lastItem,
        )
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)

        store.onItemRendered(3) // scroll to the end of the kept list
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedPages)
        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3", "item4", "item5")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN failed refresh that keeps items WHEN item is rendered via result THEN next page is loaded`() = runFlowTest {
        var failFirstPage = false
        val store = storeBuilder().build { pageKey ->
            if (pageKey == 0 && failFirstPage) throw refreshException
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()

        failFirstPage = true
        collector.lastItem.invalidate()
        runCurrent()

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3", "item4", "item5")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN failed next page WHEN refresh fails THEN next page can still be retried`() = runFlowTest {
        var failFirstPage = false
        var failNextPage = true
        val store = storeBuilder().build { pageKey ->
            if (pageKey == 0 && failFirstPage) throw refreshException
            if (pageKey == 1 && failNextPage) throw IllegalArgumentException("next page failed")
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.onItemRendered(1) // the second page fails
        runCurrent()
        assertTrue(collector.lastItem.nextPageState is PageState.Error)

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()

        val pageState = collector.lastItem.nextPageState
        assertTrue(pageState is PageState.Error)

        failNextPage = false
        (pageState as PageState.Error).retry()
        runCurrent()

        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN failed refresh that keeps items WHEN refresh succeeds THEN pagination starts from first page`() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        var failFirstPage = false
        val store = storeBuilder().build { pageKey ->
            fetchedPages += pageKey
            if (pageKey == 0 && failFirstPage) throw refreshException
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.onItemRendered(1)
        runCurrent()
        failFirstPage = true
        store.invalidateAsync()
        runCurrent()

        failFirstPage = false
        store.invalidateAsync()
        runCurrent()

        assertResult(StoreResult.Loaded(listOf("item0", "item1")), collector.lastItem)
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)

        store.onItemRendered(1)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 0, 1), fetchedPages)
        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN refresh that does not keep items on error WHEN refresh fails THEN emit failed result`() = runFlowTest {
        var failFirstPage = false
        val store = storeBuilder().build { pageKey ->
            if (pageKey == 0 && failFirstPage) throw refreshException
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(LoadRequest.Silent).startCollecting()
        runCurrent()

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()

        assertResult(StoreResult.Failed(refreshException), collector.lastItem)
    }

    @Test
    fun `GIVEN failed query that keeps items WHEN last item is rendered THEN pages of old query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { query, pageKey ->
                fetchedPages += "$query-$pageKey"
                if (query == "q2" && pageKey == 0) throw refreshException
                PagedList(
                    items = listOf("$query-item${pageKey * 2}", "$query-item${pageKey * 2 + 1}"),
                    nextKey = pageKey + 1,
                )
            }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.onItemRendered(1)
        runCurrent()

        store.submitQueryAsync("q2") // fails, but the items of the previous query are kept
        runCurrent()
        assertResult(
            StoreResult.Loaded(listOf("q1-item0", "q1-item1", "q1-item2", "q1-item3")),
            collector.lastItem,
        )

        store.onItemRendered(3)
        runCurrent()

        // the kept items belong to the previous query: the next page of the new query
        // must not be appended to them
        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
        assertResult(
            StoreResult.Loaded(listOf("q1-item0", "q1-item1", "q1-item2", "q1-item3")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN failed suspending query that keeps items WHEN last item is rendered THEN pages of old query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages)
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        val job = executeInBackground { store.submitQuery("q2") }
        runCurrent()
        assertTrue(job.status is JobStatus.Failed)
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
    }

    @Test
    fun `GIVEN refresh requested right after new query WHEN it fails THEN pages of old query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages)
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        // the refresh replaces the reload of the new query before that reload starts:
        store.submitQueryAsync("q2")
        scope.launch { store.invalidateAsync() }
        runCurrent()
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
    }

    @Test
    fun `GIVEN refresh requested before debounced reload of new query WHEN it fails THEN pages of old query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages, debounceMillis = 300)
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        store.submitQueryAsync("q2")
        runCurrent()
        store.invalidateAsync() // pull-to-refresh before the debounced reload
        runCurrent()
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)

        advanceTimeBy(301) // the debounced reload fails as well
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-0", "q2-0"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
    }

    @Test
    fun `GIVEN the same query submitted again WHEN its load fails THEN next page of kept items is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = queryStore(fetchedPages, failFirstPage = { failFirstPage })
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        failFirstPage = true
        val job = executeInBackground { store.submitQuery("q1") }
        runCurrent()
        failFirstPage = false
        assertTrue(job.status is JobStatus.Failed)
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q1-0", "q1-2"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..5)), collector.lastItem)
    }

    @Test
    fun `GIVEN fresh request observed before debounced reload of new query WHEN its load fails THEN pages of old query are not continued`() = runFlowTest {
        val freshRequest = LoadRequest.builder()
            .freshMode()
            .keepContentOnLoadAndError()
            .keepContentOnQueryAndError()
            .build()
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages, debounceMillis = 300)
        val collector = store.observe(freshRequest).startCollecting()
        loadTwoPages(store)

        store.submitQueryAsync("q2")
        advanceTimeBy(100)
        // the fresh request reloads the data by the new query, which fails:
        val secondCollector = store.observe(freshRequest).startCollecting()
        runCurrent()
        store.onItemRendered(3)
        advanceTimeBy(301)

        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), secondCollector.lastItem)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
    }

    @Test
    fun `GIVEN loaded new query WHEN its refresh fails THEN next page of new query is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = queryStore(fetchedPages, failFirstPage = { failFirstPage })
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        store.submitQueryAsync("q3")
        loadTwoPages(store)
        assertResult(StoreResult.Loaded(queryItems("q3", 0..3)), collector.lastItem)

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        store.onItemRendered(3)
        runCurrent()

        assertResult(StoreResult.Loaded(queryItems("q3", 0..5)), collector.lastItem)
    }

    @Test
    fun `GIVEN refresh marked by changed inputs WHEN it fails THEN next page of kept items is not loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        var failFirstPage = false
        val store = storeBuilder().build { pageKey ->
            fetchedPages += pageKey
            if (pageKey == 0 && failFirstPage) throw refreshException
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe(keepContentRequest).startCollecting()
        runCurrent()
        store.onItemRendered(1)
        runCurrent()

        failFirstPage = true
        store.invalidateAsync(LoadInputsChangedMetadata)
        runCurrent()
        failFirstPage = false
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0), fetchedPages)
        assertResult(
            StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")),
            collector.lastItem,
        )
    }

    @Test
    fun `GIVEN another fresh request observed before debounced reload of new query WHEN reload fails THEN pages of old query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages, debounceMillis = 300)
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        store.submitQueryAsync("q2")
        advanceTimeBy(100)
        // another observer loads the data by the new query before the debounced reload:
        val secondCollector = store.observe(LoadRequest.builder().freshMode().build()).startCollecting()
        advanceTimeBy(301)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
        secondCollector.cancel()
    }

    @Test
    fun `GIVEN request observed after query change WHEN its refresh fails THEN next page of kept items is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = queryStore(fetchedPages, failFirstPage = { failFirstPage })
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        store.submitQueryAsync("q3")
        loadTwoPages(store)
        // one more request is observed, its data is loaded by the current query
        val otherRequest = LoadRequest.builder().keepContentOnLoadAndError().build()
        val otherCollector = store.observe(otherRequest).startCollecting()
        runCurrent()
        otherCollector.lastItem.onItemRendered(1)
        runCurrent()
        assertResult(StoreResult.Loaded(queryItems("q3", 0..3)), otherCollector.lastItem)

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        otherCollector.lastItem.onItemRendered(3)
        runCurrent()

        assertResult(StoreResult.Loaded(queryItems("q3", 0..5)), otherCollector.lastItem)
        collector.cancel()
    }

    private fun queryStore(
        fetchedPages: MutableList<String>,
        debounceMillis: Long = 0,
        failFirstPage: () -> Boolean = { false },
    ) = storeBuilder()
        .withQuery(initialQuery = "q1", debounceMillis = debounceMillis)
        .build { query, pageKey ->
            fetchedPages += "$query-$pageKey"
            // the first page of the "q2" query can't be loaded
            if (pageKey == 0 && (query == "q2" || failFirstPage())) throw refreshException
            PagedList(
                items = queryItems(query, pageKey * 2..pageKey * 2 + 1),
                nextKey = pageKey + 1,
            )
        }

    private fun queryItems(query: String, ids: IntRange) = ids.map { "$query-item$it" }

    private fun FlowTestScope.loadTwoPages(store: PagedQueryStore<String, String>) {
        runCurrent()
        store.onItemRendered(1)
        runCurrent()
    }

}
