package com.openandroidintelligence.mobile.diagnostics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object AppCrashLogHandler {
    @Synchronized
    fun install(store: RuntimeLogStore) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is InstalledHandler) return
        Thread.setDefaultUncaughtExceptionHandler(InstalledHandler(store, previous))
    }

    private class InstalledHandler(
        private val store: RuntimeLogStore,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        private val handling = ThreadLocal<Boolean>()

        override fun uncaughtException(thread: Thread, cause: Throwable) {
            // 委派方如再次进入默认处理器，本次崩溃仍只写入和委派一次。
            if (handling.get() == true) return
            try {
                handling.set(true)
                store.recordCrash(cause)
            } finally {
                try {
                    previous?.uncaughtException(thread, cause)
                } finally {
                    handling.remove()
                }
            }
        }
    }
}

/** 崩溃线程限时等待写入，并将原有中断状态交给下一层处理器。 */
internal class BoundedCrashTask(private val name: String, private val operation: () -> Unit) {
    private val started = AtomicBoolean()
    private val completed = CountDownLatch(1)
    private var result: Result<Unit>? = null

    fun await(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        if (started.compareAndSet(false, true)) {
            Thread(::run, name).apply { isDaemon = true }.start()
        }
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                try {
                    if (!completed.await(remaining, TimeUnit.NANOSECONDS)) return false
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            requireNotNull(result).getOrThrow()
            return true
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun run() {
        result = runCatching(operation)
        completed.countDown()
    }
}
