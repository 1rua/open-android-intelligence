package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.ConnectionDelivery.Stage as WaitStage
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

/** 就地派发，订阅方处理完事件或取消后才结算提交屏障。 */
internal class RemoteConversationEventSubscribers(
    scope: CoroutineScope,
    generation: Long,
    private val inFlightEventBarriers: MutableStateFlow<Int>,
) {
    private data class DispatchedEvent(val event: VerifiedConversationEvent, val ack: CompletableDeferred<Unit>)

    // 直接迭代写时复制快照，避免最后一个订阅退出时分两次读取大小和元素。
    private val subscribers = CopyOnWriteArrayList<Channel<DispatchedEvent>>()
    @Volatile private var closed = false
    private val diagnostics = RemoteStreamDiagnostics(generation, scope)

    suspend fun observeOnEvent(block: suspend () -> Unit) {
        diagnostics.observeWait(WaitStage.REPOSITORY_ON_EVENT, block)
    }

    suspend fun publish(event: VerifiedConversationEvent) {
        for (channel in subscribers) {
            val ack = CompletableDeferred<Unit>()
            inFlightEventBarriers.update { it + 1 }
            ack.invokeOnCompletion { inFlightEventBarriers.update { count -> (count - 1).coerceAtLeast(0) } }
            val item = DispatchedEvent(event, ack)
            val sent = channel.trySend(item)
            if (sent.isSuccess) continue
            if (sent.isClosed) {
                ack.complete(Unit)
                currentCoroutineContext().ensureActive()
                continue
            }
            runCatching {
                diagnostics.observeWait(WaitStage.REPOSITORY_SEND) { channel.send(item) }
            }.onFailure { failure ->
                // 订阅关闭时结算屏障，发布协程自身的取消则继续传播。
                if (failure !is ClosedSendChannelException && failure !is CancellationException) throw failure
                ack.complete(Unit)
                if (failure is CancellationException) currentCoroutineContext().ensureActive()
            }
        }
    }

    fun observe(): Flow<VerifiedConversationEvent> = flow {
        val channel = Channel<DispatchedEvent>(
            capacity = SUBSCRIBER_BUFFER,
            onUndeliveredElement = { it.ack.complete(Unit) },
        )
        subscribers.add(channel)
        try {
            // 先登记再检查关闭标志，确保与关闭并发时也能结束收集。
            if (closed) return@flow
            for (item in channel) {
                try {
                    diagnostics.observeWait(WaitStage.REPOSITORY_CONSUME) { emit(item.event) }
                } finally {
                    item.ack.complete(Unit)
                }
            }
        } finally {
            subscribers.remove(channel)
            channel.cancel()
        }
    }

    fun close() {
        closed = true
        diagnostics.close()
        for (channel in subscribers) channel.cancel()
        subscribers.clear()
    }

    private companion object {
        const val SUBSCRIBER_BUFFER = 8
    }
}
