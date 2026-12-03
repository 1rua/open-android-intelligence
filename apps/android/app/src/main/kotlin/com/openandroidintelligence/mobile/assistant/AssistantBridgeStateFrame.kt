package com.openandroidintelligence.mobile.assistant

import android.os.Bundle
import android.os.Message
import android.os.RemoteException
import android.os.TransactionTooLargeException
import android.util.Log
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantNoticeDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantWireBudget
import com.openandroidintelligence.conversation.assistant.encodeState
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import org.json.JSONException

private const val BRIDGE_LOG_TAG = "AssistantBridgeService"

/** 发送同一会话的状态投影，Binder 超限时仅剥离文件正文并重发同一修订。 */
internal fun publishAssistantStateFrame(
    dto: AssistantStateDto,
    token: String,
    turnFileChanges: Map<String, TurnFileChangeSummary>,
    send: (Message) -> Unit,
    onSendFailure: () -> Unit,
) {
    val state = dto.copy(
        turnFileChangesByGeneration = if (dto.sessionReady) {
            turnFileChanges.mapValues { (_, summary) -> summary.toAssistantDto() }
        } else emptyMap(),
    )
    val budgeted = AssistantWireBudget.applyFileChangesBudget(state)
    val payload = try {
        encodeState(budgeted)
    } catch (failure: JSONException) {
        Log.w(BRIDGE_LOG_TAG, "ASSISTANT_STATE_ENCODE_FAILED", failure)
        return
    }
    try {
        sendWithMetadataFallback(budgeted, token, payload, send)
    } catch (failure: RemoteException) {
        Log.w(BRIDGE_LOG_TAG, "ASSISTANT_STATE_SEND_FAILED", failure)
        onSendFailure()
    } catch (failure: JSONException) {
        Log.w(BRIDGE_LOG_TAG, "ASSISTANT_STATE_RETRY_ENCODE_FAILED", failure)
        onSendFailure()
    }
}

private fun sendWithMetadataFallback(
    state: AssistantStateDto, token: String, payload: String, send: (Message) -> Unit,
) {
    val firstFrame = stateFrame(token, payload)
    try {
        send(firstFrame)
    } catch (failure: TransactionTooLargeException) {
        Log.w(BRIDGE_LOG_TAG, "ASSISTANT_STATE_TRANSACTION_TOO_LARGE", failure)
        val metadataOnly = AssistantWireBudget.applyFileChangesBudget(state, metadataOnly = true)
        send(stateFrame(token, encodeState(metadataOnly)))
    }
}

private fun stateFrame(token: String, payload: String): Message = Message.obtain().apply {
    data = Bundle().apply {
        putInt("version", ASSISTANT_BRIDGE_VERSION)
        putString("token", token)
        putString("state", payload)
    }
}

/**
 * 文件附件批次的校验与去重（纯函数，便于直接单测）。
 *
 * 与屏幕/语音的字节管道不同，文件附件只传 URI：主进程按 URI 直接读文件
 * （同 UID + 持久化读授权）。`count` 必须等于去重后的实际条数 —— 不一致说明发送方
 * 与本端对批次的理解已经分裂，宁可整批拒绝，也不猜哪一半是对的。
 *
 * @return 去重后的 URI 列表；空列表、超过上限或计数不一致时返回 null。
 */
internal fun fileAttachmentUris(uris: Array<String>?, count: Int): List<String>? {
    val distinct = uris.orEmpty().mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
    if (distinct.isEmpty() || distinct.size > MAX_COMPOSER_ATTACHMENTS) return null
    if (count != distinct.size) return null
    return distinct
}

/** 把运行时提示折成稳定诊断码 + 原文；非诊断码前缀统一为 `ASSISTANT_NOTICE`。 */
internal fun noticeFor(message: String): AssistantNoticeDto {
    val separator = message.indexOf(':')
    val candidate = if (separator in 1..64) message.substring(0, separator) else ""
    val stable = candidate.isNotEmpty() && candidate.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
    return if (stable) AssistantNoticeDto(candidate, message) else AssistantNoticeDto("ASSISTANT_NOTICE", message)
}
