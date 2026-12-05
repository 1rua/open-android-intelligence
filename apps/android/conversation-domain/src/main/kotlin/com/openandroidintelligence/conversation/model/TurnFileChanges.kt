package com.openandroidintelligence.conversation.model

enum class FileChangeKind {
    CREATE,
    MODIFY,
    DELETE,
    RENAME,
    UNKNOWN,
}

/** 单个文件的变更证据，缺失行数表示尚无对应方向的统计。 */
data class FileChangeEntry(
    val path: String,
    val oldPath: String? = null,
    val kind: FileChangeKind,
    val addedLines: Int? = null,
    val removedLines: Int? = null,
    val unifiedDiff: String? = null,
    val oldText: String? = null,
    val newText: String? = null,
    val sourceStepId: String? = null,
    /** 传输省略了部分或全部补丁正文，剩余证据只能预览。 */
    val diffBodyTruncated: Boolean = false,
)

/** 单轮次的文件变动与可用行数。 */
data class TurnFileChangeSummary(
    val files: List<FileChangeEntry>,
    val totalAddedLines: Int?,
    val totalRemovedLines: Int?,
    val authoritativeTurnDiff: Boolean = false,
    /** 传输只保留了部分文件，来源和整轮的原始统计仍然有效。 */
    val filesTruncated: Boolean = false,
)

data class LineDiffStats(
    val addedLines: Int?,
    val removedLines: Int?,
)

/** 会话展示和远端投影共用的行级差异与文件变动聚合规则。 */
object TurnFileChangeAggregator {
    private val EXCLUDED_OUTPUTS = setOf("cancelled", "canceled", "rejected", "denied", "declined", "aborted")
    private val EXCLUDED_STATUSES = EXCLUDED_OUTPUTS + setOf("failed", "error")
    private val EXCLUDED_OUTPUT_PREFIXES = listOf(
        "user rejected",
        "permission denied",
        "approval denied",
        "approval rejected",
        "tool call cancelled",
        "tool execution cancelled",
        "cancelled by user",
        "canceled by user",
    )

    /** 统一路径分隔形式，保留实际目录名与绝对路径的前导斜杠。 */
    fun normalizePath(raw: String?): String? = normalizeFileChangePath(raw)

    fun isExcludedStatus(rawStatus: String?): Boolean = rawStatus?.trim()?.lowercase() in EXCLUDED_STATUSES

    fun isExcludedStep(step: NativeExecutionStep, excludedStepIds: Set<String> = emptySet()): Boolean {
        if (step.status == NativeExecutionStatus.FAILED ||
            step.stepId in excludedStepIds || ToolCallPairing.normalizeCallId(step.stepId) in excludedStepIds
        ) return true

        val output = step.output?.trim()?.lowercase() ?: return false
        return output in EXCLUDED_OUTPUTS ||
            (step.status != NativeExecutionStatus.COMPLETED && EXCLUDED_OUTPUT_PREFIXES.any { output.startsWith(it) })
    }

    /** 解析标准补丁并保留每个文件的原始补丁片段。 */
    fun parseUnifiedDiff(diff: String): List<FileChangeEntry> = UnifiedDiffCodec.parse(diff)

    /** 缺少一侧文本时，只统计已知的一侧或由变更类型确认的零行。 */
    fun computeLineDiffStats(
        oldText: String?,
        newText: String?,
        kind: FileChangeKind = FileChangeKind.UNKNOWN,
    ): LineDiffStats = UnifiedDiffCodec.computeStats(oldText, newText, kind)

    /** 用逻辑行生成可展示的补丁，缺少一侧文本时只展示已知内容。 */
    fun buildUnifiedDiff(
        path: String,
        oldText: String?,
        newText: String?,
        kind: FileChangeKind = FileChangeKind.UNKNOWN,
        oldPath: String? = null,
        contextLines: Int = 3,
    ): String? = UnifiedDiffCodec.build(path, oldText, newText, kind, oldPath, contextLines)

