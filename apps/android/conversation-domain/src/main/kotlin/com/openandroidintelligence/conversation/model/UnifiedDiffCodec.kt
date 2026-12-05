package com.openandroidintelligence.conversation.model

import java.io.ByteArrayOutputStream

internal object UnifiedDiffCodec {
    private const val DEV_NULL = "/dev/null"
    private const val NO_NEWLINE_MARKER = "\\ No newline at end of file"
    private const val QUOTED_PATH_CHARS = "\n\r\t\"\\"
    private val GIT_PATH_SEPARATOR = Regex("""[ \t]+(?=b/|"b/)""")
    private val HUNK_HEADER = Regex("""@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@.*""")

    fun parse(diff: String): List<FileChangeEntry> = buildList {
        if (diff.isNotBlank()) DiffParser(diff, this).read()
    }

    fun computeStats(
        oldText: String?,
        newText: String?,
        kind: FileChangeKind,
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

    fun build(
        path: String,
        oldText: String?,
        newText: String?,
        kind: FileChangeKind,
        oldPath: String?,
        contextLines: Int,
    ): String? {
        if (oldText == null && newText == null) return null
        val normPath = normalizeFileChangePath(path) ?: return null
        val normOldPath = normalizeFileChangePath(oldPath) ?: normPath
        val oldLines = oldText?.logicalLines()
        val newLines = newText?.logicalLines()
        if (oldLines == newLines && kind != FileChangeKind.RENAME) return null

        return buildString {
            appendFileHeaders(normPath, normOldPath, kind, oldLines != null, newLines != null)
            appendChanges(oldLines, newLines, contextLines)
        }
    }

    private fun StringBuilder.appendFileHeaders(
        path: String,
        oldPath: String,
        kind: FileChangeKind,
        hasOldText: Boolean,
        hasNewText: Boolean,
    ) {
        val oldHeader = when {
            hasOldText -> quoteDiffPath("a/$oldPath")
            kind == FileChangeKind.CREATE -> DEV_NULL
            else -> quoteDiffPath("a/$path")
        }
        val newHeader = if (!hasNewText && kind == FileChangeKind.DELETE) DEV_NULL else quoteDiffPath("b/$path")
        append("--- ").append(oldHeader).append("\n+++ ").append(newHeader)
    }

    private fun StringBuilder.appendChanges(oldLines: List<String>?, newLines: List<String>?, context: Int) {
        when {
            oldLines == null -> appendSingleSidedHunk(newLines.orEmpty(), '+')
            newLines == null -> appendSingleSidedHunk(oldLines, '-')
            else -> {
                val edits = ChangedLines(oldLines, newLines).edits()
                appendHunks(oldLines, newLines, edits, context.coerceAtLeast(0))
            }
        }
    }

    private fun StringBuilder.appendSingleSidedHunk(lines: List<String>, marker: Char) {
        val added = marker == '+'
        appendHunkHeader(0, if (added) 0 else lines.size, 0, if (added) lines.size else 0)
        lines.forEach { append('\n').append(marker).append(it) }
    }

    private fun StringBuilder.appendHunks(
        oldLines: List<String>,
        newLines: List<String>,
        edits: List<ChangedLines.Edit>,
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
        if (path.none { it in QUOTED_PATH_CHARS }) return path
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

    private class DiffParser(private val diff: String, private val entries: MutableList<FileChangeEntry>) {
        private var block: DiffFileBlock? = null

        fun read() {
            var offset = 0
            for (line in diff.lineSequence()) {
                val start = offset
                offset += line.length
                if (diff.getOrNull(offset) == '\r') offset++
                if (diff.getOrNull(offset) == '\n') offset++
                readLine(line, start)
            }
            finishBlock(diff.length)
        }

        private fun readLine(line: String, start: Int) {
            when {
                line.startsWith("diff --git ") -> {
                    finishBlock(start)
                    block = DiffFileBlock(start, readGitPaths(line.removePrefix("diff --git ")))
                }
                block?.consumeHunkLine(line) == true -> Unit
                line.startsWith("--- ") -> oldHeaderBlock(start).setOldHeader(line.removePrefix("--- "))
                else -> block?.readMetadata(line)
            }
        }

        private fun oldHeaderBlock(start: Int): DiffFileBlock {
            val current = block
            if (current != null && !current.hasOldHeader) return current
            finishBlock(start)
            return DiffFileBlock(start).also { block = it }
        }

        private fun finishBlock(end: Int) {
            val file = block ?: return
            val rawDiff = diff.substring(file.start, end).trim('\r', '\n')
            file.toEntry(rawDiff)?.let(entries::add)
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
                line.startsWith("rename from ") -> renameFrom = normalizeFileChangePath(decodeDiffPath(line.removePrefix("rename from ")))
                line.startsWith("rename to ") -> renameTo = normalizeFileChangePath(decodeDiffPath(line.removePrefix("rename to ")))
                line.startsWith("@@ ") -> readHunkHeader(line)
            }
        }

        private fun readHunkHeader(line: String) {
            val counts = HUNK_HEADER.matchEntire(line)?.groupValues ?: return
            oldRemaining = counts[1].ifEmpty { "1" }.toLongOrNull() ?: return
            newRemaining = counts[2].ifEmpty { "1" }.toLongOrNull() ?: return
            hasHunk = true
        }

        fun consumeHunkLine(line: String): Boolean {
            if (oldRemaining == 0L && newRemaining == 0L) return false
            if (line == NO_NEWLINE_MARKER || consumeContentLine(line)) return true
            oldRemaining = 0
            newRemaining = 0
            return false
        }

        private fun consumeContentLine(line: String): Boolean {
            // 以声明的旧、新行数划定区块，允许内容行本身恰好长得像文件头。
            when {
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
                else -> return false
            }
            return true
        }

        fun toEntry(diff: String): FileChangeEntry? {
            val oldPath = renameFrom ?: normalizeDiffPath(oldHeader, "a/") ?: gitPaths?.first
            val newPath = renameTo ?: normalizeDiffPath(newHeader, "b/") ?: gitPaths?.second
            val kind = changeKind(oldPath, newPath)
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

        private fun changeKind(oldPath: String?, newPath: String?): FileChangeKind = when {
            newFile || oldHeader == DEV_NULL -> FileChangeKind.CREATE
            deletedFile || newHeader == DEV_NULL -> FileChangeKind.DELETE
            isRename(oldPath, newPath) -> FileChangeKind.RENAME
            else -> FileChangeKind.MODIFY
        }

        private fun isRename(oldPath: String?, newPath: String?): Boolean =
            (renameFrom != null && renameTo != null) || (oldPath != null && newPath != null && oldPath != newPath)
    }

    private fun normalizeDiffPath(path: String?, prefix: String): String? =
        normalizeFileChangePath(path?.takeUnless { it == DEV_NULL }?.removePrefix(prefix))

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
                when {
                    char != '\\' || index == end -> append(char)
                    path.hasOctalByteAt(index, end) -> index = appendOctalPathBytes(path, index, end)
                    else -> append(decodePathEscape(path[index++]))
                }
            }
        }
    }

    private fun StringBuilder.appendOctalPathBytes(path: String, start: Int, end: Int): Int {
        // Git 可将一个 UTF-8 字符表示为连续的八进制字节。
        val bytes = ByteArrayOutputStream()
        var index = start
        while (true) {
            bytes.write(path.substring(index, index + 3).toInt(8))
            index += 3
            if (index >= end || path[index] != '\\' || !path.hasOctalByteAt(index + 1, end)) break
            index++
        }
        append(bytes.toByteArray().decodeToString())
        return index
    }

    private fun decodePathEscape(escaped: Char): Char = when (escaped) {
        'a' -> '\u0007'
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'v' -> '\u000B'
        else -> escaped
    }

    private fun String.hasOctalByteAt(index: Int, end: Int): Boolean =
        index + 2 < end && this[index] in '0'..'3' && this[index + 1] in '0'..'7' && this[index + 2] in '0'..'7'
}
