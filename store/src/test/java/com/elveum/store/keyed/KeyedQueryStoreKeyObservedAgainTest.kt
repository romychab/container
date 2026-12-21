package com.elveum.store.keyed

import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.store.load.StoreResult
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

    @Test
    fun `GIVEN key observed again before store notices it has left WHEN its previous query is submitted again THEN value is loaded by that query`() = runFlowTest {
        val bookkeeping = ManualDispatcher()
        var createdScopes = 0
        val scheduler = scope.testScheduler
        val store = storeBuilder()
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
            .build { key, query -> "$key-$query" }
        fun runAll() = repeat(3) {
            bookkeeping.runAll()
            runCurrent()
        }
        store.observe("k2").startCollecting() // keeps the store active
        val first = store.observe("k1").startCollecting()
        runAll()
        store.submitQueryAsync("k1", "q2")
        runAll()
        assertResult(StoreResult.Loaded("k1-q2"), first.lastItem)

        // the key leaves the cache; the store has not processed it yet
        first.cancel()
        runCurrent()
        while (store.activeKeys.value.contains("k1")) bookkeeping.runNext()
        val second = store.observe("k1").startCollecting()
        runAll()
        assertEquals("q1", store.observeQueryFlow("k1").value)
        assertResult(StoreResult.Loaded("k1-q1"), second.lastItem)

        store.submitQueryAsync("k1", "q2")
        runAll()

        assertEquals("q2", store.observeQueryFlow("k1").value)
        assertResult(StoreResult.Loaded("k1-q2"), second.lastItem)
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
