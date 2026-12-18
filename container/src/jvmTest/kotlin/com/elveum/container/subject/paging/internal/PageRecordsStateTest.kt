package com.elveum.container.subject.paging.internal

import com.elveum.container.StatefulEmitter
import com.elveum.container.successContainer
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageRecordsStateTest {

    private val scope = TestScope()

    @Test
    fun restoreFrom_takesRecordsOfPreviousState() = scope.runTest {
        val previousState = createStateWithPages(0 to listOf("a", "b"), 1 to listOf("c", "d"))
        val state = createState()
        state.prepareRecord(pageIndex = 0, pageKey = 0)

        val restoredRecords = state.restoreFrom(previousState, successContainer(listOf("a", "b", "c", "d")))

        assertEquals(listOf(0, 1), restoredRecords?.map { it.pageIndex })
        assertEquals(listOf("a", "b", "c", "d"), state.observeListSnapshots().value)
    }

    @Test
    fun restoreFrom_whenNewRecordIsPrepared_givesItHighestPriority() = scope.runTest {
        val previousState = createStateWithPages(0 to listOf("a", "b"), 1 to listOf("c", "d"))
        val state = createState()
        state.prepareRecord(pageIndex = 0, pageKey = 0)
        val restoredRecords = state.restoreFrom(previousState, successContainer(listOf("a", "b", "c", "d")))

        val newRecord = state.prepareRecord(pageIndex = 2, pageKey = 2)

        assertTrue(restoredRecords!!.all { it.priority < newRecord.priority })
    }

    @Test
    fun restoreFrom_whenShownListDoesNotMatchPages_takesNothing() = scope.runTest {
        val previousState = createStateWithPages(0 to listOf("a", "b"), 1 to listOf("c", "d"))
        val state = createState()
        val ownRecord = state.prepareRecord(pageIndex = 0, pageKey = 0)

        val restoredRecords = state.restoreFrom(previousState, successContainer(listOf("x", "y")))

        assertNull(restoredRecords)
        assertEquals(emptyList<String>(), state.observeListSnapshots().value)
        assertEquals(ownRecord, state.prepareRecord(pageIndex = 0, pageKey = 0))
    }

    private suspend fun createStateWithPages(vararg pages: Pair<Int, List<String>>): PageRecordsState<Int, String> {
        val state = createState()
        pages.forEach { (pageIndex, items) ->
            state.prepareRecord(pageIndex = pageIndex, pageKey = pageIndex)
            state.updateRecord(pageIndex, pageIndex, container = { successContainer(items) })
            state.markAsCompleted(pageIndex, pageIndex)
        }
        return state
    }

    private fun createState() = PageRecordsState(
        coroutineScope = scope,
        originEmitter = mockk<StatefulEmitter<List<String>>>(relaxed = true),
        config = PageLoaderConfig<Int, String>(
            initialKey = 0,
            fetchDistance = 1,
            emitMetadata = true,
            itemId = { it },
            block = {},
        ),
        tryAgainRef = {},
        onItemRenderedRef = {},
        onNextPageStateChanged = {},
    )

}
