package com.openandroidintelligence.conversation.sanitizer

/** XML 上下文信封的名称、属性和正文特征词表。扫描边界由过滤入口处理。 */
internal object ContextEnvelopeVocabulary {
    /** 可单独作为上下文字根标签的规范名称集合。 */
    private val EXACT_CONTEXT_ENVELOPE_TAGS = setOf(
        "system",
        "developer",
        "context",
        "instructions",
        "instruction",
        "environment",
        "metadata",
        "skills",
        "system_prompt",
        "system_reminder",
        "system_reminders",
        "system_context",
        "system_instruction",
        "system_instructions",
        "system_info",
        "system_state",
        "system_status",
        "system_message",
        "system_note",
        "system_notice",
        "system_notification",
        "system_alert",
        "system_warning",
        "user_prompt_submit_hook",
        "hook_context",
        "injected_context",
        "injected_prompt",
        "injected_instructions",
        "runtime_context",
        "runtime_info",
        "runtime_state",
        "runtime_env",
        "runtime_environment",
        "environment_context",
        "env_context",
        "device_context",
        "device_state",
        "device_info",
        "session_context",
        "session_info",
        "session_metadata",
        "workspace_context",
        "workspace_info",
        "repo_context",
        "project_context",
        "agent_context",
        "agent_instructions",
        "agent_info",
        "developer_instructions",
        "developer_message",
        "developer_context",
        "available_skills",
        "skill_list",
        "skill_context",
        "skills_instructions",
        "memory_context",
        "retrieved_context",
        "rag_context",
        "attached_context",
        "conversation_info",
        "sender_info",
        "inbound_context",
        "channel_context",
        "user_info",
        "user_context",
        "date_context",
        "time_context",
        "temporal_context",
        "turn_context",
        "turn_state",
        "turn_metadata",
        "meta_context",
        "local_command_caveat",
        "local_command_stdout",
        "local_command_stderr",
        "command_name",
        "command_message",
        "command_args",
        "permissions_instructions",
        "collaboration_mode",
        "app_context",
        "skill",
        "turn_aborted",
        "subagent_notification",
        "ide_opened_file",
        "ide_selection",
        "fast_mode_info",
        "antml_context",
        "antml_thinking_instructions",
        "mcp_instructions",
        "personality_spec",
        "automation_context",
        "user_instructions",
        "environment_details",
        "system_environment",
        "workspace_files",
        "open_tabs",
        "active_file",
        "attached_files",
        "context_files",
        "cursor_context",
        "opencode_context",
        "claude_md",
        "agents_md",
    )

    /** 容易与用户普通 XML 示例冲突的裸单词标签，须凭自身的注入属性或正文特征判定。 */
    private val CONDITIONAL_SINGLE_WORD_ENVELOPE_TAGS = setOf(
        "tools",
        "memory",
        "soul",
    )

    val EXPLICIT_INJECTION_ATTR_REGEX = Regex(
        "(?i)\\b(?:source|origin|injected|system|context|role|scope|visibility|kind|path|file)\\s*=\\s*[\"'][^\"']*(?:system|developer|runtime|context|injected|internal|agent|harness|dsh|codex|hermes|openclaw|claude|true|hidden|\\.md)[^\"']*[\"']"
    )

    val MACHINE_ENVELOPE_HEADING_REGEX = Regex("(?m)^#{1,3}\\s+\\S")

    val MACHINE_TOOL_SCHEMA_REGEX = Regex(
        "(?is)(?:\"input_schema\"|\"type\"\\s*:\\s*\"function\"|\"parameters\"\\s*:\\s*\\{[\\s\\S]*?\"properties\"|<function_declarations\\b|<tool_definition\\b)"
    )

    val MACHINE_ENVELOPE_PROSE_REGEX = Regex(
        "(?i)(?:\\b(?:TOOLS|MEMORY|SOUL|AGENTS|CLAUDE|SKILL)\\.md\\b|Instructions from:|You have access to the following tools|Available tools\\s*:|Tool definitions\\s*:|System instructions\\s*:|untrusted metadata)"
    )

