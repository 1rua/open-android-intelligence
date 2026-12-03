package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch

/** 一个仓储共用一条控制流，断开后等待显式重试。 */
internal class HarnessControlSubscriptions(scope: CoroutineScope, frames: () -> Flow<JsonValue>) {
    private val monitor = Any()
    private val updates = MutableSharedFlow<RemoteFollowFrame>()
    private val failure = RemoteSharedEventsStatus.Failed(
        ConversationFailure(ConversationFailureOrigin.UNKNOWN, "QUESTION_CONTROL_UNAVAILABLE"),
    )
    private var status: RemoteSharedEventsStatus? = null
    private var retry: CompletableDeferred<Unit>? = null

    private val reader = scope.launch(start = CoroutineStart.LAZY) {
        while (true) {
            frames().collect(::accept)
            val next = CompletableDeferred<Unit>()
            synchronized(monitor) {
                status = failure
                retry = next
            }
            updates.emit(RemoteFollowFrame(JsonValue.JNull, questionControlStatus = failure))
            next.await()
        }
    }

    fun subscribe(): Flow<RemoteFollowFrame> = updates.onSubscription {
        // 跟随流重开时同步当前状态，包括订阅暂停期间错过的就绪通知。
        synchronized(monitor) { status }?.let { emit(RemoteFollowFrame(JsonValue.JNull, questionControlStatus = it)) }
        reader.start()
    }

    fun restore() {
        val next = synchronized(monitor) { retry.also { retry = null } }
        next?.complete(Unit)
    }

    private suspend fun accept(value: JsonValue) {
        val type = value.text("type")
        if (type == "remote-stream-ready" || type == "remote-stream-closed") return
        // RPC 打开回执早于实际的控制流握手。收到 Host 基线才结束恢复状态。
        val ready = if (type == "baseline" && value.at("value")?.at("projections") is JsonValue.JObject) synchronized(monitor) {
            RemoteSharedEventsStatus.Ready.takeUnless { status == it }?.also { status = it }
        } else null
        updates.emit(RemoteFollowFrame(value, questionControlStatus = ready))
    }
}
