package com.openandroidintelligence.mobile.settings.appearance

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.ThemePalette
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.SettingsUiState
import com.openandroidintelligence.mobile.ThemePreference
import com.openandroidintelligence.mobile.onboarding.screens.AppearanceSetupScreen
import com.openandroidintelligence.mobile.settings.SettingsPageColumn
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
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
@Config(sdk = [34], application = Application::class)
class AppearanceSettingsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun settingsDisablesPresetsWhileDynamicOnAndExposesOtherSettings() {
        var settings by mutableStateOf(AppearanceSettings(dynamicColor = true))
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(appearance = settings),
                    presentation = SettingsPresentation.SIDEBAR,
                    onBack = {},
                    onSetTheme = { settings = settings.copy(theme = it) },
                    onSetDynamicColor = { settings = settings.copy(dynamicColor = it) },
                    onSetDynamicIconColor = { settings = settings.copy(dynamicIconColor = it) },
                    onSetPalette = { settings = settings.copy(palette = it) },
                    onSetReduceMotion = { settings = settings.copy(reduceMotion = it) },
                    onStreamingHapticFeedbackChange = { settings = settings.copy(streamingHapticFeedback = it) },
                )
            }
        }
        compose.onNodeWithText("靛蓝").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("系统动态取色").performScrollTo().performClick()
        compose.onNodeWithText("靛蓝").performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(settings.dynamicColor)
            assertEquals(ThemePalette.INDIGO, settings.palette)
        }
        compose.onNodeWithText("靛蓝").assertIsSelected()
        compose.onNodeWithText("图标动态取色").performScrollTo().performClick()
        compose.onNodeWithText("减少动画").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(settings.dynamicIconColor)
            assertTrue(settings.reduceMotion)
        }
        compose.onNodeWithText("震动反馈").performScrollTo().assertIsOn()
    }

    @Test
    fun streamingHapticFeedbackIsOnByDefaultAndKeepsItsCopy() {
        var settings by mutableStateOf(AppearanceSettings())
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(appearance = settings),
                    presentation = SettingsPresentation.SCREEN,
                    onBack = {},
                    onSetTheme = {},
                    onSetDynamicColor = {},
                    onSetDynamicIconColor = {},
                    onSetPalette = {},
                    onSetReduceMotion = {},
                    onStreamingHapticFeedbackChange = { settings = settings.copy(streamingHapticFeedback = it) },
                )
            }
        }

        val haptic = compose.onNodeWithText("震动反馈").performScrollTo().assertIsOn()
        compose.onNodeWithText("输出时伴随轻微震动触觉反馈").performScrollTo().assertExists()
        assertEquals(1, compose.onAllNodesWithText("震动反馈").fetchSemanticsNodes().size)
        haptic.performClick().assertIsOff()
        compose.runOnIdle { assertFalse(settings.streamingHapticFeedback) }
        haptic.performClick().assertIsOn()
        compose.runOnIdle { assertTrue(settings.streamingHapticFeedback) }
    }

    @Test
    fun onboardingPresetTurnsDynamicOffWithoutAddingIconOrMotionSettings() {
        var settings by mutableStateOf(AppearanceSettings(dynamicColor = true))
        var next = 0
        var back = 0
        compose.setContent {
            MaterialTheme {
                AppearanceSetupScreen(
                    settings = settings,
                    onSetTheme = { settings = settings.copy(theme = it) },
                    onSetDynamicColor = { settings = settings.copy(dynamicColor = it) },
                    onSetPalette = { settings = settings.copy(palette = it, dynamicColor = false) },
                    onNext = { next++ },
                    onBack = { back++ },
                )
            }
        }
        compose.onNodeWithText("色彩主题").performScrollTo().assertExists()
        compose.onNodeWithText("图标同款").performScrollTo().assertExists()
        compose.onNodeWithText("靛蓝").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(ThemePalette.INDIGO, settings.palette)
            assertFalse(settings.dynamicColor)
        }
        compose.onNodeWithText("图标动态取色").assertDoesNotExist()
        compose.onNodeWithText("减少动画").assertDoesNotExist()
        compose.onNodeWithTag("onboarding-appearance-next").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle {
            assertEquals(1, next)
            assertEquals(1, back)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w720dp-h1000dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideSettingsPairPresetsAndPreserveTheSelectedPalette() {
        var current by mutableStateOf(AppearanceSettings(dynamicColor = false))
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(appearance = current),
                    presentation = SettingsPresentation.SIDEBAR, onBack = {},
                    onSetTheme = {}, onSetDynamicColor = {}, onSetDynamicIconColor = {},
                    onSetReduceMotion = {}, onStreamingHapticFeedbackChange = {},
                    onSetPalette = { current = current.copy(palette = it) },
                )
            }
        }
        val first = compose.onNodeWithText("炽橙").assertIsSelected()
        val next = compose.onNodeWithText("靛蓝")
        val left = first.fetchSemanticsNode().touchBoundsInRoot
        val right = next.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(left.top, right.top, 1f)
        assertTrue("两个色板的触控区域应彼此分离", left.right < right.left)
        next.performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(ThemePalette.INDIGO, current.palette) }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w420dp-h1200dp-160dpi")
    fun groupedPresetsExposeSingleSelectionAndIndependentTargets() {
        var appearance by mutableStateOf(AppearanceSettings(dynamicColor = false))
        var calls = 0
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(appearance = appearance),
                    presentation = SettingsPresentation.SCREEN, onBack = {},
                    onSetTheme = {}, onSetDynamicColor = {}, onSetDynamicIconColor = {},
                    onSetReduceMotion = {}, onStreamingHapticFeedbackChange = {},
                    onSetPalette = { palette ->
                        calls++
                        appearance = appearance.copy(palette = palette)
                    },
                )
            }
        }
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val first = compose.onNodeWithText("炽橙").assert(radio).assertIsSelected()
        val second = compose.onNodeWithText("靛蓝").assert(radio)
        val start = first.fetchSemanticsNode().touchBoundsInRoot
        val next = second.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(start.height >= 48f && next.height >= 48f)
        assertEquals("分组色板之间应保留官方间隔", 2f, next.top - start.bottom, 0.5f)
        second.performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w400dp-h1700dp-160dpi")
    fun groupedMotionAndHapticSwitchesUpdateOnceAndAnnounceTheirState() {
        var settings by mutableStateOf(AppearanceSettings())
        var calls = 0
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(appearance = settings),
                    presentation = SettingsPresentation.SCREEN,
                    onBack = {}, onSetTheme = {}, onSetDynamicColor = {}, onSetDynamicIconColor = {}, onSetPalette = {},
                    onSetReduceMotion = { calls++; settings = settings.copy(reduceMotion = it) },
                    onStreamingHapticFeedbackChange = { calls++; settings = settings.copy(streamingHapticFeedback = it) },
                )
            }
        }
        val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        val reduce = compose.onNodeWithText("减少动画").performScrollTo().assert(switch).assertIsOff()
        val haptic = compose.onNodeWithText("震动反馈").performScrollTo().assert(switch).assertIsOn()
        val first = reduce.fetchSemanticsNode().touchBoundsInRoot
        val second = haptic.fetchSemanticsNode().touchBoundsInRoot
        assertEquals("两行开关需保留官方分组间隔", 2f, second.top - first.bottom, 0.5f)
        reduce.performClick().assertIsOn()
        haptic.performClick().assertIsOff()
        compose.runOnIdle { assertEquals(2, calls) }
    }

    @Test
    fun failedSaveIsVisibleAndDoesNotChangeSelectedTheme() {
        compose.setContent {
            MaterialTheme {
                AppearanceSettingsScreen(
                    uiState = SettingsUiState(), presentation = SettingsPresentation.SCREEN, onBack = {},
                    onSetTheme = { error("cannot save") }, onSetDynamicColor = {},
                    onSetDynamicIconColor = {}, onSetPalette = {}, onSetReduceMotion = {},
                    onStreamingHapticFeedbackChange = {},
                )
            }
        }
        compose.onNodeWithText("月之暗面").performClick()
        compose.onNodeWithText("外观设置未能保存，请重试。").assertExists()
        compose.onNodeWithText("跟随系统").assertIsSelected()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
    fun themeSelectorSpringsWithOvershootOnSelectionAndSnapsWhenReduced() {
        var settings by mutableStateOf(AppearanceSettings())
        var reduceMotion by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = reduceMotion)) {
                MaterialExpressiveTheme {
                    AppearanceSettingsScreen(
                        uiState = SettingsUiState(appearance = settings),
                        presentation = SettingsPresentation.SCREEN, onBack = {},
                        onSetTheme = { settings = settings.copy(theme = it) },
                        onSetDynamicColor = {}, onSetDynamicIconColor = {}, onSetPalette = {},
                        onSetReduceMotion = {}, onStreamingHapticFeedbackChange = {},
                    )
                }
            }
        }
        val dark = compose.onNodeWithText("月之暗面")
        val initialWidth = dark.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.autoAdvance = false
        dark.performClick()
        val widths = mutableListOf<Float>()
        repeat(35) {
            compose.mainClock.advanceTimeBy(16L)
            widths += dark.fetchSemanticsNode().boundsInRoot.width
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val settledWidth = dark.fetchSemanticsNode().boundsInRoot.width
        assertTrue("选中后宽度应大于未选中宽度", settledWidth > initialWidth + 1f)
        assertTrue("MD3 弹簧动画应存在选中回弹过冲", (widths.maxOrNull() ?: 0f) > settledWidth + 0.2f)

        reduceMotion = true
        compose.waitForIdle()
        val light = compose.onNodeWithText("月之亮面")
        compose.mainClock.autoAdvance = false
        light.performClick()
        val reducedSamples = mutableListOf<Float>()
        repeat(25) {
            compose.mainClock.advanceTimeBy(16L)
            reducedSamples += light.fetchSemanticsNode().boundsInRoot.width
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val reducedSettled = light.fetchSemanticsNode().boundsInRoot.width
        assertTrue("减少动画开启时选中后仍应正确切换宽度", reducedSettled > initialWidth + 1f)
        assertTrue("减少动画开启时不应出现回弹过冲", (reducedSamples.maxOrNull() ?: 0f) <= reducedSettled + 0.2f)
        assertTrue("减少动画开启时应直接跳变无中间插值帧", reducedSamples.map { it.toInt() }.distinct().size <= 2)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-420dpi")
    fun sidebarAtLargeFontKeepsThemeLabelsReadable() {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                MaterialTheme {
                    Box(Modifier.size(320.dp, 700.dp).testTag("appearance-sidebar")) {
                        AppearanceSettingsScreen(
                            uiState = SettingsUiState(), presentation = SettingsPresentation.SIDEBAR, onBack = {},
                            onSetTheme = {}, onSetDynamicColor = {}, onSetDynamicIconColor = {},
                            onSetPalette = {}, onSetReduceMotion = {}, onStreamingHapticFeedbackChange = {},
                        )
                    }
                }
            }
        }
        listOf("跟随系统", "月之亮面", "月之暗面", "系统动态取色", "图标动态取色", "减少动画").forEach { label ->
            val bounds = compose.onNodeWithText(label).performScrollTo().fetchSemanticsNode().boundsInRoot
            val panel = compose.onNodeWithTag("appearance-sidebar").fetchSemanticsNode().boundsInRoot
            assertTrue("$label 超出侧栏", bounds.left >= panel.left && bounds.right <= panel.right)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("$label 缺少文本布局", layouts.isNotEmpty())
            layouts.forEach { layout ->
                val lineCount = layout.lineCount
                assertTrue("$label 必须包含至少一行", lineCount > 0)
                for (line in 0 until lineCount) {
                    assertFalse("$label 第 $line 行不应被省略", layout.isLineEllipsized(line))
                }
            }
        }
    }

    @Test
    fun themeModeUsesSunMoonAndSystemIcons() {
        assertEquals(Icons.Outlined.LightMode, themeSelectionIcon(ThemePreference.LIGHT))
        assertEquals(Icons.Outlined.DarkMode, themeSelectionIcon(ThemePreference.DARK))
        assertEquals(Icons.Outlined.BrightnessAuto, themeSelectionIcon(ThemePreference.SYSTEM))
    }

    @Test
    @Config(qualifiers = "w420dp-h800dp-160dpi")
    fun screenModeDegradesThemeSelectorToRadioButtonsWhenLandscapeSafeInsetsShrinkContent() {
        compose.setContent {
            Box(Modifier.size(420.dp, 700.dp)) {
                MaterialTheme {
                    SettingsPageColumn(contentPadding = PaddingValues(horizontal = 72.dp)) {
                        AppearanceEditorContent(
                            settings = AppearanceSettings(),
                            onSetTheme = {},
                            onSetDynamicColor = {},
                            onSetDynamicIconColor = {},
                            onSetPalette = {},
                            onSetReduceMotion = {},
                            onStreamingHapticFeedbackChange = {},
                        )
                    }
                }
            }
        }
        // 420dp 减去两侧共 144dp 横屏安全区及卡片边距后不足 320dp，应降级为单选框列表而非分段按钮
        listOf("跟随系统", "月之亮面", "月之暗面").forEach { label ->
            compose.onNodeWithText(label)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        }
    }
}