    /** 协议层常见含空格的多词 XML 上下文注入标签名（如 Codex `<permissions instructions>`）。 */
    val MULTI_WORD_CONTEXT_ENVELOPE_TAGS = setOf(
        "permissions instructions",
        "developer instructions",
        "system instructions",
        "user instructions",
        "system reminder",
        "system context",
        "environment context",
        "runtime context",
        "available skills",
        "collaboration mode",
        "app context",
        "turn aborted",
        "subagent notification",
    )

    private val CONTEXT_TAG_NOUNS = setOf(
        "context",
        "reminder",
        "reminders",
        "instruction",
        "instructions",
        "prompt",
        "prompts",
        "metadata",
        "meta",
        "skills",
        "skill",
        "env",
        "environment",
        "state",
        "status",
        "caveat",
        "hook",
        "memory",
        "capabilities",
        "workspace",
        "runtime",
        "info",
        "notice",
        "notification",
        "notifications",
        "rules",
        "stderr",
        "stdout",
        "compaction",
        "details",
    )

    private val CONTEXT_TAG_QUALIFIERS = setOf(
        "system",
        "sys",
        "developer",
        "dev",
        "agent",
        "assistant",
        "user",
        "session",
        "turn",
        "conversation",
        "channel",
        "sender",
        "inbound",
        "runtime",
        "env",
        "environment",
        "workspace",
        "repo",
        "project",
        "device",
        "local",
        "available",
        "injected",
        "attached",
        "retrieved",
        "rag",
        "hook",
        "harness",
        "dsh",
        "openclaw",
        "hermes",
        "codex",
        "acp",
        "claude",
        "gemini",
        "opencode",
        "cursor",
        "pi",
        "antigravity",
        "temporal",
        "time",
        "date",
        "skill",
        "memory",
        "command",
        "untrusted",
        "auto",
        "dynamic",
        "client",
        "host",
        "platform",
        "app",
        "antml",
        "mcp",
        "ide",
        "subagent",
        "permissions",
        "permission",
        "automation",
        "fast",
    )

    /** 仅当外层已剥离至少一个注入信封时，才允许解包的输入/响应外壳标签。 */
    val UNWRAPPABLE_BODY_TAGS = setOf(
        "user_message",
        "user_query",
        "user_input",
        "actual_user_message",
        "assistant_response",
    )

    /**
     * 位于代码块外部时允许在消息中段剥离的无歧义运行时闭合成对标签：
     * - 助手消息：剥离所有代码块外闭合成对标签；
     * - 用户消息：仅当该成对标签独占整行（位于行边界）时剥离，严禁误杀行内自然语言讨论。
     */
    val MID_STRICT_INJECTION_TAGS = setOf(
        "system_reminder",
        "system_reminders",
        "environment_context",
        "available_skills",
        "hook_context",
        "injected_context",
        "local_command_caveat",
        "local_command_stdout",
        "local_command_stderr",
        "ide_opened_file",
        "ide_selection",
        "permissions_instructions",
        "collaboration_mode",
        "turn_aborted",
        "subagent_notification",
        "user_prompt_submit_hook",
        "fast_mode_info",
        "app_context",
    )

    /** 终态助手消息或通知预览若在以下严格系统/上下文根标签内部被截断，同样按未闭合信封剥离至结尾，避免泄露注入文本。 */
    private val COMPLETED_UNCLOSED_ROOT_CONTEXT_TAGS = MID_STRICT_INJECTION_TAGS + setOf(
        "system_prompt",
        "system_instructions",
        "developer_prompt",
        "developer_instructions",
        "user_instructions",
        "system_context",
        "runtime_context",
        "memory_context",
        "developer_context",
        "user_context",
        "turn_context",
        "session_context",
        "system_message",
        "developer_message",
        "antml_context",
    )

    private val STRICT_UNCLOSED_QUALIFIERS = setOf(
        "system", "sys", "developer", "runtime", "environment", "env",
        "injected", "hook", "harness", "dsh", "openclaw", "hermes", "codex", "acp", "available", "local",
    )

    private val STRICT_UNCLOSED_NOUNS = setOf(
        "reminder", "reminders", "prompt", "instructions", "context", "skills", "caveat",
    )

