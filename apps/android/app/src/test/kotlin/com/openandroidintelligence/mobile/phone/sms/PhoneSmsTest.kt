package com.openandroidintelligence.mobile.phone

import android.Manifest
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSmsManager
import org.robolectric.shadows.ShadowSubscriptionManager
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [PhoneSmsTest.SystemSms::class])
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneSmsTest {
    /** Robolectric 没有系统短信服务，只替换默认订阅查询，实际分段与回执仍经 Android API。 */
    @Implements(SmsManager::class)
    class SystemSms : ShadowSmsManager() {
        @Implementation protected fun getSubscriptionId(): Int = SubscriptionManager.getDefaultSmsSubscriptionId()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val system get() = app.getSystemService(SmsManager::class.java)
    private val subscriptions get() = shadowOf(app.getSystemService(SubscriptionManager::class.java))
    private val sender by lazy { PhoneSms(app) }

    @Before fun grant() {
        shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
    }

    @Test fun 无卡的缺省发送只提交一次并返回系统失败回执() = runTest {
        subscriptions.setActiveSubscriptionInfoList(emptyList())
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val request = sender.prepare(args())
        assertNull(request.boundId)
        val platform = shadowOf(system)
        platform.clearLastSentMultipartTextMessageParams()
        var submitted = 0
        val call = async { sender.send(request) { submit -> submitted++; submit() } }
        runCurrent()
        val sent = checkNotNull(platform.lastSentMultipartTextMessageParams)
        assertEquals("5550100", sent.destinationAddress)
        assertEquals(1, submitted)
        sent.sentIntents.single().send(app, SmsManager.RESULT_ERROR_NO_SERVICE, null)
        shadowOf(Looper.getMainLooper()).idle()
        val receipt = call.await()
        assertTrue(receipt.failed)
        assertFalse(receipt.outcomeUnknown)
        assertEquals("failed", JsonFields.string(receipt.data, "status"))
        assertEquals("unverified", JsonFields.string(receipt.data, "deliveryStatus"))
        assertEquals(1, JsonFields.int(receipt.data, "failedSegments"))
        assertEquals(1, submitted)
    }

    @Test fun 系统确认发送成功也不能推断收件人已收到() = runTest {
        subscriptions.setActiveSubscriptionInfoList(emptyList())
        val request = sender.prepare(args())
        val call = async { sender.send(request) { submit -> submit() } }
        runCurrent()
        val sent = checkNotNull(shadowOf(system).lastSentMultipartTextMessageParams)
        sent.sentIntents.single().send(app, Activity.RESULT_OK, null)
        shadowOf(Looper.getMainLooper()).idle()
        val receipt = call.await()
        assertEquals("sent", JsonFields.string(receipt.data, "status"))
        assertEquals("unverified", JsonFields.string(receipt.data, "deliveryStatus"))
    }

    @Test fun 双卡默认选择及指定卡在实际派发前再次核验() = runTest {
        subscriptions.setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder().setId(2).setSimSlotIndex(0).buildSubscriptionInfo(),
            SubscriptionInfoBuilder.newBuilder().setId(3).setSimSlotIndex(1).buildSubscriptionInfo(),
        )
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(2)
        val request = sender.prepare(args())
        assertEquals(2, request.boundId)
        assertEquals(3, sender.prepare(args(3)).boundId)
        assertEquals("SMS_SUBSCRIPTION_UNAVAILABLE",
            assertThrows(PhoneFailure::class.java) { sender.prepare(args(4)) }.code)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
        val failure = runCatching { sender.send(request) { it() } }.exceptionOrNull()
        assertEquals("SMS_SUBSCRIPTION_CHANGED", (failure as PhoneFailure).code)
        assertTrue(failure.notDispatched)
    }

    @Test fun 分段超时返回已知分段且没有任何重试() = runTest {
        subscriptions.setActiveSubscriptionInfoList(emptyList())
        val request = sender.prepare(args(text = "短信".repeat(99)))
        var submitted = 0
        val result = async { sender.send(request) { submit -> submitted++; submit() } }
        runCurrent()
        val sent = checkNotNull(shadowOf(system).lastSentMultipartTextMessageParams)
        assertTrue(sent.sentIntents.size > 1)
        assertTrue(sent.sentIntents.all { it.isImmutable })
        sent.sentIntents.first().send(app, Activity.RESULT_OK, null)
        shadowOf(Looper.getMainLooper()).idle()
        advanceUntilIdle()
        val receipt = result.await()
        assertTrue(receipt.outcomeUnknown)
        assertEquals("unverified", JsonFields.string(receipt.data, "deliveryStatus"))
        assertEquals(1, JsonFields.int(receipt.data, "sentSegments"))
        assertEquals(0, JsonFields.int(receipt.data, "failedSegments"))
        assertEquals(1, submitted)
        assertTrue(sent.sentIntents.all { shadowOf(it).isCanceled })
    }

    private fun args(id: Int? = null, text: String = "测试短信"): PhoneArguments {
        val args = mutableMapOf<String, Any>("recipient" to "5550100", "text" to text)
        if (id != null) args["subscriptionId"] = id
        return PhoneArguments(Json.of(args) as JsonValue.JObject)
    }
}
