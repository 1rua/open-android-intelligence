package com.openandroidintelligence.conversation.visual

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import com.openandroidintelligence.design.components.PrimaryAction
import androidx.compose.material3.Card
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Surface
import com.openandroidintelligence.conversation.components.DisclosureCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.openandroidintelligence.conversation.components.SettingsNavigationItem
import com.openandroidintelligence.conversation.components.SettingsSegmentedList
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.ComposerBar
import com.openandroidintelligence.conversation.workbench.MessageTimeline
import com.openandroidintelligence.conversation.workbench.DrawerAccountRow
import com.openandroidintelligence.conversation.workbench.ThreadDrawer
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.workbench.FileDiffDetailContent
import com.openandroidintelligence.conversation.workbench.DrawerHostMenuState
import com.openandroidintelligence.conversation.workbench.DrawerHostOption
import com.openandroidintelligence.conversation.workbench.MarkdownCodeBlock
import com.openandroidintelligence.conversation.workbench.SidebarPanel
import com.openandroidintelligence.conversation.workbench.TimelineBlock
import com.openandroidintelligence.conversation.workbench.TurnFileChangesCard
import com.openandroidintelligence.conversation.workbench.WorkbenchResponsiveShell
import com.openandroidintelligence.conversation.workbench.RenameAction
import com.openandroidintelligence.conversation.workbench.WorkbenchTopBar
import com.openandroidintelligence.conversation.workbench.WorkspaceBrowserSearchField
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val SCREENSHOT_SURFACE = "conversation-screenshot-surface"
private const val EXPRESSIVE_ACTION = "expressive-action"
private const val SETTINGS_NAVIGATION = "settings-navigation"
private const val COMPOSER_SEND = "chat-composer-send"
private const val PRESS_SETTLE_MILLIS = 320L
private val screenshotOptions = RoborazziOptions(
    captureType = RoborazziOptions.CaptureType.Screenshot(),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var contentView: View

    @Test
    fun lightSettingsAndExpressiveButtonHaveTwoStates() {
        var actions = 0
        mountSurface(width = 360.dp) {
            SettingsSegmentedList(
                { SettingsNavigationItem("外观与动效", onClick = {}) },
                { SettingsSwitchItem("系统动态取色", checked = false, onCheckedChange = {}) },
            )
            PrimaryAction(
                onClick = { actions++ },
                modifier = Modifier.testTag(EXPRESSIVE_ACTION),
            ) { Text(stringResource(UiR.string.conv_action_send)) }
        }
        captureRestingAndPressed("settings-light", EXPRESSIVE_ACTION) { actions }
    }

    @Test
    fun lightSettingsNavigationShowsRestingAndPressedRow() {
        var opens = 0
        // 单独截取真实导航行，确保按下态差异来自设置控件本身。
        mountSurface(width = 360.dp) {
            SettingsSegmentedList(
                {
                    SettingsNavigationItem(
                        headline = stringResource(UiR.string.settings_title_appearance),
                        onClick = { opens++ },
                        modifier = Modifier.testTag(SETTINGS_NAVIGATION),
                    )
                },
                { SettingsSwitchItem("系统动态取色", checked = false, onCheckedChange = {}) },
            )
        }
        captureRestingAndPressed("settings-navigation-light", SETTINGS_NAVIGATION) { opens }
    }

    @Test
    fun darkCompactConversationShowsRestingAndPressedSend() {
        var sends = 0
        mountSurface(width = 360.dp, dark = true) {
            ConversationRegion(onSend = { sends++ })
        }
        captureRestingAndPressed("conversation-dark-compact", COMPOSER_SEND) { sends }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w900dp-h720dp-mdpi")
    fun dynamicWideConversationKeepsLargeTextInBothStates() {
        var sends = 0
        mountSurface(width = 840.dp, dynamic = true, fontScale = 1.5f) {
            ConversationRegion(onSend = { sends++ })
        }
        captureRestingAndPressed("conversation-dynamic-wide-large-text", COMPOSER_SEND) { sends }
    }

    @Test
    fun compactTopBarKeepsCodeAndFileActionsSeparate() {
        var opens = 0
        mountSurface(width = 360.dp) {
            WorkbenchTopBar(
                "整理计划", "本地", StreamHealth.LIVE, null, false, RenameAction.ENABLED, false,
                false, true, {}, { opens++ }, {}, {}, {}, {},
            )
            MarkdownCodeBlock(TimelineBlock.CodeBlock("kotlin", "val day = 1"))
            TurnFileChangesCard(fileChanges(), { _, _ -> })
        }
        captureRestingAndPressed("workbench-compact", "chat-new-conversation") { opens }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1024dp-h720dp-mdpi")
    fun wideWorkbenchKeepsTheDrawerBesideTheSelectedDiff() {
        var toggles = 0
        val hostMenu = DrawerHostMenuState(
            "本地", listOf(DrawerHostOption("current", "本地", true, true)), onSelectHost = {},
        )
        mountSurface(width = 1000.dp, dark = true, fontScale = 1.5f) {
            WorkbenchResponsiveShell(
                expanded = true, drawer = rememberDrawerState(DrawerValue.Closed),
                settingsOpen = false, sidebarPanel = SidebarPanel.CONVERSATIONS, reduceMotion = false,
                dismissPhoneSettings = {}, onSettingsOpenChange = {},
                drawerContent = {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        DrawerAccountRow(
                            "小周", "本地", true, null, null, null, StreamHealth.LIVE, null,
                            hostMenu, false, true, false, { toggles++ },
                        )
                        WorkspaceBrowserSearchField("计划") {}
                    }
                },
                mainContent = { FileDiffDetailContent(fileChanges(), 0, {}, {}) },
                settingsPanel = null,
            )
        }
        captureRestingAndPressed("workbench-dark-wide", "drawer-host-switcher") { toggles }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1024dp-h720dp-mdpi")
    fun tabletSidebarCollapsesToTheSameConversation() {
        mountSurface(width = 1000.dp, dynamic = true) {
            WorkbenchResponsiveShell(
                expanded = true, drawer = rememberDrawerState(DrawerValue.Closed),
                settingsOpen = false, sidebarPanel = SidebarPanel.CONVERSATIONS, reduceMotion = false,
                dismissPhoneSettings = {}, onSettingsOpenChange = {},
                drawerContent = {
                    ThreadDrawer(
                        "本地", Loadable.Ready(listOf(ConversationSummary(ConversationId("a"), "周末计划", 0))),
                        "a", {}, {}, {}, {}, {}, showClose = false, accountName = "小周",
                        streamHealth = StreamHealth.LIVE, online = true,
                    )
                },
                mainContent = {
                    Column {
                        WorkbenchTopBar(
                            "周末计划", "本地", StreamHealth.LIVE, null, true, RenameAction.ENABLED, false,
                            false, true, {}, {}, {}, {}, {}, {},
                        )
                        ConversationRegion(onSend = {})
                    }
                },
                settingsPanel = null,
            )
        }
        val opened = drawSurface()
        compose.onNodeWithContentDescription("收起会话栏").performClick()
        compose.onNodeWithContentDescription("展开会话栏").assertIsDisplayed()
        compose.onNodeWithTag("drawer-header-title-row").assertDoesNotExist()
        val closed = drawSurface()
        assertFalse(opened.sameAs(closed))
        captureScreenshot(opened, "tablet-sidebar-expanded")
        captureScreenshot(closed, "tablet-sidebar-collapsed")
    }

    private fun fileChanges() = TurnFileChangeSummary(
        files = listOf(
            FileChangeEntry(
                path = "app/Plan.kt", kind = FileChangeKind.MODIFY, addedLines = 1, removedLines = 1,
                unifiedDiff = "@@ -1 +1 @@\n-val day = 0\n+val day = 1",
            ),
        ),
        totalAddedLines = 1, totalRemovedLines = 1,
    )

    private fun mountSurface(
        width: Dp,
        dark: Boolean = false,
        dynamic: Boolean = false,
        fontScale: Float = 1f,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        compose.setContent {
            contentView = LocalView.current
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = dynamic) {
                    Surface(Modifier.width(width).testTag(SCREENSHOT_SURFACE), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            content = content,
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag(SCREENSHOT_SURFACE).assertWidthIsEqualTo(width)
    }

    @Test fun cardContainersClipTheirContentAtRestAndWhenExpanded() {
        val open = androidx.compose.runtime.mutableStateOf(false)
        mountSurface(width = 360.dp) {
            val color = androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
            Card(
                colors = CardDefaults.cardColors(containerColor = color),
            ) { Text("普通卡片", Modifier.padding(16.dp)) }
            DisclosureCard(
                expanded = open.value,
                onExpandedChange = { open.value = it },
                containerColor = color,
                header = { Text("详情", Modifier.padding(16.dp)) },
                expandedContent = { Text("展开内容", Modifier.padding(16.dp)) },
            )
        }
        captureScreenshot(drawSurface(), "cards-resting")
        compose.onNodeWithText("详情").performClick()
        compose.onNodeWithText("展开内容").assertIsDisplayed()
        captureScreenshot(drawSurface(), "cards-expanded")
    }

    private fun captureRestingAndPressed(name: String, actionTag: String, actionCount: () -> Int) {
        val action = compose.onNodeWithTag(actionTag).assertIsDisplayed()
        val resting = drawSurface()
        compose.mainClock.autoAdvance = false
        val pressed = try {
            action.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(PRESS_SETTLE_MILLIS)
            compose.runOnIdle { assertEquals("松手前不得执行操作", 0, actionCount()) }
            drawSurface()
        } finally {
            action.performTouchInput { up() }
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals("同一次触摸只应执行一次操作", 1, actionCount()) }
        assertFalse("真实按下画面必须区别于静息画面", resting.sameAs(pressed))
        captureScreenshot(resting, "$name-resting")
        captureScreenshot(pressed, "$name-pressed")
    }

    private fun drawSurface(): Bitmap {
        val bounds = compose.onNodeWithTag(SCREENSHOT_SURFACE).fetchSemanticsNode().boundsInRoot
        return compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.roundToInt(), bounds.height.roundToInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            contentView.draw(canvas)
            bitmap
        }
    }

    private fun captureScreenshot(bitmap: Bitmap, name: String) {
        val golden = File("src/test/resources/screenshots/$name.png")
        if (System.getProperty("roborazzi.test.record") != "true") {
            check(System.getProperty("roborazzi.test.verify") == "true") { "截图测试必须启用比对" }
            assertTrue("缺少截图基准：${golden.path}", golden.isFile)
        }
        bitmap.captureRoboImage(golden, screenshotOptions)
    }
}

@Composable
private fun ConversationRegion(onSend: () -> Unit) {
    // 固定会话内容与消息时刻，截图无需连接实际会话。
    MessageTimeline(
        listOf(
            screenshotMessage("user", "请概括今天的计划。", isUser = true),
            screenshotMessage("assistant", "先确认同步状态，再整理今天需要跟进的事项。", isUser = false),
        ),
    )
    ComposerBar(
        draft = "继续整理明天的计划。",
        onDraftChange = {},
        generation = GenerationState.IDLE,
        canSend = true,
        onSend = onSend,
        onStop = {},
        onPickCamera = {},
        onPickGallery = {},
        onPickDocument = {},
        onVoiceInput = {},
        applyImePadding = false,
    )
}

private fun screenshotMessage(key: String, text: String, isUser: Boolean) = TimelineEntry(
    key = key,
    sender = key,
    text = text,
    isUser = isUser,
    timestamp = 0L,
    pendingAcceptance = false,
    batchGroupId = null,
)
