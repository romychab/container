package com.elveum.store.paged

import com.elveum.store.load.StoreResult
import com.elveum.store.stores.paged.PagedList
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A paged store with a local storage that reads a page by offset: the storage always
 * knows the next key, and it has no items on the first start.
 */
class PagedStoreEmptyLocalStorageTest : AbstractPagedStoreTest() {

    // Nothing is scrolled.
    @Test
    fun localStorageWithoutItems_doesNotFetchAllPagesAtOnce() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        val stored = mutableMapOf<Int, List<String>>()
        val store = storeBuilder()
            .addSuspendingLocalStorage()
            .build(
                onFetch = { pageKey ->
                    check(fetchedPages.size < 200) { "runaway pagination" }
                    fetchedPages += pageKey
                    delay(100)
                    page(pageKey, totalPages = 5)
                },
                onSaveToStorage = { pageKey, pagedList -> stored[pageKey] = pagedList.items },
                onLoadFromStorage = { pageKey ->
                    PagedList(items = stored[pageKey] ?: emptyList(), nextKey = pageKey + 1)
                },
            )
        val collector = store.observe().startCollecting()
        runCurrent()
        val fetchedAtStart = fetchedPages.toList()
        advanceTimeBy(101)

        assertEquals(
            "fetchedAtStart=[0] fetched=[0] list=[item0, item1]",
            "fetchedAtStart=$fetchedAtStart fetched=$fetchedPages list=${(collector.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

}
