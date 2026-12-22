package com.elveum.container.subject.paging.internal

import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.LoadConfig
import com.elveum.container.StatefulEmitter
import com.elveum.container.subject.paging.PageEmitter
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PageEmitterImpl<Key, T>(
    private val context: PageContext<Key, T>,
    private val originEmitter: StatefulEmitter<List<T>>,
) : PageEmitter<Key, T> {

    private val mutex = Mutex()
    private val emittedKeys = mutableSetOf<Key>()

    @Volatile
    var isPageEmitted = false
        private set

    override val metadata: ContainerMetadata get() = originEmitter.metadata
    override val loadConfig: LoadConfig get() = originEmitter.loadConfig

    override suspend fun emitPage(list: List<T>, metadata: ContainerMetadata) {
        isPageEmitted = true
        context.onPageDataLoaded(list, metadata)
    }

    override suspend fun emitNextKey(key: Key) {
        // a page that points to itself would be loaded again and again: the list ends here
        if (key == context.pageKey) return
        val shouldEmit = mutex.withLock {
            if (!emittedKeys.contains(key)) {
                emittedKeys.add(key)
                true
            } else {
                false
            }
        }
        if (shouldEmit) {
            context.scheduleNextKey(key)
        }
    }

    override suspend fun <R> dependsOnFlow(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<R>
    ): R {
        return originEmitter.dependsOnFlow(key = key, keys = keys, flow = flow)
    }

    override suspend fun <R> dependsOnContainerFlow(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<Container<R>>
    ): R {
        return originEmitter.dependsOnContainerFlow(key = key, keys = keys, flow = flow)
    }

}
