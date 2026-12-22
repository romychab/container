package com.elveum.container.subject.paging

import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.LoadConfig
import com.elveum.container.LoadInputsChangedMetadata
import com.elveum.container.backgroundLoadState
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.get
import com.elveum.container.exceptionOrNull
import com.elveum.container.pendingContainer
import com.elveum.container.getOrNull
import com.elveum.container.map
import com.elveum.container.subject.LazyFlowSubject
import com.elveum.container.subject.listenReloadable
import com.elveum.container.subject.newAsyncLoad
import com.elveum.container.subject.reloadAsync
import com.elveum.container.subject.updateIfSuccess
import com.elveum.container.successContainer
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import com.uandcode.flowtest.runFlowTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun listUpdatedDuringSilentReloadByOtherInputs_isReplacedByReloadedPages() = runFlowTest {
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
        collector.lastItem.reload(LoadConfig.SilentLoading, LoadInputsChangedMetadata)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 3) it.copy(title = "updated") else it } }
        runCurrent()
        assertEquals(listOf("a0", "a1", "a2", "updated"), collector.lastItem.getOrNull()?.map { it.title })
        advanceTimeBy(51)

        // the list of other inputs is not mixed with the reloaded pages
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

    @Test
    fun listUpdatedDuringReloadAfterFailedSilentReloadByOtherInputs_isReplacedByReloadedPages() = runFlowTest {
        var filter = "a"
        var firstPageDelay = 0L
        var failFirstPage = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val pageFilter = filter
            if (key == 0) delay(firstPageDelay)
            if (key == 0 && failFirstPage) throw fetchException
            emitPage(page(key).map { it.copy(title = "$pageFilter${it.id}") })
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        // the list of the previous inputs is kept, since the list of the new ones is not loaded
        filter = "b"
        failFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        runCurrent()
        assertEquals(listOf("a0", "a1", "a2", "a3"), collector.lastItem.getOrNull()?.map { it.title })

        failFirstPage = false
        firstPageDelay = 100
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 3) it.copy(title = "updated") else it } }
        advanceTimeBy(51)

        assertEquals(listOf("b0", "b1"), collector.lastItem.getOrNull()?.map { it.title })
    }

    @Test
    fun itemAddedDuringSilentRefresh_afterLoadByOtherInputs_isKeptWhenFirstPageIsRefreshed() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createControlledPageLoader(firstPageDelay = { firstPageDelay })
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the list of other inputs is loaded and shown
        subject.reloadAsync(LoadConfig.SilentLoading, LoadInputsChangedMetadata)
        runCurrent()

        firstPageDelay = 100
        subject.reloadAsync(LoadConfig.SilentLoading)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> listOf(Item(100)) + list }
        advanceTimeBy(51)

        assertEquals(listOf(100, 0, 1), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedDuringLoad_afterListOfOtherInputsIsDroppedFromOutside_isKept() = runFlowTest {
        var firstPageDelay = 0L
        var failFirstPage = false
        val loader = createControlledPageLoader(firstPageDelay = { firstPageDelay }, failFirstPage = { failFirstPage })
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the list is kept after a failed load by other inputs, then it is dropped
        failFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        runCurrent()
        subject.updateWith(pendingContainer())
        runCurrent()

        failFirstPage = false
        firstPageDelay = 100
        subject.reloadAsync(LoadConfig.Normal)
        advanceTimeBy(50)
        subject.updateWith(successContainer(listOf(Item(100))))
        advanceTimeBy(51)

        assertEquals(listOf(100, 0, 1), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedDuringLoad_afterLoadByOtherInputsHasFailed_isKept() = runFlowTest {
        var firstPageDelay = 0L
        var failFirstPage = false
        val loader = createControlledPageLoader(firstPageDelay = { firstPageDelay }, failFirstPage = { failFirstPage })
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the list is replaced by the error of a load by other inputs
        failFirstPage = true
        subject.reloadAsync(LoadConfig.Normal, LoadInputsChangedMetadata)
        runCurrent()
        assertEquals(fetchException, collector.lastItem.exceptionOrNull())

        failFirstPage = false
        firstPageDelay = 100
        subject.reloadAsync(LoadConfig.Normal)
        advanceTimeBy(50)
        subject.updateWith(successContainer(listOf(Item(100))))
        advanceTimeBy(51)

        assertEquals(listOf(100, 0, 1), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listUpdatedRightBeforeFirstPageOfReloadByOtherInputs_isReplacedByReloadedPages() = runFlowTest {
        var updateBeforeFirstPage = false
        lateinit var subject: LazyFlowSubject<List<Item>>
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0 && updateBeforeFirstPage) {
                // the update is requested before the first page is loaded, and applied after it
                subject.updateIfSuccess { list -> listOf(Item(100)) + list }
            }
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        updateBeforeFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoading, LoadInputsChangedMetadata)
        runCurrent()
        assertEquals(listOf(0, 1), collector.lastItem.getOrNull()?.map { it.id })
        collector.lastItem.onItemRendered(1)
        runCurrent()

        assertEquals(listOf(0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedWithoutMetadata_isPaginatedThroughItsContainer() = runFlowTest {
        val loader = createControlledPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        // the container is created from scratch: it has no metadata of the paged list
        subject.updateWith(successContainer(listOf(Item(100)) + items(0..3)))
        runCurrent()
        assertEquals(listOf(100, 0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
        collector.lastItem.onItemRendered(4)
        runCurrent()

        assertEquals(listOf(100, 0, 1, 2, 3, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedWithoutMetadataWhileNextPageIsLoading_keepsNextPageState() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 2) delay(1000)
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(PageState.Pending, collector.lastItem.nextPageState)

        subject.updateWith(successContainer(listOf(Item(100)) + items(0..3)))
        runCurrent()

        assertEquals(listOf(100, 0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
        assertEquals(PageState.Pending, collector.lastItem.nextPageState)
    }

    @Test
    fun listAssignedWithoutMetadata_whenLoaderEmitsNoMetadata_getsNoMetadata() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
            emitMetadata = false,
        ) { key ->
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()

        subject.updateWith(successContainer(listOf(Item(100)) + items(0..1)))
        runCurrent()

        assertEquals(listOf(100, 0, 1), collector.lastItem.getOrNull()?.map { it.id })
        assertNull(collector.lastItem.metadata.get<OnItemRenderedCallbackMetadata>())
        assertNull(collector.lastItem.metadata.get<NextPageStateMetadata>())
    }

    @Test
    fun listAssignedWithOwnNextPageState_keepsIt() = runFlowTest {
        val loader = createControlledPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)

        subject.updateWith(successContainer(items(0..3), NextPageStateMetadata(PageState.Pending)))
        runCurrent()

        assertEquals(PageState.Pending, collector.lastItem.nextPageState)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun listAssignedWithoutMetadata_afterFailedSilentRefresh_keepsNextPageError() = runFlowTest {
        var failFirstPage = false
        var failThirdPage = true
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0 && failFirstPage) throw fetchException
            if (key == 2 && failThirdPage) throw fetchException
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        assertTrue(collector.lastItem.nextPageState is PageState.Error)

        subject.updateWith(successContainer(listOf(Item(100)) + items(0..3)))
        runCurrent()

        val state = collector.lastItem.nextPageState
        assertEquals(listOf(100, 0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
        assertTrue("next page state: $state", state is PageState.Error)
        failThirdPage = false
        (state as PageState.Error).retry()
        runCurrent()
        assertEquals(listOf(100, 0, 1, 2, 3, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedWithoutMetadata_afterFailedSilentRefresh_keepsNextPagePending() = runFlowTest {
        var failFirstPage = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0 && failFirstPage) throw fetchException
            if (key == 2) delay(1000)
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        assertEquals(PageState.Pending, collector.lastItem.nextPageState)

        subject.updateWith(successContainer(listOf(Item(100)) + items(0..3)))
        runCurrent()

        assertEquals(listOf(100, 0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
        assertEquals(PageState.Pending, collector.lastItem.nextPageState)
    }

    @Test
    fun listAssignedWithoutMetadataDuringReloadByOtherInputs_doesNotPaginateNewList() = runFlowTest {
        var firstPageDelay = 0L
        val fetchedKeys = mutableListOf<Int>()
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0) delay(firstPageDelay)
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        repeat(5) {
            collector.lastItem.onItemRendered(collector.lastItem.getOrNull()!!.lastIndex)
            runCurrent()
        }
        assertEquals(items(0..11), collector.lastItem.getOrNull())
        fetchedKeys.clear()

        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoading, LoadInputsChangedMetadata)
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..11)))
        runCurrent()
        collector.lastItem.onItemRendered(11) // the assigned list is rendered
        advanceTimeBy(51)

        // nothing of the new list is rendered yet
        assertEquals(listOf(0), fetchedKeys)
        assertEquals(items(0..1), collector.lastItem.getOrNull())
    }

    @Test
    fun listUpdatedAfterFirstPageOfReloadByOtherInputs_isKeptAndPaginated() = runFlowTest {
        val loader = createControlledPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        subject.reloadAsync(LoadConfig.SilentLoading, LoadInputsChangedMetadata)
        runCurrent()
        assertEquals(items(0..1), collector.lastItem.getOrNull())

        // the fetch distance is reached without the removed item
        subject.updateIfSuccess { list -> list.drop(1) }
        runCurrent()

        assertEquals(items(1..3), collector.lastItem.getOrNull())
    }

    @Test
    fun listUpdatedDuringNewLoad_isReplacedByLoadedPages() = runFlowTest {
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
        subject.newAsyncLoad(config = LoadConfig.SilentLoading, valueLoader = loader)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> listOf(Item(100)) + list }
        advanceTimeBy(51)

        assertEquals(listOf(0, 1), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun itemAddedDuringSilentRefresh_isKeptWhenFirstPageIsRefreshed() = runFlowTest {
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

        // the same list is loaded again, e.g. by pull-to-refresh
        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoading)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> listOf(Item(100)) + list }
        advanceTimeBy(51)

        assertEquals(listOf(100, 0, 1, 2, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun listAssignedBeforeFirstPage_isKeptWhenFirstPageIsLoaded() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            delay(100)
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        advanceTimeBy(50)

        subject.updateWith(successContainer(listOf(Item(100), Item(1, title = "local"))))
        advanceTimeBy(51)

        assertEquals(listOf(Item(100), Item(0), Item(1)), collector.lastItem.getOrNull())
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

    private fun createControlledPageLoader(
        firstPageDelay: () -> Long = { 0L },
        failFirstPage: () -> Boolean = { false },
    ): PageLoader<Int, Item> {
        return pageLoader(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0) delay(firstPageDelay())
            if (key == 0 && failFirstPage()) throw fetchException
            emitPage(page(key))
            emitNextKey(key + 1)
        }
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
