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
    var healthy = true
        private set
    private val startedElapsed = clock.elapsedMs()
    private val startedEpoch = maxOf(clock.epochMs(), state.observedAtEpochMs)

    fun now(): Long = maxOf(
        clock.epochMs(), state.observedAtEpochMs,
        startedEpoch + (clock.elapsedMs() - startedElapsed).coerceAtLeast(0),
    )

    fun commit(next: PushStoredState) {
        var committed = false
        try {
            state = store.save(state.revision, next)
            committed = true
        } finally {
            if (!committed) {
                healthy = false
                onWriteFailure()
            }
        }
    }

    fun checkHealthy() {
        if (!healthy) throw PushStateUnavailable()
    }
}
