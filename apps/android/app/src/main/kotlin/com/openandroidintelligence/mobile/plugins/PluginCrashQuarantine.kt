package com.openandroidintelligence.mobile.plugins

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

private const val QUARANTINE_WAIT_MILLIS = 200L

/** 原生插件隔离须在崩溃退出前尝试，随后交回进程原有异常处理链。 */
internal fun installNativeCrashQuarantine(quarantine: () -> Unit) {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    val started = AtomicBoolean(false)
    Thread.setDefaultUncaughtExceptionHandler { thread, cause ->
        try {
            if (started.compareAndSet(false, true)) attemptCrashQuarantine(quarantine)
        } finally {
            previous?.uncaughtException(thread, cause)
        }
    }
}

private fun attemptCrashQuarantine(quarantine: () -> Unit) {
    // 插件重载可能正在等待出错线程，限制等待并由下次启动处置尚在执行的插件标记。
    val task = FutureTask { quarantine() }
    Thread(task, "oai-native-crash-quarantine").apply { isDaemon = true }.start()
    runCatching { task.get(QUARANTINE_WAIT_MILLIS, TimeUnit.MILLISECONDS) }.onFailure { failure ->
        when (failure) {
            is TimeoutException -> task.cancel(true)
            is InterruptedException -> {
                task.cancel(true)
                Thread.currentThread().interrupt()
            }
            is ExecutionException -> throw (failure.cause ?: failure)
            else -> throw failure
        }
    }
}
