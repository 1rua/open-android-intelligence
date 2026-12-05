package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.LineDiffStats
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 将 ACP、DSH 与 Codex 的文件修改证据收敛为统一条目。
 *
 * 本对象只识别固定协议字段；路径规范化、统一 Diff 生成、文本行数统计和同路径合并
 * 均委托给 [TurnFileChangeAggregator]，避免在数据层重复维护另一套规则。
 */
internal object RemoteFileChangeExtractor {
    private const val CODEX_FILE_CHANGE_TOOL = "codex.filechange"
    private val logger = Logger.getLogger("RemoteFileChangeExtractor")

    /** 任务书明确列出的文件修改工具名；比较前统一转为小写。 */
    private val fileToolNames = setOf(
        "edit",
        "write",
        "write_file",
        "create_file",
        "edit_file",
        "str_replace",
        "str_replace_editor",
        "multi_edit",
        "apply_patch",
        "patch",
        "delete",
        "delete_file",
        "remove_file",
        "rename_file",
        "move_file",
        CODEX_FILE_CHANGE_TOOL,
    )

    /** 这些读取工具即使携带路径或位置信息，也不进入文件变动提取。 */
    private val readToolNames = setOf(
        "read",
        "read_file",
        "cat",
        "view",
        "grep",
        "search",
        "list_directory",
    )

    private val patchToolNames = setOf("apply_patch", "patch")
    private val customToolNames = setOf("customtoolcall", "custom_tool_call")

    private val pathKeys = arrayOf("path", "file_path")
    private const val MOVE_PATH_KEY = "move_path"
    private val oldTextKeys = arrayOf("oldText", "old_string", "old_str")
    private val newTextKeys = arrayOf("newText", "new_string", "new_str", "content")
    private val patchKeys = arrayOf("patch", "diff")

    /** 解析 Codex `fileChange` 与历史 `codex.fileChange` 中的 `changes` 数组。 */
    fun codexChanges(changes: List<JsonValue>, stepId: String): List<FileChangeEntry> {
        if (changes.isEmpty()) return emptyList()
        return complete(changes.filterNot { RemoteBodyVisibility.isHidden(it) }.flatMap { codexChangeEntries(it, stepId) })
    }

    /**
     * 解析 ACP 内容块、DSH 文件工具和 Codex `apply_patch`。
     *
     * [rawInput] 支持对象、数组或 JSON 字符串；补丁工具和固定自定义工具类型的字符串输入
     * 直接按补丁正文解析。
     */
    fun toolChanges(
        block: JsonValue,
        toolName: String,
        rawInput: JsonValue?,
        stepId: String,
    ): List<FileChangeEntry> {
        val normalizedTool = toolName.trim().lowercase()
        if (normalizedTool in readToolNames) return emptyList()

        val inputValue = rawInput ?: inputField(block)
        val decodedInput = decodeJsonString(inputValue)
        if (normalizedTool == CODEX_FILE_CHANGE_TOOL) {
            val changes = decodedInput?.array("changes") ?: block.array("changes").orEmpty()
            return codexChanges(changes, stepId)
        }

        val blockKind = fileChangeKind(block.text("kind"))
        val acceptsStructuredFields = normalizedTool in fileToolNames || blockKind != null
        val diffEntries = toolDiffEntries(block, inputValue, decodedInput, normalizedTool, stepId)
        if (!acceptsStructuredFields && diffEntries.isEmpty()) return emptyList()
        if (acceptsBarePatch(normalizedTool)) return complete(diffEntries)

        return complete(
            withToolFallbacks(
                diffEntries = diffEntries,
                block = block,
                decodedInput = decodedInput,
                kindHint = blockKind ?: toolKind(normalizedTool),
                acceptsStructuredFields = acceptsStructuredFields,
                stepId = stepId,
            ),
        )
    }

