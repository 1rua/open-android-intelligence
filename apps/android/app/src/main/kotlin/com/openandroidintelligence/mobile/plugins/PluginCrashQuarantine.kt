package com.openandroidintelligence.mobile.plugins

/** 原生插件隔离须在崩溃退出前尝试，随后交回进程原有异常处理链。 */
internal fun installNativeCrashQuarantine(quarantine: () -> Unit) {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, cause ->
        try {
            quarantine()
        } finally {
            previous?.uncaughtException(thread, cause)
        }
    }
}
