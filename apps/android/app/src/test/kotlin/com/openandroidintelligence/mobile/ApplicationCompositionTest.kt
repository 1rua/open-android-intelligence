package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.theme.ThemePalette
import com.openandroidintelligence.kernel.DeveloperTrustMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowWebView

/**
 * 组合根装配事实（条目 2-5 / 2-12）：
 * - 信任模式开关必须接了真实的持久化后端（开启后能读回 SharedPreferences）；
 * - 渠道策略从 BuildConfig 进入设置环境，插件运行时装配事实如实为 false。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class ApplicationCompositionTest {

    private val app: OpenAndroidIntelligenceApplication
        get() = ApplicationProvider.getApplicationContext()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun nativeOverlayReflectsTheSavedPaletteNightModeAndMotionPreference() {
        val preferences = app.appearancePreferences
        val initial = preferences.settings.value
        try {
            preferences.selectPalette(ThemePalette.VIOLET)
            preferences.setTheme(ThemePreference.DARK)
            preferences.setReduceMotion(true)
            val colors = app.phoneControlOverlayColors(context)
            val expected = ThemePalette.VIOLET.darkScheme()
            assertEquals(expected.primary.toArgb(), colors.primary)
            assertEquals(expected.error.toArgb(), colors.error)
            assertEquals(expected.onError.toArgb(), colors.onError)
            assertTrue(app.prefersReducedOverlayMotion())
            preferences.setReduceMotion(false)
            assertEquals(false, app.prefersReducedOverlayMotion())
        } finally {
            preferences.applySettings(initial)
        }
    }

    @Test
    fun enablingTrustModePersistsItThroughTheWiredBackend() {
        assertTrue(
            app.trustMode.enable(DeveloperTrustMode.Acknowledgement(DeveloperTrustMode.Acknowledgement.REQUIRED_TEXT)),
        )
        val preferences = context.getSharedPreferences("open_android_intelligence_platform", Context.MODE_PRIVATE)
        assertTrue("组合根必须装配了持久化后端，否则开启动作不会落盘", preferences.contains("developer_trust_mode_enabled"))
        assertEquals(true, preferences.getBoolean("developer_trust_mode_enabled", false))
    }

    @Test
    fun theChannelPolicyAndRuntimeWiringFactsFlowIntoTheSettingsEnvironment() {
        val environment = app.platformSettingsEnvironment()

        assertEquals(BuildConfig.ALLOW_RUNTIME_PLUGINS, environment.allowRuntimePlugins)
        assertEquals(BuildConfig.ALLOW_DEVELOPER_TRUST_MODE, environment.allowDeveloperTrustMode)
        // Full 装配真实运行时；Play 保持分发策略禁止动态插件。
        assertEquals(BuildConfig.ALLOW_RUNTIME_PLUGINS, app.pluginRuntimesWired)
        assertEquals(app.pluginRuntimesWired, environment.pluginRuntimesWired)
    }

    @Test
    @Config(sdk = [31, 34], application = Application::class, shadows = [WebViewSuffixShadow::class])
    fun assistantProcessesUseDistinctWebViewDirectoriesDuringApplicationAttach() {
        val base = context
        val session = "${base.packageName}:assistant_session"
        val keeper = "${base.packageName}:assistant_keeper"
        try {
            attachInProcess(base, base.packageName)
            assertEquals(emptyList<String>(), WebViewSuffixShadow.suffixes)
            attachInProcess(base, session)
            attachInProcess(base, keeper)
            assertEquals(listOf(session, keeper), WebViewSuffixShadow.suffixes)
        } finally {
            ShadowApplication.setProcessName(base.packageName)
            WebViewSuffixShadow.suffixes.clear()
        }
    }

    private fun attachInProcess(base: Context, processName: String) {
        ShadowApplication.setProcessName(processName)
        val application = OpenAndroidIntelligenceApplication()
        shadowOf(application).callAttach(base)
        assertSame(base, application.baseContext)
    }
}

// 仅替换平台边界，记录生产启动入口实际设置的目录后缀。
@Implements(WebView::class)
class WebViewSuffixShadow : ShadowWebView() {
    companion object {
        val suffixes = mutableListOf<String>()

        @Implementation(minSdk = 28)
        @JvmStatic
        fun setDataDirectorySuffix(suffix: String) {
            suffixes.add(suffix)
        }
    }
}
