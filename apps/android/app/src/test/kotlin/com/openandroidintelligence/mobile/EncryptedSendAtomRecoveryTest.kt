package com.openandroidintelligence.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.plugins.EncryptedDocuments
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EncryptedSendAtomRecoveryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 11 }, "AES")
        override fun delete() = Unit
    }
    private val accountScope = ConversationScope("profile_atoms", "https://gateway.example", "acct_atoms", "install_atoms")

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

    @Test fun explicitNewerMessageContentVersionUpdatesTheJournalAndRejectsAnOlderPage() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a",listOf(atom("cm_one","旧的可读原文").accepted("msg_cm_one").copy(contentRevision=1)))
        val host=Host().apply { rows=listOf(row("msg_cm_one","宿主明确编辑的新原文","cm_one").copy(contentRevision=2,
            parts=listOf(MessagePart.Text("宿主明确编辑的新原文"),MessagePart.Attachment(AttachmentDraftId("att_edited"),"新原图.png","image/png")))) }
        val repository=MirroredConversationRepository(host,mirror)
        val current=repository.timeline("conv_a",PageRequest()).messages.single()
        assertEquals("宿主明确编辑的新原文",(current.parts.first() as MessagePart.Text).value)
        assertEquals(2L,mirror.loadSendAtoms("conv_a").single().contentRevision)
        host.rows=listOf(row("msg_cm_one","晚到的旧页","cm_one").copy(contentRevision=1))
        assertEquals(current.parts,repository.timeline("conv_a",PageRequest()).messages.single().parts)
        val reopened=EncryptedConversationMirror(context,accountScope,key,Dispatchers.Unconfined)
        assertEquals(current.parts,MirroredConversationRepository(Host(),reopened).timeline("conv_a",PageRequest()).messages.single().parts)
    }

    @Test fun explicitEmptyContentVersionClearsTheBodyWithoutInventingDeletion() = runBlocking {
        val mirror=EncryptedConversationMirror(context,accountScope,key,Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a",listOf(atom("cm_one","被明确清空的正文").accepted("msg_cm_one").copy(contentRevision=1)))
        val updated=mirror.reconcileQuery("conv_a",ClientMessageId("cm_one"),row("msg_cm_one","","cm_one")
            .copy(parts=emptyList(),contentRevision=2))
        assertTrue(updated.parts.isEmpty())
        assertFalse(mirror.loadSendAtoms("conv_a").single().isDeleted)
        assertEquals(2L,mirror.loadSendAtoms("conv_a").single().contentRevision)
    }

    @Test fun explicitDeletedHostSnapshotDoesNotRestoreTheLocalMessageOrCompletedStatus() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "宿主明确删除的原始正文").accepted("msg_cm_one").copy(parts = listOf(
            MessagePart.Text("宿主明确删除的原始正文"),
            MessagePart.Attachment(AttachmentDraftId("att_one"), "原始图片.png", "image/png"),
        ))
        mirror.saveSendAtoms("conv_a", listOf(original))
        mirror.apply(status("evt_complete", "cm_one", AgentMessageStatus.COMPLETED, 8))
        val host = Host().apply { rows = listOf(row("msg_cm_one", "", "cm_one").copy(parts = emptyList(), state = "DELETED")) }

        val visible = MirroredConversationRepository(host, mirror).timeline("conv_a", PageRequest())

        assertTrue("明确删除的宿主行不能被本地正文或完成状态复活", visible.messages.isEmpty())
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertTrue("删除后不能在 journal 中保留隐藏正文与附件", reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertEquals(setOf("att_one"), reopened.deletedMediaIds("conv_a", "msg_cm_one").toSet())
        assertEquals("分页摘要不能伪装成内容修订", -1L, reopened.loadSendAtoms("conv_a").single().contentRevision)
        assertTrue(MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.isEmpty())
    }

    @Test fun displayedUserAndAssistantDeletionClearsTheWorkbenchAndSurvivesReopen() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "已显示的用户消息").accepted("msg_cm_one")
        mirror.saveSendAtoms("conv_a", listOf(original))
        val host = Host().apply { rows = listOf(row("msg_cm_one", "已显示的用户消息", "cm_one"),
            row("assistant_one", "已显示的助手回复").copy(sender = "assistant")) }
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), host, mirror)
        try {
            awaitLaunchedWork(job) { controller.openThread("conv_a") }
            awaitReadyThread(controller, "conv_a")
            assertEquals(2, (controller.state.value.timeline as Loadable.Ready).value.size)
            controller.editDraft("删除历史时保留当前草稿")
            host.rows = host.rows.map { it.copy(parts = emptyList(), state = "DELETED") }
            awaitLaunchedWork(job) { controller.onForegrounded() }
            awaitReadyThread(controller, "conv_a")

            assertTrue("正在显示的用户与助手旧缓存必须遵守明确删除", (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().isEmpty())
            assertEquals("删除历史时保留当前草稿", controller.state.value.draft)
        } finally {
            controller.closeAndAwait(); job.cancel()
        }

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val restartJob = SupervisorJob()
        val restarted = controller(CoroutineScope(coroutineContext + restartJob), Host(), reopened)
        try {
            awaitLaunchedWork(restartJob) { restarted.openThread("conv_a") }
            awaitReadyThread(restarted, "conv_a")
            assertTrue((restarted.state.value.timeline as? Loadable.Ready)?.value.orEmpty().isEmpty())
            assertEquals("删除历史时保留当前草稿", restarted.state.value.draft)
        } finally {
            restarted.closeAndAwait(); restartJob.cancel()
        }
    }

    @Test fun deletedMemberInFrozenBatchIsNotResubmittedOrShownAsRecoverable() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val frozen = SavedBatch("cb_frozen", "conv_a", listOf(OutgoingMessage(ClientMessageId("cm_one"), "已删除的冻结提交正文")))
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "已删除的冻结提交正文").copy(
            batchId = "cb_frozen", submissionState = LocalSubmissionState.OUTCOME_UNKNOWN,
        )))
        mirror.save(WorkbenchCheckpoint(emptyList(), "conv_a", "会话", emptyList(), emptyMap(), "独立的新草稿", 3,
            emptyList(), null, emptySet(), emptySet(), listOf(frozen)))
        mirror.saveTimeline("conv_a", TimelinePage(listOf(row("msg_cm_one", "", "cm_one").copy(parts = emptyList(), state = "DELETED")), null))
        val host = Host()
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), host, mirror)
        try {
            awaitReadyThread(controller, "conv_a")
            awaitLaunchedWork(job) { controller.retryPendingSubmissions() }

            assertEquals("已删除的批次成员不能因查询空结果而重复提交", 0, host.submissionCount)
            assertFalse(controller.state.value.hasRecoverableSubmissions)
            assertTrue(userTexts(controller).isEmpty())
            assertEquals("独立的新草稿", controller.state.value.draft)
        } finally {
            controller.closeAndAwait(); job.cancel()
        }
    }

    @Test fun snapshotDeletionSurvivesLateUpsertsStatusReceiptEmptyBaselineAndAssistantReopen() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "迟到回执不得补回原文")
        mirror.saveSendAtoms("conv_a", listOf(original))
        mirror.saveTimeline("conv_a", TimelinePage(listOf(
            row("msg_cm_one", "", "cm_one").copy(parts = emptyList(), state = "DELETED"),
            row("assistant_one", "").copy(sender = "assistant", parts = emptyList(), state = "DELETED"),
        ), null, Long.MAX_VALUE))
        val late = listOf(
            VerifiedConversationEvent.TimelineUpsert("evt_late_user", 900, 900, row("msg_cm_one", "迟到的用户旧内容", "cm_one")),
            VerifiedConversationEvent.TimelineUpsert("evt_late_assistant", 901, 901, row("assistant_one", "迟到的助手旧内容").copy(sender = "assistant")),
            status("evt_late_status", "cm_one", AgentMessageStatus.COMPLETED, 999),
        )
        val projected = MirroredConversationRepository(Host(late), mirror).observeEvents(accountScope).toList()
        assertTrue(projected.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().all { it.message.isDeleted && it.message.parts.isEmpty() })
        mirror.saveSendAtoms("conv_a", listOf(original.accepted("msg_cm_one")))
        mirror.installBaseline(emptyList(), mapOf("conv_a" to TimelinePage(emptyList(), null, 1)), "evt_empty_baseline")
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        reopened.finishBaselineRecovery()
        val durable = reopened.loadSendAtoms("conv_a").single()
        assertTrue(durable.snapshotDeleted)
        assertTrue(durable.parts.isEmpty())
        assertEquals(-1L, durable.contentRevision)
        assertEquals(AgentMessageStatus.COMPLETED, durable.status)
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), Host(late), reopened)
        try {
            awaitLaunchedWork(job) { controller.openThread("conv_a") }
            awaitReadyThread(controller, "conv_a")
            assertTrue((controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().isEmpty())
            awaitLaunchedWork(job) { controller.retryPendingSubmissions() }
            assertFalse(controller.state.value.hasRecoverableSubmissions)
        } finally {
            controller.closeAndAwait(); job.cancel()
        }
    }

    @Test fun mixedDeletedFrozenBatchKeepsAllIdentitiesAndOnlyQueriesRemainingUnknownMembers() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val members = listOf(OutgoingMessage(ClientMessageId("cm_deleted"), "已删除成员的原稿"),
            OutgoingMessage(ClientMessageId("cm_unknown"), "仍未知成员的原稿"))
        mirror.saveSendAtoms("conv_a", members.map { atom(it.clientMessageId.value, it.text).copy(
            batchId = "cb_original", submissionState = LocalSubmissionState.OUTCOME_UNKNOWN,
        ) })
        mirror.save(WorkbenchCheckpoint(emptyList(), "conv_a", "会话", emptyList(), emptyMap(), "独立草稿", 7,
            emptyList(), null, emptySet(), emptySet(), listOf(SavedBatch("cb_original", "conv_a", members))))
        mirror.saveTimeline("conv_a", TimelinePage(listOf(row("msg_cm_deleted", "", "cm_deleted").copy(parts = emptyList(), state = "DELETED")), null))
        val host = Host()
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), host, mirror)
        try {
            awaitReadyThread(controller, "conv_a")
            awaitLaunchedWork(job) { controller.retryPendingSubmissions() }
            controller.flushPendingPersistence()
            assertEquals(0, host.submissionCount)
            assertEquals(listOf(ClientMessageId("cm_unknown")), host.queryIds)
            assertTrue(controller.state.value.hasRecoverableSubmissions)
            assertTrue(controller.state.value.notice?.contains("禁止重发") == true)
            assertEquals(listOf("仍未知成员的原稿"), userTexts(controller))
            assertEquals("独立草稿", controller.state.value.draft)
            val restored = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
            val frozen = restored.load()!!.batches.single()
            assertEquals("cb_original", frozen.batchId)
            assertEquals(members.map { it.clientMessageId }, frozen.messages.map { it.clientMessageId })
            assertEquals("", frozen.messages.first().text)
            assertEquals("仍未知成员的原稿", frozen.messages.last().text)
            assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, restored.loadSendAtoms("conv_a").single { it.clientMessageId.value == "cm_unknown" }.submissionState)
        } finally {
            controller.closeAndAwait(); job.cancel()
        }
    }

    @Test fun higherContentRevisionStillRestoresAnOrdinaryRevisionedTombstone() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "删除之前").accepted("msg_cm_one")))
        val events = listOf(
            VerifiedConversationEvent.TimelineTombstoned("evt_revision_delete", 7, "msg_cm_one", 7, ConversationId("conv_a")),
            VerifiedConversationEvent.TimelineUpsert("evt_revision_restore", 8, 8, row("msg_cm_one", "更高修订的远端正文", "cm_one")),
        )
        MirroredConversationRepository(Host(events), mirror).observeEvents(accountScope).toList()
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val atom = reopened.loadSendAtoms("conv_a").single()
        assertFalse(atom.snapshotDeleted)
        assertNull(atom.tombstoneRevision)
        assertEquals(8L, atom.contentRevision)
        assertEquals("更高修订的远端正文", (MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.single().parts.single() as MessagePart.Text).value)
    }

    @Test fun versionOneMigrationHidesUnverifiedHistoryAndPreservesDraftAndExplicitDeletion() = runBlocking {
        val deleted = row("msg_cm_one", "已删除的旧版正文").copy(state = "DELETED")
        writeVersionOne(listOf(deleted, row("msg_legacy", "仍可读的旧版消息")), null)
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "已删除的旧版正文").accepted("msg_cm_one")))
        val loaded = mirror.load()!!
        assertEquals("保留的草稿", loaded.draft)
        assertTrue(loaded.messages.isEmpty())
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertTrue(reopened.loadSendAtoms("conv_a").single().snapshotDeleted)
        assertTrue(reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertTrue(reopened.loadTimeline("conv_a")!!.messages.isEmpty())
        val host = Host().apply {
            rows = listOf(row("msg_legacy", "重新验证的历史消息").copy(bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE))
        }
        val visible = MirroredConversationRepository(host, reopened).timeline("conv_a", PageRequest()).messages.single()
        assertEquals("msg_legacy", visible.id)
        assertEquals(listOf(MessagePart.Text("重新验证的历史消息")), visible.parts)
    }

    @Test fun completedPaginationKeepsExplicitDeletionIdentitiesAndDiscardsAnExpiredAttempt() = runBlocking {
        val deleted = row("msg_deleted", "").copy(parts = emptyList(), state = "DELETED")
        val completed = Host().apply { pages = mutableListOf(TimelinePage(listOf(deleted), "next", 10),
            TimelinePage(listOf(row("assistant_one", "正常回复").copy(sender = "assistant")), null, 10)) }.completeTimeline("conv_a")
        assertEquals(setOf("msg_deleted"), completed.deletedMessageIds)
        assertEquals(10L, completed.snapshotRevision)
        assertEquals(2, completed.messages.size)

        val restarted = Host().apply { pages = mutableListOf(
            TimelinePage(listOf(deleted), "next", 10), TimelinePage(emptyList(), null, 11),
            TimelinePage(listOf(row("msg_current", "最新快照")), "next", 12), TimelinePage(emptyList(), null, 12),
        ) }.completeTimeline("conv_a")
        assertTrue("过期分页中的删除事实不能混入尚未接受的另一代快照", restarted.deletedMessageIds.isEmpty())
        assertEquals(listOf("msg_current"), restarted.messages.map { it.id })
        assertEquals(12L, restarted.snapshotRevision)
    }

    @Test fun explicitEmptyRemoteEditDoesNotRestoreThePreviousLocalText() {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "必须被远端编辑清空的正文").accepted("msg_cm_one")
        mirror.saveSendAtoms("conv_a", listOf(original))
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("evt_empty_edit", 2, 2,
            row("msg_cm_one", "", "cm_one").copy(parts = emptyList())))
        mirror.saveSendAtoms("conv_a", listOf(original))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertTrue("明确的空内容编辑不能回退旧正文", reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertTrue(reopened.mergeTimeline("conv_a", TimelinePage(emptyList(), null)).messages.single().parts.isEmpty())
    }

    @Test fun olderNonEmptyHostSnapshotCannotRestoreTextAfterConfirmedEmptyEdit() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "编辑前的正文").accepted("msg_cm_one")))
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("evt_confirmed_empty", 4, 4,
            row("msg_cm_one", "", "cm_one").copy(parts = emptyList())))

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val host = Host().apply { rows = listOf(row("msg_cm_one", "过期快照仍含旧正文", "cm_one")) }
        val visible = MirroredConversationRepository(host, reopened).timeline("conv_a", PageRequest()).messages.single()

        assertTrue("明确编辑为空之后，较旧的非空远端快照不能重新显示旧正文", visible.parts.isEmpty())
        assertEquals(4L, reopened.loadSendAtoms("conv_a").single().contentRevision)
    }

    @Test fun olderNonEmptyHostSnapshotCannotOverwriteConfirmedEditedText() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "编辑前的正文").accepted("msg_cm_one")))
        mirror.apply(VerifiedConversationEvent.TimelineUpsert("evt_confirmed_edit", 4, 4,
            row("msg_cm_one", "远端已确认的新正文", "cm_one")))

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val host = Host().apply { rows = listOf(row("msg_cm_one", "过期快照仍含旧正文", "cm_one")) }
        val visible = MirroredConversationRepository(host, reopened).timeline("conv_a", PageRequest()).messages.single()

        assertEquals("远端已确认的新正文", (visible.parts.single() as MessagePart.Text).value)
        assertEquals(4L, reopened.loadSendAtoms("conv_a").single().contentRevision)
    }

    @Test fun tombstoneRevisionWriteFailureCanReplayWithoutLosingDeletedAttachmentIds() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val localParts = listOf(MessagePart.Text("删除前的本地正文"),
            MessagePart.Attachment(AttachmentDraftId("att_local"), "本地附件.txt", "text/plain"))
        val remoteParts = listOf(MessagePart.Text("删除前的远端正文"),
            MessagePart.Attachment(AttachmentDraftId("att_remote"), "远端附件.txt", "text/plain"))
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "").accepted("msg_cm_one").copy(parts = localParts)))
        mirror.saveTimeline("conv_a", TimelinePage(listOf(row("msg_cm_one", "", "cm_one").copy(parts = remoteParts)), null))
        failRecordWrites("event-revision")
        val event = VerifiedConversationEvent.TimelineTombstoned("evt_deleted_with_media", 1000,
            "msg_cm_one", 9, ConversationId("conv_a"))
        val host = Host(listOf(event))
        val firstAttempt = MirroredConversationRepository(host, mirror)

        assertTrue(runCatching { firstAttempt.observeEvents(accountScope).toList() }.exceptionOrNull() is IOException)
        assertEquals("evt_before", host.cursor)
        allowRecordWrites()

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        MirroredConversationRepository(host, reopened).observeEvents(accountScope).toList()
        assertEquals("evt_deleted_with_media", host.cursor)
        assertEquals("删除事件写入中断后，重放仍须保留全部待清理附件身份",
            setOf("att_local", "att_remote"), reopened.deletedMediaIds("conv_a", "msg_cm_one").toSet())
        assertTrue(reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertTrue(reopened.timeline("conv_a")!!.messages.isEmpty())
    }

    @Test fun controllerKeepsBothSendsAcrossThreadSwitchAndEncryptedMirrorReopenWithEmptyHostHistory() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val host = Host()
        val job = SupervisorJob()
        val controller = controller(CoroutineScope(coroutineContext + job), host, mirror)
        try {
            controller.openThread("conv_a")
            awaitReadyThread(controller, "conv_a")
            listOf("等待回复的第一条", "等待回复的第二条").forEach { text ->
                controller.editDraft(text)
                assertTrue(controller.state.value.canSend)
                controller.sendDraft()
                // The repository also uses Dispatchers.IO: yield does not wait for a durable send.
                withTimeout(5_000) {
                    controller.state.first { state ->
                        state.draft.isEmpty() && state.composer == ComposerState.EDITING &&
                            state.pendingBatch.isEmpty() &&
                            (state.timeline as? Loadable.Ready)?.value?.none { it.pendingAcceptance } == true
                    }
                }
            }
            assertEquals(2, host.submissionCount)
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(controller))
            controller.openThread("conv_b")
            awaitReadyThread(controller, "conv_b")
            assertTrue(userTexts(controller).isEmpty())
            controller.openThread("conv_a")
            awaitReadyThread(controller, "conv_a")
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(controller))
        } finally {
            controller.closeAndAwait()
            job.cancel()
        }

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val restartJob = SupervisorJob()
        val restarted = controller(CoroutineScope(coroutineContext + restartJob), host, reopened)
        try {
            restarted.openThread("conv_a")
            awaitReadyThread(restarted, "conv_a")
            assertEquals(listOf("等待回复的第一条", "等待回复的第二条"), userTexts(restarted))
            assertEquals(2, reopened.loadSendAtoms("conv_a").size)
            assertTrue("远端基线不能写入本地发送副本", reopened.timeline("conv_a")!!.messages.isEmpty())
            assertTrue(EncryptedConversationMirror(context, accountScope.copy(accountId = "other_account"), key).loadSendAtoms("conv_a").isEmpty())
            File(context.noBackupFilesDir, "private-documents").walkTopDown().filter { it.isFile }.forEach {
                assertFalse(it.readBytes().decodeToString().contains("等待回复的第一条"))
            }
        } finally {
            restarted.closeAndAwait()
            restartJob.cancel()
        }
    }

    @Test fun statusBeforeReceiptAndIndependentContentRevisionSurviveReopenAndOlderWrites() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val original = atom("cm_one", "原正文")
        mirror.saveSendAtoms("conv_a", listOf(original))
        val events = listOf(
            status("evt_complete", "cm_one", AgentMessageStatus.COMPLETED, 8),
            VerifiedConversationEvent.TimelineUpsert("evt_edit", 2, 2, row("msg_cm_one", "远端编辑后的正文", "cm_one")),
            status("evt_old", "cm_one", AgentMessageStatus.QUEUED, 7),
        )
        val host = Host(events)
        MirroredConversationRepository(host, mirror).observeEvents(accountScope).toList()
        assertEquals("evt_old", host.cursor)
        mirror.saveSendAtoms("conv_a", listOf(original.accepted("msg_cm_one")))

        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val durable = reopened.loadSendAtoms("conv_a").single()
        assertEquals(AgentMessageStatus.COMPLETED, durable.status)
        assertEquals(8L, durable.statusRevision)
        assertEquals(2L, durable.contentRevision)
        assertEquals("远端编辑后的正文", (durable.parts.single() as MessagePart.Text).value)
        assertEquals(1000L, durable.timestamp)
        val visible = MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.single()
        assertEquals("completed", visible.state)
        assertEquals("远端编辑后的正文", (visible.parts.single() as MessagePart.Text).value)
    }

    @Test fun tombstoneSuppressesLocalAndLegacyRowsAcrossOldUpsertsAndEmptySnapshotRecovery() = runBlocking {
        writeVersionOne(
            messages = listOf(row("msg_legacy", "旧版已发送消息")),
            submission = mapOf("text" to "待确认消息", "ids" to emptyList<String>(), "revision" to 3,
                "conversationId" to "conv_a", "clientMessageId" to "cm_one"),
        )
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.load()
        mirror.saveSendAtoms("conv_a", mirror.loadSendAtoms("conv_a").map { it.accepted("msg_cm_one") })
        val events = listOf(
            VerifiedConversationEvent.TimelineTombstoned("evt_delete_atom", 3, "msg_cm_one", 3, ConversationId("conv_a")),
            VerifiedConversationEvent.TimelineTombstoned("evt_delete_legacy", 4, "msg_legacy", 4, ConversationId("conv_a")),
            VerifiedConversationEvent.TimelineUpsert("evt_stale_atom", 2, 2, row("msg_cm_one", "不应复活", "cm_one")),
            VerifiedConversationEvent.TimelineUpsert("evt_stale_legacy", 2, 2, row("msg_legacy", "不应复活")),
        )
        MirroredConversationRepository(Host(events), mirror).observeEvents(accountScope).toList()
        mirror.installBaseline(listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1)),
            mapOf("conv_a" to TimelinePage(emptyList(), null, 5)), "evt_snapshot")
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        reopened.finishBaselineRecovery()
        val durable = reopened.loadSendAtoms("conv_a").single()
        assertEquals(3L, durable.tombstoneRevision)
        assertTrue("远端删除不能保留隐藏旧正文", durable.parts.isEmpty())
        val staleHost = Host().apply { rows = listOf(row("msg_legacy", "旧快照正文"), row("msg_cm_one", "旧快照正文", "cm_one")) }
        assertTrue(MirroredConversationRepository(staleHost, reopened).timeline("conv_a", PageRequest()).messages.isEmpty())
        assertTrue(reopened.timeline("conv_a")!!.messages.isEmpty())
        assertTrue(EncryptedConversationMirror(context,accountScope,key,Dispatchers.Unconfined).load()!!.messages.isEmpty())
    }

    @Test fun versionOneMigrationRetriesAfterFinalCheckpointFailureAndPreservesNewerLedgerFacts() {
        val legacyRows = listOf(row("msg_legacy", "旧消息的明确服务端身份"))
        val attachments = listOf(mapOf("id" to "att_one", "name" to "证据.txt", "mediaType" to "text/plain",
            "size" to 9, "sha256" to "hash", "state" to AttachmentState.VERIFIED.name))
        val batches = listOf(mapOf("batchId" to "cb_old", "conversationId" to "conv_b", "sealed" to true,
            "members" to listOf(mapOf("id" to "cm_batch", "text" to "冻结批次正文"))))
        writeVersionOne(legacyRows, mapOf("text" to "未知结果的正文", "ids" to listOf("att_one"), "revision" to 7,
            "conversationId" to "conv_a", "clientMessageId" to "cm_one"), attachments, batches)
        failRecordWrites("workbench")
        assertNotNull(runCatching { EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).load() }.exceptionOrNull())
        assertEquals(1, JsonFields.int(rawWorkbench(), "version"))
        allowRecordWrites()

        val partiallyMigrated = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val confirmed = partiallyMigrated.loadSendAtoms("conv_a").single().accepted("msg_cm_one").copy(
            status = AgentMessageStatus.COMPLETED, statusRevision = 6,
        )
        partiallyMigrated.saveSendAtoms("conv_a", listOf(confirmed))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val saved = reopened.load()!!
        assertEquals("保留的草稿", saved.draft)
        assertEquals("cm_one", saved.submission!!.clientMessageId)
        assertEquals("证据.txt", saved.attachments.single().filename)
        assertEquals("cb_old", saved.batches.single().batchId)
        assertEquals(AgentMessageStatus.COMPLETED, reopened.loadSendAtoms("conv_a").single().status)
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, reopened.loadSendAtoms("conv_b").single().submissionState)
        assertEquals(0L, reopened.loadSendAtoms("conv_b").single().timestamp)
        assertEquals(1, reopened.loadSendAtoms("conv_a").size)
        val query = MirroredConversationRepository(Host(), reopened)
        val visible = runBlocking { query.timeline("conv_a", PageRequest()).messages }
        assertEquals(listOf("msg_cm_one"), visible.map { it.id })
        assertEquals(MessageBodyOrigin.LOCAL_SUBMISSION, visible.single().bodyOrigin)
    }

    @Test fun deletionBeforeHttpAcceptanceStillSuppressesTheLateReceipt() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        val prepared = atom("cm_one", "删除前尚未取得回执的正文")
        mirror.saveSendAtoms("conv_a", listOf(prepared))
        mirror.apply(VerifiedConversationEvent.TimelineTombstoned("evt_deleted", 1000, "msg_cm_one", 5, ConversationId("conv_a")))
        mirror.saveSendAtoms("conv_a", listOf(prepared.accepted("msg_cm_one")))
        val reopened = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        assertEquals(5L, reopened.loadSendAtoms("conv_a").single().tombstoneRevision)
        assertTrue(reopened.loadSendAtoms("conv_a").single().parts.isEmpty())
        assertTrue(MirroredConversationRepository(Host(), reopened).timeline("conv_a", PageRequest()).messages.isEmpty())
    }

    @Test fun emptyOutcomeQueryBindsOriginalIdentityWithoutLosingBodyOrSubmittingAgain() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "不能丢失的正文").copy(submissionState = LocalSubmissionState.OUTCOME_UNKNOWN)))
        val host = Host().apply { query = row("msg_cm_one", "").copy(parts = emptyList(), timestamp = 0, state = "accepted") }
        val repository = MirroredConversationRepository(host, mirror)
        val recovered = repository.queryMessage("conv_a", ClientMessageId("cm_one"))!!
        assertEquals(ClientMessageId("cm_one"), recovered.clientMessageId)
        assertEquals(ConversationId("conv_a"), recovered.conversationId)
        assertEquals("不能丢失的正文", (recovered.parts.single() as MessagePart.Text).value)
        assertEquals(1000L, recovered.timestamp)
        assertEquals("msg_cm_one", EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).loadSendAtoms("conv_a").single().messageId)
        assertEquals(0, host.submissionCount)
    }

    @Test fun eventPersistenceFailureLeavesCursorReplayableAndRetryDurablyAppliesIt() = runBlocking {
        val mirror = EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined)
        mirror.saveSendAtoms("conv_a", listOf(atom("cm_one", "原正文")))
        failRecordWrites("send-atom-record")
        val host = Host(listOf(status("evt_complete", "cm_one", AgentMessageStatus.COMPLETED, 1)))
        val repository = MirroredConversationRepository(host, mirror)
        assertTrue(runCatching { repository.observeEvents(accountScope).toList() }.exceptionOrNull() is IOException)
        assertEquals("evt_before", host.cursor)
        assertEquals(LocalSubmissionState.PREPARED, mirror.loadSendAtoms("conv_a").single().submissionState)
        allowRecordWrites()
        repository.observeEvents(accountScope).toList()
        assertEquals("evt_complete", host.cursor)
        assertEquals(AgentMessageStatus.COMPLETED, EncryptedConversationMirror(context, accountScope, key, Dispatchers.Unconfined).loadSendAtoms("conv_a").single().status)
    }

    @Test fun mirrorCommitBarrierHoldsTerminalSnapshotUntilInFlightApplyCompletes() = runBlocking {
        var pauseIo = false
        val pausedIo = ArrayDeque<Runnable>()
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                synchronized(pausedIo) {
                    if (pauseIo) {
                        pausedIo.addLast(block)
                        return
                    }
                }
                block.run()
            }
        }
        val mirror = EncryptedConversationMirror(context, accountScope, key, gatedIo)
        val liveEvents = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val liveSnapshots = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE, "conv_a"))
        val repository = object : ConversationRepository, GenerationTracker, StreamHealthSource, MessageOutcomeQuery {
            override val generationId = MutableStateFlow<String?>("turn-a")
            override val generationSnapshot: StateFlow<GenerationSnapshot> = liveSnapshots
            override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
                listOf(ConversationSummary(ConversationId("conv_a"), "会话", 1L)),
                null,
            )
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null, 0)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
                Conversation(ConversationId("conv_a"), "会话", 1L)
            override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_a", message)
            override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(
                batch.batchId,
                batch.messages.associate { it.clientMessageId.value to "user-${it.clientMessageId.value}" },
                "turn-a",
                authoritative = false,
            )
            override suspend fun submitMessage(conversationId: String, message: OutgoingMessage) =
                MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, "turn-a", authoritative = false)
            override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? = null
            override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = liveEvents
            override suspend fun cancelGeneration(generationId: String, requestId: String) =
                CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val job = SupervisorJob()
        val mirroredRepo = MirroredConversationRepository(repository, mirror)
        val ctrl = WorkbenchController(
            CoroutineScope(Dispatchers.Unconfined + job),
            mirroredRepo,
            object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
            },
            { accountScope },
            debouncePolicy = DebouncePolicy(delay = Duration.ZERO),
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            clock = { 1000 },
            persistence = mirror,
            persistenceDispatcher = Dispatchers.Unconfined,
        )
        try {
            ctrl.openThread("conv_a")
            awaitReadyThread(ctrl, "conv_a")
            ctrl.editDraft("等待镜像提交完成")
            ctrl.sendDraft()
            val pending = withTimeout(5_000) {
                ctrl.state.first { it.pendingBatch.size == 1 }
            }
            val clientId = pending.pendingBatch.single().key.removePrefix("local_")

            pauseIo = true
            liveEvents.emit(
                VerifiedConversationEvent.MessageAccepted(
                    eventId = "evt_acc_$clientId",
                    occurredAt = 1001L,
                    messageId = "user-a",
                    correlationId = clientId,
                    conversationId = ConversationId("conv_a"),
                ),
            )
            liveEvents.emit(
                VerifiedConversationEvent.TimelineUpsert(
                    eventId = "evt_msg_$clientId",
                    occurredAt = 1002L,
                    revision = 2L,
                    message = row("user-a", "等待镜像提交完成", clientId).copy(generationId = "turn-a"),
                ),
            )
            liveSnapshots.value = GenerationSnapshot("turn-a", GenerationState.COMPLETED, "conv_a")

            assertTrue("事件落盘任务应被门控挂起", synchronized(pausedIo) { pausedIo.isNotEmpty() })
            assertNotEquals(
                "镜像事件仍在 IO 提交时终态快照不得提前越过占位",
                GenerationState.COMPLETED,
                ctrl.state.value.generation,
            )

            pauseIo = false
            while (true) {
                val next = synchronized(pausedIo) { pausedIo.removeFirstOrNull() } ?: break
                next.run()
            }

            withTimeout(5_000) { ctrl.state.first { it.generation == GenerationState.COMPLETED } }
            val rows = (ctrl.state.value.timeline as Loadable.Ready).value
            val userRow = rows.single { it.key == "user-a" && it.isUser }
            assertEquals(ClientMessageId(clientId), userRow.clientMessageId)
            assertTrue("终态放出时 pendingBatch 不应残留已确认占位", ctrl.state.value.pendingBatch.isEmpty())
        } finally {
            ctrl.closeAndAwait()
            job.cancel()
        }
    }

    private fun controller(scope: CoroutineScope, host: Host, mirror: EncryptedConversationMirror) = WorkbenchController(
        scope, MirroredConversationRepository(host, mirror), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { accountScope }, debouncePolicy = DebouncePolicy(delay = Duration.ZERO), supportsMessageBatches = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false), clock = { 1000 }, persistence = mirror,
        persistenceDispatcher = Dispatchers.Unconfined,
    )

    private fun userTexts(controller: WorkbenchController) =
        (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }.map { it.text }

    private suspend fun awaitReadyThread(controller: WorkbenchController, threadId: String) {
        withTimeout(5_000) {
            controller.state.first { state ->
                state.activeThreadId == threadId && state.historyHydrated && state.threads is Loadable.Ready &&
                    (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty)
            }
        }
    }

    /** A no-op recovery can finish without publishing another StateFlow value. */
    private suspend fun awaitLaunchedWork(parent: Job, action: () -> Unit) {
        fun descendants(job: Job): List<Job> = job.children.flatMap { child ->
            sequenceOf(child) + descendants(child).asSequence()
        }.toList()
        val existing = descendants(parent).toSet()
        action()
        val launched = descendants(parent).filterNot { it in existing }
        withTimeout(5_000) { launched.forEach { it.join() } }
    }

    private fun atom(id: String, text: String) = LocalSendAtom(ConversationId("conv_a"), ClientMessageId(id), listOf(MessagePart.Text(text)), 1000)
    private fun row(id: String, text: String, clientId: String? = null) = TimelineMessage(id, "user", listOf(MessagePart.Text(text)), 1000,
        conversationId = ConversationId("conv_a"), clientMessageId = clientId?.let(::ClientMessageId))
    private fun status(eventId: String, clientId: String, state: AgentMessageStatus, revision: Long) =
        VerifiedConversationEvent.MessageStatus(eventId, 1000, ConversationId("conv_a"), "msg_$clientId", ClientMessageId(clientId), state, revision, null)

    private fun documentScope() = "conversation-mirror-v1:" + Json.canonical(Json.of(
        listOf(accountScope.profileId, accountScope.gatewayId, accountScope.accountId, accountScope.installId)))
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun rawWorkbench() = JsonFields.obj(Json.parse(EncryptedDocuments(context, documentScope(), key).read("workbench")!!.decodeToString()))!!
    private fun testDatabase(): SQLiteDatabase {
        val directory=File(context.noBackupFilesDir,"conversation-mirror/${digest(documentScope())}")
        check(directory.isDirectory || directory.mkdirs())
        return SQLiteDatabase.openOrCreateDatabase(File(directory,"mirror-v1.db"),null).also { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS records(row_id TEXT PRIMARY KEY,resource_type TEXT NOT NULL,lookup_key TEXT NOT NULL UNIQUE,revision INTEGER NOT NULL,sort_key INTEGER NOT NULL,tombstone INTEGER NOT NULL,payload BLOB)")
            db.execSQL("CREATE TABLE IF NOT EXISTS migrations(version INTEGER PRIMARY KEY)")
            db.version=1
        }
    }
    /** 用真实 SQLite 写失败验证回滚与重放，避免依赖旧文件写入路径。 */
    private fun failRecordWrites(resourceType: String) {
        require(resourceType.matches(Regex("[a-z-]+")))
        testDatabase().use { db -> db.execSQL("CREATE TRIGGER fail_test_write BEFORE INSERT ON records WHEN NEW.resource_type='$resourceType' BEGIN SELECT RAISE(ABORT,'TEST_COMMIT_FAILURE'); END") }
    }
    private fun allowRecordWrites() { testDatabase().use { it.execSQL("DROP TRIGGER fail_test_write") } }
    private fun writeVersionOne(
        messages: List<TimelineMessage>, submission: Map<String, Any?>?,
        attachments: List<Map<String, Any?>> = emptyList(), batches: List<Map<String, Any?>> = emptyList(),
    ) {
        val payload = mapOf("version" to 1, "threads" to listOf(mapOf("id" to "conv_a", "title" to "会话", "updatedAt" to 1)),
            "threadId" to "conv_a", "title" to "会话", "messages" to messages.map {
                mapOf("id" to it.id, "sender" to it.sender, "parts" to it.parts.map { p -> mapOf("type" to "text", "text" to (p as MessagePart.Text).value) },
                    "timestamp" to it.timestamp, "state" to it.state, "conversationId" to it.conversationId?.value,
                    "clientMessageId" to it.clientMessageId?.value, "contentRevision" to it.contentRevision)
            }, "revisions" to emptyMap<String, Long>(), "draft" to "保留的草稿", "draftRevision" to 7,
            "attachments" to attachments, "submission" to submission, "renamed" to emptyList<String>(), "events" to emptyList<String>(), "batches" to batches)
        EncryptedDocuments(context, documentScope(), key).write("workbench", Json.canonical(Json.of(payload)).toByteArray())
    }

    private class Host(private val events: List<VerifiedConversationEvent> = emptyList()) : ConversationRepository, GenerationTracker, StreamHealthSource, MessageOutcomeQuery {
        override val generationId = MutableStateFlow<String?>(null)
        override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
        var rows = emptyList<TimelineMessage>()
        var pages: MutableList<TimelinePage>? = null
        var query: TimelineMessage? = null
        val queryIds = mutableListOf<ClientMessageId>()
        var cursor = "evt_before"
        var submissionCount = 0
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf("conv_a", "conv_b").mapIndexed { i, id -> ConversationSummary(ConversationId(id), id, i.toLong()) }, null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = pages?.removeAt(0) ?: TimelinePage(rows, null, 0)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("conv_a"), "conv_a", 0)
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            submissionCount++
            return MessageAcceptance("msg_${message.clientMessageId.value}", message.clientMessageId.value)
        }
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            submissionCount++
            return BatchAcceptance("server_${batch.batchId}", batch.messages.associate { it.clientMessageId.value to "msg_${it.clientMessageId.value}" })
        }
        override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? {
            queryIds += clientMessageId
            return query
        }
        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = flow {
            events.forEach { emit(it); cursor = it.eventId }
        }
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
