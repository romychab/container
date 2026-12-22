package com.elveum.container.subject

import com.elveum.container.BackgroundLoadState
import com.elveum.container.Container
import com.elveum.container.Container.Pending
import com.elveum.container.Emitter
import com.elveum.container.EmptyMetadata
import com.elveum.container.LoadConfig
import com.elveum.container.LoadInputsChangedMetadata
import com.elveum.container.LoadTrigger
import com.elveum.container.RemoteSourceType
import com.elveum.container.ReplaceErrorsOnReload
import com.elveum.container.SourceTypeMetadata
import com.elveum.container.StatefulEmitter
import com.elveum.container.backgroundLoadState
import com.elveum.container.getOrNull
import com.elveum.container.get
import com.elveum.container.pendingContainer
import com.elveum.container.sourceType
import com.elveum.container.subject.transformation.LoaderDecorator
import com.elveum.container.successContainer
import com.elveum.container.utils.invokeOn
import com.elveum.container.utils.raw
import com.elveum.container.factory.CoroutineScopeFactory
import kotlinx.coroutines.test.TestScope
import com.uandcode.flowtest.CollectStatus
import com.uandcode.flowtest.runFlowTest
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.spyk
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Test.None

internal class LazyFlowSubjectLoadIntegrationTest : AbstractLazyFlowSubjectIntegrationTest() {

    @Test
    fun cacheExpiration_afterValueIsAssignedFromOutside_notifiesLoader() = runFlowTest {
        val interceptedContainers = mutableListOf<Container<Int>>()
        val loader = object : StatefulValueLoader<Int> {
            override suspend fun Emitter<Int>.invoke() = Unit
            override suspend fun StatefulEmitter<Int>.statefulInvoke(decorator: LoaderDecorator) {
                emit(1)
                emitCompletedState()
            }
            override fun intercept(container: Container<Int>): Container<Int> {
                interceptedContainers += container
                return container
            }
        }
        val subject = LazyFlowSubject.create(
            cacheTimeoutMillis = 1000,
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()
        subject.updateWith(successContainer(2))
        runCurrent()

        collector.cancel()
        advanceTimeBy(1001)

        assertEquals(listOf(successContainer(2), Pending), interceptedContainers)
    }

    @Test
    fun updateIfSuccess_beforeValueIsLoaded_doesNotCancelLoad() = runFlowTest {
        val subject = LazyFlowSubject.create<String>(
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
        ) {
            delay(100)
            emit("loaded")
        }
        val collector = subject.listenReloadable().startCollecting()
        advanceTimeBy(50)

        subject.updateIfSuccess { "$it-updated" } // nothing is loaded yet
        advanceTimeBy(1_000)

        assertEquals("loaded", collector.lastItem.getOrNull())
    }

    @Test
    fun updateIfSuccess_afterValueIsLoaded_updatesValue() = runFlowTest {
        val subject = LazyFlowSubject.create<String>(
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
        ) {
            emit("loaded")
        }
        val collector = subject.listenReloadable().startCollecting()
        runCurrent()

        subject.updateIfSuccess(SourceTypeMetadata(RemoteSourceType)) { "$it-updated" }
        runCurrent()

        assertEquals("loaded-updated", collector.lastItem.getOrNull())
        assertEquals(RemoteSourceType, collector.lastItem.metadata.sourceType)
    }

    @Test
    fun cacheExpiration_whenLoaderCanNotInterceptPendingValue_loadsValueAgain() = runFlowTest {
        var loads = 0
        // the loader handles only loaded values, which are the only ones assigned by the app
        val loader = object : StatefulValueLoader<String> {
            override suspend fun Emitter<String>.invoke() = Unit
            override suspend fun StatefulEmitter<String>.statefulInvoke(decorator: LoaderDecorator) {
                emit("value${++loads}")
                emitCompletedState()
            }
            override fun intercept(container: Container<String>): Container<String> {
                return successContainer((container as Container.Success<String>).value.uppercase())
            }
        }
        val subject = LazyFlowSubject.create(
            cacheTimeoutMillis = 1000,
            coroutineScopeFactory = CoroutineScopeFactory { TestScope(scope.testScheduler) },
            valueLoader = loader,
        )
        val collector = subject.listen().startCollecting()
        runCurrent()
        collector.cancel()
        advanceTimeBy(1001)

        val newCollector = subject.listen().startCollecting()
        runCurrent()

        assertEquals("value2", newCollector.lastItem.getOrNull())
    }

    @Test
    fun reload_afterReloadMarkedByChangedInputs_doesNotPassMarkToLoader() = runFlowTest {
        val marks = mutableListOf<Boolean>()
        val subject = createLazyFlowSubject {
            marks += metadata.get<LoadInputsChangedMetadata>() != null
            emit("111")
        }
        subject.listen().startCollecting()
        runCurrent()

        subject.reloadAsync(metadata = LoadInputsChangedMetadata)
        runCurrent()
        subject.reloadAsync()
        runCurrent()

        assertEquals(listOf(false, true, false), marks)
    }

    @Test
    fun load_whenCompletedAfterSilentFailure_keepsReportedFailure() = runFlowTest {
        val exception = IllegalStateException("partial failure")
        val loader = object : StatefulValueLoader<String> {
            override suspend fun StatefulEmitter<String>.statefulInvoke(decorator: LoaderDecorator) {
                emit("111")
                emitSilentFailureState(exception)
                emitCompletedState()
            }
            override suspend fun Emitter<String>.invoke() = Unit
        }
        val subject = createLazyFlowSubject(loadConfig = LoadConfig.SilentLoadingAndError, loader = loader)

        val collector = subject.listenReloadable().startCollecting()
        runCurrent()

        assertEquals("111", collector.lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Error(exception), collector.lastItem.backgroundLoadState)
    }

    @Test
    fun newLoad_startsNewLoadWithPendingStatus() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader { emit("111") }
        val loader2: ValueLoader<String> = ValueLoader {
            delay(100)
            emit("222")
        }
        val spyLoader2 = spyk(loader2)
        val subject = createLazyFlowSubject(loader1)

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, spyLoader2)
        runCurrent()

