package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class EncryptedMirrorDeletionTest : EncryptedSendAtomFixture() {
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
            val notice = requireNotNull(controller.state.value.notice)
            assertEquals(context.getString(com.openandroidintelligence.ui.resources.R.string.conv_send_batch_deleted),
                context.noticeText(notice))
            // 未收到电脑确认的成员只保存在恢复记录里，重新打开也不能显示为已发用户消息。
            assertTrue(userTexts(controller).isEmpty())
            val unresolved = mirror.loadSendAtoms("conv_a").single { it.clientMessageId.value == "cm_unknown" }
            assertEquals("仍未知成员的原稿", (unresolved.parts.single() as MessagePart.Text).value)
            assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, unresolved.submissionState)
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
}
