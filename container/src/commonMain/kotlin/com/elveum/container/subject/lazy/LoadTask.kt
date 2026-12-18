package com.elveum.container.subject.lazy

import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.LoadConfig
import com.elveum.container.LoadConfigOneShotMetadata
import com.elveum.container.LoadTrigger
import com.elveum.container.get
import com.elveum.container.pendingContainer
import com.elveum.container.isReloadDependencies
import com.elveum.container.loadTrigger
import com.elveum.container.subject.FlowSubject
import com.elveum.container.subject.StatefulValueLoader
import com.elveum.container.subject.ValueLoader
import com.elveum.container.subject.transformation.LoaderDecorator
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOf

internal interface LoadTask<T> {
    val metadata: ContainerMetadata
    val initialContainer: Container<T>?
    val lastRealLoader: ValueLoader<T>?
    val lastRealMetadata: ContainerMetadata
    val lastLoadConfig: LoadConfig
    fun execute(executeParams: ExecuteParams<T>): Flow<Container<T>>
    fun cancel(reason: String)
    fun restoreLoadTask(metadata: ContainerMetadata): LoadTask<T>
    fun intercept(container: Container<T>): Container<T> = container

    class ExecuteParams<T>(
        val flowDependencyStore: FlowDependencyStore,
        val loaderDecorator: LoaderDecorator = LoaderDecorator,
        val currentContainer: () -> Container<T> = { pendingContainer() },
        val onEmit: (Container<T>) -> Unit = {},
    )

    open class FlowEmitterCreator<T>(
        protected val flowSubject: FlowSubject<T>?,
        protected val metadata: ContainerMetadata,
    ) {
        open fun create(
            flowCollector: FlowCollector<Container<T>>,
            executeParams: ExecuteParams<T>,
        ): FlowEmitter<T> {
            return FlowEmitter(
                metadata = metadata,
                flowCollector = flowCollector,
                executeParams = executeParams,
                flowSubject = flowSubject,
            )
        }
    }

    class Instant<T>(
        override val initialContainer: Container<T>,
        override val lastRealLoader: ValueLoader<T>? = null,
        override val lastRealMetadata: ContainerMetadata = EmptyMetadata,
        override val lastLoadConfig: LoadConfig = LoadConfig.Normal,
    ) : LoadTask<T> {
        override val metadata: ContainerMetadata = initialContainer.metadata
        override fun execute(executeParams: ExecuteParams<T>) = flowOf(initialContainer)
        override fun cancel(reason: String) = Unit
        override fun restoreLoadTask(metadata: ContainerMetadata): LoadTask<T> {
            return if (lastRealLoader == null) {
                this
            } else {
                Load(lastRealLoader, lastFilteredRealMetadata + metadata, config = lastLoadConfig)
            }
        }
    }

    class Load<T> private constructor(
        override val metadata: ContainerMetadata,
        private val loader: ValueLoader<T>,
        private val config: LoadConfig = LoadConfig.Normal,
        private val flowSubject: FlowSubject<T>? = null,
        private val flowEmitterCreator: FlowEmitterCreator<T> = FlowEmitterCreator(flowSubject, metadata),
    ) : LoadTask<T> {

        override val lastLoadConfig: LoadConfig = config

        private val overriddenLoadConfig = metadata.get<LoadConfigOneShotMetadata>()
            ?.loadConfig ?: config

        override val initialContainer: Container<T>? =
            if (overriddenLoadConfig.isSilentLoadingEnabled) null else Container.Pending

        override val lastRealLoader: ValueLoader<T> = loader
        override val lastRealMetadata: ContainerMetadata = metadata

        @Volatile
        private var isStarted = false

        val isPendingNewLoad: Boolean
            get() = !isStarted && metadata.loadTrigger == LoadTrigger.NewLoad

        constructor(
            loader: ValueLoader<T>,
            metadata: ContainerMetadata,
            config: LoadConfig = LoadConfig.Normal,
            flowSubject: FlowSubject<T>? = null,
        ) : this(metadata, loader, config, flowSubject)

        constructor(
            loader: ValueLoader<T>,
            metadata: ContainerMetadata,
            config: LoadConfig = LoadConfig.Normal,
            flowSubject: FlowSubject<T>? = null,
            flowEmitterCreator: FlowEmitterCreator<T>,
        ) : this(metadata, loader, config, flowSubject, flowEmitterCreator)

        override fun execute(
            executeParams: ExecuteParams<T>,
        ) = channelFlow {
            val channelFlowCollector = ChannelFlowCollector<Container<T>>(this, executeParams.onEmit)
            val emitter = flowEmitterCreator.create(channelFlowCollector, executeParams)
            val statefulEmitter = StatefulEmitterImpl(
                emitter = emitter,
                executeParams = executeParams,
                loadConfig = overriddenLoadConfig,
                flowCollector = channelFlowCollector,
                flowSubject = flowSubject,
            )
            val statefulLoader = StatefulValueLoader.wrap(loader)
            try {
                executeParams.flowDependencyStore.begin(metadata.isReloadDependencies)
                isStarted = true
                with(statefulLoader) { statefulEmitter.statefulInvoke(executeParams.loaderDecorator) }
            } finally {
                executeParams.flowDependencyStore.end()
            }
        }.conflate()

        override fun cancel(reason: String) {
            flowSubject?.onError(CancellationException(reason))
        }

        override fun restoreLoadTask(metadata: ContainerMetadata): LoadTask<T> {
            return LoadTask.Load(
                metadata = this.lastFilteredRealMetadata + metadata,
                loader = loader,
                config = config,
            )
        }

        override fun intercept(container: Container<T>): Container<T> {
            return if (loader is StatefulValueLoader<T>) {
                loader.intercept(container)
            } else {
                container
            }
        }
    }

}


/**
 * The [LoadTask.lastRealMetadata] without any one-shot metadata values (see
 * [ContainerMetadata.OneShot]). Used to build the metadata for a subsequent load so that
 * one-shot values are not carried over to it.
 */
internal val <T> LoadTask<T>.lastFilteredRealMetadata: ContainerMetadata
    get() = lastRealMetadata.filter { it !is ContainerMetadata.OneShot || !it.isOneShot }

/**
 * Whether the task is a new load (not a reload of the previous one) which has
 * not been started yet.
 */
internal val LoadTask<*>.isPendingNewLoad: Boolean
    get() = this is LoadTask.Load<*> && isPendingNewLoad
