package com.openandroidintelligence.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telephony.SmsManager
import com.openandroidintelligence.capability.MAX_SMS_SUBSCRIPTION_ID
import com.openandroidintelligence.capability.SmsSendRequest
import com.openandroidintelligence.capability.SmsSendResult
import com.openandroidintelligence.capability.SmsSendStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.logging.Level
import java.util.logging.Logger
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

/** 每个系统回调只携带分段序号与 RESULT_*，不携带短信正文。 */
fun interface SmsSegmentCallback {
    fun onResult(segment: Int, resultCode: Int)
}

interface SmsSendPort {
    fun divideMessage(text: String): List<String>
    fun sendMultipartTextMessage(recipient: String, parts: List<String>, effectAuthority: SmsSendEffectAuthority, callback: SmsSegmentCallback): AutoCloseable
}

/** Android 短信管理器适配器，整个发送过程固定使用传入的订阅。 */
class AndroidSmsManagerPort(
    private val context: Context,
    subscriptionId: Int,
) : SmsSendPort {
    init {
        require(subscriptionId in 0..MAX_SMS_SUBSCRIPTION_ID) { "invalid SMS subscription ID" }
    }

    @Suppress("DEPRECATION")
    private val manager: SmsManager = SmsManager.getSmsManagerForSubscriptionId(subscriptionId)

    override fun divideMessage(text: String): List<String> = manager.divideMessage(text).toList()

    override fun sendMultipartTextMessage(recipient: String, parts: List<String>, effectAuthority: SmsSendEffectAuthority, callback: SmsSegmentCallback): AutoCloseable {
        require(parts.isNotEmpty())
        val operationId = UUID.randomUUID().toString()
        val action = "$ACTION_PREFIX.$operationId"
        val received = BooleanArray(parts.size)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                val segment = intent.getIntExtra(EXTRA_SEGMENT, -1)
                if (segment !in received.indices) return
                val fresh = synchronized(received) {
                    if (received[segment]) false else {
                        received[segment] = true
                        true
                    }
                }
                if (!fresh) return
                callback.onResult(segment, resultCode)
                if (synchronized(received) { received.all { it } }) {
                    runCatching { context.unregisterReceiver(this) }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, IntentFilter(action), "${context.packageName}.permission.SMS_SENT", null)
        }
        val sentIntents = ArrayList<PendingIntent>(parts.size)
        parts.forEachIndexed { index, _ ->
            val intent = Intent(action).setPackage(context.packageName).putExtra(EXTRA_SEGMENT, index)
            sentIntents += PendingIntent.getBroadcast(
                context,
                callbackIds.incrementAndGet().toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val registration = AutoCloseable {
            sentIntents.forEach { it.cancel() }
            runCatching { context.unregisterReceiver(receiver) }
        }
        val message = ArrayList(parts)
        var sentToSystem = false
        try {
            effectAuthority.submit {
                @Suppress("DEPRECATION")
                manager.sendMultipartTextMessage(recipient, null, message, sentIntents, null)
                sentToSystem = true
            }
            return registration
        } finally {
            if (!sentToSystem) registration.close()
        }
    }

    private companion object {
        const val ACTION_PREFIX = "com.openandroidintelligence.sms.SEND_RESULT"
        const val EXTRA_SEGMENT = "segment"
        val callbackIds = AtomicLong()
    }
}

fun interface SmsSendEffectAuthority {
    fun submit(effect: () -> Unit)
}

/**
 * 原生发送的唯一编排入口。检查授权后才调用 SmsManager；系统回执不完整时明确返回
 * OUTCOME_UNKNOWN，调用方不得据此自动重发。
 */
class AndroidSmsSendProvider(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val portFactory: (Int) -> SmsSendPort,
) {
    suspend fun send(request: SmsSendRequest, effectAuthority: SmsSendEffectAuthority): SmsSendResult {
        require(timeoutMs > 0)
        val port = portFactory(request.subscriptionId)
        val parts = port.divideMessage(request.text).takeIf { it.isNotEmpty() }
            ?: return SmsSendResult(SmsSendStatus.FAILED, 1, 0, 1, "EMPTY_SEGMENTS")
        val receipts = SmsSegmentReceipts(parts.size)
        var dispatched = false
        var registration: AutoCloseable? = null
        val dispatch = SmsSendEffectAuthority { submit ->
            effectAuthority.submit {
                dispatched = true
                submit()
            }
        }
        try {
            registration = port.sendMultipartTextMessage(request.recipient, parts, dispatch, receipts)
            return withTimeoutOrNull(timeoutMs) { receipts.completed.await() } ?: receipts.unknown()
        } catch (cancelled: CancellationException) {
            // 系统提交后取消，仍要保留已收到的分段事实。
            if (!dispatched) throw cancelled
            return receipts.unknown()
        } catch (failure: SecurityException) {
            return platformFailure(parts.size, "SECURITY_EXCEPTION", failure)
        } catch (failure: IllegalArgumentException) {
            if (!dispatched) throw failure
            return platformFailure(parts.size, "INVALID_ARGUMENT", failure)
        } finally {
            registration?.close()
        }
    }

    private fun platformFailure(parts: Int, code: String, failure: RuntimeException): SmsSendResult {
        Logger.getLogger(AndroidSmsSendProvider::class.java.name).log(Level.FINE, "{0}: {1}", arrayOf(code, failure.javaClass.simpleName))
        return SmsSendResult(SmsSendStatus.FAILED, parts, 0, parts, code)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}

/** 保存分段结果的唯一写入点。系统广播可能在发送协程等待期间到达。 */
private class SmsSegmentReceipts(private val count: Int) : SmsSegmentCallback {
    private val results = IntArray(count) { Int.MIN_VALUE }
    val completed = CompletableDeferred<SmsSendResult>()

    override fun onResult(segment: Int, resultCode: Int) = synchronized(results) {
        if (segment !in results.indices || results[segment] != Int.MIN_VALUE) return@synchronized
        results[segment] = resultCode
        if (results.any { it == Int.MIN_VALUE }) return@synchronized
        val failed = results.count { it != Activity.RESULT_OK }
        completed.complete(SmsSendResult(
            status = if (failed == 0) SmsSendStatus.SENT else SmsSendStatus.FAILED,
            segmentCount = count,
            sentSegments = count - failed,
            failedSegments = failed,
            failureCode = results.firstOrNull { it != Activity.RESULT_OK }?.toString(),
        ))
        Unit
    }

    fun unknown(): SmsSendResult = synchronized(results) {
        SmsSendResult(SmsSendStatus.OUTCOME_UNKNOWN, count,
            results.count { it == Activity.RESULT_OK },
            results.count { it != Int.MIN_VALUE && it != Activity.RESULT_OK }, "OUTCOME_UNKNOWN")
    }
}
