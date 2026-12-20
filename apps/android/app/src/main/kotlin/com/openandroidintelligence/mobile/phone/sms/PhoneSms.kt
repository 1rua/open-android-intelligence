package com.openandroidintelligence.mobile.phone

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.openandroidintelligence.gateway.schema.Json
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal class SmsMessage(val recipient: String, val text: String, val requestedId: Int?, val boundId: Int?) {
    fun confirmation(controllerId: String): String = Json.canonical(Json.of(mapOf(
        "recipient" to recipient, "text" to text, "boundSubscriptionId" to boundId, "controllerId" to controllerId,
    )))
}

internal class PhoneSms(private val context: Context) {
    fun prepare(args: PhoneArguments): SmsMessage {
        args.only("recipient", "text", "subscriptionId")
        val recipient = args.string("recipient")?.takeIf(::safeDisplayValue) ?: invalid()
        val text = args.string("text", 65535, allowEmpty = true)?.takeIf(String::isNotEmpty) ?: invalid()
        val requested = args.int("subscriptionId", 0 until Int.MAX_VALUE)
        return SmsMessage(recipient, text, requested, subscription(requested))
    }

    private fun subscription(requested: Int?): Int? {
        val manager = context.getSystemService(SubscriptionManager::class.java)
            ?: throw PhoneFailure("SMS_SUBSCRIPTION_UNAVAILABLE")
        val active = manager.activeSubscriptionInfoList?.map { it.subscriptionId }
            ?: if (manager.activeSubscriptionInfoCount == 0) emptyList() else throw PhoneFailure("SMS_SUBSCRIPTION_UNAVAILABLE")
        if (requested != null) return requested.takeIf { it in active } ?: throw PhoneFailure("SMS_SUBSCRIPTION_UNAVAILABLE")
        val default = SubscriptionManager.getDefaultSmsSubscriptionId()
        // 没有活动卡时，只允许缺省请求交给系统处理一次，外发结果完全以系统回执为准。
        if (active.isEmpty()) return null
        return default.takeIf { it in active } ?: throw PhoneFailure("SMS_SUBSCRIPTION_REQUIRED")
    }

    suspend fun send(message: SmsMessage, dispatch: (() -> Unit) -> Unit): PhoneResult {
        val default = context.getSystemService(SmsManager::class.java) ?: throw PhoneFailure("SMS_UNAVAILABLE")
        val manager = message.boundId?.let(default::createForSubscriptionId) ?: default
        val parts = manager.divideMessage(message.text)
        if (parts.isEmpty()) throw PhoneFailure("EMPTY_SEGMENTS")
        val receipts = SmsReceipts(parts.size)
        val action = context.packageName + ".SMS_SENT." + UUID.randomUUID()
        val receiver = sentReceiver(action, receipts)
        val callbacks = arrayListOf<PendingIntent>()
        register(receiver, action)
        try {
            parts.indices.forEach { callbacks += sentIntent(action, it) }
            dispatch {
                verifySubscription(message)
                manager.sendMultipartTextMessage(message.recipient, null, parts, callbacks, null)
            }
            withTimeoutOrNull(30_000L) { receipts.complete.await() }
            return receipts.result()
        } finally {
            callbacks.forEach(PendingIntent::cancel)
            context.unregisterReceiver(receiver)
        }
    }

    private fun verifySubscription(message: SmsMessage) {
        val current = try {
            subscription(message.requestedId)
        } catch (failure: PhoneFailure) {
            throw PhoneFailure(failure.code, true, notDispatched = true).initCause(failure)
        } catch (failure: SecurityException) {
            throw PhoneFailure("READ_PHONE_STATE_REQUIRED", true, notDispatched = true).initCause(failure)
        }
        if (current != message.boundId) throw PhoneFailure("SMS_SUBSCRIPTION_CHANGED", true, notDispatched = true)
    }

    private fun sentReceiver(action: String, receipts: SmsReceipts) = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == action) receipts.accept(intent.getIntExtra(SEGMENT, -1), resultCode)
        }
    }

    private fun sentIntent(action: String, index: Int): PendingIntent {
        val intent = Intent(action).setPackage(context.packageName).putExtra(SEGMENT, index)
        return PendingIntent.getBroadcast(context, index, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }

    private fun register(receiver: BroadcastReceiver, action: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, IntentFilter(action), context.packageName + ".permission.SMS_SENT", null)
        }
    }

    private companion object {
        const val SEGMENT = "segment"
    }
}

/** 每个广播只能确认一个分段。回执不全或超时一律视为结果未知，调用方不得重试。 */
internal class SmsReceipts(count: Int) {
    private val codes = arrayOfNulls<Int>(count)
    val complete = CompletableDeferred<Unit>()

    @Synchronized
    fun accept(part: Int, code: Int) {
        if (part !in codes.indices || codes[part] != null) return
        codes[part] = code
        if (codes.none { it == null }) complete.complete(Unit)
    }

    @Synchronized
    fun result(): PhoneResult {
        val sent = codes.count { it == Activity.RESULT_OK }
        val failed = codes.count { it != null && it != Activity.RESULT_OK }
        val unknown = sent + failed != codes.size
        val status = when {
            unknown -> "outcome_unknown"
            failed > 0 -> "failed"
            else -> "sent"
        }
        val failureCode = if (unknown) "OUTCOME_UNKNOWN" else codes.firstOrNull { it != Activity.RESULT_OK }?.toString()
        // 系统发送回调不证明收件人已收到，送达证据单独报告。
        val result = mapOf("status" to status, "deliveryStatus" to "unverified",
            "segmentCount" to codes.size, "sentSegments" to sent,
            "failedSegments" to failed, "failureCode" to failureCode, "segments" to codes.toList())
        return PhoneResult(Json.of(result) as com.openandroidintelligence.gateway.schema.JsonValue.JObject, outcomeUnknown = unknown, failed = status == "failed")
    }
}
