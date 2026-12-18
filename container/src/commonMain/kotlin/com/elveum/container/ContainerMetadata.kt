package com.elveum.container

import androidx.compose.runtime.Immutable

/**
 * Any container can have additional attached metadata represented
 * by instances of this interface.
 */
@Immutable
public interface ContainerMetadata {

    /**
     * Combine metadata instances. The 'plus' operator can be used
     * for replacing existing metadata as well if [other] is an instance of type
     * that already exists in metadata.
     */
    public operator fun plus(other: ContainerMetadata?): ContainerMetadata {
        if (other == null) return this
        val metadataList = if (this is CombinedMetadata && other is CombinedMetadata) {
            this.metadataList + other.metadataList
        } else if (this is CombinedMetadata) {
            this.metadataList + other
        } else if (other is CombinedMetadata) {
            listOf(this) + other.metadataList
        } else {
            listOf(this, other)
        }
        return metadataList.merge()
    }

    /**
     * Filter metadata entries by the specified [predicate].
     */
    public fun filter(predicate: (ContainerMetadata) -> Boolean): ContainerMetadata {
        return if (predicate(this)) {
            this
        } else {
            EmptyMetadata
        }
    }

    /**
     * Marker interface for metadata types that must be hidden from container
     * collectors.
     */
    public interface Hidden

    /**
     * Marker interface for metadata types that are relevant only to the load request
     * they were attached to.
     *
     * Such metadata is attached to the container emitted by that specific load request
     * and stays attached for as long as this container remains in the in-memory cache
     * (for example, it is re-emitted to a new collector that subscribes while the cached
     * value is still alive). However, it is not carried over to any **new** load: all
     * subsequent reloads - whether triggered explicitly, by a query change, by dependency
     * updates, or after the in-memory cache has expired - produce containers that do not
     * contain the metadata implementing this interface.
     *
     * In other words: a one-shot metadata value is delivered together with the result of
     * a single load request and is dropped once that result is replaced by another load.
     *
     * The behavior can be disabled per instance by overriding [isOneShot] to return `false`.
     */
    public interface OneShot {
        public val isOneShot: Boolean get() = true
    }
}

/**
 * Get the metadata instance of type [T].
 */
public inline fun <reified T : ContainerMetadata> ContainerMetadata.get(): T? {
    return if (this is T) {
        this
    } else if (this is CombinedMetadata) {
        this.metadataList.firstOrNull { it is T } as? T
    } else {
        null
    }
}

/**
 * Create metadata instance initialized with default fields: [sourceType], [backgroundLoadState],
 * and [reloadFunction].
 */
public fun defaultMetadata(
    sourceType: SourceType? = null,
    backgroundLoadState: BackgroundLoadState? = null,
    reloadFunction: ReloadFunction? = null,
): ContainerMetadata {
    return EmptyMetadata +
            sourceType?.let(::SourceTypeMetadata) +
            backgroundLoadState?.let(::BackgroundLoadMetadata) +
            reloadFunction?.let(::ReloadFunctionMetadata)
}

public val ContainerMetadata.backgroundLoadState: BackgroundLoadState
    get() = get<BackgroundLoadMetadata>()?.backgroundLoadState ?: BackgroundLoadState.Idle

public val ContainerMetadata.reloadFunction: ReloadFunction
    get() = get<ReloadFunctionMetadata>()?.reloadFunction ?: EmptyReloadFunction

public val ContainerMetadata.sourceType: SourceType
    get() = get<SourceTypeMetadata>()?.sourceType ?: UnknownSourceType

public val ContainerMetadata.loadTrigger: LoadTrigger
    get() = get<LoadTriggerMetadata>()?.loadTrigger ?: LoadTrigger.NewLoad

public val ContainerMetadata.isReloadDependencies: Boolean
    get() = get<IsReloadDependenciesMetadata>()?.isReloadDependencies ?: false

public fun ContainerMetadata.reload(config: LoadConfig?, metadata: ContainerMetadata = EmptyMetadata) {
    reloadFunction.invoke(config, metadata)
}

public data class BackgroundLoadMetadata(
    public val backgroundLoadState: BackgroundLoadState
) : ContainerMetadata

public data class ReloadFunctionMetadata(
    public val reloadFunction: ReloadFunction,
) : ContainerMetadata

public data class SourceTypeMetadata(
    public val sourceType: SourceType,
) : ContainerMetadata

public data class LoadTriggerMetadata(
    public val loadTrigger: LoadTrigger,
) : ContainerMetadata, ContainerMetadata.Hidden

public data class IsReloadDependenciesMetadata(
    public val isReloadDependencies: Boolean,
) : ContainerMetadata, ContainerMetadata.Hidden

public data class LoadConfigOneShotMetadata(
    public val loadConfig: LoadConfig,
) : ContainerMetadata, ContainerMetadata.OneShot, ContainerMetadata.Hidden

/**
 * Marks a load started because the inputs of the loader have changed: a flow
 * dependency has emitted a new value, a query has been replaced, etc. The data
 * loaded before such a load belongs to other inputs, so it can't be continued
 * by this load. A reload without this mark is a refresh of the same data: if the
 * inputs have changed anyway, data loaded by old and new inputs can be mixed.
 *
 * For example, a page loader uses it to decide whether the pages kept after a
 * failed silent reload can still be paginated.
 *
 * The library adds this mark to reloads caused by flow dependencies and by store
 * queries. Add it yourself to a reload that follows a change of any other input
 * read by the loader.
 */
public data object LoadInputsChangedMetadata : ContainerMetadata, ContainerMetadata.OneShot, ContainerMetadata.Hidden

/**
 * How many times the inputs of a loader have changed (see [LoadInputsChangedMetadata]).
 * Unlike the mark itself, the version is carried over to all subsequent reloads, so
 * a reload can find out that the inputs have changed even if the marked load has been
 * replaced before it started.
 */
internal data class LoadInputsVersionMetadata(
    val version: Long,
) : ContainerMetadata, ContainerMetadata.Hidden

internal val ContainerMetadata.inputsVersion: Long
    get() = get<LoadInputsVersionMetadata>()?.version ?: 0

public data object EmptyMetadata : ContainerMetadata {
    override fun plus(other: ContainerMetadata?): ContainerMetadata {
        return other ?: EmptyMetadata
    }
}

@PublishedApi
internal class CombinedMetadata(
    val metadataList: List<ContainerMetadata>,
) : ContainerMetadata {

    val sortedByTypeMetadata by lazy {
        metadataList.sortedBy { it::class.qualifiedName.orEmpty() }
    }

    override fun filter(predicate: (ContainerMetadata) -> Boolean): ContainerMetadata {
        return metadataList.filter(predicate).merge()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (this::class != other?.let { it::class }) return false
        other as CombinedMetadata
        return sortedByTypeMetadata == other.sortedByTypeMetadata
    }

    override fun hashCode(): Int {
        return sortedByTypeMetadata.hashCode()
    }

    override fun toString(): String {
        return "CombinedMetadata$sortedByTypeMetadata"
    }

}

private fun List<ContainerMetadata>.merge(): ContainerMetadata {
    val mergedList = asReversed()
        .distinctBy { it::class }
        .filterNot { it is EmptyMetadata }
        .asReversed()
    return if (mergedList.isEmpty()) {
        EmptyMetadata
    } else if (mergedList.size == 1) {
        mergedList.single()
    } else {
        CombinedMetadata(mergedList)
    }
}
