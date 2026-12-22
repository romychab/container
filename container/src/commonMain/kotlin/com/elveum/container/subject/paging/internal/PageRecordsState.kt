package com.elveum.container.subject.paging.internal

import com.elveum.container.BackgroundLoadMetadata
import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.ContainerMetadata
import com.elveum.container.EmptyMetadata
import com.elveum.container.StatefulEmitter
import com.elveum.container.get
import com.elveum.container.getOrNull
import com.elveum.container.isCompleted
import com.elveum.container.isError
import com.elveum.container.isSuccess
import com.elveum.container.map
import com.elveum.container.pendingContainer
import com.elveum.container.subject.paging.NextPageStateMetadata
import com.elveum.container.subject.paging.OnItemRenderedCallbackMetadata
import com.elveum.container.subject.paging.PageState
import com.elveum.container.update
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PageRecordsState<Key, T>(
    private val coroutineScope: CoroutineScope,
    private val originEmitter: StatefulEmitter<List<T>>,
    private val config: PageLoaderConfig<Key, T>,
    private val tryAgainRef: () -> Unit,
    private val onItemRenderedRef: (Int) -> Unit,
    private val onNextPageStateChanged: (PageState) -> Unit,
    private val onListEmitted: () -> Unit = {},
    // whether the list shown when the load has started is loaded by other inputs
    private val isOtherListShown: Boolean = false,
) {

    private val mutex = Mutex()
    private val records = mutableListOf<MutablePageRecord<Key, T>>()
    private val outputList = mutableListOf<T>()
    private val listMerger = ListMerger(outputList, config.itemId)
    private var sequence: Long = 0

    // Updates of the list made from outside: an update is counted when it is requested,
    // and it is counted again when it is applied to outputList.
    @Volatile
    private var requestedListUpdates = 0
    private var appliedListUpdates = 0

    // the latest list assigned from outside
    @Volatile
    private var lastRequestedListUpdate: Container.Success<List<T>>? = null

    // Whether the session has got a list of its own: loaded by its pages, or taken over
    // from the previous session. Until then the list on screen belongs to the previous
    // load. If that list is loaded by other inputs, the first loaded page replaces it.
    @Volatile
    private var hasOwnList = false

    val requestedListUpdatesCount: Int get() = requestedListUpdates

    // Whether the list has been updated from outside while another session was running:
    // such updates are not applied to outputList.
    @Volatile
    private var isListUpdatedByOtherSession = false

    // Metadata of the list taken over from the previous session: the list keeps it
    // until it is replaced from outside. Null if the session shows only its own pages.
    @Volatile
    private var restoredMetadata: ContainerMetadata? = null

    // The state of the next page in the last emitted list.
    @Volatile
    private var lastPageState: PageState = PageState.Idle

    // snapshots that are safe to access from other threads:
    private val outputListSnapshotFlow = MutableStateFlow(emptyList<T>())
    private val recordsSnapshotFlow = MutableStateFlow(emptyMap<Int, ImmutablePageRecord<Key, T>>())

    suspend fun prepareRecord(pageIndex: Int, pageKey: Key): ImmutablePageRecord<Key, T> = mutex.withLock {
        val mutableRecord = findMutableRecord(pageIndex, pageKey)
            ?: MutablePageRecord<Key, T>(pageIndex, pageKey, priority = ++sequence)
                .also { records.add(it) }
        mutableRecord.immutable()
    }

    suspend fun containsRecord(pageIndex: Int, pageKey: Key): Boolean = mutex.withLock {
        findMutableRecord(pageIndex, pageKey) != null
    }

    suspend fun markAsCompleted(pageIndex: Int, pageKey: Key) {
        mutex.withLock {
            val mutableRecord = findMutableRecord(pageIndex, pageKey) ?: return
            mutableRecord.isCompleted = true
            // the next page may wait for this one to be loaded empty
            updateSnapshots()
        }
    }

    suspend fun updateRecord(
        pageIndex: Int,
        pageKey: Key,
        container: (Container<List<T>>) -> Container<List<T>>,
        isRetry: Boolean = false,
    ) {
        val oldSnapshots: List<Container<List<T>>?>
        val newSnapshots: List<Container<List<T>>?>
        mutex.withLock {
            oldSnapshots = containersSnapshot()
            if (isRetry) removeErrorRecordsExceptThis(pageIndex, pageKey)
            val mutableRecord = findMutableRecord(pageIndex, pageKey) ?: return
            val nonFinalOldItems = getNonFinalItems()
            val oldContainer = mutableRecord.safeContainer
            val newContainer = container(oldContainer)
            mutableRecord.container = newContainer
            // Items of a page which has not changed are already in the list: merging them
            // again would undo the updates made to the list from outside.
            if (newContainer !== oldContainer && newContainer.isCompleted()) {
                hasOwnList = true
                val nonFinalNewItems = getNonFinalItems()
                listMerger.mergeFrom(nonFinalOldItems, nonFinalNewItems)
                updateSnapshots()
            }
            newSnapshots = containersSnapshot()
        }
        if (oldSnapshots != newSnapshots) {
            emitUpdates()
        }
    }

    /**
     * Take over the pages of the [previous] session after the first page of this
     * session has failed and the list of the previous session is still shown
     * ([keptContainer]). If the list has been updated from outside since the failure was
     * reported, the updated list is shown instead: [listUpdatesBeforeFailure] is the value
     * of [requestedListUpdatesCount] right before the failure has been reported.
     *
     * @return records of the taken pages, or `null` if the pages of the previous session
     *   do not match the shown list. In the latter case nothing is taken.
     */
    suspend fun restoreFrom(
        previous: PageRecordsState<Key, T>,
        keptContainer: Container.Success<List<T>>,
        listUpdatesBeforeFailure: Int = requestedListUpdatesCount,
    ): List<ImmutablePageRecord<Key, T>>? {
        val snapshot = previous.takeSnapshot()
        val restoredList: RestoredList<T>
        val restoredRecords = mutex.withLock {
            val shownContainer = lastRequestedListUpdate
                ?.takeIf { requestedListUpdates != listUpdatesBeforeFailure }
                ?: keptContainer
            restoredList = snapshot.matchWith(shownContainer.value) ?: return null
            records.clear()
            snapshot.records.mapTo(records) { it.restore() }
            sequence = snapshot.sequence
            outputList.clear()
            outputList.addAll(restoredList.items)
            // the list may contain updates which the pages of the previous session miss
            applyListUpdateToRecords(restoredList.items)
            hasOwnList = true
            updateSnapshots()
            restoredMetadata = shownContainer.metadata
            // nothing is emitted if the list is already shown
            lastPageState = nextPageState(buildFinalRecords().values.toList())
            recordsSnapshot()
        }
        if (!restoredList.isShown) emitUpdates()
        return restoredRecords
    }

    fun onListUpdatedByOtherSession() {
        isListUpdatedByOtherSession = true
    }

    fun intercept(container: Container<List<T>>): Container<List<T>> {
        return if (container.isSuccess()) {
            // Enforce id-uniqueness on externally supplied values too: duplicate
            // ids crash Compose LazyColumn/LazyRow (which use item id as key) and
            // break the merger's invariants. See ListMerger for details.
            val uniqueValue = container.value.distinctBy { config.itemId(it) }
            lastRequestedListUpdate = container
            requestedListUpdates++
            if (restoredMetadata != null) restoredMetadata = container.metadata
            // A list loaded by other inputs is not mixed with pages of this load: it stays
            // on screen as is until the first page of this session is loaded. In other
            // cases the assigned list becomes the list of the session, and loaded pages
            // are merged into it.
            val isOwnListUpdated = hasOwnList || !isOtherListShown
            coroutineScope.launch {
                mutex.withLock {
                    if (isOwnListUpdated) {
                        outputList.clear()
                        outputList.addAll(uniqueValue)
                        outputListSnapshotFlow.update { uniqueValue }
                        applyListUpdateToRecords(uniqueValue)
                    }
                    appliedListUpdates++
                }
            }
            if (isOwnListUpdated) {
                withPagingMetadata(container)
            } else {
                container.map { it } // other instance reports that the loader has handled the update
            }
        } else {
            container
        }
    }

    fun observeListSnapshots() = outputListSnapshotFlow

    fun observeRecordSnapshots() = recordsSnapshotFlow

    // A page without items is emitted only when it can't get items anymore: its load
    // has completed (an empty page doesn't end the list, only a missing next key does),
    // or its items are all removed from outside. Until then the page may still get its
    // items (e.g. it shows an empty cached copy first), and the next page waits for them.
    fun observePageSnapshots(pageIndex: Int): Flow<List<T>> {
        return recordsSnapshotFlow
            .filter { map -> map.contains(pageIndex) }
            .mapNotNull { map ->
                val record = map[pageIndex]
                record?.container?.getOrNull()?.takeIf {
                    it.isNotEmpty() || record.isCompleted || record.isEmptiedByUpdate
                }
            }
    }

    fun firstErrorPageRecord(): PageRecord<Key, T>? {
        return recordsSnapshotFlow.value.values.filter { it.safeContainer.isError() }
            .minByOrNull { it.pageIndex }
    }

    suspend fun isAllPagesLoaded(): Boolean = mutex.withLock {
        records.all { it.isCompleted && it.safeContainer.isSuccess() }
    }

    private fun outputListSnapshot(): List<T> = outputListSnapshotFlow.value

    private fun outputMergedMetadata(containers: List<Container<*>?>): ContainerMetadata {
        val initialMetadata: ContainerMetadata = EmptyMetadata
        return containers.fold(initialMetadata) { currentMetadata, nextContainer ->
            currentMetadata + (nextContainer?.metadata ?: EmptyMetadata)
        }
    }

    private suspend fun emitUpdates() {
        val finalRecords = mutex.withLock {
            buildFinalRecords().flatMap { listOf(it.value) }
        }

        val containers: List<Container<List<T>>?> = finalRecords.map { it.container }

        if (containers.isEmpty() || containers.all { it is Container.Pending }) {
            originEmitter.emitPendingState()
        } else if (containers.getOrNull(0)?.isError() == true ||
                containers.all { it is Container.Error }) {
            val firstError = containers.first() as Container.Error
            originEmitter.emitFailureState(firstError.exception)
        } else {
            val pageState = nextPageState(finalRecords)
            lastPageState = pageState
            onNextPageStateChanged(pageState)
            originEmitter.emit(
                value = outputListSnapshot(),
                metadata = buildListMetadata(containers, pageState),
            )
            onListEmitted()
        }
    }

    private fun nextPageState(finalRecords: List<ImmutablePageRecord<Key, T>>): PageState {
        val errorRecord = finalRecords.firstOrNull { it.container is Container.Error }
        return if (errorRecord != null) {
            val exception = (errorRecord.container as Container.Error).exception
            PageState.Error(
                exception = exception,
                retry = tryAgainRef,
            )
        } else if (finalRecords.any { it.container == pendingContainer() }) {
            PageState.Pending
        } else {
            PageState.Idle
        }
    }

    // A list assigned from outside may be created from scratch, without the metadata
    // of the paged list. The session goes on paginating it, so the list gets the
    // metadata which is needed for that.
    private fun withPagingMetadata(container: Container<List<T>>): Container<List<T>> {
        val isPagedList = container.metadata.get<OnItemRenderedCallbackMetadata>() != null
        return if (config.emitMetadata && !isPagedList) {
            val pagingMetadata = OnItemRenderedCallbackMetadata(onItemRenderedRef) +
                    NextPageStateMetadata(lastPageState)
            container.update { metadata = pagingMetadata + metadata }
        } else {
            container.map { it }
        }
    }

    private fun buildListMetadata(
        containers: List<Container<List<T>>?>,
        pageState: PageState,
    ): ContainerMetadata {
        val restoredMetadata = this.restoredMetadata
        // the list kept after a failed reload has the background state of that reload
        val bgLoadMetadata = (restoredMetadata ?: containers.firstOrNull()?.metadata)
            ?.get<BackgroundLoadMetadata>()
            ?: BackgroundLoadMetadata(BackgroundLoadState.Idle)
        val pagingMetadata = if (config.emitMetadata) {
            OnItemRenderedCallbackMetadata(onItemRenderedRef) +
                    NextPageStateMetadata(pageState) +
                    outputMergedMetadata(containers) +
                    bgLoadMetadata
        } else {
            EmptyMetadata
        }
        return if (restoredMetadata != null) {
            restoredMetadata + pagingMetadata
        } else {
            pagingMetadata
        }
    }

    private suspend fun takeSnapshot(): Snapshot<Key, T> = mutex.withLock {
        Snapshot(
            records = recordsSnapshot(),
            sequence = sequence,
            list = outputList.toList(),
            isListOutdated = isListUpdatedByOtherSession ||
                    requestedListUpdates != appliedListUpdates,
        )
    }

    // Find the list the pages of the snapshot go on with. The shown list may differ from
    // the list of the snapshot: pages loaded right before the reload may not have reached
    // collectors, and updates made from outside may not have reached the pages.
    private fun Snapshot<Key, T>.matchWith(shownList: List<T>): RestoredList<T>? {
        val shownItems = shownList.distinctBy { config.itemId(it) }
        val shownIds = shownItems.map { config.itemId(it) }
        val ids = list.map { config.itemId(it) }
        return when {
            // the update is made on top of the shown list: it must not lose loaded items
            isListOutdated -> RestoredList(shownItems, isShown = true)
                .takeIf { shownIds.toSet().containsAll(ids) }
            shownIds == ids -> RestoredList(list, isShown = true)
            // the last loaded pages have not been shown
            ids.size > shownIds.size && ids.subList(0, shownIds.size) == shownIds ->
                RestoredList(list, isShown = false)
            else -> null
        }
    }

    private fun ImmutablePageRecord<Key, T>.restore() = MutablePageRecord(
        pageIndex = pageIndex,
        pageKey = pageKey,
        priority = priority,
        container = container,
        // the first page is never loaded again: it keeps the data it has
        isCompleted = isCompleted || pageIndex == 0,
        isEmptiedByUpdate = isEmptiedByUpdate,
    )

    // Pages keep their own copies of items, and a page which is still being loaded puts
    // its items to the list again when any page is loaded. So the pages have to get
    // the update as well, otherwise they would bring the old items back.
    private fun applyListUpdateToRecords(updatedList: List<T>) {
        val updatedItems = updatedList.associateBy { config.itemId(it) }
        records.forEach { record ->
            val container = record.container as? Container.Success ?: return@forEach
            val items = container.value.mapNotNull { updatedItems[config.itemId(it)] }
            if (items != container.value) {
                record.container = container.map { items }
                if (items.isEmpty()) record.isEmptiedByUpdate = true
            }
        }
    }

    private fun recordsSnapshot() = records.map { it.immutable() }
    private fun containersSnapshot() = records.map { it.container }

    private fun getNonFinalItems(): List<T> {
        return records
            .groupBy { it.pageIndex }
            .filterValues { records ->
                records.any { !it.isCompleted && !it.safeContainer.isError() }
            }
            .flatMap { entry ->
                entry.value
                    .withHighestPriority { it.safeContainer.isSuccess() }
                    ?.container
                    ?.getOrNull()
                    ?: emptyList()
            }
            // The same logical item can appear on more than one page (common
            // with live backend pagination). Deduplicate by id so the merger
            // only ever sees unique ids. See ListMerger for details.
            .distinctBy { config.itemId(it) }
    }

    private fun Iterable<PageRecord<Key, T>>.withHighestPriority(
        predicate: (PageRecord<Key, T>) -> Boolean = { true }
    ): PageRecord<Key, T>? {
        return filter(predicate).maxByOrNull { it.priority }
    }

    private fun findMutableRecord(
        pageIndex: Int,
        pageKey: Key,
    ): MutablePageRecord<Key, T>? {
        return records.firstOrNull { it.pageIndex == pageIndex && it.pageKey == pageKey }
    }

    private fun updateSnapshots() {
        outputListSnapshotFlow.update { outputList.toList() }
        recordsSnapshotFlow.update {
            buildFinalRecords()
        }
    }

    private fun buildFinalRecords(): Map<Int, ImmutablePageRecord<Key, T>> {
        return recordsSnapshot()
            .groupBy { it.pageIndex }
            .mapValues { (_, records) ->
                val errorRecord = records.withHighestPriority { it.safeContainer.isError() }
                val successRecord = records.withHighestPriority { it.safeContainer.isSuccess() }
                (errorRecord ?: (successRecord ?: records.first())).immutable()
            }
    }

    private fun removeErrorRecordsExceptThis(pageIndex: Int, pageKey: Key) {
        records.removeAll { it.safeContainer.isError() && (it.pageIndex != pageIndex || it.pageKey != pageKey)  }
    }

    private class Snapshot<Key, T>(
        val records: List<ImmutablePageRecord<Key, T>>,
        val sequence: Long,
        val list: List<T>,
        // whether the list misses updates made from outside
        val isListOutdated: Boolean,
    )

    private class RestoredList<T>(
        val items: List<T>,
        // whether collectors already have this list
        val isShown: Boolean,
    )

}
