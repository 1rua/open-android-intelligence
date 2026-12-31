package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue

internal typealias TimelineFrameHandler<S> = (JsonValue, S) -> List<VerifiedConversationEvent>

/** 先核对会话身份，再按帧的职责调用投影，保留调用方选定的工具轮次。 */
internal class RemoteTimelineNativeFrameProjection<S>(
    private val nativeSessionId: String,
    private val turns: NativeTurnFrames<S>,
    private val items: NativeItemFrames<S>,
    private val acp: NativeAcpFrames<S>,
) {
    fun project(method: String, params: JsonValue, source: S): List<VerifiedConversationEvent> {
        if (!matchesTimelineNativeSession(params, nativeSessionId)) return emptyList()
        return when {
            method.startsWith("item/") -> items.project(method, params, source)
            method == "session/update" -> acp.projectUpdate(params, source)
            method == "cursor/update_todos" -> acp.projectTodos(params, source)
            else -> turns.project(method, params, source)
        }
    }
}

internal class NativeTurnFrames<S>(
    private val diff: TimelineFrameHandler<S>,
    private val plan: (JsonValue, S) -> Unit,
    private val settings: (JsonValue, S) -> Unit,
    private val started: (JsonValue, S) -> Unit,
    private val completed: TimelineFrameHandler<S>,
    private val threadStatus: TimelineFrameHandler<S>,
    private val error: TimelineFrameHandler<S>,
) {
    fun project(method: String, params: JsonValue, source: S): List<VerifiedConversationEvent> {
        when (method) {
            "turn/diff/updated" -> return diff(params, source)
            "turn/plan/updated" -> plan(params, source)
            "thread/settings/updated" -> settings(params, source)
            "turn/started" -> started(params, source)
            "turn/completed" -> return completed(params, source)
            "thread/status/changed" -> return threadStatus(params, source)
            "error" -> return error(params, source)
        }
        return emptyList()
    }
}

internal class NativeItemFrames<S>(
    private val agentDelta: TimelineFrameHandler<S>,
    private val reasoningDelta: (JsonValue, S, Boolean) -> List<VerifiedConversationEvent>,
    private val toolProgress: (String, JsonValue, S) -> List<VerifiedConversationEvent>,
    private val item: (JsonValue, S, Boolean) -> List<VerifiedConversationEvent>,
) {
    fun project(method: String, params: JsonValue, source: S): List<VerifiedConversationEvent> = when (method) {
        "item/agentMessage/delta" -> agentDelta(params, source)
        "item/reasoning/summaryTextDelta" -> reasoningDelta(params, source, true)
        "item/reasoning/textDelta", "item/plan/delta" -> reasoningDelta(params, source, false)
        "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/mcpToolCall/progress",
        "item/fileChange/patchUpdated" -> toolProgress(method, params, source)
        "item/started" -> item(params, source, false)
        "item/completed" -> item(params, source, true)
        else -> emptyList()
    }
}

internal class NativeAcpFrames<S>(
    private val tasks: (JsonValue, S) -> Unit,
    private val assistant: (String, String, S, String?) -> List<VerifiedConversationEvent>,
    private val user: (JsonValue, JsonValue, S) -> List<VerifiedConversationEvent>,
    private val tool: (JsonValue, S, Boolean) -> List<VerifiedConversationEvent>,
    private val title: (String, S) -> List<VerifiedConversationEvent>,
    private val terminal: (JsonValue, JsonValue, S) -> List<VerifiedConversationEvent>,
) {
    fun projectUpdate(params: JsonValue, source: S): List<VerifiedConversationEvent> {
        val update = params.at("update") ?: params
        return when (val kind = acpTimelineUpdateKind(update)) {
            "plan", "cursor/update_todos" -> projectTasks(params, update, source)
            "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought" ->
                projectAssistant(params, update, kind, source)
            // 用户通知仍参与历史分轮，正文可见性由用户投影处理。
            "user_message_chunk" -> user(params, update, source)
            in ACP_TOOL_UPDATE_KINDS -> projectTool(params, update, source, isUpdate = kind == "tool_call_update")
            "session_info_update" -> projectTitle(update, source)
            "prompt_completed", "prompt_failed" -> terminal(params, update, source)
            else -> emptyList()
        }
    }

    fun projectTodos(params: JsonValue, source: S): List<VerifiedConversationEvent> =
        projectTasks(params, params.at("update") ?: params, source)

    private fun projectTasks(params: JsonValue, update: JsonValue, source: S): List<VerifiedConversationEvent> {
        if (!RemoteBodyVisibility.isHidden(params)) tasks(update, source)
        return emptyList()
    }

    private fun projectAssistant(params: JsonValue, update: JsonValue, kind: String, source: S): List<VerifiedConversationEvent> {
        val text = visibleAcpAssistantText(params, update) ?: return emptyList()
        val blockKind = if (kind == "agent_thought_chunk" || kind == "agent_thought") "reasoning" else "text"
        return assistant(blockKind, text, source, update.nonBlankText("messageId"))
    }

    private fun projectTool(params: JsonValue, update: JsonValue, source: S, isUpdate: Boolean): List<VerifiedConversationEvent> {
        if (isHiddenAcpTimelineUpdate(params, update)) return emptyList()
        return tool(update, source, isUpdate)
    }

    private fun projectTitle(update: JsonValue, source: S): List<VerifiedConversationEvent> {
        val rawTitle = update.text("title") ?: return emptyList()
        val cleanTitle = ContextInjectionFilter.sanitizeTitleText(rawTitle)
        if (cleanTitle.isEmpty()) return emptyList()
        return title(cleanTitle, source)
    }
}

