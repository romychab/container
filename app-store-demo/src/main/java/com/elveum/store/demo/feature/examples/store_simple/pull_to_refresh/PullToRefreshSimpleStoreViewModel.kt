package com.elveum.store.demo.feature.examples.store_simple.pull_to_refresh

import androidx.lifecycle.viewModelScope
import com.elveum.container.handleErrorOnce
import com.elveum.container.reducer.stateIn
import com.elveum.store.demo.effects.Toaster
import com.elveum.store.demo.errors.ErrorFlagRepository
import com.elveum.store.demo.ui.AbstractViewModel
import com.elveum.store.load.StoreResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import javax.inject.Inject

@HiltViewModel
class PullToRefreshSimpleStoreViewModel @Inject constructor(
    repository: CatsRepository,
    private val errorFlagRepository: ErrorFlagRepository,
    private val toaster: Toaster,
) : AbstractViewModel() {

    val stateFlow = combine(
        repository.getCats(),
        errorFlagRepository.getErrorFlag(),
        ::State,
    ).stateIn(State())

    init {
        showRefreshErrors()
    }

    fun toggleErrors() {
        errorFlagRepository.toggleErrorFlag()
    }

    /**
     * A failed refresh keeps the loaded cats on the screen, and the failure is reported
     * via [StoreResult.backgroundLoadState]. The failed state is cached
     * along with the cats, so [handleErrorOnce] prevents the same error from being displayed
     * again when the screen is closed and quickly reopened.
     */
    private fun showRefreshErrors() {
        stateFlow
            .map { it.catsResult.backgroundLoadState }
            .distinctUntilChanged()
            .onEach { state ->
                state.handleErrorOnce { exception -> toaster.toast(exception.message) }
            }
            .launchIn(viewModelScope)
    }

    data class State(
        val catsResult: StoreResult<List<CatsRepository.Cat>> = StoreResult.Loading,
        val isErrorsEnabled: Boolean = false,
    )

}
