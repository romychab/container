@file:OptIn(ExperimentalCoroutinesApi::class)

package com.elveum.container.subject.paging.internal

import com.elveum.container.StatefulEmitter
import com.elveum.container.internal.Lock
import com.elveum.container.internal.withLock
import com.elveum.container.subject.transformation.internal.executeOn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

internal class ScopedPageLoader<Key, T>(
    val coroutineScope: CoroutineScope,
    private val originEmitter: StatefulEmitter<List<T>>,
    private val config: PageLoaderConfig<Key, T>,
    private val resumePreviousSession: suspend (PageContext<Key, T>, Exception) -> Boolean = { _, _ -> false },
) {

    private val lastRenderedIndexFlow = MutableStateFlow(0)
    private val sessionCompleteDeferred = CompletableDeferred<Unit>()

    private val lock = Lock()
    private val loadJobs = mutableMapOf<PageContext<Key, T>, Job>()

    // whether a decorator has finished the session with its own value
    @Volatile
    var isTerminated = false
        private set

    val lastRenderedIndex: Int get() = lastRenderedIndexFlow.value

    fun loadPage(context: PageContext<Key, T>) {
        // the job is registered before it starts, so it can't be missed by cancelOtherLoads()
        val job = lock.withLock {
            coroutineScope
                .launch(start = CoroutineStart.LAZY) { executeLoad(context) }
                .also { loadJobs[context] = it }
        }
        job.invokeOnCompletion {
            lock.withLock { loadJobs.remove(context) }
        }
        job.start()
    }

    fun complete() {
        sessionCompleteDeferred.complete(Unit)
    }

    /**
     * Stop all page loads except the load of the [activeContext], including
     * the loads they start while being stopped.
     */
    suspend fun cancelOtherLoads(activeContext: PageContext<Key, T>) {
        while (true) {
            val otherJobs = lock.withLock {
                loadJobs.filterKeys { it !== activeContext }.values.toList()
            }
            if (otherJobs.isEmpty()) return
            otherJobs.forEach { it.cancelAndJoin() }
        }
    }

    private suspend fun executeLoad(context: PageContext<Key, T>) {
        if (!context.isRetry) awaitFetchDistanceSatisfied(context)
        val emitter = PageEmitterImpl(
            context = context,
            originEmitter = originEmitter,
        )
        context.loaderDecorator.executeOn(
            emitter = originEmitter,
            onStart = { context.onLoadStarted(context.isRetry) },
            onComplete = {
                if (!emitter.isPageEmitted) {
                    sessionCompleteDeferred.completeExceptionally(
                        IllegalStateException("emitPage() must be called at least once.")
                    )
                } else {
                    completeLoad(context)
                }
            },
            onError = { e -> handleLoadError(context, emitter.isPageEmitted, e) },
            onTerminated = {
                isTerminated = true
                sessionCompleteDeferred.complete(Unit)
            },
        ) {
            config.block(emitter, context.pageKey)
        }
    }

    fun onItemRendered(index: Int) {
        lastRenderedIndexFlow.update { oldIndex ->
            if (index > oldIndex) {
                index
            } else {
                oldIndex
            }
        }
    }

    private suspend fun handleLoadError(
        context: PageContext<Key, T>,
        isPageEmitted: Boolean,
        e: Exception,
    ) {
        currentCoroutineContext().ensureActive()
        val isSilentErrors = originEmitter.loadConfig.isSilentErrorsEnabled
        if (isSilentErrors && (isPageEmitted || context.keepsShownItems)) {
            // page data already exists, errors can be suppressed by silent flag
            completeLoad(context)
        } else if (context.pageIndex == 0 && resumePreviousSession(context, e)) {
            // the first page can't be reloaded, but the pages loaded before are kept:
            // the session goes on with them instead of failing
        } else {
            if (context.pageIndex == 0) {
                sessionCompleteDeferred.completeExceptionally(e)
            }
            context.onLoadFailed(e)
        }
    }

    private suspend fun completeLoad(context: PageContext<Key, T>) {
        context.onLoadCompleted()
        if (context.isAllPagesCompleted()) {
            sessionCompleteDeferred.complete(Unit)
        }
    }

    private suspend fun awaitFetchDistanceSatisfied(context: PageContext<Key, T>) {
        if (context.pageIndex == 0) return // immediate load of the initial page

        val pagesFlow = combine(
            context.observeListSnapshots(),
            context.observePageSnapshot(context.pageIndex - 1),
        ) { allItems, prevPageItems -> allItems to prevPageItems }

        val indexOfLastItemOfPageFlow = pagesFlow
            .mapLatest { (allItems, prevPageItems) ->
                val prevPageIds = prevPageItems.map { config.itemId(it) }.toSet()
                allItems
                    .indexOfLast { prevPageIds.contains(config.itemId(it)) }
                    .takeIf { it != -1 }
                    ?: allItems.lastIndex // fallback to the last index of the whole list
                                          // if index of the last item of page hasn't been found
            }
            .distinctUntilChanged()

        val finalFlow = combine(
            indexOfLastItemOfPageFlow,
            lastRenderedIndexFlow
        ) { indexOfLastItemOfPage, lastRenderedIndex -> indexOfLastItemOfPage to lastRenderedIndex }

        finalFlow.first { (indexOfLastItemOfPage, lastRenderedIndex) ->
            val result = lastRenderedIndex > indexOfLastItemOfPage - config.finalFetchDistance
            result
        }
    }

    suspend fun await() {
        sessionCompleteDeferred.await()
    }

}
