package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.SubmitIntentId
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.AttachmentDraftState
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.CancelSubmissionResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationFolder
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingSubmissionIntent
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/** 覆盖 Issue #376 晚到附件草稿隔离与切走后首发创建被拒的原稿保存/取回回归测试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchDraftIsolationRecoveryTest {

    @Test
    fun `附件校验晚到的草稿甲不得搭便车复用草稿乙的创建任务且各自图文互不串扰`() = runTest {
        val repo = LazyCreationRepo()
        val upload = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("img_a"), AttachmentState.LOCAL_PREPARING))
        val controller = newController(repo, upload)
        try {
            runCurrent()
            // 草稿甲归属 work 文件夹，带一张仍在准备中的图片点击发送。
            controller.startDraftThread("work")
            controller.addAttachment(sampleSelection())
            runCurrent()
            controller.editDraft("草稿甲图文")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertTrue("附件尚未校验完成时不得发起创建或发送", repo.creations.isEmpty())

            // 切到已有会话，再新建归属 home 文件夹的草稿乙并首发，暂停乙的创建。
            controller.openThread("conv_existing")
            runCurrent()
            val secondGate = CompletableDeferred<Unit>()
            repo.pauseNextCreate = secondGate
            controller.startDraftThread("home")
            controller.editDraft("草稿乙纯文字")
            val clientB = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals("乙的创建请求应该已经发出并处于暂停", 1, repo.creations.size)
            val createdB = "conv_created_1"

            // 等乙暂停期间甲的图片校验通过，再放行乙的创建。
            upload.value = AttachmentDraftState(AttachmentDraftId("img_a"), AttachmentState.VERIFIED, progress = 1f)
            runCurrent()
            secondGate.complete(Unit)
            runCurrent()

            // 必须创建两个独立会话，甲乙各自发进自己的会话且互不串扰。
            assertEquals("甲乙两份草稿必须创建两个独立会话", 2, (repo.creations + repo.isolatedCreations).distinct().size)
            assertEquals("乙走共享草稿创建", 1, repo.creations.size)
            assertEquals("甲必须走独立建会话接口", 1, repo.isolatedCreations.size)
            assertEquals("必须恰好发送两条消息", 2, repo.sentMessages.size)
            val sentA = repo.sentMessages.single { it.second.clientMessageId.value == clientA }
            val sentB = repo.sentMessages.single { it.second.clientMessageId.value == clientB }
            assertEquals(createdB, sentB.first)
            assertEquals("草稿乙纯文字", sentB.second.text)
            assertTrue("乙的消息不能混入甲的附件", sentB.second.attachmentIds.isEmpty())
            assertTrue("甲不能发进乙的会话", sentA.first != sentB.first)
            assertEquals("草稿甲图文", sentA.second.text)
            assertEquals(listOf("remote_img_a"), sentA.second.attachmentIds)
            assertEquals("home", repo.organization.assignments[sentB.first])
            assertEquals("work", repo.organization.assignments[sentA.first])
        } finally {
            controller.close()
        }
    }

    @Test
    fun `切走后首发创建被拒不会污染已有会话乙且回到新建页仍保留甲原稿可恢复`() = runTest {
        val repo = LazyCreationRepo()
        val store = MemoryStore()
        val controller = newController(repo, upload = null, store = store)
        try {
            runCurrent()
            val createGate = CompletableDeferred<Unit>()
            repo.pauseNextCreate = createGate
            repo.failNextCreate = true

            // 纯文字草稿甲点击发送后暂停创建。
            controller.startDraftThread("work")
            controller.editDraft("草稿甲重要正文")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()
            assertEquals("", controller.state.value.draft)

            // 用户切到已有会话并输入草稿乙，再让甲的创建被明确拒绝。
            controller.openThread("conv_existing")
            runCurrent()
            controller.editDraft("会话乙正在编辑的草稿")
            createGate.complete(Unit)
            runCurrent()

            // 已有会话乙绝对不受污染。
            assertEquals("conv_existing", controller.state.value.activeThreadId)
            assertEquals("会话乙正在编辑的草稿", controller.state.value.draft)
            assertTrue(controller.state.value.notice.orEmpty().startsWith("CONVERSATION_CREATE_FAILED:"))

            // 甲的原稿必须独立落盘到 failedDraftCreations，不再混入 pendingSubmissions。
            assertTrue(
                "切走后被拒的纯文字首发原稿必须保存于 failedDraftCreations 中",
                store.checkpoint?.failedDraftCreations?.any {
                    it.submission.clientMessageId == clientA &&
                        it.submission.text == "草稿甲重要正文" &&
                        it.submission.conversationId == null &&
                        it.creationClientId == repo.creations.single()
                } == true,
            )
            assertFalse(
                "failedDraftCreations 不得混入 pendingSubmissions 避免重启互覆",
                store.checkpoint?.pendingSubmissions?.any { it.clientMessageId == clientA } == true,
            )
            controller.startDraftThread()
            runCurrent()
            assertRestoreAndResendFailedDraft(controller, repo, clientA)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.assertRestoreAndResendFailedDraft(
        controller: WorkbenchController,
        repo: LazyCreationRepo,
        clientA: String,
    ) {
        assertTrue(
            "回到空白草稿页后必须提示存在可恢复的未送达首发原稿",
            controller.state.value.hasRecoverableSubmissions,
        )
        assertFalse("新建页不应混入乙的草稿", controller.state.value.draft == "会话乙正在编辑的草稿")
        val summary = controller.state.value.failedDraftCreations.single()
        assertEquals(clientA, summary.clientMessageId)
        assertEquals("草稿甲重要正文", summary.text)
        assertEquals("work", summary.targetFolderId)
        assertEquals(0, summary.attachmentCount)

        // 新建页已有输入时拒绝覆盖取回。
        controller.editDraft("新建页临时输入")
        assertFalse(controller.restoreFailedDraftCreation(clientA))
        assertEquals("新建页临时输入", controller.state.value.draft)
        assertEquals(1, controller.state.value.failedDraftCreations.size)

        // 清空后可完整取回甲的文字与目标文件夹。
        controller.editDraft("")
        assertTrue(controller.restoreFailedDraftCreation(clientA))
        assertEquals("草稿甲重要正文", controller.state.value.draft)
        assertEquals("work", controller.state.value.draftTargetFolderId)
        assertTrue(controller.state.value.failedDraftCreations.isEmpty())

        // 取回后直接重试可创建会话并发送原稿，且仍保持原 clientMessageId。
        controller.sendDraft()
        runCurrent()
        assertEquals(1, repo.sentMessages.size)
        assertEquals(clientA, repo.sentMessages.single().second.clientMessageId.value)
        assertEquals("草稿甲重要正文", repo.sentMessages.single().second.text)
        assertEquals("work", repo.organization.assignments[repo.sentMessages.single().first])
    }

    @Test
    fun `切走后带附件首发创建被拒保留文字与附件并支持独立重试不覆盖新草稿`() = runTest {
        val repo = LazyCreationRepo()
        val store = MemoryStore()
        val upload = MutableStateFlow(AttachmentDraftState(AttachmentDraftId("img_keep"), AttachmentState.VERIFIED, progress = 1f))
        val controller = newController(repo, upload, store)
        try {
            runCurrent()
            val createGate = CompletableDeferred<Unit>()
            repo.pauseNextCreate = createGate
            repo.failNextCreate = true

            controller.startDraftThread("work")
            controller.addAttachment(sampleSelection())
            runCurrent()
            controller.editDraft("甲带图重要正文")
            val clientA = requireNotNull(controller.enqueueDraft())
            runCurrent()

            controller.openThread("conv_existing")
            runCurrent()
            controller.editDraft("乙在已有会话的草稿")
            createGate.complete(Unit)
            runCurrent()

            assertEquals("乙在已有会话的草稿", controller.state.value.draft)
            controller.startDraftThread("home")
            controller.editDraft("新建页正在写的丙")
            runCurrent()

            val summary = controller.state.value.failedDraftCreations.single()
            assertEquals(clientA, summary.clientMessageId)
            assertEquals("甲带图重要正文", summary.text)
            assertEquals(1, summary.attachmentCount)
            assertEquals("work", summary.targetFolderId)

            // 在新建页有丙的情况下点重试甲：丙不被覆盖，甲在独立会话携带原图发出。
            controller.retryFailedDraftCreation(clientA)
            runCurrent()
            assertEquals("新建页正在写的丙", controller.state.value.draft)
            assertEquals(1, repo.sentMessages.size)
            val sent = repo.sentMessages.single()
            assertEquals(clientA, sent.second.clientMessageId.value)
            assertEquals("甲带图重要正文", sent.second.text)
            assertEquals(listOf("remote_img_keep"), sent.second.attachmentIds)
            assertEquals("work", repo.organization.assignments[sent.first])
            assertTrue(controller.state.value.failedDraftCreations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun `切走失败的句中技能重启后保留原目录版本并直接发送`() = runTest {
        val repo = LazyCreationRepo()
        val store = MemoryStore()
        val clientId = newController(repo, null, store).use { first ->
            runCurrent()
            captureFailedDraft(first, repo, "work", "请用 \$tdd", command = "\$tdd").first
        }
        newController(repo, null, store, catalogVersion = "v2").use { restarted ->
            runCurrent()
            restarted.updateDebouncePolicy(DebouncePolicy(delay = 5.seconds))
            restarted.retryFailedDraftCreation(clientId)
            runCurrent()
            val sent = repo.sentMessages.single().second
            assertEquals(clientId, sent.clientMessageId.value)
            assertEquals("请用 \$tdd ", sent.text)
            assertEquals(MessagePart.Command("\$tdd", CatalogVersion("v1")), sent.command)
        }
    }

    @Test
    fun `多条切走失败草稿独立落盘重启后全部保留且重试沿用原创建号调用独立创建`() = runTest {
        val repo = LazyCreationRepo()
        val store = MemoryStore()
        val first = newController(repo, upload = null, store = store)
        val capturedA: Pair<String, String>
        val capturedB: Pair<String, String>
        try {
            runCurrent()
            capturedA = captureFailedDraft(first, repo, "work", "失败原稿甲")
            capturedB = captureFailedDraft(first, repo, "home", "失败原稿乙")
        } finally {
            first.close()
        }
        val (clientA, creationA) = capturedA
        val (clientB, creationB) = capturedB
        assertEquals(2, store.checkpoint?.failedDraftCreations?.size)
        assertTrue(store.checkpoint?.pendingSubmissions.orEmpty().none { it.conversationId == null })

        val restarted = newController(repo, upload = null, store = store)
        try {
            runCurrent()
            assertEquals(listOf(clientA, clientB), restarted.state.value.failedDraftCreations.map { it.clientMessageId })
            restarted.editDraft("当前新建页草稿")
            runCurrent()
            restarted.retryFailedDraftCreation(clientA)
            runCurrent()
            assertEquals("当前新建页草稿", restarted.state.value.draft)
            assertEquals(listOf(creationA), repo.isolatedCreations)
            assertEquals(listOf(clientB), restarted.state.value.failedDraftCreations.map { it.clientMessageId })
            assertEquals(listOf(creationB), store.checkpoint?.failedDraftCreations?.mapNotNull { it.creationClientId })
        } finally {
            restarted.close()
        }
    }

    @Test
    fun `纯文字首发仍在建会话时新建下一页落盘保留甲原稿且成功后自动移除`() = runTest {
        val repo = LazyCreationRepo()
        val store = MemoryStore()
        val first = newController(repo, upload = null, store = store)
        val gate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = gate
        val clientA: String
        val creationA: String
        try {
            runCurrent()
            first.startDraftThread("work")
            first.editDraft("甲在途纯文字原稿")
            clientA = requireNotNull(first.enqueueDraft())
            runCurrent()
            creationA = repo.creations.single()

            // 暂停甲创建期间新建乙并输入正文，强制落盘检查点。
            first.startDraftThread("home")
            first.editDraft("乙草稿内容")
            first.flushPendingPersistence()
            val saved = requireNotNull(store.checkpoint)
            assertEquals("乙草稿内容", saved.draft)
            val keptA = saved.failedDraftCreations.single { it.submission.clientMessageId == clientA }
            assertEquals("甲在途纯文字原稿", keptA.submission.text)
            assertEquals(creationA, keptA.creationClientId)
            assertEquals("work", keptA.targetFolderId)
            // 创建中尚未结束，同进程内禁止误重试或取回覆盖乙。
            assertFalse(first.restoreFailedDraftCreation(clientA))

            // 若宿主随后成功回包并落盘 LocalSendAtom，则自动移除该恢复记录。
            gate.complete(Unit)
            runCurrent()
            first.flushPendingPersistence()
            assertTrue(store.checkpoint?.failedDraftCreations.orEmpty().none { it.submission.clientMessageId == clientA })
            assertEquals("乙草稿内容", first.state.value.draft)
        } finally {
            gate.complete(Unit)
            first.close()
        }
    }

    private fun TestScope.captureFailedDraft(
        controller: WorkbenchController,
        repo: LazyCreationRepo,
        folderId: String,
        text: String,
        command: String? = null,
    ): Pair<String, String> {
        val gate = CompletableDeferred<Unit>()
        repo.pauseNextCreate = gate
        repo.failNextCreate = true
        controller.startDraftThread(folderId)
        controller.editDraft(text)
        if (command != null) runCurrent()
        command?.let(controller::selectCommand)
        val clientId = requireNotNull(controller.enqueueDraft())
        runCurrent()
        val creationId = repo.creations.last()
        controller.openThread("conv_existing")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        return clientId to creationId
    }

    private fun sampleSelection() = LocalAttachmentSelection(
        filename = "draft-a.png",
        mediaType = "image/png",
        contentSource = AttachmentContentSource { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
    )

    private fun TestScope.newController(
        repo: LazyCreationRepo,
        upload: MutableStateFlow<AttachmentDraftState>?,
        store: MemoryStore? = null,
        catalogVersion: String = "v1",
    ) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repo,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion(catalogVersion), listOf(AgentCommand("\$tdd", "测试")))
        },
        supportsMessageBatches = true,
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        attachmentCoordinator = upload?.let(::PreparedAttachmentCoordinator),
        persistence = store,
        persistenceDispatcher = StandardTestDispatcher(testScheduler),
        supportsConversationManagement = true,
        lazyDraftCreation = true,
        restoreLastThread = false,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class PreparedAttachmentCoordinator(
        private val state: MutableStateFlow<AttachmentDraftState>,
    ) : AttachmentDraftCoordinator {
        override suspend fun prepare(selection: LocalAttachmentSelection) = AttachmentDraft(
            id = state.value.draftId,
            filename = selection.filename,
            mediaType = selection.mediaType,
            sizeBytes = 3L,
            sha256 = "sha256:" + "0".repeat(64),
            state = state.value.state,
        )

        override suspend fun armSubmission(draftId: String, revision: Long) = PendingSubmissionIntent(
            intentId = SubmitIntentId("intent_$draftId"),
            clientMessageId = ClientMessageId("client_$draftId"),
            draftRevision = revision,
            text = "",
        )

        override suspend fun cancelSubmission(intentId: String) = CancelSubmissionResult(true)
        override fun observe(draftId: String): Flow<AttachmentDraftState> = state
        override fun retry(draftId: String) = Unit
        override suspend fun discard(draftId: String) = Unit
        override suspend fun releaseAfterSubmit(draftId: String) = Unit
        override fun remoteAttachmentId(draftId: String) = "remote_$draftId"
    }

    private class MemoryStore : WorkbenchPersistence {
        var checkpoint: WorkbenchCheckpoint? = null
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) { this.atoms[conversationId] = atoms }
    }

    private class LazyCreationRepo : ConversationRepository {
        val creations = mutableListOf<String>()
        val isolatedCreations = mutableListOf<String>()
        val sentMessages = mutableListOf<Pair<String, OutgoingMessage>>()
        var pauseNextCreate: CompletableDeferred<Unit>? = null
        var failNextCreate = false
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
            return finishCreation(creations.size + isolatedCreations.size)
        }

        override suspend fun createIsolatedConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            isolatedCreations += clientConversationId
            return finishCreation(creations.size + isolatedCreations.size)
        }

        private suspend fun finishCreation(index: Int): Conversation {
            val gate = pauseNextCreate
            pauseNextCreate = null
            gate?.await()
            if (failNextCreate) {
                failNextCreate = false
                error("CREATE_REJECTED")
            }
            return Conversation(ConversationId("conv_created_$index"), "新会话$index", 2L)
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
