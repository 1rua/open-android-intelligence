package com.openandroidintelligence.mobile.assistant

import android.app.Application
import android.graphics.Color
import android.os.DeadObjectException
import android.os.Message
import android.os.Parcel
import android.os.RemoteException
import android.os.TransactionTooLargeException
import com.openandroidintelligence.conversation.assistant.AssistantAccountDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantWireBudget
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.assistant.toDto
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 验证助理状态帧投影与发送失败时的处理。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssistantBridgeServiceTest {
    @Test @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class) fun 同一助理会话进度经真实桥接读写并受身份隔离() = verifySharedAssistantReading()
    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sameNameScreenImportsReturnTheirOwnDraftIds() = withAssistantScreenImportBridge {
        val first = importPng("request-first", png("first", Color.RED), expectedCount = 1)
        val second = importPng("request-second", png("second", Color.BLUE), expectedCount = 2)

        assertNotEquals(first, second)
        assertEquals(listOf(first, second), state.attachments.map { it.draftId })
        assertEquals(listOf("assist-screen.png", "assist-screen.png"), state.attachments.map { it.filename })
    }

    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun invalidScreenImportReturnsFailureForItsRequestAndAddsNoDraft() = withAssistantScreenImportBridge {
        sendScreen("invalid-image", invalidPng())
        await { "invalid-image" in results }

        assertNull(results.getValue("invalid-image").draftId)
        assertTrue(state.attachments.isEmpty())
        importPng("valid-image", png("valid", Color.BLUE), expectedCount = 1)
    }

    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun screenImportRejectedWhenAnotherImportTakesTheLastSlotReceivesFailure() = withAssistantScreenImportBridge {
        val draftsAtCapacity = fillLastSlotWhileReadingScreen()
        // 同时验证槽位拒绝提示，确保本次成功读到了图片字节。
        val limitNotice = "每条消息最多添加 $MAX_COMPOSER_ATTACHMENTS 个附件"
        await { "screen-waiting" in results && state.notice?.message?.startsWith(limitNotice) == true }
        assertNull(results.getValue("screen-waiting").draftId)
        assertEquals(draftsAtCapacity, state.attachments.map { it.draftId })
    }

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

    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun galleryReturnsDistinctThumbnailsForSameNameAndClearsThemOnSessionChange() = verifyPickerAttachmentThumbnails()

    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun quickSendWaitsForAttachments() {
        verifyQuickSendWaitsForTheFullPickerBatch()
        verifyQuickSendWaitsForScreenPipe()
    }
    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    fun stopWithoutActiveGenerationKeepsTheAssistantReadyToSend() = withAssistantScreenImportBridge(local(MAIN_SESSION)) {
        assertEquals(GenerationState.IDLE.name, state.generation)
        val previousRevision = state.revision

        send("cancel")
        await { state.revision > previousRevision }

        assertEquals(GenerationState.IDLE.name, state.generation)
        assertNull(state.notice)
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

    @Test fun stateFrameSendsOnlyEditableAttachmentWhileKeepingTheSubmittedImageInTimeline() {
        val drafts = List(MAX_COMPOSER_ATTACHMENTS) { imageDraft("draft-$it") }
        val submitted = drafts.dropLast(1)
        val sentImage = submitted.first()
        val row = TimelineEntry("local_message", "user", "", true, 1L, true, null,
            attachments = listOf(TimelineAttachment(sentImage.id.value, sentImage.filename, sentImage.mediaType)))
        val state = WorkbenchUiState(attachments = drafts, submittedAttachmentIds = submitted.map { it.id.value }.toSet())

        val (first, retry) = sendStateWithFallback(
            TOKEN,
            AssistantStateDto(sessionReady = true), listOf(row), null,
            workbenchState = state, attachmentSlotAvailable = false,
        ).map { it.decodeStateFrame() }

        listOf(first, retry).forEach { frame ->
            assertEquals(listOf(drafts.last().id.value), frame.attachments.map { it.draftId })
            assertEquals(false, frame.attachmentSlotAvailable)
        }
        assertEquals(listOf(sentImage.id.value), decodeTimeline(first).single().attachments.map { it.draftId })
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
        val state = AssistantStateDto(sessionReady = true, turnFileChangesByGeneration = changes.mapValues { it.value.toAssistantDto() })
        val frames = mutableListOf<Message>()
        sendAssistantStateFrame(TOKEN, state, emptyList(), null, send = { frames += it }) {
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

    @Test fun 路径元数据过多时首帧和补发帧限长并保留最新轮次() {
        val changes = (0 until 100).associate { turn ->
            val files = (0 until 40).map { index ->
                changedFile.copy(path = "$turn/$index/" + "a".repeat(160), oldPath = "$turn/$index/" + "b".repeat(160))
            }
            "turn-$turn" to TurnFileChangeSummary(files, 80, 40, true)
        } + ("turn-empty" to turnChanges.getValue("turn-empty"))
        val state = AssistantStateDto(
            revision = 42L, sessionReady = true, generationId = "turn-empty",
            turnFileChangesByGeneration = changes.mapValues { it.value.toAssistantDto() },
        )
        val protectedReply = TimelineEntry(
            key = "reply", sender = "assistant", text = "x".repeat(AssistantWireBudget.MAX_TEXT_CHARS + 1), isUser = false,
            timestamp = 1L, pendingAcceptance = false, batchGroupId = null,
        )
        val entries = listOf(protectedReply) + List(AssistantWireBudget.MAX_ENTRIES) { index ->
            protectedReply.copy(key = "history-$index", text = "older reply")
        }

        val (first, retry) = sendStateWithFallback(TOKEN, state, entries, protectedReply.key)

        assertTrue(first.parcelBytes() <= 448 * 1024)
        assertTrue(retry.parcelBytes() <= 192 * 1024)
        val firstState = first.decodeStateFrame()
        val retryState = retry.decodeStateFrame()
        assertEquals(protectedReply.text, firstState.timeline.single { it.id == protectedReply.key }.text)
        assertEquals(state.revision, retryState.revision)
        assertTrue(retryState.turnFileChangesByGeneration.size < firstState.turnFileChangesByGeneration.size)
        listOf(firstState, retryState).forEach { frame ->
            assertFalse(frame.turnFileChangesByGeneration.containsKey("turn-0"))
            assertEquals(40, frame.turnFileChangesByGeneration.getValue("turn-99").files.size)
            val empty = frame.turnFileChangesByGeneration.getValue("turn-empty")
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

    @Test fun 在线但未共享时首帧和补发帧均省略会话内容与附件名额() {
        val state = AssistantStateDto(
            connected = true, sessionReady = false, sessionId = "assistant-session", canRetryTimeline = true,
            questionNavigationEpoch = 4L, agentQuestions = listOf(question("conversation")),
            turnFileChangesByGeneration = turnChanges.mapValues { it.value.toAssistantDto() },
        )
        val entries = listOf(replyEntry())

        val frames = sendStateWithFallback(
            TOKEN,
            state, entries, entries.single().key,
            workbenchState = WorkbenchUiState(attachments = listOf(imageDraft("private-draft"))),
            attachmentSlotAvailable = false,
        )

        frames.map { it.decodeStateFrame() }.forEach { frame ->
            assertTrue(frame.connected)
            assertFalse(frame.sessionReady)
            assertEquals(state.sessionId, frame.sessionId)
            assertTrue(frame.timeline.isEmpty())
            assertFalse(frame.timelineTruncated)
            assertFalse(frame.canRetryTimeline)
            assertTrue(frame.agentQuestions.isEmpty())
            assertFalse(frame.agentQuestionsTruncated)
            assertNull(frame.questionNavigationEpoch)
            assertTrue(frame.turnFileChangesByGeneration.isEmpty())
            assertTrue(frame.attachments.isEmpty())
            assertNull(frame.attachmentSlotAvailable)
        }
    }

    @Test fun 共享帧只发布活动会话问卷且超限补发仍保留身份回执和权威补丁() {
        val state = retryState()
        val entry = replyEntry()
        val (first, retry) = sendStateWithFallback(TOKEN, state, listOf(entry), entry.key).map { it.decodeStateFrame() }

        assertEquals(requireNotNull(state.activeThread), first.agentQuestions.single().conversationId)
        assertEquals(state.questionNavigationEpoch, first.questionNavigationEpoch)
        val firstEntry = first.timeline.single()
        val firstExecution = firstEntry.executionSteps.single().fileChanges.single()
        val firstTool = requireNotNull(firstEntry.timelineSteps.single().tool).fileChanges.single()
        assertEquals("old", firstExecution.oldText)
        assertEquals("new", firstExecution.newText)
        assertEquals(changedFile.unifiedDiff, firstTool.unifiedDiff)
        assertEquals(changedFile.unifiedDiff, first.turnFileChangesByGeneration.getValue("turn-1").files.single().unifiedDiff)
        listOf(first, retry).forEach { frame ->
            assertEquals(state.revision, frame.revision)
            assertEquals(state.account, frame.account)
            assertEquals(state.sessionId, frame.sessionId)
            assertEquals(state.activeThread, frame.activeThread)
            assertEquals(state.sendReceipt, frame.sendReceipt)
            assertEquals(state.handoff, frame.handoff)
            assertEquals(state.draft, frame.draft)
        }
        assertTrue(retry.timelineTruncated)
        assertTrue(retry.timeline.isEmpty())
        assertTrue(retry.agentQuestionsTruncated)
        assertTrue(retry.agentQuestions.isEmpty())
        assertTrue(retry.bridgeContentOmitted)
        val summary = retry.turnFileChangesByGeneration.getValue("turn-1")
        assertTrue(summary.authoritativeTurnDiff)
        assertEquals(changedFile.path, summary.files.single().path)
        assertNull(summary.files.single().unifiedDiff)
        assertEquals(state.turnFileChangesByGeneration.getValue("turn-empty"), retry.turnFileChangesByGeneration["turn-empty"])
    }

    private fun retryState() = AssistantStateDto(
        revision = 42L, connected = true, account = AssistantAccountDto(profileId = "profile", accountId = "account"),
        sessionId = "assistant-session", activeThread = "conversation", generationId = "turn-1", draft = "draft",
        questionNavigationEpoch = 4L, agentQuestions = listOf(question("conversation"), question("other-conversation")),
        turnFileChangesByGeneration = turnChanges.mapValues { it.value.toAssistantDto() },
        sendReceipt = AssistantSendReceiptDto("request", "sent-message"),
        handoff = AssistantHandoffDto(handoffId = "handoff", state = "PREPARED", conversationId = "conversation"),
    )

    private fun replyEntry(): TimelineEntry {
        val edit = NativeExecutionStep("edit", "edit-event", "edit", "{}", fileChanges = listOf(
            FileChangeEntry(path = "raw.txt", kind = FileChangeKind.MODIFY, oldText = "old", newText = "new"),
        ))
        val patch = NativeExecutionStep("patch", "patch-event", "apply_patch", "{}", fileChanges = listOf(changedFile))
        return TimelineEntry(
            key = "reply", sender = "assistant", text = "streaming answer", isUser = false, timestamp = 1L,
            pendingAcceptance = false, batchGroupId = null, isStreaming = true, generationId = "turn-1",
            executionSteps = listOf(edit), timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(patch)),
        )
    }

    private fun question(conversationId: String) = AgentQuestionCard(
        AgentQuestionId("question-$conversationId"), conversationId,
        AgentQuestionForm(questions = listOf(AgentQuestionItem("item", "Confirm conversation"))), requestedAt = 1L, canSubmit = true,
    )

    private fun imageDraft(id: String) = AttachmentDraft(
        AttachmentDraftId(id), "assist-screen.png", "image/png", 1, "0".repeat(64), AttachmentState.VERIFIED,
    )

    @Test fun 普通远端异常不重发也不移除客户端() {
        assertSendFailure(attemptsExpected = 1, dropsExpected = 0) { RemoteException() }
    }

    @Test fun 已死亡的客户端立即移除且不重发() {
        assertSendFailure(attemptsExpected = 1, dropsExpected = 1) { DeadObjectException() }
    }

    @Test fun 两次超限只补发一次并保留客户端() {
        assertSendFailure(attemptsExpected = 2, dropsExpected = 0) { TransactionTooLargeException() }
    }

    private fun assertSendFailure(attemptsExpected: Int, dropsExpected: Int, failure: () -> RemoteException) {
        var attempts = 0
        var dropped = 0
        sendAssistantStateFrame(TOKEN, AssistantStateDto(sessionReady = true), emptyList(), null, send = {
            attempts++
            throw failure()
        }) { dropped++ }
        assertEquals(attemptsExpected, attempts)
        assertEquals(dropsExpected, dropped)
    }

    private fun Message.decodeStateFrame() = requireNotNull(decodeState(requireNotNull(data.getString("state"))))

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

    private companion object {
        const val TOKEN = "b3f3d35f-3138-4fb9-bf73-e8115d612859"
    }
}
