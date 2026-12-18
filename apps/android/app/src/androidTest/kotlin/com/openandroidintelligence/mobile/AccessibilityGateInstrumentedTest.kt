package com.openandroidintelligence.mobile

import android.os.Build
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.apps.common.testing.accessibility.framework.checks.SpeakableTextPresentCheck
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityViewCheckException
import com.openandroidintelligence.conversation.components.SettingsSwitchItem
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.mobile.onboarding.screens.WelcomeScreen
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.workbench.CommandAutocompletePopup
import com.openandroidintelligence.conversation.workbench.SessionQuickControlBar
import com.openandroidintelligence.conversation.workbench.SessionQuickControlCallbacks
import com.openandroidintelligence.conversation.workbench.SessionQuickControlTags
import com.openandroidintelligence.conversation.workbench.SessionQuickControlUiState
import com.openandroidintelligence.conversation.workbench.ComposerBar
import com.openandroidintelligence.conversation.workbench.MarkdownToolCallView
import com.openandroidintelligence.conversation.workbench.TimelineBlock
import com.openandroidintelligence.plugin.ui.PluginDeclarativeUi
import com.openandroidintelligence.plugin.ui.PluginUiActionValue
import com.openandroidintelligence.plugin.ui.UiActionId
import com.openandroidintelligence.plugin.ui.UiComponent
import com.openandroidintelligence.plugin.ui.UiContribution
import com.openandroidintelligence.plugin.ui.UiSelectOption
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class AccessibilityGateInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun settingsNavigationChecksCategoryAndBackButton() {
        val application = compose.activity.application as OpenAndroidIntelligenceApplication
        val environment = application.platformSettingsEnvironment()
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                SettingsScreen(environment, onBack = {})
            }
        }

        val appearancePageTitle = resourceText(UiR.string.settings_title_appearance)
        // 兼容设置总览尚未资源化的标签与页面使用的已本地化文案。
        val categoryLabel = hasText(appearancePageTitle) or hasText("外观与交互")
        val appearance = compose.onNode(hasClickAction() and categoryLabel)
        appearance.performScrollTo().assertAccessibleControl(Role.Button).performClick()
        compose.onNode(hasText(appearancePageTitle) and !hasClickAction()).assertIsDisplayed()

        // 设置页旧版返回说明固定为中文，资源化后的标签也可被定位。
        val backLabel = hasContentDescription(resourceText(UiR.string.common_action_back)) or hasContentDescription("返回")
        val back = compose.onNode(hasClickAction() and backLabel)
        back.assertAccessibleControl(Role.Button).assertRenderedContrast(3.0).performClick()
        appearance.assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun settingsSwitchExposesStateAndRespondsToKeyboardFocus() {
        compose.enableAccessibilityChecks()
        val title = resourceText(UiR.string.settings_streaming_haptic_feedback)
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        var checked by remember { mutableStateOf(false) }
                        SettingsSwitchItem(headline = title, checked = checked, onCheckedChange = { checked = it })
                    }
                }
            }
        }

        val switch = compose.onNode(hasClickAction() and hasText(title))
        switch.assertAccessibleControl(Role.Switch).assertIsOff().performClick().assertIsOn()
        // 经系统分发 Tab，使设备能从触摸模式切换到键盘导航。
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (switch.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) != true) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        }
        switch.assertIsFocused().tryPerformAccessibilityChecks()
        // 保留系统 Tab 获取的焦点，由同一测试窗口分发完整回车按下和抬起事件。
        switch.performKeyInput { pressKey(Key.Enter) }
        switch.assertIsOff()
    }

    @Test fun unlabeledIconFailsAtfAndTheSameControlPassesWithALabel() {
        val label = mutableStateOf<String?>(null)
        var clicks = 0
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        IconButton(onClick = { clicks++ }, modifier = Modifier.testTag("atf-icon-fixture")) {
                            Icon(Icons.Default.Close, contentDescription = label.value)
                        }
                    }
                }
            }
        }

        val button = compose.onNodeWithTag("atf-icon-fixture")
        val failure = assertThrows(AccessibilityViewCheckException::class.java) { button.performClick() }
        val missingLabel = failure.results.any { result ->
            result.sourceCheckClass == SpeakableTextPresentCheck::class.java &&
                result.resultId == SpeakableTextPresentCheck.RESULT_ID_MISSING_SPEAKABLE_TEXT
        }
        assertTrue("ATF 必须报告可操作图标缺少可朗读的标签", missingLabel)
        val closeLabel = resourceText(UiR.string.common_action_close)
        compose.runOnIdle {
            assertEquals(0, clicks)
            label.value = closeLabel
        }
        compose.onNode(hasClickAction() and hasContentDescription(closeLabel)).performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test fun pluginChoicesExposeOneSelectionAndDispatchOnlyThroughTheHost() {
        val selection = mutableStateOf("a")
        var actions = 0
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = true, dynamicColor = false, reduceMotion = true) {
                val choice = UiComponent.Select(
                    id = "source", label = "数据源", value = selection.value,
                    options = listOf(UiSelectOption("a", "选项甲"), UiSelectOption("b", "选项乙")),
                    action = UiActionId.SET_SETTING,
                )
                Surface(Modifier.fillMaxSize()) {
                    PluginDeclarativeUi(UiContribution("plugin", null, choice), onAction = { id, action, value ->
                        assertEquals("source", id)
                        assertEquals(UiActionId.SET_SETTING, action)
                        selection.value = (value as PluginUiActionValue.ChoiceValue).optionId
                        actions++
                    })
                }
            }
        }
        val group = SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)
        val first = compose.onNodeWithText("选项甲").assertAccessibleControl(Role.RadioButton)
        val second = compose.onNodeWithText("选项乙").assertAccessibleControl(Role.RadioButton)
        first.assert(hasAnyAncestor(group)).assertIsSelected()
        second.assert(hasAnyAncestor(group)).assertIsNotSelected().performClick().assertIsSelected()
        first.assertIsNotSelected()
        compose.runOnIdle { assertEquals(1, actions) }
    }

    @Test fun composerAnnouncesSendAndAttachmentActionsInDynamicColor() {
        var sends = 0
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.BottomCenter) {
                        ComposerBar(
                            draft = "本地草稿", onDraftChange = {}, generation = GenerationState.IDLE,
                            canSend = true, onSend = { sends++ }, onStop = {}, onPickCamera = {},
                            onPickGallery = {}, onPickDocument = {}, onVoiceInput = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("chat-composer-attach").assertAccessibleControl(Role.Button)
        compose.onNodeWithTag("chat-composer-send").assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals(1, sends) }
    }

    @Test fun smsAuthorizationModesKeepOneSelection() {
        compose.enableAccessibilityChecks()
        checkSmsAuthorizationChoices()
    }

    @Test fun fileChangesOpenSwitchAndCloseTheDiff() {
        compose.enableAccessibilityChecks()
        checkFileChangeActions()
    }

    @Test fun attachmentLibraryExposesPickRetryRemoveAndCloseActions() {
        compose.enableAccessibilityChecks()
        checkAttachmentLibraryActions()
    }

    @Test fun bubbleWindowUsesTheWorkbenchAndClosesWithoutAnExtraList() {
        val title = "周末计划"
        val activity = compose.activity
        var closes = 0
        compose.enableAccessibilityChecks()
        BubbleAccessibilitySession().use { session ->
            compose.setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current.density
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, 1.5f),
                ) {
                    OpenAndroidIntelligenceTheme(darkTheme = true, dynamicColor = false, reduceMotion = true) {
                        BubbleChat(
                            controller = session.controller, status = null, pickers = session.pickers,
                            modifier = Modifier.size(360.dp, 540.dp),
                            title = title, onClose = { closes++ }, onLogout = {}, settings = { _, _, _ -> },
                        )
                    }
                }
            }
            compose.onNodeWithTag("chat-workbench-root").assertIsDisplayed()
            compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            compose.onNodeWithText(resourceText(UiR.string.conv_bubble_action_session_list)).assertDoesNotExist()
            compose.onNodeWithTag("chat-new-conversation").assertAccessibleControl(Role.Button)
            compose.onNodeWithTag("chat-composer-attach").assertAccessibleControl(Role.Button)
            compose.onNodeWithTag("chat-open-drawer").assertAccessibleControl(Role.Button)
                .tryPerformAccessibilityChecks().performClick()
            compose.onNodeWithTag("workbench-drawer").assertIsDisplayed()
            compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("chat-timeline").assertIsDisplayed().tryPerformAccessibilityChecks()
            compose.runOnIdle {
                assertEquals(0, closes)
                activity.onBackPressedDispatcher.onBackPressed()
            }
            compose.runOnIdle { assertEquals(1, closes) }
        }
    }

    @Test fun remoteLoginExposesProviderAndPairingActions() {
        val actions = mutableListOf<String>()
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                RemoteLoginScreen(
                    busy = false, connected = false, signedIn = false, initialOrigin = "", error = null,
                    onOpenSettings = { actions += "settings" },
                    onLogin = { _, _, _ -> error("未选择自部署登录") },
                    onScanPairing = { actions += "scan" },
                    onOAuthLogin = { actions += it },
                )
            }
        }
        val labels = listOf(
            UiR.string.remote_login_scan_pairing, UiR.string.remote_login_github,
            UiR.string.remote_login_zhihu, UiR.string.remote_login_google,
        )
        labels.forEach { id ->
            compose.onNodeWithText(resourceText(id)).performScrollTo().assertAccessibleControl(Role.Button)
                .tryPerformAccessibilityChecks().performClick()
        }
        compose.onNodeWithTag("remote-login-open-settings").performScrollTo().assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals(listOf("scan", "github", "zhihu", "google", "settings"), actions) }
    }

    @Test fun pairingRequiresExplicitConfirmationOrCancellation() {
        var cancelled = 0
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                RemotePairingAlertDialog(
                    RemoteLoginEntryState(pairingState = "origin"), onCancel = { cancelled++ },
                    onConfirmOrigin = { error("取消后不能确认") }, onConfirmHost = { error("未授权") }, onRetry = {},
                )
            }
        }
        compose.onNodeWithText(resourceText(UiR.string.remote_pairing_confirm_origin))
            .assertAccessibleControl(Role.Button).tryPerformAccessibilityChecks()
        compose.onNodeWithText(resourceText(android.R.string.cancel)).assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals(1, cancelled) }
    }

    @Test fun commandsAndQuickTaskControlsRemainAccessible() {
        val task = SessionTaskItem("one", "整理日程", SessionTaskStatus.IN_PROGRESS)
        val commands = listOf(AgentCommand("/plan", "计划"))
        val snapshot = SessionQuickControlUiState(SessionQuickControlSnapshot(tasks = listOf(task)))
        val selected = mutableStateOf("")
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = true, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        if (selected.value.isEmpty()) {
                            CommandAutocompletePopup(commands, "/p", onSelect = { selected.value = it })
                        } else {
                            SessionQuickControlBar(snapshot, SessionQuickControlCallbacks())
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("/plan").assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals("/plan", selected.value) }
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).assertAccessibleControl(Role.Button).performClick()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD_HEADER)
            .assertAccessibleControl(Role.Button).tryPerformAccessibilityChecks()
        compose.onNodeWithTag(SessionQuickControlTags.taskItem("one")).assertIsDisplayed()
    }

    @Test fun toolCallAnnouncesExpandedStateAndKeepsItsOutputReadable() {
        val result = "周末计划"
        val block = TimelineBlock.ToolCallBlock(toolName = "calendar", command = "weekend", output = result)
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) { MarkdownToolCallView(block) }
                }
            }
        }
        val toggle = compose.onNodeWithText("[calendar]")
        val output = compose.onNodeWithText(result)
        val collapsed = resourceText(UiR.string.conv_assistant_state_collapsed)
        val expanded = resourceText(UiR.string.conv_assistant_state_expanded)
        output.assertDoesNotExist()
        toggle.assertAccessibleControl(Role.Button).assertToolState(collapsed, UiR.string.conv_tool_action_expand_label)
        toggle.tryPerformAccessibilityChecks().performClick()
        toggle.assertToolState(expanded, UiR.string.conv_tool_action_collapse_label)
        output.assertIsDisplayed().tryPerformAccessibilityChecks()
        compose.onNodeWithText(resourceText(UiR.string.conv_tool_btn_copy)).assertAccessibleControl(Role.Button)
        toggle.performClick()
        toggle.assertToolState(collapsed, UiR.string.conv_tool_action_expand_label)
        output.assertDoesNotExist()
    }

    private fun SemanticsNodeInteraction.assertToolState(state: String, @StringRes action: Int) {
        assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state))
        assertEquals(resourceText(action), fetchSemanticsNode().config[SemanticsActions.OnClick].label)
    }

    @Test fun permissionGuideCanBeSkippedWithoutGrantingAnyPermission() {
        var skips = 0
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) {
                    com.openandroidintelligence.mobile.onboarding.screens.PermissionsScreen(
                        entries = com.openandroidintelligence.mobile.onboarding.buildVisiblePermissions(emptySet()),
                        statuses = emptyMap(), onRequestPermission = { error("跳过不能申请权限") },
                        onOpenSystemSettings = { error("跳过不能跳转到系统设置") },
                        onNext = { error("未选择下一步") }, onSkipOptional = { skips++ }, onBack = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("onboarding-permissions-next").assertAccessibleControl(Role.Button)
        compose.onNodeWithTag("onboarding-permissions-skip").assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals(1, skips) }
    }

    @Test fun sensitiveConfirmationHasAnAccessibleDenial() {
        var denials = 0
        val expiry = System.currentTimeMillis() + 60_000
        compose.enableAccessibilityChecks()
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                com.openandroidintelligence.mobile.screen.ScreenControlConfirmationDialog(
                    "sample", "plugin", "org.openandroidintelligence.sms.query@1.0.0", "{}", "测试 Agent",
                    "核对测试请求", "query", expiry, onApprove = { error("拒绝不得授权") }, onDeny = { denials++ },
                )
            }
        }
        compose.onNodeWithTag("screen-confirmation-deny").assertAccessibleControl(Role.Button).performClick()
        compose.runOnIdle { assertEquals(1, denials) }
    }

    @Test fun assistantActivityExposesTheExpandedSessionControls() {
        // 独立进程的助理窗口须经系统无障碍树核验，当前进程的 Compose 规则看不到它。
        AssistantWindowAccessibility(compose.activity).checkExpandedConversation()
    }

    @Test fun welcomeTitleAndBodyKeepRenderedContrastInBothThemes() {
        val darkTheme = mutableStateOf(false)
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = darkTheme.value, dynamicColor = false, reduceMotion = true) {
                Surface(Modifier.fillMaxSize()) { WelcomeScreen(onStart = {}) }
            }
        }

        compose.enableAccessibilityChecks()
        compose.onNodeWithTag("onboarding-welcome-start").assertAccessibleControl(Role.Button)
        assertWelcomeTextContrast()
        compose.runOnIdle { darkTheme.value = true }
        assertWelcomeTextContrast()
    }

    private fun assertWelcomeTextContrast() {
        val title = compose.onNodeWithText(resourceText(UiR.string.conn_onboarding_welcome_hero_title))
        title.performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { getLayout ->
            assertTrue(getLayout(layouts))
        }
        assertTrue("大字样本至少为 24sp", layouts.single().layoutInput.style.fontSize >= 24.sp)
        title.assertRenderedContrast(3.0)

        val body = resourceText(UiR.string.conn_onboarding_welcome_hero_desc_1) +
            resourceText(UiR.string.conn_onboarding_welcome_hero_desc_2)
        compose.onNodeWithText(body).performScrollTo().assertIsDisplayed().assertRenderedContrast(4.5)
    }

    private fun resourceText(@StringRes id: Int): String = compose.activity.getString(id)
}

