package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.AssistantQuestionCommand
import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.assistant.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 助理桥接 v2 发布的纯投影规则；跨进程帧本身由集成环境验证。 */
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

}
