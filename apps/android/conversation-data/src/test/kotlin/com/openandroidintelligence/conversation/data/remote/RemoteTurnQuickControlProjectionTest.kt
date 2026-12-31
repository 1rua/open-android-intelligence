package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import org.junit.Assert.*
import org.junit.Test

class RemoteTurnQuickControlProjectionTest {
    @Test fun `Codex 权威轮次补丁派发事件且空更新清除旧变动`() {
        val projection = RemoteTimelineProjection("local", nativeSessionId = "native", clock = { 50L }, backend = "codex")
        val diff = "diff --git a/a.txt b/a.txt\n--- a/a.txt\n+++ b/a.txt\n@@ -1 +1,2 @@\n-old\n+new\n+extra"
        projection.accept(codex("turn/started", "turn" to obj("id" to "turn")))
        val first = projection.accept(codex("turn/diff/updated", "diff" to diff))
            .filterIsInstance<VerifiedConversationEvent.TurnFileChangesUpdated>().single()
        assertEquals("local", first.conversationId.value)
        assertEquals("turn", first.generationId)
        assertEquals(50L, first.occurredAt)
        assertTrue(first.summary.authoritativeTurnDiff)
        assertEquals("a.txt", first.summary.files.single().path)
        assertEquals(2, first.summary.totalAddedLines)
        assertEquals(1, first.summary.totalRemovedLines)
        assertEquals(first.summary, projection.authoritativeTurnFileChanges().getValue("turn"))

        val empty = projection.accept(codex("turn/diff/updated", "turnId" to "turn", "diff" to " \n"))
            .filterIsInstance<VerifiedConversationEvent.TurnFileChangesUpdated>().single()
        assertNotEquals(first.eventId, empty.eventId)
        assertEquals(TurnFileChangeSummary(emptyList(), null, null, true), empty.summary)
        assertTrue(projection.accept(codex("turn/diff/updated", "turnId" to "turn", "diff" to diff), history = true).isEmpty())
        assertEquals(empty.summary, projection.authoritativeTurnFileChanges().getValue("turn"))
        projection.accept(codex("turn/started", "turn" to obj("id" to "archived")), history = true)
        assertTrue(projection.accept(codex("turn/diff/updated", "diff" to diff), history = true).isEmpty())
        assertEquals(first.summary, projection.authoritativeTurnFileChanges().getValue("archived"))
    }

    @Test fun `Codex 文件步骤与补丁预览沿用同一调用并按完成帧更新`() {
        val projection = projection("codex")
        val add = obj("path" to "new.txt", "kind" to "add", "diff" to "@@ -0,0 +1 @@\n+new")
        val edit = obj("path" to "edit.txt", "kind" to "update", "diff" to "@@ -1 +1 @@\n-old\n+new")
        val remove = obj("path" to "deleted.txt", "kind" to "delete")
        val move = obj("path" to "old/path.txt", "kind" to obj("type" to "update", "move_path" to "new/path.txt"))
        val started = projection.accept(codex("item/started", "turnId" to "turn", "item" to obj(
            "id" to "files", "type" to "fileChange", "status" to "inProgress", "changes" to listOf(add, edit),
        ))).steps().single()
        assertEquals(listOf(FileChangeKind.CREATE, FileChangeKind.MODIFY), started.fileChanges.map { it.kind })
        assertEquals(listOf(1, 1), started.fileChanges.map { it.addedLines })
        val preview = projection.accept(codex("item/fileChange/patchUpdated", "turnId" to "turn", "itemId" to "files",
            "changes" to listOf(remove, move))).steps().single()
        assertEquals(started.stepId, preview.stepId)
        assertEquals(listOf(FileChangeKind.DELETE, FileChangeKind.RENAME), preview.fileChanges.map { it.kind })
        assertEquals("new/path.txt", preview.fileChanges.last().path)
        assertEquals("old/path.txt", preview.fileChanges.last().oldPath)
        val completed = projection.accept(codex("turn/completed", "turn" to obj("id" to "turn", "status" to "completed",
            "items" to listOf(obj("id" to "files", "type" to "fileChange", "status" to "completed", "changes" to emptyList<Any>())),
        ))).steps().single()
        assertEquals(started.stepId, completed.stepId)
        assertTrue(completed.fileChanges.isEmpty())

        val patch = projection.accept(codex("item/started", "turnId" to "other", "item" to obj(
            "id" to "patch", "type" to "functionCall", "name" to "apply_patch",
            "arguments" to "*** Begin Patch\n*** Add File: made.txt\n+line\n*** End Patch",
        ))).steps().single()
        assertEquals("made.txt", patch.fileChanges.single().path)
        assertEquals(1, patch.fileChanges.single().addedLines)
    }

    @Test fun `Codex 临时轮次捕获的补丁跟随确认后的原生轮次`() {
        val projection = RemoteTimelineProjection("local", nativeSessionId = "native", clock = { 50L }, backend = "codex")
        projection.beginTurn("request:local")
        val update = projection.accept(codex("turn/diff/updated", "diff" to ""))
            .filterIsInstance<VerifiedConversationEvent.TurnFileChangesUpdated>().single()
        assertEquals(50L, update.occurredAt)
        assertEquals("request:local", update.generationId)
        projection.acceptPromptGeneration("request:local", "native-turn")
        assertEquals(setOf("native-turn"), projection.authoritativeTurnFileChanges().keys)
    }