    fun aggregateEntries(
        entries: List<FileChangeEntry>,
        authoritativeTurnDiff: Boolean = false,
    ): TurnFileChangeSummary? {
        val filesByPath = LinkedHashMap<String, FileChangeEntry>()
        for (entry in entries) {
            val incoming = completeEntry(entry) ?: continue
            val previousAtSource = if (incoming.kind == FileChangeKind.RENAME && incoming.oldPath != null) {
                filesByPath.remove(incoming.oldPath)
            } else null
            val transferred = if (previousAtSource == null) incoming else transferRename(previousAtSource, incoming)
            mergeAtPath(filesByPath, transferred)
        }

        if (filesByPath.isEmpty()) return null
        val files = filesByPath.values.toList()
        val totalAddedLines = files.mapNotNull { it.addedLines }.takeIf { it.isNotEmpty() }?.sum()
        val totalRemovedLines = files.mapNotNull { it.removedLines }.takeIf { it.isNotEmpty() }?.sum()
        return TurnFileChangeSummary(files, totalAddedLines, totalRemovedLines, authoritativeTurnDiff)
    }

    fun aggregateSteps(
        steps: List<NativeExecutionStep>,
        excludedStepIds: Set<String> = emptySet(),
    ): TurnFileChangeSummary? {
        val collected = buildList {
            for (step in steps) {
                if (isExcludedStep(step, excludedStepIds)) continue
                for (entry in step.fileChanges) {
                    add(if (entry.sourceStepId == null) entry.copy(sourceStepId = step.stepId) else entry)
                }
            }
        }
        return aggregateEntries(collected, authoritativeTurnDiff = false)
    }

    /** 权威摘要覆盖步骤证据。没有净变更时返回 null，表示该轮无需展示文件变动。 */
    fun aggregateTurn(
        steps: List<NativeExecutionStep>,
        authoritativeSummary: TurnFileChangeSummary? = null,
        excludedStepIds: Set<String> = emptySet(),
    ): TurnFileChangeSummary? {
        if (authoritativeSummary?.authoritativeTurnDiff != true) return aggregateSteps(steps, excludedStepIds)
        if (authoritativeSummary.files.isEmpty()) return null
        val summary = aggregateEntries(authoritativeSummary.files, authoritativeTurnDiff = true) ?: return null
        if (!authoritativeSummary.filesTruncated) return summary
        return summary.copy(
            totalAddedLines = authoritativeSummary.totalAddedLines,
            totalRemovedLines = authoritativeSummary.totalRemovedLines,
            filesTruncated = true,
        )
    }

    private fun completeEntry(entry: FileChangeEntry): FileChangeEntry? {
        val path = normalizePath(entry.path) ?: return null
        val oldPath = normalizePath(entry.oldPath)?.takeUnless { it == path }
        val stats = inferLineStats(entry, path)
        val diff = if (entry.unifiedDiff.isNullOrBlank() && entry.hasText) {
            buildUnifiedDiff(path, entry.oldText, entry.newText, entry.kind, oldPath)
        } else entry.unifiedDiff
        return entry.copy(
            path = path,
            oldPath = oldPath,
            addedLines = stats?.addedLines ?: entry.addedLines,
            removedLines = stats?.removedLines ?: entry.removedLines,
            unifiedDiff = diff,
        )
    }

    private val FileChangeEntry.hasText: Boolean get() = oldText != null || newText != null

    private fun inferLineStats(entry: FileChangeEntry, path: String): LineDiffStats? {
        if (entry.diffBodyTruncated || entry.addedLines != null || entry.removedLines != null) return null
        val matching = matchingDiffEntry(entry.unifiedDiff, path)
        if (matching != null && (matching.addedLines != null || matching.removedLines != null)) {
            return LineDiffStats(matching.addedLines, matching.removedLines)
        }
        if (!entry.hasText) return null
        return computeLineDiffStats(entry.oldText, entry.newText, entry.kind)
    }

    private fun matchingDiffEntry(diff: String?, path: String): FileChangeEntry? {
        if (diff.isNullOrBlank()) return null
        val parsed = parseUnifiedDiff(diff)
        return parsed.firstOrNull { it.path == path } ?: parsed.singleOrNull()
    }

    private fun transferRename(previousAtSource: FileChangeEntry, incoming: FileChangeEntry): FileChangeEntry {
        val merged = mergeEvidence(previousAtSource, incoming)
        return when (previousAtSource.kind) {
            FileChangeKind.CREATE -> merged.copy(kind = FileChangeKind.CREATE, oldPath = null)
            FileChangeKind.RENAME -> if (previousAtSource.oldPath == incoming.path) {
                merged.copy(kind = FileChangeKind.MODIFY, oldPath = null)
            } else {
                merged.copy(oldPath = previousAtSource.oldPath)
            }
            else -> merged.copy(oldPath = previousAtSource.oldPath ?: incoming.oldPath)
        }
    }

