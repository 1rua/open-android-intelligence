package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage

/**
 * 跨 Agent 通用的上下文注入提示词净化与消息可见性分类管线（领域唯一真实源）。
 *
 * 采用两级识别策略，统一服务于本地发送回显、实时流式 delta/completed、
 * 历史拉取同步、本地加密镜像恢复以及会话摘要/通知预览五条路径：
 * 1. 第一级（协议与结构化元数据优先）：依据归一化消息角色、isMeta/隐藏标志、
 *    协议 visibility/messageType 元数据判定非对话内部消息；缺失或未知发送者
 *    绝不误默认归类为 assistant，同时显式保留合法的端侧本地回执、审批卡片与执行事实。
 * 2. 第二级（结构化边界信封剥离与防误杀）：先识别 Markdown 围栏/行内代码保护区，
 *    再从首尾边界迭代剥离成对 XML 上下文信封、AGENTS/CLAUDE 等规则块、
 *    OpenClaw 不可信元数据块、ChatML 控制 token、方括号时间/环境头与多行运行时 KV 头，
 *    并对流式传输中的半截起始标签及未闭合信封做防闪烁暂缓展示；
 *    正文中间的普通引用、代码片段、日期及未闭合提问保留原样，剥离后仍有附件的消息保留附件。
 */
object ContextInjectionFilter {
    /** 归一化后的发送者角色分类。 */
    enum class SenderRole {
        USER,
        ASSISTANT,
        INTERNAL,
        UNKNOWN,
    }

    /** 分段净化结果，携带是否包含原始文本、空白编辑语义及重映射后的思考/步骤偏移供保留与展示判断使用。 */
    data class SanitizedPartsResult(
        val parts: List<MessagePart>,
        val rawParts: List<MessagePart>?,
        val hadOriginalText: Boolean,
        val hadExplicitEmptyTextPart: Boolean,
        val reasoning: List<MessageReasoning> = emptyList(),
        val timelineSteps: List<ExecutionTimelineStep> = emptyList(),
    )

    /** 判断消息 `source.kind` / `origin` 是否为协议注入来源（如 system / hook / compaction / schedule）。 */
    fun isInjectedSourceKind(sourceKind: String?): Boolean =
        ContextMessageClassification.isInjectedSourceKind(sourceKind)

    /** 判断内容块 `type` 是否属于不应展示给用户的内部上下文/元数据块。 */
    fun isHiddenContentBlockType(blockType: String?): Boolean =
        ContextMessageClassification.isHiddenContentBlockType(blockType)

    /** 判断顶层协议 item 是否属于不应展示或供通知使用的内部条目。 */
    fun isHiddenProtocolItemType(itemType: String?): Boolean =
        ContextMessageClassification.isHiddenProtocolItemType(itemType)

    /**
     * 对消息发送者进行严格分类。
     * 缺失、空白或无法识别的发送者返回 [SenderRole.UNKNOWN]，绝不默认归类为 [SenderRole.ASSISTANT]。
     */
    fun classifySender(sender: String?): SenderRole = ContextMessageClassification.classifySender(sender)

    /** 将发送者归一为正文净化策略所需的 [SenderRole.USER] 或 [SenderRole.ASSISTANT]。 */
    fun contentSanitizationRole(sender: String?): SenderRole =
        ContextMessageClassification.contentSanitizationRole(sender)

    /** 将已识别的对话发送者别名（如 `human`/`end_user`、`model`/`agent`）归一为 `"user"` / `"assistant"`；内部或未知发送者保持原样。 */
    fun canonicalSender(sender: String?): String = ContextMessageClassification.canonicalSender(sender)

    /** 判断协议 visibility 字段是否声明为非用户可见。 */
    fun isHiddenVisibility(visibility: String?): Boolean = ContextMessageClassification.isHiddenVisibility(visibility)

    /** 判断协议 messageType / type / kind 字段是否属于系统、上下文或控制类内部消息。 */
    fun isInternalMessageType(messageType: String?): Boolean =
        ContextMessageClassification.isInternalMessageType(messageType)

    /** 第一级判定，基于协议元数据识别内部消息，并保留客户端本地提示。 */
    fun isNonConversationalMessage(
        sender: String?,
        isMeta: Boolean = false,
        visibility: String? = null,
        messageType: String? = null,
        isLocalSyntheticHint: Boolean = false,
    ): Boolean = ContextMessageClassification.isNonConversationalMessage(
        sender, isMeta, visibility, messageType, isLocalSyntheticHint,
    )