internal fun matchesTimelineNativeSession(params: JsonValue, nativeSessionId: String): Boolean =
    params.text("threadId")?.let { it != nativeSessionId } != true &&
        params.text("sessionId")?.let { it != nativeSessionId } != true

internal fun explicitNativeFrameTurn(params: JsonValue, update: JsonValue): String? =
    explicitTurn(params) ?: params.at("item")?.let(::explicitTurn) ?: explicitTurn(update)

internal fun explicitTurn(value: JsonValue): String? =
    value.nonBlankText("turnId") ?: value.number("turn")?.toString() ?: value.at("turn")?.nonBlankText("id")

/** 无轮次的实时 ACP 正文可开启新轮，只有活跃轮次可供继承。 */
internal fun nativeFrameProjectionTurn(
    turn: String?, hasExplicitTurn: Boolean, acpKind: String?, historical: Boolean, isTerminal: (String) -> Boolean,
): String? {
    if (hasExplicitTurn || historical || acpKind !in ACP_ASSISTANT_CONTENT_KINDS) return turn
    return turn?.takeUnless(isTerminal)
}

internal fun isFailedNativeContentKind(method: String, acpKind: String?): Boolean =
    method.endsWith("/delta") || acpKind == "tool_call" || acpKind in ACP_ASSISTANT_CONTENT_KINDS

private val ACP_ASSISTANT_CONTENT_KINDS = setOf(
    "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought",
)

internal val ACP_TOOL_UPDATE_KINDS = setOf("tool_call", "tool_call_update")

internal fun acpTimelineUpdateKind(update: JsonValue, method: String = "session/update"): String? {
    if (method != "session/update") return null
    return update.text("sessionUpdate") ?: update.text("type")
}

internal fun isHiddenAcpTimelineUpdate(params: JsonValue, update: JsonValue): Boolean =
    RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(update)

internal fun visibleAcpAssistantText(params: JsonValue, update: JsonValue): String? {
    val content = update.at("content")
    if (!allowsAcpAssistantDelta(params, update, content)) return null
    return content?.text("text") ?: (content as? JsonValue.JString)?.value ?: update.text("delta") ?: update.text("text")
}

private fun allowsAcpAssistantDelta(params: JsonValue, update: JsonValue, content: JsonValue?): Boolean {
    if (!RemoteBodyVisibility.allowsAssistantBody(params) || !RemoteBodyVisibility.allowsAssistantBody(update)) return false
    if (content == null) return true
    return RemoteBodyVisibility.allowsAssistantBody(content) &&
        (content.text("type") == "text" || content is JsonValue.JString)
}

internal fun readCodexTurnDiff(params: JsonValue): TurnFileChangeSummary? {
    val diff = params.text("diff").orEmpty()
    val files = TurnFileChangeAggregator.parseUnifiedDiff(diff)
    if (diff.isNotBlank() && files.isEmpty()) return null
    return TurnFileChangeAggregator.aggregateEntries(files, authoritativeTurnDiff = true)
        ?: TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true)
}

internal fun codexTimelineTerminalState(turn: JsonValue?): GenerationState = when (turn?.text("status")) {
    "failed" -> GenerationState.FAILED
    "interrupted", "cancelled" -> GenerationState.CANCELLED
    else -> GenerationState.COMPLETED
}

internal fun acpTimelineTerminalState(update: JsonValue): GenerationState {
    val stopReason = update.text("stopReason")
    return when {
        update.text("sessionUpdate") == "prompt_failed" || stopReason == "error" -> GenerationState.FAILED
        stopReason == "cancelled" -> GenerationState.CANCELLED
        stopReason in setOf("end_turn", "max_tokens", "max_turn_requests", "refusal") -> GenerationState.COMPLETED
        else -> GenerationState.OUTCOME_UNKNOWN
    }
}

