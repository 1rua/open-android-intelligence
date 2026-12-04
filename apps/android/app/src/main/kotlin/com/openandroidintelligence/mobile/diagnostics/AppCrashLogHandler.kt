package com.openandroidintelligence.mobile.diagnostics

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