    private tailrec fun mergeAtPath(filesByPath: LinkedHashMap<String, FileChangeEntry>, incoming: FileChangeEntry) {
        val existing = filesByPath[incoming.path]
        if (existing == null) {
            filesByPath[incoming.path] = incoming
            return
        }
        if (existing.kind == FileChangeKind.CREATE && incoming.kind == FileChangeKind.DELETE) {
            filesByPath.remove(incoming.path)
            return
        }

        val merged = mergeEvidence(existing, incoming)
        val originalPath = existing.oldPath
        if (existing.kind == FileChangeKind.RENAME && incoming.kind == FileChangeKind.DELETE && originalPath != null) {
            filesByPath.remove(incoming.path)
            // 重命名后又删除时，沿原路径合并删除证据。
            return mergeAtPath(filesByPath, merged.copy(path = originalPath, oldPath = null))
        }

        filesByPath[incoming.path] = resolveMergedEntry(existing, merged)
    }

    private fun resolveMergedEntry(existing: FileChangeEntry, merged: FileChangeEntry): FileChangeEntry {
        // 转入的重命名保留其来源路径，目标路径已有的证据一并保留。
        if (merged.kind == FileChangeKind.RENAME) return merged
        return when (existing.kind) {
            FileChangeKind.CREATE -> merged.copy(kind = FileChangeKind.CREATE, oldPath = null)
            FileChangeKind.MODIFY -> preserveKindUnlessDeleted(merged, FileChangeKind.MODIFY)
            FileChangeKind.DELETE -> merged.copy(kind = kindAfterDeletion(merged.kind))
            FileChangeKind.RENAME -> preserveKindUnlessDeleted(
                merged, FileChangeKind.RENAME, existing.oldPath ?: merged.oldPath,
            )
            FileChangeKind.UNKNOWN -> merged
        }
    }

    private fun preserveKindUnlessDeleted(
        entry: FileChangeEntry,
        kind: FileChangeKind,
        oldPath: String? = entry.oldPath,
    ): FileChangeEntry = if (entry.kind == FileChangeKind.DELETE) {
        entry.copy(oldPath = null)
    } else {
        entry.copy(kind = kind, oldPath = oldPath)
    }

    private fun kindAfterDeletion(kind: FileChangeKind): FileChangeKind = when (kind) {
        FileChangeKind.CREATE, FileChangeKind.MODIFY -> FileChangeKind.MODIFY
        else -> FileChangeKind.DELETE
    }

    private fun mergeEvidence(existing: FileChangeEntry, incoming: FileChangeEntry): FileChangeEntry = incoming.copy(
        addedLines = addKnownCounts(existing.addedLines, incoming.addedLines),
        removedLines = addKnownCounts(existing.removedLines, incoming.removedLines),
        unifiedDiff = mergeDiffs(existing.unifiedDiff, incoming.unifiedDiff),
        oldText = existing.oldText ?: incoming.oldText,
        newText = incoming.newText ?: existing.newText,
        sourceStepId = incoming.sourceStepId ?: existing.sourceStepId,
        diffBodyTruncated = existing.diffBodyTruncated || incoming.diffBodyTruncated,
    )

    private fun addKnownCounts(first: Int?, second: Int?): Int? =
        if (first != null && second != null) first + second else first ?: second

    private fun mergeDiffs(first: String?, second: String?): String? = when {
        first.isNullOrBlank() -> second?.takeIf { it.isNotBlank() }
        second.isNullOrBlank() || first.trim() == second.trim() -> first
        else -> "$first\n$second"
    }
}

private val REPEATED_SLASHES = Regex("/{2,}")

internal fun normalizeFileChangePath(raw: String?): String? {
    val path = raw?.trim()?.replace('\\', '/')?.replace(REPEATED_SLASHES, "/") ?: return null
    var start = 0
    while (path.startsWith("./", start)) start += 2
    return path.substring(start).takeIf { it.isNotBlank() && it != "." }
}
