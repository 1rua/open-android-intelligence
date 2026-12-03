package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator

internal enum class DiffLineKind {
    ADDED,
    REMOVED,
    HUNK,
    HEADER,
    CONTEXT,
}

internal data class DiffDisplayLine(
    val text: String,
    val kind: DiffLineKind,
)

private class DiffHunkCursor {
    private var oldRemaining = 0L
    private var newRemaining = 0L

    fun classify(line: String): DiffLineKind {
        if (line.startsWith("@@ ")) return enterHunk(line)
        val inHunk = oldRemaining > 0L || newRemaining > 0L
        if (inHunk) classifyInHunk(line)?.let { return it }
        if (DIFF_HEADER_PREFIXES.any(line::startsWith)) {
            oldRemaining = 0L
            newRemaining = 0L
            return DiffLineKind.HEADER
        }
        return when {
            line.startsWith('+') -> DiffLineKind.ADDED
            line.startsWith('-') -> DiffLineKind.REMOVED
            else -> DiffLineKind.CONTEXT
        }
    }

    private fun enterHunk(line: String): DiffLineKind {
        val match = DIFF_HUNK_HEADER_REGEX.matchEntire(line)
        if (match != null) {
            oldRemaining = match.groupValues[1].ifEmpty { "1" }.toLongOrNull() ?: 0L
            newRemaining = match.groupValues[2].ifEmpty { "1" }.toLongOrNull() ?: 0L
        }
        return DiffLineKind.HUNK
    }

    private fun classifyInHunk(line: String): DiffLineKind? = when {
        line == "\\ No newline at end of file" -> DiffLineKind.CONTEXT
        line.startsWith('+') && newRemaining > 0L -> {
            newRemaining--
            DiffLineKind.ADDED
        }
        line.startsWith('-') && oldRemaining > 0L -> {
            oldRemaining--
            DiffLineKind.REMOVED
        }
        line.startsWith(' ') && oldRemaining > 0L && newRemaining > 0L -> {
            oldRemaining--
            newRemaining--
            DiffLineKind.CONTEXT
        }
        else -> null
    }
}

private val DIFF_HUNK_HEADER_REGEX = Regex("""@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@.*""")

private val DIFF_HEADER_PREFIXES = listOf(
    "diff --git ",
    "--- ",
    "+++ ",
    "index ",
    "new file mode ",
    "deleted file mode ",
    "rename from ",
    "rename to ",
    "similarity index ",
    "Binary files ",
)

/** 解析文件条目可用于展示的统一差异文本，无现成补丁时由新旧文本实时构造。 */
internal fun resolveDisplayDiff(entry: FileChangeEntry): String? {
    entry.unifiedDiff?.takeIf { it.isNotBlank() }?.let { return it }
    if (entry.oldText != null || entry.newText != null) {
        return TurnFileChangeAggregator.buildUnifiedDiff(
            path = entry.path,
            oldText = entry.oldText,
            newText = entry.newText,
            kind = entry.kind,
            oldPath = entry.oldPath,
        )?.takeIf { it.isNotBlank() }
    }
    return null
}

/** 按 Unified Diff 语法解析每行类型，用于逐行着色展示。 */
internal fun parseDiffDisplayLines(diff: String): List<DiffDisplayLine> {
    if (diff.isBlank()) return emptyList()
    val cursor = DiffHunkCursor()
    return diff.lines().map { line -> DiffDisplayLine(text = line, kind = cursor.classify(line)) }
}
