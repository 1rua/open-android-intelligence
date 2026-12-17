package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineReconciliationTest {
    private val thread = ConversationId("chat")
    private val question = listOf(MessagePart.Text("Question"))
    private val read = NativeExecutionStep("read", "start", "read", "{}")

    @Test fun `迟到的播报或无标记快照独立补证附件和工具但保留已确认的终答`() {
        val answer = reply("Answer", "turn", 2).copy(replyPhase = ReplyPhase.FINAL)
        val attachment = MessagePart.Attachment(AttachmentDraftId("photo"), "photo.png", "image/png")
        for (phase in listOf(ReplyPhase.PROGRESS, ReplyPhase.UNKNOWN)) {
            val snapshot = answer.copy(parts = listOf(MessagePart.Text("Progress"), attachment),
                executionSteps = listOf(read), historySequence = 9, replyPhase = phase)
            val updated = snapshot.retainingReplyEvidence(answer)
            assertEquals(answer.parts + attachment, updated.parts)
            assertEquals(listOf(read), updated.executionSteps)
            assertEquals(9L, updated.historySequence)
            assertEquals(ReplyPhase.FINAL, updated.replyPhase)
            val redacted = snapshot.copy(parts = listOf(attachment), hasHiddenBodyBlocks = true).retainingReplyEvidence(answer)
            assertEquals(listOf(attachment), redacted.parts)
            val late = snapshot.copy(parts = listOf(MessagePart.Text("Progress"))).retainingReplyEvidence(redacted)
            assertEquals(listOf(attachment), late.parts)
        }
    }

    @Test fun `流式终答接收无标记续文且显式终答仍能更新已确认正文`() {
        val partial = reply("First", "turn", 2).copy(replyPhase = ReplyPhase.FINAL, state = "STREAMING")
        val completed = partial.copy(parts = listOf(MessagePart.Text("First part")), replyPhase = ReplyPhase.UNKNOWN,
            state = "CONFIRMED").retainingReplyEvidence(partial)
        assertEquals(listOf(MessagePart.Text("First part")), completed.parts)
        assertEquals(ReplyPhase.FINAL, completed.replyPhase)
        val correction = completed.copy(parts = listOf(MessagePart.Text("Corrected")))
        assertEquals(correction, correction.retainingReplyEvidence(completed))
    }

    @Test fun `旧轮补页不能越过已有归档行拆散同轮实时增量`() {
        val first = reply("first", "current", 1).copy(historySequence = 10)
        val tail = reply("tail", "current", 2)
        val old = reply("old", "previous", 3).copy(historySequence = 2)
        val olderTail = reply("older-tail", "previous", 4).copy(historySequence = 7)
        val rows = listOf(first, tail, old, olderTail).inTimelineOrder()
        assertEquals(listOf("old", "older-tail", "first", "tail"), rows.map { it.id })
        assertEquals(rows, rows.inTimelineOrder())
    }

    @Test fun `纯文字播报在归档时保留提问前的位置及后续终答附件`() {
        val before = reply("progress", "live", 1).copy(replyPhase = ReplyPhase.PROGRESS, endsExecutionSegment = true)
        val answer = reply("result", "live", 2).copy(executionSteps = listOf(read))
        val attachment = MessagePart.Attachment(AttachmentDraftId("image"), "result.png", "image/png")
        val archive = listOf(
            archivedUser(1),
            before.saved(2),
            reply("tool", "saved", 3).copy(parts = emptyList(), executionSteps = listOf(read)).saved(3),
            answer.saved(4).copy(executionSteps = emptyList(), replyPhase = ReplyPhase.FINAL, parts = answer.parts + attachment),
        )
        val rows = mergeLocalSendAtoms(listOf(before, answer) + archive, listOf(atom("live")))
        assertEquals(listOf("live", "progress", "result"), rows.map { it.id })
        assertEquals(listOf(false, true, false), rows.map { it.endsExecutionSegment })
        assertEquals(listOf(read.stepId), rows.last().executionSteps.map { it.stepId })
        assertEquals(answer.parts + attachment, rows.last().parts)
        assertEquals(ReplyPhase.FINAL, rows.last().replyPhase)
    }

    @Test fun `同一历史边界下先后派发的相同输入分别对应各自归档`() {
        val one = reply("first", "a", 1)
        val two = reply("second", "b", 2)
        val archive = listOf(archivedUser(1), one.saved(2), archivedUser(5, "next"), two.saved(6, "next"))
        val rows = mergeLocalSendAtoms(listOf(one, two) + archive, listOf(atom("a"), atom("b")))
        assertEquals(listOf("a", "first", "b", "second"), rows.map { it.id })
        assertEquals(listOf(1L, 2L, 5L, 6L), rows.map { it.historySequence })
        val overlap = mergeLocalSendAtoms(rows + archive, listOf(atom("a"), atom("b")))
        assertEquals(rows, overlap)
    }

    @Test fun `多端出现同文同答或发送边界缺失时不猜测归属`() {
        val live = reply("same", "a", 1)
        val archive = listOf(archivedUser(1), live.saved(2), archivedUser(5, "next"), live.saved(6, "next"))
        val conflicts = mergeLocalSendAtoms(listOf(live) + archive, listOf(atom("a")))
        assertEquals(3, conflicts.count { it.sender == "user" })
        val unknown = mergeLocalSendAtoms(listOf(live) + archive.take(2), listOf(atom("a").copy(sentAfterSequence = null)))
        assertEquals(2, unknown.count { it.sender == "user" })
    }

    @Test fun `两次本机同文同答之间保留另一设备的真实插话`() {
        val first = reply("same", "a", 1)
        val second = first.copy(id = "same-again", generationId = "b")
        val archive = listOf(
            archivedUser(1), first.saved(2),
            archivedUser(3, "other").copy(parts = listOf(MessagePart.Text("Another question"))),
            reply("interruption", "other", 4).saved(4, "other"),
            archivedUser(5, "next"), second.saved(6, "next"),
        )
        val rows = mergeLocalSendAtoms(listOf(first, second) + archive, listOf(atom("a"), atom("b")))
        assertEquals(listOf("a", "same", "user-3", "archive-4", "b", "same-again"), rows.map { it.id })
    }

    @Test fun `聚合播报工具终答遇到只含七次工具的归档仍保留九次与终答附件`() {
        val tools = (1..9).map { read.copy(stepId = "call-$it") }
        val live = reply("progressanswer", "a", 1).copy(
            executionSteps = tools,
            timelineSteps = tools.mapIndexed { i, tool -> ExecutionTimelineStep.ToolCallStep(tool, 8, i) },
        )
        val attachment = MessagePart.Attachment(AttachmentDraftId("photo"), "photo.png", "image/png")
        val answer = reply("answer", "saved", 4)
        val archive = listOf(
            archivedUser(1), reply("progress", "saved", 2).saved(2),
            reply("calls", "saved", 3).copy(parts = emptyList(),
                executionSteps = tools.takeLast(7).map { it.copy(output = "ok") }).saved(3),
            answer.saved(4).copy(parts = answer.parts + attachment, replyPhase = ReplyPhase.FINAL),
        )
        val rows = mergeLocalSendAtoms(listOf(live) + archive, listOf(atom("a")))
        assertEquals(listOf("a", live.id), rows.map { it.id })
        assertEquals(live.parts + attachment, rows.last().parts)
        assertEquals(ReplyPhase.UNKNOWN, rows.last().replyPhase)
        assertEquals(tools.map { it.stepId }, rows.last().executionSteps.map { it.stepId })
        assertEquals(7, rows.last().executionSteps.count { it.output == "ok" })
    }

    private fun atom(turn: String) = LocalSendAtom(
        thread, ClientMessageId(turn), question, 100, messageId = turn, generationId = turn,
        status = AgentMessageStatus.COMPLETED, sentAfterSequence = -1L, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
    )

    private fun archivedUser(seq: Long, turn: String = "saved") = TimelineMessage(
        "user-$seq", "user", question, 10, conversationId = thread, generationId = turn,
        historySequence = seq, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun reply(text: String, turn: String, order: Long) = TimelineMessage(
        text, "assistant", listOf(MessagePart.Text(text)), order, conversationId = thread, generationId = turn,
        orderSequence = order, localPlaceholder = true, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun TimelineMessage.saved(seq: Long, turn: String = "saved") =
        copy(id = "archive-$seq", generationId = turn, historySequence = seq, localPlaceholder = false)
}
