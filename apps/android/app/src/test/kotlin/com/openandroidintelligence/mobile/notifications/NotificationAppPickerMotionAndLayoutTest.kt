package com.openandroidintelligence.mobile.notifications

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.push.PushFilterEditor
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h640dp-160dpi")
class NotificationAppPickerMotionAndLayoutTest {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun `标准动态下选择应用页自下而上滑入并自上而下退场`() {
        val open = mutableStateOf(false)
        renderPicker(open = open, reduceMotion = false)
        compose.mainClock.autoAdvance = false

        compose.onNodeWithTag("open-picker").performClick()
        advanceUntilPickerMounted()
        compose.mainClock.advanceTimeBy(48)
        val enteringTop = pickerTop()
        compose.mainClock.advanceTimeBy(1_000)
        val settledTop = pickerTop()
        assertTrue("入场中段应位于终点下方: entering=$enteringTop settled=$settledTop", enteringTop > settledTop + 1f)

        compose.onNodeWithContentDescription(context.getString(UiR.string.capability_apps_close)).performClick()
        compose.mainClock.advanceTimeUntil(500) { pickerTop() > settledTop + 1f }
        val exitingTop = pickerTop()
        assertTrue("退场中段应向下滑出: exiting=$exitingTop settled=$settledTop", exitingTop > settledTop + 1f)

        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(false, open.value)
        compose.onNodeWithTag("notification-app-picker").assertDoesNotExist()
    }

    @Test fun `减少动态下选择应用页不做垂直位移并仍能正常关闭`() {
        val open = mutableStateOf(false)
        renderPicker(open = open, reduceMotion = true)
        compose.mainClock.autoAdvance = false

        compose.onNodeWithTag("open-picker").performClick()
        advanceUntilPickerMounted()
        compose.mainClock.advanceTimeBy(48)
        val enteringTop = pickerTop()
        compose.mainClock.advanceTimeBy(400)
        val settledTop = pickerTop()
        assertEquals(settledTop, enteringTop, 0.5f)

        compose.onNodeWithContentDescription(context.getString(UiR.string.capability_apps_close)).performClick()
        compose.mainClock.advanceTimeBy(48)
        val exitingTop = pickerTop()
        assertEquals(settledTop, exitingTop, 0.5f)

        compose.mainClock.advanceTimeBy(400)
        assertEquals(false, open.value)
        compose.onNodeWithTag("notification-app-picker").assertDoesNotExist()
    }

