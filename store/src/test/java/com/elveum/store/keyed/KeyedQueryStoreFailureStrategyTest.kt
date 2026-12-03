package com.elveum.store.keyed

import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.stores.base.QueryFailureStrategy
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyedQueryStoreFailureStrategyTest : AbstractKeyedStoreTest() {

    @Test
    fun `GIVEN RestorePrevious WHEN load of one key fails THEN only that key gets its previous query back`() = runFlowTest {
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                check(query != "bad") { "wrong query" }
                "$key-$query"
            }
        val request = LoadRequest.builder().keepContentOnQueryAndError().build()
        val collector1 = store.observe("k1", request).startCollecting()
        val collector2 = store.observe("k2", request).startCollecting()
        runCurrent()
        store.submitQuery("k1", "q2")
        store.submitQuery("k2", "q3")

        runCatching {
            store.submitQuery("k1", "bad", failureStrategy = QueryFailureStrategy.RestorePrevious)
        }
        runCurrent()

        assertEquals("q2", store.observeQueryFlow("k1").value)
        assertEquals("q3", store.observeQueryFlow("k2").value)
        assertResult(StoreResult.Loaded("k1-q2"), collector1.lastItem)
        assertResult(StoreResult.Loaded("k2-q3"), collector2.lastItem)
    }

    @Test
    fun `GIVEN key observed with two load requests WHEN load fails THEN previous query is restored once for the key`() = runFlowTest {
        val fetchedQueries = mutableListOf<String>()
        val store = storeBuilder()
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                fetchedQueries += query
                check(query != "bad") { "wrong query" }
                "$key-$query"
            }
        val request1 = LoadRequest.builder().keepContentOnQueryAndError().build()
        val request2 = LoadRequest.builder().keepContentOnQueryAndError().keepContentOnLoad().build()
        val collector1 = store.observe("k1", request1).startCollecting()
        val collector2 = store.observe("k1", request2).startCollecting()
        runCurrent()

        runCatching {
            store.submitQuery("k1", "bad", failureStrategy = QueryFailureStrategy.RestorePrevious)
        }
        runCurrent()

        assertEquals("q1", store.observeQueryFlow("k1").value)
        assertResult(StoreResult.Loaded("k1-q1"), collector1.lastItem)
        assertResult(StoreResult.Loaded("k1-q1"), collector2.lastItem)
        assertEquals(false, "q1" in fetchedQueries.drop(fetchedQueries.indexOf("bad")))
    }

}
