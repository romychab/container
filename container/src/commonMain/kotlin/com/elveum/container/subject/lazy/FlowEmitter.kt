package com.elveum.container.subject.lazy

import com.elveum.container.BackgroundLoadState
import com.elveum.container.BackgroundLoadMetadata
import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.Emitter
import com.elveum.container.backgroundLoadState
import com.elveum.container.subject.FlowSubject
import com.elveum.container.successContainer
import com.elveum.container.update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.map

internal class FlowEmitter<T>(
    override val metadata: ContainerMetadata,
    private val flowCollector: FlowCollector<Container<T>>,
    private val executeParams: LoadTask.ExecuteParams<T>,
    private val flowSubject: FlowSubject<T>? = null,
) : Emitter<T> {

    // the last value as it has to be emitted again when the load is completed
    private var lastEmittedValue: Container<T>? = null

    // the last value as it has been emitted
    private var lastSentContainer: Container<T>? = null
    private var _hasEmittedValues = false
    val hasEmittedValues get() = _hasEmittedValues

    private val flowDependencyStore = executeParams.flowDependencyStore

    override suspend fun emit(value: T, metadata: ContainerMetadata, isLastValue: Boolean) {
        _hasEmittedValues = true
        flowSubject?.onNext(value)
        val container = buildOutputContainer(value, metadata, isLoadingInBackground = !isLastValue)
        lastSentContainer = container
        flowCollector.emit(container)
        lastEmittedValue = if (isLastValue) {
            null
        } else {
            buildOutputContainer(value, metadata, isLoadingInBackground = false)
        }
    }

    override suspend fun <R> dependsOnFlow(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<R>,
    ): R {
        return dependsOnContainerFlow(key, *keys) {
            flow().map<R, Container<R>>(::successContainer)
        }
    }

    override suspend fun <R> dependsOnContainerFlow(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<Container<R>>,
    ): R {
        return flowDependencyStore.dependsOn(key, *keys, flow = flow)
    }

    private fun buildOutputContainer(
        value: T,
        metadata: ContainerMetadata,
        isLoadingInBackground: Boolean,
    ): Container<T> {
        val backgroundLoadState = if (isLoadingInBackground) {
            BackgroundLoadState.Loading
        } else {
            BackgroundLoadState.Idle
        }
        return successContainer(
            value = value,
            metadata = BackgroundLoadMetadata(backgroundLoadState) + metadata + this.metadata
        )

    }

    /**
     * Do not emit the last value again by [emitLastItem]: it has been replaced.
     */
    internal fun forgetLastItem() {
        lastEmittedValue = null
    }

    internal suspend fun emitLastItem() {
        val lastContainer = lastEmittedValue ?: return
        val currentContainer = executeParams.currentContainer()
        if (currentContainer is Container.Success && currentContainer !== lastSentContainer) {
            // The emitted value has been replaced from outside, and the loader has taken
            // the new value (see StatefulValueLoader.intercept). The new value is kept:
            // only its background loading is finished.
            if (currentContainer.backgroundLoadState == BackgroundLoadState.Loading) {
                flowCollector.emit(currentContainer.update { backgroundLoadState = BackgroundLoadState.Idle })
            }
        } else {
            flowCollector.emit(lastContainer)
        }
    }

}
