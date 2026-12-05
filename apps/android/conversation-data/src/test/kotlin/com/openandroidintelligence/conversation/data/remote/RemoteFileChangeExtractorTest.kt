package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteFileChangeExtractorTest {
    private val stepId = "step-1"

    @Test
    fun `Codex changes 解析增删改移动和裁剪补丁行数`() {
        val entries = RemoteFileChangeExtractor.codexChanges(
            listOf(
                obj(
                    "path" to "new.txt",
                    "kind" to "add",
                    "diff" to "@@ -0,0 +1 @@\n+new",
                ),
                obj(
                    "path" to "edit.txt",
                    "kind" to obj("type" to "update"),
                    "diff" to "@@ -1 +1 @@\n-old\n+new",
                ),
                obj("path" to "lost.txt", "kind" to "delete"),
                obj(
                    "path" to "old/name.txt",
                    "kind" to obj("type" to "update", "move_path" to "new/name.txt"),
                    "diff" to "@@ -1 +1 @@\n-before\n+after",
                ),
            ),
            stepId,
        )

        assertEquals(
            listOf(
                FileChangeKind.CREATE,
                FileChangeKind.MODIFY,
                FileChangeKind.DELETE,
                FileChangeKind.RENAME,
            ),
            entries.map { it.kind },
        )
        assertEquals(listOf("new.txt", "edit.txt", "lost.txt", "new/name.txt"), entries.map { it.path })
        assertEquals(1, entries[0].addedLines)
        assertEquals(0, entries[0].removedLines)
        assertEquals(1, entries[1].addedLines)
        assertEquals(1, entries[1].removedLines)
        assertNull(entries[2].addedLines)
        assertNull(entries[2].removedLines)
        assertEquals("old/name.txt", entries[3].oldPath)
        assertEquals(1, entries[3].addedLines)
        assertEquals(1, entries[3].removedLines)
        assertTrue(entries.all { it.sourceStepId == stepId })
    }

    @Test
    fun `Codex 历史 codex fileChange 从 JSON 字符串 arguments 提取路径与 kind`() {
        val arguments = JsonValue.JString(
            """{"changes":[{"path":"dir with space/quote\"name.txt","kind":"update"},{"path":"plain.txt","kind":"delete"}]}""",
        )
        val block = obj(
            "callId" to "codex-file-change",
            "name" to "codex.fileChange",
            "arguments" to arguments,
        )

        val entries = RemoteFileChangeExtractor.toolChanges(block, "codex.fileChange", null, stepId)

        assertEquals(listOf("dir with space/quote\"name.txt", "plain.txt"), entries.map { it.path })
        assertEquals(listOf(FileChangeKind.MODIFY, FileChangeKind.DELETE), entries.map { it.kind })
        assertTrue(entries.all { it.addedLines == null && it.removedLines == null })
        assertEquals(listOf(stepId, stepId), entries.map { it.sourceStepId })
    }

    @Test
    fun `ACP content 与 toolCall content 的重复 diff 在规范化路径后只保留一份`() {
        val first = obj(
            "type" to "diff",
            "path" to "./src/a.txt",
            "oldText" to "first\n",
            "newText" to "second\n",
        )
        val duplicate = obj(
            "type" to "diff",
            "path" to "src/a.txt",
            "oldText" to "first\n",
            "newText" to "second\n",
        )
        val block = obj(
            "rawOutput" to "tool output must not replace diff evidence",
            "content" to listOf(first),
            "toolCall" to obj("content" to listOf(duplicate)),
        )

        val entries = RemoteFileChangeExtractor.toolChanges(block, "Edit", null, stepId)

        val change = entries.single()
        assertEquals("src/a.txt", change.path)
        assertEquals(FileChangeKind.MODIFY, change.kind)
        assertEquals(1, change.addedLines)
        assertEquals(1, change.removedLines)
        assertNotNull(change.unifiedDiff)
    }

    @Test
    fun `ACP kind 与 locations 仅有路径时不伪造行数`() {
        val block = obj(
            "kind" to "delete",
            "locations" to listOf(obj("path" to "./lost.txt")),
        )

        val change = RemoteFileChangeExtractor.toolChanges(block, "Delete", null, stepId).single()

        assertEquals("lost.txt", change.path)
        assertEquals(FileChangeKind.DELETE, change.kind)
        assertNull(change.addedLines)
        assertNull(change.removedLines)
        assertNull(change.unifiedDiff)
        assertNull(change.oldText)
        assertNull(change.newText)
    }

    @Test
    fun `DSH write 缺少旧正文时新增行已知而删除行保持未知`() {
        val input = obj("file_path" to "src/written.txt", "content" to "one\ntwo")

        val change = RemoteFileChangeExtractor.toolChanges(obj(), "WRITE", input, stepId).single()

        assertEquals("src/written.txt", change.path)
        assertEquals(FileChangeKind.MODIFY, change.kind)
        assertEquals(2, change.addedLines)
        assertNull(change.removedLines)
        assertEquals("one\ntwo", change.newText)
        assertNull(change.oldText)
    }

    @Test
    fun `DSH edit 与 multi_edit 聚合替换正文和行数`() {
        val edit = RemoteFileChangeExtractor.toolChanges(
            obj(),
            "edit",
            obj("path" to "src/edit.txt", "old_string" to "before", "new_string" to "after"),
            stepId,
        ).single()
        assertEquals(FileChangeKind.MODIFY, edit.kind)
        assertEquals(1, edit.addedLines)
        assertEquals(1, edit.removedLines)

        val multiple = RemoteFileChangeExtractor.toolChanges(
            obj(),
            "multi_edit",
            obj(
                "path" to "src/multi.txt",
                "edits" to listOf(
                    obj("old_str" to "a", "new_str" to "b"),
                    obj("old_str" to "c", "new_str" to "d"),
                ),
            ),
            stepId,
        ).single()
        assertEquals("src/multi.txt", multiple.path)
        assertEquals(2, multiple.addedLines)
        assertEquals(2, multiple.removedLines)
        assertEquals(stepId, multiple.sourceStepId)
    }

    @Test
    fun `DSH apply_patch 解析 Codex 增改移动删除段落`() {
        val patch = """
            *** Begin Patch
            *** Add File: notes/new file.txt
            +first
            +second
            *** Update File: old.txt
            @@
            -before
            +after
            *** Move to: renamed.txt
            *** Delete File: gone.txt
            *** End Patch
        """.trimIndent()

        val entries = RemoteFileChangeExtractor.toolChanges(
            obj(),
            "apply_patch",
            JsonValue.JString(patch),
            stepId,
        )

        assertEquals(listOf(FileChangeKind.CREATE, FileChangeKind.RENAME, FileChangeKind.DELETE), entries.map { it.kind })
        assertEquals(listOf("notes/new file.txt", "renamed.txt", "gone.txt"), entries.map { it.path })
        assertEquals(2, entries[0].addedLines)
        assertEquals(0, entries[0].removedLines)
        assertEquals("old.txt", entries[1].oldPath)
        assertEquals(1, entries[1].addedLines)
        assertEquals(1, entries[1].removedLines)
        assertNull(entries[2].addedLines)
        assertNull(entries[2].removedLines)
    }

    @Test
    fun `custom tool call 的直接 JString 补丁正文可以解析`() {
        val patch = "*** Begin Patch\n*** Add File: made.txt\n+line\n*** End Patch"

        val change = RemoteFileChangeExtractor.toolChanges(
            obj("type" to "custom_tool_call", "input" to JsonValue.JString(patch)),
            "customToolCall",
            JsonValue.JString(patch),
            stepId,
        ).single()

        assertEquals("made.txt", change.path)
        assertEquals(FileChangeKind.CREATE, change.kind)
        assertEquals(1, change.addedLines)
        assertEquals(0, change.removedLines)
    }

    @Test
    fun `apply_patch 的 JString JSON 参数与标准 unified diff 均保留特殊路径`() {
        val patch = """
            diff --git "a/dir with space/file name.txt" "b/dir with space/file name.txt"
            --- "a/dir with space/file name.txt"
            +++ "b/dir with space/file name.txt"
            @@ -1 +1 @@
            -before
            +after
        """.trimIndent()

        val change = RemoteFileChangeExtractor.toolChanges(
            obj("type" to "functionCall", "name" to "apply_patch"),
            "apply_patch",
            JsonValue.JString(patch),
            stepId,
        ).single()

        assertEquals("dir with space/file name.txt", change.path)
        assertEquals(FileChangeKind.MODIFY, change.kind)
        assertEquals(1, change.addedLines)
        assertEquals(1, change.removedLines)
    }

    @Test
    fun `rename old new 路径生成重命名且无正文时不统计行数`() {
        val input = Json.parse("""{"old_path":"from/name.txt","new_path":"to/name.txt"}""")

        val change = RemoteFileChangeExtractor.toolChanges(obj(), "rename_file", input, stepId).single()

        assertEquals("to/name.txt", change.path)
        assertEquals("from/name.txt", change.oldPath)
        assertEquals(FileChangeKind.RENAME, change.kind)
        assertNull(change.addedLines)
        assertNull(change.removedLines)
    }

    @Test
    fun `读取工具即使携带 diff 或位置也不产生文件变动`() {
        val content = obj("type" to "diff", "path" to "src/read.txt", "oldText" to "a", "newText" to "b")
        val block = obj("kind" to "read", "content" to listOf(content), "locations" to listOf(obj("path" to "src/read.txt")))

        assertTrue(RemoteFileChangeExtractor.toolChanges(block, "Read_File", null, stepId).isEmpty())
        assertTrue(RemoteFileChangeExtractor.toolChanges(block, "cat", null, stepId).isEmpty())
    }
}
