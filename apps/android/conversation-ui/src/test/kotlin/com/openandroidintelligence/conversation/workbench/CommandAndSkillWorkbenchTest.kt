package com.openandroidintelligence.conversation.workbench

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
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
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.resolveSubmittedCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** 覆盖 `/` 斜杠命令与 `$` 技能命令的目录触发、就地插入、欢迎页渲染、防抖排除与浮层交互。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class CommandAndSkillWorkbenchTest {

    @get:Rule
    val compose = createComposeRule()

    private val defaultCommands = listOf(
        AgentCommand("/plan", "制定执行计划"),
        AgentCommand("\$tdd", "执行红绿测试流程"),
        AgentCommand("\$review", "审阅当前改动"),
        AgentCommand("status", "兼容无前缀旧项"),
    )

    @Test
    fun `编辑技能命令触发词时会刷新目录且词中美元符不触发`() = runTest {
        var catalogCalls = 0
        var slashLoads = 0
        var shouldFail = false
        val controller = WorkbenchController(
            scope = backgroundScope,
            repository = RecordingGateway(),
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun forInput(gatewayId: String, languageCode: String, conversationId: String?): AgentCommandCatalog {
                    slashLoads++
                    return get(gatewayId, languageCode)
                }
                override suspend fun get(gatewayId: String, languageCode: String): AgentCommandCatalog {
                    catalogCalls += 1
                    if (shouldFail) throw IOException("TEMP_CATALOG_DOWN")
                    return AgentCommandCatalog(CatalogVersion("v$catalogCalls"), defaultCommands)
                }
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )

        runCurrent()
        // 连接初始化加载 1 次。
        assertEquals(1, catalogCalls)

        // 词中 `$` 不应触发目录加载。
        controller.editDraft("price$")
        runCurrent()
        assertEquals(1, catalogCalls)

        // 行首 `$` 触发目录加载。
        controller.editDraft("\$")
        runCurrent()
        assertEquals(2, catalogCalls)

        assertEquals("已有技能时不为斜杠命令加载会话", 0, slashLoads)

        // 同一技能触发词继续补全不重复请求。
        controller.editDraft("\$t")
        runCurrent()
        assertEquals(2, catalogCalls)

        // 从 `/` 命令切换至尾部 `$` 技能触发词时重新加载。
        controller.editDraft("/plan")
        runCurrent()
        assertEquals(3, catalogCalls)
        controller.editDraft("/plan \$")
        runCurrent()
        assertEquals(4, catalogCalls)
        assertEquals(1, slashLoads)

        // 可重试失败状态下继续编辑尾部 `$` 会触发重试。
        shouldFail = true
        controller.editDraft("")
        controller.editDraft("帮我用 \$")
        runCurrent()
        assertTrue(controller.state.value.catalog is Loadable.Failed)
        assertEquals(5, catalogCalls)

        shouldFail = false
        controller.editDraft("帮我用 \$t")
        runCurrent()
        assertEquals(6, catalogCalls)
        assertTrue(controller.state.value.catalog is Loadable.Ready)
        controller.close()
    }

    @Test
    fun `选择技能命令保留前缀并就地替换且斜杠命令保留参数`() = runTest {
        val controller = WorkbenchController(
            scope = backgroundScope,
            repository = RecordingGateway(),
            catalogRepository = staticCatalog(defaultCommands),
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        runCurrent()

        controller.editDraft("帮我用 \$td")
        controller.selectCommand("\$tdd")
        assertEquals("帮我用 \$tdd ", controller.state.value.draft)

        controller.editDraft("/plan \$td")
        controller.selectCommand("\$tdd")
        assertEquals("/plan \$tdd ", controller.state.value.draft)

        controller.editDraft("\$td")
        controller.selectCommand("\$tdd")
        assertEquals("\$tdd ", controller.state.value.draft)

        controller.editDraft("/pl arg1 arg2")
        controller.selectCommand("/plan")
        assertEquals("/plan arg1 arg2", controller.state.value.draft)

        controller.editDraft("/pl\n保留完整描述")
        controller.selectCommand("/plan")
        assertEquals("/plan\n保留完整描述", controller.state.value.draft)

        controller.editDraft("/pl\t保留制表符参数")
        controller.selectCommand("/plan")
        assertEquals("/plan\t保留制表符参数", controller.state.value.draft)

        controller.editDraft("/pl")
        controller.selectCommand("/plan")
        assertEquals("/plan ", controller.state.value.draft)

        controller.editDraft("")
        controller.selectCommand("\$tdd")
        assertEquals("\$tdd ", controller.state.value.draft)

        controller.editDraft("")
        controller.selectCommand("/plan")
        assertEquals("/plan ", controller.state.value.draft)

        controller.editDraft("")
        controller.selectCommand("status")
        assertEquals("/status ", controller.state.value.draft)
        controller.close()
    }

    @Test
    fun `欢迎页快捷芯片保留单一前缀且不渲染双斜杠或斜杠美元`() {
        val selected = mutableListOf<String>()
        val catalog = Loadable.Ready(
            AgentCommandCatalog(
                CatalogVersion("v1"),
                listOf(
                    AgentCommand("/plan", "制定计划"),
                    AgentCommand("\$tdd", "执行红绿测试"),
                    AgentCommand("status", "旧项"),
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                ConversationWelcome(
                    onCreate = null,
                    catalog = catalog,
                    onSelectCommand = { selected += it },
                )
            }
        }

        compose.onNodeWithText("//plan").assertDoesNotExist()
        compose.onNodeWithText("/\$tdd").assertDoesNotExist()
        compose.onNodeWithText("/plan").assertIsDisplayed().performClick()
        compose.onNodeWithText("\$tdd").assertIsDisplayed().performClick()
        compose.onNodeWithText("/status").assertIsDisplayed().performClick()
        assertEquals(listOf("/plan", "\$tdd", "status"), selected)
    }

    @Test
    fun `发送斜杠与技能命令填充命令元数据并禁止参与防抖合并`() = runTest {
        val gateway = RecordingGateway()
        val version = CatalogVersion("cat-v9")
        val controller = WorkbenchController(
            scope = backgroundScope,
            repository = gateway,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(version, defaultCommands)
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            debouncePolicy = DebouncePolicy(delay = 3.seconds),
            supportsMessageBatches = true,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )

        runCurrent()
        controller.openThread("conv_cmd")
        runCurrent()

        // `/` 命令直接发送并带命令元数据。
        controller.editDraft("  /plan 收敛接口")
        controller.sendDraft()
        runCurrent()
        assertEquals(0, gateway.batches.size)
        assertEquals(1, gateway.sent.size)
        assertEquals(
            MessagePart.Command(rawText = "/plan 收敛接口", catalogVersion = version),
            gateway.sent[0].command,
        )

        // `$` 技能命令直接发送并带命令元数据，不得进入防抖批次。
        controller.editDraft("  \$tdd 修好菜单")
        controller.sendDraft()
        runCurrent()
        assertEquals(0, gateway.batches.size)
        assertEquals(2, gateway.sent.size)
        assertEquals(
            MessagePart.Command(rawText = "\$tdd 修好菜单", catalogVersion = version),
            gateway.sent[1].command,
        )

        // 普通文本仍走防抖批次，且 command 为 null。
        controller.editDraft("普通说明")
        controller.sendDraft()
        runCurrent()
        assertEquals(2, gateway.sent.size)
        assertTrue(controller.state.value.pendingBatch.isNotEmpty())
        advanceTimeBy(4_000L)
        advanceUntilIdle()
        assertEquals(1, gateway.batches.size)
        assertNull(gateway.batches.single().messages.single().command)
        controller.close()
    }

    @Test
    fun `草稿页首发斜杠与技能命令在目录重置加载中时仍保留原始版本`() = runTest {
        verifyDraftCommandVersionPreserved("/plan 拆分模块")
        verifyDraftCommandVersionPreserved("\$tdd 修复草稿")
    }

    private suspend fun kotlinx.coroutines.test.TestScope.verifyDraftCommandVersionPreserved(rawText: String) {
        val gateway = RecordingGateway()
        val version = CatalogVersion("draft-v7")
        val boundCatalogGate = CompletableDeferred<AgentCommandCatalog>()
        val controller = WorkbenchController(
            scope = backgroundScope,
            repository = gateway,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(version, defaultCommands)

                override suspend fun get(
                    gatewayId: String,
                    languageCode: String,
                    conversationId: String?,
                ): AgentCommandCatalog = if (conversationId == null) {
                    AgentCommandCatalog(version, defaultCommands)
                } else {
                    // 模拟绑定新建会话后目录刷新尚在途，防止测试侥幸提前返回 Ready。
                    boundCatalogGate.await()
                }
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            lazyDraftCreation = true,
            restoreLastThread = false,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        try {
            runCurrent()
            controller.startDraftThread()
            runCurrent()
            assertEquals(Loadable.Ready(AgentCommandCatalog(version, defaultCommands)), controller.state.value.catalog)

            controller.editDraft(rawText)
            controller.sendDraft()
            runCurrent()

            assertEquals(1, gateway.sent.size)
            assertEquals(
                "0ms 草稿首发命令不得因 bindFirstMessage 重置目录而丢失 catalogVersion",
                MessagePart.Command(rawText = rawText, catalogVersion = version),
                gateway.sent.single().command,
            )
        } finally {
            boundCatalogGate.cancel()
            controller.close()
        }
    }

    @Test
    fun `命令元数据解析忽略非命令与词中美元并在目录未就绪时保留空版本`() {
        val version = CatalogVersion("cat-v2")
        val ready = Loadable.Ready(AgentCommandCatalog(version, defaultCommands))
        assertEquals(MessagePart.Command("/plan 1", version), resolveSubmittedCommand("  /plan 1", ready))
        assertEquals(MessagePart.Command("\$tdd 2", version), resolveSubmittedCommand("\n\$tdd 2", ready))
        assertEquals(MessagePart.Command("\$tdd 2", null), resolveSubmittedCommand("\$tdd 2", Loadable.Idle))
        assertNull(resolveSubmittedCommand("price\$100", ready))
        assertNull(resolveSubmittedCommand("普通消息", ready))
    }

    @Test
    fun `句中点选技能保留命令身份与版本且不合批而编辑撤销或词中美元按普通文字处理`() = runTest {
        val gateway = RecordingGateway()
        val version = CatalogVersion("inline-v3")
        val controller = WorkbenchController(
            scope = backgroundScope, repository = gateway,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(version, defaultCommands)
            },
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            debouncePolicy = DebouncePolicy(delay = 3.seconds), supportsMessageBatches = true,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        runCurrent(); controller.openThread("conv_cmd"); runCurrent()
        // 句中点选 `$tdd` 后发送，再立即发普通说明：前者直发且保留前缀文字与命令身份，后者独立进合批。
        controller.editDraft("帮我用 \$td")
        controller.selectCommand("\$tdd")
        controller.sendDraft(); runCurrent()
        controller.editDraft("普通说明"); controller.sendDraft(); runCurrent()
        assertEquals(1, gateway.sent.size)
        assertEquals("帮我用 \$tdd ", gateway.sent[0].text)
        assertEquals(MessagePart.Command("\$tdd", version), gateway.sent[0].command)
        advanceTimeBy(4_000L); advanceUntilIdle()
        assertEquals(1, gateway.batches.size)
        assertEquals("普通说明", gateway.batches.single().messages.single().text)
        assertNull(gateway.batches.single().messages.single().command)
        // 改坏已点选技能词元或发送普通 `price$100`，均失去技能身份并走普通合批。
        controller.editDraft("帮我用 \$td"); controller.selectCommand("\$tdd")
        controller.editDraft("帮我用 \$tdx "); controller.sendDraft(); runCurrent()
        controller.editDraft("price\$100"); controller.sendDraft(); runCurrent()
        assertEquals(1, gateway.sent.size)
        advanceTimeBy(4_000L); advanceUntilIdle()
        assertEquals(2, gateway.batches.size)
        assertTrue(gateway.batches.last().messages.all { it.command == null })
        controller.close()
    }

    @Test
    fun `工作台返回键可收起技能浮层且从斜杠切到尾部技能可重新弹出并就地插入`() = runTest {
        val controller = WorkbenchController(
            scope = backgroundScope,
            repository = RecordingGateway(),
            catalogRepository = staticCatalog(defaultCommands),
            scopeFactory = { ConversationScope("p", "g", "a", "i") },
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
        )
        val backDispatcher = renderWorkbenchScreen(controller)

        runCurrent()
        controller.openThread("conv_ui")
        runCurrent()
        compose.waitForIdle()

        val input = compose.onNodeWithTag("chat-composer-input")
        input.performTextReplacement("帮我用 \$t")
        compose.waitForIdle()
        compose.onNodeWithText("\$tdd").assertIsDisplayed()

        // 按返回先收起浮层，草稿内容保持不变。
        compose.runOnIdle { backDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("\$tdd").assertDoesNotExist()
        assertEquals("帮我用 \$t", controller.state.value.draft)

        // 先输入 `/plan` 并按返回关闭，随后追加尾部 `$t` 应重新弹出技能浮层。
        val planMenuItem = hasText("/plan") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        input.performTextReplacement("/plan")
        compose.waitForIdle()
        compose.onNode(planMenuItem).assertIsDisplayed()
        compose.runOnIdle { backDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNode(planMenuItem).assertDoesNotExist()

        input.performTextReplacement("/plan \$t")
        compose.waitForIdle()
        compose.onNodeWithText("\$tdd").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals("/plan \$tdd ", controller.state.value.draft)
        controller.close()
    }

    private fun renderWorkbenchScreen(controller: WorkbenchController): OnBackPressedDispatcher {
        lateinit var backDispatcher: OnBackPressedDispatcher
        compose.setContent {
            backDispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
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
        return backDispatcher
    }

    private fun staticCatalog(commands: List<AgentCommand>) = object : AgentCommandCatalogRepository {
        override suspend fun get(gatewayId: String, languageCode: String) =
            AgentCommandCatalog(CatalogVersion("v1"), commands)
    }

    private class RecordingGateway : ConversationRepository {
        val sent = mutableListOf<OutgoingMessage>()
        val batches = mutableListOf<MessageBatch>()

        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf(ConversationSummary(ConversationId("conv_cmd"), "命令会话", 1L), ConversationSummary(ConversationId("conv_ui"), "界面会话", 2L)),
            null,
        )

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("new"), "", 0L)

        override suspend fun timeline(conversationId: String, page: PageRequest) = if (conversationId == "conv_ui") {
            // 非空会话不会显示欢迎页快捷芯片，确保断言只命中命令补全浮层。
            TimelinePage(
                listOf(TimelineMessage("m_1", "assistant", listOf(MessagePart.Text("历史消息")), 1L, "CONFIRMED")),
                null,
            )
        } else TimelinePage(emptyList(), null)

        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            sent += message
            return MessageAcceptance("srv_${sent.size}", message.clientMessageId.value)
        }

        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            batches += batch
            return BatchAcceptance(batch.batchId, batch.messages.associate { it.clientMessageId.value to "batch_srv" })
        }

        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()

        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
