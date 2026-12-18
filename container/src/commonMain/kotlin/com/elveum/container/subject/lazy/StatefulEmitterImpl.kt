package com.elveum.container.subject.lazy

import com.elveum.container.BackgroundLoadMetadata
import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.Emitter
import com.elveum.container.LoadConfig
import com.elveum.container.errorContainer
import com.elveum.container.subject.FlowSubject
import com.elveum.container.StatefulEmitter
import com.elveum.container.isError
import com.elveum.container.subject.lazy.LoadTask.ExecuteParams
import com.elveum.container.update
import kotlin.concurrent.atomics.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.FlowCollector

internal class StatefulEmitterImpl<T>(
    private val emitter: FlowEmitter<T>,
    private val executeParams: ExecuteParams<T>,
    override val loadConfig: LoadConfig,
    private val flowCollector: FlowCollector<Container<T>>,
    private val flowSubject: FlowSubject<T>?,
) : StatefulEmitter<T>, Emitter<T> by emitter {

    private val isCompleted = AtomicBoolean(false)

    override val hasEmittedValues: Boolean get() = emitter.hasEmittedValues

    override suspend fun emitPendingState() = with(flowCollector) {
        val isSilentLoadingEnabled = loadConfig.isSilentLoadingEnabled
        val replaceErrorsOnReload = loadConfig.replaceErrorsOnReload
        val currentContainer = executeParams.currentContainer()
        if (!isSilentLoadingEnabled || currentContainer.isError() && replaceErrorsOnReload) {
            emit(Container.Pending)
        } else {
            currentContainer
                .update { backgroundLoadState = BackgroundLoadState.Loading }
                .let { emit(it) }
        }
    }

    override suspend fun emitCompletedState() {
        if (isCompleted.compareAndSet(false, true)) {
            flowSubject?.onComplete()
            emitter.emitLastItem()
        }
    }

    override suspend fun emitFailureState(exception: Exception) {
        if (isCompleted.compareAndSet(false, true)) {
            flowSubject?.onError(exception)
            if (exception is CancellationException) throw exception
            handleSilentErrorConfig(executeParams, exception)
        }
    }

    override suspend fun emitSilentFailureState(exception: Exception): Container.Success<T>? {
        if (!loadConfig.isSilentErrorsEnabled || exception is CancellationException) return null
        if (isCompleted.load()) return null
        // the value loaded by previous dependency values is not the result of this load
        if (executeParams.flowDependencyStore.hasChangedDependencies()) return null
        val currentContainer = executeParams.currentContainer() as? Container.Success<T> ?: return null
        flowSubject?.onError(exception)
        val errorBackgroundMetadata = BackgroundLoadMetadata(BackgroundLoadState.Error(exception))
        val keptContainer = currentContainer + errorBackgroundMetadata + metadata
        flowCollector.emit(keptContainer)
        // the failure stays visible if the load is completed without new values
        emitter.forgetLastItem()
        return keptContainer
    }

    override suspend fun terminateWith(
        container: Container<T>,
        metadata: ContainerMetadata
    ) {
        if (isCompleted.compareAndSet(false, true)) {
            val finalContainer = container.update {
                this.metadata = this@StatefulEmitterImpl.metadata + metadata
            }
            if (finalContainer.isError()) {
                flowSubject?.onError(finalContainer.exception)
            } else {
                flowSubject?.onComplete()
            }
            flowCollector.emit(finalContainer)
        }
    }

    private suspend fun handleSilentErrorConfig(
        executeParams: ExecuteParams<T>,
        exception: Exception,
    ) = with(flowCollector) {
        if (loadConfig.isSilentErrorsEnabled) {
            val currentContainer = executeParams.currentContainer()
            if (currentContainer is Container.Success) {
                val errorBackgroundMetadata = BackgroundLoadMetadata(BackgroundLoadState.Error(exception))
                emit(currentContainer + errorBackgroundMetadata + metadata)
            } else {
                emit(errorContainer(exception, metadata))
            }
        } else {
            emit(errorContainer(exception, metadata))
        }
    }

}