        coVerify(exactly = 1) { spyLoader2.invokeOn(any()) }
        assertEquals(
            listOf(Pending, successContainer("111"), Pending),
            collectedItems.raw()
        )
    }

    @Test
    fun newLoad_loadsNewValue() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader { emit("111") }
        var loader2Calls = 0
        val loader2: ValueLoader<String> = ValueLoader {
            loader2Calls++
            delay(100)
            emit("222")
        }
        val subject = createLazyFlowSubject(loader1)

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader2)
        runCurrent()
        advanceTimeBy(101)

        assertEquals(1, loader2Calls)
        assertEquals(
            listOf(Pending, successContainer("111"), Pending, successContainer("222")),
            collectedItems.raw()
        )
    }

    @Test
    fun newLoad_withSilentMode_loadsNewValueWithoutPendingStatus() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader { emit("111") }
        var loader2Calls = 0
        val loader2: ValueLoader<String> = ValueLoader {
            loader2Calls++
            delay(100)
            emit("222")
        }
        val subject = createLazyFlowSubject(loader1)

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        subject.newLoad(config = LoadConfig.SilentLoading, EmptyMetadata, loader2)
        runCurrent()
        advanceTimeBy(101)

        assertEquals(1, loader2Calls)
        assertEquals(
            listOf(Pending, successContainer("111"), successContainer("222")),
            collectedItems.raw()
        )
    }

    @Test
    fun newLoad_cancelsPreviousLoad() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader {
            delay(100)
            emit("111")
        }
        val loader2: ValueLoader<String> = ValueLoader {
            delay(100)
            emit("222")
        }
        val spyLoader1 = spyk(loader1)
        val spyLoader2 = spyk(loader2)
        val subject = createLazyFlowSubject(spyLoader1)

        val collectedItems = subject.listen().startCollecting().collectedItems
        advanceTimeBy(50)
        subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, spyLoader2)
        advanceTimeBy(101)

        coVerifyOrder {
            spyLoader1.invokeOn(any())
            spyLoader2.invokeOn(any())
        }
        assertEquals(
            listOf(Pending, successContainer("222")),
            collectedItems.raw()
        )
    }

    @Test
    fun newLoad_returnsFlowThatEmitsAllValuesOfNewUpload() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader {
            emit("11")
            emit("12")
        }
        val loader2: ValueLoader<String> = ValueLoader {
            emit("21")
            emit("22")
        }
        val loader3: ValueLoader<String> = ValueLoader {
            emit("31")
            emit("32")
        }
        val subject = createLazyFlowSubject(loader1)

        subject.listen().startCollecting()
        runCurrent()
        val state1 = subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader2).startCollecting()
        runCurrent()
        val state2 = subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader3).startCollecting()
        runCurrent()

        assertEquals(listOf("21", "22"), state1.collectedItems)
        assertEquals(listOf("31", "32"), state2.collectedItems)
        assertEquals(CollectStatus.Completed, state1.collectStatus)
        assertEquals(CollectStatus.Completed, state2.collectStatus)
    }

    @Test
    fun newLoad_withCancelledLoad_returnsFlowThatFailsWithException() = runFlowTest {
        val defaultLoader: ValueLoader<String> = ValueLoader {
            emit("1")
        }
        val loader1: ValueLoader<String> = ValueLoader {
            emit("21")
            delay(100)
            emit("22")
        }
        val loader2: ValueLoader<String> = ValueLoader {
            emit("3")
        }
        val subject = createLazyFlowSubject(defaultLoader)

        subject.listen().startCollecting()
        runCurrent()
        val state1 = subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader1).startCollecting()
        advanceTimeBy(50)
        val state2 = subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader2).startCollecting()
        runCurrent()

        assertEquals(listOf("21"), state1.collectedItems)
        assertEquals(listOf("3"), state2.collectedItems)
        assertTrue(state1.collectStatus is CollectStatus.Cancelled)
        assertEquals(CollectStatus.Completed, state2.collectStatus)
    }

    @Test
    fun newLoad_withFailedLoad_returnsFlowThatAlsoFails() = runFlowTest {
        val defaultLoader: ValueLoader<String> = ValueLoader {
            emit("1")
        }
        val loader1: ValueLoader<String> = ValueLoader {
            emit("2")
            throw IllegalArgumentException()
        }
        val subject = createLazyFlowSubject(defaultLoader)

        subject.listen().startCollecting()
        runCurrent()
        val state = subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader1).startCollecting()
        runCurrent()

        assertEquals(listOf("2"), state.collectedItems)
        assertTrue((state.collectStatus as CollectStatus.Failed).exception is IllegalArgumentException)
    }

    @Test
    fun newLoad_withFailedLoad_emitsErrorToFlowReturnedByListenMethod() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader { delay(100) }
        val loader2: ValueLoader<String> = ValueLoader {
            delay(10)
            emit("222")
            delay(10)
            throw IllegalArgumentException()
        }
        val subject = createLazyFlowSubject(loader1)

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        subject.newLoad(config = LoadConfig.Normal, EmptyMetadata, loader2)
        advanceTimeBy(11)

        assertEquals(
            listOf(Pending, successContainer("222")),
            collectedItems.raw()
        )
        advanceTimeBy(10)
        assertEquals(3, collectedItems.size)
        assertTrue((collectedItems[2] as Container.Error).exception is IllegalArgumentException)
    }

    @Test
    fun newLoad_afterNewLoad_usesLastLoader() = runFlowTest {
        val loader1: ValueLoader<String> = ValueLoader {
            delay(10)
            emit("111")
        }
        val loader2: ValueLoader<String> = ValueLoader {
            delay(10)
            emit("222")
        }
        val subject = createLazyFlowSubject(loader1)

        val state1 = subject.listen().startCollecting()
        advanceTimeBy(11)
        subject.newLoad(valueLoader = loader2)
        advanceTimeBy(11)
        state1.cancel()
        advanceTimeBy(cacheTimeout + 1)
        val state2 = subject.listen().startCollecting()
        advanceTimeBy(11)

        assertEquals(
            listOf(Pending, successContainer("111"), Pending, successContainer("222")),
            state1.collectedItems.raw()
        )
        assertEquals(
            listOf(Pending, successContainer("222")),
            state2.collectedItems.raw()
        )
    }

    @Test
    fun newLoad_withCustomMetadata_propagatesMetadataToValueLoader() = runFlowTest {
        val subject = createLazyFlowSubject { emit("initial") }
        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()

        subject.newLoad(metadata = SourceTypeMetadata(RemoteSourceType)) {
            val sourceType = metadata.sourceType
            emit(if (sourceType == RemoteSourceType) "remote" else "unknown")
        }
        runCurrent()

        assertEquals(
            listOf(Pending, successContainer("initial"), Pending, successContainer("remote")),
            collectedItems.raw()
        )
        assertEquals(RemoteSourceType, collectedItems.last().metadata.sourceType)
    }

    @Test(expected = None::class)
    fun reload_withoutPrevLoader_doesNothing() = runFlowTest {
        val subject = createLazyFlowSubject()

        val state = subject.listen().startCollecting()
        runCurrent()
        subject.reload()
        runCurrent()

        assertEquals(
            listOf(Pending),
            state.collectedItems,
        )
    }

    @Test
    fun reload_withPrevLoader_executesLoaderAgain() = runFlowTest {
        val subject = createLazyFlowSubject {
            if (loadTrigger == LoadTrigger.NewLoad) {
                emit("load")
            } else if (loadTrigger == LoadTrigger.Reload) {
                delay(10)
                emit("reload")
            }
        }

        val state = subject.listen().startCollecting()
        runCurrent()
        subject.reload()
        advanceTimeBy(11)

        assertEquals(
            listOf(pendingContainer(), successContainer("load"), pendingContainer(), successContainer("reload")),
            state.collectedItems.raw(),
        )
    }

    @Test
    fun reload_withCustomMetadata_propagatesMetadataToValueLoader() = runFlowTest {
        val subject = createLazyFlowSubject {
            val sourceType = metadata.get<SourceTypeMetadata>()?.sourceType
            emit(if (sourceType == RemoteSourceType) "remote" else "initial")
        }
        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        subject.reload(metadata = SourceTypeMetadata(RemoteSourceType))
        runCurrent()

        assertEquals(
            listOf(Pending, successContainer("initial"), Pending, successContainer("remote")),
            collectedItems.raw()
        )
        assertEquals(RemoteSourceType, collectedItems.last().metadata.sourceType)
    }

    @Test
    fun reload_withSilentLoading_whenCurrentIsError_keepsErrorInsteadOfPending() = runFlowTest {
        val subject = createLazyFlowSubject()
        subject.newAsyncLoad(config = LoadConfig.SilentLoading, EmptyMetadata, ValueLoader {
            if (loadTrigger == LoadTrigger.Reload) {
                delay(10)
                emit("reloaded")
            } else {
                throw IllegalStateException("boom")
            }
        })

        val state = subject.listen().startCollecting()
        runCurrent()
        assertTrue(state.lastItem is Container.Error)

        subject.reloadAsync()
        runCurrent()
        // SilentLoading without ReplaceErrorsOnReload keeps the stale error visible while reloading
        assertTrue(state.lastItem is Container.Error)

        advanceTimeBy(11)
        assertEquals(successContainer("reloaded"), state.lastItem.raw())
    }

    @Test
    fun reload_withReplaceErrorsOnReload_whenCurrentIsError_emitsPending() = runFlowTest {
        val subject = createLazyFlowSubject()
        subject.newAsyncLoad(
            config = LoadConfig.SilentLoading + ReplaceErrorsOnReload,
            EmptyMetadata,
            ValueLoader {
                if (loadTrigger == LoadTrigger.Reload) {
                    delay(10)
                    emit("reloaded")
                } else {
                    throw IllegalStateException("boom")
                }
            },
        )

        val state = subject.listen().startCollecting()
        runCurrent()
        assertTrue(state.lastItem is Container.Error)

        subject.reloadAsync()
        runCurrent()
        // ReplaceErrorsOnReload replaces the stale error with Pending while reloading
        assertEquals(Pending, state.lastItem)

        advanceTimeBy(11)
        assertEquals(successContainer("reloaded"), state.lastItem.raw())
    }

    @Test
    fun reload_withNullConfig_inheritsLastLoadConfig() = runFlowTest {
        val subject = createLazyFlowSubject()
        subject.newAsyncLoad(config = LoadConfig.SilentLoading, EmptyMetadata, ValueLoader {
            if (loadTrigger == LoadTrigger.Reload) {
                delay(10)
                emit("v2")
            } else {
                emit("v1")
            }
        })

        val state = subject.listen().startCollecting()
        runCurrent()
        assertEquals(successContainer("v1"), state.lastItem.raw())

        // reload without an explicit config -> inherits the previous load's SilentLoading config
        subject.reloadAsync(config = null)
        runCurrent()
        // still visible (not Pending) because the inherited config is silent
        assertEquals(successContainer("v1"), state.lastItem.raw())

        advanceTimeBy(11)
        assertEquals(successContainer("v2"), state.lastItem.raw())
        // no Pending was ever emitted after the first successful value
        val afterFirstSuccess = state.collectedItems.raw().dropWhile { it != successContainer("v1") }
        assertFalse(afterFirstSuccess.contains(Pending))
    }

    @Test
    fun reload_withConfig_appliesItToThatLoadOnly() = runFlowTest {
        var call = 0
        val subject = createLazyFlowSubject(ValueLoader {
            call++
            delay(10)
            emit("value-$call")
        })

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        advanceTimeBy(11)

        // silent reload: no Pending for this load
        subject.reloadAsync(config = LoadConfig.SilentLoading)
        runCurrent()
        advanceTimeBy(11)

        // plain reload afterwards: Pending must come back, proving the
        // SilentLoading config did not persist into the subject
        subject.reloadAsync()
        runCurrent()
        advanceTimeBy(11)

        assertEquals(
            listOf(
                Pending,                      // initial load
                successContainer("value-1"),
                successContainer("value-2"),  // silent reload: no Pending before it
                Pending,                      // plain reload: Pending is back
                successContainer("value-3"),
            ),
            collectedItems.raw(),
        )
    }

    @Test
    fun reload_withoutConfig_keepsTheConfigTheSubjectWasCreatedWith() = runFlowTest {
        var call = 0
        val subject = createLazyFlowSubject(
            loadConfig = LoadConfig.SilentLoading,
            loader = ValueLoader {
                call++
                delay(10)
                emit("value-$call")
            },
        )

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        advanceTimeBy(11)

        subject.reloadAsync()
        runCurrent()
        advanceTimeBy(11)

        // The initial load still reports Pending - there is no cached value to
        // preserve yet. The reload does not, because the subject's own
        // SilentLoading default is untouched by the one-shot change.
        assertEquals(
            listOf(
                Pending,
                successContainer("value-1"),
                successContainer("value-2"),
            ),
            collectedItems.raw(),
        )
    }

    @Test
    fun newLoad_withConfig_becomesTheSubjectsNewDefault() = runFlowTest {
        var call = 0
        val loader = ValueLoader<String> {
            call++
            delay(10)
            emit("value-$call")
        }
        val subject = createLazyFlowSubject(loader)

        val collectedItems = subject.listen().startCollecting().collectedItems
        runCurrent()
        advanceTimeBy(11)

        // newLoad stores the config as the subject's new default...
        subject.newAsyncLoad(config = LoadConfig.SilentLoading, EmptyMetadata, loader)
        runCurrent()
        advanceTimeBy(11)

        // ...so a later reload with no config inherits it and stays silent.
        subject.reloadAsync()
        runCurrent()
        advanceTimeBy(11)

        assertEquals(
            listOf(
                Pending,
                successContainer("value-1"),
                successContainer("value-2"),
                successContainer("value-3"),
            ),
            collectedItems.raw(),
        )
    }

    @Test
    fun silentErrors_whenLoaderFailsRightAfterEmitting_keepsEmittedValue() = runFlowTest {
        val exception = IllegalStateException("failed")
        val subject = createLazyFlowSubject(loadConfig = LoadConfig.SilentLoadingAndError) {
            emit("cached")
            throw exception // fails before the emitted value reaches the subject's state
        }

        val collectedItems = subject.listen(ContainerConfiguration(emitBackgroundLoads = true)).startCollecting()
        runCurrent()

        val lastItem = collectedItems.lastItem
        assertEquals("cached", lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Error(exception), lastItem.backgroundLoadState)
    }

    @Test
    fun silentErrors_whenLoaderFailsAfterSuspending_keepsEmittedValue() = runFlowTest {
        val exception = IllegalStateException("failed")
        val subject = createLazyFlowSubject(loadConfig = LoadConfig.SilentLoadingAndError) {
            emit("cached")
            delay(10)
            throw exception
        }

        val collectedItems = subject.listen(ContainerConfiguration(emitBackgroundLoads = true)).startCollecting()
        advanceTimeBy(11)

        val lastItem = collectedItems.lastItem
        assertEquals("cached", lastItem.getOrNull())
        assertEquals(BackgroundLoadState.Error(exception), lastItem.backgroundLoadState)
    }
}
