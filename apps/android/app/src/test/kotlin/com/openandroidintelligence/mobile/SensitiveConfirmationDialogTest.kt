package com.openandroidintelligence.mobile

import android.app.Application
import android.app.Dialog
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.gateway.remote.auth.RemotePairingSession
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityProviderSelector
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryAuditSink
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantBinding
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.mobile.screen.ScreenControlConfirmationDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** 在平台弹窗外真实派发触摸，区分误触、系统返回和显式决策。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "zh-rCN-w411dp-h900dp-mdpi")
class SensitiveConfirmationDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun screenControlScrimNeverDecidesForTheUser() {
        var denials = 0
        compose.setContent {
            MaterialTheme {
                ScreenControlConfirmationDialog(
                    "sample", "plugin", "org.openandroidintelligence.sms.query@1.0.0", "{}", "测试 Agent",
                    "核对测试请求", "query", System.currentTimeMillis() + 60_000,
                    onApprove = { error("误触不能授权") }, onDeny = { denials++ },
                )
            }
        }
        val deny = compose.onNodeWithTag("screen-confirmation-deny").assertIsDisplayed()
        tapOutside()
        compose.runOnIdle { assertEquals("点击遮罩不能拒绝授权请求", 0, denials) }
        backFromDialog()
        compose.runOnIdle { assertEquals(1, denials) }
        deny.performClick()
        compose.runOnIdle { assertEquals(2, denials) }
    }

    @Test fun trustModeNeedsExplicitConfirmation() {
        verifySecuritySetting("开发者信任模式", "开启开发者信任模式？", "我已知晓并开启") { it.trustMode.isEnabled() }
    }

    @Test fun emergencyStopNeedsExplicitConfirmation() {
        verifySecuritySetting("紧急停止所有插件", "紧急停止所有插件？", "确认停止") { it.kernel.isEmergencyStopped() }
    }

    private fun verifySecuritySetting(
        label: String,
        title: String,
        confirm: String,
        changed: (PlatformSettingsEnvironment) -> Boolean,
    ) {
        val settings = environment()
        compose.setContent {
            MaterialTheme { SettingsScreen(settings, onBack = { error("取消不得退出设置") }) }
        }
        compose.onNodeWithText("安全与隐私").performScrollTo().performClick()
        val item = compose.onNodeWithText(label)
        val prompt = compose.onNodeWithText(title)
        item.performScrollTo().performClick()
        prompt.assertIsDisplayed()
        tapOutside()
        prompt.assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        prompt.assertDoesNotExist()
        item.performScrollTo().performClick()
        prompt.assertIsDisplayed()
        backFromDialog()
        prompt.assertDoesNotExist()
        compose.runOnIdle { assertEquals(false, changed(settings)) }
        item.performScrollTo().performClick()
        compose.onNodeWithText(confirm).performClick()
        prompt.assertDoesNotExist()
        compose.runOnIdle { assertEquals(true, changed(settings)) }
    }

    @Test fun originConfirmationIgnoresOutsideTaps() {
        verifyPairingConfirmation(RemoteLoginEntryState(pairingState = "origin"), "确认官方服务")
    }

    @Test fun hostConfirmationIgnoresOutsideTaps() {
        verifyPairingConfirmation(RemoteLoginEntryState(pairingState = "confirm", session = session()), "确认电脑并配对")
    }

    private fun verifyPairingConfirmation(state: RemoteLoginEntryState, button: String) {
        val callbacks = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                RemotePairingAlertDialog(
                    state, { callbacks += "取消" }, { callbacks += "origin" }, { callbacks += "confirm" },
                    onRetry = { error("不应进入恢复配对流程") },
                )
            }
        }
        val confirm = compose.onNodeWithText(button).assertIsDisplayed()
        assertSecure()
        tapOutside()
        compose.runOnIdle { assertEquals(emptyList<String>(), callbacks) }
        backFromDialog()
        compose.onNodeWithText("取消").performClick()
        confirm.performClick()
        compose.runOnIdle { assertEquals(listOf("取消", "取消", state.pairingState), callbacks) }
    }

    @Test fun browserWaitVerificationAndRecoveryKeepTheirExistingOutsideCancellation() {
        val session = session()
        var state by mutableStateOf(RemoteLoginEntryState(awaitingBrowser = true, busy = true))
        val cancelled = mutableListOf<RemoteLoginEntryState>()
        compose.setContent {
            MaterialTheme {
                RemotePairingAlertDialog(
                    state, { cancelled += state }, { error("不能确认来源") }, { error("不能确认主机") },
                    onRetry = { error("遮罩不能恢复配对") },
                )
            }
        }
        val steps = listOf(
            state,
            RemoteLoginEntryState(session = session, pairingState = "claimed", verificationCode = "12345678"),
            RemoteLoginEntryState(session = session, pairingState = "recovering", errorCode = "FAILED"),
        )
        for (step in steps) {
            compose.runOnIdle { state = step }
            assertSecure()
            tapOutside()
        }
        compose.runOnIdle { assertEquals(steps, cancelled) }
    }

    private fun assertSecure() = compose.runOnIdle {
        val flags = checkNotNull(dialog().window).attributes.flags
        assertEquals(FLAG_SECURE, flags and FLAG_SECURE)
    }

    /** 构造仅在测试进程中展示的配对会话，无外部网络和持久化。 */
    private fun session(): RemotePairingSession {
        fun sample(seed: Int) = RemoteBase64Url.encode(ByteArray(32) { (it + seed).toByte() })
        val host = mapOf("deviceId" to "host", "name" to "测试电脑", "role" to "host", "identityKey" to sample(1))
        val fields = mapOf(
            "v" to 1, "sessionId" to "019a0000-0000-7000-8000-000000000001", "host" to host,
            "expiresAt" to System.currentTimeMillis() + 180_000,
            "serverPublicKey" to sample(2), "scanSecret" to sample(3),
        )
        return RemotePairingSession(Json.of(fields) as JsonValue.JObject)
    }

    private fun dialog(): Dialog = checkNotNull(ShadowDialog.getLatestDialog()).also { check(it.isShowing) }

    private fun tapOutside() = compose.runOnIdle {
        val window = dialog()
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val touch = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, -32f, -32f, 0)
            try {
                window.dispatchTouchEvent(touch)
            } finally {
                touch.recycle()
            }
        }
    }

    private fun backFromDialog() = compose.runOnIdle {
        (dialog() as OnBackPressedDispatcherOwner).onBackPressedDispatcher.onBackPressed()
    }

    private fun environment(): PlatformSettingsEnvironment {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val trust = DeveloperTrustMode()
        val sink = InMemoryAuditSink()
        val audit = AndroidAuditStore(sink)
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        grants.bind(PairingGrantBinding("https://core.example", "test-account", "test-install"))
        val kernel = PluginKernel(
            HostEnvelope(emptySet()), PhoneLimits(emptySet()), emptyMap(), audit, trust,
            NativePluginLoader(trust), CapabilityProviderSelector(emptyMap()), { id -> grants.currentKernelGrant(id) },
        )
        return PlatformSettingsEnvironment(trust, audit, sink, true, kernel, grants, AppearancePreferences(context))
    }
}
