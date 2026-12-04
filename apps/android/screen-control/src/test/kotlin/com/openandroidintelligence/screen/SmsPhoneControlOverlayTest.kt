package com.openandroidintelligence.screen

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
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SmsPhoneControlOverlayTest {
    @Before fun prepare() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restore() { Dispatchers.resetMain() }

    @Test fun `缺少已绑定订阅号时不挂载确认窗口`() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java))
        PhoneControlOverlay(service, manager).use { overlay ->
            val parameters = Json.canonical(Json.of(mapOf("subscriptionId" to 7, "recipient" to "+15550000777", "text" to "Test")))
            val failure = runCatching { overlay.confirm("sms-no-bound-id", "org.openandroidintelligence.sms.send", parameters) }
                .exceptionOrNull() as? ControlRequestException
            assertEquals("LOCAL_CONFIRMATION_PARAMETERS_UNAVAILABLE", failure?.code)
            assertEquals(0, manager.addCount)
        }
    }

    @Test fun smsConfirmationShowsBoundSubscriptionAndScrollableBodyInSecureNonFocusableWindow() = runTest {
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java), attach = true)
        val overlay = PhoneControlOverlay(service, manager)
        try {
            // 使用多行长正文验证末尾可读。
            val body = "仅本机显示的短信\n".repeat(42) + "短信末尾"
            val parameters = Json.canonical(Json.of(mapOf("boundSubscriptionId" to 7, "recipient" to "+15550000777", "text" to body)))
            val waiting = async { overlay.confirm("sms-local-owner", "org.openandroidintelligence.sms.send", parameters) }
            runCurrent()
            val confirmation = manager.registered.single() as LinearLayout
            manager.layout(300)
            val before = requireNotNull(overlay.captureProtection())
            assertTrue(before.ready)
            assertScrollableSmsCopy(confirmation, body)
            assertNotNull(overlay.protectedBounds)
            val params = confirmation.layoutParams as android.view.WindowManager.LayoutParams
            assertTrue(params.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(params.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            val allow = confirmation.getChildAt(2) as Button
            val deny = confirmation.getChildAt(3) as Button
            val stop = confirmation.getChildAt(4) as Button
            allow.performClick(); runCurrent(); assertFalse(waiting.isCompleted)
            allow.layout(0, 0, 300, 100)
            dispatchTouch(allow, MotionEvent.ACTION_DOWN)
            // 在这次模拟触摸与窗口下一次遍历之间核对保护范围。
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

    private fun assertScrollableSmsCopy(confirmation: LinearLayout, body: String) {
        val scroll = confirmation.getChildAt(1) as ScrollView
        val content = scroll.getChildAt(0) as TextView
        val expected = confirmation.context.getString(R.string.remote_phone_sms_confirmation, "+15550000777", 7, body)
        assertEquals(expected, content.text.toString())
        assertTrue(content.text.endsWith(body))
        assertTrue(scroll.canScrollVertically(1))
        scroll.scrollTo(0, content.height)
        assertTrue(scroll.scrollY > 0)
        assertFalse(scroll.canScrollVertically(1))
    }
}
