package com.elveum.store.simple

import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.stores.base.QueryFailure
import com.elveum.store.stores.base.QueryFailureStrategy
import com.elveum.store.stores.simple.SimpleQueryStore
import com.uandcode.flowtest.JobStatus
import com.uandcode.flowtest.assertCompleted
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SimpleQueryStoreFailureStrategyTest : AbstractSimpleStoreTest() {

    private val fetchedQueries = mutableListOf<String>()
    private val wrongQueryException = WrongQueryException()

    @Test
    fun `GIVEN default strategy WHEN load fails THEN failed query stays current`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()

        submitAndCatch { store.submitQuery("bad") }
        submitAndCatch { store.invalidate() } // reloads the failed query, so fails again

        assertEquals("bad", store.queryFlow.value)
        assertEquals(listOf("q1", "bad", "bad"), fetchedQueries)
    }

    @Test
    fun `GIVEN RestorePrevious WHEN load fails THEN previous query is restored without a new load`() = runFlowTest {
        val store = createStore()
        val collector = store.observe(silentRequest()).startCollecting()
        runCurrent()

        val thrown = submitAndCatch {
            store.submitQuery("bad", failureStrategy = QueryFailureStrategy.RestorePrevious)
        }
        runCurrent()

        assertSame(wrongQueryException, thrown)
        assertEquals("q1", store.queryFlow.value)
        assertEquals(listOf("q1", "bad"), fetchedQueries)
        assertResult(StoreResult.Loaded("value-q1"), collector.lastItem)
    }

    @Test
    fun `GIVEN RestorePrevious WHEN load fails and store is invalidated THEN previous query is loaded`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()
        store.submitQuery("q2")

        submitAndCatch { store.submitQuery("bad", failureStrategy = QueryFailureStrategy.RestorePrevious) }
        store.invalidate()

        assertEquals("q2", store.queryFlow.value)
        assertEquals(listOf("q1", "q2", "bad", "q2"), fetchedQueries)
    }

    @Test
    fun `GIVEN Replace WHEN load fails THEN query is replaced without a new load`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()

        submitAndCatch { store.submitQuery("bad", failureStrategy = QueryFailureStrategy.Replace("cleared")) }
        runCurrent()

        assertEquals("cleared", store.queryFlow.value)
        assertEquals(listOf("q1", "bad"), fetchedQueries)
    }

    @Test
    fun `GIVEN Custom WHEN load fails THEN resolver gets the failure and its query becomes current`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()
        var receivedFailure: QueryFailure<String>? = null
        val strategy = QueryFailureStrategy.Custom<String> { failure ->
            receivedFailure = failure
            if (failure.exception is WrongQueryException) failure.previousQuery else failure.failedQuery
        }

        submitAndCatch { store.submitQuery("bad", failureStrategy = strategy) }

        assertEquals(QueryFailure("bad", "q1", wrongQueryException), receivedFailure)
        assertEquals("q1", store.queryFlow.value)
    }

    @Test
    fun `GIVEN Custom resolver throws WHEN load fails THEN load error is rethrown with resolver error suppressed`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()
        val resolverException = IllegalArgumentException("resolver")
        val strategy = QueryFailureStrategy.Custom<String> { throw resolverException }

        val thrown = submitAndCatch { store.submitQuery("bad", failureStrategy = strategy) }

        assertSame(wrongQueryException, thrown)
        assertEquals(listOf(resolverException), thrown?.suppressed?.toList())
        assertEquals("bad", store.queryFlow.value)
    }

    @Test
    fun `GIVEN RestorePrevious WHEN newer query is submitted during the failing load THEN newer query is kept`() = runFlowTest {
        val store = createStore(debounceMillis = 100, fetchDelayMillis = 10)
        store.observe(silentRequest()).startCollecting()
        advanceTimeBy(111) // initial load

        executeInBackground {
            submitAndCatch { store.submitQuery("bad", failureStrategy = QueryFailureStrategy.RestorePrevious) }
        }
        advanceTimeBy(105) // debounce passed, "bad" is loading
        store.submitQueryAsync("q3") // its load starts only after the debounce
        advanceTimeBy(6) // "bad" fails
        runCurrent()

        assertEquals("q3", store.queryFlow.value)
    }

    @Test
    fun `GIVEN Custom WHEN newer query cancels the load THEN strategy is not applied`() = runFlowTest {
        val store = createStore(fetchDelayMillis = 10)
        store.observe(silentRequest()).startCollecting()
        advanceTimeBy(11) // initial load
        var isResolverCalled = false
        val strategy = QueryFailureStrategy.Custom<String> { isResolverCalled = true; it.previousQuery }

        val job = executeInBackground { store.submitQuery("bad", failureStrategy = strategy) }
        advanceTimeBy(5) // "bad" is loading
        store.submitQueryAsync("q3")
        advanceTimeBy(20)

        job.assertCompleted(Unit)
        assertEquals(false, isResolverCalled)
        assertEquals("q3", store.queryFlow.value)
    }

    @Test
    fun `GIVEN Custom WHEN caller is cancelled during the load THEN strategy is not applied`() = runFlowTest {
        val store = createStore(fetchDelayMillis = 10)
        store.observe(silentRequest()).startCollecting()
        advanceTimeBy(11) // initial load
        var isResolverCalled = false
        val strategy = QueryFailureStrategy.Custom<String> { isResolverCalled = true; it.previousQuery }

        val job = executeInBackground { store.submitQuery("bad", failureStrategy = strategy) }
        advanceTimeBy(5) // "bad" is loading
        job.cancel()
        advanceTimeBy(20)

        assertEquals(JobStatus.Cancelled, job.status)
        assertEquals(false, isResolverCalled)
        assertEquals("bad", store.queryFlow.value)
    }

    @Test
    fun `GIVEN RestorePrevious WHEN load succeeds THEN submitted query stays current`() = runFlowTest {
        val store = createStore()
        store.observe(silentRequest()).startCollecting()
        runCurrent()

        store.submitQuery("q2", failureStrategy = QueryFailureStrategy.RestorePrevious)

        assertEquals("q2", store.queryFlow.value)
    }

    private fun createStore(
        debounceMillis: Long = 0,
        fetchDelayMillis: Long = 0,
    ): SimpleQueryStore<String, String> = storeBuilder()
        .withQuery(initialQuery = "q1", debounceMillis = debounceMillis)
        .build { query ->
            fetchedQueries += query
            if (fetchDelayMillis > 0) delay(fetchDelayMillis)
            if (query == "bad") throw wrongQueryException
            "value-$query"
        }

    // the Spacemail setup: a rejected query keeps the previous content on screen
    private fun silentRequest() = LoadRequest.builder()
        .keepContentOnQueryAndError()
        .build()

    private suspend fun submitAndCatch(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            e
        }

    // opts out of coroutine stack-trace recovery, so the same instance reaches the caller
    @OptIn(ExperimentalCoroutinesApi::class)
    private class WrongQueryException : Exception("wrong query"), CopyableThrowable<WrongQueryException> {
        override fun createCopy(): WrongQueryException? = null
    }

}
