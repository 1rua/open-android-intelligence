package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.logging.Level
import java.util.logging.Logger

private val toolFormattingLogger = Logger.getLogger("RemoteTimelineToolFormatting")

private fun extractToolValue(value: JsonValue, key: String): JsonValue? {
    val target = if (key.contains('.')) {
        var current: JsonValue? = value
        for (part in key.split('.')) {
            current = current?.at(part)
            if (current == null) break
        }
        // 嵌套字段显式为 JSON null 时，不回退到带点号的同名字段。
        current ?: value.at(key)
    } else {
        value.at(key)
    }
    return target?.takeUnless { it is JsonValue.JNull }
}

private fun extractToolString(value: JsonValue, vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    extractToolValue(value, key)?.let(::formatToolStringValue)
}

private fun formatToolStringValue(target: JsonValue): String? = when (target) {
    is JsonValue.JString -> target.value
    is JsonValue.JObject, is JsonValue.JArray -> Json.canonical(target)
    is JsonValue.JNumber -> target.raw
    is JsonValue.JBool -> target.value.toString()
    is JsonValue.JNull -> null
}

internal fun toolArgumentsNode(block: JsonValue): JsonValue? = TOOL_ARGUMENT_KEYS.firstNotNullOfOrNull { key ->
    extractToolValue(block, key)
}

internal fun toolArgumentsText(block: JsonValue): String? = toolArgumentsNode(block)?.let(::formatToolStringValue)

internal fun toolArgumentsObject(value: JsonValue?): JsonValue.JObject? = when (value) {
    is JsonValue.JObject -> value
    is JsonValue.JString -> try {
        Json.parse(value.value) as? JsonValue.JObject
    } catch (failure: IllegalArgumentException) {
        toolFormattingLogger.log(Level.FINE, "TOOL_ARGUMENTS_INVALID_JSON", failure)
        null
    }
    else -> null
}

internal fun extractToolName(value: JsonValue, allowGenericFallback: Boolean = true): String {
    val mcpServer = value.nonBlankText("server")
    val mcpTool = value.nonBlankText("tool")
    if (mcpServer != null && mcpTool != null) return "$mcpServer: $mcpTool"
    val primary = extractToolString(
        value,
        "toolName",
        "tool_name",
        "name",
        "tool",
        "title",
        "function.name",
        "toolCall.name",
        "toolCall.title",
        "tool_call.name",
    )?.trim()?.takeUnless(ToolCallPairing::isPlaceholderToolName)
    if (primary != null) return primary
    return extractToolTypeName(value) ?: if (allowGenericFallback) "tool" else ""
}

private fun extractToolTypeName(value: JsonValue): String? {
    val rawType = extractToolString(value, "kind", "type")?.trim() ?: return null
    if (rawType in GENERIC_TOOL_WRAPPER_TYPES || ToolCallPairing.isPlaceholderToolName(rawType)) return null
    return rawType
}

private fun formatTextContentNode(node: JsonValue): String? = when (node) {
    is JsonValue.JString -> node.value.takeIf { it.isNotEmpty() }
    is JsonValue.JObject -> formatTextContentObject(node)
    else -> null
}

private fun formatTextContentObject(node: JsonValue.JObject): String? = when (node.text("type")?.lowercase()) {
    "text", "input_text", "output_text", "inputtext", "outputtext" -> firstContentText(node, "text", "value")
    "error-text", "error_text" -> firstContentText(node, "value", "text")
    "diff" -> node.nonBlankText("path") ?: "File change"
    "content" -> node.at("content")?.let(::formatTextContentNode)
    else -> null
}

private fun firstContentText(node: JsonValue.JObject, primary: String, fallback: String): String? =
    (node.text(primary) ?: node.text(fallback))?.takeIf { it.isNotEmpty() }

private fun formatToolOutputValue(target: JsonValue): String? = when (target) {
    is JsonValue.JString -> target.value.takeIf { it.isNotEmpty() }
    is JsonValue.JArray -> formatToolOutputArray(target)
    is JsonValue.JObject -> formatToolOutputObject(target)
    else -> formatToolStringValue(target)
}