internal fun codexFrameItemId(params: JsonValue): String? =
    params.nonBlankText("itemId") ?: params.nonBlankText("item_id")

internal fun codexSnapshotResultCallIds(item: JsonValue): Sequence<String> =
    (extractToolCallIdsForDurableEvent("tool/result", item) +
        listOfNotNull(codexFrameItemId(item)?.takeUnless { it == item.nonBlankText("id") })).asSequence()

internal fun acceptsCodexTurnToolItem(item: JsonValue, historical: Boolean): Boolean {
    val type = item.text("type")
    if (type !in CODEX_TOOL_ITEM_TYPES) return false
    if (!historical || type == "fileChange" || type in CODEX_TEAM_ITEM_TYPES) return true
    return type in CODEX_FUNCTION_CALL_TYPES && item.text("name") == "apply_patch"
}

internal fun isCompletedCodexSnapshotTool(item: JsonValue, type: String?, bareResult: Boolean): Boolean =
    bareResult || isToolBlockCompleted(item) || (type == "dynamicToolCall" && item.flag("success") != null)

/** 完整正文优先于摘要，原生内容数组中的隐藏块不会进入正文。 */
internal fun codexItemText(item: JsonValue): String? {
    val fullText = item.text("text") ?: item.text("content") ?: item.text("summary")
    if (fullText != null) return fullText
    val content = item.array("content") ?: item.array("input")
    val body = content?.filter(RemoteBodyVisibility::allowsAssistantBody)?.mapNotNull(::codexItemPartText)
    if (!body.isNullOrEmpty()) return body.joinToString("\n")
    return item.array("summary")?.takeIf { parts -> parts.all { it is JsonValue.JString } }
        ?.joinToString("\n") { (it as JsonValue.JString).value }
}

private fun codexItemPartText(part: JsonValue): String? =
    (part as? JsonValue.JString)?.value ?: part.text("text") ?: part.text("content")

internal fun includesKnownAcpUserChunks(snapshot: List<JsonValue>, known: List<JsonValue>): Boolean {
    // 补帧可能被截断，只有按顺序覆盖已收分片时才替换正文。
    var included = 0
    for (chunk in snapshot) {
        if (included < known.size && chunk == known[included]) included++
    }
    return included == known.size
}

/** 固定版 Codex ThreadItem 中能够提供可见执行步骤的类型。 */
private val CODEX_EXECUTION_ITEM_TYPES = setOf(
    "commandExecution", "mcpToolCall", "dynamicToolCall", "fileChange", "collabAgentToolCall",
    "subAgentActivity", "webSearch", "imageView", "imageGeneration", "sleep", "enteredReviewMode", "exitedReviewMode",
)

internal val CODEX_FUNCTION_CALL_TYPES = setOf("functionCall", "function_call")
internal val CODEX_FUNCTION_RESULT_TYPES = setOf("functionCallOutput", "function_call_output")
internal val CODEX_TOOL_ITEM_TYPES = CODEX_EXECUTION_ITEM_TYPES + CODEX_FUNCTION_CALL_TYPES + CODEX_FUNCTION_RESULT_TYPES
internal val CODEX_TEAM_ITEM_TYPES = setOf("collabAgentToolCall", "subAgentActivity")

/** 补帧先核对原生会话，兼容更新内容直接放在参数中的格式。 */
internal fun JsonValue.acpSessionUpdate(nativeSessionId: String): Pair<JsonValue, JsonValue>? {
    if (text("method") != "session/update") return null
    val params = at("params") ?: return null
    if (!matchesTimelineNativeSession(params, nativeSessionId)) return null
    return params to (params.at("update") ?: params)
}

internal fun identifiedAcpUserChunk(frame: JsonValue, nativeSessionId: String): Pair<String, JsonValue>? {
    val (params, update) = frame.acpSessionUpdate(nativeSessionId) ?: return null
    if (acpTimelineUpdateKind(update) != "user_message_chunk") return null
    val messageId = update.acpUserMessageId() ?: return null
    val content = visibleAcpUserBlock(params, update) ?: return null
    return "remote-acp-user:message:$messageId" to content
}

internal fun JsonValue.acpUserMessageId(): String? = text("messageId")?.takeIf { it.isNotBlank() }

internal fun visibleAcpUserBlock(params: JsonValue, update: JsonValue): JsonValue? {
    if (isHiddenAcpTimelineUpdate(params, update)) return null
    return update.at("content")?.takeIf { RemoteBodyVisibility.allowsUserBlock(it, inheritsHumanSource = false) }
}
