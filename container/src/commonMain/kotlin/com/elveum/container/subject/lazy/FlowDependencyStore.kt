package com.elveum.container.subject.lazy

import com.elveum.container.Container
import com.elveum.container.FlowComposer
import com.elveum.container.LoadConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

internal interface FlowDependencyStore {

    fun initialize(
        scope: CoroutineScope,
        recomposeFunction: RecomposeFunction,
    )

    fun begin(reloadDependencies: Boolean)

    suspend fun <R> dependsOn(
        key: Any,
        vararg keys: Any,
        flow: () -> Flow<Container<R>>,
    ): R

    fun end()

    fun shutdown()

    /**
     * Whether a dependency has a new value which is not yet handled by the reload
     * the store requests for it.
     */
    fun hasChangedDependencies(): Boolean

    fun interface RecomposeFunction {
        fun execute(config: FlowComposer.Config)
    }
}
