package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.diagnostics.ConnectionDelivery
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 记录在途的线格式字节数，不持有第二份消息，也不在收包线程等待消费者。 */
internal class RpcReceiveQueue<T>(
    private val generation: Long,
    private val stage: Stage,
    private val subscriber: Long = 0L,
) {
    enum class Stage { INCOMING, SUBSCRIBER }
    private class Entry<T>(val value: T, val size: Int, val at: Long)
    private val channel = Channel<Entry<T>>(128)
    private val depth = AtomicInteger()
    private val bytes = AtomicLong()
    private val highWater = AtomicInteger()
    private val peakBytes = AtomicLong()
    private val maxWaitMs = AtomicLong()

    fun offer(value: T, size: Int): ChannelResult<Unit> {
        val entry = Entry(value, size, System.nanoTime())
        val count = depth.incrementAndGet()
        val amount = bytes.addAndGet(size.toLong())
        val result = channel.trySend(entry)
        if (result.isFailure) {
            release(entry)
            if (!result.isClosed) report("FULL")
        } else {
            peakBytes.updateAndGet { maxOf(it, amount) }
            val previous = highWater.getAndUpdate { maxOf(it, count) }
            if (count >= 64 && previous < 64) report("BACKLOG")
        }
        return result
    }

    suspend fun consume(deliver: suspend (T) -> Unit) {
        for (entry in channel) {
            release(entry)
            val wait = (System.nanoTime() - entry.at) / 1_000_000
            maxWaitMs.updateAndGet { maxOf(it, wait) }
            deliver(entry.value)
        }
    }

    private fun release(entry: Entry<T>) {
        depth.decrementAndGet()
        bytes.addAndGet(-entry.size.toLong())
    }

    private fun report(result: String) = GatewayLog.connectionEvent(
        "RPC_QUEUE", generation, stage.name, result = result,
        fields = ConnectionDelivery.snapshot(generation) + mapOf("subscriber" to subscriber, "depth" to depth.get(), "queuedBytes" to bytes.get(),
            "peakBytes" to peakBytes.get(), "peakDepth" to highWater.get(), "maxWaitMs" to maxWaitMs.get()),
    )

    fun close(cause: Throwable? = null) {
        if (channel.close(cause) && highWater.get() >= 64) report("ENDED")
    }

    fun cancel() = channel.cancel()
}

// 对外保持原错误码，诊断保留本地投递阶段的特定原因。
internal fun rpcCloseReason(code: String, cause: Exception?): String {
    val known = (cause as? RemoteRpcException)?.code ?: code
    return when (known) {
        "EVENT_DELIVERY_FAILED", "EVENT_SEQUENCE_INVALID", "RPC_REQUEST_REPLAYED", "CLIENT_CLOSED",
        "RTC_CLOSED", "RTC_CHUNK_INVALID", "RTC_MESSAGE_HANDLER_FAILED", "RTC_SEND_REJECTED",
        "RTC_OWNER_CANCELLED", "RTC_SEND_FAILED", "RTC_SEND_CANCELLED", "RTC_SEND_TIMEOUT" -> known
        else -> safeRoleErrorCode(known, "OTHER")
    }
}