    /**
     * 综合第一级元数据与第二级内容判空逻辑，判断消息是否应当被隐藏丢弃。
     */
    fun shouldDropMessage(
        text: String,
        hasAttachments: Boolean = false,
        hasSteps: Boolean = false,
        hasReasoning: Boolean = false,
        isMeta: Boolean = false,
        sender: String? = "assistant",
        visibility: String? = null,
        messageType: String? = null,
        isLocalSyntheticHint: Boolean = false,
    ): Boolean {
        if (isLocalSyntheticHint) return false
        if (isNonConversationalMessage(sender, isMeta, visibility, messageType, isLocalSyntheticHint = false)) {
            return true
        }
        return text.isBlank() && !hasAttachments && !hasSteps && !hasReasoning
    }

    /**
     * 第二级净化入口：对文本执行边界结构化上下文信封剥离与流式半截标签防闪烁处理。
     */
    fun sanitizeText(
        text: String,
        role: SenderRole = SenderRole.ASSISTANT,
        streaming: Boolean = false,
    ): String {
        if (text.isEmpty()) return ""
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        if (!mayContainContextInjectionMarker(trimmed)) return trimmed
        return sanitizeTextIndexed(trimmed, role, streaming).text
    }

    /**
     * 快速特征预检：所有上下文注入信封（XML/ChatML/HTML 注释/外部界定符/方括号头/
     * Markdown 指令与技能段/KV 元数据/浏览器时区/横线分隔横幅）至少包含
     * `<`、`[`、`#`、`:` 或连续 3 个 `[-=]` 之一；不含这些特征的常规纯文本可直接短路。
     */
    private fun mayContainContextInjectionMarker(text: String): Boolean {
        if (text.trimStart().startsWith("This session is being continued", ignoreCase = true)) return true
        var bannerRun = 0
        for (i in text.indices) {
            when (text[i]) {
                '<', '[', '#', ':' -> return true
                '-', '=' -> {
                    bannerRun++
                    if (bannerRun >= 3) return true
                }
                else -> bannerRun = 0
            }
        }
        return false
    }