    @Test fun `Codex 任务预设和只读团队实时合并且保留工具卡`() {
        val projection = projection("codex")
        projection.accept(codex("turn/plan/updated", "plan" to listOf(
            obj("step" to "待处理", "status" to "pending"),
            obj("step" to "处理中", "status" to "inProgress"),
            obj("step" to "已完成", "status" to "completed"),
        )))
        projection.accept(codex("thread/settings/updated", "approvalPolicy" to "never",
            "sandboxPolicy" to obj("type" to "danger-full-access")))
        val events = projection.accept(codex("item/started", "turnId" to "turn", "item" to obj(
            "id" to "tool", "type" to "collabAgentToolCall", "tool" to "spawnAgent", "status" to "inProgress",
            "receiverThreadIds" to listOf("child"), "agentsStates" to obj("child" to obj("status" to "running")),
        )))
        assertEquals("tool", events.steps().single().stepId)
        val snapshot = projection.projectedQuickControl.value
        assertEquals(listOf("待处理", "处理中", "已完成"), snapshot.tasks.map { it.content })
        assertEquals(listOf(SessionTaskStatus.PENDING, SessionTaskStatus.IN_PROGRESS, SessionTaskStatus.COMPLETED),
            snapshot.tasks.map { it.status })
        assertEquals("danger-full-access", snapshot.permission?.currentPreset)
        assertEquals(true, snapshot.agentTeam?.readOnlyOnly)
        assertEquals(false, snapshot.agentTeam?.canToggle)
        assertEquals(true, snapshot.agentTeam?.members?.single()?.running)

        projection.accept(codex("item/completed", "item" to obj("id" to "activity", "type" to "subAgentActivity",
            "agentThreadId" to "child", "agentPath" to "reviewer", "status" to "failed")))
        val member = requireNotNull(projection.projectedQuickControl.value.agentTeam).members.single()
        assertEquals("child", member.id)
        assertEquals("reviewer", member.name)
        assertEquals(AgentTeamMemberPhase.FAILED, member.phase)
        assertFalse(member.running)
        projection.accept(codex("thread/settings/updated", "permissionPreset" to "workspace-write"))
        assertEquals("workspace-write", projection.projectedQuickControl.value.permission?.currentPreset)
    }

    @Test fun `Codex设置投影忽略不完整权限证据并保留只读和混合策略`() {
        val projection = projection("codex")
        projection.accept(codex("thread/settings/updated", "approvalPolicy" to "never"))
        assertNull(projection.projectedQuickControl.value.permission)
        projection.accept(codex("thread/settings/updated", "threadSettings" to obj(
            "approvalPolicy" to "never", "sandboxPolicy" to obj("type" to "readOnly"),
        )))
        assertEquals("read-only", projection.projectedQuickControl.value.permission?.currentPreset)
        projection.accept(codex("thread/settings/updated", "threadSettings" to obj(
            "approvalPolicy" to "on-request", "sandboxPolicy" to obj("type" to "dangerFullAccess"),
        )))
        assertEquals("custom", projection.projectedQuickControl.value.permission?.currentPreset)
    }

    @Test fun `ACP 输出与文件内容独立更新且稀疏 finish 保留已确认补丁`() {
        val projection = projection("hermes")
        val start = projection.accept(acp("tool_call", "toolCallId" to "edit", "title" to "Edit", "status" to "in_progress",
            "rawOutput" to "工具输出", "content" to listOf(obj("type" to "diff", "path" to "./a.txt", "newText" to "first\n")),
        )).steps().single()
        assertEquals("工具输出", start.output)
        assertEquals(FileChangeKind.CREATE, start.fileChanges.single().kind)
        assertEquals(1, start.fileChanges.single().addedLines)
        val updated = projection.accept(acp("tool_call_update", "toolCallId" to "edit", "status" to "completed",
            "rawOutput" to "更新输出", "toolCall" to obj("content" to listOf(
                obj("type" to "diff", "path" to "a.txt", "oldText" to "first\n", "newText" to "second\n"),
            )),
        )).steps().single()
        assertEquals("更新输出", updated.output)
        val change = updated.fileChanges.single()
        assertEquals(FileChangeKind.MODIFY, change.kind)
        assertEquals("a.txt", change.path)
        assertEquals(1, change.addedLines)
        assertEquals(1, change.removedLines)
        val thin = projection.accept(acp("tool_call_update", "toolCallId" to "edit", "status" to "completed",
            "kind" to "edit", "locations" to listOf(obj("path" to "a.txt")),
        )).steps().single()
        assertEquals(updated.fileChanges, thin.fileChanges)

        val delete = projection.accept(acp("tool_call", "toolCallId" to "delete", "title" to "Delete", "kind" to "delete",
            "locations" to listOf(obj("path" to "lost.txt")),
        )).steps().single { it.stepId == "delete" }.fileChanges.single()
        assertEquals("lost.txt", delete.path)
        assertEquals(FileChangeKind.DELETE, delete.kind)
        assertNull(delete.addedLines)
        assertNull(delete.removedLines)
    }

