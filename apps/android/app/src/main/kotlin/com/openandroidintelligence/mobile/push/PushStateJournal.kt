package com.openandroidintelligence.mobile.push

/** 队列与回执在同一把锁下交换加密后的完整状态。 */
internal class PushStateJournal(
    private val store: EncryptedPushStateStore,
    private val clock: PushClock,
    private val onWriteFailure: () -> Unit,
) {
    val lock = Any()
    var state = store.load()
        private set
    private var available = true
    private var configurationRetryPending = false
    val healthy get() = available && !configurationRetryPending
    private val startedElapsed = clock.elapsedMs()
    private val startedEpoch = maxOf(clock.epochMs(), state.observedAtEpochMs)

    fun now(): Long = maxOf(
        clock.epochMs(), state.observedAtEpochMs,
        startedEpoch + (clock.elapsedMs() - startedElapsed).coerceAtLeast(0),
    )

    fun commit(next: PushStoredState) {
        state = writeOrClose { store.save(state.revision, next) }
    }

    fun commitConfiguration(next: PushStoredState) {
        val result = writeOrClose { store.saveConfiguration(state, next) }
        if (result.isFailure) {
            // 已验证的原账本可供设置页读取，推送仍暂停到实际保存成功。
            configurationRetryPending = true
            onWriteFailure()
        }
        state = result.getOrThrow()
        configurationRetryPending = false
    }

    private inline fun <T> writeOrClose(write: () -> T): T {
        var completed = false
        try {
            val result = write()
            completed = true
            return result
        } finally {
            if (!completed) {
                available = false
                onWriteFailure()
            }
        }
    }

    fun checkHealthy() {
        if (!healthy) throw PushStateUnavailable()
    }

    fun checkConfigurationAvailable() {
        if (!available) throw PushStateUnavailable()
    }
}
