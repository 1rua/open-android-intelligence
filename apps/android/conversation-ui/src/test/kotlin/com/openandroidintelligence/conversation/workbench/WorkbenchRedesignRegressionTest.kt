package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.composer.ComposerEffortOption
import com.openandroidintelligence.conversation.composer.ComposerModelOption
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.composer.UnifiedComposerTags
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.time.Duration

/** 验证主工作台重设计后的传输路由显示、模型选择器、快捷控制栏分层与轮次文件变动投影。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class WorkbenchRedesignRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun close() {
        scope.cancel()
    }

    @Test
    fun transportRouteDisplaysRealRouteAndFallsBackCleanlyInTopBarAndDrawer() {
        val controller = buildController()
        var route by mutableStateOf<RemoteTransportRoute?>(RemoteTransportRoute.LAN)
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(
                    controller = controller,
                    gatewayLabel = "gateway",
                    onOpenSettings = {},
                    onPickCamera = {},
                    onPickGallery = {},
                    onPickDocument = {},
                    onVoiceInput = {},
                    onLogout = {},
                    connectionHealth = StreamHealth.LIVE,
                    transportRoute = route,
                )
            }
        }

        val topBarCases = listOf(
            RemoteTransportRoute.LAN to "LAN",
            RemoteTransportRoute.P2P to "P2P",
            RemoteTransportRoute.TURN to "TURN",
            RemoteTransportRoute.RELAY to "Relay",
            null to "已连接",
        )
        topBarCases.forEach { (nextRoute, expected) ->
            compose.runOnIdle { route = nextRoute }
            compose.onNodeWithText("gateway · $expected").assertIsDisplayed()
        }

        compose.onNodeWithContentDescription("打开会话抽屉").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("在线").assertIsDisplayed()
        topBarCases.dropLast(1).forEach { (nextRoute, expected) ->
            compose.runOnIdle { route = nextRoute }
            compose.onNodeWithText(expected).assertIsDisplayed()
        }
        compose.runOnIdle { route = null }
        compose.onNodeWithText("在线").assertIsDisplayed()
        controller.close()
    }

    @Test
    fun modelSelectorMountsInExpandedComposerAndPendingBatchStripIsRemoved() {
        val selectedModels = mutableListOf<String>()
        val selectedEfforts = mutableListOf<String>()
        val submitGate = CompletableDeferred<Unit>()
        val controller = buildController(
            repository = HeldSubmitGateway(submitGate),
            debouncePolicy = DebouncePolicy(delay = Duration.parse("3s")),
        )
        renderWorkbench(controller, modelSelector = sampleModelSelector(selectedModels, selectedEfforts))

        compose.runOnIdle { controller.openThread("conv_batch") }
        compose.waitForIdle()
        compose.runOnIdle {
            controller.editDraft("第一句")
            controller.sendDraft()
        }
        compose.waitForIdle()
        assertTrue("核心防抖批次收集应保持工作", controller.state.value.pendingBatch.isNotEmpty())
        compose.onNodeWithText("条待合并", substring = true).assertDoesNotExist()
        compose.onNodeWithText("等待合并", substring = true).assertDoesNotExist()

        compose.onNodeWithTag("chat-composer-input").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).assertIsDisplayed().performClick()
        compose.onNodeWithText("o4-mini").assertIsDisplayed().performClick()
        assertEquals(listOf("o4-mini"), selectedModels)

        compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR).assertIsDisplayed().performClick()
        compose.onNodeWithText("中").assertIsDisplayed().performClick()
        assertEquals(listOf("medium"), selectedEfforts)
        submitGate.cancel()
        controller.close()
    }

    @Test
    fun quickControlBarMountsAboveComposerWithoutObstructingSlashCommandMenu() {
        val controller = buildController(
            commands = listOf(AgentCommand("help", "查看帮助", ""), AgentCommand("new", "新建会话", "")),
        )
        renderWorkbench(controller, quickControlState = sampleQuickControlState())

        compose.runOnIdle {
            controller.openThread("conv_quick")
            controller.editDraft("/")
        }
        compose.waitForIdle()

        val quickBounds = compose.onNodeWithTag(SessionQuickControlTags.BAR).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val commandBounds = compose.onNodeWithText("/help").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val composerBounds = compose.onNodeWithTag("chat-composer-input").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertTrue("快捷状态栏应位于输入框上方", quickBounds.bottom <= composerBounds.top + 2f)
        assertTrue("斜杠命令浮层应位于快捷状态栏上方且不被遮挡", commandBounds.bottom <= quickBounds.top + 2f)
        controller.close()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun turnFileChangesUpdatedEventConvergesProvisionalGenerationOpensDiffAndIsolatesThreads() {
        val eventFlow = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 32)
        val convA = ConversationId("conv_diff_a")
        val convB = ConversationId("conv_diff_b")
        val controller = buildController(repository = EventStreamingGateway(convA, convB, eventFlow))
        renderWorkbench(controller)

        compose.runOnIdle { controller.openThread(convA.value) }
        compose.waitForIdle()
        compose.runOnIdle { emitProvisionalToRealTurnEvents(convA, eventFlow) }
        compose.waitForIdle()

        val projected = controller.state.value.turnFileChangesByGeneration
        assertTrue("应收敛到真实 generationId：$projected", projected.containsKey("gen_real_1"))
        assertFalse("旧临时 generationId 应已迁移清理：$projected", projected.containsKey("request:prov_1"))

        compose.onNodeWithTag(TurnFileChangesCardTags.CARD).assertIsDisplayed()
        compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("src/Main.kt")

        compose.runOnIdle { controller.openThread(convB.value) }
        compose.waitForIdle()
        assertTrue("切换会话后当前轮次文件变动映射应隔离为空", controller.state.value.turnFileChangesByGeneration.isEmpty())
        compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertDoesNotExist()
        controller.close()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coldOpeningDiffOnlyHistoryShowsClickableCardWithoutMessageRows() {
        val thread = ConversationId("diff-only-thread")
        val summary = TurnFileChangeSummary(
            files = listOf(FileChangeEntry(
                path = "src/History.kt",
                kind = FileChangeKind.MODIFY,
                addedLines = 1,
                removedLines = 1,
                unifiedDiff = "--- a/src/History.kt\n+++ b/src/History.kt\n@@ -1 +1 @@\n-oldHistory\n+newHistory\n",
            )),
            totalAddedLines = 1,
            totalRemovedLines = 1,
            authoritativeTurnDiff = true,
        )
        val controller = buildController(repository = object : BaseTestGateway() {
            override suspend fun timeline(conversationId: String, page: PageRequest) =
                TimelinePage(emptyList(), null, turnFileChanges = mapOf("finished-turn" to summary))
        })
        try {
            renderWorkbench(controller)
            compose.runOnIdle { controller.openThread(thread.value) }
            compose.onNodeWithTag("chat-timeline").assertIsDisplayed()
            compose.onNodeWithTag(TurnFileChangesCardTags.fileRow(0)).assertIsDisplayed().performClick()
            compose.onNodeWithTag(FileDiffSheetTags.MODAL_SHEET).assertIsDisplayed()
            compose.onNodeWithTag(FileDiffSheetTags.SELECTED_PATH).assertTextContains("src/History.kt")
            compose.onNodeWithTag(FileDiffSheetTags.DIFF_LIST).assertIsDisplayed()
        } finally {
            controller.close()
        }
    }

    private fun buildController(
        repository: ConversationRepository = BaseTestGateway(),
        commands: List<AgentCommand> = emptyList(),
        debouncePolicy: DebouncePolicy = DebouncePolicy(),
    ) = WorkbenchController(
        scope = scope,
        repository = repository,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), commands)
        },
        scopeFactory = { ConversationScope("p", "g", "a", "i") },
        debouncePolicy = debouncePolicy,
    )

    private fun renderWorkbench(
        controller: WorkbenchController,
        modelSelector: ComposerModelSelectorState? = null,
        quickControlState: SessionQuickControlUiState? = null,
    ) {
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
                        modelSelector = modelSelector,
                        quickControlState = quickControlState,
                    )
                }
            }
        }
    }

    private fun sampleModelSelector(
        selectedModels: MutableList<String>,
        selectedEfforts: MutableList<String>,
    ) = ComposerModelSelectorState(
        currentModelLabel = "GPT-5.4",
        models = listOf(ComposerModelOption("gpt-5.4", "GPT-5.4"), ComposerModelOption("o4-mini", "o4-mini")),
        currentEffortLabel = "高",
        efforts = listOf(ComposerEffortOption("medium", "中"), ComposerEffortOption("high", "高")),
        onSelectModel = { selectedModels += it },
        onSelectEffort = { selectedEfforts += it },
    )

    private fun sampleQuickControlState() = SessionQuickControlUiState(
        snapshot = SessionQuickControlSnapshot(
            tasks = listOf(
                SessionTaskItem("t1", "编译检查", SessionTaskStatus.IN_PROGRESS),
                SessionTaskItem("t2", "单元测试", SessionTaskStatus.PENDING),
            ),
            jobs = listOf(BackgroundJobItem(id = "j1", label = "gradle test", status = BackgroundJobStatus.RUNNING)),
            permission = SessionPermissionState(
                supported = true,
                currentPreset = "ask",
                options = listOf(PermissionPresetOption("ask", "每次询问"), PermissionPresetOption("auto", "自动批准")),
            ),
        ),
    )

    private fun emitProvisionalToRealTurnEvents(
        conversationId: ConversationId,
        eventFlow: MutableSharedFlow<VerifiedConversationEvent>,
    ) {
        val summary = TurnFileChangeSummary(
            files = listOf(
                FileChangeEntry(
                    path = "src/Main.kt",
                    kind = FileChangeKind.MODIFY,
                    addedLines = 3,
                    removedLines = 1,
                    unifiedDiff = "--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1,2 +1,4 @@\n-old()\n+new1()\n+new2()\n+new3()",
                    sourceStepId = "call_1",
                ),
            ),
            totalAddedLines = 3,
            totalRemovedLines = 1,
            authoritativeTurnDiff = true,
        )
        val step = NativeExecutionStep(
            stepId = "call_1",
            eventId = "step_evt_1",
            toolName = "edit_file",
            arguments = """{"path":"src/Main.kt"}""",
            output = "ok",
            status = NativeExecutionStatus.COMPLETED,
        )
        assertTrue(eventFlow.tryEmit(VerifiedConversationEvent.ExecutionStepsUpdated("evt_step_prov", 100L, conversationId, "request:prov_1", 1L, listOf(step))))
        assertTrue(eventFlow.tryEmit(VerifiedConversationEvent.TurnFileChangesUpdated("evt_diff_prov", 105L, conversationId, "request:prov_1", summary)))
        assertTrue(eventFlow.tryEmit(VerifiedConversationEvent.ExecutionStepsUpdated("evt_step_real", 110L, conversationId, "gen_real_1", 2L, listOf(step.copy(eventId = "step_evt_2")))))
        assertTrue(
            eventFlow.tryEmit(
                VerifiedConversationEvent.TimelineUpsert(
                    eventId = "evt_reply_1",
                    occurredAt = 120L,
                    revision = 1L,
                    message = TimelineMessage(
                        id = "msg_reply_1",
                        sender = "assistant",
                        parts = listOf(MessagePart.Text("已完成代码更新。")),
                        timestamp = 120L,
                        state = "CONFIRMED",
                        conversationId = conversationId,
                        generationId = "gen_real_1",
                    ),
                ),
            ),
        )
    }

    private open class BaseTestGateway : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("new"), "", 0)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
        override suspend fun submitMessage(message: OutgoingMessage) = MessageAcceptance("msg", message.clientMessageId.value)
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId)
        override suspend fun pendingDeliveries(conversationId: String) = emptyList<PendingDelivery>()
        override suspend fun retryPendingDeliveries(conversationId: String) = Unit
        override suspend fun retryAllPendingDeliveries() = Unit
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    private class HeldSubmitGateway(private val gate: CompletableDeferred<Unit>) : BaseTestGateway() {
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            gate.await()
            return MessageAcceptance("msg_srv", message.clientMessageId.value)
        }
        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance = submitMessage(message)
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            gate.await()
            return BatchAcceptance(batch.batchId)
        }
    }

    private class EventStreamingGateway(
        private val convA: ConversationId,
        private val convB: ConversationId,
        private val events: MutableSharedFlow<VerifiedConversationEvent>,
    ) : BaseTestGateway() {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf(ConversationSummary(convA, "会话 A", 2000L), ConversationSummary(convB, "会话 B", 1000L)),
            null,
        )
        override fun observeEvents(scope: ConversationScope) = events
    }
}

/** 验证窄屏与超长域名下主机名优先省略、真实路由标签永不被截断。 */
internal fun assertNarrowTopBarKeepsTransportRouteVisible(
    compose: ComposeContentTestRule,
    controller: WorkbenchController,
) {
    val longGateway = "https://very-long-workspace-gateway-host.internal.region.example.com:8443"
    var route by mutableStateOf(RemoteTransportRoute.LAN)
    compose.setContent {
        MaterialTheme {
            Box(Modifier.size(280.dp, 640.dp).testTag("narrow-topbar-container")) {
                WorkbenchScreen(
                    controller = controller, gatewayLabel = longGateway,
                    onOpenSettings = {}, onPickCamera = {}, onPickGallery = {}, onPickDocument = {},
                    onVoiceInput = {}, onLogout = {}, connectionHealth = StreamHealth.LIVE, transportRoute = route,
                )
            }
        }
    }
    val containerRight = compose.onNodeWithTag("narrow-topbar-container").fetchSemanticsNode().boundsInRoot.right
    listOf(
        RemoteTransportRoute.LAN to "LAN",
        RemoteTransportRoute.P2P to "P2P",
        RemoteTransportRoute.TURN to "TURN",
        RemoteTransportRoute.RELAY to "Relay",
    ).forEach { (nextRoute, expectedLabel) ->
        compose.runOnIdle { route = nextRoute }
        compose.waitForIdle()
        val hostNode = compose.onNodeWithTag("workbench-context-host", useUnmergedTree = true)
        val statusNode = compose.onNodeWithTag("workbench-context-status", useUnmergedTree = true)
        statusNode.assertIsDisplayed().assertTextEquals(expectedLabel)
        val hostLayouts = mutableListOf<TextLayoutResult>()
        hostNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(hostLayouts) }
        val hostLayout = hostLayouts.single()
        assertTrue("长域名应在窄屏下优先省略: route=$expectedLabel", hostLayout.hasVisualOverflow && hostLayout.isLineEllipsized(0))
        val statusLayouts = mutableListOf<TextLayoutResult>()
        statusNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(statusLayouts) }
        val statusLayout = statusLayouts.single()
        val statusBounds = statusNode.fetchSemanticsNode().boundsInRoot
        assertEquals("路由标签必须单行完整展示: route=$expectedLabel", 1, statusLayout.lineCount)
        assertFalse("路由标签不得出现省略号: route=$expectedLabel", statusLayout.isLineEllipsized(0))
        assertEquals("路由标签字符必须全部可见: route=$expectedLabel", expectedLabel.length, statusLayout.getLineEnd(0, visibleEnd = true))
        assertTrue("路由标签文本不得超出自身绘制宽: route=$expectedLabel", statusLayout.getLineRight(0) <= statusLayout.size.width + 1f)
        assertTrue("路由标签右边界必须在窄屏容器内: route=$expectedLabel", statusBounds.right <= containerRight + 1f)
    }
}
