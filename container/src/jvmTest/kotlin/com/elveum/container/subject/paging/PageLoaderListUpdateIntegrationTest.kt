package com.elveum.container.subject.paging

import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.LoadConfig
import com.elveum.container.backgroundLoadState
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.getOrNull
import com.elveum.container.map
import com.elveum.container.subject.LazyFlowSubject
import com.elveum.container.subject.listenReloadable
import com.elveum.container.subject.updateIfSuccess
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import com.uandcode.flowtest.runFlowTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A list updated from outside (e.g. by `updateIfSuccess`) keeps the update while its
 * pages are still being loaded.
 */
class PageLoaderListUpdateIntegrationTest {

    private val fetchException = IllegalStateException("fetch failed")
    private var isOffline = false

    @Test
    fun itemUpdatedWhilePageIsLoading_isNotRevertedByNextPage() = runFlowTest {
        val subject = createSubject(createCachedPageLoader())
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the second page has shown its cached items, and it is still being fetched
        subject.updateIfSuccess { list -> list.map { if (it.id == 2) it.copy(title = "updated") else it } }
        runCurrent()

        collector.lastItem.onItemRendered(3)
        runCurrent()

        val expectedItems = items(0..5).map { if (it.id == 2) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun itemRemovedWhilePageIsLoading_isNotBroughtBackByNextPage() = runFlowTest {
        val subject = createSubject(createCachedPageLoader())
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the second page has shown its cached items, and it is still being fetched
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        runCurrent()

        collector.lastItem.onItemRendered(2)
        runCurrent()

        assertEquals(listOf(0, 1, 3, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun itemUpdatedWhileLastPageIsLoading_isKeptWhenPageFailsSilently() = runFlowTest {
        val subject = createSubject(createCachedPageLoader(totalPages = 2), LoadConfig.SilentLoadingAndError)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the last page has shown its cached items, and it is still being fetched
        isOffline = true
        subject.updateIfSuccess { list -> list.map { if (it.id == 2) it.copy(title = "updated") else it } }
        runCurrent()

        advanceTimeBy(101)

        val expectedItems = items(0..3).map { if (it.id == 2) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)
    }

    @Test
    fun itemRemovedWhileLastPageIsLoading_isNotBroughtBackWhenPageFailsSilently() = runFlowTest {
        val subject = createSubject(createCachedPageLoader(totalPages = 2), LoadConfig.SilentLoadingAndError)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the last page has shown its cached items, and it is still being fetched
        isOffline = true
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        runCurrent()

        advanceTimeBy(101)

        assertEquals(listOf(0, 1, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun itemUpdatedWhileLastPageIsLoading_isKeptWhenListIsEmittedWithoutMetadata() = runFlowTest {
        val loader = createCachedPageLoader(totalPages = 2, emitMetadata = false)
        val subject = createSubject(loader, LoadConfig.SilentLoadingAndError)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        loader.onItemRendered(1)
        runCurrent()
        // the last page has shown its cached items, and it is still being fetched
        isOffline = true
        subject.updateIfSuccess { list -> list.map { if (it.id == 2) it.copy(title = "updated") else it } }
        runCurrent()

        advanceTimeBy(101)

        val expectedItems = items(0..3).map { if (it.id == 2) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)
    }

    @Test
    fun listAssignedWithItsLoadingStateWhileLastPageIsLoading_isFinishedWhenLoadCompletes() = runFlowTest {
        val loader = createCachedPageLoader(totalPages = 2, emitMetadata = false)
        val subject = createSubject(loader, LoadConfig.SilentLoadingAndError)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        loader.onItemRendered(1)
        runCurrent()
        // the last page has shown its cached items, and it is still being fetched
        isOffline = true
        val updatedItems = items(0..3).map { if (it.id == 2) it.copy(title = "updated") else it }
        val updatedContainer = collector.lastItem.map { updatedItems }
        assertEquals(BackgroundLoadState.Loading, updatedContainer.backgroundLoadState)
        subject.updateWith(updatedContainer)
        runCurrent()

        advanceTimeBy(101)

        assertEquals(updatedItems, collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)
    }

    @Test
    fun listUpdatedDuringSilentReload_isReplacedByReloadedPages() = runFlowTest {
        var filter = "a"
        var firstPageDelay = 0L
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val pageFilter = filter
            if (key == 0) delay(firstPageDelay)
            emitPage(page(key).map { it.copy(title = "$pageFilter${it.id}") })
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(listOf("a0", "a1", "a2", "a3"), collector.lastItem.getOrNull()?.map { it.title })

        filter = "b"
        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoading)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 3) it.copy(title = "updated") else it } }
        runCurrent()
        assertEquals(listOf("a0", "a1", "a2", "updated"), collector.lastItem.getOrNull()?.map { it.title })
        advanceTimeBy(51)

        // the same list as after a reload without updates: the reloaded first page
        assertEquals(listOf("b0", "b1"), collector.lastItem.getOrNull()?.map { it.title })
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(listOf("b0", "b1", "b2", "b3"), collector.lastItem.getOrNull()?.map { it.title })
    }

    @Test
    fun listUpdatedDuringSilentReload_keepsUpdateUntilFirstPageIsReloaded() = runFlowTest {
        var firstPageDelay = 0L
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0) delay(firstPageDelay)
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoading)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.filter { it.id != 3 } }
        advanceTimeBy(49)

        assertEquals(listOf(0, 1, 2), collector.lastItem.getOrNull()?.map { it.id })
    }

    private fun FlowTestScope.loadTwoPages(collector: TestFlowCollector<Container<List<Item>>>) {
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    private fun FlowTestScope.createSubject(
        loader: PageLoader<Int, Item>,
        loadConfig: LoadConfig = LoadConfig.Normal,
    ): LazyFlowSubject<List<Item>> {
        return LazyFlowSubject.create(
            loadConfig = loadConfig,
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
    }

    // a loader whose pages after the first one show a cached copy before they are fetched
    private fun createCachedPageLoader(
        totalPages: Int = 5,
        emitMetadata: Boolean = true,
    ): PageLoader<Int, Item> {
        return pageLoader(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
            emitMetadata = emitMetadata,
        ) { key ->
            if (key > 0) {
                emitPage(page(key))
                if (key + 1 < totalPages) emitNextKey(key + 1)
                delay(100)
                if (isOffline) throw fetchException
            }
            emitPage(page(key))
            if (key + 1 < totalPages) emitNextKey(key + 1)
        }
    }

    private fun page(key: Int): List<Item> = items(key * 2..key * 2 + 1)

    private fun items(ids: IntRange): List<Item> = ids.map { Item(it) }

    private data class Item(
        val id: Int,
        val title: String = "title$id",
    )

}