private fun formatToolOutputArray(target: JsonValue.JArray): String? {
    val visible = target.items.filterNot(::isHiddenToolDiff)
    if (visible.isEmpty()) return null
    val texts = formatTextContentItems(visible) ?: return Json.canonical(JsonValue.JArray(visible))
    return texts.joinToString("\n").takeIf { it.isNotEmpty() }
}

private fun formatToolOutputObject(target: JsonValue.JObject): String? {
    if (isHiddenToolDiff(target)) return null
    return formatTextContentNode(target) ?: extractMcpContentEnvelopeText(target) ?: Json.canonical(target)
}

private fun isHiddenToolDiff(node: JsonValue): Boolean = node.isToolDiffNode() && RemoteBodyVisibility.isHidden(node)

private fun formatTextContentItems(items: List<JsonValue>): List<String>? {
    val texts = items.map(::formatTextContentNode)
    if (texts.any { it == null }) return null
    return texts.filterNotNull()
}

private fun extractMcpContentEnvelopeText(obj: JsonValue.JObject): String? {
    if (obj.fields.isEmpty() || !obj.fields.all { (key, _) -> key in MCP_CONTENT_ENVELOPE_KEYS }) return null
    val contentArray = (obj.at("contentItems") ?: obj.at("content_items") ?: obj.at("content")) as? JsonValue.JArray
        ?: return null
    if (contentArray.items.isEmpty()) return null
    val texts = formatTextContentItems(contentArray.items) ?: return null
    return texts.joinToString("\n").takeIf { it.isNotEmpty() }
}

internal fun extractToolOutput(block: JsonValue, includeDataField: Boolean = false): String? {
    for (key in TOOL_OUTPUT_KEYS) {
        formatToolOutputField(block, key)?.let { return it }
    }
    formatToolStreams(block)?.let { return it }
    return if (includeDataField) formatToolOutputField(block, "data") else null
}

private fun formatToolOutputField(block: JsonValue, key: String): String? =
    extractToolValue(block, key)?.let(::formatToolOutputValue)

private fun formatToolStreams(block: JsonValue): String? {
    val stdout = formatToolOutputField(block, "stdout")
    val stderr = formatToolOutputField(block, "stderr")
    if (stdout != null && stderr != null) return "$stdout\n$stderr"
    return stdout ?: stderr
}

internal fun isToolResultFailed(block: JsonValue): Boolean {
    if (block.flag("isError") == true || block.flag("is_error") == true) return true
    if (block.text("status")?.lowercase() in FAILED_TOOL_STATUSES) return true
    val exitCode = block.number("exitCode") ?: block.number("exit_code")
    if (exitCode != null && exitCode != 0L) return true
    return hasToolError(block.at("error"))
}

private fun hasToolError(error: JsonValue?): Boolean = when (error) {
    null, JsonValue.JNull -> false
    is JsonValue.JBool -> error.value
    is JsonValue.JString -> error.value.isNotBlank()
    else -> true
}

internal fun isToolBlockCompleted(block: JsonValue): Boolean {
    val status = block.text("status")?.lowercase()
    if (status in TERMINAL_TOOL_STATUSES) return true
    if (isToolResultFailed(block)) return true
    if (status in NON_TERMINAL_TOOL_STATUSES) return false
    return extractToolOutput(block) != null
}

private val TOOL_ARGUMENT_KEYS = arrayOf(
    "arguments", "rawInput", "raw_input", "input", "args", "command", "parameters", "params", "function.arguments", "changes",
)

private val TOOL_OUTPUT_KEYS = arrayOf(
    "rawOutput",
    "raw_output",
    "aggregatedOutput",
    "aggregated_output",
    "formattedOutput",
    "formatted_output",
    "output",
    "result",
    "contentItems",
    "content_items",
    "content",
    "response",
    "error",
    "text",
    "value",
)

