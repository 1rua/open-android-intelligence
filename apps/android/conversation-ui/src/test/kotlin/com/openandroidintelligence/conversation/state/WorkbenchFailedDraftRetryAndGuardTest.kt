package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationFolder
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖失败首发原稿重试持久化、进程重启不丢稿及新建创建中禁取回回归测试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchFailedDraftRetryAndGuardTest {

    @Test
    fun `纯文字失败草稿点重试在建会话完成前保留记录与原创建号且重启不丢稿`() = runTest {
        val repo = GatedCreationRepo()
        val store = MemoryStore()
        val first = newController(repo, store)
        val (clientA, creationA) = try {
            runCurrent()
            captureFailedDraft(first, repo, "work", "失败原稿甲")
        } finally {
            first.close()
        }

        val second = newController(repo, store)
        val retryGate = CompletableDeferred<Unit>()
        try {
            runCurrent()
            second.editDraft("新建页草稿乙")
            runCurrent()
            repo.pauseNextCreate = retryGate
            repo.failNextCreate = true
            repo.nextCreateError = "RETRY_REJECTED"

            // 点甲重试并暂停独立创建：乙保留，甲仍在恢复列表与 checkpoint 中且标记 retrying。
            second.retryFailedDraftCreation(clientA)
            runCurrent()
            assertRetryingCheckpointRetained(second, repo, store, clientA, creationA)
            assertRestartKeepsDrafts(store, clientA, creationA)

            // 放行并再次失败：解除 retrying，保留原稿与原创建号并刷新错误码。
            retryGate.complete(Unit)
            runCurrent()
            val afterFail = second.state.value.failedDraftCreations.single()
            assertFalse(afterFail.retrying)
            assertEquals("RETRY_REJECTED", afterFail.errorCode)
            assertEquals(creationA, store.checkpoint?.failedDraftCreations?.single()?.creationClientId)

            // 再次重试成功且发送记录落盘后，才从 failedDraftCreations 与 checkpoint 移除。
            assertRetrySuccessPersistsAndClears(second, repo, store, clientA)
        } finally {
            retryGate.complete(Unit)
            second.close()
        }
    }

    private fun TestScope.assertRetryingCheckpointRetained(
        controller: WorkbenchController,
        repo: GatedCreationRepo,
        store: MemoryStore,
        clientA: String,
        creationA: String,
    ) {
        assertEquals(listOf(creationA), repo.isolatedCreations)
        assertEquals("新建页草稿乙", controller.state.value.draft)
        val retryingSummary = controller.state.value.failedDraftCreations.single()
        assertEquals(clientA, retryingSummary.clientMessageId)
        assertTrue("重试期间必须标记为 retrying", retryingSummary.retrying)
        assertTrue(
            "建会话完成前 checkpoint 必须继续保留甲与原创建号",
            store.checkpoint?.failedDraftCreations?.any {
                it.submission.clientMessageId == clientA &&
                    it.submission.text == "失败原稿甲" &&
                    it.creationClientId == creationA
            } == true,
        )
        // 重试进行中禁止重复触发重试或取回。
        controller.retryFailedDraftCreation(clientA)
        runCurrent()
        assertEquals(1, repo.isolatedCreations.size)
        assertFalse(controller.restoreFailedDraftCreation(clientA))
    }

    private fun TestScope.assertRestartKeepsDrafts(store: MemoryStore, clientA: String, creationA: String) {
        val restarted = newController(GatedCreationRepo(), MemoryStore(store.checkpoint))
        try {
            runCurrent()
            assertEquals("新建页草稿乙", restarted.state.value.draft)
            val restoredA = restarted.state.value.failedDraftCreations.single()
            assertEquals(clientA, restoredA.clientMessageId)
            assertEquals("失败原稿甲", restoredA.text)
            assertFalse("重启后应解除内存态 retrying 允许用户继续操作", restoredA.retrying)
            assertEquals(creationA, store.checkpoint?.failedDraftCreations?.single()?.creationClientId)
        } finally {
            restarted.close()
        }
    }

    private fun TestScope.assertRetrySuccessPersistsAndClears(
        controller: WorkbenchController,
        repo: GatedCreationRepo,
        store: MemoryStore,
        clientA: String,
    ) {
        val persistGate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = persistGate
        controller.retryFailedDraftCreation(clientA)
        runCurrent()
        assertEquals(1, controller.state.value.failedDraftCreations.size)
        persistGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.failedDraftCreations.isEmpty())
        assertTrue(store.checkpoint?.failedDraftCreations.isNullOrEmpty())
        assertEquals("新建页草稿乙", controller.state.value.draft)
        assertEquals(1, repo.sentMessages.size)
        assertEquals(clientA, repo.sentMessages.single().second.clientMessageId.value)
    }

    @Test
    fun `乙正在创建暂停期间拒绝取回失败稿甲且绝不让甲乙进入同一会话`() = runTest {
        val repo = GatedCreationRepo()
        val store = MemoryStore()
        val controller = newController(repo, store)
        val betaGate = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val (clientA, _) = captureFailedDraft(controller, repo, "work", "失败原稿甲")

            // 在新建页输入乙并点击发送，暂停乙的会话创建（此时输入框已被清空）。
            controller.startDraftThread("home")
            controller.editDraft("草稿乙正文")
            repo.pauseNextCreate = betaGate
            val clientB = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals("", controller.state.value.draft)
            assertEquals(1, controller.state.value.failedDraftCreations.size)

            // 乙创建暂停期间尝试取回甲必须被拒绝，甲继续留在待恢复列表中。
            assertFalse("乙正在创建时必须拒绝取回甲", controller.restoreFailedDraftCreation(clientA))
            assertEquals("", controller.state.value.draft)
            assertEquals(listOf(clientA), controller.state.value.failedDraftCreations.map { it.clientMessageId })

            // 放行乙：只发送乙到自己的会话，绝不会混入甲；甲仍保留在 checkpoint 与新建页恢复列表中。
            betaGate.complete(Unit)
            runCurrent()
            assertEquals(1, repo.sentMessages.size)
            val sentB = repo.sentMessages.single()
            assertEquals(clientB, sentB.second.clientMessageId.value)
            assertEquals("草稿乙正文", sentB.second.text)
            assertEquals(listOf(clientA), store.checkpoint?.failedDraftCreations?.map { it.submission.clientMessageId })
            controller.startDraftThread()
            runCurrent()
            assertEquals(listOf(clientA), controller.state.value.failedDraftCreations.map { it.clientMessageId })
        } finally {
            betaGate.complete(Unit)
            controller.close()
        }
    }

    private fun TestScope.captureFailedDraft(
        controller: WorkbenchController,
        repo: GatedCreationRepo,
        folderId: String,
        text: String,
    ): Pair<String, String> {
        val gate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = gate
        repo.failNextCreate = true
        controller.startDraftThread(folderId)
        controller.editDraft(text)
        val clientId = requireNotNull(controller.enqueueDraft())
        runCurrent()
        val creationId = repo.creations.last()
        controller.openThread("conv_existing")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        return clientId to creationId
    }

    private fun TestScope.newController(repo: GatedCreationRepo, store: MemoryStore) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repo,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        persistence = store,
        persistenceDispatcher = StandardTestDispatcher(testScheduler),
        supportsConversationManagement = true,
        lazyDraftCreation = true,
        restoreLastThread = false,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class MemoryStore(var checkpoint: WorkbenchCheckpoint? = null) : WorkbenchPersistence {
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { this.atoms[conversationId] = atoms }
    }

    private class GatedCreationRepo : ConversationRepository {
        val creations = mutableListOf<String>()
        val isolatedCreations = mutableListOf<String>()
        val sentMessages = mutableListOf<Pair<String, OutgoingMessage>>()
        var pauseNextCreate: CompletableDeferred<Unit>? = null
        var failNextCreate = false
        var nextCreateError = "CREATE_REJECTED"
        private var createdCount = 0
        var organization = ConversationOrganization(
            revision = 1L,
            folders = listOf(ConversationFolder("work", "Work"), ConversationFolder("home", "Home")),
        )

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf(ConversationSummary(ConversationId("conv_existing"), "已有会话", 1L)),
            null,
        )

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            creations += clientConversationId
            return finishCreation()
        }

        override suspend fun createIsolatedConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            isolatedCreations += clientConversationId
            return finishCreation()
        }

        private suspend fun finishCreation(): Conversation {
            val gate = pauseNextCreate
            pauseNextCreate = null
            gate?.await()
            if (failNextCreate) {
                failNextCreate = false
                error(nextCreateError)
            }
            createdCount++
            return Conversation(ConversationId("conv_created_$createdCount"), "新会话$createdCount", 2L)
        }

        override suspend fun readOrganization() = organization

        override suspend fun updateOrganization(expectedRevision: Long, organization: ConversationOrganization): ConversationOrganization {
            this.organization = organization.copy(revision = expectedRevision + 1)
            return this.organization
        }

        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_existing", message)
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            sentMessages += conversationId to message
            return MessageAcceptance("msg_${sentMessages.size}", message.clientMessageId.value)
        }

        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId, emptyMap())
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
