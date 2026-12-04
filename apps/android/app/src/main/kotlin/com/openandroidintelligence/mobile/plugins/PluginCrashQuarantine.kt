package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.mobile.diagnostics.BoundedCrashTask

private const val QUARANTINE_WAIT_MILLIS = 200L

/** 原生插件隔离须在崩溃退出前尝试，随后交回进程原有异常处理链。 */
internal fun installNativeCrashQuarantine(quarantine: () -> Unit) {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    val task = BoundedCrashTask("oai-native-crash-quarantine", quarantine)
    Thread.setDefaultUncaughtExceptionHandler { thread, cause ->
        try {
            task.await(QUARANTINE_WAIT_MILLIS)
        } finally {
            previous?.uncaughtException(thread, cause)
        }
    }
}
