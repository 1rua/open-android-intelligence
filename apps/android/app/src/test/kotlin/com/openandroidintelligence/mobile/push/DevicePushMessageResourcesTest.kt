package com.openandroidintelligence.mobile.push

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.mobile.loadPushMessageTemplates
import java.util.TimeZone
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DevicePushMessageResourcesTest {
    private val endpoint = testPushEndpoint("desktop")
    private val clock = TestPushClock()

    @Config(qualifiers = "zh-rCN")
    @Test fun 中文环境下通知和短信均按约定格式投递原文() = assertDeliveredMessages()

    @Config(qualifiers = "en-rUS")
    @Test fun 切换英文后通知和短信仍按中文格式投递原文() = assertDeliveredMessages()

    private fun assertDeliveredMessages() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = TestPushSession(endpoint.remoteTarget)
        val transport = RemotePushTransport(
            loadPushMessageTemplates(context),
            withSession = { _, send -> send(session) },
            identityCurrent = { it == session.target },
        )
        val local = captureMessages()
        assertEquals(3, local.deliver(transport).delivered)
        // 逐字核对收件会话看到的消息，包含换行、前后空白和正文中的格式符。
        assertEquals(
            listOf(
                "【通知】\n来源：日历\n标题：周会\n时间：2027-01-15 16:00:00 +08:00\n正文：\n 首行\r\n\n尾行 ",
                "【通知】\n来源：test.app\n时间：2027-01-15 16:00:00 +08:00\n正文：\n 进度 50%\n\t继续 ",
                "【短信】\n发件人：10086\n时间：2027-01-15 16:00:00 +08:00\n正文：\n %s\n 积分到账 ",
            ),
            session.messages,
        )
    }

    private fun captureMessages(): DevicePushRuntime {
        val key = SecretKeySpec(ByteArray(32) { 17 }, "AES")
        val store = EncryptedPushStateStore("push-messages", InMemoryOutboxPersistence(), key)
        val local = DevicePushRuntime(store, PushSystemAccess { true }, clock)
        local.configure(PushConfiguration(
            notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(endpoint)),
            sms = SmsPushSettings(true, SmsPushScope(), setOf(endpoint)),
        ))
        local.signInForPush(endpoint)
        val zone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            local.onNotification(PushNotification("one", "test.app", clock.epoch, "周会", " 首行\r\n\n尾行 ", "日历"))
            local.onNotification(PushNotification("two", "test.app", clock.epoch, body = " 进度 50%\n\t继续 "))
            local.onSms(PushSms(1, clock.epoch, "10086", " %s\n 积分到账 "))
        } finally {
            TimeZone.setDefault(zone)
        }
        return local
    }
}
