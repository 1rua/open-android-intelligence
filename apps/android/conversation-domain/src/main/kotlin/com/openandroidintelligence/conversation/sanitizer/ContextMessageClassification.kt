package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole

/** 依据协议字段识别消息发送者、来源和内部条目。 */
internal object ContextMessageClassification {
    private val USER_SENDERS = setOf("user", "human", "end_user", "end-user", "client")

    private val ASSISTANT_SENDERS = setOf(
        "assistant",
        "model",
        "agent",
        "bot",
        "ai",
        "codex",
        "hermes",
        "openclaw",
        "dsh",
        "claude",
        "gemini",
    )

    private val INTERNAL_SENDERS = setOf(
        "system",
        "developer",
        "dev",
        "context",
        "tool",
        "tool_result",
        "tool-result",
        "toolresult",
        "tool_call",
        "tool-call",
        "toolcall",
        "tool_use",
        "tool-use",
        "function",
        "function_call",
        "function_result",
        "environment",
        "env",
        "metadata",
        "meta",
        "instruction",
        "instructions",
        "prompt",
        "internal",
        "control",
        "runtime",
        "hook",
        "memory",
        "skill",
        "skills",
        "inject",
        "injected",
        "context_injection",
        "event",
        "status",
        "heartbeat",
        "notification",
        "system_prompt",
        "system_context",
        "developer_context",
    )

    private val INTERNAL_SENDER_PREFIXES = listOf(
        "system_", "system-", "context_", "context-", "developer_", "developer-",
        "tool_", "tool-", "internal_", "internal-",
    )

    private val HIDDEN_VISIBILITY_VALUES = setOf(
        "hidden",
        "hide",
        "internal",
        "system",
        "context",
        "meta",
        "none",
        "invisible",
        "server_only",
        "server-only",
        "model_only",
        "model-only",
        "agent_only",
        "agent-only",
        "assistant_only",
        "assistant-only",
        "developer_only",
        "developer-only",
        "background",
        "suppress",
        "suppressed",
        "silent",
        "non_ui",
        "non-ui",
        "false",
    )

    private val CONVERSATIONAL_MESSAGE_TYPES = setOf(
        "message",
        "chat",
        "text",
        "user",
        "user_message",
        "usermessage",
        "assistant",
        "assistant_message",
        "assistantmessage",
        "agent",
        "agent_message",
        "agentmessage",
        "model_message",
        "modelmessage",
        "markdown",
        "final",
        "reply",
        "response",
        "comment",
        "answer",
    )

    private val INTERNAL_MESSAGE_TYPES = setOf(
        "system",
        "system_prompt",
        "system_reminder",
        "system_context",
        "system_instruction",
        "system_instructions",
        "system_message",
        "system_notice",
        "system_note",
        "developer",
        "developer_message",
        "developer_instruction",
        "developer_instructions",
        "developer_context",
        "context",
        "context_injection",
        "injected_context",
        "injected_prompt",
        "runtime_context",
        "environment",
        "environment_context",
        "memory",
        "memory_context",
        "skills",
        "skill_list",
        "available_skills",
        "meta",
        "metadata",
        "instruction",
        "instructions",
        "prompt",
        "internal",
        "control",
        "status",
        "heartbeat",
        "hook",
        "hook_output",
        "command_output",
        "local_command",
        "tool",
        "tool_call",
        "tool_result",
        "toolresult",
        "tool_use",
        "function_call",
        "function_result",
        "functionresult",
        "function_response",
        "functionresponse",
        "function_call_output",
        "functioncalloutput",
    )

    /** 协议层声明为用户输入的 source.kind / origin 集合。 */
    private val USER_SOURCE_KINDS = setOf(
        "user",
        "rpc",
        "client",
        "human",
        "ui",
        "chat",
        "manual",
        "interactive",
        "steer",
        "steering",
        "queue",
        "queued",
        "voice",
        "attachment",
        "web",
        "mobile",
        "desktop",
        "app",
        "cli",
    )

    private val INJECTED_SOURCE_KINDS = setOf(
        "system",
        "developer",
        "context",
        "context_injection",
        "injected",
        "injection",
        "hook",
        "hook_prompt",
        "compaction",
        "context_compaction",
        "summary",
        "continuation",
        "schedule",
        "scheduled",
        "cron",
        "heartbeat",
        "tool",
        "tool_result",
        "subagent",
        "subagent_notification",
        "internal",
        "synthetic",
        "meta",
        "metadata",
        "runtime",
        "environment",
        "memory",
        "skills",
        "control",
        "auto",
        "background",
        "notification",
    )

    private val HIDDEN_CONTENT_BLOCK_TYPES = setOf(
        "system_reminder",
        "system_prompt",
        "system_context",
        "context_injection",
        "injected_context",
        "environment_context",
        "developer_context",
        "developer_message",
        "hook_prompt",
        "context_compaction",
        "meta",
        "metadata",
        "internal",
        "hidden",
        "control",
    )

