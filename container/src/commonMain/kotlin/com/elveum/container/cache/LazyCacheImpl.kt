@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.elveum.container.cache

import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.LoadConfig
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.factory.DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS
import com.elveum.container.internal.Lock
import com.elveum.container.internal.withLock
import com.elveum.container.stateMap
import com.elveum.container.subject.ContainerConfiguration
import com.elveum.container.subject.LazyFlowSubject
import com.elveum.container.subject.ValueLoader
import com.elveum.container.subject.transformation.ContainerTransformation
import com.elveum.container.subject.transformation.EmptyContainerTransformation
import com.elveum.container.subject.transformation.LoaderDecorator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

internal class LazyCacheImpl<Arg, T>(
    private val coroutineScopeFactory: CoroutineScopeFactory,
    private val cacheTimeoutMillis: Long,
    private val loaderDecorator: LoaderDecorator = LoaderDecorator,
    private val transformation: ContainerTransformation<T> = EmptyContainerTransformation(),
    private val reloadDependenciesPeriodMillis: Long = DEFAULT_RELOAD_DEPENDENCIES_PERIOD_MILLIS,
    private val loadConfig: LoadConfig = LoadConfig.Normal,
    private val metadata: ContainerMetadata = EmptyMetadata,
    private val factory: LazyFlowSubjectFactory<Arg, T>,
) : LazyCache<Arg, T> {

    private val lock = Lock()
    private val cacheSlotsFlow = MutableStateFlow<Map<Arg, CacheRecord<T>>>(emptyMap())
    private val cacheSlots get() = cacheSlotsFlow.value

    private val totalCount: Int get() = cacheSlots.values.sumOf { it.count }
    private var scope: CoroutineScope? = null

    private val whenActiveBlocks = mutableListOf<suspend ScopedLazyCache<Arg, T>.() -> Unit>()

    override fun listen(
        arg: Arg,
        configuration: ContainerConfiguration,
    ): StateFlow<Container<T>> {
        return ListenStateFlowImpl(arg, configuration)
    }

    override fun get(
        arg: Arg,
        configuration: ContainerConfiguration,
    ): Container<T> {
        return getSubject(arg)?.currentValue(configuration) ?: Container.Pending
    }

    override fun getActiveCollectorsCount(arg: Arg): Int {
        return getSubject(arg)?.activeCollectorsCount ?: 0
    }

    override fun spyOnArgs(): StateFlow<Set<Arg>> {
        return cacheSlotsFlow.stateMap { it.keys }
    }

    override fun reload(
        arg: Arg,
        config: LoadConfig?,
        metadata: ContainerMetadata,
    ): Flow<T> {
        return getSubject(arg)?.reload(config, metadata) ?: emptyFlow()
    }

    override fun updateWith(arg: Arg, container: Container<T>) {
        getSubject(arg)?.updateWith(container)
    }

    override fun reset() = lock.withLock {
        val iterator = cacheSlots.iterator()
        val argsToRemove = mutableSetOf<Arg>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.count == 0) {
                argsToRemove += entry.key
            }
        }
        if (argsToRemove.isNotEmpty()) {
            cacheSlotsFlow.update { oldMap -> oldMap - argsToRemove }
        }
        if (totalCount == 0) {
            scope?.cancel()
            scope = null
        }
    }

    override fun whenActive(
        block: suspend ScopedLazyCache<Arg, T>.() -> Unit,
    ): LazyCache<Arg, T> = lock.withLock {
        whenActiveBlocks.add(block)
        this
    }

    private fun registerRecord(arg: Arg): CacheRecord<T> = lock.withLock {
        val existingRecord = cacheSlots[arg]
        val record = if (existingRecord == null) {
            val subject = factory.run { LazyFlowSubjectCreationScopeImpl().create(arg) }
            CacheRecord(subject).also {
                cacheSlotsFlow.update { oldMap ->
                    oldMap + (arg to it)
                }
            }
        } else {
            existingRecord
        }
        record.count++
        if (totalCount == 1 && scope == null) {
            scope = coroutineScopeFactory
                .createScope()
                .also { scope ->
                    whenActiveBlocks.forEach { block ->
                        scope.launch {
                            supervisorScope {
                                val scopedCache = ScopedLazyCacheImpl(
                                    lazyCache = this@LazyCacheImpl,
                                    coroutineScope = this,
                                )
                                block.invoke(scopedCache)
                            }
                        }
                    }
                }
        }
        return record
    }

    private fun unregisterRecord(arg: Arg) = lock.withLock {
        val record = cacheSlots[arg] ?: return@withLock
        record.count--
        if (record.count == 0) {
            scheduleRemoval(arg)
        }
    }

    private fun scheduleRemoval(arg: Arg) {
        scope?.launch {
            delay(cacheTimeoutMillis)
            lock.withLock {
                val record = cacheSlots[arg]
                if (record?.count == 0) {
                    cacheSlotsFlow.update { oldMap -> oldMap - arg }
                }
                // The scope also runs the removals of the other records, so it lives
                // until the last record is removed.
                if (cacheSlots.isEmpty()) {
                    scope?.cancel()
                    scope = null
                }
            }
        }
    }

    private inline fun <R> useCacheSlot(arg: Arg, block: (LazyFlowSubject<T>) -> R): R {
        try {
            val record = registerRecord(arg)
            return block(record.subject)
        } finally {
            unregisterRecord(arg)
        }
    }

    private fun getSubject(arg: Arg): LazyFlowSubject<T>? = lock.withLock {
        return cacheSlots[arg]?.subject
    }

    private class CacheRecord<T>(
        val subject: LazyFlowSubject<T>,
        var count: Int = 0,
    )

    private inner class ListenStateFlowImpl(
        private val arg: Arg,
        private val configuration: ContainerConfiguration,
    ): StateFlow<Container<T>> {

        override val replayCache: List<Container<T>> get() = listOf(value)
        override val value: Container<T>
            get() = getSubject(arg)?.currentValue(configuration) ?: Container.Pending

        override suspend fun collect(collector: FlowCollector<Container<T>>): Nothing {
            useCacheSlot(arg) { subject ->
                subject.listen(configuration).collect(collector)
            }
        }

    }

    private inner class LazyFlowSubjectCreationScopeImpl : LazyFlowSubjectCreationScope<T> {
        override fun newInstance(
            cacheTimeoutMillis: Long?,
            reloadDependenciesPeriodMillis: Long?,
            coroutineScopeFactory: CoroutineScopeFactory?,
            transformation: ContainerTransformation<T>?,
            loaderDecorator: LoaderDecorator?,
            loadConfig: LoadConfig?,
            metadata: ContainerMetadata?,
            valueLoader: ValueLoader<T>
        ): LazyFlowSubject<T> {
            return LazyFlowSubject.create(
                cacheTimeoutMillis = cacheTimeoutMillis ?: this@LazyCacheImpl.cacheTimeoutMillis,
                reloadDependenciesPeriodMillis = reloadDependenciesPeriodMillis
                    ?: this@LazyCacheImpl.reloadDependenciesPeriodMillis,
                coroutineScopeFactory = coroutineScopeFactory ?: this@LazyCacheImpl.coroutineScopeFactory,
                transformation = transformation ?: this@LazyCacheImpl.transformation,
                loaderDecorator = loaderDecorator ?: this@LazyCacheImpl.loaderDecorator,
                loadConfig = loadConfig ?: this@LazyCacheImpl.loadConfig,
                metadata = metadata ?: this@LazyCacheImpl.metadata,
                valueLoader = valueLoader
            )
        }
    }

}
