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
    fun `路径统一分隔符并保留绝对路径和真实目录`() {
        assertEquals("src/Main.kt", TurnFileChangeAggregator.normalizePath("  .\\.//src\\\\Main.kt \t"))
        assertEquals("/src/Main.kt", TurnFileChangeAggregator.normalizePath(" ///src//Main.kt "))
        assertEquals("a/foo.kt", TurnFileChangeAggregator.normalizePath("./a/foo.kt"))
        assertEquals("b/foo.kt", TurnFileChangeAggregator.normalizePath("b/foo.kt"))
        listOf(null, "", "  \t", ".", "././", "././.").forEach {
            assertNull(TurnFileChangeAggregator.normalizePath(it))
        }
    }

    @Test
    fun `解析多文件补丁中的新建删除纯重命名二进制和普通修改`() {
        val diff = """
            diff --git a/new file.kt b/new file.kt
            new file mode 100644
            --- /dev/null
            +++ b/new file.kt
            @@ -0,0 +1,2 @@
            +first
            +second
            diff --git a/deleted.kt b/deleted.kt
            deleted file mode 100644
            --- a/deleted.kt
            +++ /dev/null
            @@ -1 +0,0 @@
            -gone
            diff --git "a/a/old file.kt" "b/b/new file.kt"
            similarity index 100%
            rename from "a/old file.kt"
            rename to "b/new file.kt"
            diff --git a/image.bin b/image.bin
            index 0123456..1234567 100644
            Binary files a/image.bin and b/image.bin differ
            diff --git a/Main.kt b/Main.kt
            --- a/Main.kt
            +++ b/Main.kt
            @@ -1,2 +1,3 @@ method
             keep
            -old
            \ No newline at end of file
            +new
            +next
        """.trimIndent()

        val files = TurnFileChangeAggregator.parseUnifiedDiff("\r\n" + diff.replace("\n", "\r\n") + "\r\n\r\n")
        assertEquals(listOf("new file.kt", "deleted.kt", "b/new file.kt", "image.bin", "Main.kt"), files.map { it.path })
        assertEquals(
            listOf(FileChangeKind.CREATE, FileChangeKind.DELETE, FileChangeKind.RENAME, FileChangeKind.MODIFY, FileChangeKind.MODIFY),
            files.map { it.kind },
        )
        assertEquals("a/old file.kt", files[2].oldPath)
        assertEquals(listOf(2 to 0, 0 to 1, null to null, null to null, 2 to 1), files.map { it.addedLines to it.removedLines })
        assertEquals(diff.substringAfter("differ\n").replace("\n", "\r\n"), files.last().unifiedDiff)
    }

    @Test
    fun `无Git头的相邻文件准确区分文件头与长得一样的代码行`() {
        val diff = listOf(
            "--- a/a/first.kt\t2026-12-01 00:00:00",
            "+++ b/a/first.kt\t2026-12-02 00:00:00",
            "@@ -1,2 +1,2 @@",
            "---bar",
            "--- looks like an old header",
            "+++count",
            "+++ looks like a new header",
            "\\ No newline at end of file",
            "--- a/second.kt",
            "+++ b/second.kt",
            "@@ -1 +1 @@",
            "-old",
            "+new",
        ).joinToString("\r")

        val files = TurnFileChangeAggregator.parseUnifiedDiff(diff)
        assertEquals(listOf("a/first.kt", "second.kt"), files.map { it.path })
        assertEquals(listOf(2 to 2, 1 to 1), files.map { it.addedLines to it.removedLines })
        assertTrue(files.first().unifiedDiff.orEmpty().endsWith("\\ No newline at end of file"))
        assertFalse("second.kt" in files.first().unifiedDiff.orEmpty())
        assertEquals(emptyList<FileChangeEntry>(), TurnFileChangeAggregator.parseUnifiedDiff(" \r\n\t"))
    }

    @Test
    fun `路径仅出现在Git头或纯文件头时仍能识别变更`() {
        val gitFiles = TurnFileChangeAggregator.parseUnifiedDiff(
            """
                diff --git a/dir b/nested/image file.bin b/dir b/nested/image file.bin
                new file mode 100644
                diff --git "a/old file.bin" "b/old file.bin"
                deleted file mode 100644
            """.trimIndent(),
        )
        assertEquals(listOf("dir b/nested/image file.bin", "old file.bin"), gitFiles.map { it.path })
        assertEquals(listOf(FileChangeKind.CREATE, FileChangeKind.DELETE), gitFiles.map { it.kind })
        assertNull(gitFiles.first().addedLines)
        assertNull(gitFiles[1].removedLines)

        val bareFiles = TurnFileChangeAggregator.parseUnifiedDiff(
            """
                --- /dev/null
                +++ b/fresh.kt
                @@ -0,0 +1 @@
                +first
                --- a/obsolete.kt
                +++ /dev/null
                @@ -1 +0,0 @@
                -gone
                --- a/original.kt
                +++ b/renamed.kt
                @@ -1 +1 @@
                -old
                +new
            """.trimIndent(),
        )
        assertEquals(listOf("fresh.kt", "obsolete.kt", "renamed.kt"), bareFiles.map { it.path })
        assertEquals(
            listOf(FileChangeKind.CREATE, FileChangeKind.DELETE, FileChangeKind.RENAME),
            bareFiles.map { it.kind },
        )
        assertEquals("original.kt", bareFiles.last().oldPath)
    }

    @Test
    fun `Git引号路径还原引号制表符及八进制文件名`() {
        val diff = """
            diff --git "a/dir/\303\251\t\"name\".bin" "b/dir/\303\251\t\"name\".bin"
            Binary files differ
        """.trimIndent()
        val entry = TurnFileChangeAggregator.parseUnifiedDiff(diff).single()
        assertEquals("dir/é\t\"name\".bin", entry.path)
        assertEquals(diff, entry.unifiedDiff)
    }

    @Test
    fun `行数使用最长公共子序列且生成的修改补丁可回解析`() {
        val oldText = "first\nstay\nsecond\nlast"
        val newText = "first\nsecond\nstay\nthird\nlast\r\n"
        val stats = TurnFileChangeAggregator.computeLineDiffStats(oldText, newText)
        assertEquals(LineDiffStats(2, 1), stats)

        val diff = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff("./a//my file.kt", oldText, newText))
        val entry = TurnFileChangeAggregator.parseUnifiedDiff(diff).single()
        assertEquals("a/my file.kt", entry.path)
        assertEquals(FileChangeKind.MODIFY, entry.kind)
        assertEquals(stats, LineDiffStats(entry.addedLines, entry.removedLines))
        assertTrue(diff.contains("@@ -1,4 +1,5 @@"))
    }

    @Test
    fun `远隔修改生成分段补丁且每段上下文遵从配置`() {
        val oldLines = List(12) { "line-$it" }
        val newLines = oldLines.toMutableList().apply {
            this[2] = "change-2"
            this[9] = "change-9"
        }
        val diff = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff(
            "file.kt", oldLines.joinToString("\n"), newLines.joinToString("\n"), contextLines = 1,
        ))
        assertEquals(listOf("@@ -2,3 +2,3 @@", "@@ -9,3 +9,3 @@"), diff.lineSequence().filter { it.startsWith("@@") }.toList())
        assertEquals(listOf(" line-1", " line-3", " line-8", " line-10"), diff.lineSequence().filter { it.startsWith(' ') }.toList())
        assertEquals(listOf(2 to 2), TurnFileChangeAggregator.parseUnifiedDiff(diff).map { it.addedLines to it.removedLines })
    }

    @Test
    fun `零上下文的插入和删除使用标准空范围行号`() {
        val inserted = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff("f", "a\nb", "a\nx\nb", contextLines = 0))
        assertTrue(inserted.contains("@@ -1,0 +2,1 @@\n+x"))
        val deleted = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff("f", "a\nx\nb", "a\nb", contextLines = 0))
        assertTrue(deleted.contains("@@ -2,1 +1,0 @@\n-x"))
    }

    @Test
    fun `超限时统计近似公共行且生成有上下文的替换补丁`() {
        val middle = (1..600).map { "line-$it" }
        val oldText = (listOf("before") + middle + "after").joinToString("\n")
        val newText = (listOf("before") + middle.reversed() + "after").joinToString("\n")
        assertEquals(LineDiffStats(0, 0), TurnFileChangeAggregator.computeLineDiffStats(oldText, newText))
        val diff = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff("f", oldText, newText))
        val file = TurnFileChangeAggregator.parseUnifiedDiff(diff).single()
        assertEquals(600, file.addedLines)
        assertEquals(600, file.removedLines)
        assertTrue(diff.contains("@@ -1,602 +1,602 @@\n before\n-line-1"))
        assertTrue(diff.endsWith("\n+line-1\n after"))
    }

    @Test
    fun `文本缺失时仅为确认新建或删除提供另一方向的零行数`() {
        val newText = "a\r\nb\r"
        assertEquals(LineDiffStats(2, 0), TurnFileChangeAggregator.computeLineDiffStats(null, newText, FileChangeKind.CREATE))
        assertEquals(LineDiffStats(0, 2), TurnFileChangeAggregator.computeLineDiffStats(newText, null, FileChangeKind.DELETE))
        for (kind in listOf(FileChangeKind.MODIFY, FileChangeKind.UNKNOWN)) {
            assertEquals(LineDiffStats(2, null), TurnFileChangeAggregator.computeLineDiffStats(null, newText, kind))
            assertEquals(LineDiffStats(null, 2), TurnFileChangeAggregator.computeLineDiffStats(newText, null, kind))
        }
        assertEquals(LineDiffStats(null, null), TurnFileChangeAggregator.computeLineDiffStats(null, null))
        assertEquals(LineDiffStats(0, 0), TurnFileChangeAggregator.computeLineDiffStats("a\r\nb", "a\nb\n"))
        assertEquals(LineDiffStats(1, 0), TurnFileChangeAggregator.computeLineDiffStats("", "\n"))
        assertEquals(LineDiffStats(0, 0), TurnFileChangeAggregator.computeLineDiffStats(null, "", FileChangeKind.CREATE))
    }

    @Test
    fun `单侧文本补丁只展示已知方向且按类型分别选择路径头`() {
        val created = "--- /dev/null\n+++ b/file.kt\n@@ -0,0 +1,2 @@\n+a\n+b"
        val deleted = "--- a/old.kt\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-a\n-b"
        assertEquals(created, TurnFileChangeAggregator.buildUnifiedDiff(" ./file.kt ", null, "a\r\nb", FileChangeKind.CREATE))
        assertEquals(deleted, TurnFileChangeAggregator.buildUnifiedDiff("file.kt", "a\rb", null, FileChangeKind.DELETE, "./old.kt"))
        assertEquals(
            created.replace("--- /dev/null", "--- a/file.kt"),
            TurnFileChangeAggregator.buildUnifiedDiff("file.kt", null, "a\nb", FileChangeKind.MODIFY),
        )
        assertEquals(
            deleted.replace("+++ /dev/null", "+++ b/file.kt"),
            TurnFileChangeAggregator.buildUnifiedDiff("file.kt", "a\nb", null, oldPath = "old.kt"),
        )
        assertNull(TurnFileChangeAggregator.buildUnifiedDiff("file.kt", null, null))
        assertNull(TurnFileChangeAggregator.buildUnifiedDiff("./.", "old", "new"))
        assertNull(TurnFileChangeAggregator.buildUnifiedDiff("file.kt", "a\rb", "a\nb"))
    }

    @Test
    fun `含特殊字符和真实前缀目录的重命名可原样回解析`() {
        val newPath = "b/dir/my\t\"file\".kt"
        val diff = checkNotNull(TurnFileChangeAggregator.buildUnifiedDiff(
            newPath, "first", "first", FileChangeKind.RENAME, "./a/old name.kt",
        ))
        val entry = TurnFileChangeAggregator.parseUnifiedDiff(diff).single()
        assertEquals("a/old name.kt", entry.oldPath)
        assertEquals(newPath, entry.path)
        assertEquals(FileChangeKind.RENAME, entry.kind)
        assertNull(entry.addedLines)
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
        val summary = checkNotNull(TurnFileChangeAggregator.aggregateSteps(
            steps = listOf(
                nativeStep(
                    id = "step-failed",
                    status = NativeExecutionStatus.FAILED,
                    output = "failed normally",
                    fileChanges = listOf(FileChangeEntry("failed.kt", kind = FileChangeKind.MODIFY)),
                ),
                nativeStep(
                    id = "step-cancelled",
                    status = NativeExecutionStatus.RUNNING,
                    output = " CANCELLED ",
                    fileChanges = listOf(FileChangeEntry("cancelled.kt", kind = FileChangeKind.MODIFY)),
                ),
                nativeStep(
                    id = "step-rejected",
                    status = NativeExecutionStatus.UNKNOWN,
                    output = "rejected",
                    fileChanges = listOf(FileChangeEntry("rejected.kt", kind = FileChangeKind.MODIFY)),
                ),
                nativeStep(
                    id = "step-user-rejected",
                    status = NativeExecutionStatus.RUNNING,
                    output = "user rejected",
                    fileChanges = listOf(FileChangeEntry("user-rejected.kt", kind = FileChangeKind.MODIFY)),
                ),
                nativeStep(
                    id = "step-excluded",
                    status = NativeExecutionStatus.COMPLETED,
                    output = "completed",
                    fileChanges = listOf(FileChangeEntry("excluded.kt", kind = FileChangeKind.MODIFY)),
                ),
                normal,
                completedWithToken,
            ),
            excludedStepIds = setOf("step-excluded"),
        ))

        assertEquals(listOf("normal.kt", "token.kt"), summary.files.map { it.path })
        assertEquals(listOf("step-normal", "original-source"), summary.files.map { it.sourceStepId })
        assertFalse(summary.authoritativeTurnDiff)
        assertEquals(2, summary.totalAddedLines)
        assertEquals(1, summary.totalRemovedLines)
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