    private val HIDDEN_PROTOCOL_ITEM_TYPES = setOf(
        "hook_prompt",
        "hookprompt",
        "codex_hook_prompt",
        "codex_hookprompt",
        "context_compaction",
        "contextcompaction",
        "codex_compaction",
        "codex_context_compaction",
        "codex_contextcompaction",
        "system_prompt",
        "system_context",
        "context_injection",
        "developer_message",
        "environment_context",
    )

    /** 判断消息 `source.kind` / `origin` 是否为协议注入来源（如 system / hook / compaction / schedule）。 */
    fun isInjectedSourceKind(sourceKind: String?): Boolean {
        val normalized = normalizeProtocolType(sourceKind)
        if (normalized.isEmpty()) return false
        if (normalized in USER_SOURCE_KINDS) return false
        if (normalized in INJECTED_SOURCE_KINDS) return true
        return normalized.startsWith("system_") ||
            normalized.startsWith("context_") ||
            normalized.startsWith("injected_") ||
            normalized.startsWith("hook_") ||
            normalized.startsWith("internal_")
    }

    /** 判断内容块 `type` 是否属于不应展示给用户的内部上下文/元数据块。 */
    fun isHiddenContentBlockType(blockType: String?): Boolean {
        val normalized = normalizeProtocolType(blockType)
        if (normalized.isEmpty()) return false
        return normalized in HIDDEN_CONTENT_BLOCK_TYPES
    }

    /** 判断 Codex / 原生协议 item `type` 或历史转换工具名（如 `codex.compaction`）是否属于内部提示/压缩条目（既不应上屏也不应转为工具卡）。 */
    fun isHiddenProtocolItemType(itemType: String?): Boolean {
        val normalized = itemType?.trim()?.lowercase()
            ?.replace('.', '_')
            ?.replace('-', '_')
            ?.replace(' ', '_')
            .orEmpty()
        if (normalized.isEmpty()) return false
        return normalized in HIDDEN_PROTOCOL_ITEM_TYPES
    }

    /**
     * 对消息发送者进行严格分类。
     * 缺失、空白或无法识别的发送者返回 [SenderRole.UNKNOWN]，绝不默认归类为 [SenderRole.ASSISTANT]。
     */
    fun classifySender(sender: String?): SenderRole {
        val normalized = sender?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return SenderRole.UNKNOWN
        if (normalized in USER_SENDERS) return SenderRole.USER
        if (normalized in ASSISTANT_SENDERS) return SenderRole.ASSISTANT
        if (isInternalSenderNormalized(normalized)) return SenderRole.INTERNAL
        return SenderRole.UNKNOWN
    }

    /** 将发送者归一为正文净化策略所需的 [SenderRole.USER] 或 [SenderRole.ASSISTANT]。 */
    fun contentSanitizationRole(sender: String?): SenderRole =
        if (classifySender(sender) == SenderRole.USER) SenderRole.USER else SenderRole.ASSISTANT

    /** 将已识别的对话发送者别名（如 `human`/`end_user`、`model`/`agent`）归一为 `"user"` / `"assistant"`；内部或未知发送者保持原样。 */
    fun canonicalSender(sender: String?): String = when (classifySender(sender)) {
        SenderRole.USER -> "user"
        SenderRole.ASSISTANT -> "assistant"
        SenderRole.INTERNAL, SenderRole.UNKNOWN -> sender ?: ""
    }

    private fun isInternalSenderNormalized(normalized: String): Boolean =
        normalized in INTERNAL_SENDERS || INTERNAL_SENDER_PREFIXES.any { normalized.startsWith(it) }

    /** 判断协议 visibility 字段是否声明为非用户可见。 */
    fun isHiddenVisibility(visibility: String?): Boolean {
        val normalized = visibility?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return false
        return normalized in HIDDEN_VISIBILITY_VALUES
    }

    /** 判断协议 messageType / type / kind 字段是否属于系统、上下文或控制类内部消息。 */
    fun isInternalMessageType(messageType: String?): Boolean {
        val normalized = normalizeProtocolType(messageType)
        if (normalized.isEmpty()) return false
        if (normalized in CONVERSATIONAL_MESSAGE_TYPES) return false
        if (normalized in INTERNAL_MESSAGE_TYPES) return true
        return normalized.startsWith("system_") ||
            normalized.startsWith("context_") ||
            normalized.startsWith("developer_") ||
            normalized.startsWith("internal_") ||
            normalized.startsWith("injected_") ||
            normalized.startsWith("tool_")
    }

    /**
     * 第一级判定：基于协议角色、isMeta 标志、visibility 与 messageType 判断是否属于内部元数据消息。
     * 合法的客户端本地提示（`/new` 回执、审批卡片、执行事实）受 `isLocalSyntheticHint` 保护不被误杀。
     */
    fun isNonConversationalMessage(
        sender: String?,
        isMeta: Boolean = false,
        visibility: String? = null,
        messageType: String? = null,
        isLocalSyntheticHint: Boolean = false,
    ): Boolean {
        if (isLocalSyntheticHint) return false
        if (isMeta) return true
        if (isHiddenVisibility(visibility)) return true
        if (isInternalMessageType(messageType)) return true
        val role = classifySender(sender)
        return role == SenderRole.INTERNAL || role == SenderRole.UNKNOWN
    }

    private fun normalizeProtocolType(value: String?): String =
        value?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
}
