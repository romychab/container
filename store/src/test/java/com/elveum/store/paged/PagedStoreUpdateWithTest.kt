package com.elveum.store.paged

import com.elveum.store.load.StoreResult
import com.elveum.store.load.onItemRendered
import com.elveum.store.stores.paged.PagedStore
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A list assigned by `store.updateWith(StoreResult.Loaded(list))` is created from
 * scratch, without the metadata of the paged list. It still can be paginated.
 */
class PagedStoreUpdateWithTest : AbstractPagedStoreTest() {

    private val fetchedPages = mutableListOf<Int>()

    @Test
    fun updateWithLoadedList_thenItemRenderedThroughResult_nextPageIsLoaded() = runFlowTest {
        val store = createStore()
        val collector = loadTwoPagesAndAssignList(store)

        collector.lastItem.onItemRendered(4)
        runCurrent()

        assertEquals(listOf(0, 1, 2), fetchedPages)
    }

    @Test
    fun updateWithLoadedList_thenItemRenderedThroughStore_nextPageIsLoaded() = runFlowTest {
        val store = createStore()
        loadTwoPagesAndAssignList(store)

        store.onItemRendered(4)
        runCurrent()

        assertEquals(listOf(0, 1, 2), fetchedPages)
    }

    private fun FlowTestScope.loadTwoPagesAndAssignList(
        store: PagedStore<String>,
    ): TestFlowCollector<StoreResult<List<String>>> {
        val collector = store.observe().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")), collector.lastItem)

        // an item is added to the top of the list
        store.updateWith(StoreResult.Loaded(listOf("new", "item0", "item1", "item2", "item3")))
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("new", "item0", "item1", "item2", "item3")), collector.lastItem)
        assertEquals(listOf(0, 1), fetchedPages)
        return collector
    }

    private fun createStore(): PagedStore<String> = storeBuilder().build { pageKey ->
        fetchedPages += pageKey
        page(pageKey, totalPages = 5)
    }

}
