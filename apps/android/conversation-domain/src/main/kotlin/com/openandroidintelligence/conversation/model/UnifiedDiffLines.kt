package com.openandroidintelligence.conversation.model

private const val MAX_LCS_CELLS = 250_000L

internal fun String.logicalLines(): List<String> {
    if (isEmpty()) return emptyList()
    val trailingBreakLength = when {
        endsWith("\r\n") -> 2
        endsWith('\r') || endsWith('\n') -> 1
        else -> 0
    }
    return dropLast(trailingBreakLength).lines()
}

internal class ChangedLines(oldLines: List<String>, newLines: List<String>) {
    data class Edit(val oldStart: Int, val oldEnd: Int, val newStart: Int, val newEnd: Int)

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

    fun edits(): List<Edit> {
        if (old.isEmpty() && new.isEmpty()) return emptyList()
        val table = if (old.isEmpty() || new.isEmpty()) null else lcsTable()
        return if (table == null) listOf(edit(0, old.size, 0, new.size)) else collectEdits(table)
    }

    private fun collectEdits(table: IntArray): List<Edit> = buildList {
        var oldIndex = 0
        var newIndex = 0
        var oldStart = 0
        var newStart = 0
        while (oldIndex < old.size && newIndex < new.size) {
            when {
                old[oldIndex] == new[newIndex] -> {
                    addEditIfChanged(oldStart, oldIndex, newStart, newIndex)
                    oldStart = ++oldIndex
                    newStart = ++newIndex
                }
                table[(oldIndex + 1) * stride + newIndex] >= table[oldIndex * stride + newIndex + 1] -> oldIndex++
                else -> newIndex++
            }
        }
        addEditIfChanged(oldStart, old.size, newStart, new.size)
    }

    private fun MutableList<Edit>.addEditIfChanged(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int) {
        if (oldStart != oldEnd || newStart != newEnd) add(edit(oldStart, oldEnd, newStart, newEnd))
    }

    private fun edit(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int): Edit =
        Edit(prefix + oldStart, prefix + oldEnd, prefix + newStart, prefix + newEnd)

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
