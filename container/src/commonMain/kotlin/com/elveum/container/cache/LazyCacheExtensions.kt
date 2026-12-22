package com.elveum.container.cache

import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.LoadConfig
import com.elveum.container.SourceType
import com.elveum.container.factory.DEFAULT_CACHE_TIMEOUT_MILLIS
import com.elveum.container.subject.ContainerConfiguration
import com.elveum.container.transform
import kotlinx.coroutines.flow.StateFlow

public typealias SimpleCacheValueLoader<Arg, T> = suspend (Arg) -> T

/**
 * Update value in a flow returned by [LazyCache.listen].
 *
 * This method cancels the current load, unless the loader takes the assigned value
 * (e.g. a page loader goes on paginating the assigned list).
 *
 * @param Arg the type of the argument used to identify cached entries.
 * @param T the type of values held in the cache.
 * @param arg the argument identifying which cached entry to update.
 * @param updater function which makes a new value to be sent into the cache.
 */
public inline fun <Arg, T> LazyCache<Arg, T>.updateWith(
    arg: Arg,
    updater: (Container<T>) -> Container<T>
) {
    val oldValue = get(arg)
    val newValue = updater(oldValue)
    if (newValue == oldValue) return
    updateWith(arg, newValue)
}

/**
 * The same as [LazyCache.reload] but without returning a flow.
 */
public fun <Arg, T> LazyCache<Arg, T>.reloadAsync(
    arg: Arg,
    config: LoadConfig? = null,
    metadata: ContainerMetadata = EmptyMetadata,
) {
    @Suppress("UnusedFlow")
    reload(arg, config, metadata)
}

/**
 * Create a [LazyCache] instance with simpler load function which can
 * load only one single result.
 *
 * For example:
 *
 * ```
 * val lazyCache: LazyCache<Long, User> = LazyCache.createSimple { id ->
 *   remoteUsersDataSource.getById(id)
 * }
 * ``
 */
public fun <Arg, T> LazyCache.Companion.createSimple(
    cacheTimeoutMillis: Long = DEFAULT_CACHE_TIMEOUT_MILLIS,
    valueLoader: SimpleCacheValueLoader<Arg, T>,
): LazyCache<Arg, T> {
    return create(
        cacheTimeoutMillis = cacheTimeoutMillis,
    ) { arg ->
        emit(valueLoader.invoke(arg))
    }
}

/**
 * Update value in the cache if the previous value is [Container.Success].
 */
public inline fun <Arg, T> LazyCache<Arg, T>.updateIfSuccess(
    arg: Arg,
    sourceType: SourceType? = null,
    updater: (T) -> T,
) {
    updateWith(arg) { oldContainer ->
        oldContainer.transform(
            onSuccess = {
                successContainer(updater(it), sourceType)
            }
        )
    }
}

/**
 * Listen for values loaded by the cache for the specific [arg] and
 * for each emitted container:
 * - attach a valid reload function
 * - re-emit background load indicator if data is being reloaded.
 */
public fun <Arg, T> LazyCache<Arg, T>.listenReloadable(
    arg: Arg,
    emitReloadFunction: Boolean = true,
    emitBackgroundLoads: Boolean = true,
): StateFlow<Container<T>> {
    return listen(
        arg = arg,
        configuration = ContainerConfiguration(
            emitBackgroundLoads = emitBackgroundLoads,
            emitReloadFunction = emitReloadFunction,
        )
    )
}
