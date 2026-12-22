package com.elveum.container.subject.paging

import com.elveum.container.subject.LazyFlowSubject
import com.elveum.container.subject.StatefulValueLoader
import com.elveum.container.subject.ValueLoader
import com.elveum.container.subject.paging.internal.PageLoaderConfig
import com.elveum.container.subject.paging.internal.PageLoaderImpl
import kotlinx.coroutines.flow.StateFlow

/**
 * Create a new [PageLoader] that can be assigned as a [ValueLoader] when instantiating
 * a new [LazyFlowSubject].
 *
 * Page loader can load multiple pages on demand:
 *
 * ```
 * val itemsPageLoader = pageLoader(initialKey = 0) { index ->
 *     val items = source.fetchItems(pageIndex = index, pageSize = 20)
 *     emitPage(items) // emit loaded items of the current page
 *     if (items.size == 20) {
 *         emitNextKey(index + 1) // emit a key for the next page to be loaded
 *     }
 * }
 *
 * val subject = LazyFlowSubject.create(
 *     valueLoader = itemsPageLoader
 * )
 * ```
 *
 * The `emitPage` can be called multiple times. For example, you can load
 * data from a local storage at first, and after that - from a remote store.
 *
 * The `emitNextKey` can be called either 1 time (when there is a next page
 * available), or 0 time (if the current page is the last one). Only a missing
 * next key ends the list: a page with no items does not. After a page is loaded
 * empty, the next page is loaded as long as the end of the list is within the
 * fetch distance, so do not emit a next key at the end of the list.
 *
 * If [emitMetadata] is set to `true`, then emitted containers include additional
 * metadata values:
 * - `Container.metadata.nextPageState` - see [PageLoader.nextPageState]
 * - `Container.metadata.onItemRendered(index)` - see [PageLoader.onItemRendered]
 */
public fun <Key, T> pageLoader(
    initialKey: Key,
    itemId: (T) -> Any,
    fetchDistance: Int = 10,
    emitMetadata: Boolean = true,
    block: suspend PageEmitter<Key, T>.(Key) -> Unit
): PageLoader<Key, T> {
    val config = PageLoaderConfig(
        initialKey = initialKey,
        itemId = itemId,
        fetchDistance = fetchDistance,
        emitMetadata = emitMetadata,
        block = block,
    )
    return PageLoaderImpl(config)
}

/**
 * A loader for fetching multiple pages of data. It can be created by using [pageLoader]
 * function.
 */
public interface PageLoader<Key, T> : StatefulValueLoader<List<T>> {

    /**
     * Listen the next page loading state.
     *
     * @see PageState
     */
    public val nextPageState: StateFlow<PageState>

    /**
     * Call this method when the item with the specified [index] has been rendered.
     *
     * This call notifies the loader to start loading a next page if needed. For example,
     * you can call it as a side effect within `LazyColumn`:
     *
     * ```
     * LazyColumn {
     *     itemsIndexed(list) { index, item ->
     *         SideEffect {
     *             pageLoader.onItemRendered(index)
     *         }
     *         Item(item)
     *     }
     * }
     * ```
     */
    public fun onItemRendered(index: Int)

}
