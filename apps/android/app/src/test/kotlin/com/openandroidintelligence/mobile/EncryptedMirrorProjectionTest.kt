package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class EncryptedMirrorProjectionTest : EncryptedSendAtomFixture() {
    @Test fun `隐藏未受理气泡后重开仍可从发送日志单独取回待补存的附件`() = runBlocking {
        val file = MessagePart.Attachment(AttachmentDraftId("asset"), "样例.png", "image/png")
        val submission = atom("phone", "原稿").copy(parts = listOf(MessagePart.Text("原稿"), file),
            submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(submission))
        mirror.closeStore()
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        try {
            assertTrue(reopened.loadTimeline("conv_a")!!.messages.isEmpty())
            val reference = reopened.loadKnownMediaMessages().single()
            assertEquals(submission.clientMessageId, reference.clientMessageId)
            assertEquals(listOf(file), reference.parts)
            assertEquals(submission.parts, reopened.loadSendAtoms("conv_a").single().parts)
        } finally { reopened.closeStore() }
    }

    @Test fun `重开时 AGY 无用户回显的完成回执能合并实时与同轮归档`() = runBlocking {
        verifyNoLiveEchoAfterReopen("antigravity")
    }

    @Test fun `重开时 Pi 的无编号实时片段和数字归档只显示一轮`() = runBlocking {
        verifyNoLiveEchoAfterReopen("pi")
    }

    private suspend fun verifyNoLiveEchoAfterReopen(backend: String) {
        val sent = atom("send-request", "检查样例文件。").copy(messageId = "send-request", generationId = "host-turn",
            status = AgentMessageStatus.COMPLETED, submissionState = LocalSubmissionState.ACCEPTED,
            bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
        val live = row("remote-acp-stream:reply", "样例有一行。").copy(
            sender = "assistant", generationId = sent.generationId, state = "CONFIRMED",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, localPlaceholder = true, sentAfterSequence = -1)
        val user = row("$backend-history:fixture:2", "检查样例文件。").copy(
            historySequence = 2, timestamp = 0, generationId = "1", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val reply = live.copy(id = "$backend-history:fixture:3", historySequence = 3,
            timestamp = 0, generationId = "1", localPlaceholder = false)
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(sent))
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("实时回答", 1, 1, live))
        mirror.closeStore()

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        reopened.commitTimeline("conv_a", TimelinePage(listOf(user, reply), null), null)
        reopened.closeStore()
        val restored = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        try {
            val rows = requireNotNull(restored.loadTimeline("conv_a")).messages
            assertEquals(setOf(user.id, live.id), rows.map { it.id }.toSet())
            assertEquals(sent.clientMessageId, rows.single { it.sender == "user" }.clientMessageId)
            assertEquals(3L, rows.single { it.sender == "assistant" }.historySequence)
        } finally { restored.closeStore() }
    }

    @Test fun `重开镜像时本机未确认的旧用户占位不显示且同文的 Agent 记录仍在`() = runBlocking {
        val failure = ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, code = "TRANSPORT_CLOSED")
        val prepared = atom("from-phone", "相同输入").copy(bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
        val original = prepared.copy(submissionState = LocalSubmissionState.OUTCOME_UNKNOWN,
            submissionErrorCode = "REMOTE_SUBMISSION_OUTCOME_UNKNOWN", failure = failure)
        val placeholder = row("local_from-phone", "相同输入", "from-phone").copy(
            localPlaceholder = true, state = "PENDING", bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
        val known = row("agent-user", "相同输入", "from-desktop").copy(bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val answer = row("agent-answer", "真实回答").copy(sender = "assistant", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.commitTimeline("conv_a", TimelinePage(listOf(placeholder, known, answer), null), null)
        mirror.saveSendAtoms("conv_a", listOf(prepared))
        mirror.saveSendAtoms("conv_a", listOf(original))
        mirror.closeStore()

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        try {
            val visible = requireNotNull(reopened.loadTimeline("conv_a")).messages
            assertEquals(setOf(known.id, answer.id), visible.map { it.id }.toSet())
            val saved = reopened.loadSendAtoms("conv_a").single()
            assertEquals(original.clientMessageId, saved.clientMessageId)
            assertEquals(original.submissionErrorCode, saved.submissionErrorCode)
            assertEquals(failure, saved.failure)
        } finally { reopened.closeStore() }
    }

    @Test fun `外来请求号和到达序来源经过加密镜像重开后不丢失也不认领本机输入`() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val foreign = row("pi-history:session:4", "same").copy(historySequence = 4, generationId = "1",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, archiveRequestIds = setOf("other"))
        val live = row("answer", "done").copy(sender = "assistant", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            generationId = "1", orderSequence = 1, localOrderSource = "live", sentAfterSequence = 3)
        mirror.commitTimeline("conv_a", TimelinePage(listOf(foreign, live), null), null)
        mirror.closeStore()
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val rows = requireNotNull(reopened.loadTimeline("conv_a")).messages
        assertEquals(setOf("other"), rows.single { it.id == foreign.id }.archiveRequestIds)
        val answer = rows.single { it.id == "answer" }
        assertEquals("live", answer.localOrderSource)
        assertEquals(3L, answer.sentAfterSequence)
        val sent = atom("sent", "same").copy(status = AgentMessageStatus.COMPLETED,
            generationId = "request:sent", sentAfterSequence = -1)
        assertEquals(2, mergeLocalSendAtoms(rows, listOf(sent)).count { it.sender == "user" })
        reopened.closeStore()
    }

    @Test fun unmarkedCachedClientIdsAndRevisionsCannotProveBodyOrigin() = runBlocking {
        val original = "  <system-reminder>用户正在讨论这段标签</system-reminder>  "
        writeVersionOne(listOf(
            row("msg_cm_local", "旧镜像里的远端回声", "cm_local").copy(contentRevision = 15),
            row("msg_cm_foreign", "旧镜像里的未验证正文", "cm_foreign").copy(contentRevision = 18),
            row("msg_cm_batch", "正文不能由旧回声恢复", "cm_batch").copy(contentRevision = 20),
        ), submission = mapOf("text" to original, "ids" to emptyList<String>(),
            "revision" to 1, "conversationId" to "conv_a", "clientMessageId" to "cm_local"),
            batches = listOf(mapOf("batchId" to "batch_saved", "conversationId" to "conv_a",
                "members" to listOf(mapOf("id" to "cm_batch", "text" to "  批次原稿  ")))))

        EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).load()
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val page = reopened.loadTimeline("conv_a")!!

        assertEquals(mapOf("msg_cm_local" to listOf(MessagePart.Text(original)),
            "msg_cm_batch" to listOf(MessagePart.Text("  批次原稿  "))), page.messages.associate { it.id to it.parts })
        assertTrue(page.deletedMessageIds.isEmpty())
    }

    @Test fun readingAnUnmarkedTimelineDoesNotFenceOutNewlyVerifiedHistory() = runBlocking {
        val legacy = EncryptedDocuments(context,documentScope(),key)
        legacy.write("timeline:conv_a", Json.canonical(Json.of(mapOf("messages" to listOf(mapOf(
            "id" to "msg_cached", "sender" to "user", "state" to "CONFIRMED", "conversationId" to "conv_a",
            "parts" to listOf(mapOf("type" to "text", "text" to "旧的未验证正文")), "contentRevision" to 99L,
            "clientMessageId" to "host_assigned", "timestamp" to 1L,
        ))))).toByteArray())
        legacy.write("event-revision:conv_a:msg_cached", Json.canonical(Json.of(mapOf("revision" to 99L))).toByteArray())
        val mirror = EncryptedConversationMirror(context,accountScope,key,Dispatchers.Unconfined)
        assertTrue(mirror.loadTimeline("conv_a")!!.messages.isEmpty())
        assertEquals(listOf(MessagePart.Text("旧的未验证正文")), mirror.timeline("conv_a")!!.messages.single().parts)

        val verified = row("msg_cached", "新的已验证正文", "host_assigned").copy(
            contentRevision = 1L, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        )
        val retraction = mapOf(verified.id to 0L)
        val hidden = mirror.commitTimeline("conv_a", TimelinePage(emptyList(), null, projectionRetractions = retraction), null)
        assertEquals(retraction, hidden.projectionRetractions)
        val visible = mirror.commitTimeline("conv_a", TimelinePage(listOf(verified),null),null).messages.single()
        assertEquals(verified.parts, visible.parts)
        assertEquals(MessageBodyOrigin.REMOTE_VISIBLE, visible.bodyOrigin)

        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("delete", 2, verified.id, 2, verified.conversationId))
        val deleted = mirror.commitTimeline("conv_a", TimelinePage(listOf(verified), null, projectionRetractions = retraction), null)
        assertTrue(deleted.messages.isEmpty())
        assertTrue(deleted.projectionRetractions.isEmpty())
    }

    @Test fun remoteEchoAndProjectionRetractionKeepLocalOriginalAndAttachmentUntilExplicitDelete() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "  <system-reminder>本机原稿</system-reminder>  ").copy(
            bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
            parts = listOf(MessagePart.Text("  <system-reminder>本机原稿</system-reminder>  "),
                MessagePart.Attachment(AttachmentDraftId("att_one"), "原图.png", "image/png")),
        )
        mirror.saveSendAtoms("conv_a", listOf(original))
        val echo = row("msg_cm_one", "远端回声不能代替本机原稿", "cm_one").copy(
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 5,
        )
        assertEquals(original.parts, mirror.reconcileQuery("conv_a", original.clientMessageId, echo).parts)
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("回声", 6, 6, echo.copy(contentRevision = 6)))
        mirror.saveTimeline("conv_a", TimelinePage(listOf(echo.copy(contentRevision = 7)), null))
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("撤下投影", 9, "msg_cm_one", 9,
            original.conversationId, projectionOnly = true))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val restored = reopened.loadSendAtoms("conv_a").single()
        assertEquals("msg_cm_one", restored.messageId)
        assertEquals(MessageBodyOrigin.LOCAL_SUBMISSION, restored.bodyOrigin)
        assertEquals(original.parts, restored.parts)
        assertFalse(restored.isDeleted)
        assertEquals(original.parts, reopened.loadTimeline("conv_a")!!.messages.single().parts)
        assertTrue(reopened.deletedMediaIds("conv_a", "msg_cm_one").isEmpty())

        reopened.apply(VerifiedConversationEvent.TimelineTombstoned("真正删除", 8, "msg_cm_one", 8, original.conversationId))
        assertTrue(reopened.loadSendAtoms("conv_a").single().isDeleted)
        assertEquals(listOf("att_one"), reopened.deletedMediaIds("conv_a", "msg_cm_one"))
        assertTrue(reopened.loadTimeline("conv_a")!!.messages.isEmpty())
    }

    @Test fun projectionRetractionHidesRemoteRowAcrossReopenAndKeepsItsEncryptedParts() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val draft = row("assistant_draft", "目前已接收的正文").copy(sender = "assistant", localPlaceholder = true,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, parts = listOf(MessagePart.Text("目前已接收的正文"),
                MessagePart.Attachment(AttachmentDraftId("att_draft"), "附件.png", "image/png")))
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("草稿", 1, 1, draft))
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("停止显示", 3, draft.id, 3, draft.conversationId,
            projectionOnly = true))

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        reopened.apply(VerifiedConversationEvent.TimelineUpsert("晚到的旧草稿", 2, 2,
            draft.copy(parts = listOf(MessagePart.Text("过期正文")))))
        assertTrue(reopened.loadTimeline("conv_a")!!.messages.isEmpty())
        assertTrue(reopened.loadTimeline("conv_a")!!.deletedMessageIds.isEmpty())
        assertEquals(draft.parts, reopened.timeline("conv_a")!!.messages.single().parts)
        assertTrue(reopened.deletedMediaIds("conv_a", draft.id).isEmpty())

        reopened.apply(VerifiedConversationEvent.TimelineUpsert("新正文", 4, 4, draft.copy(localPlaceholder = false)))
        assertEquals(draft.parts, reopened.loadTimeline("conv_a")!!.messages.single().parts)
    }

    @Test fun paginatedSnapshotRetractionsReachReadersAndLeaveArchivedRowsIntact() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val draft = row("assistant_draft", "缓存的流式正文").copy(sender = "assistant", state = "STREAMING",
            localPlaceholder = true, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 1L)
        val current = draft.copy(id = "assistant_current", localPlaceholder = false, state = "CONFIRMED", contentRevision = 4L)
        mirror.saveTimeline("conv_a", TimelinePage(listOf(draft, current), null))
        val retractions = mapOf(draft.id to 2L, current.id to 3L, "unpersisted_draft" to 2L)
        val secondPage = TimelinePage(emptyList(), null, 5L, projectionRetractions = retractions)
        val host = Host().apply { pages = mutableListOf(secondPage) }
        val repository = MirroredConversationRepository(host, mirror)
        assertEquals(retractions, repository.timeline("conv_a", PageRequest(cursor = "next")).projectionRetractions)
        host.pages = mutableListOf(TimelinePage(emptyList(), "next", 5L), secondPage)

        val merged = repository.timeline("conv_a", PageRequest())
        val expected = retractions - current.id
        assertEquals(expected, merged.projectionRetractions)
        assertEquals(listOf(current.id), merged.messages.map { it.id })
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertEquals(expected, reopened.loadTimeline("conv_a")!!.projectionRetractions)
        assertEquals(draft.parts, reopened.timeline("conv_a")!!.messages.single { it.id == draft.id }.parts)
        assertTrue(reopened.loadTimeline("conv_a")!!.deletedMessageIds.isEmpty())
    }

    @Test fun onlyTheCurrentRemoteSourceCanRevalidateARetractedBodyAfterItsRevisionRestarts() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val draft = row("assistant_draft", "重连前正文").copy(sender = "assistant",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 100L)
        val otherDraft = draft.copy(id = "assistant_live")
        val deleted = draft.copy(id = "assistant_deleted")
        val snapshotDeleted = draft.copy(id = "assistant_snapshot_deleted")
        mirror.commitTimeline("conv_a", TimelinePage(listOf(draft, otherDraft, deleted, snapshotDeleted), null), null)
        val hidden = TimelinePage(emptyList(), null, deletedMessageIds = setOf(snapshotDeleted.id),
            projectionRetractions = mapOf(draft.id to 101L, otherDraft.id to 101L))
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("delete", 1L, deleted.id, 101L, deleted.conversationId))
        assertTrue(mirror.commitTimeline("conv_a", hidden, null).messages.isEmpty())
        val oldSource = mirror.openRemoteProjectionSource()
        assertEquals(102L, oldSource())

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val currentSource = reopened.openRemoteProjectionSource()
        val latestRevision = currentSource()
        val latest = draft.copy(parts = listOf(MessagePart.Text("新连接确认的正文")), contentRevision = latestRevision)
        val refreshed = reopened.commitTimeline("conv_a", TimelinePage(listOf(latest, deleted.copy(contentRevision = latestRevision),
            snapshotDeleted.copy(contentRevision = latestRevision)), null), null)
        assertEquals(listOf(latest), refreshed.messages)
        assertTrue(snapshotDeleted.id in refreshed.deletedMessageIds)

        val liveRevision = currentSource()
        val live = latest.copy(id = otherDraft.id, contentRevision = liveRevision)
        val update = VerifiedConversationEvent.TimelineUpsert("new-live", 10L, liveRevision, live)
        reopened.commitNativeEvents(listOf(update))
        assertEquals(update, reopened.projectEvent(update))
        val resurrect = update.copy(message = deleted.copy(contentRevision = liveRevision))
        reopened.commitNativeEvents(listOf(resurrect))
        assertNull(reopened.projectEvent(resurrect))

        val hiddenRevision = currentSource()
        reopened.commitTimeline("conv_a", TimelinePage(emptyList(), null, projectionRetractions = mapOf(draft.id to hiddenRevision)), null)
        val delayedRevision = oldSource()
        val delayed = update.copy(eventId = "late-old", revision = delayedRevision, message = draft.copy(contentRevision = delayedRevision))
        reopened.commitNativeEvents(listOf(delayed))
        assertNull(reopened.projectEvent(delayed))
        val afterLatePage = reopened.commitTimeline("conv_a", TimelinePage(listOf(delayed.message,latest), null), null)
        assertEquals(mapOf(draft.id to hiddenRevision), afterLatePage.projectionRetractions)
        assertEquals(listOf(live.id), afterLatePage.messages.map { it.id })
    }

    @Test fun sourceIncompleteRefreshKeepsVerifiedBodyFromDiskUntilAnExplicitReplacement() = runBlocking {
        val thought = ExecutionTimelineStep.ThinkingStep("reasoning", "此前已验证的思考", bodyOffset = 3)
        val verified = archiveVerifiedAssistant(thought)

        val image = MessagePart.Attachment(AttachmentDraftId("att_verified"), "图片.png", "image/png")
        val tool = NativeExecutionStep("call", "evt_tool", "read", "{}", "结果", NativeExecutionStatus.COMPLETED, 11L)
        val nextTool = tool.copy(stepId = "next_call", eventId = "evt_next_tool")
        val incomplete = verified.copy(parts = listOf(image), reasoning = emptyList(), contentRevision = 11L,
            executionSteps = listOf(tool, nextTool), timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(tool),
                ExecutionTimelineStep.ToolCallStep(nextTool, orderIndex = 1)),
            hasUnverifiedBody = true)
        assertEquals(incomplete, incomplete.retainingVerifiedBody(verified.copy(conversationId = ConversationId("conv_b"))))
        assertEquals(incomplete, incomplete.retainingVerifiedBody(verified.copy(state = "DELETED")))
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val merged = mirror.commitTimeline("conv_a", TimelinePage(listOf(incomplete), null), null).messages.single()
        assertEquals(verified.parts + image, merged.parts)
        assertEquals(verified.reasoning, merged.reasoning)
        assertEquals(listOf(tool, nextTool), merged.executionSteps)
        assertEquals(thought, merged.timelineSteps.first())
        assertEquals(ExecutionTimelineStep.ToolCallStep(tool, bodyOffset = 3, orderIndex = 1), merged.timelineSteps[1])

        val live = VerifiedConversationEvent.TimelineUpsert("incomplete-live", 12L, 12L, incomplete.copy(contentRevision = 12L))
        mirror.apply(live)
        assertEquals(merged.parts, (mirror.projectEvent(live) as VerifiedConversationEvent.TimelineUpsert).message.parts)
        val archived = mirror.timeline("conv_a")!!.messages.single()
        assertEquals(merged.parts, archived.parts)
        assertTrue(archived.hasUnverifiedBody)

        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("hide", 13L, verified.id, 13L, verified.conversationId,
            projectionOnly = true))
        val refreshed = mirror.commitTimeline("conv_a", TimelinePage(listOf(incomplete.copy(contentRevision = 14L)), null), null)
        assertTrue(refreshed.messages.isEmpty())
        assertEquals(mapOf(verified.id to 13L), refreshed.projectionRetractions)
        val afterHide = live.copy(eventId = "after-hide", revision = 15L, message = incomplete.copy(contentRevision = 15L))
        mirror.apply(afterHide)
        assertNull(mirror.projectEvent(afterHide))
        val pagedHost = Host().apply { rows = listOf(afterHide.message.retainingVerifiedBody(archived)) }
        assertTrue(MirroredConversationRepository(pagedHost, mirror).timeline("conv_a", PageRequest(cursor = "next")).messages.isEmpty())
        assertEquals(merged.parts, mirror.timeline("conv_a")!!.messages.single().parts)

        val replacement = incomplete.copy(parts = listOf(MessagePart.Text("有明确来源的新正文")), contentRevision = 16L,
            hasUnverifiedBody = false)
        assertEquals(replacement.parts, mirror.commitTimeline("conv_a", TimelinePage(listOf(replacement), null), null).messages.single().parts)
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("delete", 17L, verified.id, 17L, verified.conversationId))
        assertTrue(mirror.commitTimeline("conv_a", TimelinePage(listOf(incomplete.copy(contentRevision = 18L)), null), null).messages.isEmpty())
        assertTrue(mirror.timeline("conv_a")!!.messages.isEmpty())
    }

    private fun archiveVerifiedAssistant(thought: ExecutionTimelineStep.ThinkingStep): TimelineMessage {
        val archivedImage = MessagePart.Attachment(AttachmentDraftId("att_old"), "旧图.png", "image/png")
        val pendingTool = NativeExecutionStep("call", "evt_running", "read", "{}", status = NativeExecutionStatus.RUNNING, revision = 10L)
        val verified = row("assistant_verified", "此前已验证的回答").copy(sender = "assistant",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 10L,
            executionSteps = listOf(pendingTool),
            reasoning = listOf(MessageReasoning(thought.stepId, thought.text, thought.bodyOffset, true)),
            timelineSteps = listOf(thought, ExecutionTimelineStep.ToolCallStep(pendingTool, bodyOffset = 3, orderIndex = 1)))
            .let { it.copy(parts = it.parts + archivedImage) }
        EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).let { mirror ->
            mirror.saveTimeline("conv_a", TimelinePage(listOf(verified), null))
            mirror.closeNativeStore()
        }
        return verified
    }

    @Test fun anIncompletePageCannotLiftARetractionInTheSameHistoryRead() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val verified = row("assistant_verified", "此前已验证的回答").copy(sender = "assistant",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 10L)
        mirror.saveTimeline("conv_a", TimelinePage(listOf(verified), null))
        val incomplete = verified.copy(parts = listOf(MessagePart.Attachment(AttachmentDraftId("att_verified"))),
            contentRevision = 12L, hasUnverifiedBody = true)
        val retractions = mapOf(verified.id to 11L)
        val host = Host().apply { pages = mutableListOf(
            TimelinePage(emptyList(), "next", 1L, projectionRetractions = retractions),
            TimelinePage(listOf(incomplete), null, 1L),
        ) }

        val refreshed = MirroredConversationRepository(host, mirror).timeline("conv_a", PageRequest())

        assertTrue(refreshed.messages.isEmpty())
        assertEquals(retractions, refreshed.projectionRetractions)
        assertEquals(verified.parts, mirror.timeline("conv_a")!!.messages.single().parts)
    }

    @Test fun lateRetractionUsesTheVerifiedBodyRevisionAfterNewerMediaAndReopen() = runBlocking {
        val verified = row("assistant_verified", "已验证正文").copy(sender = "assistant",
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = 10L)
        val image = MessagePart.Attachment(AttachmentDraftId("att_new"), "新图.png", "image/png")
        val media = verified.copy(parts = listOf(image), contentRevision = 12L, hasUnverifiedBody = true)
        val liveMedia = VerifiedConversationEvent.TimelineUpsert("new-media", 12L, 12L, media)
        EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).let { mirror ->
            mirror.saveTimeline("conv_a", TimelinePage(listOf(verified), null))
            mirror.apply(liveMedia)
            assertEquals(verified.parts + image, mirror.loadTimeline("conv_a")!!.messages.single().parts)
            mirror.closeNativeStore()
        }

        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val archived = mirror.timeline("conv_a")!!.messages.single()
        assertEquals(12L, archived.contentRevision)
        assertEquals(10L, archived.verifiedBodyRevision)
        val retract = VerifiedConversationEvent.TimelineTombstoned("late-hide", 11L, verified.id, 11L,
            verified.conversationId, projectionOnly = true)
        val repository = MirroredConversationRepository(Host(listOf(retract)), mirror)
        assertEquals(listOf(retract), repository.observeEvents(accountScope).toList())

        val hidden = mirror.loadTimeline("conv_a")!!
        assertEquals(mapOf(verified.id to 11L), hidden.projectionRetractions)
        assertEquals(hidden.projectionRetractions, mirror.mergeTimeline("conv_a", TimelinePage(emptyList(), null)).projectionRetractions)
        assertTrue(hidden.messages.isEmpty())
        assertTrue(hidden.deletedMessageIds.isEmpty())
        assertTrue(mirror.deletedMediaIds("conv_a",verified.id).isEmpty())
        assertEquals(archived, mirror.timeline("conv_a")!!.messages.single())
        assertNull(mirror.projectEvent(liveMedia))

        val next = verified.copy(parts = listOf(MessagePart.Text("较新的已验证正文")), contentRevision = 13L)
        val shown = mirror.commitTimeline("conv_a", TimelinePage(listOf(next), null), null)
        assertEquals(next.parts, shown.messages.single().parts)
        assertTrue(shown.projectionRetractions.isEmpty())
        assertNull(mirror.projectEvent(retract))
    }
}
