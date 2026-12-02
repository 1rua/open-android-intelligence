package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.LineDiffStats
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/**
 * 将 ACP、DSH 与 Codex 的文件修改证据收敛为统一条目。
 *
 * 本对象只识别固定协议字段；路径规范化、统一 Diff 生成、文本行数统计和同路径合并
 * 均委托给 [TurnFileChangeAggregator]，避免在数据层重复维护另一套规则。
 */
internal object RemoteFileChangeExtractor {
    private const val CODEX_FILE_CHANGE_TOOL = "codex.filechange"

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
    private val oldPathKeys = arrayOf("old_path")
    private val newPathKeys = arrayOf("new_path")
    private const val MOVE_PATH_KEY = "move_path"
    private val oldTextKeys = arrayOf("oldText", "old_string", "old_str")
    private val newTextKeys = arrayOf("newText", "new_string", "new_str", "content")
    private val patchKeys = arrayOf("patch", "diff")

    private val codexSectionHeader = Regex(
        """^\*\*\* (Add File|Update File|Delete File):[ \t]*(.+?)[ \t]*$""",
    )
    private val codexMoveHeader = Regex("""^\*\*\* Move to:[ \t]*(.+?)[ \t]*$""")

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
        val normalizedTool = normalizeToolName(toolName)
        val blockKind = fileChangeKind(stringField(block, "kind"))
        if (normalizedTool in readToolNames) return emptyList()

        val inputValue = rawInput ?: inputField(block)
        val decodedInput = decodeJsonString(inputValue)

        if (normalizedTool == CODEX_FILE_CHANGE_TOOL) {
            val changes = arrayField(decodedInput, "changes")
                ?: arrayField(block, "changes")
                ?: return emptyList()
            return codexChanges(changes, stepId)
        }

        val operationKind = blockKind ?: toolKind(normalizedTool)
        val contentEntries = contentDiffEntries(block, stepId)
        val patchEntries = patchText(inputValue, decodedInput, block, normalizedTool)
            ?.let { parsePatchText(it, stepId) }
            .orEmpty()

        if (normalizedTool !in fileToolNames && blockKind == null &&
            contentEntries.isEmpty() && patchEntries.isEmpty()
        ) {
            return emptyList()
        }

        val diffCoveredPaths = (contentEntries + patchEntries)
            .filter(::hasLineEvidence)
            .mapNotNull { TurnFileChangeAggregator.normalizePath(it.path) }
            .toSet()
        val structuredEntries = when {
            normalizedTool in patchToolNames || normalizedTool in customToolNames -> emptyList()
            normalizedTool in fileToolNames || blockKind != null -> structuredToolEntries(
                block = block,
                decodedInput = decodedInput,
                kindHint = operationKind,
                stepId = stepId,
            ).filterNot { TurnFileChangeAggregator.normalizePath(it.path) in diffCoveredPaths }
            else -> emptyList()
        }

        val coveredPaths = (contentEntries + patchEntries + structuredEntries)
            .mapNotNull { TurnFileChangeAggregator.normalizePath(it.path) }
            .toSet()
        val locationEntries = if (normalizedTool in patchToolNames || normalizedTool in customToolNames) {
            emptyList()
        } else {
            locationPaths(block, decodedInput)
                .filterNot { it in coveredPaths }
                .mapNotNull { path -> buildEntry(path, kindHint = operationKind, stepId = stepId) }
        }

