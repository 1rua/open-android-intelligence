package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import java.util.WeakHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Host 按连接开关通知。仅在首次加入和最后退出时持锁，多个后端可同时接收移除事件。 */
internal class QuestionConnectionLocks {
    val harnessControl = Mutex()
    // Cursor 需要先移交旧工作区的订阅，再接管新会话。其他 ACP 工作区可以常驻并存。
    val cursorHandoff = Mutex()
    private val attention = Mutex()
    private var subscribers = 0
    private var revision = 0L

    suspend fun withAcpAttention(rpc: RemoteRpcChannel, collect: suspend (Long) -> Unit) {
        val initial = attention.withLock {
            if (subscribers == 0) revision = openAttention(rpc) ?: return
            subscribers++
            revision
        }
        try {
            collect(initial)
        } finally {
            withContext(NonCancellable) {
                attention.withLock {
                    if (--subscribers == 0) stopAttention(rpc)
                }
            }
        }
    }

    private suspend fun openAttention(rpc: RemoteRpcChannel): Long? {
        var initial: Long? = null
        try {
            initial = rpc.invoke("attention.follow", obj("enabled" to true), timeoutMs = 5_000).number("revision")
            return initial
        } finally {
            // 取消或应答不完整时，也要在下一次开启之前撤销可能已生效的订阅。
            if (initial == null) withContext(NonCancellable) { stopAttention(rpc) }
        }
    }

    private suspend fun stopAttention(rpc: RemoteRpcChannel) {
        remoteOperation { rpc.invoke("attention.unfollow", obj(), timeoutMs = 5_000) }.onFailure {
            GatewayLog.protocolEvidence("question.attention", mapOf("code" to "QUESTION_ATTENTION_CLOSE_FAILED"))
        }
    }
}

private val locks = WeakHashMap<RemoteRpcChannel, QuestionConnectionLocks>()

internal fun questionConnectionLocks(channel: RemoteRpcChannel): QuestionConnectionLocks =
    synchronized(locks) { locks.getOrPut(channel, ::QuestionConnectionLocks) }
