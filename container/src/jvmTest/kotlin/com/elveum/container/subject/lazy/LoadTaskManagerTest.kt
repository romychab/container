@file:OptIn(ExperimentalCoroutinesApi::class)

package com.elveum.container.subject.lazy

import com.elveum.container.Container
import com.elveum.container.LoadTrigger
import com.elveum.container.LoadTriggerMetadata
import com.elveum.container.get
import com.elveum.container.getOrNull
import com.elveum.container.map
import com.elveum.container.pendingContainer
import com.elveum.container.subject.ValueLoader
import com.elveum.container.successContainer
import io.mockk.MockKAnnotations
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoadTaskManagerTest {

    @RelaxedMockK
    private lateinit var flowDependencyStore: FlowDependencyStore

    private lateinit var loadTaskManager: LoadTaskManager<String>

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        loadTaskManager = LoadTaskManager()
    }

    @Test
    fun listen_holdsPendingStatusByDefault() {
        assertEquals(Container.Pending, loadTaskManager.listen().value)
    }

    @Test
    fun getLastRealLoader_returnsValueLoader() = runTest {
        val loadTask = spyk(MockLoadTask(this))
        val expectedValueLoader = mockk<ValueLoader<String>>()
        every { loadTask.lastRealLoader } returns expectedValueLoader
        loadTaskManager.submitNewLoadTask(loadTask)

        val valueLoader = loadTaskManager.getLastLoadTask().lastRealLoader
        assertSame(expectedValueLoader, valueLoader)
    }

    @Test
    fun submitLoadTask_withoutListeners_doesNotStartLoading() = runTest {
        val loadTask = spyk(MockLoadTask(this))

        loadTaskManager.submitNewLoadTask(loadTask)
        runCurrent()

        verify(exactly = 0) {
            loadTask.execute(any())
        }
    }

    @Test
    fun submitLoadTask_startsLoadingWhenFirstListenerSubscribed() = runTest {
        val loadTask = spyk(MockLoadTask(this))

        loadTaskManager.submitNewLoadTask(loadTask)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        runCurrent()

        verify(exactly = 1) {
            loadTask.execute(any())
        }
    }

    @Test
    fun submitLoadTask_startsLoadingImmediately_ifListenerAlreadySubscribed() = runTest {
        val loadTask = spyk(MockLoadTask(this))

        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)
        runCurrent()

        verify(exactly = 1) {
            loadTask.execute(any())
        }
    }

    @Test
    fun submitLoadTask_cancelsPreviousTaskAndExecutesNewTask() = runTest {
        val loadTask1 = spyk(MockLoadTask(this))
        val loadTask2 = spyk(MockLoadTask(this))
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)

        loadTaskManager.submitNewLoadTask(loadTask1)
        loadTaskManager.submitNewLoadTask(loadTask2)
        advanceTimeBy(1)

        verify(exactly = 1) {
            loadTask1.cancel(any())
            loadTask2.execute(any())
        }
    }

    @Test
    fun submitRestoreLoadTask_updatesValueImmediately() = runTest {
        val loadTask = MockLoadTask(this, initialContainer = successContainer("123"))
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)

        loadTaskManager.submitNewLoadTask(loadTask)
        advanceTimeBy(1)

        assertEquals(
            successContainer("123"),
            loadTaskManager.listen().value
        )
    }

    @Test
    fun submitRestoreLoadTask_withoutListeners_doesNotUpdateValueImmediately() = runTest {
        val loadTask = MockLoadTask(this, initialContainer = successContainer("123"))

        loadTaskManager.submitNewLoadTask(loadTask)
        advanceTimeBy(1)

        assertEquals(
            Container.Pending,
            loadTaskManager.listen().value
        )
    }

    @Test
    fun startProcessingLoads_updatesOutputFlow() = runTest {
        val loadTask = MockLoadTask(this)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)
        runCurrent()

        loadTask.controller.start()

        loadTask.controller.emit(successContainer("1"))
        assertEquals(successContainer("1"), loadTaskManager.listen().value)

        loadTask.controller.emit(successContainer("2"))
        assertEquals(successContainer("2"), loadTaskManager.listen().value)
    }

    @Test
    fun startProcessingLoads_doesNotEmitValues_forCancelledTask() = runTest {
        val loadTask1 = MockLoadTask(this)
        val loadTask2 = MockLoadTask(this)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)

        loadTaskManager.submitNewLoadTask(loadTask1)
        loadTask1.controller.start()
        loadTaskManager.submitNewLoadTask(loadTask2)
        loadTask2.controller.start()
        advanceTimeBy(1)

        loadTask1.controller.emit(successContainer("1"))
        assertEquals(Container.Pending, loadTaskManager.listen().value)

        loadTask2.controller.emit(successContainer("2"))
        assertEquals(successContainer("2"), loadTaskManager.listen().value)
    }

    @Test
    fun cancelProcessingLoads_stopsEmittingItems() = runTest {
        val loadTask = MockLoadTask(this)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)

        loadTaskManager.cancelProcessingLoads()
        advanceTimeBy(1)

        loadTask.controller.emit(successContainer("1"))
        assertEquals(Container.Pending, loadTaskManager.listen().value)
    }

    @Test
    fun cancelProcessingLoads_setsPendingStatus() = runTest {
        val loadTask = MockLoadTask(this)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)

        loadTask.controller.start()
        loadTask.controller.emit(successContainer("1"))
        assertEquals(successContainer("1"), loadTaskManager.listen().value)
        loadTaskManager.cancelProcessingLoads()
        advanceTimeBy(1)

        assertEquals(Container.Pending, loadTaskManager.listen().value)
    }


    @Test
    fun cancelProcessingLoads_cancelsTask() = runTest {
        val loadTask = spyk(MockLoadTask(this))
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)

        loadTaskManager.cancelProcessingLoads()
        advanceTimeBy(1)

        verify(exactly = 1) {
            loadTask.cancel(any())
        }
    }

    @Test
    fun cancelProcessingLoads_callsRestoreLoadTaskWithCacheExpiredTriggerMetadata() = runTest {
        val loadTask = spyk(MockLoadTask(this))
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)

        loadTaskManager.cancelProcessingLoads()
        advanceTimeBy(1)

        verify(exactly = 1) {
            loadTask.restoreLoadTask(match { metadata ->
                metadata.get<LoadTriggerMetadata>()?.loadTrigger == LoadTrigger.CacheExpired
            })
        }
    }

    @Test
    fun startProcessingLoads_afterCancellation_executesLastLoadTask() = runTest {
        val loadTask1 = MockLoadTask(this)
        val loadTask2 = MockLoadTask(this)
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)

        loadTaskManager.submitNewLoadTask(loadTask1)
        loadTask1.controller.start()
        loadTaskManager.submitNewLoadTask(loadTask2)
        loadTask2.controller.start()
        loadTaskManager.cancelProcessingLoads()
        loadTask1.controller.reset()
        loadTask2.controller.reset()
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTask1.controller.start()
        loadTask2.controller.start()
        advanceTimeBy(1)

        loadTask1.controller.emit(successContainer("1"))
        assertEquals(Container.Pending, loadTaskManager.listen().value)

        loadTask2.controller.emit(successContainer("2"))
        assertEquals(successContainer("2"), loadTaskManager.listen().value)
    }

    @Test
    fun interceptByLoader_withInterceptedUpdatedValue_changesOutput() = runTest {
        val loadTask = MockLoadTask(this)
        val controller = loadTask.controller
        loadTaskManager.submitNewLoadTask(loadTask)
        controller.mockIntercept { container -> container.map { "$it-updated" } }

        val result = loadTaskManager.interceptByLoader(successContainer("1"))

        assertEquals("1-updated", loadTaskManager.listen().value.getOrNull())
        assertTrue(result)
    }

    @Test
    fun interceptByLoader_withInterceptedNonUpdatedValue_doesNothing() = runTest {
        val loadTask = MockLoadTask(this)
        val controller = loadTask.controller
        loadTaskManager.submitNewLoadTask(loadTask)
        controller.mockIntercept { container -> container }

        val result = loadTaskManager.interceptByLoader(successContainer("1"))

        assertEquals(pendingContainer(), loadTaskManager.listen().value)
        assertFalse(result)
    }

    @Test
    fun currentContainer_returnsLastEmission_beforeItReachesOutput() = runTest {
        val loadTask = MockLoadTask(this)
        val executeParams = startLoadTask(loadTask)

        executeParams.onEmit(successContainer("1"))

        assertEquals(pendingContainer(), loadTaskManager.listen().value)
        assertEquals(successContainer("1"), executeParams.currentContainer())
    }

    @Test
    fun currentContainer_afterInterceptByLoader_returnsInterceptedValue() = runTest {
        val loadTask = MockLoadTask(this)
        val executeParams = startLoadTask(loadTask)
        loadTask.controller.mockIntercept { container -> container.map { "$it-updated" } }

        executeParams.onEmit(successContainer("1"))
        loadTaskManager.interceptByLoader(successContainer("2"))

        assertEquals(successContainer("2-updated"), executeParams.currentContainer())
    }

    @Test
    fun currentContainer_ignoresEmissionsOfReplacedTask() = runTest {
        val loadTask1 = MockLoadTask(this)
        val executeParams1 = startLoadTask(loadTask1)
        val loadTask2 = MockLoadTask(this, initialContainer = successContainer("initial"))
        loadTaskManager.submitNewLoadTask(loadTask2)
        runCurrent()
        loadTask2.controller.start()
        runCurrent()
        val executeParams2 = loadTask2.controller.executeParams!!

        executeParams1.onEmit(successContainer("old"))

        assertEquals(successContainer("initial"), executeParams2.currentContainer())
        assertEquals(successContainer("initial"), executeParams1.currentContainer())
    }

    private fun kotlinx.coroutines.test.TestScope.startLoadTask(
        loadTask: MockLoadTask,
    ): LoadTask.ExecuteParams<String> {
        loadTaskManager.startProcessingLoads(backgroundScope, flowDependencyStore)
        loadTaskManager.submitNewLoadTask(loadTask)
        runCurrent()
        loadTask.controller.start()
        runCurrent()
        return loadTask.controller.executeParams!!
    }

}