    /** 流式传输末尾出现未完整闭合尖括号前缀时，参与匹配的候选根前缀集合。 */
    private val STREAMING_TAG_PREFIX_ANCHORS = (EXACT_CONTEXT_ENVELOPE_TAGS + CONTEXT_TAG_QUALIFIERS)
        .flatMap { token ->
            val hyphenated = token.replace('_', '-')
            if (hyphenated == token) listOf(token) else listOf(token, hyphenated)
        }
        .toSet()

    /** 判断 XML 标签名是否符合机器上下文注入信封特征，排除混合大小写 UI 组件与常见 HTML 标记。 */
    fun isContextEnvelopeTag(rawTagName: String): Boolean {
        val trimmed = rawTagName.trim()
        if (trimmed.isEmpty()) return false
        if (isMixedPascalCaseUiTag(trimmed)) return false

        val normalized = normalizeTagName(trimmed)
        if (normalized in EXACT_CONTEXT_ENVELOPE_TAGS) return true
        if (normalized.startsWith("antml_") && normalized.length > 6) return true

        val parts = normalized.split('_', ':', '-').filter { it.isNotEmpty() }
        if (parts.size < 2) return false
        val hasNoun = parts.any { it in CONTEXT_TAG_NOUNS }
        val hasQualifier = parts.any { it in CONTEXT_TAG_QUALIFIERS }
        return hasNoun && hasQualifier
    }

    fun normalizeTagName(raw: String): String {
        // 将分隔符 -, :, ., 空白 归一化为下划线并转为小写；混合大小写 PascalCase 组件标签已在调用前拦截
        val builder = StringBuilder(raw.length + 4)
        var lastUnderscore = false
        for (i in raw.indices) {
            val ch = raw[i]
            if (ch == '-' || ch == ':' || ch == '.' || ch.isWhitespace()) {
                if (!lastUnderscore && builder.isNotEmpty()) {
                    builder.append('_')
                    lastUnderscore = true
                }
            } else {
                builder.append(ch.lowercaseChar())
                lastUnderscore = false
            }
        }
        if (builder.isNotEmpty() && builder[builder.length - 1] == '_') {
            builder.setLength(builder.length - 1)
        }
        return builder.toString()
    }

    /**
     * 混合大小写 PascalCase（如 DeveloperSettings / SystemCard）视为代码/UI 标签而非机器提示词信封；
     * 含 `-`/`_`/`:`/空格 的机器标签（如 `<System-Reminder>`、`<Environment_Context>`）不属于 JSX 组件。
     */
    fun isMixedPascalCaseUiTag(tagName: String): Boolean {
        if (tagName.isEmpty() || !tagName[0].isUpperCase()) return false
        if (tagName.any { it == '-' || it == '_' || it == ':' || it.isWhitespace() }) return false
        return tagName.any { it.isLowerCase() }
    }

    fun isConditionalEnvelopeTag(rawTagName: String): Boolean {
        val trimmed = rawTagName.trim()
        if (trimmed.isEmpty() || isMixedPascalCaseUiTag(trimmed)) return false
        return normalizeTagName(trimmed) in CONDITIONAL_SINGLE_WORD_ENVELOPE_TAGS
    }

    fun isStrictRootContextTag(tagName: String): Boolean {
        val normalized = normalizeTagName(tagName)
        if (normalized in COMPLETED_UNCLOSED_ROOT_CONTEXT_TAGS) return true
        val parts = normalized.split('_', ':', '-').filter { it.isNotEmpty() }
        if (parts.size < 2) return false
        return parts.any { it in STRICT_UNCLOSED_QUALIFIERS } && parts.any { it in STRICT_UNCLOSED_NOUNS }
    }

    fun couldBeContextEnvelopeTagPrefix(prefix: String): Boolean {
        val lower = prefix.lowercase()
        if (lower.isEmpty()) return true
        if (isContextEnvelopeTag(prefix)) return true
        if (STREAMING_TAG_PREFIX_ANCHORS.any { anchor -> anchor.startsWith(lower) || lower.startsWith(anchor) }) {
            return true
        }
        val normalized = lower.replace('-', '_').replace(':', '_')
        val firstToken = normalized.substringBefore('_')
        return '_' in normalized && firstToken in CONTEXT_TAG_QUALIFIERS
    }
}
