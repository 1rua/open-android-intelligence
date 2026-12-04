package com.openandroidintelligence.conversation.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnFileChangeUnifiedDiffTest {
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
}
