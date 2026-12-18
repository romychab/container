package com.elveum.container

public interface StatefulEmitter<T> : Emitter<T> {

    public val loadConfig: LoadConfig

    public val hasEmittedValues: Boolean

    public suspend fun emitPendingState()

    public suspend fun emitCompletedState()

    public suspend fun emitFailureState(exception: Exception)

    /**
     * Report a failed load that keeps the previously loaded value, without finishing
     * the load.
     *
     * It works only if the load config keeps the loaded value on errors
     * ([LoadConfig.isSilentErrorsEnabled]) and there is a loaded value to keep. In that
     * case the failure is reported the same way as [emitFailureState] reports it: the
     * kept value is emitted with [BackgroundLoadState.Error], and the flow of the load
     * fails with the [exception]. The load itself goes on: the loader may emit new values
     * and it still has to finish the load by calling [emitCompletedState],
     * [emitFailureState] or [terminateWith].
     *
     * Values emitted after this call replace the kept one as usual, including its
     * background state: the loader has to attach [BackgroundLoadMetadata] to them if
     * the failure must stay visible.
     *
     * @return the kept container, or `null` if the failure can't be reported this way:
     *   the load config does not keep values on errors, there is no loaded value, a flow
     *   dependency of the load has changed, the load is already finished, or the
     *   [exception] is a cancellation. In that case nothing is emitted, and the failure
     *   must be reported by [emitFailureState]. The default implementation always
     *   returns `null`.
     */
    public suspend fun emitSilentFailureState(exception: Exception): Container.Success<T>? = null

    public suspend fun terminateWith(
        container: Container<T>,
        metadata: ContainerMetadata = EmptyMetadata,
    )

}
