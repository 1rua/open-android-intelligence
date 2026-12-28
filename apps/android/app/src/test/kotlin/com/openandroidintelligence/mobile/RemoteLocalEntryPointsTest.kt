package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.composer.UnifiedComposer
import com.openandroidintelligence.conversation.composer.UnifiedComposerCallbacks
import com.openandroidintelligence.conversation.composer.UnifiedComposerState
import com.openandroidintelligence.conversation.composer.UnifiedComposerTags
import com.openandroidintelligence.conversation.data.remote.RemoteModelCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.ReasoningEffortOption
import com.openandroidintelligence.conversation.remote.SessionModelOption
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 本机入口经过生产组合函数验证，不用静态源码断言代替按钮行为。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteLocalEntryPointsTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test @Config(qualifiers = "w411dp-h891dp-420dpi")
    fun `窄屏工作台抽屉移除退出与附件库且保留设置入口`() = assertWorkbenchDrawerEntries(narrow = true)

    @Test @Config(qualifiers = "w1000dp-h891dp-420dpi")
    fun `宽屏工作台抽屉移除退出与附件库且保留设置入口`() = assertWorkbenchDrawerEntries(narrow = false)

    private fun assertWorkbenchDrawerEntries(narrow: Boolean) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val repo = object : ConversationRepository {
            override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(emptyList(), null)
            override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation = error("不创建会话")
            override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("不发送")
            override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("不发送")
            override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
            override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        }
        val controller = WorkbenchController(scope, repo, object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { ConversationScope("remote", "endpoint", "account", "install") })
        var logout = 0
        var settings = 0
        try {
            compose.setContent { MaterialTheme {
                WorkbenchSettingsHost {
                    com.openandroidintelligence.conversation.workbench.WorkbenchScreen(controller, "https://remote.example",
                        onOpenSettings = { settings++ }, onLogout = { logout++ },
                        onPickCamera = {}, onPickGallery = {}, onPickDocument = {}, onVoiceInput = {})
                }
            } }
            if (narrow) compose.onNodeWithContentDescription("打开会话抽屉").performClick()
            compose.onNodeWithText("退出登录").assertDoesNotExist()
            compose.onNodeWithText("附件库").assertDoesNotExist()
            compose.onNodeWithTag("drawer-settings-button").performClick()
            compose.runOnIdle { assertEquals(1, settings); assertEquals(0, logout) }
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun `输入框模型与思考强度映射按非空能力动态显隐并透传选择`() {
        val modelA = ModelKey("gpt-5", "openai")
        val modelB = ModelKey("claude-sonnet", "anthropic")
        val selected = mutableListOf<RemoteModelSelection>()
        val state = requireNotNull(
            buildComposerModelSelectorState(
                catalog = RemoteModelCatalog(
                    models = listOf(
                        SessionModelOption(modelA, "GPT-5"),
                        SessionModelOption(modelB, "Claude Sonnet"),
                    ),
                    efforts = mapOf(
                        modelA to listOf(
                            ReasoningEffortOption("medium", "均衡思考"),
                            ReasoningEffortOption("high", ""),
                        ),
                    ),
                    selected = RemoteModelSelection(modelA, effortId = "medium"),
                ),
                busy = false,
                onSelect = selected::add,
            ),
        )
        assertEquals("GPT-5", state.currentModelLabel)
        assertEquals("均衡思考", state.currentEffortLabel)
        assertEquals(listOf("GPT-5", "Claude Sonnet"), state.models.map { it.label })
        assertEquals(listOf("均衡思考", "high"), state.efforts.map { it.label })
        state.onSelectModel(state.models[1].key)
        state.onSelectEffort("high")
        assertEquals(
            listOf(RemoteModelSelection(modelB), RemoteModelSelection(modelA, effortId = "high")),
            selected,
        )

        val noEffortState = requireNotNull(
            buildComposerModelSelectorState(
                catalog = RemoteModelCatalog(
                    models = listOf(SessionModelOption(modelB, "Claude Sonnet")),
                    efforts = emptyMap(),
                    selected = RemoteModelSelection(modelB, effortId = "custom_raw"),
                ),
                busy = true,
                onSelect = {},
            ),
        )
        assertTrue(noEffortState.busy)
        assertTrue(noEffortState.efforts.isEmpty())
        assertEquals("custom_raw", noEffortState.currentEffortLabel)
        assertNull(buildComposerModelSelectorState(RemoteModelCatalog(emptyList(), emptyMap(), null), false) {})
    }

    @Test fun `草稿没有远端目录时仅显示跟随默认提示`() {
        val draft = requireNotNull(buildComposerModelSelectorState(null, false, followBackendDefault = true) {})
        assertTrue(draft.followBackendDefault)
        assertNull(draft.currentModelLabel)
        assertTrue(draft.models.isEmpty() && draft.efforts.isEmpty())
    }

    @Test @Config(qualifiers = "w411dp-h891dp-mdpi")
    fun `模型菜单把交错的提供商选项分组并按原身份提交`() {
        val first = ModelKey("shared", "provider-a")
        val second = ModelKey("shared", "provider-b")
        val last = ModelKey("more", "provider-a")
        val models = listOf(
            SessionModelOption(first, "Alpha", "提供商甲"),
            SessionModelOption(second, "Beta"),
            SessionModelOption(last, "Extra", "提供商甲"),
        )
        val chosen = mutableListOf<RemoteModelSelection>()
        val selector = buildComposerModelSelectorState(RemoteModelCatalog(models, emptyMap()), false, onSelect = chosen::add)
        openModels(selector)
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        compose.onNodeWithText("提供商甲").assertIsDisplayed().assert(heading)
        compose.onNodeWithText("provider-b").assertIsDisplayed().assert(heading)
        val order = listOf("提供商甲", "Alpha", "Extra", "provider-b", "Beta")
            .map { compose.onNodeWithText(it).getUnclippedBoundsInRoot().top }
        assertTrue(order.zipWithNext().all { (top, next) -> top < next })
        compose.onNodeWithText("Beta").performClick()
        assertEquals(listOf(RemoteModelSelection(second)), chosen)
    }

    @Test @Config(qualifiers = "w411dp-h891dp-mdpi")
    fun `同名模型只选中当前提供商且切换后提交准确模型`() {
        val first = ModelKey("same", "provider-a")
        val second = ModelKey("same", "provider-b")
        val models = listOf(SessionModelOption(first, "Shared"), SessionModelOption(second, "Shared"))
        val chosen = mutableListOf<RemoteModelSelection>()
        val catalog = RemoteModelCatalog(models, emptyMap(), RemoteModelSelection(second))
        openModels(buildComposerModelSelectorState(catalog, false, onSelect = chosen::add))
        val entries = compose.onAllNodes(hasText("Shared") and hasAnyAncestor(isPopup()))
        entries[1].assertIsSelected()
        entries[0].assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsNotSelected().performClick()
        assertEquals(listOf(RemoteModelSelection(first)), chosen)
    }

    private fun openModels(selector: ComposerModelSelectorState?) {
        compose.setContent {
            MaterialTheme {
                UnifiedComposer(
                    UnifiedComposerState("草稿", modelSelector = selector),
                    UnifiedComposerCallbacks(onDraftChange = {}, onSend = {}, onStop = {}, onAttachClick = {}, onVoiceClick = {}),
                )
            }
        }
        compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR).performClick()
    }
}
