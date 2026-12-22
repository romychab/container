package com.elveum.store.keyed

import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.store.load.StoreResult
import com.elveum.store.stores.keyed.KeyedQueryStore
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * A key leaves the cache and is observed again before the store notices that it has
 * left. The key starts from its initial query, and a query submitted before can be
 * submitted again.
 *
 * The scope of the cache (the first scope the store asks for) runs the bookkeeping of
 * queries. Here its tasks are run one by one by the test.
 */
class KeyedQueryStoreKeyObservedAgainTest : AbstractKeyedStoreTest() {

    private val bookkeeping = ManualDispatcher()
    private val fetched = mutableListOf<String>()

    @Test
    fun `GIVEN key observed again before store notices it has left WHEN its previous query is submitted again THEN value is loaded by that query`() = runFlowTest {
        val store = createStore()
        val collector = observeKeyAgainAfterQuery(store)
        assertEquals("q1", store.observeQueryFlow("k1").value)
        assertResult(StoreResult.Loaded("k1-q1"), collector.lastItem)
        assertEquals(listOf("k1-q1"), fetched)

        store.submitQueryAsync("k1", "q2")
        runAll()

        assertEquals("q2", store.observeQueryFlow("k1").value)
        assertResult(StoreResult.Loaded("k1-q2"), collector.lastItem)
        assertEquals(listOf("k1-q1", "k1-q2"), fetched)
    }

    @Test
    fun `GIVEN key observed again before store notices it has left WHEN initial query is submitted THEN value is not loaded again`() = runFlowTest {
        val store = createStore()
        val collector = observeKeyAgainAfterQuery(store)

        store.submitQueryAsync("k1", "q1")
        runAll()

        assertResult(StoreResult.Loaded("k1-q1"), collector.lastItem)
        assertEquals(listOf("k1-q1"), fetched)
    }

    // Observes "k1", submits the query "q2", and observes the key again right after
    // it has left the cache: the store has not processed that yet.
    private fun FlowTestScope.observeKeyAgainAfterQuery(
        store: KeyedQueryStore<String, String, String>,
    ): TestFlowCollector<StoreResult<String>> {
        store.observe("k2").startCollecting() // keeps the store active
        val first = store.observe("k1").startCollecting()
        runAll()
        store.submitQueryAsync("k1", "q2")
        runAll()
        assertResult(StoreResult.Loaded("k1-q2"), first.lastItem)

        first.cancel()
        runCurrent()
        while (store.activeKeys.value.contains("k1")) bookkeeping.runNext()
        fetched.clear()
        val second = store.observe("k1").startCollecting()
        runCurrent() // the first load runs before the bookkeeping
        runAll()
        return second
    }

    private fun FlowTestScope.runAll() = repeat(3) {
        bookkeeping.runAll()
        runCurrent()
    }

    private fun FlowTestScope.createStore(): KeyedQueryStore<String, String, String> {
        var createdScopes = 0
        val scheduler = scope.testScheduler
        return storeBuilder()
            .setCoroutineScopeFactory(
                CoroutineScopeFactory {
                    if (createdScopes++ == 0) {
                        CoroutineScope(SupervisorJob() + bookkeeping)
                    } else {
                        TestScope(scheduler)
                    }
                }
            )
            .setInMemoryCacheTimeout(Duration.ZERO)
            .withQuery(initialQuery = "q1")
            .build { key, query ->
                fetched += "$key-$query"
                "$key-$query"
            }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
        }

        fun runNext() {
            tasks.removeFirst().run()
        }

        fun runAll() {
            while (tasks.isNotEmpty()) runNext()
        }
    }

}
