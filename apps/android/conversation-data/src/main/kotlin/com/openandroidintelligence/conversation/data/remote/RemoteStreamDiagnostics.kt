package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.diagnostics.ConnectionDelivery
import com.openandroidintelligence.gateway.diagnostics.ConnectionDelivery.Stage as WaitStage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 只记录本机连接代次、操作编号和耗时。操作编号不取自远端或会话数据。 */
internal class RemoteStreamDiagnostics(private val generation: Long, private val scope: CoroutineScope) {
    private enum class Result { STARTED, WAITING, COMPLETED, FAILED, CANCELLED }

    private class Wait(val stage: WaitStage) {
        val start = System.nanoTime()
        var operation: Long? = null
        fun durationMs(): Long = (System.nanoTime() - start) / 1_000_000L
    }

    private val lock = Any()
    private val waits = mutableSetOf<Wait>()
    private var reporter: Job? = null
    private var closed = false

    suspend fun <T> readTransfer(block: suspend () -> T): T {
        if (GatewayLog.sink == null) return block()
        val operation = operations.incrementAndGet()
        val started = System.nanoTime()
        record("STREAM_TRANSFER_READ", "CHUNKED_FRAME", operation, Result.STARTED, 0L)
        return recordOutcome(block) { result ->
            record("STREAM_TRANSFER_READ", "CHUNKED_FRAME", operation, result, (System.nanoTime() - started) / 1_000_000L)
        }
    }

    suspend fun <T> observeWait(stage: WaitStage, block: suspend () -> T): T {
        if (GatewayLog.sink == null) return block()
        val wait = register(stage) ?: return block()
        return ConnectionDelivery.observe(generation, stage) { recordOutcome(block) { finish(wait, it) } }
    }

    private fun register(stage: WaitStage): Wait? {
        val wait = Wait(stage)
        val start = synchronized(lock) {
            if (closed) return null
            waits.add(wait)
            if (reporter != null) null
            else scope.launch(start = CoroutineStart.LAZY) { reportWaits() }.also { reporter = it }
        }
        start?.start()
        return wait
    }

    // 一次检查覆盖多个等待，已报告的操作不重复计时。
    private suspend fun reportWaits() {
        while (true) {
            val candidates = synchronized(lock) {
                waits.filter { it.operation == null }.also { if (it.isEmpty()) reporter = null }
            }
            if (candidates.isEmpty()) return
            delay(SLOW_WAIT_MS)
            synchronized(lock) {
                candidates.filter(waits::contains).forEach { wait ->
                    val operation = operations.incrementAndGet()
                    wait.operation = operation
                    recordWait(wait, operation, Result.WAITING, wait.durationMs())
                }
            }
        }
    }

    private fun finish(wait: Wait, result: Result) = synchronized(lock) {
        waits.remove(wait)
        val duration = wait.durationMs()
        val operation = wait.operation ?: if (duration >= SLOW_WAIT_MS) operations.incrementAndGet() else return@synchronized
        recordWait(wait, operation, result, duration)
    }

    fun close() = synchronized(lock) {
        closed = true
        reporter?.cancel()
        reporter = null
    }

    private suspend fun <T> recordOutcome(block: suspend () -> T, onFinish: (Result) -> Unit): T {
        var result = Result.FAILED
        try {
            return block().also { result = Result.COMPLETED }
        } catch (cancelled: CancellationException) {
            result = Result.CANCELLED
            throw cancelled
        } finally {
            onFinish(result)
        }
    }

    private fun recordWait(wait: Wait, operation: Long, result: Result, durationMs: Long) =
        record("STREAM_BACKPRESSURE", wait.stage.name, operation, result, durationMs)

    private fun record(type: String, reason: String, operation: Long, result: Result, durationMs: Long) {
        GatewayLog.connectionEvent(
            type, generation, reason, result = result.name,
            fields = mapOf("operation" to operation, "durationMs" to durationMs),
        )
    }

    private companion object {
        const val SLOW_WAIT_MS = 250L
        val operations = AtomicLong()
    }
}
