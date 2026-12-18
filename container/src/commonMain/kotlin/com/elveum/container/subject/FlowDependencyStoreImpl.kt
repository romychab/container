@file:OptIn(FlowPreview::class)

package com.elveum.container.subject

import com.elveum.container.Container
import com.elveum.container.Container.Completed
import com.elveum.container.EmptyMetadata
import com.elveum.container.FlowComposer
import com.elveum.container.ReloadFunction
import com.elveum.container.factory.DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS
import com.elveum.container.internal.Lock
import com.elveum.container.internal.withLock
import com.elveum.container.pendingContainer
import com.elveum.container.subject.lazy.FlowDependencyStore
import com.elveum.container.subject.lazy.FlowDependencyStore.RecomposeFunction
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class FlowDependencyStoreImpl(
    private val reloadDependenciesPeriodMillis: Long = DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS,
    private val lock: Lock = Lock(),
) : FlowDependencyStore {

    private var scope: CoroutineScope? = null
    private var recomposeFunction: RecomposeFunction = RecomposeFunction {}

    private var debounceReloadJob: Job? = null
    private val debounceFlow = MutableSharedFlow<DependencyChange>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // the latest detected change of dependencies and the latest change a reload
    // has been requested for
    private var lastChangeId = 0L
    private var lastReloadedChangeId = 0L

    private val flowDependencyRecords = mutableMapOf<Any, FlowDependencyRecord<*>>()
    private val activeKeys = mutableSetOf<Any>()

    override fun initialize(
        scope: CoroutineScope,
        recomposeFunction: RecomposeFunction,
    ) = lock.withLock {
        this.scope = scope
        this.recomposeFunction = recomposeFunction
        debounceReloadJob = debounceFlow
            .debounce(timeoutMillis = reloadDependenciesPeriodMillis)
            .onEach { change ->
                recomposeFunction.execute(change.config)
                lock.withLock { lastReloadedChangeId = change.id }
            }
            .launchIn(scope)
    }

    override fun begin(reloadDependencies: Boolean) = lock.withLock {
        activeKeys.clear()
        if (reloadDependencies) {
            val reloadFunctions = flowDependencyRecords.values
                .map { it.lastReloadFunction }
                .distinct()
            reloadFunctions.forEach {
                it.invoke(null, EmptyMetadata)
            }
        }
    }

    override suspend fun <R> dependsOn(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<Container<R>>,
    ): R {
        val combinedKey = listOf(key) + keys.toList()
        val awaitFunction: suspend () -> R = lock.withLock {
            activeKeys.add(combinedKey)
            val existingRecord = flowDependencyRecords[combinedKey] as? FlowDependencyRecord<R>
            if (existingRecord == null) {
                val firstResultDeferred = CompletableDeferred<R>()
                val newRecord = FlowDependencyRecord<R>()
                flowDependencyRecords[combinedKey] = newRecord
                newRecord.job = scope?.launch {
                    newRecord.startFlow(combinedKey, flow, firstResultDeferred)
                }
                firstResultDeferred::await
            } else {
                existingRecord::await
            }
        }
        return awaitFunction()
    }

    override fun end() = lock.withLock {
        val oldKeys = flowDependencyRecords
            .keys
            .filter { !activeKeys.contains(it) }
        oldKeys.forEach {
            val oldRecord = flowDependencyRecords.remove(it)
            oldRecord?.job?.cancel()
        }
        activeKeys.clear()
    }

    override fun shutdown() = lock.withLock {
        debounceReloadJob?.cancel()
        debounceReloadJob = null
        lastReloadedChangeId = lastChangeId
        flowDependencyRecords.values
            .toList()
            .forEach {
                it.job?.cancel()
            }
        flowDependencyRecords.clear()
        activeKeys.clear()
    }

    private suspend fun <R> FlowDependencyRecord<R>.startFlow(
        key: Any,
        flow: () -> Flow<Container<R>>,
        firstResultDeferred: CompletableDeferred<R>,
    ) {
        try {
            flow()
                .filterIsInstance<Completed<R>>()
                .onEach {
                    lastReloadFunction = it.reloadFunction
                }
                .map(Completed<R>::raw)
                .distinctUntilChanged()
                .collect { container ->
                    if (!firstResultDeferred.isCompleted) {
                        containerFlow.update { container }
                        when (container) {
                            is Container.Success<R> -> firstResultDeferred.complete(container.value)
                            is Container.Error -> firstResultDeferred.completeExceptionally(container.exception)
                        }
                    } else {
                        // the change is registered before loads can read the new value
                        val changeId = lock.withLock { ++lastChangeId }
                        containerFlow.update { container }
                        debounceFlow.tryEmit(DependencyChange(changeId, key.getConfig()))
                    }
                }
        } finally {
            lock.withLock {
                flowDependencyRecords.remove(key)
                activeKeys.remove(key)
            }
        }
    }

    override fun hasChangedDependencies(): Boolean = lock.withLock {
        lastChangeId != lastReloadedChangeId
    }

    private fun Any.getConfig(): FlowComposer.Config {
        return (this as? List<Any>)
            ?.firstOrNull { it is FlowComposer.Config } as? FlowComposer.Config
            ?: FlowComposer.Config(
                loadConfig = null,
                reloadDependencies = false,
            )
    }

    private class DependencyChange(
        val id: Long,
        val config: FlowComposer.Config,
    )

    private class FlowDependencyRecord<R> {
        val containerFlow = MutableStateFlow<Container<R>>(pendingContainer())
        @Volatile var lastReloadFunction: ReloadFunction = { _, _ -> }
        var job: Job? = null

        suspend fun await(): R {
            val container = containerFlow
                .filterIsInstance<Completed<R>>()
                .first()
            return when (container) {
                is Container.Error -> throw container.exception
                is Container.Success<R> -> container.value
            }
        }
    }

}
