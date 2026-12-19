package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.mobile.phone.CapabilityPolicy
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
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
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h800dp-160dpi")
class CapabilityAuthorizationModeCardTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "zh-rCN-w1000dp-h740dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowPaneInWideWindowUsesGroupedRowsAndKeepsSelectionWhenResized() {
        val group = BuiltInDeviceCapability.SCREEN
        val width = mutableStateOf(220.dp)
        val selected = mutableStateOf(CapabilityPolicy(mode = READ_ONLY))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(width.value)) {
                    CapabilityAuthorizationModeCard(group, selected.value, enabled = true) { selected.value = it }
                }
            }
        }
        val first = option(group, READ_ONLY).fetchSemanticsNode().touchBoundsInRoot
        val second = option(group, MANUAL).fetchSemanticsNode().touchBoundsInRoot
        assertEquals("窄面板中的单选项应按官方分组列表间隙排列", 2f, second.top - first.bottom, 0.5f)
        option(group, MANUAL).performClick().assertIsSelected()
        compose.runOnIdle { width.value = 480.dp }
        option(group, MANUAL).assertIsSelected()
        val wideTop = option(group, READ_ONLY).fetchSemanticsNode().boundsInRoot.top
        assertEquals(wideTop, option(group, MANUAL).fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "zh-rCN-w412dp-h800dp-160dpi")
    fun smsSelectionSpringsIntoPlaceWithoutShiftingOtherSettings() {
        val group = BuiltInDeviceCapability.SMS
        val policy = mutableStateOf(CapabilityPolicy(mode = READ_ONLY))
        compose.setContent {
            OpenAndroidIntelligenceTheme(dynamicColor = false) {
                Column(Modifier.width(352.dp)) {
                    CapabilityAuthorizationModeCard(group, policy.value, enabled = true) { policy.value = it }
                }
            }
        }
        val target = option(group, AUTOMATIC)
        fun width() = target.fetchSemanticsNode().boundsInRoot.width
        val initial = width()
        val top = description(group).fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = false
        target.performClick()
        val frames = List(18) {
            compose.mainClock.advanceTimeBy(16)
            width()
        }
        compose.mainClock.autoAdvance = true
        target.assertIsSelected()
        val settled = width()
        assertTrue("选中项应为图标让出空间 $initial → $frames → $settled", settled > initial)
        assertTrue("选中项须有展开中间帧", frames.any { it > initial && it < settled })
        assertTrue("选中项须有回弹 $frames → $settled", frames.max() > settled)
        assertEquals(top, description(group).fetchSemanticsNode().boundsInRoot.top, 0.5f)
    }

    @Test fun `屏幕分段胶囊直接可切换三种授权并同步说明`() = assertWritableModes(BuiltInDeviceCapability.SCREEN)

    @Test fun `短信分段胶囊直接可切换三种授权并同步说明`() = assertWritableModes(BuiltInDeviceCapability.SMS)

    @Test fun `通知静态展示只读模式与说明且无下拉交互`() = assertReadOnlyMode(BuiltInDeviceCapability.NOTIFICATION)

    @Test fun `通话静态展示只读模式与说明且无下拉交互`() = assertReadOnlyMode(BuiltInDeviceCapability.CALL)

    @Test fun `授权暂不可修改时分段按钮禁用且点击不改变策略`() {
        val group = BuiltInDeviceCapability.SCREEN
        val policy = render(group, editable = false)

        option(group, MANUAL).assertIsNotEnabled().performTouchInput { click() }

        assertEquals(READ_ONLY, policy.value.mode)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下三项模式标签完整可见并保留单选语义`() {
        val group = BuiltInDeviceCapability.SCREEN
        val policy = mutableStateOf(CapabilityPolicy(mode = MANUAL))
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                MaterialTheme {
                    Column(Modifier.width(288.dp)) {
                        CapabilityAuthorizationModeCard(group, policy.value, enabled = true, onPolicyChange = { policy.value = it })
                    }
                }
            }
        }
        val labels = listOf(
            READ_ONLY to copy(UiR.string.capability_mode_read_only),
            MANUAL to copy(UiR.string.capability_mode_manual),
            AUTOMATIC to copy(UiR.string.capability_mode_automatic),
        )
        labels.forEach { (mode, label) ->
            option(group, mode).assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            assertModeLabelComplete(label)
        }
        option(group, MANUAL).assertIsSelected()
        option(group, AUTOMATIC).performClick().assertIsSelected()
        assertEquals(AUTOMATIC, policy.value.mode)
    }

    private fun assertModeLabelComplete(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals("模式名称应完整可见: $label", label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse("模式名称不应纵向溢出: $label", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("模式名称不应省略: $label", layout.isLineEllipsized(line))
            assertTrue("模式名称不应越界: $label", layout.getLineRight(line) <= layout.size.width + 1f)
        }
    }

    private fun assertWritableModes(group: BuiltInDeviceCapability) {
        val policy = render(group, initial = CapabilityPolicy(enabled = false, mode = READ_ONLY))
        option(group, READ_ONLY).assertIsDisplayed().assertIsSelected()
        val readOnlyTop = option(group, READ_ONLY).fetchSemanticsNode().boundsInRoot.top
        val manualTop = option(group, MANUAL).fetchSemanticsNode().boundsInRoot.top
        val autoTop = option(group, AUTOMATIC).fetchSemanticsNode().boundsInRoot.top
        assertEquals("足够宽度下应保持单行分段布局", readOnlyTop, manualTop, 1f)
        assertEquals("足够宽度下应保持单行分段布局", readOnlyTop, autoTop, 1f)
        description(group).assertTextEquals(copy(UiR.string.capability_mode_read_only_desc))

        option(group, MANUAL).assertIsNotSelected().performClick().assertIsSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = MANUAL), policy.value)
        description(group).assertTextEquals(copy(UiR.string.capability_mode_manual_desc))

        option(group, AUTOMATIC).assertIsNotSelected().performClick().assertIsSelected()
        option(group, MANUAL).assertIsNotSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = AUTOMATIC), policy.value)
        description(group).assertTextEquals(copy(UiR.string.capability_mode_automatic_desc))
    }

    private fun assertReadOnlyMode(group: BuiltInDeviceCapability) {
        render(group)
        card(group).assertHasNoClickAction()
        option(group, READ_ONLY).assertIsDisplayed().assertTextEquals(copy(UiR.string.capability_mode_read_only))
        description(group).assertIsDisplayed().assertTextEquals(copy(UiR.string.capability_mode_read_only_desc))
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
                Column(Modifier.width(380.dp)) {
                    CapabilityAuthorizationModeCard(group, policy.value, editable) { policy.value = it }
                }
            }
        }
    }

    private fun card(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-card:${group.routeKey}")

    private fun description(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-desc:${group.routeKey}")

    private fun option(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode) =
        compose.onNodeWithTag("capability-mode:${group.routeKey}:${mode.name}")

    private fun copy(resource: Int) = ApplicationProvider.getApplicationContext<Application>().getString(resource)
}
