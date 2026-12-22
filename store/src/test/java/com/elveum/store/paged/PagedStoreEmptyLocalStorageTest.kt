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

    // The remote source has no items on pages 1 and 2 (e.g. they are filtered out), but it
    // has a next key: the empty cached copy waits for the fetch, the fetched empty pages don't.
    @Test
    fun remotePagesWithoutItems_loadsNextPages() = runFlowTest {
        val fetchedPages = mutableListOf<Int>()
        val stored = mutableMapOf<Int, List<String>>()
        val store = storeBuilder()
            .addSuspendingLocalStorage()
            .build(
                onFetch = { pageKey ->
                    check(fetchedPages.size < 200) { "runaway pagination" }
                    fetchedPages += pageKey
                    delay(100)
                    val page = page(pageKey, totalPages = 5)
                    if (pageKey in 1..2) page.copy(items = emptyList()) else page
                },
                onSaveToStorage = { pageKey, pagedList -> stored[pageKey] = pagedList.items },
                onLoadFromStorage = { pageKey ->
                    PagedList(items = stored[pageKey] ?: emptyList(), nextKey = pageKey + 1)
                },
            )
        val collector = store.observe().startCollecting()
        runCurrent()
        advanceTimeBy(101)

        store.onItemRendered(1)
        runCurrent()
        advanceTimeBy(1_000)

        assertEquals(
            "fetched=[0, 1, 2, 3] list=[item0, item1, item6, item7]",
            "fetched=$fetchedPages list=${(collector.lastItem as? StoreResult.Loaded)?.value}",
        )
    }

}
