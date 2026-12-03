package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import java.util.WeakHashMap
import kotlinx.coroutines.sync.Mutex

/** 切换工作区时旧仓储的停止请求须先完成，之后同一连接才可开启新订阅。 */
internal class QuestionConnectionLocks {
    val harnessControl = Mutex()
    val cursorAttention = Mutex()
}

private val locks = WeakHashMap<RemoteRpcChannel, QuestionConnectionLocks>()

internal fun questionConnectionLocks(channel: RemoteRpcChannel): QuestionConnectionLocks =
    synchronized(locks) { locks.getOrPut(channel, ::QuestionConnectionLocks) }
