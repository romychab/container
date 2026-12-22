package com.elveum.container.subject.paging

import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.FlowComposer
import com.elveum.container.LoadConfig

/**
 * An instance of this emitter is available within the page loader function
 * when calling [pageLoader] for creating a new [PageLoader] instance.
 */
public interface PageEmitter<Key, T> : FlowComposer {

    /**
     * Input metadata of the current load. It may contain the load trigger,
     * or custom values, etc.
     */
    public val metadata: ContainerMetadata

    /**
     * The requested load configuration (e.g. silent loading or not).
     *
     * @see LoadConfig
     */
    public val loadConfig: LoadConfig

    /**
     * Emit data loaded for the current page key.
     *
     * - Must be called 1, or more times.
     * - Optionally, any metadata values can be attached to the page which will be propagated
     *   to the final output list.
     */
    public suspend fun emitPage(list: List<T>, metadata: ContainerMetadata = EmptyMetadata)

    /**
     * Emit a key of the next page to be loaded (if any).
     *
     * - If there is no next page, just do not call this method. This is the only way to end
     *   the list: a page with no items does not end it.
     * - A page may have no items even if it is not the last one (e.g. when the items are
     *   filtered on the client). Once such a page is loaded, the next page is loaded
     *   as long as the end of the list is within the fetch distance.
     * - While the current page is still being loaded and has emitted no items (e.g. an empty
     *   cached copy), the next page waits for its items.
     * - The key of the current page is ignored: it ends the list instead of loading the same
     *   page again.
     * - Can be called 0, 1, or multiple times (e.g. with keys from a local storage, and then with keys
     *   from a remote source).
     */
    public suspend fun emitNextKey(key: Key)

}
