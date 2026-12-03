package com.elveum.store.paged

import com.elveum.container.LoadConfig
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.isBackgroundLoading
import com.elveum.store.stores.paged.PagedList
import kotlinx.coroutines.delay
import org.junit.Assert.assertTrue
import org.junit.Test

class PagedQueryStoreSubmitLoadConfigTest : AbstractPagedStoreTest() {

    @Test
    fun `GIVEN normal request WHEN submitQuery with SilentLoading THEN loaded pages are kept while loading`() = runFlowTest {
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { query, _ ->
                delay(10)
                PagedList(listOf("$query-item0", "$query-item1"), nextKey = null)
            }
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // first page

        executeInBackground { store.submitQuery("q2", loadConfig = LoadConfig.SilentLoading) }
        advanceTimeBy(5) // "q2" is loading

        assertResult(StoreResult.Loaded(listOf("q1-item0", "q1-item1")), collector.lastItem)
        assertTrue(collector.lastItem.isBackgroundLoading())
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded(listOf("q2-item0", "q2-item1")), collector.lastItem)
    }

}
