package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.WorkspaceConversationGroup
import com.openandroidintelligence.conversation.workbench.WorkspaceMenuState
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.ComposerAttachmentSheetTags
import com.openandroidintelligence.conversation.workbench.WorkbenchNavigationHost
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w320dp-h891dp-420dpi")
class NotificationWorkbenchNavigationTest {
    @get:Rule val compose = createComposeRule()
    private val pending = mutableStateOf<ReplyNotificationTarget?>(null)
    private val handoff = mutableStateOf<AssistantHandoffKey?>(null)
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val job = SupervisorJob()
    private val history = NotificationHistory()
    private val controller = WorkbenchController(
        CoroutineScope(job + Dispatchers.Unconfined), history, history,
        { ConversationScope("profile", "workspace", "account", "device") },
        supportsApprovalCards = true, supportsConversationManagement = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    @After fun close() {
        controller.close()
        job.cancel()
    }

    @Test fun aRenameConfirmationFromThePreviousConversationCannotChangeTheTarget() {
        mount()
        openRename()
        val confirm = compose.onNode(hasText(context.getString(UiR.string.common_action_confirm)) and hasAnyAncestor(isDialog()))
        val oldConfirm = requireNotNull(confirm.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            // 连续分发切换和旧窗口点击，覆盖重组还没有机会移除弹窗的一个事件周期。
            controller.openThread("b")
            oldConfirm()
        }
        compose.runOnIdle { assertTrue("过期确认不能修改任何会话 ${history.renames}", history.renames.isEmpty()) }
        compose.onNodeWithText("正文 b").assertIsDisplayed()
    }

    @Test fun aRejectedNotificationKeepsTheRenameDraftAndOnlyTheOriginalThreadCanBeUpdated() {
        mount()
        openRename()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "foreign", "b") }
        compose.onNodeWithText("会话甲的标题").assertIsDisplayed()
        compose.onNode(hasText(context.getString(UiR.string.common_action_confirm)) and hasAnyAncestor(isDialog()))
            .performClick()
        compose.runOnIdle { assertEquals(listOf("a" to "会话甲的标题"), history.renames) }
    }

    @Test fun acceptingAnotherConversationDiscardsThePreviousRenameDraft() {
        mount()
        openRename()
        compose.onNodeWithText("会话甲的标题").assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "b") }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("正文 b").assertIsDisplayed()
        compose.runOnIdle { assertTrue(history.renames.isEmpty()) }
    }

    private fun openRename() {
        compose.onNodeWithTag("chat-more-actions").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(context.getString(UiR.string.conv_workbench_menu_rename)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("会话甲的标题")
    }

    @Test fun aRepeatedNotificationRevealsTheTargetUnderTheDrawerOnlyAfterItWasAccepted() {
        mount()
        compose.onNodeWithTag("chat-open-drawer").performClick()
        val drawer = compose.onNodeWithTag("workbench-drawer")
        drawer.assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "foreign", "a") }
        drawer.assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "a") }
        drawer.assertIsNotDisplayed()
        compose.onNodeWithText("正文 a").assertIsDisplayed()
    }

    @Test fun aRepeatedNotificationDismissesTheOverflowMenu() {
        mount()
        val menu = compose.onNodeWithText(context.getString(UiR.string.conv_workbench_menu_rename))
        compose.onNodeWithTag("chat-more-actions").performSemanticsAction(SemanticsActions.OnClick)
        menu.assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "a") }
        menu.assertDoesNotExist()
        compose.onNodeWithText("正文 a").assertIsDisplayed()
    }

    @Test fun aNotificationRevealsAnotherThreadUnderTheAttachmentLibrary() {
        mount()
        compose.onNodeWithTag("chat-more-actions").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(context.getString(UiR.string.conv_workbench_menu_attachment_lib))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithContentDescription("关闭附件库").assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "b") }
        compose.onNodeWithContentDescription("关闭附件库").assertDoesNotExist()
        compose.onNodeWithText("正文 b").assertIsDisplayed()
        compose.runOnIdle { assertTrue(pending.value == null) }
    }

    @Test fun aRepeatedNotificationDismissesAttachmentChoicesAndPreservesTheDraft() {
        mount()
        val input = compose.onNodeWithTag("chat-composer-input")
        input.performTextReplacement("会话甲的草稿")
        compose.onNodeWithTag("chat-composer-attach").performClick()
        val sheet = compose.onNodeWithTag(ComposerAttachmentSheetTags.SHEET)
        sheet.assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "foreign", "a") }
        sheet.assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "a") }
        sheet.assertDoesNotExist()
        input.assertTextContains("会话甲的草稿")
    }

    @Test fun acceptedNotificationClosesTheSidebarRenameDialogButKeepsTheSearch() {
        mount(wide = true)
        val field = hasSetTextAction() and hasAnyAncestor(hasTestTag("workspace-conversation-browser"))
        compose.onNode(field).performTextReplacement("甲")
        val manage = context.getString(UiR.string.conv_browser_item_manage_cd, "会话甲")
        compose.onNodeWithContentDescription(manage).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(context.getString(UiR.string.conv_browser_menu_rename))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("草稿标题")
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "foreign", "b") }
        compose.onNodeWithText("草稿标题").assertIsDisplayed()
        compose.runOnIdle { pending.value = ReplyNotificationTarget("profile", "account", "b") }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNode(field).assertTextContains("甲")
        compose.onNodeWithText("正文 b").assertIsDisplayed()
        compose.runOnIdle { assertTrue(history.renames.isEmpty()) }
    }

    private fun mount(wide: Boolean = false) {
        controller.openThread("a")
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                WorkbenchNavigationHost { onOpened ->
                    RemotePendingConversationNavigation(
                        account = null, pendingReply = pending, pendingHandoff = handoff,
                        openReply = { target ->
                            if (target.accountId != "account") false else {
                                controller.openThread(target.conversationId)
                                true
                            }
                        },
                        consumeHandoff = { error("未请求助理交接") },
                        onOpened = onOpened,
                        onHandoffRejected = { error("意外交接失败") },
                    )
                    // 保持系统编辑弹窗在 Robolectric 可测的 320dp，按物理像素给工作台预留双栏宽度。
                    val density = if (wide) Density(1f) else LocalDensity.current
                    val menu = if (wide) WorkspaceMenuState(groups = listOf(
                        WorkspaceConversationGroup("workspace", "工作区", isActive = true, threads = controller.state.value.threads),
                    )) else null
                    CompositionLocalProvider(LocalDensity provides density) {
                        WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, {}, onLogout = {}, workspaceMenu = menu)
                    }
                }
            }
        }
        compose.onNodeWithText("正文 a").assertIsDisplayed()
    }
}

private class NotificationHistory : ConversationRepository, AgentCommandCatalogRepository {
    val renames = mutableListOf<Pair<String, String>>()

    override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("local"), emptyList())
    override suspend fun readOrganization() = ConversationOrganization()
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
        listOf(ConversationSummary(ConversationId("a"), "会话甲", 1), ConversationSummary(ConversationId("b"), "会话乙", 2)),
        null,
    )
    override suspend fun timeline(conversationId: String, page: PageRequest) =
        TimelinePage(listOf(TimelineMessage("answer-$conversationId", "assistant", listOf(MessagePart.Text("正文 $conversationId")), 0)), null)
    override suspend fun updateTitle(conversationId: String, title: String): Boolean {
        renames += conversationId to title
        return true
    }
    override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
    override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = error("意外创建会话")
    override suspend fun submitBatch(batch: MessageBatch) = error("意外提交多条消息")
    override suspend fun submitMessage(message: OutgoingMessage) = error("意外发送消息")
    override suspend fun cancelGeneration(generationId: String, requestId: String) = error("意外停止生成")
}
