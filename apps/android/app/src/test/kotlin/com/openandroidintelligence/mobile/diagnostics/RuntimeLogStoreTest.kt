package com.openandroidintelligence.mobile.diagnostics

import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeLogStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun clearDoesNotReportSuccessWhenReplacementDirectoryCannotBeSynced() {
        var directorySyncs = 0
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN) {
            directorySyncs++
            if (directorySyncs == 2) throw IOException("示例目录同步失败")
        }
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
        assertFalse(store.clear())
        assertEquals(2, directorySyncs)
        assertEquals(RuntimeLogIssue.WRITE_FAILED, store.snapshot().issue)
    }

    @Test
    fun regularWritesNotifyAfterAppendAndErrorsAreVisibleOnReturn() = runBlocking {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        val before = store.changes.value
        store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_ATTEMPT)
        withTimeout(5_000) { store.changes.first { it != before } }
        val logFile = directory.resolve("runtime-log-v1.jsonl")
        val firstBytes = logFile.readBytes()

        store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.SESSION_ACTIVATED)
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED, RuntimeLogCode.TIMEOUT)

        assertArrayEquals(firstBytes, logFile.readBytes().copyOf(firstBytes.size))
        assertTrue(!directory.resolve("runtime-log-v1.tmp").exists())
        val recovered = RuntimeLogStore(directory, RuntimeLogProcess.ASSISTANT_KEEPER).snapshot()
        assertNull(recovered.issue)
        assertEquals(
            listOf(RuntimeLogEvent.CONNECTION_ATTEMPT, RuntimeLogEvent.SESSION_ACTIVATED, RuntimeLogEvent.CONNECTION_FAILED),
            recovered.records.map { it.event },
        )
        assertEquals(RuntimeLogCode.TIMEOUT, recovered.records.last().code)
        assertEquals(RuntimeLogProcess.MAIN, recovered.records.last().process)
    }

    @Test
    fun rollingDropsOldestRecordsIncludingErrorsAndNeverExceeds512KiB() {
        val directory = temporary.newFolder()
        val logFile = directory.resolve("runtime-log-v1.jsonl")
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.SECURE_RTC_CLOSE_FAILED)
        var previousLength = logFile.length()
        var rolled = false
        repeat(24) {
            repeat(220) { store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.CAPABILITY_DISPATCHED, RuntimeLogCode.SCREEN_READ) }
            store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CAPABILITY_RESULT, RuntimeLogCode.FAILED)
            val length = logFile.length()
            rolled = rolled || length < previousLength
            assertTrue(length <= 512 * 1024)
            previousLength = length
        }
        val recovered = RuntimeLogStore(directory, RuntimeLogProcess.MAIN).snapshot()
        assertTrue(rolled)
        assertNull(recovered.issue)
        assertTrue(recovered.records.none { it.code == RuntimeLogCode.SECURE_RTC_CLOSE_FAILED })
        assertEquals(RuntimeLogCode.FAILED, recovered.records.last().code)
    }

    @Test
    fun successfulClearPreventsAnEarlierBackgroundBatchFromReturningAfterRestart() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
        store.record(RuntimeLogLevel.INFO, RuntimeLogEvent.SESSION_ACTIVATED)

        assertTrue(store.clear())
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CAPABILITY_RESULT, RuntimeLogCode.SEND_OUTCOME_UNKNOWN)

        val recovered = RuntimeLogStore(directory, RuntimeLogProcess.MAIN).snapshot()
        assertNull(recovered.issue)
        assertEquals(listOf(RuntimeLogCode.SEND_OUTCOME_UNKNOWN), recovered.records.map { it.code })
    }

    @Test
    fun aPartialTailAndAbandonedTemporaryFileAreNeverReadAsRecords() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
        val logFile = directory.resolve("runtime-log-v1.jsonl")
        val temporaryFile = directory.resolve("runtime-log-v1.tmp")
        logFile.appendText("{\"unexpected\":\"synthetic-cookie-tail")
        temporaryFile.writeText("synthetic-abandoned-private-content")

        val reopened = RuntimeLogStore(directory, RuntimeLogProcess.ASSISTANT_SESSION)
        val partial = reopened.snapshot()
        assertEquals(RuntimeLogIssue.PARTIAL_RECORD, partial.issue)
        assertEquals(listOf(RuntimeLogEvent.CONNECTION_FAILED), partial.records.map { it.event })

        reopened.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_CLOSE_CALLBACK_FAILED)

        val repaired = store.snapshot()
        assertNull(repaired.issue)
        assertEquals(2, repaired.records.size)
        assertFalse(logFile.readText().contains("synthetic-"))
        assertFalse(temporaryFile.exists())
    }

    @Test
    fun failingToPrepareReplacementNeverDestroysTheCommittedFile() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
        val logFile = directory.resolve("runtime-log-v1.jsonl")
        val committed = logFile.readBytes()
        assertTrue(directory.resolve("runtime-log-v1.tmp").mkdir())

        assertFalse(store.clear())

        assertArrayEquals(committed, logFile.readBytes())
        assertEquals(RuntimeLogIssue.WRITE_FAILED, store.snapshot().issue)
        assertEquals(RuntimeLogEvent.CONNECTION_FAILED, store.snapshot().records.single().event)
    }

    @Test
    fun directoryAtLogPathIsUnreadableInsteadOfAnEmptyLog() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        assertNull(store.snapshot().issue)
        assertTrue(directory.resolve("runtime-log-v1.jsonl").mkdir())

        assertEquals(RuntimeLogSnapshot(emptyList(), RuntimeLogIssue.UNREADABLE), store.snapshot())
    }
}
