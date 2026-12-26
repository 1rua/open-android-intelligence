package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.model.ConversationId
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
import com.openandroidintelligence.conversation.state.SavedFailedDraftCreation
import com.openandroidintelligence.conversation.state.SavedSubmission
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchPersistence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 校验工作台底部输入坞针对多条重启恢复失败原稿提供“取回”入口，且绝不覆盖非空输入。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class WorkbenchFailedDraftRestoreUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun close() {
        scope.cancel()
    }

    @Test
    fun `多条切走失败草稿重启恢复后通过UI取回仅填入空白输入框且不覆盖非空输入`() {
        val store = MemoryStore(failedDraftCheckpoint())
        val controller = newController(store)
        try {
            compose.setContent {
                MaterialTheme { WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}) }
            }
            compose.onNodeWithText("失败原稿甲").assertExists()
            compose.onNodeWithText("失败原稿乙").assertExists()
            compose.onAllNodesWithText("取回").onFirst().assertIsNotEnabled()
            compose.onAllNodesWithText("取回").onFirst().performClick()
            compose.runOnIdle {
                assertEquals("已有未发送输入", controller.state.value.draft)
                assertEquals(2, controller.state.value.failedDraftCreations.size)
            }

            compose.runOnIdle { controller.editDraft("") }
            compose.onAllNodesWithText("取回").onFirst().assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals("失败原稿甲", controller.state.value.draft)
                assertEquals("work", controller.state.value.draftTargetFolderId)
                assertEquals(listOf("cm_b"), controller.state.value.failedDraftCreations.map { it.clientMessageId })
                assertTrue(store.checkpoint?.failedDraftCreations?.map { it.submission.clientMessageId } == listOf("cm_b"))
            }
        } finally {
            controller.close()
        }
    }

    @Test
    fun `乙正在创建暂停期间UI取回按钮禁用且重试中显示正在发送并禁用按钮`() {
        val gate = CompletableDeferred<Unit>()
        val repo = DummyRepo(pauseCreate = gate)
        val store = MemoryStore(failedDraftCheckpoint().copy(draft = ""))
        val controller = newController(store, repo)
        try {
            compose.setContent {
                MaterialTheme { WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}) }
            }
            // 点甲重试并暂停独立创建：按钮应禁用且状态文案为“正在发送”。
            compose.onAllNodesWithText("重试").onFirst().assertIsEnabled().performClick()
            compose.waitForIdle()
            compose.onNodeWithText("正在发送").assertExists()
            compose.onAllNodesWithText("取回").onFirst().assertIsNotEnabled()
            compose.onAllNodesWithText("重试").onFirst().assertIsNotEnabled()
            gate.complete(Unit)
            compose.waitForIdle()

            // 新建乙并暂停乙的创建（输入框已清空）：剩余失败稿乙的“取回”按钮仍必须禁用。
            val betaGate = CompletableDeferred<Unit>()
            repo.pauseCreate = betaGate
            compose.runOnIdle {
                controller.editDraft("新建乙")
                controller.enqueueDraft()
            }
            compose.waitForIdle()
            assertEquals("", controller.state.value.draft)
            compose.onAllNodesWithText("取回").onFirst().assertIsNotEnabled()
            betaGate.complete(Unit)
        } finally {
            gate.complete(Unit)
            controller.close()
        }
    }

    private fun failedDraftCheckpoint() = WorkbenchCheckpoint(
        threads = emptyList(), threadId = null, title = "", messages = emptyList(), revisions = emptyMap(),
        draft = "已有未发送输入", draftRevision = 1L, attachments = emptyList(), submission = null,
        renamedThreads = emptySet(), eventIds = emptySet(),
        failedDraftCreations = listOf(
            SavedFailedDraftCreation(SavedSubmission("失败原稿甲", emptyList(), 1L, null, "cm_a"),
                errorCode = "RPC_TIMEOUT", targetFolderId = "work", creationClientId = "cconv_a"),
            SavedFailedDraftCreation(SavedSubmission("失败原稿乙", emptyList(), 2L, null, "cm_b"),
                errorCode = "CREATE_REJECTED", targetFolderId = "home", creationClientId = "cconv_b"),
        ),
    )

    private fun newController(store: MemoryStore, repo: DummyRepo = DummyRepo()) = WorkbenchController(
        scope = scope, repository = repo,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(com.openandroidintelligence.conversation.model.CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        persistence = store, persistenceDispatcher = Dispatchers.Main.immediate,
        lazyDraftCreation = true, restoreLastThread = false,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class MemoryStore(var checkpoint: WorkbenchCheckpoint?) : WorkbenchPersistence {
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override fun loadSendAtoms(conversationId: String) = emptyList<LocalSendAtom>()
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) = Unit
    }

    private class DummyRepo(var pauseCreate: CompletableDeferred<Unit>? = null) : ConversationRepository {
        private var created = 0
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(listOf(ConversationSummary(com.openandroidintelligence.conversation.model.ConversationId("c1"), "会话", 1L)), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation {
            val gate = pauseCreate
            pauseCreate = null
            gate?.await()
            created++
            return Conversation(com.openandroidintelligence.conversation.model.ConversationId("c_new_$created"), "新会话", 2L)
        }
        override suspend fun createIsolatedConversation(scope: ConversationScope, clientConversationId: String) =
            createConversation(scope, clientConversationId)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("m1", message.clientMessageId.value)
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
