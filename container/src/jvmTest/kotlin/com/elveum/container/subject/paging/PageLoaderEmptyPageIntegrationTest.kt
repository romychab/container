package com.elveum.container.subject.paging

import com.elveum.container.Container
import com.elveum.container.LoadConfig
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.getOrNull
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
 * A page that has lost all its items (they are removed from outside) does not stop
 * pagination: the next page is still loaded. A page that is loaded empty ends the list.
 *
 * Pages have 2 items: page 0 -> 0, 1; page 1 -> 2, 3; page 2 -> 4, 5 ...
 * Page 2 and the following ones are slow (1000 ms).
 */
class PageLoaderEmptyPageIntegrationTest {

    private val refreshException = IllegalStateException("refresh failed")
    private val fetchedKeys = mutableListOf<Int>()
    private var failFirstPage = false

    // nothing is removed: the page interrupted by a failed refresh is loaded again
    @Test
    fun failedSilentReload_whileNextPageIsBeingFetched_loadsItAgain() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys) // page 2 is being fetched

        failSilentReload(collector)
        advanceTimeBy(5_000)

        assertEquals(listOf(0, 1, 2, 0, 2), fetchedKeys)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    // the last page is removed, no refresh: the next page is loaded
    @Test
    fun allItemsOfLastPageRemoved_nextPageIsLoaded() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.updateIfSuccess { list -> list.filter { it.id !in setOf(2, 3) } }
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys) // the removal has satisfied the fetch distance
        advanceTimeBy(5_000)

        assertEquals(listOf(0, 1, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    // the last page is removed, the next page is being fetched, a silent refresh fails
    @Test
    fun allItemsOfLastPageRemoved_thenFailedSilentReload_nextPageIsLoadedAgain() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.updateIfSuccess { list -> list.filter { it.id !in setOf(2, 3) } }
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys) // page 2 is being fetched
        failSilentReload(collector)
        assertEquals(listOf(0, 1), collector.lastItem.getOrNull()?.map { it.id })
        advanceTimeBy(5_000)
        collector.lastItem.onItemRendered(1)
        runCurrent()
        advanceTimeBy(5_000)

        assertEquals(listOf(0, 1, 2, 0, 2), fetchedKeys)
        assertEquals(listOf(0, 1, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    // the same with "clear all"
    @Test
    fun listCleared_thenFailedSilentReload_nextPageIsLoadedAgain() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.updateIfSuccess { emptyList() }
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys) // page 2 is being fetched
        failSilentReload(collector)
        advanceTimeBy(5_000)

        // the index rendered before the list has been cleared is still in effect,
        // so the pages after the interrupted one may be loaded as well
        assertEquals(listOf(0, 1, 2, 0, 2), fetchedKeys.take(5))
        assertEquals(listOf(4, 5), collector.lastItem.getOrNull()?.map { it.id }?.take(2))
    }

    // one-item pages: one removed item is a whole page
    @Test
    fun singleItemPages_lastItemRemoved_thenFailedSilentReload_nextPageIsLoadedAgain() = runFlowTest {
        val subject = createSubject(createPageLoader(pageSize = 1))
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(0)
        runCurrent()
        assertEquals(listOf(0, 1), collector.lastItem.getOrNull()?.map { it.id })

        subject.updateIfSuccess { list -> list.filter { it.id != 1 } }
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys) // page 2 is being fetched
        failSilentReload(collector)
        advanceTimeBy(5_000)

        assertEquals(listOf(0, 1, 2, 0, 2), fetchedKeys)
        assertEquals(listOf(0, 2), collector.lastItem.getOrNull()?.map { it.id })
    }

    // without a refresh: the page emits its next key later than its items,
    // and the first page is fetched once again in between
    @Test
    fun allItemsOfLoadingPageRemoved_whenItEmitsNextKeyLater_nextPageIsLoaded() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            when (key) {
                0 -> {
                    // a cached copy, then the fetched one
                    emitPage(page(0))
                    emitNextKey(1)
                    delay(200)
                    emitPage(page(0))
                }
                1 -> {
                    emitPage(page(1))
                    delay(300)
                    emitNextKey(2)
                }
                else -> {
                    emitPage(page(key))
                    emitNextKey(key + 1)
                }
            }
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        advanceTimeBy(100)
        subject.updateIfSuccess { list -> list.filter { it.id !in setOf(2, 3) } }
        runCurrent()
        advanceTimeBy(500)
        assertEquals(listOf(0, 1), collector.lastItem.getOrNull()?.map { it.id }?.take(2))
        collector.lastItem.onItemRendered(collector.lastItem.getOrNull()!!.lastIndex)
        runCurrent()
        advanceTimeBy(5_000)

        assertEquals(listOf(0, 1, 2), fetchedKeys.take(3))
        assertEquals(listOf(0, 1, 4, 5), collector.lastItem.getOrNull()?.map { it.id }?.take(4))
    }

    // A loader that always emits the next key: the list ends when a page has no items.
    @Test
    fun pageLoadedEmptyWithNextKey_endsList() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            emitPage(if (key < 2) page(key) else emptyList())
            if (key < 20) emitNextKey(key + 1) // the limit only stops the test if the list goes on
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        repeat(3) {
            collector.lastItem.onItemRendered(3)
            runCurrent()
            advanceTimeBy(5_000)
        }

        assertEquals(listOf(0, 1, 2), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)
    }

    // A page shows its cached copy first, and the cache is empty.
    @Test
    fun pageEmittedEmptyBeforeItsItems_doesNotLoadNextPagesAtOnce() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            emitPage(emptyList())
            if (key < 20) emitNextKey(key + 1) // the limit only stops the test if pages go on
            delay(100)
            emitPage(page(key))
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()

        runCurrent()
        assertEquals(listOf(0), fetchedKeys)
        advanceTimeBy(5_000)

        assertEquals(listOf(0), fetchedKeys)
        assertEquals(items(0..1), collector.lastItem.getOrNull())
    }

    private fun FlowTestScope.loadTwoPages(collector: TestFlowCollector<Container<List<Item>>>) {
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    private fun FlowTestScope.failSilentReload(collector: TestFlowCollector<Container<List<Item>>>) {
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
    }

    private fun FlowTestScope.createSubject(
        loader: PageLoader<Int, Item> = createPageLoader(),
    ): LazyFlowSubject<List<Item>> {
        return LazyFlowSubject.create(
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
    }

    private fun createPageLoader(pageSize: Int = 2): PageLoader<Int, Item> {
        return pageLoader(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            if (key >= 2) delay(1_000)
            emitPage(if (pageSize == 2) page(key) else items(key..key))
            if (key + 1 < 5) emitNextKey(key + 1)
        }
    }

    private fun page(key: Int): List<Item> = items(key * 2..key * 2 + 1)

    private fun items(ids: IntRange): List<Item> = ids.map { Item(it) }

    private data class Item(
        val id: Int,
        val title: String = "title$id",
    )
}
