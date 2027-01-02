package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchUnknownSendTest : WorkbenchSendPersistenceFixture() {
    @Test fun anUnknownOrdinarySendIsQueriedBeforeRetryAfterRestart() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("普通消息的回执丢失"); first.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        first.close()

        repository.loseMessageReceipt = false
        val second = controller(repository, persistence)
        runCurrent()
        assertTrue(second.state.value.hasRecoverableSubmissions)
        second.retryPendingSubmissions(); runCurrent()

        assertEquals("重启后先按原身份查询", 1, repository.queries)
        assertEquals("已受理的普通消息不能再次执行", 1, repository.messages.size)
        assertEquals(originalId, persistence.loadSendAtoms("conv_a").single().clientMessageId)
        assertEquals(LocalSubmissionState.ACCEPTED, persistence.loadSendAtoms("conv_a").single().submissionState)
        assertEquals(listOf("普通消息的回执丢失"), userTexts(second))
        second.close()
    }

    /**
     * 失败后输入框自动回填的原始草稿仍是同一条消息：用户直接再点发送时，必须先按原身份查询，
     * 不能因为「结果未知」就换一个新身份再发一次，否则远端其实已受理时会被执行两遍。
     */
    @Test fun retryingAnUnknownSendQueriesTheOriginalIdentity() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("未知结果的原消息"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        assertEquals("", controller.state.value.draft)
        assertTrue(controller.state.value.hasRecoverableSubmissions)

        repository.loseMessageReceipt = false
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals("必须按原身份查询，而不是直接发第二条", 1, repository.queries)
        assertEquals("同一草稿不能产生第二个客户端身份", listOf(originalId), repository.messages.map { it.clientMessageId })
        controller.close()
    }

    @Test fun editingTheRestoredDraftBeforeResendingCreatesANewIdentity() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("会被用户改写的内容"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId

        repository.loseMessageReceipt = false
        controller.editDraft("用户改写后的内容"); controller.sendDraft(); runCurrent()

        assertEquals("改写后是新的用户操作", 2, repository.messages.size)
        assertNotEquals(originalId, repository.messages.last().clientMessageId)
        assertEquals(0, repository.queries)
        controller.close()
    }

    @Test fun unknownOrdinarySubmissionDoesNotReuseItsIdentityForNewSends() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        val originalText = "回执丢失的原消息"
        controller.editDraft(originalText); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN,
            persistence.loadSendAtoms("conv_a").single { it.clientMessageId == originalId }.submissionState)

        repository.loseMessageReceipt = false
        controller.editDraft("后续不同正文"); controller.sendDraft(); runCurrent()
        controller.editDraft(originalText); controller.sendDraft(); runCurrent()

        val sent = repository.messages
        assertEquals(listOf(originalText, "后续不同正文", originalText), sent.map { it.text })
        assertEquals("主动的新发送必须各自取得独立身份", 3, sent.map { it.clientMessageId }.toSet().size)
        assertNotEquals("相同正文的新点击不能复用旧未知身份", originalId, sent.last().clientMessageId)
        assertEquals("主动新发送不应自动查询或重发旧消息", 0, repository.queries)
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN,
            persistence.loadSendAtoms("conv_a").single { it.clientMessageId == originalId }.submissionState)
        val renderedUsers = (controller.state.value.timeline as Loadable.Ready).value.filter { it.isUser }
        assertEquals("两条主动发送均保留，旧未知记录只保存在发送日志中", 2, renderedUsers.size)
        assertEquals("按独立客户端身份保留每条消息的正文",
            sent.drop(1).associate { it.clientMessageId to it.text },
            renderedUsers.associate { it.clientMessageId to it.text })
        controller.close()
    }

    @Test fun lateRecoveryOfUnknownSendDoesNotSwallowANewSameTextSubmission() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository, persistence)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        val text = "新旧内容相同但身份不同"
        controller.editDraft(text); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        repository.loseMessageReceipt = false
        val queryGate = CompletableDeferred<TimelineMessage?>()
        repository.queryGates[originalId.value] = queryGate

        controller.retryPendingSubmissions(); runCurrent()
        assertEquals("旧提交结果查询已挂起", 1, repository.queries)
        controller.editDraft(text); controller.sendDraft(); runCurrent()
        val newId = repository.messages.last().clientMessageId
        assertNotEquals("恢复中的旧消息不能吞并主动的新发送", originalId, newId)

        queryGate.complete(TimelineMessage(
            id = "server_${originalId.value}",
            sender = "user",
            parts = listOf(MessagePart.Text(text)),
            timestamp = 0,
            state = "queued",
            conversationId = ConversationId("conv_a"),
            clientMessageId = originalId,
        ))
        runCurrent()

        assertEquals(listOf(originalId, newId), repository.messages.map { it.clientMessageId })
        assertEquals(setOf(originalId, newId),
            persistence.loadSendAtoms("conv_a").map { it.clientMessageId }.toSet())
        assertEquals(setOf(LocalSubmissionState.ACCEPTED),
            persistence.loadSendAtoms("conv_a").map { it.submissionState }.toSet())
        val rows = (controller.state.value.timeline as Loadable.Ready).value.filter { it.isUser }
        assertEquals(listOf(text, text), rows.map { it.text })
        assertEquals(setOf(originalId, newId), rows.mapNotNull { it.clientMessageId }.toSet())
        controller.close()
    }

    @Test fun ordinaryRecoveryDoesNotReplaceANewerDraft() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("等待查询的旧消息"); first.sendDraft(); runCurrent()
        first.editDraft("用户刚写的新草稿")
        first.close()
        repository.loseMessageReceipt = false
        val restarted = controller(repository, persistence)
        runCurrent(); restarted.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals(1, repository.messages.size)
        assertEquals("用户刚写的新草稿", restarted.state.value.draft)
        assertEquals(listOf("等待查询的旧消息"), userTexts(restarted))
        restarted.close()
    }

    @Test fun aFailedExplicitOutcomeQueryRetainsTheUnknownMessageWithoutResending() = runTest {
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("查询失败时先保留"); controller.sendDraft(); runCurrent()
        repository.queryFailure = true
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals("查询失败不能自动重发", 1, repository.messages.size)
        assertTrue(userTexts(controller).isEmpty())
        assertTrue(controller.state.value.hasRecoverableSubmissions)
        assertTrue(controller.state.value.notice?.startsWith("SEND_OUTCOME_UNKNOWN:") == true)
        controller.close()
    }

    @Test fun anExplicitlyAbsentOrdinaryMessageRetriesWithTheOriginalIdentity() = runTest {
        val repository = EmptyHostHistory().apply {
            loseMessageReceipt = true
            commitOrdinaryMessage = false
        }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("查询不存在后重试"); controller.sendDraft(); runCurrent()
        val originalId = repository.messages.single().clientMessageId
        repository.loseMessageReceipt = false
        repository.commitOrdinaryMessage = true
        controller.retryPendingSubmissions(); runCurrent()

        assertEquals(1, repository.queries)
        assertEquals(listOf(originalId, originalId), repository.messages.map { it.clientMessageId })
        assertEquals(listOf("查询不存在后重试"), userTexts(controller))
        controller.close()
    }

    @Test fun anotherThreadsLateReceiptCannotEraseAnUnknownSendIdentity() = runTest {
        val persistence = MemoryPersistence()
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = CompletableDeferred()
            loseReceiptOnConversation = "conv_b"
        }
        val first = controller(repository, persistence)
        runCurrent(); first.openThread("conv_a"); runCurrent()
        first.editDraft("A 的慢请求"); first.sendDraft(); runCurrent()
        first.openThread("conv_b"); runCurrent()
        first.editDraft("B 的未知请求"); first.sendDraft(); runCurrent()
        val originalId = repository.messages.last().clientMessageId
        repository.ordinaryGates.getValue("conv_a").complete(Unit); runCurrent()
        first.close()
        repository.loseReceiptOnConversation = null
        val restarted = controller(repository, persistence)
        runCurrent(); restarted.retryPendingSubmissions(); runCurrent()

        assertEquals("B 的结果必须先查询", 1, repository.queries)
        assertEquals("A 的回执不能导致 B 重复提交", 2, repository.messages.size)
        assertEquals(originalId, persistence.loadSendAtoms("conv_b").single().clientMessageId)
        restarted.close()
    }

    @Test fun anotherThreadsLateFailureCannotChangeTheCurrentComposerOrNotice() = runTest {
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = CompletableDeferred()
            loseReceiptOnConversation = "conv_a"
        }
        val controller = controller(repository)
        runCurrent(); controller.openThread("conv_a"); runCurrent()
        controller.editDraft("A 的迟到错误"); controller.sendDraft(); runCurrent()
        controller.openThread("conv_b"); runCurrent()
        controller.editDraft("B 的新草稿")
        repository.ordinaryGates.getValue("conv_a").complete(Unit); runCurrent()

        assertEquals("B 的新草稿", controller.state.value.draft)
        assertEquals(ComposerState.EDITING, controller.state.value.composer)
        assertNull("A 的错误不能提示到 B", controller.state.value.notice)
        assertTrue(userTexts(controller).isEmpty())
        controller.close()
    }

    @Test fun anOldSendFailureCannotRestoreATextThatTheUserAlreadyReplacedAndCleared() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repository = EmptyHostHistory().apply {
            ordinaryGates["conv_a"] = gate
            loseMessageReceipt = true
            commitOrdinaryMessage = false
        }
        val controller = controller(repository)
        try {
            runCurrent(); controller.openThread("conv_a"); runCurrent()
            controller.editDraft("已经提交的旧文字"); controller.sendDraft(); runCurrent()
            controller.editDraft("后来输入的新文字"); controller.editDraft("")
            gate.complete(Unit); runCurrent()
            assertEquals("用户清空的新草稿不属于旧提交", "", controller.state.value.draft)
        } finally { gate.complete(Unit); controller.close() }
    }

    @Test fun aRetryInitiationWithoutRemoteReceiptDoesNotConfirmTheMessage() = runTest {
        val store = MemoryPersistence()
        val repository = EmptyHostHistory().apply { loseMessageReceipt = true; commitOrdinaryMessage = false }
        val controller = controller(repository, store)
        try {
            runCurrent(); controller.openThread("conv_a"); runCurrent()
            controller.editDraft("等待真实受理"); controller.sendDraft(); runCurrent()
            val original = store.loadSendAtoms("conv_a").single().clientMessageId
            repository.loseMessageReceipt = false
            repository.initiationOnly = true
            controller.retryPendingSubmissions(); runCurrent()
            assertEquals(original, repository.messages.last().clientMessageId)
            assertNotEquals("只有远端回执能确认受理", LocalSubmissionState.ACCEPTED,
                store.loadSendAtoms("conv_a").single().submissionState)
        } finally { controller.close() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class WorkbenchSendPersistenceFixture {
    internal fun TestScope.controller(repository: ConversationRepository, persistence: WorkbenchPersistence? = null, batched: Boolean = false) = WorkbenchController(
        this,
        repository,
        object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("test"), emptyList())
        },
        { ConversationScope("profile", "gateway", "account", "install") },
        persistence = persistence,
        persistenceDispatcher = UnconfinedTestDispatcher(testScheduler),
        supportsMessageBatches = batched,
        // 客户端默认不合并；批处理用例需要一个可推进的窗口，显式给 1.5 秒。
        debouncePolicy = if (batched) DebouncePolicy(delay = 1_500.milliseconds) else DebouncePolicy(),
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    internal fun userTexts(controller: WorkbenchController): List<String> =
        (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }.map { it.text }

    internal class MemoryPersistence : WorkbenchPersistence {
        var failNextAcceptanceWrite = false
        var failNextDispatchWrite = false
        private var checkpoint: WorkbenchCheckpoint? = null
        private val atoms = linkedMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
            if (failNextDispatchWrite && atoms.any { it.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN && it.submissionErrorCode == null }) {
                failNextDispatchWrite = false
                throw java.io.IOException("DISPATCH_WRITE_FAILED")
            }
            if (failNextAcceptanceWrite && atoms.any { it.submissionState == LocalSubmissionState.ACCEPTED }) {
                failNextAcceptanceWrite = false
                error("MIRROR_WRITE_FAILED")
            }
            this.atoms[conversationId] = atoms.toList()
        }
    }

    internal class EmptyHostHistory : ConversationRepository, MessageOutcomeQuery {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        val batches = mutableListOf<MessageBatch>()
        val messages = mutableListOf<OutgoingMessage>()
        var queries = 0
        var beforeMessage: (() -> Unit)? = null
        var beforeBatch: (() -> Unit)? = null
        var batchGate: CompletableDeferred<Unit>? = null
        var loseBatchReceipt = false
        var loseMessageReceipt = false
        var initiationOnly = false
        var commitOrdinaryMessage = true
        var queryFailure = false
        var cancelBatchRequest = false
        var loseReceiptOnConversation: String? = null
        val ordinaryGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val queryGates = mutableMapOf<String, CompletableDeferred<TimelineMessage?>>()
        private val accepted = linkedMapOf<String, TimelineMessage>()
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf("conv_a", "conv_b").mapIndexed { index, id -> ConversationSummary(ConversationId(id), id, index.toLong()) },
            null,
        )
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("conv_a"), "conv_a", 0)
        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_a", message)
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            messages += message
            beforeMessage?.invoke()
            if (commitOrdinaryMessage) {
                accepted[message.clientMessageId.value] = TimelineMessage(
                    "server_${message.clientMessageId.value}", "user", emptyList(), 0, "queued",
                    ConversationId(conversationId), clientMessageId = message.clientMessageId,
                )
            }
            ordinaryGates[conversationId]?.await()
            if (loseMessageReceipt || loseReceiptOnConversation == conversationId) throw java.io.IOException("RESPONSE_LOST")
            return MessageAcceptance("server_${message.clientMessageId.value}", message.clientMessageId.value, authoritative = !initiationOnly)
        }
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            batches += batch
            beforeBatch?.invoke()
            if (cancelBatchRequest) throw kotlinx.coroutines.CancellationException("REQUEST_CANCELLED")
            batch.messages.forEach { message -> accepted[message.clientMessageId.value] = TimelineMessage(
                "server_${message.clientMessageId.value}", "user", emptyList(), 0, "queued",
                ConversationId(batch.clientConversationId!!), clientMessageId = message.clientMessageId,
            ) }
            batchGate?.await()
            if (loseBatchReceipt) throw java.io.IOException("RESPONSE_LOST")
            return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to "server_${it.clientMessageId.value}" })
        }
        override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt {
            queries++
            if (queryFailure) throw java.io.IOException("QUERY_UNAVAILABLE")
            queryGates[clientMessageId.value]?.let { return it.await()?.let(MessageReceipt::Found) ?: MessageReceipt.NotFound }
            return accepted[clientMessageId.value]?.takeIf { it.conversationId?.value == conversationId }
                ?.let(MessageReceipt::Found) ?: MessageReceipt.NotFound
        }
        override suspend fun steerMessage(conversationId: String, message: OutgoingMessage) = submitMessage(conversationId, message)
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope) = events
    }
}
