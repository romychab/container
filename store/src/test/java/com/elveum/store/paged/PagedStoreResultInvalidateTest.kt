package com.elveum.store.paged

import com.elveum.container.BackgroundLoadState
import com.elveum.container.LoadConfig
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.StoreResult
import com.elveum.store.load.invalidate
import com.elveum.store.load.isBackgroundLoading
import com.elveum.store.load.onItemRendered
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `StoreResult.invalidate(config)` reloads the data with the given load config instead of
 * the config of the load request (e.g. pull-to-refresh with [LoadConfig.SilentLoading]).
 */
class PagedStoreResultInvalidateTest : AbstractPagedStoreTest() {

    private val refreshException = IllegalStateException("refresh failed")
    private var failFirstPage = false

    @Test
    fun `GIVEN loaded pages WHEN result is invalidated with silent loading THEN items are kept during the reload`() = runFlowTest {
        val collector = createStore().observe().startCollecting()
        loadTwoPages(collector)

        collector.lastItem.invalidate(LoadConfig.SilentLoading)
        advanceTimeBy(50)

        assertResult(StoreResult.Loaded(items(0..3)), collector.lastItem)
        assertTrue(collector.lastItem.isBackgroundLoading())
        advanceTimeBy(51)
        assertResult(StoreResult.Loaded(items(0..1)), collector.lastItem)
    }

    @Test
    fun `GIVEN loaded pages WHEN result is invalidated without config THEN config of load request is used`() = runFlowTest {
        val collector = createStore().observe().startCollecting()
        loadTwoPages(collector)

        collector.lastItem.invalidate()
        advanceTimeBy(50)

        assertEquals(StoreResult.Loading, collector.lastItem)
    }

    @Test
    fun `GIVEN request that keeps content WHEN result is invalidated without config THEN content is kept`() = runFlowTest {
        val request = LoadRequest.builder().keepContentOnLoadAndError().build()
        val collector = createStore().observe(request).startCollecting()
        loadTwoPages(collector)

        collector.lastItem.invalidate()
        advanceTimeBy(50)

        assertResult(StoreResult.Loaded(items(0..3)), collector.lastItem)
        assertTrue(collector.lastItem.isBackgroundLoading())
    }

    @Test
    fun `GIVEN request that keeps content WHEN result is invalidated with normal config THEN loading is shown`() = runFlowTest {
        val request = LoadRequest.builder().keepContentOnLoadAndError().build()
        val collector = createStore().observe(request).startCollecting()
        loadTwoPages(collector)

        collector.lastItem.invalidate(LoadConfig.Normal)
        advanceTimeBy(50)

        assertEquals(StoreResult.Loading, collector.lastItem)
    }

    @Test
    fun `GIVEN loaded pages WHEN result is invalidated with silent loading and errors and load fails THEN items are kept`() = runFlowTest {
        val collector = createStore().observe().startCollecting()
        loadTwoPages(collector)

        failFirstPage = true
        collector.lastItem.invalidate(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(101)

        assertResult(StoreResult.Loaded(items(0..3)), collector.lastItem)
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)
    }

    private fun FlowTestScope.loadTwoPages(collector: TestFlowCollector<StoreResult<List<String>>>) {
        advanceTimeBy(101)
        collector.lastItem.onItemRendered(1)
        advanceTimeBy(101)
        assertResult(StoreResult.Loaded(items(0..3)), collector.lastItem)
    }

    private fun items(ids: IntRange): List<String> = ids.map { "item$it" }

    private fun createStore() = storeBuilder().build { pageKey ->
        delay(100)
        if (pageKey == 0 && failFirstPage) throw refreshException
        page(pageKey, totalPages = 5)
    }

}
