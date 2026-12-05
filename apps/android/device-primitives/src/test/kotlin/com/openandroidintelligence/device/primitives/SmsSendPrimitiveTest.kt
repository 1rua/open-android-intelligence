package com.openandroidintelligence.device.primitives

import android.app.Activity
import com.openandroidintelligence.capability.SmsSendSubscriptionBinding
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.LocalGrantContext
import com.openandroidintelligence.sms.AndroidSmsSendProvider
import com.openandroidintelligence.sms.SmsSegmentCallback
import com.openandroidintelligence.sms.SmsSendEffectAuthority
import com.openandroidintelligence.sms.SmsSendPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SmsSendPrimitiveTest {
    @Test
    fun omitted_subscription_uses_the_bound_default_and_keeps_original_fence_bytes() {
        val app = Fixture()
        val input = smsInput()

        val result = app.send(input)

        assertEquals("sent", JsonFields.string(JsonFields.obj(Json.parse(result.decodeToString())), "status"))
        assertEquals(listOf(4), app.sentVia)
        assertArrayEquals(input, app.fenceInputs.single())
    }

    @Test
    fun explicit_active_subscription_does_not_consult_the_default() {
        val app = Fixture().apply { defaultId = null }
        val input = smsInput("2")

        app.send(input)

        assertEquals(listOf(2), app.sentVia)
        assertEquals(0, app.defaultReads)
        assertArrayEquals(input, app.fenceInputs.single())
    }

    @Test
    fun invalid_explicit_subscription_never_falls_back() {
        val app = Fixture()
        for (value in listOf("null", "-1", "2.5", "\"2\"", "2147483647", "2147483648")) {
            denied("SCHEMA_INVALID") { app.primitive.confirmationBinding(smsInput(value)) }
        }
        denied("SMS_SUBSCRIPTION_UNAVAILABLE") { app.primitive.confirmationBinding(smsInput("8")) }
        assertEquals(0, app.defaultReads)
        assertEquals(emptyList<Int>(), app.sentVia)
    }

    @Test
    fun missing_invalid_or_inactive_default_stops_before_dispatch() {
        val app = Fixture()
        for (value in listOf(null, -1, Int.MAX_VALUE, 8)) {
            app.defaultId = value
            denied("SMS_SUBSCRIPTION_UNAVAILABLE") { app.send(smsInput()) }
        }
        assertEquals(emptyList<Int>(), app.sentVia)
    }

    @Test
    fun switch_between_confirmation_and_invocation_never_selects_a_new_card() {
        val app = Fixture()
        val input = smsInput()
        val binding = app.primitive.confirmationBinding(input)
        app.defaultId = 2

        denied("SMS_SUBSCRIPTION_CHANGED") { app.send(input, binding) }
        assertEquals(emptyList<Int>(), app.portIds)
    }

    @Test
    fun default_change_during_the_fence_stops_system_dispatch() {
        val app = Fixture().apply { afterFence = { defaultId = 2 } }

        denied("SMS_SUBSCRIPTION_CHANGED") { app.send(smsInput()) }

        assertEquals(listOf(4), app.portIds)
        assertEquals(1, app.fenceInputs.size)
        assertEquals(emptyList<Int>(), app.sentVia)
    }

    @Test
    fun explicit_card_replacement_before_fence_stops_dispatch() {
        val app = Fixture().apply { beforeDispatch = { active[2] = "replacement" } }

        denied("SMS_SUBSCRIPTION_CHANGED") { app.send(smsInput("2")) }

        assertEquals(emptyList<ByteArray>(), app.fenceInputs)
        assertEquals(emptyList<Int>(), app.sentVia)
    }

    @Test
    fun permissions_are_checked_before_confirmation_and_again_at_dispatch() {
        val app = Fixture()
        val input = smsInput()
        assertNull(app.primitive.availability())
        app.sendGranted = false
        assertEquals("SEND_SMS_REQUIRED", app.primitive.availability())
        denied("SEND_SMS_REQUIRED") { app.primitive.confirmationBinding(input) }
        app.sendGranted = true
        app.phoneStateGranted = false
        assertEquals("READ_PHONE_STATE_REQUIRED", app.primitive.availability())
        denied("READ_PHONE_STATE_REQUIRED") { app.primitive.confirmationBinding(input) }
        app.phoneStateGranted = true
        app.afterFence = { phoneStateGranted = false }

        denied("READ_PHONE_STATE_REQUIRED") { app.send(input) }
        assertEquals(emptyList<Int>(), app.sentVia)
    }

    @Test
    fun system_effect_requires_the_host_binding_and_fence() {
        val app = Fixture()
        val input = smsInput()
        val noFence = LocalGrantContext("sms", "account", "pairing", "request")
        denied("SMS_CONFIRMATION_REQUIRED") { runBlocking { app.primitive.invoke(noFence, input) } }
        val binding = app.primitive.confirmationBinding(input)
        denied("SYSTEM_EFFECT_FENCE_UNAVAILABLE") {
            runBlocking { withContext(SmsSendSubscriptionBinding(binding)) { app.primitive.invoke(noFence, input) } }
        }
        assertEquals(emptyList<Int>(), app.portIds)
    }

    @Test
    fun host_deadline_expires_before_the_android_receipt_deadline() = runTest {
        val app = Fixture().apply { holdReceipt = true }

        val invocation = async { runCatching { withTimeout(5_000) { app.call(smsInput()) } } }
        val lateReceipt = app.pendingReceipt.await()

        assertEquals(TimeoutCancellationException::class, invocation.await().exceptionOrNull()!!::class)
        lateReceipt.onResult(0, Activity.RESULT_OK)
        assertEquals(1, app.closedPorts)
        assertEquals(1, app.fenceInputs.size)
        assertEquals(listOf(4), app.sentVia)
    }

    @Test
    fun caller_cancellation_after_dispatch_releases_callbacks_without_resend() = runTest {
        val app = Fixture().apply { holdReceipt = true }
        val invocation = async { app.call(smsInput()) }
        val lateReceipt = app.pendingReceipt.await()

        invocation.cancelAndJoin()
        lateReceipt.onResult(0, Activity.RESULT_OK)

        assertEquals(1, app.closedPorts)
        assertEquals(1, app.fenceInputs.size)
        assertEquals(listOf(4), app.sentVia)
    }

    private fun smsInput(explicitId: String? = null): ByteArray {
        val subscription = explicitId?.let { ",\"subscriptionId\":$it" }.orEmpty()
        return """{"recipient":"+15550001"$subscription,"text":"短信\"正文\""}""".encodeToByteArray()
    }

    private fun denied(code: String, action: () -> Unit) {
        assertEquals(code, assertThrows(CapabilityDenied::class.java, action).primitive)
    }

    private class Fixture {
        var defaultId: Int? = 4
        var defaultReads = 0
        val active = mutableMapOf(2 to "card-two", 4 to "card-four")
        var sendGranted = true
        var phoneStateGranted = true
        var beforeDispatch: Fixture.() -> Unit = {}
        var afterFence: Fixture.() -> Unit = {}
        var holdReceipt = false
        var closedPorts = 0
        val pendingReceipt = CompletableDeferred<SmsSegmentCallback>()
        val portIds = mutableListOf<Int>()
        val sentVia = mutableListOf<Int>()
        val fenceInputs = mutableListOf<ByteArray>()

        val primitive = SmsSendPrimitive(
            sender = AndroidSmsSendProvider(portFactory = ::port),
            sendPermissionGranted = { sendGranted },
            phoneStatePermissionGranted = { phoneStateGranted },
            defaultSubscriptionId = { defaultReads++; defaultId },
            subscriptionBinding = active::get,
        )

        fun send(input: ByteArray, binding: String = primitive.confirmationBinding(input)) = runBlocking { call(input, binding) }

        suspend fun call(input: ByteArray, binding: String = primitive.confirmationBinding(input)): ByteArray {
            val context = LocalGrantContext("sms", "account", "pairing", "request", submitSmsEffect = { bytes, recheck, submit ->
                fenceInputs += bytes.copyOf()
                afterFence()
                recheck()
                submit()
            })
            return withContext(SmsSendSubscriptionBinding(binding)) { primitive.invoke(context, input) }
        }

        private fun port(id: Int): SmsSendPort {
            portIds += id
            return object : SmsSendPort {
                override fun divideMessage(text: String) = listOf(text)

                override fun sendMultipartTextMessage(
                    recipient: String,
                    parts: List<String>,
                    effectAuthority: SmsSendEffectAuthority,
                    callback: SmsSegmentCallback,
                ): AutoCloseable {
                    beforeDispatch()
                    effectAuthority.submit { sentVia += id }
                    if (holdReceipt) pendingReceipt.complete(callback) else callback.onResult(0, Activity.RESULT_OK)
                    return AutoCloseable { closedPorts++ }
                }
            }
        }
    }
}
