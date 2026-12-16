package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelIterator

/** 在有界队列中随帧保存回调时刻，消费者仍按原顺序读取。 */
internal class RemoteSocketFrames(private val onConsumed: (Long) -> Unit) {
    private class Arrival(val frame: RemoteControlFrame, val atMs: Long)
    private val queued = Channel<Arrival>(CAPACITY)

    fun trySend(frame: RemoteControlFrame, atMs: Long) = queued.trySend(Arrival(frame, atMs))

    suspend fun receive(): RemoteControlFrame = consume(queued.receive())

    operator fun iterator(): ChannelIterator<RemoteControlFrame> {
        val pending = queued.iterator()
        return object : ChannelIterator<RemoteControlFrame> {
            override suspend fun hasNext(): Boolean = pending.hasNext()
            override fun next(): RemoteControlFrame = consume(pending.next())
        }
    }

    fun close(cause: Throwable? = null) = queued.close(cause)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun invokeOnClose(handler: (Throwable?) -> Unit) = queued.invokeOnClose(handler)

    private fun consume(arrival: Arrival): RemoteControlFrame {
        onConsumed(arrival.atMs)
        return arrival.frame
    }

    companion object {
        const val CAPACITY = 128
    }
}
