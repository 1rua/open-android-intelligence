package com.openandroidintelligence.capability

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

const val MAX_SMS_BATCH_RECORDS: Int = 10_000
const val SMS_SEND_CAPABILITY_ID: String = "org.openandroidintelligence.sms.send"
const val SMS_SEND_PRIMITIVE_ID: String = "kernel.sms.send"
const val SMS_SEND_MAX_TEXT_LENGTH: Int = 65_535
// Android 把最大 Int 保留为默认订阅的占位值，不能用于固定路由。
const val MAX_SMS_SUBSCRIPTION_ID: Int = Int.MAX_VALUE - 1

private val SMS_RECORD_ID = Regex("sms:[1-9][0-9]*")

data class SmsMetadata(
    override val recordId: String,
    val senderAddress: String?,
    val threadId: String?,
    val messageAtEpochMs: Long,
    override val observedAtEpochMs: Long,
    val read: Boolean,
    val subscriptionId: Int?,
) : CapabilityMetadata {
    init {
        requireMetadata(recordId, observedAtEpochMs)
        require(SMS_RECORD_ID.matches(recordId) && recordId.removePrefix("sms:").toLongOrNull() != null) {
            "SMS record ID must be sms:<positiveDecimalLong>"
        }
        require(messageAtEpochMs >= 0) { "message time must not be negative" }
        require(subscriptionId == null || subscriptionId >= 0) { "subscription ID must not be negative" }
    }
}

data class SmsHistoryPolicy(
    val fromEpochMs: Long?,
    val maxRecords: Int,
) {
    init {
        require(fromEpochMs == null || fromEpochMs >= 0) { "history start time must not be negative" }
        require(maxRecords in 1..MAX_SMS_BATCH_RECORDS) {
            "SMS batch record count must be between 1 and $MAX_SMS_BATCH_RECORDS"
        }
    }
}

/** 原语已把缺省卡解析为具体订阅，系统发送器只接收固定路由。 */
data class SmsSendRequest(
    val subscriptionId: Int,
    val recipient: String,
    val text: String,
) {
    init {
        require(subscriptionId in 0..MAX_SMS_SUBSCRIPTION_ID) { "invalid SMS subscription ID" }
        require(recipient.isNotBlank()) { "SMS recipient must not be blank" }
        require(recipient.length <= 256) { "SMS recipient is too long" }
        require(text.isNotEmpty()) { "SMS text must not be empty" }
        require(text.length <= SMS_SEND_MAX_TEXT_LENGTH) { "SMS text is too long" }
    }

    override fun toString(): String =
        "SmsSendRequest(subscriptionId=$subscriptionId,recipientLength=${recipient.length},textLength=${text.length})"
}

/** 宿主在确认或自动放行时保存的 SIM 快照，只随这次原语调用传递。 */
class SmsSendSubscriptionBinding(
    val binding: String,
    private val onResult: ((SmsSendResult) -> Unit)? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SmsSendSubscriptionBinding>

    fun recordResult(result: SmsSendResult) { onResult?.invoke(result) }
}

enum class SmsSendStatus {
    SENT,
    FAILED,
    CANCELED,
    OUTCOME_UNKNOWN,
}

/** 只记录系统回调事实；[text] 与完整收件人永远不进入结果。 */
data class SmsSendResult(
    val status: SmsSendStatus,
    val segmentCount: Int,
    val sentSegments: Int,
    val failedSegments: Int,
    val failureCode: String? = null,
) {
    init {
        require(segmentCount >= 1)
        require(sentSegments in 0..segmentCount)
        require(failedSegments in 0..segmentCount)
        require(sentSegments + failedSegments <= segmentCount)
        require(status != SmsSendStatus.SENT || sentSegments == segmentCount)
        require(status != SmsSendStatus.FAILED || failedSegments > 0)
        require(status != SmsSendStatus.OUTCOME_UNKNOWN || failureCode == "OUTCOME_UNKNOWN")
    }

    fun receiptFields(): Map<String, Any?> = mapOf(
        "status" to status.name.lowercase(),
        "segmentCount" to segmentCount,
        "sentSegments" to sentSegments,
        "failedSegments" to failedSegments,
        "failureCode" to failureCode,
        "deliveryConfirmed" to false,
        "automaticRetryAllowed" to false,
    )
}