    @Test fun `ACP 无调用定义的先到更新按调用 ID 缓冲补丁`() {
        val projection = projection("hermes")
        assertTrue(projection.accept(acp("tool_call_update", "toolCallId" to "late-start", "status" to "completed",
            "rawOutput" to "文件已写入", "content" to listOf(obj("type" to "diff", "path" to "out.txt", "newText" to "one\ntwo")),
        )).isEmpty())
        val step = projection.accept(acp("tool_call", "toolCallId" to "late-start", "title" to "Write", "kind" to "edit",
            "locations" to listOf(obj("path" to "out.txt")),
        )).steps().single()
        assertEquals("文件已写入", step.output)
        assertEquals(2, step.fileChanges.single().addedLines)
    }

    @Test fun `ACP plan 和 Cursor 待办更新任务且只作用于本会话`() {
        val projection = projection("cursor")
        projection.accept(acp("plan", "entries" to listOf(obj("content" to "检查", "status" to "in_progress", "priority" to "high"))))
        val item = projection.projectedQuickControl.value.tasks.single()
        assertEquals("检查", item.content)
        assertEquals(SessionTaskStatus.IN_PROGRESS, item.status)
        assertEquals("high", item.priority)
        projection.accept(obj("method" to "cursor/update_todos", "params" to obj("sessionId" to "another", "todos" to emptyList<Any>())))
        assertEquals(item, projection.projectedQuickControl.value.tasks.single())
        projection.accept(obj("method" to "cursor/update_todos", "params" to obj("sessionId" to "native", "todos" to listOf(
            obj("id" to "cursor-task", "title" to "完成", "status" to "done"),
        ))))
        assertEquals("cursor-task", projection.projectedQuickControl.value.tasks.single().id)
        assertEquals(SessionTaskStatus.COMPLETED, projection.projectedQuickControl.value.tasks.single().status)
    }

    @Test fun `连续到达的权限快照在界面读取前合并当前值和已撤回的目录`() {
        val projection = projection("harness")
        fun snapshot(cursor: Int, permission: Any) = obj("type" to "snapshot", "cursor" to cursor,
            "projections" to obj("values" to obj("permissions" to permission)))
        projection.accept(snapshot(1, obj("options" to listOf(obj("value" to "edit")))))
        projection.accept(snapshot(2, obj("options" to emptyList<Any>())))
        projection.accept(snapshot(3, obj("currentValue" to "read-only")))
        val permission = requireNotNull(projection.projectedQuickControl.value.permission)
        assertEquals("read-only", permission.currentPreset)
        assertTrue(permission.optionsReported)
        assertTrue(permission.options.isEmpty())
        projection.accept(snapshot(4, obj("options" to listOf(obj("value" to "read-only")))))
        assertEquals("read-only", projection.projectedQuickControl.value.permission?.currentPreset)
    }

    @Test fun `DSH 工具待办在权威投影到达前兜底且快照覆盖旧任务`() {
        val projection = projection("harness")
        fun todos(text: String) = listOf(obj("content" to text, "status" to "pending"))
        fun tool(seq: Int, text: String) = obj("type" to "event", "event" to obj("seq" to seq, "type" to "tool/call",
            "data" to obj("callId" to "todos-$seq", "name" to "todo_write", "arguments" to obj("todos" to todos(text)))))

        projection.accept(tool(1, "工具待办"))
        assertEquals("工具待办", projection.projectedQuickControl.value.tasks.single().content)
        projection.accept(obj("type" to "snapshot", "cursor" to 1, "projections" to obj("values" to obj(
            "todos" to todos("投影待办"), "permissions" to obj("currentValue" to "workspace-write"),
            "agentTeam" to obj("id" to "team", "enabled" to true),
        ))))
        projection.accept(tool(2, "迟到的工具待办"))
        val snapshot = projection.projectedQuickControl.value
        assertEquals("投影待办", snapshot.tasks.single().content)
        assertEquals("workspace-write", snapshot.permission?.currentPreset)
        assertEquals("team", snapshot.agentTeam?.teamId)
    }

    private fun projection(backend: String) = RemoteTimelineProjection(RemoteLocalIds.encode("native"), backend = backend)

    private fun codex(method: String, vararg fields: Pair<String, Any?>) =
        obj("method" to method, "params" to obj("threadId" to "native", *fields))

    private fun acp(kind: String, vararg fields: Pair<String, Any?>) = obj("method" to "session/update",
        "params" to obj("sessionId" to "native", "update" to obj("sessionUpdate" to kind, *fields)))

    private fun List<VerifiedConversationEvent>.steps(): List<NativeExecutionStep> = flatMap {
        when (it) {
            is VerifiedConversationEvent.ExecutionStepsUpdated -> it.steps
            is VerifiedConversationEvent.TimelineUpsert -> it.message.executionSteps
            else -> emptyList()
        }
    }
}
