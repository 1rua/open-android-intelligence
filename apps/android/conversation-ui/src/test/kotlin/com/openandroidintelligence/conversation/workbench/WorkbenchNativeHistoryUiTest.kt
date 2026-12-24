package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalTimelineCorruptionException
import com.openandroidintelligence.conversation.model.LocalTimelineReadException
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.AwaitableWorkbenchPersistence
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.conversation.state.WorkbenchController
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class WorkbenchNativeHistoryUiTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repository = HistoryRepository()
    private val disk = HistoryDisk()
    private val controller = WorkbenchController(scope, repository, object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("v1"), emptyList())
    }, { ConversationScope("profile", "gateway", "account", "install") }, persistence = disk,
        persistenceDispatcher = Dispatchers.Main.immediate)

    @After
    fun close() {
        controller.close()
        scope.cancel()
    }

    @Test
    fun `冷打开历史显示提示词和回答`() {
        repository.replies[HISTORY] = Result.success(historyPage())
        showWorkbench()

        open(HISTORY)

        assertHistoryVisible()
    }

    @Test
    fun `过程行与宿主消息编号撞名时工作台仍可展开过程卡`() {
        val (prompt, answer) = historyPage().messages
        val process = answer.copy(id = "prepare", generationId = "turn",
            parts = listOf(MessagePart.Text("<tool_call name=\"read_file\"><command>read</command></tool_call>")))
        val final = answer.copy(id = "turn-process-row:prepare", timestamp = 3L,
            generationId = "turn", replyPhase = ReplyPhase.FINAL)
        repository.replies[HISTORY] = Result.success(TimelinePage(listOf(prompt, process, final), null))
        showWorkbench()
        open(HISTORY)

        compose.onNodeWithTag(processRevealKey("prepare")).performClick()
        compose.onNodeWithText("[read_file]").assertIsDisplayed()
        compose.onNodeWithText(ANSWER).assertIsDisplayed()
    }

    @Test
    fun `同一正文修订的历史补图仍进入工作台`() {
        repository.replies[HISTORY] = Result.success(historyPage(answerRevision = 5L))
        showWorkbench()
        open(HISTORY)

        retryWithArchiveImage(answerRevision = 5L)

        assertHistoryVisible()
        assertAnswerImages("archive-image")
    }

    @Test
    fun `过期历史补图不会覆盖已显示的新修订正文`() {
        repository.replies[HISTORY] = Result.success(historyPage(answerRevision = 6L))
        showWorkbench()
        open(HISTORY)

        retryWithArchiveImage(answerRevision = 5L, answer = "旧归档正文")

        assertHistoryVisible()
        assertAnswerImages()
    }

    private fun retryWithArchiveImage(answerRevision: Long, answer: String = ANSWER) {
        val page = historyPage(answerRevision)
        val (prompt, reply) = page.messages
        val parts = listOf(MessagePart.Text(answer), MessagePart.Attachment(AttachmentDraftId("archive-image"), "archive.png", "image/png"))
        compose.runOnIdle {
            repository.replies[HISTORY] = Result.success(page.copy(messages = listOf(prompt, reply.copy(parts = parts))))
            controller.retryTimeline()
        }
    }

    private fun assertAnswerImages(vararg ids: String) {
        compose.runOnIdle {
            val state = controller.state.value.displayedTimeline as Loadable.Ready
            val entry = state.value.single { it.key == "answer" }
            assertEquals(ids.toList(), entry.attachments.map { it.draftId })
        }
    }

    @Test
    fun `宿主未返回历史时可重试并显示补回的正文`() {
        repository.replies[HISTORY] = historyNotReturned()
        showWorkbench()

        open(HISTORY)

        assertHistoryFailurePanel(NO_HISTORY)
        compose.runOnIdle { repository.replies[HISTORY] = Result.success(historyPage()) }
        compose.onNodeWithText("重试").performClick()
        assertHistoryVisible()
        compose.onNodeWithText(NO_HISTORY).assertDoesNotExist()
    }

    @Config(qualifiers = "en-rUS-w411dp-h891dp-420dpi")
    @Test
    fun `英文历史失败页显示英文标题且能重试`() {
        repository.replies[HISTORY] = historyNotReturned()
        showWorkbench()
        open(HISTORY)

        compose.onNodeWithText("Unable to load").assertIsDisplayed()
        compose.onNodeWithText("The host did not return history for this conversation.").assertDoesNotExist()
        compose.runOnIdle { repository.replies[HISTORY] = Result.success(historyPage()) }
        compose.onNodeWithText("Retry").assertIsDisplayed().performClick()
        assertHistoryVisible()
    }

    @Test
    fun `冷开宿主未返回历史时显示磁盘正文并可重试`() = assertColdCacheRetry(historyNotReturned(), NO_HISTORY)

    @Test
    fun `冷开 Pi 历史格式失败时显示磁盘正文并可重试`() = assertColdCacheRetry(
        Result.failure(ConversationHistoryFailureException(ConversationFailure(ConversationFailureOrigin.LOCAL, "INVALID_WIRE_JSON"))),
        "Pi 历史记录格式异常，暂时无法显示",
    )

    @Test
    fun `成功返回的真正空历史显示欢迎页`() {
        showWorkbench()

        open(EMPTY)

        compose.onNodeWithText(WELCOME).assertIsDisplayed()
        compose.onNodeWithText(NO_HISTORY).assertDoesNotExist()
    }

    @Test
    fun `宿主未返回历史时保留缓存正文并可重试`() {
        repository.replies[HISTORY] = Result.success(historyPage())
        showWorkbench()
        open(HISTORY)
        assertHistoryVisible()
        open(EMPTY)

        compose.runOnIdle { repository.replies[HISTORY] = historyNotReturned() }
        open(HISTORY)

        assertHistoryVisible()
        compose.onNodeWithText(NO_HISTORY).assertIsDisplayed()
        compose.onNodeWithText("暂时无法加载").assertDoesNotExist()
        compose.runOnIdle { repository.replies[HISTORY] = Result.success(historyPage()) }
        compose.onNodeWithText("重试").performClick()
        assertHistoryVisible()
        compose.onNodeWithText(NO_HISTORY).assertDoesNotExist()
    }

    @Test
    fun `只有文件改动的历史在重读失败后仍可查看`() {
        val file = FileChangeEntry("source.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 1)
        val diff = TurnFileChangeSummary(listOf(file), 1, 1, authoritativeTurnDiff = true)
        repository.replies[HISTORY] = Result.success(TimelinePage(emptyList(), null, turnFileChanges = mapOf("turn" to diff)))
        showWorkbench()
        open(HISTORY)
        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()

        compose.runOnIdle {
            repository.replies[HISTORY] = historyNotReturned()
            controller.retryTimeline()
        }

        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        assertHistoryFailurePanel(NO_HISTORY)
    }

    @Test
    fun `空缓存不会掩盖宿主未返回历史的失败`() {
        showWorkbench()
        open(HISTORY)
        compose.onNodeWithText(WELCOME).assertIsDisplayed()
        open(EMPTY)

        compose.runOnIdle { repository.replies[HISTORY] = historyNotReturned() }
        open(HISTORY)

        assertHistoryFailurePanel(NO_HISTORY)
    }

    @Test
    fun `Pi 本地校验失败只显示通用标题和重试`() = assertHistoryFailure(
        ConversationFailureOrigin.LOCAL, "REMOTE_INVALID_RESPONSE", "Pi 历史记录格式异常，暂时无法显示",
    )

    @Test
    fun `Pi 历史分片包含非法 JSON 时只显示通用标题和重试`() = assertHistoryFailure(
        ConversationFailureOrigin.LOCAL, "INVALID_WIRE_JSON", "Pi 历史记录格式异常，暂时无法显示",
    )

    @Test
    fun `Pi 传输中断只显示通用标题和重试`() = assertHistoryFailure(
        ConversationFailureOrigin.LOCAL_TRANSPORT, "TRANSPORT_CLOSED", "客户端连接出现问题，请检查连接后重试。",
    )

    @Test
    fun `Pi 读取被宿主拒绝不展示宿主诊断`() = assertHistoryFailure(
        ConversationFailureOrigin.REMOTE, "REMOTE_INVALID_RESPONSE", "宿主拒绝了此次历史读取",
    )

    @Test
    fun `离线没有可用历史时只显示失败标题和重试`() {
        showWorkbench()
        compose.runOnIdle { controller.setRemoteConversationOnline(false) }

        open(HISTORY)

        assertHistoryFailurePanel(NO_LOCAL_HISTORY)
    }

    @Test
    fun `离线时间线损坏时只显示失败标题且重试可恢复正文`() {
        disk.timelineFailure = damagedTimeline()
        showWorkbench()
        compose.runOnIdle { controller.setRemoteConversationOnline(false) }

        open(HISTORY)

        assertHistoryFailurePanel(NO_LOCAL_HISTORY, ORIGINAL_FALLBACK)
        compose.onNodeWithText("LOCAL_HISTORY_FAILED", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            disk.timelineFailure = null
            disk.page = historyPage()
        }
        compose.onNodeWithText("重试").performClick()
        assertHistoryVisible()
    }

    @Test
    fun `本地时间线读取事务失败只显示历史失败标题和重试`() {
        disk.timelineFailure = LocalTimelineReadException(IOException("MIRROR_COMMIT_FAILED"))
        showWorkbench()

        open(HISTORY)

        assertHistoryFailurePanel(NO_LOCAL_HISTORY, ORIGINAL_FALLBACK)
        compose.onNodeWithText("LOCAL_HISTORY_FAILED", substring = true).assertDoesNotExist()
        compose.onNodeWithText("MIRROR_COMMIT_FAILED", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            disk.timelineFailure = null
            repository.replies[HISTORY] = Result.success(historyPage())
        }
        compose.onNodeWithText("重试").performClick()
        assertHistoryVisible()
    }

    @Test
    fun `冷打开遇到坏镜像仍显示在线历史正文`() {
        disk.timelineFailure = damagedTimeline()
        repository.replies[HISTORY] = Result.success(historyPage())
        showWorkbench()

        open(HISTORY)

        assertHistoryVisible()
    }

    @Test
    fun `坏镜像仍在时可重试读取在线历史`() {
        disk.timelineFailure = damagedTimeline()
        repository.replies[HISTORY] = historyNotReturned()
        showWorkbench()
        open(HISTORY)

        assertHistoryFailurePanel(NO_HISTORY)
        compose.runOnIdle { repository.replies[HISTORY] = Result.success(historyPage()) }
        compose.onNodeWithText("重试").performClick()

        assertHistoryVisible()
    }

    @Test
    fun `发送记录读取失败时仍停止历史恢复`() {
        disk.sendAtomFailure = IllegalStateException("MIRROR_CORRUPTED")
        repository.replies[HISTORY] = Result.success(historyPage())
        showWorkbench()

        open(HISTORY)

        compose.onNodeWithText(ORIGINAL_FALLBACK).assertIsDisplayed()
        compose.onNodeWithText(ANSWER).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, repository.historyReads) }
    }

    @Test
    fun `合并旧发送记录报同名错误时仍停止历史恢复`() {
        disk.timelineFailure = IllegalStateException("MIRROR_CORRUPTED")
        repository.replies[HISTORY] = Result.success(historyPage())
        showWorkbench()

        open(HISTORY)

        compose.onNodeWithText(ORIGINAL_FALLBACK).assertIsDisplayed()
        compose.onNodeWithText(ANSWER).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, repository.historyReads) }
    }

    @Test
    fun `通用历史读取错误只显示失败标题和重试`() {
        repository.replies[HISTORY] = Result.failure(IllegalStateException("REMOTE_RESPONSE_UNAVAILABLE"))
        showWorkbench()

        open(HISTORY)

        assertHistoryFailurePanel(ORIGINAL_FALLBACK)
    }

    @Test
    fun `历史读取中的普通结构化会话错误不显示诊断副标题`() {
        repository.replies[HISTORY] = Result.failure(ConversationFailureException(
            ConversationFailure(ConversationFailureOrigin.REMOTE, "REMOTE_INVALID_RESPONSE", message = PRIVATE_DIAGNOSTIC),
        ))
        showWorkbench()

        open(HISTORY)

        assertHistoryFailurePanel(ORIGINAL_FALLBACK, "宿主拒绝了此次历史读取")
        compose.onNodeWithText(PRIVATE_DIAGNOSTIC, substring = true).assertDoesNotExist()
    }

    private fun assertColdCacheRetry(failure: Result<TimelinePage>, expected: String) {
        val full = historyPage()
        disk.page = full.copy(messages = full.messages.take(1), hasCompleteHistory = false, hasRecentHistory = false)
        val firstRead = CompletableDeferred<Unit>()
        repository.readGate = firstRead
        repository.replies[HISTORY] = failure
        showWorkbench()
        open(HISTORY)

        compose.onNodeWithText("正在加载").assertIsDisplayed()
        compose.onNodeWithText(PROMPT).assertDoesNotExist()
        compose.runOnIdle { firstRead.complete(Unit) }
        compose.onNodeWithText(PROMPT).assertIsDisplayed()
        compose.onNodeWithText(ANSWER).assertDoesNotExist()
        compose.onNodeWithText(expected).assertIsDisplayed()
        compose.onNodeWithText("暂时无法加载").assertDoesNotExist()

        compose.runOnIdle { repository.replies[HISTORY] = Result.success(full) }
        compose.onNodeWithText("重试").performClick()
        assertHistoryVisible()
        compose.onNodeWithText(expected).assertDoesNotExist()
    }

    private fun assertHistoryFailure(origin: ConversationFailureOrigin, code: String, previousSubtitle: String) {
        repository.replies[HISTORY] = Result.failure(ConversationHistoryFailureException(
            ConversationFailure(origin, code, message = PRIVATE_DIAGNOSTIC, rawText = PRIVATE_DIAGNOSTIC),
        ))
        showWorkbench()

        open(HISTORY)

        assertHistoryFailurePanel(previousSubtitle, ORIGINAL_FALLBACK)
        compose.onNodeWithText(PRIVATE_DIAGNOSTIC, substring = true).assertDoesNotExist()
        compose.onNodeWithText(code, substring = true).assertDoesNotExist()
    }

    private fun showWorkbench() {
        compose.setContent { MaterialTheme { WorkbenchScreen(controller, "Gateway", {}, {}, {}, {}, {}, onLogout = {}) } }
    }

    private fun open(id: String) = compose.runOnIdle { controller.openThread(id) }

    private fun assertHistoryVisible() {
        compose.onNodeWithText(PROMPT).assertIsDisplayed()
        compose.onNodeWithText(ANSWER).assertIsDisplayed()
        compose.onNodeWithText(WELCOME).assertDoesNotExist()
    }

    private fun assertHistoryFailurePanel(vararg previousSubtitles: String) {
        compose.onNodeWithText("暂时无法加载").assertIsDisplayed()
        compose.onNodeWithText("重试").assertIsDisplayed()
        compose.onNodeWithText(WELCOME).assertDoesNotExist()
        previousSubtitles.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    private fun historyNotReturned(): Result<TimelinePage> = Result.failure(IllegalStateException("REMOTE_HISTORY_NOT_RETURNED"))

    private fun damagedTimeline() = LocalTimelineCorruptionException(IllegalStateException("MIRROR_CORRUPTED"))

    private fun historyPage(answerRevision: Long? = null) = TimelinePage(listOf(
        TimelineMessage("prompt", "user", listOf(MessagePart.Text(PROMPT)), 1L, conversationId = ConversationId(HISTORY)),
        TimelineMessage("answer", "assistant", listOf(MessagePart.Text(ANSWER)), 2L, conversationId = ConversationId(HISTORY),
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE, contentRevision = answerRevision),
    ), null)

    private class HistoryDisk : AwaitableWorkbenchPersistence {
        var page: TimelinePage? = null
        var timelineFailure: IllegalStateException? = null
        var sendAtomFailure: IllegalStateException? = null
        private var checkpoint: WorkbenchCheckpoint? = null
        override fun load() = checkpoint
        override fun save(checkpoint: WorkbenchCheckpoint) { this.checkpoint = checkpoint }
        override suspend fun loadTimeline(conversationId: String): TimelinePage? {
            if (conversationId != HISTORY) return null
            timelineFailure?.let { throw it }
            return page
        }
        override suspend fun loadKnownMediaMessages() = emptyList<TimelineMessage>()
        override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = save(checkpoint)
        override fun loadSendAtoms(conversationId: String): List<LocalSendAtom> {
            if (conversationId == HISTORY) sendAtomFailure?.let { throw it }
            return emptyList()
        }
        override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) = error("UNEXPECTED_SUBMIT")
        override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) = saveSendAtoms(conversationId, atoms)
        override suspend fun flush() = Unit
        override suspend fun closeStore() = Unit
    }

    private class HistoryRepository : ConversationRepository {
        val replies = mutableMapOf<String, Result<TimelinePage>>()
        var readGate: CompletableDeferred<Unit>? = null
        var historyReads = 0
            private set

        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage {
            historyReads++
            readGate?.await()
            return replies[conversationId]?.getOrThrow() ?: TimelinePage(emptyList(), null)
        }

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("UNEXPECTED_CREATE")
        override suspend fun submitBatch(batch: MessageBatch) = error("UNEXPECTED_SUBMIT")
        override suspend fun submitMessage(message: OutgoingMessage) = error("UNEXPECTED_SUBMIT")
        override suspend fun cancelGeneration(generationId: String, requestId: String) = error("UNEXPECTED_CANCEL")
    }

    private companion object {
        const val HISTORY = "history"
        const val EMPTY = "empty"
        // 固定用户可见的文案与历史正文，独立于生产资源解析。
        const val WELCOME = "有什么想聊的？"
        const val NO_HISTORY = "宿主本次未返回此会话的历史记录"
        const val NO_LOCAL_HISTORY = "暂无可用的会话缓存。"
        const val PROMPT = "请检查这份历史记录"
        const val ANSWER = "历史记录已经核对"
        const val ORIGINAL_FALLBACK = "暂时无法取得内容，请检查连接后重试。"
        const val PRIVATE_DIAGNOSTIC = "诊断原文仅供内部排查"
    }
}
