package com.elveum.container.subject.paging.internal

import com.elveum.container.Container
import com.elveum.container.StatefulEmitter
import com.elveum.container.isError
import com.elveum.container.subject.paging.PageState
import com.elveum.container.subject.transformation.LoaderDecorator
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class PageLoadSession<Key, T>(
    val coroutineScope: CoroutineScope,
    val originEmitter: StatefulEmitter<List<T>>,
    val config: PageLoaderConfig<Key, T>,
    val loaderDecorator: LoaderDecorator,
    val onNextPageStateChanged: (PageState) -> Unit,
    previousSession: PageLoadSession<Key, T>? = null,
    isOtherListShown: Boolean = false,
    private val onListEmitted: (PageLoadSession<Key, T>) -> Unit = {},
) {

    // The session whose list is shown until this session emits its own one. It is
    // released as soon as it is not needed, so sessions do not retain each other.
    @Volatile
    private var previousSession: PageLoadSession<Key, T>? = previousSession

    // The session that owns the pages of this session now: the session itself until
    // its pages are taken over. The reference is shared by all sessions which have
    // owned the same pages, so each of them reaches the current owner directly.
    @Volatile
    private var owner = Owner(this)

    // pages taken over from the previous session
    @Volatile
    private var restoredPages: Set<Pair<Int, Key>> = emptySet()

    private val tryAgainRef = ::retryLastPageLoad
    private val onItemRenderedRef = ::onItemRendered

    private val state = PageRecordsState(
        coroutineScope = coroutineScope,
        originEmitter = originEmitter,
        config = config,
        tryAgainRef = tryAgainRef,
        onItemRenderedRef = onItemRenderedRef,
        onNextPageStateChanged = onNextPageStateChanged,
        onListEmitted = {
            this.previousSession = null
            onListEmitted(this)
        },
        isOtherListShown = isOtherListShown,
    )

    private val scopedLoader = ScopedPageLoader(
        coroutineScope = coroutineScope,
        originEmitter = originEmitter,
        config = config,
        resumePreviousSession = ::resumePreviousSession,
    )

    val isTerminated: Boolean get() = scopedLoader.isTerminated

    suspend fun startLoading(
        pageIndex: Int,
        pageKey: Key,
        isRetry: Boolean = false,
        isRestart: Boolean = false,
    ) {
        val record = state.prepareRecord(pageIndex, pageKey)
        val context = PageContext(
            state = state,
            loaderDecorator = loaderDecorator,
            loadConfig = originEmitter.loadConfig,
            initialRecord = record,
            isRetry = isRetry,
            isRestart = isRestart,
            onScheduleNextKey = { nextIndex, nextKey ->
                // A page taken over from the previous session is already loaded or is
                // being loaded again: it is not started one more time by its key, which
                // is emitted again by a restarted page. A page removed since then (a failed
                // page is removed when a page before it is retried) is started as usual.
                val isRestoredPage = restoredPages.contains(nextIndex to nextKey) &&
                        state.containsRecord(nextIndex, nextKey)
                if (!isRestoredPage) {
                    startLoading(nextIndex, nextKey)
                }
            }
        )
        scopedLoader.loadPage(context)
    }

    suspend fun await() {
        scopedLoader.await()
    }

    fun intercept(container: Container<List<T>>): Container<List<T>> {
        return state.intercept(container)
    }

    fun onListUpdatedByOtherSession() {
        state.onListUpdatedByOtherSession()
    }

    fun onItemRendered(index: Int) {
        scopedLoader.onItemRendered(index)
        // a container emitted by this session may still be rendered after its pages
        // have been taken over by another session
        val ownerSession = owner.session
        if (ownerSession !== this) ownerSession.scopedLoader.onItemRendered(index)
    }

    // Go on with the pages of the previous session when the first page of this session
    // has failed silently: the list loaded by the previous session is kept on screen.
    // Returns false if there are no kept pages to go on with.
    private suspend fun resumePreviousSession(
        firstPageContext: PageContext<Key, T>,
        exception: Exception,
    ): Boolean {
        val previous = previousSession ?: return false
        val (keptContainer, listUpdatesBeforeFailure) = reportSilentFailure(exception) ?: return false
        // pages scheduled by the failed first page must not be loaded over the kept ones
        scopedLoader.cancelOtherLoads(activeContext = firstPageContext)
        val restoredRecords = state.restoreFrom(previous.state, keptContainer, listUpdatesBeforeFailure)
            ?: return false
        previousSession = null
        owner = previous.owner.also { it.session = this }
        restoredPages = restoredRecords.map { it.pageIndex to it.pageKey }.toSet()
        scopedLoader.onItemRendered(previous.scopedLoader.lastRenderedIndex)
        onListEmitted(this)
        restoredRecords
            .filter { !it.isCompleted && !it.safeContainer.isError() } // interrupted loads
            .forEach { startLoading(it.pageIndex, it.pageKey, isRestart = true) }
        if (state.isAllPagesLoaded()) scopedLoader.complete()
        return true
    }

    // Returns the list kept on screen along with the number of its updates made from
    // outside before the failure has been reported.
    private suspend fun reportSilentFailure(
        exception: Exception,
    ): Pair<Container.Success<List<T>>, Int>? {
        val listUpdates = state.requestedListUpdatesCount
        return originEmitter.emitSilentFailureState(exception)?.let { it to listUpdates }
    }

    private fun retryLastPageLoad() {
        val ownerSession = owner.session
        if (ownerSession !== this) return ownerSession.retryLastPageLoad()
        val record = state.firstErrorPageRecord() ?: return
        coroutineScope.launch {
            startLoading(pageIndex = record.pageIndex, pageKey = record.pageKey, isRetry = true)
        }
    }

    private class Owner<Key, T>(
        @Volatile var session: PageLoadSession<Key, T>,
    )

}
