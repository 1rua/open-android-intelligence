package com.openandroidintelligence.conversation.assistant

import android.os.Message
import android.os.Parcel
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AssistantStateFramesTest {
    @Test fun `大 ASCII 问卷与草稿同帧时按 Parcel 整帧限额保留完整可答问卷和关键状态`() {
        val oversized = question("oversized", "a".repeat(480 * 1024))
        // 完整保留待答问卷、草稿和实时尾条后，剩余预算不足以再放下终态问卷。
        val pending = question("pending", "b".repeat(72 * 1024))
        val received = question("received", "c".repeat(36 * 1024)).copy(state = AgentQuestionState.RECEIVED, canSubmit = false)
        val queued = question("queued", "d".repeat(8 * 1024)).copy(state = AgentQuestionState.QUEUED, nextTurn = true)
        val closed = question("closed", "e".repeat(32 * 1024)).copy(state = AgentQuestionState.CLOSED, canSubmit = false)
        val draft = "x".repeat(48 * 1024)
        val attachments = listOf(AssistantAttachmentDto(draftId = "attachment", filename = "notes.txt", mediaType = "text/plain"))
        val receipt = AssistantSendReceiptDto("request-id", "client-message-id")
        val handoff = AssistantHandoffDto(handoffId = "handoff-id", conversationId = "thread")
        val state = state().copy(draft = draft, attachments = attachments, sendReceipt = receipt, handoff = handoff,
            agentQuestions = listOf(oversized, pending, queued, received, closed))
        val liveText = "live".repeat(12 * 1024)
        val frame = requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(entry(liveText)), "live"))
        val result = decodeAndCheck(frame)
        assertEquals(draft, result.draft)
        assertEquals(attachments, result.attachments)
        assertEquals(receipt, result.sendReceipt)
        assertEquals(handoff, result.handoff)
        assertEquals(state.revision, result.revision)
        assertEquals(state.sessionId, result.sessionId)
        assertTrue(result.connected)
        assertEquals(listOf(pending, queued, received), result.agentQuestions)
        assertTrue(result.agentQuestionsTruncated)
        assertEquals(liveText, result.timeline.single().text)
        assertFalse(result.timeline.single().textTruncated)
        assertFalse(result.bridgeContentOmitted)
        assertFalse(result.bridgeComposerOmitted)
    }

    @Test fun `流式正文独占预算仍放不下时明确省略整条并保留会话状态`() {
        val state = state().copy(draft = "保留草稿", agentQuestions = listOf(question("pending", "确认设置")))
        val hugeTail = entry("x".repeat(600 * 1024))
        val frame = requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(hugeTail), "live"))
        val result = decodeAndCheck(frame)
        assertTrue(result.timeline.isEmpty())
        assertTrue(result.timelineTruncated)
        assertTrue(result.bridgeContentOmitted)
        assertFalse(result.bridgeComposerOmitted)
        assertTrue(result.connected)
        assertEquals(state.draft, result.draft)
        assertEquals(state.agentQuestions, result.agentQuestions)
        assertEquals(state.generation, result.generation)

        val smallFrame = requireNotNull(AssistantStateFrames.fallback(TOKEN, state, hasTimeline = true))
        val fallback = decodeAndCheck(smallFrame)
        assertTrue(fallback.bridgeContentOmitted)
        assertTrue(fallback.timelineTruncated)
        assertTrue(fallback.agentQuestionsTruncated)
        assertEquals(state.sessionId, fallback.sessionId)
        assertEquals(state.draft, fallback.draft)
    }

    @Test fun `整帧缩减先保留待处理审批再使用剩余预算容纳历史问卷`() {
        val active = question("active", "a".repeat(8 * 1024))
        val history = List(7) { index ->
            question("history-$index", "h".repeat(28 * 1024)).copy(
                state = AgentQuestionState.CLOSED,
                canSubmit = false,
            )
        }
        val state = state().copy(agentQuestions = listOf(active) + history)
        val pendingApproval = approvalEntry("command ".repeat(4 * 1024))
        val liveText = "live".repeat(1024)

        val frame = requireNotNull(AssistantStateFrames.build(
            TOKEN,
            state,
            listOf(pendingApproval, entry(liveText)),
            "live",
        ))
        val result = decodeAndCheck(frame)

        assertEquals(listOf("approval", "live"), result.timeline.map { it.id })
        assertEquals(liveText, result.timeline.single { it.id == "live" }.text)
        assertTrue(result.timeline.single { it.id == "approval" }.approval != null)
        assertTrue(result.agentQuestions.any { it.id == active.id })
        assertTrue("历史问卷必须为审批让出空间", result.agentQuestions.size < 1 + history.size)
        assertTrue(result.agentQuestionsTruncated)
        assertFalse(result.timelineTruncated)
        assertFalse(result.bridgeContentOmitted)
    }

    @Test fun `实时回复挤满帧时最新图片仍以原消息身份跨进程传递`() {
        // 分别覆盖图片正文可以独自放入帧，以及正文已经超出余量。
        for (liveChars in listOf(192_000, 205_000)) assertImageAndProtectedRowsFit(liveChars)
    }

    private fun assertImageAndProtectedRowsFit(liveChars: Int) {
        val thumbnail = ByteArray(AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) { 42 }
        // 图片正文等于单行上限，整帧分配前尚未裁剪。
        val image = TimelineEntry(
            key = "accepted-image-message", sender = "user", text = "图".repeat(32_000), isUser = true,
            timestamp = 1L, pendingAcceptance = false, batchGroupId = null,
            clientMessageId = ClientMessageId("client-image-message"),
            attachments = listOf(TimelineAttachment("accepted-image-attachment", "photo.png", "image/png", thumbnail)),
        )
        val approval = approvalEntry("确认操作")
        val live = entry("答".repeat(liveChars))
        val state = state().copy(agentQuestions = listOf(question("pending", "确认设置")))
        val frame = requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(image, approval, live), live.key))

        val decoded = decodeAndCheck(frame) { result, received ->
            assertEquals(listOf(image.key, approval.key, live.key), result.timeline.map { it.id })
            val retained = result.timeline.first()
            assertEquals(image.clientMessageId?.value, retained.clientMessageId)
            assertEquals(image.toDto().attachments, retained.attachments)
            assertTrue(retained.textTruncated)
            assertTrue(TEXT_TRUNCATION_MARKER in retained.text && retained.text.length < image.text.length)
            val ids = retained.attachments.mapTo(mutableSetOf()) { it.draftId }
            val previews = AssistantAttachmentPreviewFrame.read(received.data, ids)
            assertArrayEquals(thumbnail, previews.getValue(image.attachments.single().draftId))
        }
        assertEquals(approval.toDto().approval, decoded.timeline[1].approval)
        assertEquals(live.toDto(), decoded.timeline.last())
        assertEquals(state.agentQuestions, decoded.agentQuestions)
        assertFalse(decoded.timelineTruncated)
        assertFalse(decoded.agentQuestionsTruncated)
        assertTrue(decoded.bridgeContentOmitted)
    }

    @Test fun `完整图片正文后只够一张小图时优先保留已发图`() {
        val thumbnail = ByteArray(4 * 1024) { 42 }
        val sent = TimelineAttachment("sent-image", "sent.png", "image/png", thumbnail)
        val image = sentImage("图".repeat(3_700), sent)
        val draft = AssistantAttachmentDto("draft-image", "draft.png", "image/png", isImage = true)
        val state = state().copy(attachments = listOf(draft))
        val live = liveWithImageRoom(state, image, previewBytes = 6 * 1024)
        val draftThumbnail = ByteArray(AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) { 43 }
        val frame = requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(image, live), live.key) { draftThumbnail })

        val decoded = decodeAndCheck(frame) { _, received ->
            val previews = AssistantAttachmentPreviewFrame.read(received.data, setOf(sent.draftId, draft.draftId))
            assertEquals(setOf(sent.draftId), previews.keys)
            assertArrayEquals(thumbnail, previews.getValue(sent.draftId))
        }
        assertEquals(listOf(image.toDto(), live.toDto()), decoded.timeline)
        assertEquals(listOf(draft), decoded.attachments)
        assertFalse(decoded.bridgeContentOmitted)
    }

    @Test fun `权威摘要标记挤掉第二张缩略图时仍保留紧凑图片行和第一张图`() {
        val first = TimelineAttachment("first-image", "first.png", "image/png", ByteArray(4 * 1024) { 42 })
        val second = TimelineAttachment("second-image", "second.png", "image/png", ByteArray(4 * 1024) { 43 })
        val gen = "image-turn-${"g".repeat(192)}"
        val authority = olderSummary(1, "src/${"d".repeat(3_000)}")
        val image = sentImage("图".repeat(6_000), first, second).copy(generationId = gen)
        val compact = image.copy(text = TEXT_TRUNCATION_MARKER)
        // 不含标记时两张图都能装下，计入标记后只够一张。
        val live = liveWithImageRoom(state(), compact, previewBytes = 8 * 1024 + 512)
        val state = state().copy(turnFileChangesByGeneration = mapOf(gen to authority))
        val frame = requireNotNull(AssistantStateFrames.build(TOKEN, state, listOf(image, live), live.key))

        val decoded = decodeAndCheck(frame) { _, received ->
            val previews = AssistantAttachmentPreviewFrame.read(received.data, setOf(first.draftId, second.draftId))
            assertEquals(setOf(first.draftId), previews.keys)
            assertArrayEquals(first.previewBytes, previews.getValue(first.draftId))
        }
        assertEquals(listOf(compact.toDto(), live.toDto()), decoded.timeline)
        assertEquals(authority.copy(files = emptyList(), filesTruncated = true), decoded.turnFileChangesByGeneration[gen])
        assertFalse(decoded.timelineTruncated)
        assertTrue(decoded.bridgeContentOmitted)
    }

    @Test fun `受保护流式正文在工具补丁导致整帧超限时仍完整传递`() {
        val state = state().copy(generationId = "current")
        val text = "x".repeat(212 * 1024)
        val changes = List(2) { index ->
            FileChangeEntry("src/file-$index.kt", kind = FileChangeKind.CREATE, addedLines = 1,
                removedLines = 0, unifiedDiff = fullPatch())
        }
        val step = toolStep(changes)
        val live = entry(text).copy(
            generationId = state.generationId,
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 3L, snapshotTextLength = 1024),
        )
        val withOnePatch = live.copy(executionSteps = listOf(step.copy(fileChanges = changes.take(1))))
        val withTwoPatches = live.copy(executionSteps = listOf(step))
        assertTrue(jsonLength(state, listOf(withOnePatch)) < AssistantStateFrames.MAX_JSON_CHARS)
        assertTrue(jsonLength(state, listOf(withTwoPatches)) > AssistantStateFrames.MAX_JSON_CHARS)

        val decoded = buildAndDecode(state, listOf(withTwoPatches), "live")

        assertFalse(decoded.timelineTruncated)
        assertFalse(decoded.timeline.single().textTruncated)
        val reply = decodeTimeline(decoded).single()
        assertEquals(live.key, reply.key)
        assertEquals(text, reply.text)
        assertTrue(reply.isStreaming)
        assertEquals(live.presentation, reply.presentation)
        assertEquals(changes.map { it.copy(unifiedDiff = null, diffBodyTruncated = true) }, reply.executionSteps.single().fileChanges)
    }

    @Test fun `无活动轮次时最新纯补丁轮次从六个有消息的旧轮之前取得正文额度`() {
        val oldIds = List(6) { "old-$it" }
        val entries = oldIds.map { completedReply(it) }
        val newestId = "latest-diff-only"
        val summaries = (oldIds + newestId).associateWith { id ->
            val file = AssistantFileChangeDto("src/$id.kt", kind = "CREATE",
                addedLines = 1, removedLines = 0, unifiedDiff = fullPatch())
            AssistantTurnFileChangeSummaryDto(listOf(file), 1, 0, authoritativeTurnDiff = true)
        }
        val state = state().copy(generation = "COMPLETED", turnFileChangesByGeneration = summaries)
        val decoded = buildAndDecode(state, entries)

        assertNull(decoded.generationId)
        assertEquals(oldIds, decoded.timeline.map { it.generationId })
        assertEquals(summaries.getValue(newestId), decoded.turnFileChangesByGeneration.getValue(newestId))
        val oldest = decoded.turnFileChangesByGeneration.getValue(oldIds.first())
        assertEquals(summaries.getValue(oldIds.first()).files.single().copy(unifiedDiff = null, diffBodyTruncated = true), oldest.files.single())
        assertEquals(48 * 1024, decoded.turnFileChangesByGeneration.values.sumOf { summary ->
            summary.files.sumOf { it.unifiedDiff.orEmpty().toByteArray(Charsets.UTF_8).size }
        })
    }

    @Test fun `保留的较早回复使用裁剪后的权威摘要并保留整轮统计`() {
        val entries = listOf(olderReplyWithToolChange(), entry("x".repeat(212 * 1024)))
        val older = olderSummary(fileCount = 48, directory = "a".repeat(192))
        val state = stateWithHistorySummary(older)
        assertTrue(jsonLength(stateWithHistorySummary(older.copy(files = older.files.take(1))), entries) <
            AssistantStateFrames.MAX_JSON_CHARS)
        assertTrue(jsonLength(state, entries) > AssistantStateFrames.MAX_JSON_CHARS)

        val decoded = buildAndDecode(state, entries, "live")
        val preview = decoded.turnFileChangesByGeneration.getValue("older")

        assertFalse(decoded.timelineTruncated)
        assertTrue(decoded.bridgeContentOmitted)
        assertTrue(preview.files.size in 1 until older.files.size)
        assertEquals(older.copy(files = older.files.take(preview.files.size), filesTruncated = true), preview)
        val displayed = requireNotNull(aggregateOlderFiles(decoded))
        assertEquals(preview.files.map { it.path }, displayed.files.map { it.path })
        assertTrue(displayed.authoritativeTurnDiff)
        assertTrue(displayed.filesTruncated)
        assertEquals(older.totalAddedLines, displayed.totalAddedLines)
    }

    @Test fun `保留的较早回复在权威摘要裁空后不会聚合工具临时文件`() {
        val entries = listOf(olderReplyWithToolChange(), entry("x".repeat(220 * 1024)))
        val older = olderSummary(fileCount = 1, directory = ("a".repeat(120) + "/").repeat(15).dropLast(1))
        val state = stateWithHistorySummary(older)
        val emptyPreview = older.copy(files = emptyList(), filesTruncated = true)
        assertTrue(jsonLength(stateWithHistorySummary(emptyPreview), entries) < AssistantStateFrames.MAX_JSON_CHARS)
        assertTrue(jsonLength(state, entries) > AssistantStateFrames.MAX_JSON_CHARS)

        val decoded = buildAndDecode(state, entries, "live")

        assertFalse(decoded.timelineTruncated)
        assertTrue(decoded.bridgeContentOmitted)
        assertEquals(emptyPreview, decoded.turnFileChangesByGeneration.getValue("older"))
        val toolSteps = decodeTimeline(decoded).single { it.generationId == "older" }.executionSteps
        assertEquals("tmp/temporary.txt", TurnFileChangeAggregator.aggregateSteps(toolSteps)?.files?.single()?.path)
        assertNull(aggregateOlderFiles(decoded))
    }

    @Test fun `文件元数据超限时优先保留整条流式回复`() {
        val text = "x".repeat(212 * 1024)
        val files = List(40) { index -> FileChangeEntry("src/" + "a".repeat(240) + "$index.kt", kind = FileChangeKind.MODIFY) }
        val reply = entry(text).copy(executionSteps = listOf(toolStep(files)))
        assertTrue(jsonLength(state(), listOf(reply)) > AssistantStateFrames.MAX_JSON_CHARS)

        val decoded = buildAndDecode(state(), listOf(reply), reply.key)
        val retained = decodeTimeline(decoded).single()

        assertEquals(text, retained.text)
        assertTrue(retained.isStreaming)
        assertEquals(reply.executionSteps.single().stepId, retained.executionSteps.single().stepId)
        assertTrue(retained.executionSteps.single().fileChanges.isEmpty())
        assertTrue(decoded.bridgeContentOmitted)
    }

    @Test fun `权威摘要标记超限时保留正文并移除工具文件`() {
        val gen = "latest-${"a".repeat(48)}"
        val authority = olderSummary(fileCount = 1, directory = "src")
        val state = state().copy(turnFileChangesByGeneration = mapOf(gen to authority))
        val base = entry("").copy(generationId = gen, executionSteps = listOf(toolStep(emptyList())))
        val text = "x".repeat(AssistantStateFrames.MAX_JSON_CHARS - jsonLength(state(), listOf(base)) - 110)
        val rowWithFiles = base.copy(text = text, executionSteps = listOf(toolStep(listOf(
            FileChangeEntry("tmp/intermediate.txt", kind = FileChangeKind.MODIFY),
        ))))
        assertTrue(jsonLength(state.copy(turnFileChangesByGeneration = mapOf(gen to authority.copy(
            files = emptyList(), filesTruncated = true,
        ))), listOf(base.copy(text = text))) > AssistantStateFrames.MAX_JSON_CHARS)

        val withoutSummary = buildAndDecode(state(), listOf(base.copy(text = text)), base.key)
        assertEquals(text, decodeTimeline(withoutSummary).single().text)
        val decoded = buildAndDecode(state, listOf(rowWithFiles), rowWithFiles.key)
        val retained = decodeTimeline(decoded).single()

        assertEquals(text, retained.text)
        assertTrue(retained.executionSteps.single().fileChanges.isEmpty())
        assertTrue(decoded.bridgeContentOmitted)
    }

    private fun aggregateOlderFiles(decoded: AssistantStateDto) = TurnFileChangeAggregator.aggregateTurn(
        decodeTimeline(decoded).single { it.generationId == "older" }.executionSteps,
        decodeTurnFileChanges(decoded).getValue("older"),
    )

    private fun stateWithHistorySummary(older: AssistantTurnFileChangeSummaryDto) = state().copy(
        generationId = "current",
        turnFileChangesByGeneration = linkedMapOf(
            "older" to older,
            "current" to AssistantTurnFileChangeSummaryDto(
                files = listOf(AssistantFileChangeDto("current.kt", kind = "CREATE", addedLines = 1, removedLines = 0)),
                totalAddedLines = 1, totalRemovedLines = 0, authoritativeTurnDiff = true,
            ),
        ),
    )

    private fun completedReply(id: String) = entry("reply-$id").copy(key = "reply-$id", generationId = id, isStreaming = false)

    private fun olderReplyWithToolChange() = completedReply("older").copy(executionSteps = listOf(toolStep(listOf(
        FileChangeEntry("tmp/temporary.txt", kind = FileChangeKind.CREATE, addedLines = 1, removedLines = 0),
    ))))

    private fun olderSummary(fileCount: Int, directory: String) = AssistantTurnFileChangeSummaryDto(
        files = List(fileCount) { index ->
            AssistantFileChangeDto("src/$directory/file-$index.kt", kind = "CREATE", addedLines = 2, removedLines = 0)
        },
        totalAddedLines = fileCount * 2, totalRemovedLines = 0, authoritativeTurnDiff = true,
    )

    private fun toolStep(files: List<FileChangeEntry>) = NativeExecutionStep(
        "edit", "edit", "apply_patch", "{}", status = NativeExecutionStatus.COMPLETED, fileChanges = files,
    )

    private fun fullPatch(): String {
        val prefix = "@@ -0,0 +1,1 @@\n+"
        return prefix + "x".repeat(8 * 1024 - prefix.length - 1) + "\n"
    }

    private fun jsonLength(state: AssistantStateDto, entries: List<TimelineEntry>) =
        stateToJson(state.copy(timeline = entries.map(TimelineEntry::toDto))).toString().length

    private fun buildAndDecode(state: AssistantStateDto, entries: List<TimelineEntry>, protectedId: String? = null) =
        decodeAndCheck(requireNotNull(AssistantStateFrames.build(TOKEN, state, entries, protectedId)))

    private fun decodeAndCheck(
        message: Message,
        checkReceived: (AssistantStateDto, Message) -> Unit = { _, _ -> },
    ): AssistantStateDto {
        val parcel = Parcel.obtain()
        return try {
            message.writeToParcel(parcel, 0)
            assertTrue("整帧实测 ${parcel.dataSize()} 字节", parcel.dataSize() <= AssistantStateFrames.MAX_MESSAGE_BYTES)
            parcel.setDataPosition(0)
            val received = Message.CREATOR.createFromParcel(parcel)
            try {
                assertEquals(TOKEN, received.data.getString("token"))
                requireNotNull(decodeState(requireNotNull(received.data.getString("state"))))
                    .also { checkReceived(it, received) }
            } finally {
                received.recycle()
            }
        } finally {
            parcel.recycle()
            message.recycle()
        }
    }

    private fun state() = AssistantStateDto(revision = 17L, connected = true, sessionId = "session",
        activeThread = "thread", generation = "RUNNING", questionNavigationEpoch = 2L)

    private fun entry(text: String) = TimelineEntry("live", "assistant", text, false, 2L, false, null, isStreaming = true)

    private fun sentImage(text: String, vararg attachments: TimelineAttachment) = TimelineEntry(
        key = "sent-image-message", sender = "user", text = text, isUser = true, timestamp = 1L,
        pendingAcceptance = false, batchGroupId = null, attachments = attachments.toList(),
    )

    private fun liveWithImageRoom(state: AssistantStateDto, image: TimelineEntry, previewBytes: Int): TimelineEntry {
        val reservedState = state.copy(bridgeContentOmitted = true, agentQuestionsTruncated = true)
        val remaining = AssistantStateFrames.MAX_JSON_CHARS - jsonLength(reservedState, listOf(image, entry("")))
        return entry("答".repeat(remaining - previewBytes / 2))
    }

    private fun approvalEntry(command: String) = TimelineEntry(
        key = "approval",
        sender = "assistant",
        text = "",
        isUser = false,
        timestamp = 2L,
        pendingAcceptance = false,
        batchGroupId = null,
        approval = ApprovalCardState.Waiting(
            ApprovalRequest(
                approvalId = ApprovalId("approval"),
                conversationId = null,
                command = command,
                reason = "等待确认",
                options = listOf(ApprovalOption(ApprovalChoice.ONCE, "允许", ApprovalOptionStyle.PRIMARY)),
                timeoutSeconds = 60L,
                requestedAt = 1L,
            ),
        ),
    )

    private fun question(id: String, prompt: String) = AgentQuestionCard(AgentQuestionId(id), "thread",
        AgentQuestionForm(questions = listOf(AgentQuestionItem("item", prompt))), requestedAt = 1L, canSubmit = true)

    private companion object {
        const val TOKEN = "00000000-0000-0000-0000-000000000000"
    }
}
