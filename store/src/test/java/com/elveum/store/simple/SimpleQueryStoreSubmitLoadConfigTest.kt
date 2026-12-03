package com.elveum.store.simple

import com.elveum.container.LoadConfig
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.isBackgroundLoading
import com.elveum.store.stores.base.QueryFailureStrategy
import com.elveum.store.stores.simple.SimpleQueryStore
import com.uandcode.flowtest.assertFailure
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleQueryStoreSubmitLoadConfigTest : AbstractSimpleStoreTest() {

    @Test
    fun `GIVEN normal request WHEN submitQuery with SilentLoading THEN content is kept while loading`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial load

        executeInBackground { store.submitQuery("q2", loadConfig = LoadConfig.SilentLoading) }
        advanceTimeBy(5) // "q2" is loading

        assertResult(StoreResult.Loaded("value-q1"), collector.lastItem)
        assertTrue(collector.lastItem.isBackgroundLoading())
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded("value-q2"), collector.lastItem)
    }

    @Test
    fun `GIVEN normal request WHEN submitQuery with SilentLoadingAndError fails THEN content is kept`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial load

        val job = executeInBackground {
            store.submitQuery(
                query = "bad",
                failureStrategy = QueryFailureStrategy.RestorePrevious,
                loadConfig = LoadConfig.SilentLoadingAndError,
            )
        }
        advanceTimeBy(20)

        job.assertFailure(IllegalStateException::class)
        assertResult(StoreResult.Loaded("value-q1"), collector.lastItem)
        assertEquals("q1", store.queryFlow.value)
    }

    @Test
    fun `GIVEN silent request WHEN submitQuery with Normal THEN loading state is emitted`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(LoadRequest.Silent).startCollecting()
        advanceTimeBy(11) // initial load

        executeInBackground { store.submitQuery("q2", loadConfig = LoadConfig.Normal) }
        advanceTimeBy(5) // "q2" is loading

        assertResult(StoreResult.Loading, collector.lastItem)
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded("value-q2"), collector.lastItem)
    }

    @Test
    fun `GIVEN silent submitted query WHEN store is invalidated later THEN observer's request is used again`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial load
        executeInBackground { store.submitQuery("q2", loadConfig = LoadConfig.SilentLoading) }
        advanceTimeBy(11)

        store.invalidateAsync()
        advanceTimeBy(5) // reload is in progress

        assertResult(StoreResult.Loading, collector.lastItem)
    }

    @Test
    fun `GIVEN SilentLoadingAndError with Replace WHEN load fails THEN content is kept and query is replaced`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial load

        val job = executeInBackground {
            store.submitQuery(
                query = "bad",
                failureStrategy = QueryFailureStrategy.Replace("cleared"),
                loadConfig = LoadConfig.SilentLoadingAndError,
            )
        }
        advanceTimeBy(20)

        job.assertFailure(IllegalStateException::class)
        assertResult(StoreResult.Loaded("value-q1"), collector.lastItem)
        assertEquals("cleared", store.queryFlow.value)
    }

    @Test
    fun `GIVEN debounce WHEN silent submitQuery is superseded by a newer query THEN newer load uses observer's request`() = runFlowTest {
        val store = createStore(debounceMillis = 100)
        val collector = store.observe(LoadRequest.Default).startCollecting()
        advanceTimeBy(11) // initial load

        executeInBackground { store.submitQuery("q2", loadConfig = LoadConfig.SilentLoading) }
        advanceTimeBy(50) // "q2" is still debounced
        store.submitQueryAsync("q3")
        advanceTimeBy(105) // "q2" is dropped, "q3" is loading

        assertResult(StoreResult.Loading, collector.lastItem)
        advanceTimeBy(10)
        assertResult(StoreResult.Loaded("value-q3"), collector.lastItem)
    }

    private fun createStore(debounceMillis: Long = 0): SimpleQueryStore<String, String> = storeBuilder()
        .withQuery(initialQuery = "q1", debounceMillis = debounceMillis)
        .build { query ->
            delay(10)
            check(query != "bad") { "wrong query" }
            "value-$query"
        }

}
