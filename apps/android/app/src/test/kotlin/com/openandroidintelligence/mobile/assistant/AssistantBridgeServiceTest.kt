package com.openandroidintelligence.mobile.assistant

import android.app.Application
import android.os.DeadObjectException
import android.os.Message
import android.os.Parcel
import android.os.RemoteException
import android.os.TransactionTooLargeException
import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantAccountDto
import com.openandroidintelligence.conversation.assistant.AssistantExecutionStepDto
import com.openandroidintelligence.conversation.assistant.AssistantFileChangeDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantTimelineEntryDto
import com.openandroidintelligence.conversation.assistant.AssistantTimelineStepDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.assistant.toDto
import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 验证助理状态帧投影与发送失败时的处理。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantBridgeServiceTest {

    @Test fun `只为当前会话投影可重试的事件订阅失败`() {
        val failure = ConversationStreamFailure("thread-a", ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT),
            sessionNotice = true, canRetry = true)
        val state = WorkbenchUiState(activeThreadId = "thread-a", streamFailureDetail = failure)

        assertTrue(state.assistantTimelineRetryAvailable())
        assertFalse(state.copy(activeThreadId = "thread-b").assistantTimelineRetryAvailable())
        assertFalse(state.copy(streamFailureDetail = failure.copy(canRetry = false)).assistantTimelineRetryAvailable())
        assertFalse(state.copy(streamFailureDetail = null).assistantTimelineRetryAvailable())
    }

    @Test fun `仅当前助理会话当前导航代次能转发问答动作`() {
        val action = AssistantQuestionCommand("session-a", "thread-a", 4L, AgentQuestionId("question"), AgentQuestionAction.Cancel)
        val state = WorkbenchUiState(activeThreadId = "thread-a", timelineRequestEpoch = 4L)
        assertTrue(assistantQuestionActionAllowed(action, "session-a", state))
        assertFalse(assistantQuestionActionAllowed(action, "session-b", state))
        assertFalse(assistantQuestionActionAllowed(action, "session-a", state.copy(activeThreadId = "thread-b")))
        assertFalse(assistantQuestionActionAllowed(action, "session-a", state.copy(timelineRequestEpoch = 5L)))
        assertFalse(assistantQuestionActionAllowed(action, "session-a", state.copy(isOnline = false)))
    }

    @Test fun noticesBecomeStableCodesAndKeepTheMessage() {
        val notice = noticeFor("AGENT_OFFLINE:当前 Agent 不可用")
        assertEquals("AGENT_OFFLINE", notice.code)
        assertEquals("AGENT_OFFLINE:当前 Agent 不可用", notice.message)
    }

    @Test fun localizedNoticesUseTheGenericCode() {
        val notice = noticeFor("操作未完成，请检查当前连接或对话")
        assertEquals("ASSISTANT_NOTICE", notice.code)
        assertEquals("操作未完成，请检查当前连接或对话", notice.message)
    }

    @Test fun audioExtensionsFollowTheDeclaredMediaType() {
        assertEquals("m4a", audioExtension("audio/mp4"))
        assertEquals("aac", audioExtension("audio/aac"))
        assertEquals("mp3", audioExtension("audio/mpeg"))
        assertEquals("ogg", audioExtension("audio/opus"))
        assertEquals("webm", audioExtension("audio/webm"))
        // 未知类型不编造格式，回落到默认容器扩展名。
        assertEquals("m4a", audioExtension("audio/x-unknown"))
    }

    // ---- 文件附件批次（＋ 按钮的 IPC 入口） ----

    @Test fun fileAttachmentUrisAreTrimmedDeduplicatedAndBounded() {
        assertEquals(
            listOf("content://a/1", "content://a/2"),
            fileAttachmentUris(arrayOf(" content://a/1 ", "content://a/2", "content://a/1"), 2),
        )
        assertEquals(
            listOf("content://a/1"),
            fileAttachmentUris(arrayOf("", "content://a/1"), 1),
        )
    }

    @Test fun anEmptyOrOversizedBatchIsRejectedOutright() {
        assertNull(fileAttachmentUris(null, 0))
        assertNull(fileAttachmentUris(emptyArray(), 0))
        assertNull(fileAttachmentUris(arrayOf("  ", ""), 0))
        assertNull(
            fileAttachmentUris(
                Array(MAX_COMPOSER_ATTACHMENTS + 1) { "content://a/$it" },
                MAX_COMPOSER_ATTACHMENTS + 1,
            ),
        )
    }

    /** 计数与去重后的实际条数不一致时整批拒绝：不猜哪一半是对的。 */
    @Test fun aCountThatDisagreesWithThePayloadIsRejected() {
        assertNull(fileAttachmentUris(arrayOf("content://a/1", "content://a/2"), 3))
        assertNull(fileAttachmentUris(arrayOf("content://a/1", "content://a/1"), 2))
        assertNull(fileAttachmentUris(arrayOf("content://a/1"), -1))
    }

    @Test fun draftAttachmentsPublishMetadataOnlyAndMapFailures() {
        val draft = AttachmentDraft(
            id = AttachmentDraftId("draft-1"),
            filename = "photo.png",
            mediaType = "image/png",
            sizeBytes = 12,
            sha256 = "0".repeat(64),
            state = AttachmentState.TERMINAL_FAILURE,
        )
        val dto = draft.toAssistantDto()
        assertEquals("draft-1", dto.draftId)
        assertEquals("photo.png", dto.filename)
        assertEquals("image/png", dto.mediaType)
        assertTrue(dto.isImage)
        assertEquals("draft-1", dto.localKey)
        assertEquals(AttachmentLocalState.FAILED.name, dto.localState)
    }

    @Test fun timelineAttachmentIsNotAnImageForAudioMediaTypes() {
        val audio = TimelineAttachment(draftId = "voice-1", filename = "voice.m4a", mediaType = "audio/mp4")
        assertFalse(audio.isImage)
        assertTrue(audio.isAudio)
    }

    @Test fun assistantEntryProjectionCarriesTheStableIdentity() {
        val entry = TimelineEntry(
            key = "m1",
            sender = "user",
            text = "hello",
            isUser = true,
            timestamp = 0L,
            pendingAcceptance = false,
            batchGroupId = null,
        )
        val dto = entry.toDto()
        assertEquals("m1", dto.id)
        assertEquals("user", dto.sender)
        assertEquals("hello", dto.text)
        assertNull(dto.approval)
    }

    @Test fun 已准备交接回执携带目标和请求身份() {
        val target = AssistantHandoffTarget("配置甲", "账号甲", "助手甲", "对话甲")
        val dto = AssistantHandoffResult.Prepared(target).toDto("账号乙", "配置乙", "请求甲")
        assertEquals("请求甲", dto.handoffId)
        assertEquals("PREPARED", dto.state)
        assertEquals("对话甲", dto.conversationId)
        assertEquals("账号甲", dto.accountId)
        assertEquals("配置甲", dto.profileId)
    }

    @Test fun 共享会话发布真实轮次补丁与显式空结果并限制正文大小() {
        val largeText = "x".repeat(300_000)
        val largeFile = FileChangeEntry(
            path = "src/large.txt",
            kind = FileChangeKind.CREATE,
            addedLines = 1,
            removedLines = 0,
            unifiedDiff = "@@ -0,0 +1 @@\n+$largeText\n",
            newText = largeText,
            sourceStepId = "large-step",
        )
        val changes = turnChanges + ("turn-large" to TurnFileChangeSummary(listOf(largeFile), 1, 0, true))
        val frames = mutableListOf<Message>()
        publishAssistantStateFrame(AssistantStateDto(sessionReady = true), "token", changes, { frames.add(it) }) {
            error("状态帧发送失败")
        }

        val payload = requireNotNull(frames.single().data.getString("state"))
        val projected = requireNotNull(decodeState(payload)).turnFileChangesByGeneration
        assertEquals(changes.keys, projected.keys)
        val turn = projected.getValue("turn-1")
        assertTrue(turn.authoritativeTurnDiff)
        assertEquals(2, turn.totalAddedLines)
        assertEquals(1, turn.totalRemovedLines)
        val file = turn.files.single()
        assertEquals(changedFile.path, file.path)
        assertEquals(changedFile.oldPath, file.oldPath)
        assertEquals(changedFile.unifiedDiff, file.unifiedDiff)
        assertNull(file.oldText)
        assertNull(file.newText)
        val empty = projected.getValue("turn-empty")
        assertTrue(empty.authoritativeTurnDiff)
        assertTrue(empty.files.isEmpty())
        val large = projected.getValue("turn-large").files.single()
        assertEquals("src/large.txt", large.path)
        assertEquals("CREATE", large.kind)
        assertEquals(1, large.addedLines)
        assertEquals(0, large.removedLines)
        assertEquals("large-step", large.sourceStepId)
        assertTrue(large.unifiedDiff.orEmpty().toByteArray().size <= 8 * 1024)
        assertNull(large.newText)
        assertTrue(payload.toByteArray().size < 32 * 1024)
    }

    @Test fun 路径元数据过多时原帧和重试帧均适合发送并保留最新轮次() {
        val changes = (0 until 100).associate { turn ->
            val files = (0 until 40).map { index ->
                changedFile.copy(path = "$turn/$index/" + "a".repeat(160), oldPath = "$turn/$index/" + "b".repeat(160))
            }
            "turn-$turn" to TurnFileChangeSummary(files, 80, 40, true)
        } + ("turn-empty" to turnChanges.getValue("turn-empty"))
        val dto = AssistantStateDto(revision = 42L, sessionReady = true, generationId = "turn-empty")
        val frames = mutableListOf<Message>()
        publishAssistantStateFrame(dto, "b3f3d35f-3138-4fb9-bf73-e8115d612859", changes, send = { frame ->
            frames.add(frame)
            if (frames.size == 1) throw TransactionTooLargeException()
        }) { error("容量受限不能移除客户端") }

        val (first, retry) = frames
        assertEquals(2, frames.size)
        assertTrue(first.parcelBytes() < 512 * 1024)
        assertTrue(retry.parcelBytes() < 128 * 1024)
        val firstState = first.decodeStateFrame()
        val retryState = retry.decodeStateFrame()
        assertEquals(dto.revision, retryState.revision)
        assertTrue(retryState.turnFileChangesByGeneration.size < firstState.turnFileChangesByGeneration.size)
        listOf(firstState, retryState).forEach { state ->
            assertFalse(state.turnFileChangesByGeneration.containsKey("turn-0"))
            assertEquals(40, state.turnFileChangesByGeneration.getValue("turn-99").files.size)
            val empty = state.turnFileChangesByGeneration.getValue("turn-empty")
            assertTrue(empty.files.isEmpty() && empty.authoritativeTurnDiff)
        }
    }

    private fun Message.parcelBytes(): Int {
        val parcel = Parcel.obtain()
        return try {
            writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    @Test fun 未共享时不发布轮次补丁即使连接仍在线() {
        val frames = mutableListOf<Message>()
        publishAssistantStateFrame(
            AssistantStateDto(connected = true, sessionReady = false), "token", turnChanges, { frames.add(it) },
        ) { error("状态帧发送失败") }

        assertTrue(frames.single().decodeStateFrame().turnFileChangesByGeneration.isEmpty())
    }

    @Test fun 仅有正文需要腾出空间时保留原身份版本和回执重发() {
        val dto = retryState()
        val frames = mutableListOf<Message>()
        var sendFailures = 0
        publishAssistantStateFrame(dto, "token", turnChanges, send = {
            frames.add(it)
            if (frames.size == 1) throw TransactionTooLargeException()
        }) { sendFailures++ }

        assertEquals(2, frames.size)
        assertEquals(0, sendFailures)
        frames.forEach { frame ->
            assertEquals(setOf("version", "token", "state"), frame.data.keySet())
            assertEquals(ASSISTANT_BRIDGE_VERSION, frame.data.getInt("version"))
            assertEquals("token", frame.data.getString("token"))
        }
        val (first, retry) = frames.map { it.decodeStateFrame() }
        assertEquals(dto.revision, first.revision)
        assertEquals(dto.sendReceipt, first.sendReceipt)
        assertEquals(dto.handoff, first.handoff)
        val firstEntry = first.timeline.single()
        val firstExecution = firstEntry.executionSteps.single()
        val firstToolCall = firstEntry.timelineSteps.single()
        val firstTool = requireNotNull(firstToolCall.tool)
        assertEquals("old", firstExecution.fileChanges.single().oldText)
        assertEquals("new", firstExecution.fileChanges.single().newText)
        assertEquals(changedFile.unifiedDiff, firstTool.fileChanges.single().unifiedDiff)
        assertEquals(changedFile.unifiedDiff, first.turnFileChangesByGeneration.getValue("turn-1").files.single().unifiedDiff)
        assertEquals(
            first.copy(
                timeline = listOf(firstEntry.copy(
                    executionSteps = listOf(firstExecution.withoutFileBodies()),
                    timelineSteps = listOf(firstToolCall.copy(tool = firstTool.withoutFileBodies())),
                )),
                turnFileChangesByGeneration = first.turnFileChangesByGeneration.mapValues { (_, summary) ->
                    summary.copy(files = summary.files.map { it.withoutBody() })
                },
            ),
            retry,
        )
        assertTrue(retry.turnFileChangesByGeneration.getValue("turn-empty").authoritativeTurnDiff)
    }

    private fun retryState(): AssistantStateDto {
        val fileWithText = AssistantFileChangeDto(path = "raw.txt", kind = "MODIFY", oldText = "old", newText = "new")
        val fileWithDiff = AssistantFileChangeDto(path = "tool.txt", kind = "MODIFY", unifiedDiff = changedFile.unifiedDiff)
        val execution = AssistantExecutionStepDto(stepId = "edit", toolName = "edit", fileChanges = listOf(fileWithText))
        val toolCall = AssistantTimelineStepDto("tool_call", "patch", tool = execution.copy(
            stepId = "patch", toolName = "apply_patch", fileChanges = listOf(fileWithDiff),
        ))
        val entry = AssistantTimelineEntryDto(
            id = "reply", text = "streaming answer", streaming = true, generationId = "turn-1",
            executionSteps = listOf(execution), timelineSteps = listOf(toolCall),
        )
        return AssistantStateDto(
            revision = 42L, connected = true, account = AssistantAccountDto(profileId = "profile", accountId = "account"),
            sessionId = "assistant-session", activeThread = "conversation", generationId = "turn-1", draft = "draft",
            timeline = listOf(entry), sendReceipt = AssistantSendReceiptDto("request", "sent-message"),
            handoff = AssistantHandoffDto(handoffId = "handoff", state = "PREPARED", conversationId = "conversation"),
        )
    }

    @Test fun 普通发送异常不重发并触发现有清理() {
        assertSendFailure(attemptsExpected = 1, failuresExpected = 1) { RemoteException() }
    }

    @Test fun 两次超限只重发一次并保留客户端() {
        assertSendFailure(attemptsExpected = 2, failuresExpected = 0) { TransactionTooLargeException() }
    }

    private fun assertSendFailure(attemptsExpected: Int, failuresExpected: Int, failure: () -> RemoteException) {
        var attempts = 0
        var sendFailures = 0
        publishAssistantStateFrame(AssistantStateDto(sessionReady = true), "token", turnChanges, send = {
            attempts++
            throw failure()
        }) { sendFailures++ }
        assertEquals(attemptsExpected, attempts)
        assertEquals(failuresExpected, sendFailures)
    }

    @Test fun 实际发送超限后仍保留会话回执和权威补丁元数据() {
        val state = retryState().copy(turnFileChangesByGeneration = turnChanges.mapValues { it.value.toAssistantDto() })
        val frames = mutableListOf<Message>()
        var dropped = false
        sendAssistantStateFrame("token", state, decodeTimeline(state), "reply", send = { frame ->
            frames += frame
            if (frames.size == 1) throw TransactionTooLargeException()
        }) { dropped = true }

        assertFalse(dropped)
        assertEquals(2, frames.size)
        val (primary, fallback) = frames.map { it.decodeStateFrame() }
        assertEquals(changedFile.unifiedDiff, primary.turnFileChangesByGeneration.getValue("turn-1").files.single().unifiedDiff)
        assertEquals(state.revision, fallback.revision)
        assertEquals(state.sendReceipt, fallback.sendReceipt)
        assertEquals(state.handoff, fallback.handoff)
        assertTrue(fallback.bridgeContentOmitted)
        val summary = fallback.turnFileChangesByGeneration.getValue("turn-1")
        assertTrue(summary.authoritativeTurnDiff)
        assertNull(summary.files.single().unifiedDiff)
        assertEquals(state.turnFileChangesByGeneration.getValue("turn-empty"), fallback.turnFileChangesByGeneration["turn-empty"])
    }

    @Test fun 实际发送区分暂时的远端失败和已死亡的客户端() {
        val state = AssistantStateDto(sessionReady = true)
        var dropped = 0
        sendAssistantStateFrame("token", state, emptyList(), null, send = { throw RemoteException() }) { dropped++ }
        assertEquals(0, dropped)
        sendAssistantStateFrame("token", state, emptyList(), null, send = { throw DeadObjectException() }) { dropped++ }
        assertEquals(1, dropped)
    }

    private fun Message.decodeStateFrame() = requireNotNull(decodeState(requireNotNull(data.getString("state"))))

    private fun AssistantExecutionStepDto.withoutFileBodies() = copy(fileChanges = fileChanges.map { it.withoutBody() })

    private fun AssistantFileChangeDto.withoutBody() = copy(unifiedDiff = null, oldText = null, newText = null)

    private val changedFile = FileChangeEntry(
        path = "src/current.txt",
        oldPath = "src/previous.txt",
        kind = FileChangeKind.RENAME,
        addedLines = 2,
        removedLines = 1,
        unifiedDiff = "@@ -1 +1,2 @@\n-old\n+new\n+line\n",
        oldText = "old\n",
        newText = "new\nline\n",
        sourceStepId = "patch",
    )
    private val turnChanges = mapOf(
        "turn-1" to TurnFileChangeSummary(listOf(changedFile), 2, 1, authoritativeTurnDiff = true),
        "turn-empty" to TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true),
    )
}