private val MCP_CONTENT_ENVELOPE_KEYS = setOf("content", "contentItems", "content_items", "isError", "is_error", "type")

private val FAILED_TOOL_STATUSES = setOf(
    "failed",
    "error",
    "declined",
    "rejected",
    "denied",
    "cancelled",
    "canceled",
)

private val SUCCEEDED_TOOL_STATUSES = setOf(
    "completed",
    "done",
    "succeeded",
    "success",
)

private val TERMINAL_TOOL_STATUSES = FAILED_TOOL_STATUSES + SUCCEEDED_TOOL_STATUSES

internal val NON_TERMINAL_TOOL_STATUSES = setOf(
    "running",
    "in_progress",
    "inprogress",
    "pending",
    "queued",
    "started",
    "executing",
    "calling",
)

private val GENERIC_TOOL_WRAPPER_TYPES = setOf(
    "tool",
    "result",
    "tool_use",
    "tool_call",
    "toolCall",
    "tool_start",
    "tool_delta",
    "tool_call_update",
    "tool-call",
    "tool-call-delta",
    "tool_call_delta",
    "block-start",
    "block_start",
    "tool_result",
    "toolResult",
    "tool-result",
    "function",
    "function_call",
    "functionCall",
    "function_call_output",
    "functionCallOutput",
    "function_response",
    "functionResponse",
)

internal fun resolveTimelineToolStatus(
    block: JsonValue,
    completed: Boolean,
    rawStatus: String?,
    previous: NativeExecutionStatus?,
): NativeExecutionStatus = when {
    isToolResultFailed(block) -> NativeExecutionStatus.FAILED
    completed || rawStatus in SUCCEEDED_TOOL_STATUSES -> NativeExecutionStatus.COMPLETED
    previous != null && ToolCallPairing.isTerminalStatus(previous) -> previous
    else -> NativeExecutionStatus.RUNNING
}

internal fun toolStepFileChanges(
    block: JsonValue,
    id: String,
    toolName: String,
    input: JsonValue?,
    previous: List<FileChangeEntry>,
): List<FileChangeEntry> {
    val codexChanges = block.array("changes").takeIf { block.text("type") == "fileChange" }
    if (codexChanges != null) return RemoteFileChangeExtractor.codexChanges(codexChanges, id)
    return keepConfirmedFileEvidence(previous, RemoteFileChangeExtractor.toolChanges(block, toolName, input, id))
}

internal fun keepConfirmedFileEvidence(previous: List<FileChangeEntry>, incoming: List<FileChangeEntry>): List<FileChangeEntry> {
    if (previous.isEmpty()) return incoming
    return incoming.map { entry ->
        if (entry.hasFileDiffEvidence()) entry else previous.firstOrNull {
            it.path == entry.path && it.oldPath == entry.oldPath && it.hasFileDiffEvidence()
        } ?: entry
    }
}

private fun FileChangeEntry.hasFileDiffEvidence(): Boolean =
    unifiedDiff != null || oldText != null || newText != null || addedLines != null || removedLines != null

internal fun String.asToolDisplayName(): String = takeUnless(ToolCallPairing::isPlaceholderToolName).orEmpty()

internal val TOOL_USE_BLOCK_TYPES = setOf(
    "tool_use",
    "tool_call",
    "toolCall",
    "tool-call",
    "function_call",
    "functionCall",
)

internal val TOOL_RESULT_BLOCK_TYPES = setOf(
    "tool_result",
    "toolResult",
    "tool-result",
    "function_response",
    "functionResponse",
)

private val explicitCallIdFields = listOf("callId", "callID", "toolCallId", "tool_call_id", "call_id", "tool_use_id", "toolUseId")
private val callIdentityContainers = setOf("toolCall", "tool_call", "call", "toolUse", "tool_use")
private val callIdentityNesting = callIdentityContainers + listOf("result", "item", "data")

