package com.openandroidintelligence.conversation.workbench

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.design.adaptive.LocalSettingsDetailHost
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1000dp-h800dp-mdpi")
class WorkbenchControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun createThreadHasAStableTargetAndOnlyExecutesAfterRelease() {
        var calls = 0
        val busy = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                WorkbenchTopBar(
                    "主题", "服务", StreamHealth.LIVE, null, false, RenameAction.ENABLED, busy.value,
                    false, true, {}, { calls++ }, {}, {}, {}, {},
                )
            }
        }
        val action = compose.onNodeWithTag("chat-new-conversation")
        action.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val width = action.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.autoAdvance = false
        action.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(320)
        assertEquals(width, action.fetchSemanticsNode().boundsInRoot.width, 0.1f)
        assertEquals(0, calls)
        action.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { busy.value = true }
        action.assertIsNotEnabled()
        assertEquals(1, calls)
    }

    @Test fun wideSidebarAndMainUseTheRecommendedHorizontalGutter() {
        compose.setContent {
            MaterialTheme {
                WorkbenchResponsiveShell(
                    expanded = true,
                    drawer = rememberDrawerState(DrawerValue.Closed), settingsOpen = false,
                    sidebarPanel = SidebarPanel.CONVERSATIONS, reduceMotion = true,
                    dismissPhoneSettings = {}, onSettingsOpenChange = {},
                    drawerContent = { Box(Modifier.fillMaxSize().testTag("list")) },
                    mainContent = { Box(Modifier.fillMaxSize().testTag("detail")) },
                    settingsPanel = null,
                )
            }
        }
        val first = compose.onNodeWithTag("list").fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag("detail").fetchSemanticsNode().boundsInRoot
        assertEquals(320f, first.width, 0.5f)
        assertEquals(24f, second.left - first.right, 0.5f)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun phoneDrawerCancelsAPreviewAndClosesOnCommittedBack() = checkDrawerBack(false)

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun reducedDrawerKeepsItsSizeWhileBackStillClosesIt() = checkDrawerBack(true)

    private fun checkDrawerBack(reduceMotion: Boolean) {
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var state: DrawerState
        lateinit var open: () -> Unit
        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            state = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            open = { scope.launch { state.open() } }
            MaterialTheme {
                WorkbenchResponsiveShell(
                    false, state, false, SidebarPanel.CONVERSATIONS, reduceMotion, {}, {},
                    drawerContent = { Box(Modifier.fillMaxSize().testTag("drawer-content")) },
                    mainContent = {}, settingsPanel = null,
                )
            }
        }
        compose.runOnIdle { open() }
        fun bounds() = compose.onNodeWithTag("drawer-content").fetchSemanticsNode().boundsInRoot
        val initial = bounds()
        compose.runOnIdle {
            assertTrue(state.isOpen)
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(32f, 120f, 0.6f, BackEventCompat.EDGE_LEFT))
        }
        if (reduceMotion) assertEquals(initial, bounds())
        else assertTrue("抽屉必须跟随系统返回预览", bounds().height < initial.height)
        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        assertEquals(initial, bounds())
        compose.runOnIdle {
            assertTrue("取消手势须保留抽屉", state.isOpen)
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 120f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(54f, 120f, 0.9f, BackEventCompat.EDGE_LEFT))
        }
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.runOnIdle { assertTrue("完成返回后应只关闭抽屉", state.isClosed) }
    }

    @Test fun wideSettingsReleaseAndBlockFocusInTheCoveredConversation() {
        val opened = mutableStateOf(false)
        var focused = false
        compose.setContent {
            MaterialTheme {
                WorkbenchResponsiveShell(
                    true, rememberDrawerState(DrawerValue.Closed), true, SidebarPanel.SETTINGS,
                    true, {}, {}, drawerContent = {},
                    mainContent = {
                        Box(Modifier.testTag("composer").onFocusChanged { focused = it.isFocused }.focusable())
                    },
                    settingsPanel = {
                        val host = checkNotNull(LocalSettingsDetailHost.current)
                        val detail = opened.value
                        SideEffect { host(detail) }
                    },
                )
            }
        }
        val input = compose.onNodeWithTag("composer", useUnmergedTree = true)
        input.requestFocus()
        compose.runOnIdle { assertTrue(focused); opened.value = true }
        compose.runOnIdle { assertFalse("详情遮住输入栏后不能继续编辑", focused) }
        input.requestFocus()
        compose.runOnIdle { assertFalse(focused); opened.value = false }
        input.requestFocus()
        compose.runOnIdle { assertTrue(focused) }
    }
}
