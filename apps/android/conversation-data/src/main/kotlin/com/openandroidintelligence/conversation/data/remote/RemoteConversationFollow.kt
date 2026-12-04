package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue

internal data class RemoteFollowTurnEnd(
    val generationId: String,
    val submittedGenerationId: String?,
    val newTerminal: Boolean,
)

internal fun RemoteTimelineProjection.applyFollowFrame(
    frame: JsonValue,
    approvals: List<VerifiedConversationEvent>,
): Pair<List<VerifiedConversationEvent>, RemoteFollowTurnEnd?> {
    val previous = generationId
    val wasTerminal = previous?.let(::terminal) != null
    val decoded = accept(frame)
    if (approvals.any { it is VerifiedConversationEvent.ApprovalRequested || it is VerifiedConversationEvent.ApprovalTextFallback }) {
        markApprovalRequested()
    }
    val ended = terminalGeneration?.first?.takeIf { it == generationId }?.let { id ->
        val alias = previous?.takeIf { it != id && resolveGeneration(it) == id }
        RemoteFollowTurnEnd(id, alias ?: submittedGenerationId, !wasTerminal || id != previous)
    }
    return decoded to ended
}

internal fun JsonValue.isAcpTurnUpdate(): Boolean {
    if (text("method") != "session/update") return false
    val params = at("params") ?: return false
    val update = params.at("update") ?: params
    return (update.text("sessionUpdate") ?: update.text("type")) in setOf(
        "user_message_chunk", "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought",
        "tool_call", "tool_call_update", "prompt_completed", "prompt_failed",
    )
}

internal fun JsonValue.sessionErrorArgs(sessionId: String): List<JsonValue>? {
    if (text("type") != "emit" || text("event") != "api-session/error") return null
    return array("args")?.takeIf { it.firstOrNull()?.stringValue() == sessionId }
}

internal fun Exception.followFailure(): ConversationFailure {
    if (this is RemoteRpcException && origin == RemoteRpcFailureOrigin.LOCAL_TRANSPORT && code == "RPC_TIMEOUT") {
        return ConversationFailure(ConversationFailureOrigin.UNKNOWN, code)
    }
    return conversationFailure() ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
}

/** 只合并显示内容，从会话提示文本绝不推导轮次归属或执行结果。 */
internal fun ConversationFailure.containsNotice(notice: ConversationFailure): Boolean {
    val text = notice.message ?: notice.rawText ?: return false
    return text == message || text == rawText || text == details
}
