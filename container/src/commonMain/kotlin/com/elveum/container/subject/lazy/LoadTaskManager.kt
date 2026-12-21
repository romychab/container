package com.elveum.container.subject.lazy

import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.LoadTrigger
import com.elveum.container.LoadTriggerMetadata
import com.elveum.container.internal.Lock
import com.elveum.container.internal.withLock
import com.elveum.container.subject.StatefulValueLoader
import com.elveum.container.subject.transformation.ContainerTransformation
import com.elveum.container.subject.transformation.EmptyContainerTransformation
import com.elveum.container.subject.transformation.LoaderDecorator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class LoadTaskManager<T>(
    private val transformation: ContainerTransformation<T> = EmptyContainerTransformation(),
    private val loaderDecorator: LoaderDecorator = LoaderDecorator,
    private val lock: Lock = Lock(),
) {

    private val inputFlow = MutableStateFlow<LoadTask<T>>(LoadTask.Instant(Container.Pending))
    private val outputFlow = MutableStateFlow<Container<T>>(Container.Pending)
    private var job: Job? = null

    // The last value sent by the running load task. It can be newer than outputFlow,
    // which receives values asynchronously and may drop them (conflate).
    private var lastEmission: Emission<T>? = null

    fun listen(): StateFlow<Container<T>> = outputFlow

    fun startProcessingLoads(
        scope: CoroutineScope,
        flowDependencyStore: FlowDependencyStore,
    ) = lock.withLock {
        if (job != null) return@withLock
        job = scope.launch {
            inputFlow
                .collectLatest { loadTask ->
                    val executeParams = LoadTask.ExecuteParams(
                        flowDependencyStore = flowDependencyStore,
                        loaderDecorator = loaderDecorator,
                        currentContainer = { currentContainer(loadTask) },
                        onEmit = { container -> onEmit(loadTask, container) },
                    )
                    loadTask.execute(executeParams)
                        .run(transformation)
                        .collectLatest { value ->
                            setOutputValueIfNotCancelled(loadTask, value)
                        }
                }
        }
    }

    fun cancelProcessingLoads() = lock.withLock {
        if (job == null) return@withLock
        job?.cancel()
        job = null
        lastEmission = null
        outputFlow.value = Container.Pending
        val lastLoader = inputFlow.value.lastRealLoader
        inputFlow.value.cancel("Load task cancelled since the last collector has been stopped.")
        inputFlow.update { oldLoadTask ->
            val updatedMetadata = oldLoadTask.lastFilteredRealMetadata + LoadTriggerMetadata(LoadTrigger.CacheExpired)
            oldLoadTask.restoreLoadTask(updatedMetadata)
        }
        // The loader has to know that the value it has loaded is dropped, even if
        // the value has been updated from outside since then. A loader that handles
        // only loaded values may fail here, which must not break the subject.
        if (lastLoader is StatefulValueLoader<T>) {
            runCatching { lastLoader.intercept(Container.Pending) }
        }
    }

    fun interceptByLoader(container: Container<T>): Boolean = lock.withLock {
        val transformedContainer = inputFlow.value.intercept(container)
        if (transformedContainer !== container) {
            lastEmission = null
            outputFlow.value = transformedContainer
            true
        } else {
            false
        }
    }

    fun submitNewLoadTask(loadTask: LoadTask<T>) = lock.withLock {
        lastEmission = null
        if (job != null) {
            loadTask.initialContainer?.let { outputFlow.value = it }
        }
        inputFlow.update { oldLoadTask ->
            oldLoadTask.cancel("Load task cancelled due to a new load submission")
            loadTask
        }
    }

    fun getLastLoadTask() = inputFlow.value

    private fun currentContainer(loadTask: LoadTask<T>): Container<T> = lock.withLock {
        lastEmission?.takeIf { it.loadTask === loadTask }?.container ?: outputFlow.value
    }

    private fun onEmit(loadTask: LoadTask<T>, container: Container<T>) = lock.withLock {
        if (inputFlow.value === loadTask) {
            lastEmission = Emission(loadTask, container)
        }
    }

    private suspend fun setOutputValueIfNotCancelled(
        loadTask: LoadTask<T>,
        value: Container<T>
    ) {
        val isActive = currentCoroutineContext().isActive
        lock.withLock {
            if (isActive && inputFlow.value === loadTask) {
                outputFlow.value = value.filterMetadata {
                    it !is ContainerMetadata.Hidden
                }
            }
        }
    }

    private class Emission<T>(
        val loadTask: LoadTask<T>,
        val container: Container<T>,
    )

}
