package com.openandroidintelligence.conversation.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCallPairingTest {

    @Test
    fun `normalizeCallId裁剪空白并拒绝空串`() {
        assertNull(ToolCallPairing.normalizeCallId(null))
        assertNull(ToolCallPairing.normalizeCallId(""))
        assertNull(ToolCallPairing.normalizeCallId("   \t\n "))
        assertEquals("call_123", ToolCallPairing.normalizeCallId("  call_123  "))
    }

    @Test
    fun `isPlaceholderToolName识别空名和tool占位符且不误杀真实工具名`() {
        assertTrue(ToolCallPairing.isPlaceholderToolName(null))
        assertTrue(ToolCallPairing.isPlaceholderToolName(""))
        assertTrue(ToolCallPairing.isPlaceholderToolName("   "))
        assertTrue(ToolCallPairing.isPlaceholderToolName("tool"))
        assertTrue(ToolCallPairing.isPlaceholderToolName("TOOL"))
        assertFalse(ToolCallPairing.isPlaceholderToolName("bash"))
        assertFalse(ToolCallPairing.isPlaceholderToolName("read_file"))
        assertFalse(ToolCallPairing.isPlaceholderToolName("commandExecution"))
    }

    @Test
    fun `isProvisionalGenerationId仅匹配临时生成标识`() {
        assertTrue(ToolCallPairing.isProvisionalGenerationId("request:req-1"))
        assertTrue(ToolCallPairing.isProvisionalGenerationId("remote-execution:sess-1"))
        assertTrue(ToolCallPairing.isProvisionalGenerationId("history-turn:sess-1"))
        assertFalse(ToolCallPairing.isProvisionalGenerationId("turn-1"))
        assertFalse(ToolCallPairing.isProvisionalGenerationId("g-one"))
        assertFalse(ToolCallPairing.isProvisionalGenerationId(null))
    }

    @Test
    fun `mergeWith与applyNewerSnapshot遵循非破坏性合并且允许UNKNOWN升级为终态`() {
        val initial = NativeExecutionStep(
            stepId = "call_1",
            eventId = "ev_1",
            toolName = "bash",
            arguments = """{"cmd":"ls -la"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
            sourceMessageId = "msg-1",
            occurredAt = 1_000L,
            orderSequence = 5L,
        )

        // 1. 携带占位名、空参数与结果的快照：不得破坏已有有效工具名、参数、宿主与顺序
        val resultSnapshot = NativeExecutionStep(
            stepId = "call_1",
            eventId = "ev_2",
            toolName = "tool",
            arguments = "",
            output = "total 8",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
            sourceMessageId = null,
            occurredAt = 2_000L,
            orderSequence = 9L,
        )
        val merged = initial.applyNewerSnapshot(resultSnapshot)
        assertEquals("bash", merged.toolName)
        assertEquals("""{"cmd":"ls -la"}""", merged.arguments)
        assertEquals("total 8", merged.output)
        assertEquals(NativeExecutionStatus.COMPLETED, merged.status)
        assertEquals("msg-1", merged.sourceMessageId)
        assertEquals(1_000L, merged.occurredAt)
        assertEquals(5L, merged.orderSequence)

        verifyNoDowngrade(merged)

        verifyLateFailure(initial)
    }

    private fun verifyNoDowngrade(merged: NativeExecutionStep) {
        // 2. 已完成步骤不能被后续无输出 RUNNING/UNKNOWN 快照降级或抹除输出
        val downgrade = NativeExecutionStep(
            stepId = "call_1",
            eventId = "ev_3",
            toolName = "tool",
            arguments = "",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 3L,
        )
        val preserved = merged.mergeWith(downgrade)
        assertEquals(NativeExecutionStatus.COMPLETED, preserved.status)
        assertEquals("total 8", preserved.output)
        assertEquals("bash", preserved.toolName)
    }

    private fun verifyLateFailure(initial: NativeExecutionStep) {
        // 3. UNKNOWN（未返回结果）在迟到结果到达时可升级为 COMPLETED / FAILED
        val unknownStep = initial.copy(status = NativeExecutionStatus.UNKNOWN, revision = 2L)
        val lateFailure = NativeExecutionStep(
            stepId = "call_1",
            eventId = "ev_4",
            toolName = "tool",
            arguments = "",
            output = "permission denied",
            status = NativeExecutionStatus.FAILED,
            revision = 3L,
        )
        val upgraded = unknownStep.applyNewerSnapshot(lateFailure)
        assertEquals(NativeExecutionStatus.FAILED, upgraded.status)
        assertEquals("permission denied", upgraded.output)
        assertEquals("bash", upgraded.toolName)
    }

    @Test
    fun `applyNewerSnapshot支持重连低修订号和等修订号终态升级并跨修订号补全缺失元数据`() {
        val runningHighRev = NativeExecutionStep(
            stepId = "  call_reconnect_1  ",
            eventId = "ev-run",
            toolName = "read_file",
            arguments = """{"path":"Main.kt"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 10L,
            sourceMessageId = "history-tool:call_reconnect_1",
            occurredAt = 1_000L,
            orderSequence = 3L,
        )

        // 1. 重连重建投影导致修订号重置为 1：非终态收到低修订号终态必须升级且保留原工具名、参数与顺序
        val lowRevDone = NativeExecutionStep(
            stepId = "call_reconnect_1",
            eventId = "ev-done-low",
            toolName = "tool",
            arguments = "",
            output = "file content",
            status = NativeExecutionStatus.COMPLETED,
            revision = 1L,
            sourceMessageId = "msg-real-1",
            occurredAt = 2_000L,
            orderSequence = 9L,
        )
        val reconnected = runningHighRev.applyNewerSnapshot(lowRevDone)
        assertEquals("call_reconnect_1", reconnected.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, reconnected.status)
        assertEquals("read_file", reconnected.toolName)
        assertEquals("""{"path":"Main.kt"}""", reconnected.arguments)
        assertEquals("file content", reconnected.output)
        assertEquals("msg-real-1", reconnected.sourceMessageId)
        assertEquals(10L, reconnected.revision)
        assertEquals(1_000L, reconnected.occurredAt)
        assertEquals(3L, reconnected.orderSequence)

        verifyEqualRevision(runningHighRev)

        verifyMetadataEnrichment()
    }

    private fun verifyMetadataEnrichment() {
        // 3. 已终态收到低/高修订号非终态：不倒退状态且不破坏输出，但可非破坏补全原占位工具名与空参数
        val placeholderDone = NativeExecutionStep(
            stepId = "call_meta",
            eventId = "ev-done",
            toolName = "tool",
            arguments = "",
            output = "ok",
            status = NativeExecutionStatus.COMPLETED,
            revision = 5L,
        )
        val olderRichCall = NativeExecutionStep(
            stepId = "call_meta",
            eventId = "ev-call",
            toolName = "grep",
            arguments = """{"q":"foo"}""",
            output = null,
            status = NativeExecutionStatus.RUNNING,
            revision = 2L,
            sourceMessageId = "msg-2",
        )
        val enriched = placeholderDone.applyNewerSnapshot(olderRichCall)
        assertEquals(NativeExecutionStatus.COMPLETED, enriched.status)
        assertEquals("grep", enriched.toolName)
        assertEquals("""{"q":"foo"}""", enriched.arguments)
        assertEquals("ok", enriched.output)
        assertEquals("msg-2", enriched.sourceMessageId)
    }

    private fun verifyEqualRevision(runningHighRev: NativeExecutionStep) {
        // 2. 等修订号 RUNNING -> COMPLETED 同样升级
        val equalRevDone = runningHighRev.copy(
            stepId = "call_reconnect_1",
            toolName = "tool",
            arguments = "",
            output = "equal-rev-ok",
            status = NativeExecutionStatus.COMPLETED,
            revision = 10L,
        )
        val equalUpgraded = runningHighRev.applyNewerSnapshot(equalRevDone)
        assertEquals(NativeExecutionStatus.COMPLETED, equalUpgraded.status)
        assertEquals("equal-rev-ok", equalUpgraded.output)
        assertEquals("read_file", equalUpgraded.toolName)
    }

    @Test
    fun `mergeSteps在已终态收到非终态增量输出时优先保留终态完整输出且仅在终态缺输出时回填增量`() {
        val completedWithFullOutput = NativeExecutionStep(
            stepId = "cmd-1",
            eventId = "ev-complete",
            toolName = "commandExecution",
            arguments = "printf 'line1\\nline2'",
            output = "第一行\n第二行",
            status = NativeExecutionStatus.COMPLETED,
            revision = 2L,
        )
        val runningPartialDelta = NativeExecutionStep(
            stepId = "cmd-1",
            eventId = "ev-delta",
            toolName = "commandExecution",
            arguments = "printf 'line1\\nline2'",
            output = "第一行",
            status = NativeExecutionStatus.RUNNING,
            revision = 3L,
        )
        val keptFull = ToolCallPairing.mergeSteps(completedWithFullOutput, runningPartialDelta)
        assertEquals(NativeExecutionStatus.COMPLETED, keptFull.status)
        assertEquals("终态完整输出绝不能被非终态增量覆盖", "第一行\n第二行", keptFull.output)

        val completedWithoutOutput = completedWithFullOutput.copy(output = null)
        val backfilled = ToolCallPairing.mergeSteps(completedWithoutOutput, runningPartialDelta)
        assertEquals(NativeExecutionStatus.COMPLETED, backfilled.status)
        assertEquals("终态缺少输出时应回填非终态累计增量", "第一行", backfilled.output)
    }

    @Test
    fun `NativeExecutionStep默认fileChanges为空以保持向后兼容`() {
        val step = NativeExecutionStep(
            stepId = "call-default",
            eventId = "ev-default",
            toolName = "read_file",
            arguments = """{"path":"Main.kt"}""",
        )

        assertTrue(step.fileChanges.isEmpty())
    }

    @Test
    fun `mergeWith保留空快照前已有文件变动并接纳新的非空快照`() {
        val existingChange = fileChange(path = "src/Existing.kt")
        val incomingChange = fileChange(path = "src/Incoming.kt", kind = FileChangeKind.CREATE)
        val existing = stepWithFileChanges(
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
            fileChanges = listOf(existingChange),
        )

        val preserved = existing.mergeWith(
            existing.copy(eventId = "ev-empty", fileChanges = emptyList()),
        )
        assertEquals(listOf(existingChange), preserved.fileChanges)

        val accepted = existing.mergeWith(
            existing.copy(
                eventId = "ev-completed",
                output = "done",
                status = NativeExecutionStatus.COMPLETED,
                revision = 2L,
                fileChanges = listOf(incomingChange),
            ),
        )
        assertEquals(listOf(incomingChange), accepted.fileChanges)
        assertEquals(NativeExecutionStatus.COMPLETED, accepted.status)
        assertEquals("done", accepted.output)
        assertEquals(2L, accepted.revision)
    }

    @Test
    fun `applyNewerSnapshot保留空快照前已有文件变动并接纳新的非空快照`() {
        val existingChange = fileChange(path = "src/Existing.kt")
        val incomingChange = fileChange(path = "src/Incoming.kt", kind = FileChangeKind.CREATE)
        val existing = stepWithFileChanges(
            status = NativeExecutionStatus.RUNNING,
            revision = 1L,
            fileChanges = listOf(existingChange),
        )

        val preserved = existing.applyNewerSnapshot(
            existing.copy(eventId = "ev-empty", fileChanges = emptyList()),
        )
        assertEquals(listOf(existingChange), preserved.fileChanges)

        val accepted = existing.applyNewerSnapshot(
            existing.copy(
                eventId = "ev-completed",
                output = "done",
                status = NativeExecutionStatus.COMPLETED,
                revision = 2L,
                fileChanges = listOf(incomingChange),
            ),
        )
        assertEquals(listOf(incomingChange), accepted.fileChanges)
        assertEquals(NativeExecutionStatus.COMPLETED, accepted.status)
        assertEquals("done", accepted.output)
        assertEquals(2L, accepted.revision)
    }

    @Test
    fun `两个合并入口在已终态收到非终态非空快照时保留终态文件变动且不改变既有字段语义`() {
        val terminalChange = fileChange(path = "src/Final.kt", sourceStepId = "step-final")
        val partialChange = fileChange(path = "src/Partial.kt", sourceStepId = "step-partial")
        val terminal = stepWithFileChanges(
            toolName = "grep",
            arguments = """{"q":"final"}""",
            output = "final output",
            status = NativeExecutionStatus.COMPLETED,
            revision = 5L,
            fileChanges = listOf(terminalChange),
        )
        val nonTerminal = terminal.copy(
            eventId = "ev-running",
            toolName = "tool",
            arguments = "",
            output = "partial output",
            status = NativeExecutionStatus.RUNNING,
            revision = 9L,
            fileChanges = listOf(partialChange),
        )

        val mergedBySteps = terminal.mergeWith(nonTerminal)
        assertEquals(listOf(terminalChange), mergedBySteps.fileChanges)
        assertEquals(NativeExecutionStatus.COMPLETED, mergedBySteps.status)
        assertEquals("final output", mergedBySteps.output)
        assertEquals("grep", mergedBySteps.toolName)
        assertEquals("""{"q":"final"}""", mergedBySteps.arguments)
        assertEquals(9L, mergedBySteps.revision)

        val mergedBySnapshot = terminal.applyNewerSnapshot(nonTerminal)
        assertEquals(listOf(terminalChange), mergedBySnapshot.fileChanges)
        assertEquals(NativeExecutionStatus.COMPLETED, mergedBySnapshot.status)
        assertEquals("final output", mergedBySnapshot.output)
        assertEquals("grep", mergedBySnapshot.toolName)
        assertEquals("""{"q":"final"}""", mergedBySnapshot.arguments)
        assertEquals(9L, mergedBySnapshot.revision)
    }

    private fun stepWithFileChanges(
        toolName: String = "bash",
        arguments: String = """{"cmd":"ls"}""",
        output: String? = null,
        status: NativeExecutionStatus,
        revision: Long,
        fileChanges: List<FileChangeEntry>,
    ): NativeExecutionStep = NativeExecutionStep(
        stepId = "call-files",
        eventId = "ev-files-$revision",
        toolName = toolName,
        arguments = arguments,
        output = output,
        status = status,
        revision = revision,
        fileChanges = fileChanges,
    )

    private fun fileChange(
        path: String,
        kind: FileChangeKind = FileChangeKind.MODIFY,
        sourceStepId: String? = null,
    ): FileChangeEntry = FileChangeEntry(
        path = path,
        kind = kind,
        sourceStepId = sourceStepId,
    )
}