    private fun toolDiffEntries(
        block: JsonValue,
        input: JsonValue?,
        decodedInput: JsonValue?,
        normalizedTool: String,
        stepId: String,
    ): List<FileChangeEntry> {
        val contentEntries = contentDiffEntries(block, stepId)
        val patch = patchText(input, decodedInput, block, normalizedTool) ?: return contentEntries
        return contentEntries + parsePatchText(patch, stepId)
    }

    private fun withToolFallbacks(
        diffEntries: List<FileChangeEntry>,
        block: JsonValue,
        decodedInput: JsonValue?,
        kindHint: FileChangeKind?,
        acceptsStructuredFields: Boolean,
        stepId: String,
    ): List<FileChangeEntry> {
        // 同路径出现行级证据时省略结构化条目，位置只补齐尚未覆盖的路径。
        val entries = if (acceptsStructuredFields) {
            val pathsWithDiff = normalizedPaths(diffEntries.filter(::hasLineEvidence))
            diffEntries + structuredToolEntries(block, decodedInput, kindHint, stepId)
                .filterNot { normalizePath(it.path) in pathsWithDiff }
        } else {
            diffEntries
        }
        val coveredPaths = normalizedPaths(entries)
        val locations = locationPaths(block, decodedInput)
            .filterNot { it in coveredPaths }
            .mapNotNull { path -> buildEntry(path, kindHint = kindHint, stepId = stepId) }
        return entries + locations
    }

    private fun codexChangeEntries(change: JsonValue, stepId: String): List<FileChangeEntry> {
        val path = nonBlankStringField(change, *pathKeys)
        val kindValue = change.at("kind")
        val kind = fileChangeKind((kindValue as? JsonValue.JString)?.value)
            ?: fileChangeKind(kindValue?.text("type"))
        val movePath = kindValue?.nonBlankText(MOVE_PATH_KEY) ?: change.nonBlankText(MOVE_PATH_KEY)
        val diff = nonBlankStringField(change, *patchKeys)
        val renamed = movePath != null
        val targetPath = movePath ?: path
        if (targetPath == null && diff != null) return parsePatchText(diff, stepId)
        return listOfNotNull(
            buildEntry(
                path = targetPath,
                oldPath = if (renamed) path else change.nonBlankText("old_path"),
                kindHint = if (renamed) FileChangeKind.RENAME else kind,
                unifiedDiff = diff,
                stepId = stepId,
            ),
        )
    }

    private fun contentDiffEntries(block: JsonValue, stepId: String): List<FileChangeEntry> {
        val contentArrays = listOfNotNull(
            block.array("content"),
            block.at("toolCall")?.takeUnless { RemoteBodyVisibility.isHidden(it) }?.array("content"),
            block.at("tool_call")?.takeUnless { RemoteBodyVisibility.isHidden(it) }?.array("content"),
        )
        return contentArrays
            .flatten()
            .filter { it.isToolDiffNode() && !RemoteBodyVisibility.isHidden(it) }
            .distinct()
            .mapNotNull { node -> contentDiffEntry(node, stepId) }
    }

    private fun contentDiffEntry(node: JsonValue, stepId: String): FileChangeEntry? {
        val path = nonBlankStringField(node, *pathKeys)
        val oldText = stringField(node, *oldTextKeys)
        val newText = stringField(node, *newTextKeys)
        val diff = nonBlankStringField(node, *patchKeys)
        val kind = textKind(oldText, newText) ?: fileChangeKind(node.text("kind"))
        if (path == null && diff != null) return parsePatchText(diff, stepId).firstOrNull()
        return buildEntry(
            path = path,
            kindHint = kind,
            oldText = oldText,
            newText = newText,
            unifiedDiff = diff,
            stepId = stepId,
        )
    }

