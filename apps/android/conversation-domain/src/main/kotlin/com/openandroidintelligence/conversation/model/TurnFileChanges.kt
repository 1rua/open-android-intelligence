package com.openandroidintelligence.conversation.model

import java.io.ByteArrayOutputStream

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
)

/** 单轮次的文件变动与可用行数。 */
data class TurnFileChangeSummary(
    val files: List<FileChangeEntry>,
    val totalAddedLines: Int?,
    val totalRemovedLines: Int?,
    val authoritativeTurnDiff: Boolean = false,
)

data class LineDiffStats(
    val addedLines: Int?,
    val removedLines: Int?,
)

/** 会话展示和远端投影共用的行级差异与文件变动聚合规则。 */
object TurnFileChangeAggregator {
    private const val DEV_NULL = "/dev/null"
    private const val NO_NEWLINE_MARKER = "\\ No newline at end of file"
    private const val MAX_LCS_CELLS = 250_000L
    private val REPEATED_SLASHES = Regex("/{2,}")
    private val GIT_PATH_SEPARATOR = Regex("""[ \t]+(?=b/|"b/)""")
    private val HUNK_HEADER = Regex("""@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@.*""")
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
    fun normalizePath(raw: String?): String? {
        val path = raw?.trim()?.replace('\\', '/')?.replace(REPEATED_SLASHES, "/") ?: return null
        var start = 0
        while (path.startsWith("./", start)) start += 2
        return path.substring(start).takeIf { it.isNotBlank() && it != "." }
    }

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
    fun parseUnifiedDiff(diff: String): List<FileChangeEntry> = buildList {
        if (diff.isBlank()) return@buildList

        var block: DiffFileBlock? = null
        fun finishBlock(end: Int) {
            val file = block ?: return
            file.toEntry(diff.substring(file.start, end).trim('\r', '\n'))?.let(::add)
        }

        var offset = 0
        for (line in diff.lineSequence()) {
            val start = offset
            offset += line.length
            if (diff.getOrNull(offset) == '\r') offset++
            if (diff.getOrNull(offset) == '\n') offset++

            when {
                line.startsWith("diff --git ") -> {
                    finishBlock(start)
                    block = DiffFileBlock(start, readGitPaths(line.removePrefix("diff --git ")))
                }
                block?.consumeHunkLine(line) == true -> Unit
                line.startsWith("--- ") -> {
                    val file = block?.takeUnless { it.hasOldHeader } ?: run {
                        finishBlock(start)
                        DiffFileBlock(start).also { block = it }
                    }
                    file.setOldHeader(line.removePrefix("--- "))
                }
                else -> block?.readMetadata(line)
            }
        }
        finishBlock(diff.length)
    }

    /** 缺少一侧文本时，只统计已知的一侧或由变更类型确认的零行。 */
    fun computeLineDiffStats(
        oldText: String?,
        newText: String?,
        kind: FileChangeKind = FileChangeKind.UNKNOWN,
    ): LineDiffStats {
        val oldLines = oldText?.logicalLines()
        val newLines = newText?.logicalLines()
        if (oldLines == null && newLines == null) return LineDiffStats(null, null)
        if (oldLines == null) return LineDiffStats(newLines?.size, 0.takeIf { kind == FileChangeKind.CREATE })
        if (newLines == null) return LineDiffStats(0.takeIf { kind == FileChangeKind.DELETE }, oldLines.size)

        val middle = ChangedLines(oldLines, newLines)
        val common = middle.prefix + middle.suffix + middle.commonLineCount()
        return LineDiffStats(newLines.size - common, oldLines.size - common)
    }

