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
import com.openandroidintelligence.conversation.ports.DraftCreationCheckpoint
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
    @Test fun `回执未到时重开工作台仍可编辑原文并按原创建号发送`() = runTest {
        val store = MemoryStore()
        val repo = GatedCreationRepo()
        val gate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = gate
        val first = newController(repo, store)
        try {
            runCurrent()
            first.startDraftThread()
            first.editDraft("原来的首问")
            requireNotNull(first.enqueueDraft())
            runCurrent()
            val snapshot = requireNotNull(store.checkpoint)
            val restoredRepo = GatedCreationRepo()
            val restored = newController(restoredRepo, MemoryStore(snapshot), restoreLast = true)
            try {
                runCurrent()
                assertEquals("原来的首问", restored.state.value.draft)
                restored.editDraft("改过的首问")
                requireNotNull(restored.enqueueDraft())
                runCurrent()
                assertEquals(listOf(snapshot.submission?.creationClientId), restoredRepo.creations + restoredRepo.isolatedCreations)
            } finally { restored.close() }
            first.editDraft("新字")
            first.editDraft("")
            runCurrent()
            val cleared = newController(GatedCreationRepo(), MemoryStore(store.checkpoint), restoreLast = true)
            try { runCurrent(); assertEquals("", cleared.state.value.draft) } finally { cleared.close() }
        } finally { gate.complete(Unit); first.close() }
    }

    @Test fun `第一份草稿尚在等回执时第二份首问与两个创建号都能保存`() = runTest {
        val store = MemoryStore()
        val repo = GatedCreationRepo()
        val gate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = gate
        repo.checkpoint = DraftCreationCheckpoint({}, { gate.await() })
        val controller = newController(repo, store)
        try {
            runCurrent()
            val ids = listOf("第一份", "第二份").map { text ->
                controller.createThread()
                controller.editDraft(text)
                requireNotNull(controller.enqueueDraft()).also { runCurrent() }
            }
            val saved = requireNotNull(store.checkpoint)
            val drafts = saved.failedDraftCreations.map { it.submission } + requireNotNull(saved.submission)
            assertEquals(ids, drafts.map { it.clientMessageId })
            assertEquals(2, drafts.mapNotNull { it.creationClientId }.distinct().size)
        } finally { gate.complete(Unit); controller.close() }
    }

    @Test
    fun `同页首发失败后编辑正文只换消息号仍按原创建号恢复`() = verifyOriginalCreation(false)

    @Test
    fun `切回仍有失败原文的新建页不会换掉创建号`() = verifyOriginalCreation(true)

    @Test
    fun `失败原文经过已有会话再返回时只使用自己的创建号`() = verifyOriginalCreation(true, viaThread = true)

    @Test
    fun `离开前另写的新文字不能继承失败首发的创建号`() = verifyOriginalCreation(true, viaThread = true, replaced = true)

    @Test
    fun `停在已有会话重启后回到失败原稿仍沿用原创建号`() =
        verifyOriginalCreation(true, viaThread = true, restart = true)

    @Test
    fun `停在已有会话重启后另写的文字不能继承失败创建号`() =
        verifyOriginalCreation(true, viaThread = true, replaced = true, restart = true)

    private fun verifyOriginalCreation(
        reopen: Boolean, viaThread: Boolean = false, replaced: Boolean = false, restart: Boolean = false,
    ) = runTest {
        val repo = GatedCreationRepo()
        val store = MemoryStore()
        var controller = newController(repo, store)
        try {
            runCurrent()
            controller.startDraftThread("work")
            controller.editDraft("原稿")
            repo.failNextCreate = true
            val original = requireNotNull(controller.enqueueDraft())
            runCurrent()
            val creation = repo.creations.single()
            assertTrue(repo.sentMessages.isEmpty())

            if (replaced) controller.editDraft("另一份文字")
            if (viaThread) {
                controller.openThread("conv_existing")
                runCurrent()
                controller.editDraft("已有会话草稿")
            }
            if (restart) {
                runCurrent()
                controller.close()
                controller = newController(repo, store, restoreLast = true)
                runCurrent()
                assertEquals("已有会话草稿", controller.state.value.draft)
            }
            if (reopen) {
                controller.startDraftThread("work")
                runCurrent()
                assertEquals(if (replaced) "另一份文字" else "原稿", controller.state.value.draft)
            }
            controller.editDraft("改过的原稿")
            val edited = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertTrue(edited != original)
            assertEquals(2, repo.creations.size)
            if (replaced) assertTrue(creation != repo.creations.last())
            else assertEquals(creation, repo.creations.last())
            assertEquals(edited, repo.sentMessages.single().second.clientMessageId.value)
        } finally {
            controller.close()
        }
    }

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

    @Test
    fun `离页重试已建会话但首条发送记录落盘失败时重启仍只发往原会话`() = verifyBindingAfterRestart(restore = false)

    @Test
    fun `首条发送记录落盘失败后取回草稿会打开已建会话`() = verifyBindingAfterRestart(restore = true)

    @Test
    fun `首次保存新会话目录时旧稿已有目标且发送前刷新失败不误报已派发`() =
        verifyBindingAfterRestart(restore = false, failFlush = true)

    private fun verifyBindingAfterRestart(restore: Boolean, failFlush: Boolean = false) = runTest {
        val repo = GatedCreationRepo()
        val store = MemoryStore()
        val first = newController(repo, store)
        val client = try {
            runCurrent()
            // 文件夹归类也会刷新存储，注入发送前故障时不用文件夹，限定触发位置。
            val (id, _) = captureFailedDraft(first, repo, if (failFlush) null else "work", "第一次发送")
            first.startDraftThread()
            store.failNextAtom = !failFlush
            store.failFlushAfterAtom = failFlush
            first.retryFailedDraftCreation(id)
            runCurrent()
            assertTrue(repo.sentMessages.isEmpty())
            assertEquals(id, first.state.value.failedDraftCreations.single().clientMessageId)
            if (failFlush) {
                assertFalse(store.failFlushAfterAtom)
                assertTrue(store.loadSendAtoms("conv_created_1").single().confirmedNotDelivered)
            }
            val snapshot = requireNotNull(store.firstCreated)
            assertEquals("conv_created_1", snapshot.failedDraftCreations.single().submission.conversationId)
            id
        } finally {
            first.close()
        }
        val restored = newController(repo, store)
        try {
            runCurrent()
            if (restore) {
                assertTrue(restored.restoreFailedDraftCreation(client))
                runCurrent()
                assertEquals("conv_created_1", restored.state.value.activeThreadId)
                assertEquals("第一次发送", restored.state.value.draft)
                restored.sendDraft()
            } else restored.retryFailedDraftCreation(client)
            runCurrent()
            assertEquals(1, repo.isolatedCreations.size)
            val (thread, message) = repo.sentMessages.single()
            assertEquals("conv_created_1", thread)
            assertEquals(client, message.clientMessageId.value)
            assertTrue(restored.state.value.failedDraftCreations.isEmpty())
        } finally {
            restored.close()
        }
    }

    private fun TestScope.captureFailedDraft(
        controller: WorkbenchController,
        repo: GatedCreationRepo,
        folderId: String?,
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

    private fun TestScope.newController(repo: GatedCreationRepo, store: MemoryStore, restoreLast: Boolean = false) = WorkbenchController(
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
        restoreLastThread = restoreLast,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class MemoryStore(var checkpoint: WorkbenchCheckpoint? = null) : AwaitableWorkbenchPersistence {
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        var firstCreated: WorkbenchCheckpoint? = null
        var failFlushAfterAtom = false
        override suspend fun loadTimeline(conversationId: String): TimelinePage? = null
        override suspend fun loadKnownMediaMessages() = emptyList<com.openandroidintelligence.conversation.ports.TimelineMessage>()
        override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) {
            if (firstCreated == null && checkpoint.threads.any { it.id.value == "conv_created_1" }) firstCreated = checkpoint
            save(checkpoint)
        }
        override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
        override suspend fun closeStore() = Unit
        override suspend fun flush() {
            if (failFlushAfterAtom && !atoms["conv_created_1"].isNullOrEmpty()) {
                failFlushAfterAtom = false
                throw java.io.IOException("模拟首条发送记录写入后的刷新失败")
            }
        }
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        var failNextAtom = false
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
            if (failNextAtom) {
                failNextAtom = false
                throw java.io.IOException("模拟首条消息保存失败")
            }
            this.atoms[conversationId] = atoms
        }
    }

    private class GatedCreationRepo : ConversationRepository {
        var checkpoint: DraftCreationCheckpoint? = null
        override fun captureDraftCreationSettings(clientConversationId: String) = checkpoint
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
