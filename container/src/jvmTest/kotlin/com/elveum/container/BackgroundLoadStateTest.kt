package com.elveum.container

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class BackgroundLoadStateTest {

    private val exception = IllegalStateException("test")

    @Test
    fun handleErrorOnce_forError_executesBlockOnlyOnce() {
        val state: BackgroundLoadState = BackgroundLoadState.Error(exception)
        val handled = mutableListOf<Exception>()

        state.handleErrorOnce { handled += it }
        state.handleErrorOnce { handled += it }

        assertEquals(listOf<Exception>(exception), handled)
    }

    @Test
    fun handleErrorOnce_forOtherStates_doesNothing() {
        var callCount = 0

        BackgroundLoadState.Idle.handleErrorOnce { callCount++ }
        BackgroundLoadState.Loading.handleErrorOnce { callCount++ }

        assertEquals(0, callCount)
    }

    @Test
    fun handleErrorOnce_withFailedBlock_doesNotExecuteBlockAgain() {
        val state = BackgroundLoadState.Error(exception)
        var callCount = 0

        runCatching {
            state.handleErrorOnce {
                callCount++
                error("failed block")
            }
        }
        state.handleErrorOnce { callCount++ }

        assertEquals(1, callCount)
    }

    @Test
    fun handleErrorOnce_doesNotAffectEquality() {
        val handledState = BackgroundLoadState.Error(exception)
        handledState.handleErrorOnce { }

        assertEquals(BackgroundLoadState.Error(exception), handledState)
        assertEquals(BackgroundLoadState.Error(exception).hashCode(), handledState.hashCode())
    }

    @Test
    fun handleErrorOnce_withConcurrentCalls_executesBlockOnlyOnce() {
        val threadCount = 8
        repeat(200) {
            val state = BackgroundLoadState.Error(exception)
            val callCount = AtomicInteger()
            val barrier = CyclicBarrier(threadCount)

            List(threadCount) {
                thread {
                    barrier.await()
                    state.handleErrorOnce { callCount.incrementAndGet() }
                }
            }.forEach(Thread::join)

            assertEquals(1, callCount.get())
        }
    }

}
