package com.elveum.store.simple

import com.elveum.container.BackgroundLoadState
import com.elveum.container.handleErrorOnce
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleStoreHandleErrorOnceTest : AbstractSimpleStoreTest() {

    private val request = LoadRequest.builder().keepContentOnLoadAndError().build()
    private val handledErrors = mutableListOf<String?>()

    private var fetchCount = 0
    private val store by lazy {
        storeBuilder().build(
            onFetch = {
                delay(10)
                fetchCount++
                if (fetchCount > 1) throw IllegalStateException("error-$fetchCount")
                "value"
            }
        )
    }

    @Test
    fun `GIVEN handled refresh error WHEN observe again before cache expires THEN error is not handled again`() = runFlowTest {
        val collector = store.observe(request).startCollecting()
        advanceTimeBy(11)
        store.invalidateAsync()
        advanceTimeBy(11)
        collector.lastItem.handleError()
        collector.cancel()
        advanceTimeBy(1000)

        val newCollector = store.observe(request).startCollecting()
        runCurrent()

        // the failed state is still delivered to the new observer
        assertResult(StoreResult.Loaded("value"), newCollector.lastItem)
        assertTrue(newCollector.lastItem.backgroundLoadState is BackgroundLoadState.Error)
        newCollector.lastItem.handleError()
        assertEquals(listOf("error-2"), handledErrors)
    }

    @Test
    fun `GIVEN handled refresh error WHEN next refresh fails THEN new error is handled`() = runFlowTest {
        val collector = store.observe(request).startCollecting()
        advanceTimeBy(11)

        repeat(2) {
            store.invalidateAsync()
            advanceTimeBy(11)
            collector.lastItem.handleError()
        }

        assertEquals(listOf("error-2", "error-3"), handledErrors)
    }

    private fun StoreResult<String>.handleError() {
        backgroundLoadState.handleErrorOnce { handledErrors += it.message }
    }

}
