package com.openandroidintelligence.conversation.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnFileChangeAggregatorTest {
    @Test
    fun `同一路径反复更新后仍按首次出现的顺序展示`() {
        val summary = checkNotNull(TurnFileChangeAggregator.aggregateEntries(listOf(
            FileChangeEntry(" ./src\\z.kt ", kind = FileChangeKind.CREATE),
            FileChangeEntry("src/a.kt", kind = FileChangeKind.MODIFY, oldPath = "./src//a.kt"),
            FileChangeEntry("././.", kind = FileChangeKind.CREATE),
            FileChangeEntry("src//z.kt", kind = FileChangeKind.MODIFY),
        )))

        assertEquals(listOf("src/z.kt", "src/a.kt"), summary.files.map { it.path })
        assertEquals(listOf(FileChangeKind.CREATE, FileChangeKind.MODIFY), summary.files.map { it.kind })
        assertNull(summary.files[1].oldPath)
    }

    @Test
    fun `CREATE 与 MODIFY 同路径合并为 CREATE`() {
        val file = aggregateSingle(
            FileChangeEntry("created.kt", kind = FileChangeKind.CREATE, addedLines = 1),
            FileChangeEntry("./created.kt", kind = FileChangeKind.MODIFY, addedLines = 2, removedLines = 1),
        )

        assertEquals("created.kt", file.path)
        assertEquals(FileChangeKind.CREATE, file.kind)
        assertNull(file.oldPath)
        assertEquals(3, file.addedLines)
        assertEquals(1, file.removedLines)
    }

    @Test
    fun `CREATE 与 DELETE 抵消且单文件抵消后整体为空`() {
        assertNull(TurnFileChangeAggregator.aggregateEntries(listOf(
            FileChangeEntry("only.kt", kind = FileChangeKind.CREATE),
            FileChangeEntry("only.kt", kind = FileChangeKind.DELETE),
        )))

        val remaining = checkNotNull(TurnFileChangeAggregator.aggregateEntries(listOf(
            FileChangeEntry("removed.kt", kind = FileChangeKind.CREATE),
            FileChangeEntry("kept.kt", kind = FileChangeKind.MODIFY),
            FileChangeEntry("./removed.kt", kind = FileChangeKind.DELETE),
        )))
        assertEquals(listOf("kept.kt"), remaining.files.map { it.path })
    }

    @Test
    fun `MODIFY DELETE 以及 DELETE CREATE 和 UNKNOWN MODIFY 按状态机合并`() {
        val deleted = aggregateSingle(
            FileChangeEntry("file.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 2),
            FileChangeEntry("file.kt", kind = FileChangeKind.DELETE, removedLines = 3),
        )
        assertEquals(FileChangeKind.DELETE, deleted.kind)
        assertNull(deleted.oldPath)
        assertEquals(1, deleted.addedLines)
        assertEquals(5, deleted.removedLines)

        val revived = aggregateSingle(
            FileChangeEntry("file.kt", kind = FileChangeKind.DELETE, removedLines = 2),
            FileChangeEntry("file.kt", kind = FileChangeKind.CREATE, addedLines = 3),
        )
        assertEquals(FileChangeKind.MODIFY, revived.kind)
        assertNull(revived.oldPath)

        val resolvedUnknown = aggregateSingle(
            FileChangeEntry("file.kt", kind = FileChangeKind.UNKNOWN),
            FileChangeEntry("file.kt", kind = FileChangeKind.MODIFY, addedLines = 4),
        )
        assertEquals(FileChangeKind.MODIFY, resolvedUnknown.kind)
        assertNull(resolvedUnknown.oldPath)
        assertEquals(4, resolvedUnknown.addedLines)
    }

    @Test
    fun `MODIFY 与 MODIFY 累加行数并拼接不同补丁`() {
        val file = aggregateSingle(
            FileChangeEntry(
                path = "file.kt",
                kind = FileChangeKind.MODIFY,
                addedLines = 2,
                removedLines = 1,
                unifiedDiff = "first-diff",
                oldText = "old",
                newText = "middle",
                sourceStepId = "step-one",
            ),
            FileChangeEntry(
                path = "./file.kt",
                kind = FileChangeKind.MODIFY,
                addedLines = 3,
                removedLines = 4,
                unifiedDiff = "second-diff",
                oldText = "other-old",
                newText = "new",
                sourceStepId = "step-two",
            ),
        )

        assertEquals(FileChangeKind.MODIFY, file.kind)
        assertNull(file.oldPath)
        assertEquals(5, file.addedLines)
        assertEquals(5, file.removedLines)
        assertEquals("first-diff\nsecond-diff", file.unifiedDiff)
        assertEquals("old", file.oldText)
        assertEquals("new", file.newText)
        assertEquals("step-two", file.sourceStepId)
    }

    @Test
    fun `仅首尾空白不同的同路径补丁只保留一份`() {
        val file = aggregateSingle(
            FileChangeEntry("file.kt", kind = FileChangeKind.MODIFY, unifiedDiff = "same-diff"),
            FileChangeEntry("file.kt", kind = FileChangeKind.MODIFY, unifiedDiff = "\n same-diff \t"),
        )

        assertEquals("same-diff", file.unifiedDiff)
        assertNull(file.addedLines)
        assertNull(file.removedLines)
    }

    @Test
    fun `重命名来源转移后按来源状态归并为 CREATE 或 RENAME`() {
        val created = aggregateSingle(
            FileChangeEntry("source.kt", kind = FileChangeKind.CREATE, addedLines = 2),
            FileChangeEntry("target.kt", oldPath = "source.kt", kind = FileChangeKind.RENAME),
        )
        assertEquals("target.kt", created.path)
        assertEquals(FileChangeKind.CREATE, created.kind)
        assertNull(created.oldPath)
        assertEquals(2, created.addedLines)

        val renamed = aggregateSingle(
            FileChangeEntry("source.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 2),
            FileChangeEntry("target.kt", oldPath = "./source.kt", kind = FileChangeKind.RENAME),
        )
        assertEquals("target.kt", renamed.path)
        assertEquals(FileChangeKind.RENAME, renamed.kind)
        assertEquals("source.kt", renamed.oldPath)
        assertEquals(1, renamed.addedLines)
        assertEquals(2, renamed.removedLines)
    }

    @Test
    fun `RENAME 后同路径 MODIFY 保留最早旧路径`() {
        val file = aggregateSingle(
            FileChangeEntry("target.kt", oldPath = "source.kt", kind = FileChangeKind.RENAME),
            FileChangeEntry("target.kt", kind = FileChangeKind.MODIFY, addedLines = 3),
        )

        assertEquals("target.kt", file.path)
        assertEquals(FileChangeKind.RENAME, file.kind)
        assertEquals("source.kt", file.oldPath)
        assertEquals(3, file.addedLines)
    }

    @Test
    fun `连续重命名保留最早旧路径且往返重命名归并为 MODIFY`() {
        val chained = aggregateSingle(
            FileChangeEntry("b.kt", oldPath = "a.kt", kind = FileChangeKind.RENAME),
            FileChangeEntry("c.kt", oldPath = "b.kt", kind = FileChangeKind.RENAME),
        )
        assertEquals("c.kt", chained.path)
        assertEquals(FileChangeKind.RENAME, chained.kind)
        assertEquals("a.kt", chained.oldPath)

        val roundTrip = aggregateSingle(
            FileChangeEntry("b.kt", oldPath = "a.kt", kind = FileChangeKind.RENAME),
            FileChangeEntry("a.kt", oldPath = "b.kt", kind = FileChangeKind.RENAME),
        )
        assertEquals("a.kt", roundTrip.path)
        assertEquals(FileChangeKind.MODIFY, roundTrip.kind)
        assertNull(roundTrip.oldPath)
    }

    @Test
    fun `重命名后删除在原路径记录 DELETE`() {
        val file = aggregateSingle(
            FileChangeEntry("moved.kt", oldPath = "original.kt", kind = FileChangeKind.RENAME),
            FileChangeEntry("moved.kt", kind = FileChangeKind.DELETE),
        )

        assertEquals("original.kt", file.path)
        assertEquals(FileChangeKind.DELETE, file.kind)
        assertNull(file.oldPath)
    }

    @Test
    fun `重命名目标已有条目时转移结果继续走同路径合并`() {
        val file = aggregateSingle(
            FileChangeEntry(
                path = "target.kt",
                kind = FileChangeKind.CREATE,
                addedLines = 1,
                unifiedDiff = "target-diff",
            ),
            FileChangeEntry(
                path = "source.kt",
                kind = FileChangeKind.CREATE,
                addedLines = 2,
                unifiedDiff = "source-diff",
            ),
            FileChangeEntry("target.kt", oldPath = "source.kt", kind = FileChangeKind.RENAME),
        )

        assertEquals("target.kt", file.path)
        assertEquals(FileChangeKind.CREATE, file.kind)
        assertNull(file.oldPath)
        assertEquals(3, file.addedLines)
        assertEquals("target-diff\nsource-diff", file.unifiedDiff)
    }

    @Test
    fun `重命名删除回原路径后与原路径条目合并`() {
        val file = aggregateSingle(
            FileChangeEntry("moved.kt", oldPath = "original.kt", kind = FileChangeKind.RENAME),
            FileChangeEntry(
                path = "original.kt",
                kind = FileChangeKind.DELETE,
                removedLines = 1,
                unifiedDiff = "original-diff",
            ),
            FileChangeEntry(
                path = "moved.kt",
                kind = FileChangeKind.DELETE,
                removedLines = 2,
                unifiedDiff = "moved-diff",
            ),
        )

        assertEquals("original.kt", file.path)
        assertEquals(FileChangeKind.DELETE, file.kind)
        assertNull(file.oldPath)
        assertEquals(3, file.removedLines)
        assertEquals("original-diff\nmoved-diff", file.unifiedDiff)
    }

    @Test
    fun `缺失行数时从多文件补丁按路径或唯一条目补全`() {
        val multiFileDiff = """
            diff --git a/other.kt b/other.kt
            --- a/other.kt
            +++ b/other.kt
            @@ -1 +1 @@
            -old
            +new
            diff --git a/src/target.kt b/src/target.kt
            --- a/src/target.kt
            +++ b/src/target.kt
            @@ -1,2 +1,3 @@
            -old-a
            -old-b
            +new-a
            +new-b
            +new-c
        """.trimIndent()
        val matched = aggregateSingle(
            FileChangeEntry("./src//target.kt", kind = FileChangeKind.MODIFY, unifiedDiff = multiFileDiff),
        )
        assertEquals(3, matched.addedLines)
        assertEquals(2, matched.removedLines)
        assertEquals(multiFileDiff, matched.unifiedDiff)

        val uniqueDiff = """
            --- a/unique.kt
            +++ b/unique.kt
            @@ -1 +1,2 @@
            -old
            +new
            +extra
        """.trimIndent()
        val unique = aggregateSingle(
            FileChangeEntry("different-path.kt", kind = FileChangeKind.MODIFY, unifiedDiff = uniqueDiff),
        )
        assertEquals(2, unique.addedLines)
        assertEquals(1, unique.removedLines)
        assertEquals(uniqueDiff, unique.unifiedDiff)
    }

    @Test
    fun `缺失统计和补丁时由左右文本补算并生成补丁`() {
        val oldText = "old\nstay"
        val newText = "new\nstay\nlast"
        val file = aggregateSingle(
            FileChangeEntry(
                path = "./dir//file.kt",
                kind = FileChangeKind.MODIFY,
                unifiedDiff = " \n\t",
                oldText = oldText,
                newText = newText,
            ),
        )

        assertEquals("dir/file.kt", file.path)
        assertEquals(2, file.addedLines)
        assertEquals(1, file.removedLines)
        assertEquals(
            checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff("dir/file.kt", oldText, newText, FileChangeKind.MODIFY)),
            file.unifiedDiff,
        )
    }

    @Test
    fun `缺旧文覆写时 MODIFY 和 UNKNOWN 的删除行数保持为空`() {
        for (kind in listOf(FileChangeKind.MODIFY, FileChangeKind.UNKNOWN)) {
            val file = aggregateSingle(
                FileChangeEntry("$kind.kt", kind = kind, newText = "first\nsecond"),
            )
            assertEquals(2, file.addedLines)
            assertNull(file.removedLines)
            assertNotNull(file.unifiedDiff)
        }
    }

    @Test
    fun `文件行数全部缺失或部分缺失时总数只汇总非空值`() {
        val allMissing = checkNotNull(TurnFileChangeAggregator.aggregateEntries(listOf(
            FileChangeEntry("a.kt", kind = FileChangeKind.MODIFY),
            FileChangeEntry("b.kt", kind = FileChangeKind.UNKNOWN),
        )))
        assertNull(allMissing.totalAddedLines)
        assertNull(allMissing.totalRemovedLines)
        assertEquals(listOf(null, null), allMissing.files.map { it.addedLines })
        assertEquals(listOf(null, null), allMissing.files.map { it.removedLines })

        val partial = checkNotNull(TurnFileChangeAggregator.aggregateEntries(listOf(
            FileChangeEntry("a.kt", kind = FileChangeKind.MODIFY, addedLines = 2),
            FileChangeEntry("b.kt", kind = FileChangeKind.DELETE, removedLines = 3),
        )))
        assertEquals(2, partial.totalAddedLines)
        assertEquals(3, partial.totalRemovedLines)
        assertNull(partial.files[0].removedLines)
        assertNull(partial.files[1].addedLines)
    }

    @Test
    fun `步骤聚合跳过失败取消拒绝和指定步骤并补填来源`() {
        val normal = nativeStep(
            id = "step-normal",
            status = NativeExecutionStatus.COMPLETED,
            output = "tests passed\nno rejected actions\noutput complete",
            fileChanges = listOf(
                FileChangeEntry("normal.kt", kind = FileChangeKind.MODIFY, addedLines = 2),
            ),
        )
        val completedWithToken = nativeStep(
            id = "step-token",
            status = NativeExecutionStatus.COMPLETED,
            output = "user rejected\nline two\nline three",
            fileChanges = listOf(
                FileChangeEntry("token.kt", kind = FileChangeKind.DELETE, removedLines = 1, sourceStepId = "original-source"),
            ),
        )
        val skippedSteps = listOf(
            stepWithModifiedFile("step-failed", NativeExecutionStatus.FAILED, "failed normally", "failed.kt"),
            stepWithModifiedFile("step-cancelled", NativeExecutionStatus.RUNNING, " CANCELLED ", "cancelled.kt"),
            stepWithModifiedFile("step-rejected", NativeExecutionStatus.UNKNOWN, "rejected", "rejected.kt"),
            stepWithModifiedFile("step-user-rejected", NativeExecutionStatus.RUNNING, "user rejected", "user-rejected.kt"),
            stepWithModifiedFile("step-excluded", NativeExecutionStatus.COMPLETED, "completed", "excluded.kt"),
        )
        val summary = checkNotNull(TurnFileChangeAggregator.aggregateSteps(
            steps = skippedSteps + listOf(normal, completedWithToken),
            excludedStepIds = setOf("step-excluded"),
        ))

        assertEquals(listOf("normal.kt", "token.kt"), summary.files.map { it.path })
        assertEquals(listOf("step-normal", "original-source"), summary.files.map { it.sourceStepId })
        assertFalse(summary.authoritativeTurnDiff)
        assertEquals(2, summary.totalAddedLines)
        assertEquals(1, summary.totalRemovedLines)
    }

    @Test
    fun `部分直发文件仍覆盖步骤并保留原统计`() {
        val step = nativeStep(
            id = "edit", status = NativeExecutionStatus.COMPLETED,
            fileChanges = listOf(FileChangeEntry("tool-only.kt", kind = FileChangeKind.CREATE, addedLines = 1)),
        )
        val partial = TurnFileChangeSummary(
            files = listOf(FileChangeEntry("retained.kt", kind = FileChangeKind.CREATE, addedLines = 1, removedLines = 0)),
            totalAddedLines = 8,
            totalRemovedLines = 0,
            authoritativeTurnDiff = true,
            filesTruncated = true,
        )

        assertEquals(partial, TurnFileChangeAggregator.aggregateTurn(listOf(step), partial))
        assertNull(TurnFileChangeAggregator.aggregateTurn(listOf(step), partial.copy(files = emptyList())))
    }

    @Test
    fun `权威摘要优先于步骤且空文件返回空而非回退`() {
        val step = nativeStep(
            id = "step-file",
            status = NativeExecutionStatus.COMPLETED,
            fileChanges = listOf(FileChangeEntry("step.kt", kind = FileChangeKind.MODIFY, addedLines = 1)),
        )
        val authoritative = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(" ./authoritative//file.kt ", kind = FileChangeKind.CREATE, addedLines = 4)),
            totalAddedLines = 99,
            totalRemovedLines = 99,
            authoritativeTurnDiff = true,
        )
        val preferred = checkNotNull(TurnFileChangeAggregator.aggregateTurn(
            steps = listOf(step),
            authoritativeSummary = authoritative,
        ))
        assertEquals(listOf("authoritative/file.kt"), preferred.files.map { it.path })
        assertEquals(4, preferred.totalAddedLines)
        assertNull(preferred.totalRemovedLines)
        assertTrue(preferred.authoritativeTurnDiff)

        val emptyAuthoritative = TurnFileChangeSummary(
            files = emptyList(),
            totalAddedLines = 3,
            totalRemovedLines = 2,
            authoritativeTurnDiff = true,
        )
        assertNull(TurnFileChangeAggregator.aggregateTurn(
            steps = listOf(step),
            authoritativeSummary = emptyAuthoritative,
        ))

        val nonAuthoritative = TurnFileChangeSummary(
            files = listOf(FileChangeEntry("ignored.kt", kind = FileChangeKind.MODIFY)),
            totalAddedLines = null,
            totalRemovedLines = null,
            authoritativeTurnDiff = false,
        )
        val fromSteps = checkNotNull(TurnFileChangeAggregator.aggregateTurn(
            steps = listOf(step),
            authoritativeSummary = nonAuthoritative,
        ))
        assertEquals(listOf("step.kt"), fromSteps.files.map { it.path })
        assertFalse(fromSteps.authoritativeTurnDiff)
        assertNull(TurnFileChangeAggregator.aggregateTurn(
            steps = listOf(step),
            authoritativeSummary = nonAuthoritative,
            excludedStepIds = setOf(step.stepId),
        ))
    }

    @Test
    fun `权威变更全部无效或抵消时仍不回退步骤`() {
        val steps = listOf(nativeStep(
            id = "step-file",
            status = NativeExecutionStatus.COMPLETED,
            fileChanges = listOf(FileChangeEntry("step.kt", kind = FileChangeKind.MODIFY, addedLines = 1)),
        ))
        val invalid = listOf(
            FileChangeEntry(" ", kind = FileChangeKind.CREATE),
            FileChangeEntry("./.", kind = FileChangeKind.MODIFY),
        )
        val cancelledOut = listOf(
            FileChangeEntry("./temporary.kt", kind = FileChangeKind.CREATE, addedLines = 2),
            FileChangeEntry("temporary.kt", kind = FileChangeKind.DELETE, removedLines = 2),
        )

        assertEquals("step.kt", TurnFileChangeAggregator.aggregateTurn(steps)?.files?.single()?.path)
        for (files in listOf(invalid, cancelledOut, invalid + cancelledOut)) {
            assertNull(TurnFileChangeAggregator.aggregateTurn(
                steps,
                TurnFileChangeSummary(files, totalAddedLines = 2, totalRemovedLines = 2, authoritativeTurnDiff = true),
            ))
        }
    }

    private fun aggregateSingle(vararg entries: FileChangeEntry): FileChangeEntry =
        checkNotNull(TurnFileChangeAggregator.aggregateEntries(entries.toList())).files.single()

    private fun stepWithModifiedFile(
        id: String,
        status: NativeExecutionStatus,
        output: String,
        path: String,
    ): NativeExecutionStep = nativeStep(id, status, output, listOf(FileChangeEntry(path, kind = FileChangeKind.MODIFY)))

    private fun nativeStep(
        id: String,
        status: NativeExecutionStatus,
        output: String? = null,
        fileChanges: List<FileChangeEntry> = emptyList(),
    ): NativeExecutionStep = NativeExecutionStep(
        stepId = id,
        eventId = "event-$id",
        toolName = "test-tool",
        arguments = "{}",
        output = output,
        status = status,
        fileChanges = fileChanges,
    )
}