/** 使用协议定义的调用编号。仅非独立结果帧可退回记录编号。 */
internal fun extractToolCallId(value: JsonValue, allowRecordIdFallback: Boolean = true): String? {
    value.explicitCallId()?.let { return it }
    for (name in callIdentityNesting) {
        val child = value.at(name) ?: continue
        child.nestedCallId(name)?.let { return it }
    }

    value.normalizedCallField("stepId")?.let { return it }
    if (!allowRecordIdFallback) return null
    return value.normalizedCallField("id") ?: value.at("item")?.normalizedCallField("id")
}

private fun JsonValue.explicitCallId(): String? = explicitCallIdFields.firstNotNullOfOrNull(::normalizedCallField)

private fun JsonValue.nestedCallId(container: String): String? =
    explicitCallId() ?: normalizedCallField("stepId") ?: normalizedCallField("id").takeIf { container in callIdentityContainers }

private fun JsonValue.normalizedCallField(name: String): String? = ToolCallPairing.normalizeCallId(nonBlankText(name))

/**
 * 提取持久事件 `tool/call` / `tool/result` 中关联的全部工具调用 ID（支持 Codex `dsh/sessionHistory`
 * 将 `tool-result` 块写入 `data.message.content` 的信封形态），供历史分页收集归属消息行复用。
 */
internal fun extractToolCallIdsForDurableEvent(eventType: String?, data: JsonValue): List<String> {
    if (eventType == "tool/call") {
        return listOfNotNull(extractToolCallId(data, allowRecordIdFallback = true))
    }
    if (eventType == "tool/result") {
        val messageNode = data.at("message")
        val blocks = (messageNode?.array("content") ?: data.array("content")).orEmpty()
            .filter { it.text("type") in TOOL_RESULT_BLOCK_TYPES }
        val outer = extractToolCallId(data, allowRecordIdFallback = false)
            ?: messageNode?.let { extractToolCallId(it, allowRecordIdFallback = false) }
        if (blocks.isNotEmpty()) {
            val ids = blocks.mapNotNull { block ->
                extractToolCallId(block, allowRecordIdFallback = false) ?: outer.takeIf { blocks.size == 1 }
            }.distinct()
            if (ids.isNotEmpty()) return ids
        }
        return listOfNotNull(outer)
    }
    return emptyList()
}

/** 统一判定 Codex / 原生协议的内部条目（如 `contextCompaction`、`codex.compaction`、`hookPrompt`），实时与历史入口共用。 */
internal fun isHiddenProtocolToolPayload(value: JsonValue): Boolean {
    val candidates = listOfNotNull(
        value.nonBlankText("type"),
        value.nonBlankText("kind"),
        value.nonBlankText("itemType"),
        value.nonBlankText("item_type"),
        value.nonBlankText("name"),
        value.nonBlankText("toolName"),
        value.nonBlankText("tool_name"),
        value.nonBlankText("tool"),
        value.at("item")?.nonBlankText("type"),
        value.at("item")?.nonBlankText("name"),
        value.at("toolCall")?.nonBlankText("name"),
        value.at("toolCall")?.nonBlankText("type"),
        value.at("tool_call")?.nonBlankText("name"),
        value.at("function")?.nonBlankText("name"),
    )
    return candidates.any { ContextInjectionFilter.isHiddenProtocolItemType(it) }
}

internal fun codexFileChangeSummary(changes: JsonValue.JArray): String? = changes.items.mapNotNull { change ->
    val path = change.nonBlankText("path") ?: return@mapNotNull null
    val kind = change.nonBlankText("kind") ?: change.at("kind")?.nonBlankText("type")
    listOfNotNull(kind, path).joinToString(" ")
}.joinToString("\n").takeIf { it.isNotEmpty() }

internal val DURABLE_TOOL_CALL_TYPES = setOf("tool/call", "tool_start", "tool_call")

internal val ASSISTANT_BODY_DELTA_TYPES = setOf("text-delta", "reasoning-delta", "thinking-delta", "thought-delta")

internal val HARNESS_TODO_TOOLS = setOf("todo_write", "todowrite")
