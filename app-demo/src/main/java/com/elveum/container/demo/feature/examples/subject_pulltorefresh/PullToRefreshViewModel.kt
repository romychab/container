package com.elveum.container.demo.feature.examples.subject_pulltorefresh

import com.elveum.container.Container
import com.elveum.container.demo.errors.ErrorFlagRepository
import com.elveum.container.demo.feature.examples.reducer_owner.AbstractViewModel
import com.elveum.container.demo.feature.examples.subject_pulltorefresh.CatsRepository.Cat
import com.elveum.container.reducer.ContainerReducer
import com.elveum.container.reducer.containerToReducer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class PullToRefreshViewModel @Inject constructor(
    repository: CatsRepository,
    private val errorFlagRepository: ErrorFlagRepository,
) : AbstractViewModel() {

    private val reducer: ContainerReducer<State> = repository
        .getCats()
        .containerToReducer(
            initialState = ::State,
            nextState = State::copy,
        )

    val stateFlow: StateFlow<Container<State>> = reducer.stateFlow

    val isErrorFlagEnabledFlow: StateFlow<Boolean> = errorFlagRepository.getErrorFlag()

    fun toggleErrorFlag() {
        errorFlagRepository.toggle()
    }

    data class State(
        val cats: List<Cat>,
    )

}