    private fun structuredToolEntries(
        block: JsonValue,
        decodedInput: JsonValue?,
        kindHint: FileChangeKind?,
        stepId: String,
    ): List<FileChangeEntry> {
        val fallback = parentOperationPaths(block, decodedInput)
        val edits = decodedInput?.array("edits")
            ?: block.array("edits")
            ?: (decodedInput as? JsonValue.JArray)?.items
        if (!edits.isNullOrEmpty()) {
            return edits.flatMap { operationEntries(it, fallback, kindHint, stepId) }
        }
        return operationEntries(decodedInput as? JsonValue.JObject ?: block, fallback, kindHint, stepId)
    }

    private fun parentOperationPaths(block: JsonValue, input: JsonValue?): OperationPaths = OperationPaths(
        path = nonBlankStringField(input, *pathKeys)
            ?: nonBlankStringField(block, *pathKeys)
            ?: locationPaths(block, input).firstOrNull(),
        oldPath = input?.nonBlankText("old_path") ?: block.nonBlankText("old_path"),
        newPath = input?.nonBlankText("new_path")
            ?: block.nonBlankText("new_path")
            ?: input?.nonBlankText(MOVE_PATH_KEY)
            ?: block.nonBlankText(MOVE_PATH_KEY),
    )

    private fun operationEntries(
        value: JsonValue,
        fallback: OperationPaths,
        kindHint: FileChangeKind?,
        stepId: String,
    ): List<FileChangeEntry> {
        val operation = value as? JsonValue.JObject ?: return emptyList()
        val paths = operationPaths(operation, fallback)
        val movePath = operation.nonBlankText(MOVE_PATH_KEY)
        val kind = fileChangeKind(operation.text("kind")) ?: kindHint ?: paths.renameKind(movePath)
        val targetPath = paths.target(movePath)
        val diff = nonBlankStringField(operation, *patchKeys)
        if (targetPath == null && diff != null) return parsePatchText(diff, stepId)

        val oldText = stringField(operation, *oldTextKeys)
        val newText = stringField(operation, *newTextKeys)
        return listOfNotNull(
            buildEntry(
                path = targetPath,
                oldPath = paths.source(targetPath, kind),
                kindHint = kind ?: textKind(oldText, newText) ?: FileChangeKind.UNKNOWN,
                oldText = oldText,
                newText = newText,
                unifiedDiff = diff,
                stepId = stepId,
            ),
        )
    }

    private fun operationPaths(value: JsonValue.JObject, fallback: OperationPaths): OperationPaths = OperationPaths(
        path = nonBlankStringField(value, *pathKeys) ?: fallback.path,
        oldPath = value.nonBlankText("old_path") ?: fallback.oldPath,
        newPath = value.nonBlankText("new_path") ?: fallback.newPath,
    )

    private data class OperationPaths(val path: String?, val oldPath: String?, val newPath: String?) {
        fun target(movePath: String?): String? = newPath ?: movePath ?: path ?: oldPath

        fun source(targetPath: String?, kind: FileChangeKind?): String? =
            oldPath ?: path?.takeIf { kind == FileChangeKind.RENAME && it != targetPath }

        fun renameKind(movePath: String?): FileChangeKind? =
            FileChangeKind.RENAME.takeIf { oldPath != null || newPath != null || movePath != null }
    }

    private fun buildEntry(
        path: String?,
        oldPath: String? = null,
        kindHint: FileChangeKind?,
        oldText: String? = null,
        newText: String? = null,
        unifiedDiff: String? = null,
        statsHint: LineDiffStats? = null,
        stepId: String,
    ): FileChangeEntry? {
        val normalizedPath = normalizePath(path) ?: return null
        val diff = unifiedDiff?.takeIf { it.isNotBlank() }
        val matching = matchingDiffEntry(diff, normalizedPath)
        val kind = kindHint ?: matching?.kind ?: FileChangeKind.UNKNOWN
        val resolvedOldPath = normalizePath(oldPath)?.takeUnless { it == normalizedPath }
            ?: matching?.oldPath?.takeIf { kind == FileChangeKind.RENAME }
        val stats = statsHint ?: resolveLineStats(matching, oldText, newText, kind, diff)
        return FileChangeEntry(
            path = normalizedPath,
            oldPath = resolvedOldPath,
            kind = kind,
            addedLines = stats.addedLines,
            removedLines = stats.removedLines,
            unifiedDiff = diff ?: TurnFileChangeAggregator.buildUnifiedDiff(
                normalizedPath,
                oldText,
                newText,
                kind,
                resolvedOldPath,
            ),
            oldText = oldText,
            newText = newText,
            sourceStepId = stepId,
        )
    }

