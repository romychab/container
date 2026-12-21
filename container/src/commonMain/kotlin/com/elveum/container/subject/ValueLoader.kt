package com.elveum.container.subject

import com.elveum.container.Container
import com.elveum.container.Emitter
import com.elveum.container.StatefulEmitter
import com.elveum.container.subject.transformation.LoaderDecorator
import com.elveum.container.subject.transformation.internal.executeOn

/**
 * Loader function for [LazyFlowSubject] which can emit loaded values.
 */
public fun interface ValueLoader<T> {

    /**
     * The body of value loader which can emit new items at any time
     * during the load.
     */
    public suspend operator fun Emitter<T>.invoke()
}

/**
 * Loader function that can manage the full cycle of loading, including
 * manual emitting of the current load state, multiple loads, retain any manual state
 * across multiple loadings, etc.
 */
public interface StatefulValueLoader<T> : ValueLoader<T> {

    public suspend fun StatefulEmitter<T>.statefulInvoke(decorator: LoaderDecorator)

    /**
     * Called when a value is assigned from outside (e.g. `updateWith`) on top of
     * the value loaded by this loader. Return another container instance to tell
     * that the loader has taken the value and handles it on its own; return the same
     * instance to let the value be assigned as usual. In the latter case the assigned
     * value is not a value of this loader anymore, so the next values assigned from
     * outside are not passed to it until its next load.
     *
     * A loaded value taken by the loader during its load is kept when the load
     * completes: it is not replaced by the last value the loader has emitted.
     *
     * It is also called with [Container.Pending] when the cache timeout expires: the
     * current value (loaded by this loader or not, updated from outside or not) is
     * dropped, and a running load is cancelled. The returned value and an exception
     * thrown by this call are ignored then.
     */
    public fun intercept(container: Container<T>): Container<T> = container

    public companion object {
        internal fun <T> wrap(valueLoader: ValueLoader<T>): StatefulValueLoader<T> {
            return valueLoader as? StatefulValueLoader<T>
                ?: StatefulValueLoaderImpl(valueLoader)
        }
    }
}

internal class StatefulValueLoaderImpl<T>(
    private val origin: ValueLoader<T>
) : StatefulValueLoader<T>, ValueLoader<T> by origin {

    override suspend fun StatefulEmitter<T>.statefulInvoke(decorator: LoaderDecorator) {
        decorator.executeOn(emitter = this) { invoke() }
    }

}