internal fun SemanticsNodeInteraction.assertAccessibleControl(role: Role): SemanticsNodeInteraction {
    assertIsDisplayed().assertHasClickAction().assertIsEnabled()
    assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, role))
    val node = fetchSemanticsNode()
    val minimum = with(node.layoutInfo.density) { 48.dp.roundToPx() }
    val bounds = node.touchBoundsInRoot
    assertTrue("控件触控宽度至少为 48dp，实际为 ${bounds.width} 像素", bounds.width.roundToInt() >= minimum)
    assertTrue("控件触控高度至少为 48dp，实际为 ${bounds.height} 像素", bounds.height.roundToInt() >= minimum)
    return this
}

/** 在纯色背景的实际文字或图标节点中检查渲染对比度。 */
private fun SemanticsNodeInteraction.assertRenderedContrast(minimum: Double): SemanticsNodeInteraction {
    val pixels = captureToImage(timeoutMillis = 5_000).toPixelMap().buffer
    val colors = pixels.asIterable().groupingBy { it }.eachCount()
    val backgroundLuminance = Color(colors.maxBy { it.value }.key).luminance()
    val passingPixels = colors.entries.sumOf { (argb, count) ->
        val luminance = Color(argb).luminance()
        val ratio = (maxOf(luminance, backgroundLuminance) + 0.05) /
            (minOf(luminance, backgroundLuminance) + 0.05)
        if (ratio >= minimum) count else 0
    }
    // 至少 1% 的像素达到阈值，排除抗锯齿边缘及单个像素干扰。
    assertTrue("可见前景对比度需达到 $minimum∶1，达标像素为 $passingPixels/${pixels.size}",
        passingPixels >= maxOf(4, pixels.size / 100))
    return this
}