    private fun matchingDiffEntry(diff: String?, path: String): FileChangeEntry? {
        if (diff == null) return null
        val parsed = TurnFileChangeAggregator.parseUnifiedDiff(diff)
        return parsed.singleOrNull() ?: parsed.firstOrNull { normalizePath(it.path) == path }
    }

    private fun resolveLineStats(
        matching: FileChangeEntry?,
        oldText: String?,
        newText: String?,
        kind: FileChangeKind,
        diff: String?,
    ): LineDiffStats = when {
        matching != null && (matching.addedLines != null || matching.removedLines != null) ->
            LineDiffStats(matching.addedLines, matching.removedLines)
        oldText != null || newText != null -> TurnFileChangeAggregator.computeLineDiffStats(oldText, newText, kind)
        else -> diff?.let(::partialDiffStats) ?: LineDiffStats(null, null)
    }

    private fun patchText(
        originalInput: JsonValue?,
        decodedInput: JsonValue?,
        block: JsonValue,
        normalizedTool: String,
    ): String? {
        val candidates = buildList {
            nonBlankStringField(decodedInput, *patchKeys)?.let(::add)
            nonBlankStringField(originalInput, *patchKeys)?.let(::add)
            nonBlankStringField(block, *patchKeys)?.let(::add)
            if (acceptsBarePatch(normalizedTool)) {
                decodedInput?.nonBlankText("input")?.let(::add)
                block.nonBlankText("input")?.let(::add)
                (originalInput as? JsonValue.JString)?.value?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        return candidates.firstOrNull { text ->
            looksLikePatch(text) || normalizedTool in patchToolNames
        }
    }

    private fun parsePatchText(text: String, stepId: String): List<FileChangeEntry> {
        val patch = text.trim('\r', '\n').takeIf { it.isNotBlank() } ?: return emptyList()
        if (!CodexPatchDiffParser.matches(patch)) {
            return TurnFileChangeAggregator.parseUnifiedDiff(patch).map { it.copy(sourceStepId = stepId) }
        }
        return CodexPatchDiffParser.parse(patch).mapNotNull { change ->
            buildEntry(
                path = change.path,
                oldPath = change.oldPath,
                kindHint = change.kind,
                oldText = change.oldText,
                newText = change.newText,
                statsHint = change.stats,
                stepId = stepId,
            )
        }
    }

    private fun partialDiffStats(diff: String): LineDiffStats? {
        var added = 0
        var removed = 0
        var hasBody = false
        for (line in diff.lineSequence()) {
            when {
                line.startsWith("@@") -> Unit
                line == "\\ No newline at end of file" -> Unit
                line.startsWith("--- ") || line.startsWith("+++ ") -> Unit
                line.startsWith("+") -> {
                    added += 1
                    hasBody = true
                }
                line.startsWith("-") -> {
                    removed += 1
                    hasBody = true
                }
                line.startsWith(" ") -> hasBody = true
            }
        }
        return if (hasBody) LineDiffStats(added, removed) else null
    }

    private fun complete(entries: List<FileChangeEntry>): List<FileChangeEntry> {
        if (entries.isEmpty()) return emptyList()
        val normalized = entries.map { entry ->
            entry.copy(
                path = normalizePath(entry.path) ?: entry.path,
                oldPath = normalizePath(entry.oldPath),
            )
        }
        return TurnFileChangeAggregator.aggregateEntries(normalized.distinct())?.files.orEmpty()
    }

    private fun hasLineEvidence(entry: FileChangeEntry): Boolean =
        entry.addedLines != null || entry.removedLines != null ||
            !entry.unifiedDiff.isNullOrBlank() || entry.oldText != null || entry.newText != null

    private fun normalizedPaths(entries: List<FileChangeEntry>): Set<String> =
        entries.mapNotNull { normalizePath(it.path) }.toSet()

    private fun locationPaths(block: JsonValue, decodedInput: JsonValue?): List<String> =
        listOf(decodedInput, block).flatMap { value ->
            value?.array("locations").orEmpty().mapNotNull { location ->
                when (location) {
                    is JsonValue.JString -> normalizePath(location.value)
                    is JsonValue.JObject -> nonBlankStringField(location, *pathKeys)
                    else -> null
                }
            }
        }

    private fun inputField(block: JsonValue): JsonValue? =
        block.at("rawInput") ?: block.at("raw_input") ?: block.at("arguments") ?: block.at("input")

    private fun decodeJsonString(value: JsonValue?): JsonValue? {
        if (value !is JsonValue.JString) return value
        val text = value.value.trim()
        if (text.isEmpty()) return null
        return try {
            Json.parse(text)
        } catch (error: JsonError) {
            logger.log(Level.FINE, "TOOL_INPUT_IS_NOT_JSON", error)
            null
        } catch (error: StringIndexOutOfBoundsException) {
            // 当前 JSON 解码器在 Unicode 转义被截断时会直接报字符串越界。
            logger.log(Level.FINE, "TRUNCATED_TOOL_INPUT_JSON", error)
            null
        }
    }

    private fun acceptsBarePatch(tool: String): Boolean = tool in patchToolNames || tool in customToolNames

    private fun toolKind(normalized: String): FileChangeKind? = when (normalized) {
        in setOf("delete", "delete_file", "remove_file") -> FileChangeKind.DELETE
        in setOf("rename_file", "move_file") -> FileChangeKind.RENAME
        in setOf("create_file") -> FileChangeKind.CREATE
        CODEX_FILE_CHANGE_TOOL, "apply_patch", "patch" -> null
        in fileToolNames -> FileChangeKind.MODIFY
        else -> null
    }

    private fun fileChangeKind(raw: String?): FileChangeKind? = when (raw?.trim()?.lowercase()) {
        "add", "create", "create_file" -> FileChangeKind.CREATE
        "update", "modify", "edit", "write", "write_file" -> FileChangeKind.MODIFY
        "delete", "remove", "delete_file" -> FileChangeKind.DELETE
        "move", "rename", "move_file", "rename_file" -> FileChangeKind.RENAME
        "unknown" -> FileChangeKind.UNKNOWN
        else -> null
    }

    private fun textKind(oldText: String?, newText: String?): FileChangeKind? = when {
        oldText != null && newText != null -> FileChangeKind.MODIFY
        oldText != null -> FileChangeKind.DELETE
        newText != null -> FileChangeKind.CREATE
        else -> null
    }

    private fun stringField(value: JsonValue?, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { value?.text(it) }

    // 同一来源按首个字符串字段取值，空串只触发来源回退。
    private fun nonBlankStringField(value: JsonValue?, vararg keys: String): String? =
        stringField(value, *keys)?.trim()?.takeIf { it.isNotEmpty() }

    private fun normalizePath(raw: String?): String? = TurnFileChangeAggregator.normalizePath(raw)

    private fun looksLikePatch(text: String): Boolean =
        CodexPatchDiffParser.matches(text) ||
            text.contains("diff --git ") ||
            (text.lineSequence().any { it.startsWith("--- ") } &&
                text.lineSequence().any { it.startsWith("+++ ") })
}

internal fun JsonValue.isToolDiffNode(): Boolean = text("type")?.equals("diff", ignoreCase = true) == true
