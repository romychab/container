package com.elveum.container.subject.paging

import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.FlowComposer
import com.elveum.container.LoadConfig
import com.elveum.container.LoadConfigOneShotMetadata
import com.elveum.container.LoadInputsChangedMetadata
import com.elveum.container.sourceType
import com.elveum.container.UnknownSourceType
import com.elveum.container.SourceTypeMetadata
import com.elveum.container.RemoteSourceType
import com.elveum.container.LoadInputsVersionMetadata
import com.elveum.container.backgroundLoadState
import com.elveum.container.errorContainer
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.factory.DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS
import com.elveum.container.get
import com.elveum.container.getOrNull
import com.elveum.container.subject.LazyFlowSubject
import com.elveum.container.subject.listenReloadable
import com.elveum.container.subject.newAsyncLoad
import com.elveum.container.subject.reloadAsync
import com.elveum.container.subject.transformation.LoaderDecorator
import com.elveum.container.subject.updateIfSuccess
import com.elveum.container.successContainer
import com.uandcode.flowtest.CollectStatus
import com.uandcode.flowtest.FlowTestScope
import com.uandcode.flowtest.TestFlowCollector
import com.uandcode.flowtest.runFlowTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reload that fails but keeps the loaded pages on screen ([LoadConfig.SilentLoadingAndError])
 * must not stop the pagination of those pages.
 */
class PageLoaderFailedSilentReloadIntegrationTest {

    private val refreshException = IllegalStateException("refresh failed")

    private val fetchedKeys = mutableListOf<Int>()
    private var failFirstPage = false

    private val fetchedFilteredKeys = mutableListOf<String>()
    private var filter = "a"

