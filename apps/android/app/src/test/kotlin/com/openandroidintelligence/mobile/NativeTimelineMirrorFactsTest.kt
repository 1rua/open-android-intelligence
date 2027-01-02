package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.workbench.ExecutionStep
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NativeTimelineMirrorFactsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val scope = ConversationScope("timeline-facts", "gateway", "account", "install")
    private val conversation = ConversationId("thread")
    private val client = ClientMessageId("request")
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 17 }, "AES")
        override fun delete() = Unit
    }

    @Test fun `工具在无正文时独立恢复且迟到快照不倒退结果`() = runTest {
        val first = NativeExecutionStep("scan", "called", "read", "a.txt", status = NativeExecutionStatus.RUNNING,
            occurredAt = 90, orderSequence = 3)
        val second = NativeExecutionStep("write", "called-second", "write", "b.txt", status = NativeExecutionStatus.COMPLETED,
            occurredAt = 70, orderSequence = 5)
        val started = VerifiedConversationEvent.ExecutionStepsUpdated(
            "started", 90, conversation, "turn", 20, listOf(first), clientMessageId = client.value,
        )
        val finished = started.copy(eventId = "finished", occurredAt = 100, executionRevision = 21,
            steps = listOf(first.copy(output = "result", revision = 2, status = NativeExecutionStatus.COMPLETED), second))
        val writer = openMirror()
        try {
            writer.commitNativeEvents(listOf(started))
            writer.applyAndCommit(finished)
            writer.commitNativeEvents(listOf(finished, started))
        } finally {
            writer.closeStore()
        }
        val reopened = openMirror()
        try {
            val page = OfflineMirrorRepository(reopened).readRecentHistory(conversation.value)
            assertTrue(page.messages.isEmpty())
            val recovered = page.executionEvents.single()
            assertEquals("turn", recovered.generationId)
            assertEquals(client.value, recovered.clientMessageId)
            assertEquals(listOf("scan", "write"), recovered.steps.map { it.stepId })
            assertEquals(listOf(3L, 5L), recovered.steps.map { it.orderSequence })
            assertEquals(NativeExecutionStatus.COMPLETED, recovered.steps.first().status)
            assertEquals("result", recovered.steps.first().output)
            withOfflineWorkbench(reopened) { _, opened ->
                val items = opened.displayItems()
                assertEquals("纯工具轮应展示为一张过程卡", 1, items.size)
                val run = (items.single() as TimelineDisplayItem.Execution).run
                val tools = run.steps.filterIsInstance<ExecutionStep.ToolCall>()
                assertEquals(listOf("scan", "write"), tools.map { it.nativeStepId })
                assertEquals("result", tools.first().block.output)
                assertFalse(run.hasFinalAnswer)
            }
        } finally {
            reopened.wipe()
        }
    }

    @Test fun `同页未展开的旧提示只在展开后展示关联工具`() = runTest {
        val oldPrompt = oldPrompt().copy(clientMessageId = client)
        val event = oldExecution().copy(clientMessageId = client.value)
        assertUnfoldedTool(listOf(oldPrompt), event)
    }

    @Test fun `仅由工具编号关联的旧执行事实随对应旧页展开`() = runTest {
        val event = oldExecution()
        val archivedTool = TimelineMessage("archived-tool", "assistant", emptyList(), 20,
            conversationId = conversation, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, executionSteps = event.steps)
        assertUnfoldedTool(listOf(oldPrompt(), archivedTool), event)
    }

    private fun oldPrompt() = TimelineMessage("old-prompt", "user", listOf(MessagePart.Text("旧提示")), 10,
        conversationId = conversation, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)

    @Test fun `跨页归档后冷开工作台只在上翻时显示旧提问且不丢尚无归档的新发送`() = runTest {
        val old = oldPrompt()
        val sent = LocalSendAtom(conversation, client, old.parts, 10, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
            .accepted(old.id).copy(status = AgentMessageStatus.COMPLETED)
        val writer = openMirror()
        try {
            writer.saveSendAtomsDurably(conversation.value, listOf(sent))
            val host = object : ConversationRepository by OfflineMirrorRepository(writer) {
                override suspend fun readRecentHistory(conversationId: String) = TimelinePage(
                    listOf(old.copy(id = "recent-question", timestamp = 30, parts = listOf(MessagePart.Text("新提示"))),
                        old.copy(id = "recent-reply", timestamp = 40, sender = "assistant", parts = listOf(MessagePart.Text("新回复")))),
                    "older", hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "recent-question",
                )
                override suspend fun readOlderHistory(conversationId: String, cursor: String) = TimelinePage(
                    listOf(old, old.copy(id = "older-reply", timestamp = 20, sender = "assistant", parts = listOf(MessagePart.Text("旧回复")))), null,
                )
            }
            val online = MirroredConversationRepository(host, writer)
            val recent = online.readRecentHistory(conversation.value)
            online.readOlderHistory(conversation.value, requireNotNull(recent.nextCursor))
            // 切走前还有一次同文发送，只有接收回执，不能随旧轮隐藏。
            val fresh = LocalSendAtom(conversation, ClientMessageId("fresh"), old.parts, 50,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION).accepted("fresh-question").copy(status = AgentMessageStatus.DELIVERED)
            writer.saveSendAtomsDurably(conversation.value, listOf(fresh))
        } finally { writer.closeStore() }
        withOfflineWorkbench(openMirror()) { controller, opened ->
            fun WorkbenchUiState.keys() = (displayedTimeline as Loadable.Ready).value.map { it.key }
            assertEquals(listOf("recent-question", "recent-reply", "fresh-question"), opened.keys())
            controller.loadOlderHistory()
            val expanded = withTimeout(5000) { controller.state.first { it.historyWindow.prependVersion == 1L } }
            assertEquals(listOf("old-prompt", "older-reply", "recent-question", "recent-reply", "fresh-question"), expanded.keys())
        }
    }

    @Test fun 已缓存的待答记录在上翻时补入远端确认结果并保留本机新正文() = runTest {
        val args = """{"questions":[{"id":"ui","question":"如何安装？"}]}"""
        val pending = NativeExecutionStep("ask", "event", "ask_user_question", args,
            """{"pending":true,"callId":"ask"}""", NativeExecutionStatus.COMPLETED)
        val confirmed = pending.copy(output = """{"answers":[{"id":"ui","selected":[],"custom":"保留"}]}""")
        fun row(step: NativeExecutionStep, text: String) = TimelineMessage(
            "card", "assistant", listOf(MessagePart.Text(text)), 3L, conversationId = conversation,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, generationId = "turn",
            executionSteps = listOf(step), timelineSteps = listOf(ToolCallStep(step)),
        )
        val id = conversation.value
        val original = row(pending, "本机较新的正文")
        val writer = openMirror()
        try {
            val host = object : ConversationRepository by OfflineMirrorRepository(writer) {
                override suspend fun readRecentHistory(conversationId: String) = TimelinePage(listOf(original), null)
            }
            MirroredConversationRepository(host, writer).readRecentHistory(id)
        } finally { writer.closeStore() }

        val mirror = openMirror()
        try {
            val host = object : ConversationRepository by OfflineMirrorRepository(mirror) {
                override suspend fun readRecentHistory(conversationId: String) =
                    TimelinePage(listOf(oldPrompt().copy(timestamp = 50L)), "cursor", hasCompleteHistory = false)
                override suspend fun readOlderHistory(conversationId: String, cursor: String) =
                    TimelinePage(listOf(row(confirmed, "过时正文")), null)
            }
            val online = MirroredConversationRepository(host, mirror)
            online.readRecentHistory(id)
            val restored = online.readOlderHistory(id, "cursor").messages.single { it.id == original.id }
            assertEquals(original.parts, restored.parts)
            assertEquals(confirmed.output, restored.executionSteps.single().output)
            assertEquals(confirmed.output, (restored.timelineSteps.single() as ToolCallStep).step.output)
        } finally { mirror.closeStore() }
    }

    private fun oldExecution(): VerifiedConversationEvent.ExecutionStepsUpdated {
        val oldTool = NativeExecutionStep("old-scan", "call", "read", "older.txt",
            occurredAt = 20, status = NativeExecutionStatus.COMPLETED)
        return VerifiedConversationEvent.ExecutionStepsUpdated("older-tools", 20, conversation, "old-turn", 1, listOf(oldTool))
    }

    private suspend fun assertUnfoldedTool(earlierRows: List<TimelineMessage>, oldEvent: VerifiedConversationEvent.ExecutionStepsUpdated) {
        val oldPrompt = earlierRows.first()
        val newPrompt = oldPrompt.copy(id = "new-prompt", parts = listOf(MessagePart.Text("新提示")), timestamp = 100,
            clientMessageId = null, generationId = "new-turn")
        val page = TimelinePage(earlierRows + newPrompt, null, recentTurnStartId = newPrompt.id,
            earlierTurnStartIds = listOf(oldPrompt.id), executionEvents = listOf(oldEvent))
        val writer = openMirror()
        try {
            val read = writer.progressiveHistory.beginRecentWindow(conversation.value) { true }
            writer.progressiveHistory.commitRecentWindow(conversation.value, read, page, allowCodexRecovery = false) { true }
        } finally {
            writer.closeStore()
        }
        val reopened = openMirror()
        try {
            assertEquals(listOf(oldEvent), OfflineMirrorRepository(reopened).readRecentHistory(conversation.value).executionEvents)
            withOfflineWorkbench(reopened) { controller, opened ->
                assertEquals(listOf(newPrompt.id), opened.displayItems().map { it.key })
                controller.loadOlderHistory()
                val expanded = withTimeout(5000) { controller.state.first { it.historyWindow.prependVersion == 1L } }
                val items = expanded.displayItems()
                assertEquals(listOf(oldPrompt.id, newPrompt.id), items.filterIsInstance<TimelineDisplayItem.Single>().map { it.key })
                val run = items.filterIsInstance<TimelineDisplayItem.Execution>().single().run
                assertEquals(oldEvent.steps.single().stepId, run.steps.filterIsInstance<ExecutionStep.ToolCall>().single().nativeStepId)
            }
        } finally {
            reopened.wipe()
        }
    }

    private suspend fun withOfflineWorkbench(
        mirror: EncryptedConversationMirror,
        threadId: String = conversation.value,
        verify: suspend (WorkbenchController, WorkbenchUiState) -> Unit,
    ) = withContext(Dispatchers.Default) {
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = WorkbenchController(
            scope = lifetime,
            repository = OfflineMirrorRepository(mirror),
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("1"), emptyList())
            },
            scopeFactory = { scope },
            persistence = mirror,
            initialOnline = false,
            allowSending = false,
        )
        try {
            controller.openThread(threadId)
            val opened = withTimeout(5000) {
                controller.state.first { it.activeThreadId == threadId && it.timeline !is Loadable.Loading }
            }
            verify(controller, opened)
        } finally {
            controller.closeAndAwait()
            lifetime.cancel()
        }
    }

    private fun WorkbenchUiState.displayItems(): List<TimelineDisplayItem> {
        val rows = (displayedTimeline as? Loadable.Ready)?.value.orEmpty()
        return TimelineDisplayModel().build(rows, generation, generationId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `纯播报后提问且未收到终态回执时离线重开仍在原位分段`() = runTest {
        val rpc = TimelineContractRpc("cursor", archived = false)
        val writer = openMirror()
        val repository = rpc.repository(backgroundScope, writer)
        try {
            repository.timeline(rpc.localId, PageRequest())
            rpc.emitInterruptedDecision()
            runCurrent()
            val question = repository.observeAgentQuestions(rpc.localId).first().single()
            assertTrue(question.anchorMessageId != null)
        } finally {
            repository.close()
            writer.closeStore()
        }
        val reader = openMirror()
        try {
            withOfflineWorkbench(reader, rpc.localId) { _, state ->
                assertTrue(state.agentQuestions.isEmpty())
                val items = state.displayItems()
                assertEquals(2, items.size)
                val before = (items.first() as TimelineDisplayItem.Single).entry
                val after = (items.last() as TimelineDisplayItem.Execution).run
                assertEquals("progress", before.text)
                assertEquals("after", (after.steps.single() as ExecutionStep.ToolCall).nativeStepId)
                assertFalse(after.hasFinalAnswer)
            }
        } finally {
            reader.closeStore()
        }
    }

    @Test fun `真实旧版加密行读取后可补证且迟到旧快照不能降级`() = runTest {
        val original = oldEncryptedReply()
        val writer = openMirror()
        try {
            val offline = OfflineMirrorRepository(writer)
            val upgraded = offline.timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(original.parts, upgraded.parts)
            assertEquals(ReplyPhase.UNKNOWN, upgraded.replyPhase)
            assertNull(upgraded.historySequence)
            assertEquals(false, upgraded.endsExecutionSegment)
            val final = original.copy(replyPhase = ReplyPhase.FINAL, historySequence = 12, orderSequence = 4)
            writer.commitNativeEvents(listOf(VerifiedConversationEvent.TimelineUpsert("final", 1, 20, final)))
            writer.saveTimeline(conversation.value, TimelinePage(listOf(original.copy(parts = listOf(MessagePart.Text("旧快照")))), null))
            val lateProgress = original.copy(parts = listOf(MessagePart.Text("迟到进度")), state = "STREAMING",
                replyPhase = ReplyPhase.PROGRESS)
            writer.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("late-progress", 3, 25, lateProgress))
            val lateComplete = original.copy(parts = listOf(MessagePart.Text("迟到的无阶段旧正文")))
            writer.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("late-complete", 4, 26, lateComplete))
        } finally {
            writer.closeStore()
        }
        val reopened = openMirror()
        try {
            val row = OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(original.parts, row.parts)
            assertEquals(ReplyPhase.FINAL, row.replyPhase)
            assertEquals("CONFIRMED", row.state)
            assertEquals(12L, row.historySequence)
            assertEquals(4L, row.orderSequence)
            assertEquals(20L, row.bodyVisibilityRevision)
            reopened.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned(
                "withdraw", 5, row.id, 24, conversation, projectionOnly = true,
            ))
            assertTrue(OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.isEmpty())
        } finally {
            reopened.wipe()
        }
    }

    @Test fun `决策边界经过同一消息后续快照和加密镜像重开仍保留`() = runTest {
        val row = TimelineMessage("progress", "assistant", listOf(MessagePart.Text("Current progress")), 1,
            conversationId = conversation, generationId = "turn", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val writer = openMirror()
        try {
            val marked = row.copy(endsExecutionSegment = true, contentRevision = 20)
            writer.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("decision", 2, 20, marked))
            val later = row.copy(parts = listOf(MessagePart.Text("Updated progress")), contentRevision = 21)
            writer.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("update", 3, 21, later))
            writer.saveTimeline(conversation.value, TimelinePage(listOf(later), null))
        } finally {
            writer.closeStore()
        }
        val reopened = openMirror()
        try {
            val recovered = OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.single()
            assertEquals(listOf(MessagePart.Text("Updated progress")), recovered.parts)
            assertTrue(recovered.endsExecutionSegment)
        } finally {
            reopened.wipe()
        }
    }

    @Test fun `撤回后的独立回执和正文重放保持隐藏`() = runTest {
        val writer = openMirror()
        val text = listOf(MessagePart.Text("请求已撤回"))
        val row = TimelineMessage("host-message", "user", text, 1, conversationId = conversation,
            clientMessageId = client, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val admitted = VerifiedConversationEvent.MessageAccepted("accepted", 1, row.id, client.value, conversation)
        val live = VerifiedConversationEvent.TimelineUpsert("echo", 1, 4, row)
        try {
            writer.saveSendAtomsDurably(conversation.value, listOf(LocalSendAtom(
                conversation, client, text, 1, bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
            )))
            writer.commitNativeEvents(listOf(admitted, live))
            writer.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned("deleted", 2, row.id, 5, conversation))
            writer.commitNativeEvents(listOf(admitted, live.copy(eventId = "late", revision = 6)))
        } finally {
            writer.closeStore()
        }
        val reopened = openMirror()
        try {
            assertTrue(OfflineMirrorRepository(reopened).timeline(conversation.value, PageRequest()).messages.isEmpty())
            assertTrue(reopened.loadSendAtoms(conversation.value).single().isDeleted)
        } finally {
            reopened.wipe()
        }
    }

    private fun oldEncryptedReply(): TimelineMessage {
        val documentScope = "conversation-mirror-v1:" + Json.canonical(Json.of(
            listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId),
        ))
        val row = TimelineMessage("old-reply", "assistant", listOf(MessagePart.Text("原始终答")), 1,
            conversationId = conversation, generationId = "turn", bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        val previousFormat = mapOf("messages" to listOf(mapOf(
            "id" to row.id, "sender" to row.sender, "parts" to listOf(mapOf("type" to "text", "text" to "原始终答")),
            "timestamp" to 1L, "state" to row.state, "generationId" to row.generationId, "bodyOrigin" to "REMOTE_VISIBLE",
        )), "hasCompleteHistory" to true)
        EncryptedDocuments(context, documentScope, key).write("timeline:${conversation.value}",
            Json.canonical(Json.of(previousFormat)).encodeToByteArray())
        return row
    }

    @Test fun `仅有受理回执也能在重开后绑定原消息且保留真实投递状态`() = runTest {
        val message = listOf(MessagePart.Text("保留本机原文"))
        val admission = VerifiedConversationEvent.MessageAccepted(
            "admission", 20, "host-message", client.value, conversation, agentReceived = false,
        )
        val mirror = openMirror()
        try {
            mirror.saveSendAtomsDurably(conversation.value, listOf(LocalSendAtom(
                conversation, client, message, 100, submissionState = LocalSubmissionState.QUEUED,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
            )))
            mirror.commitNativeEvents(listOf(admission, admission))
        } finally {
            mirror.closeStore()
        }
        val reopened = openMirror()
        try {
            val offline = OfflineMirrorRepository(reopened)
            val admitted = offline.timeline(conversation.value, PageRequest()).messages.single()
            assertEquals("host-message", admitted.id)
            assertEquals(message, admitted.parts)
            assertEquals(AgentMessageStatus.QUEUED, reopened.loadSendAtoms(conversation.value).single().status)
            val received = admission.copy(eventId = "received", agentReceived = true)
            reopened.applyAndCommit(received)
            reopened.commitNativeEvents(listOf(admission, received))
            assertEquals(AgentMessageStatus.DELIVERED, reopened.loadSendAtoms(conversation.value).single().status)
            assertEquals(listOf("host-message"), offline.timeline(conversation.value, PageRequest()).messages.map { it.id })
        } finally {
            reopened.wipe()
        }
    }

    @Test fun `零时间历史尾有实时增量时首次发送仍保存最后一个归档序号`() = runTest {
        val first = oldPrompt().copy(timestamp = 0, historySequence = 2, clientMessageId = null)
        val last = first.copy(id = "answer", sender = "assistant", historySequence = 8)
        val live = last.copy(id = "live", timestamp = 10, historySequence = null, orderSequence = 1)
        val mirror = openMirror()
        try {
            val page = TimelinePage(listOf(live, last, first), null)
            val read = mirror.progressiveHistory.beginRecentWindow(conversation.value) { true }
            mirror.progressiveHistory.commitRecentWindow(conversation.value, read, page, allowCodexRecovery = false) { true }
            val saved = requireNotNull(mirror.loadRecentTimeline(conversation.value))
            assertEquals(listOf(first.id, last.id, live.id), saved.messages.map { it.id })
            val atom = LocalSendAtom(conversation, client, listOf(MessagePart.Text("Next")), 12)
            mirror.saveSendAtomsDurably(conversation.value, listOf(atom))
            assertEquals(8L, mirror.loadSendAtoms(conversation.value).single().sentAfterSequence)
        } finally {
            mirror.closeStore()
        }
    }

    private fun openMirror() = EncryptedConversationMirror(context, scope, key)
}
