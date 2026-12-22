package com.elveum.container.cache

import com.elveum.container.Container
import com.elveum.container.Emitter
import com.elveum.container.LoadConfig
import com.elveum.container.factory.CoroutineScopeFactory
import com.elveum.container.successContainer
import com.elveum.container.utils.raw
import com.uandcode.flowtest.CollectStatus
import com.uandcode.flowtest.runFlowTest
import io.mockk.called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LazyCacheIntegrationTest {

    private val timeoutMillis: Long = 1000L
    private val loadDelay = 4000L

    private val key = "key"
    private val key1 = "key1"
    private val key2 = "key2"

    private lateinit var loader: CacheValueLoader<String, String>

    private lateinit var lazyCache: LazyCache<String, String>

    private lateinit var scope: TestScope

    private lateinit var coroutineScopeFactory: CoroutineScopeFactory

    @Before
    fun setUp() {
        loader = mockk()
        scope = TestScope()
        coroutineScopeFactory = CoroutineScopeFactory {
            TestScope(scope.testScheduler)
        }
        coEvery { loader.invoke(any(), any()) } coAnswers {
            delay(loadDelay)
            firstArg<Emitter<String>>().emit(expectedLoadedValue(secondArg()))
        }
        lazyCache = LazyCache.create(
            cacheTimeoutMillis = timeoutMillis,
            coroutineScopeFactory = coroutineScopeFactory,
        ) { arg ->
            loader(this, arg)
        }
    }

    @Test
    fun listen_withoutCollecting_doesNothing() {
        lazyCache.listen(key)

        coVerify(exactly = 0) {
            loader(any(), any())
        }
        assertFalse(lazyCache.hasActiveCollectors(key))
        assertEquals(0, lazyCache.getActiveCollectorsCount(key))
    }

    @Test
    fun listen_afterStartOfCollecting_startsLoadingValue() = scope.runFlowTest {
        val state = lazyCache.listen(key).startCollecting()
        runCurrent()

        coVerify(exactly = 1) {
            loader(any(), key)
        }
        assertEquals(CollectStatus.Collecting, state.collectStatus)
        assertEquals(1, state.count)
        assertEquals(Container.Pending, state.lastItem)
    }

    @Test
    fun listen_collectsLoadedValues() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))

        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        assertEquals(CollectStatus.Collecting, state.collectStatus)
        assertEquals(2, state.count)
        assertEquals(expectedContainer, state.lastItem.raw())
    }

    @Test
    fun listen_withSameArg_doesNotTriggerLoaderTwice() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))

        val state1 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(1)
        val state2 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay)

        coVerify(exactly = 1) {
            loader(any(), key)
        }
        assertEquals(CollectStatus.Collecting, state1.collectStatus)
        assertEquals(CollectStatus.Collecting, state2.collectStatus)
        assertEquals(expectedContainer, state1.lastItem.raw())
        assertEquals(expectedContainer, state2.lastItem.raw())
    }

    @Test
    fun listen_withMultipleArgs_startsMultipleLoads() = scope.runFlowTest {
        val expectedContainer1 = successContainer(expectedLoadedValue(key1))
        val expectedContainer2 = successContainer(expectedLoadedValue(key2))

        val state1 = lazyCache.listen(key1).startCollecting()
        val state2 = lazyCache.listen(key2).startCollecting()
        advanceTimeBy(loadDelay + 1)

        coVerify(exactly = 1) {
            loader(any(), key1)
        }
        coVerify(exactly = 1) {
            loader(any(), key2)
        }
        assertEquals(CollectStatus.Collecting, state1.collectStatus)
        assertEquals(CollectStatus.Collecting, state2.collectStatus)
        assertEquals(expectedContainer1, state1.lastItem.raw())
        assertEquals(expectedContainer2, state2.lastItem.raw())
    }

    @Test
    fun listen_afterStopOfCollecting_cancelsCurrentLoad() = scope.runFlowTest {
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay) // almost loaded

        state.cancel() // unsubscribing should cancel the load
        advanceTimeBy(1) // try to finish the load, but is should be already cancelled

        // results should not be delivered as the load has been cancelled
        assertEquals(Container.Pending, state.lastItem)
    }

    @Test
    fun listen_withinTimeout_holdsCachedValue() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))
        val state1 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        state1.cancel()

        advanceTimeBy(timeoutMillis) // almost expired
        val state2 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(1)
        assertEquals(expectedContainer, state2.lastItem.raw())
        coVerify(exactly = 1) {
            loader(any(), key)
        }
    }

    @Test
    fun listen_afterTimeout_startsNewLoad() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))
        val state1 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        state1.cancel()

        advanceTimeBy(timeoutMillis + 1) // expired
        val state2 = lazyCache.listen(key).startCollecting()
        advanceTimeBy(1)
        assertEquals(Container.Pending, state2.lastItem)
        advanceTimeBy(loadDelay)
        assertEquals(expectedContainer, state2.lastItem.raw())
        coVerify(exactly = 2) {
            loader(any(), key)
        }
    }

    @Test
    fun listen_countsTimeoutSeparatelyForEachArg() = scope.runFlowTest {
        val expectedContainer2 = successContainer(expectedLoadedValue(key2))
        val state1 = lazyCache.listen(key1).startCollecting()
        val state2 = lazyCache.listen(key2).startCollecting()
        advanceTimeBy(loadDelay + 1) // force load all values

        state1.cancel()
        advanceTimeBy(timeoutMillis) // almost expired cache of the first key
        state2.cancel()

        advanceTimeBy(1) // now cache is expired for the first key, but the second isn't
        val collectedItems1 = lazyCache.listen(key1).startCollecting().collectedItems
        val collectedItems2 = lazyCache.listen(key2).startCollecting().collectedItems
        assertEquals(Container.Pending, collectedItems1.last().raw())
        assertEquals(expectedContainer2, collectedItems2.last().raw())
    }

    @Test
    fun listen_withFailedLoad_emitsErrorStatusAndContinuesListening() = scope.runFlowTest {
        val expectedException = IllegalStateException("Oops")
        coEvery { loader.invoke(any(), any()) } coAnswers {
            delay(loadDelay)
            throw expectedException
        }

        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        val errorContainer = state.lastItem as Container.Error
        assertSame(expectedException, errorContainer.exception)
        assertEquals(CollectStatus.Collecting, state.collectStatus)
    }

    @Test
    fun get_withoutActiveCollectors_returnsPending() {
        assertEquals(Container.Pending, lazyCache.get(key))
    }

    @Test
    fun get_withActiveCollector_returnsLatestValue() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))
        lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        val result = lazyCache.get(key)

        assertEquals(expectedContainer, result.raw())
    }

    @Test
    fun get_afterCacheExpiration_returnsPendingStatus() = scope.runFlowTest {
        val expectedContainer = successContainer(expectedLoadedValue(key))
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        state.cancel()
        advanceTimeBy(timeoutMillis) // almost expired
        val result1 = lazyCache.get(key)
        advanceTimeBy(1) // now expired
        val result2 = lazyCache.get(key)

        assertEquals(expectedContainer, result1.raw())
        assertEquals(Container.Pending, result2)
    }

    @Test
    fun get_withMultipleArgs_returnsDifferentResults() = scope.runFlowTest {
        val expectedContainer1 = successContainer(expectedLoadedValue(key1))
        val expectedContainer2 = successContainer(expectedLoadedValue(key2))
        lazyCache.listen(key1).startCollecting()
        lazyCache.listen(key2).startCollecting()
        advanceTimeBy(loadDelay + 1)

        val result1 = lazyCache.get(key1)
        val result2 = lazyCache.get(key2)

        assertEquals(expectedContainer1, result1.raw())
        assertEquals(expectedContainer2, result2.raw())
    }

    @Test
    fun getActiveCollectorsCount_returnsOnlyActualCollectorsCount() = scope.runFlowTest {
        val flow = lazyCache.listen(key)
        assertEquals(0, lazyCache.getActiveCollectorsCount(key))

        val state1 = flow.startCollecting()
        assertEquals(1, lazyCache.getActiveCollectorsCount(key))

        val state2 = flow.startCollecting()
        assertEquals(2, lazyCache.getActiveCollectorsCount(key))

        state1.cancel()
        assertEquals(1, lazyCache.getActiveCollectorsCount(key))

        state2.cancel()
        assertEquals(0, lazyCache.getActiveCollectorsCount(key))
    }

    @Test
    fun getActiveCollectorsCount_countsSeparatelyForEachArg() = scope.runFlowTest {
        val flow1 = lazyCache.listen(key1)
        val flow2 = lazyCache.listen(key2)
        assertEquals(0, lazyCache.getActiveCollectorsCount(key1))
        assertEquals(0, lazyCache.getActiveCollectorsCount(key2))

        val state1 = flow1.startCollecting()
        assertEquals(1, lazyCache.getActiveCollectorsCount(key1))
        assertEquals(0, lazyCache.getActiveCollectorsCount(key2))

        val state2 = flow2.startCollecting()
        assertEquals(1, lazyCache.getActiveCollectorsCount(key1))
        assertEquals(1, lazyCache.getActiveCollectorsCount(key2))

        state2.cancel()
        assertEquals(1, lazyCache.getActiveCollectorsCount(key1))
        assertEquals(0, lazyCache.getActiveCollectorsCount(key2))

        state1.cancel()
        assertEquals(0, lazyCache.getActiveCollectorsCount(key1))
        assertEquals(0, lazyCache.getActiveCollectorsCount(key2))
    }

    @Test
    fun hasActiveCollectors_withZeroCollectors_returnsFalse() {
        assertFalse(lazyCache.hasActiveCollectors(key))
    }

    @Test
    fun hasActiveCollectors_withAtLeastOneCollector_returnsTrue() = scope.runFlowTest {
        val state = lazyCache.listen(key).startCollecting()
        assertTrue(lazyCache.hasActiveCollectors(key))

        state.cancel()
        assertFalse(lazyCache.hasActiveCollectors(key))
    }

    @Test
    fun reload_withoutSilentFlag_emitsPendingAndSuccessStatuses() = scope.runFlowTest {
        mockLoaderReturningDifferentResults()
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        lazyCache.reload(key, config = LoadConfig.Normal)

        advanceTimeBy(1)
        assertEquals(Container.Pending, state.lastItem.raw())
        advanceTimeBy(loadDelay)
        assertEquals(successContainer(expectedLoadedValue(key, 2)), state.lastItem.raw())
    }

    @Test
    fun reload_withSilentFlag_emitsOnlySuccessStatus() = scope.runFlowTest {
        mockLoaderReturningDifferentResults()
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        lazyCache.reload(key, config = LoadConfig.SilentLoading)

        advanceTimeBy(1)
        assertEquals(successContainer(expectedLoadedValue(key, 1)), state.lastItem.raw())
        advanceTimeBy(loadDelay)
        assertEquals(successContainer(expectedLoadedValue(key, 2)), state.lastItem.raw())
    }

    @Test
    fun reload_withoutActiveCollectors_doesNothing() = scope.runFlowTest {
        lazyCache.reload(key, config = LoadConfig.Normal)
        advanceTimeBy(loadDelay + 1)

        verify {
            loader wasNot called
        }
    }

    @Test
    fun reload_withExpiredCollector_doesNothing() = scope.runFlowTest {
        mockLoaderReturningDifferentResults()
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        state.cancel()
        advanceTimeBy(timeoutMillis + 1)
        lazyCache.reload(key, config = LoadConfig.Normal)
        advanceTimeBy(loadDelay + 1)

        coVerify(exactly = 1) { // loader should not be executed twice
            loader(any(), any())
        }
    }

    @Test
    fun reload_returnsFlowIndicatingCurrentStatus() = scope.runFlowTest {
        mockLoaderReturningDifferentResults()
        lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        val state = lazyCache.reload(key, config = LoadConfig.Normal).startCollecting()

        advanceTimeBy(1)
        assertFalse(state.hasItems)

        advanceTimeBy(loadDelay)
        assertEquals(expectedLoadedValue(key, 2), state.lastItem)
        assertEquals(CollectStatus.Completed, state.collectStatus)
    }

    @Test
    fun reload_withFailedLoad_returnsFlowEmittingError() = scope.runFlowTest {
        val expectedException = IllegalStateException("Oops")
        var isError = false
        coEvery { loader.invoke(any(), any()) } coAnswers {
            delay(loadDelay)
            if (isError) {
                isError = true
                firstArg<Emitter<String>>().emit(expectedLoadedValue(secondArg()))
            } else {
                throw expectedException
            }
        }
        lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        val flow = lazyCache.reload(key)
        val state1 = flow.startCollecting()

        // initial state
        assertFalse(state1.hasItems)
        assertEquals(CollectStatus.Collecting, state1.collectStatus)
        // assert error
        advanceTimeBy(loadDelay + 1)
        val jobStatus1 = state1.collectStatus as CollectStatus.Failed
        val exception1 = jobStatus1.exception as IllegalStateException
        assertEquals(expectedException.message, exception1.message)
        // assert error if the same flow is collected again
        val state2 = flow.startCollecting()
        val jobStatus2 = state2.collectStatus as CollectStatus.Failed
        val exception2 = jobStatus2.exception as IllegalStateException
        assertEquals(expectedException.message, exception2.message)
    }

    @Test
    fun updateWith_withoutActiveCollector_doesNothing() = scope.runFlowTest {
        lazyCache.listen(key)

        lazyCache.updateWith(key, successContainer("123"))
        advanceTimeBy(loadDelay + 1)

        assertEquals(Container.Pending, lazyCache.get(key))
    }

    @Test
    fun updateWith_withActiveCollector_replacesLastValue() = scope.runFlowTest {
        val expectedContainer = successContainer("hello")
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        lazyCache.updateWith(key, expectedContainer)

        assertEquals(
            listOf(Container.Pending, successContainer(expectedLoadedValue(key)), expectedContainer),
            state.collectedItems.raw(),
        )
        assertEquals(expectedContainer, lazyCache.get(key).raw())
    }

    @Test
    fun updateWith_withActiveCollectorAndLoader_cancelsLoaderAndReplacesValue() = scope.runFlowTest {
        val expectedContainer = successContainer("hello")
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay) // almost loaded

        lazyCache.updateWith(key, expectedContainer)
        advanceTimeBy(loadDelay * 2)

        assertEquals(
            listOf(Container.Pending, expectedContainer),
            state.collectedItems.raw(),
        )
        assertEquals(expectedContainer, lazyCache.get(key).raw())
    }

    @Test
    fun updateWith_afterExpiredCache_doesNothing() = scope.runFlowTest {
        val state = lazyCache.listen(key).startCollecting()
        advanceTimeBy(loadDelay + 1)

        state.cancel()
        advanceTimeBy(timeoutMillis + 1)
        lazyCache.updateWith(key, successContainer("123"))

        assertEquals(Container.Pending, lazyCache.get(key))
    }

    @Test
    fun whenActive_executesBlockOnLaunchAndCancelsAfterTimeout() = scope.runFlowTest {
        var job: Job? = null
        var rootJobRunning = false
        lazyCache
            .whenActive {
                rootJobRunning = true
                try {
                    job = launch { awaitCancellation() }
                    awaitCancellation()
                } finally {
                    rootJobRunning = false
                }
            }

        // get flow does not execute whenActive block:
        val flow = lazyCache.listen("1")
        runCurrent()
        assertNull(job)
        assertFalse(rootJobRunning)

        // start collecting -> executes whenActive block:
        val collector = flow.startCollecting()
        runCurrent()
        assertNotNull(job)
        assertTrue(job!!.isActive)
        assertTrue(rootJobRunning)

        // cancel collecting -> does not stop whenActive block before timeout:
        collector.cancel()
        advanceTimeBy(timeoutMillis - 1)
        assertFalse(job.isCancelled)
        assertTrue(rootJobRunning)

        // after timeout - the block is cancelled:
        advanceTimeBy(2)
        assertTrue(job.isCancelled)
        assertFalse(rootJobRunning)
    }

    @Test
    fun recordsLeftAtDifferentMoments_areAllRemovedAfterTimeout() = scope.runFlowTest {
        val collector1 = lazyCache.listen(key1).startCollecting()
        val collector2 = lazyCache.listen(key2).startCollecting()
        runCurrent()

        collector1.cancel()
        advanceTimeBy(timeoutMillis / 2)
        collector2.cancel()
        // the first record is removed, the second one is kept until its own timeout
        advanceTimeBy(timeoutMillis / 2 + 1)
        assertEquals(setOf(key2), lazyCache.spyOnArgs().value)
        advanceTimeBy(timeoutMillis / 2)

        assertEquals(emptySet<String>(), lazyCache.spyOnArgs().value)
    }

    @Test
    fun whenActive_cancelsBlockWhenLastRecordIsRemoved() = scope.runFlowTest {
        var isBlockRunning = false
        lazyCache.whenActive {
            isBlockRunning = true
            try {
                awaitCancellation()
            } finally {
                isBlockRunning = false
            }
        }
        val collector1 = lazyCache.listen(key1).startCollecting()
        val collector2 = lazyCache.listen(key2).startCollecting()
        runCurrent()

        collector1.cancel()
        advanceTimeBy(timeoutMillis / 2)
        collector2.cancel()
        advanceTimeBy(timeoutMillis / 2 + 1)
        assertTrue(isBlockRunning)
        advanceTimeBy(timeoutMillis / 2)

        assertFalse(isBlockRunning)
    }

    @Test
    fun whenActive_executedOncePerSession() = scope.runFlowTest {
        var execCount = 0
        lazyCache.whenActive { execCount++ }

        // run 2 collectors:
        val collector1 = lazyCache.listen("1").startCollecting()
        runCurrent()
        val collector2 = lazyCache.listen("2").startCollecting()
        runCurrent()
        // block executed only once:
        assertEquals(1, execCount)

        // cancel 1 collector, add third collector -> still 1 execution
        collector1.cancel()
        advanceTimeBy(timeoutMillis + 1)
        val collector3 = lazyCache.listen("3").startCollecting()
        runCurrent()
        assertEquals(1, execCount)

        // cancel all collectors, then add fresh collector -> 2nd execution
        collector2.cancel()
        collector3.cancel()
        advanceTimeBy(timeoutMillis + 1)
        lazyCache.listen("4").startCollecting()
        runCurrent()
        assertEquals(2, execCount)
    }

    private fun mockLoaderReturningDifferentResults() {
        var count = 0
        coEvery { loader.invoke(any(), any()) } coAnswers {
            delay(loadDelay)
            firstArg<Emitter<String>>().emit(expectedLoadedValue(secondArg(), ++count))
        }
    }

    private fun expectedLoadedValue(key: String, executionNumber: Int) = "loaded-$key-$executionNumber"

    private fun expectedLoadedValue(key: String) = "loaded-$key"
}