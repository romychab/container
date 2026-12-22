@file:OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)

package com.elveum.store.internal.stores.common

import com.elveum.container.LoadConfig
import kotlinx.coroutines.CancellationException
import com.elveum.store.stores.base.QueryFailureStrategy
import com.elveum.store.stores.base.QueryFailure
import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.LoadInputsChangedMetadata
import com.elveum.container.ReloadFunction
import com.elveum.container.ReloadFunctionMetadata
import com.elveum.container.cache.LazyCache
import com.elveum.container.cache.listenReloadable
import com.elveum.container.cache.reloadAsync
import com.elveum.container.cache.updateIfSuccess
import com.elveum.container.factory.SubjectFactory
import com.elveum.container.getContainerValueOrNull
import com.elveum.container.isError
import com.elveum.container.isSuccess
import com.elveum.container.pendingContainer
import com.elveum.container.stateMap
import com.elveum.container.subject.LazyFlowSubject
import com.elveum.store.internal.builders.SharedConfig
import com.elveum.store.internal.flatMapLatestMakeBeforeBreak
import com.elveum.store.internal.load.metadata
import com.elveum.store.internal.processItems
import com.elveum.store.load.LoadRequest
import com.elveum.store.load.LoadRequestSource
import com.elveum.store.load.StoreResult
import com.elveum.store.load.isForegroundLoading
import com.elveum.store.load.onItemRendered
import com.elveum.store.load.toContainer
import com.elveum.store.load.toStoreResult
import com.elveum.store.stores.base.OptimisticUpdateScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Suppress("TooManyFunctions")
internal class CoreStore<Key : Any, Q : Any, T : Any, R : Any>(
    private val initialQueryProvider: (Key) -> Q,
    private val queryDebounceMillis: Long,
    private val config: SharedConfig,
    private val observer: (Key, Q) -> Flow<T?>,
    private val valueLoaderProvider: CoreValueLoaderProvider<Key, Q, T, R>,
    private val externalQueryProvider: ((Key) -> Flow<Q>)? = null,
) {

    private val gates = ConcurrentHashMap<Key, AtomicBoolean>()
    private val currentQueriesFlow = MutableStateFlow(mapOf<Key, Q>())
    private val asyncRequests = ConcurrentHashMap<Key, MutableStateFlow<QueryRequest<Q>>>()

    // Queries of the latest loads. They are tracked per record: records of the same key
    // are loaded independently (e.g. a fresh request reloads only its own record).
    // A record gets its query when its first load reads it.
    private val loadedQueries = ConcurrentHashMap<KeyRecord<Key>, Q>()

    private val cache = SubjectFactory
        .createCacheFromFactory<KeyRecord<Key>, T>(
            cacheTimeoutMillis = config.inMemoryCacheTimeout.inWholeMilliseconds,
            coroutineScopeFactory = config.buildCoroutineScopeFactory(),
            factory = { arg ->
                // A new record has not loaded anything yet. Queries of the records
                // that have left the cache are dropped as well.
                val activeRecords = activeRecords()
                loadedQueries.keys.retainAll(activeRecords)
                if (activeRecords.none { it.key == arg.key }) resetQuery(arg.key)
                newInstance(
                    loadConfig = arg.loadRequest.config,
                    metadata = arg.loadRequest.metadata,
                    loaderDecorator = config.loaderDecorator,
                    valueLoader = valueLoaderProvider.provideValueLoader(
                        key = arg.key,
                        querySource = {
                            observeQueryFlow(arg.key).value.also { loadedQueries.putIfAbsent(arg, it) }
                        },
                        requestSource = arg.loadRequest.requestSource,
                        delegate = createDelegate(),
                    )
                )
            },
        )
        .whenActive { handleMutexes() }
        .whenActive { observeLocalChanges() }
        .whenActive { observeAsyncQueryRequests() }

    val activeKeys: StateFlow<Set<Key>> = cache.spyOnArgs()
        .stateMap { keys -> keys.map { it.key }.toSet() }

    suspend fun submitQuery(
        key: Key,
        query: Q,
        metadata: ContainerMetadata,
        failureStrategy: QueryFailureStrategy<Q> = QueryFailureStrategy.KeepFailed,
        loadConfig: LoadConfig? = null,
    ) {
        val previousQuery = observeQueryFlow(key).value
        updateQuery(key, query)
        delay(queryDebounceMillis)
        val queriesAfterDelay = currentQueriesFlow.value
        if (queriesAfterDelay[key] == query) {
            try {
                invalidate(key, metadata, isByQuery = true, configOverride = loadConfig)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // the load error stays the primary one even if a custom resolver throws
                runCatching { applyFailureStrategy(key, QueryFailure(query, previousQuery, e), failureStrategy) }
                    .onFailure(e::addSuppressed)
                throw e
            }
        }
    }

    fun get(key: Key): StoreResult<T> {
        val allRecords = getKeyRecords(key)
        val allResults = allRecords.map { cache.get(it) }
        val container = allResults
            // 1. loaded - highest priority
            .firstOrNull { it.isSuccess() }
            // 2. errors - high priority
            ?: allResults.firstOrNull { it.isError() }
            // 3. loading in progress
            ?: allResults.firstOrNull()
            ?: pendingContainer()
        return container.toStoreResult()
    }

    fun submitQueryAsync(key: Key, query: Q, metadata: ContainerMetadata) {
        updateQuery(key, query)
        asyncRequests[key]?.value = QueryRequest(query, metadata)
    }

    suspend fun observeAsyncQueryRequests() {
        val keysFlow = cache.spyOnArgs()
            .map { records -> records.map { it.key }.toSet() }
            .distinctUntilChanged()
        processItems(
            flow = keysFlow,
            onAdded = { key ->
                currentQueriesFlow.update { oldMap -> oldMap + (key to initialQueryProvider(key)) }
                asyncRequests[key] = MutableStateFlow(
                    value = QueryRequest(initialQueryProvider(key), EmptyMetadata)
                )
            },
            onRemoved = { key ->
                currentQueriesFlow.update { oldMap -> oldMap - key }
                asyncRequests.remove(key)
            }
        ) { key ->
            coroutineScope {
                externalQueryProvider?.let { provider ->
                    launch {
                        // Feed each external emission into the same async-query pipeline used by
                        // submitQueryAsync. asyncRequests[key] is a StateFlow, so an emission equal
                        // to the current query is de-duplicated and does not trigger a reload -
                        // this prevents a double initial load when the flow's first value equals
                        // the seed.
                        provider(key).collect { query -> submitQueryAsync(key, query, EmptyMetadata) }
                    }
                }
                asyncRequests[key]
                    // drop the StateFlow's initial replayed value, otherwise the key would be
                    // reloaded immediately on activation - right after observe() already started
                    // the initial load (mirrors observeLocalChanges below).
                    ?.drop(1)
                    ?.debounce(queryDebounceMillis)
                    ?.collect {
                        // a reset query is loaded by the first load of the key
                        if (!it.isReset) invalidateAsync(key, isByQuery = true, metadata = it.metadata)
                    }
            }
            awaitCancellation()
        }
    }

    suspend fun invalidate(
        key: Key,
        metadata: ContainerMetadata,
        isByQuery: Boolean = false,
        configOverride: LoadConfig? = null,
    ) {
        coroutineScope {
            getKeyRecords(key).forEach {
                launch {
                    val config = configOverride
                        ?: if (isByQuery) it.loadRequest.queryConfig else it.loadRequest.config
                    // the query is recorded only along with the reload which uses it:
                    // this coroutine may be cancelled before it is started
                    val reloadMetadata = it.loadRequest.metadata + metadata + loadInputsMetadata(it, isByQuery)
                    cache
                        .reload(it, config, reloadMetadata)
                        .collect()
                }
            }
        }
    }

    fun invalidateAsync(
        key: Key,
        metadata: ContainerMetadata,
        isByQuery: Boolean = false,
        configOverride: LoadConfig? = null,
    ) {
        getKeyRecords(key).forEach {
            val config = configOverride
                ?: if (isByQuery) it.loadRequest.queryConfig else it.loadRequest.config
            val reloadMetadata = it.loadRequest.metadata + metadata + loadInputsMetadata(it, isByQuery)
            cache.reloadAsync(it, config, reloadMetadata)
        }
    }

    // Data loaded by one query can't be continued by pages of another one. Any reload
    // uses the current query, which may differ from the query of the previous load
    // even if the reload itself is not caused by the query (e.g. a refresh requested
    // before the debounced reload of a new query).
    private fun loadInputsMetadata(record: KeyRecord<Key>, isByQuery: Boolean): ContainerMetadata {
        val query = observeQueryFlow(record.key).value
        // a record that has not started any load yet is not tracked
        val loadedQuery = loadedQueries.replace(record, query)
        val isQueryChanged = if (loadedQuery != null) loadedQuery != query else isByQuery
        return if (isQueryChanged) LoadInputsChangedMetadata else EmptyMetadata
    }

    suspend fun optimisticUpdate(
        key: Key,
        updater: suspend OptimisticUpdateScope<T>.(T) -> Unit
    ) {
        gates[key]?.let { gate ->
            if (gate.compareAndSet(false, true)) {
                try {
                    processOptimisticUpdate(
                        getter = { get(key).toContainer().getContainerValueOrNull() },
                        setToCache = { updateWith(key, it.toStoreResult()) },
                        updater = updater,
                    )
                } finally {
                    gate.set(false)
                }
            }
        }
    }

    fun observe(
        key: Key,
        request: LoadRequest?
    ): Flow<StoreResult<T>> {
        val loadRequestFlow = request?.let(::flowOf) ?: config.loadRequestFlow
        val reloadFunctionRef: ReloadFunction = { config, metadata ->
            invalidateAsync(key, isByQuery = false, metadata = metadata, configOverride = config)
        }
        return loadRequestFlow
            // make-before-break keeps the key registered while the load request changes,
            // so its query state survives the switch even with a zero cache timeout
            .flatMapLatestMakeBeforeBreak { loadRequest ->
                val record = KeyRecord(key, loadRequest)
                cache.listenReloadable(record)
                    .map { loadRequest to it.toStoreResult() }
                    .onStart {
                        // A Fresh request must ignore any cached value and re-fetch on every
                        // subscription. Without this, re-observing within the cache-timeout
                        // window would just replay the record's cached value. On the very first
                        // subscription the record does not exist yet, so this reload is a no-op
                        // and the initial load performs the single fetch.
                        if (loadRequest.requestSource == LoadRequestSource.Fresh) {
                            val reloadMetadata = loadRequest.metadata + loadInputsMetadata(record, isByQuery = false)
                            cache.reloadAsync(record, loadRequest.config, reloadMetadata)
                        }
                    }
            }
            .scan(PreparedResult<T>()) { acc, (currentLoadRequest, currentResult) ->
                if (acc.loadRequest == currentLoadRequest) {
                    acc.copy(result = currentResult)
                } else if (currentResult.isForegroundLoading()) {
                    // load request has been updated - keep previous result until error/success received:
                    acc.copy(loadRequest = currentLoadRequest)
                } else {
                    PreparedResult(currentResult, currentLoadRequest)
                }
            }
            .map { it.result + ReloadFunctionMetadata(reloadFunctionRef) }
            .distinctUntilChanged()
    }

    fun updateWith(key: Key, storeResult: StoreResult<T>) {
        getKeyRecords(key).forEach {
            cache.updateWith(it, storeResult.toContainer())
        }
    }

    fun observeQueryFlow(key: Key): StateFlow<Q> {
        return currentQueriesFlow.stateMap { it[key] ?: initialQueryProvider(key) }
    }

    fun whenActive(block: suspend () -> Unit) {
        cache.whenActive { block() }
    }

    fun onItemRendered(key: Key, index: Int) {
        get(key).onItemRendered(index)
    }

    private fun applyFailureStrategy(
        key: Key,
        failure: QueryFailure<Q>,
        strategy: QueryFailureStrategy<Q>,
    ) {
        val newQuery = when (strategy) {
            QueryFailureStrategy.KeepFailed -> return
            QueryFailureStrategy.RestorePrevious -> failure.previousQuery
            is QueryFailureStrategy.Replace -> strategy.query
            is QueryFailureStrategy.Custom -> strategy.resolve(failure)
        }
        // only the failed query is replaced; a newer one submitted meanwhile is kept
        currentQueriesFlow.update { oldMap ->
            if (oldMap[key] == failure.failedQuery) oldMap + (key to newQuery) else oldMap
        }
    }

    // The key is observed again after all its records have left the cache. Its query
    // starts from the initial one, but the query of the previous observers may be
    // still there: it is dropped by a coroutine, which may run later than the first
    // load, or not run at all when the store is left completely.
    private fun resetQuery(key: Key) {
        val initialQuery = initialQueryProvider(key)
        currentQueriesFlow.update { oldMap ->
            if (oldMap.contains(key)) oldMap + (key to initialQuery) else oldMap
        }
        asyncRequests[key]?.value = QueryRequest(initialQuery, EmptyMetadata, isReset = true)
    }

    private fun updateQuery(key: Key, query: Q) {
        val queries = currentQueriesFlow.value
        if (!queries.contains(key)) return
        currentQueriesFlow.update { oldMap ->
            if (oldMap.contains(key)) {
                oldMap + (key to query)
            } else {
                oldMap
            }
        }
    }

    private suspend fun LazyCache<KeyRecord<Key>, *>.handleMutexes() {
        processItems(
            flow = observeAllKeys(),
            onAdded = { key -> gates[key] = AtomicBoolean() },
            onRemoved = { key -> gates.remove(key) }
        )
    }

    private fun <R : Any> createDelegate(): CoreLoaderDelegate<R> {
        return DefaultCoreLoaderDelegate()
    }

    private fun getKeyRecords(key: Key): List<KeyRecord<Key>> {
        return activeRecords().filter { it.key == key }
    }

    private fun activeRecords(): Set<KeyRecord<Key>> = cache.spyOnArgs().value

    private fun LazyCache<KeyRecord<Key>, *>.observeAllKeys(): Flow<Set<Key>> {
        return spyOnArgs()
            .map { records -> records.map { it.key }.toSet() }
            .distinctUntilChanged()
    }

    private suspend fun observeLocalChanges() {
        val keyedQueries = currentQueriesFlow
            .map { it.entries.map { (key, query) -> KeyedQuery(key, query) }.toSet() }
            .distinctUntilChanged()
        processItems(
            flow = keyedQueries,
            job = { keyedQuery ->
                observer(keyedQuery.key, keyedQuery.query)
                    .drop(1)
                    .collect { item ->
                        if (item != null) {
                            // Patch the cache only when it currently holds a loaded value, so a
                            // reactive local-storage change never clobbers an in-progress Loading
                            // or Failed state (and the existing source metadata is preserved).
                            updateIfSuccess(keyedQuery.key) { item }
                        }
                    }
            }
        )
    }

    private fun updateIfSuccess(key: Key, updater: (T) -> T) {
        getKeyRecords(key).forEach {
            cache.updateIfSuccess(it, updater = updater)
        }
    }

    private data class KeyedQuery<Key, Q>(
        val key: Key,
        val query: Q,
    )

    private data class PreparedResult<T>(
        val result: StoreResult<T> = StoreResult.Loading,
        val loadRequest: LoadRequest? = null,
    )

    // [isReset] marks a request that only restores the initial query of a key observed
    // again. It is not a part of equality: the same query submitted after that is not
    // a new request.
    private class QueryRequest<Q : Any>(
        val query: Q,
        val metadata: ContainerMetadata,
        val isReset: Boolean = false,
    ) {
        override fun equals(other: Any?): Boolean {
            return other is QueryRequest<*> && other.query == query && other.metadata == metadata
        }

        override fun hashCode(): Int = 31 * query.hashCode() + metadata.hashCode()
    }
}
