package com.openandroidintelligence.mobile.onboarding

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.mobile.onboarding.screens.WelcomeScreen
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.openandroidintelligence.mobile.onboarding.screens.PermissionsScreen
import androidx.compose.ui.test.onAllNodesWithText
import com.openandroidintelligence.mobile.onboarding.components.TerminalBlockView
import com.openandroidintelligence.mobile.onboarding.data.TerminalBlock
import com.openandroidintelligence.mobile.onboarding.screens.RemoteGuideScreen
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.mobile.onboarding.motion.RevealOrigin
import com.openandroidintelligence.mobile.onboarding.screens.RemoteConnectionChoiceScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h620dp-mdpi")
class OnboardingControlsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun choicesReadTheirOwnTextOnceAndRouteToSeparateActions() {
        val reveals = mutableListOf<RevealOrigin>()
        var guides = 0
        compose.setContent {
            MaterialTheme {
                RemoteConnectionChoiceScreen({ reveals += it }, { guides++ }, {})
            }
        }
        val login = compose.onNodeWithTag("onboarding-deploy-done").performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        login.performClick()
        assertTrue(reveals.single().size.width > 0)
        compose.onNodeWithTag("onboarding-deploy-pending").performScrollTo().performClick()
        assertEquals(1, guides)
        assertEquals(1, reveals.size)
    }

    @Test fun guideHasASelectableTabAndAnIndependentDoneAction() {
        val selected = mutableListOf<String>()
        var done = 0
        compose.setContent {
            MaterialTheme {
                RemoteGuideScreen("remote", { selected += it }, { done++ }, {})
            }
        }
        compose.onNodeWithTag("gateway-tab-remote").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .assert(hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)))
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        compose.onNodeWithTag("onboarding-guide-done").performClick()
        assertEquals(listOf("remote"), selected)
        assertEquals(1, done)
    }

    @Test fun terminalCopyWritesTheCompleteCommandAndAnnouncesCompletion() {
        val block = TerminalBlock("Terminal", "echo first\n echo second")
        val copied = mutableListOf<String>()
        compose.setContent {
            MaterialTheme { TerminalBlockView(block) { copied += it } }
        }
        compose.onNodeWithContentDescription("复制命令")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(listOf(block.command), copied)
        compose.onNodeWithContentDescription("已复制命令")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText(block.command)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
    }

    @Test fun stageHeaderReportsProgressAndProvidesOneBackAction() {
        var backs = 0
        compose.setContent {
            MaterialTheme { OnboardingStepHeader("REMOTE GUIDE", 4, 5, { backs++ }) }
        }
        compose.onNodeWithText("04/05").assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(4f, 1f..5f, 3),
            ),
        )
        compose.onNodeWithContentDescription("返回").performClick()
        assertEquals(1, backs)
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun largeFontKeepsBrandAndEndpointLabelsSeparate() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    WelcomeScreen(onStart = {})
                }
            }
        }
        val device = compose.onAllNodesWithText("DEVICE")[0].fetchSemanticsNode().boundsInRoot
        val gateway = compose.onNodeWithText("GATEWAY").fetchSemanticsNode().boundsInRoot
        val oa = compose.onNodeWithText("OA").fetchSemanticsNode().boundsInRoot
        val i = compose.onNodeWithText("I").fetchSemanticsNode().boundsInRoot
        assertFalse(device.overlaps(oa))
        assertFalse(gateway.overlaps(i))
        compose.onNodeWithTag("onboarding-welcome-start").assertHeightIsAtLeast(48.dp)
    }

    @Test fun repeatedActivationDuringRevealCompletesOnlyOnce() {
        var completions = 0
        compose.setContent {
            val context = LocalContext.current
            val preferences = androidx.compose.runtime.remember { AppearancePreferences(context) }
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false, durationScale = 0f)) {
                MaterialTheme {
                    OnboardingFlow(
                        state = OnboardingState(stage = OnboardingStage.DEPLOYMENT),
                        appearanceSettings = preferences.settings.value,
                        appearancePreferences = preferences,
                        onStageChange = {},
                        onGatewaySelected = {},
                        onFinished = { completions++ },
                        onExit = {},
                    )
                }
            }
        }
        compose.mainClock.autoAdvance = false
        val login = compose.onNodeWithTag("onboarding-deploy-done")
        login.performClick()
        login.performClick()
        compose.mainClock.advanceTimeBy(240)
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals(1, completions) }
    }

    @Test fun permissionCardDoesNotRepeatStatusAndOnlyRequestsOnUserAction() {
        val entries = buildVisiblePermissions(emptySet()).filter { it.id == "screen_capture" }
        val settings = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                PermissionsScreen(
                    entries = entries,
                    statuses = mapOf("screen_capture" to PermissionStatus.DENIED),
                    onRequestPermission = { error("特殊权限必须跳转系统设置") },
                    onOpenSystemSettings = { settings += it },
                    onNext = {},
                    onSkipOptional = {},
                    onBack = {},
                )
            }
        }
        val card = compose.onNodeWithTag("permission-card-screen_capture")
        card.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        assertTrue(settings.isEmpty())
        val action = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onNode(action and hasAnyAncestor(androidx.compose.ui.test.hasTestTag("permission-card-screen_capture")))
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(listOf("screen_capture"), settings)
    }
}
