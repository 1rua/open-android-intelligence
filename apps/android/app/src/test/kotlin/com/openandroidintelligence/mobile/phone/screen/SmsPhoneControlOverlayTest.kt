package com.openandroidintelligence.screen

import com.openandroidintelligence.ui.resources.R

import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.gateway.schema.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SmsPhoneControlOverlayTest {
    @Before fun prepare() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restore() { Dispatchers.resetMain() }

    @Test fun `缺少已绑定订阅号时不挂载确认窗口`() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java))
        PhoneControlOverlay(service, manager).use { overlay ->
            val parameters = Json.canonical(Json.of(mapOf("controllerId" to "workstation-07", "subscriptionId" to 7, "recipient" to "+15550000777", "text" to "Test")))
            val failure = runCatching { overlay.confirm("sms-no-bound-id", "sms.send", parameters) }
                .exceptionOrNull() as? ControlRequestException
            assertEquals("LOCAL_CONFIRMATION_PARAMETERS_UNAVAILABLE", failure?.code)
            assertEquals(0, manager.addCount)
        }
    }

    @Test fun 缺少已认证的电脑标识时不能显示短信批准按钮() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java))
        PhoneControlOverlay(service, manager).use { overlay ->
            val args = Json.canonical(Json.of(mapOf("boundSubscriptionId" to 7, "recipient" to "5550100", "text" to "Test")))
            val result = runCatching { overlay.confirm("sms-missing-caller", "sms.send", args) }
            assertEquals("LOCAL_CONFIRMATION_PARAMETERS_UNAVAILABLE", (result.exceptionOrNull() as ControlRequestException).code)
            assertEquals(0, manager.addCount)
        }
    }

    @Test fun 手动确认展示可信电脑与目标且不泄露文本正文() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java), attach = true)
        val command = com.openandroidintelligence.control.ScreenAction.SetText("w8:0.2", "private-input")
        val target = com.openandroidintelligence.mobile.phone.screenConfirmation(service, "desktop-1", "org.example.app", command)
        PhoneControlOverlay(service, manager).use { overlay ->
            val pending = async { overlay.confirm("input-local-owner", "ui.input_text", target) }
            runCurrent()
            val confirmation = manager.registered.single() as LinearLayout
            val details = (confirmation.getChildAt(1) as ScrollView).getChildAt(0) as TextView
            assertTrue(details.text.contains("desktop-1"))
            assertTrue(details.text.contains("org.example.app"))
            assertTrue(details.text.contains("w8:0.2"))
            assertFalse(details.text.contains(command.text))
            pending.cancel()
            runCurrent()
            assertTrue(manager.registered.isEmpty())
        }
    }

    @Test fun 仅坐标长按确认展示实际手势时长() {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        fun confirm(action: com.openandroidintelligence.control.ScreenAction) =
            com.openandroidintelligence.mobile.phone.screenConfirmation(service, "desktop-1", "org.example.app", action)
        val node = confirm(com.openandroidintelligence.control.ScreenAction.LongPress("w8:0.2"))
        assertTrue(node.contains("长按控件 w8:0.2"))
        assertFalse(node.contains("毫秒"))
        val point = confirm(com.openandroidintelligence.control.ScreenAction.LongPress(x = 32, y = 56, durationMs = 920))
        assertTrue(point.contains("长按坐标 (32, 56)，持续 920 毫秒"))
    }

    @Test fun smsConfirmationShowsBoundSubscriptionAndScrollableBodyInSecureNonFocusableWindow() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java), attach = true)
        val overlay = PhoneControlOverlay(service, manager)
        try {
            // 使用多行长正文验证末尾可读。
            val body = "仅本机显示的短信\n".repeat(42) + "短信末尾"
            val parameters = Json.canonical(Json.of(mapOf("controllerId" to "workstation-07", "boundSubscriptionId" to 7, "recipient" to "+15550000777", "text" to body)))
            val waiting = async { overlay.confirm("sms-local-owner", "sms.send", parameters) }
            runCurrent()
            val confirmation = manager.registered.single() as LinearLayout
            manager.layout(300)
            val before = requireNotNull(overlay.captureProtection())
            assertTrue(before.ready)
            assertScrollableSmsCopy(confirmation, body)
            assertNotNull(overlay.protectedBounds)
            val params = secureParams(confirmation)
            val allow = confirmation.getChildAt(2) as Button
            val deny = confirmation.getChildAt(3) as Button
            val stop = confirmation.getChildAt(4) as Button
            allow.performClick(); runCurrent(); assertFalse(waiting.isCompleted)
            allow.layout(0, 0, 300, 100)
            dispatchTouch(allow, MotionEvent.ACTION_DOWN)
            allow.performClick(); runCurrent(); assertFalse(waiting.isCompleted)
            dispatchTouch(allow, MotionEvent.ACTION_UP)
            allow.performClick()
            runCurrent()
            assertTrue(waiting.await())
            val executing = manager.registered.single() as LinearLayout
            assertSame(confirmation, executing)
            assertSame(params, executing.layoutParams)
            assertEquals(1, manager.addCount)
            assertEquals(0, manager.removeCount)
            assertEquals(service.getString(R.string.remote_phone_executing), (executing.getChildAt(0) as TextView).text)
            assertEquals(2, executing.childCount)
            assertSame(stop, executing.getChildAt(1))
            assertFalse(allow.isEnabled)
            assertFalse(deny.isEnabled)
            assertEquals(ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE), overlay.protectedBounds)
            assertFalse(requireNotNull(overlay.captureProtection()).ready)
            manager.layout(120)
            val after = requireNotNull(overlay.captureProtection())
            assertTrue(after.ready)
            assertTrue(after.generation > before.generation)
            assertEquals(before.maskedRegions, after.maskedRegions)
            overlay.finish("sms-local-owner"); runCurrent()
            assertNull(overlay.protectedBounds)
            assertEquals(1, manager.removeCount)
        } finally { overlay.close() }
    }

    private fun secureParams(confirmation: LinearLayout) = (confirmation.layoutParams as WindowManager.LayoutParams).also {
        assertTrue(it.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertTrue(it.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
    }

    private fun assertScrollableSmsCopy(confirmation: LinearLayout, body: String) {
        val scroll = confirmation.getChildAt(1) as ScrollView
        val content = scroll.getChildAt(0) as TextView
        val expected = confirmation.context.getString(R.string.remote_phone_sms_confirmation, "+15550000777", 7, body)
        assertEquals(confirmation.context.getString(R.string.phone_confirmation_source, "workstation-07", expected), content.text.toString())
        assertTrue(content.text.endsWith(body))
        assertTrue(scroll.canScrollVertically(1))
        scroll.scrollTo(0, content.height)
        assertTrue(scroll.scrollY > 0)
        assertFalse(scroll.canScrollVertically(1))
    }
}
