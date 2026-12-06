package com.openandroidintelligence.assistant

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 登记当前会话尚未进入 Messenger 队列的屏幕附件准备。 */
internal class AssistantScreenPreparation(private val onIdle: () -> Unit = {}) {
    private val pending = ConcurrentHashMap.newKeySet<Ticket>()

    val hasPending: Boolean get() = pending.isNotEmpty()

    fun begin(): Ticket = Ticket().also { pending.add(it) }

    fun clear() {
        if (pending.isEmpty()) return
        pending.clear()
        onIdle()
    }

    inner class Ticket : AutoCloseable {
        val isPending: Boolean get() = this in pending

        override fun close() {
            if (pending.remove(this) && !hasPending) onIdle()
        }
    }
}

/** 松手或点确认时同步登记，界面退出导致协程取消也会释放登记。 */
internal fun CoroutineScope.launchPreparingScreen(
    beginPreparation: (() -> AutoCloseable)?,
    block: suspend CoroutineScope.(AutoCloseable?) -> Unit,
) {
    val ticket = beginPreparation?.invoke()
    launch { block(ticket) }.invokeOnCompletion { ticket?.close() }
}
