package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue

/** 将消息信封、发送者声明和正文来源校验放在同一个入口。 */
internal class RemoteMessageFrame(
    val envelope: JsonValue,
    private val fallbackRole: String,
    private val inheritsHumanSource: Boolean,
    private val requireAssistantBlockSource: Boolean,
    private val inheritsAcpArchiveText: Boolean,
) {
    val body: JsonValue = envelope.at("message") ?: envelope
    val nativeId: String? = body.nonBlankText("id")
    private val metadata = body.at("metadata") ?: envelope.at("metadata")
    private val author = body.at("author")
    val role: String = ContextInjectionFilter.canonicalSender(firstPresentText(
        body.text("sender"), body.text("role"), author?.text("role"), author?.text("sender"),
        envelope.text("sender"), envelope.text("role"), metadata?.text("role"), metadata?.text("sender"),
    ) ?: fallbackRole)
    val visibility: String? = firstNonBlankText(
        body.text("visibility"), body.text("displayVisibility"), envelope.text("visibility"), metadata?.text("visibility"),
    )
    val messageType: String? = firstNonBlankText(
        body.text("messageType"), body.text("message_type"), body.text("kind"), body.text("type"),
        envelope.text("messageType"), envelope.text("message_type"),
        metadata?.text("messageType"), metadata?.text("message_type"), metadata?.text("kind"),
    )
    private val blocks: List<JsonValue> = body.array("content") ?: body.array("input").orEmpty()
    val isToolResult: Boolean = body.isTimelineToolResult(role, messageType)
    private val requiresVerifiedAssistantBody = requireAssistantBlockSource && role == "assistant"

    fun id(sequence: Long?): String =
        nativeId ?: sequence?.let { "event-message:$it" } ?: throw RemoteSessionException("REMOTE_MESSAGE_ID_MISSING")

    fun rejectsEnvelope(): Boolean = (!isToolResult && role != fallbackRole) ||
        RemoteBodyVisibility.isHidden(envelope, isToolResult) || RemoteBodyVisibility.isHidden(body, isToolResult)

    fun rejectsAssistantBody(): Boolean = role == "assistant" && !isToolResult &&
        (!RemoteBodyVisibility.allowsAssistantBody(envelope) || !RemoteBodyVisibility.allowsAssistantBody(body))

    fun visibleBlocks(): List<JsonValue> = when {
        role == "user" && !isToolResult -> visibleUserBlocks()
        requireAssistantBlockSource && !isToolResult -> blocks.filter(::isVerifiedArchiveBlock)
        role == "assistant" -> blocks.filter {
            it.text("type") !in ASSISTANT_BODY_BLOCK_TYPES || RemoteBodyVisibility.allowsAssistantBody(it)
        }
        else -> blocks
    }

    fun extraToolCalls(): List<JsonValue> =
        if (role == "assistant") body.array("tool_calls") ?: body.array("toolCalls").orEmpty() else emptyList()

    fun rawParts(extracted: List<MessagePart>): List<MessagePart> {
        if (extracted.isNotEmpty()) return extracted
        if (blocks.isNotEmpty() || (role == "user" && !inheritsHumanSource) || requireAssistantBlockSource) return emptyList()
        return listOfNotNull(body.text("text")?.let { MessagePart.Text(it) })
    }

    fun hasExplicitlyHiddenBody(): Boolean = requiresVerifiedAssistantBody && blocks.any {
        it.text("type") in ASSISTANT_BODY_BLOCK_TYPES && RemoteBodyVisibility.isHidden(it)
    }

    // 归档正文缺证时保留已验证正文，明确撤回时仅展示本帧核验通过的内容。
    fun hasUnverifiedBody(parts: List<MessagePart>): Boolean = requiresVerifiedAssistantBody && !hasExplicitlyHiddenBody() &&
        (parts.none { it is MessagePart.Text } || blocks.any(::hasUnverifiedText))

    private fun hasUnverifiedText(block: JsonValue): Boolean =
        block.text("type") in TEXT_BLOCK_TYPES && !block.text("text").isNullOrEmpty() &&
            RemoteBodyVisibility.allowsAssistantBody(block) && !hasVerifiedAssistantBlockSource(block)

    private fun visibleUserBlocks(): List<JsonValue> {
        val hasUserEnvelope = envelope.hasDurableHumanSource(body)
        return blocks.filter { block ->
            // Codex 历史把用户来源放在消息外层，结构化附件仍须经过独立媒体校验。
            val inherits = inheritsHumanSource || inheritsArchiveText(block) || hasUserEnvelope && block.isStructuredAttachment()
            RemoteBodyVisibility.allowsUserBlock(block, inherits)
        }
    }

    private fun isVerifiedArchiveBlock(block: JsonValue): Boolean {
        val type = block.text("type")
        return type in TOOL_USE_BLOCK_TYPES || type in TOOL_RESULT_BLOCK_TYPES || type in ATTACHMENT_BLOCK_TYPES ||
            hasVerifiedAssistantBlockSource(block)
    }

    private fun hasVerifiedAssistantBlockSource(block: JsonValue): Boolean =
        RemoteBodyVisibility.hasAssistantBlockSource(block) || inheritsArchiveText(block)

    private fun inheritsArchiveText(block: JsonValue): Boolean = inheritsAcpArchiveText && block.isPlainAcpArchiveText()
}

private fun JsonValue.isStructuredAttachment(): Boolean =
    text("type") in ATTACHMENT_BLOCK_TYPES && at("attachment")?.nonBlankText("attachmentId") != null

internal fun JsonValue.canLinkLocalCodexBody(envelope: JsonValue, blocks: List<JsonValue>): Boolean =
    RemoteBodyVisibility.allowsUserBlock(envelope, inheritsHumanSource = true) &&
        RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = true) &&
        blocks.all { RemoteBodyVisibility.allowsUserBlock(it, inheritsHumanSource = true) }

/** Host 聚合的普通文本块只有类型与正文，有扩展字段的块继续独立核对来源。 */
private fun JsonValue.isPlainAcpArchiveText(): Boolean =
    this is JsonValue.JObject && fields.size == 2 && text("type") == "text" && text("text") != null

internal fun JsonValue.isTimelineToolResult(
    role: String? = text("role") ?: text("sender"),
    kind: String? = text("messageType") ?: text("message_type") ?: text("kind") ?: text("type"),
): Boolean = role?.lowercase() in setOf("tool", "tool_result") ||
    kind?.lowercase()?.replace('-', '_') in setOf(
        "tool_result", "toolresult", "function_result", "functionresult", "function_response", "functionresponse",
        "function_call_output", "functioncalloutput",
    )

internal fun String.isTimelinePlaceholder(): Boolean =
    startsWith("remote-stream:") || startsWith("remote-stream-segment:") ||
        startsWith("remote-acp-stream:") || startsWith("remote-acp-user:")

internal fun TimelineMessage.shouldDropProjectedBody(): Boolean = ContextInjectionFilter.shouldDropMessage(
    text = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value },
    hasAttachments = parts.any { it is MessagePart.Attachment },
    hasSteps = hasExecutionSteps,
    hasReasoning = hasReasoningSteps,
    isMeta = false,
    sender = sender,
    visibility = visibility,
    messageType = messageType,
)