    @Test fun appRowsUseSeparateNativeTargetsAndPreserveSelectionAcrossSearch() {
        val selected = mutableStateOf(emptySet<String>())
        val apps = listOf(
            InstalledNotificationApp(packageId = "com.example.mail", label = "Mail"),
            InstalledNotificationApp(packageId = "com.example.chat", label = "Chat"),
        )
        var changes = 0
        compose.setContent {
            MaterialTheme {
                NotificationAppPicker(
                    apps = apps, loadFailed = false, selectedPackages = selected.value,
                    enabled = true, saveFailed = false, presentation = SettingsPresentation.SCREEN,
                    onSelectionChanged = { changes++; selected.value = it }, onRetry = {}, onClose = {},
                )
            }
        }
        val mail = compose.onNodeWithTag("notification-app-com.example.mail")
        val chat = compose.onNodeWithTag("notification-app-com.example.chat")
        val first = mail.assertIsOff().fetchSemanticsNode()
        val second = chat.assertIsOff().fetchSemanticsNode()
        assertEquals(Role.Checkbox, first.config[SemanticsProperties.Role])
        assertEquals(2f, second.touchBoundsInRoot.top - first.touchBoundsInRoot.bottom, 0.5f)
        mail.performClick().assertIsOn()
        compose.onNodeWithTag("notification-app-search").performTextReplacement("Chat")
        mail.assertDoesNotExist()
        chat.performClick().assertIsOn()
        compose.onNodeWithTag("notification-app-search").performTextReplacement("")
        mail.assertIsOn()
        compose.runOnIdle { assertEquals(2, changes) }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bulkActionsStayTogetherBelowCountWhenTheirCombinedWidthFitsTheNextRow() {
        val mail = InstalledNotificationApp(packageId = "com.example.mail", label = "Mail")
        compose.setContent {
            MaterialTheme {
                NotificationAppPicker(
                    apps = listOf(mail), loadFailed = false, selectedPackages = setOf(mail.packageId),
                    enabled = true, saveFailed = false, presentation = SettingsPresentation.SCREEN,
                    onSelectionChanged = {}, onRetry = {}, onClose = {},
                )
            }
        }
        val count = context.getString(UiR.string.capability_notification_select_apps, 1)
        val header = compose.onNodeWithText(count).fetchSemanticsNode().boundsInRoot
        val first = compose.onNodeWithTag("notification-app-select-all").fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag("notification-app-invert-selection").fetchSemanticsNode().boundsInRoot
        assertTrue("应在计数下方展示两枚操作", first.top >= header.bottom)
        assertEquals(first.top, second.top, 1f)
        assertTextCompletelyVisible(context.getString(UiR.string.capability_apps_invert_selection))
    }

    @Test fun `长包名严格单行省略且顶部操作胶囊正常工作`() {
        val longPackage = "com.openandroidintelligence.very.long.enterprise.messaging.client.production.package.name"
        val open = mutableStateOf(true)
        val selected = mutableStateOf(emptySet<String>())
        val apps = listOf(InstalledNotificationApp(packageId = longPackage, label = "超长名称应用"))
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    if (open.value) {
                        NotificationAppPicker(
                            apps = apps,
                            loadFailed = false,
                            selectedPackages = selected.value,
                            enabled = true,
                            saveFailed = false,
                            presentation = SettingsPresentation.SCREEN,
                            onSelectionChanged = { selected.value = it },
                            onRetry = {},
                            onClose = { open.value = false },
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("notification-app-select-all").assertIsDisplayed().performClick()
        assertEquals(setOf(longPackage), selected.value)
        compose.onNodeWithTag("notification-app-invert-selection").assertIsDisplayed().performClick()
        assertEquals(emptySet<String>(), selected.value)

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(longPackage, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("长包名应保持单行展示不折行", 1, layouts.single().lineCount)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下批量操作胶囊分别换行且不截断`() {
        val mail = InstalledNotificationApp(packageId = "com.example.mail", label = "Mail")
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalMotionPolicy provides MotionPolicy(reduceMotion = true),
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                MaterialTheme {
                    NotificationAppPicker(
                        apps = listOf(mail),
                        loadFailed = false,
                        selectedPackages = setOf(mail.packageId),
                        enabled = true,
                        saveFailed = false,
                        presentation = SettingsPresentation.SCREEN,
                        onSelectionChanged = {},
                        onRetry = {},
                        onClose = {},
                    )
                }
            }
        }
        assertTextNotEllipsized(context.getString(UiR.string.capability_apps_clear_selection))
        assertTextNotEllipsized(context.getString(UiR.string.capability_apps_invert_selection))
        val selectAllBounds = compose.onNodeWithTag("notification-app-select-all").fetchSemanticsNode().boundsInRoot
        val invertBounds = compose.onNodeWithTag("notification-app-invert-selection").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "320dp 英文大字模式下两枚操作胶囊应分别换行展示: selectAll=$selectAllBounds invert=$invertBounds",
            invertBounds.top >= selectAllBounds.bottom - 1f,
        )
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下前缀相同的两行应用名可区分且包名保持单行`() {
        val euPackage = "com.openandroidintelligence.enterprise.team.inbox.europe.production"
        val usPackage = "com.openandroidintelligence.enterprise.team.inbox.americas.production"
        val apps = listOf(
            InstalledNotificationApp(packageId = euPackage, label = "Team Inbox EU"),
            InstalledNotificationApp(packageId = usPackage, label = "Team Inbox US"),
        )
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalMotionPolicy provides MotionPolicy(reduceMotion = true),
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                MaterialTheme {
                    NotificationAppPicker(
                        apps = apps, loadFailed = false, selectedPackages = emptySet(),
                        enabled = true, saveFailed = false, presentation = SettingsPresentation.SCREEN,
                        onSelectionChanged = {}, onRetry = {}, onClose = {},
                    )
                }
            }
        }
        assertTextNotEllipsized("Team Inbox EU")
        assertTextNotEllipsized("Team Inbox US")
        compose.onNodeWithTag("notification-app-list").performScrollToNode(hasText(euPackage))
        val packageLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(euPackage, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(packageLayouts) }
        assertEquals("包名应保持单行省略", 1, packageLayouts.single().lineCount)
    }

    @Test
    @Config(qualifiers = "en-w360dp-h640dp-160dpi")
    fun `胶囊输入框填写内容后仍保留无障碍字段用途`() {
        val mail = InstalledNotificationApp(packageId = "com.example.mail", label = "Mail")
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    NotificationAppPicker(
                        apps = listOf(mail), loadFailed = false, selectedPackages = emptySet(),
                        enabled = true, saveFailed = false, presentation = SettingsPresentation.SCREEN,
                        onSelectionChanged = {}, onRetry = {}, onClose = {},
                    )
                }
            }
        }
        val expectedSearchLabel = context.getString(UiR.string.capability_app_search)
        compose.onNodeWithTag("notification-app-search").performTextReplacement("mail")
        val searchConfig = compose.onNodeWithTag("notification-app-search").fetchSemanticsNode().config
        assertEquals("mail", searchConfig.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals(listOf(expectedSearchLabel), searchConfig.getOrNull(SemanticsProperties.ContentDescription))
        compose.onNodeWithContentDescription(expectedSearchLabel).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-w360dp-h640dp-160dpi")
    fun `推送关键词胶囊输入框填写后仍保留无障碍字段用途`() {
        compose.setContent {
            MaterialTheme {
                PushFilterEditor(
                    labelRes = UiR.string.capability_push_keywords_hint,
                    values = emptySet(),
                    enabled = true,
                    tagPrefix = "push-sms",
                    onChange = {},
                )
            }
        }
        val expectedHint = context.getString(UiR.string.capability_push_keywords_hint)
        compose.onNodeWithTag("push-sms-input").performTextReplacement("code")
        val filterConfig = compose.onNodeWithTag("push-sms-input").fetchSemanticsNode().config
        assertEquals("code", filterConfig.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals(listOf(expectedHint), filterConfig.getOrNull(SemanticsProperties.ContentDescription))
        compose.onNodeWithContentDescription(expectedHint).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下应用搜索占位提示完整可见`() {
        val mail = InstalledNotificationApp(packageId = "com.example.mail", label = "Mail")
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalMotionPolicy provides MotionPolicy(reduceMotion = true),
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                MaterialTheme {
                    NotificationAppPicker(
                        apps = listOf(mail), loadFailed = false, selectedPackages = emptySet(),
                        enabled = true, saveFailed = false, presentation = SettingsPresentation.SCREEN,
                        onSelectionChanged = {}, onRetry = {}, onClose = {},
                    )
                }
            }
        }
        assertTextCompletelyVisible(context.getString(UiR.string.capability_app_search))
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下电话号码筛选占位提示完整可见`() {
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 2f)) {
                MaterialTheme {
                    Box(Modifier.width(256.dp)) {
                        PushFilterEditor(
                            labelRes = UiR.string.capability_push_phone_numbers_hint,
                            values = emptySet(),
                            enabled = true,
                            tagPrefix = "push-sms",
                            onChange = {},
                        )
                    }
                }
            }
        }
        assertTextCompletelyVisible(context.getString(UiR.string.capability_push_phone_numbers_hint))
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    fun `大字模式下胶囊输入框保留完成键盘动作并收起软键盘`() {
        var hideCount = 0
        val keyboard = object : SoftwareKeyboardController {
            override fun show() = Unit
            override fun hide() { hideCount++ }
        }
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
                LocalSoftwareKeyboardController provides keyboard,
            ) {
                MaterialTheme {
                    PushFilterEditor(
                        labelRes = UiR.string.capability_push_phone_numbers_hint,
                        values = emptySet(),
                        enabled = true,
                        tagPrefix = "push-sms",
                        onChange = {},
                    )
                }
            }
        }
        val input = compose.onNodeWithTag("push-sms-input")
        input.performClick().assertIsFocused()
        input.performTextReplacement("10086")
        assertEquals(ImeAction.Done, input.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ImeAction))
        input.performImeAction()
        assertEquals(1, hideCount)
    }

    private fun assertTextNotEllipsized(text: String) {
        compose.onNodeWithTag("notification-app-list").performScrollToNode(hasText(text))
        assertTextCompletelyVisible(text)
    }

    private fun assertTextCompletelyVisible(text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val detail = "size=${layout.size} paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
            "lines=${layout.lineCount} overflowW=${layout.didOverflowWidth} overflowH=${layout.didOverflowHeight}"
        // 按仓库 SettingsTextLayoutSignalTest 约定，避免 Compose 1.7 无回调 Text 的 didOverflowWidth 假阳性。
        assertEquals("全部字符应完整可见: $text ($detail)", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse("文案不应发生纵向溢出: $text ($detail)", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("文案第 $line 行不应被省略截断: $text ($detail)", layout.isLineEllipsized(line))
            assertTrue("文案第 $line 行左缘不应越界: $text ($detail)", layout.getLineLeft(line) >= -1f)
            assertTrue("文案第 $line 行右缘不应超出容器: $text ($detail)", layout.getLineRight(line) <= layout.size.width + 1f)
        }
    }

    private fun renderPicker(open: MutableState<Boolean>, reduceMotion: Boolean) {
        val apps = listOf(InstalledNotificationApp(packageId = "com.example.mail", label = "示例邮件"))
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = reduceMotion)) {
                MaterialTheme {
                    Text("open", modifier = Modifier.testTag("open-picker").clickable { open.value = true })
                    if (open.value) {
                        NotificationAppPicker(
                            apps = apps,
                            loadFailed = false,
                            selectedPackages = emptySet(),
                            enabled = true,
                            saveFailed = false,
                            presentation = SettingsPresentation.SCREEN,
                            onSelectionChanged = {},
                            onRetry = {},
                            onClose = { open.value = false },
                        )
                    }
                }
            }
        }
    }

    private fun advanceUntilPickerMounted() {
        repeat(6) {
            if (compose.onAllNodesWithTag("notification-app-picker").fetchSemanticsNodes().isNotEmpty()) return
            compose.mainClock.advanceTimeByFrame()
        }
    }

    private fun pickerTop(): Float =
        compose.onNodeWithTag("notification-app-picker").fetchSemanticsNode().boundsInRoot.top
}
