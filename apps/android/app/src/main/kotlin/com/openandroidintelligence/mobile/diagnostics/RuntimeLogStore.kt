package com.openandroidintelligence.mobile.diagnostics

import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class RuntimeLogStore(
    directory: File,
    private val process: RuntimeLogProcess,
    syncDirectory: (File) -> Unit = ::syncLogDirectoryJvm,
) {
    private val disk = RuntimeLogDisk(directory, syncDirectory)
    private val fileLock = RuntimeLogFileLock(directory)
    private val queueLock = Any()
    private val pending = ArrayDeque<RuntimeLogRecord>(PENDING_LIMIT)
    private var flushScheduled = false
    private val writeFailed = AtomicBoolean()
    private val mutableChanges = MutableStateFlow(0L)

    val changes: StateFlow<Long> = mutableChanges.asStateFlow()

    fun record(level: RuntimeLogLevel, event: RuntimeLogEvent, code: RuntimeLogCode? = null) {
        val entry = RuntimeLogRecord(Instant.now(), level, event, process, code)
        if (level == RuntimeLogLevel.ERROR) appendUrgent(entry, IO_LOCK_MILLIS) else enqueue(entry)
    }

    fun recordCrash(cause: Throwable) {
        var finished = false
        try {
            finished = BoundedCrashTask("oai-crash-log") { appendCrash(cause) }.await(CRASH_WRITE_MILLIS)
        } finally {
            if (!finished) reportFailure(fatal = true)
        }
    }

    private fun appendCrash(cause: Throwable) {
        val entry = RuntimeLogRecord(
            Instant.now(), RuntimeLogLevel.ERROR, RuntimeLogEvent.UNCAUGHT_EXCEPTION, process,
            crash = RuntimeLogCrashSanitizer.capture(cause),
        )
        appendUrgent(entry, CRASH_LOCK_MILLIS, fatal = true)
    }

    fun snapshot(): RuntimeLogSnapshot = protect(onFailure = { RuntimeLogSnapshot(emptyList(), RuntimeLogIssue.UNREADABLE) }) {
        val bytes = fileLock.withLock(IO_LOCK_MILLIS, disk::read)
        val snapshot = disk.decodeSnapshot(bytes)
        if (snapshot.issue != null || !writeFailed.get()) snapshot else snapshot.copy(issue = RuntimeLogIssue.WRITE_FAILED)
    }

    fun clear(): Boolean = write(IO_LOCK_MILLIS) {
        disk.clear { synchronized(queueLock) { pending.clear() } }
        true
    }

    private fun enqueue(entry: RuntimeLogRecord) {
        val startFlush = synchronized(queueLock) {
            // 批处理赶不上采集时淘汰最旧的普通事件，避免回压阻塞业务线程。
            if (pending.size == PENDING_LIMIT) pending.removeFirst()
            pending.addLast(entry)
            if (flushScheduled) false else {
                flushScheduled = true
                true
            }
        }
        if (startFlush) scheduleFlush()
    }

    private fun scheduleFlush() {
        ioScope.launch {
            var pause = BATCH_WINDOW_MILLIS
            do {
                delay(pause)
                val hasPending = synchronized(queueLock) { pending.isNotEmpty() }
                val succeeded = !hasPending || write(IO_LOCK_MILLIS) { appendPending() }
                pause = if (succeeded) BATCH_WINDOW_MILLIS else minOf(pause * 2, MAX_FLUSH_RETRY_MILLIS)
            } while (continueFlush())
        }
    }

    private fun continueFlush(): Boolean = synchronized(queueLock) {
        // 等待锁超时尚未取走记录。保留同一任务并重试，避免依赖下一条事件唤醒。
        flushScheduled = pending.isNotEmpty()
        flushScheduled
    }

    private fun appendPending(): Boolean {
        val batch = drainQueue()
        if (batch.isEmpty()) return false
        disk.append(batch, sync = false)
        return true
    }

    private fun appendUrgent(entry: RuntimeLogRecord, timeoutMillis: Long, fatal: Boolean = false) {
        write(timeoutMillis, fatal) {
            disk.append(drainQueue() + entry, sync = true)
            true
        }
    }

    // 先拿到文件锁再取队列，避免批次已经离开队列却在清空后重新写回。
    private fun drainQueue(): List<RuntimeLogRecord> = synchronized(queueLock) {
        pending.toList().also { pending.clear() }
    }

    private fun write(timeoutMillis: Long, fatal: Boolean = false, operation: () -> Boolean): Boolean =
        protect(onFailure = { reportFailure(fatal) }) {
            val changed = fileLock.withLock(timeoutMillis) {
                operation().also { if (it) writeFailed.set(false) }
            }
            if (changed) notifyChanged(fatal)
            true
        }

    private fun reportFailure(fatal: Boolean): Boolean {
        if (writeFailed.compareAndSet(false, true)) notifyChanged(fatal)
        return false
    }

    private fun notifyChanged(fatal: Boolean) {
        // 崩溃线程只提交数据，界面订阅者不能阻塞对原处理器的委派。
        if (fatal) ioScope.launch { mutableChanges.update { it + 1 } }
        else mutableChanges.update { it + 1 }
    }

    // 文件边界只报告固定故障状态，原异常可能包含私有路径。
    private inline fun <T> protect(onFailure: () -> T, operation: () -> T): T = runCatching(operation).getOrElse { failure ->
        when (failure) {
            is IOException, is SecurityException -> onFailure()
            is InterruptedException -> {
                Thread.currentThread().interrupt()
                onFailure()
            }
            else -> throw failure
        }
    }

    private companion object {
        const val PENDING_LIMIT = 256
        const val BATCH_WINDOW_MILLIS = 40L
        const val MAX_FLUSH_RETRY_MILLIS = 2_000L
        const val IO_LOCK_MILLIS = 500L
        const val CRASH_LOCK_MILLIS = 120L
        const val CRASH_WRITE_MILLIS = 250L
        val ioScope = CoroutineScope(Dispatchers.IO)
    }
}
