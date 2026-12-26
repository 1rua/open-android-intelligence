package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.schema.JsonValue

// ACP 与 Codex 每个文本块最多 262144 个字符，ACP 每次最多 16 个块。
internal const val PROMPT_TEXT_LIMIT = 256 * 1024
internal const val ACP_PROMPT_BLOCK_LIMIT = 16

internal fun unsentPromptError(code: String) = RemoteSessionException(code, deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)

/** 先算上合并时插入的换行，避免构造过长字符串或提前上传文件。 */
internal fun RemoteConversationRepository.validateBatch(batch: MessageBatch) {
    if (carrier is AcpSessionCarrier || carrier is CodexSessionCarrier) {
        val length = batch.messages.sumOf { it.text.length.toLong() } + batch.messages.size - 1
        val attachments = batch.messages.sumOf { it.attachmentIds.size.toLong() }
        validatePromptSize(length, attachments)
    }
    if (carrier !is AcpSessionCarrier && carrier !is HarnessSessionCarrier) return
    val images = batch.messages.sumOf { it.attachmentIds.count(isImageAttachment).toLong() }
    if (images == 0L) return
    // 合并前先用当前连接已知的限制。首次 DSH 提交仍在派发前按目标会话补查。
    val limits = if (carrier is HarnessSessionCarrier) carrier.cachedImageLimits() else carrier.imageLimits()
    limits.validateImageCount(images)
}

private fun RemoteConversationRepository.validatePromptSize(length: Long, attachments: Long) {
    if (carrier !is AcpSessionCarrier && carrier !is CodexSessionCarrier) return
    if (length > PROMPT_TEXT_LIMIT) throw unsentPromptError("MESSAGE_TEXT_TOO_LONG")
    if (carrier !is AcpSessionCarrier) return
    val blocks = attachments + if (length > 0) 1 else 0
    if (blocks > ACP_PROMPT_BLOCK_LIMIT) throw unsentPromptError("ATTACHMENT_COUNT_EXCEEDED")
}

/** 暂存里有原始类型时先限制图片数量，避免一次读入过多原图。 */
internal suspend fun RemoteConversationRepository.validateSubmission(id: String, message: OutgoingMessage) {
    validatePromptSize(message.text.length.toLong(), message.attachmentIds.size.toLong())
    val images = message.attachmentIds.count(isImageAttachment)
    if (images == 0) return
    val limits = if (carrier is HarnessSessionCarrier) {
        prepareAttachment { carrier.loadImageLimits(RemoteLocalIds.decode(id)) }
    } else carrier.imageLimits()
    limits.validateImageCount(images.toLong())
}

private fun RemoteImageLimits.validateImageCount(images: Long) {
    if (!supportsImages) throw unsentPromptError("IMAGE_ATTACHMENT_UNSUPPORTED")
    if (images > maxImagesPerMessage) throw unsentPromptError("ATTACHMENT_COUNT_EXCEEDED")
}

/** 按最终传输的块检查，含设备来源和工作区文件生成的文本。 */
internal fun validateAcpPrompt(content: List<JsonValue>) {
    if (content.size > ACP_PROMPT_BLOCK_LIMIT || content.count { it.text("type") == "image" } > ACP_IMAGE_LIMIT) {
        throw unsentPromptError("ATTACHMENT_COUNT_EXCEEDED")
    }
    validatePromptText(content)
}

internal fun validatePromptText(content: List<JsonValue>) {
    if (content.any { it.text("type") == "text" && it.text("text").orEmpty().length > PROMPT_TEXT_LIMIT }) {
        throw unsentPromptError("MESSAGE_TEXT_TOO_LONG")
    }
}