        return complete(contentEntries + patchEntries + structuredEntries + locationEntries)
    }

    private fun codexChangeEntries(change: JsonValue, stepId: String): List<FileChangeEntry> {
        val path = nonBlankStringField(change, *pathKeys)
        val kindValue = change.at("kind")
        val kind = fileChangeKind((kindValue as? JsonValue.JString)?.value)
            ?: fileChangeKind(stringField(kindValue, "type"))
        val movePath = nonBlankStringField(kindValue, MOVE_PATH_KEY)
            ?: nonBlankStringField(change, MOVE_PATH_KEY)
        val diff = nonBlankStringField(change, *patchKeys)
        val renamed = movePath != null
        val targetPath = movePath ?: path
        if (targetPath == null && diff != null) return parsePatchText(diff, stepId)
        return listOfNotNull(
            buildEntry(
                path = targetPath,
                oldPath = if (renamed) path else nonBlankStringField(change, *oldPathKeys),
                kindHint = if (renamed) FileChangeKind.RENAME else kind,
                unifiedDiff = diff,
                stepId = stepId,
            ),
        )
    }

    private fun contentDiffEntries(block: JsonValue, stepId: String): List<FileChangeEntry> {
        val contentArrays = listOfNotNull(
            arrayField(block, "content"),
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
        val kind = when {
            oldText == null && newText != null -> FileChangeKind.CREATE
            oldText != null && newText == null -> FileChangeKind.DELETE
            oldText != null && newText != null -> FileChangeKind.MODIFY
            else -> fileChangeKind(stringField(node, "kind"))
        }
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
        val inputObject = decodedInput as? JsonValue.JObject
        val blockObject = block as? JsonValue.JObject
        val parentPath = nonBlankStringField(inputObject, *pathKeys)
            ?: nonBlankStringField(blockObject, *pathKeys)
            ?: locationPaths(block, decodedInput).firstOrNull()
        val parentOldPath = nonBlankStringField(inputObject, *oldPathKeys)
            ?: nonBlankStringField(blockObject, *oldPathKeys)
        val parentNewPath = nonBlankStringField(inputObject, *newPathKeys)
            ?: nonBlankStringField(blockObject, *newPathKeys)
            ?: nonBlankStringField(inputObject, MOVE_PATH_KEY)
            ?: nonBlankStringField(blockObject, MOVE_PATH_KEY)
        val edits = arrayField(inputObject, "edits")
            ?: arrayField(blockObject, "edits")
            ?: (decodedInput as? JsonValue.JArray)?.items

        if (!edits.isNullOrEmpty()) {
            return edits.flatMap { edit ->
                operationEntries(
                    value = edit,
                    fallbackPath = parentPath,
                    fallbackOldPath = parentOldPath,
                    fallbackNewPath = parentNewPath,
                    kindHint = kindHint,
                    stepId = stepId,
                )
            }
        }
        return operationEntries(
            value = inputObject ?: blockObject,
            fallbackPath = parentPath,
            fallbackOldPath = parentOldPath,
            fallbackNewPath = parentNewPath,
            kindHint = kindHint,
            stepId = stepId,
        )
    }

    private fun operationEntries(
        value: JsonValue?,
        fallbackPath: String?,
        fallbackOldPath: String?,
        fallbackNewPath: String?,
        kindHint: FileChangeKind?,
        stepId: String,
    ): List<FileChangeEntry> {
        val objectValue = value as? JsonValue.JObject ?: return emptyList()
        val currentPath = nonBlankStringField(objectValue, *pathKeys) ?: fallbackPath
        val explicitOldPath = nonBlankStringField(objectValue, *oldPathKeys) ?: fallbackOldPath
        val explicitNewPath = nonBlankStringField(objectValue, *newPathKeys) ?: fallbackNewPath
        val movePath = nonBlankStringField(objectValue, MOVE_PATH_KEY)
        val kind = fileChangeKind(stringField(objectValue, "kind"))
            ?: kindHint
            ?: when {
                explicitOldPath != null || explicitNewPath != null || movePath != null -> FileChangeKind.RENAME
                else -> null
            }
        val targetPath = explicitNewPath ?: movePath ?: currentPath ?: explicitOldPath
        val sourcePath = when {
            explicitOldPath != null -> explicitOldPath
            kind == FileChangeKind.RENAME && currentPath != targetPath -> currentPath
            else -> null
        }
        val oldText = stringField(objectValue, *oldTextKeys)
        val newText = stringField(objectValue, *newTextKeys)
        val diff = nonBlankStringField(objectValue, *patchKeys)
        if (targetPath == null && diff != null) return parsePatchText(diff, stepId)
        val inferredKind = kind ?: when {
            oldText != null && newText != null -> FileChangeKind.MODIFY
            oldText == null && newText != null -> FileChangeKind.CREATE
            oldText != null && newText == null -> FileChangeKind.DELETE
            else -> FileChangeKind.UNKNOWN
        }
        return listOfNotNull(
            buildEntry(
                path = targetPath,
                oldPath = sourcePath,
                kindHint = inferredKind,
                oldText = oldText,
                newText = newText,
                unifiedDiff = diff,
                stepId = stepId,
            ),
        )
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
        val normalizedOldPath = normalizePath(oldPath)?.takeUnless { it == normalizedPath }
        val diff = unifiedDiff?.takeIf { it.isNotBlank() }
        val parsed = diff?.let { TurnFileChangeAggregator.parseUnifiedDiff(it) }.orEmpty()
        val matching = parsed.singleOrNull()
            ?: parsed.firstOrNull { normalizePath(it.path) == normalizedPath }
        val kind = kindHint ?: matching?.kind ?: FileChangeKind.UNKNOWN
        val resolvedOldPath = normalizedOldPath
            ?: matching?.oldPath?.takeIf { kind == FileChangeKind.RENAME }
        val stats = when {
            statsHint != null -> statsHint
            matching != null && (matching.addedLines != null || matching.removedLines != null) ->
                LineDiffStats(matching.addedLines, matching.removedLines)
            oldText != null || newText != null -> TurnFileChangeAggregator.computeLineDiffStats(oldText, newText, kind)
            diff != null -> partialDiffStats(diff) ?: LineDiffStats(null, null)
            else -> LineDiffStats(null, null)
        }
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
            if (normalizedTool in patchToolNames || normalizedTool in customToolNames) {
                nonBlankStringField(decodedInput, "input")?.let(::add)
                nonBlankStringField(block, "input")?.let(::add)
                (originalInput as? JsonValue.JString)?.value?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        return candidates.firstOrNull { text ->
            looksLikePatch(text) || normalizedTool in patchToolNames
        }
    }

    private fun parsePatchText(text: String, stepId: String): List<FileChangeEntry> {
        val patch = text.trim('\r', '\n').takeIf { it.isNotBlank() } ?: return emptyList()
        if (looksLikeCodexPatch(patch)) return parseCodexPatch(patch, stepId)
        return TurnFileChangeAggregator.parseUnifiedDiff(patch).map { it.copy(sourceStepId = stepId) }
    }

    private fun parseCodexPatch(text: String, stepId: String): List<FileChangeEntry> {
        val lines = text.lineSequence()
        val body = if (lines.any { it == "*** Begin Patch" }) lines.dropWhile { it != "*** Begin Patch" }.drop(1) else lines
        val sections = mutableListOf<CodexPatchSection>()
        var current: CodexPatchSection? = null

        fun finishCurrent() {
            current?.let(sections::add)
            current = null
        }

        for (line in body) {
            if (line == "*** End Patch") break
            val header = codexSectionHeader.find(line)
            if (header != null) {
                finishCurrent()
                current = CodexPatchSection(
                    kind = when (header.groupValues[1]) {
                        "Add File" -> FileChangeKind.CREATE
                        "Delete File" -> FileChangeKind.DELETE
                        else -> FileChangeKind.MODIFY
                    },
                    path = header.groupValues[2],
                )
                continue
            }
            val move = codexMoveHeader.find(line)
            if (move != null) {
                current?.movementTarget = move.groupValues[1]
                continue
            }
            val section = current ?: continue
            when {
                line.startsWith("@@") -> section.hasHunk = true
                line == "\\ No newline at end of file" -> Unit
                section.kind == FileChangeKind.CREATE && line.startsWith("+") -> section.add(line, added = true)
                section.kind == FileChangeKind.MODIFY && line.startsWith("+") -> section.add(line, added = true)
                section.kind == FileChangeKind.MODIFY && line.startsWith("-") -> section.add(line, added = false)
                section.kind == FileChangeKind.MODIFY && line.startsWith(" ") -> section.context(line)
                section.kind == FileChangeKind.MODIFY && line.isEmpty() && section.hasHunk -> section.context(" ")
            }
        }
        finishCurrent()

        return sections.mapNotNull { section ->
            val kind = if (section.movementTarget != null) FileChangeKind.RENAME else section.kind
            val targetPath = section.movementTarget ?: section.path
            val oldPath = section.path.takeIf { kind == FileChangeKind.RENAME }
            val oldText = section.oldLines.joinToString("\n")
                .takeIf { section.kind != FileChangeKind.CREATE && section.hasHunk }
            val newText = section.newLines.joinToString("\n").takeIf { section.hasHunk }
            buildEntry(
                path = targetPath,
                oldPath = oldPath,
                kindHint = kind,
                oldText = oldText,
                newText = newText,
                statsHint = if (section.kind != FileChangeKind.DELETE && section.hasHunk) {
                    LineDiffStats(section.addedCount, section.removedCount)
                } else null,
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

    private fun locationPaths(block: JsonValue, decodedInput: JsonValue?): List<String> =
        listOf(decodedInput, block).flatMap { value ->
            arrayField(value, "locations").orEmpty().mapNotNull { location ->
                when (location) {
                    is JsonValue.JString -> normalizePath(location.value)
                    is JsonValue.JObject -> nonBlankStringField(location, *pathKeys)
                    else -> null
                }
            }
        }

    private fun inputField(block: JsonValue): JsonValue? =
        block.at("rawInput") ?: block.at("raw_input") ?: block.at("arguments") ?: block.at("input")

    private fun decodeJsonString(value: JsonValue?): JsonValue? = when (value) {
        is JsonValue.JString -> value.value.trim().takeIf { it.isNotEmpty() }
            ?.let { text -> runCatching { Json.parse(text) }.getOrNull() }
        else -> value
    }

    private fun normalizeToolName(raw: String): String = raw.trim().lowercase()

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

    private fun stringField(value: JsonValue?, vararg keys: String): String? {
        val objectValue = value as? JsonValue.JObject ?: return null
        for (key in keys) {
            val candidate = objectValue.fields.firstOrNull { it.first == key }?.second
            if (candidate is JsonValue.JString) return candidate.value
        }
        return null
    }

    private fun nonBlankStringField(value: JsonValue?, vararg keys: String): String? =
        stringField(value, *keys)?.trim()?.takeIf { it.isNotEmpty() }

    private fun arrayField(value: JsonValue?, vararg keys: String): List<JsonValue>? {
        val objectValue = value as? JsonValue.JObject ?: return null
        for (key in keys) {
            val candidate = objectValue.fields.firstOrNull { it.first == key }?.second
            if (candidate is JsonValue.JArray) return candidate.items
        }
        return null
    }

    private fun normalizePath(raw: String?): String? = TurnFileChangeAggregator.normalizePath(raw)

    private fun looksLikePatch(text: String): Boolean =
        looksLikeCodexPatch(text) ||
            text.contains("diff --git ") ||
            (text.lineSequence().any { it.startsWith("--- ") } &&
                text.lineSequence().any { it.startsWith("+++ ") })

    private fun looksLikeCodexPatch(text: String): Boolean =
        text.lineSequence().any { it == "*** Begin Patch" || codexSectionHeader.matches(it) }

    private data class CodexPatchSection(
        val kind: FileChangeKind,
        val path: String,
        var movementTarget: String? = null,
        var hasHunk: Boolean = false,
        var addedCount: Int = 0,
        var removedCount: Int = 0,
        val oldLines: MutableList<String> = mutableListOf(),
        val newLines: MutableList<String> = mutableListOf(),
    ) {
        fun add(line: String, added: Boolean) {
            hasHunk = true
            val content = line.removePrefix(if (added) "+" else "-")
            if (added) {
                addedCount += 1
                newLines += content
            } else {
                removedCount += 1
                oldLines += content
            }
        }

        fun context(line: String) {
            hasHunk = true
            val content = line.removePrefix(" ")
            oldLines += content
            newLines += content
        }
    }
}

internal fun JsonValue.isToolDiffNode(): Boolean = text("type")?.equals("diff", ignoreCase = true) == true