    @Test
    fun failedSilentReload_keepsLoadedPages() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)

        failSilentReload(collector)

        assertEquals(items(0..3), collector.lastItem.getOrNull())
        assertEquals(
            BackgroundLoadState.Error(refreshException),
            collector.lastItem.backgroundLoadState,
        )
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)
    }

    @Test
    fun failedSilentReload_whenItemRenderedViaContainer_loadsNextPage() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenItemRenderedViaLoader_loadsNextPage() = runFlowTest {
        val loader = createPageLoader()
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        loader.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenItemRenderedViaContainerEmittedBeforeReload_loadsNextPage() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        val containerBeforeReload = collector.lastItem
        failSilentReload(collector)

        // the screen may still hold a container it has received before the reload
        containerBeforeReload.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_keepsLoadingFurtherPages() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        collector.lastItem.onItemRendered(3)
        runCurrent()
        collector.lastItem.onItemRendered(5)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2, 3), fetchedKeys)
        assertEquals(items(0..7), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_keepsBackgroundErrorAfterNextPageIsLoaded() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(
            BackgroundLoadState.Error(refreshException),
            collector.lastItem.backgroundLoadState,
        )
    }

    @Test
    fun failedSilentReload_whenRepeated_stillLoadsNextPage() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)
        failSilentReload(collector)

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenLastItemWasRenderedBeforeReload_loadsInterruptedPageAgain() = runFlowTest {
        var nextPageDelay = 100L
        val loader = createPageLoader { key ->
            if (key == 2) delay(nextPageDelay)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the user is at the end of the list, the third page is being loaded:
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(PageState.Pending, collector.lastItem.nextPageState)

        // the reload interrupts the load of the third page and then fails:
        nextPageDelay = 0
        failSilentReload(collector)

        // nothing new is rendered, but the third page is loaded anyway:
        assertEquals(listOf(0, 1, 2, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenNextPageHasFailedBefore_keepsNextPageError() = runFlowTest {
        val nextPageException = IllegalArgumentException("next page failed")
        var failNextPage = true
        val loader = createPageLoader { key ->
            if (key == 2 && failNextPage) throw nextPageException
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertTrue(collector.lastItem.nextPageState is PageState.Error)

        failSilentReload(collector)

        val pageState = collector.lastItem.nextPageState
        assertEquals(nextPageException, (pageState as? PageState.Error)?.exception)
        assertEquals(listOf(0, 1, 2, 0), fetchedKeys) // the failed page waits for a retry

        failNextPage = false
        (pageState as PageState.Error).retry()
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)
    }

    @Test
    fun failedSilentReload_whenNextPageErrorWasEmittedBeforeReload_retriesByOldRetryFunction() = runFlowTest {
        var failNextPage = true
        val loader = createPageLoader { key ->
            if (key == 2 && failNextPage) throw IllegalArgumentException("next page failed")
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        val pageStateBeforeReload = collector.lastItem.nextPageState as PageState.Error
        failSilentReload(collector)

        failNextPage = false
        pageStateBeforeReload.retry()
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_keepsListUpdatedDuringReload() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        firstPageDelay = 100
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        advanceTimeBy(51)
        failFirstPage = false

        val expectedKeptItems = items(0..3).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedKeptItems, collector.lastItem.getOrNull())

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(expectedKeptItems + items(4..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenAllPagesAreLoaded_keepsListWithoutNewLoads() = runFlowTest {
        val loader = createPageLoader(totalPages = 2)
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        failSilentReload(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
        assertEquals(
            BackgroundLoadState.Error(refreshException),
            collector.lastItem.backgroundLoadState,
        )
    }

    @Test
    fun successfulSilentReload_afterFailedOne_restartsPagingFromFirstPage() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()

        assertEquals(items(0..1), collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)

        collector.lastItem.onItemRendered(1)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 0, 1), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedReload_withoutSilentErrors_replacesPagesByError() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)

        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoading)
        runCurrent()

        val container = collector.lastItem
        assertTrue(container is Container.Error && container.exception == refreshException)
    }

    @Test
    fun failedSilentReload_causedByChangedDependency_doesNotLoadNextPageOfOldPages() = runFlowTest {
        val filterFlow = MutableStateFlow("a")
        val fetchedPages = mutableListOf<String>()
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val config = FlowComposer.Config(LoadConfig.SilentLoadingAndError)
            val filter = dependsOnFlow("filter", config) { filterFlow }
            fetchedPages += "$filter$key"
            if (filter == "b" && key == 0) throw refreshException
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)

        // the filter is changed, but pages of the new filter can't be loaded:
        filterFlow.value = "b"
        advanceTimeBy(DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS + 1)
        assertEquals(items(0..3), collector.lastItem.getOrNull())

        // pages of the old filter are kept, but they must not be continued by the new filter:
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("a0", "a1", "b0"), fetchedPages)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenInterruptedPageEmitsNextKeyAgain_loadsNextPageOnce() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key)) // e.g. a cached page
            emitNextKey(key + 1)
            if (key == 2) {
                delay(100)
                emitPage(page(key)) // a fresh page
            }
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the third page has emitted its next key, and it is still being loaded:
        collector.lastItem.onItemRendered(3)
        advanceTimeBy(50)

        failSilentReload(collector)
        advanceTimeBy(101)
        collector.lastItem.onItemRendered(5)
        runCurrent()

        // the third page is loaded again, and the fourth page is loaded only once:
        assertEquals(listOf(0, 1, 2, 0, 2, 3), fetchedKeys)
        assertEquals(items(0..7), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenNextPageFailsLater_reportsNextPageError() = runFlowTest {
        val nextPageException = IllegalArgumentException("next page failed")
        var failNextPage = false
        val loader = createPageLoader { key ->
            if (key == 2 && failNextPage) throw nextPageException
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        failNextPage = true
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(items(0..3), collector.lastItem.getOrNull())
        val pageState = collector.lastItem.nextPageState
        assertEquals(nextPageException, (pageState as? PageState.Error)?.exception)

        failNextPage = false
        (pageState as PageState.Error).retry()
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_keepsListUpdatedAfterReload() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        runCurrent()
        collector.lastItem.onItemRendered(3)
        runCurrent()

        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_failsFlowOfReload() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        failFirstPage = true
        val reloadCollector = subject.reload(LoadConfig.SilentLoadingAndError).startCollecting()
        runCurrent()

        val status = reloadCollector.collectStatus
        assertEquals(refreshException.message, (status as? CollectStatus.Failed)?.exception?.message)
    }

    @Test
    fun failedSilentReload_whenDecoratorCleansUpCacheLater_dropsKeptPages() = runFlowTest {
        var isSignedOut = false
        val decorator = LoaderDecorator { originLoader ->
            if (isSignedOut) completeWithCacheCleanUp() else originLoader()
        }
        val subject = LazyFlowSubject.create(
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            loaderDecorator = decorator,
            valueLoader = createPageLoader(),
        )
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        isSignedOut = true
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(Container.Pending, collector.lastItem)
    }

    @Test
    fun failedSilentReload_withoutPagingMetadata_keepsBackgroundErrorAndLoadsNextPage() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
            emitMetadata = false,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        runCurrent()
        loader.onItemRendered(1)
        runCurrent()

        failSilentReload(collector)

        assertEquals(items(0..3), collector.lastItem.getOrNull())
        assertEquals(
            BackgroundLoadState.Error(refreshException),
            collector.lastItem.backgroundLoadState,
        )

        loader.onItemRendered(3)
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterListReplacedByErrorAndAnotherList_doesNotContinueOldPages() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.updateWith(errorContainer(IllegalStateException("manual error")))
        subject.updateWith(successContainer(items(100..101)))
        runCurrent()
        failSilentReload(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(100..101), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterPagesReplacedByErrorOfAnotherReload_doesNotContinueOldPages() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the pages are replaced by an error:
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.Normal)
        runCurrent()
        assertTrue(collector.lastItem is Container.Error)

        // another list is assigned while a silent reload is in progress, then the reload fails:
        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(100..101)))
        advanceTimeBy(51)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 0), fetchedKeys)
        assertEquals(items(100..101), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterCacheExpiration_doesNotContinueOldPages() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = LazyFlowSubject.create(
            cacheTimeoutMillis = 1000,
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.cancel()
        advanceTimeBy(1001)
        assertEquals(Container.Pending, subject.currentValue())

        // the reload is requested before the next subscription, a list with the same
        // items is assigned while the first page is loading, then the reload fails:
        failFirstPage = true
        firstPageDelay = 100
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        val newCollector = subject.listenReloadable().startCollecting()
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..3)))
        advanceTimeBy(51)
        loader.onItemRendered(3)
        runCurrent()

        // the pages have been dropped along with the expired value
        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), newCollector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenRepeatedAfterListUpdate_keepsUpdate() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)
        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        runCurrent()

        failSilentReload(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterReloadByChangedInputsReplacedBeforeStart_doesNotContinueOldPages() = runFlowTest {
        val (subject, loader) = createFilteredSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))

        // the reload by the changed filter is replaced by a refresh before it starts:
        filter = "b"
        subject.reloadAsync(
            metadata = LoadInputsChangedMetadata + LoadConfigOneShotMetadata(LoadConfig.SilentLoadingAndError),
        )
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()
        loader.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("a0", "a1", "b0"), fetchedFilteredKeys)
        assertEquals(filteredItems("a", 0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_rightAfterDependencyChange_doesNotContinueOldPages() = runFlowTest {
        val filterFlow = MutableStateFlow("a")
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val filter = dependsOnFlow("filter") { filterFlow }
            fetchedFilteredKeys += "$filter$key"
            if (filter == "b" && key == 0) throw refreshException
            emitPage(filteredItems(filter, key * 2..key * 2 + 1))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))

        // the refresh comes before the debounced reload caused by the dependency:
        filterFlow.value = "b"
        runCurrent()
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf("a0", "a1", "b0"), fetchedFilteredKeys)
        assertEquals(filteredItems("a", 0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_keepsOneShotMetadataOfKeptList() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, Tag("the load of the kept list"))
        loadTwoPages(collector)
        assertEquals(Tag("the load of the kept list"), collector.lastItem.metadata.get<Tag>())

        failSilentReload(collector)
        assertEquals(Tag("the load of the kept list"), collector.lastItem.metadata.get<Tag>())

        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(Tag("the load of the kept list"), collector.lastItem.metadata.get<Tag>())
    }

    @Test
    fun failedSilentReload_afterListReplacedByUpdate_doesNotReportBackgroundErrorAgain() = runFlowTest {
        val loader = createPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        // the container with the background error is replaced:
        subject.updateWith(successContainer(items(0..3).map { it.copy(title = "edited") }))
        runCurrent()
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)

        loader.onItemRendered(3)
        runCurrent()

        assertEquals(6, collector.lastItem.getOrNull()?.size)
        assertEquals(BackgroundLoadState.Idle, collector.lastItem.backgroundLoadState)
    }

    @Test
    fun failedSilentReload_emitsKeptListOnce() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        val countBeforeReload = collector.count

        failSilentReload(collector)

        // the list being reloaded, then the same list with the failure
        val emittedStates = collector.collectedItems
            .drop(countBeforeReload)
            .map { it.backgroundLoadState }
        assertEquals(
            listOf(BackgroundLoadState.Loading, BackgroundLoadState.Error(refreshException)),
            emittedStates,
        )
    }

    @Test
    fun failedSilentReload_whenInterruptedPageEmitsKeyOfLoadedPage_doesNotLoadThatPageAgain() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            if (key == 1) {
                emitPage(page(key)) // e.g. a cached page
                emitNextKey(key + 1)
                delay(100)
            }
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1) // the second page emits cached data and goes on
        runCurrent()
        collector.lastItem.onItemRendered(3) // the third page is loaded completely
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys)

        failSilentReload(collector)
        advanceTimeBy(101)

        // only the interrupted second page is loaded again:
        assertEquals(listOf(0, 1, 2, 0, 1), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)
    }

    @Test
    fun failedSilentReload_whenFirstPageWasInterrupted_doesNotLoadFirstPageAgain() = runFlowTest {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key)) // e.g. a cached page
            emitNextKey(key + 1)
            delay(100)
            emitPage(page(key))
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        runCurrent()
        assertEquals(items(0..1), collector.lastItem.getOrNull())

        failSilentReload(collector)
        advanceTimeBy(101)
        assertEquals(listOf(0, 0), fetchedKeys)

        collector.lastItem.onItemRendered(1)
        advanceTimeBy(101)

        assertEquals(listOf(0, 0, 1), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedRightAfterPageIsEmitted_keepsListWithoutHoles() = runFlowTest {
        var reloadAfterThirdPage = false
        lateinit var subject: LazyFlowSubject<List<Item>>
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key == 2 && reloadAfterThirdPage) {
                // the reload is requested before the emitted page reaches collectors
                reloadAfterThirdPage = false
                failFirstPage = true
                subject.reload(LoadConfig.SilentLoadingAndError)
            }
        }
        subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        reloadAfterThirdPage = true
        collector.lastItem.onItemRendered(3)
        runCurrent()
        failFirstPage = false
        repeat(2) {
            collector.lastItem.onItemRendered(collector.lastItem.getOrNull()!!.lastIndex)
            runCurrent()
        }

        // the third page has been loaded once, and its items are in the list:
        assertEquals(listOf(0, 1, 2, 0, 3, 4), fetchedKeys)
        assertEquals(items(0..9), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenListOfInterruptedReloadIsNotShown_keepsShownListAsIs() = runFlowTest {
        var reloadAfterFirstPage = false
        lateinit var subject: LazyFlowSubject<List<Item>>
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key))
            if (key == 0 && reloadAfterFirstPage) {
                // the first page of this reload does not reach collectors
                reloadAfterFirstPage = false
                failFirstPage = true
                subject.reload(LoadConfig.SilentLoadingAndError)
            }
            emitNextKey(key + 1)
        }
        subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(items(0..5), collector.lastItem.getOrNull())

        // the first reload is interrupted by the second one, which fails:
        reloadAfterFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        collector.lastItem.onItemRendered(5)
        loader.onItemRendered(5)
        runCurrent()

        // pages of the interrupted reload do not describe the shown list: no pages are
        // loaded on top of it
        assertEquals(listOf(0, 1, 2, 0, 0), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenFirstPageEmitsNextKeyBeforeFailing_doesNotLoadPagesAgain() = runFlowTest {
        var isOffline = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            emitNextKey(key + 1) // keys are page numbers known upfront
            if (isOffline) throw refreshException
            emitPage(page(key))
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(items(0..5), collector.lastItem.getOrNull())

        isOffline = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()

        // nothing has been rendered after the failed reload:
        assertEquals(listOf(0, 1, 2, 0), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(PageState.Idle, collector.lastItem.nextPageState)
    }

    @Test
    fun failedSilentReload_whenRestartedPageCompletesBeforeItsKeyIsEmittedAgain_loadsItOnce() = runFlowTest {
        var isRestarted = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key))
            if (key == 1 && isRestarted) delay(50) // the next key comes later this time
            emitNextKey(key + 1)
            if ((key == 1 || key == 2) && !isRestarted) delay(1000) // both pages are in progress
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(listOf(0, 1, 2), fetchedKeys)

        isRestarted = true
        failSilentReload(collector)
        advanceTimeBy(100)

        // both interrupted pages are loaded again once:
        assertEquals(listOf(0, 1, 2, 0, 1, 2), fetchedKeys)
    }

    @Test
    fun failedSilentReload_afterItemRemovedFromList_loadsNextPage() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        runCurrent()

        failSilentReload(collector)
        collector.lastItem.onItemRendered(2)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedKeys)
        assertEquals(listOf(0, 1, 3, 4, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun failedSilentReload_whenItemIsRemovedDuringReload_keepsListWithoutRemovedItem() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        firstPageDelay = 100
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        advanceTimeBy(51)
        failFirstPage = false
        loader.onItemRendered(2)
        runCurrent()

        // loaded pages can't be matched with the list anymore: it is kept as is
        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(listOf(0, 1, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun failedReload_withoutSilentErrors_afterFailedSilentReload_replacesPagesByError() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)
        failSilentReload(collector)

        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoading)
        runCurrent()

        val container = collector.lastItem
        assertTrue(container is Container.Error && container.exception == refreshException)
    }

    @Test
    fun failedSilentReload_afterItemRemovedDuringPreviousFailedReload_doesNotBringItemBack() = runFlowTest {
        val (subject, collector) = loadTwoPagesWithSlowFirstPage()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.filter { it.id != 3 } }
        advanceTimeBy(51)
        assertEquals(items(0..2), collector.lastItem.getOrNull())

        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(101)

        assertEquals(items(0..2), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterItemRemovedDuringInterruptedReload_doesNotBringItemBack() = runFlowTest {
        val (subject, collector) = loadTwoPagesWithSlowFirstPage()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.filter { it.id != 3 } }
        runCurrent()

        // the reload is interrupted by another one, which fails
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(101)

        assertEquals(items(0..2), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterItemUpdatedDuringInterruptedReload_keepsUpdate() = runFlowTest {
        val (subject, collector) = loadTwoPagesWithSlowFirstPage()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        runCurrent()

        // the reload is interrupted by another one, which fails
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(101)
        failFirstPage = false
        collector.lastItem.onItemRendered(3)
        advanceTimeBy(101)

        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenAllPagesAreLoadedAndItemIsRemoved_doesNotBringItemBack() = runFlowTest {
        val subject = createSubject(createPageLoader(totalPages = 2))
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        subject.updateIfSuccess { list -> list.filter { it.id != 3 } }
        runCurrent()

        repeat(2) { failSilentReload(collector) }

        assertEquals(items(0..2), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedTogetherWithDependencyChange_doesNotContinueOldPages() = runFlowTest {
        val filterFlow = MutableStateFlow("a")
        var failLoads = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val filter = dependsOnFlow("filter") { filterFlow }
            fetchedFilteredKeys += "$filter$key"
            if (failLoads && key == 0) throw refreshException
            emitPage(filteredItems(filter, key * 2..key * 2 + 1))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))

        // the subject has not observed the changed dependency yet:
        failLoads = true
        filterFlow.value = "b"
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(filteredItems("a", 0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterSuccessfulReloadByChangedDependency_loadsNextPage() = runFlowTest {
        val filterFlow = MutableStateFlow("a")
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            val filter = dependsOnFlow("filter") { filterFlow }
            if (failFirstPage && key == 0) throw refreshException
            emitPage(filteredItems(filter, key * 2..key * 2 + 1))
            emitNextKey(key + 1)
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))
        filterFlow.value = "b"
        advanceTimeBy(DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS + 1)
        loadTwoPages(collector, expectedItems = filteredItems("b", 0..3))

        failSilentReload(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(filteredItems("b", 0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedNewLoad_withSameLoaderAfterReloadByChangedInputs_doesNotContinueOldPages() = runFlowTest {
        val (subject, loader) = createFilteredSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))

        // the reload by changed inputs is replaced before it starts:
        filter = "b"
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        subject.newAsyncLoad(config = LoadConfig.SilentLoadingAndError, valueLoader = loader)
        runCurrent()
        collector.lastItem.onItemRendered(3)
        loader.onItemRendered(3)
        runCurrent()

        assertEquals(filteredItems("a", 0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenRestartedPageFails_keepsItemsItHasShown() = runFlowTest {
        var isOffline = false
        val loader = createTwoStepPageLoader(isOffline = { isOffline }, twoStepKey = 2)
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        // the third page has shown its items, and it is still being loaded
        assertEquals(items(0..5), collector.lastItem.getOrNull())

        isOffline = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()

        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Error(refreshException), collector.lastItem.backgroundLoadState)
    }

    @Test
    fun failedSilentReload_whenRestartedMiddlePageFails_keepsListWithoutHoles() = runFlowTest {
        var isOffline = false
        val loader = createTwoStepPageLoader(isOffline = { isOffline }, twoStepKey = 1)
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        // the second page has shown its items, and it is still being loaded
        assertEquals(items(0..5), collector.lastItem.getOrNull())

        isOffline = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        runCurrent()
        assertEquals(items(0..5), collector.lastItem.getOrNull())

        // the next page is still loaded when the device is online again
        isOffline = false
        collector.lastItem.onItemRendered(5)
        runCurrent()
        assertEquals(items(0..7), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenRepeatedManyTimes_doesNotRetainSessionsOfPreviousReloads() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)

        repeat(500) { failSilentReload(collector) }

        // the container on screen is emitted by the first session, and it has to
        // reach only the session that owns its pages now
        val sessions = pagingObjectsReachableFrom(collector.lastItem)
            .count { it is com.elveum.container.subject.paging.internal.PageLoadSession<*, *> }
        assertTrue("reachable sessions: $sessions", sessions <= 2)
    }

    @Test
    fun failedSilentReload_afterPagesReplacedByErrorOfFailedReload_doesNotContinueOldPages() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the pages are replaced by the error of a failed reload:
        firstPageDelay = 100
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoading)
        advanceTimeBy(101)
        assertTrue(collector.lastItem is Container.Error)

        // a list with the same items is assigned during the next reload, which fails too:
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..3)))
        advanceTimeBy(51)
        failFirstPage = false
        loader.onItemRendered(3)
        advanceTimeBy(101)

        assertEquals(listOf(0, 1, 0, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterPagesDroppedByDecorator_doesNotContinueOldPages() = runFlowTest {
        var isSignedOut = false
        var firstPageDelay = 0L
        val decorator = LoaderDecorator { originLoader ->
            if (isSignedOut) completeWithCacheCleanUp() else originLoader()
        }
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = LazyFlowSubject.create(
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            loaderDecorator = decorator,
            valueLoader = loader,
        )
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the decorator drops the pages when the next one is requested:
        isSignedOut = true
        collector.lastItem.onItemRendered(3)
        runCurrent()
        assertEquals(Container.Pending, collector.lastItem)
        isSignedOut = false

        // a list with the same items is assigned during the next reload, which fails:
        firstPageDelay = 100
        failFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..3)))
        advanceTimeBy(51)
        failFirstPage = false
        loader.onItemRendered(3)
        advanceTimeBy(101)

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenRestartedPageFails_doesNotBringRemovedItemBack() = runFlowTest {
        var isOffline = false
        val loader = createTwoStepPageLoader(isOffline = { isOffline }, twoStepKey = 1)
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the second page has shown its items, and it is still being loaded
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        runCurrent()

        isOffline = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()

        assertEquals(listOf(0, 1, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun failedSilentReload_whenTwoRestartedPagesFail_doesNotBringRemovedItemBack() = runFlowTest {
        var isOffline = false
        // the second and the third pages show their items, and then go on loading
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (isOffline) throw refreshException
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key > 0) {
                delay(1000)
                emitPage(page(key))
            }
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        subject.updateIfSuccess { list -> list.filter { it.id != 4 } }
        runCurrent()

        isOffline = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(2001)

        assertEquals(listOf(0, 1, 2, 3, 5), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun failedSilentReload_whenPageAfterRestartedOneFailsFirst_doesNotBringRemovedItemBack() = runFlowTest {
        var isOffline = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            if (key == 0 && isOffline) throw refreshException
            if (key == 1 && isOffline) {
                delay(500)
                throw refreshException
            }
            if (key == 2) {
                delay(100)
                if (isOffline) throw refreshException
            }
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key == 1) {
                // the second page shows its items, and then it goes on loading
                delay(1000)
                emitPage(page(key))
            }
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3) // the third page is being loaded
        runCurrent()
        subject.updateIfSuccess { list -> list.filter { it.id != 2 } }
        runCurrent()

        isOffline = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(2001)

        assertEquals(listOf(0, 1, 3), collector.lastItem.getOrNull()?.map { it.id })
    }

    @Test
    fun failedSilentReload_whenRestartedPageFails_keepsItemUpdatedBeforeReload() = runFlowTest {
        var isOffline = false
        val loader = createTwoStepPageLoader(isOffline = { isOffline }, twoStepKey = 1)
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // the second page has shown its items, and it is still being loaded
        subject.updateIfSuccess { list -> list.map { if (it.id == 2) it.copy(title = "updated") else it } }
        runCurrent()

        isOffline = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()

        val expectedItems = items(0..3).map { if (it.id == 2) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenItemIsReplacedByAnotherOneDuringReload_keepsListWithoutPagination() = runFlowTest {
        val (subject, collector) = loadTwoPagesWithSlowFirstPage()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        val updatedItems = items(0..2) + Item(99)
        subject.updateIfSuccess { updatedItems }
        advanceTimeBy(51)
        failFirstPage = false
        collector.lastItem.onItemRendered(3)
        advanceTimeBy(101)

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(updatedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedTogetherWithListUpdate_keepsUpdate() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        // the update is passed to the pages which are about to be interrupted by
        // the reload, so it is never applied to them:
        failFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        runCurrent()
        failFirstPage = false
        collector.lastItem.onItemRendered(3)
        runCurrent()

        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterInputsChangedTwice_doesNotContinueOldPages() = runFlowTest {
        var failLoads = false
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedFilteredKeys += "$filter$key"
            if (failLoads && key == 0) throw refreshException
            emitPage(filteredItems(filter, key * 2..key * 2 + 1))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector, expectedItems = filteredItems("a", 0..3))
        filter = "b"
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        loadTwoPages(collector, expectedItems = filteredItems("b", 0..3))

        filter = "c"
        failLoads = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        runCurrent()
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(filteredItems("b", 0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun successfulSilentReload_whenRepeatedManyTimes_doesNotRetainSessionsOfPreviousReloads() = runFlowTest {
        val collector = createSubject().listenReloadable().startCollecting()
        loadTwoPages(collector)

        repeat(50) {
            collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
            loadTwoPages(collector)
        }

        val sessions = pagingObjectsReachableFrom(collector.lastItem)
            .count { it is com.elveum.container.subject.paging.internal.PageLoadSession<*, *> }
        assertTrue("reachable sessions: $sessions", sessions <= 2)
    }

    @Test
    fun failedSilentReload_whenFailedPageIsRetried_loadsPagesAfterIt() = runFlowTest {
        var failPages = true
        // the third page shows its items and the key of the fourth page, then it fails;
        // the fourth page fails as well
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) throw refreshException
            if (key == 3 && failPages) throw IllegalArgumentException("page failed")
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key == 2 && failPages) {
                delay(100)
                throw IllegalArgumentException("page failed")
            }
        }
        val collector = createSubject(loader).listenReloadable().startCollecting()
        loadTwoPages(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()
        collector.lastItem.onItemRendered(5)
        advanceTimeBy(101)
        assertTrue(collector.lastItem.nextPageState is PageState.Error)
        failSilentReload(collector)

        failPages = false
        (collector.lastItem.nextPageState as PageState.Error).retry()
        runCurrent()
        collector.lastItem.onItemRendered(5)
        runCurrent()

        assertEquals(listOf(0, 1, 2, 3, 0, 2, 3), fetchedKeys)
        assertEquals(items(0..7), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenListIsUpdatedAsSoonAsFailureIsReported_keepsUpdate() = runFlowTest {
        // the failed first page has scheduled other pages, so it takes time to stop them
        // before the kept pages are taken over
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0 && failFirstPage) {
                emitNextKey(1)
                emitNextKey(2)
                throw refreshException
            }
            emitPage(page(key))
            emitNextKey(key + 1)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        var isUpdated = false
        val screenJob = scope.launch(StandardTestDispatcher(scope.testScheduler)) {
            subject.listenReloadable().collect { container ->
                if (container.backgroundLoadState is BackgroundLoadState.Error && !isUpdated) {
                    isUpdated = true
                    subject.updateIfSuccess { list ->
                        list.map { if (it.id == 1) it.copy(title = "updated") else it }
                    }
                }
            }
        }
        runCurrent()

        failSilentReload(collector)
        val stateAfterUpdate = collector.lastItem.backgroundLoadState
        collector.lastItem.onItemRendered(3)
        runCurrent()
        screenJob.cancel()

        assertTrue(isUpdated)
        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
        // the update has replaced the list along with its state
        assertEquals(BackgroundLoadState.Idle, stateAfterUpdate)
        assertEquals(stateAfterUpdate, collector.lastItem.backgroundLoadState)
    }

    @Test
    fun failedSilentReload_whenListIsUpdatedDuringReload_keepsReportedFailureWhileLoadingNextPages() = runFlowTest {
        val (subject, collector) = loadTwoPagesWithSlowFirstPage()
        failFirstPage = true
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 1) it.copy(title = "updated") else it } }
        advanceTimeBy(51)
        failFirstPage = false

        collector.lastItem.onItemRendered(3)
        advanceTimeBy(101)

        val expectedItems = items(0..5).map { if (it.id == 1) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
        assertEquals(
            BackgroundLoadState.Error(refreshException),
            collector.lastItem.backgroundLoadState,
        )
    }

    @Test
    fun failedSilentReload_afterCacheExpirationOfUpdatedList_doesNotContinueOldPages() = runFlowTest {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = LazyFlowSubject.create(
            cacheTimeoutMillis = 1000,
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        // an item is removed during a reload that fails: the list is kept without
        // pagination, and its load is finished
        failFirstPage = true
        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..3).filter { it.id != 2 }))
        advanceTimeBy(51)
        // the list of the finished load is updated from outside, then it expires:
        subject.updateWith(successContainer(items(0..3)))
        runCurrent()
        collector.cancel()
        advanceTimeBy(1001)
        assertEquals(Container.Pending, subject.currentValue())

        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        val newCollector = subject.listenReloadable().startCollecting()
        advanceTimeBy(50)
        subject.updateWith(successContainer(items(0..3)))
        advanceTimeBy(51)
        loader.onItemRendered(3)
        runCurrent()

        // the pages have been dropped along with the expired value
        assertEquals(listOf(0, 1, 0, 0), fetchedKeys)
        assertEquals(items(0..3), newCollector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedRightAfterNewLoad_doesNotContinueOldPages() = runFlowTest {
        val loader = createPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        // the reload replaces the new load before the latter is started
        failFirstPage = true
        subject.newAsyncLoad(config = LoadConfig.SilentLoadingAndError, valueLoader = loader)
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        loader.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_whenItemIsUpdatedDuringReload_isNotRevertedByPageLoadedBeforeRestartedOne() = runFlowTest {
        var firstPageDelay = 0L
        // the second page shows its items in 50ms, and then it goes on loading
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (key == 0) delay(firstPageDelay)
            if (key == 0 && failFirstPage) throw refreshException
            if (key == 1) delay(50)
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key == 1) delay(1000)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        collector.lastItem.onItemRendered(1)
        advanceTimeBy(51)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
        failFirstPage = true
        firstPageDelay = 100
        collector.lastItem.reload(LoadConfig.SilentLoadingAndError)
        advanceTimeBy(50)
        subject.updateIfSuccess { list -> list.map { if (it.id == 2) it.copy(title = "updated") else it } }
        advanceTimeBy(51)

        // the third page is loaded while the second one, which has been interrupted
        // by the reload, is being loaded again and has not shown anything yet
        collector.lastItem.onItemRendered(3)
        runCurrent()

        val expectedItems = items(0..5).map { if (it.id == 2) it.copy(title = "updated") else it }
        assertEquals(expectedItems, collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedRightAfterNewLoad_whenInputsHaveChangedBefore_doesNotContinueOldPages() = runFlowTest {
        val loader = createPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        loadTwoPages(collector)

        // the reload replaces the new load before the latter is started
        failFirstPage = true
        subject.newAsyncLoad(config = LoadConfig.SilentLoadingAndError, valueLoader = loader)
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        loader.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedAfterNewLoadAndListUpdate_doesNotContinueOldPages() = runFlowTest {
        val loader = createPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        // neither the new load nor the update is started before the reload
        failFirstPage = true
        subject.newAsyncLoad(config = LoadConfig.SilentLoadingAndError, valueLoader = loader)
        subject.updateIfSuccess { it }
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        loader.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0), fetchedKeys)
        assertEquals(items(0..3), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_requestedTwiceInRow_loadsNextPage() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        failFirstPage = true
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        subject.reloadAsync(LoadConfig.SilentLoadingAndError)
        runCurrent()
        failFirstPage = false
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun failedSilentReload_afterReloadMarkedByChangedInputs_loadsNextPage() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        loadTwoPages(collector)

        // the mark is not carried over to the next reload
        failSilentReload(collector)
        collector.lastItem.onItemRendered(3)
        runCurrent()

        assertEquals(listOf(0, 1, 0, 1, 0, 2), fetchedKeys)
        assertEquals(items(0..5), collector.lastItem.getOrNull())
    }

    @Test
    fun reloadMarkedByChangedInputs_doesNotExposeMarkToCollectors() = runFlowTest {
        val subject = createSubject()
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.reloadAsync(LoadConfig.SilentLoadingAndError, LoadInputsChangedMetadata)
        loadTwoPages(collector)
        failSilentReload(collector)

        collector.collectedItems.forEach { container ->
            assertEquals(null, container.metadata.get<LoadInputsChangedMetadata>())
            assertEquals(null, container.metadata.get<LoadInputsVersionMetadata>())
        }
    }

    @Test
    fun listAssignedWithMetadataWhilePaginating_losesMetadataWhenNextPageIsLoaded() = runFlowTest {
        val loader = createPageLoader()
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)

        subject.updateWith(successContainer(items(0..3), SourceTypeMetadata(RemoteSourceType)))
        runCurrent()
        assertEquals(RemoteSourceType, collector.lastItem.metadata.sourceType)
        loader.onItemRendered(3)
        runCurrent()

        // the list is emitted by pages again: it has the metadata of the pages only
        assertEquals(items(0..5), collector.lastItem.getOrNull())
        assertEquals(UnknownSourceType, collector.lastItem.metadata.sourceType)
    }

    // a loader whose page shows its items first, and then goes on loading (e.g. details)
    private fun createTwoStepPageLoader(
        isOffline: () -> Boolean,
        twoStepKey: Int,
    ): PageLoader<Int, Item> {
        return pageLoader(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            if (isOffline()) throw refreshException
            emitPage(page(key))
            emitNextKey(key + 1)
            if (key == twoStepKey) {
                delay(1000)
                emitPage(page(key))
            }
        }
    }

    // objects of the paging implementation which are reachable from callbacks of the container
    private fun pagingObjectsReachableFrom(container: Container<*>): Set<Any> {
        val pagingPackage = "com.elveum.container.subject.paging.internal"
        val callback = container.metadata.get<OnItemRenderedCallbackMetadata>()!!.onItemRendered
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Any>()
        queue += (callback as kotlin.jvm.internal.CallableReference).boundReceiver
        while (queue.isNotEmpty()) {
            val obj = queue.removeFirst()
            if (!visited.add(obj)) continue
            obj.javaClass.declaredFields
                .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                .mapNotNull { field -> field.isAccessible = true; field.get(obj) }
                .filter { it.javaClass.name.startsWith(pagingPackage) }
                .forEach { queue += it }
        }
        return visited
    }

    private fun FlowTestScope.loadTwoPagesWithSlowFirstPage(): Pair<
        LazyFlowSubject<List<Item>>,
        TestFlowCollector<Container<List<Item>>>,
    > {
        var firstPageDelay = 0L
        val loader = createPageLoader { key ->
            if (key == 0) delay(firstPageDelay)
        }
        val subject = createSubject(loader)
        val collector = subject.listenReloadable().startCollecting()
        loadTwoPages(collector)
        firstPageDelay = 100
        return subject to collector
    }

    private fun FlowTestScope.loadTwoPages(
        collector: TestFlowCollector<Container<List<Item>>>,
        expectedItems: List<Item> = items(0..3),
    ) {
        runCurrent()
        collector.lastItem.onItemRendered(1)
        runCurrent()
        assertEquals(expectedItems, collector.lastItem.getOrNull())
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

    private fun createPageLoader(
        totalPages: Int = 5,
        beforeFetch: suspend (Int) -> Unit = {},
    ): PageLoader<Int, Item> {
        return pageLoader(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedKeys += key
            beforeFetch(key)
            if (key == 0 && failFirstPage) throw refreshException
            emitPage(page(key))
            if (key + 1 < totalPages) emitNextKey(key + 1)
        }
    }

    // a loader whose pages depend on an input that is not a flow dependency
    private fun FlowTestScope.createFilteredSubject(): Pair<LazyFlowSubject<List<Item>>, PageLoader<Int, Item>> {
        val loader = pageLoader<Int, Item>(
            initialKey = 0,
            itemId = Item::id,
            fetchDistance = 1,
        ) { key ->
            fetchedFilteredKeys += "$filter$key"
            if (filter == "b" && key == 0) throw refreshException
            emitPage(filteredItems(filter, key * 2..key * 2 + 1))
            emitNextKey(key + 1)
        }
        return createSubject(loader) to loader
    }

    private fun filteredItems(filter: String, ids: IntRange): List<Item> {
        return ids.map { Item(it, title = "$filter-$it") }
    }

    // 2 items per page: page 0 -> items 0 and 1, page 1 -> items 2 and 3, etc.
    private fun page(key: Int): List<Item> = items(key * 2..key * 2 + 1)

    private fun items(ids: IntRange): List<Item> = ids.map { Item(it) }

    private data class Item(
        val id: Int,
        val title: String = "title$id",
    )

    private data class Tag(val value: String) : ContainerMetadata, ContainerMetadata.OneShot

}
