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
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun decodeAndCheck(message: Message): AssistantStateDto {
        val parcel = Parcel.obtain()
        return try {
            message.writeToParcel(parcel, 0)
            assertTrue("整帧实测 ${parcel.dataSize()} 字节", parcel.dataSize() <= AssistantStateFrames.MAX_MESSAGE_BYTES)
            assertEquals(TOKEN, message.data.getString("token"))
            requireNotNull(decodeState(requireNotNull(message.data.getString("state"))))
        } finally {
            parcel.recycle()
            message.recycle()
        }
    }

    private fun state() = AssistantStateDto(revision = 17L, connected = true, sessionId = "session",
        activeThread = "thread", generation = "RUNNING", questionNavigationEpoch = 2L)

    private fun entry(text: String) = TimelineEntry("live", "assistant", text, false, 2L, false, null, isStreaming = true)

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
