package com.elveum.store.paged

import com.elveum.store.load.StoreResult
import com.elveum.store.load.onItemRendered
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A list assigned by `store.updateWith(StoreResult.Loaded(list))` is created from
 * scratch, without the metadata of the paged list. It still can be paginated.
 */
class PagedStoreUpdateWithTest : AbstractPagedStoreTest() {

    @Test
    fun updateWithLoadedList_thenScroll_nextPageIsLoaded() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        val store = storeBuilder().build { pageKey ->
            fetchedPages += pageKey
            page(pageKey, totalPages = 5)
        }
        val collector = store.observe().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("item0", "item1", "item2", "item3")), collector.lastItem)

        // an item is added to the top of the list
        store.updateWith(StoreResult.Loaded(listOf("new", "item0", "item1", "item2", "item3")))
        runCurrent()
        assertResult(StoreResult.Loaded(listOf("new", "item0", "item1", "item2", "item3")), collector.lastItem)
        collector.lastItem.onItemRendered(4)
        runCurrent()
        val viaResult = fetchedPages.toList()
        store.onItemRendered(4)
        runCurrent()
        val viaStore = fetchedPages.toList()

        assertEquals("via result: [0, 1, 2]; via store: [0, 1, 2]", "via result: $viaResult; via store: $viaStore")
    }
}
