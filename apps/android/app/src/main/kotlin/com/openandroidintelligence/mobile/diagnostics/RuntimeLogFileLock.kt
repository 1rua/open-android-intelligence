package com.openandroidintelligence.mobile.diagnostics

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal class RuntimeLogFileLock(private val directory: File) {
    private val lockFile = directory.resolve("runtime-log.lock")

    fun <T> withLock(timeoutMillis: Long, operation: () -> T): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        if (processLock.isHeldByCurrentThread || !processLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) {
            throw IOException("RUNTIME_LOG_LOCK_UNAVAILABLE")
        }
        try {
            Files.createDirectories(directory.toPath())
            // 锁文件独立于日志文件，原子替换日志时其他进程仍会等待同一把锁。
            RandomAccessFile(lockFile, "rw").use { handle ->
                return acquire(handle.channel, deadline).use { operation() }
            }
        } finally {
            processLock.unlock()
        }
    }

    private fun acquire(channel: FileChannel, deadline: Long): FileLock {
        while (true) {
            try {
                channel.tryLock()?.let { return it }
            } catch (e: OverlappingFileLockException) {
                throw IOException("RUNTIME_LOG_LOCK_OVERLAP", e)
            }
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw IOException("RUNTIME_LOG_LOCK_TIMEOUT")
            TimeUnit.NANOSECONDS.sleep(minOf(remaining, LOCK_POLL_NANOS))
        }
    }

    private companion object {
        // JVM 内也串行打开锁文件，避免另一个文件句柄的关闭释放同一进程持有的锁。
        val processLock = ReentrantLock(true)
        val LOCK_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5)
    }
}