    internal fun containsBannerRun(text: String): Boolean {
        var run = 0
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '-' || ch == '=') {
                run++
                if (run >= 3) return true
            } else {
                run = 0
            }
        }
        return false
    }

    private fun hasCollapsibleWhitespace(text: String): Boolean {
        var previousSpace = false
        for (i in text.indices) {
            val ch = text[i]
            if (ch == ' ') {
                if (previousSpace) return true
                previousSpace = true
            } else if (ch.isWhitespace()) {
                return true
            } else {
                previousSpace = false
            }
        }
        return false
    }

    private data class TextSegmentMap(
        val rawStart: Int,
        val rawEnd: Int,
        val cleanStart: Int,
        val indexed: IndexedText,
    )

    /**
     * 判断单个非空文本分块本身是否为完整自包含的上下文注入信封（不含未闭合半截分片）。
     * 用于多块用户/助手消息（例如文本块 + 独立 `<system-reminder>` 块 + `./attachment` 文本块）
     * 在拼接前先行剔除独立注入块，防止尾部附件路径阻断首尾信封剥离。
     */
    private fun isStandaloneCompleteInjectionPart(rawPart: String): Boolean {
        val trimmed = rawPart.trim()
        if (trimmed.isEmpty()) return false
        // 分片中的设备来源必须先拼完整，单独去掉前半段会暴露后续的字段。
        if (incompleteOaiDeviceContext(trimmed)) return false
        if (!mayContainContextInjectionMarker(trimmed)) return false
        return sanitizeTextIndexed(trimmed, role = SenderRole.USER, streaming = false).text.isEmpty()
    }

    /**
     * 对消息分段列表执行合并文本清洗，无损保留附件与原始未清洗分段（仅在发生变化时记录 [rawParts]），
     * 并同步按移除区间重映射思考块 [MessageReasoning.bodyOffset] 与统一有序步骤 [ExecutionTimelineStep.bodyOffset] 至净化后的展示文本坐标系。
     */
    fun sanitizeParts(
        parts: List<MessagePart>,
        role: SenderRole = SenderRole.ASSISTANT,
        streaming: Boolean = false,
        reasoning: List<MessageReasoning> = emptyList(),
        timelineSteps: List<ExecutionTimelineStep> = emptyList(),
    ): SanitizedPartsResult {
        val sanitizer = PartSanitizer(role, streaming, parts.count { it is MessagePart.Text } > 1)
        parts.forEach(sanitizer::append)
        val output = sanitizer.finish()
        return SanitizedPartsResult(
            parts = output,
            rawParts = parts.takeIf { it != output },
            hadOriginalText = parts.any { it is MessagePart.Text && it.value.isNotEmpty() },
            hadExplicitEmptyTextPart = parts.any { it is MessagePart.Text && it.value.isEmpty() },
            reasoning = reasoning.rebaseReadableReasoning(sanitizer::rebaseOffset),
            timelineSteps = timelineSteps.rebaseReadableSteps(sanitizer::rebaseOffset),
        )
    }

    /** 相邻文本先拼接再净化，并记录每段原始位置到可见位置的映射。 */
    private class PartSanitizer(
        private val role: SenderRole, private val streaming: Boolean, private val hasMultipleTextParts: Boolean,
    ) {
        private val output = mutableListOf<MessagePart>()
        private val pendingText = StringBuilder()
        private val segmentMaps = mutableListOf<TextSegmentMap>()
        private var rawCursor = 0
        private var cleanCursor = 0
        private var hasEmittedText = false
        private var lastTextEndedWithNewline = false
        private var strippedInjectionSinceLastText = false
        private var pendingSeparatorNewline = false

        fun append(part: MessagePart) {
            when (part) {
                is MessagePart.Text -> appendText(part.value)
                is MessagePart.Attachment, is MessagePart.Command -> appendNonText(part)
            }
        }

        fun finish(): List<MessagePart> {
            flushPendingText()
            return output
        }

        private fun appendText(text: String) {
            if (hasMultipleTextParts && !hasUnclosedCodeFence(pendingText) && isStandaloneCompleteInjectionPart(text)) {
                discardStandaloneText(text)
                return
            }
            if (pendingText.isEmpty() && strippedInjectionSinceLastText) {
                if (text.startsWith('\n') || text.startsWith('\r')) pendingSeparatorNewline = true
                strippedInjectionSinceLastText = false
            }
            pendingText.append(text)
        }

        private fun discardStandaloneText(text: String) {
            val trailingNewline = if (pendingText.isEmpty()) lastTextEndedWithNewline else pendingText.endsWithNewline()
            flushPendingText()
            recordSegment(text.length, cleanCursor, IndexedText("", IntArray(0)))
            if (!hasEmittedText) return
            strippedInjectionSinceLastText = true
            if (trailingNewline) pendingSeparatorNewline = true
        }

        private fun appendNonText(part: MessagePart) {
            flushPendingText()
            pendingSeparatorNewline = false
            strippedInjectionSinceLastText = false
            hasEmittedText = false
            lastTextEndedWithNewline = false
            output += part
        }

        private fun flushPendingText() {
            if (pendingText.isEmpty()) return
            val rawChunk = pendingText.toString()
            pendingText.clear()
            val indexed = sanitizeTextIndexed(rawChunk, role = role, streaming = streaming)
            val cleanStart = emitText(indexed.text, rawChunk)
            recordSegment(rawChunk.length, cleanStart, indexed)
        }

        private fun recordSegment(rawLength: Int, cleanStart: Int, indexed: IndexedText) {
            val rawEnd = rawCursor + rawLength
            segmentMaps += TextSegmentMap(rawCursor, rawEnd, cleanStart, indexed)
            rawCursor = rawEnd
        }

        private fun emitText(text: String, rawChunk: String): Int {
            if (text.isEmpty()) return cleanCursor
            val hasSeparator = pendingSeparatorNewline && hasEmittedText
            if (hasSeparator) appendTextWithNewline(text) else output += MessagePart.Text(text)
            val start = cleanCursor + if (hasSeparator) 1 else 0
            cleanCursor = start + text.length
            pendingSeparatorNewline = false
            strippedInjectionSinceLastText = false
            hasEmittedText = true
            lastTextEndedWithNewline = rawChunk.endsWithNewline()
            return start
        }

        private fun appendTextWithNewline(text: String) {
            val previous = output.lastOrNull() as? MessagePart.Text
            if (previous == null) {
                output += MessagePart.Text("\n" + text)
            } else {
                output[output.lastIndex] = MessagePart.Text(previous.value + "\n" + text)
            }
        }

        fun rebaseOffset(rawOffset: Int): Int {
            if (rawOffset <= 0 || segmentMaps.isEmpty()) return 0
            var rebased = 0
            for (segment in segmentMaps) {
                when {
                    rawOffset >= segment.rawEnd -> rebased = segment.cleanStart + segment.indexed.text.length
                    rawOffset <= segment.rawStart -> return rebased
                    else -> return segment.cleanStart + segment.indexed.rebasedOffset(rawOffset - segment.rawStart)
                }
            }
            return rebased
        }

        private fun CharSequence.endsWithNewline(): Boolean = endsWith('\n') || endsWith('\r')
    }

    private fun rebaseProjectedExecution(
        message: TimelineMessage,
        targetParts: List<MessagePart>,
        role: SenderRole,
        streaming: Boolean,
    ): Pair<List<MessageReasoning>, List<ExecutionTimelineStep>> =
        ContextMessageProjection.rebaseExecution(message, targetParts) {
            sanitizeParts(
                parts = message.parts,
                role = role,
                streaming = streaming,
                reasoning = message.reasoning,
                timelineSteps = message.timelineSteps,
            )
        }

    /**
     * 以消息当前已落盘的 `timelineSteps`（处于 `message.parts` 坐标系）为基准，
     * 在展示导出路径按需重映射偏移，防止对已被 [sanitizeParts] 映射过的步骤重复偏移。
     */
    fun rebaseTimelineStepsOnProjection(
        message: TimelineMessage,
        targetParts: List<MessagePart>,
        role: SenderRole = contentSanitizationRole(message.sender),
        streaming: Boolean = message.state.equals("STREAMING", ignoreCase = true),
    ): List<ExecutionTimelineStep> =
        if (message.timelineSteps.isEmpty()) emptyList()
        else rebaseProjectedExecution(message, targetParts, role, streaming).second

    /**
     * 以消息当前已落盘的 `reasoning`（处于 `message.parts` 坐标系）为基准，
     * 在展示导出路径按需重映射偏移，防止对已被 [sanitizeParts] 映射过的思考块重复偏移。
     */
    fun rebaseReasoningOnProjection(
        message: TimelineMessage,
        targetParts: List<MessagePart>,
        role: SenderRole = contentSanitizationRole(message.sender),
        streaming: Boolean = message.state.equals("STREAMING", ignoreCase = true),
    ): List<MessageReasoning> =
        if (message.reasoning.isEmpty()) emptyList()
        else rebaseProjectedExecution(message, targetParts, role, streaming).first

    /**
     * 将 [TimelineMessage] 投影为可展示的干净消息；若应隐藏则返回 null。
     * 注意：`isDeleted` 墓碑保留原样以维护快照删除和解逻辑，本地合成提示受 [isLocalSyntheticHint] 保护。
     */
    fun projectMessage(
        message: TimelineMessage,
        isLocalSyntheticHint: Boolean = false,
    ): TimelineMessage? {
        if (message.isDeleted) return message
        if (isNonConversationalMessage(
                sender = message.sender,
                isMeta = message.isMeta,
                visibility = message.visibility,
                messageType = message.messageType,
                isLocalSyntheticHint = isLocalSyntheticHint,
            )
        ) {
            return null
        }

        val sender = canonicalSender(message.sender)
        val visible = message.withReadableReasoning()
        val role = classifySender(message.sender)
        return when (message.bodyOrigin) {
            MessageBodyOrigin.LOCAL_SUBMISSION -> {
                if (role != SenderRole.USER) null else ContextMessageProjection.trustedBody(visible, sender)
            }
            MessageBodyOrigin.REMOTE_VISIBLE -> ContextMessageProjection.trustedBody(visible, sender)
            MessageBodyOrigin.UNVERIFIED -> ContextMessageProjection.unverifiedBody(visible, sender)
            MessageBodyOrigin.LEGACY_COMPAT -> projectLegacyMessage(visible, sender, role, isLocalSyntheticHint)
        }
    }

    private fun projectLegacyMessage(
        message: TimelineMessage,
        sender: String,
        role: SenderRole,
        isLocalSyntheticHint: Boolean,
    ): TimelineMessage? {
        val sanitizationRole = contentSanitizationRole(message.sender)
        val streaming = message.state.equals("STREAMING", ignoreCase = true)
        val sanitized = sanitizeParts(
            parts = message.rawParts ?: message.parts,
            role = sanitizationRole,
            streaming = streaming,
        )
        if (ContextMessageProjection.shouldHideLegacyBody(message, role, sanitized, isLocalSyntheticHint)) return null
        val (reasoning, timelineSteps) = rebaseProjectedExecution(message, sanitized.parts, sanitizationRole, streaming)
        return ContextMessageProjection.legacyBody(message, sender, sanitized, reasoning, timelineSteps)
    }

    /** 过滤并投影时间线消息列表，移除隐藏/内部及净化后为空的非附件气泡。 */
    fun projectTimeline(messages: List<TimelineMessage>): List<TimelineMessage> =
        messages.mapNotNull { projectMessage(it) }

    /**
     * 净化完整会话标题，过滤上下文注入和内部提示，折叠换行，保留正文中的普通连续空格和完整长度。
     * 供标题持久化、会话列表元数据、重命名及标题更新事件使用。摘要规整请使用 [sanitizeSummaryText]。
     */
    fun sanitizeTitleText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sanitized = sanitizeText(raw, role = SenderRole.ASSISTANT, streaming = false)
        if (sanitized.none { it != ' ' && it.isWhitespace() }) return sanitized
        return sanitized.replace(SUMMARY_WHITESPACE_REGEX) { match ->
            val whitespace = match.value
            if (whitespace.all { it == ' ' }) whitespace else " "
        }.trim()
    }

    /**
     * 净化摘要与预览文本，压缩连续空白为单个空格并按 [maxLength] 截断。
     */
    fun sanitizeSummaryText(raw: String?, maxLength: Int = 160): String {
        val sanitized = sanitizeText(raw.orEmpty(), role = SenderRole.ASSISTANT, streaming = false)
        val cleaned = if (hasCollapsibleWhitespace(sanitized)) {
            sanitized.replace(SUMMARY_WHITESPACE_REGEX, " ").trim()
        } else {
            sanitized
        }
        if (cleaned.isEmpty()) return ""
        return if (cleaned.length > maxLength) cleaned.take(maxLength).trimEnd() else cleaned
    }

    /** 净化通知正文预览文本（与摘要规则保持单源一致）。 */
    fun sanitizeNotificationPreview(raw: String?): String =
        sanitizeText(raw.orEmpty(), role = SenderRole.ASSISTANT, streaming = false)
            .replace(SUMMARY_WHITESPACE_REGEX, " ")
            .trim()

    /**
     * 判定一条实时事件消息是否允许触发通知/回复摘录，并输出净化后的预览文本。
     */
    fun filterNotificationPreview(
        sender: String?,
        isMeta: Boolean = false,
        visibility: String? = null,
        messageType: String? = null,
        rawText: String?,
        hasAttachments: Boolean = false,
    ): String? {
        if (isNonConversationalMessage(sender, isMeta, visibility, messageType)) return null
        val cleaned = sanitizeNotificationPreview(rawText)
        if (cleaned.isBlank() && !hasAttachments) return null
        return cleaned
    }

    /** 判断 XML 标签名是否符合机器上下文注入信封特征，排除混合大小写 UI 组件与常见 HTML 标记。 */
    fun isContextEnvelopeTag(rawTagName: String): Boolean =
        ContextEnvelopeVocabulary.isContextEnvelopeTag(rawTagName)

    /** 是否以完整的 OAI 设备来源开始，用于识别后端回显中的独立来源文字。 */
    fun hasLeadingOaiDeviceContext(text: String): Boolean = leadingOaiDeviceContextEnd(text.trimStart()) != null

    /** 是否仍可能是尚未收齐的 OAI 来源前缀，用于回显分片暂缓展示。 */
    fun hasIncompleteOaiDeviceContext(text: String): Boolean = incompleteOaiDeviceContext(text.trimStart())

    /** 未收齐但已有设备字段的前缀，需要合并后清理，避免后半段单独出现。 */
    fun hasTruncatedOaiDeviceContext(text: String): Boolean = truncatedOaiDeviceContext(text.trimStart())
}
