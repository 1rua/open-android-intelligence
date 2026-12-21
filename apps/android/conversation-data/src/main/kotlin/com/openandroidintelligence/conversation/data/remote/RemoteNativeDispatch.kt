package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.acceptNativeFrame(value: JsonValue, method: String, source: Source): List<VerifiedConversationEvent> {
    val params = value.at("params") ?: obj()
    if (!matchesTimelineNativeSession(params, nativeSessionId)) return emptyList()
    val update = params.at("update") ?: params
    val kind = acpTimelineUpdateKind(update, method)
    if (RemoteBodyVisibility.isHidden(value)) return when (kind) {
        "user_message_chunk" -> beforeAcpUserChunk(update.acpUserMessageId(), source)
        else -> emptyList()
    }
    val explicit = explicitNativeFrameTurn(params, update)
    val turn = explicit ?: implicitFrameTurn(source, kind)
    if (dropsFailedNativeContent(method, kind, turn, source)) return emptyList()
    if (kind in ACP_TOOL_UPDATE_KINDS) {
        return acceptNativeAcpToolFrame(params, update, source, explicit, currentTurn(source), isUpdate = kind == "tool_call_update")
    }
    val frameTurn = nativeFrameProjectionTurn(turn, explicit != null, kind, source.historical) { terminal(it) != null }
    return inToolTurn(frameTurn) { nativeFrames.project(method, params, source) }
}

/** 补帧中没有轮次号的用户消息继承外层终态的轮次，其余帧沿用当前会话的轮次。 */
private fun RemoteTimelineProjection.implicitFrameTurn(source: Source, kind: String?): String? {
    if (source.catchUpReplay && kind == "user_message_chunk") return toolTurn ?: currentTurn(source)
    return currentTurn(source)
}

private fun RemoteTimelineProjection.dropsFailedNativeContent(method: String, acpKind: String?, turn: String?, source: Source): Boolean =
    !source.historical && turn?.let(::terminal)?.state == GenerationState.FAILED &&
        isFailedNativeContentKind(method, acpKind)

private fun RemoteTimelineProjection.acceptNativeAcpToolFrame(
    params: JsonValue,
    update: JsonValue,
    source: Source,
    explicit: String?,
    active: String?,
    isUpdate: Boolean,
): List<VerifiedConversationEvent> {
    if (isHiddenAcpTimelineUpdate(params, update)) return emptyList()
    val callId = extractToolCallId(update)
    val prior = if (isUpdate && explicit == null) priorAcpCallTurn(callId, active) else null
    if (!source.historical && explicit == null && callId != null) {
        return acceptLiveImplicitAcpToolFrame(params, update, source, callId, active, prior, isUpdate)
    }
    return inToolTurn(explicit ?: prior ?: active) { nativeFrames.project("session/update", params, source) }
}

private fun RemoteTimelineProjection.priorAcpCallTurn(callId: String?, active: String?): String? {
    // 旧 ACP 更新不带轮次，只有已知且仍唯一的调用才能回写旧轮次。
    if (callId == null || inToolTurn(active) { callId in knownTools }) return null
    return inToolTurn(null) { toolGenerationByCallId[callId] }
}

private fun RemoteTimelineProjection.acceptLiveImplicitAcpToolFrame(
    params: JsonValue,
    update: JsonValue,
    source: Source,
    callId: String,
    active: String?,
    prior: String?,
    isUpdate: Boolean,
): List<VerifiedConversationEvent> {
    if (isUpdate && prior == null && (active == null || terminal(active) != null) &&
        !inToolTurn(active) { callId in knownTools }) {
        // 没有活跃轮次时，等同 ID 的开始帧到达后再认领结果。
        bufferAcpToolUpdate(update, callId, source, unclaimed = true)
        return emptyList()
    }
    val turn = if (isUpdate) prior ?: active else ensureAcpLiveGeneration()
    return inToolTurn(turn) { nativeFrames.project("session/update", params, source) }
}

internal fun RemoteTimelineProjection.bufferAcpToolUpdate(update: JsonValue, callId: String, source: Source, unclaimed: Boolean = false) {
    val failed = isToolResultFailed(update)
    val status = when {
        failed -> NativeExecutionStatus.FAILED
        isToolBlockCompleted(update) -> NativeExecutionStatus.COMPLETED
        else -> NativeExecutionStatus.RUNNING
    }
    bufferPendingToolResult(callId, extractToolOutput(update), failed, status, source.time, unclaimedAcp = unclaimed,
        fileChanges = RemoteFileChangeExtractor.toolChanges(update, extractToolName(update, allowGenericFallback = false), toolArgumentsNode(update), callId))
}
