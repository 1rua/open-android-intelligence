package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantNoticeDto
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.state.WorkbenchUiState

internal fun WorkbenchUiState?.assistantComposerAttachments(): List<AssistantAttachmentDto> =
    this?.composerAttachments.orEmpty().map { it.toAssistantDto() }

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
