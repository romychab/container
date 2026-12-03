package com.elveum.store.stores.base

/**
 * Defines which query stays current when the load started by `submitQuery` fails.
 *
 * The strategy is applied only when the load throws (not when it is cancelled), and
 * only if the failed query is still the current one: a query submitted while the load
 * was running is never overwritten. Applying a strategy never starts a new load - the
 * new current query is used by the next reload (invalidation, load request change, etc.).
 * The exception is still rethrown from `submitQuery`.
 *
 * Useful together with `keepContentOnQueryAndError()`: the observers keep showing the
 * content of the previous query, so the current query can be made to match it.
 */
public sealed interface QueryFailureStrategy<out Q> {

    /**
     * The failed query stays current; the next reload retries it. The default behavior.
     */
    public data object KeepFailed : QueryFailureStrategy<Nothing>

    /**
     * Restore the query that was current when `submitQuery` was called. With a query debounce,
     * that may be a query submitted just before and superseded, so never loaded.
     */
    public data object RestorePrevious : QueryFailureStrategy<Nothing>

    /**
     * Replace the failed query with [query], e.g. to clear a rejected password.
     */
    public data class Replace<out Q>(val query: Q) : QueryFailureStrategy<Q>

    /**
     * Choose the query that becomes current, e.g. depending on the type of the error.
     * Return [QueryFailure.failedQuery] to keep it, or [QueryFailure.previousQuery] to restore it.
     */
    public class Custom<Q>(
        public val resolve: (QueryFailure<Q>) -> Q,
    ) : QueryFailureStrategy<Q>

}

/**
 * Describes a failed load started by `submitQuery`.
 *
 * @param Q the type representing the query.
 * @property failedQuery the submitted query whose load failed.
 * @property previousQuery the query that was current when `submitQuery` was called.
 * @property exception the exception the load failed with.
 */
public data class QueryFailure<out Q>(
    val failedQuery: Q,
    val previousQuery: Q,
    val exception: Throwable,
)