    /** 用逻辑行生成可展示的补丁，缺少一侧文本时只展示已知内容。 */
    fun buildUnifiedDiff(
        path: String,
        oldText: String?,
        newText: String?,
        kind: FileChangeKind = FileChangeKind.UNKNOWN,
        oldPath: String? = null,
        contextLines: Int = 3,
    ): String? {
        if (oldText == null && newText == null) return null
        val normPath = normalizePath(path) ?: return null
        val normOldPath = normalizePath(oldPath) ?: normPath
        val oldLines = oldText?.logicalLines()
        val newLines = newText?.logicalLines()
        if (oldLines == newLines && kind != FileChangeKind.RENAME) return null

        val oldHeader = when {
            oldLines == null && kind == FileChangeKind.CREATE -> DEV_NULL
            oldLines == null -> quoteDiffPath("a/$normPath")
            else -> quoteDiffPath("a/$normOldPath")
        }
        val newHeader = if (newLines == null && kind == FileChangeKind.DELETE) DEV_NULL else quoteDiffPath("b/$normPath")
        return buildString {
            append("--- ").append(oldHeader).append("\n+++ ").append(newHeader)
            when {
                oldLines == null -> {
                    val lines = newLines.orEmpty()
                    appendHunkHeader(0, 0, 0, lines.size)
                    lines.forEach { append('\n').append('+').append(it) }
                }
                newLines == null -> {
                    appendHunkHeader(0, oldLines.size, 0, 0)
                    oldLines.forEach { append('\n').append('-').append(it) }
                }
                else -> {
                    val edits = ChangedLines(oldLines, newLines).edits()
                    appendHunks(oldLines, newLines, edits, contextLines.coerceAtLeast(0))
                }
            }
        }
    }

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
        return aggregateEntries(authoritativeSummary.files, authoritativeTurnDiff = true)
    }

    private fun completeEntry(entry: FileChangeEntry): FileChangeEntry? {
        val path = normalizePath(entry.path) ?: return null
        val oldPath = normalizePath(entry.oldPath)?.takeUnless { it == path }
        var addedLines = entry.addedLines
        var removedLines = entry.removedLines
        var diff = entry.unifiedDiff
        val hasText = entry.oldText != null || entry.newText != null

        if (addedLines == null && removedLines == null && !diff.isNullOrBlank()) {
            val parsed = parseUnifiedDiff(diff)
            val matching = parsed.firstOrNull { it.path == path } ?: parsed.singleOrNull()
            addedLines = matching?.addedLines
            removedLines = matching?.removedLines
        }
        if (addedLines == null && removedLines == null && hasText) {
            val stats = computeLineDiffStats(entry.oldText, entry.newText, entry.kind)
            addedLines = stats.addedLines
            removedLines = stats.removedLines
        }
        if (diff.isNullOrBlank() && hasText) {
            diff = buildUnifiedDiff(path, entry.oldText, entry.newText, entry.kind, oldPath)
        }
        return entry.copy(
            path = path,
            oldPath = oldPath,
            addedLines = addedLines,
            removedLines = removedLines,
            unifiedDiff = diff,
        )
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

        // 转入的重命名保留其来源路径，目标路径已有的证据一并保留。
        filesByPath[incoming.path] = if (incoming.kind == FileChangeKind.RENAME) merged else when (existing.kind) {
            FileChangeKind.CREATE -> merged.copy(kind = FileChangeKind.CREATE, oldPath = null)
            FileChangeKind.MODIFY -> if (incoming.kind == FileChangeKind.DELETE) {
                merged.copy(oldPath = null)
            } else {
                merged.copy(kind = FileChangeKind.MODIFY)
            }
            FileChangeKind.DELETE -> if (incoming.kind == FileChangeKind.CREATE || incoming.kind == FileChangeKind.MODIFY) {
                merged.copy(kind = FileChangeKind.MODIFY)
            } else {
                merged.copy(kind = FileChangeKind.DELETE)
            }
            FileChangeKind.RENAME -> if (incoming.kind == FileChangeKind.DELETE) {
                merged.copy(oldPath = null)
            } else {
                merged.copy(kind = FileChangeKind.RENAME, oldPath = originalPath ?: incoming.oldPath)
            }
            FileChangeKind.UNKNOWN -> merged
        }
    }

    private fun mergeEvidence(existing: FileChangeEntry, incoming: FileChangeEntry): FileChangeEntry = incoming.copy(
        addedLines = addKnownCounts(existing.addedLines, incoming.addedLines),
        removedLines = addKnownCounts(existing.removedLines, incoming.removedLines),
        unifiedDiff = mergeDiffs(existing.unifiedDiff, incoming.unifiedDiff),
        oldText = existing.oldText ?: incoming.oldText,
        newText = incoming.newText ?: existing.newText,
        sourceStepId = incoming.sourceStepId ?: existing.sourceStepId,
    )

    private fun addKnownCounts(first: Int?, second: Int?): Int? =
        if (first != null && second != null) first + second else first ?: second

    private fun mergeDiffs(first: String?, second: String?): String? = when {
        first.isNullOrBlank() -> second?.takeIf { it.isNotBlank() }
        second.isNullOrBlank() || first.trim() == second.trim() -> first
        else -> "$first\n$second"
    }

    private fun String.logicalLines(): List<String> {
        if (isEmpty()) return emptyList()
        val trailingBreakLength = when {
            endsWith("\r\n") -> 2
            endsWith('\r') || endsWith('\n') -> 1
            else -> 0
        }
        return dropLast(trailingBreakLength).lines()
    }

    private data class LineEdit(val oldStart: Int, val oldEnd: Int, val newStart: Int, val newEnd: Int)

    private class ChangedLines(oldLines: List<String>, newLines: List<String>) {
        private val sharedLimit = minOf(oldLines.size, newLines.size)
        val prefix = (0 until sharedLimit).firstOrNull { oldLines[it] != newLines[it] } ?: sharedLimit
        val suffix = (0 until sharedLimit - prefix).firstOrNull {
            oldLines[oldLines.lastIndex - it] != newLines[newLines.lastIndex - it]
        } ?: (sharedLimit - prefix)
        private val old = oldLines.subList(prefix, oldLines.size - suffix)
        private val new = newLines.subList(prefix, newLines.size - suffix)
        private val stride = new.size + 1

        fun commonLineCount(): Int {
            if (old.isEmpty() || new.isEmpty()) return 0
            return lcsTable()?.get(0) ?: matchLineFrequencies()
        }

        fun edits(): List<LineEdit> {
            if (old.isEmpty() && new.isEmpty()) return emptyList()
            if (old.isEmpty() || new.isEmpty()) return listOf(edit(0, old.size, 0, new.size))
            val table = lcsTable() ?: return listOf(edit(0, old.size, 0, new.size))

            return buildList {
                var oldIndex = 0
                var newIndex = 0
                var oldStart = 0
                var newStart = 0
                while (oldIndex < old.size && newIndex < new.size) {
                    when {
                        old[oldIndex] == new[newIndex] -> {
                            if (oldStart != oldIndex || newStart != newIndex) {
                                add(edit(oldStart, oldIndex, newStart, newIndex))
                            }
                            oldStart = ++oldIndex
                            newStart = ++newIndex
                        }
                        table[(oldIndex + 1) * stride + newIndex] >= table[oldIndex * stride + newIndex + 1] -> oldIndex++
                        else -> newIndex++
                    }
                }
                if (oldStart != old.size || newStart != new.size) {
                    add(edit(oldStart, old.size, newStart, new.size))
                }
            }
        }

        private fun edit(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int): LineEdit =
            LineEdit(prefix + oldStart, prefix + oldEnd, prefix + newStart, prefix + newEnd)

        private fun lcsTable(): IntArray? {
            if (old.size.toLong() * new.size > MAX_LCS_CELLS) return null
            val table = IntArray((old.size + 1) * stride)
            for (i in old.indices.reversed()) {
                for (j in new.indices.reversed()) {
                    val cell = i * stride + j
                    table[cell] = if (old[i] == new[j]) {
                        1 + table[cell + stride + 1]
                    } else {
                        maxOf(table[cell + stride], table[cell + 1])
                    }
                }
            }
            return table
        }

        private fun matchLineFrequencies(): Int {
            // 超限时只按行及出现次数估算公共行上限，避免分配二次规模的对照表。
            val (smaller, larger) = if (old.size <= new.size) old to new else new to old
            val counts = smaller.groupingBy { it }.eachCount().toMutableMap()
            return larger.count { line ->
                val count = counts[line] ?: return@count false
                if (count == 1) counts.remove(line) else counts[line] = count - 1
                true
            }
        }
    }

    private fun StringBuilder.appendHunks(
        oldLines: List<String>,
        newLines: List<String>,
        edits: List<LineEdit>,
        context: Int,
    ) {
        var first = 0
        while (first < edits.size) {
            var last = first
            while (last < edits.lastIndex && edits[last + 1].oldStart - edits[last].oldEnd <= 2L * context) last++

            val leading = minOf(context, edits[first].oldStart, edits[first].newStart)
            val trailing = minOf(context, oldLines.size - edits[last].oldEnd, newLines.size - edits[last].newEnd)
            val oldStart = edits[first].oldStart - leading
            val newStart = edits[first].newStart - leading
            val oldEnd = edits[last].oldEnd + trailing
            val newEnd = edits[last].newEnd + trailing
            appendHunkHeader(oldStart, oldEnd - oldStart, newStart, newEnd - newStart)

            var oldIndex = oldStart
            for (index in first..last) {
                val edit = edits[index]
                for (i in oldIndex until edit.oldStart) append('\n').append(' ').append(oldLines[i])
                for (i in edit.oldStart until edit.oldEnd) append('\n').append('-').append(oldLines[i])
                for (i in edit.newStart until edit.newEnd) append('\n').append('+').append(newLines[i])
                oldIndex = edit.oldEnd
            }
            for (i in oldIndex until oldEnd) append('\n').append(' ').append(oldLines[i])
            first = last + 1
        }
    }

    private fun StringBuilder.appendHunkHeader(oldStart: Int, oldCount: Int, newStart: Int, newCount: Int) {
        val oldLine = if (oldCount == 0) oldStart else oldStart + 1
        val newLine = if (newCount == 0) newStart else newStart + 1
        append("\n@@ -").append(oldLine).append(',').append(oldCount)
            .append(" +").append(newLine).append(',').append(newCount).append(" @@")
    }

    private fun quoteDiffPath(path: String): String {
        if (path.none { it == '\n' || it == '\r' || it == '\t' || it == '"' || it == '\\' }) return path
        return buildString {
            append('"')
            for (char in path) {
                when (char) {
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    '"', '\\' -> append('\\').append(char)
                    else -> append(char)
                }
            }
            append('"')
        }
    }

    private class DiffFileBlock(
        val start: Int,
        private val gitPaths: Pair<String?, String?>? = null,
    ) {
        private var oldHeader: String? = null
        private var newHeader: String? = null
        private var renameFrom: String? = null
        private var renameTo: String? = null
        private var newFile = false
        private var deletedFile = false
        private var hasHunk = false
        private var oldRemaining = 0L
        private var newRemaining = 0L
        private var added = 0
        private var removed = 0

        val hasOldHeader: Boolean get() = oldHeader != null

        fun setOldHeader(path: String) {
            oldHeader = decodeDiffPath(path.substringBefore('\t'))
        }

        fun readMetadata(line: String) {
            when {
                line.startsWith("+++ ") -> newHeader = decodeDiffPath(line.removePrefix("+++ ").substringBefore('\t'))
                line.startsWith("new file mode ") -> newFile = true
                line.startsWith("deleted file mode ") -> deletedFile = true
                line.startsWith("rename from ") -> renameFrom = normalizePath(decodeDiffPath(line.removePrefix("rename from ")))
                line.startsWith("rename to ") -> renameTo = normalizePath(decodeDiffPath(line.removePrefix("rename to ")))
                line.startsWith("@@ ") -> {
                    val counts = HUNK_HEADER.matchEntire(line)?.groupValues ?: return
                    oldRemaining = counts[1].ifEmpty { "1" }.toLongOrNull() ?: return
                    newRemaining = counts[2].ifEmpty { "1" }.toLongOrNull() ?: return
                    hasHunk = true
                }
            }
        }

        fun consumeHunkLine(line: String): Boolean {
            if (oldRemaining == 0L && newRemaining == 0L) return false
            // 以声明的旧、新行数划定区块，允许内容行本身恰好长得像文件头。
            when {
                line == NO_NEWLINE_MARKER -> Unit
                line.startsWith(' ') && oldRemaining > 0 && newRemaining > 0 -> {
                    oldRemaining--
                    newRemaining--
                }
                line.startsWith('-') && oldRemaining > 0 -> {
                    oldRemaining--
                    removed++
                }
                line.startsWith('+') && newRemaining > 0 -> {
                    newRemaining--
                    added++
                }
                else -> {
                    oldRemaining = 0
                    newRemaining = 0
                    return false
                }
            }
            return true
        }

        fun toEntry(diff: String): FileChangeEntry? {
            val oldPath = renameFrom ?: normalizeDiffPath(oldHeader, "a/") ?: gitPaths?.first
            val newPath = renameTo ?: normalizeDiffPath(newHeader, "b/") ?: gitPaths?.second
            val kind = when {
                newFile || oldHeader == DEV_NULL -> FileChangeKind.CREATE
                deletedFile || newHeader == DEV_NULL -> FileChangeKind.DELETE
                renameFrom != null && renameTo != null -> FileChangeKind.RENAME
                oldPath != null && newPath != null && oldPath != newPath -> FileChangeKind.RENAME
                else -> FileChangeKind.MODIFY
            }
            val path = (if (kind == FileChangeKind.DELETE) oldPath else newPath ?: oldPath) ?: return null
            return FileChangeEntry(
                path = path,
                oldPath = oldPath.takeIf { kind == FileChangeKind.RENAME },
                kind = kind,
                addedLines = added.takeIf { hasHunk },
                removedLines = removed.takeIf { hasHunk },
                unifiedDiff = diff,
            )
        }
    }

    private fun normalizeDiffPath(path: String?, prefix: String): String? =
        normalizePath(path?.takeUnless { it == DEV_NULL }?.removePrefix(prefix))

    private fun readGitPaths(header: String): Pair<String?, String?>? {
        val paths = header.trim()
        val (leftEnd, rightStart) = if (paths.startsWith('"')) {
            val end = closingQuote(paths) ?: return null
            end + 1 to end + 1
        } else {
            val separators = GIT_PATH_SEPARATOR.findAll(paths).map { it.range }
            // 两侧文件名相同时优先使用对称分隔点，避免路径中的空格和 b/ 被当作分隔符。
            val separator = separators.firstOrNull { range ->
                val right = range.last + 1
                paths[right] == '"' || (range.first >= 2 && range.first == paths.length - right &&
                    paths.regionMatches(2, paths, right + 2, range.first - 2))
            } ?: separators.firstOrNull() ?: return null
            separator.first to separator.last + 1
        }
        return normalizeDiffPath(decodeDiffPath(paths.substring(0, leftEnd)), "a/") to
            normalizeDiffPath(decodeDiffPath(paths.substring(rightStart)), "b/")
    }

    private fun closingQuote(path: String): Int? {
        var index = 1
        while (index < path.length) {
            if (path[index] == '"') return index
            index += if (path[index] == '\\') 2 else 1
        }
        return null
    }

    private fun decodeDiffPath(raw: String): String {
        val path = raw.trim()
        if (path.length < 2 || !path.startsWith('"') || !path.endsWith('"')) return path
        val end = path.lastIndex
        return buildString {
            var index = 1
            while (index < end) {
                val char = path[index++]
                if (char != '\\' || index == end) {
                    append(char)
                    continue
                }
                if (path.hasOctalByteAt(index, end)) {
                    // Git 可将一个 UTF-8 字符表示为连续的八进制字节。
                    val bytes = ByteArrayOutputStream()
                    while (true) {
                        bytes.write(path.substring(index, index + 3).toInt(8))
                        index += 3
                        if (index >= end || path[index] != '\\' || !path.hasOctalByteAt(index + 1, end)) break
                        index++
                    }
                    append(bytes.toByteArray().decodeToString())
                } else {
                    append(when (val escaped = path[index++]) {
                        'a' -> '\u0007'
                        'b' -> '\b'
                        'f' -> '\u000C'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'v' -> '\u000B'
                        else -> escaped
                    })
                }
            }
        }
    }

    private fun String.hasOctalByteAt(index: Int, end: Int): Boolean =
        index + 2 < end && this[index] in '0'..'3' && this[index + 1] in '0'..'7' && this[index + 2] in '0'..'7'
}
