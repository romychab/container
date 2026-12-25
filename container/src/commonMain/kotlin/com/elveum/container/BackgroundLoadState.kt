package com.elveum.container

import androidx.compose.runtime.Immutable
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * The background load state that can be observed via
 * container's metadata.
 */
@Immutable
public sealed class BackgroundLoadState {

    /**
     * No active pending background loads.
     */
    public data object Idle : BackgroundLoadState()

    /**
     * New data is being loaded right now in background.
     */
    public data object Loading : BackgroundLoadState()

    /**
     * The previous background load has been failed.
     *
     * The same instance stays attached to the cached value until the next load or update,
     * so it is delivered again to new collectors, for example after a screen rotation or
     * after reopening the screen. Use [handleErrorOnce] for one-time messages.
     */
    public data class Error(
        val exception: Exception
    ) : BackgroundLoadState() {

        // Not a part of the observable state: it does not affect equals() and hashCode()
        private val isHandled = AtomicBoolean(false)

        /**
         * Execute the [block] only if this error has not been handled yet. Use it for
         * one-time messages, such as toasts and snackbars:
         *
         * ```
         * LaunchedEffect(backgroundLoadState) {
         *     backgroundLoadState.handleErrorOnce { exception ->
         *         snackbarHostState.showSnackbar(exception.message ?: "Failed to refresh")
         *     }
         * }
         * ```
         *
         * - The error is handled once per instance, and not once per collector: if several
         *   collectors observe the same data, only the first one executes the [block].
         * - The error is marked as handled before the [block] is executed. It is not handled
         *   again if the [block] fails or is cancelled.
         * - An instance created by `copy()` is not handled, even if the origin one is.
         */
        public inline fun handleErrorOnce(block: (Exception) -> Unit) {
            if (markAsHandled()) block(exception)
        }

        /**
         * @return true if the error has not been handled before this call
         */
        @PublishedApi
        internal fun markAsHandled(): Boolean = isHandled.compareAndSet(false, true)

    }

}

/**
 * Execute the [block] if this state is [BackgroundLoadState.Error] which has not been
 * handled yet. Do nothing for other states.
 *
 * @see BackgroundLoadState.Error.handleErrorOnce
 */
public inline fun BackgroundLoadState.handleErrorOnce(
    block: (Exception) -> Unit
) {
    (this as? BackgroundLoadState.Error)?.handleErrorOnce(block)
}
