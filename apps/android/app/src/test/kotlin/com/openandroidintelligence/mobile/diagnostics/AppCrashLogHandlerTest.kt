package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.mobile.plugins.installNativeCrashQuarantine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppCrashLogHandlerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun quarantineFailureStillWritesCrashAndThenDelegatesTheOriginalCause() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        val other = RuntimeLogStore(directory, RuntimeLogProcess.ASSISTANT_KEEPER)
        val steps = mutableListOf<String>()
        val cause = IllegalStateException("示例原异常")
        val quarantineFailure = UnsupportedOperationException("示例隔离异常")
        val thread = Thread.currentThread()
        withPrevious({ actualThread, actualCause ->
            assertSame(thread, actualThread)
            assertSame(cause, actualCause)
            val written = other.snapshot()
            assertNull(written.issue)
            assertEquals(RuntimeLogEvent.UNCAUGHT_EXCEPTION, written.records.single().event)
            steps += "系统处理"
        }) {
            AppCrashLogHandler.install(store)
            installNativeCrashQuarantine {
                steps += "插件隔离"
                assertTrue(other.snapshot().records.isEmpty())
                throw quarantineFailure
            }

            assertSame(quarantineFailure, assertThrows(UnsupportedOperationException::class.java) { dispatch(cause) })
            assertEquals(listOf("插件隔离", "系统处理"), steps)
        }
    }

    @Test
    fun blockedPluginQuarantineStillReachesSystemHandlerWithCrashRecord() {
        val store = RuntimeLogStore(temporary.newFolder(), RuntimeLogProcess.MAIN)
        val systemCalled = CountDownLatch(1)
        val enteredQuarantine = CountDownLatch(1)
        val monitorHeldByOtherThread = Any()
        withPrevious({ _, _ -> systemCalled.countDown() }) {
            AppCrashLogHandler.install(store)
            installNativeCrashQuarantine {
                enteredQuarantine.countDown()
                synchronized(monitorHeldByOtherThread) { Unit }
            }

            val crashing = Thread { dispatch(IllegalStateException()) }.apply { isDaemon = true }
            synchronized(monitorHeldByOtherThread) {
                crashing.start()
                assertTrue(enteredQuarantine.await(3, TimeUnit.SECONDS))
                assertTrue(systemCalled.await(3, TimeUnit.SECONDS))
                assertEquals(RuntimeLogEvent.UNCAUGHT_EXCEPTION, store.snapshot().records.single().event)
            }
            crashing.join(3_000)
        }
    }

    @Test
    fun interruptedUncaughtThreadSyncsCrashBeforeSystemDelegation() {
        val directory = temporary.newFolder()
        val cause = IllegalStateException()
        val delegation = AtomicReference<Triple<Thread, Throwable, Boolean>>()
        val hadLogAtDelegation = AtomicReference<Boolean>()
        withPrevious({ thread, actualCause ->
            delegation.set(Triple(thread, actualCause, Thread.currentThread().isInterrupted))
            hadLogAtDelegation.set(directory.resolve("runtime-log-v1.jsonl").length() > 0)
        }) {
            AppCrashLogHandler.install(RuntimeLogStore(directory, RuntimeLogProcess.MAIN))
            val crashing = Thread {
                Thread.currentThread().interrupt()
                throw cause
            }.apply { isDaemon = true }

            crashing.start()
            crashing.join(3_000)

            assertFalse(crashing.isAlive)
            assertEquals(Triple(crashing, cause, true), delegation.get())
            assertEquals(true, hadLogAtDelegation.get())
            val written = RuntimeLogStore(directory, RuntimeLogProcess.MAIN).snapshot()
            assertNull(written.issue)
            assertEquals(RuntimeLogEvent.UNCAUGHT_EXCEPTION, written.records.single().event)
        }
    }

    @Test
    fun stalledCrashSyncStillDelegatesBeforeStorageUnblocks() {
        val enteredSync = CountDownLatch(1)
        val releaseSync = CountDownLatch(1)
        val systemCalled = CountDownLatch(1)
        val syncEnded = CountDownLatch(1)
        val store = RuntimeLogStore(temporary.newFolder(), RuntimeLogProcess.MAIN) {
            enteredSync.countDown()
            try {
                check(releaseSync.await(10, TimeUnit.SECONDS))
            } finally {
                syncEnded.countDown()
            }
        }
        withPrevious({ _, _ -> systemCalled.countDown() }) {
            AppCrashLogHandler.install(store)
            val crashing = Thread { throw IllegalStateException() }.apply { isDaemon = true }
            crashing.start()
            try {
                assertTrue(enteredSync.await(3, TimeUnit.SECONDS))
                assertTrue(systemCalled.await(3, TimeUnit.SECONDS))
            } finally {
                releaseSync.countDown()
                crashing.join(3_000)
            }
            assertFalse(crashing.isAlive)
            assertTrue(syncEnded.await(3, TimeUnit.SECONDS))
            // 再读一次以等待正常释放文件锁，避免测试目录在写入完成前被回收。
            assertEquals(RuntimeLogEvent.UNCAUGHT_EXCEPTION, store.snapshot().records.single().event)
        }
    }

    @Test
    fun busyFileLockStillDelegatesBeforeTheOtherProcessReleasesIt() {
        val directory = temporary.newFolder()
        val store = RuntimeLogStore(directory, RuntimeLogProcess.MAIN)
        var delegations = 0
        val cause = IllegalStateException()
        withPrevious({ _, actual ->
            assertSame(cause, actual)
            delegations++
        }) {
            AppCrashLogHandler.install(store)
            RuntimeLogProcessProbe.withChild("lock", directory) { child ->
                dispatch(cause)
                assertEquals(1, delegations)
                assertTrue(child.isAlive)
                RuntimeLogProcessProbe.releaseChild(child)
                RuntimeLogProcessProbe.assertChildFinished(child)
            }
            assertEquals(RuntimeLogSnapshot(emptyList(), RuntimeLogIssue.WRITE_FAILED), store.snapshot())
        }
    }

    @Test
    fun unexpectedCrashCaptureFailurePreservesDelegationAndReportsTheFixedFailure() {
        val store = RuntimeLogStore(temporary.newFolder(), RuntimeLogProcess.MAIN)
        val captureFailure = IllegalArgumentException("示例采集异常")
        val cause = object : IllegalStateException() {
            override fun getStackTrace(): Array<StackTraceElement> = throw captureFailure
        }
        var delegated: Throwable? = null
        withPrevious({ _, actual -> delegated = actual }) {
            AppCrashLogHandler.install(store)
            assertSame(captureFailure, assertThrows(IllegalArgumentException::class.java) { dispatch(cause) })
            assertSame(cause, delegated)
            assertEquals(RuntimeLogSnapshot(emptyList(), RuntimeLogIssue.WRITE_FAILED), store.snapshot())

            store.record(RuntimeLogLevel.DEBUG, RuntimeLogEvent.CONNECTION_ATTEMPT)
            store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.CONNECTION_FAILED)
            val recovered = store.snapshot()
            assertNull(recovered.issue)
            assertEquals(listOf(RuntimeLogEvent.CONNECTION_ATTEMPT, RuntimeLogEvent.CONNECTION_FAILED), recovered.records.map { it.event })
        }
    }

    @Test
    fun duplicateInstallationAndRecursiveDelegationOnlyWriteAndDelegateOnce() {
        val store = RuntimeLogStore(temporary.newFolder(), RuntimeLogProcess.MAIN)
        val cause = IllegalStateException()
        var delegations = 0
        withPrevious({ _, actual ->
            delegations++
            if (delegations == 1) dispatch(actual)
        }) {
            AppCrashLogHandler.install(store)
            AppCrashLogHandler.install(store)
            dispatch(cause)

            assertEquals(1, delegations)
            assertEquals(1, store.snapshot().records.size)
        }
    }

    private fun dispatch(cause: Throwable) = requireNotNull(Thread.getDefaultUncaughtExceptionHandler())
        .uncaughtException(Thread.currentThread(), cause)

    private inline fun withPrevious(previous: Thread.UncaughtExceptionHandler, test: () -> Unit) {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(previous)
        try {
            test()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
