package com.openandroidintelligence.mobile.phone.standby

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.nativeTestSettings
import com.openandroidintelligence.mobile.onboarding.OnboardingFlow
import com.openandroidintelligence.mobile.onboarding.OnboardingStage
import com.openandroidintelligence.mobile.onboarding.OnboardingState
import com.openandroidintelligence.mobile.settings.capabilities.DeviceCapabilitiesScreen
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneBackgroundAccessTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val attempts = mutableListOf<Intent>()
    private val activity get() = compose.activity
    private val card = "permission-card-background_run"

    @Test fun 引导授权只在主动点击时打开系统请求且能感知手动撤销() {
        show(onboarding = true)
        verifyCard()
    }

    @Test fun 设备能力设置提供相同授权入口且不依赖登录() {
        show(onboarding = false)
        verifyCard()
    }

    @Test fun 直接请求被拒且电池列表缺失时回退到本应用详情() {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return
        show(onboarding = false, rejectCount = 2)
        click(UiR.string.perm_action_enable)
        assertEquals(listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS), attempts.map { it.action })
        assertEquals("package:${activity.packageName}", attempts.last().dataString)
    }

    @Test fun 缺少所有设置入口时显示手动设置提示且不改变状态() {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return
        show(onboarding = true, rejectCount = 3)
        click(UiR.string.perm_action_enable)
        assertEquals(activity.getString(UiR.string.phone_background_unavailable), ShadowToast.getTextOfLatestToast())
        status(UiR.string.perm_status_not_granted)
    }

    private fun verifyCard() {
        assertTrue(attempts.isEmpty())
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            compose.onNodeWithTag(card).assertDoesNotExist()
            return
        }
        status(UiR.string.phone_background_title)
        status(UiR.string.perm_status_not_granted)
        click(UiR.string.perm_action_enable)
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, attempts.single().action)
        assertEquals("package:${activity.packageName}", attempts.single().dataString)
        returnFromSettings(true)
        status(UiR.string.perm_status_granted)
        click(UiR.string.perm_action_settings)
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, attempts.last().action)
        assertNull(attempts.last().data)
        returnFromSettings(false)
        status(UiR.string.perm_status_not_granted)
        assertEquals(2, attempts.size)
    }

    private fun returnFromSettings(allowed: Boolean) {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(activity.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(activity.packageName, allowed)
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun status(text: Int) {
        compose.onNode(hasText(activity.getString(text)) and hasAnyAncestor(hasTestTag(card)),
            useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    private fun click(text: Int) {
        compose.onNode(hasClickAction() and hasAnyDescendant(hasText(activity.getString(text))) and
            hasAnyAncestor(hasTestTag(card)), useUnmergedTree = true).performScrollTo().performClick()
    }

    private fun show(onboarding: Boolean, rejectCount: Int = 0) {
        val wrapper = object : ContextWrapper(activity) {
            override fun startActivity(intent: Intent) {
                attempts += intent
                if (attempts.size <= rejectCount) {
                    if (attempts.size == 1) throw SecurityException()
                    throw ActivityNotFoundException()
                }
            }
        }
        val settings = nativeTestSettings()
        val preferences = AppearancePreferences(activity)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides wrapper) {
                MaterialTheme {
                    if (onboarding) {
                        OnboardingFlow(
                            state = OnboardingState(stage = OnboardingStage.PERMISSIONS),
                            appearanceSettings = AppearanceSettings(), appearancePreferences = preferences,
                            onStageChange = {}, onGatewaySelected = {}, onFinished = {}, onExit = {},
                        )
                    } else {
                        DeviceCapabilitiesScreen(settings, SettingsPresentation.SCREEN, {}, {})
                    }
                }
            }
        }
    }
}
