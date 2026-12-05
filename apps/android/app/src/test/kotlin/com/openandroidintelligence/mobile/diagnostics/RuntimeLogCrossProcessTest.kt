package com.openandroidintelligence.mobile.diagnostics

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeLogCrossProcessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun independentProcessesAppendCompleteRecordsWithoutOverwritingEachOther() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        RuntimeLogProcessProbe.withChild("write", directory) { child ->
            RuntimeLogProcessProbe.releaseChild(child)
            repeat(RuntimeLogProcessProbe.BATCH_SIZE) { store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CAPABILITY_RESULT) }
            RuntimeLogProcessProbe.assertChildFinished(child)
        }

        val snapshot = store.snapshot()
        assertNull(snapshot.issue)
        assertEquals(80, snapshot.records.count { it.process == RuntimeLogProcess.MAIN })
        assertEquals(80, snapshot.records.count { it.process == RuntimeLogProcess.ASSISTANT_KEEPER })
    }

    @Test
    fun queuedRecordPersistsAfterCrossProcessLockTimeoutWithoutNewEvents() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        RuntimeLogProcessProbe.withChild("lock", directory) { child ->
            store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_ATTEMPT)
            val failedRevision = runBlocking { withTimeout(5_000) { store.changes.first { it > 0 } } }
            RuntimeLogProcessProbe.releaseChild(child)
            RuntimeLogProcessProbe.assertChildFinished(child)
            runBlocking { withTimeout(5_000) { store.changes.first { it > failedRevision } } }
        }

        val snapshot = store.snapshot()
        assertNull(snapshot.issue)
        assertEquals(RuntimeLogEvent.CONNECTION_ATTEMPT, snapshot.records.single().event)
    }

    @Test
    fun busyFileDoesNotBlockProducersOrGrowThePendingQueueWithoutBound() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        RuntimeLogProcessProbe.withChild("lock", directory) { child ->
            store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_ATTEMPT)
            repeat(350) { store.record(RuntimeLogLevel.DEBUG, RuntimeLogEvent.SESSION_ACTIVATED) }
            RuntimeLogProcessProbe.releaseChild(child)
            RuntimeLogProcessProbe.assertChildFinished(child)
        }
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)

        val snapshot = store.snapshot()
        assertNull(snapshot.issue)
        assertEquals(257, snapshot.records.size)
        assertTrue(snapshot.records.dropLast(1).all { it.event == RuntimeLogEvent.SESSION_ACTIVATED })
        assertEquals(RuntimeLogEvent.CONNECTION_FAILED, snapshot.records.last().event)
    }
}
