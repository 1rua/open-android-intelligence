package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.supervisorScope

enum class RemotePushResult { DELIVERED, REJECTED, TOO_LARGE, UNKNOWN }

/** 推送只向已有会话提交一条完整文本。各后端独立核验投递回执。 */
suspend fun RemoteSessionCarrier.dispatchPushText(
    sessionId: String, requestId: String, text: String, beforeDispatch: suspend () -> Unit,
): RemotePushResult {
    // 固定 Host 对单个文本块按 UTF-16 码元计数，包括标题、来源、时间和换行。
    if ((this is AcpSessionCarrier || this is CodexSessionCarrier) && text.length > MAX_PUSH_TEXT_UNITS) {
        return RemotePushResult.TOO_LARGE
    }
    val content = listOf(obj("type" to "text", "text" to text))
    return when (this) {
        is AcpSessionCarrier -> pushAndAwaitTerminal(sessionId, requestId, content, beforeDispatch)
        is CodexSessionCarrier -> {
            val result = sendPrompt(sessionId, content, model = null, beforeDispatch, verifyResumedThread = true)
            if (result.at("turn")?.nonBlankText("id") != null) RemotePushResult.DELIVERED else RemotePushResult.UNKNOWN
        }
        is HarnessSessionCarrier -> {
            val receipt = dispatchPrompt(sessionId, requestId, content, model = null, beforeDispatch = beforeDispatch)
            if (receipt.flag("accepted") == true) RemotePushResult.DELIVERED else RemotePushResult.UNKNOWN
        }
        else -> throw RemoteSessionException("PUSH_BACKEND_UNAVAILABLE")
    }
}

private suspend fun AcpSessionCarrier.pushAndAwaitTerminal(
    sessionId: String, requestId: String, content: List<JsonValue>, beforeDispatch: suspend () -> Unit,
): RemotePushResult = supervisorScope {
    val turn = CompletableDeferred<String>()
    // 原连接会直接收到会话事件。先订阅，避免很快完成的轮次先于受理回执抵达。
    val terminal = async(start = CoroutineStart.UNDISPATCHED) {
        channel.events.mapNotNull { it.pushTerminal(sessionId, requestId) }
            .firstOrNull { it.text("turnId") == turn.await() }
    }
    try {
        val receipt = pushPrompt(sessionId, requestId, content, beforeDispatch)
        val id = receipt.text("turnId")?.takeIf(String::isNotBlank)
        if (receipt.flag("accepted") != true || receipt.text("stopReason") != "in_progress" || id == null) {
            return@supervisorScope RemotePushResult.UNKNOWN
        }
        turn.complete(id)
        val update = terminal.await() ?: return@supervisorScope RemotePushResult.UNKNOWN
        when {
            update.text("sessionUpdate") == "prompt_failed" -> RemotePushResult.REJECTED
            update.text("stopReason") == "end_turn" -> RemotePushResult.DELIVERED
            else -> RemotePushResult.UNKNOWN
        }
    } finally {
        terminal.cancel()
    }
}

private fun RemoteRpcEvent.pushTerminal(sessionId: String, requestId: String): JsonValue? {
    if (event != "agent.acp.frame" || data.text("streamId") != "session:$sessionId") return null
    if (data.at("replayed") != null && data.flag("replayed") != false) return null
    return data.at("frame")?.pushUpdate(sessionId, requestId)
}

private fun JsonValue.pushUpdate(sessionId: String, requestId: String): JsonValue? {
    val params = at("params") ?: return null
    if (text("method") != "session/update" || params.text("sessionId") != sessionId) return null
    val update = params.at("update") ?: return null
    if (update.text("clientRequestId") != requestId) return null
    return update.takeIf { it.text("sessionUpdate") in terminalKinds }
}

private val terminalKinds = setOf("prompt_failed", "prompt_completed")
private const val MAX_PUSH_TEXT_UNITS = 256 * 1024
