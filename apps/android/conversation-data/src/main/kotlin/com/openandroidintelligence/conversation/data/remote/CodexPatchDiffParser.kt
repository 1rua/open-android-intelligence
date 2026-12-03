package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.LineDiffStats

/** 按原顺序读取 Codex 补丁段落，保留正文和实际的增删行数。 */
internal object CodexPatchDiffParser {
    private const val BEGIN_PATCH = "*** Begin Patch"
    private const val END_PATCH = "*** End Patch"
    private val sectionHeader = Regex(
        """^\*\*\* (Add File|Update File|Delete File):[ \t]*(.+?)[ \t]*$""",
    )
    private val moveHeader = Regex("""^\*\*\* Move to:[ \t]*(.+?)[ \t]*$""")

    data class Change(
        val path: String,
        val oldPath: String?,
        val kind: FileChangeKind,
        val oldText: String?,
        val newText: String?,
        val stats: LineDiffStats?,
    )

    fun matches(text: String): Boolean =
        text.lineSequence().any { it == BEGIN_PATCH || sectionHeader.matches(it) }

    fun parse(text: String): List<Change> = buildList {
        var section: Section? = null
        for (line in patchBody(text)) {
            if (line == END_PATCH) break
            val header = sectionHeader.find(line)
            if (header == null) {
                section?.readLine(line)
                continue
            }
            section?.let { add(it.toChange()) }
            section = Section(sectionKind(header.groupValues[1]), header.groupValues[2])
        }
        section?.let { add(it.toChange()) }
    }

    private fun patchBody(text: String): Sequence<String> {
        val lines = text.lineSequence()
        if (lines.none { it == BEGIN_PATCH }) return lines
        return lines.dropWhile { it != BEGIN_PATCH }.drop(1)
    }

    private fun sectionKind(header: String): FileChangeKind = when (header) {
        "Add File" -> FileChangeKind.CREATE
        "Delete File" -> FileChangeKind.DELETE
        else -> FileChangeKind.MODIFY
    }

    private class Section(private val kind: FileChangeKind, private val path: String) {
        private var movementTarget: String? = null
        private var hasHunk = false
        private var addedCount = 0
        private var removedCount = 0
        private val oldLines = mutableListOf<String>()
        private val newLines = mutableListOf<String>()

        fun readLine(line: String) {
            val move = moveHeader.find(line)
            if (move != null) {
                movementTarget = move.groupValues[1]
                return
            }
            when {
                line.startsWith("@@") -> hasHunk = true
                line == "\\ No newline at end of file" -> Unit
                kind == FileChangeKind.CREATE && line.startsWith('+') -> addChangedLine(line, added = true)
                kind == FileChangeKind.MODIFY -> readUpdateLine(line)
            }
        }

        private fun readUpdateLine(line: String) {
            when {
                line.startsWith('+') -> addChangedLine(line, added = true)
                line.startsWith('-') -> addChangedLine(line, added = false)
                line.startsWith(' ') -> addContext(line.drop(1))
                line.isEmpty() && hasHunk -> addContext("")
            }
        }

        private fun addChangedLine(line: String, added: Boolean) {
            hasHunk = true
            val content = line.drop(1)
            if (added) {
                addedCount += 1
                newLines += content
            } else {
                removedCount += 1
                oldLines += content
            }
        }

        private fun addContext(content: String) {
            hasHunk = true
            oldLines += content
            newLines += content
        }

        fun toChange(): Change {
            // 移动只改变输出的路径和类型，正文与行数仍按原段落类型解释。
            val target = movementTarget
            val stats = if (kind != FileChangeKind.DELETE && hasHunk) LineDiffStats(addedCount, removedCount) else null
            return Change(
                path = target ?: path,
                oldPath = path.takeIf { target != null },
                kind = if (target != null) FileChangeKind.RENAME else kind,
                oldText = if (kind != FileChangeKind.CREATE && hasHunk) oldLines.joinToString("\n") else null,
                newText = if (hasHunk) newLines.joinToString("\n") else null,
                stats = stats,
            )
        }
    }
}
