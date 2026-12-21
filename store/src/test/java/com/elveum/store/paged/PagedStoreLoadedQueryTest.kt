package com.elveum.store.paged

import com.elveum.container.BackgroundLoadState
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.stores.paged.PagedList
import com.elveum.store.stores.paged.PagedQueryStore
import com.uandcode.flowtest.FlowTestScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The query of the latest load is tracked per record: a failed refresh by the same query
 * keeps paginating the list on screen, a failed load by another query does not.
 */
class PagedStoreLoadedQueryTest : AbstractPagedStoreTest() {

    private val refreshException = IllegalStateException("refresh failed")
    private val keepContentRequest = LoadRequest.builder()
        .keepContentOnLoadAndError()
        .keepContentOnQueryAndError()
        .build()

    // the store is left (all observers gone for longer than the cache timeout) while the
    // query is "q2". When it is observed again, the query is reset to the initial one ("q1"),
    // the list of "q1" is loaded. Then "q2" is submitted again and its load fails silently.
    // Expected (R2): the kept "q1" list is not continued by pages of "q2".
    @Test
    fun `GIVEN store observed again after cache timeout WHEN query submitted again fails THEN pages of initial query are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failQ2 = false
        val store = queryStore(fetchedPages) { query, pageKey -> query == "q2" && pageKey == 0 && failQ2 }

        // first visit: search by "q2"
        val firstCollector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        store.submitQueryAsync("q2")
        loadTwoPages(store)
        assertResult(StoreResult.Loaded(queryItems("q2", 0..3)), firstCollector.lastItem)

        // the screen is closed for longer than the cache timeout
        firstCollector.cancel()
        advanceTimeBy(10_000)
        fetchedPages.clear()

        // second visit: the query is the initial one again
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
        assertEquals("q1", store.queryFlow.value)

        // the same search again, but now it fails
        failQ2 = true
        store.submitQueryAsync("q2")
        runCurrent()
        failQ2 = false
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)

        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
    }

    // the same visit/leave/visit sequence, then a plain refresh of the initial query fails.
    // Expected (R1): the kept list goes on paginating, as the query has not changed since its load.
    @Test
    fun `GIVEN store observed again after cache timeout WHEN refresh fails THEN next page of kept items is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = queryStore(fetchedPages) { _, pageKey -> pageKey == 0 && failFirstPage }

        val firstCollector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        store.submitQueryAsync("q2")
        loadTwoPages(store)
        firstCollector.cancel()
        advanceTimeBy(10_000)
        fetchedPages.clear()

        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q1-0", "q1-2"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..5)), collector.lastItem)
    }

    // no leave/visit in between.
    @Test
    fun `GIVEN store observed once WHEN refresh fails THEN next page of kept items is loaded`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        var failFirstPage = false
        val store = queryStore(fetchedPages) { _, pageKey -> pageKey == 0 && failFirstPage }

        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        failFirstPage = true
        store.invalidateAsync()
        runCurrent()
        failFirstPage = false
        store.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q1-0", "q1-2"), fetchedPages)
        assertResult(StoreResult.Loaded(queryItems("q1", 0..5)), collector.lastItem)
    }

    // invalidate() is cancelled right after it has computed the metadata of the reload
    // (the reload itself is launched, but its coroutine has not started yet).
    @Test
    fun `GIVEN changed query WHEN invalidate call is cancelled before its reload THEN next failed refresh does not continue old pages`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages, debounceMillis = 300) { query, pageKey -> query == "q2" && pageKey == 0 }
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        store.submitQueryAsync("q2") // debounced reload is pending
        runCurrent()
        // a refresh, which is cancelled before its reload is submitted
        val job = scope.launch { store.invalidate() }
        scope.launch { job.cancel() }
        runCurrent()

        // one more refresh inside the debounce: it loads "q2" and fails
        store.invalidateAsync()
        runCurrent()
        store.onItemRendered(3)
        runCurrent()

        assertResult(StoreResult.Loaded(queryItems("q1", 0..3)), collector.lastItem)
        assertEquals(listOf("q1-0", "q1-1", "q2-0"), fetchedPages)
    }

    // a keyed store, each key is observed once and left for longer than the cache timeout.
    @Test
    fun `GIVEN keyed store WHEN keys are left THEN their loaded queries are not retained`() = runFlowTest {
        val store = storeBuilder()
            .setInMemoryCacheTimeout(1.seconds)
            .withKeys<String>()
            .withQuery(initialQuery = "q1")
            .build { _, query, pageKey ->
                PagedList(items = queryItems(query, pageKey * 2..pageKey * 2 + 1), nextKey = pageKey + 1)
            }
        repeat(30) { index ->
            val collector = store.observe("key$index", keepContentRequest).startCollecting()
            runCurrent()
            collector.cancel()
            advanceTimeBy(10_000)
        }
        val sizes = internalMapSizes(store)
        assertEquals("retained entries: $sizes", true, (sizes["loadedQueries"] ?: 0) <= 1)
    }

    @Test
    fun `GIVEN page loaded before debounced reload of new query WHEN reload fails THEN pages are not continued`() = runFlowTest {
        val fetchedPages = mutableListOf<String>()
        val store = queryStore(fetchedPages, debounceMillis = 300) { query, pageKey -> query == "q2" && pageKey == 0 }
        val collector = store.observe(keepContentRequest).startCollecting()
        loadTwoPages(store)

        store.submitQueryAsync("q2")
        runCurrent()
        // the page is loaded by the new query, although the list is of the old one
        store.onItemRendered(3)
        runCurrent()
        advanceTimeBy(301)
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)
        store.onItemRendered(5)
        runCurrent()

        assertEquals(listOf("q1-0", "q1-1", "q2-2", "q2-0"), fetchedPages)
    }

    private fun internalMapSizes(root: Any): Map<String, Int> {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Any>()
        queue += root
        val result = mutableMapOf<String, Int>()
        while (queue.isNotEmpty()) {
            val obj = queue.removeFirst()
            if (!visited.add(obj)) continue
            var cls: Class<*>? = obj.javaClass
            while (cls != null && cls.name.startsWith("com.elveum.store")) {
                cls.declaredFields
                    .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                    .forEach { field ->
                        field.isAccessible = true
                        val value = field.get(obj) ?: return@forEach
                        if (obj.javaClass.simpleName == "CoreStore") {
                            when {
                                value is Map<*, *> -> result[field.name] = value.size
                                value is kotlinx.coroutines.flow.StateFlow<*> && value.value is Map<*, *> ->
                                    result[field.name] = (value.value as Map<*, *>).size
                            }
                        }
                        if (value.javaClass.name.startsWith("com.elveum.store")) queue += value
                    }
                cls = cls.superclass
            }
        }
        return result
    }

    private fun queryStore(
        fetchedPages: MutableList<String>,
        debounceMillis: Long = 0,
        fail: (String, Int) -> Boolean = { _, _ -> false },
    ) = storeBuilder()
        .setInMemoryCacheTimeout(1.seconds)
        .withQuery(initialQuery = "q1", debounceMillis = debounceMillis)
        .build { query, pageKey ->
            fetchedPages += "$query-$pageKey"
            if (fail(query, pageKey)) throw refreshException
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
