package com.openandroidintelligence.conversation.state

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamHealthSource
import com.openandroidintelligence.conversation.ports.AgentCommand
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
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 覆盖 Issue #376 新建会话 0ms 本地空白草稿页状态机、防劫持与首条消息原子懒创建。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkbenchDraftSessionTest {

    @get:Rule
    val compose = createComposeRule()

    private val defaultCommands = listOf(
        AgentCommand("/plan", "制定执行计划"),
        AgentCommand("\$tdd", "执行红绿测试流程"),
    )

    @Test
    fun `startDraftThread零延迟秒开且不发RPC不落盘并保留原会话快照与草稿`() = runTest {
        val repo = DraftFakeRepo()
        val store = CountingPersistence()
        val health = MutableHealthSource()
        val activeCallbacks = mutableListOf<String?>()
        var catalogCalls = 0
        val controller = newController(
            repo = repo,
            store = store,
            health = health,
            onActiveChanged = { activeCallbacks += it },
            onCatalogLoad = { catalogCalls += 1 },
        )
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()
        controller.editDraft("会话A未发送草稿")
        health.streamFailureDetail.value = ConversationStreamFailure(
            conversationId = "conv_a",
            failure = ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, code = "TIMEOUT"),
        )
        health.streamFailure.value = "STREAM_ERR"
        runCurrent()
        val previousDraftEpoch = controller.state.value.draftEpoch
        val previousTimelineEpoch = controller.state.value.timelineRequestEpoch
        val threadsBefore = (controller.state.value.threads as Loadable.Ready).value
        val savesBefore = store.saveCount
        val catalogBefore = catalogCalls

        controller.startDraftThread(folderId = "work")

        assertCleanDraftState(controller.state.value, previousDraftEpoch, previousTimelineEpoch, threadsBefore)
        assertEquals(savesBefore, store.saveCount)
        assertTrue(repo.creations.isEmpty())
        assertEquals(null, activeCallbacks.last())
        runCurrent()
        assertTrue(catalogCalls > catalogBefore)

        // 切回原会话时草稿完整保留，且草稿态标志已清除。
        controller.openThread("conv_a")
        runCurrent()
        assertEquals("conv_a", controller.state.value.activeThreadId)
        assertFalse(controller.state.value.isDraftSession)
        assertNull(controller.state.value.draftTargetFolderId)
        assertEquals("会话A未发送草稿", controller.state.value.draft)
        controller.close()
    }

    private fun assertCleanDraftState(
        state: WorkbenchUiState,
        previousDraftEpoch: Long,
        previousTimelineEpoch: Long,
        threadsBefore: List<ConversationSummary>,
    ) {
        assertNull(state.activeThreadId)
        assertTrue(state.isDraftSession)
        assertEquals("work", state.draftTargetFolderId)
        assertEquals("", state.activeThreadTitle)
        assertEquals("", state.draft)
        assertEquals(previousDraftEpoch + 1, state.draftEpoch)
        assertTrue(state.timelineRequestEpoch > previousTimelineEpoch)
        assertEquals(Loadable.Empty, state.timeline)
        assertTrue(state.historyHydrated)
        assertTrue(state.pendingBatch.isEmpty())
        assertTrue(state.pendingDeliveries.isEmpty())
        assertEquals(GenerationState.IDLE, state.generation)
        assertEquals(ComposerState.EDITING, state.composer)
        assertNull(state.streamFailureDetail)
        assertNull(state.notice)
        assertFalse(state.creatingThread)
        assertEquals(threadsBefore, (state.threads as Loadable.Ready).value)
    }

    @Test
    fun `lazyDraftCreation开启时createThread直接委托秒开草稿且关闭后忽略`() = runTest {
        val repo = DraftFakeRepo()
        val store = CountingPersistence()
        val controller = newController(repo = repo, store = store, lazyDraftCreation = true)
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()
        val savesBefore = store.saveCount

        controller.createThread()

        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)
        assertFalse(controller.state.value.creatingThread)
        assertTrue(repo.creations.isEmpty())
        assertEquals(savesBefore, store.saveCount)

        controller.close()
        val closedEpoch = controller.state.value.timelineRequestEpoch
        controller.startDraftThread("work")
        assertEquals(closedEpoch, controller.state.value.timelineRequestEpoch)
    }

    @Test
    fun `管理会话进行中时忽略startDraftThread`() = runTest {
        val repo = DraftFakeRepo().apply { organizationUpdateGate = CompletableDeferred() }
        val controller = newController(repo = repo, supportsManagement = true)
        runCurrent()
        controller.openThread("conv_a")
        runCurrent()

        controller.createFolder("临时目录")
        runCurrent()
        assertTrue(controller.state.value.managingThreads)

        controller.startDraftThread("work")
        assertEquals("conv_a", controller.state.value.activeThreadId)
        assertFalse(controller.state.value.isDraftSession)
        repo.organizationUpdateGate!!.complete(Unit)
        runCurrent()
        controller.close()
    }

    @Test
    fun `后台刷新会话列表与延迟恢复检查点均不得劫持0ms草稿页`() = runTest {
        val repo = DraftFakeRepo().apply { listGate = CompletableDeferred() }
        val savedCheckpoint = WorkbenchCheckpoint(
            threads = listOf(ConversationSummary(ConversationId("conv_saved"), "已保存", 10L)),
            threadId = "conv_saved",
            title = "已保存",
            messages = listOf(TimelineMessage("m1", "assistant", listOf(MessagePart.Text("历史")), 1L, "CONFIRMED")),
            revisions = emptyMap(),
            draft = "",
            draftRevision = 0L,
            attachments = emptyList(),
            submission = null,
            renamedThreads = emptySet(),
            eventIds = emptySet(),
            batches = emptyList(),
        )
        val store = CountingPersistence(initial = savedCheckpoint)
        val controller = newController(repo = repo, store = store, restoreLastThread = false)

        controller.startDraftThread()
        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)

        // 后台列表返回不得把用户从草稿页强行切到首会话。
        repo.listGate!!.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)

        // 异步落盘检查点不得把延迟检查点的旧会话重新盖到草稿页上。
        controller.flushPendingPersistence()
        assertNull(store.checkpoint?.threadId)
        assertTrue(controller.state.value.isDraftSession)
        controller.close()
    }

    @Test
    fun `草稿页切走再切回保留输入草稿`() = runTest {
        val repo = DraftFakeRepo()
        val controller = newController(repo = repo)
        runCurrent()

        controller.startDraftThread("work")
        controller.editDraft("草稿页保留输入")
        controller.openThread("conv_a")
        runCurrent()

        assertEquals("conv_a", controller.state.value.activeThreadId)
        assertFalse(controller.state.value.isDraftSession)
        assertNull(controller.state.value.draftTargetFolderId)
        assertEquals("", controller.state.value.draft)

        controller.startDraftThread()
        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)
        assertEquals("草稿页保留输入", controller.state.value.draft)
        controller.close()
    }

    @Test
    fun `草稿页发送首条技能命令按目标文件夹原子懒创建并清空草稿槽位`() = runTest {
        val repo = DraftFakeRepo()
        val store = CountingPersistence()
        val controller = newController(repo = repo, store = store, supportsManagement = true, lazyDraftCreation = true)
        runCurrent()

        controller.selectFolder("work")
        controller.startDraftThread()
        // 发送前切换侧栏筛选目录，首条消息仍须归属发起草稿时的目标文件夹。
        controller.selectFolder("home")
        controller.editDraft("\$tdd 修复草稿")
        assertTrue(repo.creations.isEmpty())
        val savesBeforeSend = store.saveCount

        controller.sendDraft()
        runCurrent()

        assertEquals(1, repo.creations.size)
        assertTrue(store.saveCount > savesBeforeSend)
        assertEquals("conv_created", controller.state.value.activeThreadId)
        assertFalse(controller.state.value.isDraftSession)
        assertNull(controller.state.value.draftTargetFolderId)
        assertEquals("work", repo.organization.assignments["conv_created"])
        assertEquals(1, repo.sentMessages.size)
        assertEquals("conv_created", repo.sentMessages.single().first)
        assertEquals(
            MessagePart.Command(rawText = "\$tdd 修复草稿", catalogVersion = CatalogVersion("v1")),
            repo.sentMessages.single().second.command,
        )

        // 首条消息创建成功后已移除 composerDrafts[null]，再次打开草稿页必须为空。
        controller.startDraftThread()
        assertEquals("", controller.state.value.draft)
        assertNotEquals("conv_created", controller.state.value.activeThreadId)
        controller.close()
    }

    @Test
    fun `草稿页首条消息创建失败保留草稿态目标文件夹与输入文本`() = runTest {
        val repo = DraftFakeRepo().apply { createFailure = true }
        val controller = newController(repo = repo, supportsManagement = true, lazyDraftCreation = true)
        runCurrent()

        controller.startDraftThread("work")
        controller.editDraft("发送失败保留草稿")
        controller.sendDraft()
        runCurrent()

        assertNull(controller.state.value.activeThreadId)
        assertTrue(controller.state.value.isDraftSession)
        assertEquals("work", controller.state.value.draftTargetFolderId)
        assertEquals("发送失败保留草稿", controller.state.value.draft)
        // 首发建会话被拒，输入框已恢复，时间线不得再保留等待接收的同一条消息。
        assertTrue(controller.state.value.pendingBatch.isEmpty())
        assertTrue(controller.state.value.timeline.let { it == Loadable.Empty || it is Loadable.Ready && it.value.isEmpty() })
        assertTrue(repo.sentMessages.isEmpty())
        controller.close()
    }

    @Test
    fun `草稿页欢迎视图隐藏新建对话按钮但保留快捷命令芯片`() = runTest {
        val repo = DraftFakeRepo()
        val controller = newController(repo = repo, lazyDraftCreation = true, restoreLastThread = false)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val newChatLabel = context.getString(UiR.string.conv_workbench_cd_new_conversation)
        val welcomeButton = hasText(newChatLabel) and hasAnyAncestor(hasTestTag("chat-welcome-empty"))

        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(411.dp, 891.dp)) {
                    WorkbenchScreen(
                        controller = controller,
                        gatewayLabel = "gateway",
                        onOpenSettings = {},
                        onPickCamera = {},
                        onPickGallery = {},
                        onPickDocument = {},
                        onVoiceInput = {},
                        onLogout = {},
                    )
                }
            }
        }

        runCurrent()
        compose.waitForIdle()
        // 非草稿态空首页仍保留“新建对话”按钮。
        compose.onNodeWithTag("chat-welcome-empty").assertIsDisplayed()
        compose.onNode(welcomeButton).assertIsDisplayed()

        // 切入 0ms 草稿态后隐藏冗余“新建对话”按钮，并保留 `/` 与 `$` 快捷命令芯片。
        controller.startDraftThread()
        runCurrent()
        compose.waitForIdle()
        compose.onNodeWithTag("chat-welcome-empty").assertIsDisplayed()
        compose.onNode(welcomeButton).assertDoesNotExist()
        compose.onNodeWithText("/plan").assertIsDisplayed()
        compose.onNodeWithText("\$tdd").assertIsDisplayed()
        controller.close()
    }

    @Test fun `同一调度周期连续发送两份草稿时各自绑定独立的创建意图和正文`() = runTest {
        verifyIndependentCreations(firstIsDraft = true)
    }

    @Test fun `空白首页首发与随后新建的草稿不能共用创建任务`() = runTest {
        verifyIndependentCreations(firstIsDraft = false)
    }

    private fun TestScope.verifyIndependentCreations(firstIsDraft: Boolean) {
        val repo = DraftFakeRepo()
        val controller = newController(repo, lazyDraftCreation = true, restoreLastThread = false)
        runCurrent()
        try {
            // 刻意不给首次派发协程运行机会。
            listOf("first", "second").forEachIndexed { index, body ->
                if (firstIsDraft || index != 0) controller.createThread()
                controller.editDraft(body)
                controller.sendDraft()
            }
            runCurrent()
            assertEquals(2, repo.creations.distinct().size)
            assertEquals(mapOf("conv_created" to "first", "conv_created_2" to "second"),
                repo.sentMessages.associate { (id, message) -> id to message.text })
            assertEquals("conv_created_2", controller.state.value.activeThreadId)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.newController(
        repo: DraftFakeRepo,
        store: CountingPersistence? = null,
        health: StreamHealthSource? = null,
        supportsManagement: Boolean = false,
        lazyDraftCreation: Boolean = false,
        restoreLastThread: Boolean = true,
        onActiveChanged: (String?) -> Unit = {},
        onCatalogLoad: () -> Unit = {},
    ) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repo,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog {
                onCatalogLoad()
                return AgentCommandCatalog(CatalogVersion("v1"), defaultCommands)
            }
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        persistence = store,
        persistenceDispatcher = StandardTestDispatcher(testScheduler),
        streamHealthSource = health,
        supportsConversationManagement = supportsManagement,
        lazyDraftCreation = lazyDraftCreation,
        restoreLastThread = restoreLastThread,
        onActiveThreadChanged = onActiveChanged,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class MutableHealthSource : StreamHealthSource {
        override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
        override val streamFailure = MutableStateFlow<String?>(null)
        override val streamFailureDetail = MutableStateFlow<ConversationStreamFailure?>(null)
    }

    private class CountingPersistence(initial: WorkbenchCheckpoint? = null) : WorkbenchPersistence {
        var checkpoint: WorkbenchCheckpoint? = initial
        var saveCount = 0
        private val atoms = mutableMapOf<String, List<LocalSendAtom>>()

        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) {
            saveCount += 1
            this.checkpoint = checkpoint
        }

        override fun loadSendAtoms(conversationId: String) = atoms[conversationId].orEmpty()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) {
            this.atoms[conversationId] = atoms
        }
    }

    private class DraftFakeRepo : ConversationRepository {
        val creations = mutableListOf<String>()
        val sentMessages = mutableListOf<Pair<String, OutgoingMessage>>()
        var listGate: CompletableDeferred<Unit>? = null
        var organizationUpdateGate: CompletableDeferred<Unit>? = null
        var createFailure = false
        var organization = ConversationOrganization(
            revision = 1L,
            folders = listOf(ConversationFolder("work", "Work"), ConversationFolder("home", "Home")),
        )
        private val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage {
            listGate?.await()
            return ConversationPage(
                listOf(ConversationSummary(ConversationId("conv_a"), "会话A", 1L)),
                null,
            )
        }

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            creations += clientConversationId
            if (createFailure) error("CREATE_FAILED")
            val id = if (creations.size == 1) "conv_created" else "conv_created_${creations.size}"
            return Conversation(ConversationId(id), "新对话", 2L)
        }

        override suspend fun readOrganization() = organization

        override suspend fun updateOrganization(
            expectedRevision: Long,
            organization: ConversationOrganization,
        ): ConversationOrganization {
            organizationUpdateGate?.await()
            this.organization = organization.copy(revision = expectedRevision + 1)
            return this.organization
        }

        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)

        override suspend fun submitMessage(message: OutgoingMessage) = submitMessage("conv_a", message)

        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance {
            sentMessages += conversationId to message
            return MessageAcceptance("msg_${sentMessages.size}", message.clientMessageId.value)
        }

        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId, emptyMap())

        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = events

        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
