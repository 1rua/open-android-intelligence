package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CapabilityAuthorizationModeCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `屏幕展开后可切换三种授权`() = assertWritableModes(BuiltInDeviceCapability.SCREEN)

    @Test fun `短信展开后可切换三种授权`() = assertWritableModes(BuiltInDeviceCapability.SMS)

    @Test fun `通知展开仅显示只读`() = assertReadOnlyMode(BuiltInDeviceCapability.NOTIFICATION)

    @Test fun `通话展开仅显示只读`() = assertReadOnlyMode(BuiltInDeviceCapability.CALL)

    @Test fun `授权暂不可修改时可展开查看但点选不改变策略`() {
        val group = BuiltInDeviceCapability.SCREEN
        val policy = render(group, editable = false)

        trigger(group).performClick()
        option(group, MANUAL).assertIsNotEnabled().performTouchInput { click() }

        assertEquals(READ_ONLY, policy.value.mode)
    }

    @Test fun `边缘可点击且展开菜单与触发行左右对齐`() {
        val group = BuiltInDeviceCapability.SCREEN
        render(group)
        val trigger = trigger(group)
        val collapsedBounds = trigger.bounds()
        val collapsedNextTop = nextTop()
        menu(group).assertDoesNotExist()
        compose.mainClock.autoAdvance = false

        trigger.performTouchInput { click(Offset(left + 2.dp.toPx(), center.y)) }
        compose.mainClock.advanceTimeBy(96)
        val expandingNextTop = nextTop()
        assertSameHorizontalEdges(collapsedBounds, trigger.bounds())
        compose.mainClock.advanceTimeBy(1_000)
        val expandedNextTop = nextTop()

        assertTrue(expandingNextTop > collapsedNextTop && expandingNextTop < expandedNextTop)
        assertSameHorizontalEdges(collapsedBounds, trigger.bounds())
        assertSameHorizontalEdges(collapsedBounds, menu(group).bounds())

        trigger.performTouchInput { click(Offset(right - 2.dp.toPx(), center.y)) }
        compose.mainClock.advanceTimeBy(96)
        val collapsingNextTop = nextTop()
        assertTrue(collapsingNextTop < expandedNextTop && collapsingNextTop > collapsedNextTop)
        compose.mainClock.advanceTimeBy(1_000)

        menu(group).assertDoesNotExist()
        assertEquals(collapsedNextTop, nextTop(), 0.5f)
        assertSameHorizontalEdges(collapsedBounds, trigger.bounds())
    }

    private fun assertWritableModes(group: BuiltInDeviceCapability) {
        val policy = render(group, initial = CapabilityPolicy(enabled = false, mode = READ_ONLY))
        trigger(group).assertTextEquals(copy(UiR.string.capability_mode_read_only))
        option(group, READ_ONLY).assertDoesNotExist()

        trigger(group).performClick()
        option(group, READ_ONLY).assertIsSelected()
        option(group, MANUAL).assertIsNotSelected().assertTextEquals(
            copy(UiR.string.capability_mode_manual), copy(UiR.string.capability_mode_manual_desc),
        ).performClick().assertIsSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = MANUAL), policy.value)
        trigger(group).assertTextEquals(copy(UiR.string.capability_mode_manual))

        option(group, AUTOMATIC).assertIsNotSelected().performClick().assertIsSelected()
        option(group, MANUAL).assertIsNotSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = AUTOMATIC), policy.value)
        trigger(group).assertTextEquals(copy(UiR.string.capability_mode_automatic))
    }

    private fun assertReadOnlyMode(group: BuiltInDeviceCapability) {
        render(group)
        trigger(group).performClick()
        option(group, READ_ONLY).assertIsDisplayed().assertIsSelected().assertTextEquals(
            copy(UiR.string.capability_mode_read_only), copy(UiR.string.capability_mode_read_only_desc),
        )
        option(group, MANUAL).assertDoesNotExist()
        option(group, AUTOMATIC).assertDoesNotExist()
    }

    private fun render(
        group: BuiltInDeviceCapability,
        editable: Boolean = true,
        initial: CapabilityPolicy = CapabilityPolicy(mode = READ_ONLY),
    ) = mutableStateOf(initial).also { policy ->
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(280.dp)) {
                    CapabilityAuthorizationModeCard(group, policy.value, editable) { policy.value = it }
                    Spacer(Modifier.fillMaxWidth().height(10.dp).testTag("following-row"))
                }
            }
        }
    }

    private fun trigger(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-card:${group.routeKey}")

    private fun menu(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-options:${group.routeKey}")

    private fun option(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode) =
        compose.onNodeWithTag("capability-mode:${group.routeKey}:${mode.name}")

    private fun nextTop() = compose.onNodeWithTag("following-row").bounds().top

    private fun SemanticsNodeInteraction.bounds() = fetchSemanticsNode().boundsInRoot

    private fun assertSameHorizontalEdges(expected: Rect, actual: Rect) {
        assertEquals(expected.left, actual.left, 0.5f)
        assertEquals(expected.right, actual.right, 0.5f)
    }

    private fun copy(resource: Int) = ApplicationProvider.getApplicationContext<Application>().getString(resource)
}
