package com.elveum.container.subject.paging.internal

import com.elveum.container.Container
import com.elveum.container.LoadTrigger
import com.elveum.container.Emitter
import com.elveum.container.StatefulEmitter
import com.elveum.container.inputsVersion
import com.elveum.container.internal.Lock
import com.elveum.container.internal.withLock
import com.elveum.container.isSuccess
import com.elveum.container.subject.paging.PageLoader
import com.elveum.container.subject.paging.PageState
import com.elveum.container.subject.transformation.LoaderDecorator
import kotlin.concurrent.Volatile
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.supervisorScope

internal class PageLoaderImpl<Key, T>(
    private val config: PageLoaderConfig<Key, T>,
) : PageLoader<Key, T> {

    override val nextPageState = MutableStateFlow<PageState>(PageState.Idle)

    @Volatile
    private var loadSession: PageLoadSession<Key, T>? = null

    // The latest session that has emitted a list. It outlives its own load: if the
    // first page of a reload fails silently, the list is kept on screen, and the
    // session of the reload goes on with the pages of this one.
    private val lock = Lock()
    private var listSession: PageLoadSession<Key, T>? = null

    override suspend fun StatefulEmitter<List<T>>.statefulInvoke(
        decorator: LoaderDecorator,
    ) = supervisorScope {
        val loadSession = PageLoadSession(
            coroutineScope = this,
            originEmitter = this@statefulInvoke,
            config = config,
            loaderDecorator = decorator,
            onNextPageStateChanged = { nextPageState.value = it },
            previousSession = takeListSession(emitter = this@statefulInvoke),
            onListEmitted = ::onListEmitted,
        ).also { this@PageLoaderImpl.loadSession = it }

        try {
            loadSession.startLoading(pageIndex = 0, pageKey = config.initialKey)
            loadSession.await()
            // a decorator has replaced the list by its own value
            if (loadSession.isTerminated) discardListSession()
            emitCompletedState()
        } catch (e: Exception) {
            ensureActive()
            // the list is replaced by the error, unless the load config keeps it
            if (!loadConfig.isSilentErrorsEnabled) discardListSession()
            emitFailureState(e)
        } finally {
            this@PageLoaderImpl.loadSession = null
        }
    }

    override suspend fun Emitter<List<T>>.invoke() = Unit

    override fun intercept(container: Container<List<T>>): Container<List<T>> {
        val loadSession = this.loadSession
        lock.withLock {
            if (!container.isSuccess()) {
                // the value is not a list managed by a paging session anymore
                listSession = null
            } else if (listSession !== loadSession) {
                // the session that has emitted the list is not running anymore,
                // so it does not get the update
                listSession?.onListUpdatedByOtherSession()
            }
        }
        return loadSession?.intercept(container) ?: container
    }

    override fun onItemRendered(index: Int) {
        loadSession?.onItemRendered(index)
    }

    private fun takeListSession(
        emitter: StatefulEmitter<List<T>>,
    ): PageLoadSession<Key, T>? = lock.withLock {
        val listSession = this.listSession ?: return@withLock null
        // Only a reload by the same inputs loads the same list again. Pages loaded
        // by other inputs can't continue the list.
        val isRefresh = emitter.loadTrigger == LoadTrigger.Reload &&
                emitter.metadata.inputsVersion == listSession.originEmitter.metadata.inputsVersion
        if (!isRefresh) this.listSession = null
        listSession.takeIf { isRefresh }
    }

    private fun onListEmitted(session: PageLoadSession<Key, T>) = lock.withLock {
        listSession = session
    }

    private fun discardListSession() = lock.withLock {
        listSession = null
    }

}
