package com.openandroidintelligence.mobile

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.openandroidintelligence.conversation.theme.Dimensions
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 在支持控机的版本使用短信详情，其他版本从审计页验证相同的设置返回层级。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsHonestyCopyTest {

    @get:Rule
    val compose = createComposeRule()

    private val group = if (BuildConfig.ALLOW_PHONE_CONTROL) "设备能力（测试中）" else "安全与隐私"
    private val item = if (BuildConfig.ALLOW_PHONE_CONTROL) "短信" else "授权与调用记录"
    private fun openDetail() {
        compose.onNodeWithText(group).performScrollTo().performClick()
        compose.onNodeWithText(item).performScrollTo().performClick()
        if (BuildConfig.ALLOW_PHONE_CONTROL) compose.onNodeWithTag("capability-core-card:sms").assertExists()
        else compose.onNodeWithText("授权与调用记录").assertIsDisplayed()
    }

    @Test
    fun sidebarSystemBackNavigatesSubpagesBeforeClosingSettings() {
        var closeCalls = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        val environment = settingsEnvironment()
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            MaterialTheme {
                SettingsScreen(
                    environment = environment,
                    onBack = { closeCalls++ },
                    presentation = SettingsPresentation.SIDEBAR,
                )
            }
        }

        openDetail()

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText(item).performScrollTo().assertIsDisplayed()
        assertEquals("从详情页返回不得关闭设置", 0, closeCalls)
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText(group).performScrollTo().assertIsDisplayed()
        assertEquals("从授权页返回不得关闭设置", 0, closeCalls)
        compose.runOnIdle { dispatcher.onBackPressed() }
        assertEquals("设置根页返回才退出面板", 1, closeCalls)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun modalDrawerSystemBackPopsSettingsBeforeClosingTheDrawer() {
        val environment = settingsEnvironment()
        var closeCalls = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var drawerState: DrawerState

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            val drawer = rememberDrawerState(DrawerValue.Closed)
            drawerState = drawer
            val scope = rememberCoroutineScope()
            MaterialTheme {
                ModalNavigationDrawer(
                    drawerState = drawer,
                    drawerContent = {
                        ModalDrawerSheet(modifier = Modifier.width(Dimensions.DrawerWidth)) {
                            SettingsScreen(
                                environment = environment,
                                onBack = {
                                    closeCalls++
                                    scope.launch { drawer.close() }
                                },
                                presentation = SettingsPresentation.SIDEBAR,
                            )
                        }
                    },
                ) {
                    TextButton(onClick = { scope.launch { drawer.open() } }) {
                        Text("打开设置")
                    }
                }
            }
        }

        compose.onNodeWithText("打开设置").performClick()
        compose.runOnIdle { assertEquals("设置抽屉应已打开", DrawerValue.Open, drawerState.currentValue) }
        openDetail()

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText(item).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("从短信页返回不得关闭设置", 0, closeCalls)
            assertEquals("从短信页返回时抽屉必须保持打开", DrawerValue.Open, drawerState.currentValue)
            assertEquals("从短信页返回时抽屉不能开始关闭", DrawerValue.Open, drawerState.targetValue)
        }

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.onNodeWithText(group).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("从授权页返回不得关闭设置", 0, closeCalls)
            assertEquals("从授权页返回时抽屉必须保持打开", DrawerValue.Open, drawerState.currentValue)
            assertEquals("从授权页返回时抽屉不能开始关闭", DrawerValue.Open, drawerState.targetValue)
        }

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.runOnIdle {
            assertEquals("设置根页返回应调用关闭回调", 1, closeCalls)
            assertEquals("设置根页返回后抽屉应关闭", DrawerValue.Closed, drawerState.currentValue)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w411dp-h891dp-420dpi")
    fun sidebarSettingsFitWithin320dpWithLargerText() {
        val environment = settingsEnvironment()
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                MaterialTheme {
                    Box(Modifier.size(320.dp, 700.dp).testTag("settings-sidebar")) {
                        SettingsScreen(
                            environment = environment,
                            onBack = {},
                            presentation = SettingsPresentation.SIDEBAR,
                        )
                    }
                }
            }
        }

        fun assertTextFits(label: String) {
            val node = compose.onNodeWithText(label).performScrollTo()
            val textBounds = node.fetchSemanticsNode().boundsInRoot
            val panelBounds = compose.onNodeWithTag("settings-sidebar").fetchSemanticsNode().boundsInRoot
            assertTrue("$label 不应超出侧栏左边界", textBounds.left >= panelBounds.left)
            assertTrue("$label 不应超出侧栏右边界", textBounds.right <= panelBounds.right)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("$label 必须具有可检查的文本布局", layouts.isNotEmpty())
            layouts.forEach { layout ->
                val lineCount = layout.lineCount
                assertTrue("$label 必须包含至少一行", lineCount > 0)
                for (line in 0 until lineCount) {
                    assertFalse("$label 第 $line 行不应被省略", layout.isLineEllipsized(line))
                }
            }
        }

        assertTextFits("外观与交互")
        compose.onNodeWithText("外观与交互").performClick()
        assertTextFits("减少动画")
    }

    private fun settingsEnvironment(): PlatformSettingsEnvironment = nativeTestSettings()
}
