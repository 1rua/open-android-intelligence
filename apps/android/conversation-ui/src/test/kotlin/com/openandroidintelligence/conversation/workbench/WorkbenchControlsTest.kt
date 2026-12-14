package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.StreamHealth
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
                    "主题", "服务", StreamHealth.LIVE, null, false, true, busy.value,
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
}
