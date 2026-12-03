package com.elveum.store.keyed

import com.elveum.container.LoadConfig
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.isBackgroundLoading
import kotlinx.coroutines.delay
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyedQueryStoreSubmitLoadConfigTest : AbstractKeyedStoreTest() {

    @Test
    fun `GIVEN two keys WHEN submitQuery with SilentLoading for one key THEN only that key loads silently`() = runFlowTest {
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                delay(10)
                "$key-$query"
            }
        val collector1 = store.observe("k1", LoadRequest.Default).startCollecting()
        val collector2 = store.observe("k2", LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial loads

        executeInBackground { store.submitQuery("k1", "q2", loadConfig = LoadConfig.SilentLoading) }
        store.submitQueryAsync("k2", "q2")
        advanceTimeBy(5) // both keys are loading

        assertResult(StoreResult.Loaded("k1-q1"), collector1.lastItem)
        assertTrue(collector1.lastItem.isBackgroundLoading())
        assertResult(StoreResult.Loading, collector2.lastItem)
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded("k1-q2"), collector1.lastItem)
        assertResult(StoreResult.Loaded("k2-q2"), collector2.lastItem)
    }

    @Test
    fun `GIVEN key observed with default and silent requests WHEN submitQuery with Normal THEN both observers show loading`() = runFlowTest {
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                delay(10)
                "$key-$query"
            }
        val defaultCollector = store.observe("k1", LoadRequest.Default).startCollecting()
        val silentCollector = store.observe("k1", LoadRequest.Silent).startCollecting()
        advanceTimeBy(11) // initial load

        executeInBackground { store.submitQuery("k1", "q2", loadConfig = LoadConfig.Normal) }
        advanceTimeBy(5) // "q2" is loading

        assertResult(StoreResult.Loading, defaultCollector.lastItem)
        assertResult(StoreResult.Loading, silentCollector.lastItem)
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded("k1-q2"), defaultCollector.lastItem)
        assertResult(StoreResult.Loaded("k1-q2"), silentCollector.lastItem)
    }

}
