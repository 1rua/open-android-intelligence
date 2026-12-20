package com.openandroidintelligence.mobile.onboarding

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import com.openandroidintelligence.mobile.onboarding.components.OnboardingStepHeader
import com.openandroidintelligence.mobile.onboarding.screens.WelcomeScreen
import com.openandroidintelligence.mobile.onboarding.screens.AppearanceSetupScreen
import com.openandroidintelligence.mobile.AppearanceSettings
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.openandroidintelligence.mobile.onboarding.screens.PermissionsScreen
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.ui.resources.R as UiR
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
        compose.onNodeWithText("连接 DSH Remote").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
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

    @Test fun appearanceSetupKeepsOneHeadingAndAReachableContinueAction() {
        var advances = 0
        compose.setContent {
            MaterialTheme {
                AppearanceSetupScreen(AppearanceSettings(), {}, {}, {}, { advances++ }, {})
            }
        }
        compose.onNodeWithText("外观选项").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithTag("onboarding-appearance-next").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, advances) }
    }

    @Test fun guideHasASelectableTabAndAnIndependentDoneAction() {
        val selected = mutableListOf<String>()
        var done = 0
        compose.setContent {
            MaterialTheme {
                RemoteGuideScreen("remote", { selected += it }, { done++ }, {})
            }
        }
        compose.onNodeWithText("连接指引").assertIsDisplayed()
        compose.onNodeWithText("DSH Remote").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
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
    @Test fun largeFontKeepsTheIntroductionAndStartActionDistinct() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var starts = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                    WelcomeScreen(onStart = { starts++ })
                }
            }
        }
        compose.onNodeWithText(context.getString(UiR.string.common_app_name)).assertDoesNotExist()
        compose.onNodeWithText("Keystore", substring = true).assertDoesNotExist()
        val title = compose.onNodeWithText(context.getString(UiR.string.conn_onboarding_welcome_hero_title))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val start = compose.onNodeWithTag("onboarding-welcome-start").assertHeightIsAtLeast(48.dp)
        title.performScrollTo().assertIsDisplayed()
        assertFalse(title.fetchSemanticsNode().boundsInRoot.overlaps(start.fetchSemanticsNode().boundsInRoot))
        compose.onNodeWithText(context.getString(UiR.string.conn_onboarding_welcome_pill_permissions))
            .performScrollTo().assertIsDisplayed()
        start.assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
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
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithText("Open Android Intelligence").assertDoesNotExist()
        compose.mainClock.advanceTimeBy(176)
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals(1, completions) }
    }

    @Test fun permissionOverviewLetsPeopleSkipWithoutRequestingAccess() {
        val requests = mutableListOf<String>()
        var skipped = false
        compose.setContent {
            MaterialTheme {
                PermissionsScreen(
                    entries = buildVisiblePermissions(setOf("sms.send")),
                    statuses = mapOf("camera" to PermissionStatus.DENIED, "sms-send" to PermissionStatus.BLOCKED),
                    onRequestPermission = { requests += it },
                    onOpenSystemSettings = { requests += "settings-$it" },
                    onNext = { error("未点击下一步") }, onSkipOptional = { skipped = true }, onBack = {},
                )
            }
        }
        compose.onNodeWithText("选择要开启的功能")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertIsDisplayed()
        compose.onNodeWithText("必需").assertDoesNotExist()
        assertTrue(requests.isEmpty())
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val sms = if (BuildConfig.ALLOW_PHONE_CONTROL) listOf("sms-send", "sms-subscription") else emptyList()
        for (id in listOf("camera") + sms) {
            val card = androidx.compose.ui.test.hasTestTag("permission-card-$id")
            compose.onNode(button and hasAnyAncestor(card)).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        }
        compose.onNodeWithTag("onboarding-permissions-skip").assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle {
            assertTrue(skipped)
            val expected = if (BuildConfig.ALLOW_PHONE_CONTROL) listOf("camera", "settings-sms-send", "sms-subscription")
                else listOf("camera")
            assertEquals(expected, requests)
        }
    }

    @Test
    @Config(sdk = [36])
    fun android16OffersSystemControlsForLiveTaskStatus() {
        compose.setContent {
            MaterialTheme {
                PermissionsScreen(
                    entries = buildVisiblePermissions(emptySet()).filter { it.id == "notifications" },
                    statuses = mapOf("notifications" to PermissionStatus.GRANTED),
                    onRequestPermission = { error("系统入口不得申请其他权限") },
                    onOpenSystemSettings = { error("实时任务状态应进入系统专用页面") },
                    onNext = {}, onSkipOptional = {}, onBack = {},
                )
            }
        }
        compose.onNodeWithText("实时任务状态").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = org.robolectric.Shadows.shadowOf(context).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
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
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            card.assertDoesNotExist()
            assertTrue(settings.isEmpty())
            return
        }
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
